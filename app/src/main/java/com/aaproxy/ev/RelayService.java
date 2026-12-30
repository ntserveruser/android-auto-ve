package com.aaproxy.ev;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbAccessory;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;

import com.aaproxy.ev.core.Battery;
import com.aaproxy.ev.core.Relay;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.function.BooleanSupplier;

/** Relais USB voiture ⇄ Android Auto local, actif tant que le câble est branché. */
public final class RelayService extends Service {
    /** Port du « serveur unité principale » d'Android Auto. */
    static final int AA_PORT = 5277;
    private static final String CHANNEL = "relay";
    private static final int MAX_FAILURES = 5;

    private static volatile boolean running;

    private Thread worker;
    private volatile Relay relay;
    private volatile boolean stopped;
    private PowerManager.WakeLock wakeLock;

    private final BroadcastReceiver detached = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            Journal.log("Câble débranché");
            stopSelf();
        }
    };

    static void start(Context c) { c.startForegroundService(new Intent(c, RelayService.class)); }

    static boolean isRunning() { return running; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = true;
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Relais Android Auto", NotificationManager.IMPORTANCE_LOW));
        IntentFilter f = new IntentFilter(UsbManager.ACTION_USB_ACCESSORY_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(detached, f, RECEIVER_NOT_EXPORTED);
        else registerReceiver(detached, f);
        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aaev:relay");
        wakeLock.acquire(12 * 3600_000L);
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        startForeground(1, notification("Connexion à la voiture…"));
        if (worker == null) {
            worker = new Thread(this::work, "relay");
            worker.start();
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        stopped = true;
        running = false;
        if (worker != null) worker.interrupt();
        // Fermer l'USB peut bloquer : jamais sur le fil principal.
        Relay r = relay;
        if (r != null) new Thread(r::close, "close").start();
        unregisterReceiver(detached);
        if (wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }

    private void work() {
        ObdReader obd = null;
        try {
            Settings settings = new Settings(this);
            Battery battery = settings.newBattery();
            Relay.Keys keys = keys(this);
            byte[] model = asset(this, "ev_model.bin");
            if (!settings.obdAddress().isEmpty()) {
                obd = new ObdReader(this, settings.obdAddress(), false, (soc, soh, temp) -> {
                    battery.setSoh(soh);
                    battery.setPackTemp(temp);
                    battery.setObd(soc);
                });
                obd.start();
            } else if (battery.percent() < 0) {
                Journal.log("Aucun dongle OBD ni niveau saisi : seul le niveau donné par la voiture pourra être utilisé");
            }
            int failures = 0;
            while (!stopped && failures < MAX_FAILURES) {
                long t = System.nanoTime();
                try {
                    session(keys, battery, model, settings);
                } catch (InterruptedException e) {
                    return;
                } catch (Exception e) {
                    if (!stopped) Journal.log("Session terminée : " + e.getMessage());
                }
                failures = System.nanoTime() - t > 30_000_000_000L ? 0 : failures + 1;
                Thread.sleep(2000);
            }
            if (!stopped) Journal.log("Abandon : débranchez puis rebranchez le câble");
        } catch (InterruptedException ignored) {
            // arrêt demandé
        } catch (Exception e) {
            Journal.log("Erreur : " + e);
        } finally {
            if (obd != null) obd.cancel();
            stopSelf();
        }
    }

    private void session(Relay.Keys keys, Battery battery, byte[] model, Settings settings) throws Exception {
        UsbManager usb = getSystemService(UsbManager.class);
        UsbAccessory[] list = usb.getAccessoryList();
        if (list == null || list.length == 0) throw new IOException("aucune voiture en USB");
        if (!usb.hasPermission(list[0])) throw new IOException("accès USB non accordé, rebranchez le câble");
        ParcelFileDescriptor fd = usb.openAccessory(list[0]);
        if (fd == null) throw new IOException("USB de la voiture occupé");
        Journal.log("USB ouvert : " + list[0].getManufacturer() + " / " + list[0].getModel());
        ExitAlertManager alerts = (settings.exitBannerEnabled() || settings.exitVoiceEnabled())
                ? new ExitAlertManager(this, settings.exitBannerEnabled(), settings.exitVoiceEnabled())
                : null;
        try {
            Relay r = new Relay(
                    new Relay.Link(new FileInputStream(fd.getFileDescriptor()),
                            new FileOutputStream(fd.getFileDescriptor()), fd),
                    n -> connectAndroidAuto(n, () -> stopped, this::status), keys, battery, model, this::status,
                    alerts, alerts != null ? alerts.getVideoOverlay() : null);
            relay = r;
            if (stopped) {
                r.close();
                return;
            }
            r.run();
        } finally {
            if (alerts != null) alerts.close();
        }
    }

    /** Attend le serveur d'Android Auto, en le démarrant si possible, et s'y connecte. */
    static Socket connectAndroidAuto(int attempt, BooleanSupplier stopped, Relay.Log status)
            throws IOException, InterruptedException {
        boolean restart = attempt > 0, asked = false;
        String told = "";
        while (!stopped.getAsBoolean()) {
            if (!restart) {
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress("127.0.0.1", AA_PORT), 1000);
                    s.setTcpNoDelay(true);
                    return s;
                } catch (IOException e) {
                    s.close();
                }
            }
            if (!AutoStart.busy()) {
                String m;
                AutoStart.Result r = asked ? AutoStart.Result.FAILED_RECENTLY : AutoStart.request(restart);
                switch (r) {
                    case RUNNING: m = "Démarrage du serveur Android Auto…"; asked = true; break;
                    case LOCKED: m = "⚠ Déverrouillez le téléphone pour démarrer Android Auto"; break;
                    default: m = restart
                            ? "⚠ Android Auto est figé : arrêtez puis redémarrez son serveur (menu ⋮)"
                            : "⚠ Démarrez le serveur de l'unité principale dans Android Auto (menu ⋮)";
                }
                if (!m.equals(told)) status.log(m);
                told = m;
                // Sans aide automatique, on laisse à l'utilisateur le temps d'agir puis on réessaie.
                if (r != AutoStart.Result.LOCKED && r != AutoStart.Result.RUNNING) restart = false;
            }
            Thread.sleep(1000);
            if (asked && !AutoStart.busy()) restart = false;
        }
        throw new InterruptedException();
    }

    private void status(String m) {
        Journal.log(m);
        if (!stopped) getSystemService(NotificationManager.class).notify(1, notification(m));
    }

    private Notification notification(String text) {
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_bolt)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0,
                        new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE))
                .build();
    }

    static Relay.Keys keys(Context c) throws Exception {
        byte[] huCert = asset(c, "hu_cert.pem");
        byte[] huKey = asset(c, "hu_key.pem");
        com.aaproxy.ev.protocol.CertBridge.MdPem extracted = null;
        try {
            extracted = com.aaproxy.ev.protocol.CertBridge.loadExtractedMdPem(c);
        } catch (Exception e) {
            Journal.log("Extraction du certificat CarService impossible, repli sur le certificat public : " + e.getMessage());
        }
        if (extracted != null) {
            try {
                Relay.Keys k = new Relay.Keys(extracted.certPem, extracted.keyPem, huCert, huKey);
                Journal.log("Certificat côté voiture : CarService extrait"
                        + (extracted.subject.isEmpty() ? "" : " (" + extracted.subject + ")"));
                return k;
            } catch (Exception e) {
                Journal.log("Certificat CarService extrait invalide, repli sur le certificat public : " + e.getMessage());
            }
        }
        Journal.log("Certificat côté voiture : public (repli)");
        return new Relay.Keys(asset(c, "md_cert.pem"), asset(c, "md_key.pem"), huCert, huKey);
    }

    static byte[] asset(Context c, String name) throws IOException {
        try (InputStream in = c.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }
}
