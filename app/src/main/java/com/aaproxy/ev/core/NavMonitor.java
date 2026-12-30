package com.aaproxy.ev.core;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

/**
 * Écoute les messages du canal NavigationStatus (0x8003, 0x8004, 0x8006, 0x8007) envoyés par
 * Google Maps / Android Auto et déclenche une alerte visuelle/vocale à l'approche d'une sortie
 * d'autoroute vers une borne de recharge.
 */
public final class NavMonitor {
    public static final int MSG_CLUSTER_START = 0x8001;
    public static final int MSG_CLUSTER_STOP = 0x8002;
    public static final int MSG_NAV_STATE = 0x8003;
    public static final int MSG_TURN_EVENT = 0x8004;
    public static final int MSG_NAV_NOTIFICATION = 0x8006;
    public static final int MSG_NEXT_TURN_DISTANCE = 0x8007;

    // ManeuverType values (GAL NavigationManeuver)
    public static final int MANEUVER_OFF_RAMP_SLIGHT_LEFT = 21;
    public static final int MANEUVER_OFF_RAMP_SLIGHT_RIGHT = 22;
    public static final int MANEUVER_OFF_RAMP_NORMAL_LEFT = 23;
    public static final int MANEUVER_OFF_RAMP_NORMAL_RIGHT = 24;
    public static final int MANEUVER_FORK_LEFT = 25;
    public static final int MANEUVER_FORK_RIGHT = 26;
    public static final int MANEUVER_DESTINATION = 39;
    public static final int MANEUVER_DESTINATION_STRAIGHT = 40;
    public static final int MANEUVER_DESTINATION_LEFT = 41;
    public static final int MANEUVER_DESTINATION_RIGHT = 42;

    /** Distance maximale (m) avant une sortie / borne pour déclencher la pré-alerte clignotante. */
    public static final int PRE_EXIT_METERS = 2500;
    /** Distance (m) à partir de laquelle l'alerte passe en mode urgent (clignotement rapide). */
    public static final int EXIT_NOW_METERS = 500;

    public enum Urgency { NONE, PRE_EXIT, EXIT_NOW }
    public enum Side { RIGHT, LEFT, STRAIGHT }

    public static final class ExitAlert {
        public final Urgency urgency;
        public final Side side;
        public final int distanceMeters;
        public final String distanceLabel;
        public final String stationName;
        public final String instruction;
        public final int maxPowerKw;
        public final int availableCount;
        public final int connectorCount;

        public ExitAlert(Urgency urgency, Side side, int distanceMeters, String distanceLabel,
                         String stationName, String instruction, int maxPowerKw,
                         int availableCount, int connectorCount) {
            this.urgency = urgency;
            this.side = side;
            this.distanceMeters = distanceMeters;
            this.distanceLabel = distanceLabel == null ? "" : distanceLabel;
            this.stationName = stationName == null ? "" : stationName;
            this.instruction = instruction == null ? "" : instruction;
            this.maxPowerKw = maxPowerKw;
            this.availableCount = availableCount;
            this.connectorCount = connectorCount;
        }

        public boolean isActive() { return urgency != Urgency.NONE; }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ExitAlert)) return false;
            ExitAlert a = (ExitAlert) o;
            return urgency == a.urgency && side == a.side && distanceMeters == a.distanceMeters
                    && maxPowerKw == a.maxPowerKw && availableCount == a.availableCount
                    && connectorCount == a.connectorCount
                    && distanceLabel.equals(a.distanceLabel)
                    && stationName.equals(a.stationName)
                    && instruction.equals(a.instruction);
        }

        @Override public int hashCode() {
            return java.util.Objects.hash(urgency, side, distanceMeters, distanceLabel,
                    stationName, instruction, maxPowerKw, availableCount, connectorCount);
        }
    }

    public static final ExitAlert INACTIVE = new ExitAlert(Urgency.NONE, Side.RIGHT, -1, "", "", "", 0, 0, 0);

    public interface Listener {
        void onExitAlert(ExitAlert alert);
    }

    private static final String[] CHARGER_KEYWORDS = {
        "ionity", "fastned", "electra", "supercharger", "totalenergies", "total energies",
        "izivia", "engie vianeo", "vianeo", "allego", "tesla", "iecharge", "powerdot",
        "chargepoint", "shell recharge", "bp pulse", "borne", "recharge", "charging",
        "ev charger", "fast charger", "station de recharge", "aire de "
    };

    private final Listener listener;
    private boolean navActive = true;
    private int maneuverType;
    private String stepInstruction = "";
    private String stepRoad = "";
    private String destAddress = "";
    private boolean destIsCharger;
    private int maxPowerKw;
    private int availableCount;
    private int connectorCount;
    private int stepDistMeters = -1;
    private String stepDistLabel = "";
    private int destDistMeters = -1;
    private String destDistLabel = "";
    private ExitAlert lastAlert = INACTIVE;

    public NavMonitor(Listener listener) {
        this.listener = listener;
    }

    /** Réinitialise l'état (fin de session ou fermeture du canal). */
    public synchronized void reset() {
        navActive = false;
        maneuverType = 0;
        stepInstruction = "";
        stepRoad = "";
        destAddress = "";
        destIsCharger = false;
        maxPowerKw = 0;
        availableCount = 0;
        connectorCount = 0;
        stepDistMeters = -1;
        stepDistLabel = "";
        destDistMeters = -1;
        destDistLabel = "";
        emit(INACTIVE);
    }

    /** Traite un message complet du canal NavigationStatus (avec son préfixe d'ID sur 2 octets). */
    public synchronized void onMessage(byte[] msg) {
        if (msg == null || msg.length < 2) return;
        int id = Frame.messageId(msg);
        byte[] body = Relay.body(msg);
        try {
            switch (id) {
                case MSG_NAV_STATE:
                    handleNavState(body);
                    break;
                case MSG_NAV_NOTIFICATION:
                    handleNavNotification(body);
                    break;
                case MSG_NEXT_TURN_DISTANCE:
                    handleDistanceEvent(body);
                    break;
                case MSG_TURN_EVENT:
                    handleLegacyTurnEvent(body);
                    break;
                default:
                    return;
            }
            evaluate();
        } catch (IllegalArgumentException ignored) {
            // Trame protobuf inconnue ou tronquée : ignorée sans perturber le relais.
        }
    }

    public synchronized ExitAlert currentAlert() { return lastAlert; }

    private void handleNavState(byte[] body) {
        long st = Ev.varint(body, 1);
        if (st == 2 || st == 0) { // INACTIVE or UNAVAILABLE
            navActive = false;
            stepDistMeters = -1;
            destDistMeters = -1;
        } else if (st == 1 || st == 3) { // ACTIVE or REROUTING
            navActive = true;
        }
    }

    private void handleNavNotification(byte[] body) {
        navActive = true;
        List<Proto.Field> root = Proto.parse(body);

        // Premier NavigationStep (prochaine manœuvre)
        Proto.Field firstStep = findFirst(root, 1);
        if (firstStep != null && firstStep.bytes != null) {
            List<Proto.Field> step = Proto.parse(firstStep.bytes);
            Proto.Field man = findFirst(step, 1);
            maneuverType = (man != null && man.bytes != null) ? (int) Math.max(0, Ev.varint(man.bytes, 1)) : 0;
            Proto.Field instr = findFirst(step, 2);
            stepInstruction = (instr != null && instr.bytes != null) ? readString(instr.bytes, 1) : "";
            Proto.Field road = findFirst(step, 4);
            stepRoad = (road != null && road.bytes != null) ? readString(road.bytes, 1) : "";
        }

        // Première NavigationDestination (prochain arrêt — borne si planifiée)
        Proto.Field firstDest = findFirst(root, 2);
        if (firstDest != null && firstDest.bytes != null) {
            List<Proto.Field> dest = Proto.parse(firstDest.bytes);
            destAddress = readString(dest, 1);
            Proto.Field cs = findFirst(dest, 2);
            if (cs != null && cs.bytes != null) {
                destIsCharger = true;
                connectorCount = (int) Math.max(0, Ev.varint(cs.bytes, 1));
                availableCount = (int) Math.max(0, Ev.varint(cs.bytes, 2));
                maxPowerKw = (int) Math.max(0, Ev.varint(cs.bytes, 3));
            } else {
                destIsCharger = looksLikeCharger(destAddress) || looksLikeCharger(stepInstruction);
                connectorCount = 0;
                availableCount = 0;
                maxPowerKw = 0;
            }
        }
    }

    private void handleDistanceEvent(byte[] body) {
        navActive = true;
        List<Proto.Field> root = Proto.parse(body);

        // step_distance (field 1) -> distance (field 1)
        Proto.Field stepDistField = findFirst(root, 1);
        if (stepDistField != null && stepDistField.bytes != null) {
            Proto.Field d = findFirst(Proto.parse(stepDistField.bytes), 1);
            if (d != null && d.bytes != null) {
                ParsedDistance pd = parseDistance(d.bytes);
                if (pd.meters >= 0) {
                    stepDistMeters = pd.meters;
                    stepDistLabel = pd.label;
                }
            }
        }

        // destination_distances[0] (field 2) -> distance (field 1)
        Proto.Field destDistField = findFirst(root, 2);
        if (destDistField != null && destDistField.bytes != null) {
            Proto.Field d = findFirst(Proto.parse(destDistField.bytes), 1);
            if (d != null && d.bytes != null) {
                ParsedDistance pd = parseDistance(d.bytes);
                if (pd.meters >= 0) {
                    destDistMeters = pd.meters;
                    destDistLabel = pd.label;
                }
            }
        }
    }

    private void handleLegacyTurnEvent(byte[] body) {
        navActive = true;
        List<Proto.Field> root = Proto.parse(body);
        String road = readString(root, 1);
        if (!road.isEmpty()) stepRoad = road;
        long m = Ev.varint(body, 2);
        if (m >= 0) maneuverType = (int) m;
        long dm = Ev.varint(body, 5);
        long du = Ev.varint(body, 6);
        if (dm >= 0) {
            int meters = toMeters((int) dm, (int) Math.max(1, du));
            if (meters >= 0) {
                stepDistMeters = meters;
                stepDistLabel = formatMeters(meters);
            }
        }
    }

    private void evaluate() {
        if (!navActive || !destIsCharger) {
            emit(INACTIVE);
            return;
        }
        boolean exitManeuver = isHighwayExit(maneuverType);
        boolean destApproaching = destDistMeters >= 0 && destDistMeters <= PRE_EXIT_METERS;
        boolean stepApproaching = exitManeuver && stepDistMeters >= 0 && stepDistMeters <= PRE_EXIT_METERS;

        if (!stepApproaching && !destApproaching) {
            emit(INACTIVE);
            return;
        }

        // On privilégie la distance de la sortie d'autoroute lorsqu'elle est connue, sinon la distance à la borne.
        int dist;
        String label;
        if (stepApproaching) {
            dist = stepDistMeters;
            label = stepDistLabel.isEmpty() ? formatMeters(dist) : stepDistLabel;
        } else {
            dist = destDistMeters;
            label = destDistLabel.isEmpty() ? formatMeters(dist) : destDistLabel;
        }

        Urgency urgency = dist <= EXIT_NOW_METERS ? Urgency.EXIT_NOW : Urgency.PRE_EXIT;
        Side side = sideFor(maneuverType);
        String station = !destAddress.isEmpty() ? destAddress : !stepRoad.isEmpty() ? stepRoad : "Borne de recharge";
        String instr = !stepInstruction.isEmpty() ? stepInstruction : stepRoad;
        emit(new ExitAlert(urgency, side, dist, label, station, instr, maxPowerKw, availableCount, connectorCount));
    }

    private void emit(ExitAlert next) {
        if (next.equals(lastAlert)) return;
        lastAlert = next;
        if (listener != null) listener.onExitAlert(next);
    }

    public static boolean isHighwayExit(int maneuver) {
        return (maneuver >= MANEUVER_OFF_RAMP_SLIGHT_LEFT && maneuver <= MANEUVER_FORK_RIGHT)
                || (maneuver >= MANEUVER_DESTINATION && maneuver <= MANEUVER_DESTINATION_RIGHT);
    }

    private static Side sideFor(int maneuver) {
        switch (maneuver) {
            case MANEUVER_OFF_RAMP_SLIGHT_LEFT:
            case MANEUVER_OFF_RAMP_NORMAL_LEFT:
            case MANEUVER_FORK_LEFT:
            case MANEUVER_DESTINATION_LEFT:
                return Side.LEFT;
            case MANEUVER_DESTINATION_STRAIGHT:
                return Side.STRAIGHT;
            default:
                return Side.RIGHT;
        }
    }

    static boolean looksLikeCharger(String text) {
        if (text == null || text.isEmpty()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        for (String kw : CHARGER_KEYWORDS) {
            if (lower.contains(kw)) return true;
        }
        return false;
    }

    private static final class ParsedDistance {
        final int meters;
        final String label;
        ParsedDistance(int meters, String label) { this.meters = meters; this.label = label; }
    }

    private static ParsedDistance parseDistance(byte[] d) {
        List<Proto.Field> fields = Proto.parse(d);
        long rawVal = -1;
        long unit = 0;
        String display = "";
        for (Proto.Field f : fields) {
            if (f.num == 1 && f.wire == 0) rawVal = f.varint;
            else if (f.num == 2 && f.bytes != null) display = new String(f.bytes, StandardCharsets.UTF_8);
            else if (f.num == 3 && f.wire == 0) unit = f.varint;
        }
        int meters = -1;
        if (!display.isEmpty()) {
            meters = parseDisplayDistance(display, (int) unit);
        }
        if (meters < 0 && rawVal >= 0) {
            meters = toMeters((int) rawVal, (int) unit);
        }
        String label = meters >= 0 ? formatMeters(meters) : display;
        return new ParsedDistance(meters, label);
    }

    private static int parseDisplayDistance(String display, int unit) {
        try {
            String normalized = display.trim().replace(',', '.').replaceAll("[^0-9.]", "");
            if (normalized.isEmpty()) return -1;
            double v = Double.parseDouble(normalized);
            switch (unit) {
                case 1: return (int) Math.round(v);                  // METERS
                case 2:
                case 3: return (int) Math.round(v * 1000.0);         // KILOMETERS / KILOMETERS_P1
                case 4:
                case 5: return (int) Math.round(v * 1609.344);       // MILES / MILES_P1
                case 6: return (int) Math.round(v * 0.3048);         // FEET
                case 7: return (int) Math.round(v * 0.9144);         // YARDS
                default: return -1;
            }
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int toMeters(int val, int unit) {
        switch (unit) {
            case 1: return val;                                       // METERS
            case 2: return val * 1000;                                // KILOMETERS
            case 3: return val * 100;                                 // KILOMETERS_P1 (tenths)
            case 4: return (int) Math.round(val * 1609.344);          // MILES
            case 5: return (int) Math.round(val * 160.9344);          // MILES_P1 (tenths)
            case 6: return (int) Math.round(val * 0.3048);            // FEET
            case 7: return (int) Math.round(val * 0.9144);            // YARDS
            default: return val;
        }
    }

    public static String formatMeters(int meters) {
        if (meters < 0) return "";
        if (meters >= 1000) {
            return String.format(Locale.FRANCE, "%.1f km", meters / 1000.0);
        }
        int rounded = meters >= 100 ? ((meters + 25) / 50) * 50 : meters;
        return rounded + " m";
    }

    private static Proto.Field findFirst(List<Proto.Field> fields, int num) {
        for (Proto.Field f : fields) if (f.num == num) return f;
        return null;
    }

    private static String readString(byte[] msg, int num) {
        return readString(Proto.parse(msg), num);
    }

    private static String readString(List<Proto.Field> fields, int num) {
        Proto.Field f = findFirst(fields, num);
        return (f != null && f.bytes != null) ? new String(f.bytes, StandardCharsets.UTF_8) : "";
    }
}
