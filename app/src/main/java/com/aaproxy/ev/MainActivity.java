package com.aaproxy.ev;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

public final class MainActivity extends Activity {
    private static final String AA = "com.google.android.projection.gearhead";

    private Settings settings;
    private LinearLayout root;
    private TextView server, log;
    private Button obd, manual, capacity;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        settings = new Settings(this);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);

        server = text("", 16);
        button("Ouvrir Android Auto (démarrer le serveur)", this::openAndroidAuto);
        button("Aperçu sur le téléphone (sans voiture)", () -> {
            if (RelayService.isRunning()) toast("La voiture est branchée");
            else startActivity(new Intent(this, PreviewActivity.class));
        });
        button("Aide à la mise en route", this::help);
        text("Batterie", 18);
        obd = button("", this::chooseObd);
        button("Tester le dongle OBD", this::testObd);
        manual = button("", () -> askNumber("Niveau actuel en % (vide = effacer)", 1, 100, v -> settings.setManualPercent(v)));
        capacity = button("", () -> askNumber("Capacité utile en Wh", 5000, 200000,
                v -> settings.setCapacityWh(v < 0 ? Settings.DEFAULT_CAPACITY_WH : v)));
        text("Journal", 18);
        button("Copier le journal", () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("journal", Journal.text()));
            toast("Journal copié");
        });
        log = text("", 12);
        log.setTextIsSelectable(true);

        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS);
        perms.removeIf(p -> checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED);
        if (!perms.isEmpty()) requestPermissions(perms.toArray(new String[0]), 1);
    }

    @Override protected void onResume() {
        super.onResume();
        Journal.listen(() -> runOnUiThread(() -> log.setText(Journal.text())));
        refresh();
    }

    @Override protected void onPause() {
        Journal.listen(null);
        super.onPause();
    }

    private void refresh() {
        server.setText("Vérification…");
        new Thread(() -> {
            boolean ready = RelayService.aaServerReady();
            runOnUiThread(() -> server.setText(ready
                    ? "✔ Serveur Android Auto démarré. Branchez la voiture."
                    : "✘ Serveur Android Auto arrêté. Ouvrez Android Auto, puis ⋮ → « Démarrer le serveur unité principale »."));
        }).start();
        obd.setText("Dongle OBD : " + (settings.obdAddress().isEmpty() ? "aucun" : settings.obdName()));
        int m = settings.manualPercent();
        manual.setText("Niveau saisi à la main : " + (m < 0 ? "aucun" : m + " %"));
        capacity.setText(String.format(Locale.FRANCE, "Capacité : %.1f kWh", settings.capacityWh() / 1000.0));
        log.setText(Journal.text());
    }

    private void openAndroidAuto() {
        try {
            startActivity(new Intent(AA + ".SETTINGS").setPackage(AA));
        } catch (ActivityNotFoundException | SecurityException e) {
            openAppInfo();
        }
    }

    private void openAppInfo() {
        startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", AA, null)));
    }

    private void help() {
        new AlertDialog.Builder(this)
                .setTitle("Mise en route")
                .setMessage("Une seule fois :\n"
                        + "1. Android Auto → touchez 10 fois « Version » pour activer le mode développeur.\n"
                        + "2. Fiche de l'app Android Auto → Ouvrir par défaut → effacez les préférences, "
                        + "pour qu'Android vous laisse choisir l'app au branchement.\n"
                        + "3. Appairez le dongle OBD dans les réglages Bluetooth, puis choisissez-le ici.\n\n"
                        + "Après chaque redémarrage du téléphone :\n"
                        + "4. Android Auto → ⋮ → « Démarrer le serveur unité principale ».\n\n"
                        + "Dans la voiture :\n"
                        + "5. Branchez le câble et choisissez « Android Auto VE » → Toujours.")
                .setPositiveButton("OK", null)
                .setNeutralButton("Fiche Android Auto", (d, w) -> openAppInfo())
                .show();
    }

    @SuppressLint("MissingPermission")
    private void chooseObd() {
        List<BluetoothDevice> devices = new ArrayList<>();
        List<String> names = new ArrayList<>();
        names.add("Aucun");
        try {
            BluetoothAdapter bt = getSystemService(BluetoothManager.class).getAdapter();
            if (bt != null) devices.addAll(bt.getBondedDevices());
            for (BluetoothDevice d : devices) names.add(d.getName() + "\n" + d.getAddress());
        } catch (SecurityException e) {
            toast("Autorisez « Appareils à proximité » pour cette app");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Dongle appairé")
                .setItems(names.toArray(new String[0]), (d, i) -> {
                    if (i == 0) settings.setObd("", "");
                    else settings.setObd(devices.get(i - 1).getAddress(), names.get(i).split("\n")[0]);
                    refresh();
                }).show();
    }

    private void testObd() {
        if (settings.obdAddress().isEmpty()) {
            toast("Choisissez d'abord un dongle");
        } else if (RelayService.isRunning()) {
            toast("Relais actif : le dongle est déjà interrogé");
        } else {
            Journal.log("Test du dongle OBD…");
            new ObdReader(this, settings.obdAddress(), true,
                    soc -> Journal.log(String.format(Locale.FRANCE, "OBD : batterie à %.1f %% ✔", soc))).start();
        }
    }

    private void askNumber(String title, int min, int max, IntConsumer set) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        new AlertDialog.Builder(this).setTitle(title).setView(e)
                .setNegativeButton("Annuler", null)
                .setPositiveButton("OK", (d, w) -> {
                    String s = e.getText().toString().trim();
                    int v = -1;
                    if (!s.isEmpty()) {
                        try {
                            v = Integer.parseInt(s);
                        } catch (NumberFormatException x) {
                            v = max + 1;
                        }
                        if (v < min || v > max) {
                            toast("Valeur attendue entre " + min + " et " + max);
                            return;
                        }
                    }
                    set.accept(v);
                    refresh();
                }).show();
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setPadding(0, 16, 0, 16);
        root.addView(t);
        return t;
    }

    private Button button(String s, Runnable r) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setOnClickListener(v -> r.run());
        root.addView(b);
        return b;
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
