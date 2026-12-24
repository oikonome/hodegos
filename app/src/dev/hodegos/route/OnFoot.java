package dev.hodegos.route;

import dev.hodegos.geo.Geo;

/**
 * Tells a rider who walks from one who stands: the speed alone cannot, below {@link OffRoute#MOVING_MPS} it is noise as
 * often as not. Walking = further than {@link #LEFT_M} (or twice the accuracy) from where the rider was up to
 * {@link #WINDOW_MS} ago; to ask for a new route the {@link #SURE_M} and {@link #SURE_WINDOW_MS} count, which a phone at rest does not drift. One wild fix does not count: two fixes in a row must be that far from two places.
 * Only until the rider rides ({@link #RIDING_FIXES}): after that slow is a light, a queue or a stop, where drifting
 * positions look like walking. Plain Java.
 */
final class OnFoot {
    static final double LEFT_M = 25;
    static final long WINDOW_MS = 30_000;
    static final double SURE_M = 50;
    static final long SURE_WINDOW_MS = 60_000;
    /** At this speed the rider is riding: what was before does not count when he then stops at a light. */
    static final double RIDING_MPS = 3;
    /** This many fixes in a row at that speed: the rider is on the scooter, for the rest of the navigation. */
    static final int RIDING_FIXES = 3;
    private static final long STEP_MS = 1000;

    private final double leftM;
    private final long windowMs;
    /** The places of the last windowMs, oldest first from "first" on, round the arrays. */
    private final int keep;
    private final double[] lat, lon;
    private final long[] time;
    private int first, count, far, riding;
    private long last;

    /** sure = {@link #SURE_M} in {@link #SURE_WINDOW_MS}, else {@link #LEFT_M} in {@link #WINDOW_MS}. */
    OnFoot(boolean sure) {
        leftM = sure ? SURE_M : LEFT_M;
        windowMs = sure ? SURE_WINDOW_MS : WINDOW_MS;
        keep = (int) (windowMs / STEP_MS) + 2;
        lat = new double[keep];
        lon = new double[keep];
        time = new long[keep];
    }

    /** The next fix and its speed; true = the rider is walking. */
    boolean update(Fix f, double speedMps) {
        if (riding >= RIDING_FIXES) return false;
        riding = speedMps >= RIDING_MPS ? riding + 1 : 0;
        if (speedMps >= RIDING_MPS || count > 0 && (f.timeMs < last || f.timeMs - last > OffRoute.GAP_MS)) count = far = 0;
        last = f.timeMs;
        if (speedMps >= RIDING_MPS) return false;
        while (count > 0 && f.timeMs - time[first] > windowMs) { first = (first + 1) % keep; count--; }
        double limit = Math.max(leftM, f.hasAccuracy() ? OffRoute.OFF_ACCURACY_FACTOR * f.accuracyM : 0);
        far = count >= 2 && metres(f, first) > limit && metres(f, (first + 1) % keep) > limit ? far + 1 : 0;
        if (count == 0 || count < keep && f.timeMs - time[(first + count - 1) % keep] >= STEP_MS) {
            int at = (first + count++) % keep;
            lat[at] = f.lat;
            lon[at] = f.lon;
            time[at] = f.timeMs;
        }
        return far >= 2;
    }

    private double metres(Fix f, int i) { return Geo.distance(lat[i], lon[i], f.lat, f.lon); }
}
