package dev.hodegos.route;

/** One position from the phone's location source. Immutable. Plain Java. */
public final class Fix {
    public final double lat, lon;
    /** Horizontal accuracy in metres (68 % radius, as Android reports it); NaN = unknown. */
    public final float accuracyM;
    /** Direction of travel in degrees clockwise from north; NaN = unknown (standing still). */
    public final float bearingDeg;
    /** Speed over ground in m/s; NaN = unknown. */
    public final float speedMps;
    /** When the fix was taken, milliseconds. Only differences matter, except for the arrival time shown (epoch then). */
    public final long timeMs;

    public Fix(double lat, double lon, float accuracyM, float bearingDeg, float speedMps, long timeMs) {
        this.lat = lat;
        this.lon = lon;
        this.accuracyM = accuracyM;
        this.bearingDeg = bearingDeg;
        this.speedMps = speedMps;
        this.timeMs = timeMs;
    }

    public boolean hasBearing() { return !Float.isNaN(bearingDeg); }
    public boolean hasSpeed() { return !Float.isNaN(speedMps); }
    public boolean hasAccuracy() { return !Float.isNaN(accuracyM); }
}
