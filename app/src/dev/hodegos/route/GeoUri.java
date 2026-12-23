package dev.hodegos.route;

import dev.hodegos.geo.Geo;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A destination handed over as text: "geo:52.1,5.2", "geo:0,0?q=52.1,5.2(Label)", "geo:52.1,5.2?z=15"
 * or plain "52.1, 5.2", also in degrees, minutes and seconds. Only coordinates: a "geo:0,0?q=some address" needs a place search and gives null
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
            GeoUri p = pair(s);
            Matcher d = DEGREES.matcher(s);
            return p == null && d.matches() ? ofDegrees(d) : p;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Text handed over by another app is read up to this length; the rest is ignored. */
    public static final int MAX_TEXT = 2000;
    private static final Pattern GEO_IN_TEXT = Pattern.compile("(?i)\\bgeo:[^\\s\"'<>]+");
    /** Two decimal numbers with a comma between them, each with a fraction ("12, 30 people" is not a place). */
    private static final Pattern PAIR_IN_TEXT = Pattern.compile("(?<![\\w.,+-])([-+]?\\d{1,3}\\.\\d{3,})\\s*,\\s*([-+]?\\d{1,3}\\.\\d{3,})(?![\\w]|\\.\\d)");

    /** A web link; one of Google Maps also without the "https://". */
    private static final Pattern LINK = Pattern.compile("(?i)(?:https?://|(?<![\\w./@-])(?:maps\\.google\\.[a-z.]{2,6}|(?:www\\.)?google\\.[a-z.]{2,6}/maps)(?=[/?#]))[^\\s\"<>]+");
    private static final Pattern GOOGLE_MAPS = Pattern.compile("(?i)^(?:https?://)?(?:maps\\.google\\.[a-z.]{2,6}|(?:www\\.)?google\\.[a-z.]{2,6}/maps)(?:[/?#:].*)?$");
    /** In the data of a Google Maps link: the pin of a place, and one stop of a route (longitude first). */
    private static final Pattern PIN = Pattern.compile("!3d([-+]?\\d{1,3}(?:\\.\\d+)?)!4d([-+]?\\d{1,3}(?:\\.\\d+)?)");
    private static final Pattern STOP = Pattern.compile("!2m2!1d([-+]?\\d{1,3}(?:\\.\\d+)?)!2d([-+]?\\d{1,3}(?:\\.\\d+)?)");

    /** The middle of the map in a Google Maps link. */
    private static final Pattern MIDDLE = Pattern.compile("(?:/@|[?&]ll=)([-+]?\\d{1,3}\\.\\d+,[-+]?\\d{1,3}\\.\\d+)");
    /** A place named by degrees, minutes and seconds: 40\u00B015'01.1"N 90\u00B045'00.4"W. */
    private static final Pattern DEGREES = Pattern.compile("(?<![\\w.,+-])" + dms(2) + "([NS])[\\s,]+" + dms(3) + "([EW])(?!\\w)");
    /** Straight, curly and prime marks. */
    private static String dms(int digits) { return "(\\d{1," + digits + "})\u00B0\\s*([0-5]?\\d)['\u2019\u2032]\\s*([0-5]?\\d(?:\\.\\d+)?)[\"\u201D\u2033]\\s*"; }

    private static final Pattern OPENSTREETMAP = Pattern.compile("(?i)^https?://(?:www\\.)?(?:openstreetmap\\.org|osm\\.org)(?:[/?#].*)?$");
    private static final Pattern APPLE_MAPS = Pattern.compile("(?i)^https?://maps\\.apple\\.com(?:[/?#].*)?$");

    /**
     * The first place in a shared text: the whole text as {@link #parse} reads it, else a "geo:" address in it,
     * else the first "latitude,longitude" with decimals ("Meet at 52.1234,5.4321") or in degrees, or map link that carries them
     * ({@link #ofLink}). Null when there is none. Never throws; only the first {@link #MAX_TEXT} characters are read.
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
            Matcher l = LINK.matcher(s);
            int from = 0;
            while (l.find()) {
                GeoUri u = firstPair(s.substring(from, l.start()));
                if (u == null) u = ofLink(l.group()).place;
                if (u != null) return u;
                from = l.end();
            }
            return firstPair(s.substring(from));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The first place written in numbers: decimal, or in degrees, minutes and seconds. */
    private static GeoUri firstPair(String s) {
        GeoUri first = null;
        int at = s.length();
        Matcher m = PAIR_IN_TEXT.matcher(s);
        while (first == null && m.find()) {
            double lat = Double.parseDouble(m.group(1)), lon = Double.parseDouble(m.group(2));
            if (Geo.valid(lat, lon)) { first = new GeoUri(lat, lon, null); at = m.start(); }
        }
        Matcher d = DEGREES.matcher(s);
        while (d.find() && d.start() < at) {
            GeoUri p = ofDegrees(d);
            if (p != null) return p;
        }
        return first;
    }

    private static GeoUri ofDegrees(Matcher d) {
        double lat = degrees(d, 1), lon = degrees(d, 5);
        return Geo.valid(lat, lon) ? new GeoUri(lat, lon, null) : null;
    }

    /**
     * What a web link leads to: a place, or the words of a map link that names its place without
     * coordinates. A Google Maps link also carries the middle of the sender's map and the start of the route: the
     * middle counts only when there is nothing else in the link, the start never.
     */
    private static Handover ofLink(String link) {
        // a link in a sentence: not the punctuation behind it
        String url = link.replaceFirst("[).,;!'\\]]+$", "");
        int hash = url.indexOf('#'), q = url.indexOf('?');
        String query = q < 0 ? "" : url.substring(q + 1, hash > q ? hash : url.length());
        String to = param(query, "destination", "daddr");
        if (to != null) to = to.replaceFirst("(?i)^.*(?:\\+|%20)to(?::|%3A)", "");        // "daddr=stop+to:destination"
        if (!GOOGLE_MAPS.matcher(url).matches()) {
            if (OPENSTREETMAP.matcher(url).matches()) {
                if (url.contains("/directions")) {
                    // "route=start;stop;destination" or "from=start&to=destination"; a route without an end gives nothing, not its start
                    String route = param(query, "route"), end = param(query, "to");
                    if (route != null) { route = decode(route); end = route.indexOf(';') < 0 ? null : route.substring(route.lastIndexOf(';') + 1); }
                    return words(end == null ? "" : end);
                }
                GeoUri pin = pair(param(query, "mlat") + "," + param(query, "mlon"));
                if (pin != null) return new Handover(pin, "", "");
            }
            GeoUri p = to == null ? null : words(to).place;
            // a route to a place in words: the coordinates in the link are its start
            if (p == null && to != null && (param(query, "saddr", "origin") != null || APPLE_MAPS.matcher(url).matches())) return words(to);
            return new Handover(p != null ? p : firstPair(decode(url)), "", "");
        }
        if (to != null) return words(to);
        String path = q < 0 ? url : url.substring(0, q), data = decode(url);
        int dir = path.indexOf("/dir/");
        if (dir >= 0) {
            // "/dir/start/stop/destination/@middle,zoom/data=...": the start may be empty, its slash is there
            String[] stops = path.substring(dir + 5).split("/");
            String last = "";
            int count = 0;
            for (int i = 0; i < stops.length && !stops[i].startsWith("@") && !stops[i].startsWith("data="); i++) {
                if (stops[i].isEmpty()) continue;
                count++;
                if (i > 0) last = stops[i];
            }
            // "/dir/destination": one stop alone is where to go; "/dir/start//" has an empty place for the destination
            if (count == 1 && last.isEmpty() && !path.startsWith("//", dir + 5 + stops[0].length())) last = stops[0];
            Handover named = words(last);
            if (named.empty() || named.place != null) return named;
            // the data has the stops' coordinates in their order, but may leave some out: then the last is not surely the destination
            GeoUri end = null;
            Matcher m = STOP.matcher(data);
            while (m.find()) { end = pair(m.group(2) + "," + m.group(1)); count--; }
            return count == 0 && end != null ? new Handover(end, "", "") : named;
        }
        GeoUri pin = null;
        Matcher m = PIN.matcher(data);
        while (m.find()) pin = pair(m.group(1) + "," + m.group(2));
        if (pin != null) return new Handover(pin, "", "");
        String name = param(query, "query", "q");
        for (String kind : new String[] {"/place/", "/search/"}) {
            int at = path.indexOf(kind);
            if (name == null && at >= 0) name = path.substring(at + kind.length()).split("/", 2)[0];
        }
        if (name != null && !name.isEmpty() && !name.startsWith("@")) return words(name);
        return new Handover(firstPair(data), "", "");
    }

    /** The value of the first of these parameters that is there and not empty, still encoded; else null. */
    private static String param(String query, String... names) {
        for (String n : names) for (String part : query.split("&")) {
            if (part.startsWith(n + "=") && part.length() > n.length() + 1) return part.substring(n.length() + 1);
        }
        return null;
    }

    /** A part of a map link that names a place: its coordinates, else the words to search for. */
    private static Handover words(String encoded) {
        String s = decode(encoded).replaceFirst("(?i)^\\s*loc:", "").replaceAll("^[\\s']+|[\\s']+$", "");
        GeoUri p = pair(s);
        if (p == null) p = firstPair(s);
        return p != null ? new Handover(p, "", "") : new Handover(null, "", Places.cleanQuery(s));
    }

    private static double degrees(Matcher m, int first) {
        double v = Double.parseDouble(m.group(first)) + Double.parseDouble(m.group(first + 1)) / 60 + Double.parseDouble(m.group(first + 2)) / 3600;
        return "SW".contains(m.group(first + 3)) ? -v : v;
    }

    /** The middle of the map in the first link that names its place in words; null without one, and for a route, whose middle is not its end. */
    private static GeoUri middle(String text) {
        Matcher l = LINK.matcher(text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text);
        while (l.find()) {
            if (ofLink(l.group()).query.isEmpty()) continue;
            String url = decode(l.group());
            Matcher m = MIDDLE.matcher(url);
            return GOOGLE_MAPS.matcher(url).find() && !url.contains("/dir/") && !url.contains("daddr=") && m.find() ? pair(m.group(1)) : null;
        }
        return null;
    }

    /**
     * The words to search for in what another app handed over without coordinates: the q= of a "geo:" address
     * ("geo:0,0?q=12+Mill+Road"), else the place a Google Maps link names, else the text itself without its web
     * links. One clean line ({@link Places#cleanQuery}); "" when there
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
            Matcher l = LINK.matcher(s);
            while (l.find()) {
                String named = ofLink(l.group()).query;
                if (!named.isEmpty()) return named;
            }
            return Places.cleanQuery(LINK.matcher(s).replaceAll(" "));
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
    public static Handover handover(boolean link, String text) { return handover(link, text, true); }

    /** search = the phone has a place search. Without one, the middle of the map in a link has to do for its words; the label says "Near". */
    public static Handover handover(boolean link, String text, boolean search) {
        try {
            if (text == null) return new Handover(null, "", "");
            GeoUri g;
            if (link) {
                String t = text.trim();
                if (t.length() > MAX_TEXT || !t.regionMatches(true, 0, "geo:", 0, 4)) return new Handover(null, "", "");
                g = parse(t);
            } else g = find(text);
            if (g != null) return new Handover(g, Places.externalLabel(g.label), "");
            String words = searchText(text);
            GeoUri near = search || words.isEmpty() ? null : middle(text);
            if (near == null) return new Handover(null, "", words);
            String name = Places.externalLabel(words);
            return new Handover(near, Places.cleanName("Near " + (name.isEmpty() ? "the shared place" : name)), "");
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
