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
    private static final int MAX_CELLS = 1600;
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
    private final LruCache<String, Bitmap> memory = new LruCache<>(Tiles.KEEP);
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
    /** The names files the pictures were drawn from ({@link NamePacks#listing}); null before the first look. Drawing thread only. */
    private String drawnFrom;
    /** When the files were last looked at. UI thread only. */
    private long lookedAt;
    private volatile Set<String> wanted = Collections.emptySet();
    private volatile boolean closed, tooWide, noMap;

    TileStore(Context c, Listener listener) {
        this.listener = listener;
        packs = new NamePacks(RoutingFiles.segmentDir(c.getApplicationContext()));
        overviewDir = RoutingFiles.overviewDir(c);
        float dp = c.getResources().getDisplayMetrics().density;
        scale = Math.max(1f, Math.min(2.5f, dp * 0.75f));       // as MapView sizes its tiles
        px = Math.round(256 * scale);
        clear(c);
        lookAtFiles();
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
        memory.resize(Tiles.keep(keys.size()));
        tooWide = false;
        noMap = false;
    }

    /** The screen is shown again, perhaps with a map downloaded meanwhile: places without a picture are looked at at once. */
    void lookAgain() {
        none.clear();
        lookAtFiles();
    }

    /**
     * When a map came, was renewed or went since the last look, every picture is drawn again: one that crosses the
     * border of two maps was drawn with only the one that was there. On the drawing thread, so never in the middle of a picture.
     */
    private void lookAtFiles() {
        lookedAt = android.os.SystemClock.elapsedRealtime();
        try {
            draw.execute(() -> {
                String now = packs.listing(), before = drawnFrom;
                drawnFrom = now;
                if (before == null || before.equals(now) || closed) return;
                memory.evictAll();
                none.clear();
                listener.onTile();
            });
        } catch (RejectedExecutionException e) {
            // the screen is gone
        }
    }

    static String wantedKey(int z, int x, int y) { return key(z, x, y); }

    /** The tile if it is in memory, else null; never starts anything. */
    Bitmap peek(int z, int x, int y) { return memory.get(key(z, x, y)); }

    /** The tile if it is in memory; else null, and it is drawn in the background. UI thread. */
    Bitmap get(int z, int x, int y) {
        if (!closed && android.os.SystemClock.elapsedRealtime() - lookedAt >= NONE_MS) lookAtFiles();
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
        float offset;
        int kind;
        /** Points along the text, and a number made of the road's two ends (the same in every tile). */
        float[] along;
        int road;
        /** The two directions of a divided road have the same name side by side: it is written on one of them. */
        boolean twin(List<Label> all, float height) {
            for (Label o : all) if (o != this && o.road < road && o.text.equals(text) && dev.hodegos.geo.LabelLine.touch(o.along, along, height)) return true;
            return false;
        }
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
            // a map without main roads (islands, the far north) is there all the same: empty ground, not "no map"
            if (o != null || packs.has(tile)) any = true;
            if (o == null) continue;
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
        // a little more than the tile: the width of a line that runs along its edge, and the road beside it (Label.twin)
        final double pad = (12.0 + 13 * scale) / px;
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
            float lx = 0, ly = 0, len = 0;
            for (int i = 0; i < points; i++) {
                float px1 = (float) (Mercator.x(lonLat[2 * i]) * worldPx - (double) x * px);
                float py1 = (float) (Mercator.y(lonLat[2 * i + 1]) * worldPx - (double) y * px);
                if (i == 0) p.moveTo(px1, py1);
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
            // where the name reads upright, whichever way the road was drawn; null = nowhere on it
            float[] xy = new float[2 * points];
            for (int i = 0; i < points; i++) {
                xy[2 * i] = (float) (Mercator.x(lonLat[2 * i]) * worldPx - (double) x * px);
                xy[2 * i + 1] = (float) (Mercator.y(lonLat[2 * i + 1]) * worldPx - (double) y * px);
            }
            dev.hodegos.geo.LabelLine at = dev.hodegos.geo.LabelLine.place(xy, points, tw);
            if (at == null) return;
            Label l = new Label();
            l.text = t;
            l.offset = at.offset;
            l.kind = kind;
            l.along = dev.hodegos.geo.LabelLine.along(xy, points, at, tw, 6 * scale);
            l.road = java.util.Arrays.hashCode(new long[] {Math.round(lonLat[0] * 1e6), Math.round(lonLat[1] * 1e6),
                    Math.round(lonLat[2 * points - 2] * 1e6), Math.round(lonLat[2 * points - 1] * 1e6)});
            l.path = new Path();
            for (int i = 0; i < points; i++) {
                int k = at.backwards ? points - 1 - i : i;
                if (i == 0) l.path.moveTo(xy[2 * k], xy[2 * k + 1]); else l.path.lineTo(xy[2 * k], xy[2 * k + 1]);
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
            if (l.twin(labels, 15f * scale)) continue;
            float h = l.offset, v = text.getTextSize() * 0.35f;
            c.drawTextOnPath(l.text, l.path, h, v, halo);
            c.drawTextOnPath(l.text, l.path, h, v, text);
        }
        return b;
    }
}
