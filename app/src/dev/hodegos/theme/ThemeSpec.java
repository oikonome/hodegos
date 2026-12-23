package dev.hodegos.theme;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A dash face design as the user edits it: which screen it is for, background, colours, typeface, and
 * which elements are shown where. Plain data: {@link ThemePackage} turns it into the package the dash
 * takes, the Android renderer draws its images, {@link DesignStore} keeps it as JSON.
 *
 * Only things the dash's widget format can express are in here. Coordinates are dash pixels on the
 * 480x480 round screen, as widget centres.
 */
public final class ThemeSpec {
    public static final String CLOCK = "clock", SPEEDOMETER = "speedometer", WEATHER = "weather";
    public static final String[] KINDS = {CLOCK, SPEEDOMETER, WEATHER};
    public static final int SCREEN = 480, CENTER = 240;
    public static final int VERSION = 1;
    /** Unit label of a new speedometer design: the app sets it from the dash's distance setting ("km/h" or "mph"). */
    public static volatile String defaultUnit = "km/h";

    public static final String BG_SOLID = "solid", BG_LINEAR = "linear", BG_RADIAL = "radial", BG_PHOTO = "photo";
    public static final String[] BG_MODES = {BG_SOLID, BG_LINEAR, BG_RADIAL, BG_PHOTO};
    /** Decoration painted into the background image. */
    public static final String[] DECOS = {"none", "ring", "ticks", "dial", "arcs"};
    /** Typefaces (Android system families; see ThemeRenderer). */
    public static final String[] FONTS = {"thin", "light", "sans", "medium", "black", "condensed", "serif", "mono"};
    /** Weather icon drawing styles (Hodegos's own icons). */
    public static final String[] ICON_STYLES = {"color", "line"};

    // element keys
    public static final String DATE = "date", WEEKDAY = "weekday";                      // clock
    public static final String BAR = "bar", ODOMETER = "odometer", UNIT = "unit";       // speedometer
    public static final String TEMP = "temp", CONDITION = "condition", PLACE = "place", FORECAST = "forecast";   // weather

    /** One optional element: shown or not, centre, glyph height in dash pixels. */
    public static final class Elem {
        public boolean show;
        public int x, y, size;

        public Elem(boolean show, int x, int y, int size) { this.show = show; this.x = x; this.y = y; this.size = size; }

        Elem copy() { return new Elem(show, x, y, size); }
    }

    /** Stored id ("" for a design that was never saved), display name, target screen, the built-in it started from. */
    public String id = "", name = "", kind = CLOCK, style = "";

    public String bgMode = BG_RADIAL;
    public int bg1 = 0xFF111B2C, bg2 = 0xFF03050A;
    /** File name of the 480x480 JPEG in the designs' photo folder ("" = none). Used when bgMode is photo. */
    public String photo = "";
    /** How much the photo is darkened, 0..90 percent. */
    public int dim = 45;
    public String deco = "ring";

    public int accent = 0xFFF2A541, text = 0xFFB4BFD0;
    public String font = "light";
    /** Height of the main digits (clock time, speed) in dash pixels. */
    public int digitSize = 125;
    public int digitColor = 0xFFF4F1EA;
    public boolean glow;

    /** Clock: hands drawn by the dash instead of digits. */
    public boolean analog;
    public int handType = 1;
    /** Speedometer: the dash's own speed bar, styles 1..6, and the unit text painted on the background. */
    public int barType = 4;
    public String unit = defaultUnit;
    /** Weather: icon drawing style, and the dash's forecast icon style 1..6. */
    public String iconStyle = "color";
    public int forecastType = 1;

    public final Map<String, Elem> elems = new LinkedHashMap<>();

    public ThemeSpec(String kind) {
        this.kind = kind;
        defaults();
    }

    /** Elements of this kind with their default places (missing ones only). */
    private void defaults() {
        switch (kind) {
            case SPEEDOMETER:
                put(BAR, true, CENTER, CENTER, 0);
                put(UNIT, true, CENTER, 150, 24);
                put(ODOMETER, true, CENTER, 350, 28);
                break;
            case WEATHER:
                put(TEMP, true, CENTER, 100, 44);
                put(CONDITION, true, CENTER, 374, 30);
                put(PLACE, false, CENTER, 420, 22);
                put(FORECAST, false, CENTER, 380, 0);
                break;
            default:
                put(DATE, true, CENTER, 138, 25);
                put(WEEKDAY, true, CENTER, 350, 27);
        }
    }

    private void put(String k, boolean show, int x, int y, int size) {
        if (!elems.containsKey(k)) elems.put(k, new Elem(show, x, y, size));
    }

    public Elem el(String key) {
        Elem e = elems.get(key);
        return e != null ? e : new Elem(false, CENTER, CENTER, 24);
    }

    public boolean shows(String key) { Elem e = elems.get(key); return e != null && e.show; }

    public ThemeSpec copy() { return fromMap(toMap()); }

    /** The decorations this design can show: a dial is ticks plus the numbers around clock hands. */
    public String[] decos() {
        return CLOCK.equals(kind) && analog ? DECOS : new String[]{"none", "ring", "ticks", "arcs"};
    }

    /** What this design's decoration looks like: one of {@link #decos}. */
    public String decoShown() { return "dial".equals(deco) && !(CLOCK.equals(kind) && analog) ? "ticks" : deco; }

    /**
     * The user switched an element on or off. The forecast row is large: words it would lie on move out of its way
     * when they or the row are switched on, the condition to the top and the place name to the bottom edge, if there is room.
     */
    public void switchElement(String key, boolean on) {
        el(key).show = on;
        if (!on || !shows(FORECAST)) return;
        for (String words : new String[]{CONDITION, PLACE}) {
            if (!key.equals(FORECAST) && !key.equals(words)) continue;      // the rest stays where the user put it
            if (!shows(words) || !overlap(words, FORECAST)) continue;
            Elem e = el(words);
            int x = e.x, y = e.y;
            e.x = CENTER;
            for (int free : words.equals(PLACE) ? new int[]{443, 55} : new int[]{55, 443}) {
                e.y = free;
                if (roomFor(words)) break;
                e.y = y;
            }
            if (e.y == y) e.x = x;
        }
    }

    private boolean overlap(String a, String b) {
        Elem p = el(a), q = el(b);
        int[] m = halfExtent(a, p.size, unit), n = halfExtent(b, q.size, unit);
        return Math.abs(p.x - q.x) < m[0] + n[0] && Math.abs(p.y - q.y) < m[1] + n[1];
    }

    /** Is the whole element on the round screen and clear of the others (the weather picture in the middle is not asked for)? */
    private boolean roomFor(String key) {
        Elem e = el(key);
        int[] h = halfExtent(key, e.size, unit);
        if (Math.hypot(Math.abs(e.x - CENTER) + h[0], Math.abs(e.y - CENTER) + h[1]) > CENTER) return false;
        for (String o : elems.keySet()) if (!o.equals(key) && shows(o) && overlap(key, o)) return false;
        return true;
    }

    /** Protocol location id of the screen this design is for. */
    public int location() {
        return SPEEDOMETER.equals(kind) ? 0x400 : WEATHER.equals(kind) ? 0x300 : 0x200;
    }

    public boolean hasPhoto() { return BG_PHOTO.equals(bgMode) && !photo.isEmpty(); }

    // ---------------------------------------------------------------- limits

    /** Size limits of an element, {min, max}; {0, 0} when it has no size. */
    public static int[] sizeRange(String key) {
        switch (key) {
            case DATE: case WEEKDAY: return new int[]{18, 44};
            case UNIT: return new int[]{16, 36};
            case ODOMETER: return new int[]{20, 40};
            case TEMP: return new int[]{28, 84};
            case CONDITION: return new int[]{20, 44};
            default: return new int[]{0, 0};
        }
    }

    /** True for elements the user can move. The speed bar is a full-screen arc the dash draws itself. */
    public static boolean movable(String key) { return !BAR.equals(key); }

    public static final int DIGIT_MIN = 70, DIGIT_MAX = 170;
    /** How far from the middle of the screen the centre of a movable element may be (the screen's radius is 240). */
    public static final int MAX_RADIUS = 205;

    /**
     * One coordinate of an element's centre, kept inside {@link #MAX_RADIUS} given the other coordinate: what a
     * position slider may be set to. A value this returns is left alone by {@link #normalize}.
     */
    public static int clampAxis(int v, int other) {
        double d = other - CENTER;
        int room = (int) Math.floor(Math.sqrt(Math.max(0, (double) MAX_RADIUS * MAX_RADIUS - d * d)));
        return clamp(v, CENTER - room, CENTER + room);
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    /** Widest a line of small text is drawn (the renderer squeezes longer ones), plus its margin. */
    private static final int TEXT_MAX_WIDTH = 404;
    /** Longest words of each text element: "Wednesday", "September", "Mostly cloudy". */
    private static final int WEEKDAY_CHARS = 9, MONTH_CHARS = 9, CONDITION_CHARS = 13;

    private static int textWidth(int size, int chars) { return Math.min(TEXT_MAX_WIDTH, (int) Math.ceil(0.62 * size * chars) + 4); }

    private static int digitWidth(int size) { return (int) Math.ceil(0.8 * size); }

    /**
     * Half the width and half the height, in dash pixels, of the room an element needs around its centre at
     * its widest (the longest month, three temperature digits, six odometer digits with their plate ...).
     * An upper estimate that needs no font: the renderer's real images are a little smaller. normalize()
     * keeps every centre at least this far from the edges of the 480 pixel screen, so nothing is cut off.
     * Parts the dash draws itself (place name, forecast row) use fixed sizes.
     */
    public static int[] halfExtent(String key, int size, String unit) {
        int w, h = size;
        switch (key) {
            case DATE: w = 2 * digitWidth(size) + size / 3 + textWidth(size, MONTH_CHARS); break;
            case WEEKDAY: w = textWidth(size, WEEKDAY_CHARS); break;
            case CONDITION: w = textWidth(size, CONDITION_CHARS); break;
            case UNIT: w = textWidth(size, unit == null || unit.isEmpty() ? 4 : unit.length()); break;
            case TEMP: w = (int) Math.ceil(3.6 * digitWidth(size)); break;
            case ODOMETER: w = 6 * digitWidth(size) + 20; h = size + 14; break;
            case PLACE: w = 200; h = 28; break;
            case FORECAST: w = 220; h = 98; break;
            default: return new int[]{0, 0};
        }
        return new int[]{Math.min(CENTER, (w + 1) / 2), Math.min(CENTER, (h + 1) / 2)};
    }

    /** Keep a centre coordinate so that an element reaching half pixels to either side stays on the screen. */
    public static int fit(int center, int half) {
        if (2 * half >= SCREEN) return CENTER;
        return clamp(center, half, SCREEN - half);
    }

    /**
     * What a position slider of this element may be set to: v kept inside the round screen (as
     * {@link #clampAxis(int, int)}, given the element's other coordinate) and far enough from the edge for the
     * element's own width or height. A value this returns is left alone by {@link #normalize}.
     */
    public int clampAxis(String key, boolean xAxis, int v) {
        Elem e = el(key);
        int[] half = halfExtent(key, e.size, unit);
        return fit(clampAxis(v, xAxis ? e.y : e.x), half[xAxis ? 0 : 1]);
    }

    private static String oneOf(String v, String[] all, String def) {
        for (String a : all) if (a.equals(v)) return a;
        return def;
    }

    /** Bring every value into its valid range and every element inside the round screen. Returns this. */
    public ThemeSpec normalize() {
        kind = oneOf(kind, KINDS, CLOCK);
        bgMode = oneOf(bgMode, BG_MODES, BG_SOLID);
        deco = oneOf(deco, DECOS, "none");
        font = oneOf(font, FONTS, "sans");
        iconStyle = oneOf(iconStyle, ICON_STYLES, "color");
        if (name == null) name = "";
        name = name.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (name.length() > 40) name = name.substring(0, Character.isHighSurrogate(name.charAt(39)) ? 39 : 40).trim();
        if (id == null || !id.matches("[A-Za-z0-9_.:-]{0,64}")) id = "";
        if (style == null || !style.matches("[a-z0-9_-]{0,24}")) style = "";
        if (photo == null || !photo.matches("[0-9a-f]{32}\\.jpg")) photo = "";
        if (BG_PHOTO.equals(bgMode) && photo.isEmpty()) bgMode = BG_SOLID;
        if (unit == null) unit = "";
        unit = unit.replaceAll("[^A-Za-z/. ]", "");
        if (unit.length() > 6) unit = unit.substring(0, 6);
        dim = clamp(dim, 0, 90);
        digitSize = clamp(digitSize, DIGIT_MIN, DIGIT_MAX);
        handType = clamp(handType, 1, 6);
        barType = clamp(barType, 1, 6);
        forecastType = clamp(forecastType, 1, 6);
        bg1 |= 0xFF000000; bg2 |= 0xFF000000; accent |= 0xFF000000; text |= 0xFF000000; digitColor |= 0xFF000000;
        elems.keySet().removeIf(k -> !validKey(kind, k));
        defaults();
        for (Map.Entry<String, Elem> en : elems.entrySet()) {
            Elem e = en.getValue();
            int[] r = sizeRange(en.getKey());
            e.size = clamp(e.size, r[0], r[1]);
            if (!movable(en.getKey())) { e.x = CENTER; e.y = CENTER; continue; }
            // keep the centre inside the circle with room for the element itself
            double dx = e.x - CENTER, dy = e.y - CENTER, d = Math.sqrt(dx * dx + dy * dy), max = MAX_RADIUS;
            if (Double.isNaN(d)) { dx = 0; dy = 0; d = 0; }
            if (d > max) { dx = dx * max / d; dy = dy * max / d; }
            // and the whole element on the 480 pixel screen, not only its centre
            int[] half = halfExtent(en.getKey(), e.size, unit);
            e.x = fit(CENTER + (int) Math.round(dx), half[0]);
            e.y = fit(CENTER + (int) Math.round(dy), half[1]);
        }
        return this;
    }

    private static boolean validKey(String kind, String k) {
        switch (kind) {
            case SPEEDOMETER: return BAR.equals(k) || ODOMETER.equals(k) || UNIT.equals(k);
            case WEATHER: return TEMP.equals(k) || CONDITION.equals(k) || PLACE.equals(k) || FORECAST.equals(k);
            default: return DATE.equals(k) || WEEKDAY.equals(k);
        }
    }

    // ---------------------------------------------------------------- JSON

    public static String color(int c) { return String.format(Locale.US, "#%08X", c); }

    /** "#RRGGBB" or "#AARRGGBB"; def when it is anything else. Alpha is forced opaque. */
    public static int parseColor(String s, int def) {
        if (s == null || !s.matches("#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})")) return def;
        return (int) Long.parseLong(s.substring(1), 16) | 0xFF000000;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hodegosDesign", (long) VERSION);
        m.put("id", id);
        m.put("name", name);
        m.put("kind", kind);
        m.put("style", style);
        Map<String, Object> bg = new LinkedHashMap<>();
        bg.put("mode", bgMode);
        bg.put("color1", color(bg1));
        bg.put("color2", color(bg2));
        bg.put("photo", photo);
        bg.put("dim", (long) dim);
        bg.put("deco", deco);
        m.put("background", bg);
        m.put("accent", color(accent));
        m.put("text", color(text));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("font", font);
        d.put("size", (long) digitSize);
        d.put("color", color(digitColor));
        d.put("glow", glow);
        m.put("digits", d);
        m.put("analog", analog);
        m.put("handType", (long) handType);
        m.put("barType", (long) barType);
        m.put("unit", unit);
        m.put("iconStyle", iconStyle);
        m.put("forecastType", (long) forecastType);
        Map<String, Object> es = new LinkedHashMap<>();
        for (Map.Entry<String, Elem> en : elems.entrySet()) {
            Elem e = en.getValue();
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("show", e.show);
            o.put("x", (long) e.x);
            o.put("y", (long) e.y);
            o.put("size", (long) e.size);
            es.put(en.getKey(), o);
        }
        m.put("elements", es);
        return m;
    }

    public String toJson() { return Json.write(toMap()); }

    /**
     * Read a design. Throws {@link Json.Error} when it is not a Hodegos design of a known kind; every other
     * value is clamped or replaced by its default, so a hand-made or hostile file cannot produce an invalid spec.
     */
    public static ThemeSpec fromMap(Map<String, Object> m) {
        if (m == null) throw new Json.Error("not a design");
        int v = Json.integer(m, "hodegosDesign", 0);
        if (v < 1 || v > VERSION) throw new Json.Error(v > VERSION ? "made by a newer version of Hodegos" : "not a Hodegos design");
        String kind = Json.str(m, "kind", "");
        if (!oneOf(kind, KINDS, "").equals(kind) || kind.isEmpty()) throw new Json.Error("unknown kind of design");
        ThemeSpec s = new ThemeSpec(kind);
        s.id = Json.str(m, "id", "");
        s.name = Json.str(m, "name", "");
        s.style = Json.str(m, "style", "");
        Map<String, Object> bg = Json.obj(m, "background");
        s.bgMode = Json.str(bg, "mode", s.bgMode);
        s.bg1 = parseColor(Json.str(bg, "color1", null), s.bg1);
        s.bg2 = parseColor(Json.str(bg, "color2", null), s.bg2);
        s.photo = Json.str(bg, "photo", "");
        s.dim = Json.integer(bg, "dim", s.dim);
        s.deco = Json.str(bg, "deco", s.deco);
        s.accent = parseColor(Json.str(m, "accent", null), s.accent);
        s.text = parseColor(Json.str(m, "text", null), s.text);
        Map<String, Object> d = Json.obj(m, "digits");
        s.font = Json.str(d, "font", s.font);
        s.digitSize = Json.integer(d, "size", s.digitSize);
        s.digitColor = parseColor(Json.str(d, "color", null), s.digitColor);
        s.glow = Json.bool(d, "glow", false);
        s.analog = Json.bool(m, "analog", false);
        s.handType = Json.integer(m, "handType", 1);
        s.barType = Json.integer(m, "barType", 4);
        s.unit = Json.str(m, "unit", s.unit);
        s.iconStyle = Json.str(m, "iconStyle", s.iconStyle);
        s.forecastType = Json.integer(m, "forecastType", 1);
        Map<String, Object> es = Json.obj(m, "elements");
        if (es != null) {
            for (Map.Entry<String, Elem> en : s.elems.entrySet()) {
                Map<String, Object> o = Json.obj(es, en.getKey());
                if (o == null) continue;
                Elem e = en.getValue();
                e.show = Json.bool(o, "show", e.show);
                e.x = Json.integer(o, "x", e.x);
                e.y = Json.integer(o, "y", e.y);
                e.size = Json.integer(o, "size", e.size);
            }
        }
        return s.normalize();
    }

    public static ThemeSpec fromJson(String json) { return fromMap(Json.parseObject(json)); }
}
