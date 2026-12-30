package com.aaproxy.ev.core;

import java.util.List;

/** Réécritures protobuf qui déclarent la voiture comme VE et construisent le modèle d'énergie. */
final class Ev {
    static final int SENSOR_FUEL = 6;
    static final int SENSOR_ENVIRONMENT = 11;
    static final int SENSOR_ENERGY_MODEL = 23;
    static final int FUEL_ELECTRIC = 10;
    static final int CONNECTOR_MENNEKES = 2, CONNECTOR_COMBO_2 = 5;

    static final class Discovery {
        byte[] body;
        int sensorChannel = -1;
        boolean carHasFuel;
    }

    private Ev() {}

    /** Ajoute le profil VE à un ServiceDiscoveryResponse envoyé par la voiture. */
    static Discovery patchDiscovery(byte[] body) {
        Discovery d = new Discovery();
        Proto.Writer w = new Proto.Writer();
        for (Proto.Field f : Proto.parse(body)) {
            if (f.num != 1 || f.bytes == null) {
                w.copy(f);
                continue;
            }
            List<Proto.Field> svc = Proto.parse(f.bytes);
            // wifi_projection_service : inviterait Android Auto à passer en Wi-Fi, hors du relais.
            if (find(svc, 14) != null) continue;
            Proto.Field sensors = find(svc, 2);
            if (sensors == null || d.sensorChannel >= 0) {
                w.copy(f);
                continue;
            }
            Proto.Writer sw = new Proto.Writer();
            for (Proto.Field x : svc) {
                if (x.num == 1) d.sensorChannel = (int) x.varint;
                if (x == sensors) sw.bytes(2, patchSensors(x.bytes, d));
                else sw.copy(x);
            }
            w.bytes(1, sw.done());
        }
        d.body = w.done();
        return d;
    }

    private static byte[] patchSensors(byte[] body, Discovery d) {
        Proto.Writer w = new Proto.Writer();
        boolean hasModel = false;
        for (Proto.Field f : Proto.parse(body)) {
            if (f.num == 3 || f.num == 4) continue; // types de carburant et connecteurs : remplacés
            if (f.num == 1 && f.bytes != null) {
                long type = varint(f.bytes, 1);
                if (type == SENSOR_FUEL) d.carHasFuel = true;
                if (type == SENSOR_ENERGY_MODEL) hasModel = true;
            }
            w.copy(f);
        }
        if (!hasModel) w.bytes(1, new Proto.Writer().varint(1, SENSOR_ENERGY_MODEL).done());
        return w.varint(3, FUEL_ELECTRIC)
                .varint(4, CONNECTOR_MENNEKES)
                .varint(4, CONNECTOR_COMBO_2)
                .done();
    }

    /**
     * SensorBatch contenant le modèle d'énergie. Du modèle d'origine (un pick-up Ford), on ne garde que
     * les courbes de puissance et de charge ; batterie, masse et résistances sont celles de la voiture.
     */
    static byte[] energyModel(byte[] template, double percent, Vehicle v, float celsius) {
        byte[] model = null;
        for (Proto.Field f : Proto.parse(template)) if (f.num == SENSOR_ENERGY_MODEL) model = f.bytes;
        if (model == null) throw new IllegalArgumentException("modèle VE absent");
        Proto.Writer w = new Proto.Writer();
        for (Proto.Field f : Proto.parse(model)) {
            if (f.num == 1) w.bytes(1, state(f.bytes, percent, v, celsius));
            else if (f.num == 2) w.bytes(2, new Proto.Writer()
                    .bytes(1, new Proto.Writer().float32(1, v.rollingNewtons()).done())
                    .bytes(2, new Proto.Writer().float32(1, Vehicle.FRONTAL_AREA_M2).done())
                    .bytes(3, new Proto.Writer().float32(1, v.dragCoefficient()).done()).done());
            else w.copy(f);
        }
        return new Proto.Writer().bytes(SENSOR_ENERGY_MODEL, w.done()).done();
    }

    private static byte[] state(byte[] template, double percent, Vehicle v, float celsius) {
        int capacity = v.usableWh();
        Proto.Writer w = new Proto.Writer()
                .bytes(2, new Proto.Writer().varint(1, v.weightKg).done())
                .bytes(3, new Proto.Writer().varint(1, Math.round(percent / 100 * capacity)).done())
                .bytes(4, new Proto.Writer().varint(1, capacity).done());
        for (Proto.Field f : Proto.parse(template)) {
            if (f.num != 2 && f.num != 3 && f.num != 4 && f.num != 6 && f.num != 7) w.copy(f);
        }
        return w.float32(6, Vehicle.AIR_DENSITY).float32(7, celsius).done();
    }

    /** Remplace le premier varint trouvé au chemin de champs donné. */
    private static byte[] setVarint(byte[] msg, long value, int... path) {
        Proto.Writer w = new Proto.Writer();
        boolean done = false;
        for (Proto.Field f : Proto.parse(msg)) {
            if (done || f.num != path[0]) {
                w.copy(f);
            } else if (path.length == 1) {
                w.varint(f.num, value);
                done = true;
            } else {
                w.bytes(f.num, setVarint(f.bytes, value, java.util.Arrays.copyOfRange(path, 1, path.length)));
                done = true;
            }
        }
        if (!done) throw new IllegalArgumentException("champ absent du modèle VE");
        return w.done();
    }

    /** Niveau de batterie (%) publié par la voiture dans un SensorBatch, ou -1. */
    static int fuelLevel(byte[] batch) {
        Proto.Field fuel = find(Proto.parse(batch), SENSOR_FUEL);
        if (fuel == null || fuel.bytes == null) return -1;
        long v = varint(fuel.bytes, 1);
        return v > 0 && v <= 100 ? (int) v : -1;
    }

    /** Température extérieure (°C) publiée par la voiture dans un SensorBatch, ou NaN. */
    static float outsideTemp(byte[] batch) {
        Proto.Field env = find(Proto.parse(batch), SENSOR_ENVIRONMENT);
        Proto.Field t = env == null || env.bytes == null ? null : find(Proto.parse(env.bytes), 1);
        if (t == null || t.wire != 0) return Float.NaN;
        float c = (int) t.varint / 1000f; // int32 en millièmes, négatif possible
        return c >= -40 && c <= 65 ? c : Float.NaN;
    }

    static long varint(byte[] msg, int num) {
        Proto.Field f = find(Proto.parse(msg), num);
        return f == null || f.wire != 0 ? -1 : f.varint;
    }

    /** SensorRequest identique mais visant un autre capteur. */
    static byte[] retargetRequest(byte[] req, int sensor) {
        return setVarint(req, sensor, 1);
    }

    private static Proto.Field find(List<Proto.Field> fields, int num) {
        for (Proto.Field f : fields) if (f.num == num) return f;
        return null;
    }
}
