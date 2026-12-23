package dev.hodegos.geo;

/**
 * Where along a drawn road its name goes, and in which direction, so that it does not read upside down. The name
 * sits in the middle of the road; on a road that turns back on itself (a hairpin, a loop) half of it would stand on
 * its head there whichever way it is written, and it moves along to a stretch where it does not. A road without such
 * a stretch gets no name. The same road gives the same answer in every tile it is drawn in. Plain Java, self-tested.
 */
public final class LabelLine {
    /** This share of a name may be upside down (about a letter) ... */
    public static final double MAX_UPSIDE_DOWN = 0.06;
    /** ... and a direction counts as that when it points to the left by more than this times its rise: a road straight up the screen, or nearly, is fine either way. */
    public static final double STEEP = 0.25;

    /** The text runs from the line's last point to its first. */
    public final boolean backwards;
    /** Pixels from where the text's direction begins (the last point when backwards) to the text. */
    public final float offset;

    private LabelLine(boolean backwards, double offset) { this.backwards = backwards; this.offset = (float) offset; }

    /**
     * @param xy     the line's points in screen pixels, x and y in turn (y grows downwards)
     * @param points how many of them
     * @param width  of the text, pixels
     * @return null when the line is shorter than the text or the text would be upside down everywhere
     */
    public static LabelLine place(float[] xy, int points, double width) {
        double length = 0;
        for (int i = 1; i < points; i++) length += Math.hypot(xy[2 * i] - xy[2 * i - 2], xy[2 * i + 1] - xy[2 * i - 1]);
        double room = (length - width) / 2;
        if (!(width > 0) || !(room >= 0)) return null;
        // from the middle outwards, a quarter of the text at a time
        int steps = (int) Math.min(200, Math.ceil(room / (width / 4)));
        for (int k = 0; k <= 2 * steps; k++) {
            double shift = Math.min(room, (k + 1) / 2 * (width / 4)), from = room + (k % 2 == 0 ? shift : -shift);
            double[] s = stretch(xy, points, from, from + width);
            if (Math.min(s[0], s[1]) > MAX_UPSIDE_DOWN * width) continue;
            boolean back;
            if (Math.abs(s[0] - s[1]) > 1e-3 * width) back = s[1] < s[0];
            // a road that runs up the screen reads from the bottom up, always the same way
            else back = Math.abs(s[2]) < STEEP * Math.abs(s[3]) ? s[3] > 0 : s[2] < 0;
            return new LabelLine(back, back ? length - from - width : from);
        }
        return null;
    }

    /** The line between two distances from its start: {pixels upside down when read along it, and when read back, dx, dy from end to end}. */
    private static double[] stretch(float[] xy, int points, double from, double to) {
        double[] s = new double[4];
        double run = 0;
        for (int i = 1; i < points && run < to; i++) {
            double dx = xy[2 * i] - xy[2 * i - 2], dy = xy[2 * i + 1] - xy[2 * i - 1], len = Math.hypot(dx, dy);
            double part = Math.min(to, run + len) - Math.max(from, run);
            run += len;
            if (len <= 0 || part <= 0) continue;
            if (dx < -STEEP * Math.abs(dy)) s[0] += part;
            if (dx > STEEP * Math.abs(dy)) s[1] += part;
            s[2] += dx * part / len;
            s[3] += dy * part / len;
        }
        return s;
    }

    /** Points along the text, one every step pixels from its beginning to its end: {x, y, x, y, ...}. */
    public static float[] along(float[] xy, int points, LabelLine at, double width, double step) {
        int n = (int) Math.ceil(width / step) + 1, k = 0;
        float[] out = new float[2 * n];
        double run = 0;
        for (int i = 1; i < points && k < n; i++) {
            int a = at.backwards ? points - i : i - 1, b = at.backwards ? a - 1 : i;
            double dx = xy[2 * b] - xy[2 * a], dy = xy[2 * b + 1] - xy[2 * a + 1], len = Math.hypot(dx, dy);
            for (double d; k < n && (d = at.offset + Math.min(width, k * step) - run) <= len; k++) {
                double part = len > 0 ? Math.max(0, d / len) : 0;
                out[2 * k] = (float) (xy[2 * a] + dx * part);
                out[2 * k + 1] = (float) (xy[2 * a + 1] + dy * part);
            }
            run += len;
        }
        return k == n ? out : java.util.Arrays.copyOf(out, 2 * k);
    }

    /** Do two texts come closer to each other than this (their points from {@link #along})? */
    public static boolean touch(float[] a, float[] b, double distance) {
        for (int i = 0; i + 1 < a.length; i += 2) for (int j = 0; j + 1 < b.length; j += 2)
            if (Math.hypot(a[i] - b[j], a[i + 1] - b[j + 1]) < distance) return true;
        return false;
    }
}
