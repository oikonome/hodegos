package dev.hodegos.geo;

import java.util.regex.Pattern;

/**
 * Tile arithmetic for the map the app draws itself (web-map tiles: zoom, column, row), and the credit the
 * map data asks for. Free of Android, so tools/selftest.sh covers it.
 */
public final class Tiles {
    private Tiles() {}

    /** Required to be shown on the map, and where it leads. */
    public static final String ATTRIBUTION = "\u00A9 OpenStreetMap contributors", COPYRIGHT_URL = "https://www.openstreetmap.org/copyright";
    public static final int MIN_ZOOM = 2, MAX_ZOOM = 19;
    public static boolean valid(int z, int x, int y) {
        return z >= 0 && z <= MAX_ZOOM && x >= 0 && y >= 0 && x < (1 << z) && y < (1 << z);
    }

    /** The map repeats eastwards and westwards: column -1 is the last one. */
    public static int wrapX(int x, int z) {
        int n = 1 << z;
        return ((x % n) + n) % n;
    }

    /** Map pictures kept in memory: at least this many. */
    public static final int KEEP = 20;

    /**
     * How many pictures to keep in memory for a view that shows this many: always more than it shows (a wide
     * screen shows up to 28), or each new picture would push out one that is still on the screen, without end.
     */
    public static int keep(int shown) { return Math.max(KEEP, shown + 8); }

    /** The name a tile goes by (and the file name earlier versions kept it under): only digits and dashes, whatever comes in. */
    public static String fileName(int z, int x, int y) { return z + "-" + x + "-" + y + ".png"; }

    private static final Pattern FILE = Pattern.compile("\\d{1,2}-\\d{1,7}-\\d{1,7}\\.png");

    /** Is this a map picture an earlier version kept on disk? Nothing else in that folder is ever touched. */
    public static boolean isTileFile(String name) { return name != null && FILE.matcher(name).matches(); }
}
