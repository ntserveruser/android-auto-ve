package com.aaproxy.ev;

import android.content.Context;
import android.content.SharedPreferences;

import com.aaproxy.ev.core.Battery;
import com.aaproxy.ev.core.Vehicle;

final class Settings {
    /** Calibration ë-C4 2021 reprise de proxy_launcher. */
    static final int DEFAULT_CAPACITY_WH = 40000, DEFAULT_WH_PER_KM = 185, DEFAULT_WEIGHT_KG = 1560;
    static final int DEFAULT_SOH = 95;
    /** Un niveau saisi à la main n'est plus crédible après ce délai. */
    private static final long MANUAL_MAX_AGE_MS = 12 * 3600_000L;

    private final SharedPreferences p;

    Settings(Context c) { p = c.getSharedPreferences("settings", Context.MODE_PRIVATE); }

    int capacityWh() { return p.getInt("capacity", DEFAULT_CAPACITY_WH); }
    void setCapacityWh(int v) { p.edit().putInt("capacity", v).apply(); }

    /** Santé de la batterie : dernière lecture OBD ou saisie. */
    float sohPercent() { return p.getFloat("soh", DEFAULT_SOH); }
    void setSohPercent(float v) { p.edit().putFloat("soh", v).apply(); }

    int whPerKm() { return p.getInt("whPerKm", DEFAULT_WH_PER_KM); }
    void setWhPerKm(int v) { p.edit().putInt("whPerKm", v).apply(); }

    int weightKg() { return p.getInt("weight", DEFAULT_WEIGHT_KG); }
    void setWeightKg(int v) { p.edit().putInt("weight", v).apply(); }

    Vehicle vehicle() { return new Vehicle(capacityWh(), sohPercent(), whPerKm(), weightKg()); }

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

    Battery newBattery() { return new Battery(vehicle(), !obdAddress().isEmpty(), manualPercent()); }

    boolean exitBannerEnabled() { return p.getBoolean("exitBanner", true); }
    void setExitBannerEnabled(boolean v) { p.edit().putBoolean("exitBanner", v).apply(); }

    boolean exitVoiceEnabled() { return p.getBoolean("exitVoice", true); }
    void setExitVoiceEnabled(boolean v) { p.edit().putBoolean("exitVoice", v).apply(); }
}
