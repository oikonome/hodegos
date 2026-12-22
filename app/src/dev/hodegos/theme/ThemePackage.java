package dev.hodegos.theme;

import dev.hodegos.proto.FileTransfer;
import dev.hodegos.proto.Hex;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The package the dash takes for a clock, speedometer or weather face: image files named
 * by their MD5 and a JSON ".cfg" that lists the files and the widgets using them. The package's contentId
 * is the MD5 of the .cfg, so two designs that differ in any image or setting get different ids.
 *
 * Widget names and field names are the dash's own format (needed to interoperate); every image comes from
 * the {@link Painter}, which draws it from the spec.
 */
public final class ThemePackage {
    /** Draws the images of a design. On the phone this is ThemeRenderer; the self-test uses a stub. */
    public interface Painter {
        /** The whole 480x480 background as a JPEG. */
        byte[] background(ThemeSpec s);
        /** One glyph of a set as a PNG with alpha (see the SET_ constants for what index means). */
        byte[] glyph(ThemeSpec s, String set, int index);
        /** {width, height} in dash pixels of the digit glyphs of a set. */
        int[] cell(ThemeSpec s, String set);
    }

    /** Clock time: 0..9 = digits, 10 = the colon. */
    public static final String SET_CLOCK = "clock";
    /** Date digits 0..9. */
    public static final String SET_DATE = "date";
    /** Month names, 0 = January. */
    public static final String SET_MONTH = "month";
    /** Weekday names, 0 = Sunday. */
    public static final String SET_WEEKDAY = "weekday";
    /** Speed digits 0..9. */
    public static final String SET_SPEED = "speed";
    /** Odometer digits 0..9. */
    public static final String SET_ODO = "odo";
    /** Temperature: 0..9 = digits, 10 = the degree sign. */
    public static final String SET_TEMP = "temp";
    /** Condition names by dash condition code 0..8 (see {@link dev.hodegos.weather.Weather}). */
    public static final String SET_CONDITION = "condition";
    /** Condition icons by dash condition code 0..8; {@link #ICON_ORDER} gives their order in the .cfg. */
    public static final String SET_ICON = "icon";

    /**
     * Order of the icon images in CustomWeatherConditionWidget: position i holds the icon for dash condition
     * code ICON_ORDER[i] (clear, few clouds, mostly cloudy, cloudy, light rain, rain, thunderstorm, snow, fog).
     */
    public static final int[] ICON_ORDER = {0, 1, 5, 2, 3, 4, 6, 8, 7};

    public static final int ODOMETER_DIGITS = 6;
    public static final int MAX_PACKAGE_BYTES = 1024 * 1024, MAX_FILE_BYTES = 400 * 1024;

    public final ThemeSpec spec;
    public final int location;
    public final byte[] cfg, contentId;
    public final String cfgName;
    /** Every file to upload, images first, the .cfg last. */
    public final List<FileTransfer.XFile> files;
    public final long totalBytes;

    private ThemePackage(ThemeSpec spec, byte[] cfg, List<FileTransfer.XFile> files) {
        this.spec = spec;
        this.location = spec.location();
        this.cfg = cfg;
        this.contentId = Hex.md5(cfg);
        this.cfgName = Hex.of(contentId) + ".cfg";
        files.add(FileTransfer.XFile.named(cfgName, cfg));
        this.files = files;
        long t = 0;
        for (FileTransfer.XFile f : files) t += f.data.length;
        totalBytes = t;
    }

    public String contentIdHex() { return Hex.of(contentId); }

    // ---------------------------------------------------------------- building

    private static final class Builder {
        final ThemeSpec s;
        final Painter p;
        final Map<String, FileTransfer.XFile> files = new LinkedHashMap<>();
        final List<Object> widgets = new ArrayList<>();

        Builder(ThemeSpec s, Painter p) { this.s = s; this.p = p; }

        String add(String ext, byte[] data) {
            if (data == null || data.length == 0) throw new IllegalStateException("the renderer returned no image");
            if (data.length > MAX_FILE_BYTES) throw new IllegalStateException("an image is too large for the dash (" + data.length / 1024 + " KB)");
            FileTransfer.XFile f = FileTransfer.XFile.byMd5(ext, data);
            files.putIfAbsent(f.path, f);       // identical images are sent once
            return f.path;
        }

        List<Object> glyphs(String set, int from, int to) {
            List<Object> l = new ArrayList<>();
            for (int i = from; i < to; i++) l.add(add("png", p.glyph(s, set, i)));
            return l;
        }

        Map<String, Object> widget(String name) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("name", name);
            widgets.add(w);
            return w;
        }

        void background() {
            Map<String, Object> w = widget("BackgroundWidget");
            List<Object> l = new ArrayList<>();
            l.add(add("jpg", p.background(s)));
            w.put("images", l);
            w.put("imageType", "single");
        }

        void dateWidget(String format, ThemeSpec.Elem e, List<Object> digits, List<Object> months, List<Object> weekdays) {
            Map<String, Object> w = widget("DateWidget");
            // the real images: two day digits, a gap about a third of the height, the longest month; or the longest weekday
            int[] dg = largest(digits), mo = largest(months), wd = largest(weekdays);
            int height = Math.max(dg[1], Math.max(mo[1], wd[1]));
            int width = Math.max(wd[0], digits.isEmpty() ? mo[0] : 2 * dg[0] + height / 3 + mo[0]);
            w.put("format", format);
            w.put("centerX", (long) ThemeSpec.fit(e.x, (width + 1) / 2));
            w.put("centerY", (long) ThemeSpec.fit(e.y, (height + 1) / 2));
            w.put("digitImages", digits);
            w.put("monthImages", months);
            w.put("periodImages", new ArrayList<>());
            w.put("punctuationImages", new ArrayList<>());
            w.put("weekdayImages", weekdays);
        }

        /** Width and height of the widest / tallest of these uploaded images ({0, 0} when none is a readable PNG). */
        int[] largest(List<Object> names) {
            int w = 0, h = 0;
            for (Object n : names) {
                FileTransfer.XFile f = files.get(n);
                int[] d = f == null ? null : pngSize(f.data);
                if (d != null) { w = Math.max(w, d[0]); h = Math.max(h, d[1]); }
            }
            return new int[]{w, h};
        }

        void centred(String name, List<Object> images, ThemeSpec.Elem e, int width, int height) {
            Map<String, Object> w = widget(name);
            w.put("images", images);
            w.put("centerX", (long) ThemeSpec.fit(e.x, (width + 1) / 2));
            w.put("centerY", (long) ThemeSpec.fit(e.y, (height + 1) / 2));
        }
    }

    private static String rgb(int c) { return String.format(Locale.US, "#%06x", c & 0xFFFFFF); }

    private static String argb(int c) { return String.format(Locale.US, "#%08x", c | 0xFF000000); }

    /** Build the package for a design. The spec is normalized first (a copy; the caller's object is not changed). */
    public static ThemePackage build(ThemeSpec in, Painter p) {
        ThemeSpec s = in.copy().normalize();
        Builder b = new Builder(s, p);
        b.background();
        switch (s.kind) {
            case ThemeSpec.SPEEDOMETER: {
                if (s.shows(ThemeSpec.BAR)) {
                    Map<String, Object> w = b.widget("SpeedBarWidget");
                    w.put("speedBarColor", argb(s.accent));
                    w.put("speedBarType", (long) s.barType);
                }
                b.widget("SpeedDigitWidget").put("images", b.glyphs(SET_SPEED, 0, 10));
                if (s.shows(ThemeSpec.ODOMETER)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.ODOMETER);
                    Map<String, Object> w = b.widget("OdometerWidget");
                    w.put("images", b.glyphs(SET_ODO, 0, 10));
                    w.put("positions", odometerPositions(e, p.cell(s, SET_ODO)));
                }
                break;
            }
            case ThemeSpec.WEATHER: {
                List<Object> icons = new ArrayList<>();
                for (int code : ICON_ORDER) icons.add(b.add("png", p.glyph(s, SET_ICON, code)));
                b.widget("CustomWeatherConditionWidget").put("images", icons);
                if (s.shows(ThemeSpec.TEMP)) {
                    List<Object> g = b.glyphs(SET_TEMP, 0, 11);
                    int[] digit = b.largest(g.subList(0, 10)), degree = b.largest(g.subList(10, 11));
                    // at its widest: three digits and the degree sign
                    b.centred("TemperatureWidget", g, s.el(ThemeSpec.TEMP), 3 * digit[0] + degree[0], Math.max(digit[1], degree[1]));
                }
                if (s.shows(ThemeSpec.CONDITION)) {
                    List<Object> g = b.glyphs(SET_CONDITION, 0, 9);
                    int[] big = b.largest(g);
                    b.centred("ConditionTextWidget", g, s.el(ThemeSpec.CONDITION), big[0], big[1]);
                }
                if (s.shows(ThemeSpec.PLACE)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.PLACE);
                    Map<String, Object> w = b.widget("LocationWidget");     // drawn by the dash: its size is not ours to know, normalize() kept room
                    w.put("centerX", (long) e.x);
                    w.put("centerY", (long) e.y);
                    w.put("textColor", argb(s.text).toUpperCase(Locale.US));
                }
                if (s.shows(ThemeSpec.FORECAST)) {
                    ThemeSpec.Elem e = s.el(ThemeSpec.FORECAST);
                    Map<String, Object> w = b.widget("ForecastWidget");
                    w.put("centerX", (long) e.x);
                    w.put("centerY", (long) e.y);
                    w.put("type", e.y > ThemeSpec.CENTER ? "bottom" : "top");
                    w.put("weatherIconColor", rgb(s.text));
                    w.put("weatherIconType", (long) s.forecastType);
                }
                break;
            }
            default: {
                if (s.analog) {
                    Map<String, Object> w = b.widget("WatchHandWidget");
                    w.put("hourColor", rgb(s.digitColor));
                    w.put("minuteColor", rgb(s.text));
                    w.put("secondColor", rgb(s.accent));
                    w.put("watchHandType", (long) s.handType);
                } else {
                    Map<String, Object> w = b.widget("ClockDigitWidget");
                    w.put("format", "HH:mm");
                    w.put("digitImages", b.glyphs(SET_CLOCK, 0, 10));
                    w.put("monthImages", new ArrayList<>());
                    w.put("periodImages", new ArrayList<>());
                    w.put("punctuationImages", b.glyphs(SET_CLOCK, 10, 11));
                    w.put("weekdayImages", new ArrayList<>());
                }
                if (s.shows(ThemeSpec.DATE))
                    b.dateWidget("dd MMMM", s.el(ThemeSpec.DATE), b.glyphs(SET_DATE, 0, 10), b.glyphs(SET_MONTH, 0, 12), new ArrayList<>());
                if (s.shows(ThemeSpec.WEEKDAY))
                    b.dateWidget("EEEE", s.el(ThemeSpec.WEEKDAY), new ArrayList<>(), new ArrayList<>(), b.glyphs(SET_WEEKDAY, 0, 7));
            }
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("files", new ArrayList<Object>(b.files.keySet()));
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("widgets", b.widgets);
        root.put("configuration", conf);
        byte[] cfg = Json.write(root).getBytes(StandardCharsets.UTF_8);
        ThemePackage pkg = new ThemePackage(s, cfg, new ArrayList<>(b.files.values()));
        if (pkg.totalBytes > MAX_PACKAGE_BYTES) throw new IllegalStateException("the design is too large for the dash (" + pkg.totalBytes / 1024 + " KB)");
        return pkg;
    }

    /**
     * Top-left corner of each of the six odometer digits: a row of cells centred on the element, moved as far
     * as needed for all six cells to be on the 480 pixel screen.
     */
    public static List<Object> odometerPositions(ThemeSpec.Elem e, int[] cell) {
        List<Object> l = new ArrayList<>();
        int w = cell[0], h = cell[1], row = ODOMETER_DIGITS * w;
        int left = row >= ThemeSpec.SCREEN ? (ThemeSpec.SCREEN - row) / 2 : Math.max(0, Math.min(ThemeSpec.SCREEN - row, e.x - row / 2));
        int top = h >= ThemeSpec.SCREEN ? (ThemeSpec.SCREEN - h) / 2 : Math.max(0, Math.min(ThemeSpec.SCREEN - h, e.y - h / 2));
        for (int i = 0; i < ODOMETER_DIGITS; i++) {
            Map<String, Object> pos = new LinkedHashMap<>();
            pos.put("x", (long) (left + i * w));
            pos.put("y", (long) top);
            l.add(pos);
        }
        return l;
    }

    /** {width, height} from a PNG's header, or null when the bytes are not a PNG. */
    public static int[] pngSize(byte[] b) {
        if (b == null || b.length < 24 || (b[0] & 0xFF) != 0x89 || b[1] != 'P' || b[2] != 'N' || b[3] != 'G' || b[12] != 'I' || b[13] != 'H' || b[14] != 'D' || b[15] != 'R') return null;
        long w = ((b[16] & 0xFFL) << 24) | ((b[17] & 0xFF) << 16) | ((b[18] & 0xFF) << 8) | (b[19] & 0xFF);
        long h = ((b[20] & 0xFFL) << 24) | ((b[21] & 0xFF) << 16) | ((b[22] & 0xFF) << 8) | (b[23] & 0xFF);
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096) return null;
        return new int[]{(int) w, (int) h};
    }

    // ---------------------------------------------------------------- checking (used by the self-test and before upload)

    /**
     * Check a package against the rules of the dash: the .cfg is valid JSON, every image a widget
     * names is in "files" and in the upload exactly once, nothing is uploaded that the .cfg does not name,
     * file names are the MD5 of their content, and the .cfg comes last. Returns null when all is well.
     */
    public String problem() {
        Map<String, Object> root;
        try { root = Json.parseObject(new String(cfg, StandardCharsets.UTF_8)); }
        catch (Json.Error e) { return "cfg is not valid JSON: " + e.getMessage(); }
        List<Object> listed = Json.arr(root, "files");
        List<Object> widgets = Json.arr(Json.obj(root, "configuration"), "widgets");
        if (listed == null || widgets == null) return "cfg lacks files or configuration.widgets";
        Map<String, Integer> uploads = new LinkedHashMap<>();
        for (FileTransfer.XFile f : files) {
            uploads.merge(f.path, 1, Integer::sum);
            String ext = f.path.substring(f.path.lastIndexOf('.') + 1);
            if (!f.path.equals(Hex.of(Hex.md5(f.data)) + "." + ext)) return f.path + " is not named by its MD5";
        }
        for (Map.Entry<String, Integer> u : uploads.entrySet()) if (u.getValue() != 1) return u.getKey() + " is uploaded " + u.getValue() + " times";
        if (!files.get(files.size() - 1).path.equals(cfgName)) return "the cfg is not the last file";
        List<String> used = new ArrayList<>();
        for (Object o : widgets) {
            Map<String, Object> w = Json.obj(o);
            if (w == null || Json.str(w, "name", "").isEmpty()) return "a widget has no name";
            for (Object v : w.values()) {
                List<Object> l = Json.arr(v);
                if (l == null) continue;
                for (Object x : l) if (x instanceof String) used.add((String) x);
            }
        }
        for (String u : used) {
            if (!listed.contains(u)) return u + " is used by a widget but not in files";
            if (!uploads.containsKey(u)) return u + " is used by a widget but not uploaded";
        }
        for (Object l : listed) if (!used.contains(l)) return l + " is in files but no widget uses it";
        if (listed.size() != uploads.size() - 1) return "files lists " + listed.size() + " names, upload has " + (uploads.size() - 1) + " images";
        if (listed.contains(cfgName)) return "the cfg lists itself";
        return null;
    }
}
