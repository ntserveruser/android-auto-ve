package com.aaproxy.ev;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** Journal en mémoire, affiché dans l'app. */
public final class Journal {
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static Runnable listener;

    private Journal() {}

    public static synchronized void log(String m) {
        Log.i("AaEv", m);
        LINES.add(new SimpleDateFormat("HH:mm:ss", Locale.FRANCE).format(new Date()) + "  " + m);
        if (LINES.size() > 200) LINES.remove();
        if (listener != null) listener.run();
    }

    static synchronized String text() { return String.join("\n", LINES); }

    static synchronized void listen(Runnable r) { listener = r; }
}
