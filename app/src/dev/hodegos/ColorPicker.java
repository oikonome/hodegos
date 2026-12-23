package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import java.util.Locale;
import java.util.function.IntConsumer;

/**
 * Color picker dialog: saturation/brightness field, hue bar, a row of ready colors and a hex field.
 * With a screen reader the two drag areas are of no use (they say so); the ready colors (each named, 48dp)
 * and the labelled hex field do the whole job.
 */
final class ColorPicker {
    private ColorPicker() {}

    private static final String[] READY_NAMES = {"White", "Warm white", "Silver", "Navy", "Black",
            Designs.ACCENT_NAMES[0], Designs.ACCENT_NAMES[1], Designs.ACCENT_NAMES[2], Designs.ACCENT_NAMES[3], Designs.ACCENT_NAMES[4],
            Designs.ACCENT_NAMES[5], Designs.ACCENT_NAMES[6]};
    private static final int[] READY = {0xFFFFFFFF, 0xFFF4F1EA, 0xFFB4BFD0, 0xFF111B2C, 0xFF000000,
            Designs.ACCENTS[0], Designs.ACCENTS[1], Designs.ACCENTS[2], Designs.ACCENTS[3], Designs.ACCENTS[4], Designs.ACCENTS[5], Designs.ACCENTS[6]};

    static void show(Activity a, String title, int initial, IntConsumer onPick) {
        float[] hsv = new float[3];
        Color.colorToHSV(initial, hsv);
        LinearLayout col = Ui.column(a);
        int pad = Ui.dp(a, 20);
        col.setPadding(pad, Ui.dp(a, 8), pad, 0);
        Field field = new Field(a, hsv);
        Hue hue = new Hue(a, hsv);
        View sample = new View(a);
        EditText hex = new EditText(a);
        hex.setTextSize(TypedValue.COMPLEX_UNIT_SP, Ui.T_BODY);
        hex.setTextColor(Ui.TEXT);
        hex.setSingleLine(true);
        hex.setFilters(new InputFilter[]{new InputFilter.LengthFilter(7)});
        hex.setHint("#RRGGBB");
        hex.setHintTextColor(Ui.HINT);
        hex.setMinHeight(Ui.dp(a, 48));
        hex.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hex.setId(View.generateViewId());
        field.setContentDescription("Color area: drag to set how strong and how bright the color is. With a screen reader, use the ready colors or the hex code below.");
        hue.setContentDescription("Hue bar: drag to set the hue. With a screen reader, use the ready colors or the hex code below.");
        View[] cells = new View[READY.length];
        boolean[] quiet = {false};
        // "Use color" only with a whole hex code: a half-typed one would give the color from before
        AlertDialog[] dlg = {null};
        java.util.function.Consumer<Boolean> whole = ok -> {
            if (dlg[0] == null) return;
            dlg[0].getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(ok);
            dlg[0].getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ok ? Ui.ACCENT : Ui.HINT);
        };
        Runnable sync = () -> {
            int c = Color.HSVToColor(hsv);
            sample.setBackground(Ui.shape(a, c, 12, 0x66FFFFFF));
            sample.setContentDescription(String.format(Locale.US, "The chosen color, #%06X", c & 0xFFFFFF));
            for (int i = 0; i < cells.length; i++) {        // compared as sync makes colors: the way through HSV may round
                float[] h = new float[3];
                Color.colorToHSV(READY[i], h);
                Ui.choice(cells[i], READY_NAMES[i], Color.HSVToColor(h) == c);
            }
            field.invalidate();
            hue.invalidate();
            whole.accept(true);
            if (!quiet[0]) {
                quiet[0] = true;
                hex.setText(String.format(Locale.US, "#%06X", c & 0xFFFFFF));
                quiet[0] = false;
            }
        };
        field.onChange = sync;
        hue.onChange = sync;
        hex.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int af) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}
            @Override public void afterTextChanged(Editable e) {
                if (quiet[0]) return;
                String t = e.toString().trim();
                if (!t.startsWith("#")) t = "#" + t;
                if (!t.matches("#[0-9a-fA-F]{6}")) { whole.accept(false); return; }
                Color.colorToHSV(ThemeSpec.parseColor(t, Color.WHITE), hsv);
                quiet[0] = true;
                sync.run();
                quiet[0] = false;
            }
        });
        col.addView(field, Ui.block(a, 0, 200));
        col.addView(hue, Ui.block(a, 14, 44));
        LinearLayout ready = Ui.row(a);
        for (int i = 0; i < READY.length; i++) {
            final int c = READY[i];
            // a 48dp touch target around a 34dp dot; the row scrolls sideways
            android.widget.FrameLayout cell = new android.widget.FrameLayout(a);
            View dot = new View(a);
            dot.setBackground(Ui.shape(a, c, 999, 0x66FFFFFF));
            android.widget.FrameLayout.LayoutParams dp = new android.widget.FrameLayout.LayoutParams(Ui.dp(a, 34), Ui.dp(a, 34));
            dp.gravity = android.view.Gravity.CENTER;
            cell.addView(dot, dp);
            cell.setClickable(true);
            cells[i] = cell;
            cell.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null, Ui.shape(a, Color.WHITE, 999, 0)));
            cell.setOnClickListener(x -> { Color.colorToHSV(c, hsv); sync.run(); });
            ready.addView(cell, new LinearLayout.LayoutParams(Ui.dp(a, 48), Ui.dp(a, 48)));
        }
        android.widget.HorizontalScrollView readyScroll = new android.widget.HorizontalScrollView(a);
        readyScroll.setHorizontalScrollBarEnabled(false);
        readyScroll.addView(ready);
        col.addView(readyScroll, Ui.block(a, 10));
        LinearLayout row = Ui.row(a);
        row.addView(sample, new LinearLayout.LayoutParams(Ui.dp(a, 56), Ui.dp(a, 44)));
        TextView hexLabel = Ui.text(a, "Hex code", Ui.T_SMALL, Ui.DIM, false);
        hexLabel.setLabelFor(hex.getId());
        row.addView(hexLabel, Ui.wrap(a, 14, 0));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        hp.leftMargin = Ui.dp(a, 10);
        row.addView(hex, hp);
        col.addView(row, Ui.block(a, 8));
        sync.run();
        android.widget.ScrollView scroll = new android.widget.ScrollView(a);     // small screens, large fonts, the keyboard
        scroll.addView(col);
        TextView t = Ui.text(a, title, Ui.T_HEAD, Ui.TEXT, true);
        t.setPadding(pad, Ui.dp(a, 18), pad, Ui.dp(a, 6));
        AlertDialog d = new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setCustomTitle(t)
                .setView(scroll)
                .setPositiveButton("Use color", (x, w) -> onPick.accept(Color.HSVToColor(hsv) | 0xFF000000))
                .setNegativeButton("Cancel", null)
                .create();
        d.show();
        if (d.getWindow() != null) d.getWindow().setBackgroundDrawable(Ui.shape(a, Ui.CARD, 24, Ui.STROKE));
        dlg[0] = d;
        whole.accept(true);
        d.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(Ui.DIM);
    }

    /** Saturation (x) and brightness (y) for the current hue. */
    private static final class Field extends View {
        final float[] hsv;
        Runnable onChange;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), knob = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        Field(Context c, float[] hsv) {
            super(c);
            this.hsv = hsv;
            knob.setStyle(Paint.Style.STROKE);
            knob.setStrokeWidth(Ui.dp(c, 3));
        }

        @Override
        protected void onDraw(Canvas c) {
            r.set(0, 0, getWidth(), getHeight());
            float rad = Ui.dp(getContext(), 12);
            p.setShader(new LinearGradient(0, 0, getWidth(), 0, Color.WHITE, Color.HSVToColor(new float[]{hsv[0], 1, 1}), Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            p.setShader(new LinearGradient(0, 0, 0, getHeight(), Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP));
            c.drawRoundRect(r, rad, rad, p);
            float x = hsv[1] * getWidth(), y = (1 - hsv[2]) * getHeight();
            knob.setColor(hsv[2] > 0.6 && hsv[1] < 0.5 ? Color.BLACK : Color.WHITE);
            c.drawCircle(x, y, Ui.dp(getContext(), 10), knob);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            getParent().requestDisallowInterceptTouchEvent(true);
            hsv[1] = Math.max(0, Math.min(1, e.getX() / Math.max(1, getWidth())));
            hsv[2] = 1 - Math.max(0, Math.min(1, e.getY() / Math.max(1, getHeight())));
            if (onChange != null) onChange.run();
            return true;
        }
    }

    private static final class Hue extends View {
        final float[] hsv;
        Runnable onChange;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), knob = new Paint(Paint.ANTI_ALIAS_FLAG);

        Hue(Context c, float[] hsv) {
            super(c);
            this.hsv = hsv;
            knob.setStyle(Paint.Style.STROKE);
            knob.setStrokeWidth(Ui.dp(c, 3));
            knob.setColor(Color.WHITE);
        }

        @Override
        protected void onDraw(Canvas c) {
            int[] cs = new int[7];
            for (int i = 0; i < 7; i++) cs[i] = Color.HSVToColor(new float[]{i * 60f % 360f, 1, 1});
            float inset = Ui.dp(getContext(), 8), h = getHeight();
            p.setShader(new LinearGradient(0, 0, getWidth(), 0, cs, null, Shader.TileMode.CLAMP));
            c.drawRoundRect(new RectF(0, inset, getWidth(), h - inset), h, h, p);
            float x = hsv[0] / 360f * getWidth();
            c.drawCircle(Math.max(h / 2, Math.min(getWidth() - h / 2, x)), h / 2, h / 2 - knob.getStrokeWidth(), knob);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            getParent().requestDisallowInterceptTouchEvent(true);
            hsv[0] = Math.max(0, Math.min(359.9f, e.getX() / Math.max(1, getWidth()) * 360f));
            if (onChange != null) onChange.run();
            return true;
        }
    }
}
