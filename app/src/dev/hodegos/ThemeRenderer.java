package dev.hodegos;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import dev.hodegos.theme.DesignStore;
import dev.hodegos.theme.ThemePackage;
import dev.hodegos.theme.ThemeSpec;
import dev.hodegos.weather.Weather;
import java.io.ByteArrayOutputStream;
import java.util.Calendar;
import java.util.Locale;

/**
 * Draws a design: every image of its package (background JPEG, digit / text / icon PNGs) and the round
 * preview, which is composed from those same images at the places the dash puts them.
 * Everything is drawn here with system fonts, shapes and gradients.
 *
 * Parts the dash draws itself (speed bar, analog hands, place name, forecast row) are approximated in the
 * preview only.
 */
final class ThemeRenderer implements ThemePackage.Painter {
    static final int S = ThemeSpec.SCREEN, C = ThemeSpec.CENTER;
    static final int ICON = 186;
    private static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"};
    private static final String[] WEEKDAYS = {"Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"};

    /** Previews show temperatures as the dash would: in Fahrenheit when the dash is set to it (Config keeps this current). */
    static volatile boolean fahrenheit;

    /** What the preview shows as live data. */
    static final class Sample {
        int hour = 10, minute = 8, day = 15, month = 0, weekday = 2, speed = 48, cond = Weather.FEW_CLOUDS;
        String odometer = "012345", temp = fahrenheit ? "70" : "21", place = "Place name";

        static Sample now() {
            Sample s = new Sample();
            Calendar c = Calendar.getInstance();
            s.hour = c.get(Calendar.HOUR_OF_DAY);
            s.minute = c.get(Calendar.MINUTE);
            s.day = c.get(Calendar.DAY_OF_MONTH);
            s.month = c.get(Calendar.MONTH);
            s.weekday = c.get(Calendar.DAY_OF_WEEK) - 1;
            return s;
        }
    }

    private final DesignStore store;
    private String photoName;
    private Bitmap photoBmp;

    ThemeRenderer(DesignStore store) { this.store = store; }

    // ---------------------------------------------------------------- fonts and metrics

    static Typeface typeface(String font) {
        switch (font) {
            case "thin": return Typeface.create("sans-serif-thin", Typeface.NORMAL);
            case "light": return Typeface.create("sans-serif-light", Typeface.NORMAL);
            case "medium": return Typeface.create("sans-serif-medium", Typeface.NORMAL);
            case "black": return Typeface.create("sans-serif-black", Typeface.NORMAL);
            case "condensed": return Typeface.create("sans-serif-condensed", Typeface.BOLD);
            case "serif": return Typeface.create("serif", Typeface.NORMAL);
            case "mono": return Typeface.create("monospace", Typeface.BOLD);
            default: return Typeface.create("sans-serif", Typeface.NORMAL);
        }
    }

    static String fontLabel(String font) {
        switch (font) {
            case "thin": return "Thin";
            case "light": return "Light";
            case "medium": return "Medium";
            case "black": return "Heavy";
            case "condensed": return "Condensed";
            case "serif": return "Serif";
            case "mono": return "Mono";
            default: return "Regular";
        }
    }

    /** Typeface for small text next to thin digits: the thin weights are hard to read at 25 px. */
    private static Typeface textFace(ThemeSpec s) {
        return "thin".equals(s.font) ? typeface("light") : typeface(s.font);
    }

    /** How a set of same-height digit glyphs is drawn: paint, cell size, baseline. */
    private static final class Digits {
        Paint p;
        int w, h;
        float base, scaleX = 1f;
    }

    /** Digit metrics for a set. maxTotal > 0: the widest row of count digits (plus extra px) must fit into it. */
    private static Digits digits(Typeface tf, int height, int color, boolean glow, int count, float extra, float maxTotal) {
        Digits d = new Digits();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(tf);
        p.setColor(color);
        p.setTextSize(height);
        Rect b = new Rect();
        p.getTextBounds("0", 0, 1, b);
        float fill = glow ? 0.76f : 0.86f;          // the glow needs room inside the cell
        p.setTextSize(fill * height * height / Math.max(1, b.height()));
        float adv = 0;
        for (char ch = '0'; ch <= '9'; ch++) adv = Math.max(adv, p.measureText(String.valueOf(ch)));
        float pad = glow ? height * 0.07f : Math.max(1f, height * 0.02f);
        float w = adv + 2 * pad;
        if (maxTotal > 0 && count * w + extra > maxTotal) {
            d.scaleX = Math.max(0.5f, (maxTotal - extra) / (count * w));
            p.setTextScaleX(d.scaleX);
            w *= d.scaleX;
        }
        p.getTextBounds("0", 0, 1, b);
        d.p = p;
        d.w = Math.max(4, Math.round(w));
        d.h = height;
        d.base = height / 2f - (b.top + b.bottom) / 2f;
        if (glow) p.setShadowLayer(height * 0.06f, 0, 0, color);
        return d;
    }

    /** Widest chord of the round screen available to a row of this height centred on the middle, minus a margin. */
    private static float chord(int height) {
        return (float) (2 * Math.sqrt(Math.max(1, 232.0 * 232.0 - (height / 2.0) * (height / 2.0)))) - 36;
    }

    private Digits clockDigits(ThemeSpec s) {
        int h = s.digitSize;
        float colon = h * 0.34f;
        return digits(typeface(s.font), h, s.digitColor, s.glow, 4, colon, chord(h));
    }

    private Digits speedDigits(ThemeSpec s) {
        return digits(typeface(s.font), s.digitSize, s.digitColor, s.glow, 3, 0, chord(s.digitSize));
    }

    private Digits smallDigits(ThemeSpec s, String set) {
        switch (set) {
            case ThemePackage.SET_ODO: return digits(typeface("mono".equals(s.font) || "serif".equals(s.font) ? s.font : "medium"), s.el(ThemeSpec.ODOMETER).size, s.text, false, 6, 0, 0);
            case ThemePackage.SET_TEMP: return digits(typeface(s.font), s.el(ThemeSpec.TEMP).size, s.digitColor, s.glow, 0, 0, 0);
            default: return digits(textFace(s), s.el(ThemeSpec.DATE).size, s.text, false, 0, 0, 0);
        }
    }

    private Digits digitsOf(ThemeSpec s, String set) {
        switch (set) {
            case ThemePackage.SET_CLOCK: return clockDigits(s);
            case ThemePackage.SET_SPEED: return speedDigits(s);
            default: return smallDigits(s, set);
        }
    }

    @Override
    public int[] cell(ThemeSpec s, String set) {
        Digits d = digitsOf(s, set);
        return new int[]{d.w, d.h};
    }

    // ---------------------------------------------------------------- glyphs

    private static Bitmap digitBitmap(Digits d, String ch, int width) {
        Bitmap b = Bitmap.createBitmap(Math.max(2, width), d.h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.p.setTextAlign(Paint.Align.CENTER);
        c.drawText(ch, width / 2f, d.base, d.p);
        return b;
    }

    private static String styled(ThemeSpec s, String word) {
        return "serif".equals(s.font) ? word : word.toUpperCase(Locale.US);
    }

    /** One line of text as an image of the given height, as wide as the text. */
    private static Bitmap textBitmap(ThemeSpec s, String word, int height, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setTypeface(textFace(s));
        p.setColor(color);
        p.setTextSize(height * 0.8f);
        if (!"serif".equals(s.font)) p.setLetterSpacing(0.08f);
        String t = styled(s, word);
        float w = p.measureText(t);
        float max = 400;
        if (w > max) { p.setTextScaleX(max / w); w = max; }
        Paint.FontMetrics fm = p.getFontMetrics();
        Bitmap b = Bitmap.createBitmap(Math.max(2, (int) Math.ceil(w) + 4), height, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawText(t, 2, height / 2f - (fm.ascent + fm.descent) / 2f, p);
        return b;
    }

    Bitmap glyphBitmap(ThemeSpec s, String set, int i) {
        switch (set) {
            case ThemePackage.SET_CLOCK: {
                Digits d = clockDigits(s);
                if (i < 10) return digitBitmap(d, String.valueOf(i), d.w);
                return digitBitmap(d, ":", Math.max(6, Math.round(s.digitSize * 0.34f * d.scaleX)));
            }
            case ThemePackage.SET_SPEED: {
                Digits d = speedDigits(s);
                return digitBitmap(d, String.valueOf(i), d.w);
            }
            case ThemePackage.SET_ODO: case ThemePackage.SET_DATE: {
                Digits d = smallDigits(s, set);
                return digitBitmap(d, String.valueOf(i), d.w);
            }
            case ThemePackage.SET_TEMP: {
                Digits d = smallDigits(s, set);
                if (i < 10) return digitBitmap(d, String.valueOf(i), d.w);
                return digitBitmap(d, "\u00B0", Math.max(6, Math.round(d.w * 0.6f)));
            }
            case ThemePackage.SET_MONTH: return textBitmap(s, MONTHS[i], s.el(ThemeSpec.DATE).size, s.text);
            case ThemePackage.SET_WEEKDAY: return textBitmap(s, WEEKDAYS[i], s.el(ThemeSpec.WEEKDAY).size, s.text);
            case ThemePackage.SET_CONDITION: return textBitmap(s, Weather.NAMES[i], s.el(ThemeSpec.CONDITION).size, s.text);
            case ThemePackage.SET_ICON: return iconBitmap(s, i, ICON);
            default: throw new IllegalArgumentException("unknown glyph set " + set);
        }
    }

    private static byte[] png(Bitmap b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, o);
        b.recycle();
        return o.toByteArray();
    }

    @Override
    public byte[] glyph(ThemeSpec s, String set, int index) { return png(glyphBitmap(s, set, index)); }

    // ---------------------------------------------------------------- weather icons (Hodegos's own)

    private static Path cloud(float cx, float cy, float w) {
        Path p = new Path();
        float h = w * 0.36f, r = h / 2f;
        p.addRoundRect(new RectF(cx - w / 2, cy, cx + w / 2, cy + h), r, r, Path.Direction.CW);
        Path a = new Path(), b = new Path();
        a.addCircle(cx - w * 0.14f, cy + h * 0.1f, w * 0.23f, Path.Direction.CW);
        b.addCircle(cx + w * 0.17f, cy + h * 0.28f, w * 0.17f, Path.Direction.CW);
        p.op(a, Path.Op.UNION);
        p.op(b, Path.Op.UNION);
        return p;
    }

    private static void sun(Canvas c, float cx, float cy, float r, Paint fill, Paint ray) {
        c.drawCircle(cx, cy, r, fill);
        for (int i = 0; i < 8; i++) {
            double a = Math.PI * i / 4;
            float x0 = cx + (float) Math.cos(a) * r * 1.3f, y0 = cy + (float) Math.sin(a) * r * 1.3f;
            float x1 = cx + (float) Math.cos(a) * r * 1.65f, y1 = cy + (float) Math.sin(a) * r * 1.65f;
            c.drawLine(x0, y0, x1, y1, ray);
        }
    }

    /** Condition icon for a dash condition code, drawn on a transparent square. */
    static Bitmap iconBitmap(ThemeSpec s, int code, int size) {
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float u = size / 186f;
        c.scale(u, u);
        boolean line = "line".equals(s.iconStyle);
        int sunCol = line ? s.accent : 0xFFFFC53D, cloudCol = line ? s.text : 0xFFF2F5FA, shadeCol = line ? s.text : 0xFFC9D2E0,
                rainCol = line ? s.accent : 0xFF55C2FF, boltCol = line ? s.accent : 0xFFFFD84A;
        Paint sunP = new Paint(Paint.ANTI_ALIAS_FLAG), ray = new Paint(Paint.ANTI_ALIAS_FLAG), cl = new Paint(Paint.ANTI_ALIAS_FLAG),
                cl2 = new Paint(Paint.ANTI_ALIAS_FLAG), drop = new Paint(Paint.ANTI_ALIAS_FLAG), bolt = new Paint(Paint.ANTI_ALIAS_FLAG);
        float sw = 7f;
        for (Paint p : new Paint[]{sunP, cl, cl2}) {
            p.setStyle(line ? Paint.Style.STROKE : Paint.Style.FILL);
            p.setStrokeWidth(sw);
            p.setStrokeJoin(Paint.Join.ROUND);
        }
        sunP.setColor(sunCol); cl.setColor(cloudCol); cl2.setColor(shadeCol);
        if (line) cl2.setAlpha(150);
        ray.setColor(sunCol); ray.setStrokeWidth(sw); ray.setStrokeCap(Paint.Cap.ROUND);
        drop.setColor(rainCol); drop.setStrokeWidth(sw); drop.setStrokeCap(Paint.Cap.ROUND);
        bolt.setColor(boltCol); bolt.setStyle(Paint.Style.FILL);
        if (s.glow && line) for (Paint p : new Paint[]{sunP, ray, cl, drop}) p.setShadowLayer(6, 0, 0, p.getColor());
        boolean wet = code == Weather.LIGHT_RAIN || code == Weather.RAIN || code == Weather.THUNDERSTORM || code == Weather.SNOW || code == Weather.FOG;
        float cy = wet ? 44 : 66;
        switch (code) {
            case Weather.CLEAR:
                sun(c, 93, 93, 38, sunP, ray);
                return bmp;
            case Weather.FEW_CLOUDS:
                sun(c, 70, 72, 30, sunP, ray);
                clear(c, cloud(112, 100, 104), line);
                c.drawPath(cloud(112, 100, 104), cl);
                return bmp;
            case Weather.MOSTLY_CLOUDY:
                sun(c, 58, 58, 24, sunP, ray);
                clear(c, cloud(118, 62, 92), line);
                c.drawPath(cloud(118, 62, 92), cl2);
                clear(c, cloud(88, 98, 128), line);
                c.drawPath(cloud(88, 98, 128), cl);
                return bmp;
            case Weather.CLOUDY:
                c.drawPath(cloud(116, 52, 100), cl2);
                clear(c, cloud(86, 92, 136), line);
                c.drawPath(cloud(86, 92, 136), cl);
                return bmp;
            default:
                c.drawPath(cloud(93, cy + 6, 140), cl);
        }
        float top = cy + 78;
        if (code == Weather.LIGHT_RAIN) {
            for (int i = 0; i < 3; i++) c.drawLine(70 + i * 30, top, 62 + i * 30, top + 22, drop);
        } else if (code == Weather.RAIN) {
            for (int i = 0; i < 4; i++) c.drawLine(58 + i * 26, top, 50 + i * 26, top + 22, drop);
            for (int i = 0; i < 3; i++) c.drawLine(66 + i * 26, top + 34, 58 + i * 26, top + 56, drop);
        } else if (code == Weather.THUNDERSTORM) {
            Path z = new Path();
            z.moveTo(102, top - 14); z.lineTo(74, top + 26); z.lineTo(92, top + 26); z.lineTo(80, top + 62);
            z.lineTo(116, top + 14); z.lineTo(98, top + 14); z.lineTo(110, top - 14); z.close();
            c.drawPath(z, bolt);
            c.drawLine(50, top, 44, top + 20, drop);
            c.drawLine(138, top, 132, top + 20, drop);
        } else if (code == Weather.SNOW) {
            Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
            dot.setColor(cloudCol);
            for (int i = 0; i < 4; i++) c.drawCircle(54 + i * 26, top + 8, 6.5f, dot);
            for (int i = 0; i < 3; i++) c.drawCircle(67 + i * 26, top + 38, 6.5f, dot);
        } else if (code == Weather.FOG) {
            Paint fog = new Paint(drop);
            fog.setColor(shadeCol);
            c.drawLine(40, top + 4, 146, top + 4, fog);
            c.drawLine(58, top + 26, 128, top + 26, fog);
            c.drawLine(40, top + 48, 110, top + 48, fog);
        }
        return bmp;
    }

    /** Line style: erase what is behind a cloud so outlines do not cross. */
    private static void clear(Canvas c, Path p, boolean line) {
        if (!line) return;
        Paint e = new Paint(Paint.ANTI_ALIAS_FLAG);
        e.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
        c.drawPath(p, e);
    }

    // ---------------------------------------------------------------- background

    private Bitmap photo(String name) {
        if (name.equals(photoName) && photoBmp != null) return photoBmp;
        byte[] data = store == null ? null : store.readPhoto(name);
        Bitmap b = null;
        if (data != null) {
            try { b = BitmapFactory.decodeByteArray(data, 0, data.length); } catch (RuntimeException | OutOfMemoryError ignored) {}
        }
        photoName = name;
        photoBmp = b;
        return b;
    }

    private static int alpha(int color, int a) { return (color & 0x00FFFFFF) | (a << 24); }

    Bitmap backgroundBitmap(ThemeSpec s) {
        Bitmap bmp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        Bitmap ph = s.hasPhoto() ? photo(s.photo) : null;
        if (ph != null) {
            c.drawBitmap(ph, null, new Rect(0, 0, S, S), p);
            c.drawColor(Color.argb(Math.round(s.dim * 2.55f), 0, 0, 0));
        } else if (ThemeSpec.BG_LINEAR.equals(s.bgMode)) {
            p.setShader(new LinearGradient(0, 0, 0, S, s.bg1, s.bg2, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, S, S, p);
        } else if (ThemeSpec.BG_RADIAL.equals(s.bgMode)) {
            p.setShader(new RadialGradient(C, C, 250, s.bg1, s.bg2, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, S, S, p);
        } else {
            c.drawColor(s.bg1);
        }
        p.setShader(null);
        decoration(c, s);
        if (ThemeSpec.SPEEDOMETER.equals(s.kind)) {
            if (s.shows(ThemeSpec.UNIT) && !s.unit.isEmpty()) {
                ThemeSpec.Elem e = s.el(ThemeSpec.UNIT);
                Bitmap t = textBitmap(s, s.unit, e.size, s.text);
                c.drawBitmap(t, e.x - t.getWidth() / 2f, e.y - t.getHeight() / 2f, null);
                t.recycle();
            }
            if (s.shows(ThemeSpec.ODOMETER)) {      // a quiet plate behind the odometer digits
                ThemeSpec.Elem e = s.el(ThemeSpec.ODOMETER);
                int[] cell = cell(s, ThemePackage.SET_ODO);
                float w = cell[0] * ThemePackage.ODOMETER_DIGITS / 2f + 10, h = cell[1] / 2f + 7;
                Paint plate = new Paint(Paint.ANTI_ALIAS_FLAG);
                plate.setColor(alpha(s.text, 26));
                c.drawRoundRect(new RectF(e.x - w, e.y - h, e.x + w, e.y + h), 8, 8, plate);
                plate.setStyle(Paint.Style.STROKE);
                plate.setStrokeWidth(1.5f);
                plate.setColor(alpha(s.text, 90));
                c.drawRoundRect(new RectF(e.x - w, e.y - h, e.x + w, e.y + h), 8, 8, plate);
            }
        }
        return bmp;
    }

    private void decoration(Canvas c, ThemeSpec s) {
        // the dash's speed bar runs along the edge: decoration moves inside it
        boolean inner = ThemeSpec.SPEEDOMETER.equals(s.kind) && s.shows(ThemeSpec.BAR);
        float outer = inner ? 184 : 228;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        switch (s.deco) {
            case "ring":
                p.setColor(inner ? alpha(s.text, 110) : s.accent);
                p.setStrokeWidth(inner ? 2 : 4);
                c.drawCircle(C, C, outer, p);
                if (!inner) {
                    p.setColor(alpha(s.text, 50));
                    p.setStrokeWidth(1.5f);
                    c.drawCircle(C, C, outer - 12, p);
                }
                break;
            case "ticks": case "dial":
                for (int i = 0; i < 60; i++) {
                    boolean major = i % 5 == 0;
                    double a = Math.PI * 2 * i / 60;
                    float r0 = outer - (major ? 18 : 9), sin = (float) Math.sin(a), cos = (float) Math.cos(a);
                    p.setColor(major ? s.accent : alpha(s.text, 150));
                    p.setStrokeWidth(major ? 4 : 2);
                    c.drawLine(C + sin * r0, C - cos * r0, C + sin * outer, C - cos * outer, p);
                }
                if ("dial".equals(s.deco) && ThemeSpec.CLOCK.equals(s.kind) && s.analog) {
                    Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
                    t.setTypeface(typeface(s.font));
                    t.setColor(s.text);
                    t.setTextSize(34);
                    t.setTextAlign(Paint.Align.CENTER);
                    Paint.FontMetrics fm = t.getFontMetrics();
                    for (int h = 1; h <= 12; h++) {
                        double a = Math.PI * 2 * h / 12;
                        float r = outer - 46;
                        c.drawText(String.valueOf(h), C + (float) Math.sin(a) * r, C - (float) Math.cos(a) * r - (fm.ascent + fm.descent) / 2f, t);
                    }
                }
                break;
            case "arcs": {
                RectF o = new RectF(C - outer, C - outer, C + outer, C + outer);
                p.setColor(alpha(s.accent, 70));
                p.setStrokeWidth(2);
                c.drawCircle(C, C, outer, p);
                p.setColor(s.accent);
                p.setStrokeWidth(inner ? 4 : 7);
                if (s.glow) p.setShadowLayer(10, 0, 0, s.accent);
                c.drawArc(o, 200, 100, false, p);
                c.drawArc(o, 20, 100, false, p);
                break;
            }
            default:
        }
    }

    @Override
    public byte[] background(ThemeSpec s) {
        Bitmap b = backgroundBitmap(s);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 90, o);
        b.recycle();
        return o.toByteArray();
    }

    // ---------------------------------------------------------------- preview

    /** Draw glyph bitmaps side by side, the row centred on (cx, cy). Recycles them. */
    private static void rowCentred(Canvas c, float cx, float cy, Bitmap... bs) {
        float w = 0;
        for (Bitmap b : bs) w += b.getWidth();
        float x = cx - w / 2f;
        for (Bitmap b : bs) {
            c.drawBitmap(b, x, cy - b.getHeight() / 2f, null);
            x += b.getWidth();
            b.recycle();
        }
    }

    /** The face as the dash should show it: 480x480, square (the caller shows it round). */
    Bitmap preview(ThemeSpec in, Sample v) {
        ThemeSpec s = in.copy().normalize();
        Bitmap bmp = backgroundBitmap(s);
        Canvas c = new Canvas(bmp);
        switch (s.kind) {
            case ThemeSpec.SPEEDOMETER: {
                if (s.shows(ThemeSpec.BAR)) speedBar(c, s, v.speed);
                String sp = String.valueOf(Math.max(0, Math.min(999, v.speed)));
                Bitmap[] ds = new Bitmap[sp.length()];
                for (int i = 0; i < ds.length; i++) ds[i] = glyphBitmap(s, ThemePackage.SET_SPEED, sp.charAt(i) - '0');
                rowCentred(c, C, C, ds);
                if (s.shows(ThemeSpec.ODOMETER)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.ODOMETER);
                    int[] cell = cell(s, ThemePackage.SET_ODO);
                    int left = e.x - ThemePackage.ODOMETER_DIGITS * cell[0] / 2;
                    for (int i = 0; i < ThemePackage.ODOMETER_DIGITS; i++) {
                        Bitmap g = glyphBitmap(s, ThemePackage.SET_ODO, v.odometer.charAt(i) - '0');
                        c.drawBitmap(g, left + i * cell[0], e.y - cell[1] / 2, null);
                        g.recycle();
                    }
                }
                break;
            }
            case ThemeSpec.WEATHER: {
                Bitmap ic = iconBitmap(s, v.cond, ICON);
                c.drawBitmap(ic, C - ICON / 2f, C - ICON / 2f, null);
                ic.recycle();
                if (s.shows(ThemeSpec.TEMP)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.TEMP);
                    Bitmap[] ds = new Bitmap[v.temp.length() + 1];
                    for (int i = 0; i < v.temp.length(); i++) ds[i] = glyphBitmap(s, ThemePackage.SET_TEMP, v.temp.charAt(i) - '0');
                    ds[ds.length - 1] = glyphBitmap(s, ThemePackage.SET_TEMP, 10);
                    rowCentred(c, e.x, e.y, ds);
                }
                if (s.shows(ThemeSpec.CONDITION)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.CONDITION);
                    rowCentred(c, e.x, e.y, glyphBitmap(s, ThemePackage.SET_CONDITION, v.cond));
                }
                if (s.shows(ThemeSpec.PLACE)) {         // drawn by the dash in its own font: approximation
                    ThemeSpec.Elem e = s.el(ThemeSpec.PLACE);
                    Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                    p.setColor(s.text);
                    p.setTextSize(24);
                    p.setTextAlign(Paint.Align.CENTER);
                    c.drawText(v.place, e.x, e.y + 8, p);
                }
                if (s.shows(ThemeSpec.FORECAST)) forecast(c, s);
                break;
            }
            default: {
                if (s.analog) hands(c, s, v);
                else rowCentred(c, C, C,
                        glyphBitmap(s, ThemePackage.SET_CLOCK, v.hour / 10), glyphBitmap(s, ThemePackage.SET_CLOCK, v.hour % 10),
                        glyphBitmap(s, ThemePackage.SET_CLOCK, 10),
                        glyphBitmap(s, ThemePackage.SET_CLOCK, v.minute / 10), glyphBitmap(s, ThemePackage.SET_CLOCK, v.minute % 10));
                if (s.shows(ThemeSpec.DATE)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.DATE);
                    Bitmap gap = Bitmap.createBitmap(Math.max(2, e.size / 3), e.size, Bitmap.Config.ARGB_8888);
                    rowCentred(c, e.x, e.y, glyphBitmap(s, ThemePackage.SET_DATE, v.day / 10), glyphBitmap(s, ThemePackage.SET_DATE, v.day % 10), gap,
                            glyphBitmap(s, ThemePackage.SET_MONTH, v.month));
                }
                if (s.shows(ThemeSpec.WEEKDAY)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.WEEKDAY);
                    rowCentred(c, e.x, e.y, glyphBitmap(s, ThemePackage.SET_WEEKDAY, v.weekday));
                }
            }
        }
        return bmp;
    }

    /** The dash's own speed bar, approximately: a 270 degree arc around the edge in one of six styles. */
    private static void speedBar(Canvas c, ThemeSpec s, int speed) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        float[] width = {0, 30, 26, 24, 22, 14, 3};
        float w = width[s.barType], r = 232 - w / 2f;
        RectF o = new RectF(C - r, C - r, C + r, C + r);
        p.setStrokeWidth(w);
        float filled = 270f * Math.min(1f, speed / 140f);
        if (s.barType <= 3) {
            int n = s.barType == 1 ? 18 : s.barType == 2 ? 34 : 90;
            float step = 270f / n, seg = step * (s.barType == 3 ? 0.45f : 0.72f);
            for (int i = 0; i < n; i++) {
                p.setColor(i * step < filled ? s.accent : alpha(s.accent, 60));
                c.drawArc(o, 135 + i * step + (step - seg) / 2f, seg, false, p);
            }
        } else {
            if (s.barType == 4) p.setStrokeCap(Paint.Cap.ROUND);
            p.setColor(alpha(s.accent, 60));
            c.drawArc(o, 135, 270, false, p);
            p.setColor(s.accent);
            c.drawArc(o, 135, filled, false, p);
        }
    }

    /** The dash's own analog hands, approximately. */
    private static void hands(Canvas c, ThemeSpec s, Sample v) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStrokeCap(s.handType % 2 == 1 ? Paint.Cap.ROUND : Paint.Cap.BUTT);
        float[][] hw = {{0, 0}, {12, 8}, {12, 8}, {8, 5}, {8, 5}, {16, 10}, {5, 3}};
        double ha = Math.PI * 2 * ((v.hour % 12) + v.minute / 60.0) / 12, ma = Math.PI * 2 * v.minute / 60.0, sa = Math.PI * 2 * 0.58;
        p.setColor(s.digitColor);
        p.setStrokeWidth(hw[s.handType][0]);
        c.drawLine(C, C, C + (float) Math.sin(ha) * 105, C - (float) Math.cos(ha) * 105, p);
        p.setColor(s.text);
        p.setStrokeWidth(hw[s.handType][1]);
        c.drawLine(C, C, C + (float) Math.sin(ma) * 160, C - (float) Math.cos(ma) * 160, p);
        p.setColor(s.accent);
        p.setStrokeWidth(3);
        c.drawLine(C - (float) Math.sin(sa) * 30, C + (float) Math.cos(sa) * 30, C + (float) Math.sin(sa) * 172, C - (float) Math.cos(sa) * 172, p);
        c.drawCircle(C, C, 9, p);
    }

    /** The dash's own forecast row, approximately: three small icons with temperatures. */
    private static void forecast(Canvas c, ThemeSpec s) {
        ThemeSpec.Elem e = s.el(ThemeSpec.FORECAST);
        ThemeSpec mono = s.copy();
        mono.iconStyle = "line";
        mono.accent = s.text;
        mono.glow = false;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(s.text);
        p.setTextSize(20);
        p.setTextAlign(Paint.Align.CENTER);
        int[] conds = {Weather.FEW_CLOUDS, Weather.CLOUDY, Weather.LIGHT_RAIN};
        String[] temps = fahrenheit ? new String[]{"72\u00B0", "68\u00B0", "64\u00B0"} : new String[]{"22\u00B0", "20\u00B0", "18\u00B0"};
        for (int i = 0; i < 3; i++) {
            float x = e.x + (i - 1) * 72;
            Bitmap ic = iconBitmap(mono, conds[i], 52);
            c.drawBitmap(ic, x - 26, e.y - 44, null);
            ic.recycle();
            c.drawText(temps[i], x + 3, e.y + 36, p);
        }
    }

    // ---------------------------------------------------------------- other pictures

    /** Brand-coloured placeholder for a face that was not chosen yet. */
    static Bitmap placeholder(String label) {
        Bitmap bmp = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new RadialGradient(C, C, 250, 0xFF1C2A41, 0xFF0A111E, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, S, S, p);
        p.setShader(null);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(3);
        p.setColor(0x66F2A541);
        c.drawCircle(C, C, 226, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFF8C9BB6);
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(34);
        c.drawText(label, C, C + 12, p);
        return bmp;
    }
}
