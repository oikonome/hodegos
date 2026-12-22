package dev.hodegos.geo;

/** Distance and direction between two places on the ground. Plain Java, self-tested. */
public final class Geo {
    private Geo() {}

    private static final double EARTH_M = 6_371_008.8;
    private static final String[] COMPASS = {"north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest"};
    /** Closer than this the direction means nothing: two fixes of the same place differ by more. */
    public static final double HERE_M = 10;

    public static boolean valid(double lat, double lon) {
        return !Double.isNaN(lat) && !Double.isNaN(lon) && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180;
    }

    /** Metres along the ground (great circle). */
    public static double distance(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2), dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * EARTH_M * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /** Direction from the first place to the second, in degrees clockwise from north, 0 to 360. */
    public static double bearing(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2), dl = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dl) * Math.cos(p2), x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    /** "north", "northeast", ... for a bearing in degrees. */
    public static String compass(double bearing) {
        double b = ((bearing % 360) + 360) % 360;
        return COMPASS[(int) Math.floor((b + 22.5) / 45) % 8];
    }

    /** From here to there in words: "240 ft northwest", or "Less than 30 ft away" when the two are as good as the same place. */
    public static String describe(double hereLat, double hereLon, double thereLat, double thereLon, boolean miles) {
        double d = distance(hereLat, hereLon, thereLat, thereLon);
        if (d < HERE_M) return "Less than " + (miles ? "30 ft" : "10 m") + " away";
        return Units.distance(d, miles) + " " + compass(bearing(hereLat, hereLon, thereLat, thereLon));
    }
}
