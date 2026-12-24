package dev.hodegos.route;

/**
 * One instruction on a route: what to do at a route point. Immutable. Plain Java.
 *
 * The type constants are also what {@link dev.hodegos.nav.NavState#maneuver} carries to the dash's arrow
 * drawing, so their numbers must not change meaning.
 */
public final class Maneuver {
    public static final int NONE = 0, STRAIGHT = 1, SLIGHT_LEFT = 2, LEFT = 3, SHARP_LEFT = 4, SLIGHT_RIGHT = 5, RIGHT = 6,
            SHARP_RIGHT = 7, KEEP_LEFT = 8, KEEP_RIGHT = 9, UTURN = 10, ROUNDABOUT = 11, EXIT_LEFT = 12, EXIT_RIGHT = 13,
            ARRIVE = 14;
    /**
     * Not a manoeuvre: a message is shown instead of an instruction ("Finding route", "Rerouting", "No route").
     * The dash's turn picture is then three dots, not an arrow that points somewhere.
     */
    public static final int WAITING = -1;
    /** The highest type number. */
    public static final int LAST = ARRIVE;

    /** Index of the route point where it happens. */
    public final int index;
    /** One of the type constants. */
    public final int type;
    /** Roundabout only: the exit to take, counted from the entry; 0 = unknown. */
    public final int roundaboutExit;
    /** Roundabout only: driven clockwise (left-hand traffic). */
    public final boolean leftHand;
    /** Road before / after the manoeuvre; null when unknown. */
    public final String roadBefore, roadAfter;
    /**
     * Index of the route point where the manoeuvre is over. A roundabout: the point where it is left (the
     * instruction stays on the dash until there); the same as {@link #index} for everything else, and for a
     * roundabout whose extent is not known.
     */
    public final int throughIndex;
    /**
     * Roundabout only: which way the exit lies, seen from the road the rider came in on, in degrees:
     * 0 = straight on, 90 = to the right, -90 = to the left, 180 = back. NaN = unknown. The direction is
     * given as ridden round the ring: turning back in right-hand traffic is
     * -150 (nearly all the way round, anticlockwise), never a value that reads as an early exit on the right.
     * A U-turn: the side it goes to, -90 = left, 90 = right, NaN = the side of the oncoming traffic.
     */
    public final float exitTurn;

    /** The exit number is packed with the exit's direction above this, see {@link #exitCode()}. */
    private static final int CODE_BASE = 1000, TURN_STEP = 15;
    /** The exit code that says only "clockwise": one step past the last direction, so it reads as exit 0, direction unknown. */
    private static final int CLOCKWISE_ONLY = -(1 + 360 / TURN_STEP) * CODE_BASE;

    public Maneuver(int index, int type) { this(index, type, 0, false, null, null); }

    public Maneuver(int index, int type, int roundaboutExit, boolean leftHand, String roadBefore, String roadAfter) {
        this(index, type, roundaboutExit, leftHand, roadBefore, roadAfter, index, Float.NaN);
    }

    /**
     * @param throughIndex route point where a roundabout is left; anything below index means "not known"
     * @param exitTurn     see {@link #exitTurn}; NaN = unknown
     */
    public Maneuver(int index, int type, int roundaboutExit, boolean leftHand, String roadBefore, String roadAfter, int throughIndex, float exitTurn) {
        this.index = index;
        this.type = type;
        this.roundaboutExit = type == ROUNDABOUT ? Math.min(CODE_BASE - 1, Math.max(0, roundaboutExit)) : 0;
        this.leftHand = type == ROUNDABOUT && leftHand;
        this.roadBefore = roadBefore;
        this.roadAfter = roadAfter;
        this.throughIndex = type == ROUNDABOUT && throughIndex > index ? throughIndex : index;
        this.exitTurn = (type == ROUNDABOUT || type == UTURN) && !Float.isNaN(exitTurn) && !Float.isInfinite(exitTurn) ? normalize(exitTurn) : Float.NaN;
    }

    /** A U-turn to this side, whatever side traffic drives on. */
    public static Maneuver uturn(int index, boolean right) { return new Maneuver(index, UTURN, 0, false, null, null, index, right ? 90 : -90); }

    /** The same manoeuvre with road names filled in. */
    public Maneuver named(String before, String after) { return new Maneuver(index, type, roundaboutExit, leftHand, before, after, throughIndex, exitTurn); }

    /** The same roundabout with its extent and the direction of its exit filled in. */
    public Maneuver through(int throughIndex, float exitTurn) { return new Maneuver(index, type, roundaboutExit, leftHand, roadBefore, roadAfter, throughIndex, exitTurn); }

    /** The exit number, negative for a clockwise roundabout. */
    public int signedExit() { return leftHand ? -roundaboutExit : roundaboutExit; }

    /**
     * The exit as NavState.roundaboutExit carries it to the arrow drawing: {@link #signedExit()} when the
     * direction of the exit is not known, else the number packed with the direction ({@link #exitCode(int, boolean, float)}).
     */
    public int exitCode() { return exitCode(roundaboutExit, leftHand, exitTurn); }

    /**
     * An exit number and the direction of the exit road in one int, so the arrow can be drawn the way the
     * roundabout really lies without another field on the way to the dash: sign = clockwise roundabout;
     * magnitude below 1000 = just the exit number (direction unknown); else 1000 x (1 + direction in steps of
     * 15 degrees clockwise from straight on, 0 to 23) + exit number. Read back with {@link #exitNumber} and
     * {@link #exitTurn(int)}. Neither number nor direction known on a clockwise roundabout: {@link #CLOCKWISE_ONLY}.
     */
    public static int exitCode(int exit, boolean leftHand, float exitTurn) {
        int n = Math.min(CODE_BASE - 1, Math.max(0, exit));
        if (n == 0 && leftHand && (Float.isNaN(exitTurn) || Float.isInfinite(exitTurn))) return CLOCKWISE_ONLY;
        if (!Float.isNaN(exitTurn) && !Float.isInfinite(exitTurn)) {
            int slot = Math.floorMod(Math.round(normalize(exitTurn) / TURN_STEP), 360 / TURN_STEP);
            n += CODE_BASE * (1 + slot);
        }
        return leftHand ? -n : n;
    }

    /** The exit number in an exit code or a plain signed exit: 0 = unknown, never negative. */
    public static int exitNumber(int code) { return Math.abs(code) % CODE_BASE; }

    /** The exit's direction in an exit code, degrees -165 to 180 (0 = straight on, 90 = right); NaN when the code holds none. */
    public static float exitTurn(int code) {
        int slot = Math.abs(code) / CODE_BASE - 1;
        if (slot < 0 || slot >= 360 / TURN_STEP) return Float.NaN;
        int deg = slot * TURN_STEP;
        return deg > 180 ? deg - 360 : deg;
    }

    /** Degrees into -180 (exclusive) to 180. */
    private static float normalize(float deg) {
        float d = deg % 360;
        if (d > 180) d -= 360;
        if (d <= -180) d += 360;
        return d;
    }

    /** Short instruction for the dash's road-name slot when the road has no name: "Turn left", "Roundabout, exit 2". */
    public String text() { return text(type, roundaboutExit); }

    /** Short plain-English instruction for a manoeuvre type; "" for NONE or an unknown number. The exit may be a plain number or an exit code. */
    public static String text(int type, int roundaboutExit) {
        switch (type) {
            case STRAIGHT: return "Continue";
            case SLIGHT_LEFT: return "Slight left";
            case LEFT: return "Turn left";
            case SHARP_LEFT: return "Sharp left";
            case SLIGHT_RIGHT: return "Slight right";
            case RIGHT: return "Turn right";
            case SHARP_RIGHT: return "Sharp right";
            case KEEP_LEFT: return "Keep left";
            case KEEP_RIGHT: return "Keep right";
            case UTURN: return "Make a U-turn";
            case ROUNDABOUT: return exitNumber(roundaboutExit) > 0 ? "Roundabout, exit " + exitNumber(roundaboutExit) : "Roundabout";
            case EXIT_LEFT: case EXIT_RIGHT: return "Take the exit";
            case ARRIVE: return "Arrive";
            default: return "";
        }
    }

    @Override public String toString() { return "#" + index + " " + text(); }
}
