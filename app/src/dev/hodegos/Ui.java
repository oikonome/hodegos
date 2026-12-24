package dev.hodegos;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import java.util.function.IntConsumer;

/**
 * The app's visual system in one place: colour tokens around the brand (deep navy background family,
 * dusk amber accent from the icon), type scale, 16dp grid, rounded cards, buttons with ripple and
 * disabled states, status chips, screen scaffolding with system-bar insets.
 * Text is large and every tap target is at least 56dp high: the phone sits on a scooter mount.
 */
final class Ui {
    private Ui() {}

    // ---- colour tokens
    static final int BG = 0xFF0C1526, CARD = 0xFF15223A, CARD_HI = 0xFF1E2E4A, STROKE = 0xFF2A3D5E,
            TEXT = 0xFFF4F1EA, DIM = 0xFFBAC4D5, HINT = 0xFF8C9BB6,
            ACCENT = 0xFFF2A541, ACCENT_HI = 0xFFF7B356, ON_ACCENT = 0xFF1B1305,
            OK = 0xFF7FDBA0, WARN = 0xFFFFC56E, ERR = 0xFFFF8F85;
    /** More fill colours (same family, lower contrast than the accent). */
    static final int BLUE = 0xFF2B5FA8, GREY = 0xFF2A3B58, SLATE = 0xFF3A4C6B, GREEN = 0xFF2C7A50, RED = 0xFFB0443C,
            PURPLE = 0xFF6B4A9E, AMBER = 0xFFFFD98A, CYAN = 0xFF7FD8E8;

    // ---- type scale (sp) and grid (dp)
    static final int T_TITLE = 28, T_HEAD = 22, T_BODY = 18, T_SMALL = 16, T_LABEL = 13;
    static final int GRID = 16, TAP = 56, RADIUS = 20;

    static int dp(Context c, int v) { return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f); }

    // ---------------------------------------------------------------- containers

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static GradientDrawable shape(Context c, int color, int radiusDp, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(c, radiusDp));
        if (strokeColor != 0) g.setStroke(Math.max(1, dp(c, 1)), strokeColor);
        return g;
    }

    /** Background with ripple feedback over a rounded shape. */
    static Drawable ripple(Context c, int color, int radiusDp, int strokeColor) {
        boolean light = luminance(color) > 0.5;
        return new RippleDrawable(ColorStateList.valueOf(light ? 0x33000000 : 0x33FFFFFF),
                shape(c, color, radiusDp, strokeColor), shape(c, Color.WHITE, radiusDp, 0));
    }

    static double luminance(int color) {
        return (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0;
    }

    /** Rounded panel with padding, a hairline stroke and a little elevation. */
    static LinearLayout card(Context c) {
        LinearLayout l = column(c);
        l.setBackground(shape(c, CARD, RADIUS, STROKE));
        l.setElevation(dp(c, 2));
        l.setPadding(dp(c, GRID), dp(c, 14), dp(c, GRID), dp(c, GRID));
        return l;
    }

    /** A card that is one big button. */
    static LinearLayout cardButton(Context c, View.OnClickListener l) {
        LinearLayout card = card(c);
        card.setBackground(ripple(c, CARD, RADIUS, STROKE));
        card.setClickable(true);
        card.setFocusable(true);
        card.setOnClickListener(l);
        card.setMinimumHeight(dp(c, 72));
        return card;
    }

    static LinearLayout.LayoutParams weight(Context c, int h) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, h, 1);
        p.setMargins(dp(c, 3), dp(c, 3), dp(c, 3), dp(c, 3));
        return p;
    }

    /** Equal share of a row, wrap height, with a gap to the next one. */
    static LinearLayout.LayoutParams share(Context c, boolean last) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        if (!last) p.rightMargin = dp(c, 10);
        return p;
    }

    /** Full width, wrap height, with a top margin. */
    static LinearLayout.LayoutParams block(Context c, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(c, topDp);
        return p;
    }

    /** Full width, fixed height, with a top margin. */
    static LinearLayout.LayoutParams block(Context c, int topDp, int heightDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(c, heightDp));
        p.topMargin = dp(c, topDp);
        return p;
    }

    static LinearLayout.LayoutParams wrap(Context c, int leftDp, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        p.leftMargin = dp(c, leftDp);
        p.topMargin = dp(c, topDp);
        return p;
    }

    static LinearLayout.LayoutParams square(Context c, int sizeDp) { return new LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp)); }

    // ---------------------------------------------------------------- text

    static TextView text(Context c, int sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, dp(c, 3), 0, dp(c, 3));
        t.setLineSpacing(0, 1.12f);
        return t;
    }

    static TextView text(Context c, String s, int sp, int color, boolean bold) {
        TextView t = text(c, sp, color, bold);
        t.setText(s);
        return t;
    }

    static TextView title(Context c, String s) { return heading(text(c, s, T_TITLE, TEXT, true), true); }

    static TextView body(Context c, String s) { return text(c, s, T_BODY, DIM, false); }

    static TextView small(Context c, String s) { return text(c, s, T_SMALL, HINT, false); }

    /** Small caps section label. */
    static TextView label(Context c, String s) {
        TextView t = text(c, s.toUpperCase(java.util.Locale.US), T_LABEL, HINT, true);
        t.setLetterSpacing(0.1f);
        return heading(t, true);
    }

    /** A heading for screen readers, which can go from one to the next (Android 9 and newer). */
    static TextView heading(TextView t, boolean on) {
        if (Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(on);
        return t;
    }

    // ---------------------------------------------------------------- buttons

    private static Button baseButton(Context c, String label, View.OnClickListener l) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, T_BODY);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(c, TAP));
        b.setMinimumHeight(dp(c, TAP));
        b.setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6));
        b.setOnClickListener(l);
        return b;
    }

    private static ColorStateList states(int enabled, int disabled) {
        return new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}}, new int[]{disabled, enabled});
    }

    private static Drawable buttonBg(Context c, int color, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(states(color, 0xFF1A2740));
        g.setCornerRadius(dp(c, 16));
        if (stroke != 0) g.setStroke(Math.max(1, dp(c, 1)), states(stroke, 0xFF22314D));
        boolean light = luminance(color) > 0.5;
        return new RippleDrawable(ColorStateList.valueOf(light ? 0x40000000 : 0x40FFFFFF), g, shape(c, Color.WHITE, 16, 0));
    }

    /**
     * For a button that shares a row with others: one line, and the text shrinks (down to 8sp, which is
     * 16dp at the largest font size) before it would be cut at a large font size or on a narrow screen.
     */
    static Button oneLine(Button b) {
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setAutoSizeTextTypeUniformWithConfiguration(8, T_BODY, 1, TypedValue.COMPLEX_UNIT_SP);
        return b;
    }

    /**
     * Mark one of several choices (tab, tile, pill, color dot) for screen readers: its name, and whether it is
     * the chosen one ("selected" is spoken by TalkBack).
     */
    static void choice(View v, String name, boolean on) {
        v.setFocusable(true);
        v.setSelected(on);
        v.setTag(name);             // the same control again after the screen was built anew (KeepPlace)
        if (Build.VERSION.SDK_INT >= 30) {
            v.setContentDescription(name);
            v.setStateDescription(on ? "Selected" : "Not selected");
        } else {
            v.setContentDescription(on ? name + ", selected" : name);
        }
    }

    /** Filled button in any colour: one line, fixed height given by the caller. */
    static Button button(Context c, String label, int color, View.OnClickListener l) {
        Button b = baseButton(c, label, l);
        b.setTextColor(states(luminance(color) > 0.6 ? ON_ACCENT : Color.WHITE, 0xFF65738C));
        b.setBackground(buttonBg(c, color, 0));
        b.setPadding(dp(c, 4), 0, dp(c, 4), 0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        return b;
    }

    static void tint(Context c, Button b, int color) {
        b.setBackground(buttonBg(c, color, 0));
        b.setTextColor(states(luminance(color) > 0.6 ? ON_ACCENT : Color.WHITE, 0xFF65738C));
    }

    /** The one main action of a screen: accent fill, dark text. */
    static Button primary(Context c, String label, View.OnClickListener l) {
        Button b = baseButton(c, label, l);
        b.setTextColor(states(ON_ACCENT, 0xFF65738C));
        b.setBackground(buttonBg(c, ACCENT, 0));
        return b;
    }

    /** Other actions: surface fill with a stroke. */
    static Button secondary(Context c, String label, View.OnClickListener l) {
        Button b = baseButton(c, label, l);
        b.setTextColor(states(TEXT, 0xFF65738C));
        b.setBackground(buttonBg(c, CARD_HI, STROKE));
        return b;
    }

    /** Low-emphasis action: text only. */
    static Button quiet(Context c, String label, View.OnClickListener l) {
        Button b = baseButton(c, label, l);
        b.setTextColor(states(DIM, 0xFF55627A));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), new ColorDrawable(Color.TRANSPARENT), shape(c, Color.WHITE, 16, 0)));
        return b;
    }

    static Button danger(Context c, String label, View.OnClickListener l) {
        Button b = baseButton(c, label, l);
        b.setTextColor(states(ERR, 0xFF65738C));
        b.setBackground(buttonBg(c, CARD_HI, 0xFF6B3A3A));
        return b;
    }

    // ---------------------------------------------------------------- icons, chips, rows

    static ImageView icon(Context c, int res, int sizeDp, int tint) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setColorFilter(tint);
        v.setLayoutParams(square(c, sizeDp));
        return v;
    }

    /**
     * One line of text that gets smaller (down to 11sp) instead of being cut when there is too little room
     * for it: a large font size, a narrow screen. Only below that is the end cut with an ellipsis.
     */
    static final class FitText extends TextView {
        private final int baseSp, minSp;

        FitText(Context c, int sp) { this(c, sp, 11); }

        /** minSp: how small it may get where the room is narrower than a word at a very large font size. */
        FitText(Context c, int sp, int minSp) {
            super(c);
            baseSp = sp;
            this.minSp = minSp;
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
            setMaxLines(1);
            setEllipsize(TextUtils.TruncateAt.END);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            float one = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1, getResources().getDisplayMetrics());
            // each size converted by itself: from Android 14 on, large text grows less than small text
            float px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, baseSp, getResources().getDisplayMetrics());
            float min = Math.min(px, TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, minSp, getResources().getDisplayMetrics()));
            CharSequence t = getText();
            if (MeasureSpec.getMode(wSpec) != MeasureSpec.UNSPECIFIED && t != null && t.length() > 0) {
                int room = MeasureSpec.getSize(wSpec) - getPaddingLeft() - getPaddingRight();
                Paint p = new Paint(getPaint());
                p.setTextSize(px);
                while (px > min && room > 0 && p.measureText(t, 0, t.length()) > room) {
                    px = Math.max(min, px - one);
                    p.setTextSize(px);
                }
            }
            if (Math.abs(getTextSize() - px) > 0.01f) setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
            super.onMeasure(wSpec, hSpec);
        }
    }

    /**
     * Status chip: icon + a short label on a tinted pill. Use {@link #setChip} to change it. Keep the label to
     * a word or two ("Waiting", "Connected") and put the sentence next to the chip: the label shrinks before it
     * is cut, but a chip is no place for a sentence.
     */
    static LinearLayout chip(Context c, int iconRes, String text, int color) {
        LinearLayout l = row(c);
        l.setPadding(dp(c, 10), dp(c, 5), dp(c, 14), dp(c, 5));
        ImageView i = icon(c, iconRes, 20, color);
        TextView t = new FitText(c, T_SMALL, 8);     // "Notification access allowed" at 200 %
        t.setText(text);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(dp(c, 6), 0, 0, 0);
        l.addView(i);
        l.addView(t, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        l.setBackground(shape(c, (color & 0x00FFFFFF) | 0x26000000, 999, (color & 0x00FFFFFF) | 0x59000000));
        return l;
    }

    static void setChip(LinearLayout chip, int iconRes, String text, int color) {
        Context c = chip.getContext();
        ((ImageView) chip.getChildAt(0)).setImageResource(iconRes);
        ((ImageView) chip.getChildAt(0)).setColorFilter(color);
        ((TextView) chip.getChildAt(1)).setText(text);
        ((TextView) chip.getChildAt(1)).setTextColor(color);
        chip.setBackground(shape(c, (color & 0x00FFFFFF) | 0x26000000, 999, (color & 0x00FFFFFF) | 0x59000000));
    }

    /** Icon in a tinted circle, for the start of a card. */
    static FrameLayout badge(Context c, int iconRes, int color) {
        FrameLayout f = new FrameLayout(c);
        f.setBackground(shape(c, (color & 0x00FFFFFF) | 0x26000000, 999, 0));
        ImageView i = icon(c, iconRes, 28, color);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dp(c, 28), dp(c, 28));
        p.gravity = Gravity.CENTER;
        f.addView(i, p);
        f.setLayoutParams(square(c, 52));
        return f;
    }

    /**
     * Card with an icon badge, a title, a subtitle (returned through sub[0] so the caller can update it) and a chevron.
     */
    static LinearLayout navCard(Context c, int iconRes, String title, TextView[] sub, View.OnClickListener l) {
        LinearLayout card = cardButton(c, l);
        LinearLayout r = row(c);
        r.addView(badge(c, iconRes, ACCENT));
        LinearLayout col = column(c);
        col.setPadding(dp(c, 14), 0, dp(c, 8), 0);
        col.addView(text(c, title, T_HEAD, TEXT, true));
        TextView s = text(c, T_SMALL, DIM, false);
        col.addView(s);
        if (sub != null) sub[0] = s; else s.setVisibility(View.GONE);
        r.addView(col, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        r.addView(icon(c, R.drawable.ic_chevron, 24, HINT));
        card.addView(r);
        card.setContentDescription(null);       // read as its title and subtitle
        return card;
    }

    static Switch toggle(Context c, String label, boolean on, CompoundButton.OnCheckedChangeListener l) {
        Switch s = new Switch(c);
        s.setText(label);
        s.setTextSize(TypedValue.COMPLEX_UNIT_SP, T_BODY);
        s.setTextColor(TEXT);
        s.setMinHeight(dp(c, TAP));
        s.setChecked(on);
        s.setThumbTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{ACCENT, 0xFF9AA7BD}));
        s.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{0x80F2A541, 0xFF34466A}));
        s.setOnCheckedChangeListener(l);
        return s;
    }

    /** A text field in the app's colours: a rounded box, large text, at least one tap target high. lines > 1 = a box for several lines. */
    static android.widget.EditText input(Context c, String hint, int lines) {
        android.widget.EditText e = new android.widget.EditText(c);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, T_BODY);
        e.setTextColor(TEXT);
        e.setHint(hint);
        e.setHintTextColor(HINT);
        e.setBackground(shape(c, BG, 14, STROKE));
        e.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        e.setMinHeight(dp(c, TAP));
        if (lines > 1) {
            e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            e.setMinLines(lines);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS);
            e.setSingleLine(true);
        }
        return e;
    }

    /** A tick box with its label, a full tap target high. */
    static android.widget.CheckBox check(Context c, String label, boolean on, CompoundButton.OnCheckedChangeListener l) {
        android.widget.CheckBox b = new android.widget.CheckBox(c);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, T_BODY);
        b.setTextColor(TEXT);
        b.setMinHeight(dp(c, TAP));
        b.setChecked(on);
        b.setButtonTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{ACCENT, 0xFF9AA7BD}));
        b.setPadding(dp(c, 6), 0, 0, 0);
        b.setOnCheckedChangeListener(l);
        return b;
    }

    /**
     * A row that scrolls sideways and is made anew at every pick: it starts where the row of that name last stood
     * (kept in where), so the choice just tapped stays in sight.
     */
    static android.widget.HorizontalScrollView sideways(Context c, java.util.Map<String, Integer> where, String name) {
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(c);
        hs.setHorizontalScrollBarEnabled(false);
        Integer x = where.get(name);
        if (x != null) hs.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                v.removeOnLayoutChangeListener(this);
                v.scrollTo(x, 0);           // only now does it know how far it can scroll
            }
        });
        hs.setOnScrollChangeListener((v, sx, sy, ox, oy) -> where.put(name, sx));
        return hs;
    }

    /** "Label   value" over a slider from min to max. */
    static LinearLayout slider(Context c, String label, int min, int max, int value, IntConsumer onChange) {
        return slider(c, label, label, min, max, value, onChange);
    }

    /** says = what a screen reader calls it, where the label alone does not tell which slider this is ("Size"). */
    static LinearLayout slider(Context c, String label, String says, int min, int max, int value, IntConsumer onChange) {
        LinearLayout col = column(c);
        LinearLayout head = row(c);
        head.addView(text(c, label, T_SMALL, DIM, false), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        TextView val = text(c, String.valueOf(value), T_SMALL, TEXT, true);
        head.addView(val);
        col.addView(head);
        SeekBar sb = new SeekBar(c);
        sb.setContentDescription(says);
        if (android.os.Build.VERSION.SDK_INT >= 30) sb.setStateDescription(String.valueOf(value));       // the number shown, not a percentage
        sb.setMax(Math.max(1, max - min));
        sb.setProgress(Math.max(0, Math.min(max - min, value - min)));
        sb.setProgressTintList(ColorStateList.valueOf(ACCENT));
        sb.setThumbTintList(ColorStateList.valueOf(ACCENT));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF4A5C7E));
        sb.setMinimumHeight(dp(c, 48));
        sb.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                val.setText(String.valueOf(min + p));
                if (android.os.Build.VERSION.SDK_INT >= 30) s.setStateDescription(String.valueOf(min + p));
                if (fromUser) onChange.accept(min + p);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        col.addView(sb, block(c, 0));
        return col;
    }

    /** Move a slider made by {@link #slider} to a value (its label follows; the change callback is not called). */
    static void setSlider(LinearLayout slider, int min, int value) {
        View v = slider.getChildAt(1);
        if (v instanceof SeekBar) ((SeekBar) v).setProgress(Math.max(0, value - min));
    }

    static void enableSlider(LinearLayout slider, boolean on) { slider.getChildAt(1).setEnabled(on); }

    /** Round color chip in a 52x56dp touch area; the selected one gets a ring. name is what a screen reader says. */
    static View swatch(Context c, int color, String name, boolean selected, View.OnClickListener l) {
        FrameLayout f = new FrameLayout(c);
        View dot = new View(c);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        g.setStroke(dp(c, selected ? 3 : 1), selected ? TEXT : 0x66FFFFFF);
        dot.setBackground(g);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dp(c, selected ? 44 : 38), dp(c, selected ? 44 : 38));
        p.gravity = Gravity.CENTER;
        f.addView(dot, p);
        f.setLayoutParams(new LinearLayout.LayoutParams(dp(c, 52), dp(c, TAP)));
        f.setClickable(true);
        f.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, shape(c, Color.WHITE, 999, 0)));
        f.setOnClickListener(l);
        choice(f, name, selected);
        return f;
    }

    /** One of several choices in a row (tabs, modes): filled when selected. One line; the text shrinks before it is cut. */
    static TextView pill(Context c, String label, boolean selected, View.OnClickListener l) { return pill(c, label, selected, l, 11); }

    /** minSp: see {@link FitText}, for several pills that share a row. */
    static TextView pill(Context c, String label, boolean selected, View.OnClickListener l, int minSp) {
        TextView t = new FitText(c, T_SMALL, minSp);
        t.setText(label);
        t.setTextColor(selected ? ON_ACCENT : TEXT);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(c, 48));
        t.setMinimumHeight(dp(c, 48));
        t.setPadding(dp(c, 16), dp(c, 6), dp(c, 16), dp(c, 6));
        t.setBackground(ripple(c, selected ? ACCENT : CARD_HI, 999, selected ? 0 : STROKE));
        t.setClickable(true);
        t.setOnClickListener(l);
        t.setMaxLines(1);
        choice(t, label, selected);
        return t;
    }

    /** A pill that is an action, not one of several choices: no "selected" state for screen readers. */
    static TextView action(Context c, String label, View.OnClickListener l) {
        TextView t = pill(c, label, false, l);
        t.setSelected(false);
        t.setContentDescription(label);
        if (Build.VERSION.SDK_INT >= 30) t.setStateDescription(null);
        t.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        return t;
    }

    /**
     * A small label that opens something (the map's copyright line), in a touch area a full 48dp high and at
     * least as wide: the label keeps its size and sits at the bottom end of the area.
     */
    static FrameLayout tapArea(Context c, View small, String says, View.OnClickListener l) {
        FrameLayout f = new FrameLayout(c);
        f.setMinimumHeight(dp(c, 48));
        f.setMinimumWidth(dp(c, 48));
        f.addView(small, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END));
        small.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        f.setContentDescription(says);
        f.setClickable(true);
        f.setFocusable(true);
        f.setOnClickListener(l);
        return f;
    }

    /** The map's copyright line for the bottom end of a map, a tap opens the copyright page. */
    static FrameLayout mapCredit(Context c, View.OnClickListener l) {
        TextView credit = text(c, dev.hodegos.geo.Tiles.ATTRIBUTION, 12, 0xFF1B2A44, false);
        credit.setBackgroundColor(0xCCFFFFFF);
        credit.setPadding(dp(c, 6), dp(c, 2), dp(c, 6), dp(c, 2));
        credit.setMinHeight(dp(c, 24));
        credit.setGravity(Gravity.CENTER_VERTICAL);
        return tapArea(c, credit, dev.hodegos.geo.Tiles.ATTRIBUTION + ". Opens the map's copyright page.", l);
    }

    // ---------------------------------------------------------------- screens

    /** Draw behind the system bars and keep content clear of them (and of the keyboard). */
    static void edgeToEdge(Activity a, View root) {
        Window w = a.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(BG));
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) w.setDecorFitsSystemWindows(false);
        else root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        if (Build.VERSION.SDK_INT >= 29) { w.setStatusBarContrastEnforced(false); w.setNavigationBarContrastEnforced(false); }
        root.setOnApplyWindowInsetsListener((v, in) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = in.getSystemWindowInsetLeft(); t = in.getSystemWindowInsetTop(); r = in.getSystemWindowInsetRight(); b = in.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return in;
        });
        root.requestApplyInsets();
    }

    /** Top bar: optional back arrow and the screen title. */
    static LinearLayout appBar(Activity a, String title, boolean back) {
        a.setTitle(title);          // not shown: a screen reader says it when the screen opens
        LinearLayout bar = row(a);
        bar.setPadding(dp(a, back ? 4 : GRID), dp(a, 8), dp(a, GRID), dp(a, 4));
        if (back) {
            FrameLayout hit = new FrameLayout(a);
            ImageView i = icon(a, R.drawable.ic_back, 28, TEXT);
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dp(a, 28), dp(a, 28));
            p.gravity = Gravity.CENTER;
            hit.addView(i, p);
            hit.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, shape(a, Color.WHITE, 999, 0)));
            hit.setContentDescription("Back");
            hit.setFocusable(true);
            hit.setOnClickListener(v -> a.onBackPressed());
            bar.addView(hit, square(a, TAP));
        }
        // one line that shrinks before it is cut ("Find my scooter" at a large font size)
        TextView t = new FitText(a, T_TITLE);
        t.setText(title);
        t.setTextColor(TEXT);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, dp(a, 3), 0, dp(a, 3));
        bar.addView(heading(t, true), new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        return bar;
    }

    /**
     * Standard screen: app bar, then a scrolling column with the 16dp side margins. Sets the content view
     * and returns the column to fill.
     */
    static LinearLayout screen(Activity a, String title, boolean back) {
        LinearLayout root = column(a);
        root.setBackgroundColor(BG);
        root.addView(appBar(a, title, back));
        LinearLayout content = column(a);
        content.setPadding(dp(a, GRID), dp(a, 4), dp(a, GRID), dp(a, 24));
        ScrollView sv = new ScrollView(a);
        sv.setFillViewport(true);
        sv.setClipToPadding(false);
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        a.setContentView(root);
        edgeToEdge(a, root);
        return content;
    }

    /** Animate the next layout change inside this group (state changes fade and slide instead of jumping). */
    static void animate(ViewGroup g) {
        if (!g.isLaidOut()) return;
        AutoTransition t = new AutoTransition();
        t.setDuration(180);
        TransitionManager.beginDelayedTransition(g, t);
    }

    /** Set a text that is refreshed often: only a changed one, so a screen reader does not say the same words again. */
    static void setText(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    /** The text of a result line ("" = no line). Shown first and set then, or a screen reader does not say it. */
    static void say(TextView t, String s) {
        show(t, !s.isEmpty());
        setText(t, s);
    }

    /** Open a web page in the browser; on a phone without one, show its address. */
    static void openWeb(Activity a, String url) {
        try { a.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))); }
        catch (RuntimeException e) {
            new android.app.AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("No browser found")
                    .setMessage("The address is " + url).setPositiveButton("Close", null).show();
        }
    }

    static void show(View v, boolean visible) { v.setVisibility(visible ? View.VISIBLE : View.GONE); }

    // ---------------------------------------------------------------- round preview

    /** Shows a square bitmap as the round dash screen, with a bezel. */
    static final class Round extends View {
        private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint bezel = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint empty = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix m = new Matrix();
        private Bitmap bmp;

        Round(Context c) {
            super(c);
            bezel.setStyle(Paint.Style.STROKE);
            bezel.setColor(0xFF3A4E73);
            empty.setColor(0xFF05080F);
        }

        /** What a screen reader says for this picture, e.g. "Preview: Classic". */
        void describe(String what) {
            setContentDescription(what);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        void set(Bitmap b) {
            bmp = b;
            img.setShader(b == null ? null : new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            invalidate();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            super.onMeasure(wSpec, hSpec);
            int s = Math.min(getMeasuredWidth(), getMeasuredHeight() > 0 ? getMeasuredHeight() : getMeasuredWidth());
            setMeasuredDimension(s, s);
        }

        @Override
        protected void onDraw(Canvas c) {
            float s = Math.min(getWidth(), getHeight()), bw = Math.max(2f, s / 60f), r = s / 2f - bw;
            c.drawCircle(s / 2f, s / 2f, r, empty);
            if (bmp != null) {
                m.setScale((2 * r) / bmp.getWidth(), (2 * r) / bmp.getHeight());
                m.postTranslate(bw, bw);
                img.getShader().setLocalMatrix(m);
                c.drawCircle(s / 2f, s / 2f, r, img);
            }
            bezel.setStrokeWidth(bw);
            c.drawCircle(s / 2f, s / 2f, r + bw / 2f, bezel);
        }
    }
}
