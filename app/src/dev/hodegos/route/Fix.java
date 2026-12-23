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
    /** When the fix was taken, milliseconds. Only differences matter: a clock that is never set back. */
    public final long timeMs;
    /** The same moment on the phone's clock (epoch), for the arrival time shown. The phone may correct that clock during the ride. */
    public final long wallMs;

    /** One clock for both. */
    public Fix(double lat, double lon, float accuracyM, float bearingDeg, float speedMps, long timeMs) {
        this(lat, lon, accuracyM, bearingDeg, speedMps, timeMs, timeMs);
    }

    public Fix(double lat, double lon, float accuracyM, float bearingDeg, float speedMps, long timeMs, long wallMs) {
        this.lat = lat;
        this.lon = lon;
        this.accuracyM = accuracyM;
        this.bearingDeg = bearingDeg;
        this.speedMps = speedMps;
        this.timeMs = timeMs;
        this.wallMs = wallMs;
    }

    /**
     * A fix from the phone: takenMs = when it was taken on the clock that runs since the phone started, nowMs = that
     * clock now, wallNowMs = the wall clock now. Guidance runs on the first, so setting the phone's clock back
     * during a ride holds up no reroute.
     */
    public static Fix taken(double lat, double lon, float accuracyM, float bearingDeg, float speedMps, long takenMs, long nowMs, long wallNowMs) {
        return new Fix(lat, lon, accuracyM, bearingDeg, speedMps, takenMs, wallNowMs - Math.max(0, nowMs - takenMs));
    }

    public boolean hasBearing() { return !Float.isNaN(bearingDeg); }
    public boolean hasSpeed() { return !Float.isNaN(speedMps); }
    public boolean hasAccuracy() { return !Float.isNaN(accuracyM); }
}
