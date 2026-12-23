package dev.hodegos;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import dev.hodegos.geo.Mercator;
import dev.hodegos.geo.RouteLine;
import dev.hodegos.geo.Tiles;
import java.util.HashSet;
import java.util.Set;

/**
 * A small map of our own (no map library): tiles drawn on the phone by {@link TileStore} under two marks, a pin where
 * the scooter is parked and a dot where the phone is, each with a circle for how sure the position is, and
 * a scale. Drag to move, pinch or double-tap to zoom. The arithmetic is in geo/Mercator (self-tested).
 *
 * Without tiles (no offline map there, or a view too wide) it is still a map of sorts: a plain background with the pin,
 * the dot and the scale, north up, so distance and direction can be read off.
 *
 * The credit the map data asks for is not drawn here: the screen puts it over the map as a real
 * text view, so it can be tapped and a screen reader finds it.
 */
final class MapView extends View {
    private static final double FIT_MAX_ZOOM = 17, ONE_MARK_ZOOM = 16.5;
    /** The longest the scale gets. */
    private static final int SCALE_DP = 110;

    private final TileStore store;
    /** A tile is drawn this many pixels wide at a whole zoom step: larger than its 256 on a dense screen, so the street names stay readable. */
    private final float tilePx;
    private final float dp;
    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG),
            stroke = new Paint(Paint.ANTI_ALIAS_FLAG), text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect src = new Rect();
    private final RectF dst = new RectF();
    private final Path pinPath = new Path();
    private final ScaleGestureDetector pinch;
    private final GestureDetector gestures;

    /** Middle of the view in world coordinates (0..1), and the zoom (fractions allowed). */
    private double cx = 0.5, cy = 0.5, zoom = 3;
    private boolean hasPin, hasDot, moved, fitWhenSized, miles;
    private double pinLat, pinLon, dotLat, dotLon;
    private float pinAcc, dotAcc;
    private Runnable onMoved;
    /** A route to draw under the marks, or null; the arrays it was made from, to tell a new route from the same one. */
    private RouteLine routeLine;
    private double[] routeLat, routeLon;
    /** The tiles asked for at the last draw: the list for the store is made again only when the view shows other tiles. */
    private int wantedZ = -1, wantedX0, wantedX1, wantedY0, wantedY1;
    private final RectF pinOval = new RectF();
    /** The straight line between pin and dot (Find my scooter); off where a route is drawn instead. */
    private boolean link = true;
    /** Keep the dot in the middle at the zoom the user left it (while riding), instead of fitting the marks. */
    private boolean follow;
    private LongPress onLongPress;
    /** The label of the map data's credit, laid over the bottom end of the map; null = none. */
    private android.view.ViewGroup credit;
    private final Path routePath = new Path();
    private final RouteLine.Sink routeSink = new RouteLine.Sink() {
        @Override public void moveTo(float x, float y) { routePath.moveTo(x, y); }
        @Override public void lineTo(float x, float y) { routePath.lineTo(x, y); }
    };

    /** A long press on the map: the place under the finger. */
    interface LongPress { void at(double lat, double lon); }

    MapView(Context c, TileStore store) {
        super(c);
        this.store = store;
        dp = c.getResources().getDisplayMetrics().density;
        tilePx = 256 * Math.max(1f, Math.min(2.5f, dp * 0.75f));
        stroke.setStyle(Paint.Style.STROKE);
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        text.setTextSize(13 * c.getResources().getDisplayMetrics().scaledDensity);
        pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                zoomAt(Math.log(d.getScaleFactor()) / Math.log(2), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (pinch.isInProgress()) return false;
                double world = worldPx();
                cx += dx / world;
                cy += dy / world;
                userMoved();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                if (onLongPress == null || pinch.isInProgress() || getWidth() == 0) return;
                double world = worldPx(), x = cx + (e.getX() - getWidth() / 2.0) / world, y = cy + (e.getY() - getHeight() / 2.0) / world;
                if (y < 0 || y > 1) return;
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                onLongPress.at(Mercator.lat(y), Mercator.lon(x - Math.floor(x)));
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                zoomAt(1, e.getX(), e.getY());
                return true;
            }
        });
        setFocusable(true);
    }

    /** Called (UI thread) the first time the user moves or zooms the map: the screen then offers to centre it again. */
    void setOnMoved(Runnable r) { onMoved = r; }

    /** The user has moved or zoomed the map since the last {@link #fit}. */
    boolean moved() { return moved; }

    void setOnLongPress(LongPress l) { onLongPress = l; }

    /** The credit the screen puts over the map ({@link Ui#mapCredit}), a child of the same frame: the scale keeps clear of it. */
    void setCredit(android.view.ViewGroup c) { credit = c; }

    /** How far the scale is raised: at a large font size the credit is as wide as the map and would cover it. */
    private float creditHeight() {
        View label = credit == null ? null : credit.getChildAt(0);
        if (label == null || credit.getLeft() + label.getLeft() - getLeft() > (12 + SCALE_DP + 6) * dp) return 0;
        return label.getHeight();
    }

    void setLink(boolean on) { if (link != on) { link = on; invalidate(); } }

    /** The route to draw; null or fewer than two points = none. The arrays are not copied and must not change afterwards. */
    void setRoute(double[] lat, double[] lon) {
        boolean has = lat != null && lon != null && lat.length == lon.length && lat.length >= 2;
        if (!has && routeLat == null) return;
        if (has && lat == routeLat && lon == routeLon) return;
        routeLat = has ? lat : null;
        routeLon = has ? lon : null;
        routeLine = has ? new RouteLine(lat, lon) : null;      // the Mercator arithmetic once, not at every frame
        changed();
    }

    boolean hasRoute() { return routeLat != null; }

    /** While on, the view stays centred on the dot (until the user moves the map; {@link #fit} takes it up again). */
    void setFollow(boolean on) { if (follow != on) { follow = on; changed(); } }

    /** Show this place at this zoom (no marks needed): where the map starts before anything is known. */
    void center(double lat, double lon, double z) {
        cx = Mercator.x(lon);
        cy = Mercator.y(lat);
        zoom = z;
        moved = true;               // a later mark does not pull the view away
        fitWhenSized = false;
        clamp();
        invalidate();
    }

    void setMiles(boolean m) { if (miles != m) { miles = m; invalidate(); } }

    /** Where the scooter is parked; accuracy in metres, 0 = unknown. */
    void setPin(double lat, double lon, float accuracy) { hasPin = true; pinLat = lat; pinLon = lon; pinAcc = accuracy; changed(); }

    void clearPin() { if (hasPin) { hasPin = false; changed(); } }

    /** Where the phone is. */
    void setDot(double lat, double lon, float accuracy) { hasDot = true; dotLat = lat; dotLon = lon; dotAcc = accuracy; changed(); }

    void clearDot() { if (hasDot) { hasDot = false; changed(); } }

    boolean hasMarks() { return hasPin || hasDot || routeLat != null; }

    /** A mark changed: follow it, unless the user has taken the map into their own hands. */
    private void changed() {
        if (!moved) fit(); else invalidate();
    }

    /** Show both marks (or the one there is), as large as they fit. Also ends "the user moved the map". */
    void fit() {
        moved = false;
        if (getWidth() == 0 || getHeight() == 0) { fitWhenSized = true; return; }
        fitWhenSized = false;
        if (follow && hasDot) {
            cx = Mercator.x(dotLon);
            cy = Mercator.y(dotLat);
            if (zoom < 14) zoom = ONE_MARK_ZOOM;
        } else if (routeLat != null) {
            // the whole route, with the marks: the box around all of them, the short way round the date line
            double x0 = routeLine.firstX(), minX = routeLine.minX, maxX = routeLine.maxX, minY = routeLine.minY, maxY = routeLine.maxY;
            for (int m = 0; m < 2; m++) {
                if (m == 0 ? !hasPin : !hasDot) continue;
                double x = Mercator.x(m == 0 ? pinLon : dotLon), y = Mercator.y(m == 0 ? pinLat : dotLat);
                if (x - x0 > 0.5) x -= 1; else if (x0 - x > 0.5) x += 1;
                minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y);
            }
            cx = (minX + maxX) / 2;
            cy = (minY + maxY) / 2;
            zoom = Mercator.fitZoom(minX, minY, maxX, maxY, getWidth(), getHeight(), (int) (40 * dp), tilePx, Tiles.MIN_ZOOM, FIT_MAX_ZOOM);
        } else if (hasPin && hasDot) {
            double x1 = Mercator.x(pinLon), y1 = Mercator.y(pinLat), x2 = Mercator.x(dotLon), y2 = Mercator.y(dotLat);
            // the short way round when the two are on either side of the date line
            if (x2 - x1 > 0.5) x2 -= 1; else if (x1 - x2 > 0.5) x2 += 1;
            cx = (x1 + x2) / 2;
            cy = (y1 + y2) / 2;
            zoom = Mercator.fitZoom(x1, y1, x2, y2, getWidth(), getHeight(), (int) (56 * dp), tilePx, Tiles.MIN_ZOOM, FIT_MAX_ZOOM);
        } else if (hasPin || hasDot) {
            cx = Mercator.x(hasPin ? pinLon : dotLon);
            cy = Mercator.y(hasPin ? pinLat : dotLat);
            zoom = ONE_MARK_ZOOM;
        }
        clamp();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (fitWhenSized || !moved) fit();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) return;
        store.lookAgain();
        invalidate();
    }

    private double worldPx() { return tilePx * Math.pow(2, zoom); }

    private void clamp() {
        zoom = Math.max(Tiles.MIN_ZOOM, Math.min(Tiles.MAX_ZOOM + 1, zoom));       // one step past the last tiles, enlarged
        cx = cx - Math.floor(cx);
        cy = Math.max(0, Math.min(1, cy));
    }

    private void userMoved() {
        clamp();
        if (!moved) {
            moved = true;
            if (onMoved != null) onMoved.run();
        }
        invalidate();
    }

    /** Zoom by dz steps, keeping what is under (fx, fy) where it is. */
    private void zoomAt(double dz, float fx, float fy) {
        double before = worldPx(), ox = fx - getWidth() / 2.0, oy = fy - getHeight() / 2.0;
        double wx = cx + ox / before, wy = cy + oy / before;
        zoom = Math.max(Tiles.MIN_ZOOM, Math.min(Tiles.MAX_ZOOM + 1, zoom + dz));
        double after = worldPx();
        cx = wx - ox / after;
        cy = wy - oy / after;
        userMoved();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        // the map sits in a scrolling page: while a finger is on it, the gesture is the map's
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        pinch.onTouchEvent(e);
        gestures.onTouchEvent(e);
        return true;
    }

    private float screenX(double lon) {
        double d = Mercator.x(lon) - cx;
        d -= Math.rint(d);                  // the copy of the world nearest to the middle of the view
        return (float) (getWidth() / 2.0 + d * worldPx());
    }

    private float screenY(double lat) { return (float) (getHeight() / 2.0 + (Mercator.y(lat) - cy) * worldPx()); }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        c.drawColor(0xFF182437);
        boolean anyTile = drawTiles(c, w, h);
        double lat = Mercator.lat(cy), mpp = Mercator.metersPerPixel(lat, zoom, tilePx);
        if (hasDot) accuracy(c, dotLat, dotLon, dotAcc, mpp, 0xFF3B8DFF);
        if (hasPin) accuracy(c, pinLat, pinLon, pinAcc, mpp, 0xFFF2A541);
        if (routeLat != null) route(c, w, h);
        if (link && hasPin && hasDot) {     // a thin line between the two: the direction to walk, also without a map under it
            stroke.setColor(0x99BAC4D5);
            stroke.setStrokeWidth(2 * dp);
            c.drawLine(screenX(dotLon), screenY(dotLat), screenX(pinLon), screenY(pinLat), stroke);
        }
        if (hasDot) dot(c, screenX(dotLon), screenY(dotLat));
        if (hasPin) pin(c, screenX(pinLon), screenY(pinLat));
        scale(c, h, mpp, false);
        if (!anyTile) {
            text.setColor(0xFFBAC4D5);
            text.setTextAlign(Paint.Align.CENTER);
            c.drawText(store.failing() ? store.note() : "Drawing the map\u2026", w / 2f, 22 * dp, text);
            text.setTextAlign(Paint.Align.LEFT);
            // north is up, map or not
            c.drawText("N \u2191", 12 * dp, 22 * dp, text);
        }
    }

    /** Draws what there is and asks the store for what is missing. False when not one tile could be drawn. */
    private boolean drawTiles(Canvas c, int w, int h) {
        int z = (int) Math.max(Tiles.MIN_ZOOM, Math.min(Tiles.MAX_ZOOM, Math.round(zoom)));
        int n = Mercator.tiles(z);
        double size = tilePx * Math.pow(2, zoom - z), left = cx * n * size - w / 2.0, top = cy * n * size - h / 2.0;
        int x0 = (int) Math.floor(left / size), x1 = (int) Math.floor((left + w) / size);
        int y0 = Math.max(0, (int) Math.floor(top / size)), y1 = Math.min(n - 1, (int) Math.floor((top + h) / size));
        // first say which tiles are on the screen, then ask for them: a tile is drawn only while it is on that list
        if (z != wantedZ || x0 != wantedX0 || x1 != wantedX1 || y0 != wantedY0 || y1 != wantedY1) {
            wantedZ = z; wantedX0 = x0; wantedX1 = x1; wantedY0 = y0; wantedY1 = y1;
            Set<String> wanted = new HashSet<>();
            for (int ty = y0; ty <= y1; ty++) for (int tx = x0; tx <= x1; tx++) wanted.add(TileStore.wantedKey(z, Tiles.wrapX(tx, z), ty));
            store.setWanted(wanted);
        }
        boolean any = false;
        for (int ty = y0; ty <= y1; ty++) {
            for (int tx = x0; tx <= x1; tx++) {
                int x = Tiles.wrapX(tx, z);
                float l = (float) (tx * size - left), t = (float) (ty * size - top);
                dst.set(l, t, (float) (l + size) + 0.5f, (float) (t + size) + 0.5f);       // half a pixel over: no hairlines between tiles
                Bitmap b = store.get(z, x, ty);
                if (b != null) {
                    c.drawBitmap(b, null, dst, tilePaint);
                    any = true;
                    continue;
                }
                // not there yet: the piece of a coarser tile that is already in memory, enlarged (never drawn for this)
                for (int up = 1; up <= 4 && z - up >= 0; up++) {
                    Bitmap p = store.peek(z - up, x >> up, ty >> up);
                    if (p == null) continue;
                    int parts = 1 << up, sw = p.getWidth() / parts, sh = p.getHeight() / parts;
                    int sx = (x & (parts - 1)) * sw, sy = (ty & (parts - 1)) * sh;
                    src.set(sx, sy, sx + sw, sy + sh);
                    c.drawBitmap(p, src, dst, tilePaint);
                    any = true;
                    break;
                }
            }
        }
        return any;
    }

    /** The route as a thick line (geo/RouteLine places, cuts and thins it; nothing is allocated here). */
    private void route(Canvas c, int w, int h) {
        routePath.reset();
        routeLine.draw(cx, cy, worldPx(), w, h, routeSink);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setColor(0xFFFFFFFF);
        stroke.setStrokeWidth(8 * dp);
        c.drawPath(routePath, stroke);
        stroke.setColor(0xFF1E88E5);
        stroke.setStrokeWidth(5 * dp);
        c.drawPath(routePath, stroke);
        stroke.setStrokeCap(Paint.Cap.BUTT);
        stroke.setStrokeJoin(Paint.Join.MITER);
    }

    private void accuracy(Canvas c, double lat, double lon, float meters, double mpp, int color) {
        if (meters <= 0 || mpp <= 0) return;
        float r = (float) (meters / mpp);
        if (r < 10 * dp || r > 4 * Math.max(getWidth(), getHeight())) return;      // smaller than the mark, or all over the view
        fill.setColor((color & 0x00FFFFFF) | 0x26000000);
        c.drawCircle(screenX(lon), screenY(lat), r, fill);
        stroke.setColor((color & 0x00FFFFFF) | 0x80000000);
        stroke.setStrokeWidth(dp);
        c.drawCircle(screenX(lon), screenY(lat), r, stroke);
    }

    /** The phone: a blue dot with a white ring. */
    private void dot(Canvas c, float x, float y) {
        fill.setColor(0xFFFFFFFF);
        c.drawCircle(x, y, 9 * dp, fill);
        fill.setColor(0xFF2F7BFF);
        c.drawCircle(x, y, 6.5f * dp, fill);
    }

    /** The scooter: a pin in the app's accent colour, its tip on the spot. */
    private void pin(Canvas c, float x, float y) {
        float r = 11 * dp, cy = y - 26 * dp;
        pinPath.reset();
        pinPath.moveTo(x, y);
        pinPath.lineTo(x - r * 0.82f, cy + r * 0.58f);
        pinOval.set(x - r, cy - r, x + r, cy + r);
        pinPath.arcTo(pinOval, 145, 250, false);
        pinPath.close();
        fill.setColor(Ui.ACCENT);
        c.drawPath(pinPath, fill);
        stroke.setColor(Ui.ON_ACCENT);
        stroke.setStrokeWidth(1.5f * dp);
        c.drawPath(pinPath, stroke);
        fill.setColor(Ui.ON_ACCENT);
        c.drawCircle(x, cy, 4 * dp, fill);
    }

    private void scale(Canvas c, int h, double mpp, boolean onMap) {
        if (mpp <= 0) return;
        Mercator.Scale s = Mercator.scale(mpp, SCALE_DP * dp, miles);
        if (s == null || s.px < 8 * dp || s.px > getWidth()) return;
        float x = 12 * dp, y = h - 14 * dp - creditHeight(), len = (float) s.px;
        // light on the dark map and on the plain background alike
        if (onMap) {
            stroke.setColor(0xCCFFFFFF);
            stroke.setStrokeWidth(5 * dp);
            c.drawLine(x, y, x + len, y, stroke);
        }
        stroke.setColor(onMap ? 0xFF1B2A44 : 0xFFF4F1EA);
        stroke.setStrokeWidth(2 * dp);
        c.drawLine(x, y, x + len, y, stroke);
        c.drawLine(x, y - 4 * dp, x, y + 1 * dp, stroke);
        c.drawLine(x + len, y - 4 * dp, x + len, y + 1 * dp, stroke);
        text.setTextAlign(Paint.Align.LEFT);
        if (onMap) {
            text.setStyle(Paint.Style.STROKE);
            text.setStrokeWidth(3 * dp);
            text.setColor(0xCCFFFFFF);
            c.drawText(s.label, x, y - 7 * dp, text);
            text.setStyle(Paint.Style.FILL);
        }
        text.setColor(onMap ? 0xFF1B2A44 : 0xFFF4F1EA);
        c.drawText(s.label, x, y - 7 * dp, text);
    }
}
