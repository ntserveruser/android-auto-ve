package com.aaproxy.ev.core;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/** Lecture/écriture protobuf minimale : les champs inconnus sont conservés à l'octet près. */
final class Proto {
    static final class Field {
        final int num;
        final int wire;
        final long varint;
        /** Contenu d'un champ length-delimited, sinon null. */
        final byte[] bytes;
        /** Encodage d'origine complet (tag compris). */
        final byte[] raw;

        Field(int num, int wire, long varint, byte[] bytes, byte[] raw) {
            this.num = num;
            this.wire = wire;
            this.varint = varint;
            this.bytes = bytes;
            this.raw = raw;
        }
    }

    private Proto() {}

    static List<Field> parse(byte[] d) {
        List<Field> out = new ArrayList<>();
        int[] pos = {0};
        while (pos[0] < d.length) {
            int start = pos[0];
            long tag = readVarint(d, pos);
            int wire = (int) (tag & 7);
            long v = 0;
            byte[] b = null;
            long skip;
            switch (wire) {
                case 0: v = readVarint(d, pos); skip = 0; break;
                case 1: skip = 8; break;
                case 5: skip = 4; break;
                case 2: skip = readVarint(d, pos); break;
                default: throw new IllegalArgumentException("wire type " + wire);
            }
            if (skip < 0 || skip > d.length - pos[0]) throw new IllegalArgumentException("protobuf tronqué");
            if (wire == 2) b = java.util.Arrays.copyOfRange(d, pos[0], pos[0] + (int) skip);
            pos[0] += (int) skip;
            out.add(new Field((int) (tag >>> 3), wire, v, b, java.util.Arrays.copyOfRange(d, start, pos[0])));
        }
        return out;
    }

    private static long readVarint(byte[] d, int[] pos) {
        long v = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            if (pos[0] >= d.length) throw new IllegalArgumentException("varint tronqué");
            byte b = d[pos[0]++];
            v |= (long) (b & 0x7f) << shift;
            if (b >= 0) return v;
        }
        throw new IllegalArgumentException("varint trop long");
    }

    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        private void raw(long v) {
            while ((v & ~0x7fL) != 0) {
                out.write((int) (v & 0x7f) | 0x80);
                v >>>= 7;
            }
            out.write((int) v);
        }

        Writer varint(int num, long v) {
            raw((long) num << 3);
            raw(v);
            return this;
        }

        Writer bytes(int num, byte[] b) {
            raw((long) num << 3 | 2);
            raw(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        /** Champ float (fixed32 petit-boutiste). */
        Writer float32(int num, float v) {
            raw((long) num << 3 | 5);
            int bits = Float.floatToIntBits(v);
            for (int i = 0; i < 32; i += 8) out.write(bits >>> i);
            return this;
        }

        Writer copy(Field f) {
            out.write(f.raw, 0, f.raw.length);
            return this;
        }

        byte[] done() {
            return out.toByteArray();
        }
    }
}
