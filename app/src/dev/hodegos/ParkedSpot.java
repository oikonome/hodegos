package dev.hodegos;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import dev.hodegos.geo.Geo;
import dev.hodegos.geo.Parking;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * "Remember where I parked" (Find my scooter): the phone's position at the moment the dash is switched off
 * or its link drops, kept in the app's settings. Only the latest spot is kept, only while the feature is
 * on, and only with the location permission. The user switches it on in Find my scooter or in Settings; the setup
 * wizard switches it on when precise location is allowed there (unless the user has already used the switch),
 * and says so on that page.
 *
 * Privacy: the spot and every position this class sees stay on the phone. Nothing here writes a position to
 * a log or to a problem report (the report says only whether the feature is on
 * and whether a spot is saved), and nothing here uses the network.
 *
 * Where the position comes from: Android's own LocationManager (no Google Play services). A position the
 * phone already has is used when it is ten seconds old at most and good; otherwise one new position is asked
 * for, with a time limit. When none comes, a position up to five minutes old stands in and the spot is saved
 * as "rough": the screen then says "approximate" instead of an accuracy that was only true back then. All of
 * it runs on this class's own thread, never on a thread of the dash link, and no failure here reaches the link.
 *
 * When no spot could be saved, that and the reason are kept ({@link #MISSED_AT}, never a position) until the
 * next spot is saved, and the Find screen says so.
 */
final class ParkedSpot {
    private ParkedSpot() {}

    static final String ON = "park_on", LAT = "park_lat", LON = "park_lon", ACC = "park_acc", AT = "park_at", ROUGH = "park_rough",
            MISSED_AT = "park_missed_at", MISSED_WHY = "park_missed_why";
    private static final String TAG = DashService.TAG;

    /** What the feature does with the position. Shown wherever it is switched on (Find my scooter, Settings). */
    static final String PRIVACY = "Saves the phone's location when you park. It stays on this phone.";

    /** With approximate location only: how far off the spot can be, in the dash's unit. */
    static String approxNote(Context c) {
        return "With approximate location, the spot can be off by " + (Config.dashMiles(c) ? "a mile" : "1 km") + " or more.";
    }

    /** A saved spot. */
    static final class Spot {
        final double lat, lon;
        /** Metres; 0 = the phone did not say. */
        final float accuracy;
        final long at;
        /** A stand-in position from before the scooter stopped (see the class comment): no accuracy is claimed for it. */
        final boolean rough;
        Spot(double lat, double lon, float accuracy, long at, boolean rough) { this.lat = lat; this.lon = lon; this.accuracy = accuracy; this.at = at; this.rough = rough; }
    }

    /** A position for the parked spot, and whether it is only a stand-in. */
    static final class Fix {
        final Location location;
        final boolean rough;
        Fix(Location location, boolean rough) { this.location = location; this.rough = rough; }
    }

    static boolean enabled(Context c) { return Config.flag(c, ON); }

    /** Switching it off also forgets the spot: nothing about where the user was stays behind. */
    static void setEnabled(Context c, boolean on) {
        Config.set(c, ON, on);
        if (!on) forget(c);
        DashService.locationUseChanged();
    }

    static boolean hasFine(Context c) { return Perms.granted(c, Manifest.permission.ACCESS_FINE_LOCATION); }

    /** Precise or approximate: either lets the feature work (approximate is off by a few hundred metres or more). */
    static boolean hasPermission(Context c) { return hasFine(c) || Perms.granted(c, Manifest.permission.ACCESS_COARSE_LOCATION); }

    /** Location "all the time": the spot is saved also when Android started Hodegos in the background at key on. */
    static boolean hasAlways(Context c) {
        return Build.VERSION.SDK_INT < 29 || Perms.granted(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION);
    }

    static final String ALWAYS = "Hodegos collects location data to save where you parked, even when the app is closed or not in use. "
            + "Hodegos stops while the scooter is parked and starts again by itself when you turn the key on. To save your next "
            + "parking spot without opening Hodegos first, allow location \"all the time\". For this, location is used only at the moment "
            + "the key is turned off or the dash disconnects. The spot stays on this phone.";

    /** Android 12+ wants both asked for together and lets the user choose "approximate". */
    static String[] permissions() { return new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}; }

    static Spot get(Context c) {
        SharedPreferences p = Config.p(c);
        if (!p.contains(LAT) || !p.contains(LON)) return null;
        try {
            double lat = Double.longBitsToDouble(p.getLong(LAT, 0)), lon = Double.longBitsToDouble(p.getLong(LON, 0));
            if (!Geo.valid(lat, lon)) return null;
            return new Spot(lat, lon, p.getFloat(ACC, 0), p.getLong(AT, 0), p.getBoolean(ROUGH, false));
        } catch (RuntimeException e) {      // a value of another type under these keys
            return null;
        }
    }

    static boolean saved(Context c) { return get(c) != null; }

    /** Save the spot. rough = a stand-in position (no accuracy is shown for it). A saved spot ends any "could not be saved" note. */
    static void set(Context c, double lat, double lon, float accuracy, long at, boolean rough) {
        if (!Geo.valid(lat, lon)) return;
        Config.p(c).edit().putLong(LAT, Double.doubleToRawLongBits(lat)).putLong(LON, Double.doubleToRawLongBits(lon))
                .putFloat(ACC, Float.isNaN(accuracy) || accuracy < 0 || rough ? 0 : accuracy).putLong(AT, at).putBoolean(ROUGH, rough)
                .remove(MISSED_AT).remove(MISSED_WHY).apply();
    }

    /**
     * Forget the spot, and with it everything that could still say where it was.
     */
    static void forget(Context c) {
        Config.p(c).edit().remove(LAT).remove(LON).remove(ACC).remove(AT).remove(ROUGH).remove(MISSED_AT).remove(MISSED_WHY).apply();
        Osm.forgetParked(c);
    }

    /** No spot could be saved just now: keep when and why (Parking.MISSED_*), for the Find screen. Never a position. */
    private static void missed(Context c, int why) {
        Config.p(c).edit().putLong(MISSED_AT, System.currentTimeMillis()).putInt(MISSED_WHY, why).apply();
    }

    /** When a spot last could not be saved; 0 = never, or a spot was saved since. */
    static long missedAt(Context c) {
        try { return Config.p(c).getLong(MISSED_AT, 0); } catch (RuntimeException e) { return 0; }
    }

    /** The Find screen's line about a spot that could not be saved, "" when there is none (wording: Parking.missedNote). */
    static String missedNote(Context c) {
        try {
            SharedPreferences p = Config.p(c);
            Spot s = get(c);
            return Parking.missedNote(p.getLong(MISSED_AT, 0), p.getInt(MISSED_WHY, Parking.MISSED_NONE), s == null ? 0 : s.at);
        } catch (RuntimeException e) {      // a value of another type under these keys
            return "";
        }
    }

    // ---------------------------------------------------------------- saving the spot when the dash goes away

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hodegos-park");
        t.setDaemon(true);
        return t;
    });

    /**
     * The dash was switched off or its link dropped: save where the phone is. Returns at once (any thread, the
     * link's among them); the position is fetched on this class's own thread. Does nothing unless the feature
     * is on. The log says that a spot was saved or why not, never where.
     */
    static void record(Context context, Runnable onSaved) {
        final Context c = context.getApplicationContext();
        try {
            if (!enabled(c)) return;
            if (!hasPermission(c)) {        // "only this time" ran out, or taken away since: the old spot must not pass for this one
                missed(c, Parking.MISSED_NOT_ALLOWED);
                DashService.logLine("parked spot not saved: location is not allowed");
                if (onSaved != null) onSaved.run();
                return;
            }
            worker.execute(() -> {
                PowerManager.WakeLock wake = null;
                try {
                    // the phone may be in a pocket with its screen off: stay awake for the few seconds this takes
                    PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:park");
                        wake.setReferenceCounted(false);
                        wake.acquire(Parking.FIX_TIMEOUT_MS + 5000);
                    }
                    long asked = System.currentTimeMillis();
                    Fix f = locate(c, Parking.FIX_TIMEOUT_MS);
                    if (!enabled(c)) return;                // switched off while this waited
                    if (f == null) {
                        // Android hands out no position to a service started in the background (no screen of the
                        // app was open since): say so on the Find screen, not only here
                        boolean background = !DashService.locationInBackground() && !App.screenVisible();
                        missed(c, background ? Parking.MISSED_BACKGROUND : Parking.MISSED_NO_LOCATION);
                        DashService.logLine("parked spot not saved: the phone gave no location"
                                + (background ? " (Hodegos was started in the background; open the app once before riding)" : ""));
                        if (onSaved != null) onSaved.run();     // an open Find screen shows the note
                        return;
                    }
                    Location l = f.location;
                    set(c, l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 0, asked, f.rough);
                    DashService.logLine(f.rough ? "parked spot saved (approximate: no fresh location)" : "parked spot saved");
                    if (onSaved != null) onSaved.run();
                } catch (Throwable t) {                     // never anything but a log line (and never the position)
                    Log.w(TAG, "parked spot: " + t.getClass().getSimpleName());
                } finally {
                    try { if (wake != null && wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "parked spot: " + e.getClass().getSimpleName());
        }
    }

    /** The providers to ask, best first: the phone's combined one (Android 12+), GPS (needs precise location), network. */
    static List<String> providers(Context c, LocationManager lm) {
        List<String> out = new ArrayList<>();
        List<String> on;
        try { on = lm.getProviders(true); } catch (RuntimeException e) { return out; }
        if (on == null) return out;
        if (Build.VERSION.SDK_INT >= 31 && on.contains(LocationManager.FUSED_PROVIDER)) out.add(LocationManager.FUSED_PROVIDER);
        if (hasFine(c) && on.contains(LocationManager.GPS_PROVIDER)) out.add(LocationManager.GPS_PROVIDER);
        if (on.contains(LocationManager.NETWORK_PROVIDER)) out.add(LocationManager.NETWORK_PROVIDER);
        return out;
    }

    static long ageMs(Location l) {
        if (l == null) return Long.MAX_VALUE;
        return Math.max(0, (android.os.SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1_000_000);
    }

    /**
     * The phone's position on the Find screen: the one to use after a new one arrived. The newest, so the screen follows
     * the phone; only a much worse one does not replace a position that is still seconds old (Parking.takeNewFix).
     * {@link #better} is not for this: it prefers the more accurate of two positions up to 30 s apart, which
     * would hold on to an old good position while walking.
     */
    static Location live(Location shown, Location fresh) {
        if (shown == null) return fresh;
        if (fresh == null) return shown;
        long ageShown = ageMs(shown);
        if (ageMs(fresh) > ageShown) return shown;          // another provider handing in an older position
        return Parking.takeNewFix(shown.hasAccuracy() ? shown.getAccuracy() : 0, ageShown, fresh.hasAccuracy() ? fresh.getAccuracy() : 0) ? fresh : shown;
    }

    /** The position a screen holds, null once it is over five minutes old (the screen was left open and the phone has moved on since). */
    static Location usable(Location l) { return l != null && Parking.usable(ageMs(l)) ? l : null; }

    /** Call run on the main thread whenever Location is switched on or off, until the receiver is unregistered: providers that were off get no listener. */
    static BroadcastReceiver onLocationSwitched(Context c, Runnable run) {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) { run.run(); }
        };
        c.registerReceiver(r, new IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION));
        return r;
    }

    /**
     * The better of two positions for the parked spot (which one to keep of those that came in while waiting):
     * a clearly newer one, else the more accurate one.
     */
    static Location better(Location a, Location b) {
        if (a == null) return b;
        if (b == null) return a;
        long ageA = ageMs(a), ageB = ageMs(b);
        if (Math.abs(ageA - ageB) > 30_000) return ageA < ageB ? a : b;
        float accA = a.hasAccuracy() ? a.getAccuracy() : 10_000, accB = b.hasAccuracy() ? b.getAccuracy() : 10_000;
        return accA <= accB ? a : b;
    }

    /** The newest position the phone already has, from any provider open to us; null when there is none. */
    static Location lastKnown(Context c, LocationManager lm) {
        Location best = null;
        for (String prov : providers(c, lm)) {
            try { best = better(best, lm.getLastKnownLocation(prov)); }
            catch (SecurityException | IllegalArgumentException ignored) {}       // this provider is not for us
        }
        return best;
    }

    /**
     * Of the positions the phone already has, the one to hold against a poor new one (Parking.keepRadius); null when
     * there is none. Not {@link #lastKnown}: there a cell tower's position from just now hides a GPS one 40 s old.
     */
    private static Location toKeep(Context c, LocationManager lm) {
        Location best = null;
        float bestM = Float.MAX_VALUE;
        for (String prov : providers(c, lm)) {
            try {
                Location l = lm.getLastKnownLocation(prov);
                if (l == null) continue;
                float m = Parking.keepRadius(l.hasAccuracy() ? l.getAccuracy() : 0, ageMs(l));
                if (m < bestM) { best = l; bestM = m; }
            } catch (SecurityException | IllegalArgumentException ignored) {}    // this provider is not for us
        }
        return best;
    }

    /**
     * Where the phone is now, waiting at most timeoutMs: a position it already has if that is ten seconds old
     * at most and good, else the first good one of the new positions asked from every provider, else the best
     * that came (unless one it had is still the better one: Parking.keepLast), else an older one (up to five
     * minutes), marked rough. Null when the phone gives none (location
     * off, not allowed in the background, no signal). Blocks: call it from a worker thread only.
     */
    static Fix locate(Context c, long timeoutMs) {
        // With only approximate location allowed, Android blurs every position to a couple of kilometres: none is
        // ever "good", so the first one is taken instead of waiting out the time limit for a better one.
        return locate(c, timeoutMs, hasFine(c) ? Parking.GOOD_ACCURACY_M : Float.MAX_VALUE);
    }

    /** The same, content with the first new position that is accurate to goodM (Float.MAX_VALUE: any). */
    static Fix locate(Context c, long timeoutMs, final float goodM) {
        if (!hasPermission(c)) return null;
        final LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;
        Location last = lastKnown(c, lm);
        if (last != null && (hasFine(c) ? Parking.freshEnough(ageMs(last), last.hasAccuracy() ? last.getAccuracy() : 0)
                : ageMs(last) <= Parking.FRESH_FIX_MS)) return new Fix(last, false);

        final Location keep = toKeep(c, lm);
        final long keepAge = ageMs(keep);       // now, not after the wait: the scooter stands still by then
        final Location[] got = new Location[1];
        final CountDownLatch good = new CountDownLatch(1);
        final long askedAt = android.os.SystemClock.elapsedRealtimeNanos();
        final java.util.function.Consumer<Location> take = l -> {
            if (l == null) return;
            // "a new position" may itself be one the phone had lying around: an old one does not count as new
            if (Parking.rough(Math.max(0, (askedAt - l.getElapsedRealtimeNanos()) / 1_000_000))) return;
            synchronized (got) { got[0] = better(got[0], l); }
            if (!l.hasAccuracy() ? goodM == Float.MAX_VALUE : l.getAccuracy() <= goodM) good.countDown();
        };
        List<String> provs = providers(c, lm);
        CancellationSignal cancel = new CancellationSignal();
        List<LocationListener> listeners = new ArrayList<>();
        int asked = 0;
        for (String prov : provs) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    lm.getCurrentLocation(prov, cancel, Runnable::run, take);
                } else {
                    LocationListener ll = new LocationListener() {
                        @Override public void onLocationChanged(Location l) { take.accept(l); }
                        @Override public void onStatusChanged(String p, int s, android.os.Bundle b) {}
                        @Override public void onProviderEnabled(String p) {}
                        @Override public void onProviderDisabled(String p) {}
                    };
                    listeners.add(ll);
                    lm.requestSingleUpdate(prov, ll, Looper.getMainLooper());
                }
                asked++;
            } catch (SecurityException | IllegalArgumentException ignored) {      // not for us, or gone meanwhile
            }
        }
        try {
            if (asked > 0) good.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try { cancel.cancel(); } catch (RuntimeException ignored) {}
            for (LocationListener ll : listeners) {
                try { lm.removeUpdates(ll); } catch (RuntimeException ignored) {}
            }
        }
        Location fresh;
        synchronized (got) { fresh = got[0]; }
        // (not where any position will do, or where Android blurs them all: goodM is Float.MAX_VALUE there)
        if (fresh != null && keep != null && goodM < Float.MAX_VALUE && Parking.keepLast(keep.getAccuracy(), keepAge,
                fresh.hasAccuracy() ? fresh.getAccuracy() : 0)) return new Fix(keep, Parking.rough(keepAge));
        if (fresh != null) return new Fix(fresh, false);
        // nothing new in time: the newest the phone has now (it may have got one meanwhile), as a rough stand-in
        Location old = better(last, lastKnown(c, lm));
        if (old == null || !Parking.usable(ageMs(old))) return null;
        long waited = Math.max(0, (android.os.SystemClock.elapsedRealtimeNanos() - askedAt) / 1_000_000);
        return new Fix(old, Parking.rough(Math.max(0, ageMs(old) - waited)));
    }
}
