package dev.hodegos.route;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/**
 * The names packs of a directory of routing tiles: "&lt;tile&gt;.names" next to "&lt;tile&gt;.rd5", opened
 * when a place in that tile is first asked about. A tile without a pack simply has no names.
 *
 * {@link #refresh} looks at the files again: a pack that appeared, changed or went away since is taken up
 * or dropped. The router calls it before naming each route, so a file put there by hand is used by the next
 * route without a restart; {@link #roads} and {@link #overview} call it themselves, so a map on the screen
 * shows a file that was just downloaded. At most {@link #OPEN_MAX} packs are open. Thread-safe. Plain Java.
 */
public final class NamePacks implements NameSource {
    public static final int OPEN_MAX = 4;

    private final File dir;

    private static final class Entry {
        /** Null: there is no usable pack for this tile. */
        Names names;
        long length, modified, used;
    }

    private final Map<String, Entry> open = new HashMap<>();
    private long clock;

    public NamePacks(File dir) { this.dir = dir; }

    /** The pack file of a tile in a tile directory. */
    public static File file(File dir, String tile) { return new File(dir, Names.fileName(tile)); }

    /** Where the {@link Overview} of a tile is kept. */
    public static File overviewFile(File cacheDir, String tile) { return new File(cacheDir, tile + ".overview"); }

    /** Forget what is known about files that changed, appeared or went away. Cheap: one look per tile used so far. */
    public synchronized void refresh() {
        java.util.Iterator<Map.Entry<String, Entry>> it = open.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> e = it.next();
            File f = file(dir, e.getKey());
            Entry x = e.getValue();
            long length = f.isFile() ? f.length() : -1, modified = length < 0 ? 0 : f.lastModified();
            if (length != x.length || modified != x.modified) {
                if (x.names != null) x.names.close();
                it.remove();
            }
        }
    }

    /** Which names files are in the directory, with their sizes and dates: another text = a map came, was renewed or went. */
    public String listing() {
        java.util.TreeSet<String> out = new java.util.TreeSet<>();
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) if (f.getName().endsWith(Names.SUFFIX)) out.add(f.getName() + " " + f.length() + " " + f.lastModified());
        return String.join(",", out);
    }

    /** Close every pack (they are opened again when needed). */
    public synchronized void close() {
        for (Entry e : open.values()) if (e.names != null) e.names.close();
        open.clear();
    }

    /** Is there a usable pack for this tile right now? */
    public synchronized boolean has(String tile) {
        return Rd5.southWest(tile) != null && pack(tile) != null;
    }

    private Names pack(String tile) {
        Entry e = open.get(tile);
        if (e == null) {
            e = new Entry();
            File f = file(dir, tile);
            e.length = f.isFile() ? f.length() : -1;
            e.modified = e.length < 0 ? 0 : f.lastModified();
            e.names = e.length > 0 ? Names.open(f, tile) : null;
            if (open.size() >= OPEN_MAX) {
                String oldest = null;
                long least = Long.MAX_VALUE;
                for (Map.Entry<String, Entry> o : open.entrySet()) if (o.getValue().used < least) { least = o.getValue().used; oldest = o.getKey(); }
                Entry gone = oldest == null ? null : open.remove(oldest);
                if (gone != null && gone.names != null) gone.names.close();
            }
            open.put(tile, e);
        }
        e.used = ++clock;
        return e.names;
    }

    /**
     * The road at a place, from the pack of the tile that holds it; within {@link Names#RADIUS_M} of a tile
     * border also from the pack beyond it (the nearer road wins).
     */
    @Override
    public synchronized Names.Hit lookup(double lat, double lon, double bearing, int kind) {
        try {
            if (!dev.hodegos.geo.Geo.valid(lat, lon)) return null;
            int col = Rd5.col(lon), row = Rd5.row(lat);
            Names.Hit best = ask(tile(col, row), lat, lon, bearing, kind);
            // near a border of the tile: the road may be drawn in the tile beyond it
            double dLat = Names.RADIUS_M / 111_195.0, dLon = dLat / Math.max(0.01, Math.cos(Math.toRadians(lat)));
            int south = Rd5.row(Math.max(-90, lat - dLat)), north = Rd5.row(Math.min(90, lat + dLat));
            int westCol = Rd5.col(wrap(lon - dLon)), eastCol = Rd5.col(wrap(lon + dLon));
            if (south != row) best = better(best, ask(tile(col, south), lat, lon, bearing, kind));
            if (north != row) best = better(best, ask(tile(col, north), lat, lon, bearing, kind));
            if (westCol != col) best = better(best, ask(tile(westCol, row), lat, lon, bearing, kind));
            if (eastCol != col) best = better(best, ask(tile(eastCol, row), lat, lon, bearing, kind));
            return best;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The roads of a rectangle from every pack that reaches into it (see {@link Names#roads}). Returns the
     * cells read; 0 when no pack on the phone covers any of it; -1 when the rectangle is too wide (maxCells).
     */
    public synchronized int roads(double south, double west, double north, double east, int maxKind, int maxCells, Names.RoadSink sink) {
        try {
            if (!(north >= south) || !(east >= west) || north - south > 20 || east - west > 20) return -1;
            refresh();
            int total = 0;
            for (String tile : Rd5.tilesForBox(south, west, north, east)) {
                Names p = pack(tile);
                if (p == null) continue;
                int got = p.roads(south, west, north, east, maxKind, maxCells - total, sink);
                if (got < 0) return -1;
                total += got;
            }
            return total;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private final Map<String, Overview> overviews = new HashMap<>();
    private final Map<String, long[]> overviewOf = new HashMap<>();

    /**
     * The main roads of a tile's pack for a wide map ({@link Overview}): from memory, else from its file in
     * cacheDir, else made from the pack now (seconds) and written there. Null when the tile has no pack.
     */
    public Overview overview(String tile, File cacheDir) {
        Names p;
        long length, modified;
        synchronized (this) {
            if (Rd5.southWest(tile) == null) return null;
            refresh();
            p = pack(tile);
            Entry e = open.get(tile);
            if (p == null || e == null) return null;
            length = e.length;
            modified = e.modified;
            long[] of = overviewOf.get(tile);
            Overview have = overviews.get(tile);
            if (have != null && of != null && of[0] == length && of[1] == modified) return have;
        }
        File f = cacheDir == null ? null : overviewFile(cacheDir, tile);
        Overview o = Overview.load(f, length, modified);
        if (o == null) {
            o = Overview.build(p);      // the pack reads under its own lock; lookups wait for single blocks only
            if (o != null && f != null) {
                cacheDir.mkdirs();
                o.save(f, length, modified);
            }
        }
        synchronized (this) {
            if (o != null) {
                if (overviews.size() >= 6) { overviews.clear(); overviewOf.clear(); }
                overviews.put(tile, o);
                overviewOf.put(tile, new long[] {length, modified});
            }
        }
        return o;
    }

    private int lastCol = Integer.MIN_VALUE, lastRow;
    private String lastTile;

    private String tile(int col, int row) {
        if (col != lastCol || row != lastRow || lastTile == null) { lastTile = Rd5.name(col, row); lastCol = col; lastRow = row; }
        return lastTile;
    }

    private static double wrap(double lon) { return lon >= 180 ? lon - 360 : lon < -180 ? lon + 360 : lon; }

    private static Names.Hit better(Names.Hit a, Names.Hit b) { return a == null ? b : b == null ? a : b.distanceM < a.distanceM ? b : a; }

    private Names.Hit ask(String tile, double lat, double lon, double bearing, int kind) {
        Names n = pack(tile);
        return n == null ? null : n.lookup(lat, lon, bearing, kind);
    }
}
