package com.aaproxy.ev.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Lecture de la batterie Citroën ë-C4 / e-CMP (UDS sur 6B4/694) via un dongle ELM327. */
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

    /** Santé de la batterie en %, ou -1. */
    public double readSoh() throws IOException, InterruptedException { return parseSoh(command("22D860")); }

    /** Température de la batterie en °C, ou NaN. */
    public float readTemp() throws IOException, InterruptedException { return parseTemp(command("22D8EF")); }

    static double parseSoc(String reply) {
        int[] d = data(reply, "62D410", 2);
        double soc = d == null ? -1 : (d[0] << 8 | d[1]) / 512.0;
        return soc <= 100 ? soc : -1;
    }

    /** Valeur sur 2 octets en 1/16 %, précédée d'un octet nul selon les calculateurs. */
    static double parseSoh(String reply) {
        int[] d = data(reply, "62D860", 3);
        double soh = d == null ? -1 : (d[1] << 8 | d[2]) / 16.0;
        if (soh < 50 || soh > 110) {
            d = data(reply, "62D860", 2);
            soh = d == null ? -1 : (d[0] << 8 | d[1]) / 16.0;
        }
        return soh >= 50 && soh <= 110 ? Math.min(soh, 100) : -1;
    }

    static float parseTemp(String reply) {
        int[] d = data(reply, "62D8EF", 1);
        return d == null || d[0] > 125 ? Float.NaN : d[0] - 40;
    }

    /** Octets qui suivent l'en-tête d'une réponse, ou null si elle manque ou est trop courte. */
    private static int[] data(String reply, String header, int count) {
        String s = reply.toUpperCase(java.util.Locale.ROOT).replaceAll("[^0-9A-Z\\n\\r]", "");
        for (String line : s.split("[\\r\\n]+")) {
            int i = line.indexOf(header) + header.length();
            if (i < header.length() || !line.matches("[0-9A-F]+") || line.length() < i + 2 * count) continue;
            int[] d = new int[count];
            for (int k = 0; k < count; k++) d[k] = Integer.parseInt(line.substring(i + 2 * k, i + 2 * k + 2), 16);
            return d;
        }
        return null;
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
