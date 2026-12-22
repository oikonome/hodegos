package dev.hodegos.nav;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text parsing for navigation sources that only give display strings (the Google Maps notification):
 * "500 ft" / "0.3 mi" / "200 m" / "1,2 km" -> metres, and "12 min · 4.5 mi · 10:42 AM ETA" -> parts.
 * Tolerant: unknown input gives -1 / null fields, never an exception. Plain Java (JVM self-test).
 */
public final class NavText {
    private NavText() {}

    private static final String UNIT = "(km|kilomet(?:er|re)s?|mi|miles?|m|met(?:er|re)s?|ft|feet|foot|yd|yards?)";
    private static final Pattern DIST = Pattern.compile("(\\d+(?:[.,]\\d+)*)\\s*" + UNIT + "(?![\\p{L}\\d])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern CLOCK = Pattern.compile("\\d{1,2}[:h]\\d{2}");
    private static final Pattern DURATION = Pattern.compile("\\d+\\s*(?:min|mins|minutes?|hrs?|hours?|h|days?|d|sec|secs|s)(?![\\p{L}\\d])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern ETA_WORD = Pattern.compile("(?i)\\b(?:ETA|arrive|arrival)\\b[:.]?");
    /** The first instruction of a route, before there is a distance: "Head toward Mill Road", "Head north on Mill Road". */
    private static final Pattern START = Pattern.compile("(?i)^head\\b.*?\\b(?:toward|towards|on|onto)\\s+(\\S.*)$");
    private static final Pattern SEPARATOR = Pattern.compile("\\s*[\\u00B7\\u2022\\u2219\\u22C5|\\n]\\s*|\\s+[-\\u2013\\u2014]\\s+|,\\s+");

    /** Non-breaking and thin spaces become plain spaces; null becomes "". */
    public static String clean(CharSequence s) {
        if (s == null) return "";
        return s.toString().replace('\u00A0', ' ').replace('\u202F', ' ').replace('\u2009', ' ').replace('\u2007', ' ').trim();
    }

    /** Metres for the first "number unit" in the text, or -1 when there is none. */
    public static int parseDistanceMeters(CharSequence text) {
        try {
            Matcher m = DIST.matcher(clean(text));
            if (!m.find()) return -1;
            String unit = m.group(2).toLowerCase(Locale.ROOT);
            boolean small = unit.equals("m") || unit.startsWith("met") || unit.equals("ft") || unit.equals("feet")
                    || unit.equals("foot") || unit.startsWith("y");
            double v = number(m.group(1), small);
            double per;
            if (unit.startsWith("k")) per = 1000;
            else if (unit.startsWith("mi")) per = 1609.344;
            else if (unit.equals("m") || unit.startsWith("met")) per = 1;
            else if (unit.startsWith("f")) per = 0.3048;
            else per = 0.9144;
            double r = v * per;
            if (!(r >= 0) || r > 100_000_000) return -1;
            return (int) Math.round(r);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * "1.2" / "1,2" (decimal comma) / "1,000" (thousands). One separator followed by exactly three digits
     * is a thousands separator for the small units (ft, m, yd) unless the integer part is 0; with both
     * separators present the last one is the decimal point.
     */
    static double number(String s, boolean smallUnit) {
        int dot = s.lastIndexOf('.'), comma = s.lastIndexOf(',');
        if (dot >= 0 && comma >= 0) {
            char dec = dot > comma ? '.' : ',';
            char grp = dec == '.' ? ',' : '.';
            return Double.parseDouble(s.replace(String.valueOf(grp), "").replace(dec, '.'));
        }
        int sep = Math.max(dot, comma);
        if (sep < 0) return Double.parseDouble(s);
        char c = s.charAt(sep);
        boolean several = s.indexOf(c) != sep;
        boolean three = s.length() - sep - 1 == 3;
        boolean zeroInt = s.substring(0, s.indexOf(c)).matches("0+");
        if (several || three && smallUnit && !zeroInt) return Double.parseDouble(s.replace(String.valueOf(c), ""));
        return Double.parseDouble(s.replace(c, '.'));
    }

    /** The parts of the trip line; each is null when not found. */
    public static final class Trip {
        public String eta, remainingTime, remainingDistance;
        public boolean isEmpty() { return eta == null && remainingTime == null && remainingDistance == null; }
        public String toString() { return "eta=" + eta + " time=" + remainingTime + " dist=" + remainingDistance; }
    }

    /**
     * The road of a start instruction ("Head toward Mill Road" gives "Mill Road"): the dash has one short line, and
     * the road is what the rider needs. Any other text comes back as it is.
     */
    public static String startRoad(String title) {
        if (title == null) return null;
        java.util.regex.Matcher m = START.matcher(title.trim());
        return m.matches() ? m.group(1).trim() : title;
    }

    private static final Pattern CLOCK_PARTS = Pattern.compile("(\\d{1,2})[:h](\\d{2})\\s*(?:([AaPp])\\.?\\s?[Mm]\\b|([AaPp])\\b)?");

    /**
     * The time left until an arrival time ("8:59 AM", "20:59") as "12 min" / "1 hr 5 min", for a source that
     * gives the arrival time only (newer Google Maps: "Arrive 8:59 AM"). nowMinute = the minute of the day now.
     * An arrival time before now is tomorrow's. Null when the text is no clock time or the answer would be
     * more than 20 hours (a misread time must not show as a day's ride).
     */
    public static String timeUntil(String eta, int nowMinute) {
        if (eta == null) return null;
        java.util.regex.Matcher m = CLOCK_PARTS.matcher(eta);
        if (!m.find()) return null;
        int h = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2));
        if (min > 59 || h > 23) return null;
        // "8:59 PM", "8:59 p.m.", "8:59p"; a letter after a 24-hour time ("20:59 a ...") is a word, not a mark
        String mark = m.group(3) != null ? m.group(3) : m.group(4);
        if (mark != null && h >= 1 && h <= 12) {
            boolean pm = mark.equalsIgnoreCase("p");
            h = h % 12 + (pm ? 12 : 0);
        }
        int left = ((h * 60 + min - nowMinute) % 1440 + 1440) % 1440;
        if (left > 20 * 60) return null;
        return left < 60 ? left + " min" : left / 60 + " hr" + (left % 60 == 0 ? "" : " " + left % 60 + " min");
    }

    private static final Pattern TITLE_PARTS = Pattern.compile("^(.*?)\\s*[\\u00B7\\u2022\\u2219\\u22C5]\\s*(\\S.*)$");
    private static final Pattern ONTO = Pattern.compile("(?i)\\b(?:onto|toward|towards)\\s+(\\S.*)$");

    /**
     * A title that holds the distance and the instruction in one line ("450 ft · Turn right onto Mill Rd", newer
     * Google Maps, whose notification has no separate text): {"450 ft", "Turn right onto Mill Rd"}. Null for a
     * title of one piece or one whose first piece is no distance.
     */
    public static String[] splitTitle(String title) {
        if (title == null) return null;
        Matcher m = TITLE_PARTS.matcher(clean(title));
        if (!m.matches() || parseDistanceMeters(m.group(1)) < 0) return null;
        return new String[] {m.group(1).trim(), m.group(2).trim()};
    }

    /** The road an instruction leads onto ("Turn right onto Mill Rd" gives "Mill Rd"); without one, the instruction itself. */
    public static String roadOf(String instruction) {
        if (instruction == null) return null;
        Matcher m = ONTO.matcher(instruction.trim());
        if (!m.find()) return instruction.trim();
        // "onto the A1 N ramp", "onto Mill Rd." (a sentence's full stop, not the dots of "Rerouting...")
        String road = m.group(1).trim().replaceFirst("(?i)^the\\s+", "");
        if (road.endsWith(".") && !road.endsWith("..") && road.length() > 1) road = road.substring(0, road.length() - 1).trim();
        return road;
    }

    /** The title counts in feet or miles (true), in metres or kilometres (false); null when it names no unit. */
    public static Boolean inMiles(String distanceText) {
        if (distanceText == null) return null;
        String t = clean(distanceText).toLowerCase(java.util.Locale.ROOT);
        if (t.matches(".*\\d\\s*(ft|mi|feet|miles?)\\b.*")) return true;
        if (t.matches(".*\\d\\s*(m|km)\\b.*")) return false;
        return null;
    }

    /** "12 min · 4.5 mi · 10:42 AM ETA" in any order, separated by a middle dot, bullet, bar, dash or ", ". */
    public static Trip parseTrip(CharSequence text) {
        Trip t = new Trip();
        try {
            String all = clean(text);
            if (all.isEmpty()) return t;
            for (String tok : SEPARATOR.split(all)) {
                tok = tok.trim();
                if (tok.isEmpty()) continue;
                boolean etaWord = ETA_WORD.matcher(tok).find();
                if (etaWord || CLOCK.matcher(tok).find()) {
                    String e = ETA_WORD.matcher(tok).replaceAll("").trim();
                    if (t.eta == null && !e.isEmpty()) t.eta = e;
                } else if (DURATION.matcher(tok).find()) {
                    if (t.remainingTime == null) t.remainingTime = tok;
                } else if (DIST.matcher(tok).find()) {
                    if (t.remainingDistance == null) t.remainingDistance = tok;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return t;
    }
}
