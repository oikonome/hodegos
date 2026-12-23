package dev.hodegos.route;

import dev.hodegos.theme.Json;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The download catalogue: countries and states with the routing tiles each needs, and how big every tile is.
 * Read from the two bundled assets routing/regions.json and routing/tiles.json.
 * Sizes are those of the day the list was made ({@link #listed}); the maps in the store's packs may be of
 * another day, so they are an estimate for the screen, not a checksum. Immutable. Plain Java.
 */
public final class Regions {
    public static final String COUNTRY = "country", STATE = "state";
    public static final String WORLD = "world", DEFAULT_COUNTRY = "usa";

    public static final class Region {
        public final String id, name, kind;
        /** For a state: its country's id; else null. */
        public final String parent;
        public final List<String> tiles;
        /** Download size of all its tiles. */
        public final long bytes;

        Region(String id, String name, String kind, String parent, List<String> tiles, long bytes) {
            this.id = id;
            this.name = name;
            this.kind = kind;
            this.parent = parent;
            this.tiles = tiles;
            this.bytes = bytes;
        }

        public boolean isCountry() { return COUNTRY.equals(kind); }
        @Override public String toString() { return name; }
    }

    /** Date of the list the sizes come from, as "YYYY-MM-DD". */
    public final String listed;
    private final Map<String, Long> sizes = new LinkedHashMap<>();
    private final Map<String, Region> byId = new LinkedHashMap<>();
    private final List<Region> all;
    private Region world;

    private Regions(String listed, List<Region> all) {
        this.listed = listed;
        this.all = Collections.unmodifiableList(all);
    }

    /** @throws Json.Error when either text is not the expected JSON */
    public static Regions parse(String regionsJson, String tilesJson) {
        Map<String, Object> t = Json.parseObject(tilesJson);
        Map<String, Object> tiles = Json.obj(t, "tiles");
        if (tiles == null) throw new Json.Error("tiles.json has no tiles");
        List<Region> list = new ArrayList<>();
        Regions r = new Regions(Json.str(t, "listed", ""), list);
        for (Map.Entry<String, Object> e : tiles.entrySet()) {
            if (e.getValue() instanceof Number && Rd5.southWest(e.getKey()) != null) r.sizes.put(e.getKey(), Math.max(0, ((Number) e.getValue()).longValue()));
        }
        List<Object> regions = Json.arr(Json.parseObject(regionsJson), "regions");
        if (regions == null) throw new Json.Error("regions.json has no regions");
        for (Object o : regions) {
            Map<String, Object> m = Json.obj(o);
            String id = Json.str(m, "id", null), name = Json.str(m, "name", null);
            List<Object> names = Json.arr(m, "tiles");
            if (id == null || name == null || names == null || r.byId.containsKey(id)) continue;
            List<String> ts = new ArrayList<>();
            for (int i = 0; i < names.size(); i++) {
                String n = Json.strAt(names, i);
                if (n != null && r.sizes.containsKey(n) && !ts.contains(n)) ts.add(n);     // only tiles that exist
            }
            if (ts.isEmpty()) continue;
            Region reg = new Region(id, name, STATE.equals(Json.str(m, "kind", COUNTRY)) ? STATE : COUNTRY, Json.str(m, "parent", null),
                    Collections.unmodifiableList(ts), r.bytes(ts));
            r.byId.put(id, reg);
            list.add(reg);
        }
        // every tile there is: found by its id, offered at the head of the country list, not one of all()
        List<String> every = new ArrayList<>(r.sizes.keySet());
        if (!every.isEmpty() && !r.byId.containsKey(WORLD)) {
            r.world = new Region(WORLD, "Entire world", COUNTRY, null, Collections.unmodifiableList(every), r.bytes(every));
            r.byId.put(WORLD, r.world);
        }
        return r;
    }

    /**
     * This catalogue as far as the app can deliver it: without the countries and states that have none of their
     * tiles in "shipped" (or under a tenth, by size: a strip along a neighbour's border), with sizes that count only those tiles, and with "Entire world" only when no country is
     * left out. A tile that is not shipped still exists. The catalogue as it is when "shipped" is empty or null.
     */
    public Regions offered(Set<String> shipped) {
        if (shipped == null || shipped.isEmpty()) return this;
        List<Region> list = new ArrayList<>();
        Regions r = new Regions(listed, list);
        for (Map.Entry<String, Long> e : sizes.entrySet()) r.sizes.put(e.getKey(), shipped.contains(e.getKey()) ? e.getValue() : 0L);
        boolean whole = true;
        for (Region g : all) {
            long there = r.bytes(g.tiles);
            if (there == 0 || there < g.bytes / 10) { whole &= !g.isCountry(); continue; }
            Region o = new Region(g.id, g.name, g.kind, g.parent, g.tiles, there);
            r.byId.put(o.id, o);
            list.add(o);
        }
        if (world != null && whole) {
            r.world = new Region(world.id, world.name, world.kind, null, world.tiles, r.bytes(world.tiles));
            r.byId.put(WORLD, r.world);
        }
        return r;
    }

    /** Every region: countries by name, each followed by its states. */
    public List<Region> all() { return all; }

    public Region byId(String id) { return byId.get(id); }

    /** "Entire world": every tile. Null when the catalogue has no tiles. */
    public Region world() { return world; }

    public List<Region> countries() {
        List<Region> out = new ArrayList<>();
        for (Region r : all) if (r.isCountry()) out.add(r);
        return out;
    }

    /** The states of a country, by name; empty for a country that is offered whole only. */
    public List<Region> statesOf(String countryId) {
        List<Region> out = new ArrayList<>();
        for (Region r : all) if (!r.isCountry() && countryId != null && countryId.equals(r.parent)) out.add(r);
        return out;
    }

    /**
     * A name for the area a tile covers, for a message like "map not downloaded: Florida": the state or province
     * that has the tile, else the country. Null when several share it (a place in New York City must not be called
     * Connecticut) and for a tile no region has.
     */
    public String nameFor(String tile) {
        Region state = null, country = null;
        for (Region r : all) {
            if (!r.tiles.contains(tile)) continue;
            if (r.isCountry() ? country != null : state != null) return null;
            if (r.isCountry()) country = r; else state = r;
        }
        if (state != null) return country == null || country.id.equals(state.parent) ? state.name : null;
        return country == null ? null : country.name;
    }

    /** True for a tile in the list (a tile of open ocean does not exist). */
    public boolean exists(String tile) { return sizes.containsKey(tile); }

    /** Size of one tile, 0 for a tile that does not exist. */
    public long tileBytes(String tile) {
        Long b = sizes.get(tile);
        return b == null ? 0 : b;
    }

    public int tileCount() { return sizes.size(); }

    /** Names of every tile in the list. */
    public Set<String> tileNames() { return Collections.unmodifiableSet(sizes.keySet()); }

    /** Download size of these tiles, each counted once. */
    public long bytes(Collection<String> tiles) { return bytesToDownload(tiles, null); }

    /** Download size of those of the tiles that are not in "have" yet, each counted once. */
    public long bytesToDownload(Collection<String> tiles, Set<String> have) {
        long sum = 0;
        Set<String> seen = new HashSet<>();
        for (String t : tiles) if (seen.add(t) && (have == null || !have.contains(t))) sum += tileBytes(t);
        return sum;
    }

    /** Size of the biggest of these tiles: the room an update needs, as files are replaced one at a time. */
    public long largestBytes(Collection<String> tiles) {
        long max = 0;
        if (tiles != null) for (String t : tiles) max = Math.max(max, tileBytes(t));
        return max;
    }

    /** Some of these tiles are on offer and some are not (see {@link #offered}). */
    public boolean partly(Collection<String> tiles) {
        boolean some = false, not = false;
        for (String t : tiles) if (exists(t)) { if (tileBytes(t) > 0) some = true; else not = true; }
        return some && not;
    }

    /** Of these tile names, the ones that exist (for "around me": the circle may reach into the sea). */
    public List<String> existing(Collection<String> tiles) {
        List<String> out = new ArrayList<>();
        for (String t : tiles) if (exists(t) && !out.contains(t)) out.add(t);
        return out;
    }
}
