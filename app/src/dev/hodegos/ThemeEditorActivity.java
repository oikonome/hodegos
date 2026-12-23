package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import java.util.function.IntConsumer;

/**
 * Design editor: make your own clock, speedometer or weather face. The round preview on top is drawn by
 * the renderer that also makes the upload and follows every change. Only options the dash's theme format
 * can express are offered; parts the dash draws itself are marked as such.
 *
 * Extra "spec" in: the design to start from (JSON). Result: extra "spec" = the saved design, "send" = true
 * when the user chose "Save and send".
 */
public class ThemeEditorActivity extends Activity {
    static final String EXTRA_SPEC = "spec", EXTRA_SEND = "send";
    private static final int REQ_PICK = 1, REQ_CROP = 2;

    private ThemeSpec spec;
    private String original;
    private String under;           // the background last used without a photo
    private ThemeRenderer renderer;
    private Ui.Round preview;
    private LinearLayout options;
    private TextView note;
    private boolean dirty, saving, alive;
    private KeepPlace place;
    /** How far each sideways row is scrolled ({@link Ui#sideways}). */
    private final java.util.Map<String, Integer> rowsAt = new java.util.HashMap<>();
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    /** Sliders ask for a new preview on every step of the finger: one is drawn 80 ms after the last step. */
    private final Runnable draw = this::drawNow;
    private static final int PREVIEW_DP = 196, PREVIEW_SMALL_DP = 88;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String json = b != null ? b.getString(EXTRA_SPEC) : getIntent().getStringExtra(EXTRA_SPEC);
        try { spec = ThemeSpec.fromJson(json).normalize(); } catch (RuntimeException e) { finish(); return; }
        if (b != null) dirty = b.getBoolean("dirty");
        under = b != null ? b.getString("under", ThemeSpec.BG_SOLID) : Faces.backgroundUnder(this, spec);
        if (Designs.isBuiltIn(spec)) {          // editing a built-in makes a design of your own
            spec.id = "";
            spec.name = Designs.derivedName(spec);
        }
        alive = true;
        original = spec.toJson();
        renderer = new ThemeRenderer(Faces.store(this));

        LinearLayout root = Ui.column(this);
        place = new KeepPlace(root);
        root.setBackgroundColor(Ui.BG);
        root.addView(Ui.appBar(this, "Edit " + Faces.noun(spec.kind), true));
        preview = new Ui.Round(this);
        preview.describe("Preview of your design on the round dash screen");
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(Ui.dp(this, PREVIEW_DP), Ui.dp(this, PREVIEW_DP));
        pp.gravity = Gravity.CENTER_HORIZONTAL;
        pp.bottomMargin = Ui.dp(this, 8);
        root.addView(preview, pp);
        options = Ui.column(this);
        options.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 4), Ui.dp(this, Ui.GRID), Ui.dp(this, 20));
        ScrollView sv = new ScrollView(this);
        sv.addView(options);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        note = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
        note.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 4), Ui.dp(this, Ui.GRID), 0);
        note.setVisibility(View.GONE);
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        root.addView(note);
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 10), Ui.dp(this, Ui.GRID), Ui.dp(this, 12));
        bar.addView(Ui.oneLine(Ui.secondary(this, "Save", v -> save(false))), Ui.share(this, false));
        bar.addView(Ui.oneLine(Ui.primary(this, "Save and send", v -> save(true))), Ui.share(this, true));
        root.addView(bar);
        setContentView(root);
        Ui.edgeToEdge(this, root);
        // With the keyboard open little height is left: the preview shrinks so the field being typed in stays in view.
        root.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> {
            int room = (btm - t) - v.getPaddingTop() - v.getPaddingBottom();
            int want = Ui.dp(this, room < Ui.dp(this, 500) ? PREVIEW_SMALL_DP : PREVIEW_DP);
            if (preview.getLayoutParams().height == want) return;
            v.post(() -> {
                if (!alive) return;
                android.view.ViewGroup.LayoutParams p = preview.getLayoutParams();
                p.width = want;
                p.height = want;
                preview.setLayoutParams(p);
            });
        });
        build();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (spec != null) { out.putString(EXTRA_SPEC, spec.toJson()); out.putBoolean("dirty", dirty); out.putString("under", under); }
    }

    @Override
    protected void onDestroy() {
        alive = false;
        ui.removeCallbacks(draw);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (!dirty && spec.toJson().equals(original)) { super.onBackPressed(); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Keep your changes?")
                .setPositiveButton("Save", (d, w) -> save(false))
                .setNegativeButton("Discard", (d, w) -> finish())
                .setNeutralButton("Keep editing", null).show();
    }

    private void save(boolean send) {
        if (saving || isFinishing()) return;        // a second tap must not store the new design twice
        saving = true;
        try {
            spec.normalize();
            if (spec.name.isEmpty()) spec.name = Designs.defaultName(spec.kind);
            spec.style = "";
            ThemeSpec saved = Faces.store(this).save(spec);
            Faces.keepBackground(this, saved.id, under);
            setResult(RESULT_OK, new Intent().putExtra(EXTRA_SPEC, saved.toJson()).putExtra(EXTRA_SEND, send));
            finish();
        } catch (Exception e) {
            saving = false;
            Ui.say(note, "Could not save: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- building blocks

    /** Something the preview shows changed: draw it again shortly (see {@link #draw}). */
    private void redraw() {
        dirty = true;
        ui.removeCallbacks(draw);
        ui.postDelayed(draw, 80);
    }

    private void drawNow() {
        ui.removeCallbacks(draw);
        if (!alive) return;
        try {
            preview.set(renderer.preview(spec, ThemeRenderer.Sample.now()));
        } catch (RuntimeException | OutOfMemoryError e) {
            preview.set(ThemeRenderer.placeholder("Preview failed"));
        }
    }

    /** A change that alters which controls exist. */
    private void rebuild() {
        spec.normalize();
        place.keep(this::build);
        dirty = true;
    }

    private LinearLayout section(String title) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, title));
        options.addView(card, Ui.block(this, 12));
        return card;
    }

    /** Horizontally scrolling row of choices; exactly one is selected. */
    private void choices(LinearLayout into, String caption, String[] labels, int selected, IntConsumer onPick) {
        if (caption != null) into.addView(Ui.text(this, caption, Ui.T_SMALL, Ui.DIM, false), Ui.block(this, 8));
        HorizontalScrollView hs = Ui.sideways(this, rowsAt, caption != null ? caption : labels[0]);
        LinearLayout row = Ui.row(this);
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView pill = Ui.pill(this, labels[i], i == selected, v -> { if (idx != selected) onPick.accept(idx); });
            if (caption != null) Ui.choice(pill, caption + ": " + labels[i], i == selected);     // "3" alone says nothing
            row.addView(pill, Ui.wrap(this, i == 0 ? 0 : 8, 0));
        }
        hs.addView(row);
        into.addView(hs, Ui.block(this, 6));
    }

    private static int indexOf(String[] all, String v) {
        for (int i = 0; i < all.length; i++) if (all[i].equals(v)) return i;
        return 0;
    }

    /** "Caption  [swatch]" row that opens the color picker. */
    private void color(LinearLayout into, String caption, int value, IntConsumer onPick) {
        LinearLayout row = Ui.row(this);
        row.setMinimumHeight(Ui.dp(this, Ui.TAP));
        row.addView(Ui.text(this, caption, Ui.T_BODY, Ui.TEXT, false), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        View sw = new View(this);
        sw.setBackground(Ui.shape(this, value, 12, 0x66FFFFFF));
        row.addView(sw, new LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 40)));
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(caption + " color, " + String.format(java.util.Locale.US, "#%06X", value & 0xFFFFFF) + ". Tap to change.");
        row.setTag(caption + " color");
        row.setBackground(Ui.ripple(this, Ui.CARD, 12, 0));
        row.setOnClickListener(v -> ColorPicker.show(this, caption, value, c -> { onPick.accept(c); rebuild(); }));
        into.addView(row, Ui.block(this, 4));
    }

    private static String[] numbers(int n) {
        String[] s = new String[n];
        for (int i = 0; i < n; i++) s[i] = String.valueOf(i + 1);
        return s;
    }

    /** Show switch plus, while shown, position and size sliders for one element. */
    private void element(LinearLayout into, String key, String label, String hint) {
        ThemeSpec.Elem e = spec.el(key);
        into.addView(Ui.toggle(this, label, e.show, (v, on) -> { spec.switchElement(key, on); rebuild(); }), Ui.block(this, 4));
        if (!e.show) return;
        if (hint != null) into.addView(Ui.small(this, hint));
        final int lo = ThemeSpec.CENTER - ThemeSpec.MAX_RADIUS, hi = ThemeSpec.CENTER + ThemeSpec.MAX_RADIUS;
        final LinearLayout[] sx = new LinearLayout[1], sy = new LinearLayout[1];
        if (ThemeSpec.movable(key)) {
            // The whole element stays on the round screen: its centre inside the radius normalize() uses and far
            // enough from the edge for its own width and height. A slider pushed past that is set back to the
            // nearest allowed value, so the number it shows is what is saved.
            sx[0] = Ui.slider(this, "Left \u2194 right", label + ", left or right", lo, hi, e.x, v -> {
                ThemeSpec.Elem el = spec.el(key);
                el.x = spec.clampAxis(key, true, v);
                if (el.x != v) Ui.setSlider(sx[0], lo, el.x);
                redraw();
            });
            sy[0] = Ui.slider(this, "Up \u2195 down", label + ", up or down", lo, hi, e.y, v -> {
                ThemeSpec.Elem el = spec.el(key);
                el.y = spec.clampAxis(key, false, v);
                if (el.y != v) Ui.setSlider(sy[0], lo, el.y);
                redraw();
            });
            into.addView(sx[0]);
            into.addView(sy[0]);
        }
        int[] r = ThemeSpec.sizeRange(key);
        if (r[1] > r[0]) into.addView(Ui.slider(this, "Size", label + ", size", r[0], r[1], e.size, v -> {
            ThemeSpec.Elem el = spec.el(key);
            el.size = v;
            if (sx[0] != null) {            // a larger element needs more room: it moves in from the edge
                el.x = spec.clampAxis(key, true, el.x);
                el.y = spec.clampAxis(key, false, el.y);
                Ui.setSlider(sx[0], lo, el.x);
                Ui.setSlider(sy[0], lo, el.y);
            }
            redraw();
        }));
    }

    // ---------------------------------------------------------------- the form

    private void build() {
        options.removeAllViews();

        LinearLayout name = section("Name");
        EditText ed = new EditText(this);
        ed.setText(spec.name);
        ed.setTag("Name");
        ed.setSingleLine(true);
        ed.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_BODY);
        ed.setTextColor(Ui.TEXT);
        ed.setHint("Name of your design");
        ed.setHintTextColor(Ui.HINT);
        ed.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        ed.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        ed.setMinHeight(Ui.dp(this, Ui.TAP));
        ed.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) {}
            @Override public void onTextChanged(CharSequence s, int a, int c, int d) {}
            @Override public void afterTextChanged(Editable e) { spec.name = e.toString(); dirty = true; }
        });
        name.addView(ed);

        // ---- background
        LinearLayout bg = section("Background");
        String[] modes = {"One color", "Top to bottom", "Glow", "Photo"};
        choices(bg, null, modes, indexOf(ThemeSpec.BG_MODES, spec.bgMode), i -> {
            if (ThemeSpec.BG_PHOTO.equals(ThemeSpec.BG_MODES[i]) && spec.photo.isEmpty()) { PhotoCropActivity.pick(this, REQ_PICK); return; }
            spec.bgMode = ThemeSpec.BG_MODES[i];
            under = Designs.backgroundUnder(spec, under);
            rebuild();
        });
        if (ThemeSpec.BG_PHOTO.equals(spec.bgMode)) {
            bg.addView(Ui.slider(this, "Photo darkness", 0, 90, spec.dim, v -> { spec.dim = v; redraw(); }), Ui.block(this, 8));
            bg.addView(Ui.secondary(this, "Choose another photo", v -> PhotoCropActivity.pick(this, REQ_PICK)), Ui.block(this, 4));
        } else if (ThemeSpec.BG_SOLID.equals(spec.bgMode)) {
            color(bg, "Color", spec.bg1, c -> spec.bg1 = c);
        } else {
            boolean radial = ThemeSpec.BG_RADIAL.equals(spec.bgMode);
            color(bg, radial ? "Center" : "Top", spec.bg1, c -> spec.bg1 = c);
            color(bg, radial ? "Edge" : "Bottom", spec.bg2, c -> spec.bg2 = c);
        }
        String[] decos = spec.decos(), decoLabels = new String[decos.length];
        for (int i = 0; i < decos.length; i++) decoLabels[i] = decos[i].substring(0, 1).toUpperCase(java.util.Locale.US) + decos[i].substring(1);
        choices(bg, "Decoration", decoLabels, indexOf(decos, spec.decoShown()), i -> { spec.deco = decos[i]; rebuild(); });

        // ---- colors
        LinearLayout col = section("Colors");
        HorizontalScrollView as = Ui.sideways(this, rowsAt, "accents");
        LinearLayout chips = Ui.row(this);
        for (int i = 0; i < Designs.ACCENTS.length; i++) {
            final int c = Designs.ACCENTS[i];
            chips.addView(Ui.swatch(this, c, Designs.ACCENT_NAMES[i] + " accent", spec.accent == c, v -> { spec.accent = c; rebuild(); }));
        }
        as.addView(chips);
        col.addView(as);
        color(col, "Accent", spec.accent, c -> spec.accent = c);
        color(col, ThemeSpec.CLOCK.equals(spec.kind) && spec.analog ? "Hour hand" : "Digits", spec.digitColor, c -> spec.digitColor = c);
        color(col, "Small text", spec.text, c -> spec.text = c);

        // ---- digits
        boolean analog = ThemeSpec.CLOCK.equals(spec.kind) && spec.analog;
        LinearLayout dig = section(ThemeSpec.CLOCK.equals(spec.kind) ? "Time" : ThemeSpec.SPEEDOMETER.equals(spec.kind) ? "Speed digits" : "Text");
        if (ThemeSpec.CLOCK.equals(spec.kind)) {
            choices(dig, null, new String[]{"Digits", "Hands"}, spec.analog ? 1 : 0, i -> { spec.analog = i == 1; rebuild(); });
            if (analog) {
                dig.addView(Ui.small(this, "The dash draws the hands itself. The preview is only rough."), Ui.block(this, 6));
                choices(dig, "Hand shape", numbers(6), spec.handType - 1, i -> { spec.handType = i + 1; rebuild(); });
            }
        }
        String[] fonts = new String[ThemeSpec.FONTS.length];
        for (int i = 0; i < fonts.length; i++) fonts[i] = ThemeRenderer.fontLabel(ThemeSpec.FONTS[i]);
        choices(dig, "Typeface", fonts, indexOf(ThemeSpec.FONTS, spec.font), i -> { spec.font = ThemeSpec.FONTS[i]; rebuild(); });
        if (!analog && !ThemeSpec.WEATHER.equals(spec.kind))
            dig.addView(Ui.slider(this, "Digit size", ThemeSpec.DIGIT_MIN, ThemeSpec.DIGIT_MAX, spec.digitSize, v -> { spec.digitSize = v; redraw(); }), Ui.block(this, 8));
        dig.addView(Ui.toggle(this, "Glow", spec.glow, (v, on) -> { spec.glow = on; redraw(); }));

        // ---- elements
        LinearLayout el = section("What is shown");
        switch (spec.kind) {
            case ThemeSpec.SPEEDOMETER:
                element(el, ThemeSpec.BAR, "Speed bar", "Drawn by the dash around the edge, in the accent color.");
                if (spec.shows(ThemeSpec.BAR))
                    choices(el, "Bar style",
                            new String[]{"Blocks", "Small blocks", "Fine ticks", "Thick band", "Band", "Thin line"}, spec.barType - 1,
                            i -> { spec.barType = i + 1; rebuild(); });
                element(el, ThemeSpec.UNIT, "Unit label", null);
                if (spec.shows(ThemeSpec.UNIT))
                    choices(el, "Label", new String[]{"km/h", "mph"}, "mph".equals(spec.unit) ? 1 : 0, i -> { spec.unit = i == 1 ? "mph" : "km/h"; rebuild(); });
                element(el, ThemeSpec.ODOMETER, "Odometer", null);
                break;
            case ThemeSpec.WEATHER:
                choices(el, "Weather picture", new String[]{"Color", "Outline"}, indexOf(ThemeSpec.ICON_STYLES, spec.iconStyle),
                        i -> { spec.iconStyle = ThemeSpec.ICON_STYLES[i]; rebuild(); });
                element(el, ThemeSpec.TEMP, "Temperature", null);
                element(el, ThemeSpec.CONDITION, "Condition in words", null);
                element(el, ThemeSpec.PLACE, "Place name", "Written by the dash, in the small-text color.");
                element(el, ThemeSpec.FORECAST, "Forecast row", "Drawn by the dash: the next hours, in the small-text color.");
                if (spec.shows(ThemeSpec.FORECAST))
                    choices(el, "Forecast picture style", numbers(6), spec.forecastType - 1, i -> { spec.forecastType = i + 1; rebuild(); });
                break;
            default:
                element(el, ThemeSpec.DATE, "Date", null);
                element(el, ThemeSpec.WEEKDAY, "Weekday", null);
        }
        options.addView(Ui.small(this, "Parts the dash draws itself can look different from the preview."),
                Ui.block(this, 12));
        drawNow();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_PICK && data.getData() != null) {
            startActivityForResult(new Intent(this, PhotoCropActivity.class).setData(data.getData()), REQ_CROP);
        } else if (req == REQ_CROP) {
            String name = data.getStringExtra(PhotoCropActivity.RESULT_PHOTO);
            if (name == null) return;
            spec.photo = name;
            spec.bgMode = ThemeSpec.BG_PHOTO;
            rebuild();
        }
    }
}
