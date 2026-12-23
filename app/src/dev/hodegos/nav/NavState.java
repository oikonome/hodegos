package dev.hodegos.nav;

/**
 * What the navigation source (Google Maps' notification, or the offline router on OpenStreetMap data) knows
 * right now. Immutable once handed to {@link NavController}. Plain Java.
 */
public final class NavState {
    /** Navigation ended / nothing to show. */
    public static final NavState IDLE = new NavState();

    public boolean active;
    /** Distance to the next manoeuvre in metres, -1 when unknown. */
    public int distanceToTurnMeters = -1;
    /** The distance as the source wrote it ("0.3 mi"), for the phone UI only; may be null. */
    public String distanceText;
    /** Road being ridden / road after the next manoeuvre; either may be null. */
    public String currentRoad, nextRoad;
    /** Manoeuvre arrow as PNG bytes, or null (the renderer then draws a plain one). */
    public byte[] maneuverPng;
    /**
     * The next manoeuvre as one of the dev.hodegos.route.Maneuver type constants, 0 = unknown / none. Set by the
     * source that has no arrow picture; Google Maps leaves it 0 and gives {@link #maneuverPng}.
     */
    public int maneuver;
    /**
     * For a roundabout: the exit to take, counted from the entry (1 = first exit), 0 = unknown. Negative for a
     * roundabout driven clockwise (left-hand traffic): -2 = second exit. For a U-turn: negative where traffic
     * keeps left (one turns round to the right there), else 0.
     */
    public int roundaboutExit;
    /** Traffic keeps left here; null = not known (a message, "Rerouting"): the dash is then told what it was told last. */
    public Boolean leftHand;
    /** Arrival time, remaining time and remaining distance as display text; any may be null. */
    public String eta, remainingTime, remainingDistance;

    /**
     * The route as points in degrees, for the dash's two map pages; null when the source has none (Google Maps
     * gives text only). The arrays are shared and never change: a new route is a new pair of arrays.
     */
    public double[] routeLat, routeLon;
    /** Where the rider is, degrees, and the direction of travel (degrees clockwise from north); NaN = unknown. */
    public double posLat = Double.NaN, posLon = Double.NaN, heading = Double.NaN;

    public static NavState active(int meters, String currentRoad, String nextRoad) {
        NavState s = new NavState();
        s.active = true;
        s.distanceToTurnMeters = meters;
        s.currentRoad = currentRoad;
        s.nextRoad = nextRoad;
        return s;
    }

    /** "200 m" / "1.2 km" for the phone UI when the source gave no text. */
    public String distanceLabel() {
        if (distanceText != null && !distanceText.isEmpty()) return distanceText;
        if (distanceToTurnMeters < 0) return "";
        if (distanceToTurnMeters < 1000) return distanceToTurnMeters + " m";
        return (distanceToTurnMeters / 100) / 10.0 + " km";
    }
}
