package dev.hodegos;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import dev.hodegos.geo.Geo;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Policy;
import dev.hodegos.route.BRouterRouter;
import dev.hodegos.route.Fix;
import dev.hodegos.route.Guide;
import dev.hodegos.route.NavSession;
import dev.hodegos.route.Preview;
import dev.hodegos.route.Route;
import dev.hodegos.route.RouteException;
import dev.hodegos.route.RouteOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Navigation source: the offline router on OpenStreetMap data, fed by the phone's GPS. The counterpart of
 * {@link GoogleMapsSource}: it hands {@link NavState}s to {@link DashService#navUpdate}, and the Navigate
 * screen reads the same state through {@link #snapshot}.
 *
 * One navigation at a time, held here in memory and nowhere else: when Android ends the app, the ride is not
 * taken up again. While one is active this class listens to the GPS provider (1 s, on its own thread; no Google
 * Play services, and positions of the network provider are not used for guidance), keeps the processor awake,
 * and the dash service holds the foreground-service type "location" so positions keep coming with the phone
 * locked in a pocket. A navigation is always started from a visible screen, so the "while using the app"
 * permission covers it; navigation never asks for "all the time" (only the parked spot does). Routes are computed on one background thread.
 *
 * A navigation never runs on for nothing, and a stop on the way does not end it: it is PAUSED. The GPS thread
 * looks every few seconds. No position for a minute shows "Waiting for GPS" on the phone, for five minutes on
 * the dash too (through a tunnel the dash keeps its last instruction). No position for 20 minutes, or less
 * than 100 m of movement in 45 minutes, pauses it (60 minutes and 2 hours while the dash is connected: a
 * ferry, a jam), and so does leaving the app for two minutes with no dash service that keeps the
 * positions coming. Paused = no GPS listener, no wake lock, the dash's navigation screen closed; the destination and the options are kept, and
 * a notification "Navigation paused" has Resume and Stop. It goes on by itself when the dash connects, the
 * key is switched on or the scooter rides off, if it was paused less than 3 hours ago and more than 300 m from its destination and Android
 * hands out positions then without "all the time" (a screen is visible, or the dash service still holds the
 * "location" type it took on while one was, which it keeps while paused), with {@link #resume}, or from the
 * notification, which opens
 * the Navigate screen. One that still runs when the key goes on after five minutes parked at the destination is
 * paused then, and waits for Resume. After 12 hours a paused navigation is forgotten, or sooner when Android ends the
 * app: the dash service stays only while the pause can end by itself, and the pause is kept in memory only. Quit and Stop end it, paused or not.
 *
 * The watch cannot stand still while a navigation is active: it takes the wake lock again itself every five
 * minutes, and behind it an alarm on the elapsed-time clock wakes the phone and runs it (see {@link Policy}).
 * The thresholds are elapsed time, so a late look still pauses. An active navigation therefore lasts two hours
 * at most without movement, a paused one twelve.
 *
 * The dash link never waits for any of this: states are handed over like the Google Maps source's, and a
 * navigation runs just as well with the dash off (the phone guides, the dash joins in when its link is up).
 *
 * Locks, and the one order they are taken in:
 *   1. pushLock, around every DashService.navUpdate of this source. Inside it navUpdate takes the dash
 *      service's notificationLock and the navigation controller's lock. It makes "is this state still of the
 *      current navigation?" and handing it over one step, so a late state can never follow the final "ended".
 *   2. this object's monitor, for the fields only. NOTHING is called out of this class with it held: no
 *      DashService, no NavSession.stop(), no LocationManager, no wake lock, no listener. The one lock taken
 *      inside it is the NavSession's own (snapshot() reads the session), and the session calls its listener
 *      with no lock held.
 *   3. wakeGuard, around the wake lock only.
 * The dash service calls {@link #active} and {@link #notificationLines} while it holds its notificationLock
 * (on the main thread and on the link's reader thread): both read volatile fields and take no lock at all.
 * So no thread ever waits for this class's monitor while holding a lock another thread needs here.
 *
 * Privacy: positions and the destination are used in memory only. Nothing here logs a position, a destination
 * or a tile name (which says where the user is); the log says that a navigation started and how it ended.
 */
final class OsmNavSource {
    static final String SOURCE = "OpenStreetMap";
    private static final String TAG = DashService.TAG, CHANNEL = "nav";
    private static final int NOTIFICATION_ENDED = 20, NOTIFICATION_PAUSED = 22;
    /** On the intent that opens the Navigate screen from the "Navigation paused" notification: {@link App} resumes when that screen shows. */
    static final String ACTION_RESUME = "dev.hodegos.action.NAV_RESUME";
    /** To {@link NavStopReceiver}: "Stop" in the "Navigation paused" notification. */
    static final String ACTION_DISCARD = "dev.hodegos.action.NAV_DISCARD";
    /** The dash keeps "Arrived" this long before its navigation task is closed. */
    static final long ARRIVED_HOLD_MS = 8000;
    private static final long GPS_INTERVAL_MS = 1000, WATCH_MS = 10_000;
    /** A destination closer than this to the first position is "already there". */
    static final double ALREADY_THERE_M = Preview.THERE_M;
    /** How the last navigation ended (for the Navigate screen). */
    static final int END_STOPPED = 0, END_ARRIVED = 1, END_NO_DATA = 2, END_NO_ROUTE = 3, END_FAILED = 4, END_ALREADY_THERE = 5, END_NO_GPS = 6;
    /** Why a navigation is paused ({@link Snapshot#pauseWhy}, {@link #pauseText}). */
    static final int PAUSE_NO_SIGNAL = 1, PAUSE_GPS_OFF = 2, PAUSE_IDLE = 3, PAUSE_NO_BACKGROUND = 4, PAUSE_SAVER = 5, PAUSE_PARKED = 6;

    interface Listener {
        /** Something the Navigate screen or Home shows has changed. Any thread. */
        void onOsmNav();
    }

    /** What the screens show, read in one go. Immutable. */
    static final class Snapshot {
        boolean active, hasFix, gpsOff, gpsLost, backgroundOk;
        /**
         * Paused: not active (nothing runs, the dash shows no navigation), but destLat, destLon and destName
         * are those of the navigation that {@link #resume} takes up again. pauseWhy = PAUSE_*, pausedAt on the
         * elapsed-time clock. A screen that does not know about it shows what it shows for "not active".
         */
        boolean paused;
        int pauseWhy;
        long pausedAt;
        NavSession.Status status = NavSession.Status.IDLE;
        NavState state = NavState.IDLE;
        Route route;
        double lat, lon, destLat, destLon;
        float accuracy;
        String destName = "";
        /** Elapsed-time clock: when the navigation started, when the last position came (0 = none yet). */
        long startedAt, fixAt;
        int reroutes;
        /** How the last navigation ended, and for END_NO_DATA the files to download. Reset when the next one starts. */
        int ended = -1;
        List<String> missingTiles = new ArrayList<>();
    }

    /** What a navigation held when it ended: let go of after the monitor is released. */
    private static final class Ended {
        Context c;
        NavSession session;
        RunListener listener;
        boolean listening;
        Object token;
        int why;
        List<String> tiles;
        boolean paused;
        AlarmManager.OnAlarmListener watchAlarm;
    }

    private static final OsmNavSource INSTANCE = new OsmNavSource();

    static OsmNavSource get() { return INSTANCE; }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final ExecutorService routing = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hodegos-route");
        t.setDaemon(true);
        return t;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object pushLock = new Object(), wakeGuard = new Object();

    /** Written with the monitor held, read without (the dash service reads them under a lock of its own). */
    private volatile boolean active, paused;
    private volatile int run;
    /** What the dash and the notification show: written under pushLock. */
    private volatile NavState shownState = NavState.IDLE;

    // guarded by this
    private HandlerThread gpsThread;
    private Handler gps;
    private Context app;
    private NavSession session;
    private RunListener listener;
    private Object token = new Object();
    /** gpsLost: no position for a minute (the phone says so); dashLost: for five (the dash says so too). */
    private boolean hasFix, gpsOff, gpsLost, dashLost, listening;
    /** No screen and no sure service: the positions were taken off ({@link #screensGone}) until a screen is back. */
    private boolean gpsHeld;
    private int pauseWhy;
    private long pausedAt;
    /** Paused with the destination all but reached: only Resume takes it up again (Policy.pausedThere). */
    private boolean pausedThere;
    /** When the key went off with the destination all but reached (elapsed-time clock), 0 = not so ({@link #keyOff}). */
    private long thereAt;
    /** This run was taken up again with {@link #resume}: a first route that fails is tried again instead of ending it. */
    private boolean resumed;
    private RouteOptions opts = RouteOptions.DEFAULT;
    private AlarmManager.OnAlarmListener watchAlarm;
    private double lat, lon, destLat, destLon, anchorLat, anchorLon;
    private float accuracy;
    private String destName = "";
    private long startedAt, fixAt, anchorAt;
    private int ended = -1;
    private List<String> endedTiles = new ArrayList<>();

    // guarded by wakeGuard
    private PowerManager.WakeLock wake;
    private volatile long wakeAt;

    // GPS thread only: how the running session writes distances and the arrival time
    private boolean setMiles, setClock24;
    private String setZone = "";

    private OsmNavSource() {}

    void addListener(Listener l) { listeners.addIfAbsent(l); }

    void removeListener(Listener l) { listeners.remove(l); }

    private void tell() {
        for (Listener l : listeners) {
            try { l.onOsmNav(); } catch (RuntimeException e) { Log.w(TAG, "navigation listener: " + e.getClass().getSimpleName()); }
        }
    }

    /** The one routing thread: the Navigate screen's route preview runs on it too, so two routes are never computed at once. */
    ExecutorService routingExecutor() { return routing; }

    /** No lock: see the class comment. */
    boolean active() { return active; }

    /** A navigation is paused and can be taken up again with {@link #resume}. No lock. */
    boolean paused() { return paused; }

    /** Paused, and it may still go on by itself when the dash connects (less than 3 hours ago, not at its destination). */
    synchronized boolean mayAutoResume() { return Policy.mayAutoResume(paused, pausedThere, SystemClock.elapsedRealtime() - pausedAt); }

    /** Should the dash service hold the foreground-service type "location" for a navigation? Never throws. */
    static boolean wantsLocation(Context c) {
        // also while paused: holding the type costs nothing (no positions are asked for), and it is what lets a
        // paused navigation go on at key on with the phone in a pocket
        try { return (INSTANCE.active() || INSTANCE.paused()) && ParkedSpot.hasFine(c); }
        catch (RuntimeException e) { return false; }
    }

    Snapshot snapshot() {
        Snapshot s = new Snapshot();
        // can the ride go on with the phone locked? Only when the service holds the "location" type for certain
        s.backgroundOk = DashService.locationForNavigation();
        boolean old;
        synchronized (this) {
            old = paused && Policy.pauseExpired(SystemClock.elapsedRealtime(), pausedAt);
            s.paused = paused && !old;
            s.pauseWhy = s.paused ? pauseWhy : 0;
            s.pausedAt = s.paused ? pausedAt : 0;
            s.active = active;
            s.hasFix = hasFix;
            s.gpsOff = gpsOff;
            s.gpsLost = gpsLost;
            s.lat = lat; s.lon = lon; s.accuracy = accuracy;
            s.destLat = destLat; s.destLon = destLon; s.destName = destName;
            s.startedAt = startedAt; s.fixAt = fixAt;
            s.ended = ended;
            s.missingTiles = new ArrayList<>(endedTiles);
            NavSession n = session;
            if (active && n != null) {
                s.status = n.status();
                s.state = gpsOff ? GPS_OFF : gpsLost || s.status == NavSession.Status.WAITING_FOR_FIX ? WAITING_GPS : n.state();
                s.route = n.route();
                s.reroutes = n.reroutes();
            } else if (active) s.state = WAITING_GPS;
        }
        if (old) main.post(this::expire);
        return s;
    }

    /** The screen has shown how the last navigation ended. */
    synchronized void clearEnded() { ended = -1; endedTiles = new ArrayList<>(); }

    static final String TEXT_GPS_OFF = "Location is off";
    private static final NavState WAITING_GPS = NavSession.message(NavSession.TEXT_WAITING_GPS), GPS_OFF = NavSession.message(TEXT_GPS_OFF);

    /** For the dash service's notification: {title, text} while navigating, else null. Takes no lock. */
    String[] notificationLines() {
        if (!active) return null;
        return lines(shownState);
    }

    /** {"300 m · Turn left · Mill Road", "12 km · 15 min · 5:05 PM"} for a state; plain Java apart from the state itself. */
    static String[] lines(NavState n) {
        if (n == null) n = NavState.IDLE;
        String what = dev.hodegos.route.RoadText.line(dev.hodegos.route.Maneuver.text(n.maneuver, n.roundaboutExit), n.nextRoad), dist = n.distanceToTurnMeters >= 0 ? n.distanceLabel() : "";
        if (what.isEmpty()) what = "Navigating";
        StringBuilder rest = new StringBuilder();
        for (String part : new String[] {n.remainingDistance, n.remainingTime, n.eta}) {
            if (part == null || part.isEmpty()) continue;
            if (rest.length() > 0) rest.append(" \u00B7 ");
            rest.append(part);
        }
        return new String[] {dist.isEmpty() ? what : dist + " \u00B7 " + what, rest.toString()};
    }

    // ---------------------------------------------------------------- start and stop

    /** Begin navigating to a place: see {@link #start(Context, double, double, String, RouteOptions, Route)}. */
    boolean start(Context context, double toLat, double toLon, String name, RouteOptions options) {
        return start(context, toLat, toLon, name, options, null);
    }

    /**
     * Begin navigating to a place. Main thread, from a visible screen. False when precise location is not
     * allowed. A second call for the same destination while it is active changes nothing (two quick taps).
     * preview = the route the screen has just shown for this destination (computed with the same options), or
     * null: the session uses it when it ends at the destination, and computes its own otherwise.
     */
    boolean start(Context context, double toLat, double toLon, String name, RouteOptions options, Route preview) {
        return start(context, toLat, toLon, name, options, preview, false);
    }

    private boolean start(Context context, double toLat, double toLon, String name, RouteOptions options, Route preview, boolean again) {
        final Context c = context.getApplicationContext();
        if (!Geo.valid(toLat, toLon) || !ParkedSpot.hasFine(c)) return false;
        final int myRun;
        final Object myToken;
        final RunListener myListener;
        final Handler h;
        Ended old = null;
        synchronized (this) {
            if (active && Geo.distance(destLat, destLon, toLat, toLon) < 1) return true;
            if (active) old = endLocked(END_STOPPED, null);
            paused = false;         // a new navigation takes the place of a paused one
            resumed = again;
            thereAt = 0;
            opts = options == null ? RouteOptions.DEFAULT : options;
            dashLost = false;
            app = c;
            run = myRun = run + 1;
            token = myToken = new Object();
            listener = myListener = new RunListener(myRun);
            hasFix = false;
            gpsOff = false;
            gpsLost = false;
            listening = false;
            gpsHeld = false;
            destLat = toLat;
            destLon = toLon;
            destName = name == null ? "" : name;
            startedAt = SystemClock.elapsedRealtime();
            fixAt = 0;
            anchorAt = 0;
            ended = -1;
            endedTiles = new ArrayList<>();
            if (gpsThread == null) {
                gpsThread = new HandlerThread("hodegos-gps");
                gpsThread.start();
                gps = new Handler(gpsThread.getLooper());
            }
            h = gps;
            active = true;
        }
        // the navigation before this one: everything it held, now that the monitor is free. Its "ended" does not
        // go to the dash (a new one is active), so the dash's navigation screen stays up
        if (old != null) {
            release(old, false);
            synchronized (pushLock) { DashService.navNewTrip(); }       // the last state of the old one is through: what follows is the new one's
        }
        holdWake(c);
        try { NotificationManager nm = c.getSystemService(NotificationManager.class); if (nm != null) nm.cancel(NOTIFICATION_ENDED); }
        catch (RuntimeException ignored) {}
        unpause(c);
        armWatchAlarm(c, myRun, myToken);
        final RouteOptions myOpts = options == null ? RouteOptions.DEFAULT : options;
        h.postAtTime(() -> begin(c, myRun, myToken, myListener, toLat, toLon, myOpts, preview), myToken, SystemClock.uptimeMillis());
        // the dash service runs the ride in the background: it takes on the "location" type now, while a screen is visible
        try {
            DashService.start(c);
            DashService.locationUseChanged();
        } catch (RuntimeException e) {
            Log.w(TAG, "service for navigation: " + e.getClass().getSimpleName());
        }
        DashService.logLine("offline navigation: started");
        deliver(c, myRun);
        tell();
        return true;
    }

    /** GPS thread: the files, the session, the position updates, the watch. */
    private void begin(Context c, int myRun, Object myToken, RunListener l, double toLat, double toLon, RouteOptions opts, Route preview) {
        BRouterRouter router = RoutingFiles.router(c);
        if (router == null) { end(myRun, END_FAILED, null, true); return; }
        final NavSession n = new NavSession(router, routing, (event, error) -> onEvent(myRun, event, error));
        setZone = "";
        applyUnits(c, n);
        // with the route the screen has just shown, guidance begins at the first position instead of after a second computation
        n.start(toLat, toLon, opts, preview);
        final Handler h;
        boolean mine;
        synchronized (this) {
            mine = active && run == myRun;
            if (mine) session = n;
            h = gps;
        }
        if (!mine) { quietStop(n); return; }       // ended while the files were read: nothing may stay started
        boolean on;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        try {
            if (lm == null || !lm.getAllProviders().contains(LocationManager.GPS_PROVIDER)) { end(myRun, END_NO_GPS, null, true); return; }
            on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, l, h.getLooper());
            // the navigation may have ended while those calls ran: then nobody else takes this listener off again
            boolean still;
            synchronized (this) {
                still = active && run == myRun;
                if (still) { listening = true; gpsOff = !on; }
            }
            if (!still) {
                try { lm.removeUpdates(l); } catch (RuntimeException ignored) {}
                return;
            }
        } catch (SecurityException | IllegalArgumentException e) {      // the permission went away, or the phone has no GPS
            end(myRun, END_NO_GPS, null, true);
            return;
        }
        if (!on) deliver(c, myRun);
        h.postAtTime(() -> watch(c, myRun, myToken), myToken, SystemClock.uptimeMillis() + WATCH_MS);
        tell();
    }

    private static void quietStop(NavSession n) {
        try { if (n != null) n.stop(); } catch (RuntimeException e) { Log.w(TAG, "navigation stop: " + e.getClass().getSimpleName()); }
    }

    /** Units, 12/24 h and time zone as they are now (they can change during a ride: a time-zone border, the dash's unit). GPS thread. */
    private void applyUnits(Context c, NavSession n) {
        try {
            boolean miles = Config.dashMiles(c), clock24 = android.text.format.DateFormat.is24HourFormat(c);
            TimeZone zone = TimeZone.getDefault();
            if (!setZone.isEmpty() && miles == setMiles && clock24 == setClock24 && setZone.equals(zone.getID())) return;
            setMiles = miles;
            setClock24 = clock24;
            setZone = zone.getID();
            n.setMiles(miles);
            n.setClock(zone, clock24);
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation units: " + e.getClass().getSimpleName());
        }
    }

    /** The user chose Stop (a screen, Home, a notification) or Quit. Ends a paused navigation too. Any thread. */
    void stop() {
        int r;
        boolean wasPaused;
        Context c;
        synchronized (this) {
            wasPaused = paused;
            paused = false;
            c = app;
            r = active ? run : -1;
        }
        if (wasPaused) {
            if (c != null) unpause(c);
            DashService.logLine("offline navigation: stopped while paused");
            main.post(() -> { try { DashService.locationUseChanged(); } catch (RuntimeException ignored) {} });
            tell();
        }
        if (r >= 0) end(r, END_STOPPED, null, false);
    }

    /**
     * Take a paused navigation up again: the same destination and options, a new route from where the phone is
     * now. Main thread, and like {@link #start} from a visible screen, or with the dash service holding the
     * "location" type. True when a navigation is active afterwards (also when one already was); false when
     * nothing is paused, the pause is older than 12 hours, or precise location is no longer allowed (it then
     * stays paused). Resume by hand has the whole 12 hours; by itself only 3 ({@link #dashConnected}).
     */
    boolean resume(Context context) {
        double la, lo;
        String name;
        RouteOptions o;
        boolean old;
        synchronized (this) {
            if (active) return true;
            if (!paused) return false;
            old = Policy.pauseExpired(SystemClock.elapsedRealtime(), pausedAt);
            la = destLat;
            lo = destLon;
            name = destName;
            o = opts;
        }
        if (old) { expire(); return false; }
        // a route preview of the Navigate screen may be running on the one routing thread: this navigation's
        // first route must not wait behind it (nothing is active here, so the router computes nothing else)
        NavigateActivity.navigationTaking(false);
        boolean ok = start(context, la, lo, name, o, null, true);
        if (ok) NavigateActivity.navigationTaking(true);       // the plan on that screen is not the ride
        if (ok) DashService.logLine("offline navigation: resumed");
        return ok;
    }

    /**
     * The dash has connected, its key was switched on, or it began to ride. A paused navigation goes on, if it
     * was paused less than 3 hours ago, not at its destination, no new destination is being planned, and Android hands out positions right now without the "all the time"
     * permission (that is for the parked spot only); otherwise it stays paused and its
     * notification's Resume opens the screen. Any thread.
     */
    void dashConnected(Context context) {
        if (!paused) return;
        final Context c = context.getApplicationContext();
        main.post(() -> {
            try {
                long since;
                boolean there;
                synchronized (this) { since = SystemClock.elapsedRealtime() - pausedAt; there = pausedThere; }
                if (there || !Policy.autoResume(paused, since, App.screenVisible(), DashService.locationForNavigation())) return;
                if (!Config.SOURCE_OSM.equals(Config.navSource(c)) || NavigateActivity.planning()) return;
                resume(c);
            } catch (RuntimeException e) {
                Log.w(TAG, "navigation resume: " + e.getClass().getSimpleName());
            }
        });
    }

    /** The key went off, or the link dropped with it on: is the rider at the destination, without "Arrived" (a garage)? Any thread. */
    void keyOff() {
        synchronized (this) { thereAt = active && thereLocked() ? SystemClock.elapsedRealtime() : 0; }
    }

    /** The key is on (again). A navigation whose destination the rider has just left does not lead back there. Any thread. */
    void keyOn() {
        final int r;
        synchronized (this) {
            boolean over = active && Policy.overAtKeyOn(thereLocked(), thereAt, SystemClock.elapsedRealtime());
            thereAt = 0;
            if (!over) return;
            r = run;
        }
        main.post(() -> pause(r, PAUSE_PARKED));
    }

    /** Call with the monitor held. */
    private boolean thereLocked() {
        return Policy.pausedAtDestination(session == null ? -1 : session.remainingMeters(), hasFix ? Geo.distance(lat, lon, destLat, destLon) : Double.NaN);
    }

    /** A paused navigation that nobody took up for 12 hours is forgotten. Any thread. */
    private void expire() {
        Context c;
        synchronized (this) {
            if (!paused || !Policy.pauseExpired(SystemClock.elapsedRealtime(), pausedAt)) return;
            paused = false;
            c = app;
        }
        if (c != null) unpause(c);
        DashService.logLine("offline navigation: paused for 12 hours, ended");
        main.post(() -> { try { DashService.locationUseChanged(); } catch (RuntimeException ignored) {} });
        tell();
    }

    private final AlarmManager.OnAlarmListener pauseAlarm = this::expire;

    /** No longer paused (resumed, stopped, forgotten): its notification and its 12-hour alarm go. */
    private void unpause(Context c) {
        try { NotificationManager nm = c.getSystemService(NotificationManager.class); if (nm != null) nm.cancel(NOTIFICATION_PAUSED); }
        catch (RuntimeException ignored) {}
        try { AlarmManager am = c.getSystemService(AlarmManager.class); if (am != null) am.cancel(pauseAlarm); }
        catch (RuntimeException ignored) {}
    }

    /**
     * The app's process has begun ({@link App}). Nothing is paused in a new process: a "Navigation paused"
     * notification left by the last one goes. Its Stop reaches {@link NavStopReceiver}, with or without a process.
     */
    void appStarted(Context context) { cancelPausedNotice(context); }

    /** Take the "Navigation paused" notification away (nothing is paused any more, or its Stop was tapped). */
    static void cancelPausedNotice(Context context) {
        try {
            NotificationManager nm = context.getApplicationContext().getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTIFICATION_PAUSED);
        } catch (RuntimeException ignored) {}
    }

    /** The dash service is gone and it was not Quit (that stops the navigation itself): as when the last screen is left. */
    void serviceGone() { screensGone(); }

    private final Runnable noBackground = () -> {
        if (App.screenVisible() || DashService.locationForNavigation()) return;
        int r;
        synchronized (this) { if (!active) return; r = run; }
        pause(r, PAUSE_NO_BACKGROUND);
    };

    /**
     * The last of the app's screens was left ({@link App}), or the dash service went away. With neither a screen nor
     * a service that may read the position without "all the time", the positions are taken off at once (Android would
     * hand them out only through that permission, which is for the parked spot), and
     * after two minutes in which a screen may come back (the user may be in the
     * phone's Location settings, where this app sent them) the navigation is paused. Main thread.
     */
    void screensGone() {
        main.removeCallbacks(noBackground);
        if (!active || App.screenVisible() || DashService.locationForNavigation()) return;
        main.postDelayed(noBackground, Policy.NO_BACKGROUND_GRACE_MS);
        Context c;
        RunListener l;
        synchronized (this) {
            if (!active) return;
            gpsHeld = true;
            c = app;
            l = listener;
        }
        unlisten(c, l);
    }

    private static void unlisten(Context c, RunListener l) {
        try {
            LocationManager lm = c == null || l == null ? null : (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) lm.removeUpdates(l);
        } catch (RuntimeException ignored) {}
    }

    /** A screen is visible again ({@link App}): positions that {@link #screensGone} took off are asked for again. Main thread. */
    void screensShown() {
        final Context c;
        final RunListener l;
        final Handler h;
        final int myRun;
        synchronized (this) {
            if (!active || !gpsHeld) return;
            gpsHeld = false;
            c = app;
            l = listener;
            h = gps;
            myRun = run;
        }
        boolean on;
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            on = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, GPS_INTERVAL_MS, 0f, l, h.getLooper());
        } catch (RuntimeException e) {      // the permission went away, or the phone has no GPS
            end(myRun, END_NO_GPS, null, true);
            return;
        }
        boolean still;
        synchronized (this) { still = active && run == myRun; }
        if (still) gpsSwitched(myRun, !on);     // Location may have been switched while nobody listened
        else unlisten(c, l);
    }

    /** Pause: everything a running navigation holds is let go of, the destination and the options stay. */
    private void pause(int myRun, int why) {
        Ended e;
        synchronized (this) {
            if (!active || run != myRun) return;
            pausedThere = why == PAUSE_PARKED || Policy.pausedThere(thereLocked(), thereAt, SystemClock.elapsedRealtime());
            e = endLocked(END_STOPPED, null);
            e.paused = true;
            e.why = why;
            ended = -1;
            pauseWhy = why;
            pausedAt = SystemClock.elapsedRealtime();
            paused = true;
        }
        release(e, true);
        tell();
    }

    private void end(int myRun, int why, List<String> tiles, boolean notify) {
        Ended e;
        synchronized (this) {
            if (!active || run != myRun) return;
            e = endLocked(why, tiles);
        }
        release(e, notify);
        tell();
    }

    /** Call with the monitor held: the fields only. What the navigation held comes back, for {@link #release}. */
    private Ended endLocked(int why, List<String> tiles) {
        Ended e = new Ended();
        e.c = app;
        e.session = session;
        e.listener = listener;
        e.listening = listening;
        e.token = token;
        e.why = why;
        e.tiles = tiles == null ? new ArrayList<>() : new ArrayList<>(tiles);
        e.watchAlarm = watchAlarm;
        watchAlarm = null;
        active = false;
        session = null;
        listener = null;
        listening = false;
        gpsLost = false;
        dashLost = false;
        ended = why;
        endedTiles = new ArrayList<>(e.tiles);
        return e;
    }

    /** With no lock of this class held: end everything the navigation held; the dash gets "navigation ended". */
    private void release(Ended e, boolean notify) {
        final Context c = e.c;
        Handler h;
        synchronized (this) { h = gps; }
        if (h != null) h.removeCallbacksAndMessages(e.token);
        quietStop(e.session);
        if (c != null && e.listener != null) {
            // also when "listening" was not set yet: begin() may be between asking for positions and saying so
            try {
                LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
                if (lm != null) lm.removeUpdates(e.listener);
            } catch (RuntimeException ignored) {}
        }
        dropWake();
        if (c == null) return;
        if (e.watchAlarm != null) {
            try { AlarmManager am = c.getSystemService(AlarmManager.class); if (am != null) am.cancel(e.watchAlarm); }
            catch (RuntimeException ignored) {}
        }
        DashService.logLine("offline navigation: " + (e.paused ? "paused, " + pauseName(e.why) : endName(e.why)));
        synchronized (pushLock) {
            // not when the next navigation has begun meanwhile: its states own the dash's screen now
            if (!active) {
                shownState = NavState.IDLE;
                try { DashService.navUpdate(c, NavState.IDLE, SOURCE); } catch (RuntimeException x) { Log.w(TAG, "navigation end: " + x.getClass().getSimpleName()); }
            }
        }
        // the service drops the "location" type again, unless the parked spot wants it
        main.post(() -> { try { DashService.locationUseChanged(); } catch (RuntimeException ignored) {} });
        if (e.paused) pausedNotice(c, e.why);
        else if (notify) notice(c, e.why, e.tiles);
    }

    // ---------------------------------------------------------------- the alarm behind the watch

    /**
     * (Re)set the alarm that runs the watch should its timer stand still (the phone asleep although the wake
     * lock was asked for). On the elapsed-time clock, waking the phone; delivered on the GPS thread.
     */
    private void armWatchAlarm(Context c, int myRun, Object myToken) {
        AlarmManager.OnAlarmListener l;
        Handler h;
        synchronized (this) {
            if (!active || run != myRun) return;
            if (watchAlarm == null) watchAlarm = () -> alarmed(c, myRun, myToken);
            l = watchAlarm;
            h = gps;
        }
        try {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + Policy.WATCH_ALARM_MS, "hodegos:navwatch", l, h);
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation alarm: " + e.getClass().getSimpleName());
        }
    }

    /** GPS thread: the alarm went off, so the watch has not run for ten minutes. Awake again, look, and set it anew. */
    private void alarmed(Context c, int myRun, Object myToken) {
        synchronized (this) { if (!active || run != myRun) return; }
        holdWake(c);
        armWatchAlarm(c, myRun, myToken);
        check(c, myRun, myToken);
    }

    // ---------------------------------------------------------------- wake lock

    /** Take (or take again) the wake lock, with its time limit: it can never be left behind. */
    private void holdWake(Context c) {
        synchronized (wakeGuard) {
            if (!active) return;
            try {
                if (wake == null) {
                    PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) { wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:osmnav"); wake.setReferenceCounted(false); }
                }
                if (wake != null) wake.acquire(Policy.WAKE_HOLD_MS);
                wakeAt = SystemClock.elapsedRealtime();
            } catch (RuntimeException e) {
                Log.w(TAG, "wake lock: " + e.getClass().getSimpleName());
            }
        }
    }

    private void dropWake() {
        synchronized (wakeGuard) {
            if (active) return;         // the next navigation has it
            try { if (wake != null && wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
        }
    }

    private static String endName(int why) {
        switch (why) {
            case END_ARRIVED: return "arrived";
            case END_NO_DATA: return "ended, map data missing";
            case END_NO_ROUTE: return "ended, no route";
            case END_FAILED: return "ended, routing failed";
            case END_ALREADY_THERE: return "ended, already there";
            case END_NO_GPS: return "ended, no GPS";
            default: return "stopped";
        }
    }

    private static String pauseName(int why) {
        switch (why) {
            case PAUSE_NO_SIGNAL: return "no position for too long";
            case PAUSE_GPS_OFF: return "Location switched off";
            case PAUSE_IDLE: return "no movement for too long";
            case PAUSE_SAVER: return "no position for too long (Battery Saver)";
            case PAUSE_PARKED: return "key on after parking at the destination";
            default: return "no screen and no dash service that may read the position";
        }
    }

    /**
     * One short line for the screen and the notice: what happened, and what to do where something can be done.
     * "" for an ordinary end. (No signal, Location off, standing still and no screen pause: see {@link #pauseText}.)
     */
    static String endText(int why) {
        switch (why) {
            case END_NO_DATA: return "Map for this area is not downloaded.";
            case END_NO_ROUTE: return "No route to this place.";
            case END_FAILED: return "No route computed. Try again.";
            case END_ALREADY_THERE: return "You are already there.";
            case END_NO_GPS: return "This phone gives no GPS position.";
            default: return "";
        }
    }

    static final String SAVER = "Battery Saver stops GPS when the screen is off.";

    /** Why a navigation is paused, in a few words (under "Navigation paused"). */
    static String pauseText(int why) {
        switch (why) {
            case PAUSE_NO_SIGNAL: return "No GPS signal.";
            case PAUSE_GPS_OFF: return "Location is off.";
            case PAUSE_IDLE: return "Not moving.";
            case PAUSE_NO_BACKGROUND: return "Screen closed.";
            case PAUSE_SAVER: return SAVER;
            case PAUSE_PARKED: return "Parked near the destination.";
            default: return "";
        }
    }

    private static NotificationManager channel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return null;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Navigation", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        return nm;
    }

    /** The intent that opens the Navigate screen and resumes the paused navigation there ({@link App} does it). */
    static Intent resumeIntent(Context c) {
        return new Intent(c, NavigateActivity.class).setAction(ACTION_RESUME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    /**
     * "Navigation paused", with Resume (opens the Navigate screen, which is what lets Android hand out
     * positions again) and Stop. It goes by itself after 12 hours, like the pause; so does the "location" type.
     */
    private void pausedNotice(Context c, int why) {
        try {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            if (am != null) am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + Policy.PAUSED_END_MS, "hodegos:navpause", pauseAlarm, main);
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation alarm: " + e.getClass().getSimpleName());
        }
        try {
            NotificationManager nm = channel(c);
            if (nm == null) return;
            String text = pauseText(why);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            PendingIntent resume = PendingIntent.getActivity(c, 22, resumeIntent(c), flags);
            PendingIntent stop = PendingIntent.getBroadcast(c, 23, new Intent(c, NavStopReceiver.class).setAction(ACTION_DISCARD), flags);
            Notification.Builder b = new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Navigation paused")
                    .setContentText(text).setContentIntent(resume).setAutoCancel(true).setOnlyAlertOnce(true).setTimeoutAfter(Policy.PAUSED_END_MS)
                    .addAction(new Notification.Action.Builder(null, "Resume", resume).build())
                    .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
            if (!paused) return;        // resumed or stopped meanwhile
            nm.notify(NOTIFICATION_PAUSED, b.build());
            if (!paused) nm.cancel(NOTIFICATION_PAUSED);
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation notice: " + e.getClass().getSimpleName());
        }
    }

    /** The navigation ended by itself and the screen may be off: a notification says why and what to do. */
    private static void notice(Context c, int why, List<String> tiles) {
        String text = endText(why);
        if (text.isEmpty()) return;
        try {
            NotificationManager nm = channel(c);
            if (nm == null) return;
            Intent open = why == END_NO_DATA && !tiles.isEmpty() ? MapsActivity.intent(c, tiles) : new Intent(c, NavigateActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(c, 20, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Navigation ended")
                    .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setContentIntent(pi).setAutoCancel(true);
            nm.notify(NOTIFICATION_ENDED, b.build());
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation notice: " + e.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- positions, the watch and events

    /** One per navigation, so that taking one off never takes the next navigation's positions with it. */
    private final class RunListener implements LocationListener {
        final int myRun;
        RunListener(int myRun) { this.myRun = myRun; }
        @Override public void onLocationChanged(Location l) {
            try { fix(myRun, l); } catch (RuntimeException e) { Log.w(TAG, "navigation fix: " + e.getClass().getSimpleName()); }
        }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) { gpsSwitched(myRun, false); }
        @Override public void onProviderDisabled(String p) { gpsSwitched(myRun, true); }
    }

    /** GPS thread (or main, {@link #screensShown}): Location was switched off or on in the phone's settings. */
    private void gpsSwitched(int myRun, boolean off) {
        Context c;
        synchronized (this) {
            if (!active || run != myRun || gpsOff == off) return;
            gpsOff = off;
            gpsLost = true;         // off: no positions come; on again: none has come yet
            c = app;
        }
        if (c != null) deliver(c, myRun);
        tell();
    }

    /** GPS thread, every WATCH_MS while a navigation is active. */
    private void watch(Context c, int myRun, Object myToken) {
        final Handler h;
        synchronized (this) {
            if (!active || run != myRun) return;
            h = gps;
        }
        check(c, myRun, myToken);
        if (h != null) h.postAtTime(() -> watch(c, myRun, myToken), myToken, SystemClock.uptimeMillis() + WATCH_MS);
    }

    /**
     * GPS thread, from the watch and from the alarm behind it: has the navigation been without positions for
     * too long, has it stood still for too long, did the units or the time zone change. Keeps the processor
     * awake for the next look for as long as the navigation stays active.
     */
    private void check(Context c, int myRun, Object myToken) {
        final NavSession n;
        long sinceFix, sinceMoved;
        boolean lost, dash, off, fixed;
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (!active || run != myRun) return;
            n = session;
            sinceFix = now - (fixAt != 0 ? fixAt : startedAt);
            sinceMoved = anchorAt == 0 ? 0 : now - anchorAt;
            lost = gpsLost;
            dash = dashLost;
            off = gpsOff;
            fixed = hasFix;
        }
        try {
            // the user switched the source to Google Maps meanwhile: this navigation is over
            if (!Config.SOURCE_OSM.equals(Config.navSource(c))) { end(myRun, END_STOPPED, null, false); return; }
            boolean arrived = n != null && n.status() == NavSession.Status.ARRIVED;
            if (n != null) applyUnits(c, n);
            // with the dash connected the key is on and the rider is with the scooter: more patience
            DashService svc = DashService.get();
            boolean linked = svc != null && svc.isConnected();
            int w = Policy.gpsWatch(sinceFix, arrived, linked);
            if (w == Policy.GPS_PAUSE) { pause(myRun, off ? PAUSE_GPS_OFF : !App.screenVisible() && Perms.saverStopsGps(c) ? PAUSE_SAVER : PAUSE_NO_SIGNAL); return; }
            if (!arrived && fixed && w == Policy.GPS_OK && Policy.idleTooLong(sinceMoved, linked)) { pause(myRun, PAUSE_IDLE); return; }
            boolean wantLost = w != Policy.GPS_OK, wantDash = w == Policy.GPS_WAITING_DASH;
            if ((wantLost && !lost) || (wantDash && !dash)) {
                boolean mine;
                synchronized (this) {
                    mine = active && run == myRun;
                    if (mine) { gpsLost = true; if (wantDash) dashLost = true; }
                }
                if (mine) { deliver(c, myRun); tell(); }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "navigation watch: " + e.getClass().getSimpleName());
        }
        // still active: awake until the next look, with the alarm behind it
        if (Policy.renewWake(now, wakeAt)) {
            holdWake(c);
            armWatchAlarm(c, myRun, myToken);
        }
    }

    /** GPS thread. */
    private void fix(int myRun, Location l) {
        // one on its way when the last screen went, or asked for just then (begin): not used, see screensGone
        if (!App.screenVisible() && !DashService.locationForNavigation()) return;
        if (l == null || !Geo.valid(l.getLatitude(), l.getLongitude())) return;
        NavSession n;
        boolean first;
        double dLat, dLon;
        Context c;
        long now = SystemClock.elapsedRealtime();
        synchronized (this) {
            if (!active || run != myRun || session == null) return;
            n = session;
            c = app;
            first = !hasFix;
            hasFix = true;
            gpsOff = false;
            gpsLost = false;        // positions are back: the instruction shows again
            dashLost = false;
            lat = l.getLatitude();
            lon = l.getLongitude();
            accuracy = l.hasAccuracy() ? l.getAccuracy() : 0;
            fixAt = now;
            if (anchorAt == 0 || Policy.idleMoved(Geo.distance(anchorLat, anchorLon, lat, lon), accuracy)) {
                anchorLat = lat;
                anchorLon = lon;
                anchorAt = now;
            }
            dLat = destLat;
            dLon = destLon;
        }
        if (first && Geo.distance(l.getLatitude(), l.getLongitude(), dLat, dLon) < ALREADY_THERE_M) {
            end(myRun, END_ALREADY_THERE, null, true);
            return;
        }
        // intervals go by the time since the phone was started, which nobody sets; the arrival time by the phone's clock
        Fix f = Fix.taken(l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : Float.NaN,
                l.hasBearing() ? l.getBearing() : Float.NaN, l.hasSpeed() ? l.getSpeed() : Float.NaN,
                l.getElapsedRealtimeNanos() / 1_000_000, SystemClock.elapsedRealtime(), System.currentTimeMillis());
        n.onFix(f);
        deliver(c, myRun);
        tell();
    }

    /**
     * The one way a state of a running navigation reaches the dash service: "look what there is to show now".
     * Under pushLock the check "still this navigation, still active", reading the session's state and the
     * hand-over are one step. So the GPS thread and the routing thread can never hand states over in the wrong
     * order (each hands over what is current when it holds the lock), and the final "ended" ({@link #release})
     * goes through the same lock: a state of a navigation that has ended can never arrive after its end.
     * A state object goes out once (the core keeps the same object while nothing shown changed).
     * Lock order: pushLock, then this object's monitor (fields only), then the session's own.
     */
    private void deliver(Context c, int myRun) {
        synchronized (pushLock) {
            NavSession n;
            boolean off, lost;
            synchronized (this) {
                if (!active || run != myRun) return;
                n = session;
                off = gpsOff;
                lost = dashLost;
            }
            NavState s = off ? GPS_OFF : lost || n == null || n.status() == NavSession.Status.WAITING_FOR_FIX ? WAITING_GPS : n.state();
            if (s == null || !s.active) s = WAITING_GPS;        // the session was stopped a moment ago: its end follows through this lock
            if (s == shownState) return;
            shownState = s;
            try { DashService.navUpdate(c, s, SOURCE); }
            catch (RuntimeException e) { Log.w(TAG, "navigation update: " + e.getClass().getSimpleName()); }
        }
    }

    /** Run on the GPS thread a little later, as part of this navigation (dropped when it ends first). */
    private void later(Object myToken, long delayMs, Runnable r) {
        Handler h;
        synchronized (this) { h = gps; }
        if (h != null) h.postAtTime(r, myToken, SystemClock.uptimeMillis() + delayMs);
    }

    /** From the GPS thread or the routing thread. An event this class does not know yet only refreshes what is shown. */
    private void onEvent(int myRun, NavSession.Event event, RouteException error) {
        final NavSession n;
        final Context c;
        final Object myToken;
        final boolean again;
        synchronized (this) {
            if (!active || run != myRun) return;
            n = session;
            again = resumed;
            c = app;
            myToken = token;
        }
        if (n == null || c == null || event == null) return;
        // taken up again, maybe with the phone in a pocket: the session tries once more by itself, the destination stays
        if (again && (event == NavSession.Event.NO_ROUTE || event == NavSession.Event.FAILED)) {
            DashService.logLine("offline navigation: no route after the pause, trying again");
            deliver(c, myRun);
            tell();
            return;
        }
        switch (event) {
            case NO_DATA:
                // the ride cannot begin: end it and say what to do. Off the caller's thread: stop() must not run inside the session's callback
                later(myToken, 0, () -> end(myRun, END_NO_DATA, error == null ? null : error.missingTiles, true));
                break;
            case NO_ROUTE:
                later(myToken, 0, () -> end(myRun, END_NO_ROUTE, null, true));
                break;
            case FAILED:
                later(myToken, 0, () -> end(myRun, END_FAILED, null, true));
                break;
            case ARRIVED:
                deliver(c, myRun);
                later(myToken, ARRIVED_HOLD_MS, () -> end(myRun, END_ARRIVED, null, false));
                break;
            case STOPPED:
                break;
            case REROUTE_FAILED:
                DashService.logLine("offline navigation: no new route, keeping the old one");
                deliver(c, myRun);
                break;
            default:        // ROUTING, ROUTE_READY, REROUTING, REROUTED, and whatever a later version adds
                deliver(c, myRun);
                break;
        }
        tell();
    }

    // ---------------------------------------------------------------- settings shared by the screens

    static final String AVOID_MOTORWAYS = "osm_avoid_motorways", AVOID_TOLLS = "osm_avoid_tolls", AVOID_UNPAVED = "osm_avoid_unpaved";

    static RouteOptions options(Context c) {
        return new RouteOptions(Config.flag(c, AVOID_MOTORWAYS), Config.flag(c, AVOID_TOLLS), Config.flag(c, AVOID_UNPAVED));
    }

    /** "12 km · 15 min · 5:05 PM" for a route, in the dash's unit and the phone's clock style. */
    static String summary(Context c, Route r) {
        return Guide.summary(r.totalMeters, r.totalSeconds, System.currentTimeMillis(), TimeZone.getDefault(), Config.dashMiles(c),
                android.text.format.DateFormat.is24HourFormat(c));
    }

    /** For the routing executor's callers: run, or say false when it is shutting down. */
    boolean submit(Runnable r) {
        try { routing.execute(r); return true; }
        catch (RejectedExecutionException e) { return false; }
    }
}
