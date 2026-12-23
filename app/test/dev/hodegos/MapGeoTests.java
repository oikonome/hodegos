package dev.hodegos;
import dev.hodegos.geo.DrivingSide;
import dev.hodegos.geo.LabelLine;
import dev.hodegos.geo.Mercator;
import dev.hodegos.geo.Tiles;

/** Self-tests of the map arithmetic and the tile rules. */
final class MapGeoTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static boolean near(double a, double b, double tol) { return Math.abs(a - b) <= tol; }

    static void run() {
        mercator();
        tiles();
        drivingSide();
        labels();
    }

    private static void drivingSide() {
        double[][] left = {{51.51, -0.13}, {55.95, -3.19}, {53.35, -6.26}, {35.90, 14.51}, {35.17, 33.36}, {51.13, 1.31}, {49.19, -2.11}, {35.68, 139.69}, {43.06, 141.35},
                {26.21, 127.68}, {22.32, 114.17}, {22.45, 114.03}, {22.20, 113.545}, {13.75, 100.50}, {17.87, 102.74}, {3.14, 101.69}, {1.35, 103.82}, {-6.21, 106.85}, {-8.65, 115.22},
                {28.61, 77.21}, {24.86, 67.00}, {23.81, 90.41}, {27.72, 85.32}, {6.93, 79.86}, {-33.87, 151.21}, {-31.95, 115.86}, {-42.88, 147.33}, {-36.85, 174.76}, {-45.87, 170.50},
                {-33.92, 18.42}, {-26.20, 28.05}, {-1.29, 36.82}, {0.35, 32.58}, {-12.82, 28.21}, {-25.97, 32.57}, {-20.16, 57.50}, {6.80, -58.16}, {5.85, -55.20}, {18.00, -76.79},
                {25.04, -77.35}, {13.10, -59.61}, {10.65, -61.51}, {-18.14, 178.44}, {-13.83, -171.76},
                {49.915, -6.305}, {21.467, -71.139}, {24.46, 123.0}, {-31.55, 159.08}, {-19.7, 63.42}};
        double[][] right = {{48.86, 2.35}, {50.95, 1.86}, {36.14, -5.35}, {37.50, 15.09}, {41.01, 28.98}, {39.90, 116.41}, {22.54, 114.06}, {22.27, 113.57}, {25.03, 121.57}, {37.57, 126.98},
                {35.18, 129.08}, {17.97, 102.61}, {11.56, 104.92}, {16.87, 96.20}, {10.82, 106.63}, {14.60, 120.98}, {34.53, 69.17}, {29.50, 60.86}, {-1.95, 30.06}, {-11.66, 27.48}, {-8.84, 13.23},
                {9.03, 38.74}, {4.85, 31.58}, {-18.88, 47.51}, {4.92, -52.31}, {10.49, -66.88}, {-15.79, -47.88}, {18.54, -72.34}, {23.11, -82.37}, {14.60, -61.07}, {18.03, -63.05}, {-22.28, 166.46},
                {-17.53, -149.57}, {-14.28, -170.70},
                // the United States from end to end
                {47.61, -122.33}, {48.99, -122.75}, {32.54, -117.03}, {21.31, -157.86}, {61.22, -149.90}, {51.88, -176.65}, {71.29, -156.79}, {24.56, -81.78}, {25.76, -80.19}, {26.71, -80.05},
                {44.81, -68.78}, {40.71, -74.01}, {41.88, -87.63}, {29.76, -95.37}, {39.74, -104.99}, {18.47, -66.11}, {18.30, -65.30}, {18.34, -64.93}, {17.73, -64.73}, {13.47, 144.75}, {15.18, 145.75}};
        StringBuilder wrong = new StringBuilder();
        for (double[] p : left) if (!DrivingSide.left(p[0], p[1])) wrong.append(" left:").append(p[0]).append(',').append(p[1]);
        for (double[] p : right) if (DrivingSide.left(p[0], p[1])) wrong.append(" right:").append(p[0]).append(',').append(p[1]);
        check(wrong.length() == 0, "driving side: " + left.length + " cities where traffic keeps left and " + right.length + " where it keeps right, also just across a border" + wrong);
        boolean us = false;
        for (double la = 24.4; la < 49.4; la += 0.1) for (double lo = -125; lo < -66.5; lo += 0.1) if (la > 28 || lo < -79.7) us |= DrivingSide.left(la, lo);     // the Bahamas are not the States
        for (double la = 51; la < 71.5; la += 0.1) for (double lo = -180; lo < -129; lo += 0.1) us |= DrivingSide.left(la, lo);
        check(!us && !DrivingSide.left(Double.NaN, 0) && !DrivingSide.left(0, 0), "driving side: nowhere in the box around the United States and Alaska is left-hand traffic; no place is right-hand");
        check(DrivingSide.leftZone("Europe/London") && DrivingSide.leftZone("Asia/Tokyo") && DrivingSide.leftZone("Asia/Calcutta") && DrivingSide.leftZone("Asia/Kolkata")
                        && DrivingSide.leftZone("Australia/Sydney") && DrivingSide.leftZone("Asia/Hong_Kong") && !DrivingSide.leftZone("Europe/Paris") && !DrivingSide.leftZone("America/New_York")
                        && !DrivingSide.leftZone("America/Los_Angeles") && !DrivingSide.leftZone("Pacific/Honolulu") && !DrivingSide.leftZone("America/Puerto_Rico")
                        && !DrivingSide.leftZone("America/St_Thomas") && !DrivingSide.leftZone("UTC") && !DrivingSide.leftZone(null),
                "driving side by the phone's time zone, for Google Maps, which does not say where the rider is");
    }

    /** Pixels of a text that points to the left, i.e. stands on its head. */
    private static double upsideDown(float[] xy, boolean backwards, double offset, double width) {
        int n = xy.length / 2;
        double run = 0, bad = 0;
        for (int i = 1; i < n; i++) {
            int a = backwards ? n - i : i - 1, b = backwards ? n - 1 - i : i;
            double dx = xy[2 * b] - xy[2 * a], dy = xy[2 * b + 1] - xy[2 * a + 1], len = Math.hypot(dx, dy);
            double part = Math.min(offset + width, run + len) - Math.max(offset, run);
            if (part > 0 && dx < -0.3 * Math.abs(dy)) bad += part;
            run += len;
        }
        return bad;
    }

    private static double length(float[] xy) {
        double d = 0;
        for (int i = 2; i < xy.length; i += 2) d += Math.hypot(xy[i] - xy[i - 2], xy[i + 1] - xy[i - 1]);
        return d;
    }

    /** The simple rule, for comparison: the text in the middle, turned by where it begins and ends. */
    private static double before(float[] xy, double width) {
        double from = (length(xy) - width) / 2, run = 0;
        double[] a = {xy[0], xy[1]}, b = {xy[xy.length - 2], xy[xy.length - 1]};
        for (int i = 2; i < xy.length; i += 2) {
            double seg = Math.hypot(xy[i] - xy[i - 2], xy[i + 1] - xy[i - 1]);
            for (int e = 0; e < 2; e++) {
                double at = from + e * width;
                if (seg > 0 && run <= at && run + seg >= at) {
                    double t = (at - run) / seg;
                    double[] p = e == 0 ? a : b;
                    p[0] = xy[i - 2] + (xy[i] - xy[i - 2]) * t;
                    p[1] = xy[i - 1] + (xy[i + 1] - xy[i - 1]) * t;
                }
            }
            run += seg;
        }
        double dx = b[0] - a[0], dy = b[1] - a[1];
        return upsideDown(xy, Math.abs(dx) < 0.25 * Math.abs(dy) ? dy > 0 : dx < 0, from, width);
    }

    private static float[] reversed(float[] xy) {
        float[] r = new float[xy.length];
        for (int i = 0; i < xy.length; i += 2) { r[i] = xy[xy.length - 2 - i]; r[i + 1] = xy[xy.length - 1 - i]; }
        return r;
    }

    private static void labels() {
        // a hairpin: 300 px to the right, a bend, 300 px back
        float[] hairpin = {0, 0, 300, 0, 320, 10, 320, 30, 300, 40, 0, 40};
        // a ring road drawn as a circle
        float[] ring = new float[2 * 73];
        for (int i = 0; i <= 72; i++) { ring[2 * i] = (float) (100 * Math.cos(i * Math.PI / 36)); ring[2 * i + 1] = (float) (100 * Math.sin(i * Math.PI / 36)); }
        double old = Math.max(before(hairpin, 120), before(ring, 120));
        boolean ok = true;
        for (float[] road : new float[][] {hairpin, reversed(hairpin), ring, reversed(ring)}) {
            LabelLine l = LabelLine.place(road, road.length / 2, 120);
            ok &= l != null && l.offset >= 0 && l.offset + 120 <= length(road) + 0.01 && upsideDown(road, l.backwards, l.offset, 120) <= 0.06 * 120 + 0.01;
        }
        check(old > 40 && ok, "road names: on a hairpin and on a ring road the name moves to a stretch where it reads upright (in the middle " + Math.round(old) + " of its 120 px stood on their head)");
        // ordinary roads: in the middle, whichever way they were drawn
        float[] east = {0, 0, 200, 20}, west = {200, 20, 0, 0}, up = {0, 200, 10, 0}, down = {10, 0, 0, 200}, bend = {0, 0, 100, 0, 170, 70, 170, 170};
        LabelLine e = LabelLine.place(east, 2, 100), w = LabelLine.place(west, 2, 100), u = LabelLine.place(up, 2, 100), d = LabelLine.place(down, 2, 100), b = LabelLine.place(bend, 4, 100);
        double mid = (length(east) - 100) / 2;
        check(!e.backwards && w.backwards && near(e.offset, mid, 0.01) && near(w.offset, mid, 0.01) && !u.backwards && d.backwards && !b.backwards && near(b.offset, (length(bend) - 100) / 2, 0.01),
                "road names: an ordinary road has its name in the middle, from left to right, on a road up the screen from the bottom up");
        float[] tight = {0, 0, 60, 0, 60, 10, 0, 10};
        check(LabelLine.place(tight, 4, 110) == null && LabelLine.place(east, 2, 300) == null && LabelLine.place(new float[] {5, 5, 5, 5}, 2, 10) == null && LabelLine.place(east, 1, 10) == null,
                "road names: no name where it would be on its head everywhere or does not fit");
        // the two directions of a divided road, 10 px apart and drawn opposite ways
        float[] one = {0, 0, 100, 0, 200, 0}, other = {200, 10, 100, 10, 0, 10}, far = {0, 60, 200, 60};
        float[] a1 = LabelLine.along(one, 3, LabelLine.place(one, 3, 100), 100, 6), a2 = LabelLine.along(other, 3, LabelLine.place(other, 3, 100), 100, 6), a3 = LabelLine.along(far, 2, LabelLine.place(far, 2, 100), 100, 6);
        int z = a1.length;
        check(z == 36 && a2.length == z && near(a1[0], 50, 0.01) && near(a1[z - 2], 150, 0.01) && near(a1[z - 1], 0, 0.01) && near(a2[0], 50, 0.01) && near(a2[z - 2], 150, 0.01) && near(a2[1], 10, 0.01)
                        && LabelLine.touch(a1, a2, 15) && !LabelLine.touch(a1, a3, 15),
                "road names: the names on the two directions of a divided road are seen to lie on each other, a road further off is not");
    }

    private static void mercator() {
        check(near(Mercator.x(0), 0.5, 1e-12) && near(Mercator.y(0), 0.5, 1e-12) && near(Mercator.x(-180), 0, 1e-12) && near(Mercator.x(180), 1, 1e-12)
                        && near(Mercator.y(Mercator.MAX_LAT), 0, 1e-6) && near(Mercator.y(-Mercator.MAX_LAT), 1, 1e-6) && near(Mercator.y(89.9), 0, 1e-6),
                "projection: the equator and Greenwich are the middle, the map ends at 85.05 degrees and never goes past its edge");
        boolean round = true;
        for (double[] p : new double[][]{{40.25, -90.75}, {-33.8688, 151.2093}, {0, 0}, {64.1466, -21.9426}, {-54.8, -68.3}})
            round &= near(Mercator.lat(Mercator.y(p[0])), p[0], 1e-9) && near(Mercator.lon(Mercator.x(p[1])), p[1], 1e-9);
        check(round, "projection: there and back gives the same place (five places on both hemispheres)");
        int n = Mercator.tiles(12);
        check(n == 4096 && (int) Math.floor(Mercator.x(-90.75) * n) == 1015 && (int) Math.floor(Mercator.y(40.25) * n) == 1546,
                "tile numbers: a made-up place at 40.25, -90.75 is in tile 12/1015/1546, as the standard tile scheme has it");
        check(near(Mercator.metersPerPixel(40.25, 17, 256), 0.912, 0.001) && near(Mercator.metersPerPixel(0, 0, 256), 156_543.03, 0.1)
                        && near(Mercator.metersPerPixel(40.25, 17, 512), 0.456, 0.001),
                "ground resolution: 0.912 m per pixel at zoom 17 and that latitude, 156.5 km at zoom 0 on the equator; half with tiles drawn twice as large");
        // two places 0.001 of the world apart, in a 1000 px wide view with 100 px free on each side: 800 px for 0.001 * 256 * 2^z
        double z = Mercator.fitZoom(0.5, 0.5, 0.501, 0.5, 1000, 600, 100, 256, 2, 18);
        check(near(z, Math.log(800 / 0.256) / Math.log(2), 1e-9) && near(256 * Math.pow(2, z) * 0.001, 800, 1e-6),
                "fit: two places side by side fill the view up to the padding");
        double zy = Mercator.fitZoom(0.5, 0.5, 0.5001, 0.501, 1000, 600, 100, 256, 2, 18);
        check(near(256 * Math.pow(2, zy) * 0.001, 400, 1e-6), "fit: the tighter of width and height decides");
        check(Mercator.fitZoom(0.5, 0.5, 0.5, 0.5, 1000, 600, 100, 256, 2, 18) == 18 && Mercator.fitZoom(0.1, 0.1, 0.9, 0.9, 1000, 600, 100, 256, 2, 18) == 2
                        && Mercator.fitZoom(0.5, 0.5, 0.5000001, 0.5, 1000, 600, 100, 256, 2, 18) == 18 && Mercator.fitZoom(0.5, 0.5, 0.6, 0.5, 10, 10, 100, 256, 2, 18) >= 2,
                "fit: the same place twice gives the closest zoom allowed, half the world the widest; a view smaller than its padding does not break it");
        Mercator.Scale s = Mercator.scale(0.805, 300, true);
        check(s.label.equals("500 ft") && near(s.px, 500 * 0.3048 / 0.805, 0.01), "scale bar in miles: the longest round length that fits (500 ft in 300 px at 0.8 m per pixel)");
        check(Mercator.scale(0.805, 300, false).label.equals("200 m") && Mercator.scale(50, 300, true).label.equals("5 mi") && Mercator.scale(50, 300, false).label.equals("10 km")
                        && Mercator.scale(20, 300, true).label.equals("2 mi") && Mercator.scale(4, 300, true).label.equals("0.5 mi")
                        && Mercator.scale(0.01, 300, false).label.equals("5 m") && Mercator.scale(100_000, 300, false).label.equals("5000 km"),
                "scale bar: metres and km, feet and miles (also half a mile), and the ends of the range");
    }

    private static void tiles() {
        check(Tiles.fileName(12, 1015, 1546).equals("12-1015-1546.png")
                        && Tiles.isTileFile("12-1015-1546.png") && Tiles.isTileFile("0-0-0.png")
                        && !Tiles.isTileFile("../x.png") && !Tiles.isTileFile("notes.txt"),
                "tiles: names of digits only, and only such files are taken for stored map pictures");
        boolean room = true;
        for (int shown = 0; shown <= 60; shown++) room &= Tiles.keep(shown) > shown && Tiles.keep(shown) >= 20;
        check(room && Tiles.keep(12) == 20 && Tiles.keep(28) == 36, "tiles: more pictures are kept than the screen shows, also on a tablet (28 shown), so none on the screen is pushed out");
        check(Tiles.valid(0, 0, 0) && Tiles.valid(19, 524287, 524287) && !Tiles.valid(19, 524288, 0)
                        && !Tiles.valid(3, 0, 8) && Tiles.wrapX(-1, 3) == 7 && Tiles.wrapX(8, 3) == 0,
                "tiles: only tiles that exist are drawn (zoom 0 to 19, inside the grid); the map wraps around east and west");
        check(Tiles.COPYRIGHT_URL.equals("https://www.openstreetmap.org/copyright") && Tiles.ATTRIBUTION.contains("OpenStreetMap"),
                "tiles: the credit for the map data and where it leads");
    }
}
