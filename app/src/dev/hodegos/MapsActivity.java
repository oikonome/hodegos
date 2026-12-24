package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import dev.hodegos.geo.Units;
import dev.hodegos.route.AddFiles;
import dev.hodegos.route.ChosenMaps;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.Rd5;
import dev.hodegos.route.Regions;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Offline maps: download routing data for navigation without internet, three ways (around the phone, one
 * state or province, a whole country), see what is on the phone, update and delete it.
 *
 * What the user chose is kept ({@link ChosenMaps}); neighbouring choices share files, a file is stored once
 * and deleted only when the last choice that needs it goes. The download itself is {@link MapDownloader}'s:
 * it goes on when this screen is left, and this screen picks it up again when it is opened.
 *
 * Privacy: the maps come as packs from the store the app came from, which sees which packs are asked for (so,
 * roughly, the region). The phone's position, used for "Around me", is not sent. A build that is not from a
 * store downloads nothing: the user adds map files of their own.
 */
public class MapsActivity extends Activity {
    static final String EXTRA_TILES = "tiles", EXTRA_AROUND = "around";
    private static final int REQ_LOCATION = 40, REQ_ADD = 41;
    private static final int AROUND = 0, STATE = 1, COUNTRY = 2;
    private static final int[] RADIUS_KM = {50, 100, 200, 400}, RADIUS_MI = {30, 60, 125, 250};
    static final int DEFAULT_RADIUS = 1;

    private LinearLayout root;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable onDownload = () -> ui.post(this::downloadChanged);
    private boolean alive, started, locating, located;
    /** Opened with EXTRA_AROUND (setup's "Download the map around me"): the choice is made, its size and Download come first. */
    private boolean quick;
    private int mode = AROUND, radius = DEFAULT_RADIUS;
    private String stateCountry, stateId, countryId, note = "";
    private double hereLat = Double.NaN, hereLon;
    private List<String> wanted = new ArrayList<>();
    private Regions regions;
    private TextView progressText;
    private ProgressBar progressBar;
    private int shownState = -1, shownPending = -1;
    private KeepPlace place;
    /** note is new: a screen reader says it once. */
    private boolean noteNew;
    /** Why the download waits or stopped, as last said (null: the page has not been drawn yet). */
    private String stuckSaid;

    /** The button that leads here for a missing map: a build without a store does not download any. */
    static String getLabel(Context c) { return PackSource.get(c) == null ? "Add map files" : "Download the map"; }

    static Intent intent(Context c, Collection<String> tiles) {
        return new Intent(c, MapsActivity.class).putStringArrayListExtra(EXTRA_TILES, new ArrayList<>(tiles));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        root = Ui.screen(this, "Offline maps", true);
        place = new KeepPlace((ViewGroup) root.getParent().getParent());
        regions = PackSource.offered(this, RoutingFiles.regions(this));
        if (b != null) {
            mode = b.getInt("mode", AROUND);
            radius = Math.max(0, Math.min(RADIUS_KM.length - 1, b.getInt("radius", DEFAULT_RADIUS)));
            stateCountry = b.getString("stateCountry");
            stateId = b.getString("stateId");
            countryId = b.getString("countryId");
            quick = b.getBoolean("quick");
        } else {
            // a first guess: the country the phone is set to
            try {
                String iso3 = new Locale("", Locale.getDefault().getCountry()).getISO3Country().toLowerCase(Locale.US);
                if (regions != null && regions.byId(iso3) != null) {
                    countryId = iso3;
                    if (!regions.statesOf(iso3).isEmpty()) stateCountry = iso3;
                }
            } catch (RuntimeException ignored) {}
            // a phone set to a country without maps here: begin at the United States
            if (countryId == null && regions != null && regions.byId(Regions.DEFAULT_COUNTRY) != null) {
                countryId = stateCountry = Regions.DEFAULT_COUNTRY;
            }
        }
        readIntent(getIntent(), b == null);
        render();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        readIntent(i, true);
        render();
    }

    /** Files another screen asks for ("the map for this area is missing"): only names of tiles that exist are taken. first = false: a rebuilt screen, whose choice was kept. */
    private void readIntent(Intent i, boolean first) {
        wanted = new ArrayList<>();
        if (i == null) return;
        try {
            List<String> ts = i.getStringArrayListExtra(EXTRA_TILES);
            if (ts != null && regions != null) for (String t : ts) {
                if (t != null && Rd5.southWest(t) != null && regions.exists(t) && !wanted.contains(t) && wanted.size() < 64) wanted.add(t);
            }
            if (first && i.getBooleanExtra(EXTRA_AROUND, false)) { mode = AROUND; radius = DEFAULT_RADIUS; quick = true; }
        } catch (RuntimeException e) {
            wanted = new ArrayList<>();
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("mode", mode);
        out.putInt("radius", radius);
        out.putString("stateCountry", stateCountry);
        out.putString("stateId", stateId);
        out.putString("countryId", countryId);
        out.putBoolean("quick", quick);
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        MapDownloader.addListener(onDownload);
        onAdded = this::render;
        addScreen = onAdded;
        // a download cut short by a restart of the phone or the app goes on with what is still queued; one that stopped
        // because the app was in the background too. One that stopped with another error (the reason is kept across
        // restarts) waits for "Resume", and so does any on mobile data without "Wi-Fi only"
        MapDownloader.resumeInterrupted(this);
        locate();
        render();
    }

    @Override
    protected void onStop() {
        started = false;
        MapDownloader.removeListener(onDownload);
        if (addScreen == onAdded) addScreen = null;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        Perms.noteResult(this, perms, results);
        DashService.locationUseChanged();
        locate();
        render();
    }

    // ---------------------------------------------------------------- the phone's position, for "Around me"

    /** Where the phone is, roughly: any position the phone has will do for choosing 5-degree files. Used on the phone only. */
    private void locate() {
        if (locating || located || !ParkedSpot.hasPermission(this)) return;
        try {
            LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            Location last = lm == null ? null : ParkedSpot.lastKnown(this, lm);
            if (last != null) { hereLat = last.getLatitude(); hereLon = last.getLongitude(); located = true; return; }
        } catch (RuntimeException ignored) {}
        locating = true;
        final Context app = getApplicationContext();
        Thread t = new Thread(() -> {
            ParkedSpot.Fix f = null;
            try { f = ParkedSpot.locate(app, dev.hodegos.geo.Parking.FIX_TIMEOUT_MS); } catch (RuntimeException ignored) {}
            final ParkedSpot.Fix got = f;
            ui.post(() -> {
                locating = false;
                if (got != null) { hereLat = got.location.getLatitude(); hereLon = got.location.getLongitude(); located = true; }
                if (alive) render();
                if (alive && got == null && mode == AROUND) place.say(noPosition());
            });
        }, "hodegos-maps-locate");
        t.setDaemon(true);
        t.start();
    }

    private String noPosition() { return Perms.locationOn(this) ? "The phone gave no location." : "Location is off."; }

    // ---------------------------------------------------------------- what is selected

    private boolean miles() { return Config.dashMiles(this); }

    /** "100 km" or "60 mi": the radius the screen starts with. */
    static String aroundLabel(Context c) { return Config.dashMiles(c) ? RADIUS_MI[DEFAULT_RADIUS] + " mi" : RADIUS_KM[DEFAULT_RADIUS] + " km"; }

    private String radiusLabel(int i) { return miles() ? RADIUS_MI[i] + " mi" : RADIUS_KM[i] + " km"; }

    private double radiusMeters(int i) { return miles() ? RADIUS_MI[i] * Units.KM_PER_MILE * 1000 : RADIUS_KM[i] * 1000.0; }

    /** The tiles of the current choice; empty when nothing is chosen yet (or the position is not known). */
    private List<String> selectedTiles() {
        if (regions == null) return new ArrayList<>();
        if (mode == AROUND) {
            List<String> near = located ? regions.existing(Rd5.tilesForCircle(hereLat, hereLon, radiusMeters(radius))) : new ArrayList<>();
            return regions.bytes(near) > 0 ? near : new ArrayList<>();      // none of them is on offer: "No map for this area."
        }
        Regions.Region r = regions.byId(mode == STATE ? stateId : countryId);
        return r == null ? new ArrayList<>() : new ArrayList<>(r.tiles);
    }

    private String selectedName() {
        if (mode == AROUND) return "Around me, " + radiusLabel(radius);
        Regions.Region r = regions == null ? null : regions.byId(mode == STATE ? stateId : countryId);
        return r == null ? "" : r.name;
    }

    /** The id the choice is kept under: the region's, or for a circle the id of an earlier one with the same files. */
    private String selectedId(ChosenMaps chosen, List<String> tiles) {
        if (mode != AROUND) return mode == STATE ? stateId : countryId;
        for (ChosenMaps.Entry e : chosen.all()) {
            if (e.id.startsWith(ChosenMaps.AROUND) && new HashSet<>(e.tiles).equals(new HashSet<>(tiles))) return e.id;
        }
        return ChosenMaps.AROUND + System.currentTimeMillis() / 1000;
    }

    // ---------------------------------------------------------------- the page

    private void downloadChanged() {
        if (!alive) return;
        MapDownloader.Status s = MapDownloader.status(this);
        int pending = MapDownloader.pending(this);
        // a file finished or the state changed: the lists change with it; otherwise only the numbers move
        if (s.state != shownState || pending != shownPending || progressText == null) { render(); return; }
        progressText.setText(s.state == MapDownloader.WAITING ? s.message : progress(s));
        if (progressBar != null) progressBar.setProgress(Downloads.percent(s.bytesDone, s.bytesTotal));
        sayNews(s);
    }

    private void render() {
        if (!alive) return;
        place.keep(this::build);
        sayNews(MapDownloader.status(this));
    }

    /** The answer to a tap, to its line on the page and to a screen reader. */
    private void answer(String text) {
        note = text;
        noteNew = true;
        render();
    }

    /** What a screen reader has to be told: a new note, and why the download waits or stopped (once, never the progress). */
    private void sayNews(MapDownloader.Status st) {
        String words = noteNew ? note : "", stuck = Downloads.stuckNote(st.state == MapDownloader.WAITING, st.state == MapDownloader.STOPPED, st.message, MapDownloader.wifiOnly(this));
        noteNew = false;
        if (stuckSaid != null && !stuck.isEmpty() && !stuck.equals(stuckSaid)) words = (words + " " + stuck).trim();
        if (stuckSaid == null || !stuck.isEmpty() || st.state == MapDownloader.IDLE) stuckSaid = stuck;
        place.say(words);
    }

    private void build() {
        root.removeAllViews();
        progressText = null;
        progressBar = null;
        if (regions == null) {
            root.addView(Ui.text(this, "The map list is missing. Reinstall Hodegos.", Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 8));
            return;
        }
        if (PackSource.get(this) == null) { renderOwnFiles(); return; }
        MapDownloader.Status st = MapDownloader.status(this);
        shownState = st.state;
        shownPending = MapDownloader.pending(this);
        String notice = MapDownloader.takeNotice();
        if (notice != null) { note = notice; noteNew = true; }
        Set<String> have = RoutingFiles.installedNames(this);
        // tiles that no pack had: not counted as "to download", not asked for again
        Set<String> gone = MapDownloader.absent(this);
        Set<String> settled = new HashSet<>(have);
        settled.addAll(gone);
        boolean busy = st.active();

        if (st.state != MapDownloader.IDLE) progressCard(st);
        if (!note.isEmpty()) root.addView(Ui.text(this, note, Ui.T_SMALL, Ui.ACCENT_HI, false), Ui.block(this, 8));
        if (quick && st.state == MapDownloader.IDLE) quickCard(settled);
        root.addView(Ui.small(this, "Routes and the map work without internet. Search still needs it."), Ui.block(this, 8));

        if (!wanted.isEmpty()) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.label(this, "For your route"));
            List<String> missing = Rd5.missing(RoutingFiles.segmentDir(this), wanted), need = Downloads.minus(missing, gone);
            if (need.isEmpty()) card.addView(Ui.text(this, missing.isEmpty() ? Downloads.summary(0, 0) : Downloads.MSG_GONE, Ui.T_BODY, Ui.TEXT, false));
            else sizeAndGo(card, need, settled, "", () -> download(ChosenMaps.EXTRA, "Maps for a route", wanted, true));
            root.addView(card, Ui.block(this, 12));
        }

        LinearLayout pick = Ui.card(this);
        pick.addView(Ui.label(this, "Download"));
        LinearLayout tabs = Ui.row(this);
        String[] names = {"Around me", "State", "Country"};
        for (int i = 0; i < names.length; i++) {
            final int m = i;
            TextView pill = Ui.pill(this, names[i], mode == i, v -> { mode = m; quick = false; note = ""; render(); }, 8);      // a third of the row: "Around me" at 200 % needs the 8
            pill.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            tabs.addView(pill, lp);
        }
        pick.addView(tabs, Ui.block(this, 6));
        if (mode == AROUND) around(pick);
        else if (mode == STATE) byState(pick);
        else wholeCountry(pick);

        List<String> tiles = selectedTiles();
        if (!tiles.isEmpty()) {
            // (in the quick card above while that is shown)
            if (!(quick && mode == AROUND && st.state == MapDownloader.IDLE))
                sizeAndGo(pick, tiles, settled, mode == AROUND ? "" : selectedName() + ": " + Downloads.size(mapBytes(tiles)) + ". ", getSelected(tiles));
            if (regions.partly(tiles)) pick.addView(Ui.text(this, "Only a part of this area is available.", Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 4));
            pick.addView(Ui.toggle(this, "Wi-Fi only", MapDownloader.wifiOnly(this), (v, on) -> MapDownloader.setWifiOnly(this, on)), Ui.block(this, 4));
        } else if (mode == AROUND && located) {
            // a position, but no map covers it (open sea, the far north or south)
            pick.addView(Ui.text(this, "No map for this area.", Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 10));
        }
        // the packs do not hold every country yet
        if (regions.world() == null) pick.addView(Ui.small(this, "Other countries are not available yet."), Ui.block(this, 8));
        root.addView(pick, Ui.block(this, 12));

        installed(have, gone, busy);
        root.addView(Ui.small(this, "Map data \u00A9 OpenStreetMap contributors. Routing by BRouter."), Ui.block(this, 14));
    }

    /** The size of these maps with their street names, as they lie on the phone. */
    private long mapBytes(Collection<String> tiles) { return regions.bytes(tiles) + PackSource.namesToDownload(this, tiles, null); }

    /** What is sent to the phone for those of these tiles that are not there: their packs, always whole. */
    private long traffic(Collection<String> tiles, Set<String> have) { return mapBytes(coming(tiles, have)); }

    private Collection<String> coming(Collection<String> tiles, Set<String> have) { return PackSource.whole(this, Downloads.minus(tiles, have), null); }

    /** The room that takes: the maps that come new, and for a while the store's copy of the biggest pack. */
    private long room(Collection<String> tiles, Set<String> have) {
        Collection<String> all = PackSource.whole(this, tiles, have);
        return regions.bytesToDownload(all, have) + PackSource.namesToDownload(this, all, have) + PackSource.spare(this, all, have);
    }

    /** What the choice costs and the button that gets it: "61 MB to download", the free space, Download. */
    private void sizeAndGo(LinearLayout card, List<String> tiles, Set<String> settled, String lead, Runnable get) {
        int files = 0;
        for (String t : tiles) if (!settled.contains(t)) files++;
        long bytes = traffic(tiles, settled), free = RoutingFiles.freeBytes(this);
        card.addView(Ui.text(this, lead + Downloads.summary(files, bytes), Ui.T_BODY, Ui.TEXT, false), Ui.block(this, 10));
        String extra = Downloads.extraNote(tiles, coming(tiles, settled), this::mapBytes);
        if (!extra.isEmpty()) card.addView(Ui.text(this, extra, Ui.T_SMALL, Ui.HINT, false));
        boolean fits = Downloads.fits(room(tiles, settled), free);
        if (free != Long.MAX_VALUE) card.addView(Ui.text(this, Downloads.size(free) + " free on the phone" + (fits ? "" : ": not enough"),
                Ui.T_SMALL, fits ? Ui.HINT : Ui.WARN, false));
        android.widget.Button go = Ui.primary(this, files == 0 ? "Add to my maps" : "Download", v -> get.run());
        go.setEnabled(fits || files == 0);
        card.addView(go, Ui.block(this, 8));
    }

    /** Downloads the current choice, under the name it has now. */
    private Runnable getSelected(List<String> tiles) {
        final String name = selectedName();
        return () -> download(null, name, tiles, false);
    }

    /**
     * Opened from setup's "Download the map around me": the map around the phone at the usual radius, its size
     * and Download, before everything else on the page. One more tap, and the size was seen first.
     */
    private void quickCard(Set<String> settled) {
        List<String> tiles = selectedTiles();
        if (mode != AROUND || tiles.isEmpty()) return;      // no position yet, or no map there: the card below says so
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, selectedName()));
        sizeAndGo(card, tiles, settled, "", getSelected(tiles));
        root.addView(card, Ui.block(this, 8));
    }

    private void progressCard(MapDownloader.Status st) {
        LinearLayout card = Ui.card(this);
        boolean stopped = st.state == MapDownloader.STOPPED;
        card.addView(Ui.label(this, stopped ? "Download stopped" : st.state == MapDownloader.WAITING ? "Download paused" : "Downloading"));
        progressText = Ui.text(this, stopped ? (st.message.isEmpty() ? "Not finished." : st.message)
                : st.state == MapDownloader.WAITING ? st.message : progress(st), Ui.T_BODY, stopped && !st.message.isEmpty() ? Ui.WARN : Ui.TEXT, false);
        card.addView(progressText);
        if (!stopped) {
            progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progressBar.setMax(100);
            progressBar.setProgress(Downloads.percent(st.bytesDone, st.bytesTotal));
            progressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
            card.addView(progressBar, Ui.block(this, 6));
        } else progressText = null;
        LinearLayout row = Ui.row(this);
        if (stopped) row.addView(Ui.oneLine(Ui.primary(this, "Resume", v -> resume())), Ui.share(this, false));
        // paused for Wi-Fi: the way on without it, after the usual question about the size
        if (st.state == MapDownloader.WAITING && MapDownloader.MSG_WIFI.equals(st.message))
            row.addView(Ui.oneLine(Ui.primary(this, "Use mobile data", v -> useMobileData())), Ui.share(this, false));
        row.addView(Ui.oneLine(Ui.secondary(this, "Cancel", v -> { MapDownloader.cancel(this); note = ""; render(); })), Ui.share(this, true));
        card.addView(row, Ui.block(this, 8));
        root.addView(card, Ui.block(this, 12));
    }

    /** "34 MB of 99 MB": megabytes only, the screen never counts files. */
    private static String progress(MapDownloader.Status st) {
        return Downloads.size(st.bytesDone) + " of " + Downloads.size(Math.max(st.bytesDone, st.bytesTotal));
    }

    /** "Resume": over mobile data, which "Wi-Fi only" would have kept it from, only after the question about the size. */
    private void resume() {
        if (MapDownloader.metered(this) && !MapDownloader.wifiOnly(this)) { useMobileData(); return; }
        stuckSaid = "";             // the same reason again is an answer to this tap
        MapDownloader.start(this);
        render();
    }

    /** "Use mobile data" on a download that waits for Wi-Fi: asks with what is left to fetch, then switches "Wi-Fi only" off. */
    private void useMobileData() {
        MapDownloader.Status st = MapDownloader.status(this);
        long left = Math.max(0, st.bytesTotal - st.bytesDone);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(left > 0 ? "Download " + Downloads.size(left) + " on mobile data?" : "Download on mobile data?")
                .setMessage("Your mobile data may be charged." + (MapDownloader.wifiOnly(this) ? " This switches \"Wi-Fi only\" off." : ""))
                .setPositiveButton("Download", (d, w) -> {
                    stuckSaid = "";
                    MapDownloader.setWifiOnly(this, false);         // the waiting download looks again and goes on
                    MapDownloader.start(this);
                    note = "";
                    render();
                }).setNegativeButton("Cancel", null).show();
    }

    private void around(LinearLayout card) {
        if (!ParkedSpot.hasPermission(this)) {
            boolean blocked = Perms.anyBlocked(this, ParkedSpot.permissions());
            card.addView(Ui.text(this, "Needs location, used on this phone only." + (blocked ? " " + Perms.blockedText("Location") : ""), Ui.T_SMALL, Ui.WARN, false), Ui.block(this, 10));
            card.addView(Ui.secondary(this, blocked ? "Open the phone's settings" : "Allow location",
                    v -> Perms.requestOrOpen(this, REQ_LOCATION, ParkedSpot.permissions())), Ui.block(this, 6));
            return;
        }
        LinearLayout row = Ui.row(this);
        for (int i = 0; i < RADIUS_KM.length; i++) {
            final int r = i;
            TextView pill = Ui.pill(this, radiusLabel(i), radius == i, v -> { radius = r; quick = false; note = ""; render(); }, 8);
            pill.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            row.addView(pill, lp);
        }
        card.addView(row, Ui.block(this, 10));
        if (!located) {
            boolean on = Perms.locationOn(this);
            card.addView(Ui.text(this, locating ? "Finding where you are\u2026" : noPosition(), Ui.T_SMALL, locating ? Ui.DIM : Ui.WARN, false), Ui.block(this, 8));
            if (!locating) card.addView(Ui.secondary(this, on ? "Try again" : "Open Location settings", v -> {
                if (Perms.locationOn(this)) { locate(); render(); } else Perms.openLocationSettings(this);
            }), Ui.block(this, 6));
        }
    }

    private void byState(LinearLayout card) {
        List<Regions.Region> withStates = new ArrayList<>();
        for (Regions.Region r : regions.countries()) if (!regions.statesOf(r.id).isEmpty()) withStates.add(r);
        Regions.Region c = regions.byId(stateCountry);
        card.addView(Ui.secondary(this, c == null ? "Choose a country" : "Country: " + c.name, v -> choose("Country", withStates, false, r -> {
            if (!r.id.equals(stateCountry)) stateId = null;
            stateCountry = r.id;
        })), Ui.block(this, 10));
        if (c == null) return;
        Regions.Region s = regions.byId(stateId);
        card.addView(Ui.secondary(this, s == null ? "Choose a state or province" : s.name, v -> choose(c.name, regions.statesOf(c.id), true, r -> stateId = r.id)), Ui.block(this, 8));
    }

    private void wholeCountry(LinearLayout card) {
        Regions.Region c = regions.byId(countryId);
        card.addView(Ui.secondary(this, c == null ? "Choose a country" : c.name, v -> {
            List<Regions.Region> list = new ArrayList<>();
            if (regions.world() != null) list.add(regions.world());        // first in the list: everything
            list.addAll(regions.countries());
            choose("Country", list, true, r -> countryId = r.id);
        }), Ui.block(this, 10));
    }

    private interface Picked { void region(Regions.Region r); }

    /** A list to pick a region from; with sizes: "Texas · 99 MB". */
    private void choose(String title, List<Regions.Region> list, boolean sizes, Picked then) {
        String[] labels = new String[list.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = list.get(i).name + (sizes ? " \u00B7 " + Downloads.size(mapBytes(list.get(i).tiles)) : "");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title)
                .setItems(labels, (d, which) -> { then.region(list.get(which)); note = ""; render(); })
                .setNegativeButton("Cancel", null).show();
    }

    // ---------------------------------------------------------------- downloading

    /** Keep this choice and fetch what is missing of it. idOrNull = null: the id of the current selection. */
    private void download(String idOrNull, String name, List<String> tiles, boolean extend) {
        if (tiles.isEmpty()) return;
        Set<String> have = RoutingFiles.installedNames(this);
        have.addAll(MapDownloader.absent(this));        // in no pack: nothing to fetch, no room needed
        long bytes = traffic(tiles, have);
        boolean metered = MapDownloader.metered(this), wifiOnly = MapDownloader.wifiOnly(this);
        Runnable go = () -> {
            stuckSaid = "";
            ChosenMaps chosen = RoutingFiles.chosen(this);
            String id = idOrNull != null ? idOrNull : selectedId(chosen, tiles);
            boolean kept = extend ? chosen.extend(id, name, tiles) : chosen.put(id, name, tiles);
            if (kept) RoutingFiles.saveChosen(this, chosen);
            // with packs the queue holds what the screen counted: the tiles and the others their packs bring
            int added = MapDownloader.enqueue(this, new ArrayList<>(PackSource.whole(this, tiles, have)), false);
            if (extend) wanted = new ArrayList<>();
            quick = false;
            answer(added == 0 && MapDownloader.pending(this) == 0 ? name + " is on this phone." : "");
        };
        if (!Downloads.fits(room(tiles, have), RoutingFiles.freeBytes(this))) { answer(Downloads.MSG_FULL); return; }
        if (!Downloads.needsConfirm(bytes, metered, wifiOnly)) { go.run(); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Download " + Downloads.size(bytes) + "?")
                .setMessage(metered && !wifiOnly ? "Your mobile data may be charged." : name + " is a large download.")
                .setPositiveButton("Download", (d, w) -> go.run()).setNegativeButton("Cancel", null).show();
    }

    private void update(ChosenMaps.Entry e, String name) {
        List<String> old = MapDownloader.outdated(this, e.tiles);
        if (old.isEmpty()) { answer(name + " is up to date."); return; }
        // what really comes, asked about: the whole packs of the maps to renew
        List<String> all = new ArrayList<>(PackSource.whole(this, old, null));
        long bytes = regions.bytes(all) + PackSource.namesToDownload(this, all, null);
        // files are replaced one at a time (the old one goes when the new one is complete): room for the biggest is
        // enough, and for those that come new
        Set<String> have = RoutingFiles.installedNames(this);
        // of a pack, only what is on the phone or chosen is renewed: a map the user deleted does not come back
        Set<String> needed = RoutingFiles.chosen(this).needed();
        List<String> renew = new ArrayList<>();
        for (String t : all) if (have.contains(t) || needed.contains(t)) renew.add(t);
        long room = regions.largestBytes(renew) + regions.bytesToDownload(renew, have) + PackSource.namesToDownload(this, renew, have) + PackSource.spare(this, all, null);
        boolean metered = MapDownloader.metered(this), wifiOnly = MapDownloader.wifiOnly(this);
        Runnable go = () -> { stuckSaid = ""; MapDownloader.enqueue(this, renew, true); note = ""; render(); };
        if (!Downloads.fits(room, RoutingFiles.freeBytes(this))) { answer(Downloads.MSG_FULL); return; }
        if (!Downloads.needsConfirm(bytes, metered, wifiOnly)) { go.run(); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Update " + name + "?")
                .setMessage("Up to " + Downloads.size(bytes) + ". Unchanged maps are skipped."
                        + (metered && !wifiOnly ? " Your mobile data may be charged." : ""))
                .setPositiveButton("Update", (d, w) -> go.run()).setNegativeButton("Cancel", null).show();
    }

    // ---------------------------------------------------------------- on this phone

    private static String date(long ms) { return DateFormat.getDateInstance(DateFormat.MEDIUM).format(new Date(ms)); }

    private void installed(Set<String> have, Set<String> gone, boolean busy) {
        List<RoutingFiles.Tile> tiles = RoutingFiles.installed(this);
        ChosenMaps chosen = RoutingFiles.chosen(this);
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "On this phone"));
        long total = 0;
        // said only when street names are a thing on this phone: the app downloads them, or a map has some
        boolean namesKnown = Downloads.namesUrl("E0_N0") != null;
        for (RoutingFiles.Tile t : tiles) { total += t.bytes; namesKnown |= t.names; }
        card.addView(Ui.text(this, tiles.isEmpty() ? "No offline maps yet." : Downloads.size(total), Ui.T_BODY, Ui.TEXT, false));
        // Update and Delete are off while a download runs: said in words, not by dimming alone
        if (busy && (!chosen.all().isEmpty() || !tiles.isEmpty())) card.addView(Ui.text(this, "Wait for the download to finish.", Ui.T_SMALL, Ui.WARN, false));
        for (ChosenMaps.Entry e : chosen.all()) {
            long bytes = 0, oldest = Long.MAX_VALUE;
            int there = 0, named = 0;
            for (RoutingFiles.Tile t : tiles) if (e.tiles.contains(t.name)) { bytes += t.bytes; there++; oldest = Math.min(oldest, t.modified); if (t.names) named++; }
            // a tile that no pack has is not waited for: the choice is as complete as it can be
            int absent = 0;
            for (String t : e.tiles) if (!have.contains(t) && gone.contains(t)) absent++;
            boolean complete = there + absent >= e.tiles.size();
            String sub = (complete ? "" : "Not finished \u00B7 ") + Downloads.size(bytes) + (there > 0 ? " \u00B7 " + date(oldest) : "")
                    + (absent > 0 ? " \u00B7 " + absent + " not available" : "") + (namesKnown && there > 0 ? " \u00B7 " + Downloads.namesMark(named, there) : "");
            String name = chosen.shownName(e, MapsActivity::date, ms -> DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(ms)));
            card.addView(Ui.text(this, name, Ui.T_BODY, Ui.TEXT, true), Ui.block(this, 12));
            card.addView(Ui.text(this, sub, Ui.T_SMALL, complete ? Ui.DIM : Ui.WARN, false));
            // a note only: nothing is downloaded until Update is tapped
            // maps from the store's packs are as new as the app: the note comes when this version brought newer ones
            boolean packs = PackSource.get(this) != null;
            if (complete && there > 0 && (packs ? oldest < PackSource.date(this) : Downloads.updateDue(oldest, System.currentTimeMillis())))
                card.addView(Ui.text(this, packs ? "This version of Hodegos has newer maps. Tap Update." : Downloads.MSG_UPDATE, Ui.T_SMALL, Ui.TEXT, false));
            // at a large font size "Download the rest" fills the row: Delete goes under it
            boolean under = !complete && packs && getResources().getConfiguration().fontScale >= 1.3f;
            LinearLayout row = under ? Ui.column(this) : Ui.row(this);
            TextView first = complete ? Ui.action(this, "Update", v -> update(e, name))
                    : Ui.action(this, "Download the rest", v -> download(e.id, e.name, new ArrayList<>(e.tiles), false));
            TextView del = Ui.action(this, "Delete", v -> delete(e.id, name, chosen.onlyNeededBy(e.id)));
            if (!packs) Ui.show(first, false);      // a build without a store has nothing to fetch
            first.setEnabled(!busy);
            del.setEnabled(!busy);
            first.setAlpha(busy ? 0.4f : 1f);
            del.setAlpha(busy ? 0.4f : 1f);
            row.addView(first, Ui.wrap(this, 0, 0));
            row.addView(del, Ui.wrap(this, under ? 0 : 8, under ? 6 : 0));
            card.addView(row, Ui.block(this, 4));
        }
        List<String> orphans = chosen.orphans(have);
        if (!orphans.isEmpty()) {
            long bytes = 0;
            int there = 0, named = 0;
            for (RoutingFiles.Tile t : tiles) if (orphans.contains(t.name)) { bytes += t.bytes; there++; if (t.names) named++; }
            card.addView(Ui.text(this, "Other maps", Ui.T_BODY, Ui.TEXT, true), Ui.block(this, 12));
            card.addView(Ui.text(this, Downloads.size(bytes) + (namesKnown && there > 0 ? " \u00B7 " + Downloads.namesMark(named, there) : ""), Ui.T_SMALL, Ui.DIM, false));
            TextView del = Ui.action(this, "Delete", v -> delete(null, "the other maps", orphans));
            del.setEnabled(!busy);
            del.setAlpha(busy ? 0.4f : 1f);
            card.addView(del, Ui.wrap(this, 0, 4));
        }
        root.addView(card, Ui.block(this, 12));
    }

    // ---------------------------------------------------------------- a build without a store: the user's own files

    /**
     * A build that is not from a store has no maps to download and fetches none from anybody's server: the
     * user adds map files they have (routing files "&lt;tile&gt;.rd5", street names "&lt;tile&gt;.names").
     */
    private void renderOwnFiles() {
        // the result of an add, also of one an earlier screen began
        String added = started ? adds.takeNote() : null;
        if (added != null) { note = added; noteNew = true; }
        boolean adding = adds.running();
        if (!note.isEmpty()) root.addView(Ui.text(this, note, Ui.T_SMALL, Ui.ACCENT_HI, false), Ui.block(this, 8));
        // what the screen before this one found missing: the route's files, or (from setup) those around the phone
        String lacking = Downloads.filesToAdd(Rd5.missing(RoutingFiles.segmentDir(this), !wanted.isEmpty() ? wanted : quick ? selectedTiles() : new ArrayList<>()));
        if (!lacking.isEmpty()) {
            LinearLayout need = Ui.card(this);
            need.addView(Ui.label(this, wanted.isEmpty() ? selectedName() : "For your route"));
            need.addView(Ui.text(this, lacking, Ui.T_BODY, Ui.TEXT, false), Ui.block(this, 6));
            root.addView(need, Ui.block(this, 12));
        }
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "Add maps"));
        card.addView(Ui.text(this, "This build does not download maps. Add map files you have: routing files (.rd5) and street-name files (.names), named after their tile, like E5_N45.rd5.",
                Ui.T_BODY, Ui.TEXT, false), Ui.block(this, 10));
        android.widget.Button add = Ui.primary(this, adding ? "Adding\u2026" : "Add map files", v -> pickFiles());
        add.setEnabled(!adding);
        card.addView(add, Ui.block(this, 8));
        root.addView(card, Ui.block(this, 12));
        Set<String> have = RoutingFiles.installedNames(this);
        installed(have, new HashSet<>(), adding);
        root.addView(Ui.small(this, "Map data \u00A9 OpenStreetMap contributors. Routing by BRouter."), Ui.block(this, 14));
    }

    /** The add that is running or just ended: the app's, not this screen's, as its thread outlives the screen. */
    private static final AddFiles adds = new AddFiles();
    /** Draws the screen that is shown now, when an add ends. Main thread only. */
    private static Runnable addScreen;
    private Runnable onAdded;

    private void pickFiles() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), REQ_ADD);
        } catch (RuntimeException e) {
            answer("No file picker on this phone.");
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_ADD || res != RESULT_OK || data == null) return;
        final List<android.net.Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        if (uris.isEmpty() || !adds.begin()) return;
        // what an add that the app did not live to finish left behind
        try {
            java.io.File[] old = RoutingFiles.segmentDir(this).listFiles();
            if (old != null) for (java.io.File f : old) if (f.getName().endsWith(".adding")) f.delete();
        } catch (RuntimeException ignored) {}
        note = "";
        render();
        final Context app = getApplicationContext();
        new Thread(() -> {
            List<AddFiles.Result> results = new ArrayList<>();
            for (android.net.Uri u : uris) results.add(addFile(app, u));
            adds.end(results);
            // not this screen's handler: it may be closed by now
            new Handler(Looper.getMainLooper()).post(() -> { if (addScreen != null) addScreen.run(); });
        }, "hodegos-maps-add").start();
    }

    private static final java.util.regex.Pattern MAP_FILE = java.util.regex.Pattern.compile("([EW]\\d{1,3}_[NS]\\d{1,2})\\.(rd5|names)");

    /** Copy one picked file in, checked like a downloaded one. */
    private static AddFiles.Result addFile(Context c, android.net.Uri u) {
        java.io.File part = null;
        try {
            String name = null;
            long size = 0;
            try (android.database.Cursor q = c.getContentResolver().query(u, new String[] {android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE}, null, null, null)) {
                if (q != null && q.moveToFirst()) {
                    int n = q.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME), s = q.getColumnIndex(android.provider.OpenableColumns.SIZE);
                    if (n >= 0) name = q.getString(n);
                    if (s >= 0) size = q.getLong(s);        // 0 when it is not known
                }
            }
            java.util.regex.Matcher m = name == null ? null : MAP_FILE.matcher(name);
            if (m == null || !m.matches() || Rd5.southWest(m.group(1)) == null) return AddFiles.Result.NOT_A_MAP;
            if (AddFiles.tooBig(size, RoutingFiles.freeBytes(c))) return AddFiles.Result.FULL;
            String tile = m.group(1);
            boolean names = "names".equals(m.group(2));
            java.io.File dest = names ? RoutingFiles.namesFile(c, tile) : RoutingFiles.tileFile(c, tile);
            dest.getParentFile().mkdirs();
            part = new java.io.File(dest.getPath() + ".adding");
            try (java.io.InputStream in = c.getContentResolver().openInputStream(u); java.io.FileOutputStream out = new java.io.FileOutputStream(part)) {
                if (in == null) return AddFiles.Result.FAILED;
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            String wrong;
            if (names) wrong = dev.hodegos.route.Names.check(part, tile);
            else {
                java.io.File lookups = RoutingFiles.profile(c) == null ? null : new java.io.File(RoutingFiles.profileDir(c), RoutingFiles.LOOKUPS);
                wrong = dev.hodegos.route.BRouterRouter.checkTile(part, lookups);
            }
            if (wrong != null) return AddFiles.Result.NOT_A_MAP;
            if (!part.renameTo(dest) && !(dest.delete() && part.renameTo(dest))) return AddFiles.Result.FAILED;
            part = null;
            return AddFiles.Result.ADDED;
        } catch (java.io.IOException e) {
            return MapDownloader.full(c, e) ? AddFiles.Result.FULL : AddFiles.Result.FAILED;      // (the half-copied file is still there)
        } catch (RuntimeException e) {
            return AddFiles.Result.FAILED;
        } finally {
            if (part != null) part.delete();
        }
    }

    /** Un-choose an entry (null = the files no choice accounts for) and delete the files nothing else needs. */
    private void delete(String id, String name, List<String> files) {
        long bytes = 0;
        for (RoutingFiles.Tile t : RoutingFiles.installed(this)) if (files.contains(t.name)) bytes += t.bytes;
        String msg = "Frees " + Downloads.size(bytes) + "." + (OsmNavSource.get().active() ? " A navigation is running: rerouting may fail." : "");
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Delete " + name + "?").setMessage(msg)
                .setPositiveButton("Delete", (d, w) -> {
                    if (MapDownloader.status(this).active()) return;        // a download started meanwhile
                    List<String> gone = files;
                    if (id != null) {
                        ChosenMaps chosen = RoutingFiles.chosen(this);
                        gone = chosen.remove(id);
                        RoutingFiles.saveChosen(this, chosen);
                    }
                    RoutingFiles.delete(this, gone);
                    MapDownloader.dequeue(this, gone);
                    note = "";
                    render();
                }).setNegativeButton("Cancel", null).show();
    }
}
