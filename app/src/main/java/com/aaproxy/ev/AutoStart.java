package com.aaproxy.ev;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.aaproxy.ev.core.AaMenu;

import java.util.ArrayList;
import java.util.List;

/**
 * Démarre le serveur d'Android Auto en touchant son menu à la place de l'utilisateur.
 * Ce serveur n'est pas accessible aux autres apps : c'est le seul moyen sans root.
 */
public final class AutoStart extends AccessibilityService {
    enum Result { DISABLED, LOCKED, FAILED_RECENTLY, RUNNING }

    static final String AA = "com.google.android.projection.gearhead";
    private static final long TIMEOUT_MS = 20_000, RETRY_AFTER_FAILURE_MS = 120_000;

    private static volatile AutoStart instance;
    private static Thread job;
    private static long failedAt = -RETRY_AFTER_FAILURE_MS;

    static boolean enabled() { return instance != null; }

    /** @param restart arrête d'abord un serveur figé */
    static synchronized Result request(boolean restart) {
        AutoStart s = instance;
        if (s == null) return Result.DISABLED;
        if (busy()) return Result.RUNNING;
        if (s.getSystemService(KeyguardManager.class).isKeyguardLocked()) return Result.LOCKED;
        if (now() - failedAt < RETRY_AFTER_FAILURE_MS) return Result.FAILED_RECENTLY;
        job = new Thread(() -> s.run(restart), "auto-start");
        job.start();
        return Result.RUNNING;
    }

    static synchronized boolean busy() { return job != null && job.isAlive(); }

    /** L'utilisateur relance lui-même un essai : on oublie l'échec précédent. */
    static synchronized void forgetFailure() { failedAt = -RETRY_AFTER_FAILURE_MS; }

    private static synchronized void failed() { failedAt = now(); }

    private static long now() { return android.os.SystemClock.elapsedRealtime(); }

    @Override protected void onServiceConnected() { instance = this; }

    @Override public boolean onUnbind(Intent i) {
        instance = null;
        return super.onUnbind(i);
    }

    @Override public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {} // on lit l'écran à la demande

    @Override public void onInterrupt() {}

    /** Écran principal d'Android Auto, celui qui porte le menu ⋮. */
    static boolean openAndroidAuto(Context c) {
        Intent[] tries = {
            new Intent().setClassName(AA, AA + ".companion.settings.DefaultSettingsActivity"),
            new Intent(AA + ".SETTINGS").setPackage(AA),
            new Intent(Intent.ACTION_APPLICATION_PREFERENCES).setPackage(AA),
        };
        for (Intent i : tries) {
            try {
                c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return true;
            } catch (RuntimeException ignored) {
                // écran absent ou non exporté dans cette version : essai suivant
            }
        }
        return false;
    }

    private void run(boolean restart) {
        String problem = "le menu n'a pas été trouvé";
        try {
            if (!restart && AaMenu.listening(RelayService.AA_PORT)) return;
            Journal.log(restart ? "Redémarrage du serveur Android Auto…" : "Démarrage du serveur Android Auto…");
            if (!openAndroidAuto(this)) {
                problem = "Android Auto introuvable";
            } else {
                boolean stopping = restart;
                long deadline = now() + TIMEOUT_MS, lastClick = 0;
                while (now() < deadline) {
                    Thread.sleep(400);
                    if (now() - lastClick < 1500) continue; // laisse l'écran réagir
                    boolean up = AaMenu.listening(RelayService.AA_PORT);
                    if (!up) stopping = false;
                    if (up && !stopping) {
                        Journal.log("Serveur Android Auto démarré ✔");
                        return;
                    }
                    Screen s = read();
                    AccessibilityNodeInfo target = stopping ? s.stop : s.start;
                    if (target == null && !s.menuOpen()) target = s.overflow;
                    if (target != null && click(target)) lastClick = now();
                    if (target == null || target == s.overflow) {
                        problem = s.labels.isEmpty()
                                ? "Android Auto ne s'est pas affiché (autorisez les fenêtres en arrière-plan)"
                                : "entrée absente : activez le mode développeur d'Android Auto. Écran lu : " + s.labels;
                    }
                }
            }
            failed();
            Journal.log("⚠ Démarrage automatique impossible : " + problem);
        } catch (InterruptedException ignored) {
            // service arrêté
        } catch (RuntimeException e) {
            failed();
            Journal.log("⚠ Démarrage automatique : " + e);
        } finally {
            leave();
        }
    }

    /** Referme Android Auto pour revenir à l'écran précédent. */
    private void leave() {
        try {
            for (int i = 0; i < 4; i++) {
                AccessibilityNodeInfo r = getRootInActiveWindow();
                if (r == null || !AA.contentEquals(String.valueOf(r.getPackageName()))) return;
                performGlobalAction(GLOBAL_ACTION_BACK);
                Thread.sleep(500);
            }
        } catch (InterruptedException | RuntimeException ignored) {
            // confort uniquement
        }
    }

    private static final class Screen {
        AccessibilityNodeInfo start, stop, overflow;
        final List<String> labels = new ArrayList<>();

        boolean menuOpen() { return start != null || stop != null; }
    }

    private Screen read() {
        Screen s = new Screen();
        for (AccessibilityWindowInfo w : getWindows()) { // le menu ⋮ est une fenêtre à part
            AccessibilityNodeInfo r = w.getRoot();
            if (r != null && AA.contentEquals(String.valueOf(r.getPackageName()))) walk(r, s);
        }
        return s;
    }

    private static void walk(AccessibilityNodeInfo n, Screen s) {
        if (n.isVisibleToUser()) {
            if (n.getText() != null && s.labels.size() < 15) s.labels.add(n.getText().toString());
            switch (AaMenu.classify(n.getText(), n.getContentDescription(), n.getClassName())) {
                case START: s.start = n; break;
                case STOP: s.stop = n; break;
                case OVERFLOW: s.overflow = n; break;
                default: break;
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c != null) walk(c, s);
        }
    }

    private static boolean click(AccessibilityNodeInfo n) {
        for (AccessibilityNodeInfo x = n; x != null; x = x.getParent()) {
            if (x.isClickable()) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
        return false;
    }
}
