package dev.hodegos;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import dev.hodegos.nav.ArrowArt;
import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import java.io.ByteArrayOutputStream;
import java.util.function.IntSupplier;

/**
 * Draws the images the dash's navigation screen shows, in the sizes and formats the dash accepts:
 * next turn 265x265 PNG (RGBA), road name PNG (RGBA, transparent; current road 251x77, next road 265x92),
 * overall status 480x480 JPEG.
 * The turn picture is the navigation app's arrow, scaled and, when it is a shape on a transparent ground, tinted;
 * without one it is an arrow drawn here. The road names and the overall status are always drawn here.
 */
final class NavRenderer implements NavController.Renderer {
    static final int TURN = 265, SCREEN = 480;
    static final int ROAD_COLOR = 0xFF1E88E5;
    /** The road not taken and the roundabout ring in the manoeuvre arrows. */
    static final int ARROW_PALE = 0xFFAAB6C2;
    static final int LEFT = 1, RIGHT = 2;
    static final int STRAIGHT = 0;

    private final IntSupplier battery;

    NavRenderer(IntSupplier battery) { this.battery = battery; }

    private static byte[] png(Bitmap b) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, o);
        b.recycle();
        return o.toByteArray();
    }

    /**
     * The source's manoeuvre bitmap scaled and centred on a transparent square. Without one: a plain straight arrow.
     */
    @Override
    public byte[] turnImage(NavState s) {
        Bitmap src = null;
        if (s.maneuverPng != null) {
            try { src = BitmapFactory.decodeByteArray(s.maneuverPng, 0, s.maneuverPng.length); } catch (RuntimeException ignored) {}
        }
        if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
            // no picture from the source
            if (s.maneuver != 0) return png(maneuverArrow(s.maneuver, s.roundaboutExit));     // it names the manoeuvre: drawn here
            return png(arrow(STRAIGHT));
        }
        Bitmap b = Bitmap.createBitmap(TURN, TURN, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        float box = 190f;
        float k = Math.min(box / src.getWidth(), box / src.getHeight());
        float w = src.getWidth() * k, h = src.getHeight() * k;
        RectF dst = new RectF((TURN - w) / 2f, (TURN - h) / 2f, (TURN + w) / 2f, (TURN + h) / 2f);
        // A light disc with a blue arrow. The source arrow's colour is
        // unknown (Google Maps draws white for its dark notification), so when the bitmap is an alpha shape
        // it is tinted; an opaque bitmap is drawn as it is.
        Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        disc.setColor(0xFFDCDCDC);
        c.drawCircle(TURN / 2f, TURN / 2f, TURN / 2f, disc);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        boolean alphaShape = src.hasAlpha() && android.graphics.Color.alpha(src.getPixel(0, 0)) < 32;
        if (alphaShape) p.setColorFilter(new android.graphics.PorterDuffColorFilter(0xFF1E88E5, android.graphics.PorterDuff.Mode.SRC_IN));
        c.drawBitmap(src, null, dst, p);
        src.recycle();
        return png(b);
    }

    /**
     * The arrow for a manoeuvre a source names (dev.hodegos.route.Maneuver type, roundabout exit): the
     * shape from {@link ArrowArt} in the look of the Google Maps path above, a light disc with the arrow in
     * blue, thick lines with round ends; the road not taken and the roundabout's ring are paler.
     */
    static Bitmap maneuverArrow(int maneuver, int roundaboutExit) {
        ArrowArt.Art art = ArrowArt.of(maneuver, roundaboutExit);
        Bitmap b = Bitmap.createBitmap(TURN, TURN, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        disc.setColor(0xFFDCDCDC);
        c.drawCircle(TURN / 2f, TURN / 2f, TURN / 2f, disc);

        Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        line.setColor(ARROW_PALE);
        line.setStrokeWidth(ArrowArt.FAINT_STROKE);
        if (art.ring != null) c.drawCircle(art.ring[0], art.ring[1], art.ring[2], line);
        for (float[] l : art.faint) c.drawPath(path(l, false), line);
        line.setColor(ROAD_COLOR);
        line.setStrokeWidth(ArrowArt.STROKE);
        for (float[] l : art.main) c.drawPath(path(l, false), line);
        // filled shapes get a thin outline too, so their corners are as round as the lines' ends
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL_AND_STROKE);
        fill.setStrokeJoin(Paint.Join.ROUND);
        fill.setStrokeWidth(8);
        fill.setColor(ROAD_COLOR);
        for (float[] l : art.fills) c.drawPath(path(l, true), fill);
        if (art.label != null) {
            TextPaint t = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            t.setColor(ROAD_COLOR);
            t.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            t.setTextSize(40);
            t.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = t.getFontMetrics();
            c.drawText(art.label, art.labelX, art.labelY - (fm.ascent + fm.descent) / 2f, t);
        }
        return b;
    }

    private static Path path(float[] xy, boolean closed) {
        Path p = new Path();
        for (int i = 0; i + 1 < xy.length; i += 2) {
            if (i == 0) p.moveTo(xy[i], xy[i + 1]); else p.lineTo(xy[i], xy[i + 1]);
        }
        if (closed) p.close();
        return p;
    }

    /** A plain arrow on a transparent 265x265 square: straight up, or a 90-degree turn for LEFT and RIGHT. */
    static Bitmap arrow(int kind) {
        Bitmap b = Bitmap.createBitmap(TURN, TURN, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Path p = new Path();
        p.moveTo(132.5f, 38); p.lineTo(196, 116); p.lineTo(154, 116); p.lineTo(154, 228);
        p.lineTo(111, 228); p.lineTo(111, 116); p.lineTo(69, 116); p.close();
        if (kind != STRAIGHT) {
            // a 90-degree turn: drawn as a right turn, mirrored for left
            p.reset();
            p.moveTo(84, 228); p.lineTo(84, 102); p.lineTo(160, 102); p.lineTo(160, 62); p.lineTo(232, 123.5f);
            p.lineTo(160, 185); p.lineTo(160, 145); p.lineTo(127, 145); p.lineTo(127, 228); p.close();
            if (kind == LEFT) c.scale(-1, 1, TURN / 2f, TURN / 2f);
        }
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFF4FC3F7);
        c.drawPath(p, fill);
        Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeWidth(7);
        edge.setStrokeJoin(Paint.Join.ROUND);
        edge.setColor(0xFF1565C0);
        c.drawPath(p, edge);
        return b;
    }

    static byte[] arrowPng(int kind) { return png(arrow(kind)); }

    /**
     * Road name: one line, shrunk to fit, else two lines and then ellipsized, on a transparent strip of the given size
     * (251x77 for the current road, 265x92 for the next one; the text is as much smaller as the strip is lower).
     */
    @Override
    public byte[] roadImage(String text, int width, int height) {
        final int ROAD_W = Math.max(1, width), ROAD_H = Math.max(1, height);
        Bitmap b = Bitmap.createBitmap(ROAD_W, ROAD_H, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG | Paint.SUBPIXEL_TEXT_FLAG);
        p.setColor(ROAD_COLOR);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        float pad = 12, avail = ROAD_W - 2 * pad;
        String t = text == null ? "" : text.replace('\n', ' ').trim();
        float size = Math.round(34f * ROAD_H / NavController.NEXT_ROAD_H);
        p.setTextSize(size);
        // a text that does not fit gets smaller letters, then its street-sign short form ("N Sample Blvd"),
        // then goes without what can be spared ("Exit 10" without the destination), then takes two lines, and only then is cut
        final float full = size;
        String[] forms = dev.hodegos.route.RoadText.variants(t);
        for (int i = 0; i < forms.length; i++) {
            t = forms[i];
            size = full;
            p.setTextSize(size);
            while (size > 20 && p.measureText(t) > avail) { size -= 2; p.setTextSize(size); }
            if (p.measureText(t) <= avail) break;
        }
        Paint.FontMetrics fm = p.getFontMetrics();
        if (p.measureText(t) > avail) {
            String[] two;
            size = Math.max(20, Math.round(26f * ROAD_H / NavController.NEXT_ROAD_H));
            do {
                p.setTextSize(size);
                two = dev.hodegos.nav.NavText.twoLines(dev.hodegos.route.RoadText.abbreviate(forms[0]), avail, p::measureText);
            } while (p.measureText(two[1]) > avail && --size >= 20);
            fm = p.getFontMetrics();
            c.drawText(two[0], pad, ROAD_H / 2f - fm.descent, p);
            c.drawText(TextUtils.ellipsize(two[1], p, avail, TextUtils.TruncateAt.END).toString(), pad, ROAD_H / 2f - fm.ascent, p);
            return png(b);
        }
        c.drawText(t, pad, ROAD_H / 2f - (fm.ascent + fm.descent) / 2f, p);
        return png(b);
    }

    /** Overall status: light disc on black with ETA, remaining time, remaining distance and phone battery. */
    @Override
    public byte[] overallImage(NavState s) {
        Bitmap b = Bitmap.createBitmap(SCREEN, SCREEN, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFEEF2F0);
        c.drawCircle(SCREEN / 2f, SCREEN / 2f, SCREEN / 2f, p);

        TextPaint title = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        title.setColor(0xFF8A8F8D);
        title.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        title.setTextSize(32);
        title.setTextAlign(Paint.Align.CENTER);
        c.drawText("Destination", SCREEN / 2f, 92, title);

        TextPaint label = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        label.setColor(0xFFA4A9A7);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setTextSize(22);
        label.setTextAlign(Paint.Align.RIGHT);
        TextPaint value = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        value.setColor(0xFF263238);
        value.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        value.setTextAlign(Paint.Align.LEFT);

        int batt = 255;
        try { batt = battery.getAsInt(); } catch (RuntimeException ignored) {}
        String[][] rows = {
                {"ETA", s.eta},
                {"Estimated Time", s.remainingTime},
                {"Distance", s.remainingDistance},
                {"Phone Battery", batt >= 0 && batt <= 100 ? batt + "%" : null}};
        float y = 152;
        for (String[] r : rows) {
            c.drawText(r[0], 230, y, label);
            String v = r[1] == null || r[1].isEmpty() ? "\u2013" : r[1];
            // keep the value inside the disc at this height
            float dy = Math.abs(y - 8 - SCREEN / 2f);
            float right = SCREEN / 2f + (float) Math.sqrt(Math.max(0, 240f * 240f - dy * dy)) - 14;
            float avail = right - 250;
            float size = 25;
            value.setTextSize(size);
            while (size > 16 && value.measureText(v) > avail) { size -= 1; value.setTextSize(size); }
            if (value.measureText(v) > avail) v = TextUtils.ellipsize(v, value, avail, TextUtils.TruncateAt.END).toString();
            c.drawText(v, 250, y, value);
            y += 50;
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 88, o);
        b.recycle();
        return o.toByteArray();
    }

    /**
     * The route on the dash's round screen, north up: the whole of it with its start and its end, or the part
     * near the rider. Only the route is drawn (no other roads); the dash puts the rider's mark on it.
     */
    @Override
    public byte[] mapImage(dev.hodegos.nav.MapView v, boolean whole) {
        Bitmap b = Bitmap.createBitmap(SCREEN, SCREEN, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(0xFFEEF2F0);
        c.drawCircle(SCREEN / 2f, SCREEN / 2f, SCREEN / 2f, p);
        Path line = new Path();
        boolean pen = false;
        float lastX = 0, lastY = 0;
        int n = v.lat.length;
        for (int i = 0; i < n; i++) {
            float x = (float) v.x(v.lat[i], v.lon[i]), y = (float) v.y(v.lat[i], v.lon[i]);
            // far outside the picture: the line is cut there (a float cannot hold a place a continent away)
            boolean far = Math.abs(x) > 20_000 || Math.abs(y) > 20_000;
            if (far) { pen = false; continue; }
            if (!pen) { line.moveTo(x, y); pen = true; }
            else if (Math.abs(x - lastX) + Math.abs(y - lastY) >= 1 || i == n - 1) line.lineTo(x, y);
            else continue;
            lastX = x;
            lastY = y;
        }
        Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        edge.setStyle(Paint.Style.STROKE);
        edge.setStrokeJoin(Paint.Join.ROUND);
        edge.setStrokeCap(Paint.Cap.ROUND);
        edge.setColor(0xFF1B4F9C);
        edge.setStrokeWidth(whole ? 9 : 16);
        c.drawPath(line, edge);
        edge.setColor(0xFF3D8BFD);
        edge.setStrokeWidth(whole ? 5 : 11);
        c.drawPath(line, edge);
        float ex = (float) v.x(v.lat[n - 1], v.lon[n - 1]), ey = (float) v.y(v.lat[n - 1], v.lon[n - 1]);
        p.setColor(0xFFD32F2F);
        c.drawCircle(ex, ey, whole ? 11 : 14, p);
        p.setColor(Color.WHITE);
        c.drawCircle(ex, ey, whole ? 4.5f : 6, p);
        if (whole) {
            float sx = (float) v.x(v.lat[0], v.lon[0]), sy = (float) v.y(v.lat[0], v.lon[0]);
            p.setColor(0xFF263238);
            c.drawCircle(sx, sy, 8, p);
            p.setColor(Color.WHITE);
            c.drawCircle(sx, sy, 3.5f, p);
        }
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, 88, o);
        b.recycle();
        return o.toByteArray();
    }
}
