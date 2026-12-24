package dev.hodegos.route;

import dev.hodegos.geo.Units;
import dev.hodegos.nav.NavState;
import java.util.List;
import java.util.TimeZone;

/**
 * Turns a position on the route into what the dash shows: the next manoeuvre and the distance to it, the
 * remaining distance and time, the arrival time.
 *
 * The distance is quantised so the dash is not redrawn for every metre: {@link #quantize}. The remaining time
 * is the router's, scaled by how fast the rider has been against the router's guess while moving: the pace of
 * the last minutes for the next {@link #PACE_HORIZON_S} of the plan, the pace of the whole ride (within
 * narrower bounds) for the rest. Time spent standing is not counted, nor is a minute in which less than
 * {@link #PACE_SLOW_SHARE} of the planned way was made (a jam, stop-and-go), so a stop moves the arrival time
 * by the length of the stop and no more. A ferry's time is taken as planned and says nothing about the rider's
 * pace. The arrival time moves by at most {@link #ARRIVAL_STEP_S} per fix,
 * and the minutes shown (arrival and time to go) have {@link #ARRIVAL_HOLD_MIN} of slack before they change. A roundabout stays on the dash until it is
 * left; a manoeuvre is passed only by riding on beyond it ({@link #OVER_M}), not by standing at a light before
 * it, and comes back only {@link #CURSOR_BACK_M} before its place. "Make a
 * U-turn" is shown while the rider rides against the route, but not above {@link #UTURN_MAX_MPS}
 * ({@link #turnRoundTooFast}) and not while standing at the start of a route that begins by turning round.
 * {@link #update} returns the previous NavState object while nothing that is shown
 * has changed, so the navigation controller (which sends only new objects) stays quiet and nothing is
 * allocated for such a fix.
 *
 * One instance per route, one thread. Plain Java.
 */
public final class Guide {
    /** Within this many metres of the end along the route, and this close to the line, the rider has arrived ... */
    public static final double ARRIVE_M = 30, ARRIVE_OFF_M = 50;
    /**
     * ... if the fix before was already within this many metres of the end along the route (or the whole route
     * is no longer than this): the end is ridden up to, not jumped to from the other side of the road.
     */
    public static final double ARRIVE_APPROACH_M = 100;
    /** Standing this long on the line with no more than this much route left is arriving too: parked a house short of the place. */
    public static final double ARRIVE_STOPPED_M = 60;
    public static final long ARRIVE_STOPPED_MS = 20_000;
    /** A manoeuvre that has been passed is the next one again only when the position is this far before its place. */
    public static final double CURSOR_BACK_M = 18;
    /**
     * A manoeuvre is over once the rider moves beyond its place heading along the route there, within this many
     * degrees; or, whatever the heading, this far beyond it, or half the way to the next manoeuvre when that is
     * less. Before a red light position noise reaches the corner too.
     */
    public static final double OVER_HEADING_DEG = 45, OVER_M = 25, OVER_WALKING_M = 8;
    /** The pace factor always stays in these bounds. */
    public static final double PACE_MIN = 0.6, PACE_MAX = 2.0;
    /** Only time at or above this speed counts for the pace ... */
    public static final double PACE_MOVING_MPS = 2;
    /**
     * ... and it is counted in pieces of PACE_CHUNK_S: a piece in which less than this share of the planned
     * way was made, standing included, is a jam or a stop and is left out whole.
     */
    public static final double PACE_SLOW_SHARE = 0.4, PACE_CHUNK_S = 60;
    /**
     * The pace is not used before this much router time has been ridden, and comes in gradually from nothing:
     * in full once PACE_FULL_S of router time has been ridden.
     */
    public static final double PACE_AFTER_S = 120, PACE_FULL_S = 480;
    /** The pace of the last minutes is applied to this much of the plan ahead; the rest gets the pace of the whole ride ... */
    public static final double PACE_HORIZON_S = 1500;
    /** ... which stays in these bounds and is in full once this much router time has been ridden. */
    public static final double PACE_FAR_MIN = 0.8, PACE_FAR_MAX = 1.4, PACE_FAR_FULL_S = 1800;
    /** The arrival time moves by at most this many seconds per fix (plus the time since the fix before). */
    public static final double ARRIVAL_STEP_S = 30;
    /** The arrival minute and the minutes to go change only when the computed time is this far (in minutes) outside the minute shown. */
    public static final double ARRIVAL_HOLD_MIN = 0.25;
    /** "Make a U-turn" is not shown above this speed, and is shown again below UTURN_SHOW_MPS. */
    public static final double UTURN_MAX_MPS = 20, UTURN_SHOW_MPS = 17;
    /** Said in place of "Arrived" at the end of a route that ends far from the place asked for ({@link Route#endsFarFromDestination}). */
    public static final String TEXT_ARRIVED = "Arrived", TEXT_ARRIVED_ROAD = "Arrived at nearest road";
    /** The pace is that of about the last this many seconds of moving. */
    public static final double PACE_WINDOW_S = 600;
    /** Two fixes further apart than this say nothing about the pace between them (a GPS gap). */
    public static final double PACE_MAX_GAP_S = 10;
    /** A position this far behind the furthest one, or this much further ahead than a rider gets, is a jump and not noise. */
    public static final double JUMP_M = 100;
    /** Riding against the route = on its line, moving, heading this far or more from its direction ... */
    public static final double AGAINST_DEG = OffRoute.WRONG_WAY_DEG;
    /** ... for this many fixes in a row: then "Make a U-turn" is shown. */
    public static final int AGAINST_FIXES = 2;
    /** At the start of a route that begins with a U-turn: within this many metres of its first point along the route. */
    public static final double START_M = OffRoute.UTURN_START_M;
    /** The dash's map pages get the rider's place again after this many metres. */
    public static final double POSITION_STEP_M = 100;

    private static final Maneuver TURN_ROUND = new Maneuver(0, Maneuver.UTURN);

    private final Route route;
    private boolean miles, clock24;
    private TimeZone zone;
    private final boolean startUturn;

    private int cursor;
    private boolean arrived, uturn, fast, turned, oneWayStart;
    private int against;
    private long standSince = -1, prevFixMs;
    private boolean havePrevFix;
    private double timeAlong, allMovingS, allPlannedS, farPace = 1;
    private double chunkS, chunkMovingS, chunkPlannedS, chunkMovingPlannedS;
    private double arrivalMs = Double.NaN;
    private long shownArrivalMin = Long.MIN_VALUE, shownLeftMin = Long.MIN_VALUE;
    private final OffRoute.Away away = new OffRoute.Away();
    private final double startBearing;
    private double pace = 1, remainingM, remainingS, distM;
    private double prevRemainingM = Double.NaN;
    private boolean paceStarted;
    private long paceT;
    private double paceRouteS, movingS, plannedS, riddenPlanS;
    private Maneuver shown;
    private OnFoot onFoot = new OnFoot(false);
    private boolean standing;

    private NavState last;
    private int lastType, lastExit, lastQ, lastMin, lastEtaMin, lastCursor = -1;
    private boolean lastArrived;
    private long lastRemKey = -1;

    public Guide(Route route, boolean miles) { this(route, miles, TimeZone.getDefault(), false); }

    /** @param clock24 arrival time as "17:05" rather than "5:05 PM" */
    public Guide(Route route, boolean miles, TimeZone zone, boolean clock24) {
        this.route = route;
        this.miles = miles;
        this.zone = zone == null ? TimeZone.getDefault() : zone;
        this.clock24 = clock24;
        startUturn = route.startsWithUturn();
        startBearing = route.startBearing();
        // a route that begins by turning round is being ridden against until the rider is seen to do otherwise
        uturn = startUturn;
        against = startUturn ? AGAINST_FIXES : 0;
        shown = route.maneuvers.get(0);
    }

    /** Goes on with the rider's pace of the route before (a reroute): the arrival time must not start again from the router's guess. Before the first update. */
    void keepPace(Guide before) {
        movingS = before.movingS;
        plannedS = before.plannedS;
        allMovingS = before.allMovingS;
        allPlannedS = before.allPlannedS;
        riddenPlanS = before.riddenPlanS;
        onFoot = before.onFoot;
    }

    /** Distances in miles and feet from the next update on (the dash's unit was changed during the ride). */
    public void setMiles(boolean miles) {
        if (this.miles == miles) return;
        this.miles = miles;
        last = null;            // every text is made again
    }

    /** How the arrival time is written, from the next update on. */
    public void setClock(TimeZone zone, boolean clock24) {
        TimeZone z = zone == null ? TimeZone.getDefault() : zone;
        if (z.equals(this.zone) && clock24 == this.clock24) return;
        this.zone = z;
        this.clock24 = clock24;
        last = null;
    }

    /** Where a manoeuvre is over, metres from the start: a roundabout where it is left, anything else where it happens. */
    private double endOf(Maneuver m) { return route.metersAt(m.throughIndex); }

    /** Has the rider passed this manoeuvre (not the last one)? One at the very start of the route is over at once. */
    private boolean over(int i, double along, boolean walking, double bearingDiff) {
        double end = endOf(route.maneuvers.get(i));
        if (end <= 0) return true;
        // two turns close together: a light between them can stop the rider before the heading has come round
        double far = Math.max(0, Math.min(OVER_M, (route.metersAt(route.maneuvers.get(i + 1).index) - end) / 2));
        if (along > end + far) return true;
        // at walking pace (also in a jam before a light) noise and ride are alike: a little beyond the place, and a heading
        if (walking) return along > end + OVER_WALKING_M && bearingDiff < OVER_HEADING_DEG;
        return along > end && !standing && (Double.isNaN(bearingDiff) || bearingDiff < OVER_HEADING_DEG);
    }

    /** The state for this match; the same object as last time when the dash would show the same. */
    public NavState update(RouteMatcher.Match m, Fix f) {
        double along = Math.max(0, Math.min(route.totalMeters, m.alongM));
        remainingM = route.totalMeters - along;
        if (!arrived && remainingM <= ARRIVE_M && m.offM <= ARRIVE_OFF_M
                && (Double.isNaN(prevRemainingM) ? route.totalMeters <= ARRIVE_APPROACH_M : prevRemainingM <= ARRIVE_APPROACH_M)) arrived = true;
        prevRemainingM = remainingM;
        // standing a little short of the end for a while: that is where the rider wanted to be
        boolean walking = f.hasSpeed() && onFoot.update(f, f.speedMps) && f.speedMps < OffRoute.MOVING_MPS;
        standing = f.hasSpeed() && f.speedMps < OffRoute.MOVING_MPS && !walking;
        if (!standing || havePrevFix && f.timeMs - prevFixMs > OffRoute.GAP_MS) standSince = -1;
        if (standing && standSince < 0) standSince = f.timeMs;
        havePrevFix = true;
        prevFixMs = f.timeMs;
        if (!arrived && standing && remainingM <= ARRIVE_STOPPED_M && m.offM <= ARRIVE_OFF_M && f.timeMs - standSince >= ARRIVE_STOPPED_MS) arrived = true;

        // the next manoeuvre: the first one not yet over (the last one, ARRIVE, is never over)
        List<Maneuver> ms = route.maneuvers;
        int lastIdx = ms.size() - 1;
        while (cursor > 0 && endOf(ms.get(cursor - 1)) > along + CURSOR_BACK_M) cursor--;
        while (cursor < lastIdx && over(cursor, along, walking, m.bearingDiff)) cursor++;
        if (arrived) cursor = lastIdx;

        // riding against the route: "Make a U-turn" instead of a manoeuvre that lies behind the rider's back
        boolean moving = f.hasBearing() && !standing && !Double.isNaN(m.bearingDiff);
        boolean onLine = m.offM <= Math.max(OffRoute.OFF_MIN_M, f.hasAccuracy() ? OffRoute.OFF_ACCURACY_FACTOR * f.accuracyM : 0);
        if (startUturn && along <= START_M) {
            // at, or past, the first point of a route that begins by turning round: until the rider has turned.
            // Close to that point the heading tells; further out (the road may bend) whether the distance still grows
            if (!onLine) uturn = !away.returning(m.offM);
            else if (moving) {
                // turned round = heading the way the route sets off; a corner taken on the way is not that
                double d = RouteMatcher.diff(f.bearingDeg, startBearing);
                if (d < OffRoute.UTURN_TURNED_DEG) uturn = false;
                else if (d >= 90) uturn = true;
            }
            against = uturn ? AGAINST_FIXES : 0;
            if (!uturn) turned = true;
        } else if (startUturn && !turned) {
            // further along such a route without having turned round yet (it bends back past the rider, or the
            // rider took a corner): still to turn, until seen riding with the route
            if (onLine && moving && m.bearingDiff < OffRoute.UTURN_TURNED_DEG) { turned = true; uturn = false; against = 0; }
        } else if (onLine) {
            if (moving) {
                against = m.bearingDiff >= AGAINST_DEG ? Math.min(AGAINST_FIXES, against + 1) : 0;
                uturn = against >= AGAINST_FIXES;
            }
        } else {
            against = 0;
            uturn = false;
        }
        // nobody turns round at speed: above UTURN_MAX_MPS it is not said (the session shows that it is looking for a way)
        if (f.hasSpeed()) {
            if (f.speedMps > UTURN_MAX_MPS) fast = true;
            else if (f.speedMps < UTURN_SHOW_MPS) fast = false;
        }
        // nor at the start of a route that sets off on a one-way road: the rider is on the other carriageway
        oneWayStart = route.startOneWay && !startUturn && along <= START_M;
        // standing at the start of a route that begins by turning round: the rider can set off either way
        boolean atStartStanding = startUturn && along <= START_M && onLine && standing;
        Maneuver next = uturn && !arrived && !atStartStanding ? TURN_ROUND : ms.get(cursor);
        shown = next;
        distM = arrived || next == TURN_ROUND ? 0 : Math.max(0, route.metersAt(next.index) - along);

        // pace: riding time against the router's time for the same stretch, while moving only. The plan's time is
        // read at a position that goes back only after a jump, so noise across a place where the plan's time steps
        // cannot move the arrival time to and fro
        double dt = paceStarted ? (f.timeMs - paceT) / 1000.0 : 0;
        // one bad fix can match far ahead on the route, and the next good one comes back: that is no noise and no riding
        boolean jump = paceStarted && (along < timeAlong - JUMP_M || along > timeAlong + JUMP_M + Math.max(0, dt) * RouteMatcher.AHEAD_PER_SECOND_M);
        timeAlong = jump ? along : Math.max(timeAlong, along);
        double routeS = route.secondsAtMeters(timeAlong);
        // a jump or a GPS gap says nothing, nor does a ferry
        if (jump || paceStarted && dt > PACE_MAX_GAP_S || route.ferryAt(m.segment)) chunkS = chunkMovingS = chunkPlannedS = chunkMovingPlannedS = 0;
        else if (paceStarted && dt > 0) {
            double planned = routeS - paceRouteS;
            chunkS += dt;
            chunkPlannedS += planned;
            if (f.hasSpeed() ? f.speedMps >= PACE_MOVING_MPS : planned > 0) { chunkMovingS += dt; chunkMovingPlannedS += planned; }
            if (chunkS >= PACE_CHUNK_S) {
                if (chunkMovingS > 0 && chunkPlannedS >= PACE_SLOW_SHARE * chunkS) {
                    movingS += chunkMovingS;
                    plannedS += chunkMovingPlannedS;
                    allMovingS += chunkMovingS;
                    allPlannedS += chunkMovingPlannedS;
                    riddenPlanS += chunkMovingPlannedS;
                    if (movingS > PACE_WINDOW_S) {              // forget the oldest part: about the last ten minutes count
                        double keep = PACE_WINDOW_S / movingS;
                        movingS *= keep;
                        plannedS *= keep;
                    }
                }
                chunkS = chunkMovingS = chunkPlannedS = chunkMovingPlannedS = 0;
            }
        }
        paceStarted = true;
        paceT = f.timeMs;
        paceRouteS = routeS;
        if (riddenPlanS > PACE_AFTER_S && plannedS > 0 && allPlannedS > 0) {
            double raw = Math.max(PACE_MIN, Math.min(PACE_MAX, movingS / plannedS));
            pace = 1 + (raw - 1) * Math.min(1, (riddenPlanS - PACE_AFTER_S) / (PACE_FULL_S - PACE_AFTER_S));
            double all = Math.max(PACE_FAR_MIN, Math.min(PACE_FAR_MAX, allMovingS / allPlannedS));
            farPace = 1 + (all - 1) * Math.min(1, (riddenPlanS - PACE_AFTER_S) / (PACE_FAR_FULL_S - PACE_AFTER_S));
        }
        double ferryS = route.ferrySecondsFrom(timeAlong), left = route.totalSeconds - routeS - ferryS;
        double want = f.timeMs + 1000 * (ferryS + Math.min(left, PACE_HORIZON_S) * pace + Math.max(0, left - PACE_HORIZON_S) * farPace);
        // the arrival time moves a step at a time
        double stepMs = 1000 * (ARRIVAL_STEP_S + Math.max(0, Math.min(dt, PACE_MAX_GAP_S)));
        arrivalMs = Double.isNaN(arrivalMs) ? want : Math.max(arrivalMs - stepMs, Math.min(arrivalMs + stepMs, want));
        if (arrivalMs < f.timeMs) arrivalMs = f.timeMs;
        remainingS = arrived ? 0 : (arrivalMs - f.timeMs) / 1000;

        int q = quantize(distM, miles);
        // position noise must not make the countdown step back up: towards the same manoeuvre the number rises
        // only when the real distance is a whole step above what is shown
        if (last != null && cursor == lastCursor && next.type == lastType && q > lastQ && distM < lastQ + step(lastQ, miles)) q = lastQ;
        // the minutes shown are held until the computed time is clearly in another minute: the clock minute of
        // the arrival (as a clock shows it then), and the minutes to go (to the nearest)
        double arrivalMin = (f.wallMs + remainingS * 1000) / 60_000, leftMin = remainingS / 60;
        if (shownArrivalMin == Long.MIN_VALUE || arrivalMin < shownArrivalMin - ARRIVAL_HOLD_MIN || arrivalMin >= shownArrivalMin + 1 + ARRIVAL_HOLD_MIN)
            shownArrivalMin = (long) Math.floor(arrivalMin);
        // (counting down is plain rounding; it takes the slack to count up again)
        if (shownLeftMin == Long.MIN_VALUE || leftMin < shownLeftMin - 0.5 || leftMin > shownLeftMin + 0.5 + ARRIVAL_HOLD_MIN) shownLeftMin = Math.round(leftMin);
        double shownS = arrived ? 0 : shownLeftMin * 60.0;
        int min = (int) shownLeftMin;
        int etaMin = minuteOfDay(shownArrivalMin * 60_000L, zone);
        // the remaining distance reads in tenths of a km / mile (5 or 10 m / ft steps on the last stretch, see
        // Units.distance): its text is made again only when the number behind it moved
        double remUnits = miles ? remainingM / (Units.KM_PER_MILE * 100) : remainingM / 100;       // tenths of a mile / km
        long remKey = remUnits >= (miles ? 1 : 10) ? 1_000_000 + Math.round(remUnits) : Math.round(remainingM / (miles ? 5 * Units.M_PER_FOOT : 5));
        // arrived: nothing remains, and "0 ft, 1 min" would say otherwise
        String remText = arrived ? null : last != null && remKey == lastRemKey && last.remainingDistance != null ? last.remainingDistance : Units.distance(remainingM, miles);
        lastRemKey = remKey;
        boolean leftHand = dev.hodegos.geo.DrivingSide.left(f.lat, f.lon);
        // a U-turn goes to the left, where traffic keeps left to the right, over a divided road the way the route goes: a negative code, as for a clockwise roundabout
        int exit = next.type == Maneuver.UTURN ? ((Float.isNaN(next.exitTurn) ? leftHand : next.exitTurn > 0) ? -1 : 0) : next.exitCode();
        // the road being ridden: by the place on a route that carries names, else the road before the manoeuvre
        String curRoad = route.hasRoads() && next != TURN_ROUND ? route.roadAt(m.segment) : next.roadBefore;
        // the road the manoeuvre leads onto; without a name the instruction takes its place
        String nextRoad = arrived ? (route.endsFarFromDestination() ? TEXT_ARRIVED_ROAD : TEXT_ARRIVED) : next.roadAfter != null && !next.roadAfter.isEmpty() ? next.roadAfter : next.text();
        if (last != null && next.type == lastType && exit == lastExit && q == lastQ && min == lastMin && etaMin == lastEtaMin
                && arrived == lastArrived && last.leftHand == leftHand && java.util.Objects.equals(remText, last.remainingDistance)
                && java.util.Objects.equals(curRoad, last.currentRoad) && nextRoad.equals(last.nextRoad)
                // the dash's map pages show where the rider is: a new state also when only the place moved on
                && !(dev.hodegos.geo.Geo.distance(f.lat, f.lon, last.posLat, last.posLon) >= POSITION_STEP_M)) return last;

        NavState s = new NavState();
        s.active = true;
        s.maneuver = next.type;
        s.roundaboutExit = exit;
        s.leftHand = leftHand;
        s.distanceToTurnMeters = q;
        s.distanceText = distanceText(q, miles);
        s.currentRoad = curRoad;
        s.nextRoad = nextRoad;
        s.remainingDistance = remText;
        s.remainingTime = arrived ? null : duration(shownS);
        s.eta = clock(etaMin, clock24);
        s.routeLat = route.lats();
        s.routeLon = route.lons();
        s.posLat = f.lat;
        s.posLon = f.lon;
        s.heading = f.hasBearing() ? f.bearingDeg : m.routeBearing;
        last = s;
        lastCursor = cursor;
        lastType = next.type;
        lastExit = exit;
        lastQ = q;
        lastMin = min;
        lastEtaMin = etaMin;
        lastArrived = arrived;
        return s;
    }

    /**
     * The rider is at the destination although the route's end was not reached along the route (the place lies
     * off the road): the state that says "Arrived", from now on.
     */
    public NavState arrive(RouteMatcher.Match m, Fix f) {
        arrived = true;
        return update(m, f);
    }

    /** True from the fix that came within {@link #ARRIVE_M} of the end (or from {@link #arrive}); stays true. */
    public boolean arrived() { return arrived; }
    /** The manoeuvre the last update showed ("Make a U-turn" at the route's first point while riding against it). */
    public Maneuver next() { return shown; }
    /** The one after it, or null. */
    public Maneuver then() {
        if (shown == TURN_ROUND) return route.maneuvers.get(cursor);
        return cursor + 1 < route.maneuvers.size() ? route.maneuvers.get(cursor + 1) : null;
    }
    /** "Make a U-turn" is being shown because the rider rides against the route. */
    public boolean turnRound() { return shown == TURN_ROUND && !fast && !oneWayStart; }
    /**
     * The rider rides against the route but too fast to be told to turn round ({@link #UTURN_MAX_MPS}), or at
     * the start of a route that sets off on a one-way road (he is on the other carriageway): the
     * state {@link #update} gave says "Make a U-turn" all the same, and the caller shows something else.
     */
    public boolean turnRoundTooFast() { return shown == TURN_ROUND && (fast || oneWayStart) && !arrived; }
    /** At the last update the rider stood still: slow, and not walking either. */
    boolean standing() { return standing; }
    /** Exact metres to the next manoeuvre at the last update. */
    public double distanceToNext() { return distM; }
    public double remainingMeters() { return remainingM; }
    public double remainingSeconds() { return remainingS; }
    /** Moving time over the router's time for the same stretch lately, eased in: 1 = as planned, 1.2 = 20 % slower. */
    public double pace() { return pace; }
    /** The same over the whole ride, within narrower bounds: what the plan beyond {@link #PACE_HORIZON_S} is scaled by. */
    public double farPace() { return farPace; }

    // ---------------------------------------------------------------- numbers and text

    /** In miles mode feet are shown up to this many: "1000 ft" comes after "0.2 mi" and before "950 ft". */
    private static final int FEET_MAX = 1000, FEET_STEP = 50;

    /** The distance in feet rounded to 50 when it is shown in feet (up to 1000 ft after rounding), else -1. */
    private static long feet(double meters) {
        long ft = Math.round(meters / Units.M_PER_FOOT / FEET_STEP) * FEET_STEP;
        return ft <= FEET_MAX ? ft : -1;
    }

    /**
     * The distance to the next manoeuvre as the dash gets it, in metres, rounded to a step that suits the
     * distance. Kilometres: 10 m steps below 300 m, 50 m steps below 1 km, 100 m steps beyond. Miles: 50 ft
     * steps up to 1000 ft, tenths of a mile beyond (the result is still metres, the dash converts). The unit
     * is chosen after rounding, so 980 ft is "1000 ft", never "0.2 mi" on the way down to "950 ft".
     */
    public static int quantize(double meters, boolean miles) {
        if (!(meters > 0)) return 0;
        if (miles) {
            long ft = feet(meters);
            if (ft >= 0) return (int) Math.round(ft * Units.M_PER_FOOT);
            return (int) Math.round(tenthsOfMile(meters) * Units.KM_PER_MILE * 100);
        }
        int step = meters < 300 ? 10 : meters < 1000 ? 50 : 100;
        return (int) (Math.round(meters / step) * step);
    }

    /** The size in metres of the quantisation step at this distance. */
    static double step(double meters, boolean miles) {
        if (miles) return feet(meters) >= 0 ? FEET_STEP * Units.M_PER_FOOT : Units.KM_PER_MILE * 100;
        return meters < 300 ? 10 : meters < 1000 ? 50 : 100;
    }

    private static long tenthsOfMile(double meters) { return Math.round(meters / (Units.KM_PER_MILE * 100)); }

    /** The same quantised distance as text for the phone: "250 m", "1.2 km", "350 ft", "0.3 mi". */
    public static String distanceText(double meters, boolean miles) {
        if (!(meters > 0)) return miles ? "0 ft" : "0 m";
        if (miles) {
            long ft = feet(meters);
            if (ft >= 0) return ft + " ft";
            long t = tenthsOfMile(meters);
            return t < 1000 ? t / 10 + "." + t % 10 + " mi" : Math.round(t / 10.0) + " mi";
        }
        int q = quantize(meters, false);
        if (q < 1000) return q + " m";
        return q < 100_000 ? q / 1000 + "." + q % 1000 / 100 + " km" : Math.round(q / 1000.0) + " km";
    }

    /** "1 min", "12 min", "1 h 5 min", "2 h". */
    public static String duration(double seconds) {
        long min = Math.max(1, Math.round(seconds / 60));
        if (min < 60) return min + " min";
        return min % 60 == 0 ? min / 60 + " h" : min / 60 + " h " + min % 60 + " min";
    }

    /** The arrival time as text ("5:05 PM" / "17:05") for a trip of this many seconds that starts now. */
    public static String arrival(long nowEpochMs, double seconds, TimeZone zone, boolean clock24) {
        TimeZone z = zone == null ? TimeZone.getDefault() : zone;
        return clock(minuteOfDay(nowEpochMs + (long) (Math.max(0, seconds) * 1000), z), clock24);
    }

    /** "12 km \u00B7 15 min \u00B7 5:05 PM": a route in one line for the phone. */
    public static String summary(double meters, double seconds, long nowEpochMs, TimeZone zone, boolean miles, boolean clock24) {
        return Units.distance(meters, miles) + " \u00B7 " + duration(seconds) + " \u00B7 " + arrival(nowEpochMs, seconds, zone, clock24);
    }

    /** Minute of the local day (0 to 1439) at this epoch time. */
    static int minuteOfDay(long epochMs, TimeZone zone) {
        return (int) Math.floorMod(Math.floorDiv(epochMs + zone.getOffset(epochMs), 60_000L), 1440L);
    }

    /** "5:05 PM" or "17:05". */
    static String clock(int minuteOfDay, boolean clock24) {
        int h = minuteOfDay / 60, mi = minuteOfDay % 60;
        String mm = (mi < 10 ? "0" : "") + mi;
        if (clock24) return (h < 10 ? "0" : "") + h + ":" + mm;
        return (h % 12 == 0 ? 12 : h % 12) + ":" + mm + (h < 12 ? " AM" : " PM");
    }
}
