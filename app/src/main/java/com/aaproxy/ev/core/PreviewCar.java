package com.aaproxy.ev.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Voiture simulée pour l'aperçu : un petit écran Android Auto qui affiche la vidéo et envoie les
 * touches, sans aucune notion de VE. Tout ce qui est VE vient donc bien du relais.
 */
public final class PreviewCar {
    public static final int WIDTH = 1280, HEIGHT = 720;
    public static final int DOWN = 0, UP = 1, MOVE = 2;

    public interface Video { void frame(byte[] h264, boolean config, long timestampUs); }

    private static final int SENSORS = 1, VIDEO = 2, INPUT = 3, MIC = 4, AUDIO_FIRST = 5, AUDIO_LAST = 7;
    private static final int PLAIN = Frame.FIRST | Frame.LAST;
    private static final int NIGHT = 10, DRIVING = 13;

    private final Relay.Peer peer;
    private final Video video;
    private final Map<Integer, ByteArrayOutputStream> partial = new HashMap<>();
    private final Map<Integer, Long> sessions = new HashMap<>();
    private volatile boolean inputOpen;

    public PreviewCar(Relay.Link link, Relay.Keys keys, Video video) {
        peer = new Relay.Peer(link, new Tls(keys.asCar, true));
        this.video = video;
    }

    /** Bloque jusqu'à la fin de la session. */
    public void run() throws IOException {
        peer.send(new Frame(0, PLAIN, 0, Relay.message(1, new byte[] {0, 1, 0, 6})));
        byte[] v = peer.reader.read().payload;
        if (Frame.messageId(v) != 2 || v.length >= 8 && (v[6] != 0 || v[7] != 0)) {
            throw new IOException("version refusée par Android Auto");
        }
        Relay.handshake(peer, true);
        peer.send(new Frame(0, PLAIN, 0, Relay.message(4, status(0))));
        while (true) {
            Frame f = peer.receive();
            ByteArrayOutputStream b = partial.get(f.channel);
            if (f.first()) partial.put(f.channel, b = new ByteArrayOutputStream());
            if (b == null) throw new IOException("fragment orphelin");
            b.write(f.payload, 0, f.payload.length);
            if (!f.last()) continue;
            partial.remove(f.channel);
            if (!handle(f.channel, (f.flags & Frame.CONTROL) != 0, b.toByteArray())) return;
        }
    }

    /** Coordonnées dans le repère WIDTH × HEIGHT. */
    public void touch(int action, int x, int y) throws IOException {
        if (!inputOpen) return;
        byte[] pointer = new Proto.Writer().varint(1, x).varint(2, y).varint(3, 0).done();
        byte[] touch = new Proto.Writer().bytes(1, pointer).varint(2, 0).varint(3, action).done();
        send(INPUT, 0, 0x8001, new Proto.Writer().varint(1, System.nanoTime() / 1000).bytes(3, touch).done());
    }

    private boolean handle(int ch, boolean control, byte[] m) throws IOException {
        int id = Frame.messageId(m);
        byte[] body = m.length < 2 ? new byte[0] : Relay.body(m);
        if (ch == 0 || control) return control(ch, id, body);
        if (ch == SENSORS && id == 0x8001) sensor((int) Ev.varint(body, 1));
        else if (ch == INPUT && id == 0x8002) send(ch, 0, 0x8003, status(0));
        else if (ch == VIDEO || ch >= AUDIO_FIRST && ch <= AUDIO_LAST) media(ch, id, body);
        else if (ch == MIC && id == 0x8005) send(ch, 0, 0x8006, status(0));
        return true;
    }

    private boolean control(int ch, int id, byte[] body) throws IOException {
        switch (id) {
            case 5: send(0, 0, 6, discovery()); break;
            case 7:
                send(ch, ch == 0 ? 0 : Frame.CONTROL, 8, status(0));
                if (ch == INPUT) inputOpen = true;
                break;
            case 11: send(0, 0, 12, new Proto.Writer().varint(1, Ev.varint(body, 1)).done()); break;
            case 13: send(0, 0, 14, new Proto.Writer().varint(1, 2).done()); break;
            case 15: send(0, 0, 16, new byte[0]); return false;
            case 18: {
                long req = Ev.varint(body, 1); // 4 = libération → LOSS ; sinon on accorde ce qui est demandé
                int state = req == 4 ? 3 : req == 1 ? 1 : 2;
                send(0, 0, 19, new Proto.Writer().varint(1, state).varint(2, 0).done());
                break;
            }
            default: break;
        }
        return true;
    }

    private void sensor(int type) throws IOException {
        send(SENSORS, 0, 0x8002, status(0));
        Proto.Writer batch = new Proto.Writer();
        if (type == DRIVING) batch.bytes(DRIVING, status(0));        // à l'arrêt : aucune restriction
        else if (type == NIGHT) batch.bytes(NIGHT, status(0));       // jour
        else return;
        send(SENSORS, 0, 0x8003, batch.done());
    }

    private void media(int ch, int id, byte[] body) throws IOException {
        switch (id) {
            case 0x8000: // SETUP → CONFIG prêt
                send(ch, 0, 0x8003, new Proto.Writer().varint(1, 2).varint(2, 8).varint(3, 0).done());
                if (ch == VIDEO) send(ch, 0, 0x8008, new Proto.Writer().varint(1, 1).varint(2, 1).done());
                break;
            case 0x8001: sessions.put(ch, Ev.varint(body, 1)); break;
            case 0x8007: // demande de focus vidéo : l'aperçu montre toujours Android Auto
                send(ch, 0, 0x8008, new Proto.Writer().varint(1, 1).varint(2, 0).done());
                break;
            case 0:
            case 1: {
                if (ch == VIDEO) {
                    long ts = 0;
                    if (id == 0) {
                        if (body.length < 8) break;
                        for (int i = 0; i < 8; i++) ts = ts << 8 | body[i] & 0xff;
                    }
                    video.frame(id == 0 ? Arrays.copyOfRange(body, 8, body.length) : body, id == 1, ts);
                }
                Long s = sessions.get(ch);
                send(ch, 0, 0x8004, new Proto.Writer().varint(1, s == null ? 0 : s).varint(2, 1).done());
                break;
            }
            default: break;
        }
    }

    private void send(int ch, int flags, int id, byte[] body) throws IOException {
        peer.send(new Frame(ch, PLAIN | Frame.ENCRYPTED | flags, 0, Relay.message(id, body)));
    }

    private static byte[] status(int v) { return new Proto.Writer().varint(1, v).done(); }

    private static byte[] service(int id, int field, byte[] body) {
        return new Proto.Writer().varint(1, id).bytes(field, body).done();
    }

    private static byte[] pcm(int rate, int channels) {
        return new Proto.Writer().varint(1, rate).varint(2, 16).varint(3, channels).done();
    }

    private static byte[] audio(int type, int rate, int channels) {
        return new Proto.Writer().varint(1, 1).varint(2, type).bytes(3, pcm(rate, channels)).varint(5, 1).done();
    }

    private static byte[] discovery() {
        byte[] sensors = new Proto.Writer().bytes(1, status(DRIVING)).bytes(1, status(NIGHT)).done();
        byte[] config = new Proto.Writer().varint(1, 2).varint(2, 2).varint(3, 0).varint(4, 0).varint(5, 160).done();
        byte[] screen = new Proto.Writer().varint(1, 3).bytes(4, config).varint(5, 1).done();
        byte[] touch = new Proto.Writer()
                .bytes(2, new Proto.Writer().varint(1, WIDTH).varint(2, HEIGHT).varint(3, 1).done()).done();
        byte[] mic = new Proto.Writer().varint(1, 1).bytes(2, pcm(16000, 1)).done();
        String name = "Apercu";
        byte[] n = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] year = "2021".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] info = new Proto.Writer().bytes(1, n).bytes(2, n).bytes(3, year).bytes(4, n)
                .bytes(5, n).bytes(6, n).bytes(7, year).bytes(8, year).done();
        return new Proto.Writer()
                .bytes(1, service(SENSORS, 2, sensors))
                .bytes(1, service(VIDEO, 3, screen))
                .bytes(1, service(INPUT, 4, touch))
                .bytes(1, service(MIC, 5, mic))
                .bytes(1, service(AUDIO_FIRST, 3, audio(1, 16000, 1)))
                .bytes(1, service(AUDIO_FIRST + 1, 3, audio(2, 16000, 1)))
                .bytes(1, service(AUDIO_LAST, 3, audio(3, 48000, 2)))
                .bytes(2, n).bytes(3, n).bytes(4, year).bytes(5, n)
                .varint(6, 0)
                .bytes(7, n).bytes(8, n).bytes(9, year).bytes(10, year)
                .varint(11, 0).bytes(14, n).bytes(17, info).done();
    }
}
