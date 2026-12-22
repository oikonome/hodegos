package dev.hodegos.route;

import java.util.HashMap;
import java.util.Map;

/**
 * How a road is written on the dash. Nothing is invented: the text is shown as given, and only when it does
 * not fit the dash's picture are the usual street-sign abbreviations applied ({@link #variants}). Plain Java.
 * A road without a name shows its number ("Route 100", "R 100"); a slip road shows its exit number and what its
 * sign names ("Exit 10 toward Lakeview", "R 100 West toward Lakeview").
 */
public final class RoadText {
    private RoadText() {}

    /** A text longer than this is never shown whole: it is cut with an ellipsis. */
    public static final int MAX_CHARS = 60;

    /** The name, else the number; "" when the road has neither. */
    public static String road(String name, String ref) {
        String n = clean(name);
        return !n.isEmpty() ? n : ref(ref);
    }

    /** "R 100;R 200" as "R 100 / R 200": the first two numbers of a road that carries several. */
    public static String ref(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String part : raw.split(";")) {
            String p = clean(part);
            if (p.isEmpty()) continue;
            if (n++ == 2) break;
            if (sb.length() > 0) sb.append(" / ");
            sb.append(p);
        }
        return sb.toString();
    }

    /**
     * A slip road, from its exit number and what its sign names (a road, a place): "Exit 10 toward Lakeview",
     * "Exit 10", "R 100 West toward Lakeview", "R 100 West", "toward Lakeview", or "" when nothing is known. Of
     * several exit numbers, roads or places ("Lakeview;Hilltown") the first is shown.
     */
    public static String exit(String exitRef, String destinationRef, String destination) {
        String e = first(exitRef), r = first(destinationRef), d = first(destination);
        if (!e.isEmpty()) return "Exit " + e + (!d.isEmpty() ? " toward " + d : !r.isEmpty() ? " toward " + r : "");
        if (!r.isEmpty()) return d.isEmpty() ? r : r + " toward " + d;
        return d.isEmpty() ? "" : "toward " + d;
    }

    /**
     * The instruction as the phone writes it: "Turn left \u00B7 Mill Road". The road alone when there is no
     * instruction or the road text is the instruction itself (a route without names), the instruction alone
     * when there is no road.
     */
    public static String line(String turn, String road) {
        String t = turn == null ? "" : turn, r = road == null ? "" : road;
        return t.isEmpty() || t.equalsIgnoreCase(r) ? r : r.isEmpty() ? t : t + " \u00B7 " + r;
    }

    private static String first(String list) {
        if (list == null) return "";
        for (String part : list.split(";")) {
            String p = clean(part);
            if (!p.isEmpty()) return p;
        }
        return "";
    }

    /** One line, trimmed, single spaces, at most {@link #MAX_CHARS}. */
    static String clean(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\s\\p{Cntrl}]+", " ").trim();
        if (t.length() <= MAX_CHARS) return t;
        int cut = MAX_CHARS - 1;
        if (Character.isHighSurrogate(t.charAt(cut - 1))) cut--;       // not half of a character
        return t.substring(0, cut).trim() + "\u2026";
    }

    private static final Map<String, String> KIND = new HashMap<>(), DIRECTION = new HashMap<>();
    static {
        String[] k = {"Street", "St", "Avenue", "Ave", "Boulevard", "Blvd", "Road", "Rd", "Drive", "Dr", "Highway", "Hwy", "Lane", "Ln", "Court", "Ct",
                "Place", "Pl", "Parkway", "Pkwy", "Circle", "Cir", "Terrace", "Ter", "Trail", "Trl", "Square", "Sq", "Freeway", "Fwy", "Expressway", "Expy"};
        for (int i = 0; i < k.length; i += 2) KIND.put(k[i], k[i + 1]);
        String[] d = {"North", "N", "South", "S", "East", "E", "West", "W", "Northeast", "NE", "Northwest", "NW", "Southeast", "SE", "Southwest", "SW"};
        for (int i = 0; i < d.length; i += 2) DIRECTION.put(d[i], d[i + 1]);
    }

    /**
     * The street-sign short form: "North Sample Boulevard" as "N Sample Blvd". The kind of street is
     * shortened unless it is the first word ("Avenue A"); a compass word only at either end of a name of three
     * words or more ("North Street" stays, "West Mill Road" becomes "W Mill Rd"). Anything else is left alone.
     */
    public static String abbreviate(String text) {
        if (text == null) return "";
        int toward = text.indexOf(" toward ");
        if (text.startsWith("toward ")) return "toward " + abbreviate(text.substring(7));
        if (toward >= 0) return abbreviate(text.substring(0, toward)) + " toward " + abbreviate(text.substring(toward + 8));
        if (text.contains(" / ")) {
            StringBuilder sb = new StringBuilder();
            for (String part : text.split(" / ")) sb.append(sb.length() > 0 ? " / " : "").append(abbreviate(part));
            return sb.toString();
        }
        String[] w = text.split(" ");
        if (w.length < 2) return text;
        // a road number with its direction ("R 100 West") is left as the sign has it
        boolean number = false;
        for (String word : w) number |= word.matches("[0-9]+");
        // one word stays whole: "South Street North" is "South St North", not "S St N"
        String both = abbreviate(w, !number && w.length >= 3);
        return both != null ? both : abbreviate(w, false);
    }

    /** The words in short form, compass words too if asked; null if that leaves no word whole. */
    private static String abbreviate(String[] w, boolean compass) {
        StringBuilder sb = new StringBuilder();
        boolean whole = false;
        for (int i = 0; i < w.length; i++) {
            String word = w[i], shortForm = null;
            if (i > 0) shortForm = KIND.get(word);
            if (shortForm == null && compass && (i == 0 || i == w.length - 1)) shortForm = DIRECTION.get(word);
            if (i > 0) sb.append(' ');
            sb.append(shortForm != null ? shortForm : word);
            whole |= shortForm == null;
        }
        return whole || !compass ? sb.toString() : null;
    }

    /**
     * The same text from whole to shortest, for a picture of limited width: as given; abbreviated; and without
     * what can be spared ("Exit 10 toward Lakeview" as "Exit 10", "R 100 West toward Lakeview" as "R 100 West",
     * "R 100 / R 200" as "R 100"). Equal neighbours
     * are left out, so there is always at least one and never two alike in a row.
     */
    public static String[] variants(String text) {
        String full = text == null ? "" : text, abbr = abbreviate(full), least = abbr;
        int toward = abbr.indexOf(" toward ");
        if (toward > 0) least = abbr.substring(0, toward);
        else if (abbr.contains(" / ")) least = abbr.substring(0, abbr.indexOf(" / "));
        java.util.List<String> out = new java.util.ArrayList<>();
        out.add(full);
        if (!abbr.equals(full)) out.add(abbr);
        if (!least.equals(abbr)) out.add(least);
        return out.toArray(new String[0]);
    }
}
