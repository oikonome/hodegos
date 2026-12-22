package dev.hodegos.route;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reader of a street-names pack: "&lt;tile&gt;.names", one per routing tile, lying next to it. The routing
 * tiles hold no names; a pack holds the lines of the named and numbered roads of the tile with name, ref, a
 * class, a one-way bit, and for slip roads the exit number and the signed destination. The reader
 * below is the description of the format; the packs are written from OpenStreetMap data.
 *
 * {@link #lookup} answers "which road is this": the nearest piece within {@link #RADIUS_M} of a place whose
 * direction agrees with the direction of travel.
 *
 * Robust: {@link #open} gives null for a file that is no pack, and a lookup that meets damaged data gives no
 * road (and remembers the block as bad) instead of throwing. Memory is bounded: the directory (a few KB), up
 * to {@link #BLOCKS_KEPT} inflated blocks, {@link #CELLS_KEPT} decoded cells and {@link #STRINGS_KEPT}
 * strings. Thread-safe (one lookup at a time). Nothing is logged here; positions and names never leave.
 * Plain Java.
 */
public final class Names implements Closeable, NameSource {
    /** Road classes, as stored. */
    public static final int MOTORWAY = 0, TRUNK = 1, PRIMARY = 2, SECONDARY = 3, TERTIARY = 4, STREET = 5, SERVICE = 6, LINK = 7;
    /** "No class asked for". */
    public static final int ANY = -1;

    /** A road further than this from the place is not it. */
    public static final double RADIUS_M = 25;
    /** A piece counts when it runs within this many degrees of the direction of travel (a two-way one: or of the opposite direction). */
    public static final double DIRECTION_DEG = 30;
    /** A piece of another class than the one asked for counts as this many metres further off. */
    public static final double KIND_PENALTY_M = 4;
    /** A piece at the edge of the direction tolerance counts as this many metres further off (in proportion below it). */
    public static final double ANGLE_PENALTY_M = 3;
    public static final String SUFFIX = ".names";
    public static final int BLOCKS_KEPT = 6, CELLS_KEPT = 96, STRINGS_KEPT = 512;

    private static final int MAGIC = 0x484E414D;        // "HNAM"
    private static final int VERSION = 1, HEADER = 64;
    private static final int F_ONEWAY = 8, F_NAME = 16, F_REF = 32, F_EXIT = 64;
    /** Nothing in a sane pack is larger than these: a block inflated, a string chunk inflated, the points of one piece. */
    private static final int MAX_BLOCK = 16 << 20, MAX_CHUNK = 1 << 20, MAX_POINTS = 65_536;
    private static final double M_PER_DEG = 111_195;

    /** A road found by {@link #lookup}. Texts are "" when the road has none. */
    public static final class Hit {
        /** The road's name and number; a slip road's exit number, and the road and the place its sign names. */
        public final String name, ref, exit, destinationRef, destination;
        public final int kind;
        public final boolean oneWay;
        /** Metres between the place asked for and the road's line. */
        public final double distanceM;

        public Hit(String name, String ref, String exit, String destinationRef, String destination, int kind, boolean oneWay, double distanceM) {
            this.name = name == null ? "" : name;
            this.ref = ref == null ? "" : ref;
            this.exit = exit == null ? "" : exit;
            this.destinationRef = destinationRef == null ? "" : destinationRef;
            this.destination = destination == null ? "" : destination;
            this.kind = kind;
            this.oneWay = oneWay;
            this.distanceM = distanceM;
        }
    }

    /** The class for an OpenStreetMap highway value ("residential", "motorway_link"); {@link #ANY} for anything else. */
    public static int kindOf(String highway) {
        if (highway == null) return ANY;
        switch (highway) {
            case "motorway": return MOTORWAY;
            case "trunk": return TRUNK;
            case "primary": return PRIMARY;
            case "secondary": return SECONDARY;
            case "tertiary": return TERTIARY;
            case "unclassified": case "residential": case "living_street": case "road": return STREET;
            case "service": case "track": return SERVICE;
            case "motorway_link": case "trunk_link": case "primary_link": case "secondary_link": case "tertiary_link": return LINK;
            default: return ANY;
        }
    }

    /** "E5_N45.names" */
    public static String fileName(String tile) {
        if (Rd5.southWest(tile) == null) throw new IllegalArgumentException("not a tile name");
        return tile + SUFFIX;
    }

    /** The tile this pack covers, its south-west corner in degrees. */
    public final int west, south;
    /** Days since 1970-01-01: when the pack was made, and the date of the map data in it (0 = not known). */
    public final long buildDay, sourceDay;
    public final int strings, pieces;

    private final RandomAccessFile file;
    private final int tileDeg, cellsPerDeg, unitsPerCell, blockCells, chunkStrings;
    private final long stringData, blockData;
    private final int[] chunkOffsets, blockOffsets;
    private final int blocksPerSide, cellsPerSide;
    private final long crc, length;
    private boolean closed;

    private static final class Block {
        byte[] data;
        /** For each cell of the block: where its bytes begin in data, -1 = empty; and their length. */
        int[] at, len;
    }

    private static final class Cell {
        static final Cell EMPTY = new Cell();
        int n;
        byte[] flags = new byte[0];
        int[] name = new int[0], ref = new int[0], exit = new int[0], destRef = new int[0], dest = new int[0];
        /** Points of piece i: x, y, x, y, ... in units from the cell's south-west corner. */
        int[][] xy = new int[0][];
    }

    private static <K, V> LinkedHashMap<K, V> lru(final int keep) {
        return new LinkedHashMap<K, V>(keep * 2, 0.75f, true) {
            private static final long serialVersionUID = 1L;
            @Override protected boolean removeEldestEntry(Map.Entry<K, V> e) { return size() > keep; }
        };
    }

    private final LinkedHashMap<Integer, Block> blockCache = lru(BLOCKS_KEPT);
    private final LinkedHashMap<Integer, Cell> cellCache = lru(CELLS_KEPT);
    private final LinkedHashMap<Integer, String> stringCache = lru(STRINGS_KEPT);
    private final LinkedHashMap<Integer, String[]> chunkCache = lru(4);

    /**
     * Opens a pack. Null when the file is absent, cut short, of another version, or its header and tables do
     * not add up. With a tile name the pack must be that tile's. Never throws.
     */
    public static Names open(File f, String tileOrNull) {
        RandomAccessFile raf = null;
        try {
            if (f == null || !f.isFile() || f.length() < HEADER) return null;
            raf = new RandomAccessFile(f, "r");
            Names n = new Names(raf);
            int[] sw = tileOrNull == null ? null : Rd5.southWest(tileOrNull);
            if (tileOrNull != null && (sw == null || sw[0] != n.south || sw[1] != n.west)) { n.close(); return null; }
            return n;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
            return null;
        }
    }

    public static Names open(File f) { return open(f, null); }

    /**
     * Why a file is not a usable pack for this tile (a short reason without any content of the file), or null
     * when it is one. Reads the whole file once (checksum): for a file that was just downloaded.
     */
    public static String check(File f, String tile) {
        Names n = open(f, tile);
        if (n == null) return "not a names file for this map";
        try {
            return n.verify() ? null : "checksum";
        } finally {
            n.close();
        }
    }

    private Names(RandomAccessFile raf) throws IOException {
        file = raf;
        length = raf.length();
        byte[] h = new byte[HEADER];
        readAt(0, h, HEADER);
        if (i32(h, 0) != MAGIC || u16(h, 4) != VERSION || u16(h, 6) != HEADER) throw new IOException("header");
        west = (short) u16(h, 8);
        south = (short) u16(h, 10);
        tileDeg = u16(h, 12);
        cellsPerDeg = u16(h, 14);
        unitsPerCell = u16(h, 16);
        blockCells = h[18] & 0xFF;
        chunkStrings = h[19] & 0xFF;
        buildDay = u32(h, 20);
        sourceDay = u32(h, 24);
        long nStrings = u32(h, 28), chunkTable = u32(h, 32), dirAt = u32(h, 44);
        stringData = u32(h, 36);
        long stringLen = u32(h, 40), blockLen = u32(h, 52);
        blockData = u32(h, 48);
        pieces = (int) Math.min(Integer.MAX_VALUE, u32(h, 56));
        crc = u32(h, 60);
        if (tileDeg < 1 || tileDeg > 10 || cellsPerDeg < 1 || cellsPerDeg > 1024 || unitsPerCell < 16 || unitsPerCell > 32_768
                || blockCells < 1 || blockCells > 64 || chunkStrings < 1 || west < -180 || west >= 180 || south < -90 || south >= 90)
            throw new IOException("header");
        cellsPerSide = tileDeg * cellsPerDeg;
        if (cellsPerSide % blockCells != 0) throw new IOException("header");
        blocksPerSide = cellsPerSide / blockCells;
        long nBlocks = (long) blocksPerSide * blocksPerSide;
        if (nBlocks > 1 << 20 || nStrings < 1 || nStrings > 50_000_000) throw new IOException("header");
        strings = (int) nStrings;
        int chunks = (strings + chunkStrings - 1) / chunkStrings;
        // the sections follow each other without gaps, and the file ends with the last
        if (chunkTable != HEADER || stringData != chunkTable + 4L * (chunks + 1) || dirAt != stringData + stringLen
                || blockData != dirAt + 4 * (nBlocks + 1) || length != blockData + blockLen) throw new IOException("layout");
        chunkOffsets = table(chunkTable, chunks + 1, stringLen);
        blockOffsets = table(dirAt, (int) nBlocks + 1, blockLen);
    }

    /** A table of rising offsets that ends with the length of what it points into. */
    private int[] table(long at, int n, long total) throws IOException {
        byte[] b = new byte[4 * n];
        readAt(at, b, b.length);
        int[] out = new int[n];
        long prev = 0;
        for (int i = 0; i < n; i++) {
            long v = u32(b, 4 * i);
            if (v < prev || v > total || v > Integer.MAX_VALUE) throw new IOException("table");
            out[i] = (int) v;
            prev = v;
        }
        if (out[0] != 0 || out[n - 1] != total) throw new IOException("table");
        return out;
    }

    private static int u16(byte[] b, int at) { return (b[at] & 0xFF) << 8 | (b[at + 1] & 0xFF); }
    private static int i32(byte[] b, int at) { return u16(b, at) << 16 | u16(b, at + 2); }
    private static long u32(byte[] b, int at) { return i32(b, at) & 0xFFFFFFFFL; }

    private void readAt(long at, byte[] into, int n) throws IOException {
        if (closed) throw new IOException("closed");
        if (at < 0 || at + n > file.length()) throw new IOException("short");      // also a file cut short since it was opened
        file.seek(at);
        file.readFully(into, 0, n);
    }

    /** The file is as long as when it was opened and its checksum is right. Reads all of it. */
    public synchronized boolean verify() {
        try {
            if (closed || file.length() != length) return false;
            CRC32 c = new CRC32();
            byte[] buf = new byte[64 * 1024];
            readAt(0, buf, HEADER);
            c.update(buf, 0, HEADER - 4);       // the header without the checksum itself, then everything behind it
            file.seek(HEADER);
            long left = length - HEADER;
            while (left > 0) {
                int n = file.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) return false;
                c.update(buf, 0, n);
                left -= n;
            }
            return c.getValue() == crc;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        blockCache.clear();
        cellCache.clear();
        stringCache.clear();
        chunkCache.clear();
        try { file.close(); } catch (IOException ignored) {}
    }

    /** Does the pack's tile hold this place? */
    public boolean covers(double lat, double lon) {
        return lat >= south && lat < south + tileDeg && lon >= west && lon < west + tileDeg;
    }

    // ---------------------------------------------------------------- the roads of an area (for drawing a map)

    /**
     * Receives the roads of {@link #roads}, one piece at a time. lonLat holds "points" pairs (longitude,
     * latitude) and is used again for the next piece: copy what is kept. nameId and refId go to {@link #text}
     * of the pack given.
     */
    public interface RoadSink {
        void road(Names pack, int kind, int nameId, int refId, double[] lonLat, int points);
    }

    /**
     * Every piece of road in the cells that touch a rectangle, of class maxKind or more important (links
     * count as {@link #TERTIARY}); a piece may reach a little outside the rectangle. Returns the number of
     * cells read; -1, with nothing given, when the rectangle takes more than maxCells (a view too wide to draw
     * from this). Never throws; damaged cells hold no roads.
     */
    public synchronized int roads(double south, double west, double north, double east, int maxKind, int maxCells, RoadSink sink) {
        try {
            if (closed || sink == null || !(north >= south) || !(east >= west)) return 0;
            double unitsPerDeg = (double) cellsPerDeg * unitsPerCell;
            int cx0 = Math.max(0, (int) Math.floor((west - this.west) * cellsPerDeg)), cx1 = Math.min(cellsPerSide - 1, (int) Math.floor((east - this.west) * cellsPerDeg));
            int cy0 = Math.max(0, (int) Math.floor((south - this.south) * cellsPerDeg)), cy1 = Math.min(cellsPerSide - 1, (int) Math.floor((north - this.south) * cellsPerDeg));
            if (cx1 < cx0 || cy1 < cy0) return 0;
            long cells = (long) (cx1 - cx0 + 1) * (cy1 - cy0 + 1);
            if (cells > maxCells) return -1;
            double[] out = new double[256];
            for (int cy = cy0; cy <= cy1; cy++) {
                for (int cx = cx0; cx <= cx1; cx++) {
                    Cell c = cellNotKept(cx, cy);
                    for (int i = 0; i < c.n; i++) {
                        int kind = c.flags[i] & 7;
                        if ((kind == LINK ? TERTIARY : kind) > maxKind) continue;
                        int[] xy = c.xy[i];
                        if (xy.length < 4) continue;
                        if (out.length < xy.length) out = new double[xy.length];
                        for (int k = 0; k < xy.length; k += 2) {
                            out[k] = this.west + ((double) cx * unitsPerCell + xy[k]) / unitsPerDeg;
                            out[k + 1] = this.south + ((double) cy * unitsPerCell + xy[k + 1]) / unitsPerDeg;
                        }
                        sink.road(this, kind, c.name[i], c.ref[i], out, xy.length / 2);
                    }
                }
            }
            return (int) cells;
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return 0;
        }
    }

    /**
     * Every piece of road of the pack of class maxKind or more important, block after block (the whole file is
     * read once: seconds, not for a screen that waits). False when the pack is closed or could not be read.
     */
    public boolean allRoads(int maxKind, RoadSink sink) {
        try {
            if (sink == null) return false;
            double unitsPerDeg = (double) cellsPerDeg * unitsPerCell;
            double[] out = new double[256];
            int slots = blockCells * blockCells;
            Cell[] cells = new Cell[slots];
            for (int by = 0; by < blocksPerSide; by++) {
                for (int bx = 0; bx < blocksPerSide; bx++) {
                    // the lock is held for one block at a time: a lookup for the ride never waits for the whole pass
                    synchronized (this) {
                        if (closed) return false;
                        Block block;
                        try { block = block(by * blocksPerSide + bx); } catch (IOException e) { return false; }
                        for (int slot = 0; slot < slots; slot++) {
                            cells[slot] = null;
                            if (block == null || block.at[slot] < 0) continue;
                            try { cells[slot] = decode(block.data, block.at[slot], block.len[slot]); } catch (RuntimeException e) { /* a damaged cell holds no roads */ }
                        }
                    }
                    for (int slot = 0; slot < slots; slot++) {
                        Cell c = cells[slot];
                        if (c == null) continue;
                        int cx = bx * blockCells + slot % blockCells, cy = by * blockCells + slot / blockCells;
                        for (int i = 0; i < c.n; i++) {
                            int kind = c.flags[i] & 7;
                            if ((kind == LINK ? TERTIARY : kind) > maxKind) continue;
                            int[] xy = c.xy[i];
                            if (xy.length < 4) continue;
                            if (out.length < xy.length) out = new double[xy.length];
                            for (int k = 0; k < xy.length; k += 2) {
                                out[k] = this.west + ((double) cx * unitsPerCell + xy[k]) / unitsPerDeg;
                                out[k + 1] = this.south + ((double) cy * unitsPerCell + xy[k + 1]) / unitsPerDeg;
                            }
                            sink.road(this, kind, c.name[i], c.ref[i], out, xy.length / 2);
                        }
                    }
                }
            }
            return true;
        } catch (RuntimeException | OutOfMemoryError e) {
            return false;
        }
    }

    /** A name or number of a piece given by {@link #roads}; "" for none or for damaged data. */
    public synchronized String text(int id) {
        try { return closed ? "" : string(id); }
        catch (RuntimeException | OutOfMemoryError e) { return ""; }
    }

    /** A cell for drawing: taken from the cells kept for lookups when it is there, never put among them (a map reads hundreds). */
    private Cell cellNotKept(int cx, int cy) throws IOException {
        Cell c = cellCache.get(cy * cellsPerSide + cx);
        if (c != null) return c;
        int b = (cy / blockCells) * blocksPerSide + cx / blockCells;
        Block block = block(b);
        int slot = (cy % blockCells) * blockCells + cx % blockCells;
        if (block == null || block.at[slot] < 0) return Cell.EMPTY;
        try { return decode(block.data, block.at[slot], block.len[slot]); }
        catch (RuntimeException e) { return Cell.EMPTY; }
    }

    // ---------------------------------------------------------------- lookup

    @Override
    public synchronized Hit lookup(double lat, double lon, double bearing, int kind) {
        try {
            if (closed || Double.isNaN(lat) || Double.isNaN(lon) || Double.isNaN(bearing)) return null;
            double unitsPerDeg = (double) cellsPerDeg * unitsPerCell;
            double px = (lon - west) * unitsPerDeg, py = (lat - south) * unitsPerDeg;
            double my = M_PER_DEG / unitsPerDeg, mx = my * Math.max(0.01, Math.cos(Math.toRadians(lat)));     // metres per unit
            double rx = RADIUS_M / mx, ry = RADIUS_M / my;
            int cx0 = (int) Math.floor((px - rx) / unitsPerCell), cx1 = (int) Math.floor((px + rx) / unitsPerCell);
            int cy0 = (int) Math.floor((py - ry) / unitsPerCell), cy1 = (int) Math.floor((py + ry) / unitsPerCell);
            if (cx1 < 0 || cy1 < 0 || cx0 >= cellsPerSide || cy0 >= cellsPerSide || cx1 - cx0 > 3 || cy1 - cy0 > 3) return null;
            Cell bestCell = null;
            int bestPiece = -1;
            double bestScore = Double.MAX_VALUE, bestDist = 0;
            for (int cy = Math.max(0, cy0); cy <= Math.min(cellsPerSide - 1, cy1); cy++) {
                for (int cx = Math.max(0, cx0); cx <= Math.min(cellsPerSide - 1, cx1); cx++) {
                    Cell c = cell(cx, cy);
                    if (c.n == 0) continue;
                    // the place in metres from this cell's corner
                    double qx = (px - (double) cx * unitsPerCell) * mx, qy = (py - (double) cy * unitsPerCell) * my;
                    for (int i = 0; i < c.n; i++) {
                        int[] xy = c.xy[i];
                        int flags = c.flags[i];
                        boolean oneWay = (flags & F_ONEWAY) != 0;
                        double extra = kind != ANY && (flags & 7) != kind ? KIND_PENALTY_M : 0;
                        double ax = xy[0] * mx, ay = xy[1] * my;
                        for (int k = 2; k < xy.length; k += 2) {
                            double bx = xy[k] * mx, by = xy[k + 1] * my;
                            double dx = bx - ax, dy = by - ay, len2 = dx * dx + dy * dy;
                            double t = len2 <= 0 ? 0 : ((qx - ax) * dx + (qy - ay) * dy) / len2;
                            t = t < 0 ? 0 : t > 1 ? 1 : t;
                            double ex = ax + t * dx - qx, ey = ay + t * dy - qy;
                            double d2 = ex * ex + ey * ey;
                            if (d2 <= RADIUS_M * RADIUS_M && len2 > 0) {
                                double off = RouteMatcher.diff(bearing, Math.toDegrees(Math.atan2(dx, dy)));
                                if (!oneWay && off > 90) off = 180 - off;
                                if (off <= DIRECTION_DEG) {
                                    double d = Math.sqrt(d2), score = d + extra + ANGLE_PENALTY_M * off / DIRECTION_DEG;
                                    if (score < bestScore) { bestScore = score; bestDist = d; bestCell = c; bestPiece = i; }
                                }
                            }
                            ax = bx;
                            ay = by;
                        }
                    }
                }
            }
            if (bestCell == null) return null;
            int flags = bestCell.flags[bestPiece];
            return new Hit(string(bestCell.name[bestPiece]), string(bestCell.ref[bestPiece]), string(bestCell.exit[bestPiece]),
                    string(bestCell.destRef[bestPiece]), string(bestCell.dest[bestPiece]), flags & 7, (flags & F_ONEWAY) != 0, bestDist);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    private Cell cell(int cx, int cy) throws IOException {
        Integer key = cy * cellsPerSide + cx;
        Cell c = cellCache.get(key);
        if (c != null) return c;
        c = Cell.EMPTY;
        int b = (cy / blockCells) * blocksPerSide + cx / blockCells;
        Block block = block(b);
        int slot = (cy % blockCells) * blockCells + cx % blockCells;
        if (block != null && block.at[slot] >= 0) {
            try {
                c = decode(block.data, block.at[slot], block.len[slot]);
            } catch (RuntimeException e) {
                c = Cell.EMPTY;         // a damaged cell holds no roads
            }
        }
        cellCache.put(key, c);
        return c;
    }

    /** The block inflated and indexed; null for one that is empty or damaged. */
    private Block block(int b) throws IOException {
        Integer key = b;
        if (blockCache.containsKey(key)) return blockCache.get(key);
        Block out = null;
        int from = blockOffsets[b], n = blockOffsets[b + 1] - from;
        if (n > 0) {
            byte[] raw = new byte[n];
            readAt(blockData + from, raw, n);
            byte[] data = inflate(raw, MAX_BLOCK);
            int slots = blockCells * blockCells, bitmap = (slots + 7) / 8;
            if (data != null && data.length >= bitmap) {
                try {
                    Block k = new Block();
                    k.data = data;
                    k.at = new int[slots];
                    k.len = new int[slots];
                    int[] pos = {bitmap};
                    int count = 0;
                    for (int s = 0; s < slots; s++) {
                        k.at[s] = -1;
                        if ((data[s >> 3] >> (s & 7) & 1) != 0) { k.len[s] = varint(data, pos, data.length); count++; }
                    }
                    long at = pos[0];
                    boolean ok = true;
                    for (int s = 0; s < slots && ok; s++) {
                        if ((data[s >> 3] >> (s & 7) & 1) == 0) continue;
                        k.at[s] = (int) at;
                        at += k.len[s];
                        ok = at <= data.length;
                    }
                    if (ok && count > 0) out = k;
                } catch (RuntimeException e) {
                    out = null;
                }
            }
        }
        blockCache.put(key, out);
        return out;
    }

    private static byte[] inflate(byte[] raw, int max) {
        Inflater inf = new Inflater();
        try {
            inf.setInput(raw);
            byte[] buf = new byte[Math.min(max, Math.max(1024, raw.length * 3))];
            int n = 0;
            while (!inf.finished()) {
                if (n == buf.length) {
                    if (buf.length >= max) return null;
                    buf = java.util.Arrays.copyOf(buf, (int) Math.min(max, buf.length * 2L));
                }
                int got = inf.inflate(buf, n, buf.length - n);
                if (got == 0 && (inf.needsInput() || inf.needsDictionary())) return null;
                n += got;
            }
            return n == buf.length ? buf : java.util.Arrays.copyOf(buf, n);
        } catch (DataFormatException | RuntimeException e) {
            return null;
        } finally {
            inf.end();
        }
    }

    /** An unsigned varint (7 bits per byte, low bits first) at pos[0], which moves on. */
    private static int varint(byte[] b, int[] pos, int end) {
        int v = 0, shift = 0;
        while (true) {
            if (pos[0] >= end || shift > 28) throw new IllegalStateException("varint");
            int x = b[pos[0]++];
            v |= (x & 0x7F) << shift;
            if (x >= 0) break;
            shift += 7;
        }
        if (v < 0) throw new IllegalStateException("varint");
        return v;
    }

    private Cell decode(byte[] b, int from, int len) {
        int end = from + len;
        int[] pos = {from};
        int n = varint(b, pos, end);
        if (n > len) throw new IllegalStateException("count");
        Cell c = new Cell();
        c.n = n;
        c.flags = new byte[n];
        c.name = new int[n];
        c.ref = new int[n];
        c.exit = new int[n];
        c.destRef = new int[n];
        c.dest = new int[n];
        c.xy = new int[n][];
        for (int i = 0; i < n; i++) {
            if (pos[0] >= end) throw new IllegalStateException("short");
            int flags = b[pos[0]++];
            if (flags < 0) throw new IllegalStateException("flags");
            c.flags[i] = (byte) flags;
            if ((flags & F_NAME) != 0) c.name[i] = id(varint(b, pos, end));
            if ((flags & F_REF) != 0) c.ref[i] = id(varint(b, pos, end));
            if ((flags & F_EXIT) != 0) { c.exit[i] = id(varint(b, pos, end)); c.destRef[i] = id(varint(b, pos, end)); c.dest[i] = id(varint(b, pos, end)); }
            int points = varint(b, pos, end);
            if (points < 2 || points > MAX_POINTS || points > end - pos[0]) throw new IllegalStateException("points");
            int[] xy = new int[2 * points];
            int x = varint(b, pos, end), y = varint(b, pos, end);
            if (x > unitsPerCell || y > unitsPerCell) throw new IllegalStateException("point");
            xy[0] = x;
            xy[1] = y;
            for (int k = 1; k < points; k++) {
                int dx = varint(b, pos, end), dy = varint(b, pos, end);
                x += (dx >>> 1) ^ -(dx & 1);
                y += (dy >>> 1) ^ -(dy & 1);
                if (x < 0 || y < 0 || x > unitsPerCell || y > unitsPerCell) throw new IllegalStateException("point");
                xy[2 * k] = x;
                xy[2 * k + 1] = y;
            }
            c.xy[i] = xy;
        }
        return c;
    }

    private int id(int v) {
        if (v >= strings) throw new IllegalStateException("string id");
        return v;
    }

    /** String number id; "" for 0, for a damaged chunk, and for anything else that goes wrong. */
    private String string(int id) {
        if (id <= 0 || id >= strings) return "";
        Integer key = id;
        String s = stringCache.get(key);
        if (s != null) return s;
        s = "";
        try {
            int chunk = id / chunkStrings;
            String[] all = chunkCache.get(chunk);
            if (all == null) {
                int from = chunkOffsets[chunk], n = chunkOffsets[chunk + 1] - from;
                byte[] raw = new byte[n];
                readAt(stringData + from, raw, n);
                byte[] data = inflate(raw, MAX_CHUNK);
                all = new String[chunkStrings];
                if (data != null) {
                    int[] pos = {0};
                    for (int i = 0; i < chunkStrings && pos[0] < data.length; i++) {
                        int len = varint(data, pos, data.length);
                        if (len > data.length - pos[0]) break;
                        all[i] = new String(data, pos[0], len, StandardCharsets.UTF_8);
                        pos[0] += len;
                    }
                }
                chunkCache.put(chunk, all);
            }
            String got = all[id % chunkStrings];
            if (got != null) s = got;
        } catch (IOException | RuntimeException e) {
            s = "";
        }
        stringCache.put(key, s);
        return s;
    }
}
