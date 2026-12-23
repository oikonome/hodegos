package dev.hodegos;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.PowerManager;
import android.util.Log;
import dev.hodegos.proto.Policy;
import dev.hodegos.route.BRouterRouter;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.Rd5;
import dev.hodegos.route.Regions;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fetches routing tiles and their street names from the store's map packs: a queue worked by ONE thread, one
 * pack at a time. A file is copied into "&lt;tile&gt;.rd5.part", which gets its real name only when it is
 * complete and passes the engine's header check. What a failure means and how often a failed fetch is tried
 * again is decided in {@link Downloads} (plain Java, self-tested); this class does the I/O. A build without
 * packs fetches nothing: its user adds map files on the "Offline maps" screen.
 *
 * The queue is kept in the settings, so a download cut short by a reboot or by Android ending the app goes on
 * when the "Offline maps" screen is opened again. One that stopped for a reason (a damaged file, no room, the
 * store refused) keeps the reason in the settings too and waits for "Resume". While it runs,
 * {@link MapDownloadService} keeps the app alive and shows the progress with a Cancel button. Without a
 * network (or without Wi-Fi when "Wi-Fi only" is on) it waits and goes on by itself when the network is back;
 * a pack on its way over mobile data is cancelled when "Wi-Fi only" is switched on or the Wi-Fi goes away.
 *
 * Cancel and a new download right after it: every cancel raises {@link #generation}; the worker compares the
 * number it began a file with and drops out of that file when it changed. The part files of what a cancel
 * dropped are named in {@link #dropped} and deleted by whoever holds the lock next (the worker, or the cancel
 * itself when no worker lives), except those queued again meanwhile.
 *
 * A wait before the next try after a failure is kept in the settings as a "not before" time: a run of the app
 * that begins during it waits the rest before it tries.
 *
 * The log says how many files and why a download stopped, never which files: their names say where the user rides.
 */
final class MapDownloader {
    private MapDownloader() {}

    private static final String TAG = DashService.TAG;
    private static final String QUEUE = "dl_queue", UPDATE = "dl_update", WIFI_ONLY = "dl_wifi_only", TAG_PREFIX = "dl_tag_", SIZE_PREFIX = "dl_size_",
            STOP_REASON = "dl_stop", BAD = "dl_bad", ABSENT = "dl_absent", NAMES_KEY = ".names",
            NOT_BEFORE = "dl_not_before", NOT_BEFORE_MSG = "dl_not_before_msg", PACKS = "dl_packs";
    static final int IDLE = 0, RUNNING = 1, WAITING = 2, STOPPED = 3;
    static final String MSG_VERSION = "These maps need a newer Hodegos.", MSG_WIFI = Downloads.MSG_WIFI;
    /**
     * The wake lock lets itself go after this long; while a file is read it is taken again every
     * {@link #REWAKE_MS}. It does not count references, so taking it again drops the old timer and starts a
     * new one (PowerManager.WakeLock.acquire(long): "removeCallbacks(mReleaser)" for a lock that is not counted).
     */
    private static final long WAKE_MS = 10 * 60_000L, REWAKE_MS = 60_000L;

    /** What the screen and the notification show. Immutable. */
    static final class Status {
        final int state;
        /** Why it waits or stopped; "" while running or idle. */
        final String message;
        final int filesDone, filesTotal;
        final long bytesDone, bytesTotal;

        Status(int state, String message, int filesDone, int filesTotal, long bytesDone, long bytesTotal) {
            this.state = state; this.message = message; this.filesDone = filesDone; this.filesTotal = filesTotal;
            this.bytesDone = bytesDone; this.bytesTotal = bytesTotal;
        }

        boolean active() { return state == RUNNING || state == WAITING; }

        /** "2 of 5, 34 MB of 99 MB" */
        String progress() { return Downloads.progress(filesDone, filesTotal, bytesDone, bytesTotal); }
    }

    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    // all guarded by LOCK
    private static List<String> queue;
    private static Set<String> updates;
    /** Tiles a cancel took out of the queue whose part files are still to be deleted. */
    private static final Set<String> dropped = new HashSet<>();
    private static Thread worker;
    /** Raised by every cancel: a file begun under an older number is abandoned. */
    private static int generation;
    /**
     * Packs this worker has fetched, copied and given back: a tile such a pack was asked for but did not hold
     * is not a reason to fetch the pack again. Only the worker thread uses it.
     */
    private static final Downloads.Fetched emptied = new Downloads.Fetched();
    /** Queued tiles whose sizes are counted with the pack they arrive in (see {@link Downloads#arriveWith}). Guarded by LOCK. */
    private static final Set<String> together = new HashSet<>();
    /** A pack is being fetched from the store right now. */
    private static boolean fetching;
    /** The pack being fetched is cancelled because it runs over a metered network with "Wi-Fi only" on. */
    private static boolean pauseForWifi;
    /** Android ended the service's time (see {@link #systemStop}): the worker stops with this reason. Null otherwise. */
    private static volatile String halt;
    /** The store gives the pack in turn only over Wi-Fi: the gate waits for an unmetered network, whatever the user's own setting. */
    private static boolean packWifi;
    private static int state = IDLE, filesDone;
    private static String message = "";
    /** Something to say once on the screen although the download went on (a map that is not offered). */
    private static String notice;
    private static long doneBytes, curBytes, curTotal;
    private static volatile long lastTold;
    /** Raised (under LOCK) by every change of the network or of "Wi-Fi only": a worker that looked before it does not sleep on. */
    private static int netSeq;

    static void addListener(Runnable r) { listeners.addIfAbsent(r); }

    static void removeListener(Runnable r) { listeners.remove(r); }

    private static void tell() {
        lastTold = android.os.SystemClock.elapsedRealtime();
        for (Runnable r : listeners) {
            try { r.run(); } catch (RuntimeException e) { Log.w(TAG, "map download listener: " + e.getClass().getSimpleName()); }
        }
    }

    // ---------------------------------------------------------------- settings

    static boolean wifiOnly(Context c) { return Config.p(c).getBoolean(WIFI_ONLY, true); }

    static void setWifiOnly(Context c, boolean on) {
        Config.p(c).edit().putBoolean(WIFI_ONLY, on).apply();
        boolean cut = Downloads.waitsForWifi(metered(c), on);
        synchronized (LOCK) {
            // a pack on its way over mobile data stops here; the worker then waits for Wi-Fi
            if (cut && fetching) pauseForWifi = true;
            netSeq++;
            LOCK.notifyAll();       // a download waiting for Wi-Fi looks again
        }
    }

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) for (String t : s.split(",")) if (Rd5.southWest(t) != null && !out.contains(t)) out.add(t);
        return out;
    }

    /** Call with LOCK held. */
    private static void load(Context c) {
        if (queue != null) return;
        SharedPreferences p = Config.p(c);
        queue = split(p.getString(QUEUE, ""));
        updates = new HashSet<>(split(p.getString(UPDATE, "")));
    }

    /** Call with LOCK held. */
    private static void save(Context c) {
        Config.p(c).edit().putString(QUEUE, String.join(",", queue)).putString(UPDATE, String.join(",", updates)).apply();
    }

    /** What was kept to continue a part file. Names that are not tiles never become a settings key. */
    static void forgetTag(Context c, String tile) {
        if (tile == null || Rd5.southWest(tile) == null) return;
        Config.p(c).edit().remove(TAG_PREFIX + tile).remove(SIZE_PREFIX + tile)
                .remove(TAG_PREFIX + tile + NAMES_KEY).remove(SIZE_PREFIX + tile + NAMES_KEY).apply();
    }

    /** One file of a tile to fetch: the tile itself, or its street-names pack. */
    private static final class Target {
        final String tile, key, url;
        final File dest, part;
        /** The size the catalogue gives; 0 = not known. */
        final long expected;
        final boolean names;
        Target(String tile, String key, String url, File dest, File part, long expected, boolean names) {
            this.tile = tile; this.key = key; this.url = url; this.dest = dest; this.part = part; this.expected = expected; this.names = names;
        }
    }

    /** Forget what was kept to continue one file. */
    private static void forget(Context c, Target t) {
        if (t.names) Config.p(c).edit().remove(TAG_PREFIX + t.key).remove(SIZE_PREFIX + t.key).apply();
        else forgetTag(c, t.tile);
    }

    private static String listed(Context c) {
        Regions r = RoutingFiles.regions(c);
        return r == null ? "" : r.listed;
    }

    private static long today() { return System.currentTimeMillis() / 86_400_000L; }

    /**
     * Tiles that are not in this version's packs, for as long as it is installed, and tiles a pack turned out not
     * to have: those are not asked for again for a while (see {@link Downloads#absent}).
     */
    static Set<String> absent(Context c) {
        Set<String> out = new HashSet<>(PackSource.notShipped(c, RoutingFiles.regions(c)));
        try { out.addAll(Downloads.absent(Config.p(c).getString(ABSENT, ""), listed(c), today())); } catch (RuntimeException ignored) {}
        return out;
    }

    // ---------------------------------------------------------------- for the screens

    static Status status(Context c) {
        synchronized (LOCK) {
            load(c);
            Regions r = RoutingFiles.regions(c);
            List<String> more = Downloads.minus(queue, together);
            boolean current = curTotal > 0 && state == RUNNING && !queue.isEmpty();
            if (current) more.remove(queue.get(0));
            long rest = (current ? curTotal : 0) + toCome(c, r, more);
            int st = state;
            String msg = message;
            if (state == IDLE && !queue.isEmpty()) {
                // left over from an earlier run of the app: cut short (no reason kept), or stopped with one
                st = STOPPED;
                msg = storedReason(c);
            }
            return new Status(st, msg, filesDone, filesDone + queue.size(), doneBytes + curBytes, doneBytes + rest);
        }
    }

    /** Bytes still to come for these queued tiles (see {@link Downloads#toCome}). Call with LOCK held. */
    private static long toCome(Context c, Regions r, List<String> tiles) {
        long made = PackSource.date(c);
        return Downloads.toCome(tiles, t -> !Downloads.upToDate(updates.contains(t), made, fileDate(RoutingFiles.tileFile(c, t)), PackSource.namesBytes(t) > 0,
                fileDate(RoutingFiles.namesFile(c, t)), false), PackSource::packOf, PackSource::tilesOf, t -> PackSource.mapBytes(r, t));
    }

    private static String storedReason(Context c) {
        try { return Config.p(c).getString(STOP_REASON, ""); } catch (RuntimeException e) { return ""; }
    }

    /** Files still to fetch (also after the app was restarted). */
    static int pending(Context c) {
        synchronized (LOCK) { load(c); return queue.size(); }
    }

    /** Something to show once ("A map is not offered for download."), or null. */
    static String takeNotice() {
        synchronized (LOCK) { String n = notice; notice = null; return n; }
    }

    /**
     * Add tiles to the queue and start. update = fetch them again although they are on the phone (one
     * that already has the date of this version's maps is left as it is). Returns how many files were added.
     */
    static int enqueue(Context context, Collection<String> tiles, boolean update) {
        Context c = context.getApplicationContext();
        int added;
        Set<String> absent = absent(c);
        synchronized (LOCK) {
            load(c);
            List<String> more = Downloads.order(Downloads.minus(tiles, absent), RoutingFiles.installedOrArriving(c), RoutingFiles.partial(c), update);
            int before = queue.size();
            queue = Downloads.merge(queue, more);
            if (update) updates.addAll(more);
            added = queue.size() - before;
            save(c);
        }
        if (pending(c) > 0) start(c);
        else tell();
        return added;
    }

    /**
     * When the screen opens: go on with a queue an earlier run of the app left, if it was only cut short, or one
     * the store did not go on with while the app was in the background. One that stopped for another reason waits
     * for "Resume", and so does any when the connection is metered and "Wi-Fi only" is off (the user is not asked here, so nothing is spent). True when it started.
     */
    static boolean resumeInterrupted(Context context) {
        Context c = context.getApplicationContext();
        boolean metered = metered(c), wifiOnly = wifiOnly(c);
        synchronized (LOCK) {
            load(c);
            if (worker == null) sweepPacks(c);
            if (worker != null || queue.isEmpty() || state != IDLE && !(state == STOPPED && Downloads.MSG_STORE_OPEN.equals(message))) return false;
            if (!Downloads.autoResume(storedReason(c), metered, wifiOnly)) return false;
        }
        start(c);
        return true;
    }

    /** Go on with what is queued (after a stop, an error, or a restart of the app). Forgets why it stopped. */
    static void start(Context context) {
        Context c = context.getApplicationContext();
        synchronized (LOCK) {
            load(c);
            if (queue.isEmpty()) return;
            Config.p(c).edit().remove(STOP_REASON).apply();
            if (state != RUNNING && state != WAITING) { filesDone = 0; doneBytes = 0; state = RUNNING; message = ""; }
            if (worker == null) {
                worker = new Thread(() -> run(c), "hodegos-maps");
                worker.setDaemon(true);
                worker.start();
            }
            // a worker that lives goes on by itself: its waits before a next try are not cut short by this
        }
        try { c.startService(new Intent(c, MapDownloadService.class)); }
        catch (RuntimeException e) { Log.i(TAG, "map download without its notification: " + e.getClass().getSimpleName()); }
        tell();
    }

    /**
     * Android ended the download service's time in the foreground: the worker stops at once and keeps the queue,
     * with this reason on the screen until "Resume".
     */
    static void systemStop(String reason) {
        synchronized (LOCK) {
            if (worker == null) return;
            halt = reason;
            netSeq++;
            LOCK.notifyAll();
        }
    }

    /** Stop and forget the queue; half-downloaded files of what was queued are deleted. */
    static void cancel(Context context) {
        Context c = context.getApplicationContext();
        boolean had;
        synchronized (LOCK) {
            load(c);
            had = !queue.isEmpty() || worker != null;
            generation++;
            dropped.addAll(queue);
            queue.clear();
            updates.clear();
            together.clear();
            save(c);
            Config.p(c).edit().remove(STOP_REASON).remove(BAD).remove(NOT_BEFORE).remove(NOT_BEFORE_MSG).apply();
            state = IDLE;
            message = "";
            filesDone = 0;
            doneBytes = curBytes = curTotal = 0;
            // a worker that lives deletes the part files when it has let go of the one it writes
            if (worker == null) { sweep(c); sweepPacks(c); }
            LOCK.notifyAll();
        }
        if (had) DashService.logLine("map download: cancelled");
        tell();
    }

    /** Delete the part files of what a cancel dropped, except tiles queued again since. Call with LOCK held. */
    private static void sweep(Context c) {
        if (dropped.isEmpty()) return;
        for (String t : Downloads.toSweep(dropped, queue)) {
            try { RoutingFiles.partFile(c, t).delete(); RoutingFiles.namesPartFile(c, t).delete(); } catch (RuntimeException ignored) {}
            forgetTag(c, t);
        }
        dropped.clear();
    }

    /** Remember that a pack was asked of the store, or that it was given back. */
    private static void notePack(Context c, String pack, boolean there) {
        synchronized (LOCK) {
            SharedPreferences p = Config.p(c);
            p.edit().putString(PACKS, Downloads.packsNote(p.getString(PACKS, ""), pack, there)).apply();
        }
    }

    /**
     * Give back the store's copy of packs that no queued tile needs: left when the app was ended before it did so
     * itself. Call with LOCK held, on the worker between two tiles or when there is no worker.
     */
    private static void sweepPacks(Context c) {
        String stored = Config.p(c).getString(PACKS, "");
        PackSource packs = stored.isEmpty() ? null : PackSource.get(c);
        if (packs == null) return;
        Set<String> needed = new HashSet<>();
        for (String t : queue) needed.add(PackSource.packOf(t));
        for (String pack : Downloads.packsLeft(stored, needed)) {
            packs.remove(c, pack);
            notePack(c, pack, false);
        }
    }

    /** Files that were just deleted are not fetched again by a queue that is waiting for "Resume". Not while a download runs. */
    static void dequeue(Context context, Collection<String> tiles) {
        Context c = context.getApplicationContext();
        synchronized (LOCK) {
            load(c);
            if (worker != null || tiles == null) return;
            Set<String> drop = Downloads.dropWith(queue, tiles, RoutingFiles.chosen(c).needed(), PackSource::packOf);
            if (queue.removeAll(drop) | updates.removeAll(drop)) save(c);
            sweepPacks(c);
            if (queue.isEmpty()) {
                state = IDLE;
                message = "";
                Config.p(c).edit().remove(STOP_REASON).remove(BAD).remove(NOT_BEFORE).remove(NOT_BEFORE_MSG).apply();
            }
        }
        tell();
    }

    // ---------------------------------------------------------------- network

    private static boolean networkUp(ConnectivityManager cm) {
        try {
            if (cm == null) return true;
            Network n = cm.getActiveNetwork();
            NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException e) {
            return true;        // cannot tell: let the request find out
        }
    }

    static boolean metered(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getApplicationContext().getSystemService(Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.isActiveNetworkMetered();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- the worker

    private static final class Stop extends Exception {
        private static final long serialVersionUID = 1L;
        final Downloads.Verdict verdict;
        Stop(Downloads.Verdict v) { super(v.message); verdict = v; }
    }

    /** The file was cancelled while it was fetched. */
    private static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;
        Cancelled() { super("cancelled"); }
    }

    /** What the screens show, unless a cancel came since the worker began this file. */
    private static void set(int gen, int st, String msg) {
        synchronized (LOCK) {
            if (generation != gen) return;
            state = st;
            message = msg == null ? "" : msg;
        }
        tell();
    }

    private static boolean stale(int gen) { synchronized (LOCK) { return generation != gen; } }

    private static void run(Context c) {
        ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            private void wake() { synchronized (LOCK) { netSeq++; LOCK.notifyAll(); } }
            @Override public void onAvailable(Network n) { wake(); }
            @Override public void onLost(Network n) { wake(); }
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) {
                // the phone moved to mobile data in the middle of a pack and the user wants Wi-Fi only: cancel it
                boolean metered = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                if (Downloads.waitsForWifi(metered, wifiOnly(c))) {
                    synchronized (LOCK) { if (fetching) pauseForWifi = true; }
                }
                wake();
            }
        };
        boolean registered = false;
        try {
            if (cm != null) { cm.registerDefaultNetworkCallback(cb); registered = true; }
        } catch (RuntimeException e) {
            Log.i(TAG, "map download: no network callback (" + e.getClass().getSimpleName() + ")");
        }
        PowerManager.WakeLock wake = null;
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            if (pm != null) { wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:maps"); wake.setReferenceCounted(false); }
        } catch (RuntimeException ignored) {}
        int n;
        synchronized (LOCK) { n = queue.size(); }
        DashService.logLine("map download: started (" + n + (n == 1 ? " file)" : " files)"));
        String ended = "";
        int endedGen = -1, failures = 0, lastGen = -1;
        String lastTile = null;
        boolean crashed = true;
        try {
            while (true) {
                String tile;
                boolean update;
                int gen, seq;
                synchronized (LOCK) {
                    sweep(c);
                    sweepPacks(c);
                    if (queue.isEmpty()) break;
                    if (halt != null) { ended = halt; endedGen = generation; break; }
                    gen = generation;
                    seq = netSeq;       // before the gates look: a network that comes back after this is not slept through
                    tile = queue.get(0);
                    update = updates.contains(tile);
                }
                if (gen != lastGen || !tile.equals(lastTile)) { failures = 0; lastGen = gen; lastTile = tile; }
                // the wait after a failed try, also one an earlier run of the app did not live to finish: no
                // new try before its time, whoever started this (the screen opening, "Resume")
                if (waitNotBefore(c, gen)) continue;
                // the gates: a network, and Wi-Fi when the user wants only that. Waiting holds no wake lock.
                boolean up = networkUp(cm), meter = metered(c), storeWaits;
                synchronized (LOCK) { if (!meter) packWifi = false; storeWaits = packWifi; }
                String waits = Downloads.waitsFor(up, Downloads.waitsForWifi(meter, wifiOnly(c)), storeWaits);
                if (waits != null) {
                    release(wake);
                    set(gen, WAITING, waits);
                    synchronized (LOCK) { if (generation == gen && netSeq == seq) LOCK.wait(registered ? 60_000 : 10_000); }
                    continue;
                }
                hold(wake);
                set(gen, RUNNING, "");
                Downloads.Verdict v = null;
                try {
                    PackSource packs = PackSource.get(c);
                    // maps come from the store's packs only: a build without them fetches nothing from anybody's
                    // server (the user adds their own files on the Offline maps screen)
                    if (packs != null) fetchFromPack(c, packs, tile, update, gen, wake);
                    else throw new Stop(Downloads.local(Downloads.Action.STOP, 0, "This build does not download maps."));
                } catch (Stop s) {
                    v = s.verdict;
                } catch (Cancelled e) {
                    continue;
                } catch (IOException e) {
                    boolean wifi;
                    synchronized (LOCK) { wifi = pauseForWifi; pauseForWifi = false; }
                    if (stale(gen)) continue;
                    v = wifi ? Downloads.local(Downloads.Action.PAUSE, 0, MSG_WIFI)
                            : e instanceof PackSource.StoreError ? Downloads.onStoreError(((PackSource.StoreError) e).code, e.getMessage(), networkUp(cm), App.screenVisible(), failures)
                            : full(c, e) ? Downloads.local(Downloads.Action.STOP, 0, Downloads.MSG_FULL) : Downloads.onIoError(networkUp(cm), failures);
                } catch (RuntimeException e) {
                    Log.w(TAG, "map download: " + e.getClass().getSimpleName());
                    v = Downloads.onIoError(true, failures);
                } finally {
                    synchronized (LOCK) { fetching = false; }
                }
                if (v == null || v.action == Downloads.Action.SKIP) {
                    // done (or in no pack): next file
                    synchronized (LOCK) {
                        if (queue.remove(tile) | updates.remove(tile)) save(c);
                        together.remove(tile);
                        if (v != null) {
                            together.clear();       // not counted with this tile: each counts for itself
                            // remembered, so "Download the rest" does not ask for it again and again
                            SharedPreferences p = Config.p(c);
                            p.edit().putString(ABSENT, Downloads.absentWith(p.getString(ABSENT, ""), listed(c), today(), tile)).apply();
                            if (v.message != null && !v.message.isEmpty()) notice = v.message;
                        }
                        if (generation == gen) {
                            if (v == null) { filesDone++; doneBytes += curBytes; }
                            curBytes = curTotal = 0;
                        }
                    }
                    tell();
                    continue;
                }
                if (stale(gen)) continue;       // the verdict is about a download that was cancelled since
                // a tile already in place (the verdict is about its names file) counts whole
                File whole = RoutingFiles.tileFile(c, tile);
                long partLength = RoutingFiles.partFile(c, tile).length(), got = partLength > 0 || !whole.isFile() ? partLength : whole.length();
                synchronized (LOCK) { if (generation == gen) { curBytes = got; curTotal = 0; together.clear(); } }
                if (v.action == Downloads.Action.PAUSE) continue;       // the gate above waits for the network
                if (v.action == Downloads.Action.STOP || failures >= Downloads.MAX_RETRIES) {      // or RETRY, but this file had its tries
                    ended = v.message;
                    endedGen = gen;
                    break;
                }
                failures++;
                // kept in the settings: if the app is ended during the wait, the next run waits the rest
                try {
                    Config.p(c).edit().putLong(NOT_BEFORE, System.currentTimeMillis() + v.waitMs).putString(NOT_BEFORE_MSG, v.message).apply();
                } catch (RuntimeException ignored) {}
                release(wake);
                waitNotBefore(c, gen);
            }
            crashed = false;
        } catch (InterruptedException e) {
            // nobody interrupts this thread; if something does, that is a stop, not a reason to begin again
        } catch (RuntimeException e) {
            Log.w(TAG, "map download ended: " + e.getClass().getSimpleName());
        } finally {
            release(wake);
            if (registered) try { cm.unregisterNetworkCallback(cb); } catch (RuntimeException ignored) {}
            boolean restart = false, stopped = false;
            synchronized (LOCK) {
                try { sweep(c); } catch (RuntimeException ignored) {}
                worker = null;
                fetching = false;
                emptied.clear();
                together.clear();
                halt = null;
                packWifi = false;
                pauseForWifi = false;
                curBytes = curTotal = 0;
                if (crashed) { ended = Downloads.MSG_FAILED; endedGen = generation; }      // something unexpected: no loop of restarts
                if (queue.isEmpty()) {
                    state = IDLE;
                    message = "";
                    filesDone = 0;
                    doneBytes = 0;
                    ended = "";
                    // nothing is queued and no worker lives (both under this lock): any part file still there
                    // is a leftover (a cancel the app did not live to clean up after)
                    try {
                        for (String t : RoutingFiles.partial(c)) { RoutingFiles.partFile(c, t).delete(); forgetTag(c, t); }
                        RoutingFiles.sweepNamesParts(c);
                    } catch (RuntimeException ignored) {}
                } else if (!ended.isEmpty() && endedGen == generation) {
                    state = STOPPED;
                    message = ended;
                    stopped = true;
                    // kept, so the next start of the app shows it and does not try again by itself
                    try { Config.p(c).edit().putString(STOP_REASON, ended).apply(); } catch (RuntimeException ignored) {}
                } else {
                    // files were queued (again) between the loop's last look and here
                    restart = true;
                }
            }
            if (stopped) DashService.logLine("map download stopped: " + ended);
            else if (!restart) DashService.logLine("map download: finished");
            tell();
            if (restart) start(c);
        }
    }

    /**
     * The whole of the wait before a next try kept in the settings, whatever wakes the lock meanwhile (a network
     * change, more files queued). Only a cancel ends it (and forgets it), or Android's end of the service's time (it is
     * kept then, for the next "Resume"). True when there was one.
     */
    private static boolean waitNotBefore(Context c, int gen) throws InterruptedException {
        SharedPreferences p = Config.p(c);
        long left = Policy.downloadWaitMs(p.getLong(NOT_BEFORE, 0), System.currentTimeMillis(), Downloads.MAX_RETRY_AFTER_MS);
        if (left <= 0) {
            if (p.contains(NOT_BEFORE)) p.edit().remove(NOT_BEFORE).remove(NOT_BEFORE_MSG).apply();
            return false;
        }
        String msg = p.getString(NOT_BEFORE_MSG, "");
        set(gen, WAITING, msg.isEmpty() ? Downloads.MSG_BUSY : msg);
        long until = android.os.SystemClock.elapsedRealtime() + left;
        boolean whole;
        synchronized (LOCK) {
            for (long l; generation == gen && halt == null && (l = until - android.os.SystemClock.elapsedRealtime()) > 0; ) LOCK.wait(l);
            whole = generation == gen && halt == null;
        }
        if (whole) p.edit().remove(NOT_BEFORE).remove(NOT_BEFORE_MSG).apply();
        return true;
    }

    /**
     * For {@link RoutingFiles}' one-time move of old tiles: give the file its place unless something is there.
     * Under the lock a download gives a tile its name with, so a tile downloaded meanwhile is never replaced by the old copy.
     */
    static boolean moveIfAbsent(File from, File to) {
        synchronized (LOCK) {
            try { return !to.exists() && from.renameTo(to); }
            catch (RuntimeException e) { return false; }
        }
    }

    private static void hold(PowerManager.WakeLock w) {
        try { if (w != null) w.acquire(WAKE_MS); } catch (RuntimeException ignored) {}
    }

    private static void release(PowerManager.WakeLock w) {
        try { if (w != null && w.isHeld()) w.release(); } catch (RuntimeException ignored) {}
    }

    /** Did this write fail because the phone is full? */
    static boolean full(Context c, IOException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("ENOSPC") || m.contains("No space") || RoutingFiles.freeBytes(c) < 1024 * 1024;
    }

    private static Stop full() { return new Stop(Downloads.local(Downloads.Action.STOP, 0, Downloads.MSG_FULL)); }

    /**
     * A tile from the store's add-on packs ({@link PackSource}): its pack is fetched, every tile of the pack
     * that is not on the phone yet (this one also when it is an update) is copied to where the maps live and
     * checked like a downloaded one, with its street names, and then the store's copy of the pack is removed,
     * so the maps are on the phone once. The other tiles of the pack came at no cost: the pack is one download.
     */
    private static void fetchFromPack(Context c, PackSource packs, String tile, boolean update, int gen, PowerManager.WakeLock wake)
            throws IOException, Stop, InterruptedException {
        // the maps carry the date they were made, not the day they were copied: "newer maps" is told by it
        final long made = PackSource.date(c);
        final String pack = PackSource.packOf(tile);
        // came with an earlier tile's pack; or, for an update, is already this version's map. A download cut short
        // between a map and its street names is not finished.
        if (Downloads.upToDate(update, made, fileDate(RoutingFiles.tileFile(c, tile)), PackSource.namesBytes(tile) > 0, fileDate(RoutingFiles.namesFile(c, tile)), emptied.has(pack, tile))) {
            synchronized (LOCK) {
                // counted as fetched, once: nothing here when it came with a pack, or a queued one still to fetch counts the pack whole
                if (generation == gen) curBytes = curTotal = together.contains(tile) ? 0
                        : Math.max(0, toCome(c, RoutingFiles.regions(c), queue) - toCome(c, RoutingFiles.regions(c), Downloads.minus(queue, java.util.Collections.singleton(tile))));
            }
            return;
        }
        if (pack == null) throw new Stop(Downloads.local(Downloads.Action.SKIP, 0, "A map is not offered for download."));
        Regions regions = RoutingFiles.regions(c);
        if (Downloads.notInPack(update, fileDate(RoutingFiles.tileFile(c, tile)), emptied.has(pack, tile))) throw new Stop(Downloads.local(Downloads.Action.SKIP, 0, ""));       // the pack came without this tile: nothing is there (sea)
        // looked at before every pack: a full phone would else fetch it again at every "Resume", only to fail at the copy
        Set<String> asked;
        synchronized (LOCK) { asked = new HashSet<>(queue); }
        long storeCopy = 0, fresh = 0, replaced = 0;
        for (String t : PackSource.tilesOf(pack)) {
            storeCopy += PackSource.mapBytes(regions, t);
            if (!RoutingFiles.tileFile(c, t).isFile()) fresh += Downloads.copied(update, false, asked.contains(t)) ? PackSource.mapBytes(regions, t) : 0;
            else if (update) replaced = Math.max(replaced, regions == null ? 0 : regions.tileBytes(t));
        }
        // up to 3 s: the store deletes the last pack's copy in the background, and it may still be there
        long need = Downloads.packRoom(packs.here(c, pack) ? 0 : storeCopy, fresh, replaced);
        for (int i = 0; !Downloads.fits(need, RoutingFiles.freeBytes(c)); i++) {
            if (stale(gen)) throw new Cancelled();
            if (i >= 10) throw full();
            Thread.sleep(300);
        }
        // the bar is the whole pack's: its other queued tiles come with it and are counted here, not again in their turn
        final long size = storeCopy;
        synchronized (LOCK) {
            if (generation == gen) {
                together.addAll(Downloads.arriveWith(queue, pack, PackSource::packOf));
                curTotal = size;
                curBytes = 0;
            }
        }
        File dir;
        synchronized (LOCK) { fetching = true; pauseForWifi = false; }
        final Downloads.Arrival arrival = new Downloads.Arrival();
        final boolean[] lost = new boolean[1];
        final ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
        // from here on the store may hold a copy: remembered, so it is given back also when the app is ended before that
        notePack(c, pack, true);
        try {
            dir = packs.fetch(c, pack, new PackSource.Progress() {
                @Override public void at(long done, long total) {
                    if (arrival.arrived(done, total)) hold(wake);      // a pack that stands still does not keep the phone awake
                    // leaving the last tenth for the copy
                    synchronized (LOCK) { if (generation == gen && total > 0) curBytes = (long) (size * 0.9 * done / total); }
                    if (android.os.SystemClock.elapsedRealtime() - lastTold > 500) tell();
                }
                @Override public boolean cancelled() {
                    lost[0] = arrival.lost(networkUp(cm), android.os.SystemClock.elapsedRealtime());
                    synchronized (LOCK) { return generation != gen || pauseForWifi || halt != null || lost[0]; }
                }
            });
            hold(wake);
        } catch (PackSource.NeedsWifi e) {
            if (stale(gen)) throw new Cancelled();
            // the store will not send it over this network although the phone calls it unmetered (or wants an
            // answer from the user): stopped with a reason, not asked for again and again
            if (!metered(c)) throw new Stop(Downloads.local(Downloads.Action.STOP, 0, "Google Play did not start this download. Open Google Play once, then tap Resume."));
            synchronized (LOCK) { packWifi = true; }
            throw new Stop(Downloads.local(Downloads.Action.PAUSE, 0, MSG_WIFI));
        } catch (IOException e) {
            if (stale(gen)) throw new Cancelled();
            String h = halt;
            if (h != null) throw new Stop(Downloads.local(Downloads.Action.STOP, 0, h));
            boolean wifi;
            synchronized (LOCK) { wifi = pauseForWifi; pauseForWifi = false; }
            if (wifi) throw new Stop(Downloads.local(Downloads.Action.PAUSE, 0, MSG_WIFI));     // the gate waits for Wi-Fi
            if (lost[0]) throw new Stop(Downloads.local(Downloads.Action.PAUSE, 0, Downloads.MSG_NO_NETWORK));     // the gate waits, without a wake lock
            if (e instanceof PackSource.StoreError) throw e;        // the worker knows how often it was tried
            throw new Stop(Downloads.local(Downloads.Action.STOP, 0, e.getMessage()));
        } finally {
            synchronized (LOCK) { fetching = false; }
        }
        File osm = new File(dir, "osm");
        boolean whole = false;
        try {
        for (String t : PackSource.tilesOf(pack)) {
            if (stale(gen)) throw new Cancelled();
            boolean wanted = t.equals(tile);
            File from = new File(osm, Rd5.fileName(t)), dest = RoutingFiles.tileFile(c, t);
            if (!from.isFile()) {
                // the rest of the pack is still copied: the SKIP for this tile is thrown after the loop
                emptied.tile(t, true);      // nothing to leave out
                continue;
            }
            // the queue as it is now: a map chosen while the pack was on its way is taken along
            boolean queued;
            synchronized (LOCK) { queued = wanted || queue.contains(t); }
            boolean copied = Downloads.copied(update, dest.isFile(), queued);
            emptied.tile(t, copied);
            if (!copied) continue;
            // an update also renews the other tiles of the pack that are older: the pack is here once, not once per tile
            if (!dest.isFile() || update && (wanted || made > 0 && dest.lastModified() < made)) {
                File part = RoutingFiles.partFile(c, t);
                copyFile(c, from, part);
                install(c, new Target(t, t, null, dest, part, 0, false), made > 0 ? made : from.lastModified(), gen);
            }
            File names = new File(osm, dev.hodegos.route.Names.fileName(t)), namesDest = RoutingFiles.namesFile(c, t);
            if (names.isFile() && (!namesDest.isFile() || update && (wanted || made > 0 && namesDest.lastModified() < made))) {
                File part = RoutingFiles.namesPartFile(c, t);
                copyFile(c, names, part);
                install(c, new Target(t, t + NAMES_KEY, null, namesDest, part, 0, true), made > 0 ? made : names.lastModified(), gen);
            }
        }
        whole = true;
        } finally {
            // also after a copy that failed or was cancelled: the store's copy is never left behind
            packs.remove(c, pack);
            notePack(c, pack, false);
            if (whole) emptied.pack(pack);
        }
        if (!RoutingFiles.tileFile(c, tile).isFile()) throw new Stop(Downloads.local(Downloads.Action.SKIP, 0, ""));
        synchronized (LOCK) { if (generation == gen) curBytes = size; }
    }

    /** Of these tiles, the ones an update has to fetch (see {@link Downloads#outdated}). */
    static List<String> outdated(Context c, Collection<String> tiles) {
        return Downloads.outdated(tiles, absent(c), PackSource.date(c), t -> fileDate(RoutingFiles.tileFile(c, t)),
                t -> PackSource.namesBytes(t) > 0, t -> fileDate(RoutingFiles.namesFile(c, t)));
    }

    /** When a file on the phone was made, -1 when it is not there. */
    private static long fileDate(File f) { return f.isFile() ? f.lastModified() : -1; }

    private static void copyFile(Context c, File from, File to) throws IOException {
        try (InputStream in = new java.io.FileInputStream(from); FileOutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            out.getFD().sync();
        } catch (IOException e) {
            // told apart before the half-made copy goes: it is what filled the phone
            boolean full = full(c, e);
            to.delete();
            throw full ? new IOException("No space left", e) : e;
        }
    }

    /**
     * A complete part file: is it a tile the engine can read? Then it gets its name, unless a cancel came
     * since this file was begun (after a cancel nothing new appears on the phone).
     */
    private static void install(Context c, Target t, long serverTime, int gen) throws IOException, Stop {
        final String tile = t.tile;
        final File part = t.part, dest = t.dest;
        if (t.names) {
            // a names pack: its header, tables and checksum must be right and it must be this tile's; one
            // that is not is dropped without a word (the map works without names)
            String bad = dev.hodegos.route.Names.check(part, tile);
            if (bad != null) {
                Log.w(TAG, "map download: a street-names file failed its check (" + bad + ")");
                part.delete();
                forget(c, t);
                return;
            }
            if (serverTime > 0) part.setLastModified(serverTime);
            synchronized (LOCK) {
                if (generation != gen) throw new Cancelled();
                if (!part.renameTo(dest)) {
                    if (!dest.delete() || !part.renameTo(dest)) throw new IOException("could not put the file in place");
                }
            }
            forget(c, t);
            return;
        }
        File lookups = new File(RoutingFiles.profileDir(c), RoutingFiles.LOOKUPS);
        if (RoutingFiles.profile(c) == null) lookups = null;
        String bad = BRouterRouter.checkTile(part, lookups);
        if (bad != null) {
            Log.w(TAG, "map download: a file failed its check (" + bad + ")");
            if (bad.contains("version")) {
                part.delete();
                forgetTag(c, tile);
                throw new Stop(Downloads.local(Downloads.Action.STOP, 0, MSG_VERSION));
            }
            throw damaged(c, tile, part);
        }
        if (serverTime > 0) part.setLastModified(serverTime);       // the date shown is the map's, and the next update compares it with the packs' date
        synchronized (LOCK) {
            if (generation != gen) throw new Cancelled();
            if (!part.renameTo(dest)) {
                if (!dest.delete() || !part.renameTo(dest)) throw new IOException("could not put the file in place");
            }
        }
        forgetTag(c, tile);
        Config.p(c).edit().remove(BAD).apply();
    }

    /**
     * A file that arrived damaged is deleted and fetched once more, then the download stops. The count is kept
     * in the settings: after that stop every "Resume" is one more try, also when the app was restarted between.
     */
    private static Stop damaged(Context c, String tile, File part) {
        part.delete();
        forgetTag(c, tile);
        SharedPreferences p = Config.p(c);
        int count = Downloads.badCount(p.getString(BAD, ""), tile) + 1;
        p.edit().putString(BAD, Downloads.badNote(tile, count)).apply();
        boolean again = count <= 1;
        return new Stop(Downloads.local(again ? Downloads.Action.RETRY : Downloads.Action.STOP, again ? 5000 : 0, Downloads.MSG_BAD));
    }
}
