package dev.hodegos;

import android.content.Context;
import android.util.Log;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.Regions;
import dev.hodegos.theme.Json;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Maps that come with the app from its store, as add-on packs fetched on demand. A pack holds the routing tiles of a rectangle of the world and their street names
 * (assets "osm/&lt;tile&gt;.rd5" and "osm/&lt;tile&gt;.names"); which tile is in which pack is the bundled
 * routing/packs.json. The user never sees a pack: they choose regions, the regions
 * are tiles, and a tile's pack is fetched for it.
 *
 * Only a build made for the store has the class that talks to the store ({@link #IMPL}); every other build
 * has none, and {@link #get} is null there.
 */
abstract class PackSource {
    static final String IMPL = "dev.hodegos.PlayPacks";
    private static final String TAG = DashService.TAG;

    interface Progress {
        /** Bytes of the pack that have arrived, of how many. */
        void at(long done, long total);
        boolean cancelled();
    }

    /**
     * Have the pack on the phone, waiting for it to arrive, and give the directory its files are in
     * (the "osm" files are directly in "osm" under it).
     * @throws IOException when the store refuses or fails; its message is for the screen
     */
    abstract File fetch(Context c, String pack, Progress p) throws IOException, InterruptedException;

    /** The pack is on the phone already: fetching it takes no more room. */
    abstract boolean here(Context c, String pack);

    /** The pack's files are copied to where the maps live: the store's copy can go. */
    abstract void remove(Context c, String pack);

    /** The store delivers a pack this large only over Wi-Fi. */
    static final class NeedsWifi extends IOException {
        NeedsWifi() { super("Google Play delivers a map this large only over Wi-Fi."); }
    }

    /** The store refused or failed; what that means for the download is decided by {@link Downloads#onStoreError}. */
    static final class StoreError extends IOException {
        /** The store's own error code, 0 = none given. */
        final int code;
        StoreError(int code, String message) { super(message); this.code = code; }
    }

    private static final Object lock = new Object();
    private static boolean looked;
    private static PackSource source;
    private static Map<String, String> packOf;
    private static Map<String, List<String>> tilesOf;
    private static Map<String, Long> namesBytes = new HashMap<>();
    private static long date;

    /** The store's pack delivery, or null in a build without it (or when the pack table is missing). */
    static PackSource get(Context c) {
        synchronized (lock) {
            if (!looked) {
                looked = true;
                try {
                    PackSource s = (PackSource) Class.forName(IMPL).getDeclaredConstructor().newInstance();
                    load(c);
                    source = s;
                } catch (ClassNotFoundException e) {
                    // a build without the store's library
                } catch (ReflectiveOperationException | IOException | RuntimeException e) {
                    Log.w(TAG, "map packs: " + e.getClass().getSimpleName());
                }
            }
            return source;
        }
    }

    private static void load(Context c) throws IOException {
        byte[] raw;
        try (InputStream in = c.getAssets().open("routing/packs.json")) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            raw = o.toByteArray();
        }
        Map<String, Object> root = Json.parseObject(new String(raw, StandardCharsets.UTF_8)), names = Json.obj(root, "names"), packs = Json.obj(root, "packs");
        if (packs == null) throw new IOException("no packs");
        Map<String, String> of = new HashMap<>();
        Map<String, List<String>> tiles = new HashMap<>();
        for (Map.Entry<String, Object> e : packs.entrySet()) {
            List<Object> list = Json.arr(Json.obj(e.getValue()), "tiles");
            if (list == null) continue;
            // only the tiles that are in this version's packs: any other tile is in no pack
            List<String> in = new ArrayList<>();
            for (Object t : list) in.add(String.valueOf(t));
            in = Downloads.shipped(in, names == null ? null : names.keySet());
            for (String t : in) of.put(t, e.getKey());
            tiles.put(e.getKey(), in);
        }
        packOf = of;
        tilesOf = tiles;
        Map<String, Long> nb = new HashMap<>();
        if (names != null) for (Map.Entry<String, Object> e : names.entrySet()) if (e.getValue() instanceof Number) nb.put(e.getKey(), ((Number) e.getValue()).longValue());
        namesBytes = nb;
        Object d = root.get("date");
        date = d instanceof Number ? ((Number) d).longValue() : 0;
    }

    /**
     * What fetching these tiles brings onto the phone: with packs, every tile of the pack of each tile that is
     * still to fetch (a pack is one download); without packs, the tiles as they are. For the size shown.
     */
    static java.util.Collection<String> whole(Context c, java.util.Collection<String> tiles, java.util.Set<String> have) {
        if (get(c) == null) return tiles;
        synchronized (lock) { return Downloads.withPacks(tiles, have, packOf, tilesOf); }
    }

    /** Size of a tile's street names in its pack; 0 when unknown or in a build without packs. */
    static long namesBytes(String tile) {
        synchronized (lock) {
            Long b = source == null ? null : namesBytes.get(tile);
            return b == null ? 0 : b;
        }
    }

    /** Size of a tile with its street names, as its pack holds them. */
    static long mapBytes(Regions r, String tile) { return (r == null ? 0 : r.tileBytes(tile)) + namesBytes(tile); }

    /** Street-name bytes of those of the tiles that are not in "have" yet, each counted once. */
    static long namesToDownload(Context c, java.util.Collection<String> tiles, java.util.Set<String> have) {
        if (get(c) == null) return 0;
        long sum = 0;
        for (String t : new java.util.HashSet<>(tiles)) if (have == null || !have.contains(t)) sum += namesBytes(t);
        return sum;
    }

    /**
     * Room needed on top of the maps themselves while they arrive: the biggest pack that is fetched for those of
     * the tiles not in "have" (the store's copy and ours exist together until the copy is done). 0 without packs.
     */
    static long spare(Context c, java.util.Collection<String> tiles, java.util.Set<String> have) {
        if (get(c) == null) return 0;
        Regions r = RoutingFiles.regions(c);
        synchronized (lock) { return Downloads.largestPack(tiles, have, packOf, tilesOf, t -> mapBytes(r, t)); }
    }

    /** When the maps in this version's packs were made (ms); 0 when unknown or in a build without packs. */
    static long date(Context c) {
        if (get(c) == null) return 0;
        synchronized (lock) { return date; }
    }

    /** The catalogue as far as this version's packs hold it (see {@link Regions#offered}); as it is in a build without packs. */
    static Regions offered(Context c, Regions all) {
        if (all == null || get(c) == null) return all;
        synchronized (lock) { return all.offered(packOf.keySet()); }
    }

    /** Tiles of the catalogue that are not in this version's packs. None in a build without packs. */
    static java.util.Collection<String> notShipped(Context c, Regions all) {
        if (all == null || get(c) == null) return new ArrayList<>();
        synchronized (lock) { return Downloads.minus(all.tileNames(), packOf.keySet()); }
    }

    /** The pack a tile is in; null when it is in none. */
    static String packOf(String tile) { synchronized (lock) { return packOf == null ? null : packOf.get(tile); } }

    /** The tiles of a pack. */
    static List<String> tilesOf(String pack) {
        synchronized (lock) {
            List<String> t = tilesOf == null ? null : tilesOf.get(pack);
            return t == null ? new ArrayList<>() : t;
        }
    }
}
