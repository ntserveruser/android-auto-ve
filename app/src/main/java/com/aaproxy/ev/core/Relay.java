package com.aaproxy.ev.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;

/**
 * Session relayée : voiture (USB) ⇄ ce relais ⇄ Android Auto du téléphone (127.0.0.1:5277).
 * Tout est transmis tel quel, sauf la description de la voiture et ses capteurs (profil VE).
 */
public final class Relay {
    public interface Log { void log(String message); }

    /** Ouvre la liaison vers Android Auto, une fois que la voiture a parlé. */
    public interface PhoneLink {
        /** @param attempt 0, puis plus si le serveur a accepté la connexion précédente sans répondre */
        Socket open(int attempt) throws IOException, InterruptedException;
    }

    public static final class Link {
        final InputStream in;
        final OutputStream out;
        final Closeable closer;

        public Link(InputStream in, OutputStream out, Closeable closer) {
            this.in = in;
            this.out = out;
            this.closer = closer;
        }
    }

    public static final class Keys {
        final SSLContext asPhone, asCar;

        /** md = identité « téléphone » montrée à la voiture, hu = identité « voiture » montrée au téléphone. */
        public Keys(byte[] mdCert, byte[] mdKey, byte[] huCert, byte[] huKey) throws Exception {
            asPhone = Tls.context(mdCert, mdKey);
            asCar = Tls.context(huCert, huKey);
        }
    }

    public static final class VideoConfig {
        public final int width;
        public final int height;
        public final int fps;
        public final int marginWidth;
        public final int marginHeight;
        public final int codec;

        public VideoConfig(int width, int height, int fps, int marginWidth, int marginHeight, int codec) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.marginWidth = marginWidth;
            this.marginHeight = marginHeight;
            this.codec = codec;
        }
    }

    /** Envoi chiffré d'un message complet (fragmenté automatiquement si > 16 Ko) sur le canal vidéo. */
    public interface VideoSink {
        void send(byte[] msg, boolean control) throws IOException;
    }

    /** Filtre vidéo optionnel (ex. incrustation clignotante d'alerte sortie borne sur la vidéo H.264). */
    public interface VideoFilter {
        void onDiscovery(int videoChannel, java.util.List<VideoConfig> configs, VideoSink toCar, VideoSink toPhone);
        boolean wantsPhoneVideo();
        /** @return true si le message est consommé/ré-émis par le filtre, false pour le relayer tel quel */
        boolean onPhoneVideoMessage(byte[] msg) throws IOException;
        /** @return true si le message (ex. MEDIA_ACK) est consommé par le filtre, false pour le relayer */
        boolean onCarVideoMessage(byte[] msg) throws IOException;
        void close();
    }

    private static final int MSG_SSL = 3, MSG_DISCOVERY_RESPONSE = 6;
    private static final int MSG_CHANNEL_OPEN_REQUEST = 7, MSG_CHANNEL_OPEN_RESPONSE = 8, MSG_CHANNEL_CLOSE = 9;
    private static final int SENSOR_REQUEST = 0x8001, SENSOR_RESPONSE = 0x8002, SENSOR_BATCH = 0x8003;
    private static final int WHOLE = Frame.FIRST | Frame.LAST | Frame.ENCRYPTED;
    private static final int MAX_FRAGMENT = 16000;
    private static final int MAX_NAV_MSG = 256 * 1024;
    private static final int MAX_VIDEO_MSG = 4 * 1024 * 1024;
    private static final long RESEND_MS = 15_000;

    static final class Peer {
        final Frame.Reader reader;
        final Link link;
        final Tls tls;

        Peer(Link link, Tls tls) {
            this.link = link;
            this.tls = tls;
            reader = new Frame.Reader(link.in);
        }

        /** Chiffrement et écriture sous le même verrou : l'ordre des enregistrements TLS compte. */
        synchronized void send(Frame f) throws IOException {
            if (f.encrypted()) f = new Frame(f.channel, f.flags, f.total, tls.encrypt(f.payload));
            link.out.write(f.encode());
            link.out.flush();
        }

        Frame receive() throws IOException {
            Frame f = reader.read();
            return f.encrypted() ? new Frame(f.channel, f.flags, f.total, tls.decrypt(f.payload)) : f;
        }
    }

    private final Peer car;
    private final Keys keys;
    private final PhoneLink phoneLink;
    private final Battery battery;
    private final byte[] modelTemplate;
    private final Log log;
    private final NavMonitor navMonitor;
    private final VideoFilter videoFilter;

    /** Au-delà, un serveur Android Auto qui se tait est jugé figé. */
    static int phoneReplyTimeoutMs = 10_000;
    private static final int PHONE_ATTEMPTS = 3;

    private volatile Peer phone;
    private volatile boolean closed;
    private volatile int sensorChannel = -1;
    private volatile boolean carHasFuel;
    private volatile boolean modelRequested;
    private volatile int navChannel = -1;
    private volatile boolean syntheticNav;
    private volatile int videoChannel = -1;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final CountDownLatch done = new CountDownLatch(1);

    public Relay(Link carLink, PhoneLink phoneLink, Keys keys, Battery battery, byte[] modelTemplate, Log log) {
        this(carLink, phoneLink, keys, battery, modelTemplate, log, null, null);
    }

    public Relay(Link carLink, PhoneLink phoneLink, Keys keys, Battery battery, byte[] modelTemplate,
                 Log log, NavMonitor.Listener navListener, VideoFilter videoFilter) {
        this.car = new Peer(carLink, new Tls(keys.asPhone, false));
        this.phoneLink = phoneLink;
        this.keys = keys;
        this.battery = battery;
        this.modelTemplate = modelTemplate;
        this.log = log;
        this.navMonitor = navListener == null ? null : new NavMonitor(navListener);
        this.videoFilter = videoFilter;
    }

    /** Bloque jusqu'à la fin de la session ; lève la cause de l'arrêt sauf après close(). */
    public void run() throws Exception {
        try {
            Frame version = awaitVersion();
            log.log("La voiture a répondu, connexion à Android Auto…");
            Frame reply = greetPhone(version);
            if (closed) return;
            car.send(reply);

            handshake(phone, true);
            log.log("Côté téléphone : TLS établi (" + phone.tls.suite() + ")");
            handshake(car, false);
            log.log("Côté voiture : TLS établi (" + car.tls.suite() + ")");

            pump("voiture→téléphone", this::carToPhone);
            pump("téléphone→voiture", this::phoneToCar);
            pump("batterie", this::pushBattery);
            done.await();
            Throwable t = failure.get();
            if (t != null && !closed) throw new IOException(t.getMessage(), t);
        } finally {
            close();
        }
    }

    private Frame greetPhone(Frame version) throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            Socket s = phoneLink.open(attempt);
            phone = new Peer(new Link(s.getInputStream(), s.getOutputStream(), s), new Tls(keys.asCar, true));
            if (closed) {
                s.close();
                return null;
            }
            try {
                s.setSoTimeout(phoneReplyTimeoutMs);
                phone.send(version);
                Frame reply = phone.reader.read();
                s.setSoTimeout(0);
                return reply;
            } catch (IOException e) {
                s.close();
                if (closed || attempt + 1 >= PHONE_ATTEMPTS) throw e;
                log.log("Android Auto ne répond pas (" + e.getMessage() + ")");
            }
        }
    }

    /**
     * Attend la demande de version. Si la voiture parle encore dans une session précédente (dont
     * les clés sont perdues), on lui signale en clair que c'est fini, trois fois au plus.
     */
    private Frame awaitVersion() throws IOException {
        int goodbyes = 0;
        long last = 0;
        while (true) {
            Frame f = car.reader.read();
            if (!f.encrypted() && f.channel == 0 && Frame.messageId(f.payload) == 1) return f;
            long now = System.nanoTime();
            if (f.encrypted() && goodbyes < 3 && (goodbyes == 0 || now - last > 2_000_000_000L)) {
                if (goodbyes++ == 0) log.log("La voiture est encore dans l'ancienne session, on la termine");
                last = now;
                car.send(new Frame(0, Frame.FIRST | Frame.LAST, 0,
                        message(15, new Proto.Writer().varint(1, 1).done())));
            }
        }
    }

    public void close() {
        closed = true;
        done.countDown();
        if (navMonitor != null) navMonitor.reset();
        if (videoFilter != null) videoFilter.close();
        quietClose(car);
        quietClose(phone);
    }

    private static void quietClose(Peer p) {
        try {
            if (p != null) p.link.closer.close();
        } catch (IOException ignored) {
            // la liaison est déjà tombée
        }
    }

    static void handshake(Peer p, boolean client) throws IOException {
        p.tls.begin();
        byte[] out = client ? p.tls.handshake(new byte[0]) : new byte[0];
        while (true) {
            if (out.length > 0) {
                byte[] m = new byte[out.length + 2];
                m[1] = MSG_SSL;
                System.arraycopy(out, 0, m, 2, out.length);
                p.send(new Frame(0, Frame.FIRST | Frame.LAST, 0, m));
            }
            if (!p.tls.handshaking()) return;
            Frame f = p.reader.read();
            if (Frame.messageId(f.payload) != MSG_SSL) {
                throw new IOException("message inattendu pendant TLS : " + Frame.messageId(f.payload));
            }
            out = p.tls.handshake(Arrays.copyOfRange(f.payload, 2, f.payload.length));
        }
    }

    private interface Step { void run() throws Exception; }

    private void pump(String name, Step step) {
        Thread t = new Thread(() -> {
            try {
                while (!closed) step.run();
            } catch (Throwable e) {
                failure.compareAndSet(null, new IOException(name + " : " + e.getMessage(), e));
            }
            done.countDown();
        }, name);
        t.setDaemon(true);
        t.start();
    }

    // ---- voiture → téléphone ----

    private ByteArrayOutputStream control;

    private void carToPhone() throws IOException {
        Frame f = car.receive();
        if (f.channel == 0 && f.encrypted()) {
            // La description de la voiture peut être fragmentée : on recolle le canal de contrôle.
            if (f.first()) control = new ByteArrayOutputStream();
            if (control == null) throw new IOException("fragment de contrôle orphelin");
            control.write(f.payload, 0, f.payload.length);
            if (!f.last()) return;
            byte[] m = control.toByteArray();
            control = null;
            if (Frame.messageId(m) == MSG_DISCOVERY_RESPONSE) m = patchDiscovery(m);
            sendMessage(phone, 0, f.flags & ~(Frame.FIRST | Frame.LAST), m);
            return;
        }
        if (f.channel == sensorChannel && f.first() && f.last()
                && Frame.messageId(f.payload) == SENSOR_BATCH) {
            readCarSensors(f.payload);
        }
        if (videoFilter != null && videoChannel >= 0 && f.channel == videoChannel
                && f.encrypted() && (f.flags & Frame.CONTROL) == 0 && f.first() && f.last()) {
            if (videoFilter.onCarVideoMessage(f.payload)) return;
        }
        phone.send(f);
    }

    private byte[] patchDiscovery(byte[] m) {
        try {
            Ev.Discovery d = Ev.patchDiscovery(body(m), navMonitor != null);
            if (d.sensorChannel < 0) {
                log.log("⚠ La voiture n'annonce aucun capteur : profil VE impossible");
                return m;
            }
            carHasFuel = d.carHasFuel;
            sensorChannel = d.sensorChannel;
            navChannel = d.navChannel;
            syntheticNav = d.syntheticNav;
            videoChannel = d.videoChannel;
            if (videoFilter != null && d.videoChannel >= 0 && !d.videoConfigs.isEmpty()) {
                int vch = d.videoChannel;
                VideoSink toCar = (msg, ctrl) -> sendMessage(car, vch,
                        Frame.ENCRYPTED | (ctrl ? Frame.CONTROL : 0), msg);
                VideoSink toPhone = (msg, ctrl) -> sendMessage(phone, vch,
                        Frame.ENCRYPTED | (ctrl ? Frame.CONTROL : 0), msg);
                videoFilter.onDiscovery(vch, d.videoConfigs, toCar, toPhone);
            }
            String navInfo = d.navChannel >= 0
                    ? (d.syntheticNav ? ", canal nav synthétique #" + d.navChannel : ", canal nav voiture #" + d.navChannel)
                    : "";
            log.log("Profil VE ajouté (électrique, Type 2 + CCS)"
                    + (d.carHasFuel ? ", la voiture annonce un capteur de niveau" : "") + navInfo);
            return message(MSG_DISCOVERY_RESPONSE, d.body);
        } catch (IllegalArgumentException e) {
            log.log("⚠ Description de la voiture illisible, transmise sans profil VE : " + e.getMessage());
            return m;
        }
    }

    private void readCarSensors(byte[] m) {
        try {
            int level = Ev.fuelLevel(body(m));
            if (level > 0) battery.setCar(level);
            battery.setOutsideTemp(Ev.outsideTemp(body(m)));
        } catch (IllegalArgumentException ignored) {
            // lot de capteurs non standard : relayé tel quel
        }
    }

    // ---- téléphone → voiture ----

    private ByteArrayOutputStream navPartial;
    private int navPartialFlags;
    private ByteArrayOutputStream videoPartial;

    private void phoneToCar() throws IOException {
        Frame f = phone.receive();
        if (f.channel == sensorChannel && f.first() && f.last()
                && Frame.messageId(f.payload) == SENSOR_REQUEST
                && Ev.varint(body(f.payload), 1) == Ev.SENSOR_ENERGY_MODEL) {
            log.log("Android Auto demande les données VE ✔");
            if (carHasFuel && !battery.obdConfigured) {
                // La voiture répond elle-même à cette demande, puis publie son niveau.
                byte[] req = Ev.retargetRequest(body(f.payload), Ev.SENSOR_FUEL);
                car.send(new Frame(f.channel, f.flags, 0, message(SENSOR_REQUEST, req)));
            } else {
                // La voiture ne connaît pas ce capteur : on répond « succès » (0) à sa place.
                phone.send(new Frame(f.channel, WHOLE, 0,
                        message(SENSOR_RESPONSE, new Proto.Writer().varint(1, 0).done())));
            }
            modelRequested = true;
            return;
        }
        if (navMonitor != null && navChannel >= 0 && f.channel == navChannel && f.encrypted()) {
            handleNavFrame(f);
            if (syntheticNav) return;
        }
        if (videoFilter != null && videoChannel >= 0 && f.channel == videoChannel
                && f.encrypted() && (f.flags & Frame.CONTROL) == 0) {
            if (handleVideoFrame(f)) return;
        }
        car.send(f);
    }

    private void handleNavFrame(Frame f) throws IOException {
        byte[] full;
        int flags;
        if (f.first() && f.last()) {
            navPartial = null;
            full = f.payload;
            flags = f.flags;
        } else {
            if (f.first()) {
                navPartial = new ByteArrayOutputStream();
                navPartialFlags = f.flags;
            }
            if (navPartial == null) return;
            if (navPartial.size() + f.payload.length > MAX_NAV_MSG) {
                navPartial = null;
                return;
            }
            navPartial.write(f.payload, 0, f.payload.length);
            if (!f.last()) return;
            full = navPartial.toByteArray();
            flags = navPartialFlags;
            navPartial = null;
        }
        int id = Frame.messageId(full);
        if (syntheticNav) {
            if (id == MSG_CHANNEL_OPEN_REQUEST) {
                long reqId = Ev.varint(body(full), 2);
                int status = reqId == navChannel ? 0 : 1;
                int replyFlags = (flags & Frame.CONTROL) | WHOLE;
                phone.send(new Frame(navChannel, replyFlags, 0,
                        message(MSG_CHANNEL_OPEN_RESPONSE, new Proto.Writer().varint(1, status).done())));
                if (status == 0) {
                    // Signaler au téléphone que le cluster est prêt : sans 0x8001, Maps n'émet rien.
                    phone.send(new Frame(navChannel, WHOLE, 0, message(NavMonitor.MSG_CLUSTER_START, new byte[0])));
                }
                return;
            }
            if (id == MSG_CHANNEL_CLOSE) {
                navMonitor.reset();
                return;
            }
        }
        navMonitor.onMessage(full);
    }

    private boolean handleVideoFrame(Frame f) throws IOException {
        if (!videoFilter.wantsPhoneVideo() && videoPartial == null) {
            if (f.first() && f.last()) {
                return videoFilter.onPhoneVideoMessage(f.payload);
            }
            return false; // flux H.264 multi-trames : passage direct sans copie hors alerte
        }
        byte[] full;
        if (f.first() && f.last()) {
            videoPartial = null;
            full = f.payload;
        } else {
            if (f.first()) {
                videoPartial = new ByteArrayOutputStream(Math.max(f.total, f.payload.length));
            }
            if (videoPartial == null) return false;
            if (videoPartial.size() + f.payload.length > MAX_VIDEO_MSG) {
                videoPartial = null;
                return false;
            }
            videoPartial.write(f.payload, 0, f.payload.length);
            if (!f.last()) return true;
            full = videoPartial.toByteArray();
            videoPartial = null;
        }
        if (videoFilter.onPhoneVideoMessage(full)) return true;
        sendMessage(car, videoChannel, Frame.ENCRYPTED, full);
        return true;
    }

    // ---- batterie → téléphone ----

    private double lastSent = -1;
    private byte[] lastModel = {};
    private long lastSentAt;

    private void pushBattery() throws Exception {
        if (done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)) return;
        double pct = battery.percent();
        long now = System.nanoTime() / 1_000_000;
        if (!modelRequested || pct < 0) return;
        Vehicle v = battery.vehicle();
        byte[] model = Ev.energyModel(modelTemplate, pct, v, battery.temperature());
        if (Arrays.equals(model, lastModel) && now - lastSentAt < RESEND_MS) return;
        phone.send(new Frame(sensorChannel, WHOLE, 0,
                message(SENSOR_BATCH, model)));
        if (pct != lastSent) {
            log.log(String.format(java.util.Locale.FRANCE, "Batterie envoyée à Android Auto : %.1f %% de %.1f kWh (%s, SoH %.1f %%)",
                    pct, v.usableWh() / 1000.0, battery.source(), v.sohPercent));
        }
        lastSent = pct;
        lastModel = model;
        lastSentAt = now;
    }

    // ---- utilitaires ----

    private static void sendMessage(Peer p, int channel, int flags, byte[] m) throws IOException {
        for (int off = 0; off < m.length || off == 0; off += MAX_FRAGMENT) {
            int end = Math.min(m.length, off + MAX_FRAGMENT);
            int fl = flags | (off == 0 ? Frame.FIRST : 0) | (end == m.length ? Frame.LAST : 0);
            p.send(new Frame(channel, fl, m.length, Arrays.copyOfRange(m, off, end)));
        }
    }

    static byte[] body(byte[] m) { return Arrays.copyOfRange(m, 2, m.length); }

    static byte[] message(int id, byte[] body) {
        byte[] m = new byte[body.length + 2];
        m[0] = (byte) (id >> 8);
        m[1] = (byte) id;
        System.arraycopy(body, 0, m, 2, body.length);
        return m;
    }
}
