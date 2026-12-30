package com.aaproxy.ev;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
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

import com.aaproxy.ev.core.AaMenu;
import com.aaproxy.ev.protocol.AaCertStatus;
import com.aaproxy.ev.protocol.CertBridge;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;

public final class MainActivity extends Activity {
    private Settings settings;
    private LinearLayout root;
    private TextView server, cert, log;
    private Button auto, obd, reextract, exitBanner, exitVoice, manual, capacity, soh, consumption, weight;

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

        text("Installation (une seule fois)", 18);
        auto = button("", this::enableAutoStart);
        button("2. Mode développeur d'Android Auto", this::developerMode);
        obd = button("", this::chooseObd);
        button("4. Libérer la prise USB", this::freeUsb);

        text("Essayer", 18);
        button("▶ Aperçu sur le téléphone (sans voiture)", () -> openPreview(false));
        server = text("", 14);

        text("Alertes sortie borne (autoroute)", 18);
        exitBanner = button("", () -> {
            settings.setExitBannerEnabled(!settings.exitBannerEnabled());
            refresh();
        });
        exitVoice = button("", () -> {
            settings.setExitVoiceEnabled(!settings.exitVoiceEnabled());
            refresh();
        });
        button("⚡ Tester le bandeau clignotant (aperçu)", () -> openPreview(true));

        text("Certificat côté voiture", 18);
        cert = text("", 14);
        reextract = button("Réextraire le certificat d'Android Auto", this::reextractCert);

        text("Batterie", 18);
        button("Tester le dongle OBD", this::testObd);
        manual = button("", () -> askNumber("Niveau actuel en % (vide = effacer)", 1, 100, v -> settings.setManualPercent(v)));

        text("Autonomie (vide = valeur d'origine ë-C4 2021)", 18);
        capacity = button("", () -> askNumber("Capacité utile à neuf, en Wh", 5000, 200000,
                v -> settings.setCapacityWh(v < 0 ? Settings.DEFAULT_CAPACITY_WH : v)));
        soh = button("", () -> askNumber("Santé de la batterie (SoH) en %, remplacée par la lecture OBD", 50, 100,
                v -> settings.setSohPercent(v < 0 ? Settings.DEFAULT_SOH : v)));
        consumption = button("", () -> askNumber("Consommation à 110 km/h, en Wh/km", 120, 300,
                v -> settings.setWhPerKm(v < 0 ? Settings.DEFAULT_WH_PER_KM : v)));
        weight = button("", () -> askNumber("Masse en kg, passagers compris", 800, 4500,
                v -> settings.setWeightKg(v < 0 ? Settings.DEFAULT_WEIGHT_KG : v)));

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

        new Thread(() -> {
            if (!CertBridge.hasValidExtractedMd(this)) {
                CertBridge.extract(this, false);
                runOnUiThread(this::refreshCert);
            }
        }, "cert-init").start();
    }

    private void openPreview(boolean demoExit) {
        if (RelayService.isRunning()) {
            toast("La voiture est branchée");
            return;
        }
        AutoStart.forgetFailure();
        Intent i = new Intent(this, PreviewActivity.class);
        if (demoExit) i.putExtra(PreviewActivity.EXTRA_DEMO_EXIT_ALERT, true);
        startActivity(i);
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
        new Thread(() -> {
            boolean ready = AaMenu.listening(RelayService.AA_PORT);
            runOnUiThread(() -> server.setText(ready ? "Serveur Android Auto : démarré ✔"
                    : AutoStart.enabled() ? "Serveur Android Auto : arrêté, il démarrera tout seul"
                    : "Serveur Android Auto : arrêté, faites l'étape 1 ou démarrez-le à la main (Android Auto → ⋮)"));
        }).start();
        refreshCert();
        auto.setText("1. Démarrage automatique : " + (AutoStart.enabled() ? "activé ✔" : "à activer"));
        obd.setText("3. Dongle OBD : " + (settings.obdAddress().isEmpty() ? "aucun (facultatif)" : settings.obdName() + " ✔"));
        exitBanner.setText("Bandeau clignotant écran voiture : " + (settings.exitBannerEnabled() ? "activé ✔" : "désactivé"));
        exitVoice.setText("Annonce vocale sortie borne : " + (settings.exitVoiceEnabled() ? "activée ✔" : "désactivée"));
        int m = settings.manualPercent();
        manual.setText("Niveau saisi à la main : " + (m < 0 ? "aucun" : m + " %"));
        capacity.setText(String.format(Locale.FRANCE, "Capacité à neuf : %.1f kWh", settings.capacityWh() / 1000.0));
        soh.setText(String.format(Locale.FRANCE, "SoH : %.1f %% → %.1f kWh utiles",
                settings.sohPercent(), settings.vehicle().usableWh() / 1000.0));
        consumption.setText("Consommation à 110 km/h : " + settings.whPerKm() + " Wh/km");
        weight.setText("Masse : " + settings.weightKg() + " kg");
        log.setText(Journal.text());
    }

    private void refreshCert() {
        new Thread(() -> {
            boolean valid = CertBridge.hasValidExtractedMd(this);
            AaCertStatus st = CertBridge.status(this);
            runOnUiThread(() -> cert.setText(valid
                    ? "Certificat : CarService extrait"
                            + (st.getMdSubject().isEmpty() ? "" : " (" + st.getMdSubject() + ")") + " ✔"
                    : "Certificat : public (repli — Android Auto non extrait)"));
        }, "cert-status").start();
    }

    private void reextractCert() {
        reextract.setEnabled(false);
        reextract.setText("Extraction du certificat…");
        new Thread(() -> {
            CertBridge.ExtractOutcome out = CertBridge.extract(this, true);
            runOnUiThread(() -> {
                reextract.setEnabled(true);
                reextract.setText("Réextraire le certificat d'Android Auto");
                toast(out.message);
                refresh();
            });
        }, "cert-extract").start();
    }

    private void openAppInfo(String pkg) {
        startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", pkg, null)));
    }

    private void explain(String title, String message, String action, Runnable go) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("Fermer", null)
                .setPositiveButton(action, (d, w) -> go.run()).show();
    }

    private void enableAutoStart() {
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("Démarrage automatique")
                .setMessage("Touchez « Ouvrir », puis « Android Auto VE », et activez le service. "
                        + "L'app touchera alors le menu d'Android Auto à votre place.\n\n"
                        + "Si l'activation est grisée ou refusée : « Fiche de l'app » → ⋮ → "
                        + "« Autoriser les paramètres restreints », puis recommencez.\n\n"
                        + "Sur Xiaomi, autorisez aussi « Ouvrir de nouvelles fenêtres en arrière-plan » dans la fiche de l'app.")
                .setNegativeButton("Fermer", null)
                .setNeutralButton("Fiche de l'app", (d, w) -> openAppInfo(getPackageName()))
                .setPositiveButton("Ouvrir", (d, w) ->
                        startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        b.show();
    }

    private void developerMode() {
        explain("Mode développeur", "Dans Android Auto, descendez tout en bas, touchez 10 fois « Version », puis acceptez.",
                "Ouvrir Android Auto", () -> {
                    if (!AutoStart.openAndroidAuto(this)) toast("Android Auto introuvable sur ce téléphone");
                });
    }

    private void freeUsb() {
        explain("Prise USB", "Dans la fiche d'Android Auto : « Ouvrir par défaut » → effacez les préférences "
                        + "(et de même pour Gearslip).\n\nAu premier branchement de la voiture, choisissez "
                        + "« Android Auto VE » → « Toujours ». Ensuite, il s'ouvrira directement, avant Android Auto.",
                "Fiche d'Android Auto", () -> openAppInfo(AutoStart.AA));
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
                    (soc, health, temp) -> {
                        Journal.log(String.format(Locale.FRANCE, "OBD : batterie à %.1f %% ✔, SoH %s, %s", soc,
                                health > 0 ? String.format(Locale.FRANCE, "%.1f %%", health) : "non lu",
                                Float.isNaN(temp) ? "température non lue" : Math.round(temp) + " °C"));
                        runOnUiThread(this::refresh);
                    }).start();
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
