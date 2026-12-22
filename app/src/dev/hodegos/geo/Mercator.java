package dev.hodegos.geo;

/**
 * Web-Mercator arithmetic for the tile map (the projection of the usual raster map tiles). Plain Java,
 * self-tested. Places are "world" coordinates: x and y from 0 to 1 across the whole map, x eastwards from
 * 180° west, y southwards from about 85° north. At zoom z the world is 2^z tiles wide.
 */
public final class Mercator {
    private Mercator() {}

    /** The projection ends here (the map is a square). */
    public static final double MAX_LAT = 85.05112878;
    private static final double EQUATOR_M = 40_075_016.686;

    public static double x(double lon) { return (lon + 180) / 360; }

    public static double y(double lat) {
        double s = Math.sin(Math.toRadians(Math.max(-MAX_LAT, Math.min(MAX_LAT, lat))));
        return 0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI);
    }

    public static double lon(double x) { return x * 360 - 180; }

    public static double lat(double y) { return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y)))); }

    /** Tiles across the world at this zoom. */
    public static int tiles(int zoom) { return 1 << zoom; }

    /** Metres on the ground per screen pixel at this latitude, when a tile is drawn tilePx pixels wide. */
    public static double metersPerPixel(double lat, double zoom, double tilePx) {
        return EQUATOR_M * Math.cos(Math.toRadians(lat)) / (tilePx * Math.pow(2, zoom));
    }

    /**
     * The zoom (a fraction is fine) at which two places are both inside a view of w x h pixels with padPx
     * free around them, between min and max. Two places that are the same give max.
     */
    public static double fitZoom(double x1, double y1, double x2, double y2, int w, int h, int padPx, double tilePx, double min, double max) {
        double dx = Math.abs(x1 - x2), dy = Math.abs(y1 - y2);
        double roomW = Math.max(1, w - 2.0 * padPx), roomH = Math.max(1, h - 2.0 * padPx);
        double zx = dx <= 0 ? max : log2(roomW / (dx * tilePx)), zy = dy <= 0 ? max : log2(roomH / (dy * tilePx));
        double z = Math.min(zx, zy);
        return Double.isNaN(z) ? max : Math.max(min, Math.min(max, z));
    }

    private static double log2(double v) { return Math.log(v) / Math.log(2); }

    /** A scale bar: how many pixels long and what to write next to it. */
    public static final class Scale {
        public final double px;
        public final String label;
        Scale(double px, String label) { this.px = px; this.label = label; }
    }

    private static final double[] FEET = {20, 50, 100, 200, 500, 1000, 2000}, MILES = {0.5, 1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000},
            METERS = {5, 10, 20, 50, 100, 200, 500}, KM = {1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000};

    /** The longest round length (in the user's unit) that fits into maxPx pixels; the shortest one when none does. */
    public static Scale scale(double metersPerPx, double maxPx, boolean miles) {
        double[] small = miles ? FEET : METERS, big = miles ? MILES : KM;
        double smallM = miles ? Units.M_PER_FOOT : 1, bigM = miles ? Units.KM_PER_MILE * 1000 : 1000;
        Scale best = null;
        for (double v : small) {
            double px = v * smallM / metersPerPx;
            if (best == null || px <= maxPx) best = new Scale(px, num(v) + (miles ? " ft" : " m"));
        }
        for (double v : big) {
            double px = v * bigM / metersPerPx;
            if (px <= maxPx) best = new Scale(px, num(v) + (miles ? " mi" : " km"));
        }
        return best;
    }

    private static String num(double v) { return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v); }
}
