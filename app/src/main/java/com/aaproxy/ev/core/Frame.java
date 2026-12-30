package com.aaproxy.ev.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Trame Android Auto : canal, drapeaux, longueur 16 bits, [longueur totale si FIRST seul], données. */
final class Frame {
    static final int FIRST = 1, LAST = 2, CONTROL = 4, ENCRYPTED = 8;

    final int channel;
    final int flags;
    /** Longueur du message complet en clair ; présente uniquement sur un premier fragment. */
    final int total;
    final byte[] payload;

    Frame(int channel, int flags, int total, byte[] payload) {
        this.channel = channel;
        this.flags = flags;
        this.total = total;
        this.payload = payload;
    }

    boolean first() { return (flags & FIRST) != 0; }
    boolean last() { return (flags & LAST) != 0; }
    boolean encrypted() { return (flags & ENCRYPTED) != 0; }

    static int messageId(byte[] p) {
        return p.length < 2 ? -1 : (p[0] & 0xff) << 8 | p[1] & 0xff;
    }

    byte[] encode() {
        boolean ext = first() && !last();
        int h = ext ? 8 : 4;
        byte[] b = new byte[h + payload.length];
        b[0] = (byte) channel;
        b[1] = (byte) flags;
        b[2] = (byte) (payload.length >> 8);
        b[3] = (byte) payload.length;
        if (ext) {
            b[4] = (byte) (total >> 24);
            b[5] = (byte) (total >> 16);
            b[6] = (byte) (total >> 8);
            b[7] = (byte) total;
        }
        System.arraycopy(payload, 0, b, h, payload.length);
        return b;
    }

    /**
     * Lecteur avec tampon. Le pilote USB accessoire perd les octets qui dépassent la taille
     * demandée : chaque lecture doit donc offrir 16 Kio (ce que BufferedInputStream ne garantit pas).
     */
    static final class Reader {
        private final InputStream in;
        private final byte[] buf = new byte[16384];
        private int pos, end;

        Reader(InputStream in) { this.in = in; }

        private void readFully(byte[] dst) throws IOException {
            int off = 0;
            while (off < dst.length) {
                if (pos == end) {
                    int n = in.read(buf, 0, buf.length);
                    if (n < 0) throw new EOFException("liaison fermée");
                    pos = 0;
                    end = n;
                    continue;
                }
                int n = Math.min(end - pos, dst.length - off);
                System.arraycopy(buf, pos, dst, off, n);
                pos += n;
                off += n;
            }
        }

        Frame read() throws IOException {
            byte[] h = new byte[4];
            readFully(h);
            int flags = h[1] & 0xff, total = 0;
            if ((flags & (FIRST | LAST)) == FIRST) {
                byte[] t = new byte[4];
                readFully(t);
                total = (t[0] & 0xff) << 24 | (t[1] & 0xff) << 16 | (t[2] & 0xff) << 8 | t[3] & 0xff;
            }
            byte[] p = new byte[(h[2] & 0xff) << 8 | h[3] & 0xff];
            readFully(p);
            return new Frame(h[0] & 0xff, flags, total, p);
        }
    }
}
