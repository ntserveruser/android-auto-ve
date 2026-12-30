package com.aaproxy.ev;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothSocket;
import android.content.Context;

import com.aaproxy.ev.core.Elm327;

import java.io.IOException;
import java.util.UUID;

/** Interroge périodiquement le dongle OBD Bluetooth (SPP) déjà appairé au téléphone. */
final class ObdReader extends Thread {
    interface Listener {
        /** @param soh négatif si inconnue ; @param packTemp NaN si inconnue */
        void onBattery(double soc, double soh, float packTemp);
    }

    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final long POLL_MS = 10_000;

    private final Context ctx;
    private final String address;
    private final boolean once;
    private final Listener listener;
    private volatile BluetoothSocket socket;
    private volatile boolean stopped;

    ObdReader(Context ctx, String address, boolean once, Listener listener) {
        super("obd");
        this.ctx = ctx.getApplicationContext();
        this.address = address;
        this.once = once;
        this.listener = listener;
    }

    @Override public void run() {
        String lastError = "";
        while (!stopped) {
            try {
                poll();
                if (once) return;
            } catch (InterruptedException e) {
                return;
            } catch (IOException | RuntimeException e) {
                if (stopped) return;
                String m = "OBD : " + e.getMessage();
                if (once || !m.equals(lastError)) Journal.log(m);
                lastError = m;
            } finally {
                closeSocket();
            }
            if (once) return;
            try {
                sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    @SuppressLint("MissingPermission") // un refus lève SecurityException, journalisée par run()
    private void poll() throws IOException, InterruptedException {
        BluetoothAdapter bt = ctx.getSystemService(BluetoothManager.class).getAdapter();
        if (bt == null || !bt.isEnabled()) throw new IOException("Bluetooth désactivé");
        socket = bt.getRemoteDevice(address).createInsecureRfcommSocketToServiceRecord(SPP);
        socket.connect();
        Journal.log("OBD : dongle connecté");
        Elm327 elm = new Elm327(socket.getInputStream(), socket.getOutputStream());
        elm.init();
        boolean ok = true;
        while (!stopped) {
            double soc = elm.readSoc();
            if (soc >= 0) {
                double soh = elm.readSoh();
                // Mémorisée : elle sert aussi aux trajets sans dongle.
                if (soh > 0) new Settings(ctx).setSohPercent((float) soh);
                listener.onBattery(soc, soh, elm.readTemp());
            } else if (ok) Journal.log("OBD : réponse inexploitable « " + elm.lastReply.trim() + " »");
            ok = soc >= 0;
            if (once) return;
            sleep(POLL_MS);
        }
    }

    void cancel() {
        stopped = true;
        interrupt();
        closeSocket();
    }

    private void closeSocket() {
        BluetoothSocket s = socket;
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
            // déjà fermé
        }
    }
}
