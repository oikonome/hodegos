package dev.hodegos.route;

/**
 * Finds where on the route a position fix is: metres from the start, and metres off the line.
 *
 * It looks only near the previous match ({@link #BACK_M} behind to {@link #AHEAD_M} ahead, further ahead when
 * time has passed without a fix), so a road that crosses or runs beside a later part of the route cannot
 * steal the position. Inside that window the position is expected to go on from where it was: a place further
 * ahead than the rider can have got (speed x time + {@link #CONTINUE_M}) is taken only when it is clearly
 * better ({@link #JUMP_MARGIN_M}), and a fix taken standing still ({@link #MOVING_MPS}) never moves the match
 * back and takes it at most {@link #HOLD_M} on from where the rider stopped, whatever else is near: the other
 * carriageway, the next leg of a switchback, the place where a loop ramp crosses itself; position noise at a
 * junction then cannot move the rider to and fro across it. (A rider whose fixes end up {@link #HOLD_RELEASE_M}
 * from that place {@link #HOLD_RELEASE_FIXES} times in a row is moving after all, whatever the speed says.) When nothing in the window is close ("a miss") it
 * looks wider and then at the whole route. A candidate is scored by its distance plus a penalty for pointing
 * another way than the fix moves, which is what tells the two sides of a hairpin apart. The first fix on a
 * route is looked for on the whole route, but the route's first stretch is preferred: a route begins where
 * the rider is.
 *
 * One instance per route, driven from one thread; {@link #match} returns the same object every time
 * (nothing is allocated per fix). Plain Java.
 */
public final class RouteMatcher {
    /** The normal search window around the previous match, metres along the route. */
    public static final double BACK_M = 50, AHEAD_M = 300;
    /** The window after a miss. */
    public static final double WIDE_BACK_M = 200, WIDE_AHEAD_M = 1500;
    /** The window grows ahead by this much per second since the previous match (a tunnel, a GPS gap). */
    public static final double AHEAD_PER_SECOND_M = 40;
    /** A best candidate further off than max(MISS_M, 2 x accuracy) is a miss: search wider. */
    public static final double MISS_M = 60;
    /** Score penalty in metres for a segment pointing opposite to the fix's bearing (in proportion for less). */
    public static final double BEARING_PENALTY_M = 40;
    /** The bearing of a fix is used only above this speed: below it, it is noise. */
    public static final double MOVING_MPS = 2;
    /** A candidate outside the normal window, or further ahead in it than the rider can have ridden, must be this much better to be taken. */
    public static final double JUMP_MARGIN_M = 10;
    /** "Further than the rider can have ridden" = more than speed x time since the previous fix + this, metres. */
    public static final double CONTINUE_M = 30;
    /** The first fix on a route is matched within this many metres of its beginning unless a place further on is clearly better. */
    public static final double FIRST_M = 50;
    /** Fixes below MOVING_MPS are matched from the previous match up to this many metres beyond the place where the rider stopped (plus what the speed allows). */
    public static final double HOLD_M = 10;
    /** ... until this many fixes in a row lie further than this (or twice their accuracy) from the held match: then the rider has moved. */
    public static final double HOLD_RELEASE_M = 25;
    public static final int HOLD_RELEASE_FIXES = 3;
    /** ... unless more time than this has passed since the previous fix (a GPS gap: the rider may be anywhere ahead). */
    public static final long HOLD_MAX_GAP_MS = 5000;

    private static final double M_PER_DEG = 111_195;

    /** The result; valid until the next {@link #match} call. */
    public static final class Match {
        /** Metres from the start of the route to the matched point. */
        public double alongM;
        /** Metres between the fix and the matched point. */
        public double offM;
        /** Route segment (index of its first point) the matched point is on. */
        public int segment;
        /** Direction of the route there, degrees clockwise from north. */
        public double routeBearing;
        /** Degrees (0 to 180) between the fix's bearing and the route's; NaN when the fix has no bearing. */
        public double bearingDiff;
        /** The whole route was searched for this fix. */
        public boolean searchedAll;
    }

    private final Route route;
    private final Match m = new Match();
    private boolean have;
    private long lastTimeMs;
    private double lastSpeed;
    /** Standing: the furthest the match may go (where the rider stopped + HOLD_M + what was crept since); NaN while moving. Fixes far from the held match, in a row. */
    private double holdTo = Double.NaN;
    private int holdFar;

    // the fix being matched, and the best candidate of the search in progress
    private double fLat, fLon, cosLat, fBearing;
    private boolean useBearing;
    private double cScore, cAlong, cOff, cBearing;
    private int cSeg;

    public RouteMatcher(Route route) { this.route = route; }

    /** Forget the previous match: the next fix is looked for on the whole route. */
    public void reset() { have = false; holdTo = Double.NaN; holdFar = 0; }

    public Match match(Fix f) {
        fLat = f.lat;
        fLon = f.lon;
        cosLat = Math.cos(Math.toRadians(f.lat));
        useBearing = f.hasBearing() && f.hasSpeed() && f.speedMps >= MOVING_MPS;
        fBearing = f.bearingDeg;
        double end = route.totalMeters;
        // how fast the rider may have been since the previous fix: the faster of the two fixes; unknown = fast
        double speed = f.hasSpeed() ? Math.max(0, f.speedMps) : AHEAD_PER_SECOND_M;
        m.searchedAll = false;
        if (!have) {
            search(0, FIRST_M);
            take();
            search(0, end);
            m.searchedAll = true;
            if (cScore < score(m) - JUMP_MARGIN_M) take();
        } else {
            long gapMs = Math.max(0, f.timeMs - lastTimeMs);
            double dt = gapMs / 1000.0, from = m.alongM, reach = Math.max(speed, lastSpeed) * dt;
            boolean standing = f.hasSpeed() && f.speedMps < MOVING_MPS && gapMs <= HOLD_MAX_GAP_MS;
            if (standing) {
                // standing (or creeping): the position stays where it was, wherever the fix drifts to, and never goes back
                holdTo = Double.isNaN(holdTo) ? from + HOLD_M + reach : holdTo + reach;
                search(from, Math.max(from, Math.min(holdTo, from + HOLD_M + reach)));
                take();
                double far = Math.max(HOLD_RELEASE_M, f.hasAccuracy() ? 2 * f.accuracyM : 0);
                holdFar = m.offM > far ? holdFar + 1 : 0;
                // the fixes have left that place although the speed says standing: the rider is moving
                if (holdFar >= HOLD_RELEASE_FIXES) standing = false;
            }
            if (!standing) {
                holdTo = Double.NaN;
                holdFar = 0;
                double window = from + AHEAD_M + dt * AHEAD_PER_SECOND_M, near = Math.min(window, from + reach + CONTINUE_M);
                search(from - BACK_M, near);
                take();
                if (near < window && near < end) {
                    search(near, window);
                    if (cScore < score(m) - JUMP_MARGIN_M) take();
                }
                double miss = Math.max(MISS_M, f.hasAccuracy() ? 2 * f.accuracyM : 0);
                if (m.offM > miss) {
                    search(from - WIDE_BACK_M, from + WIDE_AHEAD_M + dt * AHEAD_PER_SECOND_M);
                    if (cScore < score(m) - JUMP_MARGIN_M) take();
                    if (m.offM > miss) {
                        search(0, end);
                        m.searchedAll = true;
                        if (cScore < score(m) - JUMP_MARGIN_M) take();
                    }
                }
            }
        }
        m.bearingDiff = f.hasBearing() ? diff(f.bearingDeg, m.routeBearing) : Double.NaN;
        have = true;
        lastTimeMs = f.timeMs;
        lastSpeed = speed;
        return m;
    }

    private double score(Match x) { return x.offM + (useBearing ? BEARING_PENALTY_M * diff(fBearing, x.routeBearing) / 180 : 0); }

    private void take() {
        m.alongM = cAlong;
        m.offM = cOff;
        m.segment = cSeg;
        m.routeBearing = cBearing;
    }

    /**
     * Best candidate between two distances along the route (clamped to the route) into the c* fields.
     * Flat-earth arithmetic around the fix: exact enough within a few km, and only nearby candidates can win.
     */
    private void search(double fromAlong, double toAlong) {
        double lo = Math.max(0, Math.min(route.totalMeters, fromAlong)), hi = Math.max(lo, Math.min(route.totalMeters, toAlong));
        int fromSeg = route.segmentAt(lo), toSeg = route.segmentAt(hi);
        cScore = Double.MAX_VALUE;
        double ax = (route.lon(fromSeg) - fLon) * cosLat * M_PER_DEG, ay = (route.lat(fromSeg) - fLat) * M_PER_DEG;
        for (int i = fromSeg; i <= toSeg; i++) {
            double bx = (route.lon(i + 1) - fLon) * cosLat * M_PER_DEG, by = (route.lat(i + 1) - fLat) * M_PER_DEG;
            double dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
            double t = len2 <= 0 ? 0 : -(ax * dx + ay * dy) / len2;
            double m0 = route.metersAt(i), len = route.metersAt(i + 1) - m0;
            // the part of the segment inside the range
            double tMin = 0, tMax = 1;
            if (len > 0) {
                if (i == fromSeg) tMin = Math.max(0, Math.min(1, (lo - m0) / len));
                if (i == toSeg) tMax = Math.max(tMin, Math.min(1, (hi - m0) / len));
            }
            if (t < tMin) t = tMin; else if (t > tMax) t = tMax;
            double px = ax + t * dx, py = ay + t * dy;
            double d = Math.sqrt(px * px + py * py);
            // a segment that cannot win even with a perfect bearing needs no trigonometry
            if (d < cScore) {
                double bearing = len2 <= 0 ? 0 : (Math.toDegrees(Math.atan2(dx, dy)) + 360) % 360;
                double s = d + (useBearing && len2 > 0 ? BEARING_PENALTY_M * diff(fBearing, bearing) / 180 : 0);
                if (s < cScore) {
                    cScore = s;
                    cOff = d;
                    cSeg = i;
                    cBearing = bearing;
                    cAlong = m0 + t * len;
                }
            }
            ax = bx;
            ay = by;
        }
    }

    /** Degrees between two bearings, 0 to 180. */
    public static double diff(double a, double b) {
        double d = Math.abs(a - b) % 360;
        return d > 180 ? 360 - d : d;
    }
}
