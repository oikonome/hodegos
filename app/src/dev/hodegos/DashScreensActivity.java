package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.hodegos.theme.DesignArchive;
import dev.hodegos.theme.DesignStore;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Dash screens: choose what the dash's clock, speedometer, weather and photo screens look like.
 * Each tab shows a round live preview (drawn by the renderer that also makes the upload), the built-in
 * designs and the user's own, accent colors, "Use a photo", and "Send to dash" with progress and the
 * dash's answer in plain words. A quick change (accent, photo, darkness) to one of the user's own designs
 * is saved to that design at once, so its tile always shows what is stored.
 */
public class DashScreensActivity extends Activity implements DashService.Listener {
    static final String EXTRA_TAB = "tab";
    private static final String[] TABS = {ThemeSpec.CLOCK, ThemeSpec.SPEEDOMETER, ThemeSpec.WEATHER, Faces.PHOTO};
    private static final String[] TAB_LABELS = {"Clock", "Speed", "Weather", "Photo"};
    private static final int[] TAB_ICONS = {R.drawable.ic_clock, R.drawable.ic_speed, R.drawable.ic_weather, R.drawable.ic_photo};
    private static final int REQ_BG_PICK = 1, REQ_BG_CROP = 2, REQ_GALLERY_PICK = 3, REQ_GALLERY_CROP = 4, REQ_EDIT = 5, REQ_IMPORT = 6;

    private String tab = ThemeSpec.CLOCK;
    private ThemeSpec sel;
    private DesignStore store;
    private ThemeRenderer renderer;
    private LinearLayout tabBar, content, tiles;
    private Ui.Round preview;
    private TextView nameLine, stateLine, result, weatherLine, expLine;
    private Button sendBtn, removeBtn, unqueueBtn;
    private ProgressBar progress;
    /** The fixed bar under the scrolling page: Send, its progress and its result line. */
    private LinearLayout sendBar;
    private LinearLayout darkness;
    private boolean alive, sending, importing;
    private KeepPlace place;
    /** How far each sideways row is scrolled ({@link Ui#sideways}). */
    private final java.util.Map<String, Integer> rowsAt = new java.util.HashMap<>();
    private int generation;
    private String resultText = "";
    private int resultColor = Ui.DIM;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The darkness slider moved: one render shortly after, not one per step of the finger. */
    private final Runnable dimApply = () -> {
        if (!alive || sel == null || isPhotoTab()) return;
        keepOwn();
        Faces.setSelected(this, sel);
        selLook = null;
        requeueIfPending();
        refreshPreview();
        if (isOwn(sel) && tiles != null) { generation++; buildTiles(); }     // its tile shows the stored design
        refreshState();
    };
    // What refreshState() compares on every dash event, kept instead of re-read / re-built each time.
    private String selLook, photoOkName;
    private boolean photoOk;
    private final java.util.HashMap<String, String> lookCache = new java.util.HashMap<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = Faces.store(this);
        renderer = new ThemeRenderer(store);
        alive = true;
        LinearLayout root = Ui.column(this);
        place = new KeepPlace(root);
        root.setBackgroundColor(Ui.BG);
        root.addView(Ui.appBar(this, "Dash screens", true));
        tabBar = Ui.row(this);
        tabBar.setPadding(Ui.dp(this, 12), 0, Ui.dp(this, 12), Ui.dp(this, 4));
        root.addView(tabBar);
        content = Ui.column(this);
        content.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 8), Ui.dp(this, Ui.GRID), Ui.dp(this, 28));
        ScrollView sv = new ScrollView(this);
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        // "Send to dash", its progress and its result stay at the bottom of the screen, whatever is scrolled above
        sendBar = Ui.column(this);
        sendBar.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 8), Ui.dp(this, Ui.GRID), Ui.dp(this, 12));
        root.addView(sendBar);
        setContentView(root);
        Ui.edgeToEdge(this, root);
        String want = b != null ? b.getString(EXTRA_TAB) : getIntent().getStringExtra(EXTRA_TAB);
        for (String t : TABS) if (t.equals(want)) tab = t;
        openTab(tab);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(EXTRA_TAB, tab);
    }

    @Override
    protected void onStart() {
        super.onStart();
        DashService.addListener(this);
        DashService.appInForeground(this);
        refreshState();
    }

    /** A design opened from a file while this screen was already open (ImportActivity): show it. */
    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        String want = i.getStringExtra(EXTRA_TAB);
        if (want == null) return;
        if (busy()) { newTiles(); return; }
        for (String t : TABS) if (t.equals(want)) openTab(t);
    }

    /** A design may have been added from a file (ImportActivity) without this screen being told. */
    private void newTiles() {
        if (tiles == null) return;
        generation++;
        buildTiles();
    }

    /** Nothing that changes designs or photos may start while a send or an import runs. */
    private boolean busy() { return sending || importing; }

    private static boolean isOwn(ThemeSpec s) { return s != null && !Designs.isBuiltIn(s) && !s.id.isEmpty(); }

    /**
     * A quick change to one of the user's own designs belongs to that design: store it, so the tile, the
     * editor and a later "Share" all show the same thing. (A built-in design stays as it is; its changed copy
     * is only what this screen shows and sends.)
     */
    private void keepOwn() {
        if (!isOwn(sel)) return;
        try {
            ThemeSpec saved = store.save(sel);
            if (saved != null) sel = saved;
            store.collectPhotos(Faces.photosInUse(this));
        } catch (Exception e) {
            resultText = "Could not save the change: " + e.getMessage();
            resultColor = Ui.WARN;
        }
    }

    @Override
    protected void onStop() {
        DashService.removeListener(this);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacks(dimApply);
        super.onDestroy();
    }

    @Override public void onDashState() { runOnUiThread(this::refreshState); }

    private boolean connected() {
        DashService s = DashService.get();
        return s != null && s.isConnected();
    }

    private boolean isPhotoTab() { return Faces.PHOTO.equals(tab); }

    // ---------------------------------------------------------------- tabs

    private void buildTabs() { place.keep(this::drawTabs); }

    private void drawTabs() {
        tabBar.removeAllViews();
        for (int i = 0; i < TABS.length; i++) {
            final String t = TABS[i];
            boolean on = t.equals(tab);
            LinearLayout cell = Ui.column(this);
            cell.setGravity(Gravity.CENTER);
            cell.setMinimumHeight(Ui.dp(this, 64));
            cell.setPadding(Ui.dp(this, 2), Ui.dp(this, 8), Ui.dp(this, 2), Ui.dp(this, 6));
            cell.setBackground(Ui.ripple(this, on ? Ui.CARD_HI : Ui.BG, 16, on ? Ui.ACCENT : 0));
            ImageView ic = Ui.icon(this, TAB_ICONS[i], 26, on ? Ui.ACCENT : Ui.DIM);
            cell.addView(ic);
            TextView l = new Ui.FitText(this, 14, 9);       // a quarter of the screen: "Weather" at 200 % needs the 9
            l.setText(TAB_LABELS[i]);
            l.setTextColor(on ? Ui.TEXT : Ui.DIM);
            l.setPadding(0, Ui.dp(this, 3), 0, Ui.dp(this, 3));
            if (on) l.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            // the label sits in the middle under its icon, whatever width the text view was given
            l.setGravity(Gravity.CENTER_HORIZONTAL);
            l.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            cell.addView(l, lp);
            cell.setClickable(true);
            Ui.choice(cell, TAB_LABELS[i] + " screen", on);
            ic.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            cell.setOnClickListener(v -> { if (!t.equals(tab) && !busy()) openTab(t); });
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
            p.setMargins(Ui.dp(this, 4), 0, Ui.dp(this, 4), 0);
            tabBar.addView(cell, p);
        }
    }

    private void openTab(String t) {
        tab = t;
        resultText = "";
        buildTabs();
        if (!isPhotoTab()) {
            sel = Faces.selected(this, tab);
            if (sel == null) sel = Faces.applied(this, tab);
            if (sel == null) sel = Designs.builtIn(tab).get(0);
            Designs.adoptUnit(sel);
        }
        Ui.animate(content);
        render();
    }

    /**
     * Something is queued for this screen and the user now shows something else: queue what is on screen
     * instead, so "will be sent" is about the design they are looking at.
     */
    private void requeueIfPending() {
        if (!Faces.hasPending(this, tab)) return;
        if (isPhotoTab()) Faces.queuePhoto(this, Faces.selectedPhoto(this));
        else if (sel != null) Faces.queue(this, sel);
    }

    // ---------------------------------------------------------------- content

    private void render() { place.keep(this::draw); }

    private void draw() {
        generation++;
        ui.removeCallbacks(dimApply);
        selLook = null;
        photoOkName = null;
        content.removeAllViews();
        tiles = null;
        weatherLine = null;
        expLine = null;
        darkness = null;
        preview = new Ui.Round(this);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(Ui.dp(this, 236), Ui.dp(this, 236));
        pp.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(preview, pp);
        nameLine = Ui.text(this, Ui.T_HEAD, Ui.TEXT, true);
        nameLine.setGravity(Gravity.CENTER);
        content.addView(nameLine, Ui.block(this, 10));
        stateLine = Ui.text(this, Ui.T_SMALL, Ui.HINT, false);
        stateLine.setGravity(Gravity.CENTER);
        content.addView(stateLine);
        if (!isPhotoTab()) {
            expLine = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
            expLine.setGravity(Gravity.CENTER);
            content.addView(expLine, Ui.block(this, 4));
        }

        if (isPhotoTab()) photoControls(); else designControls();

        sendBar.removeAllViews();
        result = Ui.text(this, Ui.T_SMALL, Ui.DIM, false);
        result.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);     // "Done. The dash has your new clock."
        sendBar.addView(result, Ui.block(this, 0));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setContentDescription("Sending");
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        progress.setVisibility(View.GONE);
        sendBar.addView(progress, Ui.block(this, 4));
        sendBtn = Ui.primary(this, "Send to dash", v -> send());
        sendBar.addView(Ui.oneLine(sendBtn), Ui.block(this, 6));
        unqueueBtn = Ui.quiet(this, "Cancel sending", v -> { Faces.cancelPending(this, tab); sayState(); });
        content.addView(unqueueBtn, Ui.block(this, 14));
        removeBtn = Ui.quiet(this, "Remove from dash", v -> remove());
        content.addView(removeBtn, Ui.block(this, 6));
        if (ThemeSpec.WEATHER.equals(tab)) {
            LinearLayout card = Ui.card(this);
            card.addView(Ui.label(this, "Weather data"));
            weatherLine = Ui.text(this, Ui.T_SMALL, Ui.DIM, false);
            card.addView(weatherLine);
            card.addView(Ui.secondary(this, "Weather settings", v -> startActivity(new Intent(this, SettingsActivity.class))), Ui.block(this, 8));
            content.addView(card, Ui.block(this, 16));
        }
        refreshPreview();
        refreshState();
    }

    private void designControls() {
        content.addView(Ui.label(this, "Designs"), Ui.block(this, 14));
        HorizontalScrollView hs = Ui.sideways(this, rowsAt, "designs " + tab);
        hs.setClipToPadding(false);
        tiles = Ui.row(this);
        tiles.setGravity(Gravity.TOP);
        hs.addView(tiles);
        content.addView(hs, Ui.block(this, 4));
        buildTiles();

        content.addView(Ui.label(this, "Accent color"), Ui.block(this, 12));
        HorizontalScrollView as = Ui.sideways(this, rowsAt, "accents " + tab);
        LinearLayout chips = Ui.row(this);
        for (int i = 0; i < Designs.ACCENTS.length; i++) {
            final int col = Designs.ACCENTS[i];
            chips.addView(Ui.swatch(this, col, Designs.ACCENT_NAMES[i], sel.accent == col, v -> {
                if (busy()) return;
                Designs.setAccent(sel, col);
                changed(true);
            }));
        }
        View more = Ui.action(this, "Other\u2026", v -> {
            if (busy()) return;
            ColorPicker.show(this, "Accent color", sel.accent, c -> { if (busy()) return; Designs.setAccent(sel, c); changed(true); });
        });
        more.setContentDescription("Other accent color");
        chips.addView(more, Ui.wrap(this, 6, 0));
        as.addView(chips);
        content.addView(as);

        LinearLayout row = Ui.row(this);
        row.addView(Ui.oneLine(Ui.secondary(this, sel.hasPhoto() ? "Change photo" : "Use a photo", v -> { if (!busy()) PhotoCropActivity.pick(this, REQ_BG_PICK); })),
                Ui.share(this, false));
        row.addView(Ui.oneLine(Ui.secondary(this, "Customize", v -> { if (!busy()) edit(sel); })), Ui.share(this, true));
        content.addView(row, Ui.block(this, 12));
        if (sel.hasPhoto()) {
            darkness = Ui.slider(this, "Photo darkness", 0, 90, sel.dim, v -> {
                if (busy()) return;
                sel.dim = v;
                ui.removeCallbacks(dimApply);
                ui.postDelayed(dimApply, 80);
            });
            content.addView(darkness, Ui.block(this, 8));
            content.addView(Ui.quiet(this, "Remove photo", v -> {
                if (busy()) return;
                ui.removeCallbacks(dimApply);
                sel.bgMode = Faces.backgroundUnder(this, sel);
                sel.photo = "";
                changed(true);
            }));
        }
        if (isOwn(sel)) {
            // two to a row, the text shrinking before it wraps: three do not fit a narrow screen at a large font size
            LinearLayout own = Ui.row(this);
            own.addView(Ui.oneLine(Ui.secondary(this, "Duplicate", v -> duplicate())), Ui.share(this, false));
            own.addView(Ui.oneLine(Ui.secondary(this, "Share", v -> share())), Ui.share(this, true));
            content.addView(own, Ui.block(this, 10));
            content.addView(Ui.danger(this, "Delete this design", v -> confirmDelete()), Ui.block(this, 10));
        }
    }

    private void photoControls() {
        String name = Faces.selectedPhoto(this);
        content.addView(Ui.body(this, "Pick any picture. Hodegos cannot see your other photos."),
                Ui.block(this, 10));
        content.addView(Ui.secondary(this, name == null ? "Choose a photo" : "Choose another photo", v -> { if (!busy()) PhotoCropActivity.pick(this, REQ_GALLERY_PICK); }),
                Ui.block(this, 12));
    }

    /** The selected design changed in a way that alters the controls (photo added, accent, another design). */
    private void changed(boolean rebuild) {
        sel.normalize();
        resultText = "";
        keepOwn();
        Faces.setSelected(this, sel);
        selLook = null;
        requeueIfPending();
        if (rebuild) render(); else { refreshPreview(); refreshState(); }
    }

    // ---------------------------------------------------------------- design tiles

    private static String look(ThemeSpec s) {
        ThemeSpec c = s.copy();
        c.id = ""; c.name = ""; c.style = "";
        return c.toJson();
    }

    /** look() of a stored design (the applied or the queued one), remembered per stored text; "" when it cannot be read. */
    private String lookOf(String json) {
        if (json == null) return "";
        String l = lookCache.get(json);
        if (l == null) {
            try { l = look(ThemeSpec.fromJson(json)); } catch (RuntimeException e) { l = ""; }
            if (lookCache.size() > 8) lookCache.clear();
            lookCache.put(json, l);
        }
        return l;
    }

    private String selLook() {
        if (selLook == null) selLook = look(sel);
        return selLook;
    }

    /** Is this photo still in the store? Asked of the file system once per name, not on every dash event. */
    private boolean photoThere(String name) {
        if (name == null) return false;
        if (!name.equals(photoOkName)) {
            File f = store.photoFile(name);
            photoOk = f != null && f.isFile();
            photoOkName = name;
        }
        return photoOk;
    }

    private void buildTiles() { place.keep(this::drawTiles); }

    private void drawTiles() {
        tiles.removeAllViews();
        final int gen = generation;
        List<ThemeSpec> all = new ArrayList<>();
        for (String st : Designs.styles(tab)) all.add(Designs.make(tab, st, sel.accent));
        List<ThemeSpec> mine = store.list(tab);
        all.addAll(mine);
        List<Ui.Round> rounds = new ArrayList<>();
        for (ThemeSpec s : all) {
            boolean on = s.id.equals(sel.id);
            rounds.add(tile(Designs.isBuiltIn(s) ? s.name : (s.name.isEmpty() ? Designs.defaultName(s.kind) : s.name), on,
                    !Designs.isBuiltIn(s) ? "mine" : null, v -> {
                if (busy()) return;
                ui.removeCallbacks(dimApply);
                ThemeSpec pick = Designs.isBuiltIn(s) ? Designs.make(tab, s.style, sel.accent) : store.load(s.id);
                if (pick == null) return;
                sel = pick;
                changed(true);
            }));
        }
        actionTile(R.drawable.ic_add, "New", "New design", v -> { if (!busy()) newDesign(); });
        actionTile(R.drawable.ic_edit, "Import", "Import a design file", v -> { if (!busy()) importDesign(); });
        new Thread(() -> {
            ThemeRenderer r = new ThemeRenderer(store);
            ThemeRenderer.Sample sample = ThemeRenderer.Sample.now();
            for (int i = 0; i < all.size() && gen == generation && alive; i++) {
                Bitmap full;
                Bitmap small;
                try {
                    full = r.preview(all.get(i), sample);
                    small = Bitmap.createScaledBitmap(full, 168, 168, true);
                    if (small != full) full.recycle();
                } catch (RuntimeException | OutOfMemoryError e) { continue; }
                final Ui.Round target = rounds.get(i);
                runOnUiThread(() -> { if (gen == generation && alive) target.set(small); });
            }
        }, "hodegos-thumbs").start();
    }

    private Ui.Round tile(String label, boolean selected, String tag, View.OnClickListener l) {
        LinearLayout cell = Ui.column(this);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 6));
        cell.setBackground(Ui.ripple(this, selected ? Ui.CARD_HI : Ui.BG, 16, selected ? Ui.ACCENT : 0));
        Ui.Round r = new Ui.Round(this);
        cell.addView(r, Ui.square(this, 84));
        TextView t = Ui.text(this, label, 14, selected ? Ui.TEXT : Ui.DIM, selected);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(4);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        cell.addView(t, new LinearLayout.LayoutParams(Ui.dp(this, 92), LinearLayout.LayoutParams.WRAP_CONTENT));
        if (tag != null) {
            TextView o = Ui.text(this, tag, 12, "mine".equals(tag) ? Ui.ACCENT : Ui.WARN, false);
            o.setPadding(0, 0, 0, 0);
            cell.addView(o);
        }
        cell.setClickable(true);
        Ui.choice(cell, label + (tag == null ? "" : ", your own design"), selected);
        cell.setOnClickListener(l);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.rightMargin = Ui.dp(this, 6);
        tiles.addView(cell, p);
        return r;
    }

    private void actionTile(int icon, String label, String spoken, View.OnClickListener l) {
        LinearLayout cell = Ui.column(this);
        cell.setGravity(Gravity.CENTER_HORIZONTAL);
        cell.setPadding(Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 6));
        cell.setBackground(Ui.ripple(this, Ui.BG, 16, 0));
        android.widget.FrameLayout f = new android.widget.FrameLayout(this);
        f.setBackground(Ui.shape(this, Ui.CARD, 999, Ui.STROKE));
        android.widget.FrameLayout.LayoutParams ip = new android.widget.FrameLayout.LayoutParams(Ui.dp(this, 32), Ui.dp(this, 32));
        ip.gravity = Gravity.CENTER;
        f.addView(Ui.icon(this, icon, 32, Ui.ACCENT), ip);
        cell.addView(f, Ui.square(this, 84));
        TextView t = Ui.text(this, label, 14, Ui.DIM, false);
        t.setGravity(Gravity.CENTER);
        cell.addView(t, new LinearLayout.LayoutParams(Ui.dp(this, 92), LinearLayout.LayoutParams.WRAP_CONTENT));
        cell.setClickable(true);
        cell.setFocusable(true);
        cell.setContentDescription(spoken);
        cell.setOnClickListener(l);
        tiles.addView(cell);
    }

    // ---------------------------------------------------------------- preview and state

    private void refreshPreview() {
        if (preview == null) return;
        if (isPhotoTab()) {
            String name = Faces.selectedPhoto(this);
            if (name == null) name = Faces.appliedPhoto(this);
            byte[] jpg = name == null ? null : store.readPhoto(name);
            Bitmap b = jpg == null ? null : BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            preview.set(b != null ? b : ThemeRenderer.placeholder("No photo yet"));
            preview.describe(b != null ? "Preview of your photo on the round dash screen" : "No photo chosen yet");
            nameLine.setText(b != null ? "Your photo" : "Photo");
            return;
        }
        try {
            preview.set(renderer.preview(sel, ThemeRenderer.Sample.now()));
        } catch (RuntimeException | OutOfMemoryError e) {
            preview.set(ThemeRenderer.placeholder("Preview failed"));
        }
        String shown = sel.name.isEmpty() ? Designs.defaultName(sel.kind) : sel.name;
        nameLine.setText(shown);
        preview.describe("Preview of the " + Faces.noun(tab) + " design " + shown);
    }

    private void refreshState() {
        if (sendBtn == null || !alive) return;
        if (!isPhotoTab() && !busy() && Designs.adoptUnit(sel)) {      // the dash has just said which unit it uses
            selLook = null;
            refreshPreview();
            newTiles();
        }
        if (darkness != null) Ui.enableSlider(darkness, !busy());       // while it sends, a change would not count
        boolean conn = connected();
        boolean running = sending || Faces.isBusy();     // also a send that an earlier instance of this screen, or the queue, started
        boolean pending = Faces.hasPending(this, tab);
        String state;
        boolean canSend, onDash, queuedIsThis;
        if (isPhotoTab()) {
            String name = Faces.selectedPhoto(this);
            canSend = photoThere(name);
            onDash = canSend && name.equals(Faces.appliedPhoto(this));
            state = !canSend ? "Choose a photo first." : onDash ? "On your dash now" : "Not on your dash yet";
            queuedIsThis = name != null && name.equals(Faces.pendingPhoto(this));
        } else {
            String ap = Faces.appliedJson(this, tab);
            canSend = true;
            onDash = ap != null && lookOf(ap).equals(selLook());
            state = ap == null ? "The dash shows its own " + Faces.noun(tab) : onDash ? "On your dash now" : "Not on your dash yet";
            queuedIsThis = lookOf(Faces.pendingJson(this, tab)).equals(selLook());
            Ui.show(expLine, false);
        }
        removeBtn.setEnabled(conn && !running);
        if (pending) {
            // say what will really go out: the queue holds a copy made when it was queued
            String when = conn ? "as soon as the dash is free" : "when the dash connects";
            state = queuedIsThis ? "Will be sent " + when : "Another " + Faces.noun(tab) + " is queued and will be sent " + when;
        }
        stateLine.setText(state);
        stateLine.setTextColor(pending ? Ui.WARN : onDash ? Ui.OK : Ui.HINT);
        sendBtn.setEnabled(canSend && !running && !importing);
        sendBtn.setText(running ? "Sending\u2026" : conn ? "Send to dash" : pending && queuedIsThis ? "Cancel sending" : "Send when the dash connects");
        Ui.show(unqueueBtn, pending && (conn || !queuedIsThis) && !running);
        String text = resultText;
        int color = resultColor;
        if (text.isEmpty()) {
            String gaveUp = Faces.pendingError(this, tab);
            if (!gaveUp.isEmpty()) { text = gaveUp; color = Ui.WARN; }
            else if (!conn) { text = "Dash not connected."; color = Ui.WARN; }
        }
        result.setTextColor(color);
        Ui.say(result, text);
        if (weatherLine != null) weatherLine.setText(WeatherFeed.status(this));
    }

    private void say(String text, int color) {
        resultText = text;
        resultColor = color;
        refreshState();
    }

    /** The answer is the line under the preview, far from the button: a screen reader says it. */
    private void sayState() {
        say("", Ui.DIM);
        place.say(stateLine.getText().toString());
    }

    // ---------------------------------------------------------------- actions

    /** failed = what a failure is called when this screen is gone by then: "Not sent: ". */
    private Faces.Callback callback(String failed) {
        final String forTab = tab;
        return new Faces.Callback() {
            @Override public void progress(String text, int percent) {
                runOnUiThread(() -> {
                    if (!alive || !forTab.equals(tab) || progress == null) return;
                    progress.setVisibility(View.VISIBLE);
                    progress.setIndeterminate(percent < 0);
                    if (percent >= 0) progress.setProgress(percent);
                    say(text, Ui.DIM);
                });
            }

            @Override public void done(boolean ok, String text) {
                runOnUiThread(() -> {
                    sending = false;
                    if (!alive) {
                        if (!ok) Faces.keepError(getApplicationContext(), forTab, failed + text);
                        return;
                    }
                    if (progress != null) progress.setVisibility(View.GONE);
                    if (forTab.equals(tab)) say(text, ok ? Ui.OK : Ui.WARN); else refreshState();
                });
            }
        };
    }

    private void send() { send(false); }

    /** always = "Save and send" from the editor: queue (never take back) when the dash is not connected. */
    private void send(boolean always) {
        if (sending || importing) return;
        if (!connected()) {
            // offer: send by itself at the next connect (tap again to take it back)
            boolean queuedThis = Faces.hasPending(this, tab) && (isPhotoTab()
                    ? String.valueOf(Faces.selectedPhoto(this)).equals(Faces.pendingPhoto(this)) : lookOf(Faces.pendingJson(this, tab)).equals(selLook()));
            if (queuedThis && !always) Faces.cancelPending(this, tab);
            else if (isPhotoTab()) Faces.queuePhoto(this, Faces.selectedPhoto(this));
            else Faces.queue(this, sel);
            sayState();
            return;
        }
        if (!isPhotoTab() && sel.hasPhoto() && !photoThere(sel.photo)) {
            say("The photo is no longer on this phone. Choose it again.", Ui.WARN);
            return;
        }
        Faces.clearPendingError(this, tab);
        sending = true;
        say("Preparing\u2026", Ui.DIM);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);
        if (isPhotoTab()) Faces.sendPhoto(this, Faces.selectedPhoto(this), callback("Not sent: "));
        else Faces.send(this, sel, callback("Not sent: "));
    }

    private void remove() {
        if (sending || importing) return;
        sending = true;
        say("Asking the dash\u2026", Ui.DIM);
        Faces.remove(this, tab, callback("Not removed: "));
    }

    private void edit(ThemeSpec s) {
        startActivityForResult(new Intent(this, ThemeEditorActivity.class).putExtra(ThemeEditorActivity.EXTRA_SPEC, s.toJson()), REQ_EDIT);
    }

    private void newDesign() {
        String[] names = new String[Designs.styles(tab).length + 1];
        names[0] = "Blank";
        for (int i = 1; i < names.length; i++) names[i] = "Start from " + Designs.label(Designs.styles(tab)[i - 1]);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("New " + Faces.noun(tab))
                .setItems(names, (d, which) -> {
                    ThemeSpec s = which == 0 ? Designs.blank(tab) : Designs.make(tab, Designs.styles(tab)[which - 1], sel.accent);
                    s.id = "";
                    if (which > 0) s.name = Designs.derivedName(s);
                    edit(s);
                }).show();
    }

    private void duplicate() {
        if (busy()) return;
        ui.removeCallbacks(dimApply);
        try {
            String under = Faces.backgroundUnder(this, sel);
            sel = store.duplicate(sel);
            Faces.keepBackground(this, sel.id, under);
            changed(true);
            say("Copied as \"" + sel.name + "\".", Ui.OK);
        } catch (Exception e) {
            say("Could not copy: " + e.getMessage(), Ui.WARN);
        }
    }

    private void confirmDelete() {
        if (busy()) return;
        ui.removeCallbacks(dimApply);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Delete \"" + sel.name + "\"?")
                .setMessage("Deleted from this phone only. The dash keeps what it shows.")
                .setPositiveButton("Delete", (d, w) -> {
                    if (busy() || !isOwn(sel)) return;
                    // If the deleted design was waiting to be sent, it is not sent. Anything else that is queued
                    // stays as it is, and nothing the user did not choose is queued in its place.
                    ThemeSpec queued = Faces.pending(this, tab);
                    if (queued != null && sel.id.equals(queued.id)) Faces.cancelPending(this, tab);
                    store.delete(sel.id);
                    Faces.forgetBackground(this, sel.id);
                    sel = Designs.builtIn(tab).get(0);
                    Designs.adoptUnit(sel);
                    Faces.setSelected(this, sel);
                    store.collectPhotos(Faces.photosInUse(this));
                    resultText = "";
                    render();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void share() {
        if (busy()) return;
        try {
            if (sel.hasPhoto() && !photoThere(sel.photo)) throw new java.io.IOException("the photo is no longer on this phone");
            byte[] zip = DesignArchive.write(sel, sel.hasPhoto() ? store.readPhoto(sel.photo) : null);
            File dir = ShareProvider.dir(this);
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) if (!ShareProvider.isReport(f.getName())) f.delete();     // a report's attachment may still be waiting in the mail app
            if (!dir.isDirectory() && !dir.mkdirs()) throw new java.io.IOException("no room to prepare the file");
            String name = DesignArchive.fileName(sel);
            Files.write(new File(dir, name).toPath(), zip);
            Uri uri = ShareProvider.uriFor(this, name);
            Intent send = new Intent(Intent.ACTION_SEND).setType(DesignArchive.MIME).putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "Hodegos design: " + sel.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri(name, uri));
            startActivity(Intent.createChooser(send, "Share design"));
        } catch (Exception e) {
            say("Could not share: " + e.getMessage(), Ui.WARN);
        }
    }

    private void importDesign() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_IMPORT);
        } catch (RuntimeException e) {
            say("No file picker on this phone.", Ui.WARN);
        }
    }

    /**
     * Read a design file the user picked with "Import". Checked and stored by DesignImport, off the UI thread;
     * while it runs nothing else on this screen changes designs or photos. The design is shown, not queued.
     */
    private void doImport(Uri uri) {
        if (busy()) return;
        importing = true;
        ui.removeCallbacks(dimApply);
        say("Reading the design file\u2026", Ui.DIM);
        // the app that holds the file may never answer: whichever comes first, the file or the time limit, decides
        final AtomicBoolean settled = new AtomicBoolean();
        final Thread reader = new Thread(() -> {
            ThemeSpec saved = null;
            String error = null;
            boolean inTime = false;
            try {
                DesignImport.Checked d = DesignImport.read(getApplicationContext(), uri);
                inTime = settled.compareAndSet(false, true);
                if (!inTime) return;
                saved = DesignImport.save(getApplicationContext(), d);
            } catch (Exception e) {
                if (!inTime && !settled.compareAndSet(false, true)) return;
                error = DesignImport.words(e);
            }
            final ThemeSpec got = saved;
            final String err = error;
            runOnUiThread(() -> {
                importing = false;
                if (!alive) return;
                if (got == null) { say(err, Ui.WARN); return; }
                sel = got;
                tab = sel.kind;
                Faces.setSelected(this, sel);
                buildTabs();
                render();
                say("Imported \"" + sel.name + "\".", Ui.OK);
            });
        }, "hodegos-import");
        reader.setDaemon(true);
        reader.start();
        ui.postDelayed(() -> {
            if (!settled.compareAndSet(false, true)) return;
            reader.interrupt();
            importing = false;
            if (alive) say(DesignImport.TOO_SLOW, Ui.WARN);
        }, DesignImport.READ_TIMEOUT_MS);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null) { newTiles(); return; }
        switch (req) {
            case REQ_BG_PICK: case REQ_GALLERY_PICK:
                if (data.getData() != null) {
                    Intent crop = new Intent(this, PhotoCropActivity.class).setData(data.getData());
                    if (req == REQ_GALLERY_PICK) crop.putExtra(PhotoCropActivity.EXTRA_MAX_KB, 100);
                    startActivityForResult(crop, req == REQ_GALLERY_PICK ? REQ_GALLERY_CROP : REQ_BG_CROP);
                }
                break;
            case REQ_BG_CROP: {
                String name = data.getStringExtra(PhotoCropActivity.RESULT_PHOTO);
                if (name == null || sel == null || busy()) break;
                if (isOwn(sel)) Faces.keepBackground(this, sel.id, Faces.backgroundUnder(this, sel));
                sel.photo = name;
                sel.bgMode = ThemeSpec.BG_PHOTO;
                changed(true);
                break;
            }
            case REQ_GALLERY_CROP: {
                String name = data.getStringExtra(PhotoCropActivity.RESULT_PHOTO);
                if (name == null || busy()) break;
                Faces.setSelectedPhoto(this, name);
                requeueIfPending();
                store.collectPhotos(Faces.photosInUse(this));
                resultText = "";
                render();
                break;
            }
            case REQ_EDIT: {
                String json = data.getStringExtra(ThemeEditorActivity.EXTRA_SPEC);
                if (json == null) break;
                try {
                    sel = ThemeSpec.fromJson(json);
                    tab = sel.kind;
                    Faces.setSelected(this, sel);
                    requeueIfPending();
                    buildTabs();
                    render();
                    if (data.getBooleanExtra(ThemeEditorActivity.EXTRA_SEND, false)) send(true);
                } catch (RuntimeException ignored) {
                }
                break;
            }
            case REQ_IMPORT:
                if (data.getData() != null) doImport(data.getData());
                break;
            default:
        }
    }
}
