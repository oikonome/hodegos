package dev.hodegos.geo;

/**
 * A route as the map draws it. The points are turned into world coordinates (Mercator, 0..1) once, when the
 * route is set; x is continued across the date line, so two neighbours are never a world apart. Drawing then
 * costs two multiplications per point and allocates nothing: each segment is cut to a box one screen larger
 * than the view on every side (so a long straight stretch across the view is drawn although both its ends are
 * far away), and points closer than two pixels to the last one drawn are left out, which thins a long route
 * to what the zoom can show. UI thread only. Plain Java.
 */
public final class RouteLine {
    /** Where the line goes (android.graphics.Path on the phone). */
    public interface Sink {
        void moveTo(float x, float y);
        void lineTo(float x, float y);
    }

    private final double[] x, y;
    /** The box around all points, in world coordinates (x continued past 0..1 where the route crosses the date line). */
    public final double minX, minY, maxX, maxY;

    /** lat and lon of the same length, two points at least. */
    public RouteLine(double[] lat, double[] lon) {
        int n = Math.min(lat.length, lon.length);
        x = new double[n];
        y = new double[n];
        double x0 = 0, y0 = 0, x1 = 0, y1 = 0;
        for (int i = 0; i < n; i++) {
            double px = Mercator.x(lon[i]);
            if (i > 0) px += Math.rint(x[i - 1] - px);          // the copy nearest to the point before
            x[i] = px;
            y[i] = Mercator.y(lat[i]);
            if (i == 0) { x0 = x1 = px; y0 = y1 = y[i]; }
            else { x0 = Math.min(x0, px); x1 = Math.max(x1, px); y0 = Math.min(y0, y[i]); y1 = Math.max(y1, y[i]); }
        }
        minX = x0; minY = y0; maxX = x1; maxY = y1;
    }

    public int size() { return x.length; }

    /** World x of the first point: marks are placed in the copy of the world nearest to it. */
    public double firstX() { return x.length == 0 ? 0 : x[0]; }

    /**
     * Draw into a view of w x h pixels whose middle shows world point (cx, cy), with worldPx pixels to the
     * whole world. Returns the number of lines drawn.
     */
    public int draw(double cx, double cy, double worldPx, int w, int h, Sink out) {
        int n = x.length;
        if (n < 2 || w <= 0 || h <= 0) return 0;
        double margin = Math.max(w, h), bx0 = -margin, by0 = -margin, bx1 = w + margin, by1 = h + margin;
        // the copy of the world in which the route is nearest to the middle of the view
        double shift = Math.rint((minX + maxX) / 2 - cx), ox = w / 2.0 - (cx + shift) * worldPx, oy = h / 2.0 - cy * worldPx;
        boolean pen = false;
        double lastX = 0, lastY = 0, px = x[0] * worldPx + ox, py = y[0] * worldPx + oy;
        int lines = 0;
        for (int i = 1; i < n; i++) {
            double qx = x[i] * worldPx + ox, qy = y[i] * worldPx + oy;
            // both ends on the same outer side of the box: nothing of the segment is inside
            if ((px < bx0 && qx < bx0) || (px > bx1 && qx > bx1) || (py < by0 && qy < by0) || (py > by1 && qy > by1)) {
                pen = false;
                px = qx; py = qy;
                continue;
            }
            double t0 = 0, t1 = 1, dx = qx - px, dy = qy - py;
            boolean visible = true;
            // Liang-Barsky against the four sides, written out: the part of the segment inside the box is t0..t1
            if (dx != 0) {
                double ta = (bx0 - px) / dx, tb = (bx1 - px) / dx;
                if (ta > tb) { double s = ta; ta = tb; tb = s; }
                if (ta > t0) t0 = ta;
                if (tb < t1) t1 = tb;
            } else if (px < bx0 || px > bx1) visible = false;
            if (dy != 0) {
                double ta = (by0 - py) / dy, tb = (by1 - py) / dy;
                if (ta > tb) { double s = ta; ta = tb; tb = s; }
                if (ta > t0) t0 = ta;
                if (tb < t1) t1 = tb;
            } else if (py < by0 || py > by1) visible = false;
            if (!visible || t0 > t1) pen = false;
            else {
                double ax = px + dx * t0, ay = py + dy * t0, ex = px + dx * t1, ey = py + dy * t1;
                if (!pen || t0 > 0) { out.moveTo((float) ax, (float) ay); lastX = ax; lastY = ay; pen = true; }
                if (t1 < 1 || i == n - 1 || Math.abs(ex - lastX) + Math.abs(ey - lastY) >= 2) {
                    out.lineTo((float) ex, (float) ey);
                    lastX = ex; lastY = ey;
                    lines++;
                }
                if (t1 < 1) pen = false;
            }
            px = qx; py = qy;
        }
        return lines;
    }
}
