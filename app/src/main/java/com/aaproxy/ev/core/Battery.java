package com.aaproxy.ev.core;

/** Dernier niveau de batterie connu. Priorité : OBD récent, puis voiture, puis saisie manuelle. */
public final class Battery {
    /** Au-delà, une mesure OBD est jugée périmée. */
    static final long OBD_MAX_AGE_MS = 10 * 60_000;

    public final int capacityWh;
    /** Vrai si un dongle OBD est configuré : on ne s'appuie alors pas sur le capteur de la voiture. */
    public final boolean obdConfigured;
    private final double manual;
    private double obd = -1, car = -1;
    private long obdAt;

    /** @param manual pourcentage saisi, ou négatif si aucun */
    public Battery(int capacityWh, boolean obdConfigured, double manual) {
        this.capacityWh = capacityWh;
        this.obdConfigured = obdConfigured;
        this.manual = manual;
    }

    public synchronized void setObd(double percent) {
        obd = percent;
        obdAt = System.nanoTime() / 1_000_000;
    }

    synchronized void setCar(double percent) { car = percent; }

    private boolean obdFresh() {
        return obd >= 0 && System.nanoTime() / 1_000_000 - obdAt < OBD_MAX_AGE_MS;
    }

    /** Pourcentage à envoyer, ou -1 si rien n'est connu (dans ce cas on n'envoie rien). */
    public synchronized double percent() {
        return obdFresh() ? obd : car >= 0 ? car : manual;
    }

    public synchronized String source() {
        return obdFresh() ? "OBD" : car >= 0 ? "voiture" : manual >= 0 ? "saisie manuelle" : "aucune";
    }
}
