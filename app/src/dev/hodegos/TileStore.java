package dev.hodegos;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.util.Log;
import android.util.LruCache;

import dev.hodegos.geo.Mercator;
import dev.hodegos.geo.Tiles;
import dev.hodegos.route.NamePacks;
import dev.hodegos.route.Names;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Map tiles for {@link MapView}, drawn on the phone from the offline maps the user downloaded: the roads of
 * the street-names files (lines with a class, a name and a number) as a road map. Nothing is fetched from
 * the internet. The pictures live in memory while a map is on the screen; only the overview of main roads
 * (see below) is kept as a file, in the cache folder.
 *
 * What it shows: named and numbered roads from zoom {@link #MIN_ROAD_ZOOM} on, and in wider views (down to
 * zoom {@link #MIN_ZOOM}) the main roads, from an overview made once per names file and kept in the cache
 * folder. Still wider views and places without a downloaded map have no picture; the screen then draws its
 * marks and the route on a plain ground and says why ({@link #note}).
 *
 * A tile is drawn on one background thread, only while the view still shows it. Labels sit at the same place
 * whichever tile draws them (the middle of a road piece), so a name cut by a tile's edge continues in the
 * next tile.
 */
final class TileStore {
    /** A tile is ready: draw again. Any thread. */
    interface Listener { void onTile(); }

    private static final String TAG = DashService.TAG;
    /** Below this zoom a tile covers too many roads to read from the names files: the main roads of their overviews are drawn. */
    static final int MIN_ROAD_ZOOM = 11;
    /** Below this zoom nothing is drawn (a continent of main roads is one smear). */
    static final int MIN_ZOOM = 6;
    private static final int MEMORY_TILES = 20, MAX_CELLS = 1600;
    private static final int GROUND = 0xFF1B2638;
    // by road class: motorway, trunk, primary, secondary, tertiary, street, service, link
    private static final int[] FILL = {0xFFD9A441, 0xFFCF9A45, 0xFFB9A06A, 0xFF8E9BB3, 0xFF74829C, 0xFF56637C, 0xFF465168, 0xFF74829C};
    private static final float[] WIDTH = {5.2f, 4.6f, 4.2f, 3.4f, 2.8f, 2.0f, 1.2f, 2.2f};
    /** Drawn from the least to the most important, so a motorway lies over the street it crosses. */
    private static final int[] ORDER = {Names.SERVICE, Names.STREET, Names.LINK, Names.TERTIARY, Names.SECONDARY, Names.PRIMARY, Names.TRUNK, Names.MOTORWAY};

    /** Map pictures of earlier versions were kept in this folder; it is emptied once. */
    private static File oldFolder(Context c) { return new File(c.getCacheDir(), "tiles"); }

    /**
     * Earlier versions kept downloaded map pictures on disk and emptied them here. Nothing is kept on disk any
     * more; what an earlier version left is deleted. Any thread, returns at once.
     */
    static void clear(Context context) {
        final File d;
        try { d = oldFolder(context.getApplicationContext()); } catch (RuntimeException e) { return; }
        Thread t = new Thread(() -> {
            try {
                File[] all = d.listFiles();
                if (all != null) for (File f : all) if (f.isFile() && (Tiles.isTileFile(f.getName()) || f.getName().endsWith(".part"))) f.delete();
                d.delete();
            } catch (RuntimeException e) {
                Log.w(TAG, "tiles: not cleared (" + e.getClass().getSimpleName() + ")");
            }
        }, "hodegos-tiles-clear");
        t.setDaemon(true);
        t.start();
    }

    private final Listener listener;
    private final NamePacks packs;
    private final File overviewDir;
    private final int px;
    private final float scale;
    private final LruCache<String, Bitmap> memory = new LruCache<>(MEMORY_TILES);
    private final ExecutorService draw = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hodegos-map-draw");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    /**
     * Tiles that had no picture (no map there) and when that was found: looked at again after {@link #NONE_MS},
     * so a map downloaded while the screen is open shows without leaving the screen.
     */
    private final ConcurrentHashMap<String, Long> none = new ConcurrentHashMap<>();
    private static final long NONE_MS = 15_000;
    private volatile Set<String> wanted = Collections.emptySet();
    private volatile boolean closed, tooWide, noMap;

    TileStore(Context c, Listener listener) {
        this.listener = listener;
        packs = new NamePacks(RoutingFiles.segmentDir(c.getApplicationContext()));
        overviewDir = new File(c.getApplicationContext().getCacheDir(), "overview");
        float dp = c.getResources().getDisplayMetrics().density;
        scale = Math.max(1f, Math.min(2.5f, dp * 0.75f));       // as MapView sizes its tiles
        px = Math.round(256 * scale);
        clear(c);
    }

    private static String key(int z, int x, int y) { return Tiles.fileName(z, x, y); }

    /** Why the view has no map picture, for the screen to say; "" while there is one or it is being drawn. */
    String note() {
        if (tooWide) return "Zoom in to see roads";
        if (noMap) return "No offline map here";
        return "";
    }

    /** There is no picture to wait for ({@link #note} says why). */
    boolean failing() { return tooWide || noMap; }

    /** The tiles the view shows right now: anything else still waiting to be drawn is dropped. */
    void setWanted(Set<String> keys) {
        wanted = keys;
        tooWide = false;
        noMap = false;
    }

    static String wantedKey(int z, int x, int y) { return key(z, x, y); }

    /** The tile if it is in memory, else null; never starts anything. */
    Bitmap peek(int z, int x, int y) { return memory.get(key(z, x, y)); }

    /** The tile if it is in memory; else null, and it is drawn in the background. UI thread. */
    Bitmap get(int z, int x, int y) {
        final String k = key(z, x, y);
        Bitmap b = memory.get(k);
        if (b != null || closed || !Tiles.valid(z, x, y)) return b;
        if (z < MIN_ZOOM) { tooWide = true; return null; }
        Long without = none.get(k);
        if (without != null) {
            if (android.os.SystemClock.elapsedRealtime() - without < NONE_MS) { noMap = true; return null; }
            none.remove(k);
        }
        if (!busy.add(k)) return null;
        try {
            draw.execute(() -> {
                try {
                    if (closed || !wanted.contains(k)) return;      // scrolled away while it waited
                    Bitmap made = render(z, x, y);
                    if (made != null) memory.put(k, made);
                    else { none.put(k, android.os.SystemClock.elapsedRealtime()); noMap = true; }
                    if (!closed) listener.onTile();
                } catch (RuntimeException | OutOfMemoryError e) {
                    Log.w(TAG, "map: " + e.getClass().getSimpleName());
                    none.put(k, android.os.SystemClock.elapsedRealtime());
                } finally {
                    busy.remove(k);
                }
            });
        } catch (RejectedExecutionException e) {
            busy.remove(k);
        }
        return null;
    }

    /** The screen is gone: nothing more is drawn. */
    void close() {
        closed = true;
        wanted = Collections.emptySet();
        draw.shutdownNow();
        memory.evictAll();
        packs.close();
    }

    // ---------------------------------------------------------------- drawing one tile

    private static final class Label {
        Path path;
        String text;
        float length;
        int kind;
    }

    /** The picture of a tile in a wide view: the main roads of the overviews. Null when no downloaded map covers it. */
    private Bitmap renderWide(int z, int x, int y) {
        final int n = Mercator.tiles(z);
        final double pad = 12.0 / px;
        double north = Mercator.lat((y - pad) / n), south = Mercator.lat((y + 1 + pad) / n);
        double west = Mercator.lon((x - pad) / n), east = Mercator.lon((x + 1 + pad) / n);
        final int maxKind = z >= 9 ? Names.SECONDARY : z >= 8 ? Names.PRIMARY : Names.TRUNK;
        final Path[] paths = new Path[8];
        final double worldPx = (double) n * px;
        final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setTextSize(11f * scale);
        text.setTextAlign(Paint.Align.CENTER);
        // a road's number once per tile, where it fits whole (a text cut by the tile's edge has no other half)
        final java.util.Map<String, float[]> numbers = new java.util.LinkedHashMap<>();
        boolean any = false;
        for (String tile : dev.hodegos.route.Rd5.tilesForBox(south, west, north, east)) {
            dev.hodegos.route.Overview o = packs.overview(tile, overviewDir);
            if (closed) return null;
            if (o == null) continue;
            any = true;
            o.roads(south, west, north, east, maxKind, (kind, ref, lonLat, points) -> {
                Path p = paths[kind];
                if (p == null) p = paths[kind] = new Path();
                float mx = 0, my = 0;
                for (int i = 0; i < points; i++) {
                    float px1 = (float) (Mercator.x(lonLat[2 * i]) * worldPx - (double) x * px);
                    float py1 = (float) (Mercator.y(lonLat[2 * i + 1]) * worldPx - (double) y * px);
                    if (i == 0) p.moveTo(px1, py1); else p.lineTo(px1, py1);
                    mx += px1 / points;
                    my += py1 / points;
                }
                if (ref.isEmpty() || kind > Names.TRUNK && z < 9 || numbers.containsKey(ref) || numbers.size() >= 6) return;
                float half = text.measureText(ref) / 2 + 4 * scale;
                if (mx - half < 0 || mx + half > px || my < 14 * scale || my > px - 8 * scale) return;
                for (float[] at : numbers.values()) if (Math.abs(at[0] - mx) < 90 * scale && Math.abs(at[1] - my) < 24 * scale) return;
                numbers.put(ref, new float[] {mx, my});
            });
        }
        if (!any) return null;
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(b);
        c.drawColor(GROUND);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        for (int kind : ORDER) {
            if (paths[kind] == null) continue;
            line.setColor(FILL[kind]);
            line.setStrokeWidth(WIDTH[kind] * (kind <= Names.TRUNK ? 0.55f : 0.4f) * scale);
            c.drawPath(paths[kind], line);
        }
        Paint halo = new Paint(text);
        halo.setStyle(Paint.Style.STROKE);
        halo.setStrokeWidth(3f * scale);
        halo.setStrokeJoin(Paint.Join.ROUND);
        halo.setColor(GROUND);
        text.setColor(0xFFE3E8F1);
        for (java.util.Map.Entry<String, float[]> e : numbers.entrySet()) {
            float tx = e.getValue()[0], ty = e.getValue()[1] + text.getTextSize() * 0.35f;
            c.drawText(e.getKey(), tx, ty, halo);
            c.drawText(e.getKey(), tx, ty, text);
        }
        return b;
    }

    /** The picture of a tile; null when no downloaded map covers it. */
    private Bitmap render(int z, int x, int y) {
        if (z < MIN_ROAD_ZOOM) return renderWide(z, x, y);
        final int n = Mercator.tiles(z);
        // a little more than the tile: the width of a line that runs along its edge
        final double pad = 12.0 / px;
        double north = Mercator.lat((y - pad) / n), south = Mercator.lat((y + 1 + pad) / n);
        double west = Mercator.lon((x - pad) / n), east = Mercator.lon((x + 1 + pad) / n);
        final int maxKind = z >= 15 ? Names.SERVICE : z >= 13 ? Names.STREET : z >= 12 ? Names.TERTIARY : Names.SECONDARY;
        final int labelKind = z >= 15 ? Names.STREET : z >= 13 ? Names.TERTIARY : Names.PRIMARY;
        final Path[] paths = new Path[8];
        final List<Label> labels = new ArrayList<>();
        final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setTextSize(13f * scale);
        text.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.NORMAL));
        final double worldPx = (double) n * px;
        int cells = packs.roads(south, west, north, east, maxKind, MAX_CELLS, (pack, kind, nameId, refId, lonLat, points) -> {
            if (kind < 0 || kind > 7) return;
            Path p = paths[kind];
            if (p == null) p = paths[kind] = new Path();
            float fx = 0, fy = 0, lx = 0, ly = 0, len = 0;
            for (int i = 0; i < points; i++) {
                float px1 = (float) (Mercator.x(lonLat[2 * i]) * worldPx - (double) x * px);
                float py1 = (float) (Mercator.y(lonLat[2 * i + 1]) * worldPx - (double) y * px);
                if (i == 0) { p.moveTo(px1, py1); fx = px1; fy = py1; }
                else { p.lineTo(px1, py1); len += (float) Math.hypot(px1 - lx, py1 - ly); }
                lx = px1;
                ly = py1;
            }
            if ((kind == Names.LINK ? Names.TERTIARY : kind) > labelKind || kind == Names.LINK || len < 40 * scale) return;
            // a numbered main road is known by its number; any other road by its name
            String name = pack.text(nameId), ref = pack.text(refId);
            int semi = ref.indexOf(';');
            if (semi >= 0) ref = ref.substring(0, semi).trim();      // several numbers: the first
            String t = kind <= Names.TRUNK && !ref.isEmpty() ? ref : !name.isEmpty() ? name : ref;
            if (t.isEmpty()) return;
            if (t.length() > 28) t = t.substring(0, 27) + "\u2026";
            float tw = text.measureText(t);
            if (tw * 1.25f > len) return;
            Label l = new Label();
            l.text = t;
            l.length = len;
            l.kind = kind;
            l.path = new Path();
            // the text reads from left to right, whichever way the road was drawn: what counts is the stretch in
            // the middle where the text sits, not the two ends (a bend can turn the road around)
            float from = (len - tw) / 2f, to = (len + tw) / 2f, run = 0, ax = fx, bx = lx, ay = fy, by = ly, qx = 0, qy = 0;
            for (int i = 0; i < points; i++) {
                float px1 = (float) (Mercator.x(lonLat[2 * i]) * worldPx - (double) x * px);
                float py1 = (float) (Mercator.y(lonLat[2 * i + 1]) * worldPx - (double) y * px);
                if (i > 0) {
                    float seg = (float) Math.hypot(px1 - qx, py1 - qy);
                    if (seg > 0 && run <= from && run + seg >= from) { ax = qx + (px1 - qx) * (from - run) / seg; ay = qy + (py1 - qy) * (from - run) / seg; }
                    if (seg > 0 && run <= to && run + seg >= to) { bx = qx + (px1 - qx) * (to - run) / seg; by = qy + (py1 - qy) * (to - run) / seg; }
                    run += seg;
                }
                qx = px1;
                qy = py1;
            }
            // a road that runs up the screen reads from the bottom up, always the same way
            boolean flip = Math.abs(bx - ax) < 0.25f * Math.abs(by - ay) ? by > ay : bx < ax;
            for (int i = 0; i < points; i++) {
                int k = flip ? points - 1 - i : i;
                float px1 = (float) (Mercator.x(lonLat[2 * k]) * worldPx - (double) x * px);
                float py1 = (float) (Mercator.y(lonLat[2 * k + 1]) * worldPx - (double) y * px);
                if (i == 0) l.path.moveTo(px1, py1); else l.path.lineTo(px1, py1);
            }
            labels.add(l);
        });
        if (cells < 0) { tooWide = true; return null; }
        if (cells == 0) return null;
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(b);
        c.drawColor(GROUND);
        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        // thinner lines in a wide view, where every street is drawn close to the next
        float thin = z >= 18 ? 3f : z >= 17 ? 2.2f : z >= 16 ? 1.6f : z >= 14 ? 1f : z >= 13 ? 0.75f : 0.6f;
        for (int kind : ORDER) {
            if (paths[kind] == null) continue;
            line.setColor(FILL[kind]);
            line.setStrokeWidth(WIDTH[kind] * thin * scale);
            c.drawPath(paths[kind], line);
        }
        Paint halo = new Paint(text);
        halo.setStyle(Paint.Style.STROKE);
        halo.setStrokeWidth(3f * scale);
        halo.setStrokeJoin(Paint.Join.ROUND);
        halo.setColor(GROUND);
        text.setColor(0xFFE3E8F1);
        for (Label l : labels) {
            float h = (l.length - text.measureText(l.text)) / 2f, v = text.getTextSize() * 0.35f;
            c.drawTextOnPath(l.text, l.path, h, v, halo);
            c.drawTextOnPath(l.text, l.path, h, v, text);
        }
        return b;
    }
}
