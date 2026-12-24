package dev.hodegos.route;

import dev.hodegos.geo.Geo;
import dev.hodegos.theme.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The destinations the phone remembers: the last ten ("Recent") and the favourites (Home, Work and any the
 * user names). They stay on the phone, in the app's settings; "Clear recent" and "Clear all places" empty
 * them. The parked scooter is never kept as a recent place ({@link #PARKED}). Not thread-safe: the screen's
 * thread only. Plain Java.
 */
public final class Places {
    public static final int MAX_RECENT = 10, MAX_FAVOURITES = 30, MAX_NAME = 40;
    public static final String HOME = "Home", WORK = "Work";
    /** What a plan to the parked spot is called. Never stored: the spot moves, and "Forget" must leave nothing behind. */
    public static final String PARKED = "Parked scooter";
    /** Text handed over by another app for the search box is cut to this. */
    public static final int MAX_QUERY = 120;
    /** Two destinations closer than this are the same place. */
    public static final double SAME_M = 30;

    public static final class Place {
        public final String name;
        public final double lat, lon;

        public Place(String name, double lat, double lon) {
            this.name = cleanName(name);
            this.lat = lat;
            this.lon = lon;
        }

        public boolean valid() { return Geo.valid(lat, lon); }

        boolean near(double lat2, double lon2) { return Geo.distance(lat, lon, lat2, lon2) < SAME_M; }
    }

    private final List<Place> recent = new ArrayList<>(), favourites = new ArrayList<>();

    /** One line, trimmed, at most {@link #MAX_NAME} characters; "" for nothing. */
    public static String cleanName(String name) { return clean(name, MAX_NAME); }

    /**
     * One line of plain text: format characters (the invisible ones that turn text around or hide it, such as
     * U+202E), unassigned and private-use characters are dropped, control characters and any run of white space
     * become one space; trimmed and cut to max characters, never in the middle of a character pair.
     */
    public static String clean(String text, int max) {
        if (text == null) return "";
        String n = text.replaceAll("[\\p{Cf}\\p{Co}\\p{Cn}\\p{Cs}]+", "").replaceAll("[\\s\\p{Z}\\p{Cc}]+", " ").trim();
        if (n.length() > max) {
            int cut = max;
            if (cut > 0 && Character.isHighSurrogate(n.charAt(cut - 1))) cut--;
            n = n.substring(0, cut).trim().replaceAll("[,;:\\-\\s]+$", "");      // a cut never ends on a comma
        }
        return n;
    }

    /**
     * A name that only the app itself gives a place: Home, Work, the parked scooter. Compared after {@link #fold},
     * so an accented or full-width spelling ("H\u00F3me") counts too.
     */
    public static boolean reserved(String name) {
        String n = fold(cleanName(name));
        return n.equalsIgnoreCase(HOME) || n.equalsIgnoreCase(WORK) || n.equalsIgnoreCase(PARKED);
    }

    /** Compatibility forms taken apart and accents dropped: "\uFF28\u00F3me" becomes "Home". One clean line. */
    static String fold(String s) {
        if (s == null) return "";
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKD).replaceAll("\\p{M}+", "").replaceAll("\\s+", " ").trim();
    }

    /** Plain Latin letters, digits, spaces and common punctuation only. */
    static boolean plain(String s) { return s.matches("[A-Za-z0-9 .,'&()/#:+!?-]*"); }

    /**
     * The label of a place another app handed over: cleaned, and "" (the screen then shows the coordinates)
     * when it is one of the reserved names or could be made to look like one: after {@link #fold} it must be
     * plain Latin text, so letters of other scripts that look like Latin ones never reach the screen.
     */
    public static String externalLabel(String label) {
        String n = cleanName(label), f = fold(n);
        return n.isEmpty() || !plain(f) || reserved(n) ? "" : n;
    }

    /** What another app handed over for the search box: one clean line of at most {@link #MAX_QUERY} characters. */
    public static String cleanQuery(String text) { return clean(text, MAX_QUERY); }

    /** "52.1234, 5.4321": what a place without a name is called on the screen. */
    public static String coordinates(double lat, double lon) {
        return String.format(java.util.Locale.US, "%.4f, %.4f", lat, lon);
    }

    /** Newest first. */
    public List<Place> recent() { return new ArrayList<>(recent); }

    /** Home and Work first (when set), then the others in the order they were saved. */
    public List<Place> favourites() {
        List<Place> out = new ArrayList<>();
        Place h = favourite(HOME), w = favourite(WORK);
        if (h != null) out.add(h);
        if (w != null) out.add(w);
        for (Place p : favourites) if (p != h && p != w) out.add(p);
        return out;
    }

    public Place favourite(String name) {
        String n = cleanName(name);
        for (Place p : favourites) if (p.name.equalsIgnoreCase(n)) return p;
        return null;
    }

    /** A destination was navigated to: it goes to the top; the same place again replaces its older entry. */
    public void addRecent(String name, double lat, double lon) {
        if (!Geo.valid(lat, lon)) return;
        String n = cleanName(name);
        if (n.equalsIgnoreCase(PARKED)) return;
        for (int i = recent.size() - 1; i >= 0; i--) {
            Place p = recent.get(i);
            if (p.near(lat, lon)) {
                if (n.isEmpty()) n = p.name;        // keep the name the place had
                recent.remove(i);
            }
        }
        recent.add(0, new Place(n, lat, lon));
        while (recent.size() > MAX_RECENT) recent.remove(recent.size() - 1);
    }

    /**
     * Save a favourite under a name; one with that name already (Home, Work, or the user's own, whatever the
     * case of the letters) is replaced. False for no name, no place, or a full list.
     */
    public boolean setFavourite(String name, double lat, double lon) {
        String n = cleanName(name);
        if (n.isEmpty() || !Geo.valid(lat, lon)) return false;
        if (n.equalsIgnoreCase(HOME)) n = HOME; else if (n.equalsIgnoreCase(WORK)) n = WORK;
        Place old = favourite(n);
        if (old == null && favourites.size() >= MAX_FAVOURITES) return false;
        Place p = new Place(n, lat, lon);
        if (old != null) favourites.set(favourites.indexOf(old), p); else favourites.add(p);
        return true;
    }

    /** The favourite at another place that {@link #setFavourite} would replace; null when nothing is lost by saving. */
    public Place replacedBy(String name, double lat, double lon) {
        Place old = favourite(name);
        return old == null || old.near(lat, lon) ? null : old;
    }

    /** False when there is no favourite of the old name, the new name is empty, or another favourite has it. */
    public boolean renameFavourite(String oldName, String newName) {
        Place old = favourite(oldName);
        String n = cleanName(newName);
        if (old == null || n.isEmpty()) return false;
        if (n.equalsIgnoreCase(HOME)) n = HOME; else if (n.equalsIgnoreCase(WORK)) n = WORK;
        Place other = favourite(n);
        if (other != null && other != old) return false;
        favourites.set(favourites.indexOf(old), new Place(n, old.lat, old.lon));
        return true;
    }

    /** Why {@link #renameFavourite} would refuse, for the rename dialog; "" when it would not (or the favourite is gone). */
    public String renameRefused(String oldName, String newName) {
        Place old = favourite(oldName), other = favourite(newName);
        return cleanName(newName).isEmpty() ? "Type a name." : old != null && other != null && other != old ? "Another favorite has that name." : "";
    }

    public boolean deleteFavourite(String name) {
        Place p = favourite(name);
        return p != null && favourites.remove(p);
    }

    public void clearRecent() { recent.clear(); }

    /** Drop recent places called "Parked scooter" (kept by an older version). True when there were any. */
    public boolean removeParked() { return recent.removeIf(p -> p.name.equalsIgnoreCase(PARKED)); }

    /** Why {@link #setFavourite} would refuse: the list is full and this is not a name it already has. */
    public boolean favouritesFull(String name) { return favourite(name) == null && favourites.size() >= MAX_FAVOURITES; }

    public void clearAll() { recent.clear(); favourites.clear(); }

    public boolean isEmpty() { return recent.isEmpty() && favourites.isEmpty(); }

    // ---------------------------------------------------------------- stored form

    private static List<Object> write(List<Place> list) {
        List<Object> out = new ArrayList<>();
        for (Place p : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.name);
            m.put("lat", p.lat);
            m.put("lon", p.lon);
            out.add(m);
        }
        return out;
    }

    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("recent", write(recent));
        root.put("favourites", write(favourites));
        return Json.write(root);
    }

    private static void read(List<Object> from, List<Place> to, int max, boolean needName) {
        if (from == null) return;
        for (Object o : from) {
            Map<String, Object> m = Json.obj(o);
            if (m == null || to.size() >= max) continue;
            Place p = new Place(Json.str(m, "name", ""), Json.num(m, "lat", Double.NaN), Json.num(m, "lon", Double.NaN));
            if (!p.valid() || (needName && p.name.isEmpty())) continue;
            to.add(p);
        }
    }

    /** Never throws: damaged text gives what can be read of it. */
    public static Places parse(String json) {
        Places p = new Places();
        if (json == null || json.isEmpty()) return p;
        try {
            Map<String, Object> root = Json.parseObject(json);
            read(Json.arr(root, "recent"), p.recent, MAX_RECENT, false);
            List<Place> favs = new ArrayList<>();
            read(Json.arr(root, "favourites"), favs, MAX_FAVOURITES, true);
            for (Place f : favs) p.setFavourite(f.name, f.lat, f.lon);        // a name stays unique
            p.removeParked();
        } catch (RuntimeException e) {
            // damaged settings: start with what was read
        }
        return p;
    }
}
