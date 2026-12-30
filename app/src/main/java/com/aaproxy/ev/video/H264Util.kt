package com.aaproxy.ev.video

import java.io.ByteArrayOutputStream

/** Pure JVM H.264 Annex-B and GAL video channel message helpers. */
object H264Util {
    const val MSG_MEDIA_DATA = 0x0000
    const val MSG_CODEC_CONFIG = 0x0001
    const val MSG_SETUP = 0x8000
    const val MSG_START = 0x8001
    const val MSG_STOP = 0x8002
    const val MSG_ACK = 0x8004
    const val MSG_VIDEO_FOCUS_REQ = 0x8007
    const val MSG_VIDEO_FOCUS_NOTIF = 0x8008

    const val VIDEO_FOCUS_PROJECTED = 1
    const val VIDEO_FOCUS_NATIVE = 2

    /** Returns true if the Annex-B byte range contains an H.264 IDR slice (NAL unit type 5). */
    @JvmStatic
    fun hasIdr(data: ByteArray, offset: Int = 0): Boolean = hasNalType(data, offset, 5)

    /** Returns true if the Annex-B byte range contains an H.264 SPS (NAL unit type 7). */
    @JvmStatic
    fun hasSps(data: ByteArray, offset: Int = 0): Boolean = hasNalType(data, offset, 7)

    private fun hasNalType(data: ByteArray, offset: Int, targetType: Int): Boolean {
        var i = offset
        val limit = data.size - 3
        while (i < limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val nalStart = when {
                    data[i + 2] == 1.toByte() -> i + 3
                    i + 3 < data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                    else -> -1
                }
                if (nalStart in 0 until data.size) {
                    val nalType = data[nalStart].toInt() and 0x1F
                    if (nalType == targetType) return true
                    i = nalStart + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    @JvmStatic
    fun readTimestampUs(mediaDataMsg: ByteArray): Long {
        if (mediaDataMsg.size < 10) return 0L
        var ts = 0L
        for (i in 2 until 10) {
            ts = (ts shl 8) or (mediaDataMsg[i].toLong() and 0xFFL)
        }
        return ts
    }

    @JvmStatic
    fun buildMediaDataMessage(ptsUs: Long, au: ByteArray): ByteArray {
        val out = ByteArray(10 + au.size)
        out[0] = 0
        out[1] = 0
        for (i in 0 until 8) {
            out[2 + i] = ((ptsUs ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        System.arraycopy(au, 0, out, 10, au.size)
        return out
    }

    @JvmStatic
    fun buildCodecConfigMessage(spsPps: ByteArray): ByteArray {
        val out = ByteArray(2 + spsPps.size)
        out[0] = 0
        out[1] = 1
        System.arraycopy(spsPps, 0, out, 2, spsPps.size)
        return out
    }

    @JvmStatic
    fun buildMediaAckMessage(sessionId: Long, count: Int = 1): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeVarintField(1, sessionId)
            writeVarintField(2, count.toLong())
        }.toByteArray()
        return wrapMessage(MSG_ACK, body)
    }

    @JvmStatic
    fun buildVideoFocusNotification(focusMode: Int, unsolicited: Boolean): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeVarintField(1, focusMode.toLong())
            writeVarintField(2, if (unsolicited) 1L else 0L)
        }.toByteArray()
        return wrapMessage(MSG_VIDEO_FOCUS_NOTIF, body)
    }

    /** Parses 0x8001 MediaStart: returns (sessionId, configIndex). */
    @JvmStatic
    fun parseMediaStart(msg: ByteArray): Pair<Long, Int> {
        var session = 0L
        var configIdx = 0
        var i = 2
        while (i < msg.size) {
            val (tag, next) = readVarint(msg, i)
            if (next < 0) break
            i = next
            val num = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> {
                    val (v, n2) = readVarint(msg, i)
                    if (n2 < 0) break
                    i = n2
                    if (num == 1) session = v
                    else if (num == 2) configIdx = v.toInt()
                }
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val (len, n2) = readVarint(msg, i)
                    if (n2 < 0) break
                    i = n2 + len.toInt()
                }
                else -> break
            }
        }
        return session to configIdx
    }

    private fun wrapMessage(id: Int, body: ByteArray): ByteArray {
        val out = ByteArray(2 + body.size)
        out[0] = ((id ushr 8) and 0xFF).toByte()
        out[1] = (id and 0xFF).toByte()
        System.arraycopy(body, 0, out, 2, body.size)
        return out
    }

    private fun ByteArrayOutputStream.writeVarint(v0: Long) {
        var v = v0
        while ((v and 0x7FL.inv()) != 0L) {
            write(((v and 0x7FL) or 0x80L).toInt())
            v = v ushr 7
        }
        write((v and 0x7FL).toInt())
    }

    private fun ByteArrayOutputStream.writeVarintField(num: Int, v: Long) {
        writeVarint((num shl 3).toLong())
        writeVarint(v)
    }

    private fun readVarint(d: ByteArray, start: Int): Pair<Long, Int> {
        var v = 0L
        var s = 0
        var i = start
        while (i < d.size && s < 64) {
            val b = d[i++].toLong() and 0xFFL
            v = v or ((b and 0x7FL) shl s)
            if ((b and 0x80L) == 0L) return v to i
            s += 7
        }
        return -1L to -1
    }
}
