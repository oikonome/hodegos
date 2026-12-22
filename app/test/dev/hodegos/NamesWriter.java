package dev.hodegos;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * Writes a names pack (the format route/Names reads) for the self-tests, from roads given as points. Written
 * independently of the reader, so that the two check each other.
 */
final class NamesWriter {
    static final int CELLS_PER_DEG = 128, UNITS_PER_CELL = 512, BLOCK = 16, CHUNK = 128, TILE_DEG = 5;
    private static final int UNITS_PER_DEG = CELLS_PER_DEG * UNITS_PER_CELL, TILE_CELLS = TILE_DEG * CELLS_PER_DEG, BLOCKS = TILE_CELLS / BLOCK;

    private final int west, south;
    private final Map<String, Integer> strings = new LinkedHashMap<>();
    /** cell number (y * TILE_CELLS + x) to its pieces, each already encoded. */
    private final Map<Integer, List<byte[]>> cells = new TreeMap<>();
    int pieces;
    long buildDay = 20_800, sourceDay = 20_799;

    NamesWriter(int west, int south) {
        this.west = west;
        this.south = south;
        strings.put("", 0);
    }

    private int id(String s) {
        if (s == null || s.isEmpty()) return 0;
        Integer i = strings.get(s);
        if (i == null) { i = strings.size(); strings.put(s, i); }
        return i;
    }

    private static void varint(ByteArrayOutputStream o, int v) {
        while (v > 0x7F) { o.write(0x80 | (v & 0x7F)); v >>>= 7; }
        o.write(v);
    }

    private static int zigzag(int v) { return v >= 0 ? v << 1 : (-v << 1) - 1; }

    /**
     * A road through the given places (latitude, longitude pairs), in the order given.
     *
     * @param kind   a dev.hodegos.route.Names class constant, 0 to 7
     * @param oneWay it may be ridden only in the order of the points
     */
    void road(String name, String ref, int kind, boolean oneWay, String exit, String destination, double... latLon) {
        String destRef = "";
        if (destination != null && destination.contains("|")) {     // "M 10 West|Riverton": the signed road, then the signed place
            destRef = destination.substring(0, destination.indexOf('|'));
            destination = destination.substring(destination.indexOf('|') + 1);
        }
        int flags = kind & 7;
        int ni = id(name), ri = id(ref), ei = id(exit), fi = id(destRef), di = id(destination);
        if (oneWay) flags |= 8;
        if (ni != 0) flags |= 16;
        if (ri != 0) flags |= 32;
        if (ei != 0 || fi != 0 || di != 0) flags |= 64;
        long[] x = new long[latLon.length / 2], y = new long[x.length];
        for (int i = 0; i < x.length; i++) {
            y[i] = Math.round((latLon[2 * i] - south) * UNITS_PER_DEG);
            x[i] = Math.round((latLon[2 * i + 1] - west) * UNITS_PER_DEG);
        }
        final int U = UNITS_PER_CELL;
        int curX = -1, curY = -1;
        List<int[]> cur = new ArrayList<>();
        for (int i = 0; i + 1 < x.length; i++) {
            long x0 = x[i], y0 = y[i], x1 = x[i + 1], y1 = y[i + 1];
            if (x0 == x1 && y0 == y1) continue;
            List<Double> ts = new ArrayList<>();
            ts.add(0.0);
            ts.add(1.0);
            for (long k = Math.floorDiv(Math.min(x0, x1), U) * U; k <= Math.max(x0, x1); k += U) if (k > Math.min(x0, x1) && k < Math.max(x0, x1)) ts.add((k - x0) / (double) (x1 - x0));
            for (long k = Math.floorDiv(Math.min(y0, y1), U) * U; k <= Math.max(y0, y1); k += U) if (k > Math.min(y0, y1) && k < Math.max(y0, y1)) ts.add((k - y0) / (double) (y1 - y0));
            java.util.Collections.sort(ts);
            for (int j = 0; j + 1 < ts.size(); j++) {
                double ta = ts.get(j), tb = ts.get(j + 1);
                if (tb <= ta) continue;
                double tm = (ta + tb) / 2;
                int cx = (int) Math.floor((x0 + (x1 - x0) * tm) / U), cy = (int) Math.floor((y0 + (y1 - y0) * tm) / U);
                if (cx < 0 || cy < 0 || cx >= TILE_CELLS || cy >= TILE_CELLS) {
                    flush(flags, ni, ri, ei, fi, di, curX, curY, cur);
                    cur = new ArrayList<>();
                    curX = curY = -1;
                    continue;
                }
                int[] a = {clamp(Math.round(x0 + (x1 - x0) * ta) - (long) cx * U), clamp(Math.round(y0 + (y1 - y0) * ta) - (long) cy * U)};
                int[] b = {clamp(Math.round(x0 + (x1 - x0) * tb) - (long) cx * U), clamp(Math.round(y0 + (y1 - y0) * tb) - (long) cy * U)};
                if (cx != curX || cy != curY) {
                    flush(flags, ni, ri, ei, fi, di, curX, curY, cur);
                    cur = new ArrayList<>();
                    cur.add(a);
                    curX = cx;
                    curY = cy;
                }
                int[] last = cur.get(cur.size() - 1);
                if (last[0] != b[0] || last[1] != b[1]) cur.add(b);
            }
        }
        flush(flags, ni, ri, ei, fi, di, curX, curY, cur);
    }

    private static int clamp(long v) { return (int) Math.max(0, Math.min(UNITS_PER_CELL, v)); }

    private void flush(int flags, int ni, int ri, int ei, int fi, int di, int cx, int cy, List<int[]> pts) {
        if (cx < 0 || pts.size() < 2) return;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(flags);
        if ((flags & 16) != 0) varint(o, ni);
        if ((flags & 32) != 0) varint(o, ri);
        if ((flags & 64) != 0) { varint(o, ei); varint(o, fi); varint(o, di); }
        varint(o, pts.size());
        varint(o, pts.get(0)[0]);
        varint(o, pts.get(0)[1]);
        for (int i = 1; i < pts.size(); i++) {
            varint(o, zigzag(pts.get(i)[0] - pts.get(i - 1)[0]));
            varint(o, zigzag(pts.get(i)[1] - pts.get(i - 1)[1]));
        }
        cells.computeIfAbsent(cy * TILE_CELLS + cx, k -> new ArrayList<>()).add(o.toByteArray());
        pieces++;
    }

    private static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(9);
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        while (!d.finished()) o.write(buf, 0, d.deflate(buf));
        d.end();
        return o.toByteArray();
    }

    private static void u32(ByteArrayOutputStream o, long v) { o.write((int) (v >>> 24)); o.write((int) (v >>> 16)); o.write((int) (v >>> 8)); o.write((int) v); }
    private static void u16(ByteArrayOutputStream o, int v) { o.write(v >>> 8); o.write(v); }

    byte[] bytes() {
        // strings, CHUNK to a chunk, each chunk deflated
        List<String> all = new ArrayList<>(strings.keySet());
        ByteArrayOutputStream chunkTable = new ByteArrayOutputStream(), stringData = new ByteArrayOutputStream();
        for (int c = 0; c < all.size(); c += CHUNK) {
            ByteArrayOutputStream chunk = new ByteArrayOutputStream();
            for (int i = c; i < Math.min(all.size(), c + CHUNK); i++) {
                byte[] b = all.get(i).getBytes(StandardCharsets.UTF_8);
                varint(chunk, b.length);
                chunk.write(b, 0, b.length);
            }
            u32(chunkTable, stringData.size());
            byte[] z = deflate(chunk.toByteArray());
            stringData.write(z, 0, z.length);
        }
        u32(chunkTable, stringData.size());
        // blocks
        ByteArrayOutputStream directory = new ByteArrayOutputStream(), blockData = new ByteArrayOutputStream();
        for (int b = 0; b < BLOCKS * BLOCKS; b++) {
            u32(directory, blockData.size());
            int bx = b % BLOCKS, by = b / BLOCKS;
            byte[] bitmap = new byte[BLOCK * BLOCK / 8];
            ByteArrayOutputStream lengths = new ByteArrayOutputStream(), body = new ByteArrayOutputStream();
            boolean any = false;
            for (int slot = 0; slot < BLOCK * BLOCK; slot++) {
                int cx = bx * BLOCK + slot % BLOCK, cy = by * BLOCK + slot / BLOCK;
                List<byte[]> ps = cells.get(cy * TILE_CELLS + cx);
                if (ps == null) continue;
                any = true;
                ByteArrayOutputStream cell = new ByteArrayOutputStream();
                varint(cell, ps.size());
                for (byte[] p : ps) cell.write(p, 0, p.length);
                bitmap[slot >> 3] |= 1 << (slot & 7);
                varint(lengths, cell.size());
                body.write(cell.toByteArray(), 0, cell.size());
            }
            if (!any) continue;
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            plain.write(bitmap, 0, bitmap.length);
            plain.write(lengths.toByteArray(), 0, lengths.size());
            plain.write(body.toByteArray(), 0, body.size());
            byte[] z = deflate(plain.toByteArray());
            blockData.write(z, 0, z.length);
        }
        u32(directory, blockData.size());
        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        rest.write(chunkTable.toByteArray(), 0, chunkTable.size());
        rest.write(stringData.toByteArray(), 0, stringData.size());
        rest.write(directory.toByteArray(), 0, directory.size());
        rest.write(blockData.toByteArray(), 0, blockData.size());
        int chunkAt = 64, stringAt = chunkAt + chunkTable.size(), dirAt = stringAt + stringData.size(), blockAt = dirAt + directory.size();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write('H'); o.write('N'); o.write('A'); o.write('M');
        u16(o, 1);
        u16(o, 64);
        u16(o, west & 0xFFFF);
        u16(o, south & 0xFFFF);
        u16(o, TILE_DEG);
        u16(o, CELLS_PER_DEG);
        u16(o, UNITS_PER_CELL);
        o.write(BLOCK);
        o.write(CHUNK);
        u32(o, buildDay);
        u32(o, sourceDay);
        u32(o, all.size());
        u32(o, chunkAt);
        u32(o, stringAt);
        u32(o, stringData.size());
        u32(o, dirAt);
        u32(o, blockAt);
        u32(o, blockData.size());
        u32(o, pieces);
        CRC32 crc = new CRC32();
        crc.update(o.toByteArray());            // the header so far (60 bytes), then everything behind it
        crc.update(rest.toByteArray());
        u32(o, crc.getValue());
        o.write(rest.toByteArray(), 0, rest.size());
        return o.toByteArray();
    }
}
