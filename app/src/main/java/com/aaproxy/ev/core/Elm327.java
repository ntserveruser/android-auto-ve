package com.aaproxy.ev.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Lecture du SoC Citroën ë-C4 / e-CMP (UDS 22D410 sur 6B4/694) via un dongle ELM327. */
public final class Elm327 {
    private static final String[] INIT = {
        "ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP6",
        "ATSH6B4", "ATFCSH6B4", "ATFCSD300000", "ATFCSM1", "ATCRA694"
    };

    private final InputStream in;
    private final OutputStream out;

    public Elm327(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
    }

    public void init() throws IOException, InterruptedException {
        for (String c : INIT) command(c);
    }

    /** Dernière réponse brute, pour le journal. */
    public String lastReply = "";

    /** SoC en %, ou -1 si le calculateur n'a pas répondu correctement. */
    public double readSoc() throws IOException, InterruptedException {
        lastReply = command("22D410");
        return parseSoc(lastReply);
    }

    static double parseSoc(String reply) {
        String s = reply.toUpperCase(java.util.Locale.ROOT).replaceAll("[^0-9A-Z\\n\\r]", "");
        for (String line : s.split("[\\r\\n]+")) {
            int i = line.indexOf("62D410");
            if (i < 0 || !line.matches("[0-9A-F]+") || line.length() < i + 10) continue;
            double soc = Integer.parseInt(line.substring(i + 6, i + 10), 16) / 512.0;
            if (soc <= 100) return soc;
        }
        return -1;
    }

    private String command(String cmd) throws IOException, InterruptedException {
        while (in.available() > 0) in.read();
        out.write((cmd + "\r").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        StringBuilder sb = new StringBuilder();
        long deadline = System.nanoTime() + 6_000_000_000L;
        while (System.nanoTime() < deadline) {
            // available() plutôt qu'un read() bloquant : un dongle muet ne doit pas figer le lecteur.
            if (in.available() == 0) {
                Thread.sleep(20);
                continue;
            }
            int c = in.read();
            if (c < 0) throw new IOException("dongle OBD déconnecté");
            if (c == '>') return sb.toString();
            sb.append((char) c);
        }
        throw new IOException("dongle OBD muet sur " + cmd);
    }
}
