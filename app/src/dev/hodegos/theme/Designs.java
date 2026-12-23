package dev.hodegos.theme;

import java.util.ArrayList;
import java.util.List;

/**
 * Hodegos's built-in designs. They are described here as colours, typeface and layout, and
 * every pixel is drawn at run time by the renderer. Ids are "builtin:&lt;kind&gt;.&lt;style&gt;".
 */
public final class Designs {
    private Designs() {}

    /** Accent choices offered as chips: amber (the brand colour), coral, pink, violet, blue, teal, green, white. */
    public static final int[] ACCENTS = {0xFFF2A541, 0xFFFF6B5E, 0xFFF0468A, 0xFF9B7BFF, 0xFF3FA7FF, 0xFF2FD6C9, 0xFF6DD36F, 0xFFF4F1EA};
    public static final String[] ACCENT_NAMES = {"Amber", "Coral", "Pink", "Violet", "Blue", "Teal", "Green", "White"};

    private static final String[] CLOCKS = {"midnight", "daylight", "neon", "classic", "dusk", "analog"};
    private static final String[] SPEEDOS = {"midnight", "daylight", "neon", "dusk"};
    private static final String[] WEATHERS = {"midnight", "daylight", "neon", "dusk"};

    public static String[] styles(String kind) {
        return ThemeSpec.SPEEDOMETER.equals(kind) ? SPEEDOS : ThemeSpec.WEATHER.equals(kind) ? WEATHERS : CLOCKS;
    }

    public static String label(String style) {
        switch (style) {
            case "midnight": return "Midnight";
            case "daylight": return "Daylight";
            case "neon": return "Neon";
            case "classic": return "Classic";
            case "dusk": return "Dusk";
            case "analog": return "Analog";
            default: return "Blank";
        }
    }

    public static boolean isBuiltIn(ThemeSpec s) { return s.id.startsWith("builtin:"); }

    /** The background without its photo: a built-in design's own, else the one kept for the user's design. */
    public static String backgroundUnder(ThemeSpec s, String kept) {
        if (!ThemeSpec.BG_PHOTO.equals(s.bgMode)) return s.bgMode;
        return isBuiltIn(s) ? make(s.kind, s.style, s.accent).bgMode : kept;
    }

    /**
     * Built-in speedometers carry the dash's own unit ({@link ThemeSpec#defaultUnit}); the user's designs keep what the
     * editor set. True when s changed.
     */
    public static boolean adoptUnit(ThemeSpec s) {
        if (s == null || !ThemeSpec.SPEEDOMETER.equals(s.kind) || !isBuiltIn(s) || s.unit.equals(ThemeSpec.defaultUnit)) return false;
        s.unit = ThemeSpec.defaultUnit;
        return true;
    }

    /** The standard speed bar style; the other five are experimental. */
    public static final int BAR_STANDARD = 4;

    /**
     * Parts of this design that the dash draws itself and that are experimental: in words for the user, or null when there is none.
     */
    public static String experimental(ThemeSpec s) {
        List<String> parts = new ArrayList<>();
        switch (s.kind) {
            case ThemeSpec.SPEEDOMETER:
                if (s.shows(ThemeSpec.BAR) && s.barType != BAR_STANDARD) parts.add("this speed bar style");
                break;
            case ThemeSpec.WEATHER:
                if (s.shows(ThemeSpec.PLACE)) parts.add("the place name");
                if (s.shows(ThemeSpec.FORECAST)) parts.add("the forecast row");
                break;
            default:
                if (s.analog) parts.add("the clock hands");
        }
        if (parts.isEmpty()) return null;
        StringBuilder b = new StringBuilder("Experimental: ");
        for (int i = 0; i < parts.size(); i++) b.append(i == 0 ? "" : i == parts.size() - 1 ? " and " : ", ").append(parts.get(i));
        boolean plural = parts.size() > 1 || parts.get(0).endsWith("s");
        return b.append(plural ? " are" : " is").append(" experimental and may look different or not show.").toString();
    }

    public static List<ThemeSpec> builtIn(String kind) {
        List<ThemeSpec> l = new ArrayList<>();
        for (String st : styles(kind)) l.add(make(kind, st, ACCENTS[0]));
        return l;
    }

    /** The name a design of this kind gets when the user gave it none: the same words everywhere in the app. */
    public static String defaultName(String kind) {
        return ThemeSpec.SPEEDOMETER.equals(kind) ? "My speedometer" : ThemeSpec.WEATHER.equals(kind) ? "My weather face" : "My clock";
    }

    /** The name of a design of the user's own that starts from a built-in one: "My midnight". */
    public static String derivedName(ThemeSpec builtIn) {
        return builtIn.name.isEmpty() ? defaultName(builtIn.kind) : "My " + builtIn.name.toLowerCase(java.util.Locale.US);
    }

    /** A plain starting point for the editor: black, white digits, nothing extra. */
    public static ThemeSpec blank(String kind) {
        ThemeSpec s = new ThemeSpec(kind);
        s.name = defaultName(kind);
        s.bgMode = ThemeSpec.BG_SOLID;
        s.bg1 = 0xFF000000;
        s.deco = "none";
        s.font = "sans";
        s.text = 0xFFFFFFFF;
        s.digitColor = 0xFFFFFFFF;
        return s.normalize();
    }

    /** The built-in design of this style with the given accent colour. Unknown styles give the first one. */
    public static ThemeSpec make(String kind, String style, int accent) {
        ThemeSpec s = new ThemeSpec(kind);
        boolean known = false;
        for (String st : styles(kind)) if (st.equals(style)) known = true;
        if (!known) style = styles(kind)[0];
        s.id = "builtin:" + kind + "." + style;
        s.style = style;
        s.name = label(style);
        s.accent = accent;
        switch (style) {
            case "daylight":        // bold and light
                s.bgMode = ThemeSpec.BG_LINEAR; s.bg1 = 0xFFF7F4EC; s.bg2 = 0xFFDDD5C2;
                s.deco = "ticks"; s.font = "black"; s.digitColor = 0xFF111B2C; s.text = 0xFF3A4660;
                s.barType = 5; s.iconStyle = "color";
                break;
            case "neon":            // black with glowing accent
                s.bgMode = ThemeSpec.BG_SOLID; s.bg1 = 0xFF000000; s.bg2 = 0xFF000000;
                s.deco = "arcs"; s.font = "condensed"; s.digitColor = accent; s.glow = true; s.text = 0xFFFFFFFF;
                s.barType = 1; s.iconStyle = "line";
                break;
            case "classic":         // warm dial, serif numerals
                s.bgMode = ThemeSpec.BG_RADIAL; s.bg1 = 0xFF3A2C1C; s.bg2 = 0xFF0E0A06;
                s.deco = "dial"; s.font = "serif"; s.digitColor = 0xFFF2E6CF; s.text = 0xFFC9B998;
                s.digitSize = 110;
                break;
            case "dusk":            // the brand's evening sky
                s.bgMode = ThemeSpec.BG_LINEAR; s.bg1 = 0xFF1C2A41; s.bg2 = 0xFF5A3A63;
                s.deco = "ring"; s.font = "medium"; s.digitColor = 0xFFFFD9A0; s.text = 0xFFF4F1EA;
                s.barType = 4; s.iconStyle = "color";
                break;
            case "analog":          // hands drawn by the dash on a dial
                s.bgMode = ThemeSpec.BG_RADIAL; s.bg1 = 0xFF1C2A41; s.bg2 = 0xFF060B14;
                s.deco = "dial"; s.font = "sans"; s.digitColor = 0xFFF4F1EA; s.text = 0xFFB4BFD0;
                s.analog = true; s.handType = 1;
                s.el(ThemeSpec.DATE).show = false;
                s.el(ThemeSpec.WEEKDAY).y = 330;
                break;
            default:                // midnight: minimal and dark
                s.bgMode = ThemeSpec.BG_RADIAL; s.bg1 = 0xFF111B2C; s.bg2 = 0xFF03050A;
                s.deco = "ring"; s.font = "thin"; s.digitColor = 0xFFF4F1EA; s.text = 0xFFB4BFD0;
                s.barType = 6; s.iconStyle = "line";
        }
        return s.normalize();
    }

    /**
     * Change the accent of a design. Built-in styles whose digits carry the accent (neon) follow it;
     * a user's own digit colour is left alone unless it was equal to the old accent.
     */
    public static void setAccent(ThemeSpec s, int accent) {
        accent |= 0xFF000000;
        if (s.digitColor == s.accent) s.digitColor = accent;
        s.accent = accent;
    }

    /**
     * May an imported design open "Dash screens"? That closes whatever the app shows above that screen, so not
     * while a design is being edited or a photo chosen for one. tops = the class on top of each of the app's tasks
     * (its own screens, or another app's, such as a file picker).
     */
    public static boolean importMayOpen(java.util.List<String> tops) {
        for (String c : tops)
            if (!c.startsWith("dev.hodegos.") || c.endsWith(".ThemeEditorActivity") || c.endsWith(".PhotoCropActivity")) return false;
        return true;
    }
}
