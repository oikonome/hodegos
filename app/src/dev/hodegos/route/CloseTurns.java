package dev.hodegos.route;

import java.util.ArrayList;
import java.util.List;

/**
 * Takes apart what the routing engine adds up. Two turns to the same side less than {@link #SAME_SIDE_M} apart come
 * from it as one U-turn, two opposite ones less than {@link #OPPOSITE_M} apart as "continue" or "keep left", and every
 * turn of 160 degrees or more is a U-turn to it. {@link #at} looks at the junctions themselves and says each turn as
 * what it is. A turn back over a divided road stays a U-turn. Plain Java.
 */
public final class CloseTurns {
    private CloseTurns() {}

    /** The engine adds up turns this close together, to the same side and to opposite sides. */
    public static final double SAME_SIDE_M = 40, OPPOSITE_M = 20;
    /** A direction change of more than this at a junction is a turn; of less than SLIGHT_DEG a slight one, of more than SHARP_DEG a sharp one. */
    public static final double TURN_DEG = 45, SLIGHT_DEG = 60, SHARP_DEG = 110;
    /** From this on a single corner is a U-turn to the engine. */
    public static final double BACK_DEG = 159;
    /** Two opposite turns closer than this, with no way going straight on at the first, are a crossing with a small offset: "continue" says it. */
    public static final double OFFSET_M = 8;
    /** "Straight on" = within this many degrees. */
    private static final double STRAIGHT_DEG = 30;
    /** A corner drawn with several points: bends without a junction this close after it belong to it. */
    private static final double CORNER_M = 12;

    /** One point of the route as the engine knows it. */
    public static final class Point {
        /** Index of the route point; metres from the start; the turn the route makes there, degrees, right positive. */
        final int index;
        final double along;
        final float turn;
        /** The OSM tags of the way ridden before and after it. */
        final String before, after;
        /** Other ways meet here (some perhaps not to be ridden from here); the angles of those that may be ridden. */
        final boolean junction;
        final List<Float> others;

        public Point(int index, double along, float turn, String before, String after, boolean junction, List<Float> others) {
            this.index = index;
            this.along = along;
            this.turn = turn;
            this.before = before;
            this.after = after;
            this.junction = junction;
            this.others = others;
        }
    }

    /**
     * What to say in place of a U-turn, "continue", "keep" or slight turn of the engine at the first of these points;
     * null = the engine's word is right. p: the points from there on, at least {@link #SAME_SIDE_M} + 12 m of them. The
     * second turn may be one the engine speaks of itself.
     */
    public static List<Maneuver> at(int type, List<Point> p) {
        if (p.isEmpty()) return null;
        Point a = p.get(0);
        List<Maneuver> out = new ArrayList<>();
        if (type != Maneuver.UTURN) {
            int k = Math.abs(a.turn) > TURN_DEG ? next(p, OPPOSITE_M, a.turn < 0) : -1;
            if (k < 0) return null;
            Point b = p.get(k);
            boolean straight = false;
            for (float t : a.others) straight |= Math.abs(t) < STRAIGHT_DEG;
            if (!straight && b.along - a.along < OFFSET_M) return null;
            out.add(new Maneuver(a.index, turn(corner(p, 0))));
            out.add(new Maneuver(b.index, turn(corner(p, k))));
            return out;
        }
        double corner = corner(p, 0);
        if (Math.abs(corner) < TURN_DEG) {
            // a small bend, and the sharp corner after it
            int k = next(p, SAME_SIDE_M, corner > 0);
            if (k < 0) return null;
            if (Math.abs(corner) > 21 && !a.others.isEmpty()) out.add(new Maneuver(a.index, turn(corner)));
            out.add(single(p, k));
            return out;
        }
        int k = Math.abs(corner) < BACK_DEG ? next(p, SAME_SIDE_M, corner > 0) : -1;
        if (k < 0) {
            out.add(single(p, 0));
            return out;
        }
        Point b = p.get(k);
        if (divided(a.before, b.after)) {
            out.add(Maneuver.uturn(a.index, corner > 0));
            return out;
        }
        out.add(new Maneuver(a.index, turn(corner)));
        out.add(new Maneuver(b.index, turn(corner(p, k))));
        return out;
    }

    /** One corner that the engine calls a U-turn: it is one on the same divided road and where no other way goes on. */
    private static Maneuver single(List<Point> p, int k) {
        Point a = p.get(k);
        double corner = corner(p, k);
        if (Math.abs(corner) >= BACK_DEG && (a.others.isEmpty() || divided(a.before, a.after))) return Maneuver.uturn(a.index, corner > 0);
        return new Maneuver(a.index, turn(corner));
    }

    /** The next junction within "far" metres where the route turns to this side; -1 when there is none. */
    private static int next(List<Point> p, double far, boolean right) {
        for (int k = 1; k < p.size() && p.get(k).along - p.get(0).along <= far; k++) {
            Point b = p.get(k);
            double corner = b.junction ? corner(p, k) : 0;
            if (Math.abs(corner) > TURN_DEG) return corner > 0 == right ? k : -1;
        }
        return -1;
    }

    /** The turn at point k with the bends to the same side that belong to it. */
    private static double corner(List<Point> p, int k) {
        double sum = p.get(k).turn;
        for (int i = k + 1; i < p.size() && p.get(i).along - p.get(k).along <= CORNER_M; i++) {
            Point b = p.get(i);
            if (b.junction || b.turn * sum < 0) break;
            sum += b.turn;
        }
        return sum;
    }

    /** Ridden before and after a turn back: the two carriageways of one road. (Not in car parks, where one-way lanes lie side by side.) */
    private static boolean divided(String before, String after) {
        String road = BRouterRouter.tagValue(before, "highway");
        return !road.isEmpty() && !road.equals("service") && !road.endsWith("_link") && road.equals(BRouterRouter.tagValue(after, "highway"))
                && BRouterRouter.oneWay(before) && BRouterRouter.oneWay(after);
    }

    private static int turn(double deg) {
        double d = Math.abs(deg);
        if (d < SLIGHT_DEG) return deg < 0 ? Maneuver.SLIGHT_LEFT : Maneuver.SLIGHT_RIGHT;
        if (d <= SHARP_DEG) return deg < 0 ? Maneuver.LEFT : Maneuver.RIGHT;
        return deg < 0 ? Maneuver.SHARP_LEFT : Maneuver.SHARP_RIGHT;
    }
}
