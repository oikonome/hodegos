package dev.hodegos.route;

import dev.hodegos.geo.Geo;

/**
 * Decides when the rider has left the route and a new one should be computed.
 *
 * Leaving the route means: further from it than max({@link #OFF_MIN_M}, {@link #OFF_ACCURACY_FACTOR} x the
 * fix's accuracy) for {@link #OFF_FIXES} fixes in a row while moving, or riding against the route's direction
 * for {@link #WRONG_WAY_MS}. A fix with poor accuracy ({@link #BAD_ACCURACY_M}) changes nothing. Nothing is
 * decided without a fix, so during a GPS loss the state simply stays as it is. Reroutes are at least
 * {@link #MIN_GAP_MS} apart, and after a failed one the wait grows ({@link #FAIL_BACKOFF_MS}).
 * A route begins on the nearest road, which may be some way from where the rider stands (a car park, a
 * driveway): until the rider has reached a new route once, being off it is not held against them for
 * {@link #START_GRACE_MS} of riding (standing does not use the time up; longer while they keep getting
 * nearer), unless they get {@link #START_GRACE_EXTRA_M} further from it than they began.
 * A route that begins with a U-turn ({@link Route#startsWithUturn}: the way back is the best way) is ridden
 * against, or ridden away from past its first point, until the rider turns round. The dash says "Make a
 * U-turn" meanwhile and is not disturbed with "Rerouting": {@link #update} never asks for a route then, but
 * {@link #recheck} says that one should be asked for quietly every {@link #UTURN_RECHECK_MS}, to be used in
 * place of this one (the way ahead may have become the better one). A rider who has turned off onto another
 * road, beside a later part of the route, is judged as on any route.
 * Aboard a ferry ({@link #FERRY_ABOARD_M}) nothing is decided until the route is on a road again.
 *
 * All times are fix times. One instance per navigation, one thread. Plain Java.
 */
public final class OffRoute {
    /** Off the route = further than this, or than OFF_ACCURACY_FACTOR times the fix's accuracy if that is more. */
    public static final double OFF_MIN_M = 35, OFF_ACCURACY_FACTOR = 2;
    /** This many off-route fixes in a row (while moving) ask for a reroute. */
    public static final int OFF_FIXES = 4;
    /** Slower than this is standing, unless the places show that the rider walks ({@link OnFoot}): position noise, no reroute. */
    public static final double MOVING_MPS = 2;
    /** Riding the wrong way = bearing at least this far from the route's, for this long. */
    public static final double WRONG_WAY_DEG = 135;
    public static final long WRONG_WAY_MS = 8000;
    /** A fix with an accuracy worse than this never counts towards a reroute. */
    public static final double BAD_ACCURACY_M = 50;
    /** No two reroutes closer together than this. */
    public static final long MIN_GAP_MS = 8000;
    /** Wait after the first, second, third and later failed reroute in a row. */
    public static final long[] FAIL_BACKOFF_MS = {15_000, 30_000, 60_000};
    /** Fixes further apart than this are not "in a row" in time: the wrong-way clock starts again. */
    public static final long GAP_MS = 5000;
    /** On a new route: this long to reach it before "off the route" counts, unless the distance to it grows by this much. */
    public static final long START_GRACE_MS = 30_000;
    public static final double START_GRACE_EXTRA_M = 75;
    /** ... and for longer than that while the rider keeps getting nearer: at least this many metres nearer within this much riding time. */
    public static final double APPROACH_STEP_M = 5;
    public static final long APPROACH_MS = 10_000;
    /** On a route that begins with a U-turn the rider has not made: a route is asked for again, quietly, this often. */
    public static final long UTURN_RECHECK_MS = 10_000;
    /** "At the start" of such a route: matched within this many metres of its first point along the route (riding on past it matches the first point itself). */
    public static final double UTURN_START_M = 10;
    /** On the line of such a route, "turned round" = heading within this many degrees of the route's direction (a corner taken while riding on is not a U-turn). */
    public static final double UTURN_TURNED_DEG = 45;
    /** Past that first point and off the line: the rider has turned round once the distance to it has shrunk by this much (and rides on again once it has grown by as much). */
    public static final double UTURN_RETURN_M = 15;

    /** Aboard = this far along a ferry of the route (one who does not board and rides off along the shore gets a new route) ... */
    public static final double FERRY_ABOARD_M = 200;
    /** ... until a road is reached, or this far from the ferry's line: then it is another ferry. */
    public static final double FERRY_OFF_M = 2000;
    /** ... or the speed rises by this much within the last ASHORE_FIXES fixes and stays there for three: no ferry does that, the rider is ashore and rides. */
    public static final double ASHORE_FASTER_MPS = 5;
    private static final int ASHORE_FIXES = 12;
    /** ... or this many fixes in a row this fast so near the landing: a ferry comes in slowly there. For one who has no positions on the car deck, or pulls away gently. */
    public static final double LANDING_M = 400, LANDING_MPS = 8;
    private static final int LANDING_FIXES = 4;
    /** No clear position for this long before the first one on the ferry's line: the rider boarded meanwhile. */
    private static final long BOARDING_MS = 60_000;

    /** Tells riding away from a point from coming back to it, by the distance at each fix, with {@link #UTURN_RETURN_M} of slack against noise. */
    static final class Away {
        private boolean returning;
        private double extreme = Double.NaN;

        /** The distance now; true = coming back. */
        boolean returning(double distance) {
            if (Double.isNaN(extreme)) extreme = distance;
            if (!returning) {
                extreme = Math.max(extreme, distance);
                if (distance < extreme - UTURN_RETURN_M) { returning = true; extreme = distance; }
            } else {
                extreme = Math.min(extreme, distance);
                if (distance > extreme + UTURN_RETURN_M) { returning = false; extreme = distance; }
            }
            return returning;
        }
    }

    private int offCount, failures;
    private long wrongSince = -1, notBefore = Long.MIN_VALUE;
    private boolean havePrev;
    /** The rider has been on the current route; before that: how long they have been riding towards it and how far off its first fix was. */
    private boolean reached, started;
    private long graceMs, nearestAtMs;
    private double startOff, nearest = Double.NaN;
    private double prevLat, prevLon;
    private long prevTime;
    /** The current route begins with a U-turn the rider has yet to make; the last fix was ridden without making it. */
    private boolean uturnPending, recheck;
    private double startBearing = Double.NaN;
    private Away away = new Away();
    private final OnFoot onFoot = new OnFoot(true);
    /** The current route (null = not known); how far the rider has come along its ferry, and where he was on it. */
    private Route route;
    private double ferryM, ferryAt = Double.NaN;
    /** The speeds of the last fixes aboard, round the array. */
    private final double[] aboardMps = new double[ASHORE_FIXES];
    private int aboardFixes, landingFixes;
    /** When the last fix aboard was that counted, and on this route the last that counted at all (-1: none). */
    private long aboardAt, clearAt = -1;

    /** A fix and where it matched. True = start a reroute now (then call {@link #rerouteStarted}). */
    public boolean update(Fix f, RouteMatcher.Match m) {
        long now = f.timeMs;
        long sincePrev = havePrev ? now - prevTime : Long.MAX_VALUE;
        // speed: the fix's own, or from the previous fix when the source gives none
        double speed = f.hasSpeed() ? f.speedMps
                : havePrev && sincePrev > 0 && sincePrev <= GAP_MS ? Geo.distance(prevLat, prevLon, f.lat, f.lon) * 1000.0 / sincePrev : 0;
        havePrev = true;
        prevLat = f.lat;
        prevLon = f.lon;
        prevTime = now;
        boolean walking = onFoot.update(f, speed);

        if (f.hasAccuracy() && f.accuracyM > BAD_ACCURACY_M) return false;      // too vague to judge: hold everything
        recheck = false;
        boolean moving = walking || speed >= MOVING_MPS;
        double limit = Math.max(OFF_MIN_M, f.hasAccuracy() ? OFF_ACCURACY_FACTOR * f.accuracyM : 0);
        boolean off = m.offM > limit;
        if (!started) {
            started = true;
            startOff = m.offM;
            graceMs = 0;
            nearest = Double.NaN;
            nearestAtMs = 0;
        } else if (moving && sincePrev <= GAP_MS) {
            graceMs += sincePrev;               // the time to reach a new route runs only while riding
        }

        if (!off) reached = true;
        else if (!reached && sincePrev <= GAP_MS) {
            // on the way to the route: is the distance still shrinking?
            if (Double.isNaN(nearest) || m.offM < nearest - APPROACH_STEP_M) { nearest = m.offM; nearestAtMs = graceMs; }
        }
        if (uturnPending) {
            boolean atStart = m.alongM <= UTURN_START_M;
            // with the route: on its line by the heading (at its first point: against the direction it sets off in,
            // its first segment may be a hop sideways); past its first point by coming back to it
            double against = !f.hasBearing() ? Double.NaN : atStart && !Double.isNaN(startBearing) ? RouteMatcher.diff(f.bearingDeg, startBearing) : m.bearingDiff;
            boolean turned = off ? atStart && away.returning(m.offM)
                    : moving && !Double.isNaN(against) && against < UTURN_TURNED_DEG;
            if (turned) {
                // turned round: with the route from here on
                uturnPending = false;
                if (off) {                      // turned round past the route's first point: on the way back to it
                    reached = false;
                    startOff = m.offM;
                    graceMs = 0;
                    nearest = m.offM;
                    nearestAtMs = 0;
                }
            } else if (!off || atStart) {
                // on the line against it, or riding on past its first point: the U-turn is still to be made.
                // No "Rerouting" for that; the caller looks quietly for a way that has become better
                offCount = 0;
                wrongSince = -1;
                recheck = moving;
                return false;
            }
            // else: off the line beside a later part of it (turned onto another road): judged as usual
        }

        // aboard a ferry: it does not sail along the line on the map, and there is no other way to look for
        boolean onFerry = route != null && route.ferryAt(m.segment);
        if (onFerry) {
            // from the last fix aboard that counted; after a while without any on boarding, from the ferry's start
            if (!Double.isNaN(ferryAt)) ferryM += Math.max(0, Math.min(m.alongM - ferryAt, (now - aboardAt) / 1000.0 * RouteMatcher.AHEAD_PER_SECOND_M));
            else if (clearAt >= 0 && now - clearAt > BOARDING_MS) ferryM += Math.max(0, m.alongM - boarding(m.segment));
            ferryAt = m.alongM;
            // no fixes on the car deck, or only vague ones: what was before says nothing
            if (aboardFixes > 0 && now - aboardAt > GAP_MS) aboardFixes = landingFixes = 0;
            aboardAt = now;
            aboardMps[aboardFixes++ % ASHORE_FIXES] = speed;
            landingFixes = speed >= LANDING_MPS && toLanding(f, m.segment) <= LANDING_M ? landingFixes + 1 : 0;
            if (landingFixes >= LANDING_FIXES || ridesOff()) ferryM = 0;
        } else {
            ferryAt = Double.NaN;
            aboardFixes = landingFixes = 0;
            if (!off) ferryM = 0;
        }
        clearAt = now;
        if (onFerry && ferryM >= FERRY_ABOARD_M && m.offM <= FERRY_OFF_M) {
            offCount = 0;
            wrongSince = -1;
            return false;
        }

        // still on the way to the route's first road: not "left the route" yet
        boolean approaching = !Double.isNaN(nearest) && graceMs - nearestAtMs <= APPROACH_MS;
        boolean grace = !reached && (graceMs < START_GRACE_MS || approaching) && m.offM < startOff + START_GRACE_EXTRA_M;
        if (!off || grace) offCount = 0;
        else if (moving) offCount++;            // off but standing: neither counted nor forgotten

        boolean wrongWay = !off && moving && !Double.isNaN(m.bearingDiff) && m.bearingDiff >= WRONG_WAY_DEG;
        if (!wrongWay) wrongSince = -1;
        else if (wrongSince < 0 || sincePrev > GAP_MS) wrongSince = now;

        boolean want = offCount >= OFF_FIXES || wrongSince >= 0 && now - wrongSince >= WRONG_WAY_MS;
        return want && now >= notBefore;
    }

    /** Metres along the route where the ferry of this segment begins. */
    private double boarding(int segment) {
        int start = segment;
        while (route.ferryAt(start - 1)) start--;
        return route.metersAt(start);
    }

    /** Metres from here to where the route's ferry of this segment lands. */
    private double toLanding(Fix f, int segment) {
        int end = segment + 1;
        while (route.ferryAt(end)) end++;
        return Geo.distance(f.lat, f.lon, route.lat(end), route.lon(end));
    }

    /** Aboard: have the last three fixes been faster than two shortly before (one may be a wrong 0) by {@link #ASHORE_FASTER_MPS}? */
    private boolean ridesOff() {
        double least = Double.MAX_VALUE, second = least, now = Double.MAX_VALUE;
        for (int i = Math.max(0, aboardFixes - ASHORE_FIXES); i < aboardFixes; i++) {
            double v = aboardMps[i % ASHORE_FIXES];
            if (i < aboardFixes - 3) {
                second = Math.min(second, Math.max(least, v));
                least = Math.min(least, v);
            } else now = Math.min(now, v);
        }
        return aboardFixes > 4 && now >= second + ASHORE_FASTER_MPS;
    }

    /** A reroute was started at this fix time. */
    public void rerouteStarted(long now) {
        notBefore = now + MIN_GAP_MS;
        offCount = 0;
        wrongSince = -1;
    }

    /** The reroute gave a new route (which the rider has yet to reach). */
    public void rerouteDone() { rerouteDone(false); }

    /** The reroute gave a new route (which the rider has yet to reach). beginsWithUturn: {@link Route#startsWithUturn}. */
    public void rerouteDone(boolean beginsWithUturn) {
        failures = 0;
        newRoute(beginsWithUturn);
    }

    /** The reroute gave this route (which the rider has yet to reach). */
    public void rerouteDone(Route route) {
        failures = 0;
        newRoute(route);
    }

    /** A route is there, the first one or a new one, which the rider has yet to reach. */
    public void newRoute(Route route) {
        newRoute(route.startsWithUturn());
        startBearing = route.startBearing();
        this.route = route;
        // the same crossing goes on when the new route begins aboard
        if (!route.ferryAt(0)) ferryM = 0;
    }

    /** As {@link #newRoute(Route)} when only this much is known of the route. */
    public void newRoute(boolean beginsWithUturn) {
        startBearing = Double.NaN;
        away = new Away();
        route = null;
        ferryAt = Double.NaN;
        aboardFixes = landingFixes = 0;
        clearAt = -1;
        reached = started = false;
        offCount = 0;
        wrongSince = -1;
        uturnPending = beginsWithUturn;
        recheck = false;
    }

    /** The reroute failed at this fix time: the next try waits 15, 30, then 60 s. */
    public void rerouteFailed(long now) {
        long wait = FAIL_BACKOFF_MS[Math.min(failures, FAIL_BACKOFF_MS.length - 1)];
        failures++;
        notBefore = Math.max(notBefore, now + wait);
        clearAt = -1;           // no fix was judged while it was computed: that is not a time without positions
    }

    /**
     * At the last {@link #update}: the rider is riding on without having made the U-turn the route begins with.
     * The caller asks for a route quietly (no "Rerouting" on the dash) every {@link #UTURN_RECHECK_MS} while
     * this is true and takes the result in place of the route.
     */
    public boolean recheck() { return recheck; }

    /** The rider is on a route that begins with a U-turn and has not turned round yet. */
    public boolean uturnPending() { return uturnPending; }
}
