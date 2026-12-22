package dev.hodegos.route;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The main roads of one names pack (motorways down to secondary roads), thinned out, for drawing a map of a
 * wide area: reading every cell of the pack for that would take too long. Made once from the pack (a few
 * seconds), then kept in a small file in the app's cache folder; a file made from another
 * state of the pack (other length or date) is not used.
 *
 * Roads lie in squares of a quarter degree, by their first point; a piece is never longer than a cell of the
 * pack, so asking for a rectangle with a little margin finds every road in it. Plain Java, no locks of its
 * own: made by one thread, then only read.
 */
public final class Overview {
    /** Points closer than this to the last one kept are left out (degrees; about 60 m). */
    private static final double THIN_DEG = 0.00055;
    private static final int PER_DEG = 4, MAGIC = 0x484F5632, MAX_PIECES = 4_000_000;     // "HOV2"
    /** A piece's first point can be this far from the rest of it (a cell of the pack, with room). */
    private static final double REACH_DEG = 0.02;

    /** Receives the roads of {@link #roads}: lonLat holds "points" pairs (longitude, latitude), used again for the next piece. */
    public interface Sink { void road(int kind, String ref, float[] lonLat, int points); }

    private final int west, south, side;
    private final String[] refs;
    /** Per square: kind, ref index, number of points, then the points; all pieces of the square one after the other. */
    private final int[][] head;
    private final float[][] xy;

    private Overview(int west, int south, int side, String[] refs, int[][] head, float[][] xy) {
        this.west = west;
        this.south = south;
        this.side = side;
        this.refs = refs;
        this.head = head;
        this.xy = xy;
    }

    /** Reads the whole pack once. Null when the pack cannot be read or holds no main road. */
    public static Overview build(Names pack) {
        if (pack == null) return null;
        final int west = pack.west, south = pack.south, side = 5 * PER_DEG;
        final List<List<int[]>> heads = new ArrayList<>();
        final List<List<float[]>> points = new ArrayList<>();
        for (int i = 0; i < side * side; i++) { heads.add(null); points.add(null); }
        final Map<String, Integer> refIds = new HashMap<>();
        final List<String> refList = new ArrayList<>();
        refIds.put("", 0);
        refList.add("");
        final int[] count = {0};
        boolean ok = pack.allRoads(Names.SECONDARY, (p, kind, nameId, refId, lonLat, n) -> {
            if (kind == Names.LINK || n < 2 || count[0] >= MAX_PIECES) return;
            // thinned: the first and the last point always, between them only points that moved on far enough
            float[] out = new float[2 * n];
            int kept = 0;
            double lx = 0, ly = 0;
            for (int i = 0; i < n; i++) {
                double x = lonLat[2 * i], y = lonLat[2 * i + 1];
                if (i == 0 || i == n - 1 || Math.abs(x - lx) + Math.abs(y - ly) >= THIN_DEG) {
                    out[2 * kept] = (float) x;
                    out[2 * kept + 1] = (float) y;
                    kept++;
                    lx = x;
                    ly = y;
                }
            }
            int sx = (int) Math.floor((out[0] - west) * PER_DEG), sy = (int) Math.floor((out[1] - south) * PER_DEG);
            if (sx < 0 || sy < 0 || sx >= side || sy >= side) return;
            int square = sy * side + sx;
            if (heads.get(square) == null) { heads.set(square, new ArrayList<>()); points.set(square, new ArrayList<>()); }
            // only main roads are known by a number worth writing on a wide map
            String ref = kind <= Names.PRIMARY ? p.text(refId) : "";
            // a road with several numbers ("A 1;B 2") is written with its first
            int semi = ref.indexOf(';');
            if (semi >= 0) ref = ref.substring(0, semi).trim();
            if (ref.length() > 12) ref = "";
            Integer id = refIds.get(ref);
            if (id == null) { id = refList.size(); refIds.put(ref, id); refList.add(ref); }
            heads.get(square).add(new int[] {kind, id, kept});
            points.get(square).add(kept * 2 == out.length ? out : java.util.Arrays.copyOf(out, kept * 2));
            count[0]++;
        });
        if (!ok || count[0] == 0) return null;
        int[][] head = new int[side * side][];
        float[][] xy = new float[side * side][];
        for (int s = 0; s < side * side; s++) {
            List<int[]> h = heads.get(s);
            if (h == null) continue;
            head[s] = new int[h.size() * 3];
            int total = 0;
            for (int i = 0; i < h.size(); i++) { System.arraycopy(h.get(i), 0, head[s], 3 * i, 3); total += h.get(i)[2] * 2; }
            xy[s] = new float[total];
            int at = 0;
            for (float[] f : points.get(s)) { System.arraycopy(f, 0, xy[s], at, f.length); at += f.length; }
        }
        return new Overview(west, south, side, refList.toArray(new String[0]), head, xy);
    }

    /** Writes the overview with the length and date of the pack it was made from. False when it could not be written. */
    public boolean save(File f, long packLength, long packModified) {
        File part = new File(f.getPath() + ".part");
        try (DataOutputStream o = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(part), 1 << 16))) {
            o.writeInt(MAGIC);
            o.writeLong(packLength);
            o.writeLong(packModified);
            o.writeInt(west);
            o.writeInt(south);
            o.writeInt(side);
            o.writeInt(refs.length);
            for (String r : refs) o.writeUTF(r);
            for (int s = 0; s < side * side; s++) {
                int n = head[s] == null ? 0 : head[s].length;
                o.writeInt(n);
                for (int i = 0; i < n; i++) o.writeInt(head[s][i]);
                int m = xy[s] == null ? 0 : xy[s].length;
                o.writeInt(m);
                for (int i = 0; i < m; i++) o.writeFloat(xy[s][i]);
            }
        } catch (IOException | RuntimeException e) {
            part.delete();
            return false;
        }
        if (part.renameTo(f)) return true;
        part.delete();
        return false;
    }

    /** The overview in a file, if it was made from the pack of this length and date; else null. Never throws. */
    public static Overview load(File f, long packLength, long packModified) {
        if (f == null || !f.isFile()) return null;
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(f), 1 << 16))) {
            if (in.readInt() != MAGIC || in.readLong() != packLength || in.readLong() != packModified) return null;
            int west = in.readInt(), south = in.readInt(), side = in.readInt(), nRefs = in.readInt();
            if (side != 5 * PER_DEG || nRefs < 1 || nRefs > MAX_PIECES) return null;
            String[] refs = new String[nRefs];
            for (int i = 0; i < nRefs; i++) refs[i] = in.readUTF();
            int[][] head = new int[side * side][];
            float[][] xy = new float[side * side][];
            long budget = f.length();
            for (int s = 0; s < side * side; s++) {
                int n = in.readInt();
                if (n < 0 || n % 3 != 0 || 4L * n > budget) return null;
                if (n > 0) { head[s] = new int[n]; for (int i = 0; i < n; i++) head[s][i] = in.readInt(); }
                int m = in.readInt();
                if (m < 0 || m % 2 != 0 || 4L * m > budget) return null;
                long want = 0;
                for (int i = 0; i < n; i += 3) {
                    if (head[s][i + 1] < 0 || head[s][i + 1] >= nRefs || head[s][i + 2] < 2) return null;
                    want += 2L * head[s][i + 2];
                }
                if (want != m) return null;
                if (m > 0) { xy[s] = new float[m]; for (int i = 0; i < m; i++) xy[s][i] = in.readFloat(); }
            }
            return new Overview(west, south, side, refs, head, xy);
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /** The main roads of a rectangle, of class maxKind or more important. A piece may reach a little outside it. */
    public void roads(double south, double west, double north, double east, int maxKind, Sink sink) {
        if (sink == null || !(north >= south) || !(east >= west)) return;
        int x0 = Math.max(0, (int) Math.floor((west - REACH_DEG - this.west) * PER_DEG)), x1 = Math.min(side - 1, (int) Math.floor((east + REACH_DEG - this.west) * PER_DEG));
        int y0 = Math.max(0, (int) Math.floor((south - REACH_DEG - this.south) * PER_DEG)), y1 = Math.min(side - 1, (int) Math.floor((north + REACH_DEG - this.south) * PER_DEG));
        float[] buf = new float[64];
        for (int sy = y0; sy <= y1; sy++) {
            for (int sx = x0; sx <= x1; sx++) {
                int[] h = head[sy * side + sx];
                float[] p = xy[sy * side + sx];
                if (h == null || p == null) continue;
                int at = 0;
                for (int i = 0; i < h.length; i += 3) {
                    int n = h[i + 2];
                    if (h[i] <= maxKind) {
                        if (buf.length < 2 * n) buf = new float[2 * n];
                        System.arraycopy(p, at, buf, 0, 2 * n);
                        sink.road(h[i], refs[h[i + 1]], buf, n);
                    }
                    at += 2 * n;
                }
            }
        }
    }

    /** How many pieces it holds (for the self-test). */
    public int pieces() {
        int n = 0;
        for (int[] h : head) if (h != null) n += h.length / 3;
        return n;
    }
}
