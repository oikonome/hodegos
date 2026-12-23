package dev.hodegos.nav;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text parsing for navigation sources that only give display strings (the Google Maps notification):
 * "500 ft" / "0.3 mi" / "200 m" / "1,2 km" -> metres, and "12 min · 4.5 mi · 10:42 AM ETA" -> parts.
 * Tolerant: unknown input gives -1 / null fields, never an exception. Plain Java (JVM self-test).
 */
public final class NavText {
    private NavText() {}

    /**
     * The unit words, one group a unit in the order of {@link #PER}: English and the other Latin spellings, then the
     * other scripts (Chinese, Japanese, Korean, Cyrillic, Greek, Thai, Hebrew, Arabic, Persian, Urdu, Indian languages,
     * Georgian, Armenian, Khmer, Lao, Burmese, Amharic, Sinhala). The spellings are those of the Unicode locale data.
     * Left out on purpose: "mil", a mile in Turkish and ten kilometres in Swedish.
     */
    private static final String UNIT = "(?:(km|kilomet(?:er|re)s?" + "|\u516C\u91CC|\u5343\u7C73|\u30AD\u30ED(?:\u30E1\u30FC\u30C8\u30EB)?|\uD0AC\uB85C\uBBF8\uD130|\u043A\u043C"
            + "|\u03C7\u03BB\u03BC|\u0E01\u0E21|\u0E01\u0E34\u0E42\u0E25\u0E40\u0E21\u0E15\u0E23|\u05E7[\"\u05F4]\u05DE|\u0643\u0645"
            + "|\u0643\u064A\u0644\u0648\u0645\u062A\u0631|\u06A9\u06CC\u0644\u0648\u0645\u062A\u0631"
            + "|\u06A9\u0644\u0648 ?\u0645\u06CC\u0679\u0631|\u0915\u093F[.\u0970]? ?\u092E[\u0940\u093F]"
            + "|\u0915\u093F\u0932\u094B\u092E\u0940\u091F\u0930|\u0995\u09BF\u09AE\u09BF|\u0A95\u0ABF\u0AAE\u0AC0"
            + "|\u0B95\u0BBF\\.?\u0BAE\u0BC0|\u0C15\u0C3F\\.?\u0C2E\u0C40|\u0C95\u0CBF\\.?\u0CAE\u0CC0|\u0D15\u0D3F\\.?\u0D2E\u0D40"
            + "|\u10D9\u10DB|\u056F\u0574"
            + "|\u1782\u1798|\u1782\\.\u1798|\u1782\u17B8\u17A1\u17BC\u1798\u17C9\u17C2\u178F\u17D2\u179A|\u0E81\u0EA1"
            + "|\u0E81\u0EB4\u0EC2\u0EA5\u0EC1\u0EA1\u0EB1\u0E94|\u1000\u102E\u101C\u102D\u102F\u1019\u102E\u1010\u102C"
            + "|\u12AA\u121C|\u12AA\\.\u121C|\u12AA\u120E\u121C\u1275\u122D|\u0D9A\u0DD2\\.?\u0DB8\u0DD3"
            + "|\u0D9A\u0DD2\u0DBD\u0DDD\u0DB8\u0DD3\u0DA7\u0DBB\u0DCA|\u0A15\u0A3F\\.? ?\u0A2E\u0A40"
            + "|\u0A15\u0A3F\u0A32\u0A4B\u0A2E\u0A40\u0A1F\u0A30|\u0A95\u0ABF\\. ?\u0AAE\u0AC0"
            + "|\u0A95\u0ABF\u0AB2\u0ACB\u0AAE\u0AC0\u0A9F\u0AB0|\u0995\u09BF\\. ?\u09AE\u09BF"
            + "|\u0995\u09BF\u09B2\u09CB\u09AE\u09BF\u099F\u09BE\u09B0"
            + ")|(mi|miles?|millas?|milles?|milhas?|miglia|meilen?" + "|\u82F1\u91CC|\u54E9|\u30DE\u30A4\u30EB|\uB9C8\uC77C|\u043C\u0438(?:\u043B[\u044F\u044C\u0438\u0456])?"
            + "|\u043C\u0456\u043B\u0456|\u03BC\u03AF\u03BB(?:\u03B9\u03B1|\u03B9)?|\u0E44\u0E21\u0E25\u0E4C|\u05DE\u05D9\u05D9\u05DC"
            + "|\u0645\u064A\u0644|\u0645\u0627\u06CC\u0644|\u0645\u06CC\u0644|\u092E\u0940\u0932"
            + "|\u1798\u17C9\u17B6\u1799|\u0EC4\u0EA1(?:\u0EA5\u0ECC)?|\u1019\u102D\u102F\u1004\u103A|\u121B\u12ED\u120D"
            + "|\u0DC3\u0DD0\u0DAD(?:\u0DB4\u0DD4\u0DB8\u0DCA)?|\u0A2E\u0A40\u0A32|\u0AAE\u0ABE\u0A87\u0AB2"
            + "|\u09AE\u09BE\u0987\u09B2"
            + ")|(ft|feet|foot|pies?|pi|pieds?|piedi|fod|fot|fit" + "|p\u00E9s?|fu\u00DF|\u82F1\u5C3A|\u544E|\u30D5\u30A3\u30FC\u30C8|\uD53C\uD2B8|\u0444\u0442"
            + "|\u0444\u0443\u0442(?:\u043E\u0432|\u0430|\u0438|\u0456\u0432)?|\u03C0\u03B4|\u03C0\u03CC\u03B4\u03B9\u03B1"
            + "|\u0E1F\u0E38\u0E15|\u0642\u062F\u0645|\u0641\u0648\u062A|\u0641\u06CC\u0679|[\u092B\u095E]\u093C?\u0940\u091F"
            + "|\u17A0\u17D2\u179C\u17B8\u178F|\u0E9F(?:\u0EB8\u0E94)?|\u1015\u1031|\u132B\u121B|\u0D85\u0DA9\u0DD2"
            + "|\u0A2B\u0A41\u0A71\u0A1F|\u0AAB\u0AC2\u0A9F|\u09AB\u09C1\u099F"
            + ")|(yd|yards?|yardas?|verges?|vg|jardas?" + "|\u78BC|\u7801|\u30E4\u30FC\u30C9|\uC57C\uB4DC|\u044F\u0440\u0434(?:\u043E\u0432|\u0456\u0432|\u0430\u045E|\u0430)?"
            + "|\u03B3\u03C1\u03B4|\u0E2B\u0E25\u0E32|\u05D9\u05D0\u05E8\u05D3|\u064A\u0627\u0631\u062F\u0629|\u06CC\u0627\u0631\u062F"
            + "|\u1799\u17C9\u17B6\u178F|\u0EAB\u0EA5\u0EB2|\u1000\u102D\u102F\u1000\u103A|\u12EB\u122D\u12F5"
            + "|\u0DBA\u0DCF\u0DBB|\u0A17\u0A1C\u0A3C|\u0AB5\u0ABE\u0AB0|\u0997\u099C"
            + ")|(m|met(?:er|re)s?" + "|\u516C\u5C3A|\u7C73|\u30E1\u30FC\u30C8\u30EB|\uBBF8\uD130|\u043C|\u03BC(?:\u03AD\u03C4\u03C1\u03B1)?|\u0E21"
            + "|\u0E40\u0E21\u0E15\u0E23|\u05DE['\u05F3]?|\u05DE\u05D8\u05E8(?:\u05D9\u05DD)?|\u0645|\u0645\u062A\u0631"
            + "|\u0645\u06CC\u0679\u0631|\u092E\u0940(?:\u091F\u0930)?|\u09AE\u09BF|\u0AAE\u0AC0|\u0BAE\u0BC0|\u0C2E\u0C40|\u0CAE\u0CC0"
            + "|\u0D2E\u0D40|\u10DB|\u0574"
            + "|\u1798(?:\u17C9\u17C2\u178F\u17D2\u179A)?|\u0EA1|\u0EC1\u0EA1\u0EB1\u0E94|\u1019\u102E\u1010\u102C"
            + "|\u121C(?:\u1275\u122D)?|\u0DB8\u0DD3(?:\u0DA7\u0DBB\u0DCA)?|\u0A2E\u0A40(?:\u0A1F\u0A30)?"
            + "|\u0AAE\u0AC0\u0A9F\u0AB0|\u09AE\u09BF\u099F\u09BE\u09B0"
            + "))";
    private static final double[] PER = {1000, 1609.344, 0.3048, 0.9144, 1};     // metres
    private static final String NUM = "(\\d+(?:[.,]\\d+)*)\\s*", END = "(?![\\p{L}\\p{M}\\d])";
    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
    private static final Pattern DIST = Pattern.compile(NUM + UNIT + END, FLAGS);
    /** A text that is a distance and nothing else: "450 ft", "In 400 ft". Not "Turn right onto 8 Mile Rd". */
    private static final Pattern ONLY_DIST = Pattern.compile("(?:\\p{L}+\\s+)?" + NUM + UNIT + "[.\u0970]?", FLAGS);
    /** A text that begins with a distance, a word or two in front at most, and goes on: "In 400 ft turn left", "300 m sonra". */
    private static final Pattern LEAD_DIST = Pattern.compile("((?:\\p{L}[\\p{L}\\p{M}.]*\\s+){0,2})" + NUM + UNIT + END + "[.\u0970]?(.*)", FLAGS);
    /** Words after which a number belongs to a road's name: "onto 8 Mile Rd". */
    private static final Pattern ROAD_NEXT = Pattern.compile("(?i)\\b(?:onto|on|toward|towards|via)\\s");
    /** A number and one word, which is no unit known here. */
    private static final Pattern ONLY_NUMBER = Pattern.compile(NUM + "(\\p{L}[\\p{L}\\p{M}.'\"\u05F3\u05F4\u0970]{0,11})");
    private static final Pattern CLOCK = Pattern.compile("\\d{1,2}:\\d{2}");
    /** "20h05", "20 h 05" (Canadian French); not "1 h 05 min", which is a duration: no word for minutes may follow. */
    private static final Pattern CLOCK_H = Pattern.compile("(?<![\\d.,])([01]?\\d|2[0-3])\\s?[hH]\\s?([0-5]\\d)(?!\\d|[.,]\\d"
            + "|\\s?(?:m|mn|min\\p{L}*|menit|perc|dk|\u043C\u0438\u043D)(?!\\p{L}))", FLAGS);
    /** "20.05" (Danish, Finnish, Indonesian). A distance can look the same: {@link #clock} looks for a unit first. */
    private static final Pattern CLOCK_DOT = Pattern.compile("(?<![\\d.,])([01]?\\d|2[0-3])\\.([0-5]\\d)(?!\\d|[.,]\\d)");
    /** A time left; "1h10m" as a whole, or its "10m" would be taken for metres. */
    private static final Pattern DURATION = Pattern.compile("\\d+\\s*(?:h\\s?\\d{1,2}\\s?m|min|mins|minutes?|hrs?|hours?|h|days?|d|sec|secs|s"
            + "|\u5206[\u9418\u949F]?|\u5C0F[\u6642\u65F6]|\u6642\u9593|\uBD84|\uC2DC\uAC04|\u043C\u0438\u043D|\u0445\u0432"
            + "|\u0447(?:\u0430\u0441(?:\u0430|\u043E\u0432)?)?|\u0433\u043E\u0434|\u0433\u0430\u0434\u0437"
            + "|\u03BB(?:\u03B5\u03C0(?:\u03C4\u03AC|\u03C4\u03CC)?)?|\u03CE(?:\u03C1\u03B5\u03C2|\u03C1\u03B1)?|\u062F"
            + "|\u062F\u0642\u064A\u0642\u0629|\u062F\u0642\u0627\u0626\u0642|\u062F\u0642\u06CC\u0642\u0647|\u0633"
            + "|\u0633\u0627\u0639[\u0629\u062A]|\u0633\u0627\u0639\u0627\u062A|\u05D3\u05E7['\u05F3]?|\u05D3\u05E7\u05D5\u05EA"
            + "|\u05E9\u05E2['\u05F3]?|\u05E9\u05E2\u05D5\u05EA|\u05E9\u05E2\u05D4|\u092E\u093F(?:\u0928\u091F)?"
            + "|\u0918\u0902(?:\u091F[\u0947\u093E])?|\u0E19\u0E32\u0E17\u0E35|\u0E0A\u0E21|\u0E0A\u0E31\u0E48\u0E27\u0E42\u0E21\u0E07"
            + "|\u09AE\u09BF\u09A8\u09BF\u099F|\u0998\u09A3\u09CD\u099F\u09BE"
            + ")" + END, FLAGS);
    private static final Pattern ETA_WORD = Pattern.compile("(?i)\\b(?:ETA|arrive|arrival)\\b[:.]?");
    /** The first instruction of a route, before there is a distance: "Head toward Mill Road", "Head north on Mill Road". */
    private static final Pattern START = Pattern.compile("(?i)^head\\b.*?\\b(?:toward|towards|on|onto)\\s+(\\S.*)$");
    private static final Pattern SEPARATOR = Pattern.compile("\\s*[\\u00B7\\u2022\\u2219\\u22C5|\\n]\\s*|\\s+[-\\u2013\\u2014]\\s+|,\\s+");

    /** Non-breaking and thin spaces become plain spaces; null becomes "". */
    public static String clean(CharSequence s) {
        if (s == null) return "";
        return s.toString().replace('\u00A0', ' ').replace('\u202F', ' ').replace('\u2009', ' ').replace('\u2007', ' ').trim();
    }

    /** The text as the patterns read it: every script's digits as 0-9, the Arabic decimal signs, no direction marks. */
    private static String plain(CharSequence text) {
        String s = clean(text);
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 128) b.append(c);
            else if (Character.isDigit(c)) b.append(Character.digit(c, 10));
            else if (c == '\u066B') b.append('.');
            else if (c == '\u066C') b.append(',');
            else if (Character.getType(c) != Character.FORMAT) b.append(c);
        }
        String t = THOUSANDS.matcher(b.toString().trim()).replaceFirst("$1");
        return UNIT_FIRST.matcher(t).replaceFirst("$2 $1");
    }
    /** "1 000 pi" (French), "1'000 m" (Swiss): only at the start and right before a unit, or "Sortie 12 300 m" would be 12 km. */
    private static final Pattern THOUSANDS = Pattern.compile("^([1-9]\\d{0,2})[ '\u2019](?=\\d{3}(?:[.,]\\d+)?\\s*" + UNIT + END + ")", FLAGS);
    /** Sinhala writes the unit in front of the number. */
    private static final Pattern UNIT_FIRST = Pattern.compile("^([\u0D80-\u0DFF][\u0D80-\u0DFF.]*)\\s*(\\d+(?:[.,]\\d+)*)$");

    /** Which unit a match of {@link #UNIT} found, whose groups begin at first: an index into {@link #PER}. */
    private static int unit(Matcher m, int first) {
        for (int i = 0; i < PER.length; i++) if (m.group(first + i) != null) return i;
        throw new IllegalStateException();
    }

    /** The distance a title is or begins with. */
    private static final class Lead {
        int meters;
        double per;
        /** What follows it, "" when nothing does, and the text up to there. */
        String rest = "", distance;
    }

    /**
     * The distance a text is, or begins with; null when there is none, or when the number is part of a road's name
     * ("onto 8 Mile Rd", "8 Mile Rd", "300 M St"): a word with a capital letter follows, and the unit is written with
     * one too or is "mile". "300 m Richtung Berlin" is a distance.
     */
    private static Lead lead(String text) {
        String s = plain(text);
        Lead l = new Lead();
        Matcher m = ONLY_DIST.matcher(s);
        if (m.matches()) {
            l.per = PER[unit(m, 2)];
            l.meters = meters(m.group(1), l.per);
            l.distance = s;
            return l.meters < 0 ? null : l;
        }
        m = LEAD_DIST.matcher(s);
        if (!m.matches() || ROAD_NEXT.matcher(m.group(1)).find()) return null;
        String rest = m.group(8).trim();
        int u = unit(m, 3);
        String word = m.group(3 + u);
        if (!rest.isEmpty() && Character.isUpperCase(rest.codePointAt(0))
                && (Character.isUpperCase(word.codePointAt(0)) || word.equalsIgnoreCase("mile"))) return null;
        l.per = PER[u];
        l.meters = meters(m.group(2), l.per);
        l.distance = s.substring(0, m.start(8)).trim();
        l.rest = LEAD_SEPARATOR.matcher(rest).replaceFirst("");
        return l.meters < 0 ? null : l;
    }
    private static final Pattern LEAD_SEPARATOR = Pattern.compile("^[-\u2013\u2014,;:.\\s]+");

    private static int meters(String number, double per) {
        try {
            double r = number(number, per < 10) * per;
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

    /** The text as the patterns read it, its time of day written with a colon; null when it has none. */
    private static String clock(String text) {
        String s = plain(text);
        if (CLOCK.matcher(s).find()) return s;
        Matcher m = CLOCK_H.matcher(s);
        if (m.find()) return m.replaceFirst("$1:$2");
        if (DURATION.matcher(s).find() || DIST.matcher(s).find()) return null;
        m = CLOCK_DOT.matcher(s);
        return m.find() ? m.replaceFirst("$1:$2") : null;
    }

    /** Does the word stand in the text, not as a part of another word? */
    private static boolean hasWord(String text, String word) {
        String w = plain(word);
        return !w.isEmpty() && Pattern.compile("(?<![\\p{L}\\p{M}])" + Pattern.quote(w) + "(?![\\p{L}\\p{M}])", FLAGS).matcher(text).find();
    }

    private static final Pattern CLOCK_PARTS = Pattern.compile("(\\d{1,2}):(\\d{2})\\s*(?:([AaPp])\\.?\\s?[Mm]\\b|([AaPp])\\b)?");

    /**
     * The time left until an arrival time ("8:59 AM", "20:59") as "12 min" / "1 hr 5 min", for a source that
     * gives the arrival time only (newer Google Maps: "Arrive 8:59 AM"). nowMinute = the minute of the day now.
     * An arrival time before now is tomorrow's. Null when the text is no clock time or the answer would be
     * more than 20 hours (a misread time must not show as a day's ride).
     *
     * amPm = the phone's words for the two halves of the day when it uses the 12-hour clock, null when it uses the
     * 24-hour one. They may stand before or after the number. With the 12-hour clock and no word known here ("evening
     * 8:00" in Chinese) it is the next time the clock shows that; null when that is more than 10 hours away.
     */
    public static String timeUntil(String eta, int nowMinute, String[] amPm) {
        String text = eta == null ? null : clock(eta);
        if (text == null) return null;
        java.util.regex.Matcher m = CLOCK_PARTS.matcher(text);
        if (!m.find()) return null;
        int h = Integer.parseInt(m.group(1)), min = Integer.parseInt(m.group(2));
        if (min > 59 || h > 23) return null;
        // "8:59 PM", "8:59 p.m.", "8:59p"; a letter after a 24-hour time ("20:59 a ...") is a word, not a mark
        String mark = m.group(3) != null ? m.group(3) : m.group(4);
        if (mark != null && h >= 1 && h <= 12) {
            boolean pm = mark.equalsIgnoreCase("p");
            h = h % 12 + (pm ? 12 : 0);
        } else if (amPm != null && amPm.length == 2 && h <= 12) {
            boolean am = hasWord(text, amPm[0]), pm = hasWord(text, amPm[1]);
            if (am == pm) {
                int next = Math.floorMod(h * 60 + min - nowMinute, 720);
                return next > 10 * 60 ? null : duration(next);
            }
            h = h % 12 + (pm ? 12 : 0);
        }
        int left = ((h * 60 + min - nowMinute) % 1440 + 1440) % 1440;
        return left > 20 * 60 ? null : duration(left);
    }

    /** Faster than this over more than PLAUSIBLE_FAR_M, or slower for an hour or more: no ride to the destination. */
    private static final double PLAUSIBLE_MAX_KMH = 130, PLAUSIBLE_MIN_KMH = 20, PLAUSIBLE_FAR_M = 5000;

    /**
     * Can the time until this arrival be the time left for so many metres? Google Maps writes the arrival in the
     * destination's local time: across a time zone border {@link #timeUntil} is an hour off, and no time is
     * better than a wrong one. True when there is nothing to compare (no time, metres below 0).
     */
    public static boolean plausibleTime(String timeUntil, int metersLeft) {
        if (timeUntil == null || metersLeft < 0) return true;
        Matcher m = OWN_DURATION.matcher(timeUntil);
        if (!m.matches()) return true;
        int min = (m.group(1) == null ? 0 : 60 * Integer.parseInt(m.group(1))) + (m.group(2) == null ? 0 : Integer.parseInt(m.group(2)));
        double kmh = metersLeft * 0.06 / Math.max(1, min);
        return !(kmh > PLAUSIBLE_MAX_KMH && metersLeft > PLAUSIBLE_FAR_M || min >= 60 && kmh < PLAUSIBLE_MIN_KMH);
    }
    /** What {@link #duration} writes. */
    private static final Pattern OWN_DURATION = Pattern.compile("(?:(\\d+) hr)? ?(?:(\\d+) min)?");

    private static String duration(int left) {
        return left < 60 ? left + " min" : left / 60 + " hr" + (left % 60 == 0 ? "" : " " + left % 60 + " min");
    }

    private static final Pattern TITLE_PARTS = Pattern.compile("^(.*?)\\s*[\\u00B7\\u2022\\u2219\\u22C5]\\s*(\\S.*)$");
    private static final Pattern ONTO = Pattern.compile("(?i)\\bonto\\s+(\\S.*)$"), TOWARD = Pattern.compile("(?i)\\btowards?\\s+(\\S.*)$");

    /**
     * A title that holds the distance and the instruction in one line ("450 ft · Turn right onto Mill Rd", newer
     * Google Maps, whose notification has no separate text): {"450 ft", "Turn right onto Mill Rd"}. Null for a
     * title of one piece or one whose first piece is no distance.
     */
    public static String[] splitTitle(String title) {
        if (title == null) return null;
        Matcher m = TITLE_PARTS.matcher(clean(title));
        if (!m.matches() || lead(m.group(1)) == null) return null;
        return new String[] {m.group(1).trim(), m.group(2).trim()};
    }

    /** The road an instruction leads onto ("Turn right onto Mill Rd" gives "Mill Rd"); without one, the instruction itself. */
    public static String roadOf(String instruction) {
        if (instruction == null) return null;
        Matcher m = ONTO.matcher(instruction.trim());
        // "Take the ramp toward Lakeside and merge onto Route 9 E" leads onto Route 9 E: toward counts only without an onto
        if (!m.find() && !(m = TOWARD.matcher(instruction.trim())).find()) return instruction.trim();
        // "onto the A1 N ramp", "onto Mill Rd." (a sentence's full stop, not the dots of "Rerouting...")
        String road = m.group(1).trim().replaceFirst("(?i)^the\\s+", "");
        if (road.endsWith(".") && !road.endsWith("..") && road.length() > 1) road = road.substring(0, road.length() - 1).trim();
        return road;
    }

    /**
     * The text in two lines, broken at a space, or anywhere when its first word alone is too wide (Chinese, Japanese and
     * Thai have no spaces). The first line holds as much as fits; the second is the rest, which may still be too wide.
     */
    public static String[] twoLines(String text, double avail, java.util.function.ToDoubleFunction<String> width) {
        int space = -1, any = 0;
        for (int i = 0; i < text.length(); i += Character.charCount(text.codePointAt(i))) {
            if (i > 0 && width.applyAsDouble(text.substring(0, i).trim()) > avail) break;
            if (i > 0 && text.charAt(i) == ' ') space = i;
            if (Character.getType(text.codePointAt(i)) != Character.NON_SPACING_MARK) any = i;
        }
        int cut = space > 0 ? space : any;
        return new String[] {text.substring(0, cut).trim(), text.substring(cut).trim()};
    }

    /**
     * {the number, the unit word} of a title that is (or, before a middle dot, starts with) a number and one word this
     * class does not know as a unit; null for everything else. The word may as well be a street's ("42 Broadway"):
     * {@link UnitWatch} tells the two apart.
     */
    static String[] unknownUnit(String title) {
        if (title == null) return null;
        Matcher p = TITLE_PARTS.matcher(clean(title));
        String s = plain(p.matches() ? p.group(1) : title);
        Matcher m = ONLY_NUMBER.matcher(s);
        return m.matches() && lead(s) == null && !DURATION.matcher(s).find() ? new String[] {m.group(1), m.group(2)} : null;
    }

    /** What the title and the text of the notification say about the next turn. */
    public static final class Turn {
        /** Metres to the turn, -1 when the title has no distance or one in a unit not known here. */
        public int meters = -1;
        /** The distance as written, null when the title has none. */
        public String distanceText;
        /** The road after the turn, or the message to show; null when there is none. */
        public String road;
    }

    /**
     * title = the distance, or (newer Google Maps) distance and instruction in one line; text = the road, "" when there is none.
     * unknownUnit = the title's word is a unit, though not one known here ({@link UnitWatch}).
     * The road never holds a distance: the dash gets it as a picture, a new one at every change.
     */
    public static Turn turn(String title, String text, boolean unknownUnit) {
        Turn t = new Turn();
        String[] parts = splitTitle(title);
        Lead lead = lead(parts != null ? parts[0] : title);      // a number in a road's name ("onto 8 Mile Rd") is no distance
        if (lead != null) {
            t.meters = lead.meters;
            boolean whole = parts != null || !text.isEmpty() || lead.rest.isEmpty();
            t.distanceText = parts != null ? parts[0] : whole ? title : lead.distance;
            t.road = !text.isEmpty() ? text : parts != null ? roadOf(parts[1]) : whole ? null : roadOf(lead.rest);
            return t;
        }
        if (unknownUnit || !text.isEmpty() && unknownUnit(title) != null) {
            // the phone shows it as Maps wrote it
            Matcher p = TITLE_PARTS.matcher(clean(title));
            boolean two = p.matches();
            t.distanceText = two ? p.group(1).trim() : title;
            t.road = !text.isEmpty() ? text : two ? roadOf(p.group(2)) : null;
            return t;
        }
        // with no distance in the title (rerouting, searching for GPS, ...) the title is the message to show; at the
        // turn itself newer Google Maps drops the distance ("Turn right onto Mill Rd"): the road is taken from that too
        t.road = !text.isEmpty() ? text : !title.isEmpty() ? roadOf(startRoad(title)) : null;
        return t;
    }

    /** The distance counts in feet, yards or miles (true), in metres or kilometres (false); null when it names no unit. */
    public static Boolean inMiles(String distanceText) {
        Lead l = lead(distanceText);
        return l == null ? null : l.per != 1 && l.per != 1000;
    }

    /**
     * How much a time with an "h" looks like a time of day; 0: like a time left ("2 h 15"), which is written the same
     * way. Chosen, the strongest first: a word in front ("Arriv\u00E9e \u00E0 9 h 05"), an hour of 10 or more or with a zero
     * in front ("20 h 05", "09 h 05"; a ride of ten hours is rarer than an arrival after ten), no spaces ("9h05").
     */
    private static int timeOfDay(String text) {
        String s = plain(text);
        Matcher m = CLOCK_H.matcher(s);
        if (!m.find()) return 0;
        return (s.substring(0, m.start()).trim().isEmpty() ? 0 : 4) + (m.group(1).length() == 2 ? 2 : 0) + (m.group().indexOf(' ') < 0 ? 1 : 0);
    }

    /**
     * "12 min · 4.5 mi · 10:42 AM ETA" in any order, separated by a middle dot, bullet, bar, dash or ", ".
     * The arrival is the time with a colon or an arrival word; without one a time with an "h" ("20h45"), and last a
     * number with a dot ("20.45"), which can be a distance in a unit not known here. A time with an "h" beside a better
     * arrival is the time left; of two such times the first is, unless it looks more like a time of day.
     */
    public static Trip parseTrip(CharSequence text) {
        Trip t = new Trip();
        try {
            String all = clean(text);
            if (all.isEmpty()) return t;
            String h1 = null, h2 = null, dot = null;        // times written with an "h", and with a dot
            for (String tok : SEPARATOR.split(all)) {
                tok = tok.trim();
                if (tok.isEmpty()) continue;
                boolean etaWord = ETA_WORD.matcher(tok).find();
                if (etaWord || clock(tok) != null) {
                    String e = ETA_WORD.matcher(tok).replaceAll("").trim(), s = plain(tok);
                    if (e.isEmpty()) continue;
                    if (etaWord || CLOCK.matcher(s).find()) {
                        if (t.eta == null) t.eta = e;
                    } else if (CLOCK_H.matcher(s).find()) {
                        if (h1 == null) h1 = e;
                        else if (h2 == null) h2 = e;
                    } else if (dot == null) dot = e;
                } else if (DURATION.matcher(plain(tok)).find()) {
                    if (t.remainingTime == null) t.remainingTime = tok;
                } else if (DIST.matcher(plain(tok)).find()) {
                    if (t.remainingDistance == null) t.remainingDistance = tok;
                }
            }
            if (h1 != null) {
                boolean better = t.eta != null || dot != null && h2 == null;
                if (t.remainingTime != null) {
                    if (t.eta == null) t.eta = h1;
                } else if (h2 != null && !better) {
                    boolean swapped = timeOfDay(h1) > timeOfDay(h2);
                    t.eta = swapped ? h1 : h2;
                    t.remainingTime = swapped ? h2 : h1;
                } else if (better || timeOfDay(h1) == 0) t.remainingTime = h1;
                else t.eta = h1;
            }
            if (t.eta == null) t.eta = dot;
        } catch (RuntimeException ignored) {
        }
        return t;
    }
}
