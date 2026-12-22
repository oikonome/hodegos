package dev.hodegos.route;

import dev.hodegos.geo.Geo;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A destination handed over as text: "geo:52.1,5.2", "geo:0,0?q=52.1,5.2(Label)", "geo:52.1,5.2?z=15"
 * or plain "52.1, 5.2". Only coordinates: a "geo:0,0?q=some address" needs a place search and gives null
 * here; {@link #searchText} reads the words out of it for the search box. Never throws. Plain Java.
 */
public final class GeoUri {
    public final double lat, lon;
    /** The label in "(...)", or null. */
    public final String label;

    private GeoUri(double lat, double lon, String label) {
        this.lat = lat;
        this.lon = lon;
        this.label = label;
    }

    private static final String NUM = "([-+]?\\d{1,3}(?:\\.\\d+)?)";
    private static final Pattern PAIR = Pattern.compile("^\\s*" + NUM + "\\s*,\\s*" + NUM + "\\s*(?:,\\s*[-+]?\\d+(?:\\.\\d+)?\\s*)?(?:\\((.*)\\))?\\s*$");

    /** The place, or null when the text holds no usable coordinates. */
    public static GeoUri parse(String text) {
        if (text == null) return null;
        try {
            String s = text.trim();
            if (s.length() > 4 && s.regionMatches(true, 0, "geo:", 0, 4)) {
                s = s.substring(4);
                String query = null;
                int q = s.indexOf('?');
                if (q >= 0) { query = s.substring(q + 1); s = s.substring(0, q); }
                int semi = s.indexOf(';');              // ";crs=..;u=.." parameters
                if (semi >= 0) s = s.substring(0, semi);
                GeoUri fromQuery = null;
                if (query != null) for (String part : query.split("&")) {
                    if (part.startsWith("q=")) fromQuery = pair(decode(part.substring(2)));
                }
                if (fromQuery != null) return fromQuery;        // "geo:0,0?q=lat,lon(label)": the query is the place
                GeoUri p = pair(s);
                // geo:0,0 with a query we could not read is "search for this", not a place in the Gulf of Guinea
                if (p != null && p.lat == 0 && p.lon == 0 && query != null && query.contains("q=")) return null;
                return p;
            }
            return pair(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Text handed over by another app is read up to this length; the rest is ignored. */
    public static final int MAX_TEXT = 2000;
    private static final Pattern GEO_IN_TEXT = Pattern.compile("(?i)\\bgeo:[^\\s\"'<>]+");
    /** Two decimal numbers with a comma between them, each with a fraction ("12, 30 people" is not a place). */
    private static final Pattern PAIR_IN_TEXT = Pattern.compile("(?<![\\w.,+-])([-+]?\\d{1,3}\\.\\d{3,})\\s*,\\s*([-+]?\\d{1,3}\\.\\d{3,})(?![\\w]|\\.\\d)");

    /**
     * The first place in a shared text: the whole text as {@link #parse} reads it, else a "geo:" address in it,
     * else the first "latitude,longitude" with decimals ("Meet at 52.1234,5.4321" or a map link that carries
     * them). Null when there is none. Never throws; only the first {@link #MAX_TEXT} characters are read.
     */
    public static GeoUri find(String text) {
        if (text == null) return null;
        try {
            String s = text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text;
            GeoUri whole = parse(s);
            if (whole != null) return whole;
            Matcher g = GEO_IN_TEXT.matcher(s);
            while (g.find()) {
                GeoUri u = parse(g.group());
                if (u != null) return u;
            }
            Matcher m = PAIR_IN_TEXT.matcher(s);
            while (m.find()) {
                double lat = Double.parseDouble(m.group(1)), lon = Double.parseDouble(m.group(2));
                if (Geo.valid(lat, lon)) return new GeoUri(lat, lon, null);
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The words to search for in what another app handed over without coordinates: the q= of a "geo:" address
     * ("geo:0,0?q=12+Mill+Road"), else the text itself. One clean line ({@link Places#cleanQuery}); "" when there
     * is nothing to search for or the text holds coordinates after all. Never throws.
     */
    public static String searchText(String text) {
        if (text == null) return "";
        try {
            String s = (text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text).trim();
            if (find(s) != null) return "";
            if (s.length() >= 4 && s.regionMatches(true, 0, "geo:", 0, 4)) {
                int q = s.indexOf('?');
                if (q < 0) return "";
                String found = "";
                for (String part : s.substring(q + 1).split("&")) if (part.startsWith("q=")) found = decode(part.substring(2));
                return Places.cleanQuery(found);
            }
            return Places.cleanQuery(s);
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** What another app handed over comes down to: a place (with a label that is safe to show), or words to search for, or nothing. */
    public static final class Handover {
        /** The place, or null. */
        public final GeoUri place;
        /** The place's label as the screen may show it: cleaned, never one of the app's own names. "" for none. */
        public final String label;
        /** Words for the search box when there is no place; "" for none. */
        public final String query;

        Handover(GeoUri place, String label, String query) { this.place = place; this.label = label; this.query = query; }

        public boolean empty() { return place == null && query.isEmpty(); }
    }

    /**
     * Read what another app handed over: the address of a VIEW intent (link = true; only "geo:" addresses, read
     * whole) or the text of a SEND intent (the first place found in it). Never throws.
     */
    public static Handover handover(boolean link, String text) {
        try {
            if (text == null) return new Handover(null, "", "");
            GeoUri g;
            if (link) {
                String t = text.trim();
                if (t.length() > MAX_TEXT || !t.regionMatches(true, 0, "geo:", 0, 4)) return new Handover(null, "", "");
                g = parse(t);
            } else g = find(text);
            if (g != null) return new Handover(g, Places.externalLabel(g.label), "");
            return new Handover(null, "", searchText(text));
        } catch (RuntimeException e) {
            return new Handover(null, "", "");
        }
    }

    /**
     * The area handed to the phone's place search so that near matches come first: {south, west, north, east}.
     * Not centred on the phone: the position is first moved to the nearest whole degree, so the search service
     * learns the region (a box about 600 km high), never where in it the phone is.
     */
    public static double[] searchBox(double lat, double lon) {
        double cLat = Math.rint(lat), cLon = Math.rint(lon), dLat = 3, dLon = Math.min(20, Math.rint(3 / Math.max(0.15, Math.cos(Math.toRadians(cLat)))));
        return new double[] {Math.max(-90, cLat - dLat), Math.max(-180, cLon - dLon), Math.min(90, cLat + dLat), Math.min(180, cLon + dLon)};
    }

    private static GeoUri pair(String s) {
        Matcher m = PAIR.matcher(s);
        if (!m.matches()) return null;
        double lat = Double.parseDouble(m.group(1)), lon = Double.parseDouble(m.group(2));
        if (!Geo.valid(lat, lon)) return null;
        String label = m.group(3) == null || m.group(3).trim().isEmpty() ? null : m.group(3).trim();
        return new GeoUri(lat, lon, label);
    }

    /** Percent-decoding and "+" for a space; bad escapes are left as they are. */
    private static String decode(String s) {
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '+') { o.write(' '); continue; }
            if (c == '%' && i + 2 < s.length() && hex(s.charAt(i + 1)) >= 0 && hex(s.charAt(i + 2)) >= 0) {
                o.write(hex(s.charAt(i + 1)) * 16 + hex(s.charAt(i + 2)));
                i += 2;
                continue;
            }
            int cp = s.codePointAt(i);
            byte[] b = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            o.write(b, 0, b.length);
            if (Character.charCount(cp) == 2) i++;
        }
        return new String(o.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static int hex(char c) { return Character.digit(c, 16); }
}
