package com.aaproxy.ev.core;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Security;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.Test;

/** Relais complet entre une fausse voiture et un faux Android Auto, avec le TLS d'Android (Conscrypt). */
public class RelayTest {
    static byte[] model;

    @BeforeClass public static void setUp() throws Exception {
        Security.insertProviderAt(org.conscrypt.Conscrypt.newProvider(), 1);
        model = Files.readAllBytes(Path.of(System.getProperty("model")));
    }

    static byte[] pem(String n) throws Exception {
        return Files.readAllBytes(Path.of(System.getProperty("certs"), n));
    }

    static byte[] msg(int id, byte[] body) {
        byte[] m = new byte[body.length + 2];
        m[0] = (byte) (id >> 8);
        m[1] = (byte) id;
        System.arraycopy(body, 0, m, 2, body.length);
        return m;
    }

    static byte[] body(byte[] m) { return Arrays.copyOfRange(m, 2, m.length); }

    static byte[] sensor(int type) { return new Proto.Writer().varint(1, type).done(); }

    static byte[] discovery(boolean fuel, int padding) {
        Proto.Writer s = new Proto.Writer().bytes(1, sensor(1)).bytes(1, sensor(13));
        if (fuel) s.bytes(1, sensor(6));
        s.varint(3, 1);
        return new Proto.Writer()
                .bytes(1, new Proto.Writer().varint(1, 3).bytes(3, new byte[] {8, 3}).done())
                .bytes(1, new Proto.Writer().varint(1, 5).bytes(2, s.done()).done())
                .bytes(1, new Proto.Writer().varint(1, 9).bytes(14, new byte[0]).done())
                .bytes(14, new byte[padding])
                .varint(6, 1).done();
    }

    /** Une extrémité (voiture = client TLS, téléphone = serveur TLS). */
    static final class End {
        final Socket s;
        final Frame.Reader r;
        final Tls tls;

        End(Socket s, boolean client) throws Exception {
            this.s = s;
            s.setSoTimeout(10_000);
            r = new Frame.Reader(s.getInputStream());
            String k = client ? "hu" : "md";
            tls = new Tls(Tls.context(pem(k + "_cert.pem"), pem(k + "_key.pem")), client);
        }

        void plain(int id, byte[] b) throws Exception {
            s.getOutputStream().write(new Frame(0, 3, 0, msg(id, b)).encode());
        }

        void enc(int ch, int flags, int total, byte[] p) throws Exception {
            s.getOutputStream().write(new Frame(ch, flags | 8, total, tls.encrypt(p)).encode());
        }

        Frame read() throws Exception {
            Frame f = r.read();
            return f.encrypted() ? new Frame(f.channel, f.flags, f.total, tls.decrypt(f.payload)) : f;
        }

        void handshake(boolean client) throws Exception {
            tls.begin();
            byte[] out = client ? tls.handshake(new byte[0]) : new byte[0];
            while (true) {
                if (out.length > 0) plain(3, out);
                if (!tls.handshaking()) return;
                out = tls.handshake(body(r.read().payload));
            }
        }
    }

    End car, phone;
    Relay relay;
    Battery battery;
    Socket relayCar;

    void start(Battery b, int padding, boolean fuel) throws Exception {
        battery = b;
        try (ServerSocket carSrv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket aaSrv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            car = new End(new Socket(carSrv.getInetAddress(), carSrv.getLocalPort()), true);
            relayCar = carSrv.accept();
            Relay.Keys keys = new Relay.Keys(pem("md_cert.pem"), pem("md_key.pem"), pem("hu_cert.pem"), pem("hu_key.pem"));
            relay = new Relay(new Relay.Link(relayCar.getInputStream(), relayCar.getOutputStream(), relayCar), n -> new Socket(aaSrv.getInetAddress(), aaSrv.getLocalPort()), keys, b, model, System.out::println);
            Thread t = new Thread(() -> {
                try { relay.run(); } catch (Exception e) { System.out.println("fin : " + e.getMessage()); }
            });
            t.setDaemon(true);
            t.start();
            // Reste d'une session précédente : la voiture doit être invitée à recommencer.
            car.s.getOutputStream().write(new Frame(3, 11, 0, new byte[50]).encode());
            assertEquals(15, Frame.messageId(car.read().payload));
            car.plain(1, new byte[] {0, 1, 0, 6});
            phone = new End(aaSrv.accept(), false);
        }
        assertEquals(1, Frame.messageId(phone.read().payload));
        phone.plain(2, new byte[] {0, 1, 0, 6, 0, 0});
        phone.handshake(false);
        assertEquals(2, Frame.messageId(car.read().payload));
        car.handshake(true);
        car.plain(4, new byte[] {8, 0});
        assertEquals(4, Frame.messageId(phone.read().payload));
        phone.enc(0, 3, 0, msg(5, new byte[0]));
        assertEquals(5, Frame.messageId(car.read().payload));

        byte[] sdr = msg(6, discovery(fuel, padding));
        int cut = Math.min(sdr.length, 15000);
        if (cut == sdr.length) car.enc(0, 3, 0, sdr);
        else {
            car.enc(0, 1, sdr.length, Arrays.copyOf(sdr, cut));
            car.enc(0, 2, 0, Arrays.copyOfRange(sdr, cut, sdr.length));
        }
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        Frame f;
        int total = 0;
        do {
            f = phone.read();
            if (f.total > 0) total = f.total;
            got.write(f.payload);
        } while (!f.last());
        byte[] m = got.toByteArray();
        if (total > 0) assertEquals(total, m.length);
        assertEquals(6, Frame.messageId(m));
        checkDiscovery(body(m), fuel, padding);
    }

    static void checkDiscovery(byte[] b, boolean fuel, int padding) {
        List<Proto.Field> top = Proto.parse(b);
        assertEquals("service Wi-Fi retiré, reste intact", 4, top.size());
        assertEquals(padding, top.get(2).bytes.length);
        List<Proto.Field> svc = Proto.parse(top.get(1).bytes);
        assertEquals(5, svc.get(0).varint);
        List<Long> sensors = new java.util.ArrayList<>(), fuels = new java.util.ArrayList<>(), plugs = new java.util.ArrayList<>();
        for (Proto.Field x : Proto.parse(svc.get(1).bytes)) {
            if (x.num == 1) sensors.add(Ev.varint(x.bytes, 1));
            if (x.num == 3) fuels.add(x.varint);
            if (x.num == 4) plugs.add(x.varint);
        }
        assertEquals(fuel ? List.of(1L, 13L, 6L, 23L) : List.of(1L, 13L, 23L), sensors);
        assertEquals(List.of(10L), fuels);
        assertEquals(List.of(2L, 5L), plugs);
    }

    static final Vehicle EV = new Vehicle(46300, 100, 185, 1560);

    static byte[] request(int type) { return new Proto.Writer().varint(1, type).varint(2, 0).done(); }

    void expectBattery(long wh, long capacity) throws Exception {
        Frame f = phone.read();
        assertEquals(5, f.channel);
        assertEquals(0x8003, Frame.messageId(f.payload));
        byte[] u1 = Proto.parse(Proto.parse(body(f.payload)).get(0).bytes).get(0).bytes;
        for (Proto.Field x : Proto.parse(u1)) {
            if (x.num == 3) assertEquals(wh, Ev.varint(x.bytes, 1));
            if (x.num == 4) assertEquals(capacity, Ev.varint(x.bytes, 1));
        }
    }

    @After public void stop() throws Exception {
        if (relay != null) relay.close();
    }

    @Test(timeout = 30_000) public void obdLevelReachesPhone() throws Exception {
        start(new Battery(EV, true, -1), 10, false);
        phone.enc(5, 3, 0, msg(0x8001, request(13)));
        assertEquals("autres capteurs : transmis à la voiture", 0x8001, Frame.messageId(car.read().payload));
        phone.enc(5, 3, 0, msg(0x8001, request(23)));
        Frame ok = phone.read();
        assertEquals(0x8002, Frame.messageId(ok.payload));
        assertEquals(0, Ev.varint(body(ok.payload), 1));
        battery.setObd(50);
        expectBattery(23150, 46300);
        battery.setObd(49);
        expectBattery(22687, 46300);
        battery.setSoh(90); // même niveau : la nouvelle capacité doit partir quand même
        expectBattery(20418, 41670);
    }

    @Test(timeout = 30_000) public void carFuelSensorIsUsedWithoutObd() throws Exception {
        start(new Battery(EV, false, -1), 10, true);
        phone.enc(5, 3, 0, msg(0x8001, request(23)));
        Frame r = car.read();
        assertEquals(0x8001, Frame.messageId(r.payload));
        assertEquals(6, Ev.varint(body(r.payload), 1));
        car.enc(5, 3, 0, msg(0x8003, new Proto.Writer().bytes(6, new Proto.Writer().varint(1, 80).done()).done()));
        assertEquals(0x8003, Frame.messageId(phone.read().payload));
        expectBattery(37040, 46300);
    }

    @Test(timeout = 30_000) public void bigDiscoveryAndVideoSurvive() throws Exception {
        start(new Battery(EV, false, 60), 20000, false);
        byte[] video = new byte[16384];
        new Random(1).nextBytes(video);
        Thread w = new Thread(() -> {
            try { for (int i = 0; i < 500; i++) phone.enc(3, i % 2 == 0 ? 1 : 2, 32768, video); }
            catch (Exception e) { throw new RuntimeException(e); }
        });
        w.start();
        for (int i = 0; i < 500; i++) {
            Frame f = car.read();
            assertEquals(3, f.channel);
            assertEquals(i % 2 == 0 ? 32768 : 0, f.total);
            assertArrayEquals(video, f.payload);
        }
        phone.enc(5, 3, 0, msg(0x8001, request(23)));
        assertEquals(0x8002, Frame.messageId(phone.read().payload));
        expectBattery(27780, 46300);
    }

    /** L'aperçu du téléphone, à travers le relais, face à un faux Android Auto. */
    @Test(timeout = 30_000) public void previewShowsVideoAndGetsEvProfile() throws Exception {
        java.util.concurrent.BlockingQueue<byte[]> frames = new java.util.concurrent.LinkedBlockingQueue<>();
        PreviewCar preview;
        Relay.Keys keys = new Relay.Keys(pem("md_cert.pem"), pem("md_key.pem"), pem("hu_cert.pem"), pem("hu_key.pem"));
        try (ServerSocket carSrv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket aaSrv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Socket p = new Socket(carSrv.getInetAddress(), carSrv.getLocalPort());
            Socket c = carSrv.accept();
            relay = new Relay(new Relay.Link(c.getInputStream(), c.getOutputStream(), c), n -> new Socket(aaSrv.getInetAddress(), aaSrv.getLocalPort()), keys, new Battery(EV, false, 60), model, System.out::println);
            preview = new PreviewCar(new Relay.Link(p.getInputStream(), p.getOutputStream(), p), keys,
                    (d, config, ts) -> frames.add(d));
            Thread t1 = new Thread(() -> { try { relay.run(); } catch (Exception ignored) { } });
            Thread t2 = new Thread(() -> { try { preview.run(); } catch (Exception ignored) { } });
            t1.setDaemon(true); t2.setDaemon(true);
            t1.start(); t2.start();
            phone = new End(aaSrv.accept(), false);
        }
        assertEquals(1, Frame.messageId(phone.read().payload));
        phone.plain(2, new byte[] {0, 1, 0, 6, 0, 0});
        phone.handshake(false);
        assertEquals(4, Frame.messageId(phone.read().payload));
        phone.enc(0, 3, 0, msg(5, new byte[0]));
        Frame sdr = phone.read();
        assertEquals(6, Frame.messageId(sdr.payload));
        byte[] sensors = Proto.parse(Proto.parse(body(sdr.payload)).get(0).bytes).get(1).bytes;
        assertTrue("électrique", Proto.parse(sensors).stream().anyMatch(x -> x.num == 3 && x.varint == 10));

        phone.enc(2, 7, 0, msg(7, new Proto.Writer().varint(1, 0).varint(2, 2).done()));
        Frame open = phone.read();
        assertEquals(2, open.channel);
        assertEquals(8, Frame.messageId(open.payload));
        phone.enc(2, 3, 0, msg(0x8000, new Proto.Writer().varint(1, 3).done()));
        assertEquals(0x8003, Frame.messageId(phone.read().payload));
        assertEquals(0x8008, Frame.messageId(phone.read().payload));
        phone.enc(2, 3, 0, msg(0x8001, new Proto.Writer().varint(1, 7).varint(2, 0).done()));
        byte[] pic = new byte[20000];
        new Random(2).nextBytes(pic);
        byte[] data = new byte[10 + pic.length];
        System.arraycopy(pic, 0, data, 10, pic.length);
        phone.enc(2, 1, data.length, Arrays.copyOf(data, 16000));
        phone.enc(2, 2, 0, Arrays.copyOfRange(data, 16000, data.length));
        assertArrayEquals(pic, frames.take());
        Frame ack = phone.read();
        assertEquals(0x8004, Frame.messageId(ack.payload));
        assertEquals(7, Ev.varint(body(ack.payload), 1));

        phone.enc(3, 7, 0, msg(7, new Proto.Writer().varint(1, 0).varint(2, 3).done()));
        phone.read();
        preview.touch(PreviewCar.DOWN, 100, 200);
        Frame touch = phone.read();
        assertEquals(3, touch.channel);
        assertEquals(0x8001, Frame.messageId(touch.payload));

        phone.enc(1, 3, 0, msg(0x8001, request(23)));
        assertEquals(0x8002, Frame.messageId(phone.read().payload));
        assertEquals(0x8003, Frame.messageId(phone.read().payload));
    }

    @Test(timeout = 10_000) public void frozenServerIsRetried() throws Exception {
        int old = Relay.phoneReplyTimeoutMs;
        Relay.phoneReplyTimeoutMs = 200;
        List<Integer> attempts = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (ServerSocket carSrv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket frozen = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
             ServerSocket good = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Socket c = new Socket(carSrv.getInetAddress(), carSrv.getLocalPort());
            Socket rc = carSrv.accept();
            relay = new Relay(new Relay.Link(rc.getInputStream(), rc.getOutputStream(), rc), n -> {
                attempts.add(n);
                return new Socket(InetAddress.getLoopbackAddress(), (n == 0 ? frozen : good).getLocalPort());
            }, new Relay.Keys(pem("md_cert.pem"), pem("md_key.pem"), pem("hu_cert.pem"), pem("hu_key.pem")),
                    new Battery(EV, false, -1), model, System.out::println);
            Thread t = new Thread(() -> { try { relay.run(); } catch (Exception ignored) { } });
            t.setDaemon(true);
            t.start();
            End car = new End(c, true);
            car.plain(1, new byte[] {0, 1, 0, 6});
            End aa = new End(good.accept(), false);
            assertEquals(1, Frame.messageId(aa.read().payload));
            aa.plain(2, new byte[6]);
            assertEquals(2, Frame.messageId(car.read().payload));
            assertEquals(List.of(0, 1), attempts);
        } finally {
            Relay.phoneReplyTimeoutMs = old;
        }
    }

    @Test public void serverDetection() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) { // toutes interfaces, comme Android Auto
            port = s.getLocalPort();
            assertTrue(AaMenu.listening(port));
            // Fermée d'abord côté serveur : sa connexion reste en TIME_WAIT.
            Socket c = new Socket("127.0.0.1", port);
            s.accept().close();
            c.close();
        }
        assertFalse(AaMenu.listening(port));
    }

    @Test public void menuLabels() {
        assertEquals(AaMenu.Item.START, AaMenu.classify("Démarrer le serveur de l’unité principale", null, null));
        assertEquals(AaMenu.Item.STOP, AaMenu.classify("Arrêter le serveur de l'unité principale", null, null));
        assertEquals(AaMenu.Item.START, AaMenu.classify("Start head unit server", null, null));
        assertEquals(AaMenu.Item.STOP, AaMenu.classify("Stop head unit server", null, null));
        assertEquals(AaMenu.Item.OVERFLOW, AaMenu.classify(null, "Plus d’options", "android.widget.ImageView"));
        assertEquals(AaMenu.Item.OTHER, AaMenu.classify("Paramètres pour les développeurs", null, null));
    }

    @Test public void batteryPriorities() {
        Battery b = new Battery(EV, true, 40);
        assertEquals(40, b.percent(), 0);
        b.setCar(50);
        assertEquals(50, b.percent(), 0);
        b.setObd(60);
        assertEquals(60, b.percent(), 0);
        assertEquals(-1, new Battery(EV, false, -1).percent(), 0);
    }

    @Test public void legacyCipherIsOffered() throws Exception {
        Tls t = new Tls(Tls.context(pem("md_cert.pem"), pem("md_key.pem")), true);
        t.begin();
        byte[] hello = t.handshake(new byte[0]);
        boolean found = false;
        for (int i = 0; i + 1 < hello.length; i++) found |= hello[i] == 0 && hello[i + 1] == 0x2f;
        assertTrue("TLS_RSA_WITH_AES_128_CBC_SHA", found);
    }

    private static byte[] at(byte[] msg, int... path) {
        for (int n : path) {
            byte[] next = null;
            for (Proto.Field f : Proto.parse(msg)) if (f.num == n && next == null) next = f.wire == 5 ? f.raw : f.bytes;
            assertNotNull("champ " + n, next);
            msg = next;
        }
        return msg;
    }

    private static float f32(byte[] msg, int... path) {
        byte[] raw = at(msg, path);
        return java.nio.ByteBuffer.wrap(raw, 1, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat();
    }

    /** Mêmes valeurs que la calibration ë-C4 de proxy_launcher. */
    @Test public void vehicleReplacesTemplateTruck() {
        byte[] m = Ev.energyModel(model, 80, new Vehicle(40000, 95, 185, 1560), -5);
        assertEquals(1560, Ev.varint(at(m, 23, 1, 2), 1));
        assertEquals(30400, Ev.varint(at(m, 23, 1, 3), 1));
        assertEquals(38000, Ev.varint(at(m, 23, 1, 4), 1));
        assertEquals(1.225f, f32(m, 23, 1, 6), 0);
        assertEquals(-5f, f32(m, 23, 1, 7), 0);
        assertEquals(253.08f, f32(m, 23, 2, 1, 1), 0.01f);
        assertEquals(2.25f, f32(m, 23, 2, 2, 1), 0);
        assertEquals(0.321f, f32(m, 23, 2, 3, 1), 0.001f);
        for (int n : new int[] {3, 4, 5, 8, 9}) assertArrayEquals(at(model, 23, n), at(m, 23, n));
    }

    @Test public void outsideTemperature() {
        Battery b = new Battery(EV, true, -1);
        assertEquals(20, b.temperature(), 0);
        b.setPackTemp(12);
        assertEquals(12, b.temperature(), 0);
        b.setOutsideTemp(Ev.outsideTemp(
                new Proto.Writer().bytes(11, new Proto.Writer().varint(1, -3500).done()).done()));
        assertEquals(-3.5f, b.temperature(), 0);
        b.setOutsideTemp(Ev.outsideTemp(new byte[0]));
        assertEquals(-3.5f, b.temperature(), 0);
    }

    @Test public void obdHealthAndTemperature() {
        assertEquals(94.8125, Elm327.parseSoh("62D8600005ED\r"), 0);
        assertEquals(95.0, Elm327.parseSoh("62 D8 60 05 F0\r"), 0);
        assertEquals(-1, Elm327.parseSoh("NO DATA"), 0);
        assertEquals(25, Elm327.parseTemp("62D8EF41\r"), 0);
        assertTrue(Float.isNaN(Elm327.parseTemp("7F2231")));
    }

    @Test public void obdReplies() throws Exception {
        assertEquals(65.0, Elm327.parseSoc("62D4108200\r\r"), 1e-9);
        assertEquals(65.0, Elm327.parseSoc("05 62 D4 10 82 00\r"), 1e-9);
        assertEquals(-1, Elm327.parseSoc("NO DATA\r"), 0);
        assertEquals(-1, Elm327.parseSoc("7F2231\r"), 0);
        assertEquals(-1, Elm327.parseSoc("62D410FFFF"), 0);
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        // Un dongle répond après la commande : le faux flux ne se remplit qu'à l'écriture.
        final ByteArrayInputStream[] rx = {new ByteArrayInputStream(new byte[0])};
        Elm327 e = new Elm327(new java.io.InputStream() {
            @Override public int read() { return rx[0].read(); }
            @Override public int available() { return rx[0].available(); }
        }, new java.io.OutputStream() {
            @Override public void write(int b) {
                sent.write(b);
                if (b == '\r') rx[0] = new ByteArrayInputStream((sent.toString().endsWith("22D410\r") ? "62D4106400\r\r>" : "OK\r\r>").getBytes());
            }
        });
        e.init();
        assertEquals(50.0, e.readSoc(), 1e-9);
        assertTrue(sent.toString().contains("ATSH6B4\r"));
    }
}
