package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.hodegos.geo.Geo;
import dev.hodegos.geo.Parking;
import dev.hodegos.geo.Tiles;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Policy;
import dev.hodegos.route.BRouterRouter;
import dev.hodegos.route.GeoUri;
import dev.hodegos.route.NavSession;
import dev.hodegos.route.Places;
import dev.hodegos.route.Preview;
import dev.hodegos.route.Regions;
import dev.hodegos.route.Route;
import dev.hodegos.route.RouteException;
import dev.hodegos.route.RouteOptions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Navigate (OpenStreetMap, offline): choose a destination, look at the route, start, and follow it.
 *
 * Three states of one screen. Choosing: a search box (the phone's own place search, when it has one), a long
 * press on the map, the parked scooter, favorites and recent destinations. Planning: distance, time and arrival
 * with Start and Cancel directly under them, then what stands in the way, the route on the map and the "avoid"
 * switches. Navigating: the next turn, the
 * distance to it, what is left of the trip, the map following the phone, and Stop. The navigation itself is
 * {@link OsmNavSource}'s and goes on without this screen, with the phone locked in a pocket.
 *
 * Other apps can hand over a destination, but not to this screen: it is not exported. {@link NavigateEntryActivity}
 * takes a "geo:" link or shared text, reads two numbers and a label out of it (or words for the search box) and
 * passes only those on, marked as coming from outside: such a plan shows its coordinates and "From another app"
 * under the label (also in the "Replace the current navigation?" question), never carries a name the app itself
 * gives (Home, Work, Parked scooter) or one made to look like it, and is kept in Recent by its coordinates only.
 * Nothing starts until the user taps Start.
 *
 * Privacy: the phone's position, the destination and what is typed into the search are used on the phone and
 * never logged. A search goes to the phone's place search service (Google's on most phones) with the words
 * typed and the rough area (a box of whole degrees, GeoUri.searchBox; never the position); the map is drawn on the
 * phone from the offline maps, nothing is fetched for it.
 */
public class NavigateActivity extends Activity implements OsmNavSource.Listener, DashService.Listener {
    static final String EXTRA_LAT = "lat", EXTRA_LON = "lon", EXTRA_NAME = "name";
    /** From NavigateEntryActivity: the place came from another app; words for the search box; nothing usable was handed over. */
    static final String EXTRA_EXTERNAL = "external", EXTRA_QUERY = "query", EXTRA_EMPTY = "empty";
    /** The destination is the parked scooter (never kept as a recent place). */
    static final String EXTRA_PARKED = "parked";
    static final String PLACES = "osm_places";
    private static final int REQ_LOCATION = 50;
    private static final long UPDATE_MS = 2000, TICK_MS = 2000, GPS_SLOW_MS = 30_000, GPS_LOST_MS = 10_000;
    private static final int MAX_RESULTS = 5;

    /** The destination being planned. Kept outside the activity so a rebuilt screen finds its route (or the search for it) again. Main thread only. */
    private static final class Plan {
        final double lat, lon;
        final String name;
        Route route;
        String error = "";
        List<String> missing = new ArrayList<>();
        boolean busy, near, noData;
        /** The maps on the phone when the route was last tried. */
        Set<String> maps = new HashSet<>();
        /** The position the route (or "already there", or the error) was made from, and when that was taken (elapsed-time clock). */
        double fromLat, fromLon;
        long fromAt;
        /** Handed over by another app: the coordinates are shown under the label. The parked scooter: not kept as recent. */
        final boolean external, parked;
        /** What "Save as favorite" came to, under its button; saveFailed = in the warning color. */
        String saveNote = "";
        boolean saveFailed;
        Plan(double lat, double lon, String name, boolean external, boolean parked) {
            this.lat = lat; this.lon = lon; this.name = name; this.external = external; this.parked = parked;
        }
        void madeFrom(double lat, double lon, long at) { fromLat = lat; fromLon = lon; fromAt = at; }
    }
    private static Plan plan;
    /** When this screen was last left (elapsed-time clock). */
    private static long leftAt;
    /** Tells a screen rebuilt after Android ended the app from one rebuilt while {@link #plan} lives on. */
    private static final String PROCESS = java.util.UUID.randomUUID().toString();
    private static volatile int previewGen;
    private static NavigateActivity current;

    private final OsmNavSource source = OsmNavSource.get();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private KeepPlace place;
    private FrameLayout mapFrame;
    private MapView map;
    private TileStore tiles;
    private TextView recenter;
    private boolean alive, started, listening, updateQueued, startTapped, noMapsShown;
    private String shownMode = "", note = "";
    private Location here;
    private LocationManager lm;
    private BroadcastReceiver locationSwitched;
    private Places places;

    // views of the current state (null when the state has none)
    private ImageView arrow;
    private TextView navDistance, navText, navRest, navHint, planSummary, searchState;
    private Button gpsButton, startButton, missingButton, retryButton;
    private LinearLayout results;
    private EditText search;
    private String arrowKey = "";
    private Route routeShown;
    private int searchGen;
    /** How the last navigation ended, as this page says it. */
    private int endShown = source.snapshot().ended;
    private List<Address> found = new ArrayList<>();
    private String searchMessage = "", searchPreset = "";
    private AlertDialog replaceDialog;

    private final LocationListener onLocation = new LocationListener() {
        @Override public void onLocationChanged(Location l) {
            if (!alive || l == null) return;
            here = ParkedSpot.live(here, l);
            preview(false);         // does nothing unless a plan waits for a position or was made from an old one
            update();
        }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!started) return;
            mapsCame();
            update();
            ui.postDelayed(this, TICK_MS);
        }
    };

    static void open(Context c) { c.startActivity(new Intent(c, NavigateActivity.class)); }

    /** To the parked scooter (Find my scooter). */
    static void openParked(Context c, double lat, double lon) {
        c.startActivity(new Intent(c, NavigateActivity.class).putExtra(EXTRA_LAT, lat).putExtra(EXTRA_LON, lon).putExtra(EXTRA_NAME, Places.PARKED)
                .putExtra(EXTRA_PARKED, true));
    }

    /** The stored places as they are now. Never throws. */
    static Places loadPlaces(Context c) {
        try { return Places.parse(Config.p(c).getString(PLACES, "")); }
        catch (RuntimeException e) { return new Places(); }
    }

    /** The parked spot was forgotten: no recent place may still point at it. */
    static void forgetParked(Context c) {
        try {
            Places p = loadPlaces(c);
            if (p.removeParked()) Config.p(c).edit().putString(PLACES, p.toJson()).apply();
        } catch (RuntimeException e) {
            android.util.Log.w(DashService.TAG, "places: " + e.getClass().getSimpleName());
        }
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        current = this;
        root = Ui.screen(this, "Navigate", true);
        place = new KeepPlace((ViewGroup) root.getParent().getParent());
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        places = loadPlaces(this);
        tiles = new TileStore(this, () -> { MapView m = map; if (m != null) m.postInvalidate(); });
        map = new MapView(this, tiles);
        map.setLink(false);
        map.setOnMoved(() -> { if (recenter != null) Ui.show(recenter, true); });
        // only while choosing: a finger resting on the map while a route is looked at must not replace the destination
        map.setOnLongPress((lat, lon) -> { if (!source.active() && plan == null) setPlan(lat, lon, ""); });
        mapFrame = new FrameLayout(this);
        mapFrame.setBackground(Ui.shape(this, Ui.CARD, Ui.RADIUS, Ui.STROKE));
        mapFrame.setClipToOutline(true);
        mapFrame.addView(map, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // the label keeps its size inside a touch area 48dp high
        FrameLayout credit = Ui.mapCredit(this, v -> Ui.openWeb(this, Tiles.COPYRIGHT_URL));
        map.setCredit(credit);
        mapFrame.addView(credit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
        recenter = Ui.action(this, "Recenter", v -> { map.fit(); Ui.show(recenter, false); });
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        rp.setMargins(0, Ui.dp(this, 8), Ui.dp(this, 8), 0);
        mapFrame.addView(recenter, rp);
        Ui.show(recenter, false);
        // a rebuilt screen does not read its first intent again, and one from the Recents list does not resume again (Osm.activityResumed)
        Intent first = getIntent();
        if (first != null && (b != null || (first.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0)) first.setAction(null);
        if (b == null) incoming(first); else restore(b);
        render();
    }

    /** Android may end the app while another one is in front: the destination being planned and the search words come back. */
    @Override
    protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putString("process", PROCESS);
        b.putString("search", search != null ? search.getText().toString() : searchPreset);
        Plan p = plan;
        if (p == null || source.active()) return;
        b.putDouble(EXTRA_LAT, p.lat);
        b.putDouble(EXTRA_LON, p.lon);
        b.putString(EXTRA_NAME, p.name);
        b.putBoolean(EXTRA_EXTERNAL, p.external);
        b.putBoolean(EXTRA_PARKED, p.parked);
    }

    private void restore(Bundle b) {
        searchPreset = b.getString("search", "");
        // in the same process the plan is still there, or was dropped since
        if (PROCESS.equals(b.getString("process")) || plan != null || source.active() || source.paused()) return;
        double lat = b.getDouble(EXTRA_LAT, Double.NaN), lon = b.getDouble(EXTRA_LON, Double.NaN);
        if (Geo.valid(lat, lon)) plan = new Plan(lat, lon, b.getString(EXTRA_NAME, ""), b.getBoolean(EXTRA_EXTERNAL), b.getBoolean(EXTRA_PARKED));
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        incoming(i);
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        current = this;             // the screen in front gets the route preview's result
        places = loadPlaces(this);  // another instance of this screen may have saved since
        source.addListener(this);
        DashService.addListener(this);
        DashService.appInForeground(this);
        listen();
        locationSwitched = ParkedSpot.onLocationSwitched(this, () -> { unlisten(); listen(); update(); });
        ui.removeCallbacks(tick);
        ui.postDelayed(tick, TICK_MS);
        render();
    }

    @Override
    protected void onResume() {
        super.onResume();
        listen();           // back from the phone's settings: a permission or Location may have changed
        // back from "Download the map" (or with the internet back): a plan that failed is tried again
        Plan p = plan;
        if (p != null && !p.busy && !source.active() && (!p.error.isEmpty() || p.noData || !p.missing.isEmpty())) preview(true);
        render();
    }

    @Override
    protected void onStop() {
        started = false;
        leftAt = SystemClock.elapsedRealtime();
        ui.removeCallbacks(tick);
        unlisten();
        if (locationSwitched != null) { unregisterReceiver(locationSwitched); locationSwitched = null; }
        source.removeListener(this);
        DashService.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        if (current == this) current = null;
        if (replaceDialog != null) { try { replaceDialog.dismiss(); } catch (RuntimeException ignored) {} replaceDialog = null; }
        ui.removeCallbacksAndMessages(null);
        unlisten();
        tiles.close();
        super.onDestroy();
    }

    /** Back leaves a plan first, then the screen. A running navigation is not touched. */
    @Override
    public void onBackPressed() {
        if (!source.active() && plan != null) { dropPlan(); render(); return; }
        super.onBackPressed();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        DashService.locationUseChanged();
        unlisten();
        listen();
        render();
    }

    /** Any thread. */
    @Override public void onDashState() { queueUpdate(); }

    /** Any thread. */
    @Override public void onOsmNav() { queueUpdate(); }

    private void queueUpdate() {
        synchronized (ui) {
            if (updateQueued) return;
            updateQueued = true;
        }
        ui.post(() -> {
            synchronized (ui) { updateQueued = false; }
            update();
        });
    }

    // ---------------------------------------------------------------- a destination from another app or screen

    /**
     * Read a destination out of the intent that opened the screen. Only this app can send one (the screen is
     * not exported): Find my scooter, or NavigateEntryActivity passing on what another app handed over, marked
     * EXTRA_EXTERNAL. An intent replayed from the Recents list is not read again: its destination is an old one.
     */
    private void incoming(Intent i) {
        if (i == null || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return;
        double lat = Double.NaN, lon = Double.NaN;
        String name = "", query = "";
        boolean tried = false, external = false, parked = false;
        try {
            external = i.getBooleanExtra(EXTRA_EXTERNAL, false);
            if (i.hasExtra(EXTRA_QUERY)) {
                tried = true;
                query = Places.cleanQuery(i.getStringExtra(EXTRA_QUERY));
            } else if (i.hasExtra(EXTRA_LAT) && i.hasExtra(EXTRA_LON)) {
                tried = true;
                lat = i.getDoubleExtra(EXTRA_LAT, Double.NaN);
                lon = i.getDoubleExtra(EXTRA_LON, Double.NaN);
                name = i.getStringExtra(EXTRA_NAME) == null ? "" : i.getStringExtra(EXTRA_NAME);
                parked = !external && i.getBooleanExtra(EXTRA_PARKED, false);
            } else if (i.getBooleanExtra(EXTRA_EMPTY, false)) tried = true;
        } catch (RuntimeException e) {          // an intent built to break its reader
            lat = Double.NaN;
            query = "";
        }
        if (!tried) return;
        if (!query.isEmpty()) {
            // words, no coordinates ("geo:0,0?q=an address", shared text): into the search box; the user presses search
            searchPreset = query;
            search = null;              // in place of what is typed there
            found = new ArrayList<>();
            searchMessage = "Press search.";
            note = "";
            if (!source.active()) dropPlan();
            // the page of a running navigation has no search box: without a question the words would seem lost
            else if (!Geocoder.isPresent()) ask("This phone has no place search.", query, null, null);     // nothing to stop it for
            else ask("Stop navigation to search?", query, "Stop", () -> { source.stop(); source.clearEnded(); render(); });
            return;
        }
        if (!Geo.valid(lat, lon)) {
            if (source.active()) ask("No place in what was shared.", null, null, null);
            else { note = "No place in what was shared."; place.say(note); }
            return;
        }
        final double toLat = lat, toLon = lon;
        final String toName = external ? Places.externalLabel(name) : Places.cleanName(name);
        final boolean ext = external, park = parked;
        if (!source.active()) { setPlan(toLat, toLon, toName, ext, park); return; }
        // a label from another app says nothing about where it leads: the coordinates and where it came from go with it
        String what = title(toName, toLat, toLon);
        if (ext) what += (toName.isEmpty() ? "" : "\n" + Places.coordinates(toLat, toLon)) + "\nFrom another app";
        ask("Replace the current navigation?", what, "Replace", () -> { source.stop(); setPlan(toLat, toLon, toName, ext, park); });
    }

    /** A question about what was handed over during a navigation; without a yes, only a message. One at a time: a second hand-over replaces the first one's dialog. */
    private void ask(String title, String message, String yes, Runnable then) {
        if (replaceDialog != null) { try { replaceDialog.dismiss(); } catch (RuntimeException ignored) {} }
        AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title).setMessage(message)
                .setNegativeButton(yes == null ? "OK" : "Keep", null).setOnDismissListener(d -> { if (replaceDialog == d) replaceDialog = null; });
        if (yes != null) b.setPositiveButton(yes, (d, w) -> then.run());
        replaceDialog = b.show();
    }

    // ---------------------------------------------------------------- the phone's position while choosing and planning

    private void listen() {
        if (listening || !started || lm == null || !ParkedSpot.hasPermission(this)) return;
        try {
            here = ParkedSpot.better(ParkedSpot.usable(here), ParkedSpot.usable(ParkedSpot.lastKnown(this, lm)));
            // a destination that arrived before any position (Find my scooter, a link from another app) gets its route now
            preview(false);
            for (String prov : ParkedSpot.providers(this, lm)) {
                try {
                    lm.requestLocationUpdates(prov, UPDATE_MS, 0f, onLocation, Looper.getMainLooper());
                    listening = true;
                } catch (SecurityException | IllegalArgumentException ignored) {      // this provider is not for us
                }
            }
        } catch (RuntimeException e) {
            android.util.Log.w(DashService.TAG, "navigate: " + e.getClass().getSimpleName());
        }
    }

    private void unlisten() {
        if (!listening || lm == null) return;
        listening = false;
        try { lm.removeUpdates(onLocation); } catch (RuntimeException ignored) {}
    }

    // ---------------------------------------------------------------- plan

    private void savePlaces() { Config.p(this).edit().putString(PLACES, places.toJson()).apply(); }

    /** Before every change: the stored places as they are now, so a second instance of this screen loses nothing. */
    private void reloadPlaces() { places = loadPlaces(this); }

    private static String title(String name, double lat, double lon) { return name == null || name.isEmpty() ? Places.coordinates(lat, lon) : name; }

    private void setPlan(double lat, double lon, String name) { setPlan(lat, lon, name, false, false); }

    private void setPlan(double lat, double lon, String name, boolean external, boolean parked) {
        if (!Geo.valid(lat, lon)) return;
        cancelPreview();
        plan = new Plan(lat, lon, Places.cleanName(name), external, parked);
        note = "";
        source.clearEnded();
        startTapped = false;
        hideKeyboard();
        preview(true);
        render();
        map.fit();
        Ui.show(recenter, false);
    }

    private void dropPlan() {
        cancelPreview();
        plan = null;
        note = "";
        startTapped = false;
    }

    /**
     * A paused navigation is being taken up again ({@link OsmNavSource#resume}), from this screen or not. Main
     * thread. Before it starts (started = false): a preview that is running is cancelled. Once it is active:
     * the plan goes, as after Start.
     */
    static void navigationTaking(boolean started) {
        if (!started) { cancelPreview(); return; }
        plan = null;
        NavigateActivity a = current;
        if (a != null) { a.startTapped = false; a.note = ""; }
    }

    /** A new destination waits for Start here: a paused navigation does not go on by itself then. The way to the parked scooter is over at key on. Main thread. */
    static boolean planning() {
        NavigateActivity a = current;
        return Policy.planHoldsResume(plan != null && !plan.parked, a != null && a.started, SystemClock.elapsedRealtime() - leftAt);
    }

    /** "Resume" of a notification opened this screen and nothing was paused any more (the app had been ended since). */
    void pausedGone() {
        note = PAUSED_GONE;
        render();
        place.say(note);
    }
    static final String PAUSED_GONE = "The paused navigation is gone.";

    private static void cancelPreview() {
        previewGen++;
        Plan p = plan;
        if (p != null) p.busy = false;
        BRouterRouter r = RoutingFiles.routerIfReady();
        // never while a navigation is active: the router is then computing that ride's routes
        if (r != null && !OsmNavSource.get().active()) r.cancel();
    }

    /** Compute the route for the plan, off this thread. force = again although there is a result (the switches changed). */
    private void preview(boolean force) {
        final Plan p = plan;
        if (p == null || source.active()) return;
        if (force) {        // the old result goes also when there is no position yet: the first one then makes a new route
            cancelPreview();
            p.route = null;
            p.error = "";
            p.missing = new ArrayList<>();
            p.noData = p.near = false;
        }
        here = ParkedSpot.usable(here);
        long fromAge = SystemClock.elapsedRealtime() - p.fromAt;
        if (here == null) {                     // shown as "waiting for your position"; Start works without a preview
            if (!Parking.usable(fromAge)) p.near = false;       // that was hours ago
            return;
        }
        if (!force && p.busy) return;
        if (!force && (p.route != null || !p.error.isEmpty() || p.near)
                && !Preview.again(p.near, Geo.distance(p.fromLat, p.fromLon, here.getLatitude(), here.getLongitude()),
                        Geo.distance(here.getLatitude(), here.getLongitude(), p.lat, p.lon), fromAge, here.hasAccuracy() ? here.getAccuracy() : 0)) return;
        cancelPreview();
        final double fromLat = here.getLatitude(), fromLon = here.getLongitude();
        final long fromAt = SystemClock.elapsedRealtime() - ParkedSpot.ageMs(here);
        final boolean first = !Preview.keep(force, p.route != null);
        if (first) p.route = null;          // else it stays until the new one is there
        p.error = "";
        p.missing = new ArrayList<>();
        p.noData = false;
        p.near = Geo.distance(here.getLatitude(), here.getLongitude(), p.lat, p.lon) < OsmNavSource.ALREADY_THERE_M;
        if (p.near) { p.route = null; p.madeFrom(fromLat, fromLon, fromAt); return; }
        p.busy = true;
        p.maps = RoutingFiles.installedNames(this);
        final int gen = previewGen;
        final RouteOptions opts = OsmNavSource.options(this);
        final Context app = getApplicationContext();
        boolean ok = source.submit(() -> {
            Route r = null;
            RouteException err = null;
            try {
                BRouterRouter router = RoutingFiles.router(app);
                if (previewGen != gen) return;              // cancelled while it waited its turn
                if (router == null) err = new RouteException(RouteException.Reason.ERROR, "routing files could not be copied");
                else r = router.route(fromLat, fromLon, p.lat, p.lon, opts, null);
            } catch (RouteException e) {
                err = e;
            } catch (RuntimeException | Error e) {
                err = new RouteException(RouteException.Reason.ERROR, e.getClass().getSimpleName());
            }
            final Route route = r;
            final RouteException error = err;
            new Handler(Looper.getMainLooper()).post(() -> {
                if (plan != p || previewGen != gen) return;         // cancelled, or another destination since
                p.busy = false;
                p.madeFrom(fromLat, fromLon, fromAt);
                p.route = route;
                if (error != null) {
                    p.error = errorText(app, error);
                    p.missing = new ArrayList<>(error.missingTiles);
                    p.noData = error.reason == RouteException.Reason.NO_DATA;
                }
                NavigateActivity a = current;
                if (a != null && a.alive) { a.update(); if (route != null && Preview.fit(first, a.map.moved())) { a.map.fit(); Ui.show(a.recenter, false); } }
            });
        });
        if (!ok) { p.busy = false; p.route = null; p.madeFrom(fromLat, fromLon, fromAt); p.error = "No route computed. Try again."; }
    }

    /** A map that came while this screen is open (a download, a file added): the plan that lacked it is tried again, "No offline maps yet." goes. */
    private void mapsCame() {
        if (source.active()) return;
        Plan p = plan;
        boolean lacking = p != null && !p.busy && (p.noData || !p.missing.isEmpty());
        if (!lacking && !(p == null && noMapsShown)) return;
        boolean loading = MapDownloader.status(this).active();
        Set<String> has = new HashSet<>();
        for (RoutingFiles.Tile t : RoutingFiles.installed(this)) {
            // a download puts a map's street names in place after the map: a route made in between would have none
            if (t.names || !loading || PackSource.namesBytes(t.name) == 0) has.add(t.name);
        }
        if (Preview.mapCame(lacking, p == null ? has : p.maps, has)) preview(true);
        else if (p == null && !has.isEmpty()) render();
    }

    /** One line for a route that could not be computed; for missing map data it names the area. */
    private static String errorText(Context c, RouteException e) {
        switch (e.reason) {
            case NO_DATA: {
                Regions regions = RoutingFiles.regions(c);
                String area = regions == null || e.missingTiles.isEmpty() ? null : regions.nameFor(e.missingTiles.get(0));
                return area == null ? "Map for this area is not downloaded." : "Map not downloaded: " + area + ".";
            }
            case NO_ROUTE: return "No route to this place.";
            case TIMEOUT: return "The route took too long to compute.";
            case CANCELLED: return "";
            default: return "No route computed. Try again.";
        }
    }

    private void start() {
        Plan p = plan;
        if (p == null || startTapped) return;
        if (!ParkedSpot.hasFine(this)) { askLocation(); return; }
        startTapped = true;                     // a second tap does nothing
        // a preview still running is not wanted any more: stop it now, so the navigation's first route does not wait behind it
        final Route shown = p.route;            // also while a newer one is computed: the navigation drops it when the rider is too far from its beginning
        cancelPreview();
        if (!p.parked) {                        // the parked spot moves: it is never a "recent" place
            reloadPlaces();
            // a place another app handed over is kept by its coordinates: its label is never shown later as if it were the user's own
            places.addRecent(p.external ? "" : p.name, p.lat, p.lon);
            savePlaces();
        }
        if (!source.start(this, p.lat, p.lon, title(p.name, p.lat, p.lon), OsmNavSource.options(this), shown)) { startTapped = false; render(); return; }
        plan = null;
        note = "";
        searchPreset = searchMessage = "";
        found = new ArrayList<>();
        render();
        map.fit();
        Ui.show(recenter, false);
    }

    /** A button on the page: Android's question, or the app's page in the phone's settings when Android no longer asks. */
    private void askLocation() { Perms.requestOrOpen(this, REQ_LOCATION, ParkedSpot.permissions()); }

    // ---------------------------------------------------------------- the page

    private String mode() {
        boolean osm = Config.SOURCE_OSM.equals(Config.navSource(this));
        return (source.active() ? "nav" : plan != null ? "plan" : "choose") + osm + ParkedSpot.hasFine(this) + ParkedSpot.hasPermission(this)
                + Perms.locationOn(this) + Perms.saverStopsGps(this) + source.snapshot().ended + source.paused() + note;
    }

    private void render() {
        if (!alive) return;
        place.keep(this::build);
        int ended = source.snapshot().ended;
        if (ended != endShown && ended > OsmNavSource.END_STOPPED) place.say(endText(ended));
        endShown = ended;
    }

    private static String endText(int ended) { return ended == OsmNavSource.END_ARRIVED ? "You have arrived." : OsmNavSource.endText(ended); }

    private void build() {
        boolean typing = search != null && search.hasFocus();
        int cursor = search == null ? -1 : search.getSelectionStart();
        if (search != null) searchPreset = search.getText().toString();        // what is typed stays when the page is built again
        root.removeAllViews();
        if (mapFrame.getParent() != null) ((ViewGroup) mapFrame.getParent()).removeView(mapFrame);
        arrow = null;
        navDistance = navText = navRest = navHint = planSummary = searchState = null;
        gpsButton = startButton = missingButton = retryButton = null;
        results = null;
        search = null;
        arrowKey = "";
        shownMode = mode();
        OsmNavSource.Snapshot snap = source.snapshot();
        if (snap.active) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (snap.active) buildNavigating();
        else if (plan != null) buildPlan();
        else buildChoose(snap);
        if (search != null && cursor >= 0) {
            search.setSelection(Math.min(cursor, search.length()));
            if (typing) search.requestFocus();
        }
        root.addView(Ui.small(this, Osm.MAP_NOTE), Ui.block(this, 14));
        update();
    }

    private static final String SAVER = OsmNavSource.SAVER + " Switch it off or keep the screen on.";

    /** What stands in the way of a navigation, each with its one line and button. */
    private void blockers() {
        if (!Config.SOURCE_OSM.equals(Config.navSource(this))) {
            warn("Navigation is set to Google Maps.", "Use OpenStreetMap", v -> {
                SettingsActivity.setSource(this, true);
                render();
            });
        }
        if (!ParkedSpot.hasFine(this)) {
            boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions()), approx = ParkedSpot.hasPermission(this);
            warn((approx ? "Navigation needs precise location." : "Navigation needs location.") + (blocked ? " " + Perms.blockedLocationText(this) : ""),
                    blocked ? "Open the phone's settings" : approx ? "Allow precise location" : "Allow location", v -> askLocation());
        } else if (!Perms.locationOn(this)) {
            warn("Location is off.", "Open Location settings", v -> Perms.openLocationSettings(this));
        }
    }

    private void warn(String text, String button, View.OnClickListener l) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, text, Ui.T_SMALL, Ui.WARN, false));
        card.addView(Ui.secondary(this, button, l), Ui.block(this, 8));
        root.addView(card, Ui.block(this, 4));
    }

    private void buildNavigating() {
        LinearLayout head = Ui.row(this);
        arrow = new ImageView(this);
        arrow.setContentDescription("Next turn");      // update() names the turn
        head.addView(arrow, Ui.square(this, 112));
        LinearLayout col = Ui.column(this);
        col.setPadding(Ui.dp(this, 14), 0, 0, 0);
        navDistance = Ui.text(this, 34, Ui.TEXT, true);
        col.addView(navDistance);
        navText = Ui.text(this, Ui.T_HEAD, Ui.TEXT, false);
        col.addView(navText);
        head.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        root.addView(head, Ui.block(this, 4));
        navRest = Ui.text(this, Ui.T_BODY, Ui.DIM, false);
        root.addView(navRest, Ui.block(this, 6));
        navHint = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
        root.addView(navHint, Ui.block(this, 2));
        gpsButton = Ui.secondary(this, "Open Location settings", v -> Perms.openLocationSettings(this));
        root.addView(gpsButton, Ui.block(this, 6));
        root.addView(Ui.danger(this, "Stop", v -> { source.stop(); source.clearEnded(); render(); }), Ui.block(this, 8));
        root.addView(mapFrame, Ui.block(this, 10, 300));
        map.setFollow(true);
    }

    private void buildPlan() {
        final Plan p = plan;
        map.setFollow(false);
        root.addView(Ui.text(this, title(p.name, p.lat, p.lon), Ui.T_HEAD, Ui.TEXT, true), Ui.block(this, 4));
        // a label from another app says nothing about where it leads: the coordinates go with it
        if (p.external) root.addView(Ui.small(this, (p.name.isEmpty() ? "" : Places.coordinates(p.lat, p.lon) + " \u00B7 ") + "From another app"), Ui.block(this, 2));
        if (!note.isEmpty()) root.addView(Ui.text(this, note, Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 4));
        planSummary = Ui.text(this, Ui.T_BODY, Ui.DIM, false);
        planSummary.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(planSummary, Ui.block(this, 2));
        // the action directly under the summary: Start and Cancel, then what a failed plan offers, then the warnings and the map
        LinearLayout row = Ui.row(this);
        startButton = Ui.primary(this, "Start", v -> start());
        row.addView(Ui.oneLine(startButton), Ui.share(this, false));
        row.addView(Ui.oneLine(Ui.secondary(this, "Cancel", v -> { dropPlan(); render(); })), Ui.share(this, true));
        root.addView(row, Ui.block(this, 8));
        retryButton = Ui.secondary(this, "Try again", v -> { preview(true); update(); });
        root.addView(retryButton, Ui.block(this, 8));
        missingButton = Ui.secondary(this, MapsActivity.getLabel(this), v -> {
            Plan q = plan;
            if (q != null && !q.missing.isEmpty()) startActivity(MapsActivity.intent(this, q.missing));
            else startActivity(new Intent(this, MapsActivity.class));
        });
        root.addView(missingButton, Ui.block(this, 8));
        blockers();
        if (Perms.saverStopsGps(this)) warn(SAVER, "Open Battery Saver settings", v -> Perms.openSaverSettings(this));
        root.addView(mapFrame, Ui.block(this, 10, 280));
        LinearLayout avoid = Ui.card(this);
        avoid.addView(Ui.label(this, "Avoid"));
        avoidToggles(this, avoid, () -> { preview(true); update(); });
        root.addView(avoid, Ui.block(this, 12));
        root.addView(Ui.quiet(this, "Save as favorite", v -> saveFavourite(p)), Ui.block(this, 8));
        if (!p.saveNote.isEmpty()) root.addView(Ui.text(this, p.saveNote, Ui.T_SMALL, p.saveFailed ? Ui.WARN : Ui.OK, false), Ui.block(this, 2));
    }

    /** The three "avoid" switches, kept in the settings. Shared with Settings. */
    static void avoidToggles(Activity a, LinearLayout into, Runnable onChange) {
        String[][] rows = {{"Highways", OsmNavSource.AVOID_MOTORWAYS}, {"Tolls", OsmNavSource.AVOID_TOLLS}, {"Unpaved roads", OsmNavSource.AVOID_UNPAVED}};
        for (String[] r : rows) {
            into.addView(Ui.toggle(a, r[0], Config.flag(a, r[1]), (v, on) -> {
                Config.set(a, r[1], on);
                if (onChange != null) onChange.run();
            }));
        }
    }

    /** A paused navigation: where to, why it paused, Resume and Stop. Above everything else on the page. */
    private void pausedCard(OsmNavSource.Snapshot snap) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "Navigation paused", Ui.T_HEAD, Ui.TEXT, true));
        String why = OsmNavSource.pauseText(snap.pauseWhy), to = snap.destName == null ? "" : snap.destName;
        String line = to + (to.isEmpty() || why.isEmpty() ? "" : " \u00B7 ") + why;
        if (!line.isEmpty()) card.addView(Ui.text(this, line, Ui.T_SMALL, Ui.DIM, false));
        LinearLayout row = Ui.row(this);
        row.addView(Ui.oneLine(Ui.primary(this, "Resume", v -> {
            if (!ParkedSpot.hasFine(this)) { askLocation(); return; }
            boolean ok = false;
            try { ok = source.resume(this); } catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "resume: " + e.getClass().getSimpleName()); }
            if (!ok) note = "Could not resume.";
            render();
            if (ok) { map.fit(); Ui.show(recenter, false); } else place.say(note);
        })), Ui.share(this, false));
        row.addView(Ui.oneLine(Ui.danger(this, "Stop", v -> { source.stop(); source.clearEnded(); note = ""; render(); })), Ui.share(this, true));
        card.addView(row, Ui.block(this, 8));
        root.addView(card, Ui.block(this, 4));
    }

    private void buildChoose(OsmNavSource.Snapshot snap) {
        map.setFollow(false);
        if (snap.paused) pausedCard(snap);
        if (snap.ended > OsmNavSource.END_STOPPED) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.text(this, endText(snap.ended), Ui.T_BODY, snap.ended == OsmNavSource.END_ARRIVED ? Ui.OK : Ui.WARN, false));
            if (snap.ended == OsmNavSource.END_NO_DATA)
                card.addView(Ui.secondary(this, MapsActivity.getLabel(this), v -> startActivity(snap.missingTiles.isEmpty() ? new Intent(this, MapsActivity.class)
                        : MapsActivity.intent(this, snap.missingTiles))), Ui.block(this, 8));
            root.addView(card, Ui.block(this, 4));
        }
        if (!note.isEmpty()) root.addView(Ui.text(this, note, Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 4));
        blockers();
        noMapsShown = RoutingFiles.installedNames(this).isEmpty();
        if (noMapsShown) {
            warn("No offline maps yet.", "Offline maps", v -> startActivity(new Intent(this, MapsActivity.class)));
        }
        if (Geocoder.isPresent()) {
            search = Ui.input(this, "Search a place", 1);
            search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            if (!searchPreset.isEmpty()) { search.setText(searchPreset); search.setSelection(search.getText().length()); }
            search.setOnEditorActionListener((v, action, ev) -> {
                if (action != EditorInfo.IME_ACTION_SEARCH && action != EditorInfo.IME_ACTION_DONE && action != EditorInfo.IME_NULL) return false;
                if (ev != null && ev.getAction() != android.view.KeyEvent.ACTION_DOWN) return true;
                search(v.getText().toString());
                return true;
            });
            // the field and a Search button beside it (the keyboard's search key does the same)
            LinearLayout box = Ui.row(this);
            box.addView(search, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            Button go = Ui.primary(this, "Search", v -> { if (search != null) search(search.getText().toString()); });
            LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            gp.leftMargin = Ui.dp(this, 8);
            box.addView(Ui.oneLine(go), gp);
            root.addView(box, Ui.block(this, 8));
            searchState = Ui.text(this, searchMessage, Ui.T_SMALL, Ui.DIM, false);
            searchState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            root.addView(searchState, Ui.block(this, 4));
            results = Ui.column(this);
            root.addView(results);
            showResults();
        } else {
            root.addView(Ui.small(this, "This phone has no place search."), Ui.block(this, 8));
        }
        root.addView(Ui.small(this, "Pick on map: long-press a place."), Ui.block(this, 6));
        root.addView(mapFrame, Ui.block(this, 4, 280));

        ParkedSpot.Spot spot = ParkedSpot.enabled(this) ? ParkedSpot.get(this) : null;
        if (spot != null) root.addView(Ui.secondary(this, Places.PARKED, v -> setPlan(spot.lat, spot.lon, Places.PARKED, false, true)), Ui.block(this, 12));

        List<Places.Place> favs = places.favourites();
        if (!favs.isEmpty()) {
            root.addView(Ui.label(this, "Favorites"), Ui.block(this, 16));
            for (Places.Place f : favs) {
                // the place, and beside it a visible control for rename and delete (a long press does the same)
                LinearLayout line = Ui.row(this);
                Button b = Ui.secondary(this, f.name, v -> setPlan(f.lat, f.lon, f.name));
                b.setOnLongClickListener(v -> { editFavourite(f); return true; });
                line.addView(Ui.oneLine(b), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
                Button more = Ui.quiet(this, "\u22EE", v -> editFavourite(f));
                more.setContentDescription("Rename or delete " + f.name);
                more.setMinWidth(Ui.dp(this, Ui.TAP));
                more.setMinimumWidth(Ui.dp(this, Ui.TAP));
                line.addView(more, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                root.addView(line, Ui.block(this, 6));
            }
        }
        List<Places.Place> recent = places.recent();
        if (!recent.isEmpty()) {
            root.addView(Ui.label(this, "Recent"), Ui.block(this, 16));
            for (Places.Place r : recent) root.addView(Ui.secondary(this, title(r.name, r.lat, r.lon), v -> setPlan(r.lat, r.lon, r.name)), Ui.block(this, 6));
            root.addView(Ui.quiet(this, "Clear recent", v -> { reloadPlaces(); places.clearRecent(); savePlaces(); render(); }), Ui.block(this, 4));
        }
        if (!places.isEmpty()) root.addView(Ui.quiet(this, "Clear all places", v -> clearAll()), Ui.block(this, 4));
    }

    /** Everything that changes without the page changing shape: texts, the arrow, the marks on the map. UI thread. */
    private void update() {
        if (!alive) return;
        if (!mode().equals(shownMode)) { render(); return; }
        OsmNavSource.Snapshot s = source.snapshot();
        map.setMiles(Config.dashMiles(this));
        if (s.active) {
            NavState n = s.state;
            String key = n.maneuver + "/" + n.roundaboutExit;
            if (arrow != null && !key.equals(arrowKey)) {
                arrowKey = key;
                Bitmap b = NavRenderer.maneuverArrow(n.maneuver == 0 ? dev.hodegos.route.Maneuver.WAITING : n.maneuver, n.roundaboutExit);
                arrow.setImageBitmap(b);
            }
            if (navDistance != null) {
                String d = n.distanceToTurnMeters >= 0 ? n.distanceLabel() : "";
                navDistance.setText(d);
                Ui.show(navDistance, !d.isEmpty());
            }
            // "Turn left · Mill Road"; the arrow says the same to a screen reader
            String turn = dev.hodegos.route.Maneuver.text(n.maneuver, n.roundaboutExit), road = n.nextRoad == null ? "" : n.nextRoad;
            String line = dev.hodegos.route.RoadText.line(turn, road);
            if (navText != null) { navText.setText(line); Ui.show(navText, !line.isEmpty()); }
            if (arrow != null) arrow.setContentDescription(turn.isEmpty() ? "Next turn" : turn);
            StringBuilder rest = new StringBuilder();
            for (String part : new String[] {n.remainingDistance, n.remainingTime, n.eta}) {
                if (part == null || part.isEmpty()) continue;
                if (rest.length() > 0) rest.append(" \u00B7 ");
                rest.append(part);
            }
            if (navRest != null) { navRest.setText(rest.toString()); Ui.show(navRest, rest.length() > 0); }
            long now = SystemClock.elapsedRealtime();
            String hint = "";
            if (s.gpsOff) hint = "Location is off.";
            else if (!s.hasFix) hint = now - s.startedAt > GPS_SLOW_MS ? "Still waiting for GPS. It works best under open sky." : "";
            else if (now - s.fixAt > GPS_LOST_MS && s.status != NavSession.Status.ARRIVED) hint = "No GPS signal.";
            if (!s.gpsOff && Perms.saverStopsGps(this)) hint += (hint.isEmpty() ? "" : "\n") + SAVER;
            // not in the first seconds: the dash service takes the "location" type on a moment after Start
            if (!s.backgroundOk && now - s.startedAt > 3000) hint += (hint.isEmpty() ? "" : "\n") + "Keep this screen open.";
            DashService svc = DashService.get();
            if (svc == null || !svc.isConnected()) hint += (hint.isEmpty() ? "" : "\n") + "Dash not connected: directions show here only.";
            if (navHint != null) { navHint.setText(hint); Ui.show(navHint, !hint.isEmpty()); }
            if (gpsButton != null) Ui.show(gpsButton, s.gpsOff);
            showRoute(s.route);
            map.setPin(s.destLat, s.destLon, 0);
            if (s.hasFix) map.setDot(s.lat, s.lon, s.accuracy); else map.clearDot();
            map.setContentDescription("Map with the route. " + line);
            return;
        }
        if (here != null && ParkedSpot.hasPermission(this)) map.setDot(here.getLatitude(), here.getLongitude(), here.hasAccuracy() ? here.getAccuracy() : 0);
        else map.clearDot();
        Plan p = plan;
        if (p == null) {
            showRoute(null);
            map.clearPin();
            map.setContentDescription("Map. Long-press to choose a place.");
            return;
        }
        map.setPin(p.lat, p.lon, 0);
        showRoute(p.route);
        String text;
        boolean bad = false;
        if (p.near) { text = OsmNavSource.endText(OsmNavSource.END_ALREADY_THERE); bad = true; }
        else if (p.busy && p.route == null) text = "Finding route\u2026";
        else if (!p.error.isEmpty()) { text = p.error; bad = true; }
        else if (p.route != null) {
            text = OsmNavSource.summary(this, p.route);
            // the nearest road is some way from the place: say so before the rider sets off
            if (p.route.endsFarFromDestination()) {
                text += "\nEnds " + dev.hodegos.geo.Units.distance(p.route.endGapM, Config.dashMiles(this)) + " from the place";
                bad = true;
            }
        }
        else text = ParkedSpot.hasPermission(this) ? "Waiting for your position\u2026" : "";
        if (planSummary != null) {
            planSummary.setTextColor(bad ? Ui.WARN : Ui.DIM);
            Ui.say(planSummary, text);
        }
        boolean noMap = p.noData || !p.missing.isEmpty(), failed = !p.error.isEmpty();
        if (missingButton != null) Ui.show(missingButton, noMap);
        // no route, a timeout, an error: Start would only fail again; "Try again" computes the route once more
        if (retryButton != null) Ui.show(retryButton, failed && !noMap && !p.busy);
        if (startButton != null) startButton.setEnabled(!startTapped && !p.near && !noMap && !failed && Config.SOURCE_OSM.equals(Config.navSource(this)));
        map.setContentDescription("Map with the route to " + title(p.name, p.lat, p.lon));
    }

    private void showRoute(Route r) {
        if (r == routeShown) return;
        routeShown = r;
        if (r == null) { map.setRoute(null, null); return; }
        double[] la = new double[r.size()], lo = new double[r.size()];
        for (int i = 0; i < la.length; i++) { la[i] = r.lat(i); lo[i] = r.lon(i); }
        map.setRoute(la, lo);
    }

    // ---------------------------------------------------------------- search (the phone's own place search)

    private void hideKeyboard() {
        try {
            View f = getCurrentFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (f != null && imm != null) imm.hideSoftInputFromWindow(f.getWindowToken(), 0);
        } catch (RuntimeException ignored) {}
    }

    /** One search, when the keyboard's search key is pressed; nothing is looked up while typing. The text is never logged. */
    private void search(String text) {
        final String q = text == null ? "" : text.trim();
        if (q.length() < 2) { searchSay("Type at least two letters.", false); return; }
        hideKeyboard();
        // coordinates typed in need no search
        GeoUri typed = GeoUri.parse(q);
        if (typed != null) { setPlan(typed.lat, typed.lon, typed.label == null ? "" : typed.label); return; }
        final int gen = ++searchGen;
        found = new ArrayList<>();
        searchSay("Searching\u2026", false);
        showResults();
        final Location near = here;
        final Geocoder g = new Geocoder(getApplicationContext(), Locale.getDefault());
        if (Build.VERSION.SDK_INT >= 33) {
            lookup33(g, q, near, near != null, gen);
            return;
        }
        Thread t = new Thread(() -> {
            List<Address> out = null;
            boolean failed = false;
            try {
                if (near != null) {
                    double[] box = GeoUri.searchBox(near.getLatitude(), near.getLongitude());
                    out = g.getFromLocationName(q, MAX_RESULTS, box[0], box[1], box[2], box[3]);
                }
                if (out == null || out.isEmpty()) out = g.getFromLocationName(q, MAX_RESULTS);
            } catch (java.io.IOException | RuntimeException e) {
                failed = true;
            }
            final List<Address> res = out;
            final boolean err = failed;
            ui.post(() -> searched(gen, res, err));
        }, "hodegos-search");
        t.setDaemon(true);
        t.start();
    }

    /** Android 13+: the search that calls back. Near the phone first; with nothing found there, everywhere. */
    @android.annotation.TargetApi(33)
    private void lookup33(Geocoder g, String q, Location near, boolean boxed, int gen) {
        Geocoder.GeocodeListener l = new Geocoder.GeocodeListener() {
            @Override public void onGeocode(List<Address> list) {
                ui.post(() -> {
                    if (gen != searchGen || !alive) return;
                    if ((list == null || list.isEmpty()) && boxed) lookup33(g, q, near, false, gen);
                    else searched(gen, list, false);
                });
            }
            @Override public void onError(String message) { ui.post(() -> searched(gen, null, true)); }
        };
        try {
            if (boxed) {
                double[] box = GeoUri.searchBox(near.getLatitude(), near.getLongitude());       // the rough area, never the position
                g.getFromLocationName(q, MAX_RESULTS, box[0], box[1], box[2], box[3], l);
            } else g.getFromLocationName(q, MAX_RESULTS, l);
        } catch (RuntimeException e) {
            searched(gen, null, true);
        }
    }

    private void searched(int gen, List<Address> list, boolean failed) {
        if (gen != searchGen || !alive) return;
        found = new ArrayList<>();
        if (list != null) for (Address a : list) {
            try { if (a != null && a.hasLatitude() && a.hasLongitude() && Geo.valid(a.getLatitude(), a.getLongitude())) found.add(a); }
            catch (RuntimeException ignored) {}
        }
        searchSay(failed ? "Search needs internet. Pick a favorite or long-press the map." : found.isEmpty() ? "Nothing found." : "", failed || found.isEmpty());
        showResults();
        // the page may be another one by now: a favorite was picked, or navigation started
        if (results != null && !found.isEmpty()) place.say(found.size() == 1 ? "1 place found." : found.size() + " places found.");
    }

    private void searchSay(String msg, boolean warn) {
        searchMessage = msg;
        if (searchState == null) return;
        searchState.setTextColor(warn ? Ui.WARN : Ui.DIM);
        Ui.say(searchState, msg);
    }

    private static String label(Address a) {
        String line = null;
        try { line = a.getMaxAddressLineIndex() >= 0 ? a.getAddressLine(0) : null; } catch (RuntimeException ignored) {}
        if (line == null || line.trim().isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (String part : new String[] {a.getFeatureName(), a.getLocality(), a.getAdminArea(), a.getCountryName()}) {
                if (part == null || part.isEmpty() || sb.indexOf(part) >= 0) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(part);
            }
            line = sb.toString();
        }
        line = line.replaceAll("\\s+", " ").trim();
        return line.length() > 90 ? line.substring(0, 90) + "\u2026" : line;
    }

    private void showResults() {
        if (results == null) return;
        results.removeAllViews();
        if (searchState != null) Ui.show(searchState, !searchMessage.isEmpty());
        for (Address a : found) {
            final String name = label(a);
            final double lat = a.getLatitude(), lon = a.getLongitude();
            // the words and the results stay, so Back from the wrong one shows the others
            Button b = Ui.secondary(this, name.isEmpty() ? Places.coordinates(lat, lon) : name, v -> setPlan(lat, lon, name));
            b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            results.addView(b, Ui.block(this, 6));
        }
    }

    // ---------------------------------------------------------------- favorites

    private void saveFavourite(Plan p) {
        String[] names = {Places.HOME, Places.WORK, "Another name\u2026"};
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Save as")
                .setItems(names, (d, which) -> {
                    if (which < 2) { keepFavourite(names[which], p); return; }
                    askName("Name this place", p.external ? "" : p.name, n -> { keepFavourite(n, p); return ""; });
                }).setNegativeButton("Cancel", null).show();
    }

    /** The name may stand for another place already: that one goes only after a yes. */
    private void keepFavourite(String name, Plan p) {
        reloadPlaces();
        Places.Place old = places.replacedBy(name, p.lat, p.lon);
        if (old == null) { putFavourite(name, p); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Replace " + old.name + "?")
                .setMessage("It is saved for another place.")
                .setPositiveButton("Replace", (d, w) -> putFavourite(name, p)).setNegativeButton("Cancel", null).show();
    }

    private void putFavourite(String name, Plan p) {
        reloadPlaces();
        p.saveFailed = !places.setFavourite(name, p.lat, p.lon);
        if (!p.saveFailed) { savePlaces(); p.saveNote = "Saved as " + places.favourite(name).name + "."; }
        else p.saveNote = places.favouritesFull(name) ? "Could not save: " + Places.MAX_FAVOURITES + " favorites is the limit. Delete one first."
                : "Could not save: give it a name.";
        render();
        place.say(p.saveNote);
    }

    /** Recent places and favorites. */
    private void clearAll() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Clear all places?")
                .setMessage("Deletes recent places and favorites. Offline maps stay.")
                .setPositiveButton("Clear", (d, w) -> {
                    places = new Places();
                    savePlaces();
                    note = "";
                    render();
                }).setNegativeButton("Cancel", null).show();
    }

    /** Takes the name and returns "", or says why not: the dialog stays open with that. */
    private interface Named { String name(String n); }

    private void askName(String title, String preset, Named then) {
        EditText ed = new EditText(this);
        ed.setSingleLine(true);
        ed.setText(preset == null ? "" : preset);
        ed.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(Places.MAX_NAME)});
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), 0);
        box.addView(ed);
        TextView msg = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
        msg.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        Ui.show(msg, false);
        box.addView(msg);
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title).setView(box)
                .setPositiveButton("Save", null).setNegativeButton("Cancel", null).show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String n = Places.cleanName(ed.getText().toString()), why = n.isEmpty() ? "Type a name." : then.name(n);
            if (why.isEmpty()) { d.dismiss(); return; }
            Ui.show(msg, true);
            msg.setText(why);
        });
    }

    private void editFavourite(Places.Place f) {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(f.name)
                .setItems(new String[] {"Rename", "Delete"}, (d, which) -> {
                    if (which == 0) askName("Rename", f.name, n -> {
                        reloadPlaces();
                        String why = places.renameRefused(f.name, n);
                        if (!why.isEmpty()) return why;
                        if (places.renameFavourite(f.name, n)) savePlaces();
                        render();
                        return "";
                    });
                    else { reloadPlaces(); places.deleteFavourite(f.name); savePlaces(); render(); }
                }).setNegativeButton("Cancel", null).show();
    }
}
