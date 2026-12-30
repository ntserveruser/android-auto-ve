package com.aaproxy.ev.core;

/** Caractéristiques de la voiture dont Google Maps déduit la consommation et l'autonomie. */
public final class Vehicle {
    /** Surface frontale de l'ë-C4 (m²). */
    static final float FRONTAL_AREA_M2 = 2.25f;
    static final float AIR_DENSITY = 1.225f;
    /** À 110 km/h, part de la consommation due au roulement ; le reste vient de l'air (calage ABRP). */
    private static final float ROLLING_SHARE = 0.38f;
    private static final float REFERENCE_SPEED = 110 / 3.6f;

    /** Capacité utile à neuf (SoH de 100 %). */
    public final int capacityWh;
    public final double sohPercent;
    /** Consommation à 110 km/h stabilisés. */
    public final int whPerKm;
    public final int weightKg;

    public Vehicle(int capacityWh, double sohPercent, int whPerKm, int weightKg) {
        this.capacityWh = capacityWh;
        this.sohPercent = sohPercent;
        this.whPerKm = whPerKm;
        this.weightKg = weightKg;
    }

    Vehicle withSoh(double soh) { return new Vehicle(capacityWh, soh, whPerKm, weightKg); }

    /** Capacité utile réelle, vieillissement compris. */
    public int usableWh() { return (int) Math.round(capacityWh * sohPercent / 100); }

    /** Résistance au roulement, en newtons (1 Wh/km = 3,6 N). */
    float rollingNewtons() { return whPerKm * ROLLING_SHARE * 3.6f; }

    float dragCoefficient() {
        float aeroNewtons = whPerKm * (1 - ROLLING_SHARE) * 3.6f;
        return aeroNewtons / (0.5f * AIR_DENSITY * REFERENCE_SPEED * REFERENCE_SPEED * FRONTAL_AREA_M2);
    }
}
