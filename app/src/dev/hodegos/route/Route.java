package dev.hodegos.route;

import dev.hodegos.geo.Geo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A computed route: a line of points with the distance and the expected time from the start at each point,
 * and the manoeuvres along it. Immutable. Plain Java.
 */
public final class Route {
    /** Assumed speed when the router gave no times: 50 km/h. */
    public static final double DEFAULT_MPS = 50 / 3.6;

    /** The direction a route sets off in is measured over this many metres: its first segment may be a short hop sideways onto the road. */
    public static final double START_DIRECTION_M = 25;

    /** In place of a class of road in {@link #withKinds}: the segment is a ferry. */
    public static final byte FERRY = -2;

    private final double[] lat, lon, meters, seconds;
    /** Per segment (by its first point), or null: see {@link #kindAt} and {@link #roadAt}. Never changed once set. */
    private final byte[] kinds;
    private final String[] roads;
    /** Per point: expected seconds aboard ferries from there on; null = no ferry on the route. */
    private final double[] ferryLeft;
    /** In route order; the last one is always ARRIVE at the last point. */
    public final List<Maneuver> maneuvers;
    public final double totalMeters, totalSeconds;
    /**
     * Metres between the place the route was asked from and its first point, and between the destination asked
     * for and its last point: how far the nearest usable road is from each. 0 when not known (a route not made
     * by a router). See {@link #withGaps}.
     */
    public final double startGapM, endGapM;
    /**
     * The route sets off on a road that can be ridden one way only (a carriageway of a divided road, a
     * motorway, a slip road): nobody is told to turn round there. False when not known.
     */
    public final boolean startOneWay;
    /** A route that ends further than this from the destination asked for is worth a word to the rider ("Ends 1.2 km from the place"). */
    public static final double END_GAP_WARN_M = 300;

    /**
     * @param secondsOrNull seconds from the start at each point (not decreasing), or null = unknown
     * @param maneuvers     in any order; manoeuvres outside the route are dropped, ARRIVE is added when missing
     */
    public Route(double[] lat, double[] lon, double[] secondsOrNull, List<Maneuver> maneuvers) {
        this(lat, lon, secondsOrNull, maneuvers, 0, 0);
    }

    /** As above, with {@link #startGapM} and {@link #endGapM}. */
    public Route(double[] lat, double[] lon, double[] secondsOrNull, List<Maneuver> maneuvers, double startGapM, double endGapM) {
        this(lat, lon, secondsOrNull, maneuvers, startGapM, endGapM, false);
    }

    /** As above, with {@link #startOneWay}. */
    public Route(double[] lat, double[] lon, double[] secondsOrNull, List<Maneuver> maneuvers, double startGapM, double endGapM, boolean startOneWay) {
        this(lat, lon, secondsOrNull, maneuvers, startGapM, endGapM, startOneWay, null, null);
    }

    /**
     * @param kinds per segment (index of its first point): the class of road it runs on, a {@link Names} class
     *              constant or {@link Names#ANY}; null = not known
     * @param roads per segment: the name of the road it runs on, null where not known; null = no names
     */
    private Route(double[] lat, double[] lon, double[] secondsOrNull, List<Maneuver> maneuvers, double startGapM, double endGapM, boolean startOneWay,
                  byte[] kinds, String[] roads) {
        this.kinds = kinds != null && lat != null && kinds.length == lat.length ? kinds : null;
        this.roads = roads != null && lat != null && roads.length == lat.length ? roads : null;
        this.startOneWay = startOneWay;
        this.startGapM = startGapM > 0 ? startGapM : 0;
        this.endGapM = endGapM > 0 ? endGapM : 0;
        if (lat == null || lon == null || lat.length != lon.length || lat.length < 2) throw new IllegalArgumentException("a route needs two points");
        int n = lat.length;
        this.lat = lat.clone();
        this.lon = lon.clone();
        meters = new double[n];
        for (int i = 1; i < n; i++) meters[i] = meters[i - 1] + Geo.distance(lat[i - 1], lon[i - 1], lat[i], lon[i]);
        totalMeters = meters[n - 1];
        seconds = new double[n];
        boolean timed = secondsOrNull != null && secondsOrNull.length == n && secondsOrNull[n - 1] > 0;
        for (int i = 1; i < n; i++) {
            // never backwards, whatever the router wrote
            seconds[i] = timed ? Math.max(seconds[i - 1], secondsOrNull[i] - secondsOrNull[0]) : meters[i] / DEFAULT_MPS;
        }
        totalSeconds = seconds[n - 1];
        double[] ferry = new double[n];
        for (int i = n - 2; i >= 0; i--) ferry[i] = ferry[i + 1] + (ferryAt(i) ? seconds[i + 1] - seconds[i] : 0);
        ferryLeft = ferry[0] > 0 ? ferry : null;
        List<Maneuver> ms = new ArrayList<>();
        if (maneuvers != null) for (Maneuver m : maneuvers) {
            if (m != null && m.index >= 0 && m.index < n && m.type != Maneuver.NONE && (m.type != Maneuver.ARRIVE || m.index == n - 1))
                ms.add(m.throughIndex < n ? m : m.through(m.index, Float.NaN));
        }
        Collections.sort(ms, (a, b) -> Integer.compare(a.index, b.index));
        if (ms.isEmpty() || ms.get(ms.size() - 1).type != Maneuver.ARRIVE) ms.add(new Maneuver(n - 1, Maneuver.ARRIVE));
        this.maneuvers = Collections.unmodifiableList(ms);
    }

    /** The same route with the distances from the places asked for to its two ends filled in. */
    public Route withGaps(double startGapM, double endGapM) {
        return new Route(lat, lon, seconds, maneuvers, startGapM, endGapM, startOneWay, kinds, roads);
    }

    /** The same route with {@link #startOneWay} set. */
    public Route withStartOneWay(boolean oneWay) {
        return oneWay == startOneWay ? this : new Route(lat, lon, seconds, maneuvers, startGapM, endGapM, oneWay, kinds, roads);
    }

    /** The same route with the class of road of each segment ({@link #kindAt}); an array of another length is ignored. */
    public Route withKinds(byte[] kinds) {
        return new Route(lat, lon, seconds, maneuvers, startGapM, endGapM, startOneWay, kinds == null ? null : kinds.clone(), roads);
    }

    /**
     * The same route with street names: the road of each segment ({@link #roadAt}) and the manoeuvres with
     * their roads filled in (the same manoeuvres, {@link Maneuver#named}).
     */
    public Route withRoads(String[] roads, List<Maneuver> named) {
        return new Route(lat, lon, seconds, named == null ? maneuvers : named, startGapM, endGapM, startOneWay, kinds, roads == null ? null : roads.clone());
    }

    /** The class of road segment i runs on: a {@link Names} class constant, or {@link Names#ANY} when not known. */
    public int kindAt(int segment) { return kinds == null || segment < 0 || segment >= kinds.length || ferryAt(segment) ? Names.ANY : kinds[segment]; }

    /** Is segment i a ferry? False when not known. */
    public boolean ferryAt(int segment) { return kinds != null && segment >= 0 && segment < kinds.length && kinds[segment] == FERRY; }

    /** Expected seconds aboard ferries from this distance along the route to its end. */
    public double ferrySecondsFrom(double alongM) {
        if (ferryLeft == null) return 0;
        int i = segmentAt(alongM);
        return ferryLeft[i + 1] + (ferryAt(i) ? Math.max(0, seconds[i + 1] - secondsAtMeters(alongM)) : 0);
    }

    /** The name of the road segment i runs on; null when not known. */
    public String roadAt(int segment) { return roads == null || segment < 0 || segment >= roads.length ? null : roads[segment]; }

    /** Does the route carry street names at all? */
    public boolean hasRoads() { return roads != null; }

    /**
     * The same route with a first point put before it (the rider's own place, when the router could only begin
     * a little further on): a straight line to the old first point, ridden at the speed of the old first stretch.
     */
    public Route startingAt(double fromLat, double fromLon) {
        int n = lat.length;
        double d = Geo.distance(fromLat, fromLon, lat[0], lon[0]);
        if (d < 1) return this;
        double mps = seconds[1] > 0 && meters[1] > 0 ? meters[1] / seconds[1] : DEFAULT_MPS;
        double[] la = new double[n + 1], lo = new double[n + 1], sec = new double[n + 1];
        la[0] = fromLat;
        lo[0] = fromLon;
        for (int i = 0; i < n; i++) { la[i + 1] = lat[i]; lo[i + 1] = lon[i]; sec[i + 1] = d / mps + seconds[i]; }
        List<Maneuver> ms = new ArrayList<>();
        for (Maneuver m : maneuvers)
            ms.add(new Maneuver(m.index + 1, m.type, m.roundaboutExit, m.leftHand, m.roadBefore, m.roadAfter, m.throughIndex + 1, m.exitTurn));
        byte[] k = null;
        String[] r = null;
        if (kinds != null) { k = new byte[n + 1]; k[0] = (byte) Names.ANY; System.arraycopy(kinds, 0, k, 1, n); }
        if (roads != null) { r = new String[n + 1]; System.arraycopy(roads, 0, r, 1, n); }
        return new Route(la, lo, sec, ms, 0, endGapM, startOneWay, k, r);
    }

    /** The route ends so far from the destination asked for that the rider should be told ({@link #END_GAP_WARN_M}). */
    public boolean endsFarFromDestination() { return endGapM > END_GAP_WARN_M; }

    /**
     * The route begins by turning round: it was asked for with a direction of travel and leaves the other way
     * (a U-turn manoeuvre at its first point). The rider is then on its line riding against it, and that is
     * not a reason for another route: see {@link OffRoute}.
     */
    public boolean startsWithUturn() {
        Maneuver first = maneuvers.get(0);
        return first.type == Maneuver.UTURN && first.index == 0;
    }

    /** The direction the route sets off in, degrees clockwise from north: from its first point to the point {@link #START_DIRECTION_M} on. */
    public double startBearing() {
        int i = 1;
        while (i < lat.length - 1 && meters[i] < START_DIRECTION_M) i++;
        return Geo.bearing(lat[0], lon[0], lat[i], lon[i]);
    }

    public int size() { return lat.length; }
    /** All points, for a picture of the route. The route's own arrays: not to be changed. */
    public double[] lats() { return lat; }
    public double[] lons() { return lon; }
    public double lat(int i) { return lat[i]; }
    public double lon(int i) { return lon[i]; }
    /** Metres from the start to point i. */
    public double metersAt(int i) { return meters[i]; }
    /** Expected seconds from the start to point i. */
    public double secondsAt(int i) { return seconds[i]; }

    /** The segment (index of its first point, 0 to size-2) that holds this distance from the start. */
    public int segmentAt(double alongM) {
        int lo = 0, hi = lat.length - 2;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (meters[mid] <= alongM) lo = mid; else hi = mid - 1;
        }
        return lo;
    }

    /** Expected seconds from the start to this distance along the route. */
    public double secondsAtMeters(double alongM) {
        if (alongM <= 0) return 0;
        if (alongM >= totalMeters) return totalSeconds;
        int i = segmentAt(alongM);
        double len = meters[i + 1] - meters[i];
        return len <= 0 ? seconds[i] : seconds[i] + (seconds[i + 1] - seconds[i]) * (alongM - meters[i]) / len;
    }

    /** Direction of segment i in degrees clockwise from north. */
    public double bearing(int segment) { return Geo.bearing(lat[segment], lon[segment], lat[segment + 1], lon[segment + 1]); }

    /** The place at this distance from the start: out[0] = latitude, out[1] = longitude. */
    public void pointAt(double alongM, double[] out) {
        if (alongM <= 0) { out[0] = lat[0]; out[1] = lon[0]; return; }
        int n = lat.length;
        if (alongM >= totalMeters) { out[0] = lat[n - 1]; out[1] = lon[n - 1]; return; }
        int i = segmentAt(alongM);
        double len = meters[i + 1] - meters[i], t = len <= 0 ? 0 : (alongM - meters[i]) / len;
        out[0] = lat[i] + (lat[i + 1] - lat[i]) * t;
        out[1] = lon[i] + (lon[i + 1] - lon[i]) * t;
    }
}
