package dev.hodegos.route;

import dev.hodegos.theme.Json;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * What the user chose to keep on the phone: regions from the catalogue, "around me" circles and files fetched
 * for one route, each with the tiles it needs. Neighbouring choices share tiles; a tile is stored once and
 * goes only when the last choice that needs it goes (reference counting by lookup, nothing to get out of step).
 * Kept as one JSON text in the settings. Not thread-safe: the screen's thread only. Plain Java.
 */
public final class ChosenMaps {
    /** Id of the entry that collects files downloaded for a route ("the map for this area is missing"). */
    public static final String EXTRA = "extra";
    /** Ids of "around me" entries begin with this. */
    public static final String AROUND = "around-";
    public static final int MAX_ENTRIES = 300, MAX_NAME = 60;

    public static final class Entry {
        public final String id, name;
        public final List<String> tiles;

        Entry(String id, String name, List<String> tiles) {
            this.id = id;
            this.name = name;
            this.tiles = Collections.unmodifiableList(tiles);
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    /** In the order they were chosen. */
    public List<Entry> all() { return new ArrayList<>(entries.values()); }

    public Entry get(String id) { return entries.get(id); }

    /**
     * An entry's name for the screen: two circles of one size at different places have the same name, so those get
     * the day they were chosen, or the time too when that is the same day. day, time: how to write a moment (ms).
     */
    public String shownName(Entry e, LongFunction<String> day, LongFunction<String> time) {
        long at = chosenAt(e);
        if (at < 0) return e.name;
        boolean twice = false, sameDay = false;
        for (Entry o : entries.values()) {
            if (o == e || !o.name.equals(e.name)) continue;
            twice = true;
            long other = chosenAt(o);
            sameDay |= other >= 0 && day.apply(other).equals(day.apply(at));
        }
        return !twice ? e.name : e.name + ", " + (sameDay ? time : day).apply(at);
    }

    /** When an "around me" entry was chosen (ms), from its id; -1 for any other. */
    private static long chosenAt(Entry e) {
        if (!e.id.startsWith(AROUND)) return -1;
        try { return Long.parseLong(e.id.substring(AROUND.length())) * 1000; } catch (NumberFormatException x) { return -1; }
    }

    public boolean isEmpty() { return entries.isEmpty(); }

    private static List<String> clean(Collection<String> tiles) {
        Set<String> out = new LinkedHashSet<>();
        if (tiles != null) for (String t : tiles) if (t != null && Rd5.southWest(t) != null) out.add(t);
        return new ArrayList<>(out);
    }

    private static String cleanName(String name, String id) {
        String n = name == null ? "" : name.replaceAll("\\s+", " ").trim();
        if (n.isEmpty()) n = id;
        return n.length() > MAX_NAME ? n.substring(0, MAX_NAME) : n;
    }

    /** Choose (or choose again: the tiles are replaced) an entry. False for nothing to keep or a full list. */
    public boolean put(String id, String name, Collection<String> tiles) {
        List<String> ts = clean(tiles);
        if (id == null || id.isEmpty() || ts.isEmpty()) return false;
        if (!entries.containsKey(id) && entries.size() >= MAX_ENTRIES) return false;
        entries.put(id, new Entry(id, cleanName(name, id), ts));
        return true;
    }

    /** Add tiles to an entry (made when missing): the files fetched for routes collect in one. */
    public boolean extend(String id, String name, Collection<String> tiles) {
        Entry e = entries.get(id);
        Set<String> all = new LinkedHashSet<>();
        if (e != null) all.addAll(e.tiles);
        all.addAll(clean(tiles));
        return put(id, e != null ? e.name : name, all);
    }

    /** Every tile any choice needs, each once. */
    public Set<String> needed() {
        Set<String> out = new LinkedHashSet<>();
        for (Entry e : entries.values()) out.addAll(e.tiles);
        return out;
    }

    /** How many choices need this tile. */
    public int references(String tile) {
        int n = 0;
        for (Entry e : entries.values()) if (e.tiles.contains(tile)) n++;
        return n;
    }

    /** The tiles of this entry that no other choice needs: what deleting it would free. Empty for an unknown id. */
    public List<String> onlyNeededBy(String id) {
        List<String> out = new ArrayList<>();
        Entry e = entries.get(id);
        if (e != null) for (String t : e.tiles) if (references(t) == 1) out.add(t);
        return out;
    }

    /** Un-choose an entry. Returns the tiles to delete from the phone: its own that no other choice needs. */
    public List<String> remove(String id) {
        List<String> gone = onlyNeededBy(id);
        entries.remove(id);
        return gone;
    }

    /** Files on the phone that no choice accounts for (left by an older version, or copied in by hand). */
    public List<String> orphans(Collection<String> installed) {
        Set<String> need = needed();
        List<String> out = new ArrayList<>();
        if (installed != null) for (String t : installed) if (!need.contains(t) && !out.contains(t)) out.add(t);
        return out;
    }

    /** Of an entry's tiles, the ones not on the phone (it is complete when this is empty). */
    public List<String> missing(String id, Set<String> installed) {
        List<String> out = new ArrayList<>();
        Entry e = entries.get(id);
        if (e != null) for (String t : e.tiles) if (installed == null || !installed.contains(t)) out.add(t);
        return out;
    }

    // ---------------------------------------------------------------- stored form

    public String toJson() {
        List<Object> list = new ArrayList<>();
        for (Entry e : entries.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id);
            m.put("name", e.name);
            m.put("tiles", new ArrayList<Object>(e.tiles));
            list.add(m);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("chosen", list);
        return Json.write(root);
    }

    /** Never throws: text that is not what {@link #toJson} wrote gives what can be read of it, or nothing. */
    public static ChosenMaps parse(String json) {
        ChosenMaps c = new ChosenMaps();
        if (json == null || json.isEmpty()) return c;
        try {
            List<Object> list = Json.arr(Json.parseObject(json), "chosen");
            if (list != null) for (Object o : list) {
                Map<String, Object> m = Json.obj(o);
                List<Object> ts = Json.arr(m, "tiles");
                if (m == null || ts == null) continue;
                List<String> names = new ArrayList<>();
                for (int i = 0; i < ts.size(); i++) names.add(Json.strAt(ts, i));
                c.put(Json.str(m, "id", null), Json.str(m, "name", null), names);
            }
        } catch (RuntimeException e) {
            // damaged settings: start with what was read
        }
        return c;
    }
}
