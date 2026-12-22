package dev.hodegos.route;

import dev.hodegos.geo.Geo;
import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Names of routing data tiles ("rd5" files, BRouter's format). A tile covers 5 x 5 degrees and is named by its
 * south-west corner: "W10_N45" is longitude -10 to -5, latitude 45 to 50; "E0_S5" is longitude 0 to 5,
 * latitude -5 to 0. A place exactly on a border belongs to the tile to its north / east. Plain Java.
 */
public final class Rd5 {
    private Rd5() {}

    public static final int DEGREES = 5;
    public static final String SUFFIX = ".rd5";
    private static final double M_PER_DEG = 111_195;

    /** Tile column -36..35 for a longitude (180 is the same meridian as -180). */
    static int col(double lon) {
        int c = (int) Math.floor(lon / DEGREES);
        return ((c + 36) % 72 + 72) % 72 - 36;
    }

    /** Tile row -18..17 for a latitude (the north pole is in the top row). */
    static int row(double lat) { return Math.max(-18, Math.min(17, (int) Math.floor(lat / DEGREES))); }

    static String name(int col, int row) {
        int lon = col * DEGREES, lat = row * DEGREES;
        return (lon < 0 ? "W" + -lon : "E" + lon) + "_" + (lat < 0 ? "S" + -lat : "N" + lat);
    }

    /** The tile that holds this place. */
    public static String tileName(double lat, double lon) { return name(col(lon), row(lat)); }

    /**
     * "E5_N45.rd5". The one place a tile name becomes a file name (and with it a settings key):
     * a name that is not a tile never gets that far.
     *
     * @throws IllegalArgumentException for a name that is not a tile
     */
    public static String fileName(String tile) {
        if (southWest(tile) == null) throw new IllegalArgumentException("not a tile name");
        return tile + SUFFIX;
    }

    /**
     * Tiles a box overlaps, west to east then south to north. west &gt; east means the box crosses the
     * antimeridian (west 170, east -170 is 20 degrees wide). A box edge exactly on a tile border does not
     * pull in the tile beyond it.
     */
    public static List<String> tilesForBox(double south, double west, double north, double east) {
        List<String> out = new ArrayList<>();
        if (!(south <= north)) return out;
        int r0 = row(south), r1 = row(north);
        if (r1 > r0 && north == r1 * DEGREES) r1--;
        double width = east - west;
        if (width < 0) width += 360;
        // columns counted from the west edge without wrapping; wrapped only when named
        int c0 = (int) Math.floor(west / DEGREES), c1 = (int) Math.floor((west + width) / DEGREES);
        if (c1 > c0 && west + width == (double) c1 * DEGREES) c1--;
        if (width >= 360 || c1 - c0 > 71) { c0 = -36; c1 = 35; }
        for (int c = c0; c <= c1; c++) {
            int cc = ((c + 36) % 72 + 72) % 72 - 36;
            for (int r = r0; r <= r1; r++) out.add(name(cc, r));
        }
        return out;
    }

    /** Tiles that have any ground within radiusM of the place (for "download the map around me"). */
    public static List<String> tilesForCircle(double lat, double lon, double radiusM) {
        List<String> out = new ArrayList<>();
        if (!Geo.valid(lat, lon) || !(radiusM >= 0)) return out;
        double dLat = radiusM / M_PER_DEG;
        double south = Math.max(-90, lat - dLat), north = Math.min(90, lat + dLat);
        double cos = Math.cos(Math.toRadians(Math.min(89.9, Math.max(Math.abs(south), Math.abs(north)))));
        double dLon = dLat / cos;
        // the circle reaches a pole, or is wider than the globe at its latitude: every column is a candidate
        boolean allLon = north >= 89.9 || south <= -89.9 || dLon >= 180;
        List<String> candidates = allLon ? tilesForBox(south, -180, north, 180) : tilesForBox(south, lon - dLon, north, lon + dLon);
        for (String t : candidates) {
            int[] sw = southWest(t);
            // the tile's nearest place to the centre: clamp the latitude; the longitude is the centre's own when
            // the tile spans it, else the nearer of the tile's two meridians
            double nLat = Math.max(sw[0], Math.min(sw[0] + DEGREES, lat));
            double off = ((lon - sw[1]) % 360 + 360) % 360;        // degrees east of the tile's west edge
            double nLon = off <= DEGREES ? lon : (off - DEGREES <= 360 - off ? sw[1] + DEGREES : sw[1]);
            // near a pole the tile's nearest place can be on its north or south edge instead: try those too
            double d = Math.min(Geo.distance(lat, lon, nLat, nLon),
                    Math.min(Geo.distance(lat, lon, sw[0], nLon), Geo.distance(lat, lon, sw[0] + DEGREES, nLon)));
            if (d <= radiusM) out.add(t);
        }
        return out;
    }

    /** The one spelling of a tile name: plain ASCII digits, no sign, no leading zero, at most 3 and 2 digits. */
    private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[EW](0|[1-9][0-9]{0,2})_[NS](0|[1-9][0-9]?)");

    /**
     * {latitude, longitude} of a tile's south-west corner; null for a name that is not a tile. Only the one
     * spelling {@link #name} writes is a tile: "E+5_N05", "W0_N0", "E5_S0" or digits of another script are not
     * (names become file names, addresses and settings keys).
     */
    public static int[] southWest(String tile) {
        if (tile == null || !NAME.matcher(tile).matches()) return null;
        try {
            int us = tile.indexOf('_');
            char ew = tile.charAt(0), ns = tile.charAt(us + 1);
            int lon = Integer.parseInt(tile.substring(1, us)), lat = Integer.parseInt(tile.substring(us + 2));
            if (lon % DEGREES != 0 || lat % DEGREES != 0) return null;
            if (ew == 'W') lon = -lon;
            if (ns == 'S') lat = -lat;
            if (lon < -180 || lon > 175 || lat < -90 || lat > 85) return null;
            if (!name(lon / DEGREES, lat / DEGREES).equals(tile)) return null;        // "W0", "S0": zero is E0 and N0
            return new int[] {lat, lon};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Of these tiles, the ones whose file is not in the directory (or is empty). */
    public static List<String> missing(File segmentDir, Collection<String> tiles) {
        List<String> out = new ArrayList<>();
        for (String t : tiles) {
            if (southWest(t) == null) continue;       // not a tile: nothing to look for, nothing to download
            File f = new File(segmentDir, fileName(t));
            if (!f.isFile() || f.length() == 0) { if (!out.contains(t)) out.add(t); }
        }
        return out;
    }
}
