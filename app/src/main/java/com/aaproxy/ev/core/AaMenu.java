package com.aaproxy.ev.core;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.text.Normalizer;
import java.util.Locale;

/** Reconnaissance du serveur « unité principale » d'Android Auto : son port et ses entrées de menu. */
public final class AaMenu {
    public enum Item { START, STOP, OVERFLOW, OTHER }

    private AaMenu() {}

    /** Teste l'écoute sans se connecter : une connexion ouvrirait une vraie session Android Auto. */
    public static boolean listening(int port) {
        try (ServerSocket s = new ServerSocket()) {
            // Avec SO_REUSEADDR, seul un serveur en écoute bloque, pas une ancienne connexion en TIME_WAIT.
            s.setReuseAddress(true);
            s.bind(new InetSocketAddress("127.0.0.1", port));
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** @param text texte affiché ; @param description description d'accessibilité */
    public static Item classify(CharSequence text, CharSequence description, CharSequence className) {
        String t = normalize(text);
        if (t.contains("head unit") || t.contains("headunit") || t.contains("unite principale")
                || t.contains("autoradio")) {
            if (t.startsWith("stop") || t.startsWith("arret") || t.startsWith("desactiv")) return Item.STOP;
            if (t.startsWith("start") || t.startsWith("demarr") || t.startsWith("lancer")
                    || t.startsWith("activ")) return Item.START;
        }
        String d = normalize(description);
        if (d.equals("more options") || d.equals("plus d'options") || d.equals("autres options")
                || className != null && className.toString().endsWith("OverflowMenuButton")) {
            return Item.OVERFLOW;
        }
        return Item.OTHER;
    }

    private static String normalize(CharSequence s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .replace('\u2019', '\'').replace('\u00a0', ' ').trim().toLowerCase(Locale.ROOT);
    }
}
