package dev.hodegos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import dev.hodegos.weather.Weather;
import java.util.List;

/** Settings: navigation, weather, what to forward to the dash, find my scooter (remember where I parked), setup, report a problem, about (privacy, license). */
public class SettingsActivity extends Activity implements DashService.Listener {
    private static final int REQ_LOCATION = 20, REQ_PARK = 21;
    /** What the weather feature sends where. Shown wherever weather is switched on (here and in the setup wizard). */
    static String weatherPrivacy(android.content.Context c) {
        return "Sends your rough location (about " + (Config.dashMiles(c) ? "0.6 mi" : "1 km") + ") or your city to a weather service, nothing else.";
    }
    static final String WEATHER_GEOCODER = "The phone's location service also looks up the place name.";

    /** What "Show on the dash" does with notifications. Shown with its switches here and with notification access in the setup wizard. */
    static final String NOTIFY_PRIVACY = "Notifications go only to the dash. Nothing is kept or sent elsewhere.";

    private TextView accessHelp, weatherState, accessHow;
    private Button accessBtn;
    private LinearLayout weatherCard, fwdCard, parkCard, accessChip;
    private LinearLayout osmBox;
    private RadioGroup sourceBox;
    private KeepPlace place;
    private boolean alive, accessShown;
    /** Android reports notification access a moment after its dialog closed: looked at twice a second for 10 s after coming back. */
    private long watchFrom;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!alive) return;
            if (Config.notificationAccess(SettingsActivity.this) != accessShown) { accessLine(); buildForwarding(); }
            if (dev.hodegos.proto.Policy.wizardPollOn(android.os.SystemClock.elapsedRealtime() - watchFrom)) ui.postDelayed(this, dev.hodegos.proto.Policy.WIZARD_POLL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        LinearLayout root = Ui.screen(this, "Settings", true);
        place = new KeepPlace((android.view.ViewGroup) root.getParent().getParent());

        LinearLayout nav = Ui.card(this);
        nav.addView(Ui.label(this, "Navigation"));
        sourceBox = sourceGroup(this, () -> { buildOsm(); accessLine(); });
        nav.addView(sourceBox);
        osmBox = Ui.column(this);
        nav.addView(osmBox);
        buildOsm();
        LinearLayout chipRow = Ui.row(this);
        accessChip = Ui.chip(this, R.drawable.ic_off, "Notification access off", Ui.DIM);
        chipRow.addView(accessChip, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        nav.addView(chipRow, Ui.block(this, 8));
        accessHelp = Ui.small(this, "");
        nav.addView(accessHelp);
        // not allowed yet: Android's own question; allowed: the settings page, where it can be taken away again
        accessBtn = Ui.secondary(this, "Allow notification access", v -> {
            if (Config.notificationAccess(this)) NotifyAccess.openSettings(this); else NotifyAccess.request(this);
        });
        nav.addView(accessBtn, Ui.block(this, 8));
        accessHow = Ui.small(this, NotifyAccess.HOW);
        nav.addView(accessHow);
        root.addView(nav, Ui.block(this, 4));

        weatherCard = Ui.card(this);
        root.addView(weatherCard, Ui.block(this, 12));
        buildWeather();

        fwdCard = Ui.card(this);
        root.addView(fwdCard, Ui.block(this, 12));
        buildForwarding();

        parkCard = Ui.card(this);
        root.addView(parkCard, Ui.block(this, 12));
        buildPark();

        LinearLayout setup = Ui.card(this);
        setup.addView(Ui.label(this, "Setup"));
        setup.addView(Ui.secondary(this, "Run setup again", v -> startActivity(new Intent(this, SetupWizardActivity.class))), Ui.block(this, 6));
        root.addView(setup, Ui.block(this, 12));

        TextView[] reportSub = new TextView[1];
        root.addView(Ui.navCard(this, R.drawable.ic_report, "Report a problem", reportSub, v -> ReportActivity.open(this)), Ui.block(this, 12));
        reportSub[0].setText("You send it yourself, by email.");

        LinearLayout about = Ui.card(this);
        about.addView(Ui.label(this, "About"));
        String version = "?";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        about.addView(Ui.text(this, "Hodegos " + version, Ui.T_HEAD, Ui.TEXT, true));
        // the credits are on the License page
        about.addView(Ui.text(this, "Free software (GPL-3.0), no warranty. Works with KYMCO Noodoe dashes. Not affiliated with or endorsed by KYMCO.", Ui.T_SMALL, Ui.DIM, false));
        about.addView(Ui.secondary(this, "Privacy", v -> InfoActivity.open(this, InfoActivity.PRIVACY)), Ui.block(this, 10));
        about.addView(Ui.secondary(this, "License", v -> InfoActivity.open(this, InfoActivity.LICENSE)), Ui.block(this, 8));
        about.addView(Ui.secondary(this, "Source code", v -> Ui.openWeb(this, Config.SOURCE_URL)), Ui.block(this, 8));
        // a store build shows no donation link. The web page and the build made from the source carry it.
        if (PackSource.get(this) == null) {
            about.addView(Ui.secondary(this, "Donate", v -> Ui.openWeb(this, Config.DONATE_URL)), Ui.block(this, 8));
            about.addView(Ui.small(this, "Hodegos is free. A donation is optional and opens in your browser."), Ui.block(this, 4));
        }
        root.addView(about, Ui.block(this, 12));
    }

    /** Under the source choice, while OpenStreetMap is chosen: the offline maps and what routes avoid. */
    private void buildOsm() { place.keep(this::drawOsm); }

    private void drawOsm() {
        osmBox.removeAllViews();
        if (!Config.SOURCE_OSM.equals(Config.navSource(this))) return;
        int files = Osm.installedFiles(this);
        long bytes = Osm.installedBytes(this);
        osmBox.addView(Ui.secondary(this, "Offline maps", v -> Osm.openMaps(this, false)), Ui.block(this, 6));
        osmBox.addView(Ui.small(this, files == 0 ? "No offline maps yet." : Osm.size(bytes) + " on this phone."));
        osmBox.addView(Ui.text(this, "Avoid", Ui.T_SMALL, Ui.DIM, true), Ui.block(this, 10));
        Osm.avoidToggles(this, osmBox);
    }

    /** Store the source. Leaving OpenStreetMap ends a navigation it was running ({@link #sourceGroup} asks first). */
    static void setSource(Activity a, boolean osm) {
        Config.p(a).edit().putString(Config.NAV_SOURCE, osm ? Config.SOURCE_OSM : Config.SOURCE_GOOGLE).apply();
        if (!osm) Osm.stop();
        NotificationRouter.readMaps();
    }

    /** The notification-access chip and its one line of help. */
    private void accessLine() {
        if (accessChip == null || accessBtn == null || accessHow == null) return;
        boolean ok = Config.notificationAccess(this);
        int offIcon = R.drawable.ic_warn, offColor = Ui.WARN;
        String help = "Needed for Google Maps directions.";
        if (Config.SOURCE_OSM.equals(Config.navSource(this))) {     // a warning only while Google Maps, which needs the access, is the source
            offIcon = R.drawable.ic_off;
            offColor = Ui.DIM;
            help = "Optional, for calls and messages.";
        }
        accessShown = ok;
        Ui.setChip(accessChip, ok ? R.drawable.ic_check : offIcon,
                ok ? "Notification access allowed" : "Notification access off", ok ? Ui.OK : offColor);
        accessHelp.setText(help);
        Ui.show(accessHelp, !ok);
        accessBtn.setText(ok ? "Notification access\u2026" : "Allow notification access");
        Ui.show(accessHow, !ok);
    }

    /**
     * "Remember where I parked" on or off. Switching it off deletes the saved spot, so with a spot saved it asks
     * first, as "Forget parked spot" does. then = draw the switch again (it shows what is stored).
     */
    static void setParking(Activity a, boolean on, Runnable then) {
        if (on || !ParkedSpot.saved(a)) {
            if (on != ParkedSpot.enabled(a)) ParkedSpot.setEnabled(a, on);
            then.run();
            return;
        }
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Forget the parked spot?")
                .setMessage("Switching this off deletes the saved spot.")
                .setPositiveButton("Switch off", (d, w) -> ParkedSpot.setEnabled(a, false))
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(d -> { if (!a.isFinishing() && !a.isDestroyed()) then.run(); }).show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        accessLine();
        watchFrom = android.os.SystemClock.elapsedRealtime();
        ui.removeCallbacks(poll);
        ui.postDelayed(poll, dev.hodegos.proto.Policy.WIZARD_POLL_MS);
        sourceBox.check(Config.SOURCE_OSM.equals(Config.navSource(this)) ? 2 : 1);     // "Run setup again" may have changed it
        buildOsm();                 // back from Offline maps: the size may have changed
        buildForwarding();          // back from Android's notification access dialog or screen
        buildPark();                // back from the app's permission page
        buildWeather();             // back from the app's permission page, or from the setup
    }

    @Override
    protected void onStart() {
        super.onStart();
        DashService.addListener(this);
        DashService.appInForeground(this);
        WeatherFeed.rememberLocation(this);     // a screen is visible: only then is the location read for the weather
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onStop() {
        DashService.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override public void onDashState() { runOnUiThread(() -> { if (alive && weatherState != null) showWeatherState(); }); }

    // ---------------------------------------------------------------- show on the dash

    private void buildForwarding() { if (fwdCard != null) place.keep(this::drawForwarding); }

    private void drawForwarding() {
        fwdCard.removeAllViews();
        fwdCard.addView(Ui.label(this, "Show on the dash"));
        fwdCard.addView(fwdToggle("Missed calls", Config.FWD_MISSED));
        fwdCard.addView(fwdToggle("Incoming calls", Config.FWD_CALLS));
        // the dash shows its caller screen only when its notification list is not empty, so ringing puts the caller there first
        fwdCard.addView(Ui.small(this, "A ringing call also shows in the dash's notification list."));
        fwdCard.addView(fwdToggle("Text messages", Config.FWD_SMS));
        fwdCard.addView(fwdToggle("App notifications", Config.FWD_APPS));
        if (Config.flag(this, Config.FWD_APPS)) {
            int n = Config.forwardedAppCount(this);
            fwdCard.addView(Ui.secondary(this, n == 0 ? "Choose apps (none chosen)" : "Choose apps (" + n + " chosen)", v -> chooseApps()), Ui.block(this, 6));
            fwdCard.addView(Ui.small(this, "Only ticked apps reach the dash."));
        }
        fwdCard.addView(Ui.small(this, NOTIFY_PRIVACY), Ui.block(this, 8));
        if (Config.forwardingOn(this) && NotificationRouter.lockScreenHidesContent(this))
            fwdCard.addView(Ui.small(this, "Your lock screen hides notification content, so the dash shows only the app name."), Ui.block(this, 6));
        if (Config.forwardingOn(this) && !Config.notificationAccess(this)) {
            TextView warn = Ui.text(this, "Needs notification access.", Ui.T_SMALL, Ui.WARN, false);
            fwdCard.addView(warn, Ui.block(this, 8));
            fwdCard.addView(Ui.secondary(this, "Allow notification access", v -> NotifyAccess.request(this)), Ui.block(this, 6));
            fwdCard.addView(Ui.small(this, NotifyAccess.HOW));
        }
    }

    private Switch fwdToggle(String label, String key) {
        return Ui.toggle(this, label, Config.flag(this, key), (v, on) -> {
            Config.set(this, key, on);
            Ui.animate(fwdCard);
            buildForwarding();
        });
    }

    /** Tick list of the apps with a launcher icon (plus any already chosen). Loaded off the UI thread: labels take a moment. */
    private void chooseApps() {
        new Thread(() -> {
            final java.util.Set<String> chosen = Config.forwardedApps(this);
            final String sms = NotificationRouter.defaultSmsPackage(this);
            final java.util.Map<String, String> names = new java.util.HashMap<>();
            try {
                android.content.pm.PackageManager pm = getPackageManager();
                Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(launcher, 0)) {
                    String pkg = ri.activityInfo == null ? null : ri.activityInfo.packageName;
                    if (pkg == null || pkg.equals(getPackageName()) || pkg.equals(sms) || names.containsKey(pkg)) continue;
                    CharSequence l = ri.activityInfo.applicationInfo != null ? pm.getApplicationLabel(ri.activityInfo.applicationInfo) : ri.loadLabel(pm);
                    names.put(pkg, l == null || l.toString().trim().isEmpty() ? pkg : l.toString().trim());
                }
                // apps that only the work profile has; a tick counts for the app in every profile
                for (android.os.UserHandle user : NotificationRouter.otherProfiles(this)) {
                    try {
                        for (android.content.pm.LauncherActivityInfo i : getSystemService(android.content.pm.LauncherApps.class).getActivityList(null, user)) {
                            String pkg = i.getApplicationInfo().packageName;
                            if (pkg.equals(getPackageName()) || pkg.equals(sms) || names.containsKey(pkg)) continue;
                            names.put(pkg, pm.getApplicationLabel(i.getApplicationInfo()) + " (work)");
                        }
                    } catch (RuntimeException e) {      // that profile is paused or locked
                        DashService.logLine("could not list the work profile's apps: " + e.getClass().getSimpleName());
                    }
                }
                for (String pkg : chosen) {
                    if (names.containsKey(pkg) || pkg.equals(sms)) continue;
                    try { names.put(pkg, String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)))); }
                    catch (Exception e) { names.put(pkg, pkg); }
                }
            } catch (RuntimeException e) {
                DashService.logLine("could not list the apps: " + e);
            }
            final List<String> pkgs = new java.util.ArrayList<>(names.keySet());
            pkgs.sort((x, y) -> {
                boolean cx = chosen.contains(x), cy = chosen.contains(y);
                if (cx != cy) return cx ? -1 : 1;           // ticked ones first
                int c = names.get(x).compareToIgnoreCase(names.get(y));
                return c != 0 ? c : x.compareTo(y);
            });
            runOnUiThread(() -> {
                if (!alive || isFinishing()) return;
                String[] labels = new String[pkgs.size()];
                boolean[] on = new boolean[pkgs.size()];
                for (int i = 0; i < labels.length; i++) { labels[i] = names.get(pkgs.get(i)); on[i] = chosen.contains(pkgs.get(i)); }
                final java.util.Set<String> pick = new java.util.HashSet<>();
                for (int i = 0; i < on.length; i++) if (on[i]) pick.add(pkgs.get(i));
                AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Apps shown on the dash");
                if (labels.length == 0) b.setMessage("No apps found.");
                else b.setMultiChoiceItems(labels, on, (d, which, checked) -> { if (checked) pick.add(pkgs.get(which)); else pick.remove(pkgs.get(which)); });
                b.setPositiveButton("Done", (d, w) -> { Config.setForwardedApps(this, pick); buildForwarding(); })
                        .setNegativeButton("Cancel", null).show();
            });
        }, "hodegos-apps").start();
    }

    // ---------------------------------------------------------------- find my scooter

    /** "Remember where I parked": the switch, what it does with the location, and the permission it needs. */
    private void buildPark() {
        if (parkCard == null) return;
        place.keep(this::drawPark);
    }

    private void drawPark() {
        parkCard.removeAllViews();
        parkCard.addView(Ui.label(this, "Find my scooter"));
        boolean on = ParkedSpot.enabled(this);
        parkCard.addView(Ui.toggle(this, "Remember where I parked", on, (v, c) -> {
            if (c == ParkedSpot.enabled(this)) return;          // the switch drawn again, not a tap
            if (c && !ParkedSpot.hasPermission(this)) Perms.request(this, REQ_PARK, "Location", ParkedSpot.permissions());
            setParking(this, c, () -> { Ui.animate(parkCard); buildPark(); });
        }));
        parkCard.addView(Ui.small(this, ParkedSpot.PRIVACY + " Switching it off deletes the saved spot."));
        if (!on) return;
        if (!ParkedSpot.hasPermission(this)) {
            boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
            parkCard.addView(Ui.text(this, "Location is not allowed, so no spot is saved." + (blocked ? " " + Perms.blockedText("Location") : ""),
                    Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 8));
            parkCard.addView(Ui.secondary(this, blocked ? "Open the phone's settings" : "Allow location",
                    v -> Perms.requestOrOpen(this, REQ_PARK, ParkedSpot.permissions())), Ui.block(this, 6));
        } else if (!ParkedSpot.hasFine(this)) {
            boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
            parkCard.addView(Ui.text(this, ParkedSpot.approxNote(this) + (blocked ? " " + Perms.blockedLocationText(this) : ""), Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 8));
            parkCard.addView(Ui.secondary(this, blocked ? "Open the phone's settings" : "Allow precise location",
                    v -> Perms.requestOrOpen(this, REQ_PARK, ParkedSpot.permissions())), Ui.block(this, 6));
        }
        if (ParkedSpot.hasPermission(this) && !ParkedSpot.hasAlways(this)) {
            parkCard.addView(Ui.small(this, ParkedSpot.ALWAYS), Ui.block(this, 8));
            parkCard.addView(Ui.secondary(this, "Allow all the time", v -> {
                if (android.os.Build.VERSION.SDK_INT >= 29) Perms.requestOrOpen(this, REQ_PARK, Manifest.permission.ACCESS_BACKGROUND_LOCATION);
            }), Ui.block(this, 6));
        }
        parkCard.addView(Ui.secondary(this, "Open Find my scooter", v -> startActivity(new Intent(this, FindActivity.class))), Ui.block(this, 8));
    }

    // ---------------------------------------------------------------- weather

    private void showWeatherState() {
        String st = WeatherFeed.status(this);
        Ui.setText(weatherState, st);
        weatherState.setTextColor(Config.p(this).getString(WeatherFeed.LAST_ERROR, "").isEmpty() ? Ui.DIM : Ui.WARN);
    }

    private void buildWeather() { place.keep(this::drawWeather); }

    private void drawWeather() {
        weatherCard.removeAllViews();
        weatherState = null;
        boolean on = WeatherFeed.enabled(this);
        weatherCard.addView(Ui.label(this, "Weather on the dash"));
        weatherCard.addView(Ui.toggle(this, "Send the weather to the dash", on, (v, c) -> {
            Config.set(this, WeatherFeed.ON, c);
            Ui.animate(weatherCard);
            buildWeather();
            if (c) WeatherFeed.refresh(this, true);
        }));
        weatherCard.addView(Ui.small(this, weatherPrivacy(this)));
        if (!on) return;
        boolean device = WeatherFeed.SRC_DEVICE.equals(WeatherFeed.source(this));
        weatherCard.addView(Ui.text(this, "Where", Ui.T_SMALL, Ui.DIM, true), Ui.block(this, 12));
        RadioGroup g = new RadioGroup(this);
        String city = Config.p(this).getString(WeatherFeed.CITY, "");
        g.addView(radio(this, city.isEmpty() ? "A city I choose" : "City: " + city, 1));
        g.addView(radio(this, "Phone's location (approximate)", 2));
        g.check(device ? 2 : 1);
        g.setOnCheckedChangeListener((grp, id) -> {
            Config.p(this).edit().putString(WeatherFeed.SOURCE, id == 2 ? WeatherFeed.SRC_DEVICE : WeatherFeed.SRC_CITY).apply();
            if (id == 2 && !WeatherFeed.hasLocationPermission(this)) Perms.request(this, REQ_LOCATION, "Location", Manifest.permission.ACCESS_COARSE_LOCATION);
            Ui.animate(weatherCard);
            buildWeather();
            WeatherFeed.refresh(this, true);
        });
        weatherCard.addView(g);
        if (device) {
            weatherCard.addView(Ui.small(this, WEATHER_GEOCODER));
            if (!WeatherFeed.hasLocationPermission(this)) {
                boolean blocked = Perms.blocked(this, Manifest.permission.ACCESS_COARSE_LOCATION);
                if (blocked) weatherCard.addView(Ui.text(this, Perms.blockedText("Location"), Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 6));
                weatherCard.addView(Ui.secondary(this, blocked ? "Open the phone's settings" : "Allow approximate location",
                        v -> Perms.requestOrOpen(this, REQ_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)), Ui.block(this, 8));
            }
        } else {
            weatherCard.addView(Ui.secondary(this, city.isEmpty() ? "Choose a city" : "Change city", v -> askCity(this, this::cityChosen)), Ui.block(this, 8));
        }
        weatherCard.addView(Ui.toggle(this, "Send temperatures in Celsius", Config.flag(this, WeatherFeed.SEND_C), (v, c) -> {
            Config.set(this, WeatherFeed.SEND_C, c);
            WeatherFeed.refresh(this, false);
        }), Ui.block(this, 4));
        weatherCard.addView(Ui.small(this, "Leave off unless the dash shows wrong temperatures."));
        weatherState = Ui.text(this, Ui.T_SMALL, Ui.DIM, false);
        weatherState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);     // the answer to "Update now"
        weatherCard.addView(weatherState, Ui.block(this, 12));
        showWeatherState();
        weatherCard.addView(Ui.secondary(this, "Update now", v -> {
            weatherState.setText("Updating\u2026");
            weatherState.setTextColor(Ui.DIM);
            WeatherFeed.refresh(this, true);
        }), Ui.block(this, 8));
    }

    private void cityChosen() {
        buildWeather();
        WeatherFeed.refresh(this, true);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        if (code == REQ_PARK) {
            DashService.locationUseChanged();       // the service may now keep seeing the position in the background
            buildPark();
            return;
        }
        if (code != REQ_LOCATION) return;
        buildWeather();
        WeatherFeed.refresh(this, true);
    }

    /** Ask for a city name, look it up at Open-Meteo, let the user pick one of the matches, store it. Shared with the wizard. */
    static void askCity(Activity a, Runnable onChosen) {
        EditText ed = new EditText(a);
        ed.setSingleLine(true);
        ed.setHint("City name");
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_BODY);
        LinearLayout box = Ui.column(a);
        box.setPadding(Ui.dp(a, 20), Ui.dp(a, 8), Ui.dp(a, 20), 0);
        box.addView(ed);
        TextView msg = Ui.text(a, "The name is sent to the weather service.", Ui.T_SMALL, Ui.DIM, false);
        msg.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(msg);
        AlertDialog d = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Choose a city").setView(box)
                .setPositiveButton("Search", null).setNegativeButton("Cancel", null).create();
        d.show();
        Button search = d.getButton(AlertDialog.BUTTON_POSITIVE);
        search.setOnClickListener(v -> {
            String q = ed.getText().toString().trim();
            if (q.length() < 2) { msg.setText("Type at least two letters."); return; }
            search.setEnabled(false);
            msg.setText("Searching\u2026");
            new Thread(() -> {
                List<Weather.Place> found = null;
                String err = null;
                try { found = WeatherFeed.search(q); }
                catch (Weather.Busy e) { err = "The search is busy. Try again in a few minutes."; }
                catch (Exception e) { err = "The search needs internet."; }
                final List<Weather.Place> places = found;
                final String error = err;
                a.runOnUiThread(() -> {
                    if (a.isFinishing() || a.isDestroyed() || !d.isShowing()) return;
                    search.setEnabled(true);
                    if (error != null) { msg.setText(error); return; }
                    if (places.isEmpty()) { msg.setText("No place with that name. Check the spelling."); return; }
                    d.dismiss();
                    String[] labels = new String[places.size()];
                    for (int i = 0; i < labels.length; i++) labels[i] = places.get(i).label();
                    new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Which one?")
                            .setItems(labels, (x, which) -> { WeatherFeed.setCity(a, places.get(which)); onChosen.run(); })
                            .setNegativeButton("Cancel", null).show();
                });
            }, "hodegos-geocode").start();
        });
    }

    // ---------------------------------------------------------------- shared pieces

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        NotifyAccess.onActivityResult(this, req, res);
    }

    /**
     * The two navigation sources as radio buttons, stored on change; changed = the page follows. Shared with the
     * setup wizard. Choosing Google Maps while an OpenStreetMap navigation runs would stop it: that is asked
     * first, and "Cancel" puts the choice back.
     */
    static RadioGroup sourceGroup(Activity a, Runnable changed) {
        RadioGroup g = new RadioGroup(a);
        g.addView(radio(a, "Google Maps", 1));
        g.addView(radio(a, "OpenStreetMap (offline)", 2));
        g.check(Config.SOURCE_OSM.equals(Config.navSource(a)) ? 2 : 1);
        g.setOnCheckedChangeListener((grp, id) -> {
            // check() from code first reports the button it has just switched off
            RadioButton b = grp.findViewById(id);
            if (b == null || !b.isChecked()) return;
            boolean osm = id == 2;
            if (osm == Config.SOURCE_OSM.equals(Config.navSource(a))) return;       // put back by "Cancel" below
            if (osm || !Osm.active()) {
                setSource(a, osm);
                if (changed != null) changed.run();
                return;
            }
            final boolean[] stop = {false};
            new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Stop the navigation?")
                    .setMessage("Switching to Google Maps stops the navigation that is running.")
                    .setPositiveButton("Stop and switch", (d, w) -> stop[0] = true)
                    .setNegativeButton("Cancel", null)
                    .setOnDismissListener(d -> {
                        if (stop[0]) { setSource(a, false); g.check(1); if (changed != null) changed.run(); }
                        else g.check(2);
                    }).show();
        });
        return g;
    }

    static RadioButton radio(Activity a, String label, int id) {
        RadioButton r = new RadioButton(a);
        r.setId(id);
        // Two groups on one screen use the same ids. Android would keep one state for both and, when it builds the
        // screen again (night mode, font size), give it to the wrong one: the source would follow the weather's choice.
        r.setSaveEnabled(false);
        r.setText(label);
        r.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_BODY);
        r.setTextColor(Ui.TEXT);
        r.setMinHeight(Ui.dp(a, Ui.TAP));
        r.setButtonTintList(new android.content.res.ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{Ui.ACCENT, 0xFF9AA7BD}));
        return r;
    }

}
