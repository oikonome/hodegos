package dev.hodegos.route;

import btools.router.HodegosTrackAccess;
import btools.router.OsmNodeNamed;
import btools.router.OsmPathElement;
import btools.router.OsmTrack;
import btools.router.RoutingContext;
import btools.router.RoutingEngine;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Offline routing with the BRouter engine (app/third_party/brouter, MIT) on OpenStreetMap routing tiles.
 * The only class in the app that touches btools.*.
 *
 * Needs, as plain files: a directory of routing tiles ("E5_N45.rd5", see {@link Rd5}) and the profile
 * file with BRouter's lookups.dat next to it (bundled as assets routing/hodegos-moto.brf and
 * routing/lookups.dat; the Android side copies them out). One route at a time: a second caller waits.
 * Nothing is logged; error messages name tiles, never places.
 */
public class BRouterRouter implements Router {
    private final File segmentDir, profile;
    /** A route that is not found within this time fails with TIMEOUT. */
    public volatile long timeoutMs = 60_000;
    /** The engine's memory budget for map data in MB (BRouter's "memory class"); the engine's own default is 64. */
    public volatile int memoryClassMb = 128;

    /** A route is given a U-turn at its start when it leaves this far or more from the direction of travel it was asked with ... */
    public static final double START_UTURN_DEG = 135;
    /** ... measured over the route's first metres ({@link Route#startBearing}). */
    public static final double START_DIRECTION_M = Route.START_DIRECTION_M;
    /**
     * When no route is found because an end snapped to a piece of road that leads nowhere, that end is moved
     * onto rings of these radii (NUDGE_BEARINGS places on each) until a route is found.
     */
    public static final double[] NUDGE_RINGS_M = {60, 150, 400};
    /** The rings for an end near the edge of a tile whose neighbour is absent (the nearest road may be further off). */
    public static final double[] EDGE_RINGS_M = {60, 150, 400, 1000};
    public static final int NUDGE_BEARINGS = 6;
    /** No further nudged tries after this long. */
    public static final long NUDGE_BUDGET_MS = 4000;
    /**
     * A route this many times longer than the straight line, and at least DETOUR_MIN_EXTRA_M longer, is not
     * believed when a routing tile next to the two ends is absent: the way through is probably in that tile.
     */
    public static final double DETOUR_FACTOR = 2.5, DETOUR_MIN_EXTRA_M = 5000;
    /** "Next to the two ends" = within this share of their distance around their bounding box, at least / at most so many metres. */
    public static final double NEIGHBOUR_SHARE = 0.5, NEIGHBOUR_MIN_M = 2000, NEIGHBOUR_MAX_M = 150_000;
    /** ... but only when that tile is near the straight line between the two ends: within this share of its length, at least so many metres. */
    public static final double DETOUR_NEAR_SHARE = 0.25, DETOUR_NEAR_MIN_M = 1000;
    /**
     * A route is said to begin with a U-turn only when it begins within this many metres of the place it was
     * asked from: further off, the start is on another road than the rider (or the rider is on none).
     */
    public static final double START_SNAP_M = 15;
    /**
     * A route that sets off against the direction of travel on a one-way road began on the other carriageway:
     * it is asked for again from places this many metres to the right and to the left of that start.
     */
    public static final double[] CARRIAGEWAY_NUDGE_M = {15, 35};
    /** Such a place is taken when the route from it sets off within this many degrees of the direction of travel. */
    public static final double CARRIAGEWAY_AGREE_DEG = 60;
    /** When that finds nothing: the route is asked for from places this far ahead of the rider, in metres. */
    public static final double[] CARRIAGEWAY_AHEAD_M = {150, 400};
    /** A route whose end is further than this from the place asked for (either end) is no route: the place is not near any road. */
    public static final double END_GAP_MAX_M = 5000;
    /** The arrow of a roundabout leaves the ring between this many degrees round it from the entry. */
    public static final double RING_SWEEP_MIN = 45, RING_SWEEP_MAX = 330;
    /** A ring that bends this much (or roads that turn this much onto and off it) says which way round it is driven. */
    public static final double RING_BEND_DEG = 25;
    /** Roundabout directions are measured over this many metres of the road in and the road out. */
    private static final double ROUNDABOUT_ARM_M = 20;
    /** A slight turn or "keep" the engine puts within this many metres after a roundabout's exit is the exit itself. */
    private static final double ROUNDABOUT_EXIT_HINT_M = 25;

    /** A motorway or trunk road forks where it goes on as two or more such roads, each within this many degrees of straight on. */
    public static final double FORK_MAX_DEG = 45;
    /** ... but a way that turns off this much more than the way taken bends leaves a road that simply goes on: no fork. */
    public static final double FORK_ASIDE_DEG = 25;
    /** A road is left for another one where that one bends at least this much more than a road that goes on. */
    public static final double ASIDE_STRAIGHTER_DEG = 4;
    /** No word about a fork this close to a manoeuvre the engine gave. */
    private static final double FORK_CLEAR_M = 50;
    /** A "U-turn" of the engine this close before a roundabout, where the road itself bends less than this, is the ride round the roundabout. */
    private static final double RING_UTURN_M = 40, RING_UTURN_BEND_DEG = 100;
    /** ... and where the road itself bends this much there, that turn is said as well. */
    private static final double RING_TURN_BEND_DEG = 45;
    /** A tile between two far places is named with the ones at the ends when the straight line runs in it for this long. */
    public static final double BETWEEN_MIN_M = 20_000;
    /** The second try for a rider who is on a toll road although toll roads are avoided takes no longer than this. */
    private static final long LEAVE_TOLL_MS = 20_000;
    /** Whether the rider is on a toll road shows in a short route to a place this far ahead, in metres (the next one when there is none), each within this time. */
    private static final double[] ON_TOLL_AHEAD_M = {500, 1500, 4000};
    private static final long ON_TOLL_MS = 3_000;

    /**
     * Every routing tile that exists ("E5_N45", from the bundled list), or null = not known. When set, a tile that
     * does not exist (open sea) is never named as missing by the detour and the no-route checks.
     */
    public volatile java.util.Collection<String> existingTiles;

    /**
     * Street names for the routes: the names packs lying next to the routing tiles, or null = routes carry no
     * names. A tile without a pack is normal; its roads are then nameless.
     */
    public volatile NamePacks names;

    private final Object runLock = new Object();
    private volatile RoutingEngine running;
    /** Calls are numbered as they come in; cancel() cancels every call numbered so far, running or waiting its turn. */
    private final java.util.concurrent.atomic.AtomicLong tickets = new java.util.concurrent.atomic.AtomicLong();
    private volatile long cancelledThrough;
    /** Destinations that had to be moved to find a route, "lat,lon" to {lat, lon}; guarded by runLock. */
    private final java.util.LinkedHashMap<String, double[]> adjusted = new java.util.LinkedHashMap<>();
    /** For a stand-in found because tiles beside the destination were absent: those tiles, by the key of "adjusted"; guarded by runLock. */
    private final Map<String, List<String>> adjustedWithout = new HashMap<>();
    /** The engine's own message for the failure of the last attempt; guarded by runLock. */
    private String engineError;
    /** OSM tags of the first way of the route the last successful attempt gave; guarded by runLock. */
    private String firstWay = "";
    /** The attempts take no longer than this (and never longer than timeoutMs); guarded by runLock. */
    private long limitMs = Long.MAX_VALUE;

    /**
     * @param segmentDir directory holding the .rd5 routing tiles
     * @param profile    the routing profile (.brf); lookups.dat must be in the same directory
     */
    public BRouterRouter(File segmentDir, File profile) {
        this.segmentDir = segmentDir;
        this.profile = profile;
    }

    /**
     * Aborts the call that is running and every call that is waiting for it to finish (they throw CANCELLED).
     * A call that begins after this returns is not affected.
     */
    @Override
    public void cancel() {
        cancelledThrough = tickets.get();
        RoutingEngine e = running;
        if (e != null) e.terminate();
    }

    /** The tiles a route between the two places certainly needs (the ones holding its ends) that are not on the phone. */
    public List<String> missingTiles(double fromLat, double fromLon, double toLat, double toLon) {
        Set<String> need = new LinkedHashSet<>();
        need.add(Rd5.tileName(fromLat, fromLon));
        need.add(Rd5.tileName(toLat, toLon));
        return Rd5.missing(segmentDir, need);
    }

    /**
     * Where routes to this destination really end when the place itself could not be routed to (it snapped
     * to a piece of road that leads nowhere): {lat, lon} of the stand-in a little way off, or null when the
     * destination is used as given. Known after a route() to it.
     */
    public double[] adjustedDestination(double lat, double lon) {
        synchronized (runLock) {
            double[] p = adjusted.get(key(lat, lon));
            return p == null ? null : p.clone();
        }
    }

    private static String key(double lat, double lon) { return lat + "," + lon; }

    private void checkCancelled(long ticket) throws RouteException {
        if (ticket <= cancelledThrough) throw new RouteException(RouteException.Reason.CANCELLED, "cancelled");
    }

    @Override
    public Route route(double fromLat, double fromLon, double toLat, double toLon, RouteOptions options, Double startHeadingOrNull)
            throws RouteException {
        final long ticket = tickets.incrementAndGet();
        synchronized (runLock) {
            checkCancelled(ticket);
            if (!dev.hodegos.geo.Geo.valid(fromLat, fromLon) || !dev.hodegos.geo.Geo.valid(toLat, toLon))
                throw new RouteException(RouteException.Reason.ERROR, "not a position");
            if (!profile.isFile() || !new File(profile.getParentFile(), "lookups.dat").isFile())
                throw new RouteException(RouteException.Reason.ERROR, "routing profile files are missing");
            List<String> missing = missingTiles(fromLat, fromLon, toLat, toLon);
            if (!missing.isEmpty()) {
                // the maps in between are needed as well: named now, or they would be asked for after this download
                Set<String> all = new LinkedHashSet<>(missing);
                all.addAll(missingBetween(fromLat, fromLon, toLat, toLon));
                throw noData(new ArrayList<>(all));
            }
            Double heading = startHeadingOrNull != null && !startHeadingOrNull.isNaN() ? startHeadingOrNull : null;

            // a destination that needed a stand-in last time: go there at once, unless a map it was missing has come since
            List<String> without = adjustedWithout.get(key(toLat, toLon));
            if (without != null && Rd5.missing(segmentDir, without).size() < without.size()) forgetStandIn(key(toLat, toLon));
            double[] known = adjusted.get(key(toLat, toLon));
            Route found = null;
            RouteException first = null;
            if (known != null) {
                try {
                    found = attempt(ticket, fromLat, fromLon, known[0], known[1], options, heading);
                } catch (RouteException e) {
                    if (e.reason != RouteException.Reason.NO_ROUTE) throw e;
                    forgetStandIn(key(toLat, toLon));
                }
            }
            if (found == null) {
                try {
                    found = attempt(ticket, fromLat, fromLon, toLat, toLon, options, heading);
                } catch (RouteException e) {
                    first = e;
                }
            }
            // a rider who avoids toll roads but is on one: the way off it, not a route from the street beside it
            if (heading != null && options != null && options.avoidTolls && (found != null
                    ? dev.hodegos.geo.Geo.distance(fromLat, fromLon, found.lat(0), found.lon(0)) > START_SNAP_M : first.reason == RouteException.Reason.NO_ROUTE)) {
                String way = firstWay, error = engineError;
                double[] to = adjusted.get(key(toLat, toLon));
                Route off = to == null ? offTollRoad(ticket, found, fromLat, fromLon, toLat, toLon, options, heading)
                        : offTollRoad(ticket, found, fromLat, fromLon, to[0], to[1], options, heading);
                if (off != null) found = off;
                else { firstWay = way; engineError = error; }
            }
            if (found == null) {
                boolean edge = first.reason == RouteException.Reason.NO_DATA;
                if (!edge && first.reason != RouteException.Reason.NO_ROUTE) throw first;
                found = nudged(ticket, fromLat, fromLon, toLat, toLon, options, heading, edge ? first.missingTiles : null, engineError);
                if (found == null) {
                    if (edge) throw first;
                    // no way through: if a tile between or beside the two ends is not on the phone, that is the likelier reason
                    List<String> beside = missingBeside(fromLat, fromLon, toLat, toLon);
                    if (!beside.isEmpty()) throw noData(beside);
                    throw first;
                }
            }
            // riding one way, the route sets off the other way on a one-way road: it began on the other carriageway
            if (heading != null && !found.startsWithUturn() && RouteMatcher.diff(heading, found.startBearing()) >= START_UTURN_DEG && oneWay(firstWay)) {
                String way = firstWay;
                double[] to = adjusted.get(key(toLat, toLon));      // where "found" really ends, when the place itself cannot be routed to
                Route own = to == null ? ownCarriageway(ticket, found, way, fromLat, fromLon, toLat, toLon, options, heading)
                        : ownCarriageway(ticket, found, way, fromLat, fromLon, to[0], to[1], options, heading);
                if (own != null) found = own;
                else firstWay = way;
            }
            found = found.withStartOneWay(oneWay(firstWay));
            int last = found.size() - 1;
            double startGap = dev.hodegos.geo.Geo.distance(fromLat, fromLon, found.lat(0), found.lon(0));
            double endGap = dev.hodegos.geo.Geo.distance(toLat, toLon, found.lat(last), found.lon(last));
            Route route = believed(found.withGaps(startGap, endGap), fromLat, fromLon, toLat, toLon);
            String far = farFromRoad(startGap, endGap, dev.hodegos.geo.Geo.distance(fromLat, fromLon, toLat, toLon));
            if (far != null) {
                // no road near that end: if a tile near it is not on the phone, its roads are probably there
                boolean end = far.contains("destination");
                List<String> near = Rd5.missing(segmentDir, Rd5.tilesForCircle(end ? toLat : fromLat, end ? toLon : fromLon, end ? endGap : startGap));
                java.util.Collection<String> exist = existingTiles;
                if (exist != null) near.retainAll(exist);
                if (!near.isEmpty()) throw noData(near);
                throw new RouteException(RouteException.Reason.NO_ROUTE, far);
            }
            return named(route);
        }
    }

    private void forgetStandIn(String key) {
        adjusted.remove(key);
        adjustedWithout.remove(key);
    }

    /** The route with street names from {@link #names}; the route as it is when there are none or naming fails. */
    private Route named(Route route) {
        NamePacks packs = names;
        if (packs == null) return route;
        try {
            packs.refresh();        // a pack that appeared or changed since the last route is used from now on
            return RouteNamer.name(route, packs);
        } catch (RuntimeException | OutOfMemoryError e) {
            return route;
        }
    }

    /**
     * Why a route with these distances between the places asked for and its two ends is no route, or null
     * when it is one: an end more than {@link #END_GAP_MAX_M} from any road, or a destination whose nearest
     * road is further from it (and more than {@link Route#END_GAP_WARN_M}) than the start is.
     */
    public static String farFromRoad(double startGapM, double endGapM, double straightM) {
        if (endGapM > END_GAP_MAX_M || endGapM > Route.END_GAP_WARN_M && endGapM > straightM) return "the destination is too far from any road";
        if (startGapM > END_GAP_MAX_M) return "the start is too far from any road";
        return null;
    }

    /** The way can be ridden one way only (or is a motorway or a slip road, where nobody turns round). */
    public static boolean oneWay(String tags) {
        return hasTag(tags, "oneway=yes") || hasTag(tags, "oneway=true") || hasTag(tags, "oneway=1") || hasTag(tags, "oneway=-1")
                || hasTag(tags, "junction=roundabout") || hasTag(tags, "highway=motorway") || hasTag(tags, "highway=motorway_link")
                || hasTag(tags, "highway=trunk_link");
    }

    /** The value of a tag among space-separated "key=value" tags, "" when absent. */
    public static String tagValue(String tags, String key) {
        String t = " " + tags + " ";
        int at = t.indexOf(" " + key + "=");
        if (at < 0) return "";
        int from = at + key.length() + 2, to = t.indexOf(' ', from);
        return t.substring(from, to < 0 ? t.length() : to);
    }

    /**
     * The route from the carriageway the rider is on: asked for again from places to the right and to the left
     * of where "wrong" began (the other carriageway of a divided road lies beside it), and taken when it sets
     * off the way the rider is going on a road of the same kind. Null when there is none, also when a try ran
     * out of time or memory: "wrong" is still a route, so only a cancel ends the call.
     */
    private Route ownCarriageway(long ticket, Route wrong, String wrongWay, double fromLat, double fromLon, double toLat, double toLon,
                                 RouteOptions options, double heading) throws RouteException {
        long deadline = System.nanoTime() + NUDGE_BUDGET_MS * 1_000_000L;
        String kind = tagValue(wrongWay, "highway");
        beside:
        for (double d : CARRIAGEWAY_NUDGE_M) {
            for (int side = 1; side >= -1; side -= 2) {
                if (System.nanoTime() > deadline) break beside;
                double[] p = offset(wrong.lat(0), wrong.lon(0), heading + side * 90, d);
                if (!dev.hodegos.geo.Geo.valid(p[0], p[1]) || !Rd5.missing(segmentDir, java.util.Collections.singletonList(Rd5.tileName(p[0], p[1]))).isEmpty()) continue;
                try {
                    Route r = attempt(ticket, p[0], p[1], toLat, toLon, options, heading);
                    if (RouteMatcher.diff(heading, r.startBearing()) <= CARRIAGEWAY_AGREE_DEG && tagValue(firstWay, "highway").equals(kind)
                            && dev.hodegos.geo.Geo.distance(p[0], p[1], r.lat(0), r.lon(0)) <= d) return r;
                } catch (RouteException x) {
                    if (x.reason == RouteException.Reason.CANCELLED) throw x;
                    if (x.reason != RouteException.Reason.NO_ROUTE && x.reason != RouteException.Reason.NO_DATA) return null;
                }
            }
        }
        // The engine does not see a way whose stretch here began in a map cell it has not read (cells of 1/32
        // degree; it reads the neighbour only within 250 m of the border), so the rider's own carriageway can
        // be invisible to it. The next stretch of that carriageway, a little ahead, is not: begin there, with a
        // straight line from the rider to it. With time of its own: on a long route the tries above use up theirs.
        deadline = System.nanoTime() + NUDGE_BUDGET_MS * 1_000_000L;
        for (double ahead : CARRIAGEWAY_AHEAD_M) {
            if (System.nanoTime() > deadline) return null;
            double[] p = offset(fromLat, fromLon, heading, ahead);
            if (!dev.hodegos.geo.Geo.valid(p[0], p[1]) || !Rd5.missing(segmentDir, java.util.Collections.singletonList(Rd5.tileName(p[0], p[1]))).isEmpty()) continue;
            try {
                Route r = attempt(ticket, p[0], p[1], toLat, toLon, options, heading);
                if (RouteMatcher.diff(heading, r.startBearing()) <= CARRIAGEWAY_AGREE_DEG && tagValue(firstWay, "highway").equals(kind)
                        && dev.hodegos.geo.Geo.distance(p[0], p[1], r.lat(0), r.lon(0)) <= CARRIAGEWAY_NUDGE_M[CARRIAGEWAY_NUDGE_M.length - 1])
                    return r.startingAt(fromLat, fromLon);
            } catch (RouteException x) {
                if (x.reason == RouteException.Reason.CANCELLED) throw x;
                if (x.reason != RouteException.Reason.NO_ROUTE && x.reason != RouteException.Reason.NO_DATA) return null;
            }
        }
        return null;
    }

    /**
     * The route of a rider who is on a toll road although toll roads are avoided (the engine cannot begin on a
     * road that is ruled out): toll roads are then only made expensive. It ends where "beside" (the route without them)
     * ends: the place itself may lie next to a toll road, which would then be the end. Null unless it begins on a toll
     * road where the rider is, nearer than "beside" does, and sets off the way the rider is going.
     */
    private Route offTollRoad(long ticket, Route beside, double fromLat, double fromLon, double toLat, double toLon, RouteOptions options, double heading)
            throws RouteException {
        RouteOptions leave = options.leavingTolls();
        double near = beside == null ? OffRoute.OFF_MIN_M
                : Math.min(OffRoute.OFF_MIN_M, dev.hodegos.geo.Geo.distance(fromLat, fromLon, beside.lat(0), beside.lon(0)) / 2);
        if (beside != null) {
            toLat = beside.lat(beside.size() - 1);
            toLon = beside.lon(beside.size() - 1);
        }
        try {
            limitMs = ON_TOLL_MS;
            if (!onTollRoad(ticket, near, fromLat, fromLon, leave, heading)) return null;
            limitMs = LEAVE_TOLL_MS;
            Route r = attempt(ticket, fromLat, fromLon, toLat, toLon, leave, heading);
            if (hasTag(firstWay, "toll=yes") && oneWay(firstWay) && RouteMatcher.diff(heading, r.startBearing()) >= START_UTURN_DEG)
                r = ownCarriageway(ticket, r, firstWay, fromLat, fromLon, toLat, toLon, leave, heading);
            return r == null || !hasTag(firstWay, "toll=yes") || RouteMatcher.diff(heading, r.startBearing()) > CARRIAGEWAY_AGREE_DEG
                    || dev.hodegos.geo.Geo.distance(fromLat, fromLon, r.lat(0), r.lon(0)) > near ? null : r;
        } catch (RouteException e) {
            if (e.reason == RouteException.Reason.CANCELLED) throw e;
            return null;
        } finally {
            limitMs = Long.MAX_VALUE;
        }
    }

    /** Is the road at the rider's place, no further than "near" metres away, a toll road? Asked with a short route, which takes a moment. */
    private boolean onTollRoad(long ticket, double near, double lat, double lon, RouteOptions leave, double heading) throws RouteException {
        for (double ahead : ON_TOLL_AHEAD_M) {
            double[] p = offset(lat, lon, heading, ahead);
            if (!dev.hodegos.geo.Geo.valid(p[0], p[1]) || !Rd5.missing(segmentDir, java.util.Collections.singletonList(Rd5.tileName(p[0], p[1]))).isEmpty()) continue;
            try {
                Route r = attempt(ticket, lat, lon, p[0], p[1], leave, heading);
                return hasTag(firstWay, "toll=yes") && dev.hodegos.geo.Geo.distance(lat, lon, r.lat(0), r.lon(0)) <= near;
            } catch (RouteException e) {
                if (e.reason == RouteException.Reason.CANCELLED) throw e;
            }
        }
        return false;
    }

    /**
     * Tries again with one end moved a little: the destination first, then the start, unless the engine said
     * which end it could not use. edgeTiles: the failure was a missing tile beside an end (only ends close to
     * such a tile are moved, and further). Null when nothing worked.
     */
    private Route nudged(long ticket, double fromLat, double fromLon, double toLat, double toLon, RouteOptions options, Double heading,
                         List<String> edgeTiles, String error) throws RouteException {
        String e = error == null ? "" : error;
        boolean startOnly = e.contains("start island") || e.contains("from-position"), endOnly = e.contains("target island") || e.contains("to-position");
        double[] rings = edgeTiles != null ? EDGE_RINGS_M : NUDGE_RINGS_M;
        long deadline = System.nanoTime() + NUDGE_BUDGET_MS * 1_000_000L;
        for (int end = 0; end < 2; end++) {
            boolean dest = end == 0;
            if (dest ? startOnly : endOnly) continue;
            double lat = dest ? toLat : fromLat, lon = dest ? toLon : fromLon;
            if (edgeTiles != null && !nearTile(lat, lon, edgeTiles)) continue;
            for (int ring = 0; ring < rings.length; ring++) {
                for (int k = 0; k < NUDGE_BEARINGS; k++) {
                    if (System.nanoTime() > deadline) return null;
                    double[] p = offset(lat, lon, k * 360.0 / NUDGE_BEARINGS + (ring % 2) * 180.0 / NUDGE_BEARINGS, rings[ring]);
                    if (!dev.hodegos.geo.Geo.valid(p[0], p[1]) || !Rd5.missing(segmentDir, java.util.Collections.singletonList(Rd5.tileName(p[0], p[1]))).isEmpty()) continue;
                    try {
                        Route r = dest ? attempt(ticket, fromLat, fromLon, p[0], p[1], options, heading)
                                : attempt(ticket, p[0], p[1], toLat, toLon, options, heading);
                        if (dest) {
                            if (adjusted.size() >= 16) forgetStandIn(adjusted.keySet().iterator().next());
                            adjusted.put(key(toLat, toLon), p);
                            if (edgeTiles != null) adjustedWithout.put(key(toLat, toLon), edgeTiles);
                        }
                        return r;
                    } catch (RouteException x) {
                        if (x.reason != RouteException.Reason.NO_ROUTE && x.reason != RouteException.Reason.NO_DATA) throw x;
                    }
                }
            }
        }
        return null;
    }

    /** The place is within one of the engine's search cells (1/32 degree) of one of these tiles. */
    private static boolean nearTile(double lat, double lon, List<String> tiles) {
        double d = 1.0 / 32 + 1e-6;
        for (int i = -1; i <= 1; i++) for (int j = -1; j <= 1; j++) {
            double la = lat + i * d, lo = lon + j * d;
            if (dev.hodegos.geo.Geo.valid(la, lo) && tiles.contains(Rd5.tileName(la, lo))) return true;
        }
        return false;
    }

    /** {lat, lon} of the place "meters" away in the direction "bearing" (flat-earth arithmetic: for short hops). */
    public static double[] offset(double lat, double lon, double bearing, double meters) {
        double b = Math.toRadians(bearing), mPerDeg = 111_195;
        return new double[] {lat + meters * Math.cos(b) / mPerDeg, lon + meters * Math.sin(b) / (mPerDeg * Math.max(0.01, Math.cos(Math.toRadians(lat))))};
    }

    /**
     * Tiles around the two ends that are not on the phone (and exist, as far as known): the tiles of their
     * bounding box grown by half their distance (2 km at least, 150 km at most).
     */
    List<String> missingBeside(double fromLat, double fromLon, double toLat, double toLon) {
        double straight = dev.hodegos.geo.Geo.distance(fromLat, fromLon, toLat, toLon);
        double margin = Math.max(NEIGHBOUR_MIN_M, Math.min(NEIGHBOUR_MAX_M, NEIGHBOUR_SHARE * straight));
        double south = Math.max(-90, Math.min(fromLat, toLat) - margin / 111_195), north = Math.min(90, Math.max(fromLat, toLat) + margin / 111_195);
        double dLon = margin / (111_195 * Math.max(0.05, Math.cos(Math.toRadians(Math.max(Math.abs(south), Math.abs(north))))));
        double west = Math.min(fromLon, toLon), east = Math.max(fromLon, toLon);
        if (east - west > 180) { double w = east; east = west; west = w; }        // the short way round crosses the antimeridian
        List<String> out = Rd5.missing(segmentDir, Rd5.tilesForBox(south, west - dLon, north, east + dLon));
        java.util.Collection<String> exist = existingTiles;
        if (exist != null) out.retainAll(exist);
        return out;
    }

    /** Tiles the straight line between the two places runs in for {@link #BETWEEN_MIN_M} or more that are not on the phone (and exist, as far as known), in the order of the ride. */
    private List<String> missingBetween(double fromLat, double fromLon, double toLat, double toLon) {
        double dLon = toLon - fromLon;
        if (dLon > 180) dLon -= 360; else if (dLon < -180) dLon += 360;
        double length = dev.hodegos.geo.Geo.distance(fromLat, fromLon, toLat, toLon);
        int steps = (int) Math.max(1, Math.min(4000, Math.ceil(length / 1000)));
        Map<String, Integer> in = new java.util.LinkedHashMap<>();
        for (int i = 0; i < steps; i++) {
            double t = (i + 0.5) / steps, lon = fromLon + dLon * t;
            in.merge(Rd5.tileName(fromLat + (toLat - fromLat) * t, lon >= 180 ? lon - 360 : lon < -180 ? lon + 360 : lon), 1, Integer::sum);
        }
        in.values().removeIf(n -> n * length / steps < BETWEEN_MIN_M);
        List<String> out = Rd5.missing(segmentDir, in.keySet());
        java.util.Collection<String> exist = existingTiles;
        if (exist != null) out.retainAll(exist);
        return out;
    }

    /** The route, unless it is an absurd detour that a tile missing beside the two ends explains: then NO_DATA naming the tile. */
    private Route believed(Route r, double fromLat, double fromLon, double toLat, double toLon) throws RouteException {
        double straight = dev.hodegos.geo.Geo.distance(fromLat, fromLon, toLat, toLon);
        if (r.totalMeters > DETOUR_FACTOR * straight && r.totalMeters - straight > DETOUR_MIN_EXTRA_M) {
            List<String> beside = missingBeside(fromLat, fromLon, toLat, toLon);
            // a tile far from the straight line cannot hold the short way: the long way round is then the way
            double near = Math.max(DETOUR_NEAR_MIN_M, DETOUR_NEAR_SHARE * straight);
            for (java.util.Iterator<String> it = beside.iterator(); it.hasNext(); ) {
                if (tileDistance(it.next(), fromLat, fromLon, toLat, toLon) > near) it.remove();
            }
            if (!beside.isEmpty()) throw noData(beside);
        }
        return r;
    }

    /** Metres between a routing tile and the straight line from one place to the other (0 when the line touches the tile); a huge number for a name that is none. */
    public static double tileDistance(String tile, double fromLat, double fromLon, double toLat, double toLon) {
        int[] sw = Rd5.southWest(tile);
        if (sw == null) return Double.MAX_VALUE;
        double south = sw[0], west = sw[1], north = south + Rd5.DEGREES, east = west + Rd5.DEGREES, centre = west + Rd5.DEGREES / 2.0;
        double dLon = toLon - fromLon;
        if (dLon > 180) dLon -= 360; else if (dLon < -180) dLon += 360;
        double length = dev.hodegos.geo.Geo.distance(fromLat, fromLon, toLat, toLon);
        int steps = (int) Math.max(1, Math.min(400, Math.ceil(length / 250)));
        double best = Double.MAX_VALUE;
        for (int i = 0; i <= steps; i++) {
            double la = fromLat + (toLat - fromLat) * i / steps, lo = fromLon + dLon * i / steps;
            // the nearest place of the tile to this point, the short way round the globe
            while (lo - centre > 180) lo -= 360;
            while (lo - centre < -180) lo += 360;
            best = Math.min(best, dev.hodegos.geo.Geo.distance(la, lo, Math.max(south, Math.min(north, la)), Math.max(west, Math.min(east, lo))));
        }
        return best;
    }

    /** One run of the engine. On failure the engine's own message is left in engineError. (Not private: the self-tests put failures here.) */
    protected Route attempt(long ticket, double fromLat, double fromLon, double toLat, double toLon, RouteOptions options, Double heading)
            throws RouteException {
        engineError = null;
        checkCancelled(ticket);
        RoutingContext rc = new RoutingContext();
        rc.localFunction = profile.getPath();
        rc.turnInstructionMode = 4;
        rc.memoryclass = memoryClassMb;
        RouteOptions o = options == null ? RouteOptions.DEFAULT : options;
        Map<String, String> kv = new HashMap<>();
        // the profile's switches (hodegos-moto.brf: avoid_motorways, avoid_toll, leave_toll, avoid_unpaved)
        // Only those that are on (the profile has them off): BRouter keeps the last profile by the sum of the
        // hash codes here, and with a "0" for the others any two sets of the same size would be taken for one.
        if (o.avoidMotorways) kv.put("avoid_motorways", "1");
        if (o.avoidTolls) kv.put("avoid_toll", "1");
        if (o.leavingTolls) kv.put("leave_toll", "1");
        if (o.avoidUnpaved) kv.put("avoid_unpaved", "1");
        rc.keyValues = kv;
        if (heading != null) {
            // BRouter's start direction: the first turn is costed as if arriving on this bearing
            rc.startDirection = (int) Math.round(((heading % 360) + 360) % 360);
            rc.forceUseStartDirection = true;
        }
        List<OsmNodeNamed> wps = new ArrayList<>();
        wps.add(waypoint("from", fromLat, fromLon));
        wps.add(waypoint("to", toLat, toLon));

        RoutingEngine engine;
        OsmTrack track;
        String error;
        try {
            engine = new RoutingEngine(null, null, segmentDir, wps, rc);
            engine.quite = true;                // [sic] BRouter's "quiet": do not print the track
            running = engine;
            checkCancelled(ticket);             // a cancel() that came before the engine was there to be stopped
            engine.doRun(Math.min(timeoutMs, limitMs));
            track = engine.getFoundTrack();
            error = engine.getErrorMessage();
        } catch (RouteException e) {
            throw e;
        } catch (OutOfMemoryError e) {
            throw new RouteException(RouteException.Reason.ERROR, "out of memory");
        } catch (RuntimeException e) {
            // the engine's messages name files and settings, not positions; keep only the exception's kind to be safe
            throw new RouteException(RouteException.Reason.ERROR, "routing engine: " + e.getClass().getSimpleName());
        } finally {
            running = null;
        }
        checkCancelled(ticket);
        if (error != null || track == null || track.nodes == null || track.nodes.size() < 2) {
            engineError = error;
            throw failure(error);
        }
        firstWay = "";
        for (int i = 1; i < track.nodes.size() && i <= 3 && firstWay.isEmpty(); i++) firstWay = HodegosTrackAccess.wayAt(track, i);
        return convert(track, heading, fromLat, fromLon);
    }

    /**
     * A cheap check of a routing tile that was just downloaded: its index must carry the right checksum and the
     * file must be as long as its index says (what BRouter's PhysicalFile verifies when it opens a tile), and
     * when lookups.dat is given, the tile must be of the version that file is for. Reads a few hundred bytes.
     * BRouter's full check (PhysicalFile.checkFileIntegrity) decodes every block of the tile, which takes many
     * seconds and much memory per file on a phone, so it is not run here.
     *
     * @return null when the file looks right, else why not (never a place)
     */
    public static String checkTile(File tile, File lookupsOrNull) {
        btools.mapaccess.PhysicalFile pf = null;
        try {
            if (tile == null || !tile.isFile() || tile.length() < 200) return "too short";
            int version = lookupsOrNull == null ? -1 : lookupVersion(lookupsOrNull);
            pf = new btools.mapaccess.PhysicalFile(tile, new btools.codec.DataBuffers(), version, -1);
            return null;
        } catch (java.io.IOException e) {
            String m = String.valueOf(e.getMessage());
            return m.contains("version") ? "wrong data version" : m.contains("checksum") ? "checksum error" : m.contains("short") ? "too short" : "unreadable";
        } catch (RuntimeException | OutOfMemoryError e) {
            return "unreadable";
        } finally {
            if (pf != null) pf.close();
        }
    }

    /** The "---lookupversion:N" of a lookups.dat, -1 when it cannot be read. */
    static int lookupVersion(File lookups) {
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(lookups))) {
            String line;
            for (int i = 0; i < 20 && (line = r.readLine()) != null; i++) {
                if (line.startsWith("---lookupversion:")) return Integer.parseInt(line.substring(17).trim());
            }
        } catch (java.io.IOException | RuntimeException e) {
            // unknown: the version is then not checked
        }
        return -1;
    }

    private static OsmNodeNamed waypoint(String name, double lat, double lon) {
        OsmNodeNamed n = new OsmNodeNamed();
        n.name = name;
        n.ilon = (int) ((lon + 180.) * 1000000. + 0.5);
        n.ilat = (int) ((lat + 90.) * 1000000. + 0.5);
        return n;
    }

    private static RouteException noData(List<String> tiles) {
        return new RouteException(RouteException.Reason.NO_DATA, "map data not downloaded: " + String.join(", ", tiles), tiles);
    }

    /**
     * The engine's error text as a reason. Its texts (RoutingEngine, NodesCache): "datafile X.rd5 not found" (an
     * end that has no road close by lies beside a tile that is absent), "... timeout after N seconds",
     * "from-position not mapped in existing datafile", "no track found", "target island detected",
     * "operation killed by thread-priority-watchdog".
     */
    private RouteException failure(String error) {
        String e = error == null ? "" : error;
        int df = e.indexOf("datafile ");
        int nf = e.indexOf(Rd5.SUFFIX + " not found");
        if (df >= 0 && nf > df) {
            List<String> t = new ArrayList<>();
            String name = e.substring(df + 9, nf).trim();
            if (Rd5.southWest(name) != null) t.add(name);
            return noData(t);
        }
        if (e.contains("timeout")) return new RouteException(RouteException.Reason.TIMEOUT, "no route within " + timeoutMs / 1000 + " s");
        if (e.contains("killed")) return new RouteException(RouteException.Reason.CANCELLED, "cancelled");
        if (e.contains("memory")) return new RouteException(RouteException.Reason.ERROR, "out of memory");
        boolean noRoute = error == null || e.contains("not mapped") || e.contains("no track found") || e.contains("island") || e.contains("re-tracking");
        if (!noRoute) return new RouteException(RouteException.Reason.ERROR, "routing engine error");
        return new RouteException(RouteException.Reason.NO_ROUTE, "no route found");
    }

    /**
     * BRouter's track as a Route: points, node times, and its turn hints as manoeuvres. A roundabout gets the
     * point where it is left and the direction of its exit as ridden round the ring; hints the engine puts on
     * the roundabout or on its exit are dropped (they are the roundabout itself). The time on unpaved ways is
     * the distance at a speed a scooter rides there ({@link #unpavedKmh}), not the engine's: the profile makes
     * those ways dearer than they are by giving them a lower speed. heading: the direction of travel the route was
     * asked with, or null; a route that sets off the other way begins with a U-turn, unless its first way is
     * one-way ({@link #oneWay}) or it begins more than {@link #START_SNAP_M} from the place asked for.
     */
    private static Route convert(OsmTrack track, Double heading, double fromLat, double fromLon) {
        int n = track.nodes.size();
        double[] lat = new double[n], lon = new double[n], sec = new double[n], along = new double[n];
        byte[] kinds = new byte[n];
        float before0 = 0;
        for (int i = 0; i < n; i++) {
            OsmPathElement e = track.nodes.get(i);
            lat[i] = e.getILat() / 1e6 - 90;
            lon[i] = e.getILon() / 1e6 - 180;
            float t = e.getTime();
            if (i > 0) {
                double d = dev.hodegos.geo.Geo.distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
                along[i] = along[i - 1] + d;
                String way = HodegosTrackAccess.wayAt(track, i);
                kinds[i - 1] = hasTag(way, "route=ferry") ? Route.FERRY : (byte) Names.kindOf(tagValue(way, "highway"));
                double kmh = unpavedKmh(way);
                sec[i] = sec[i - 1] + (kmh > 0 ? d * 3.6 / kmh : Math.max(0, t - before0));
            }
            before0 = t;
        }
        List<Maneuver> all = new ArrayList<>();
        int hints = HodegosTrackAccess.hintCount(track);
        Set<Integer> hinted = new java.util.HashSet<>();
        for (int i = 0; i < hints; i++) hinted.add(HodegosTrackAccess.indexInTrack(track, i));
        for (int i = 0; i < hints; i++) {
            int exit = HodegosTrackAccess.roundaboutExit(track, i);
            boolean counted = true;
            int type = maneuverType(HodegosTrackAccess.command(track, i), HodegosTrackAccess.wayBefore(track, i), HodegosTrackAccess.wayAfter(track, i));
            int at = HodegosTrackAccess.indexInTrack(track, i);
            if (type == Maneuver.NONE || at < 0 || at >= n) continue;
            if (type == Maneuver.UTURN) {
                // a small bend and the roundabout after it, added up by the engine to a U-turn: the roundabout it is
                int in = ringAhead(track, along, at);
                double bend = in > 0 ? bend(lat, lon, along, at, in > at ? in : n - 1) : 0;
                if (in > 0 && Math.abs(bend) < RING_UTURN_BEND_DEG) {
                    if (in > at && Math.abs(bend) >= RING_TURN_BEND_DEG) all.add(new Maneuver(at, bend < 0 ? Maneuver.LEFT : Maneuver.RIGHT));
                    type = Maneuver.ROUNDABOUT;
                    at = in;
                    exit = dev.hodegos.geo.DrivingSide.left(lat[at], lon[at]) ? -1 : 1;     // only its sign is used
                    counted = false;
                }
            }
            if (type != Maneuver.ROUNDABOUT) {
                // what the engine added up, turn by turn (a ring ahead keeps its word)
                List<Maneuver> each = at > 0 && addsUp(type) && ringAhead(track, along, at) < 0 ? CloseTurns.at(type, pointsFrom(track, along, at)) : null;
                if (each == null || type != Maneuver.UTURN && hinted.contains(each.get(1).index)) all.add(new Maneuver(at, type));
                else for (Maneuver m : each) if (m.index == at || !hinted.contains(m.index)) all.add(m);
                continue;
            }
            // the hint is at the entry; the roundabout lasts while the way ridden is one
            int out = at;
            while (out + 1 < n && HodegosTrackAccess.onRoundabout(track, out + 1)) out++;
            float turn = Float.NaN;
            int before = at, after = out;
            while (before > 0 && along[at] - along[before] < ROUNDABOUT_ARM_M) before--;
            while (after < n - 1 && along[after] - along[out] < ROUNDABOUT_ARM_M) after++;
            boolean clockwise = clockwise(lat, lon, before, at, out, after, exit < 0);
            if (out > at && out < n - 1 && at > 0) turn = ringTurn(lat, lon, before, at, out, after, clockwise);
            all.add(new Maneuver(at, type, counted ? Math.abs(exit) : 0, clockwise, null, null, out, turn));
        }
        List<Maneuver> ms = new ArrayList<>();
        for (Maneuver m : all) {
            boolean drop = false;
            if (m.type != Maneuver.ROUNDABOUT) for (Maneuver rb : all) {
                if (rb.type != Maneuver.ROUNDABOUT || rb.throughIndex == rb.index) continue;
                boolean soft = m.type == Maneuver.SLIGHT_LEFT || m.type == Maneuver.SLIGHT_RIGHT || m.type == Maneuver.KEEP_LEFT || m.type == Maneuver.KEEP_RIGHT
                        || m.type == Maneuver.STRAIGHT;
                // on the roundabout nothing else is said; just after it, a slight turn is the exit itself
                drop |= m.index > rb.index && m.index <= rb.throughIndex
                        || soft && m.index > rb.throughIndex && along[m.index] - along[rb.throughIndex] <= ROUNDABOUT_EXIT_HINT_M;
            }
            if (!drop) ms.add(m);
        }
        // the engine passes a fork of a motorway, or a ramp, without a word when the way taken bends only a little
        List<Maneuver> forks = new ArrayList<>();
        List<String> tags = new ArrayList<>();
        List<Float> turns = new ArrayList<>();
        for (int i = 1; i < n - 1; i++) {
            String before = HodegosTrackAccess.wayAt(track, i);
            if (!isMain(before)) continue;
            tags.clear();
            turns.clear();
            HodegosTrackAccess.waysFrom(track, i, tags, turns);
            int type = fork(before, tags, turns);
            if (type == Maneuver.NONE) type = aside(before, tags, turns);
            if (type == Maneuver.NONE) continue;
            boolean said = false;
            for (Maneuver m : ms) said |= Math.abs(along[m.index] - along[i]) <= FORK_CLEAR_M || i > m.index && along[i] - along[m.throughIndex] <= FORK_CLEAR_M;
            if (!said) forks.add(new Maneuver(i, type));
        }
        ms.addAll(forks);
        kinds[n - 1] = (byte) Names.ANY;
        Route plain = new Route(lat, lon, sec, ms).withKinds(kinds);
        if (heading == null || plain.totalMeters <= 0 || RouteMatcher.diff(heading, plain.startBearing()) < START_UTURN_DEG) return plain;
        // it sets off against the direction of travel. On a one-way road, or some way from where the rider is,
        // that is the wrong road and nothing to turn round for
        String first = "";
        for (int i = 1; i < n && i <= 3 && first.isEmpty(); i++) first = HodegosTrackAccess.wayAt(track, i);
        if (oneWay(first) || dev.hodegos.geo.Geo.distance(fromLat, fromLon, lat[0], lon[0]) > START_SNAP_M) return plain;
        // say so first (in place of anything else the engine put at the very start)
        List<Maneuver> withTurn = new ArrayList<>();
        withTurn.add(new Maneuver(0, Maneuver.UTURN));
        for (Maneuver m : ms) if (m.index > 0) withTurn.add(m);
        return new Route(lat, lon, sec, withTurn).withKinds(kinds);
    }

    /**
     * The instruction for a fork of a motorway or trunk road; NONE when there is no fork: the road ridden, the way
     * taken and another way are all such roads (a ramp or a roundabout is none), both about straight on. before: the tags of the road
     * ridden; tags and turns: of the ways that go on, the one taken first ({@link HodegosTrackAccess#waysFrom}).
     */
    public static int fork(String before, List<String> tags, List<Float> turns) {
        if (tags.size() < 2 || !canFork(before) || !canFork(tags.get(0)) || Math.abs(turns.get(0)) > FORK_MAX_DEG) return Maneuver.NONE;
        boolean left = false, right = false;
        for (int i = 1; i < tags.size(); i++) {
            double turn = Math.abs(turns.get(i));
            if (!canFork(tags.get(i)) || turn > FORK_MAX_DEG || turn - Math.abs(turns.get(0)) > FORK_ASIDE_DEG) continue;
            if (turns.get(i) < turns.get(0)) left = true; else right = true;
        }
        return left && right ? Maneuver.STRAIGHT : left ? Maneuver.KEEP_RIGHT : right ? Maneuver.KEEP_LEFT : Maneuver.NONE;
    }

    /**
     * The instruction where a motorway, trunk or primary road is left by a ramp or a road of another class at a small
     * angle while another road goes on straighter; NONE elsewhere. The arguments are those of {@link #fork}.
     */
    public static int aside(String before, List<String> tags, List<Float> turns) {
        if (tags.size() < 2 || !isMain(before) || hasTag(before, "junction=roundabout") || hasTag(tags.get(0), "junction=roundabout")) return Maneuver.NONE;
        String road = tagValue(tags.get(0), "highway");
        double turn = turns.get(0);
        if (road.isEmpty() || road.equals(tagValue(before, "highway")) || Math.abs(turn) > FORK_MAX_DEG) return Maneuver.NONE;
        for (int i = 1; i < tags.size(); i++) {
            String other = tagValue(tags.get(i), "highway");
            if (Names.kindOf(other) > Names.STREET || Names.kindOf(other) == Names.ANY || Math.abs(turn) - Math.abs(turns.get(i)) < ASIDE_STRAIGHTER_DEG) continue;
            boolean left = turn < turns.get(i);
            if (isFast(before) && road.endsWith("_link")) return left ? Maneuver.EXIT_LEFT : Maneuver.EXIT_RIGHT;
            return left ? Maneuver.KEEP_LEFT : Maneuver.KEEP_RIGHT;
        }
        return Maneuver.NONE;
    }

    private static boolean isMain(String tags) { return isFast(tags) || hasTag(tags, "highway=primary"); }

    private static boolean canFork(String tags) { return isFast(tags) && !hasTag(tags, "junction=roundabout"); }

    /** The types under which the engine hides two turns ({@link CloseTurns}). */
    private static boolean addsUp(int type) {
        return type == Maneuver.UTURN || type == Maneuver.STRAIGHT || type == Maneuver.KEEP_LEFT || type == Maneuver.KEEP_RIGHT
                || type == Maneuver.SLIGHT_LEFT || type == Maneuver.SLIGHT_RIGHT;
    }

    /** The route's points from "at" on, as far as {@link CloseTurns} looks. */
    private static List<CloseTurns.Point> pointsFrom(OsmTrack track, double[] along, int at) {
        List<CloseTurns.Point> out = new ArrayList<>();
        for (int i = Math.max(1, at); i < along.length - 1 && along[i] - along[at] <= 2 * CloseTurns.SAME_SIDE_M; i++) {
            List<String> tags = new ArrayList<>();
            List<Float> turns = new ArrayList<>();
            HodegosTrackAccess.waysFrom(track, i, tags, turns);
            out.add(new CloseTurns.Point(i, along[i], HodegosTrackAccess.turnAt(track, i), HodegosTrackAccess.wayAt(track, i), HodegosTrackAccess.wayAt(track, i + 1),
                    HodegosTrackAccess.isJunction(track, i), turns.isEmpty() ? turns : turns.subList(1, turns.size())));
        }
        return out;
    }

    /** The point within {@link #RING_UTURN_M} from point "at" on where the route comes onto a roundabout; -1 when there is none. */
    private static int ringAhead(OsmTrack track, double[] along, int at) {
        for (int i = at; i < along.length - 1 && along[i] - along[at] <= RING_UTURN_M; i++) if (HodegosTrackAccess.onRoundabout(track, i + 1)) return i;
        return -1;
    }

    /** How much the route bends at a point, -180 to 180 degrees, right positive: the road in against the road out (as far as point "end"). */
    private static double bend(double[] lat, double[] lon, double[] along, int at, int end) {
        int in = at, out = at;
        while (in > 0 && along[at] - along[in] < ROUNDABOUT_ARM_M) in--;
        while (out < end && along[out] - along[at] < ROUNDABOUT_ARM_M) out++;
        return in == at || out == at ? 0 : signed(dev.hodegos.geo.Geo.bearing(lat[at], lon[at], lat[out], lon[out]) - dev.hodegos.geo.Geo.bearing(lat[in], lon[in], lat[at], lon[at]));
    }

    /**
     * The direction of a roundabout's exit as the arrow shows it ({@link Maneuver#exitTurn}), from the way
     * actually ridden: the direction changes from the road in (point "before" to "at"), round the ring ("at"
     * to "out") and onto the road out ("out" to "after") are added up, so a ride nearly all the way round is
     * told from an early exit on the near side, which the two roads' directions alone cannot tell. The arrow
     * leaves the ring {@link #RING_SWEEP_MIN} to {@link #RING_SWEEP_MAX} degrees round it from the entry
     * (anticlockwise in right-hand traffic), so turning back is drawn as nearly a full circle.
     */
    public static float ringTurn(double[] lat, double[] lon, int before, int at, int out, int after, boolean leftHand) {
        double[] t = turned(lat, lon, before, at, out, after);
        return ringTurn(t[0] + t[1], leftHand);
    }

    /**
     * Is the roundabout driven clockwise (left-hand traffic)? What the way ridden round it shows: the ring bends to
     * the right. On a stretch of the ring too short to tell, the turns onto it and off it, which both go to the side
     * one drives on. When neither says it, the engine's word (its sign mixes the two and is wrong now and then).
     */
    public static boolean clockwise(double[] lat, double[] lon, int before, int at, int out, int after, boolean engine) {
        double[] t = turned(lat, lon, before, at, out, after);
        return Math.abs(t[1]) >= RING_BEND_DEG ? t[1] > 0 : Math.abs(t[0]) >= RING_BEND_DEG ? t[0] < 0 : engine;
    }

    /** Direction changes in degrees, clockwise positive: {onto the ring and off it, on the ring itself}. */
    private static double[] turned(double[] lat, double[] lon, int before, int at, int out, int after) {
        double[] t = new double[2];
        double prev = before == at ? Double.NaN : dev.hodegos.geo.Geo.bearing(lat[before], lon[before], lat[at], lon[at]);
        boolean ring = false;
        for (int k = at; k < out; k++) {
            if (dev.hodegos.geo.Geo.distance(lat[k], lon[k], lat[k + 1], lon[k + 1]) < 0.5) continue;
            double b = dev.hodegos.geo.Geo.bearing(lat[k], lon[k], lat[k + 1], lon[k + 1]);
            if (!Double.isNaN(prev)) t[ring ? 1 : 0] += signed(b - prev);
            ring = true;
            prev = b;
        }
        if (after != out && !Double.isNaN(prev)) t[0] += signed(dev.hodegos.geo.Geo.bearing(lat[out], lon[out], lat[after], lon[after]) - prev);
        return t;
    }

    /** As above from the sum of the direction changes, degrees, clockwise positive (turning back in right-hand traffic: about -180). */
    public static float ringTurn(double turnedDeg, boolean leftHand) {
        // degrees round the ring from the entry to the exit, in the direction the ring is ridden
        double sweep = Math.max(RING_SWEEP_MIN, Math.min(RING_SWEEP_MAX, leftHand ? 180 + turnedDeg : 180 - turnedDeg));
        return (float) (leftHand ? sweep - 180 : 180 - sweep);
    }

    /** Degrees into -180 (exclusive) to 180. */
    private static double signed(double deg) {
        double d = deg % 360;
        if (d > 180) d -= 360;
        if (d <= -180) d += 360;
        return d;
    }

    /**
     * The speed in km/h a scooter rides a way whose speed in the routing profile is a cost, not a speed (unpaved
     * surfaces, rough tracks: hodegos-moto.brf gives them less than is ridden there, so that a paved road wins); 0 for every
     * other way, whose time is the engine's. The way's own speed limit, when it has one, is not exceeded.
     */
    public static double unpavedKmh(String tags) {
        if (tags == null || tags.isEmpty()) return 0;
        String surface = tagValue(tags, "surface"), track = tagValue(tags, "tracktype"), highway = tagValue(tags, "highway");
        double kmh = 0;
        if (!surface.isEmpty()) {
            switch (surface) {
                case "paved": case "asphalt": case "concrete": case "paving_stones": case "cobblestone": case "sett": break;     // the profile's speed is a speed
                case "fine_gravel": case "compacted": kmh = 40; break;
                case "gravel": case "unpaved": case "pebblestone": case "wood": case "metal": case "grass_paver": kmh = 30; break;
                default: kmh = 20; break;           // ground, dirt, grass, sand, earth, mud, ...
            }
        }
        if (!track.isEmpty() && !track.equals("grade1")) kmh = slower(kmh, track.equals("grade2") ? 30 : track.equals("grade3") ? 25 : 15);
        // a track, path or untagged road is given 5 km/h by the profile unless it is a grade1 track
        if ((highway.equals("track") || highway.equals("road") || highway.equals("path")) && !track.equals("grade1")) kmh = slower(kmh, 25);
        if (kmh <= 0) return 0;
        String limit = tagValue(tags, "maxspeed");
        try {
            if (!limit.isEmpty()) kmh = Math.min(kmh, Math.max(5, Double.parseDouble(limit)));
        } catch (NumberFormatException e) {
            // "urban", "walk": no number to hold to
        }
        return kmh;
    }

    private static double slower(double a, double b) { return a <= 0 ? b : Math.min(a, b); }

    /**
     * BRouter's turn command as a manoeuvre type; NONE for the ones that are not instructions (off route,
     * beeline, end). wayBefore / wayAfter: the OSM tags of the ways ("highway=motorway oneway=yes").
     */
    public static int maneuverType(int cmd, String wayBefore, String wayAfter) {
        // leaving a motorway or trunk road onto its ramp is "take the exit", whatever the angle is called
        boolean ramp = isFast(wayBefore) && (hasTag(wayAfter, "highway=motorway_link") || hasTag(wayAfter, "highway=trunk_link"));
        if (cmd == HodegosTrackAccess.C) return Maneuver.STRAIGHT;
        if (cmd == HodegosTrackAccess.TL) return Maneuver.LEFT;
        if (cmd == HodegosTrackAccess.TSLL) return ramp ? Maneuver.EXIT_LEFT : Maneuver.SLIGHT_LEFT;
        if (cmd == HodegosTrackAccess.TSHL) return Maneuver.SHARP_LEFT;
        if (cmd == HodegosTrackAccess.TR) return Maneuver.RIGHT;
        if (cmd == HodegosTrackAccess.TSLR) return ramp ? Maneuver.EXIT_RIGHT : Maneuver.SLIGHT_RIGHT;
        if (cmd == HodegosTrackAccess.TSHR) return Maneuver.SHARP_RIGHT;
        if (cmd == HodegosTrackAccess.KL) return ramp ? Maneuver.EXIT_LEFT : Maneuver.KEEP_LEFT;
        if (cmd == HodegosTrackAccess.KR) return ramp ? Maneuver.EXIT_RIGHT : Maneuver.KEEP_RIGHT;
        if (cmd == HodegosTrackAccess.TLU || cmd == HodegosTrackAccess.TRU || cmd == HodegosTrackAccess.TU) return Maneuver.UTURN;
        if (cmd == HodegosTrackAccess.RNDB || cmd == HodegosTrackAccess.RNLB) return Maneuver.ROUNDABOUT;
        if (cmd == HodegosTrackAccess.EL) return Maneuver.EXIT_LEFT;
        if (cmd == HodegosTrackAccess.ER) return Maneuver.EXIT_RIGHT;
        return Maneuver.NONE;
    }

    private static boolean isFast(String tags) { return hasTag(tags, "highway=motorway") || hasTag(tags, "highway=trunk"); }

    /** A whole "key=value" among space-separated tags ("highway=motorway" is not in "highway=motorway_link"). */
    private static boolean hasTag(String tags, String tag) { return (" " + tags + " ").contains(" " + tag + " "); }
}
