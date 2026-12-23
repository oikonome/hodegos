package dev.hodegos;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;
import dev.hodegos.route.BRouterRouter;
import dev.hodegos.route.ChosenMaps;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.NamePacks;
import dev.hodegos.route.Names;
import dev.hodegos.route.Rd5;
import dev.hodegos.route.Regions;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * The files offline navigation needs, on the phone: the routing profile and BRouter's lookups.dat (copied out
 * of the app's assets into files/routing, again whenever the app's version changes), and the directory of
 * routing tiles: the app's own external folder "osm" from Android 11 on, where no other app can look into it;
 * the app's private files/osm on Android 8 to 10, where any app with the storage permission could list the
 * external one (the names say where the user rides) or swap a file. Tiles in the folder that is not used (put
 * there by an earlier version, or before the phone was updated to Android 11) are moved over in the background. Lists and deletes tiles, reads the download catalogue, and keeps what the user chose to download.
 * A tile's street names, when it has any, are the file "&lt;tile&gt;.names" in the same directory (route/Names).
 *
 * Tile names say which region they cover: nothing here logs one.
 */
final class RoutingFiles {
    private RoutingFiles() {}

    private static final String TAG = DashService.TAG;
    static final String PROFILE = "hodegos-moto.brf", LOOKUPS = "lookups.dat";
    private static final String COPIED_FOR = "routing_assets_version", CHOSEN = "maps_chosen", MOVED_IN = "osm_moved_in", MOVING = ".moving";

    /** A routing tile on the phone. */
    static final class Tile {
        final String name;
        /** Bytes of the tile and of its street-names file, if it has one. */
        final long bytes, modified;
        /** A street-names file lies next to it. */
        final boolean names;
        Tile(String name, long bytes, long modified, boolean names) { this.name = name; this.bytes = bytes; this.modified = modified; this.names = names; }
    }

    private static volatile Regions regions;
    private static volatile BRouterRouter router;
    private static final Object lock = new Object();

    /** Where the routing tiles are kept. Made when missing. */
    static File segmentDir(Context c) {
        Context app = c.getApplicationContext();
        File dir = new File(app.getFilesDir(), "osm");
        if (Build.VERSION.SDK_INT >= 30) {
            File ext = null;
            try { ext = app.getExternalFilesDir("osm"); } catch (RuntimeException ignored) {}
            if (ext != null) dir = ext;
        }
        if (!dir.isDirectory() && !dir.mkdirs()) Log.w(TAG, "map folder could not be made");
        if (!moveLooked) moveIn(app, dir);
        return dir;
    }

    private static volatile boolean moveLooked;
    /** Open when the one-time move is over (or was never needed). */
    private static final java.util.concurrent.CountDownLatch moveDone = new java.util.concurrent.CountDownLatch(1);
    /** Tiles the move is still bringing in: on the phone already, as far as a download is concerned. */
    private static final Set<String> arriving = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Wait for the one-time move of old tiles (after an update of the app or of Android), so a route is not computed
     * with tiles "missing" that are a moment away. Returns at once when there is none. Worker threads only.
     */
    static void awaitMoveIn(Context c) {
        segmentDir(c);
        try { moveDone.await(10, java.util.concurrent.TimeUnit.MINUTES); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Complete tiles on the phone plus those the one-time move is bringing in: what a download need not fetch. */
    static Set<String> installedOrArriving(Context c) {
        Set<String> out = installedNames(c);
        out.addAll(arriving);
        return out;
    }

    /**
     * Android 8 to 10, once: tiles an earlier version kept in the external folder come into the private one.
     * From Android 11 on: tiles from before the phone was updated come out of the private folder into the external one.
     * On a thread of its own (copying takes a while); a tile shows up on the screens when it has arrived.
     * Tried again at the next start of the app when the storage was away or a copy failed.
     */
    private static void moveIn(Context app, File inner) {
        synchronized (lock) {
            if (moveLooked) return;
            moveLooked = true;
        }
        final File old;
        final List<File> todo = new ArrayList<>();
        try {
            boolean in = Build.VERSION.SDK_INT < 30;
            if (in && Config.p(app).getBoolean(MOVED_IN, false)) { moveDone.countDown(); return; }
            File base = in ? app.getExternalFilesDir(null) : app.getFilesDir();
            if (base == null) { moveDone.countDown(); return; }       // storage not there now: next time
            old = new File(base, "osm");
            // listed here and now, so whoever asks next already knows which tiles are on their way
            File[] files = old.isDirectory() ? old.listFiles() : null;
            if (files != null) for (File f : files) {
                todo.add(f);
                String tile = tileOf(f);
                if (tile != null && f.getName().endsWith(Rd5.SUFFIX)) arriving.add(tile);
            }
            // nothing left from before Android 11 (or the external folder is away, and the private one is in use)
            if (!in && (todo.isEmpty() || old.equals(inner))) { arriving.clear(); moveDone.countDown(); return; }
        } catch (RuntimeException e) {
            arriving.clear();
            moveDone.countDown();
            return;
        }
        Thread t = new Thread(() -> {
            try {
                File[] stale = inner.listFiles();
                if (stale != null) for (File f : stale) if (f.getName().endsWith(MOVING)) f.delete();
                boolean all = true;
                int moved = 0;
                for (File f : todo) {
                    String n = f.getName(), tile = tileOf(f);
                    if (tile == null) { f.delete(); continue; }   // half-downloaded files and anything else
                    File dest = new File(inner, n);
                    if (dest.exists() || MapDownloader.moveIfAbsent(f, dest) || copy(f, new File(inner, n + MOVING), dest)) { f.delete(); moved++; }
                    else all = false;
                    if (n.endsWith(Rd5.SUFFIX)) arriving.remove(tile);
                }
                if (all) {
                    old.delete();
                    Config.p(app).edit().putBoolean(MOVED_IN, true).apply();
                }
                if (moved > 0) Log.i(TAG, "map files moved to the folder now in use: " + moved);
            } catch (RuntimeException e) {
                Log.w(TAG, "moving map files: " + e.getClass().getSimpleName());
            } finally {
                arriving.clear();
                moveDone.countDown();
            }
        }, "hodegos-maps-move");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        try { t.start(); }
        catch (RuntimeException | Error e) { arriving.clear(); moveDone.countDown(); }
    }

    /** The tile a complete file in the old folder belongs to, or null for anything else. */
    private static String tileOf(File f) {
        String tile = Downloads.tileOfFile(f.getName());
        return tile != null && f.isFile() && f.length() > 0 ? tile : null;
    }

    /** Copy through a temporary name, so a half-copied file is never taken for a tile. False (and nothing left behind) when it failed. */
    private static boolean copy(File from, File tmp, File to) {
        try {
            if (from.length() + Downloads.SPARE_BYTES > new StatFs(tmp.getParentFile().getPath()).getAvailableBytes()) return false;
            try (InputStream in = new java.io.FileInputStream(from); FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                out.getFD().sync();
            }
            tmp.setLastModified(from.lastModified());
            // under the downloader's lock: a download that put the same tile in place meanwhile keeps its (newer) file
            if (tmp.length() == from.length()) {
                if (MapDownloader.moveIfAbsent(tmp, to)) return true;
                if (to.exists()) { tmp.delete(); return true; }
            }
        } catch (java.io.IOException | RuntimeException e) {
            // no room, or the storage went away
        }
        tmp.delete();
        return false;
    }

    static File profileDir(Context c) { return new File(c.getApplicationContext().getFilesDir(), "routing"); }

    private static int versionCode(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionCode; }
        catch (Exception e) { return 0; }
    }

    static String versionName(Context c) {
        try { return String.valueOf(c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName); }
        catch (Exception e) { return "0"; }
    }

    private static byte[] asset(Context c, String name) throws java.io.IOException {
        try (InputStream in = c.getAssets().open("routing/" + name)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            return o.toByteArray();
        }
    }

    /**
     * The profile file, with lookups.dat next to it, copied out of the assets when they are not there yet or
     * the app was updated since. Null when that failed (no room left on the phone). Call from a worker thread.
     */
    static File profile(Context c) {
        synchronized (lock) {
            File dir = profileDir(c), brf = new File(dir, PROFILE), lookups = new File(dir, LOOKUPS);
            SharedPreferences p = Config.p(c);
            int version = versionCode(c);
            if (brf.isFile() && lookups.isFile() && brf.length() > 0 && lookups.length() > 0 && p.getInt(COPIED_FOR, -1) == version) return brf;
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) return null;
                for (String name : new String[] {PROFILE, LOOKUPS}) {
                    File tmp = new File(dir, name + ".tmp");
                    try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(asset(c, name)); }
                    if (!tmp.renameTo(new File(dir, name))) return null;
                }
                p.edit().putInt(COPIED_FOR, version).apply();
                return brf;
            } catch (java.io.IOException | RuntimeException e) {
                Log.w(TAG, "routing files: " + e.getClass().getSimpleName());
                return null;
            }
        }
    }

    /** The one router of the app (the engine computes one route at a time). Null when the profile could not be copied. Worker thread. */
    static BRouterRouter router(Context c) {
        awaitMoveIn(c);         // tiles an update is still moving in are not "missing"
        BRouterRouter r = router;
        if (r != null && profile(c) != null) return r;
        File brf = profile(c);
        if (brf == null) return null;
        synchronized (lock) {
            if (router == null) {
                BRouterRouter n = new BRouterRouter(segmentDir(c), brf);
                // street names: "<tile>.names" next to the tiles; looked for again at every route, so a file
                // that was just downloaded or put there by hand is used without a restart
                n.names = new NamePacks(segmentDir(c));
                Regions cat = regions(c);
                if (cat != null) n.existingTiles = Downloads.minus(cat.tileNames(), new java.util.HashSet<>(PackSource.notShipped(c, cat)));
                // so a missing-neighbour check never names a tile that is open sea, or one this version cannot
                // deliver: the way round is then the route, not "download the map" for a map nobody can download
                // the engine's budget for map data: a part of what Android gives one app
                try {
                    android.app.ActivityManager am = (android.app.ActivityManager) c.getApplicationContext().getSystemService(Context.ACTIVITY_SERVICE);
                    if (am != null) n.memoryClassMb = Math.max(32, Math.min(128, am.getMemoryClass() / 2));
                } catch (RuntimeException ignored) {}
                router = n;
            }
            return router;
        }
    }

    /** The router if one was made already, else null. Any thread; never touches the files. */
    static BRouterRouter routerIfReady() { return router; }

    /** The download catalogue from the assets (parsed once). Null when the assets cannot be read. */
    static Regions regions(Context c) {
        Regions r = regions;
        if (r != null) return r;
        synchronized (lock) {
            if (regions == null) {
                try {
                    regions = Regions.parse(new String(asset(c, "regions.json"), StandardCharsets.UTF_8), new String(asset(c, "tiles.json"), StandardCharsets.UTF_8));
                } catch (java.io.IOException | RuntimeException e) {
                    Log.w(TAG, "map catalogue: " + e.getClass().getSimpleName());
                }
            }
            return regions;
        }
    }

    // ---------------------------------------------------------------- tiles on the phone

    /** Complete tiles on the phone, by name. */
    static List<Tile> installed(Context c) {
        List<Tile> out = new ArrayList<>();
        File[] files = segmentDir(c).listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(Rd5.SUFFIX) || f.length() == 0) continue;
            String tile = n.substring(0, n.length() - Rd5.SUFFIX.length());
            if (Rd5.southWest(tile) == null) continue;
            long names = 0;
            try { names = new File(f.getParentFile(), Names.fileName(tile)).length(); } catch (RuntimeException ignored) {}
            out.add(new Tile(tile, f.length() + names, f.lastModified(), names > 0));
        }
        Collections.sort(out, (a, b) -> a.name.compareTo(b.name));
        return out;
    }

    static Set<String> installedNames(Context c) {
        Set<String> out = new LinkedHashSet<>();
        for (Tile t : installed(c)) out.add(t.name);
        return out;
    }

    /** Tiles with a half-downloaded file. */
    static Set<String> partial(Context c) {
        Set<String> out = new LinkedHashSet<>();
        File[] files = segmentDir(c).listFiles();
        String end = Rd5.SUFFIX + Downloads.PART;
        if (files != null) for (File f : files) {
            String n = f.getName();
            if (!f.isFile() || !n.endsWith(end) || f.length() == 0) continue;
            String tile = n.substring(0, n.length() - end.length());
            if (Rd5.southWest(tile) != null) out.add(tile);
        }
        return out;
    }

    static long installedBytes(Context c) {
        long sum = 0;
        for (Tile t : installed(c)) sum += t.bytes;
        return sum;
    }

    static File tileFile(Context c, String tile) { return new File(segmentDir(c), Rd5.fileName(tile)); }

    static File partFile(Context c, String tile) { return new File(segmentDir(c), Downloads.partName(tile)); }

    /** The street-names file of a tile ("E5_N45.names", next to the tile), and its half-downloaded form. */
    static File namesFile(Context c, String tile) { return new File(segmentDir(c), Names.fileName(tile)); }

    /** The folder of the main roads kept for wide maps (made again when missing), and a tile's file in it. */
    static File overviewDir(Context c) { return new File(c.getApplicationContext().getCacheDir(), "overview"); }

    private static File overviewFile(Context c, String tile) { return NamePacks.overviewFile(overviewDir(c), tile); }

    static File namesPartFile(Context c, String tile) { return new File(segmentDir(c), Downloads.namesPartName(tile)); }

    /** Half-downloaded street-names files nobody is working on (call when no download runs): deleted. */
    static void sweepNamesParts(Context c) {
        File[] files = segmentDir(c).listFiles();
        String end = Names.SUFFIX + Downloads.PART;
        if (files != null) for (File f : files) if (f.isFile() && f.getName().endsWith(end)) f.delete();
    }

    /** Delete tiles (and any half-downloaded file of theirs). Names that are not tiles are ignored. */
    static void delete(Context c, Collection<String> tiles) {
        for (String t : tiles) {
            if (t == null || Rd5.southWest(t) == null) continue;
            try {
                tileFile(c, t).delete();
                partFile(c, t).delete();
                namesFile(c, t).delete();       // a tile's street names go with it
                namesPartFile(c, t).delete();
                overviewFile(c, t).delete();    // and what was made from them for the wide map (up to 11 MB)
                MapDownloader.forgetTag(c, t);
            } catch (RuntimeException ignored) {}
        }
    }

    /** Room left where the tiles are kept, in bytes; Long.MAX_VALUE when the phone does not say. */
    static long freeBytes(Context c) {
        try { return new StatFs(segmentDir(c).getPath()).getAvailableBytes(); }
        catch (RuntimeException e) { return Long.MAX_VALUE; }
    }

    // ---------------------------------------------------------------- what the user chose

    static ChosenMaps chosen(Context c) { return ChosenMaps.parse(Config.p(c).getString(CHOSEN, "")); }

    static void saveChosen(Context c, ChosenMaps m) { Config.p(c).edit().putString(CHOSEN, m.toJson()).apply(); }
}
