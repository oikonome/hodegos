package dev.hodegos.route;

import dev.hodegos.nav.NavState;
import java.util.TimeZone;
import java.util.concurrent.Executor;

/**
 * One navigation to a destination with the offline router: the object the Android side drives.
 *
 * {@link #start} names the destination; every position fix goes to {@link #onFix}, which answers with what
 * the dash should show. The first fix starts the route computation; leaving the route starts another
 * ({@link OffRoute}), from where the rider is (the newest fix is placed on the new route when it arrives).
 * The rider's bearing is given to the router as the direction to set off in only when it can be believed
 * ({@link #HEADING_MIN_MPS}, {@link #HEADING_AGREE_FIXES}). While a route that begins with a U-turn waits for
 * the rider to turn, another is asked for every {@link OffRoute#UTURN_RECHECK_MS} without "Rerouting" on the
 * dash and takes its place; above {@link Guide#UTURN_MAX_MPS} the dash says "Rerouting", not "Make a U-turn".
 * Routing runs on the executor given, never on the caller's thread, and a result that arrives after
 * {@link #stop} or a newer request is dropped; a request that was overtaken before it began is not computed.
 * Arrived = the end of the route is reached ({@link Guide}), or, for a destination that lies off the road,
 * the rider is close to the place itself and slow or as near as the route will take them
 * ({@link #DEST_ARRIVE_M}, {@link #DEST_SLOW_MPS}, {@link #DEST_STOPPED_ROUTE_M}).
 *
 * Time is the fixes' time: nothing here reads a clock, so the same fixes give the same result.
 * Thread-safe. Listener calls are made without holding the session's lock, from the thread that caused them
 * (the caller of onFix / start / stop, or the executor's thread when a route arrives).
 * Positions are never logged or put into messages. Plain Java.
 */
public final class NavSession {
    public enum Status {
        /** Not navigating. */
        IDLE,
        /** Started, no position yet. */
        WAITING_FOR_FIX,
        /** The first route is being computed. */
        ROUTING,
        /** Guiding along a route. */
        NAVIGATING,
        /** Off the route; a new one is being computed. */
        REROUTING,
        /** At the end of the route, or at a destination that lies off the road. Stays until stop(). */
        ARRIVED,
        /** The first route could not be computed ({@link #lastError()}); tried again after a wait while fixes keep coming. */
        FAILED
    }

    public enum Event {
        /** The first route computation started. */
        ROUTING,
        /** A route is there (the first one): {@link #route()}, {@link #state()}. */
        ROUTE_READY,
        /** Left the route, computing a new one. */
        REROUTING,
        /** The new route is there. */
        REROUTED,
        /** No new route (error given); guidance goes on along the old one and it is tried again later. */
        REROUTE_FAILED,
        /** Map data is missing: the error's missingTiles are the files to download. */
        NO_DATA,
        /** No road connects here and there. */
        NO_ROUTE,
        /** The first route failed for another reason (timeout, error). */
        FAILED,
        ARRIVED,
        STOPPED
    }

    public interface Listener {
        /** @param error the reason for NO_DATA, NO_ROUTE, FAILED and REROUTE_FAILED, else null */
        void onEvent(Event event, RouteException error);
    }

    /** Text for the dash's road-name slot while there is no manoeuvre to show. */
    public static final String TEXT_ROUTING = "Finding route", TEXT_REROUTING = "Rerouting", TEXT_NO_DATA = "No map here",
            TEXT_NO_ROUTE = "No route", TEXT_FAILED = "Route failed", TEXT_WAITING_GPS = "Waiting for GPS";
    /** A route is given the rider's bearing as the start direction only at or above this speed ... */
    public static final double HEADING_MIN_MPS = 4.5;
    /** ... or, from this speed, when this many fixes in a row point the same way (each within HEADING_AGREE_DEG of the one before): one bearing at walking pace is noise. */
    public static final double HEADING_SLOW_MPS = 2, HEADING_AGREE_DEG = 30;
    public static final int HEADING_AGREE_FIXES = 3;
    /** A destination further than this from the end of the route lies off the road: then the rules below apply too. */
    public static final double DEST_OFF_ROAD_M = 20;
    /**
     * Off-road destination: arrived within this many metres of the place itself, with no more than DEST_ROUTE_LEFT_M
     * of route left, when slower than DEST_SLOW_MPS or when the rest of the route comes no nearer to the place
     * (riding past it on the far side of a divided road is not arriving: the route comes back to it).
     */
    public static final double DEST_ARRIVE_M = 40, DEST_ROUTE_LEFT_M = 300, DEST_SLOW_MPS = 3;
    /** "No nearer": no point of the route ahead is this much closer to the place than the rider is. */
    public static final double DEST_NEARER_M = 5;
    /** Off-road destination: arrived when standing with less than this much route left and nearer to the place than the route's end is. */
    public static final double DEST_STOPPED_ROUTE_M = 300;
    /**
     * A route handed to start() must end within this many metres of the destination, plus the distance its
     * own router found between its end and the place it was asked for ({@link Route#endGapM}) ...
     */
    public static final double PRECOMPUTED_END_M = 100;
    /** ... and is used only when the first fix is within this many metres of its beginning (plus {@link Route#startGapM}): the rider may have moved since the preview. */
    public static final double PRECOMPUTED_START_M = 50;
    /** After "no route" the same request is not made again: the rider must have moved this far first. */
    public static final double RETRY_MOVE_M = 100;

    private final Router router;
    private final Executor executor;
    private final Listener listener;

    // all guarded by this
    private Status status = Status.IDLE;
    private double destLat, destLon;
    private RouteOptions options = RouteOptions.DEFAULT;
    private boolean miles, clock24;
    private TimeZone zone = TimeZone.getDefault();
    private Route route;
    private RouteMatcher matcher;
    private Guide guide;
    private OffRoute offRoute = new OffRoute();
    private Fix lastFix;
    private NavState state = NavState.IDLE;
    private RouteException lastError;
    /** Counts requests: a routing result is used only if no start(), stop() or newer request came after it began. */
    private int generation;
    private int firstFailures;
    private long retryAt;
    private int reroutes;
    /** How long the last route took to compute, in fix time; where the failed first request was made from. */
    private long lastComputeMs;
    private double failedLat = Double.NaN, failedLon = Double.NaN;
    /** Metres between the destination and the end of the current route. */
    private double destGapM;
    /** A route handed to start(): used at the first fix in place of a computation. */
    private Route ready;
    /** Fixes in a row, the newest included, that were ridden (HEADING_SLOW_MPS) in one direction; the bearing of the newest of them. */
    private int headingFixes;
    private double headingBearing;
    /** The quiet request in flight (its generation), 0 = none; when the last request was made, in fix time. */
    private int quietGen;
    private long lastAskedMs;
    private final NavState routingState = message(TEXT_ROUTING), reroutingState = message(TEXT_REROUTING);

    public NavSession(Router router, Executor executor, Listener listenerOrNull) {
        this.router = router;
        this.executor = executor;
        this.listener = listenerOrNull;
    }

    /** A state that shows a text and no manoeuvre (the turn picture is the neutral one, see Maneuver.WAITING). */
    public static NavState message(String text) {
        NavState s = NavState.active(-1, null, text);
        s.maneuver = Maneuver.WAITING;
        return s;
    }

    /** Distances in miles and feet (the dash's unit setting); a ride in progress shows it from the next fix. */
    public synchronized void setMiles(boolean miles) {
        this.miles = miles;
        if (guide != null) guide.setMiles(miles);
    }

    /** How the arrival time is written; a ride in progress shows it from the next fix. */
    public synchronized void setClock(TimeZone zone, boolean clock24) {
        this.zone = zone == null ? TimeZone.getDefault() : zone;
        this.clock24 = clock24;
        if (guide != null) guide.setClock(this.zone, clock24);
    }

    /** Begin navigating to a place (replaces a navigation in progress). The route is computed at the next fix. */
    public void start(double destLat, double destLon, RouteOptions options) { start(destLat, destLon, options, null); }

    /**
     * Begin navigating to a place with a route that is already there (the preview's): the first fix starts
     * guidance along it at once (event ROUTE_READY, no ROUTING), and from then on it is a route like any other
     * (a rider who is not on it gets a new one the usual way). A route that does not end within
     * {@link #PRECOMPUTED_END_M} of the destination, or null, is not used: the route is then computed at the
     * first fix as usual. So it is when the first fix is not within {@link #PRECOMPUTED_START_M} of the
     * route's beginning.
     *
     * @return true when the route given will be used
     */
    public boolean start(double destLat, double destLon, RouteOptions options, Route precomputedOrNull) {
        synchronized (this) {
            start0(destLat, destLon, options);
            Route r = precomputedOrNull;
            if (r != null && dev.hodegos.geo.Geo.distance(r.lat(r.size() - 1), r.lon(r.size() - 1), destLat, destLon) <= PRECOMPUTED_END_M + r.endGapM) ready = r;
            return ready != null;
        }
    }

    private void start0(double destLat, double destLon, RouteOptions options) {
        {
            ready = null;
            generation++;
            router.cancel();
            this.destLat = destLat;
            this.destLon = destLon;
            this.options = options == null ? RouteOptions.DEFAULT : options;
            route = null;
            matcher = null;
            guide = null;
            offRoute = new OffRoute();
            lastFix = null;
            headingFixes = 0;
            quietGen = 0;
            lastError = null;
            firstFailures = 0;
            reroutes = 0;
            lastComputeMs = 0;
            failedLat = failedLon = Double.NaN;
            state = routingState;
            status = Status.WAITING_FOR_FIX;
        }
    }

    /** End navigation. A route being computed is cancelled and its result ignored. */
    public void stop() {
        synchronized (this) {
            if (status == Status.IDLE) return;
            generation++;
            router.cancel();
            status = Status.IDLE;
            state = NavState.IDLE;
            ready = null;
            route = null;
            matcher = null;
            guide = null;
        }
        fire(Event.STOPPED, null);
    }

    public synchronized Status status() { return status; }
    /** What the dash should show now; the same object as long as it has not changed. */
    public synchronized NavState state() { return state; }
    /** The route being followed, or null. */
    public synchronized Route route() { return route; }
    /** Why the last route computation failed; null after a success. */
    public synchronized RouteException lastError() { return lastError; }
    /** Routes computed after leaving the route, in this navigation. */
    public synchronized int reroutes() { return reroutes; }
    /** Metres and seconds to go, -1 when not guiding. */
    public synchronized double remainingMeters() { return guide == null ? -1 : guide.remainingMeters(); }
    public synchronized double remainingSeconds() { return guide == null ? -1 : guide.remainingSeconds(); }
    /** "Make a U-turn" is on the dash because the rider rides against the route. */
    public synchronized boolean turnRound() { return guide != null && guide.turnRound(); }
    /** How long the last route took to compute, by the fixes' clock (what a reroute's start is moved ahead by), milliseconds. */
    public synchronized long lastComputeMs() { return lastComputeMs; }

    /**
     * A new position. Returns what the dash should show: the same object as before when nothing changed,
     * {@link NavState#IDLE} when not navigating. Never blocks on routing.
     */
    public NavState onFix(Fix f) {
        Event event = null;
        Job job = null;
        NavState out;
        boolean arrivedToo = false;
        synchronized (this) {
            if (status == Status.IDLE || f == null) return state;
            // how many fixes in a row have pointed this way
            boolean ridden = f.hasBearing() && f.hasSpeed() && f.speedMps >= HEADING_SLOW_MPS;
            boolean follows = lastFix != null && f.timeMs - lastFix.timeMs <= OffRoute.GAP_MS && headingFixes > 0
                    && ridden && RouteMatcher.diff(f.bearingDeg, headingBearing) <= HEADING_AGREE_DEG;
            headingFixes = !ridden ? 0 : follows ? headingFixes + 1 : 1;
            if (ridden) headingBearing = f.bearingDeg;
            lastFix = f;
            switch (status) {
                case WAITING_FOR_FIX:
                    // the preview's route, unless the rider has moved away from its beginning since
                    if (ready != null && dev.hodegos.geo.Geo.distance(f.lat, f.lon, ready.lat(0), ready.lon(0)) > PRECOMPUTED_START_M + ready.startGapM) ready = null;
                    if (ready != null) {
                        Route r = ready;
                        ready = null;
                        generation++;
                        install(r, false, destLat, destLon);
                        event = Event.ROUTE_READY;
                        arrivedToo = status == Status.ARRIVED;
                        break;
                    }
                    job = request(f, false, false);
                    status = Status.ROUTING;
                    state = routingState;
                    event = Event.ROUTING;
                    break;
                case FAILED:
                    // "no route" from the same place would be "no route" again: only after the rider has moved
                    if (f.timeMs >= retryAt && (lastError == null || lastError.reason != RouteException.Reason.NO_ROUTE || Double.isNaN(failedLat)
                            || dev.hodegos.geo.Geo.distance(failedLat, failedLon, f.lat, f.lon) >= RETRY_MOVE_M)) {
                        job = request(f, false, false);
                        status = Status.ROUTING;        // the dash keeps the failure text until there is a result
                    }
                    break;
                case NAVIGATING: {
                    RouteMatcher.Match m = matcher.match(f);
                    state = guide.update(m, f);
                    if (!guide.arrived() && atDestination(f)) state = guide.arrive(m, f);
                    if (guide.arrived()) {
                        status = Status.ARRIVED;
                        event = Event.ARRIVED;
                    } else if (offRoute.update(f, m)) {
                        offRoute.rerouteStarted(f.timeMs);
                        if (quietGen == generation) router.cancel();    // the quiet request in flight is overtaken
                        job = request(f, true, false);
                        status = Status.REROUTING;
                        state = reroutingState;
                        event = Event.REROUTING;
                    } else {
                        state = shown(state);
                        // a U-turn the rider is not making: is there a better way by now? Asked without a word on the dash
                        if (offRoute.recheck() && quietGen != generation && f.timeMs - lastAskedMs >= Math.max(OffRoute.UTURN_RECHECK_MS, 2 * lastComputeMs)) {
                            job = request(f, true, true);
                            quietGen = job.gen;
                        }
                    }
                    break;
                }
                default:        // ROUTING, REROUTING, ARRIVED: nothing to do until the result / stop()
                    break;
            }
            out = state;
        }
        if (event != null) fire(event, null);
        if (arrivedToo) fire(Event.ARRIVED, null);
        if (job != null) {
            submit(job);
            // an executor that runs the job at once (or refuses it) has changed the state already
            synchronized (this) { out = state; }
        }
        return out;
    }

    /**
     * A destination that lies off the road (a car park, a yard) is never reached along the route. Arrived
     * there = near the end of the route and either close to the place itself, or standing nearer to it than
     * the route's end is. Call with the lock held, after guide.update.
     */
    private boolean atDestination(Fix f) {
        if (!(destGapM > DEST_OFF_ROAD_M)) return false;
        double left = guide.remainingMeters();
        double d = dev.hodegos.geo.Geo.distance(f.lat, f.lon, destLat, destLon);
        if (d <= DEST_ARRIVE_M && left <= DEST_ROUTE_LEFT_M) {
            if (f.hasSpeed() && f.speedMps < DEST_SLOW_MPS) return true;
            // riding: only if the route ahead comes no nearer to the place than this
            boolean nearer = false;
            for (int i = route.segmentAt(route.totalMeters - left) + 1; i < route.size() && !nearer; i++) {
                nearer = dev.hodegos.geo.Geo.distance(route.lat(i), route.lon(i), destLat, destLon) < d - DEST_NEARER_M;
            }
            if (!nearer) return true;
        }
        boolean standing = f.hasSpeed() && f.speedMps < OffRoute.MOVING_MPS;
        return standing && left < DEST_STOPPED_ROUTE_M && d < destGapM;
    }

    /** What the dash gets for the guide's state: "Rerouting" in place of a U-turn that is not said at this speed. Call with the lock held. */
    private NavState shown(NavState s) { return guide != null && guide.turnRoundTooFast() ? reroutingState : s; }

    /** One route computation, tagged with the request it belongs to. */
    private final class Job implements Runnable {
        final int gen;
        /** reroute: a route is being followed. quiet: it goes on being followed and shown while this one is computed. */
        final boolean reroute, quiet;
        final double fromLat, fromLon, toLat, toLon;
        final RouteOptions opts;
        final Double heading;
        final long askedMs;

        Job(int gen, boolean reroute, boolean quiet, Fix from) {
            this.gen = gen;
            this.reroute = reroute;
            this.quiet = quiet;
            toLat = destLat;
            toLon = destLon;
            opts = options;
            askedMs = from.timeMs;
            // while riding the route starts in the direction of travel, so it does not begin with "turn around"
            // unless that really is the way. One bearing at walking pace is not a direction of travel
            boolean riding = from.hasBearing() && from.hasSpeed()
                    && (from.speedMps >= HEADING_MIN_MPS || from.speedMps >= HEADING_SLOW_MPS && headingFixes >= HEADING_AGREE_FIXES);
            heading = riding ? Double.valueOf(from.bearingDeg) : null;
            // from where the rider is: a place guessed ahead lies on another road as often as not, and the newest
            // fix is placed on the route when it arrives
            fromLat = from.lat;
            fromLon = from.lon;
        }

        @Override public void run() {
            synchronized (NavSession.this) {
                if (gen != generation || status == Status.IDLE) return;         // overtaken while it waited its turn: not computed
            }
            Route r = null;
            RouteException err = null;
            try {
                r = router.route(fromLat, fromLon, toLat, toLon, opts, heading);
                if (r == null) err = new RouteException(RouteException.Reason.ERROR, "the router gave no route");
            } catch (RouteException e) {
                err = e;
            } catch (RuntimeException | Error e) {
                err = new RouteException(RouteException.Reason.ERROR, e.getClass().getSimpleName());
            }
            finished(this, r, err);
        }
    }

    /** The job that computes a route from this fix. Call with the lock held; run it (through submit) without. */
    private Job request(Fix from, boolean reroute, boolean quiet) {
        lastAskedMs = from.timeMs;
        return new Job(++generation, reroute, quiet, from);
    }

    private void submit(Job job) {
        try {
            executor.execute(job);
        } catch (RuntimeException e) {          // the executor was shut down or is full
            finished(job, null, new RouteException(RouteException.Reason.ERROR, "routing could not be started"));
        }
    }

    /** Guidance along this route from now on. Call with the lock held. */
    private void install(Route r, boolean reroute, double toLat, double toLon) {
        route = r;
        matcher = new RouteMatcher(r);
        Guide before = guide;
        guide = new Guide(r, miles, zone, clock24);
        if (reroute && before != null) guide.keepPace(before);
        destGapM = dev.hodegos.geo.Geo.distance(r.lat(r.size() - 1), r.lon(r.size() - 1), toLat, toLon);
        lastError = null;
        firstFailures = 0;
        failedLat = failedLon = Double.NaN;
        if (reroute) { offRoute.rerouteDone(r); reroutes++; }
        else offRoute.newRoute(r);
        status = Status.NAVIGATING;
        // show the new route at once, from the newest position there is
        state = lastFix != null ? shown(guide.update(matcher.match(lastFix), lastFix)) : routingState;
        if (guide.arrived()) status = Status.ARRIVED;
    }

    private void finished(Job job, Route r, RouteException err) {
        final int gen = job.gen;
        final boolean reroute = job.reroute;
        Event event;
        synchronized (this) {
            if (gen != generation || status == Status.IDLE) return;         // stopped, restarted or superseded: not wanted
            long now = lastFix == null ? 0 : lastFix.timeMs;
            if (job.quiet) {
                quietGen = 0;
                // only a route to take the place of a U-turn that is still to be made; a failure is not worth a word
                if (r == null || status != Status.NAVIGATING || !offRoute.uturnPending()) return;
            }
            if (r != null) {
                lastComputeMs = Math.max(0, now - job.askedMs);
                install(r, reroute, job.toLat, job.toLon);
                event = reroute ? Event.REROUTED : Event.ROUTE_READY;
            } else {
                lastError = err;
                if (reroute) {
                    // keep guiding along the old route; OffRoute waits longer before each further try
                    offRoute.rerouteFailed(now);
                    status = Status.NAVIGATING;
                    state = shown(guide.update(matcher.match(lastFix), lastFix));
                    event = Event.REROUTE_FAILED;
                } else {
                    long wait = OffRoute.FAIL_BACKOFF_MS[Math.min(firstFailures, OffRoute.FAIL_BACKOFF_MS.length - 1)];
                    firstFailures++;
                    retryAt = now + wait;
                    failedLat = job.fromLat;
                    failedLon = job.fromLon;
                    status = Status.FAILED;
                    switch (err.reason) {
                        case NO_DATA: state = message(TEXT_NO_DATA); event = Event.NO_DATA; break;
                        case NO_ROUTE: state = message(TEXT_NO_ROUTE); event = Event.NO_ROUTE; break;
                        default: state = message(TEXT_FAILED); event = Event.FAILED; break;
                    }
                }
            }
        }
        fire(event, r != null ? null : err);
        if (r != null) {
            boolean arrived;
            synchronized (this) { arrived = gen == generation && status == Status.ARRIVED; }
            if (arrived) fire(Event.ARRIVED, null);
        }
    }

    private void fire(Event e, RouteException err) {
        if (listener == null) return;
        try { listener.onEvent(e, err); } catch (RuntimeException ignored) { /* a listener's bug must not stop navigation */ }
    }
}
