package dev.hodegos;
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
        check(Tiles.valid(0, 0, 0) && Tiles.valid(19, 524287, 524287) && !Tiles.valid(19, 524288, 0)
                        && !Tiles.valid(3, 0, 8) && Tiles.wrapX(-1, 3) == 7 && Tiles.wrapX(8, 3) == 0,
                "tiles: only tiles that exist are drawn (zoom 0 to 19, inside the grid); the map wraps around east and west");
        check(Tiles.COPYRIGHT_URL.equals("https://www.openstreetmap.org/copyright") && Tiles.ATTRIBUTION.contains("OpenStreetMap"),
                "tiles: the credit for the map data and where it leads");
    }
}
