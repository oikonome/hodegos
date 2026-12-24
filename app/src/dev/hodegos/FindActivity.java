package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.hodegos.geo.Geo;
import dev.hodegos.geo.Parking;
import java.time.ZoneId;
import java.util.Locale;

/**
 * Find my scooter: the spot where the scooter was parked and where the phone is now,
 * how far and in which direction that is, when it was parked, and the buttons "Blink the lights", "Open in
 * maps app", "Set parked spot to here" and "Forget parked spot".
 *
 * The parked spot is saved by {@link DashService} when the key goes off or the link drops ({@link ParkedSpot}),
 * and only while "Remember where I parked" is on. The user switches it on here or in Settings; the setup wizard
 * switches it on when precise location is allowed there (unless the user has already used the switch), and says
 * so on that page. While it is off this screen
 * explains the feature and offers the switch; blinking the lights works without it.
 *
 * Privacy: the spot and the phone's position are used on this screen and nowhere else. They are not logged.
 * "Open in maps app" hands the spot to the maps app the user picks, on the phone.
 */
public class FindActivity extends Activity implements DashService.Listener {
    private static final int REQ_LOCATION = 30;
    /** The phone's position is asked for this often while the screen is visible. */
    private static final long UPDATE_MS = 2000;

    private LinearLayout root;
    private KeepPlace place;
    private FrameLayout mapFrame;
    private Osm.MapPanel map;
    private TextView recenter;
    private Button navBtn;
    private TextView headline, detail, missedLine, blinkState;
    private Button openBtn, setBtn, forgetBtn;
    private String blinkText = "";
    private boolean alive, started, listening;
    private Location here;
    private LocationManager lm;
    private BroadcastReceiver locationSwitched;
    private final LocationListener onLocation = new LocationListener() {
        // the newest position wins (ParkedSpot.live), so the screen follows the phone instead of holding on to an older, better one
        @Override public void onLocationChanged(Location l) { if (alive && l != null) { here = ParkedSpot.live(here, l); update(); } }
        @Override public void onStatusChanged(String p, int s, Bundle b) {}
        @Override public void onProviderEnabled(String p) {}
        @Override public void onProviderDisabled(String p) {}
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        root = Ui.screen(this, "Find my scooter", true);
        place = new KeepPlace((ViewGroup) root.getParent().getParent());
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        map = Osm.map(this);
        if (map != null) map.setOnMoved(() -> { if (recenter != null) Ui.show(recenter, true); });
        mapFrame = new FrameLayout(this);
        mapFrame.setBackground(Ui.shape(this, Ui.CARD, Ui.RADIUS, Ui.STROKE));
        mapFrame.setClipToOutline(true);
        if (map != null) mapFrame.addView(map.view(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // The attribution the map's license asks for, always on the map; a tap opens the copyright page. The label
        // keeps its size inside a touch area 48dp high.
        View credit = map == null ? null : map.credit(this, v -> view(map.copyrightUrl(), "No browser found to open openstreetmap.org/copyright."));
        if (credit != null) mapFrame.addView(credit, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
        recenter = Ui.action(this, "Show both", v -> { if (map != null) map.fit(); Ui.show(recenter, false); });
        FrameLayout.LayoutParams rp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        rp.setMargins(0, Ui.dp(this, 8), Ui.dp(this, 8), 0);
        mapFrame.addView(recenter, rp);
        Ui.show(recenter, false);
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        DashService.addListener(this);
        DashService.appInForeground(this);
        listen();
        locationSwitched = ParkedSpot.onLocationSwitched(this, () -> { unlisten(); listen(); render(); });
        update();
    }

    @Override
    protected void onResume() {
        super.onResume();
        render();               // back from the phone's settings: a permission or Location may have changed
        listen();
    }

    @Override
    protected void onStop() {
        started = false;
        unlisten();
        if (locationSwitched != null) { unregisterReceiver(locationSwitched); locationSwitched = null; }
        DashService.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        unlisten();
        if (map != null) map.close();
        super.onDestroy();
    }

    /** Any thread. The service saved a spot (key off while this screen is open), or the connection changed. */
    @Override public void onDashState() { runOnUiThread(this::update); }

    // ---------------------------------------------------------------- the phone's position, while the screen is visible

    private void listen() {
        if (listening || !started || lm == null || !ParkedSpot.enabled(this) || !ParkedSpot.hasPermission(this)) return;
        try {
            here = ParkedSpot.better(ParkedSpot.usable(here), ParkedSpot.usable(ParkedSpot.lastKnown(this, lm)));
            for (String prov : ParkedSpot.providers(this, lm)) {
                try {
                    lm.requestLocationUpdates(prov, UPDATE_MS, 0f, onLocation, Looper.getMainLooper());
                    listening = true;
                } catch (SecurityException | IllegalArgumentException ignored) {      // this provider is not for us
                }
            }
        } catch (RuntimeException e) {
            android.util.Log.w(DashService.TAG, "find: " + e.getClass().getSimpleName());
        }
    }

    private void unlisten() {
        if (!listening || lm == null) return;
        listening = false;
        try { lm.removeUpdates(onLocation); } catch (RuntimeException ignored) {}
    }

    // ---------------------------------------------------------------- the page

    /** Build the page for the current state: feature off (the offer), or on (warnings, texts, buttons). */
    private void render() { if (alive) place.keep(this::build); }

    private void build() {
        root.removeAllViews();
        if (mapFrame.getParent() != null) ((ViewGroup) mapFrame.getParent()).removeView(mapFrame);
        headline = detail = missedLine = null;
        openBtn = setBtn = forgetBtn = null;
        navBtn = null;
        boolean on = ParkedSpot.enabled(this);

        if (!on) {
            LinearLayout offer = Ui.card(this);
            offer.addView(Ui.text(this, "Remember where I parked", Ui.T_HEAD, Ui.TEXT, true));
            offer.addView(Ui.primary(this, "Switch on", v -> turnOn()), Ui.block(this, 8));
            String what = "See on a map where you left your scooter.";
            offer.addView(Ui.text(this, what, Ui.T_BODY, Ui.DIM, false), Ui.block(this, 8));
            String note = ParkedSpot.PRIVACY;
            note += " " + Osm.MAP_NOTE;
            offer.addView(Ui.small(this, note), Ui.block(this, 6));
            root.addView(offer, Ui.block(this, 4));
        } else {
            boolean perm = ParkedSpot.hasPermission(this), fine = ParkedSpot.hasFine(this), locOn = Perms.locationOn(this);
            if (!perm) {
                boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
                warn("Location is not allowed, so no spot is saved." + (blocked ? "\n" + Perms.blockedText("Location") : ""),
                        blocked ? "Open the phone's settings" : "Allow location", v -> askLocation());
            } else if (!fine) {
                boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
                warn(ParkedSpot.approxNote(this) + (blocked ? "\n" + Perms.blockedLocationText(this) : ""), blocked ? "Open the phone's settings" : "Allow precise location",
                        v -> askLocation());
            }
            if (perm && !locOn) warn("Location is switched off, so no spot is saved.",
                    "Open Location settings", v -> Perms.openLocationSettings(this));

            if (map != null) root.addView(mapFrame, Ui.block(this, 4, 320));
            headline = Ui.text(this, Ui.T_HEAD, Ui.TEXT, true);
            root.addView(headline, Ui.block(this, 12));
            detail = Ui.text(this, Ui.T_SMALL, Ui.DIM, false);
            root.addView(detail, Ui.block(this, 2));
            // the last try to save a spot failed: why, and what to do about it (hidden when there is nothing to say)
            missedLine = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
            root.addView(missedLine, Ui.block(this, 6));
        }

        root.addView(Ui.primary(this, "Blink the lights", v -> blink()), Ui.block(this, 14));
        blinkState = Ui.text(this, blinkText, Ui.T_SMALL, Ui.ACCENT_HI, false);
        blinkState.setAccessibilityLiveRegion(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(blinkState, Ui.block(this, 4));
        Ui.show(blinkState, !blinkText.isEmpty());
        root.addView(Ui.small(this, "For 10 seconds. Works only with the key off."));

        if (on) {
            int gap = 14;
            if (Config.SOURCE_OSM.equals(Config.navSource(this))) {
                navBtn = Ui.secondary(this, "Navigate here", v -> {
                    ParkedSpot.Spot to = ParkedSpot.get(this);
                    if (to != null) Osm.openParked(this, to.lat, to.lon);
                });
                root.addView(navBtn, Ui.block(this, 14));
                gap = 8;
            }
            openBtn = Ui.secondary(this, "Open in maps app", v -> openInMaps());
            root.addView(openBtn, Ui.block(this, gap));
            setBtn = Ui.secondary(this, "Set parked spot to here", v -> setHere());
            root.addView(setBtn, Ui.block(this, 8));
            forgetBtn = Ui.danger(this, "Forget parked spot", v -> forget());
            root.addView(forgetBtn, Ui.block(this, 8));
            root.addView(Ui.small(this, Osm.MAP_NOTE), Ui.block(this, 14));
        }
        update();
    }

    private void warn(String text, String button, View.OnClickListener l) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, text, Ui.T_SMALL, Ui.WARN, false));
        card.addView(Ui.secondary(this, button, l), Ui.block(this, 8));
        root.addView(card, Ui.block(this, 4));
    }

    /** The texts and which buttons work: whenever the spot, the position or the unit may have changed. UI thread. */
    private void update() {
        if (!alive || headline == null || detail == null) return;
        ParkedSpot.Spot spot = ParkedSpot.get(this);
        boolean miles = Config.dashMiles(this), perm = ParkedSpot.hasPermission(this);
        here = perm ? ParkedSpot.usable(here) : null;      // not where the phone was when this screen was last open
        if (map != null) {
            map.setMiles(miles);
            if (spot != null) map.setPin(spot.lat, spot.lon, spot.rough ? 0 : spot.accuracy); else map.clearPin();     // no accuracy circle around a rough spot
            if (here != null) map.setDot(here.getLatitude(), here.getLongitude(), here.hasAccuracy() ? here.getAccuracy() : 0); else map.clearDot();
        }
        Ui.show(mapFrame, map != null && map.hasMarks());

        String head, more;
        String missed = ParkedSpot.missedNote(this);
        if (spot == null) {
            head = "No parked spot saved yet";
            more = "Saved when you turn the key off or the dash disconnects.";
        } else {
            if (here != null) head = Geo.describe(here.getLatitude(), here.getLongitude(), spot.lat, spot.lon, miles);
            else head = !perm ? "Parked spot saved" : Perms.locationOn(this) ? "Looking for your position\u2026" : "Parked spot saved";
            StringBuilder sb = new StringBuilder(Parking.parkedLabel(spot.at, System.currentTimeMillis(), ZoneId.systemDefault(),
                    android.text.format.DateFormat.is24HourFormat(this)));
            String acc = Parking.accuracyLabel(spot.accuracy, miles, spot.rough);
            if (!acc.isEmpty()) sb.append("\n").append(acc);
            if (here != null && here.hasAccuracy() && here.getAccuracy() > Parking.GOOD_ACCURACY_M)
                sb.append("\nYour position is rough (about ").append(dev.hodegos.geo.Units.distance(here.getAccuracy(), miles)).append(").");
            more = sb.toString();
            // A later parking could not be saved, so the spot shown is from before it. (The time of that failed
            // try is what counts, not the time the link last dropped: the dash keeps its Bluetooth up for minutes
            // after key off, and that drop says nothing about the scooter having moved.)
            if (Parking.movedSince(spot.at, ParkedSpot.missedAt(this)))
                missed += (missed.isEmpty() ? "" : "\n") + "This spot is older. The scooter may be elsewhere.";
        }
        headline.setText(head);
        detail.setText(more);
        if (missedLine != null) { missedLine.setText(missed); Ui.show(missedLine, !missed.isEmpty()); }
        if (map != null) map.view().setContentDescription("Map. " + (spot == null ? "No parked spot." : head + "."));
        if (openBtn != null) openBtn.setEnabled(spot != null);
        if (navBtn != null) navBtn.setEnabled(spot != null);
        if (forgetBtn != null) forgetBtn.setEnabled(spot != null);
        if (setBtn != null) setBtn.setEnabled(here != null);
    }

    // ---------------------------------------------------------------- actions

    private void turnOn() {
        ParkedSpot.setEnabled(this, true);
        if (!ParkedSpot.hasPermission(this)) Perms.request(this, REQ_LOCATION, "Location", ParkedSpot.permissions());
        Ui.animate(root);
        render();
        listen();
    }

    /** A button on the page: Android's question, or the app's page in the phone's settings when Android no longer asks. */
    private void askLocation() { Perms.requestOrOpen(this, REQ_LOCATION, ParkedSpot.permissions()); }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        DashService.locationUseChanged();       // the service may now keep seeing the position in the background
        unlisten();                             // precise location may have been added: ask the providers again
        render();
        listen();
    }

    /** A line under "Blink the lights" (progress or result). Any thread. */
    private void say(String msg) {
        runOnUiThread(() -> {
            if (!alive) return;
            blinkText = msg == null ? "" : msg;
            if (blinkState != null) Ui.say(blinkState, blinkText);
        });
    }

    private void blink() {
        DashService s = DashService.get();
        if (s == null || !s.isConnected()) {
            String why = dev.hodegos.proto.Policy.blinkBlocked(Config.lastDash(this) != null, s == null && Config.userQuit(this),
                    Boolean.FALSE.equals(DashService.bluetoothOn(this)), Config.userDisconnected(this));
            say(why.isEmpty() ? DashService.NOT_CONNECTED_FIND : why);
            return;
        }
        say("Asking the dash\u2026");
        s.findScooter(this::say);
    }

    private void view(String url, String none) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (RuntimeException e) { say(none); }
    }

    /** Hand the parked spot to the maps app the user picks (a geo: address, on the phone; Hodegos sends it nowhere). */
    private void openInMaps() {
        ParkedSpot.Spot s = ParkedSpot.get(this);
        if (s == null) return;
        String at = String.format(Locale.US, "%.6f,%.6f", s.lat, s.lon);
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:" + at + "?q=" + at + "(" + Uri.encode("Parked scooter") + ")"));
        try {
            // Hodegos opens geo: addresses too, and would keep the spot under Recent
            boolean other = false;
            for (ResolveInfo r : getPackageManager().queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY)) other |= !getPackageName().equals(r.activityInfo.packageName);
            if (other) {
                startActivity(Intent.createChooser(i, null)
                        .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[] {new ComponentName(this, NavigateEntryActivity.class)}));
                return;
            }
        } catch (RuntimeException ignored) {}
        say("No maps app found on this phone.");
    }

    private void setHere() {
        Runnable set = () -> {
            update();                                   // the question may have stood open for a while
            Location l = here;
            if (l == null) return;
            // a position from before the phone got here is a stand-in, as at key off: no accuracy is claimed for it
            ParkedSpot.set(this, l.getLatitude(), l.getLongitude(), l.hasAccuracy() ? l.getAccuracy() : 0, System.currentTimeMillis(), Parking.rough(ParkedSpot.ageMs(l)));
            if (map != null) map.fit();
            Ui.show(recenter, false);
            update();
            place.say(headline.getText().toString());
        };
        if (!ParkedSpot.saved(this)) { set.run(); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Set parked spot to here?")
                .setMessage("This replaces the saved spot.")
                .setPositiveButton("Set", (d, w) -> set.run()).setNegativeButton("Cancel", null).show();
    }

    private void forget() {
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Forget the parked spot?")
                .setMessage("The saved spot is deleted.")
                .setPositiveButton("Forget", (d, w) -> { ParkedSpot.forget(this); update(); place.say(headline.getText().toString()); }).setNegativeButton("Cancel", null).show();
    }
}
