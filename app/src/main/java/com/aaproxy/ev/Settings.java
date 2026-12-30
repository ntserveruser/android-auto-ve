package com.aaproxy.ev;

import android.content.Context;
import android.content.SharedPreferences;

import com.aaproxy.ev.core.Battery;

final class Settings {
    /** Capacité utile de l'ë-C4 50 kWh. */
    static final int DEFAULT_CAPACITY_WH = 46300;
    /** Un niveau saisi à la main n'est plus crédible après ce délai. */
    private static final long MANUAL_MAX_AGE_MS = 12 * 3600_000L;

    private final SharedPreferences p;

    Settings(Context c) { p = c.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    int capacityWh() { return p.getInt("capacity", DEFAULT_CAPACITY_WH); }
    void setCapacityWh(int v) { p.edit().putInt("capacity", v).apply(); }

    String obdAddress() { return p.getString("obd", ""); }
    String obdName() { return p.getString("obdName", ""); }
    void setObd(String address, String name) { p.edit().putString("obd", address).putString("obdName", name).apply(); }

    int manualPercent() {
        long age = System.currentTimeMillis() - p.getLong("manualAt", 0);
        return age >= 0 && age < MANUAL_MAX_AGE_MS ? p.getInt("manual", -1) : -1;
    }

    /** @param v pourcentage, ou -1 pour effacer */
    void setManualPercent(int v) {
        p.edit().putInt("manual", v).putLong("manualAt", System.currentTimeMillis()).apply();
    }

    Battery newBattery() { return new Battery(capacityWh(), !obdAddress().isEmpty(), manualPercent()); }
}
