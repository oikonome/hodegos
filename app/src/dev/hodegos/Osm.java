package dev.hodegos;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.LinearLayout;

/**
 * The one door between the rest of the app and offline navigation on OpenStreetMap data (routing, offline
 * maps, the map picture). Everything outside the offline-navigation classes goes through here.
 */
final class Osm {
    /** Said where a map is ("Find my scooter", "Navigate"): it is drawn on the phone from the downloaded maps. */
    static final String MAP_NOTE = "The map is drawn on your phone from your offline maps. Nothing is fetched for it.";

    private Osm() {}

    /** Offline navigation is part of this build. */
    static final boolean AVAILABLE = true;
    /** The name navigation states from this source carry. */
    static final String SOURCE = OsmNavSource.SOURCE;

    /** Something the Home screen shows about an offline navigation has changed. Any thread. */
    interface Listener { void onOsmNav(); }

    /** What Home shows. */
    static final class Info {
        boolean active, paused;
        String destName = "";
    }

    private static final java.util.Map<Listener, OsmNavSource.Listener> LISTENERS = new java.util.HashMap<>();

    static void addListener(Listener l) {
        OsmNavSource.Listener inner = l::onOsmNav;
        synchronized (LISTENERS) { LISTENERS.put(l, inner); }
        OsmNavSource.get().addListener(inner);
    }

    static void removeListener(Listener l) {
        OsmNavSource.Listener inner;
        synchronized (LISTENERS) { inner = LISTENERS.remove(l); }
        if (inner != null) OsmNavSource.get().removeListener(inner);
    }

    static Info info() {
        OsmNavSource.Snapshot s = OsmNavSource.get().snapshot();
        Info i = new Info();
        i.active = s.active;
        i.paused = s.paused;
        i.destName = s.destName == null ? "" : s.destName;
        return i;
    }

    // ---------------------------------------------------------------- a running navigation
    static boolean active() { return OsmNavSource.get().active(); }
    static boolean paused() { return OsmNavSource.get().paused(); }
    static boolean mayAutoResume() { return OsmNavSource.get().mayAutoResume(); }
    static void stop() { OsmNavSource.get().stop(); }
    static void clearEnded() { OsmNavSource.get().clearEnded(); }
    static boolean resume(Context c) { return OsmNavSource.get().resume(c); }
    static String[] notificationLines() { return OsmNavSource.get().notificationLines(); }
    static boolean wantsLocation(Context c) { return OsmNavSource.wantsLocation(c); }

    // ---------------------------------------------------------------- what the app and the dash service tell it
    static void appStarted(Context c) { OsmNavSource.get().appStarted(c); }
    static void screensShown() { OsmNavSource.get().screensShown(); }
    static void screensGone() { OsmNavSource.get().screensGone(); }
    static void serviceGone() { OsmNavSource.get().serviceGone(); }
    static void keyOff() { OsmNavSource.get().keyOff(); }
    static void keyOn() { OsmNavSource.get().keyOn(); }
    static void dashConnected(Context c) { OsmNavSource.get().dashConnected(c); }

    /** The Navigate screen, opened by "Resume" of the "Navigation paused" notification: now that a screen is in front, go on. */
    static void activityResumed(Activity a) {
        Intent i = a instanceof NavigateActivity ? a.getIntent() : null;
        if (i == null || !OsmNavSource.ACTION_RESUME.equals(i.getAction())) return;
        i.setAction(null);          // once: not again when the screen comes back from behind another
        OsmNavSource nav = OsmNavSource.get();
        if (nav.resume(a) || nav.paused()) return;      // going on, or still paused (location is not allowed)
        // nothing was paused: the notification is from a process that ended, or older than 12 hours
        OsmNavSource.cancelPausedNotice(a);
        ((NavigateActivity) a).pausedGone();
    }

    // ---------------------------------------------------------------- screens
    static void openNavigate(Context c) { NavigateActivity.open(c); }
    static void openParked(Context c, double lat, double lon) { NavigateActivity.openParked(c, lat, lon); }
    static Intent navigateIntent(Context c) { return new Intent(c, NavigateActivity.class); }
    static void openMaps(Activity a, boolean aroundMe) {
        Intent i = new Intent(a, MapsActivity.class);
        if (aroundMe) i.putExtra(MapsActivity.EXTRA_AROUND, true);
        a.startActivity(i);
    }
    static String aroundLabel(Context c) { return MapsActivity.aroundLabel(c); }
    /** The "avoid motorways / tolls / ..." switches of the route options, into a settings card. */
    static void avoidToggles(Activity a, LinearLayout into) { NavigateActivity.avoidToggles(a, into, null); }

    // ---------------------------------------------------------------- what is on the phone
    static long installedBytes(Context c) {
        long bytes = 0;
        for (RoutingFiles.Tile t : RoutingFiles.installed(c)) bytes += t.bytes;
        return bytes;
    }
    static int installedFiles(Context c) { return RoutingFiles.installed(c).size(); }
    static int pendingDownloads(Context c) { return MapDownloader.pending(c); }
    static String size(long bytes) { return dev.hodegos.route.Downloads.size(bytes); }
    /** The parked spot was deleted: the recent place the Navigate screen keeps of it goes too. */
    static void forgetParked(Context c) { NavigateActivity.forgetParked(c); }

    // ---------------------------------------------------------------- the map picture
    /** A map with a pin (the parked spot) and a dot (the phone). */
    static MapPanel map(Activity a) { return new MapPanel(a); }

    static final class MapPanel {
        private final TileStore tiles;
        private final MapView map;

        MapPanel(Activity a) {
            MapView[] m = new MapView[1];
            tiles = new TileStore(a, () -> { if (m[0] != null) m[0].postInvalidate(); });
            map = m[0] = new MapView(a, tiles);
        }
        View view() { return map; }
        /** The credit the map's license asks for; a tap runs the listener. */
        View credit(Activity a, View.OnClickListener l) {
            android.widget.FrameLayout c = Ui.mapCredit(a, l);
            map.setCredit(c);
            return c;
        }
        String copyrightUrl() { return dev.hodegos.geo.Tiles.COPYRIGHT_URL; }
        void setOnMoved(Runnable r) { map.setOnMoved(r); }
        void setMiles(boolean m) { map.setMiles(m); }
        void setPin(double lat, double lon, float accuracy) { map.setPin(lat, lon, accuracy); }
        void clearPin() { map.clearPin(); }
        void setDot(double lat, double lon, float accuracy) { map.setDot(lat, lon, accuracy); }
        void clearDot() { map.clearDot(); }
        boolean hasMarks() { return map.hasMarks(); }
        void fit() { map.fit(); }
        void close() { tiles.close(); }
    }
}
