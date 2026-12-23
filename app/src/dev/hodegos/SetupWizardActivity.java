package dev.hodegos;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.hodegos.proto.PairNote;
import dev.hodegos.proto.Policy;
import dev.hodegos.route.Downloads;
import java.util.List;

/**
 * First-run setup, also reachable from Settings: Welcome, Permissions (everything Android asks about, in one
 * place with one button), Pair your dash, Navigation (directions from Google Maps, which needs notification
 * access, or from OpenStreetMap, which needs precise location and a map), Show on the dash (optional: calls,
 * texts, app notifications), Weather (optional), Done.
 *
 * The action of a step is never below the fold. A step that needs something done ("Allow", "Scan for my
 * dash", "Allow notification access") shows that button twice: directly under its title, above everything
 * that explains, and as the fixed button at the bottom of the screen, where "Next" otherwise is. "Skip"
 * stands next to it, because nothing here has to be granted to go on. Once the thing is done, or the user
 * has tried once and said no, the bottom button is "Next" again ({@link Policy#wizardBottomIsAction}).
 *
 * What a step shows is read from the phone each time it is drawn, and it is drawn again whenever that may
 * have changed: coming back to the screen, getting the window focus back (a system dialog closed), a result
 * coming in. Android reports some grants late, notification access above all (its dialog closes first, the
 * setting follows), so for ten seconds after any of these the step also looks twice a second and redraws when
 * something flipped ({@link #watch}).
 */
public class SetupWizardActivity extends Activity implements DashService.Listener, Pairing.Host {
    static final int WELCOME = 0, PERMISSIONS = 1, PAIR = 2, SOURCE = 3, SHOW = 4, WEATHER = 5, DONE = 6;
    private static final int REQ_NEARBY = 10, REQ_LOCATION = 12, REQ_ALL = 13;
    /** Intent extra (a step number): open at that step (Home: Permissions, Pair your dash, Navigation). Back leaves the wizard from there. */
    static final String EXTRA_STEP = "step";

    /** The wizard opened at one step, for a card on Home that says "Tap to allow", "Tap to pair". */
    static Intent at(android.content.Context c, int step) { return new Intent(c, SetupWizardActivity.class).putExtra(EXTRA_STEP, step); }

    /** The step the wizard was opened at. */
    private int entry;

    private int step;
    private LinearLayout content;
    private KeepPlace place;
    private ScrollView scroll;
    private TextView stepLabel, pairStatus;
    private Button back, next, skip, bottomAction;
    /** The step's own action for the bottom button, set by the page while it is drawn; null = the bottom button is "Next". */
    private Runnable keyRun;
    private String keyLabel;
    /** Per step: its action was tried once (the bottom button is "Next" from then on). */
    private boolean[] tried = new boolean[DONE + 1];
    /** What the page showed when it was last drawn ({@link #stateKey}). */
    private String shownState = "";
    /** render() is running: a page that reports its state while being drawn must not start another draw. */
    private boolean rendering;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private long watchFrom;
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            refresh();
            if (Policy.wizardPollOn(SystemClock.elapsedRealtime() - watchFrom)) ui.postDelayed(this, Policy.WIZARD_POLL_MS);
        }
    };
    private Pairing pairing;
    /** What a tap on the pairing step is doing, and since when (elapsed time); null = nothing to say ({@link PairNote}). */
    private String pairNote;
    private long pairNoteAt;
    private final Runnable noteCheck = this::onDashState;
    /** A map download moved on, waits, stopped or ended. Any thread. */
    private final Runnable mapsChanged = () -> runOnUiThread(() -> { if (step == SOURCE || step == DONE) refresh(); });
    /** Precise location was allowed before the "Allow" of the permissions step; and that step switched "Remember where I parked" on. */
    private boolean fineBefore, parkDefaulted, autoAsked;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        pairing = new Pairing(this, this);
        setTitle("Setup");
        LinearLayout root = Ui.column(this);
        place = new KeepPlace(root);
        root.setBackgroundColor(Ui.BG);
        stepLabel = Ui.heading(Ui.label(this, ""), false);       // the heading is the step's title
        stepLabel.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 16), Ui.dp(this, Ui.GRID), Ui.dp(this, 4));
        root.addView(stepLabel);
        content = Ui.column(this);
        content.setPadding(Ui.dp(this, Ui.GRID), 0, Ui.dp(this, Ui.GRID), Ui.dp(this, 16));
        scroll = new ScrollView(this);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        // The fixed bar: the step's own action across the full width while it is needed, with Back and Skip
        // under it; otherwise Back and Next.
        LinearLayout bar = Ui.column(this);
        bar.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 10), Ui.dp(this, Ui.GRID), Ui.dp(this, 12));
        bottomAction = Ui.primary(this, "", v -> act(keyRun));
        bar.addView(Ui.oneLine(bottomAction), Ui.block(this, 0));
        LinearLayout row = Ui.row(this);
        back = Ui.secondary(this, "Back", v -> go(step - 1));
        skip = Ui.secondary(this, "Skip", v -> go(step + 1));
        next = Ui.primary(this, "Next", v -> go(step + 1));
        row.addView(Ui.oneLine(back), Ui.share(this, false));
        row.addView(Ui.oneLine(skip), Ui.share(this, true));
        row.addView(Ui.oneLine(next), Ui.share(this, true));
        bar.addView(row, Ui.block(this, 0));
        root.addView(bar);
        setContentView(root);
        Ui.edgeToEdge(this, root);
        entry = getIntent() == null ? WELCOME : Math.max(WELCOME, Math.min(DONE, getIntent().getIntExtra(EXTRA_STEP, WELCOME)));
        step = b != null ? b.getInt("step", entry) : entry;
        boolean[] t = b != null ? b.getBooleanArray("tried") : null;
        if (t != null && t.length == tried.length) tried = t;
        if (b != null) {            // made anew while Android asks (night mode, font size): the answer still comes here
            fineBefore = b.getBoolean("fineBefore");
            parkDefaulted = b.getBoolean("parkDefaulted");
            autoAsked = b.getBoolean("autoAsked");
        }
        DashService.addListener(this);
        render();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("step", step);
        out.putBooleanArray("tried", tried);
        out.putBoolean("fineBefore", fineBefore);
        out.putBoolean("parkDefaulted", parkDefaulted);
        out.putBoolean("autoAsked", autoAsked);
    }

    @Override
    protected void onStart() {
        super.onStart();
        MapDownloader.addListener(mapsChanged);
        startForSaved();            // setup was left half done and the service has stopped: the page says the dash connects
    }

    @Override
    protected void onStop() {
        MapDownloader.removeListener(mapsChanged);
        super.onStop();
    }

    /** A dash is saved: the service looks for it, unless the user quit. */
    private void startForSaved() {
        if (DashService.hasBtPermission(this) && Config.lastDash(this) != null && !Config.userQuit(this)) DashService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (step == PERMISSIONS || step == PAIR || step == SOURCE || step == SHOW || step == WEATHER) render();      // back from a system dialog or settings screen
        watch();                // and what that dialog granted may be reported a moment later
    }

    /** A dialog over this screen closed (Android's permission questions do not pause the screen on every version). */
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        refresh();
        watch();
    }

    /** Draw the step again if what it shows has changed on the phone. */
    private void refresh() {
        if (content == null || rendering || isFinishing() || isDestroyed()) return;
        if (!stateKey().equals(shownState)) render();
    }

    /** For the next ten seconds, look twice a second whether the step has to be drawn again (see the class comment). */
    private void watch() {
        watchFrom = SystemClock.elapsedRealtime();
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, Policy.WIZARD_POLL_MS);
    }

    /**
     * Everything the current step shows that can change outside this screen, as one string: permissions and
     * whether Android still asks for them, notification access, Location on or off, the saved dash, the choices.
     */
    private String stateKey() {
        StringBuilder k = new StringBuilder().append(step).append(tried[step] ? 't' : '-');
        try {
            boolean[] flags = {nearbyGranted(), DashService.hasBtPermission(this), notificationsAllowed(), ParkedSpot.hasFine(this), ParkedSpot.hasPermission(this),
                    Config.notificationAccess(this), Perms.locationOn(this), Config.lastDash(this) != null, WeatherFeed.hasLocationPermission(this),
                    nearbyBlocked(), Perms.blocked(this, Manifest.permission.POST_NOTIFICATIONS), Perms.anyBlocked(this, ParkedSpot.permissions()),
                    Perms.blocked(this, Manifest.permission.ACCESS_COARSE_LOCATION), WeatherFeed.enabled(this), ParkedSpot.enabled(this), Config.forwardingOn(this)};
            for (boolean f : flags) k.append(f ? '1' : '0');
            if (step == SOURCE || step == DONE) {
                MapDownloader.Status m = MapDownloader.status(this);
                k.append(Osm.installedBytes(this)).append('/').append(Osm.pendingDownloads(this)).append('/').append(m.state).append(m.message);
            }
            k.append(Config.navSource(this));
            k.append(WeatherFeed.source(this)).append(Config.p(this).getString(WeatherFeed.CITY, ""));
            if (step == PAIR) k.append(Pairing.bondedDashes(this).size()).append(DashService.savedDashForgotPhone(this) ? 'f' : '-');
            k.append(Config.dashMiles(this) ? 'm' : 'k');
        } catch (RuntimeException e) {      // a settings read that failed: draw again rather than show something stale
            k.append(SystemClock.elapsedRealtime());
        }
        return k.toString();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(poll);
        ui.removeCallbacks(noteCheck);
        pairing.stopScan();
        DashService.removeListener(this);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (step > WELCOME && step != entry) go(step - 1); else super.onBackPressed();
    }

    private void go(int to) {
        if (to > DONE) { finishSetup(); return; }
        boolean forward = to > step;
        // the dash is usually connected since the pairing step: it gets the weather now, not at the next regular update
        if (step == WEATHER) WeatherFeed.refresh(this, false);
        step = Math.max(WELCOME, to);
        Ui.animate(content);
        render();
        place.start(content.getChildAt(0));     // its title
        scroll.scrollTo(0, 0);          // a new step starts at its title; a redraw of the same step keeps its place
        // Arriving at the permissions step asks straight away, one Android question after the other, once per run of
        // the wizard: the page under the questions says what each is for, and its Allow button asks again if needed.
        if (step == PERMISSIONS && forward && !autoAsked) {
            String[] ask = missingPerms();
            if (ask.length > 0) {
                autoAsked = true;
                tried[PERMISSIONS] = true;      // this was the one try: after a "no" the bottom button is Next, Allow stays on the page
                fineBefore = ParkedSpot.hasFine(this);
                Perms.request(this, REQ_ALL, "Permissions", ask);
                watch();
            }
        }
    }

    private void finishSetup() {
        Config.set(this, Config.SETUP_DONE, true);
        DashService.start(this);
        startActivity(new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    // ---------------------------------------------------------------- pages

    private TextView para(String s) {
        TextView t = Ui.body(this, s);
        t.setLineSpacing(0, 1.15f);
        content.addView(t, Ui.block(this, 10));
        return t;
    }

    private Button action(String label, int color, View.OnClickListener l) {
        Button b = color == Ui.GREY || color == Ui.SLATE ? Ui.secondary(this, label, l) : Ui.primary(this, label, l);
        content.addView(b, Ui.block(this, 12));
        return b;
    }

    /**
     * Run a step's action (from its button on the page or from the bottom button): it counts as tried, and
     * whatever it leads to (a system dialog, a settings page) is watched for its result.
     */
    private void act(Runnable r) {
        if (r == null) return;
        tried[step] = true;
        r.run();
        watch();
    }

    /**
     * The step's own action: a button on the page right here (call this directly after the title and intro),
     * and, with bottom = true, the fixed bottom button too while the user has not tried it yet.
     */
    private Button key(String label, boolean bottom, Runnable r) {
        if (bottom) bottom(label, r);
        return action(label, bottom ? Ui.BLUE : Ui.GREY, v -> act(r));
    }

    /** The fixed bottom button does this instead of "Next" (until tried once); the page has its own button for it. */
    private void bottom(String label, Runnable r) {
        if (keyRun != null) return;         // the first one named is the step's action
        keyLabel = label;
        keyRun = r;
    }

    private void render() {
        rendering = true;
        try { place.keep(this::draw); }
        finally { rendering = false; }
        shownState = stateKey();
    }

    private void draw() {
        content.removeAllViews();
        pairStatus = null;
        keyRun = null;
        keyLabel = null;
        stepLabel.setText("SETUP  \u00B7  STEP " + (step + 1) + " OF " + (DONE + 1));
        back.setVisibility(step == WELCOME || step == entry ? View.INVISIBLE : View.VISIBLE);
        next.setText(step == DONE ? "Finish" : "Next");
        switch (step) {
            case WELCOME: welcome(); break;
            case PAIR: pair(); break;
            case SOURCE: source(); break;
            case PERMISSIONS: permissions(); break;
            case SHOW: show(); break;
            case WEATHER: weather(); break;
            default: done();
        }
        boolean asAction = Policy.wizardBottomIsAction(keyRun != null, tried[step]);
        if (!asAction) keyRun = null;
        else bottomAction.setText(keyLabel);
        Ui.show(bottomAction, asAction);
        Ui.show(skip, asAction);
        Ui.show(next, !asAction);
        ((LinearLayout.LayoutParams) ((View) back.getParent()).getLayoutParams()).topMargin = asAction ? Ui.dp(this, 8) : 0;
        ((View) back.getParent()).requestLayout();
    }

    private void welcome() {
        content.addView(Ui.title(this, "Welcome to Hodegos"));
        para("Your own clock, speedometer, weather, photo and directions on your scooter's dash. No account.");
        para("Uninstall or disable any other app that uses the dash: only one app can use it.");
        para("If this phone was paired with the dash before, forget it in Bluetooth settings first.");
        action("Bluetooth settings", Ui.GREY, v -> Pairing.openBluetoothSettings(this));
        if (Config.flag(this, Config.SETUP_DONE) || Config.lastDash(this) != null) {
            action("Skip setup", Ui.GREY, v -> finishSetup());
        }
    }

    /**
     * Pair your dash. The buttons come first, straight under the status line: allow Bluetooth, use a dash the
     * phone is already paired with, or scan. Until a dash is saved, the bottom button does the same.
     */
    private void pair() {
        content.addView(Ui.title(this, "Pair your dash"));
        para("Turn the key on and wait for the dash to wake.");
        pairStatus = Ui.text(this, Ui.T_BODY, Ui.WARN, true);
        pairStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(pairStatus, Ui.block(this, 8));
        boolean saved = Config.lastDash(this) != null;
        if (!DashService.hasBtPermission(this)) {
            key(nearbyBlocked() ? "Open the phone's settings" : "Allow Bluetooth", true, this::requestNearby);
            para("Needed to find your dash.");
            if (nearbyBlocked()) para(Perms.blockedText("Nearby devices")).setTextColor(Ui.WARN);
        } else {
            if (DashService.savedDashForgotPhone(this)) action("Bluetooth settings", Ui.BLUE, v -> { Pairing.openBluetoothSettings(this); watch(); });
            List<BluetoothDevice> known = Pairing.bondedDashes(this);
            String last = Config.lastDash(this);
            for (BluetoothDevice d : known) {
                String name;
                try { name = d.getName(); } catch (SecurityException e) { name = null; }
                final String n = name == null ? "dash" : name;
                boolean current = d.getAddress().equals(last);
                Runnable use = () -> pairing.useBonded(d);
                // the one dash this phone already knows is the step's action while none is saved
                if (!saved && known.size() == 1) bottom("Use " + n, use);
                action((current ? "Keep using " : "Use ") + n, current ? Ui.GREEN : Ui.BLUE, v -> act(use));
            }
            if (!known.isEmpty()) para("Already paired. Or pair another:");
            if (Perms.scanNeedsLocation()) scanLocationNotes();
            key(known.isEmpty() ? "Scan for my dash" : "Scan for another dash", !saved && known.isEmpty(), pairing::scanAndPair);
            para("Pick your dash. If a code shows, confirm it on the phone and the dash.");
        }
        onDashState();
    }

    /**
     * Navigation: directions come from Google Maps or from OpenStreetMap. The choice of the source comes first,
     * directly under the title, then the one action that choice still needs (also the bottom button until tried
     * once). Google Maps: notification access. OpenStreetMap: precise location, then a map; its
     * notification access is not asked here (optional, in Settings).
     */
    private void source() {
        content.addView(Ui.title(this, "Navigation"));
        boolean access = Config.notificationAccess(this);
        // the choice is stored by the group; a navigation that the change would stop is asked about first
        content.addView(SettingsActivity.sourceGroup(this, this::refresh), Ui.block(this, 4));
        if (Config.SOURCE_OSM.equals(Config.navSource(this))) { osm(); return; }
        String no = noMapsSource();
        if (!no.isEmpty()) { para(no + " Choose OpenStreetMap.").setTextColor(Ui.WARN); return; }
        if (!access) key("Allow notification access", true, () -> NotifyAccess.request(this));
        LinearLayout st = Ui.row(this);
        st.addView(Ui.chip(this, access ? R.drawable.ic_check : R.drawable.ic_warn, access ? "Notification access allowed" : "Notification access off", access ? Ui.OK : Ui.WARN));
        content.addView(st, Ui.block(this, 10));
        para("Start a route in Google Maps as usual.");
        notificationAccessWhy();
    }

    /** Why directions from Google Maps cannot work on this phone, "" when they can. */
    private String noMapsSource() {
        return HomeActivity.mapsIntent(this) == null ? "Google Maps is not installed."
                : !Config.notificationAccess(this) && !NotifyAccess.possible(this) ? NotifyAccess.IMPOSSIBLE : "";
    }

    /** OpenStreetMap is the source and no map file is on the phone yet. */
    private boolean osmNeedsMap() {
        try { return Osm.installedFiles(this) == 0 && Osm.pendingDownloads(this) == 0; }
        catch (RuntimeException e) { return false; }
    }

    /**
     * OpenStreetMap: precise location first (navigation needs it, and "around me" needs to know where that is),
     * then the map. Skippable: Next works without either, and a map can be chosen without location.
     */
    private void osm() {
        boolean needMap = osmNeedsMap();
        Runnable maps = () -> { Osm.openMaps(this, false); watch(); };
        if (!ParkedSpot.hasFine(this)) {
            boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
            key(blocked ? "Open the phone's settings" : ParkedSpot.hasPermission(this) ? "Allow precise location" : "Allow location", true,
                    () -> { Perms.requestOrOpen(this, REQ_LOCATION, ParkedSpot.permissions()); watch(); });
            para("Navigation needs precise location." + (blocked ? " " + Perms.blockedLocationText(this) : "")).setTextColor(Ui.WARN);
            if (needMap) action("Choose a map", Ui.GREY, v -> maps.run());
        } else if (needMap) {
            boolean store = PackSource.get(this) != null;       // without one there is nothing to download: the user adds files
            key(store ? "Download the map around me" : "Add map files", true, () -> { Osm.openMaps(this, true); watch(); });
            para(store ? "About " + Osm.aroundLabel(this) + " around you, 100 to 500 MB. Or later, in Settings."
                    : "This build does not download maps. Add files you have, now or later in Settings.");
        }
        if (needMap) return;
        long bytes = 0;
        try { bytes = Osm.installedBytes(this); } catch (RuntimeException ignored) {}
        if (bytes > 0) {
            LinearLayout st = Ui.row(this);
            st.addView(Ui.chip(this, R.drawable.ic_check, "Offline maps: " + Osm.size(bytes), Ui.OK));
            content.addView(st, Ui.block(this, 10));
        } else {
            MapDownloader.Status m = MapDownloader.status(this);
            boolean waiting = m.state == MapDownloader.WAITING, stopped = m.state == MapDownloader.STOPPED;
            TextView t = para(Downloads.setupNote(waiting, stopped, m.message));
            if (waiting || stopped) t.setTextColor(Ui.WARN);
        }
        action("Offline maps", Ui.GREY, v -> maps.run());
    }

    private String[] nearbyPerms() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean nearbyBlocked() { return Perms.anyBlocked(this, nearbyPerms()); }

    /** Android 8 to 11: what a scan needs besides Bluetooth, said where the scan button is. */
    private void scanLocationNotes() {
        boolean perm = Perms.granted(this, Manifest.permission.ACCESS_FINE_LOCATION), on = Perms.locationOn(this);
        if (perm && on) return;
        TextView t = para("On this version of Android, finding your dash needs location."
                + (!perm ? "\n\u2022 Location is not allowed yet." : "") + (!on ? "\n\u2022 Location is off." : ""));
        t.setTextColor(Ui.WARN);
        if (!perm) action(nearbyBlocked() ? "Open the phone's settings" : "Allow location", Ui.GREY, v -> { requestNearby(); watch(); });       // requestNearby opens the settings itself when blocked
        if (!on) action("Open Location settings", Ui.GREY, v -> { Perms.openLocationSettings(this); watch(); });
    }

    private boolean nearbyGranted() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestNearby() {
        Perms.requestOrOpen(this, REQ_NEARBY, nearbyPerms());
    }

    /** Everything Android asks the user about, still missing and still askable: one request, one run of system dialogs. */
    private String[] missingPerms() {
        java.util.List<String> l = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            for (String p : new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}) if (!Perms.granted(this, p) && !Perms.blocked(this, p)) l.add(p);
        }
        if (Build.VERSION.SDK_INT >= 33 && !notificationsAllowed() && !Perms.blocked(this, Manifest.permission.POST_NOTIFICATIONS)) l.add(Manifest.permission.POST_NOTIFICATIONS);
        // precise and approximate location go together (Android 12+ lets the user pick either); asked again while precise is missing
        if (!ParkedSpot.hasFine(this) && !Perms.anyBlocked(this, ParkedSpot.permissions())) l.addAll(java.util.Arrays.asList(ParkedSpot.permissions()));
        return l.toArray(new String[0]);
    }

    /** Before Android 13 there is no question for it, only the switch in the phone's settings. */
    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        return nm == null || nm.areNotificationsEnabled();
    }

    /** One line of the permissions list: what it is, what for, and where it stands. */
    private void permLine(LinearLayout card, String title, String why, boolean granted, String stateIfNot, boolean first) {
        card.addView(Ui.text(this, title, Ui.T_HEAD, Ui.TEXT, true), Ui.block(this, first ? 0 : 14));
        card.addView(Ui.text(this, why, Ui.T_SMALL, Ui.DIM, false));
        LinearLayout st = Ui.row(this);
        st.addView(Ui.chip(this, granted ? R.drawable.ic_check : R.drawable.ic_warn, granted ? "Allowed" : stateIfNot, granted ? Ui.OK : Ui.WARN));
        card.addView(st, Ui.block(this, 6));
    }

    /**
     * Everything Android asks about, in one place and with one button: Bluetooth, notifications, location.
     * Location is optional and says so; whatever is declined here can be allowed later from the place that
     * needs it (pairing, weather, Find my scooter, Settings). Notification access is not here: Android gives it
     * with a dialog only for a paired dash, so it is asked right after pairing.
     *
     * Order on the page: the button (or, with nothing left to do, the one line that says so), then the list of
     * what each permission is for. Exactly one closing line is shown ({@link Policy#permissionsVerdict}).
     */
    private void permissions() {
        content.addView(Ui.title(this, "Permissions"));
        para("Hodegos needs these to reach your dash.");
        boolean bt = nearbyGranted(), notif = notificationsAllowed(), fine = ParkedSpot.hasFine(this), loc = ParkedSpot.hasPermission(this);
        boolean oldScan = Perms.scanNeedsLocation();

        String[] ask = missingPerms();
        java.util.List<String> blockedNames = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31 && !bt && nearbyBlocked()) blockedNames.add("Nearby devices");
        if (!notif && Perms.blocked(this, Manifest.permission.POST_NOTIFICATIONS)) blockedNames.add("Notifications");
        // Location is optional: once Android no longer asks for it, this page offers no button for it (weather and
        // Find my scooter say how to allow it when they need it). Only Android 8 to 11 need it here, for the scan.
        boolean locationAskable = !Perms.anyBlocked(this, ParkedSpot.permissions());
        if (oldScan && !fine && !locationAskable) blockedNames.add("Location");
        boolean notifSwitch = !notif && Build.VERSION.SDK_INT < 33;     // nothing to ask: switched off in the phone's settings
        boolean needed = (Build.VERSION.SDK_INT >= 31 && !bt) || !notif || (oldScan && !fine);
        // is something required among what Android still asks about? (else the request is for the optional location only)
        boolean askNeeded = (Build.VERSION.SDK_INT >= 31 && !bt && !nearbyBlocked()) || (!notif && !notifSwitch && !Perms.blocked(this, Manifest.permission.POST_NOTIFICATIONS))
                || (oldScan && !fine && locationAskable);
        if (ask.length > 0) {
            key(askNeeded ? "Allow" : "Allow location (optional)", askNeeded, () -> {
                fineBefore = ParkedSpot.hasFine(this);
                Perms.request(this, REQ_ALL, "Permissions", ask);       // none of these is blocked: Android shows its questions
            });
        }
        if (!blockedNames.isEmpty()) {
            // Android no longer asks for these (denied before): only its settings can allow them
            TextView t = para(Perms.blockedText(String.join(" or ", blockedNames)));
            t.setTextColor(Ui.WARN);
        }
        if (notifSwitch) para("Notifications are off for Hodegos. In the phone's settings: Notifications, switch on.").setTextColor(Ui.WARN);
        if (!blockedNames.isEmpty() || notifSwitch) key("Open the phone's settings", needed && !askNeeded, () -> Perms.openAppSettings(this));
        String verdict = Policy.permissionsVerdict(needed, fine, loc, locationAskable);
        if (!verdict.isEmpty()) para(verdict).setTextColor(Ui.OK);

        LinearLayout card = Ui.card(this);
        if (Build.VERSION.SDK_INT >= 31) permLine(card, "Bluetooth (nearby devices)", "To find and connect to your dash.", bt, "Not allowed yet", true);
        else permLine(card, "Bluetooth", "To find and connect to your dash.", true, "", true);
        String notices = "For connection, navigation and download notices.", where = "For weather, the parked spot and offline navigation.";
        permLine(card, "Notifications", notices, notif, notifSwitch ? "Off" : "Not allowed yet", false);
        permLine(card, "Location (optional)", where
                        + (oldScan ? " On this version of Android, also to scan for your dash." : ""),
                fine, loc ? "Approximate only" : "Not allowed", false);
        content.addView(card, Ui.block(this, 12));

        // "Remember where I parked" keeps its own switch, shown here; when allowing location switched it on, the page says so
        if (loc) {
            LinearLayout park = Ui.card(this);
            park.addView(Ui.toggle(this, "Remember where I parked", ParkedSpot.enabled(this), (v, c) -> {
                parkDefaulted = false;
                SettingsActivity.setParking(this, c, this::render);       // switching off asks before it deletes a saved spot
            }));
            if (parkDefaulted && ParkedSpot.enabled(this))
                park.addView(Ui.text(this, "Switched on because you allowed precise location.", Ui.T_SMALL, Ui.ACCENT_HI, false));
            park.addView(Ui.small(this, ParkedSpot.PRIVACY));
            if (!fine) park.addView(Ui.text(this, ParkedSpot.approxNote(this), Ui.T_SMALL, Ui.WARN, false));
            content.addView(park, Ui.block(this, 12));
        }
        if (oldScan && !Perms.locationOn(this)) {
            LinearLayout off = Ui.card(this);
            off.addView(Ui.text(this, "Location is off", Ui.T_HEAD, Ui.TEXT, true));
            off.addView(Ui.text(this, "Scanning for your dash needs Location on, only while pairing.",
                    Ui.T_SMALL, Ui.WARN, false));
            off.addView(Ui.primary(this, "Open Location settings", v -> { Perms.openLocationSettings(this); watch(); }), Ui.block(this, 10));
            content.addView(off, Ui.block(this, 12));
        }
        para("Notification access comes after pairing.");
    }

    /**
     * What notification access is for, under the button of the Navigation step while Google Maps is the source
     * (the button itself is at the top of the page, see {@link #source}). It is asked on that step, right after
     * pairing, because Android's short "Allow" dialog needs the paired dash ({@link NotifyAccess}).
     */
    private void notificationAccessWhy() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.text(this, "Notification access", Ui.T_HEAD, Ui.TEXT, true));
        card.addView(Ui.text(this, "Hodegos reads only the Google Maps directions. Calls and messages stay off unless you switch them on in the next step."
                        + (Config.lastDash(this) != null ? "" : "\n\n" + NotifyAccess.HOW),
                Ui.T_SMALL, Ui.DIM, false));
        content.addView(card, Ui.block(this, 12));
    }

    /**
 * Optional: what else the dash shows (calls, texts, app notifications). All of it comes from the one
 * notification access, so the only question here is that one, and only when a switch is on.
 */
    private void show() {
        content.addView(Ui.title(this, "Show on the dash"));
        para("Optional: calls, texts and app notifications. All off until you switch them on.");
        LinearLayout card = Ui.card(this);
        card.addView(showToggle("Missed calls", Config.FWD_MISSED));
        card.addView(showToggle("Incoming calls", Config.FWD_CALLS));
        card.addView(showToggle("Text messages", Config.FWD_SMS));
        card.addView(showToggle("App notifications", Config.FWD_APPS));
        if (Config.flag(this, Config.FWD_APPS)) card.addView(Ui.small(this, "Choose the apps in Settings."));
        card.addView(Ui.small(this, SettingsActivity.NOTIFY_PRIVACY), Ui.block(this, 8));
        content.addView(card, Ui.block(this, 12));
        if (Config.forwardingOn(this) && !Config.notificationAccess(this)) {
            para("Needs notification access.").setTextColor(Ui.WARN);
            key("Allow notification access", true, () -> NotifyAccess.request(this));
            if (Config.lastDash(this) == null) para(NotifyAccess.HOW);
        }
    }

    private android.widget.Switch showToggle(String label, String key) {
        return Ui.toggle(this, label, Config.flag(this, key), (v, on) -> {
            Config.set(this, key, on);
            Ui.animate(content);
            render();
        });
    }

    private void weather() {
        content.addView(Ui.title(this, "Weather on the dash"));
        para("Optional: the weather now and for the next hours.");
        LinearLayout card = Ui.card(this);
        boolean on = WeatherFeed.enabled(this);
        card.addView(Ui.toggle(this, "Send the weather to the dash", on, (v, c) -> {
            Config.set(this, WeatherFeed.ON, c);
            Ui.animate(content);
            render();
        }));
        card.addView(Ui.small(this, SettingsActivity.weatherPrivacy(this)));
        if (on) {
            boolean device = WeatherFeed.SRC_DEVICE.equals(WeatherFeed.source(this));
            String city = Config.p(this).getString(WeatherFeed.CITY, "");
            android.widget.RadioGroup g = new android.widget.RadioGroup(this);
            g.addView(SettingsActivity.radio(this, city.isEmpty() ? "A city I choose" : "City: " + city, 1));
            g.addView(SettingsActivity.radio(this, "Phone's location (approximate)", 2));
            g.check(device ? 2 : 1);
            g.setOnCheckedChangeListener((grp, id) -> {
                Config.p(this).edit().putString(WeatherFeed.SOURCE, id == 2 ? WeatherFeed.SRC_DEVICE : WeatherFeed.SRC_CITY).apply();
                if (id == 2 && !WeatherFeed.hasLocationPermission(this)) {
                    tried[WEATHER] = true;
                    Perms.request(this, REQ_LOCATION, "Location", Manifest.permission.ACCESS_COARSE_LOCATION);
                    watch();
                }
                render();
            });
            card.addView(g, Ui.block(this, 8));
            if (device) {
                card.addView(Ui.small(this, SettingsActivity.WEATHER_GEOCODER));
                boolean ok = WeatherFeed.hasLocationPermission(this);
                LinearLayout st = Ui.row(this);
                st.addView(Ui.chip(this, ok ? R.drawable.ic_check : R.drawable.ic_warn, ok ? "Allowed" : "Not allowed yet", ok ? Ui.OK : Ui.WARN));
                card.addView(st, Ui.block(this, 8));
                boolean blocked = !ok && Perms.blocked(this, Manifest.permission.ACCESS_COARSE_LOCATION);
                if (blocked) card.addView(Ui.text(this, Perms.blockedText("Location"), Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 8));
                // the step's action while weather is on and has nothing to go by yet: also the bottom button
                Runnable allow = () -> Perms.requestOrOpen(this, REQ_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION);
                String label = blocked ? "Open the phone's settings" : "Allow approximate location";
                if (!ok) {
                    bottom(label, allow);
                    card.addView(Ui.primary(this, label, v -> act(allow)), Ui.block(this, 10));
                }
            } else {
                Runnable choose = () -> SettingsActivity.askCity(this, this::render);
                if (city.isEmpty()) bottom("Choose a city", choose);
                card.addView(Ui.primary(this, city.isEmpty() ? "Choose a city" : "Change city", v -> act(choose)), Ui.block(this, 8));
            }
        }
        content.addView(card, Ui.block(this, 12));
        if (on && !Config.p(this).contains(WeatherFeed.SOURCE) && WeatherFeed.SRC_DEVICE.equals(WeatherFeed.source(this)))
            para("Uses the phone's location because you allowed it. Or choose a city.");
    }

    private void done() {
        content.addView(Ui.title(this, "All set"));
        para("Hodegos connects when you turn the key on. To stop it, tap Quit on the home screen or in its notification.");
        boolean access = Config.notificationAccess(this), calls = Config.forwardingOn(this);
        String how = "To navigate, start a route in Google Maps.";
        boolean osm = Config.SOURCE_OSM.equals(Config.navSource(this));
        String no = osm ? "" : noMapsSource();
        if (osm) how = "To navigate, tap Navigate on the home screen.";
        else if (!no.isEmpty()) how = "To navigate, choose OpenStreetMap in Settings.";
        para(how);
        StringBuilder missing = new StringBuilder();
        if (Config.lastDash(this) == null) missing.append("\u2022 No dash paired.\n");
        if (!nearbyGranted()) missing.append("\u2022 Bluetooth not allowed.\n");
        if (!notificationsAllowed())
            missing.append("\u2022 Notifications not allowed: no connection notice.\n");
        if (osm) {
            String map = Downloads.setupMissing(Osm.installedFiles(this), Osm.pendingDownloads(this));
            if (!map.isEmpty()) missing.append("\u2022 ").append(map).append('\n');
            if (!ParkedSpot.hasFine(this)) missing.append("\u2022 Precise location not allowed: no directions.\n");
            if (calls && !access) missing.append("\u2022 Notification access off: no calls, messages or app notifications.\n");
        } else if (!no.isEmpty()) {
            missing.append("\u2022 ").append(no).append(" No directions.\n");
            if (calls && !access) missing.append("\u2022 Notification access off: no calls, messages or app notifications.\n");
        } else if (!access) missing.append(calls ? "\u2022 Notification access off: no directions, calls, messages or app notifications.\n" : "\u2022 Notification access off: no directions.\n");
        if (Config.flag(this, Config.FWD_APPS) && Config.forwardedAppCount(this) == 0) missing.append("\u2022 App notifications: no apps chosen.\n");
        if (WeatherFeed.enabled(this) && WeatherFeed.SRC_CITY.equals(WeatherFeed.source(this)) && Config.p(this).getString(WeatherFeed.CITY, "").isEmpty())
            missing.append("\u2022 Weather: no city chosen.\n");
        if (WeatherFeed.enabled(this) && WeatherFeed.SRC_DEVICE.equals(WeatherFeed.source(this)) && !WeatherFeed.hasLocationPermission(this))
            missing.append("\u2022 Weather: location not allowed.\n");
        if (missing.length() > 0) {
            TextView t = para("Still to do, here or later in Settings:\n" + missing.toString().trim());
            t.setTextColor(Ui.WARN);
        }
    }

    // ---------------------------------------------------------------- callbacks

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        NotifyAccess.onActivityResult(this, req, res);
        pairing.onActivityResult(req, res);     // Bluetooth was switched on for a scan: it starts now
        refresh();
        watch();                // the answer to Android's next question (the access itself) follows this one
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        if (code == REQ_ALL && !fineBefore && ParkedSpot.hasFine(this) && !Config.p(this).contains(ParkedSpot.ON)) {
            // Precise location was allowed in this step and the user never touched the switch: "Remember where I
            // parked" starts switched on, and the page says so next to its switch.
            ParkedSpot.setEnabled(this, true);
            parkDefaulted = true;
        }
        DashService.locationUseChanged();
        startForSaved();
        render();
        watch();
        pairing.onPermissionResult();       // "Scan" had to ask first: the scan starts now that it may
    }

    /** Any thread: the settings are read on the UI thread. */
    @Override
    public void onDashState() {
        runOnUiThread(() -> {
            if (pairStatus == null || isFinishing() || isDestroyed()) return;
            DashService s = DashService.get();
            final boolean ok = s != null && s.isConnected();
            // a connect that failed, Bluetooth switched on: the note is over
            pairNote = PairNote.next(pairNote, pairing.unproven(), ok, !Boolean.FALSE.equals(DashService.bluetoothOn(this)), Perms.locationOn(this),
                    s != null && s.connectPending(), SystemClock.elapsedRealtime() - pairNoteAt);
            ui.removeCallbacks(noteCheck);
            if (PairNote.isConnecting(pairNote)) ui.postDelayed(noteCheck, 1000);      // the end of a failed connect is not reported
            final String text;
            if (ok) text = "\u2713 Connected to your dash";
            else if (pairNote != null) text = pairNote;
            else if (DashService.savedDashUnpaired(this)) text = "The dash is no longer paired. Pair it again.";
            else if (DashService.savedDashForgotPhone(this)) text = Pairing.FORGOT_PHONE;
            else if (Config.lastDash(this) != null) text = "Dash saved. It connects when the key is on.";
            else text = "No dash paired yet.";
            Ui.setText(pairStatus, text);
            pairStatus.setTextColor(ok ? Ui.OK : Ui.WARN);
            refresh();          // a dash was just saved: the bottom button is "Next" from here
        });
    }

    @Override public void log(String msg) { DashService.logLine(msg); }

    @Override
    public void status(String msg) {
        pairNote = msg;
        pairNoteAt = SystemClock.elapsedRealtime();
        onDashState();
    }
}
