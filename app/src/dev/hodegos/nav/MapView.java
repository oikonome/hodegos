package dev.hodegos.nav;

/**
 * A square picture of the route for the dash's two map pages of navigation (its overview of the whole
 * route and its near view around the rider): which place is in the middle and how many metres one pixel is.
 * North is up. The dash draws the rider itself, at the pixel the navigation update names; a place more than
 * {@link #MARK_RADIUS} pixels from the middle is outside what its round screen shows. Immutable. Plain Java.
 */
public final class MapView {
    /** Side of the dash screen in pixels. */
    public static final int SIZE = 480;
    /** The rider's mark must be this near the middle (a view with the mark further out is not sent). */
    public static final int MARK_RADIUS = 210;
    /** The whole route fits a circle of this radius. */
    public static final int FIT_RADIUS = 168;
    private static final double M_PER_DEG = 111_320;

    /** The route, degrees. Not copied: the arrays are the route's own and never change. */
    public final double[] lat, lon;
    public final double midLat, midLon, metersPerPixel;

    private MapView(double[] lat, double[] lon, double midLat, double midLon, double metersPerPixel) {
        this.lat = lat;
        this.lon = lon;
        this.midLat = midLat;
        this.midLon = midLon;
        this.metersPerPixel = metersPerPixel;
    }

    /** The whole route, as large as fits {@link #FIT_RADIUS}; never closer than 1 m a pixel. */
    public static MapView fit(double[] lat, double[] lon) {
        double minLa = 90, maxLa = -90, minLo = 180, maxLo = -180;
        for (int i = 0; i < lat.length; i++) {
            minLa = Math.min(minLa, lat[i]); maxLa = Math.max(maxLa, lat[i]);
            minLo = Math.min(minLo, lon[i]); maxLo = Math.max(maxLo, lon[i]);
        }
        double midLa = (minLa + maxLa) / 2, midLo = (minLo + maxLo) / 2, k = Math.cos(Math.toRadians(midLa)), far = 0;
        for (int i = 0; i < lat.length; i++) far = Math.max(far, Math.hypot((lon[i] - midLo) * k, lat[i] - midLa) * M_PER_DEG);
        return new MapView(lat, lon, midLa, midLo, Math.max(1, far / FIT_RADIUS));
    }

    /** The route around a place, at a fixed scale. */
    public static MapView around(double[] lat, double[] lon, double midLat, double midLon, double metersPerPixel) {
        return new MapView(lat, lon, midLat, midLon, metersPerPixel);
    }

    /** A place this many metres from another, in a direction (degrees clockwise from north): {lat, lon}. */
    public static double[] ahead(double lat, double lon, double bearingDeg, double meters) {
        double b = Math.toRadians(bearingDeg);
        return new double[] {lat + Math.cos(b) * meters / M_PER_DEG, lon + Math.sin(b) * meters / (M_PER_DEG * Math.cos(Math.toRadians(lat)))};
    }

    public double x(double la, double lo) { return SIZE / 2.0 + (lo - midLon) * Math.cos(Math.toRadians(midLat)) * M_PER_DEG / metersPerPixel; }
    public double y(double la, double lo) { return SIZE / 2.0 - (la - midLat) * M_PER_DEG / metersPerPixel; }

    /** Pixels between a place and the middle of the picture. */
    public double fromMiddle(double la, double lo) { return Math.hypot(x(la, lo) - SIZE / 2.0, y(la, lo) - SIZE / 2.0); }
}
