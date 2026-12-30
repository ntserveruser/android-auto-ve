package com.aaproxy.ev;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.aaproxy.ev.core.Battery;
import com.aaproxy.ev.core.PreviewCar;
import com.aaproxy.ev.core.Relay;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Aperçu sans voiture : le vrai Android Auto, à travers le même relais VE, affiché sur le téléphone. */
public final class PreviewActivity extends Activity implements SurfaceHolder.Callback {
    static final String EXTRA_DEMO_EXIT_ALERT = "demo_exit_alert";

    private static WeakReference<PreviewActivity> current = new WeakReference<>(null);

    private TextView status;
    private Session session;
    private boolean demoExitAlert;

    static void closeIfOpen() {
        PreviewActivity a = current.get();
        if (a != null) {
            a.stopSession();
            a.finish();
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = new WeakReference<>(this);
        demoExitAlert = getIntent() != null && getIntent().getBooleanExtra(EXTRA_DEMO_EXIT_ALERT, false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView video = new SurfaceView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        // Garde les proportions 16/9 de l'écran simulé.
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int w = r - l, h = b - t;
            int vw = Math.min(w, h * PreviewCar.WIDTH / PreviewCar.HEIGHT);
            int vh = vw * PreviewCar.HEIGHT / PreviewCar.WIDTH;
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) video.getLayoutParams();
            if (p.width != vw || p.height != vh) {
                p.width = vw;
                p.height = vh;
                video.post(() -> video.setLayoutParams(p));
            }
        });
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xB0000000);
        status.setPadding(24, 12, 24, 12);
        root.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        setContentView(root);
        video.setOnTouchListener(this::onVideoTouch);
        video.getHolder().addCallback(this);
    }

    @Override protected void onDestroy() {
        if (current.get() == this) current.clear();
        super.onDestroy();
    }

    @Override public void surfaceCreated(SurfaceHolder h) {
        session = new Session(h);
        session.start();
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {}

    @Override public void surfaceDestroyed(SurfaceHolder h) { stopSession(); }

    private void stopSession() {
        if (session != null) session.close();
        session = null;
    }

    private boolean onVideoTouch(View v, MotionEvent e) {
        int action;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: action = PreviewCar.DOWN; break;
            case MotionEvent.ACTION_MOVE: action = PreviewCar.MOVE; break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: action = PreviewCar.UP; break;
            default: return true;
        }
        int x = Math.max(0, Math.min(PreviewCar.WIDTH - 1, (int) (e.getX() * PreviewCar.WIDTH / v.getWidth())));
        int y = Math.max(0, Math.min(PreviewCar.HEIGHT - 1, (int) (e.getY() * PreviewCar.HEIGHT / v.getHeight())));
        if (session != null) session.touch(action, x, y);
        return true;
    }

    private void show(String m) {
        Journal.log("Aperçu : " + m);
        runOnUiThread(() -> {
            status.setText(m);
            status.setVisibility(View.VISIBLE);
            status.removeCallbacks(hide);
            // Les avertissements restent affichés, le reste s'efface.
            if (!m.startsWith("⚠")) status.postDelayed(hide, 6000);
        });
    }

    private final Runnable hide = () -> status.setVisibility(View.GONE);

    private final class Session {
        private final SurfaceHolder holder;
        private final ExecutorService input = Executors.newSingleThreadExecutor();
        private volatile boolean stopped;
        private volatile Relay relay;
        private volatile PreviewCar car;
        private volatile Socket screenEnd;
        private volatile ObdReader obd;
        private volatile ExitAlertManager alerts;
        private boolean demoScheduled;
        private MediaCodec decoder; // fil « preview-car » uniquement

        Session(SurfaceHolder holder) { this.holder = holder; }

        void start() { new Thread(this::run, "preview-relay").start(); }

        private void run() {
            try (ServerSocket srv = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                Settings settings = new Settings(PreviewActivity.this);
                Battery battery = settings.newBattery();
                Relay.Keys keys = RelayService.keys(PreviewActivity.this);
                boolean visual = demoExitAlert || settings.exitBannerEnabled();
                boolean voice = settings.exitVoiceEnabled();
                if (visual || voice) {
                    alerts = new ExitAlertManager(PreviewActivity.this, visual, voice);
                }
                if (!settings.obdAddress().isEmpty()) {
                    obd = new ObdReader(PreviewActivity.this, settings.obdAddress(), false, (soc, soh, temp) -> {
                        battery.setSoh(soh);
                        battery.setPackTemp(temp);
                        battery.setObd(soc);
                    });
                    obd.start();
                } else if (battery.percent() < 0) {
                    show("⚠ Aucun niveau de batterie : saisissez-en un dans l'app pour voir les données VE");
                }
                Socket screen = new Socket(srv.getInetAddress(), srv.getLocalPort());
                screenEnd = screen;
                Socket relayEnd = srv.accept();
                screen.setTcpNoDelay(true);
                relayEnd.setTcpNoDelay(true);
                ExitAlertManager am = alerts;
                relay = new Relay(new Relay.Link(relayEnd.getInputStream(), relayEnd.getOutputStream(), relayEnd),
                        n -> RelayService.connectAndroidAuto(n, () -> stopped, PreviewActivity.this::show),
                        keys, battery, RelayService.asset(PreviewActivity.this, "ev_model.bin"),
                        PreviewActivity.this::show, am, am != null ? am.getVideoOverlay() : null);
                car = new PreviewCar(new Relay.Link(screen.getInputStream(), screen.getOutputStream(), screen),
                        keys, this::decode);
                new Thread(this::runCar, "preview-car").start();
                if (!stopped) relay.run();
            } catch (InterruptedException ignored) {
                // aperçu fermé pendant l'attente
            } catch (Exception e) {
                if (!stopped) show("⚠ Aperçu terminé : " + e.getMessage());
            } finally {
                close();
            }
        }

        private void runCar() {
            try {
                car.run();
            } catch (IOException | RuntimeException e) {
                if (!stopped) show("⚠ Aperçu interrompu : " + e.getMessage());
            } finally {
                if (decoder != null) decoder.release();
                close();
            }
        }

        private void decode(byte[] h264, boolean config, long tsUs) {
            try {
                if (decoder == null) {
                    decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    decoder.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                            PreviewCar.WIDTH, PreviewCar.HEIGHT), holder.getSurface(), null, 0);
                    decoder.start();
                }
                if (demoExitAlert && !demoScheduled && !config) {
                    demoScheduled = true;
                    ExitAlertManager am = alerts;
                    if (am != null) {
                        status.postDelayed(() -> {
                            if (!stopped) am.triggerDemoAlert();
                        }, 2000);
                    }
                }
                int i;
                while ((i = decoder.dequeueInputBuffer(10_000)) < 0) {
                    if (stopped) return;
                    render();
                }
                ByteBuffer b = decoder.getInputBuffer(i);
                b.put(h264);
                decoder.queueInputBuffer(i, 0, h264.length, tsUs, config ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0);
                render();
            } catch (IOException e) {
                throw new IllegalStateException("décodeur vidéo indisponible", e);
            }
        }

        private void render() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            // Court délai : l'image décodée doit s'afficher même si aucune autre ne la suit.
            for (int o; (o = decoder.dequeueOutputBuffer(info, 5_000)) != MediaCodec.INFO_TRY_AGAIN_LATER; ) {
                if (o >= 0) decoder.releaseOutputBuffer(o, true);
            }
        }

        void touch(int action, int x, int y) {
            PreviewCar c = car;
            if (c == null || input.isShutdown()) return;
            input.execute(() -> {
                try {
                    c.touch(action, x, y);
                } catch (IOException ignored) {
                    // la fin de session est déjà signalée par le lecteur
                }
            });
        }

        void close() {
            stopped = true;
            input.shutdown();
            if (obd != null) obd.cancel();
            ExitAlertManager am = alerts;
            alerts = null;
            // Fermetures réseau et ressources hors du fil principal.
            new Thread(() -> {
                if (am != null) am.close();
                Relay r = relay;
                if (r != null) r.close();
                try {
                    if (screenEnd != null) screenEnd.close();
                } catch (IOException ignored) {
                    // déjà fermé
                }
            }).start();
        }
    }
}
