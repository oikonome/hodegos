package dev.hodegos.nav;

import dev.hodegos.route.Maneuver;
import java.util.ArrayList;
import java.util.List;

/**
 * The shape of the turn arrow for each manoeuvre type, as plain geometry in a 265 x 265 square (the dash's
 * next-turn image; x to the right, y down). A source may know what the manoeuvre is but have no
 * picture of it; the app then draws its own: NavRenderer strokes and fills what this class describes.
 * Left-hand shapes are the right-hand ones mirrored. Plain Java.
 */
public final class ArrowArt {
    private ArrowArt() {}

    public static final int SIZE = 265;
    /** Line widths the shapes are designed for: the arrow itself, and the pale "other road" lines. */
    public static final float STROKE = 26, FAINT_STROKE = 18;

    private static final float C = SIZE / 2f, BOTTOM = 215;
    private static final float HEAD_LEN = 34, HEAD_HALF = 29;

    /** What to draw, back to front: ring, faint lines, main lines, filled shapes, label. */
    public static final class Art {
        /** Open lines as x0,y0,x1,y1,...: the arrow's shaft, drawn {@link #STROKE} wide with round ends and corners. */
        public final List<float[]> main = new ArrayList<>();
        /** Open lines drawn paler and thinner under the arrow: the road not taken. */
        public final List<float[]> faint = new ArrayList<>();
        /** Closed shapes as x0,y0,x1,y1,..., filled in the arrow's colour: arrow heads, the flag. */
        public final List<float[]> fills = new ArrayList<>();
        /** A pale circle outline {centre x, centre y, radius} (the roundabout), or null. */
        public float[] ring;
        /** Text centred on labelX, labelY (the roundabout exit number), or null. */
        public String label;
        public float labelX, labelY;

        /** Every number of the shape as text: two shapes are the same drawing exactly when these are equal. */
        public String signature() {
            StringBuilder sb = new StringBuilder();
            part(sb, 'm', main);
            part(sb, 'f', faint);
            part(sb, 'p', fills);
            if (ring != null) sb.append("r").append(Math.round(ring[0])).append(',').append(Math.round(ring[1])).append(',').append(Math.round(ring[2]));
            if (label != null) sb.append('t').append(label).append('@').append(Math.round(labelX)).append(',').append(Math.round(labelY));
            return sb.toString();
        }

        private static void part(StringBuilder sb, char tag, List<float[]> lines) {
            for (float[] l : lines) {
                sb.append(tag);
                for (float v : l) sb.append(Math.round(v * 10)).append(' ');
            }
        }

        /** {left, top, right, bottom} of every point (line widths not included); null when empty. */
        public float[] bounds() {
            float[] b = {Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE};
            grow(b, main);
            grow(b, faint);
            grow(b, fills);
            if (ring != null) {
                b[0] = Math.min(b[0], ring[0] - ring[2]); b[1] = Math.min(b[1], ring[1] - ring[2]);
                b[2] = Math.max(b[2], ring[0] + ring[2]); b[3] = Math.max(b[3], ring[1] + ring[2]);
            }
            return b[0] > b[2] ? null : b;
        }

        private static void grow(float[] b, List<float[]> lines) {
            for (float[] l : lines) for (int i = 0; i + 1 < l.length; i += 2) {
                b[0] = Math.min(b[0], l[i]); b[1] = Math.min(b[1], l[i + 1]);
                b[2] = Math.max(b[2], l[i]); b[3] = Math.max(b[3], l[i + 1]);
            }
        }

        public boolean isEmpty() { return main.isEmpty() && fills.isEmpty(); }
    }

    /**
     * The drawing for a manoeuvre.
     *
     * @param maneuver       a {@link Maneuver} type constant; {@link Maneuver#WAITING} gives three dots, anything unknown the straight arrow
     * @param roundaboutExit for a roundabout: the exit number, negative for a clockwise (left-hand traffic)
     *                       roundabout, 0 = unknown; or an exit code that also holds the direction of the exit
     *                       ({@link Maneuver#exitCode()}), which is then drawn where it really is.
     *                       For a U-turn: negative = to the right (left-hand traffic)
     */
    public static Art of(int maneuver, int roundaboutExit) {
        return of(maneuver, Maneuver.exitNumber(roundaboutExit), Maneuver.exitTurn(roundaboutExit), roundaboutExit < 0);
    }

    /**
     * The drawing for a manoeuvre, a roundabout's exit at its real direction.
     *
     * @param signedExit the exit number, negative for a clockwise roundabout, 0 = unknown
     * @param exitTurn   which way the exit road points seen from the road in, degrees: 0 = straight on, 90 = right,
     *                   -90 = left; NaN = unknown (the exit is then placed by its number, as on a four-road roundabout)
     */
    public static Art of(int maneuver, int signedExit, float exitTurn) {
        return of(maneuver, Math.abs(signedExit), exitTurn, signedExit < 0);
    }

    /** left: a clockwise roundabout, a U-turn to the right. */
    private static Art of(int maneuver, int exit, float exitTurn, boolean left) {
        switch (maneuver) {
            case Maneuver.SLIGHT_RIGHT: return turn(45, 160, 70);
            case Maneuver.RIGHT: return turn(90, 150, 62);
            case Maneuver.SHARP_RIGHT: return turn(135, 92, 70);
            case Maneuver.SLIGHT_LEFT: return mirror(turn(45, 160, 70));
            case Maneuver.LEFT: return mirror(turn(90, 150, 62));
            case Maneuver.SHARP_LEFT: return mirror(turn(135, 92, 70));
            case Maneuver.KEEP_RIGHT: return fork(28, 28, 75);
            case Maneuver.KEEP_LEFT: return mirror(fork(28, 28, 75));
            case Maneuver.EXIT_RIGHT: return fork(38, 0, 95);
            case Maneuver.EXIT_LEFT: return mirror(fork(38, 0, 95));
            case Maneuver.UTURN: return left ? mirror(uturn()) : uturn();
            case Maneuver.ROUNDABOUT: return left ? mirror(roundabout(exit, -exitTurn)) : roundabout(exit, exitTurn);
            case Maneuver.ARRIVE: return flag();
            case Maneuver.WAITING: return dots();
            default: return straight();
        }
    }

    // ---------------------------------------------------------------- shapes (all drawn for the right-hand case)

    private static Art straight() {
        Art a = new Art();
        a.main.add(new float[] {C, BOTTOM, C, 88});
        head(a, C, 88, 0);
        return a;
    }

    /** Up from the bottom to a corner at height cornerY, then "length" on at "degrees" to the right of straight on. */
    private static Art turn(double degrees, float cornerY, float length) {
        Art a = new Art();
        float ex = C + length * sin(degrees), ey = cornerY - length * cos(degrees);
        a.main.add(new float[] {C, BOTTOM, C, cornerY, ex, ey});
        head(a, ex, ey, degrees);
        return centred(a);
    }

    /** A fork: the arrow bears right by "degrees"; the road not taken (pale) bears left by "otherDegrees" for "otherLength". */
    private static Art fork(double degrees, double otherDegrees, float otherLength) {
        Art a = new Art();
        float cornerY = 150, length = 72;
        float ex = C + length * sin(degrees), ey = cornerY - length * cos(degrees);
        a.faint.add(new float[] {C, cornerY, C - otherLength * sin(otherDegrees), cornerY - otherLength * cos(otherDegrees)});
        a.main.add(new float[] {C, BOTTOM, C, cornerY, ex, ey});
        head(a, ex, ey, degrees);
        return centred(a);
    }

    /** Up on the right, round over the top, back down on the left. */
    private static Art uturn() {
        Art a = new Art();
        float r = 42.5f, top = 118;
        List<Float> p = new ArrayList<>();
        p.add(C + r); p.add(BOTTOM);
        for (int deg = 0; deg <= 180; deg += 15) { p.add(C + r * cos(deg)); p.add(top - r * sin(deg)); }
        p.add(C - r); p.add(152f);
        a.main.add(array(p));
        head(a, C - r, 152, 180);
        return a;
    }

    /**
     * In at the bottom, round the ring anticlockwise (right-hand traffic) to the exit, out along the exit road.
     * With the exit's direction known (exitTurn, degrees to the right of straight on) the arrow leaves there,
     * in steps of 15 degrees, 45 to 330 degrees round the ring from the road in (turning back, exitTurn 180 or
     * -150 and beyond, is drawn as nearly the whole circle). Without it the exits are drawn as on a
     * four-road roundabout: 1 = right, 2 = straight on, 3 = left; 4 and more leave down-left (nearly back);
     * 0 (unknown) is drawn as straight on without a number.
     */
    private static Art roundabout(int exit, float exitTurn) {
        Art a = new Art();
        float cy = 120, r = 46;
        a.ring = new float[] {C, cy, r};
        int sweep = exit <= 0 ? 180 : exit <= 3 ? exit * 90 : 315;
        if (!Float.isNaN(exitTurn)) {
            int round = Math.floorMod(180 - Math.round(exitTurn / 15) * 15, 360);
            // straight back (0) is all the way round: nobody leaves a roundabout where they came in without riding round it
            sweep = round == 0 ? 330 : Math.max(45, Math.min(330, round));
        }
        List<Float> p = new ArrayList<>();
        p.add(C); p.add(BOTTOM);
        // angle 0 is the bottom of the ring, growing anticlockwise on the dash (towards the right first)
        for (int deg = 0; deg < sweep; deg += 15) { p.add(C + r * sin(deg)); p.add(cy + r * cos(deg)); }
        p.add(C + r * sin(sweep)); p.add(cy + r * cos(sweep));
        float out = r + 22;
        float ex = C + out * sin(sweep), ey = cy + out * cos(sweep);
        p.add(ex); p.add(ey);
        a.main.add(array(p));
        // the exit road points away from the centre: "degrees right of straight up" of that direction
        head(a, ex, ey, 180 - sweep);
        if (exit > 0) {
            a.label = String.valueOf(exit);
            a.labelX = C;
            a.labelY = cy;
        }
        return a;
    }

    /** Nothing to point at yet (a route is being computed): three dots in a row. */
    private static Art dots() {
        Art a = new Art();
        for (int i = -1; i <= 1; i++) {
            float cx = C + i * 58, r = 17;
            float[] p = new float[24];
            for (int k = 0; k < 12; k++) { p[2 * k] = cx + r * cos(k * 30); p[2 * k + 1] = C + r * sin(k * 30); }
            a.fills.add(p);
        }
        return a;
    }

    /** Destination: a flag on a pole. */
    private static Art flag() {
        Art a = new Art();
        a.main.add(new float[] {98, BOTTOM, 98, 62});
        a.fills.add(new float[] {111, 56, 196, 92, 111, 128});
        return a;
    }

    // ---------------------------------------------------------------- helpers

    /** An arrow head whose base is centred on x,y, pointing "degrees" to the right of straight up. */
    private static void head(Art a, float x, float y, double degrees) {
        float dx = sin(degrees), dy = -cos(degrees);        // unit vector of the direction
        a.fills.add(new float[] {
                x - dy * HEAD_HALF, y + dx * HEAD_HALF,
                x + dx * HEAD_LEN, y + dy * HEAD_LEN,
                x + dy * HEAD_HALF, y - dx * HEAD_HALF});
    }

    /** Moved sideways so the arrow (not the pale road) sits in the middle of the square. */
    private static Art centred(Art a) {
        float[] range = {Float.MAX_VALUE, -Float.MAX_VALUE};
        xRange(a.main, range);
        xRange(a.fills, range);
        float shift = C - (range[0] + range[1]) / 2;
        // x -> 1 * x + shift
        mapX(a.main, 1, shift);
        mapX(a.fills, 1, shift);
        mapX(a.faint, 1, shift);
        return a;
    }

    /** The same drawing flipped left to right (the label stays readable: only its place moves). */
    private static Art mirror(Art a) {
        // x -> -1 * x + SIZE
        mapX(a.main, -1, SIZE);
        mapX(a.fills, -1, SIZE);
        mapX(a.faint, -1, SIZE);
        if (a.ring != null) a.ring[0] = SIZE - a.ring[0];
        a.labelX = SIZE - a.labelX;
        return a;
    }

    private static void xRange(List<float[]> lines, float[] range) {
        for (float[] l : lines) for (int i = 0; i < l.length; i += 2) {
            range[0] = Math.min(range[0], l[i]);
            range[1] = Math.max(range[1], l[i]);
        }
    }

    private static void mapX(List<float[]> lines, float factor, float add) {
        for (float[] l : lines) for (int i = 0; i < l.length; i += 2) l[i] = factor * l[i] + add;
    }

    private static float sin(double degrees) { return (float) Math.sin(Math.toRadians(degrees)); }
    private static float cos(double degrees) { return (float) Math.cos(Math.toRadians(degrees)); }

    private static float[] array(List<Float> p) {
        float[] out = new float[p.size()];
        for (int i = 0; i < out.length; i++) out[i] = p.get(i);
        return out;
    }
}
