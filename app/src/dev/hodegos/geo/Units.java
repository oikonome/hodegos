package dev.hodegos.geo;

import java.util.Locale;

/**
 * Distances in the user's unit (the dash's own setting: km or miles). Plain Java, self-tested.
 *
 * The dash reports its odometer in kilometres whatever unit it shows (a dash set to miles shows
 * 2000 km as 1242). So the raw value is always km and is converted here for a dash set to miles.
 */
public final class Units {
    private Units() {}

    public static final double KM_PER_MILE = 1.609344, M_PER_FOOT = 0.3048;

    /**
     * Whole miles in this many kilometres, rounded down: an odometer shows the next mile only once it is
     * complete, so this is the number on the dash (2000 km reads 1242, not 1243).
     */
    public static long kmToMiles(long km) { return km <= 0 ? 0 : (long) Math.floor(km / KM_PER_MILE + 1e-9); }

    /** The odometer as the dash shows it: "1242 mi" on a dash set to miles, "2000 km" otherwise. km = what RIDE_STATE carries. */
    public static String odometer(long km, boolean miles) { return miles ? kmToMiles(km) + " mi" : Math.max(0, km) + " km"; }

    /**
     * A distance to walk, short and rounded: "240 ft", "0.3 mi", "12 mi" in miles; "70 m", "1.4 km", "12 km"
     * otherwise. Feet and metres are rounded to 5 below 100 and to 10 above: nobody paces out single feet,
     * and the phone's position is not that good anyway. The unit is chosen from the rounded number, so a
     * value just under a boundary reads "1.0 km" and "10 km" ("10 mi"), never "1000 m" or "10.0 km".
     */
    public static String distance(double meters, boolean miles) {
        if (Double.isNaN(meters) || meters < 0) meters = 0;
        if (miles) {
            double mi = meters / (KM_PER_MILE * 1000);
            if (mi < 0.1) return step(meters / M_PER_FOOT) + " ft";
            return tenths(mi) + " mi";
        }
        long m = step(meters);
        if (m < 1000) return m + " m";
        return tenths(meters / 1000) + " km";
    }

    /** One decimal below ten ("9.9"), whole numbers from ten on ("10"): decided after rounding. */
    private static String tenths(double v) {
        long t = Math.round(v * 10);
        return t < 100 ? String.format(Locale.US, "%d.%d", t / 10, t % 10) : String.valueOf(Math.round(v));
    }

    private static long step(double v) {
        long s = v < 100 ? 5 : 10;
        return Math.round(v / s) * s;
    }
}
