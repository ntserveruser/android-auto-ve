package com.aaproxy.ev.video

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.aaproxy.ev.Journal
import com.aaproxy.ev.core.NavMonitor
import com.aaproxy.ev.core.Relay
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Incrustation vidéo H.264 à la demande (MediaCodec matériel + EGL/GLES20) sur l'écran voiture.
 *
 * - Hors alerte : passage direct 100 % transparent (0 % CPU/GPU, aucune perte de qualité).
 * - Pendant une alerte de sortie borne : bascule proprement sur la prochaine image clé (IDR),
 *   dessine un bandeau clignotant haute visibilité en haut de Google Maps, et revient en passage
 *   direct dès la fin de l'alerte.
 * - En cas d'erreur codec/EGL : repli silencieux immédiat en passage direct sans jamais figer la session.
 */
class VideoOverlay : Relay.VideoFilter {

    private enum class State { PASS, STARTING, ACTIVE, STOPPING, FAILED }

    private val lock = Any()

    @Volatile
    private var state: State = State.PASS

    @Volatile
    private var currentBanner: Bitmap? = null

    private var configs: List<Relay.VideoConfig> = emptyList()
    private var toCar: Relay.VideoSink? = null
    private var toPhone: Relay.VideoSink? = null
    private var sessionId: Long = 0L
    private var activeConfig: Relay.VideoConfig = Relay.VideoConfig(1280, 720, 30, 0, 0, 3)
    private var phoneSpsPps: ByteArray? = null
    private var stateDeadlineNs: Long = 0L
    private var retriedFocus = false

    private var alert: NavMonitor.ExitAlert = NavMonitor.INACTIVE
    private var phaseA: Bitmap? = null
    private var phaseB: Bitmap? = null
    private var blinkOn = true
    private var transcoder: Transcoder? = null

    private val blinkScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "exit-blink").apply { isDaemon = true }
    }
    private var blinkTask: ScheduledFuture<*>? = null

    override fun onDiscovery(
        videoChannel: Int,
        configs: MutableList<Relay.VideoConfig>,
        toCar: Relay.VideoSink,
        toPhone: Relay.VideoSink
    ) {
        synchronized(lock) {
            this.configs = configs.toList()
            if (configs.isNotEmpty()) activeConfig = configs[0]
            this.toCar = toCar
            this.toPhone = toPhone
        }
    }

    /** Met à jour l'alerte en cours (appelable depuis n'importe quel thread). */
    fun setAlert(next: NavMonitor.ExitAlert) {
        var sendFocus = false
        synchronized(lock) {
            if (state == State.FAILED) return
            alert = next
            if (next.isActive()) {
                val vw = (activeConfig.width - activeConfig.marginWidth).coerceAtLeast(320)
                val vh = (activeConfig.height - activeConfig.marginHeight).coerceAtLeast(240)
                val (a, b) = ExitBannerRenderer.renderPair(next, vw, vh)
                phaseA = a
                phaseB = b
                blinkOn = true
                currentBanner = a
                startBlinkLocked(next.urgency)
                transcoder?.redraw()
                if (state == State.PASS && phoneSpsPps != null && toPhone != null) {
                    state = State.STARTING
                    stateDeadlineNs = System.nanoTime() + 3_000_000_000L
                    retriedFocus = false
                    sendFocus = true
                }
            } else {
                stopBlinkLocked()
                currentBanner = null
                phaseA = null
                phaseB = null
                when (state) {
                    State.STARTING -> state = State.PASS
                    State.ACTIVE -> {
                        state = State.STOPPING
                        stateDeadlineNs = System.nanoTime() + 3_000_000_000L
                        retriedFocus = false
                        sendFocus = true
                    }
                    else -> Unit
                }
            }
        }
        if (sendFocus) requestPhoneKeyframe()
    }

    override fun wantsPhoneVideo(): Boolean {
        val s = state
        return s == State.STARTING || s == State.ACTIVE || s == State.STOPPING
    }

    override fun onPhoneVideoMessage(msg: ByteArray): Boolean {
        if (msg.size < 2) return false
        val id = ((msg[0].toInt() and 0xFF) shl 8) or (msg[1].toInt() and 0xFF)
        when (id) {
            H264Util.MSG_START -> {
                val (sid, idx) = H264Util.parseMediaStart(msg)
                synchronized(lock) {
                    sessionId = sid
                    if (idx in configs.indices) activeConfig = configs[idx]
                    stopTranscoderLocked()
                    if (state != State.FAILED) {
                        state = if (alert.isActive()) State.STARTING else State.PASS
                        stateDeadlineNs = System.nanoTime() + 3_000_000_000L
                        retriedFocus = false
                    }
                }
                return false
            }
            H264Util.MSG_STOP -> {
                synchronized(lock) {
                    stopTranscoderLocked()
                    if (state != State.FAILED) state = State.PASS
                }
                return false
            }
            H264Util.MSG_CODEC_CONFIG -> {
                val cfg = msg.copyOfRange(2, msg.size)
                var consume = false
                synchronized(lock) {
                    phoneSpsPps = cfg
                    if (state == State.PASS && alert.isActive() && toPhone != null) {
                        state = State.STARTING
                        stateDeadlineNs = System.nanoTime() + 3_000_000_000L
                        retriedFocus = false
                    }
                    consume = (state == State.ACTIVE)
                }
                if (consume) ackPhone()
                return consume
            }
            H264Util.MSG_MEDIA_DATA -> {
                return handleMediaData(msg)
            }
            else -> return false
        }
    }

    override fun onCarVideoMessage(msg: ByteArray): Boolean {
        if (msg.size < 2) return false
        val id = ((msg[0].toInt() and 0xFF) shl 8) or (msg[1].toInt() and 0xFF)
        // Pendant le transcodage, le téléphone est acquitté image par image à l'entrée du décodeur.
        if (id == H264Util.MSG_ACK) {
            val s = state
            if (s == State.ACTIVE || s == State.STOPPING) return true
        }
        return false
    }

    private fun handleMediaData(msg: ByteArray): Boolean {
        val s = state
        if (s == State.PASS || s == State.FAILED) return false
        if (msg.size <= 10) return false
        val isIdr = H264Util.hasIdr(msg, 10)
        val ptsUs = H264Util.readTimestampUs(msg)

        when (s) {
            State.STARTING -> {
                if (!isIdr) {
                    var retry = false
                    synchronized(lock) {
                        if (state == State.STARTING && System.nanoTime() > stateDeadlineNs) {
                            if (!retriedFocus) {
                                retriedFocus = true
                                stateDeadlineNs = System.nanoTime() + 3_000_000_000L
                                retry = true
                            } else {
                                state = State.PASS
                            }
                        }
                    }
                    if (retry) requestPhoneKeyframe()
                    return false
                }
                val started = synchronized(lock) {
                    val cfg = phoneSpsPps ?: return@synchronized false
                    if (!alert.isActive()) {
                        state = State.PASS
                        return@synchronized false
                    }
                    val tc = startTranscoderLocked(cfg) ?: return@synchronized false
                    state = State.ACTIVE
                    tc.input(msg, 10, msg.size - 10, ptsUs, true)
                    true
                }
                if (started) {
                    ackPhone()
                    return true
                }
                return false
            }
            State.ACTIVE -> {
                val tc = synchronized(lock) { transcoder }
                if (tc == null) {
                    fallbackPassThrough()
                    return false
                }
                tc.input(msg, 10, msg.size - 10, ptsUs, isIdr)
                ackPhone()
                return true
            }
            State.STOPPING -> {
                val timedOut = System.nanoTime() > stateDeadlineNs
                if (isIdr || timedOut) {
                    val sps = synchronized(lock) {
                        stopTranscoderLocked()
                        state = State.PASS
                        phoneSpsPps
                    }
                    if (sps != null) {
                        runCatching { toCar?.send(H264Util.buildCodecConfigMessage(sps), false) }
                    }
                    return false // relaye immédiatement l'IDR d'origine du téléphone
                }
                val tc = synchronized(lock) { transcoder }
                if (tc != null) {
                    tc.input(msg, 10, msg.size - 10, ptsUs, false)
                    ackPhone()
                    return true
                }
                return false
            }
            else -> return false
        }
    }

    private fun startTranscoderLocked(spsPps: ByteArray): Transcoder? {
        stopTranscoderLocked()
        val cfg = activeConfig
        val vx = (cfg.marginWidth / 2).coerceAtLeast(0)
        val vy = (cfg.marginHeight / 2).coerceAtLeast(0)
        val vw = (cfg.width - cfg.marginWidth).coerceAtLeast(320)
        val vh = (cfg.height - cfg.marginHeight).coerceAtLeast(240)
        val fps = cfg.fps.coerceIn(15, 30)
        val bitrate = if (cfg.width >= 1920) 8_000_000 else if (cfg.width >= 1280) 5_000_000 else 3_000_000
        return try {
            Transcoder(
                cfg = spsPps,
                width = cfg.width,
                height = cfg.height,
                fps = fps,
                bitrate = bitrate,
                vx = vx,
                vy = vy,
                vw = vw,
                vh = vh,
                bannerProvider = { currentBanner },
                onEncoded = { bytes, ptsUs, isConfig ->
                    val sink = toCar ?: return@Transcoder
                    val wire = if (isConfig) {
                        H264Util.buildCodecConfigMessage(bytes)
                    } else {
                        H264Util.buildMediaDataMessage(ptsUs, bytes)
                    }
                    try {
                        sink.send(wire, false)
                    } catch (_: IOException) {
                        // la session se ferme
                    }
                },
                onFailed = { err ->
                    Journal.log("Overlay vidéo désactivé (repli direct) : ${err.message}")
                    fallbackPassThrough()
                }
            ).also {
                transcoder = it
                Journal.log("Bandeau clignotant activé sur l'écran voiture (${cfg.width}x${cfg.height})")
            }
        } catch (t: Throwable) {
            Journal.log("Overlay vidéo indisponible (repli direct) : ${t.message}")
            state = State.FAILED
            null
        }
    }

    private fun fallbackPassThrough() {
        val sps = synchronized(lock) {
            stopTranscoderLocked()
            stopBlinkLocked()
            state = State.FAILED
            phoneSpsPps
        }
        if (sps != null) {
            runCatching { toCar?.send(H264Util.buildCodecConfigMessage(sps), false) }
        }
        requestPhoneKeyframe()
    }

    private fun startBlinkLocked(urgency: NavMonitor.Urgency) {
        blinkTask?.cancel(false)
        val periodMs = if (urgency == NavMonitor.Urgency.EXIT_NOW) 280L else 500L
        blinkTask = blinkScheduler.scheduleAtFixedRate({
            val tc: Transcoder?
            synchronized(lock) {
                if (!alert.isActive()) return@scheduleAtFixedRate
                blinkOn = !blinkOn
                currentBanner = if (blinkOn) phaseA else phaseB
                tc = transcoder
            }
            tc?.redraw()
        }, periodMs, periodMs, TimeUnit.MILLISECONDS)
    }

    private fun stopBlinkLocked() {
        blinkTask?.cancel(false)
        blinkTask = null
    }

    private fun stopTranscoderLocked() {
        transcoder?.stop()
        transcoder = null
    }

    private fun ackPhone() {
        val sink = toPhone ?: return
        val sid = sessionId
        runCatching { sink.send(H264Util.buildMediaAckMessage(sid, 1), false) }
    }

    private fun requestPhoneKeyframe() {
        val sink = toPhone ?: return
        // Un bref basculement NATIVE -> PROJECTED force Gearhead à émettre une image clé IDR.
        Thread({
            runCatching {
                sink.send(H264Util.buildVideoFocusNotification(H264Util.VIDEO_FOCUS_NATIVE, true), false)
                Thread.sleep(30)
                sink.send(H264Util.buildVideoFocusNotification(H264Util.VIDEO_FOCUS_PROJECTED, true), false)
            }
        }, "video-idr").start()
    }

    override fun close() {
        synchronized(lock) {
            stopBlinkLocked()
            stopTranscoderLocked()
            currentBanner = null
            phaseA = null
            phaseB = null
            toCar = null
            toPhone = null
            state = State.PASS
        }
        blinkScheduler.shutdownNow()
    }

    /**
     * Transcodeur matériel H.264 (MediaCodec décodeur → SurfaceTexture → GLES20 + bandeau → MediaCodec encodeur).
     * Utilise le profil H.264 Constrained Baseline (sans B-frames) requis par les autoradios automobiles.
     */
    private class Transcoder(
        cfg: ByteArray,
        private val width: Int,
        private val height: Int,
        fps: Int,
        bitrate: Int,
        private val vx: Int,
        private val vy: Int,
        private val vw: Int,
        private val vh: Int,
        private val bannerProvider: () -> Bitmap?,
        private val onEncoded: (ByteArray, Long, Boolean) -> Unit,
        private val onFailed: (Throwable) -> Unit
    ) : MediaCodec.Callback(), SurfaceTexture.OnFrameAvailableListener {

        private class Au(val data: ByteBuffer, val pts: Long, val flags: Int)

        private class Prog(val id: Int) {
            private val tex = GLES20.glGetUniformLocation(id, "uTex")
            private val rect = GLES20.glGetUniformLocation(id, "uRect")
            fun draw(texM: FloatArray, r: FloatArray) {
                GLES20.glUseProgram(id)
                GLES20.glUniformMatrix4fv(tex, 1, false, texM, 0)
                GLES20.glUniform4fv(rect, 1, r, 0)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            }
        }

        private val glThread = HandlerThread("aaev-gl").apply { start() }
        private val glHandler = Handler(glThread.looper)
        private val codecThread = HandlerThread("aaev-codec").apply { start() }
        private val codecHandler = Handler(codecThread.looper)
        private val done = AtomicBoolean(false)
        private val cleanup = ArrayList<() -> Unit>()

        private val pending = ArrayDeque<Au>().apply {
            add(Au(ByteBuffer.wrap(cfg), 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG))
        }
        private val freeInputs = ArrayDeque<Int>()
        private val outLock = Any()

        private lateinit var dec: MediaCodec
        @Volatile
        private var enc: MediaCodec? = null
        private var dpy = EGL14.EGL_NO_DISPLAY
        private var surf = EGL14.EGL_NO_SURFACE
        private lateinit var oes: Prog
        private lateinit var tex: Prog
        private val stM = FloatArray(16)
        private val rect = FloatArray(4)
        private var uploaded: Bitmap? = null
        private var lastTs = -1L
        private var lastPresNs = 0L

        init {
            glHandler.post {
                guard {
                    dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                    check(dpy != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay" }
                    val v = IntArray(2)
                    check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "eglInitialize" }
                    cleanup += { EGL14.eglTerminate(dpy) }

                    val eglCfg = arrayOfNulls<EGLConfig>(1)
                    val n = IntArray(1)
                    EGL14.eglChooseConfig(
                        dpy,
                        intArrayOf(
                            EGL14.EGL_RED_SIZE, 8,
                            EGL14.EGL_GREEN_SIZE, 8,
                            EGL14.EGL_BLUE_SIZE, 8,
                            EGL14.EGL_ALPHA_SIZE, 8,
                            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                            EGL_RECORDABLE_ANDROID, 1,
                            EGL14.EGL_NONE
                        ),
                        0, eglCfg, 0, 1, n, 0
                    )
                    check(n[0] > 0 && eglCfg[0] != null) { "No recordable EGL config" }
                    val ctx = EGL14.eglCreateContext(
                        dpy, eglCfg[0], EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
                    )
                    check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
                    cleanup += { EGL14.eglDestroyContext(dpy, ctx) }

                    val encoder = MediaCodec.createEncoderByType(MIME)
                    cleanup += { encoder.release() }
                    val caps = encoder.codecInfo.getCapabilitiesForType(MIME)
                    encoder.setCallback(this, codecHandler)
                    encoder.configure(
                        MediaFormat.createVideoFormat(MIME, width, height).apply {
                            setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatSurface)
                            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 30)
                            val profile = CodecProfileLevel.AVCProfileConstrainedBaseline
                                .takeIf { p -> caps.profileLevels.any { it.profile == p } }
                                ?: CodecProfileLevel.AVCProfileBaseline
                            setInteger(MediaFormat.KEY_PROFILE, profile)
                            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                            setInteger(MediaFormat.KEY_LATENCY, 1)
                            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                            if (caps.encoderCapabilities?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                                setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CBR)
                            }
                        },
                        null, null, MediaCodec.CONFIGURE_FLAG_ENCODE
                    )
                    val encIn = encoder.createInputSurface()
                    cleanup += { encIn.release() }
                    surf = EGL14.eglCreateWindowSurface(dpy, eglCfg[0], encIn, intArrayOf(EGL14.EGL_NONE), 0)
                    check(surf != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
                    cleanup += { EGL14.eglDestroySurface(dpy, surf) }
                    check(EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) { "eglMakeCurrent" }
                    cleanup += { EGL14.eglReleaseThread() }

                    val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
                    oes = linkProg(vs, "#extension GL_OES_EGL_image_external : require\n" + fragShader("samplerExternalOES"))
                    tex = linkProg(vs, fragShader("sampler2D"))
                    val ids = IntArray(2)
                    GLES20.glGenTextures(2, ids, 0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[1])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, QUAD)
                    GLES20.glEnableVertexAttribArray(0)
                    GLES20.glViewport(0, 0, width, height)
                    GLES20.glEnable(GLES20.GL_BLEND)
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

                    val st = SurfaceTexture(ids[0])
                    cleanup += { st.release() }
                    st.setDefaultBufferSize(width, height)
                    st.setOnFrameAvailableListener(this, glHandler)
                    val decOut = Surface(st)
                    cleanup += { decOut.release() }

                    dec = MediaCodec.createDecoderByType(MIME)
                    cleanup += { dec.release() }
                    dec.setCallback(this, codecHandler)
                    dec.configure(
                        MediaFormat.createVideoFormat(MIME, width, height).apply {
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, width * height * 3 / 2)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        },
                        decOut, null, 0
                    )
                    encoder.start()
                    dec.start()
                    enc = encoder
                }
            }
        }

        fun input(msg: ByteArray, offset: Int, len: Int, ptsUs: Long, isKey: Boolean) = guard {
            if (isKey) {
                enc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            }
            val copy = ByteBuffer.allocate(len).apply {
                put(msg, offset, len)
                flip()
            }
            synchronized(pending) {
                if (done.get()) return@synchronized
                val idx = if (pending.isEmpty()) freeInputs.removeFirstOrNull() else null
                if (idx != null) {
                    feedDecoder(idx, copy, ptsUs, 0)
                } else {
                    if (pending.size >= 48) pending.removeFirst()
                    pending.addLast(Au(copy, ptsUs, 0))
                }
            }
        }

        /** Force le ré-encodage de la dernière image avec la phase de clignotement actuelle. */
        fun redraw() {
            glHandler.post {
                guard {
                    if (lastTs >= 0) drawFrame(lastPresNs + 1_000_000L)
                }
            }
        }

        fun stop() {
            if (!done.compareAndSet(false, true)) return
            glHandler.post {
                synchronized(pending) { pending.clear(); freeInputs.clear() }
                synchronized(outLock) {}
                cleanup.asReversed().forEach { runCatching(it) }
                codecThread.quitSafely()
                glThread.quitSafely()
            }
        }

        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = guard {
            if (codec !== dec) return@guard
            synchronized(pending) {
                if (done.get()) return@synchronized
                val au = pending.removeFirstOrNull()
                if (au == null) freeInputs.addLast(index)
                else feedDecoder(index, au.data, au.pts, au.flags)
            }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guard {
            if (codec === dec) {
                codec.releaseOutputBuffer(index, true)
                return@guard
            }
            synchronized(outLock) {
                if (done.get()) return@synchronized
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val bytes = ByteArray(info.size)
                        buf.get(bytes)
                        val isCfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        onEncoded(bytes, info.presentationTimeUs, isCfg)
                    }
                }
                codec.releaseOutputBuffer(index, false)
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail(e)
        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = Unit

        override fun onFrameAvailable(st: SurfaceTexture) = guard {
            st.updateTexImage()
            val ts = st.timestamp
            if (ts == lastTs) return@guard
            lastTs = ts
            st.getTransformMatrix(stM)
            drawFrame(ts)
        }

        private fun drawFrame(presNs: Long) {
            oes.draw(stM, FULL)
            val bmp = bannerProvider()
            if (bmp != null) {
                if (bmp !== uploaded) {
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                    uploaded = bmp
                }
                val s = minOf(1f, vw.toFloat() / bmp.width, vh.toFloat() / bmp.height)
                val bw = bmp.width * s
                val bh = bmp.height * s
                val left = vx + (vw - bw) * 0.5f
                val top = vy + vh * 0.025f
                rect[0] = left / width * 2f - 1f
                rect[1] = 1f - (top + bh) / height * 2f
                rect[2] = (left + bw) / width * 2f - 1f
                rect[3] = 1f - top / height * 2f
                tex.draw(FLIP, rect)
            }
            EGLExt.eglPresentationTimeANDROID(dpy, surf, presNs)
            EGL14.eglSwapBuffers(dpy, surf)
            lastPresNs = presNs
        }

        private fun feedDecoder(index: Int, data: ByteBuffer, ptsUs: Long, flags: Int) {
            val n = data.remaining()
            dec.getInputBuffer(index)?.apply {
                clear()
                put(data)
            }
            dec.queueInputBuffer(index, 0, n, ptsUs, flags)
        }

        private fun compileShader(type: Int, src: String): Int =
            GLES20.glCreateShader(type).also {
                GLES20.glShaderSource(it, src)
                GLES20.glCompileShader(it)
            }

        private fun linkProg(vs: Int, fsSrc: String): Prog {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, vs)
            GLES20.glAttachShader(p, compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc))
            GLES20.glBindAttribLocation(p, 0, "aPos")
            GLES20.glLinkProgram(p)
            val status = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { GLES20.glGetProgramInfoLog(p) }
            return Prog(p)
        }

        private inline fun guard(block: () -> Unit) {
            if (done.get()) return
            try {
                block()
            } catch (t: Throwable) {
                fail(t)
            }
        }

        private fun fail(t: Throwable) {
            if (!done.compareAndSet(false, true)) return
            glHandler.post {
                synchronized(pending) { pending.clear(); freeInputs.clear() }
                synchronized(outLock) {}
                cleanup.asReversed().forEach { runCatching(it) }
                codecThread.quitSafely()
                glThread.quitSafely()
            }
            onFailed(t)
        }
    }

    companion object {
        private const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERTEX_SHADER = """
            uniform mat4 uTex;
            uniform vec4 uRect;
            attribute vec2 aPos;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(mix(uRect.xy, uRect.zw, aPos), 0.0, 1.0);
                vTex = (uTex * vec4(aPos, 0.0, 1.0)).xy;
            }
        """
        private val FULL = floatArrayOf(-1f, -1f, 1f, 1f)
        private val FLIP = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        private val QUAD = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)).apply { flip() }

        private fun fragShader(sampler: String) =
            "precision mediump float; uniform $sampler uS; varying vec2 vTex; void main() { gl_FragColor = texture2D(uS, vTex); }"
    }
}
