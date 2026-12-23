package dev.hodegos;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Dash;
import dev.hodegos.theme.ThemeSpec;

/**
 * Home: a status card for the dash (connected, key, odometer, and a small round picture of the face it
 * shows), then Navigate (opens Google Maps, or the app's own navigation when that is the source), Dash screens
 * and Find my scooter (its own screen: the parked spot and
 * "Blink the lights"), and a quiet row for Settings. The status card says what is wrong in one line ending in "Tap to ...",
 * and the tap does exactly that ({@link #heroDo}): allow Bluetooth or pair (the wizard's step), turn Bluetooth
 * on (Android's question), open the Bluetooth settings, connect, start; with nothing to fix it opens the dash screens.
 */
public class HomeActivity extends Activity implements DashService.Listener, Osm.Listener {
    private LinearLayout content, chip;
    private TextView connDetail, navSub, facesSub, findSub, faceCaption;
    private Ui.Round face;
    private Button quitBtn;
    private String faceKey = "", lastTitle = "";
    private boolean alive, mapsInstalled;
    /** What a tap on the status card does, set with its text in {@link #refresh}. */
    private static final int DO_FACES = 0, DO_PERMS = 1, DO_PAIR = 2, DO_BT_ON = 3, DO_CONNECT = 4, DO_START = 5, DO_BT_SETTINGS = 6;
    private int heroDo = DO_FACES;
    /** Android reports notification access a moment after its dialog closed: looked at twice a second for 10 s after coming back. */
    private long watchFrom;
    private boolean accessShown;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!alive || content == null) return;
            if (Config.notificationAccess(HomeActivity.this) != accessShown) refresh();
            if (dev.hodegos.proto.Policy.wizardPollOn(android.os.SystemClock.elapsedRealtime() - watchFrom)) ui.postDelayed(this, dev.hodegos.proto.Policy.WIZARD_POLL_MS);
        }
    };
    private long mapsCheckedAt;
    private LinearLayout quietRow;
    private LinearLayout pausedRow;
    /** "Battery use is restricted": also while connected, for opening the app is what connects it then. */
    private LinearLayout restrictedCard;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final java.util.concurrent.atomic.AtomicBoolean refreshQueued = new java.util.concurrent.atomic.AtomicBoolean();
    /** Said on the status card when the saved dash is no longer paired with the phone. */
    static final String UNPAIRED = "The dash is no longer paired. Tap to pair.";

    /** The dash lost its side of the pairing; the phone's is still there and has to go first (Android 16+). */
    static final String FORGOT_PHONE = Pairing.FORGOT_PHONE + " Tap to open them.";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (!Config.flag(this, Config.SETUP_DONE)) {
            startActivity(new Intent(this, SetupWizardActivity.class));
            finish();
            return;
        }
        alive = true;
        content = Ui.screen(this, "Hodegos", false);

        // ---- hero: the dash
        LinearLayout hero = Ui.cardButton(this, v -> heroTapped());
        hero.setBackground(Ui.ripple(this, Ui.CARD_HI, Ui.RADIUS, Ui.STROKE));
        LinearLayout row = Ui.row(this);
        row.setGravity(Gravity.TOP);
        LinearLayout left = Ui.column(this);
        left.addView(Ui.label(this, "Your dash"));
        LinearLayout chipRow = Ui.row(this);
        chip = Ui.chip(this, R.drawable.ic_wait, "Starting\u2026", Ui.WARN);
        chipRow.addView(chip, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        left.addView(chipRow, Ui.block(this, 6));
        connDetail = Ui.text(this, Ui.T_BODY, Ui.DIM, false);
        connDetail.setLineSpacing(0, 1.1f);
        left.addView(connDetail, Ui.block(this, 10));
        row.addView(left, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        LinearLayout right = Ui.column(this);
        right.setGravity(Gravity.CENTER_HORIZONTAL);
        face = new Ui.Round(this);
        face.describe("Picture of the dash screen");
        right.addView(face, Ui.square(this, 104));
        faceCaption = Ui.text(this, 13, Ui.HINT, false);
        faceCaption.setGravity(Gravity.CENTER);
        faceCaption.setMaxLines(2);
        right.addView(faceCaption, new LinearLayout.LayoutParams(Ui.dp(this, 104), LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.leftMargin = Ui.dp(this, 12);
        row.addView(right, rp);
        hero.addView(row);
        content.addView(hero, Ui.block(this, 4));

        restrictedCard = Ui.card(this);
        restrictedCard.addView(Ui.text(this, Perms.RESTRICTED, Ui.T_BODY, Ui.WARN, false));
        restrictedCard.addView(Ui.secondary(this, "Open the phone's settings", v -> Perms.openAppSettings(this)), Ui.block(this, 10));
        content.addView(restrictedCard, Ui.block(this, 12));
        Ui.show(restrictedCard, false);

        // ---- the three things to do
        TextView[] sub = new TextView[1];
        content.addView(Ui.navCard(this, R.drawable.ic_nav, "Navigate", sub, v -> openNavigation()), Ui.block(this, 12));
        navSub = sub[0];
        // a paused navigation: Resume and Stop right on the card
        pausedRow = Ui.row(this);
        pausedRow.addView(Ui.oneLine(Ui.primary(this, "Resume", v -> resumeNavigation())), Ui.share(this, false));
        pausedRow.addView(Ui.oneLine(Ui.secondary(this, "Stop", v -> { Osm.stop(); Osm.clearEnded(); refresh(); })), Ui.share(this, true));
        ((LinearLayout) navSub.getParent().getParent().getParent()).addView(pausedRow, Ui.block(this, 10));
        Ui.show(pausedRow, false);
        content.addView(Ui.navCard(this, R.drawable.ic_dash, "Dash screens", sub, v -> openFaces(null)), Ui.block(this, 12));
        facesSub = sub[0];
        content.addView(Ui.navCard(this, R.drawable.ic_find, "Find my scooter", sub, v -> startActivity(new Intent(this, FindActivity.class))), Ui.block(this, 12));
        findSub = sub[0];

        // ---- quieter
        quietRow = Ui.row(this);
        quietRow.addView(iconButton(R.drawable.ic_settings, "Settings", v -> startActivity(new Intent(this, SettingsActivity.class))), Ui.share(this, true));
        content.addView(quietRow, Ui.block(this, 16));
        quitBtn = Ui.quiet(this, "Quit", v -> toggleRun());
        content.addView(quitBtn, Ui.block(this, 8));
    }

    /** Secondary action with an icon over one line of text; never clips at large font sizes. */
    private LinearLayout iconButton(int icon, String label, View.OnClickListener l) {
        LinearLayout b = Ui.row(this);
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(Ui.dp(this, Ui.TAP));
        b.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
        b.setBackground(Ui.ripple(this, Ui.BG, 16, Ui.STROKE));
        b.addView(Ui.icon(this, icon, 22, Ui.DIM));
        TextView t = Ui.text(this, label, Ui.T_SMALL, Ui.DIM, true);
        t.setPadding(Ui.dp(this, 8), 0, 0, 0);
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.addView(t);
        b.setClickable(true);
        b.setFocusable(true);
        b.setContentDescription(label);
        b.setOnClickListener(l);
        return b;
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (content == null) return;            // on the way to the wizard
        DashService.addListener(this);
        Osm.addListener(this);
        try {
            if (!Config.userQuit(this)) DashService.start(this);
            DashService.appInForeground(this);      // not connected: look for the dash now, not at the next timer tick
        } catch (RuntimeException e) {
            android.util.Log.w(DashService.TAG, "start: " + e);
        }
        WeatherFeed.rememberLocation(this);     // a screen is visible: only then is the location read for the weather
        faceKey = "";
        mapsCheckedAt = 0;
        refresh();
    }

    /** Back from one of Android's dialogs (notification access, a permission), which do not stop this screen: show what changed. */
    @Override
    protected void onResume() {
        super.onResume();
        if (content == null) return;
        Ui.show(restrictedCard, Perms.backgroundRestricted(this));      // it changes only in the phone's settings
        refresh();
        watchFrom = android.os.SystemClock.elapsedRealtime();
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, dev.hodegos.proto.Policy.WIZARD_POLL_MS);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onStop() {
        DashService.removeListener(this);
        Osm.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        NotifyAccess.onActivityResult(this, req, res);
        if (content != null) refresh();         // Bluetooth was switched on, or the access given
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        if (DashService.hasBtPermission(this) && !Config.userQuit(this)) DashService.start(this);
        if (content != null) refresh();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /** The card says "Not paired": the saved dash is no longer paired with the phone, and nothing more telling (stopped, connected, connecting) is shown. */
    private boolean unpaired(DashService s) {
        if (s == null ? Config.userQuit(this) : s.isConnected() || s.isConnecting()) return false;
        return DashService.savedDashUnpaired(this) || DashService.savedDashForgotPhone(this);
    }

    /** The text for {@link #unpaired}, and what a tap does about it. */
    private String unpairedText() {
        boolean forgot = DashService.savedDashForgotPhone(this);
        heroDo = forgot ? DO_BT_SETTINGS : DO_PAIR;
        return forgot ? FORGOT_PHONE : UNPAIRED;
    }

    /** The status card does what its text says ({@link #heroDo}, set by refresh()); with nothing to fix it opens the dash screens. */
    private void heroTapped() {
        refresh();              // the state may have changed since the card was drawn
        switch (heroDo) {
            case DO_PERMS: startActivity(SetupWizardActivity.at(this, SetupWizardActivity.PERMISSIONS)); return;
            case DO_PAIR: startActivity(SetupWizardActivity.at(this, SetupWizardActivity.PAIR)); return;
            case DO_BT_ON: Pairing.enableBluetooth(this); return;
            case DO_BT_SETTINGS: Pairing.openBluetoothSettings(this); return;
            case DO_CONNECT: {
                String last = Config.lastDash(this);
                if (last != null) DashService.requestConnect(this, last, 0);
                refresh();
                return;
            }
            case DO_START: DashService.start(this); refresh(); return;
            default: openFaces(null);
        }
    }

    private void openFaces(String tab) {
        Intent i = new Intent(this, DashScreensActivity.class);
        if (tab == null) tab = currentKind();
        if (tab != null) i.putExtra(DashScreensActivity.EXTRA_TAB, tab);
        startActivity(i);
    }

    /** Is Google Maps installed? Asked of the package manager at most every 10 s, not at every dash event. */
    private boolean mapsThere() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (mapsCheckedAt == 0 || now - mapsCheckedAt > 10_000) {
            mapsInstalled = mapsIntent(this) != null;
            mapsCheckedAt = now;
        }
        return mapsInstalled;
    }

    /** Launch intent of Google Maps, or null when it is not installed (or disabled). */
    static Intent mapsIntent(android.content.Context c) {
        try { return c.getPackageManager().getLaunchIntentForPackage(GoogleMapsSource.MAPS); }
        catch (RuntimeException e) { return null; }
    }

    /** Notification access is missing and this phone cannot give it: Google Maps is no source here. */
    private boolean cannotRead() { return !Config.notificationAccess(this) && !NotifyAccess.possible(this); }

    private void openNavigation() {
        if (Config.SOURCE_OSM.equals(Config.navSource(this)) || Osm.active() || Osm.paused()) { Osm.openNavigate(this); return; }
        Intent maps = mapsIntent(this);
        if (maps == null || cannotRead()) { startActivity(SetupWizardActivity.at(this, SetupWizardActivity.SOURCE)); return; }      // no Google Maps on this phone, or no way to read its directions: the choice of the source
        if (!Config.notificationAccess(this)) { NotifyAccess.request(this); return; }
        if (NotificationRouter.silent(this)) { NotifyAccess.openSettings(this); return; }
        try { startActivity(maps); } catch (RuntimeException e) { startActivity(SetupWizardActivity.at(this, SetupWizardActivity.SOURCE)); }
    }

    /** "Resume" on the card of a paused navigation. */
    private void resumeNavigation() {
        boolean ok = false;
        try { ok = ParkedSpot.hasFine(this) && Osm.resume(this); }
        catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "resume: " + e.getClass().getSimpleName()); }
        if (!ok) Osm.openNavigate(this);
        refresh();
    }

    private void toggleRun() {
        // a Start that cannot work (Bluetooth not allowed) is explained by the status card: refresh() puts it there
        if (DashService.get() != null) DashService.quit(this);
        else DashService.start(this);
        refresh();
    }

    /** Which of our four screens the dash shows right now, or null (unknown, navigation, its own dashboard). */
    private static String currentKind() {
        DashService s = DashService.get();
        Dash d = s != null && s.isConnected() ? s.dash() : null;
        if (d == null) return null;
        switch (d.screen) {
            case 8: return ThemeSpec.WEATHER;
            case 16: return ThemeSpec.CLOCK;
            case 32: return ThemeSpec.SPEEDOMETER;
            case 128: return Faces.PHOTO;
            default: return null;
        }
    }

    /** The small round picture: the face on the dash's current screen if Hodegos put one there, else the clock design. */
    private void refreshFace() {
        String kind = currentKind();
        boolean live = kind != null;
        if (kind == null) kind = ThemeSpec.CLOCK;
        final String k = kind;
        ThemeSpec spec = Faces.PHOTO.equals(k) ? null : Faces.applied(this, k);
        String photo = Faces.PHOTO.equals(k) ? Faces.appliedPhoto(this) : null;
        String key = k + "|" + live + "|" + (spec != null ? spec.toJson() : photo) + "|" + System.currentTimeMillis() / 60_000;
        if (key.equals(faceKey)) return;
        faceKey = key;
        String noun = Faces.noun(k);
        faceCaption.setText(spec == null && photo == null ? (live ? "Dash's own " + noun : "No design sent yet")
                : live ? "On the dash now" : "Your " + noun);
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                if (spec != null) {
                    Bitmap full = new ThemeRenderer(Faces.store(this)).preview(spec, ThemeRenderer.Sample.now());
                    bmp = Bitmap.createScaledBitmap(full, 240, 240, true);
                    if (bmp != full) full.recycle();
                } else if (photo != null) {
                    byte[] jpg = Faces.store(this).readPhoto(photo);
                    if (jpg != null) bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
                }
            } catch (RuntimeException | OutOfMemoryError ignored) {
            }
            if (bmp == null) bmp = ThemeRenderer.placeholder(Faces.PHOTO.equals(k) ? "Photo" : k.substring(0, 1).toUpperCase(java.util.Locale.US) + k.substring(1));
            final Bitmap out = bmp;
            runOnUiThread(() -> { if (alive && key.equals(faceKey)) face.set(out); });
        }, "hodegos-face").start();
    }

    /** Any thread: a navigation started, paused or ended. */
    @Override public void onOsmNav() { onDashState(); }

    /** Any thread (the link's reader thread among them): only hands over to the UI thread, at most one refresh waiting. */
    @Override
    public void onDashState() {
        if (refreshQueued.compareAndSet(false, true)) ui.post(() -> { refreshQueued.set(false); if (alive) refresh(); });
    }

    /** UI thread. Reads settings and the package manager, so never called from a link thread. */
    private void refresh() {
        if (!alive || content == null) return;
        DashService s = DashService.get();
        // title = the chip: a word or two that always fits beside the round picture; the sentence goes into detail below it
        String title, detail;
        int color = Ui.WARN, icon = R.drawable.ic_wait;
        boolean quit = Config.userQuit(this), disconnected = Config.userDisconnected(this);
        String startError = DashService.startError();
        Dash d = s == null ? null : s.dash();      // read once: the link may close while this runs
        heroDo = DO_FACES;
        if (s == null) {
            boolean perm = DashService.hasBtPermission(this);
            if (!perm) {            // before "Stopped": Start cannot work without it
                title = "No permission";
                detail = "Bluetooth is not allowed. Tap to allow.";
                icon = R.drawable.ic_warn;
                heroDo = DO_PERMS;
            } else if (quit) {
                title = "Stopped";
                detail = "Tap to start.";
                heroDo = DO_START;
                icon = R.drawable.ic_off;
                color = Ui.HINT;
            } else if (Config.lastDash(this) == null) {
                title = "Not paired";
                detail = "No dash paired. Tap to pair.";
                icon = R.drawable.ic_warn;
                heroDo = DO_PAIR;
            } else if (unpaired(s)) {
                title = "Not paired";
                detail = unpairedText();
                icon = R.drawable.ic_warn;
            } else if (!startError.isEmpty()) {
                title = "Not running";
                detail = "Hodegos could not start. Tap to try again.";
                icon = R.drawable.ic_warn;
                heroDo = DO_START;
            } else {
                title = "Starting\u2026";
                detail = "";
            }
        } else if (s.isConnected() && d != null) {
            title = "Connected";
            color = Ui.OK;
            icon = R.drawable.ic_check;
            StringBuilder sb = new StringBuilder();
            dev.hodegos.proto.Proto.Riding r = d.riding;
            if (r != null) sb.append("Key ").append(r.keyOn != 0 ? "on" : "off").append("\nOdometer ")
                    .append(dev.hodegos.geo.Units.odometer(r.odometer, Config.dashMiles(this)));     // the dash reports km, whatever it shows
            String screen = Dash.screenLabel(d.screen);         // null for screens that are not ours to name
            if (screen != null) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("Showing: ").append(screen);
            }
            detail = sb.toString();
        } else if (Config.lastDash(this) == null) {
            title = "Not paired";
            detail = "No dash paired. Tap to pair.";
            icon = R.drawable.ic_warn;
            heroDo = DO_PAIR;
        } else if (s.isConnecting()) {
            title = "Connecting\u2026";
            detail = "";
        } else if (unpaired(s)) {
            title = "Not paired";
            detail = unpairedText();
            icon = R.drawable.ic_warn;
        } else if (Boolean.FALSE.equals(DashService.bluetoothOn(this))) {
            title = "Bluetooth off";
            detail = "Bluetooth is off. Tap to turn it on.";
            icon = R.drawable.ic_warn;
            heroDo = DO_BT_ON;
        } else if (disconnected) {
            title = "Disconnected";
            detail = "Tap to connect.";
            icon = R.drawable.ic_off;
            color = Ui.HINT;
            heroDo = DO_CONNECT;
        } else {
            title = "Waiting";
            detail = "Turn the key on. Disable any other app that uses the dash.";
        }
        if (s != null && !startError.isEmpty()) detail = (detail.isEmpty() ? "" : detail + "\n") + startError + ".";
        NavState n = s != null ? s.nav().current() : DashService.navState();
        Osm.Info osm = Osm.info();
        String nav;
        boolean navWarn = false;
        boolean linkUp = s != null && s.isConnected();
        if (n.active) {
            String road = n.nextRoad != null ? n.nextRoad : n.currentRoad != null ? n.currentRoad : "";
            // "Turn left · Mill Road" from a source that names the manoeuvre; Google Maps gives no turn word, only its text
            if (n.nextRoad != null) road = dev.hodegos.route.RoadText.line(dev.hodegos.route.Maneuver.text(n.maneuver, n.roundaboutExit), n.nextRoad);
            String dist = n.distanceLabel();
            nav = "Navigating: " + road + (road.isEmpty() || dist.isEmpty() ? "" : ", ") + dist;
            if (!linkUp) nav += "\nWaiting for the dash to show it.";
            if (Osm.active()) nav += "\nTap to see it or stop.";
        } else if (osm.paused) {
            nav = "Navigation paused" + (osm.destName == null || osm.destName.isEmpty() ? "" : ": " + osm.destName);
        } else if (Config.SOURCE_OSM.equals(Config.navSource(this))) {
            nav = "Where to? Tap to choose a place.";
        } else if (!mapsThere()) {
            nav = "Google Maps is not installed. Tap to use offline navigation.";
            navWarn = true;
        } else if (cannotRead()) {
            nav = NotifyAccess.IMPOSSIBLE + " Tap to use offline navigation.";
            navWarn = true;
        } else if (!Config.notificationAccess(this)) {
            nav = "Needs notification access. Tap to allow.";
            navWarn = true;
        } else if (NotificationRouter.silent(this)) {
            nav = "Android has not connected notification access. Tap, then switch it off and on.";
            navWarn = true;
        } else {
            nav = "Start a route in Google Maps. Tap to open it.";
        }
        accessShown = Config.notificationAccess(this);
        StringBuilder faces = new StringBuilder("Clock, speedometer, weather and photo");
        int pending = 0;
        for (String k : new String[]{ThemeSpec.CLOCK, ThemeSpec.SPEEDOMETER, ThemeSpec.WEATHER, Faces.PHOTO}) if (Faces.hasPending(this, k)) pending++;
        String facesProblem = "";
        for (String k : new String[]{ThemeSpec.CLOCK, ThemeSpec.SPEEDOMETER, ThemeSpec.WEATHER, Faces.PHOTO}) if (facesProblem.isEmpty()) facesProblem = Faces.pendingError(this, k);
        if (Faces.isBusy()) faces = new StringBuilder("Sending a design to the dash\u2026");
        else if (pending > 0) faces.append("\n").append(pending).append(pending == 1 ? " design waits" : " designs wait")
                .append(linkUp ? " until the dash is free." : " for the dash to connect.");
        else if (!facesProblem.isEmpty()) faces.append("\n").append(facesProblem);

        if (!title.equals(lastTitle)) {
            Ui.animate(content);
            lastTitle = title;
        }
        Ui.setChip(chip, icon, title, color);
        chip.setContentDescription("Dash: " + title.replace("\u2026", ""));
        connDetail.setText(detail);
        Ui.show(connDetail, !detail.isEmpty());
        navSub.setText(nav);
        Ui.show(pausedRow, osm.paused && !n.active);
        navSub.setTextColor(navWarn ? Ui.WARN : Ui.DIM);
        facesSub.setText(faces.toString());
        {
            ParkedSpot.Spot spot = ParkedSpot.enabled(this) ? ParkedSpot.get(this) : null;
            // the last parking could not be saved (ParkedSpot.missedNote): said here too, the Find screen says why
            boolean missed = ParkedSpot.enabled(this) && !ParkedSpot.missedNote(this).isEmpty();
            String tap = ". Tap for the map.";
            findSub.setText(missed ? "The last parked spot could not be saved. Tap to see why."
                    : spot == null ? "See where you parked, or blink the lights."
                    : dev.hodegos.geo.Parking.parkedLabel(spot.at, System.currentTimeMillis(), java.time.ZoneId.systemDefault(),
                            android.text.format.DateFormat.is24HourFormat(this)) + tap);
            findSub.setTextColor(missed ? Ui.WARN : Ui.DIM);
        }
        quitBtn.setText(s != null ? "Quit" : "Start");
        refreshFace();
    }
}
