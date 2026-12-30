package com.aaproxy.ev.core

import com.aaproxy.ev.video.H264Util
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NavMonitorTest {

    private fun navNotification(
        maneuver: Int,
        instruction: String,
        destAddress: String,
        withChargerDetails: Boolean,
        connectors: Int = 6,
        available: Int = 4,
        maxKw: Int = 150
    ): ByteArray {
        val man = Proto.Writer().varint(1, maneuver.toLong()).done()
        val cue = Proto.Writer().bytes(1, instruction.toByteArray(StandardCharsets.UTF_8)).done()
        val step = Proto.Writer().bytes(1, man).bytes(2, cue).done()

        val destWriter = Proto.Writer().bytes(1, destAddress.toByteArray(StandardCharsets.UTF_8))
        if (withChargerDetails) {
            val cs = Proto.Writer()
                .varint(1, connectors.toLong())
                .varint(2, available.toLong())
                .varint(3, maxKw.toLong())
                .done()
            destWriter.bytes(2, cs)
        }
        val body = Proto.Writer().bytes(1, step).bytes(2, destWriter.done()).done()
        return Relay.message(NavMonitor.MSG_NAV_NOTIFICATION, body)
    }

    private fun navDistance(stepMeters: Int?, stepDisplay: String?, stepUnit: Int, destMeters: Int? = null): ByteArray {
        val root = Proto.Writer()
        if (stepMeters != null) {
            val d = Proto.Writer().varint(1, stepMeters.toLong())
            if (stepDisplay != null) d.bytes(2, stepDisplay.toByteArray(StandardCharsets.UTF_8))
            d.varint(3, stepUnit.toLong())
            root.bytes(1, Proto.Writer().bytes(1, d.done()).done())
        }
        if (destMeters != null) {
            val d = Proto.Writer().varint(1, destMeters.toLong()).varint(3, 1).done()
            root.bytes(2, Proto.Writer().bytes(1, d).done())
        }
        return Relay.message(NavMonitor.MSG_NEXT_TURN_DISTANCE, root.done())
    }

    @Test
    fun chargingExitLifecyclePreExitToExitNowAndClear() {
        val alerts = mutableListOf<NavMonitor.ExitAlert>()
        val mon = NavMonitor { alerts.add(it) }

        // 1. Annonce d'une borne Ionity avec sortie à droite
        mon.onMessage(
            navNotification(
                maneuver = NavMonitor.MANEUVER_OFF_RAMP_NORMAL_RIGHT,
                instruction = "Prendre la sortie Aire de Beaune",
                destAddress = "Ionity Aire de Beaune-Tailly",
                withChargerDetails = true,
                connectors = 6,
                available = 4,
                maxKw = 350
            )
        )
        assertTrue("Pas d'alerte sans distance", alerts.isEmpty())

        // 2. Encore à 5 km -> pas d'alerte
        mon.onMessage(navDistance(5000, "5.0", 3))
        assertTrue(alerts.isEmpty())

        // 3. À 1,8 km -> PRE_EXIT
        mon.onMessage(navDistance(18, "1.8", 3))
        assertEquals(1, alerts.size)
        val pre = alerts[0]
        assertEquals(NavMonitor.Urgency.PRE_EXIT, pre.urgency)
        assertEquals(NavMonitor.Side.RIGHT, pre.side)
        assertEquals(1800, pre.distanceMeters)
        assertEquals("Ionity Aire de Beaune-Tailly", pre.stationName)
        assertEquals(350, pre.maxPowerKw)
        assertEquals(4, pre.availableCount)
        assertEquals(6, pre.connectorCount)

        // 4. À 400 m -> EXIT_NOW
        mon.onMessage(navDistance(400, "400", 1))
        assertEquals(2, alerts.size)
        assertEquals(NavMonitor.Urgency.EXIT_NOW, alerts[1].urgency)
        assertEquals(400, alerts[1].distanceMeters)

        // 5. Navigation inactive (0x8003 state=2) -> efface l'alerte
        mon.onMessage(Relay.message(NavMonitor.MSG_NAV_STATE, Proto.Writer().varint(1, 2).done()))
        assertEquals(3, alerts.size)
        assertFalse(alerts[2].isActive())
    }

    @Test
    fun nonChargerExitDoesNotTriggerAlert() {
        val alerts = mutableListOf<NavMonitor.ExitAlert>()
        val mon = NavMonitor { alerts.add(it) }

        mon.onMessage(
            navNotification(
                maneuver = NavMonitor.MANEUVER_OFF_RAMP_NORMAL_RIGHT,
                instruction = "Prendre la sortie Lyon Centre",
                destAddress = "Place Bellecour, Lyon",
                withChargerDetails = false
            )
        )
        mon.onMessage(navDistance(350, "350", 1))
        assertTrue("Une sortie ordinaire sans borne ne doit pas déclencher l'alerte", alerts.isEmpty())
    }

    @Test
    fun keywordFallbackDetectsFastChargerAndLeftExit() {
        val alerts = mutableListOf<NavMonitor.ExitAlert>()
        val mon = NavMonitor { alerts.add(it) }

        mon.onMessage(
            navNotification(
                maneuver = NavMonitor.MANEUVER_OFF_RAMP_NORMAL_LEFT,
                instruction = "Sortir à gauche",
                destAddress = "Fastned Aire de la Côte d'Or",
                withChargerDetails = false
            )
        )
        mon.onMessage(navDistance(900, "900", 1))
        assertEquals(1, alerts.size)
        assertEquals(NavMonitor.Urgency.PRE_EXIT, alerts[0].urgency)
        assertEquals(NavMonitor.Side.LEFT, alerts[0].side)
    }

    @Test
    fun h264UtilParsesNalsAndGalMessages() {
        val spsPpsIdr = byteArrayOf(
            0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1F,
            0, 0, 0, 1, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
            0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 0x22, 0x11)

        assertTrue(H264Util.hasSps(spsPpsIdr))
        assertTrue(H264Util.hasIdr(spsPpsIdr))
        assertFalse(H264Util.hasSps(pFrame))
        assertFalse(H264Util.hasIdr(pFrame))

        val pts = 123_456_789L
        val mediaMsg = H264Util.buildMediaDataMessage(pts, spsPpsIdr)
        assertEquals(0, Frame.messageId(mediaMsg))
        assertEquals(pts, H264Util.readTimestampUs(mediaMsg))
        assertTrue(H264Util.hasIdr(mediaMsg, 10))

        val startMsg = Relay.message(
            H264Util.MSG_START,
            Proto.Writer().varint(1, 7).varint(2, 1).done()
        )
        val (sid, cfgIdx) = H264Util.parseMediaStart(startMsg)
        assertEquals(7L, sid)
        assertEquals(1, cfgIdx)

        val ack = H264Util.buildMediaAckMessage(7L, 1)
        assertEquals(H264Util.MSG_ACK, Frame.messageId(ack))
        assertEquals(7L, Ev.varint(Relay.body(ack), 1))

        val focus = H264Util.buildVideoFocusNotification(H264Util.VIDEO_FOCUS_PROJECTED, true)
        assertEquals(H264Util.MSG_VIDEO_FOCUS_NOTIF, Frame.messageId(focus))
        assertEquals(1L, Ev.varint(Relay.body(focus), 1))
        assertEquals(1L, Ev.varint(Relay.body(focus), 2))
    }

    @Test
    fun discoveryInjectsSyntheticNavAndExtractsVideoConfigs() {
        val sensors = Proto.Writer().bytes(1, Proto.Writer().varint(1, 1).done()).done()
        val cfg720 = Proto.Writer().varint(1, 2).varint(2, 2).varint(3, 0).varint(4, 0).done()
        val cfg480 = Proto.Writer().varint(1, 1).varint(2, 1).varint(3, 16).varint(4, 8).done()
        val videoSvc = Proto.Writer().varint(1, 3).bytes(4, cfg720).bytes(4, cfg480).done()
        val raw = Proto.Writer()
            .bytes(1, Proto.Writer().varint(1, 1).bytes(2, sensors).done())
            .bytes(1, Proto.Writer().varint(1, 2).bytes(3, videoSvc).done())
            .done()

        val patched = Ev.patchDiscovery(raw, true)
        assertTrue("Canal nav synthétique injecté", patched.syntheticNav)
        assertTrue("Canal nav alloué > 0", patched.navChannel >= 3)
        assertEquals(2, patched.videoChannel)
        assertEquals(2, patched.videoConfigs.size)
        assertEquals(1280, patched.videoConfigs[0].width)
        assertEquals(720, patched.videoConfigs[0].height)
        assertEquals(30, patched.videoConfigs[0].fps)
        assertEquals(800, patched.videoConfigs[1].width)
        assertEquals(480, patched.videoConfigs[1].height)
        assertEquals(60, patched.videoConfigs[1].fps)
        assertEquals(16, patched.videoConfigs[1].marginWidth)

        // Si la voiture a déjà un canal NavigationStatus (field 8), ne pas en injecter un second.
        val nativeNav = Proto.Writer().varint(1, 500).varint(2, 2).done()
        val rawWithNav = Proto.Writer()
            .bytes(1, Proto.Writer().varint(1, 1).bytes(2, sensors).done())
            .bytes(1, Proto.Writer().varint(1, 2).bytes(3, videoSvc).done())
            .bytes(1, Proto.Writer().varint(1, 6).bytes(8, nativeNav).done())
            .done()
        val patchedNative = Ev.patchDiscovery(rawWithNav, true)
        assertFalse(patchedNative.syntheticNav)
        assertEquals(6, patchedNative.navChannel)
    }

    @Test
    fun relaySyntheticNavChannelAndVideoFilterEndToEnd() {
        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1)
        }
        val model = Files.readAllBytes(Path.of(System.getProperty("model")))
        val keys = Relay.Keys(
            RelayTest.pem("md_cert.pem"),
            RelayTest.pem("md_key.pem"),
            RelayTest.pem("hu_cert.pem"),
            RelayTest.pem("hu_key.pem")
        )
        val receivedAlerts = CopyOnWriteArrayList<NavMonitor.ExitAlert>()
        val alertLatch = CountDownLatch(1)
        val videoDiscovered = AtomicInteger(-1)
        val filterActive = AtomicBoolean(false)
        val interceptedFrames = AtomicInteger(0)

        val videoFilter = object : Relay.VideoFilter {
            private var toCar: Relay.VideoSink? = null
            override fun onDiscovery(
                videoChannel: Int,
                configs: MutableList<Relay.VideoConfig>,
                toCar: Relay.VideoSink,
                toPhone: Relay.VideoSink
            ) {
                videoDiscovered.set(videoChannel)
                this.toCar = toCar
            }

            override fun wantsPhoneVideo(): Boolean = filterActive.get()

            override fun onPhoneVideoMessage(msg: ByteArray): Boolean {
                if (filterActive.get() && Frame.messageId(msg) == H264Util.MSG_MEDIA_DATA) {
                    interceptedFrames.incrementAndGet()
                    // Réécrit un faux payload marqué pour prouver l'interception
                    toCar?.send(H264Util.buildMediaDataMessage(999L, byteArrayOf(0, 0, 0, 1, 0x65)), false)
                    return true
                }
                return false
            }

            override fun onCarVideoMessage(msg: ByteArray): Boolean = false
            override fun close() {}
        }

        val battery = Battery(Vehicle(40_000, 95.0, 185, 1560), false, 65.0)
        var relay: Relay? = null
        var car: RelayTest.End? = null
        var phone: RelayTest.End? = null
        try {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { carSrv ->
                ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { aaSrv ->
                    car = RelayTest.End(Socket(carSrv.inetAddress, carSrv.localPort), true)
                    val relayCar = carSrv.accept()
                    relay = Relay(
                        Relay.Link(relayCar.getInputStream(), relayCar.getOutputStream(), relayCar),
                        { Socket(aaSrv.inetAddress, aaSrv.localPort) },
                        keys,
                        battery,
                        model,
                        { },
                        { alert ->
                            receivedAlerts.add(alert)
                            if (alert.urgency == NavMonitor.Urgency.EXIT_NOW) alertLatch.countDown()
                        },
                        videoFilter
                    )
                    Thread({ runCatching { relay?.run() } }, "relay-nav-test").apply {
                        isDaemon = true
                        start()
                    }
                    car!!.plain(1, byteArrayOf(0, 1, 0, 6))
                    phone = RelayTest.End(aaSrv.accept(), false)
                }
            }
            assertEquals(1, Frame.messageId(phone!!.read().payload))
            phone!!.plain(2, byteArrayOf(0, 1, 0, 6, 0, 0))
            phone!!.handshake(false)
            assertEquals(2, Frame.messageId(car!!.read().payload))
            car!!.handshake(true)
            car!!.plain(4, byteArrayOf(8, 0))
            assertEquals(4, Frame.messageId(phone!!.read().payload))
            phone!!.enc(0, 3, 0, RelayTest.msg(5, ByteArray(0)))
            assertEquals(5, Frame.messageId(car!!.read().payload))

            // La voiture annonce capteurs (#5) + vidéo (#3) mais PAS de canal navigation.
            val sensors = Proto.Writer().bytes(1, RelayTest.sensor(1)).bytes(1, RelayTest.sensor(13)).done()
            val cfg720 = Proto.Writer().varint(1, 2).varint(2, 2).done()
            val videoSvc = Proto.Writer().varint(1, 3).bytes(4, cfg720).done()
            val sdr = Proto.Writer()
                .bytes(1, Proto.Writer().varint(1, 3).bytes(3, videoSvc).done())
                .bytes(1, Proto.Writer().varint(1, 5).bytes(2, sensors).done())
                .done()
            car!!.enc(0, 3, 0, RelayTest.msg(6, sdr))

            // Le téléphone reçoit le DiscoveryResponse contenant le canal nav synthétique
            val gotSdr = ByteArrayOutputStream()
            var f: Frame
            do {
                f = phone!!.read()
                gotSdr.write(f.payload)
            } while (!f.last())
            val sdrBody = Relay.body(gotSdr.toByteArray())
            assertEquals(3, videoDiscovered.get())

            // Trouve l'ID du canal nav synthétique (field 8 dans Service)
            var navCh = -1
            for (svcField in Proto.parse(sdrBody)) {
                if (svcField.num == 1 && svcField.bytes != null) {
                    var id = -1
                    var hasNav = false
                    for (sf in Proto.parse(svcField.bytes)) {
                        if (sf.num == 1 && sf.wire == 0) id = sf.varint.toInt()
                        if (sf.num == 8) hasNav = true
                    }
                    if (hasNav) navCh = id
                }
            }
            assertTrue("Canal nav synthétique présent dans SDR", navCh >= 1)

            // Le téléphone ouvre le canal nav synthétique (0x0007) -> le relais répond 0x0008(0) + 0x8001
            val openReq = Relay.message(7, Proto.Writer().varint(1, 0).varint(2, navCh.toLong()).done())
            phone!!.enc(navCh, Frame.FIRST or Frame.LAST or Frame.CONTROL, 0, openReq)
            val openResp = phone!!.read()
            assertEquals(navCh, openResp.channel)
            assertEquals(8, Frame.messageId(openResp.payload))
            assertEquals(0L, Ev.varint(Relay.body(openResp.payload), 1))

            val clusterStart = phone!!.read()
            assertEquals(navCh, clusterStart.channel)
            assertEquals(NavMonitor.MSG_CLUSTER_START, Frame.messageId(clusterStart.payload))

            // Le téléphone envoie une alerte de sortie borne à 300 m -> déclenche EXIT_NOW
            phone!!.enc(
                navCh,
                Frame.FIRST or Frame.LAST,
                0,
                navNotification(
                    NavMonitor.MANEUVER_OFF_RAMP_NORMAL_RIGHT,
                    "Prendre la sortie Ionity",
                    "Ionity Aire de Macon",
                    withChargerDetails = true,
                    connectors = 4,
                    available = 3,
                    maxKw = 350
                )
            )
            phone!!.enc(navCh, Frame.FIRST or Frame.LAST, 0, navDistance(300, "300", 1))
            assertTrue("Alerte EXIT_NOW reçue", alertLatch.await(5, TimeUnit.SECONDS))
            val last = receivedAlerts.last()
            assertNotNull(last)
            assertEquals(NavMonitor.Urgency.EXIT_NOW, last.urgency)
            assertEquals("Ionity Aire de Macon", last.stationName)

            // Teste l'interception vidéo sur le canal 3
            filterActive.set(true)
            val origVideo = H264Util.buildMediaDataMessage(42L, byteArrayOf(0, 0, 0, 1, 0x41, 0x01))
            phone!!.enc(3, Frame.FIRST or Frame.LAST, 0, origVideo)
            val carVideo = car!!.read()
            assertEquals(3, carVideo.channel)
            assertEquals(1, interceptedFrames.get())
            assertEquals(999L, H264Util.readTimestampUs(carVideo.payload))
            assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65), carVideo.payload.copyOfRange(10, carVideo.payload.size))
        } finally {
            relay?.close()
            runCatching { car?.s?.close() }
            runCatching { phone?.s?.close() }
        }
    }
}
