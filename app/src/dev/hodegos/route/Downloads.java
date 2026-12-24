package dev.hodegos.route;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;

/**
 * The decisions of the map download, free of Android and of the network so tools/selftest.sh covers them: in
 * which order a queue is worked, how often and how slowly a failed file is tried again, which tiles are not
 * asked for again, when the user is asked first, and how sizes are written. The Android side (MapDownloader)
 * does the I/O and nothing else.
 *
 * Maps come as the store's packs. The parts that fetch single files over HTTP (names address, User-Agent,
 * continuing a file, HTTP errors, Retry-After) are not used by the app in this version; they are kept with their tests.
 */
public final class Downloads {
    private Downloads() {}

    /** A file being downloaded has this after its name; it gets its real name only when complete and checked. */
    public static final String PART = ".part";
    /** Above this size the user confirms first. */
    public static final long CONFIRM_BYTES = 500L * 1024 * 1024;
    /** Kept free on the phone besides what the download needs. */
    public static final long SPARE_BYTES = 50L * 1024 * 1024;
    /** Tries per file after the first one. */
    public static final int MAX_RETRIES = 3;
    /** Waits before those tries: after an HTTP "busy" answer (not used by the app, see {@link #onHttpError}), and after other failures. */
    static final long[] BUSY_WAIT_MS = {30_000, 60_000, 120_000}, ERROR_WAIT_MS = {5_000, 15_000, 45_000};
    /** The longest wait before a next try; a kept wait that lies further ahead is ignored (the clock was changed). */
    public static final long MAX_RETRY_AFTER_MS = 5 * 60_000L;
    /** The limit of {@link #bodyLimit} for a file of unknown size (the biggest tile is a quarter of this). Not used by the app since maps come as packs; kept with its tests. */
    public static final long MAX_UNSIZED_BYTES = 1L << 30;
    /** How often the room on the phone would be looked at again while writing. Not used since maps come as packs. */
    public static final long SPACE_CHECK_BYTES = 16L * 1024 * 1024;

    /**
     * Always empty: street names ("&lt;tile&gt;.names", see {@link Names}) are not downloaded on their own. They
     * come with the store's map packs, or the user adds the files.
     */
    public static final String NAMES_BASE_URL = "";
    /** The most a names file could be. Not used since maps come as packs. */
    public static final long NAMES_MAX_BYTES = 256L * 1024 * 1024;

    /** Always null, as {@link #NAMES_BASE_URL} is empty: names are not downloaded on their own. */
    public static String namesUrl(String tile) { return namesUrl(NAMES_BASE_URL, tile); }

    /** The address of a tile's names file under a base; null unless the base is an https address. The app has no base; kept with its tests. */
    public static String namesUrl(String base, String tile) {
        if (base == null || !base.startsWith("https://") || base.length() <= "https://".length()) return null;
        return base + (base.endsWith("/") ? "" : "/") + Names.fileName(tile);
    }

    public static String namesPartName(String tile) { return Names.fileName(tile) + PART; }

    /** "Street names: yes" / "Street names: no" for a map on the phone. */
    public static String namesMark(boolean has) { return "Street names: " + (has ? "yes" : "no"); }

    /** The same for a map of several files, "with" of "of" of which have names: yes, partly or no. */
    public static String namesMark(int with, int of) { return with > 0 && with < of ? "Street names: partly" : namesMark(with > 0 && with >= of); }

    /** A map this old is worth updating: roads change, and new versions of the app bring newer maps. */
    public static final long UPDATE_AFTER_MS = 92L * 24 * 60 * 60 * 1000;
    public static final String MSG_UPDATE = "Over 3 months old. An update is available.";

    /** Whether a map last written at "modified" gets the update note at "now"; never for an unknown or future date. */
    public static boolean updateDue(long modified, long now) {
        return modified > 0 && modified <= now && now - modified > UPDATE_AFTER_MS;
    }

    public static String partName(String tile) { return Rd5.fileName(tile) + PART; }

    /** The tile a complete map file belongs to ("E5_N45.rd5", "E5_N45.names"); null for a half-downloaded one and anything else. */
    public static String tileOfFile(String name) {
        if (name == null) return null;
        for (String end : new String[] {Rd5.SUFFIX, Names.SUFFIX}) {
            if (!name.endsWith(end)) continue;
            String tile = name.substring(0, name.length() - end.length());
            if (Rd5.southWest(tile) != null) return tile;
        }
        return null;
    }

    /** "Hodegos/1.0 (Android)": says what is asking, nothing about the phone or its user. Not used by the app since maps come as packs; kept with its tests. */
    public static String userAgent(String appVersion) {
        String v = appVersion == null ? "" : appVersion.replaceAll("[^0-9A-Za-z.]", "");
        return "Hodegos/" + (v.isEmpty() ? "0" : v) + " (Android)";
    }

    // ---------------------------------------------------------------- the queue

    /**
     * The files to fetch, in working order: names that are not tiles and duplicates dropped; tiles already on
     * the phone dropped unless this is an update; the ones with a half-downloaded file first (finish what was
     * begun), then the rest as given.
     */
    public static List<String> order(Collection<String> wanted, Set<String> installed, Set<String> partial, boolean update) {
        Set<String> first = new LinkedHashSet<>(), rest = new LinkedHashSet<>();
        if (wanted != null) for (String t : wanted) {
            if (t == null || Rd5.southWest(t) == null) continue;
            if (!update && installed != null && installed.contains(t)) continue;
            if (partial != null && partial.contains(t)) first.add(t); else rest.add(t);
        }
        List<String> out = new ArrayList<>(first);
        out.addAll(rest);
        return out;
    }

    /** A queue with more files added behind it, each tile once. */
    public static List<String> merge(List<String> queue, List<String> more) {
        Set<String> all = new LinkedHashSet<>();
        if (queue != null) all.addAll(queue);
        if (more != null) all.addAll(more);
        return new ArrayList<>(all);
    }

    // ---------------------------------------------------------------- continuing a file over HTTP (not used by the app since maps come as packs; kept with its tests)

    /** What to do with the body of an HTTP answer. Not used by the app since maps come as packs; kept with its tests. */
    public enum Start {
        /** Write it behind what is there (206 that continues at our offset). */
        APPEND,
        /** Throw away what is there and write it from the beginning (200: the whole file). */
        RESTART,
        /** Nothing to fetch: the copy on the phone is current (304). */
        CURRENT,
        /** The range asked for does not exist (416): delete the part and ask again from the beginning, unless the part is the whole file ({@link #wholeOn416}). */
        DROP_PART,
        /** Not an answer with a file in it: see {@link #onHttpError}. */
        ERROR
    }

    public static final class Plan {
        public final Start how;
        /** The size the finished file must have; -1 = not given. */
        public final long total;

        Plan(Start how, long total) { this.how = how; this.total = total; }
    }

    /** The first byte to ask for: the length of the part file, 0 when there is none. Not used by the app since maps come as packs; kept with its tests. */
    public static long resumeOffset(long partLength) { return Math.max(0, partLength); }

    /**
     * What an answer means for a request that asked for the bytes from "offset" on (0 = the whole file).
     * Not used by the app since maps come as packs; kept with its tests.
     *
     * @param contentLength the Content-Length header, -1 = none
     * @param contentRange  the Content-Range header ("bytes 100-999/1000"), or null
     */
    public static Plan onResponse(int code, long offset, long contentLength, String contentRange) {
        if (code == 304) return new Plan(Start.CURRENT, -1);
        if (code == 200) return new Plan(Start.RESTART, contentLength >= 0 ? contentLength : -1);
        if (code == 206) {
            long[] r = range(contentRange);
            // a 206 that does not start where our file ends cannot be stitched on: begin again
            if (r == null || r[0] != offset) return new Plan(Start.DROP_PART, -1);
            long total = r[2] >= 0 ? r[2] : contentLength >= 0 ? offset + contentLength : -1;
            if (total >= 0 && contentLength >= 0 && offset + contentLength != total) return new Plan(Start.DROP_PART, -1);
            return new Plan(Start.APPEND, total);
        }
        if (code == 416) return new Plan(Start.DROP_PART, -1);
        return new Plan(Start.ERROR, -1);
    }

    /** {first, last, total} of "bytes 100-999/1000" (total -1 for "*"); null when it is not that. */
    static long[] range(String contentRange) {
        if (contentRange == null) return null;
        try {
            String s = contentRange.trim().toLowerCase(Locale.US);
            if (!s.startsWith("bytes")) return null;
            s = s.substring(5).trim();
            int dash = s.indexOf('-'), slash = s.indexOf('/');
            if (dash <= 0 || slash < dash) return null;
            long first = Long.parseLong(s.substring(0, dash).trim()), last = Long.parseLong(s.substring(dash + 1, slash).trim());
            String t = s.substring(slash + 1).trim();
            long total = t.equals("*") ? -1 : Long.parseLong(t);
            if (first < 0 || last < first || (total >= 0 && last >= total)) return null;
            return new long[] {first, last, total};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "bytes &#42;/1000" of a 416 answer: the size of the whole file; -1 when the header does not say. Not used by the app since maps come as packs; kept with its tests. */
    public static long unsatisfiedTotal(String contentRange) {
        if (contentRange == null) return -1;
        try {
            String s = contentRange.trim().toLowerCase(Locale.US);
            if (!s.startsWith("bytes")) return -1;
            s = s.substring(5).trim();
            if (!s.startsWith("*")) return -1;
            s = s.substring(1).trim();
            if (!s.startsWith("/")) return -1;
            s = s.substring(1).trim();
            if (s.isEmpty() || s.length() > 18) return -1;
            for (int i = 0; i < s.length(); i++) if (s.charAt(i) < '0' || s.charAt(i) > '9') return -1;
            return Long.parseLong(s);
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /**
     * Is a part file the whole file already (the app ended between the last byte and the rename)? Only when it
     * is exactly as long as announced when the part was begun; -1 or 0 = not announced.
     * Not used by the app since maps come as packs; kept with its tests.
     */
    public static boolean wholePart(long partLength, long announcedTotal) { return partLength > 0 && announcedTotal > 0 && partLength == announcedTotal; }

    /** A part file longer than the file can be is no beginning of it. Not used by the app since maps come as packs; kept with its tests. */
    public static boolean overlongPart(long partLength, long announcedTotal) { return announcedTotal > 0 && partLength > announcedTotal; }

    /**
     * A 416 answer to "the bytes from the end of my part on": is the part the whole file? Yes when it is
     * exactly as long as the size in the answer, else the one announced earlier.
     * Not used by the app since maps come as packs; kept with its tests.
     */
    public static boolean wholeOn416(long partLength, long announcedTotal, String contentRange) {
        long n = unsatisfiedTotal(contentRange);
        return n >= 0 ? partLength > 0 && partLength == n : wholePart(partLength, announcedTotal);
    }

    /**
     * Room an answer needs on the phone. A file sent from the beginning needs all of itself (the old part is
     * deleted first and must not be counted as used), a continued one what is left.
     * Not used by the app since maps come as packs; kept with its tests.
     */
    public static long roomFor(Start how, long total, long offset) {
        if (total <= 0) return 0;
        return how == Start.APPEND ? Math.max(0, total - Math.max(0, offset)) : total;
    }

    /**
     * The most bytes a file may have: what was announced, else about twice the catalogue's size (the
     * tiles grow slowly), else {@link #MAX_UNSIZED_BYTES}. A body that goes on beyond it is not a tile.
     * Not used by the app since maps come as packs; kept with its tests.
     */
    public static long bodyLimit(long total, long catalogueBytes) {
        if (total > 0) return total;
        if (catalogueBytes > 0) return Math.max(2 * catalogueBytes, catalogueBytes + 32L * 1024 * 1024);
        return MAX_UNSIZED_BYTES;
    }

    /** May the part file get its real name? Only with exactly the size announced (and something in it). Not used by the app since maps come as packs; kept with its tests. */
    public static boolean complete(long fileLength, long total) { return fileLength > 0 && (total < 0 || fileLength == total); }

    // ---------------------------------------------------------------- failures

    public enum Action {
        /** Ask for the same file again after {@link Verdict#waitMs}. */
        RETRY,
        /** Leave this file out and go on with the next (no pack has it). */
        SKIP,
        /** End the whole download now; what is left stays queued for a later "Resume". */
        STOP,
        /** No network: wait for it without counting a try. */
        PAUSE
    }

    public static final class Verdict {
        public final Action action;
        public final long waitMs;
        /** One short sentence for the screen; never a file name. */
        public final String message;

        Verdict(Action action, long waitMs, String message) { this.action = action; this.waitMs = waitMs; this.message = message; }
    }

    /** A verdict for something only the phone can see: no room left, a file that fails its check. */
    public static Verdict local(Action action, long waitMs, String message) { return new Verdict(action, Math.max(0, waitMs), message); }

    public static final String MSG_REFUSED = "The map server refused the download. Try again later.",
            MSG_BUSY = "The map server is busy. Try again later.", MSG_FAILED = "The download failed. Check your internet.",
            MSG_NO_NETWORK = "Waiting for the internet", MSG_FULL = "Not enough storage. Free up space or pick a smaller area.", MSG_BAD = "A map arrived damaged. Try again.",
            MSG_GONE = "This map is not available right now.", MSG_WIFI = "Waiting for Wi-Fi", MSG_STORE_WIFI = "Google Play sends this map only over Wi-Fi.",
            MSG_STORE_OPEN = "Google Play starts a download only while Hodegos is open. Resume it in Offline maps.";

    /**
     * What a download waits for before its next pack, null = nothing. The store's own demand for Wi-Fi is said apart
     * from the user's "Wi-Fi only": switching that off does not help there, so "Use mobile data" is not offered.
     */
    public static String waitsFor(boolean networkUp, boolean userWaitsForWifi, boolean storeWaitsForWifi) {
        return !networkUp ? MSG_NO_NETWORK : storeWaitsForWifi ? MSG_STORE_WIFI : userWaitsForWifi ? MSG_WIFI : null;
    }

    /**
     * An HTTP answer that is not the file. Not used by the app since maps come as packs; kept with its tests.
     *
     * @param failures   failed tries of this file before this one (0 for the first failure)
     * @param retryAfter the Retry-After header, or null
     */
    public static Verdict onHttpError(int code, int failures, String retryAfter) { return onHttpError(code, failures, retryAfter, System.currentTimeMillis()); }

    /** @param nowMs the time, for a Retry-After that names a date */
    public static Verdict onHttpError(int code, int failures, String retryAfter, long nowMs) {
        if (code == 403 || code == 401) return new Verdict(Action.STOP, 0, MSG_REFUSED);
        if (code == 404 || code == 410) return new Verdict(Action.SKIP, 0, MSG_GONE);
        boolean busy = code == 429 || code == 503;
        if (failures >= MAX_RETRIES) return new Verdict(Action.STOP, 0, busy ? MSG_BUSY : MSG_FAILED);
        long[] waits = busy ? BUSY_WAIT_MS : ERROR_WAIT_MS;
        long wait = waits[Math.min(Math.max(0, failures), waits.length - 1)];
        if (busy) {
            long asked = retryAfterMs(retryAfter, nowMs);
            // asked to wait longer than a running download does: stop, the user resumes later
            if (asked > MAX_RETRY_AFTER_MS) return new Verdict(Action.STOP, 0, MSG_BUSY);
            wait = Math.max(wait, asked);
        }
        return new Verdict(Action.RETRY, wait, busy ? MSG_BUSY : MSG_FAILED);
    }

    /** Setup, while no map is on the phone yet: what the download is doing. message = why it waits or stopped, "" for no reason. */
    public static String setupNote(boolean waiting, boolean stopped, String message) {
        if (!waiting && !stopped) return "The map is downloading.";
        String why = message.isEmpty() || message.endsWith(".") ? message : message + ".";
        if (stopped) return ("Download stopped. " + why).trim();
        return why.isEmpty() ? "Download paused." : why;
    }

    /**
     * Offline maps, for a screen reader: why the download waits or stopped, "" while it runs or there is none. A
     * wait for Wi-Fi is over once "Wi-Fi only" is off: the download just has not looked again yet.
     */
    public static String stuckNote(boolean waiting, boolean stopped, String message, boolean wifiOnly) {
        if (waiting && !wifiOnly && MSG_WIFI.equals(message)) return "";
        return waiting || stopped ? setupNote(waiting, stopped, message) : "";
    }

    /** The last step of setup: what is missing for directions, "" with a map on the phone. */
    public static String setupMissing(int installed, int pending) {
        return installed > 0 ? "" : pending > 0 ? "Offline map not downloaded yet: no directions." : "No offline maps yet: no directions.";
    }

    /** A build without a store: the routing files to add for these tiles, by name; "" when none is missing. */
    public static String filesToAdd(List<String> missing) {
        if (missing.isEmpty()) return "";
        StringBuilder names = new StringBuilder();
        for (String t : missing) names.append(names.length() == 0 ? "" : ", ").append(Rd5.fileName(t));
        return (missing.size() == 1 ? "Missing map file: " : "Missing map files: ") + names + ". Add " + (missing.size() == 1 ? "it" : "them") + " with \"Add map files\" below.";
    }

    /** Reading or writing failed. Without a network that is a pause, not a failed try. */
    public static Verdict onIoError(boolean networkUp, int failures) {
        if (!networkUp) return new Verdict(Action.PAUSE, 0, MSG_NO_NETWORK);
        if (failures >= MAX_RETRIES) return new Verdict(Action.STOP, 0, MSG_FAILED);
        return new Verdict(Action.RETRY, ERROR_WAIT_MS[Math.min(Math.max(0, failures), ERROR_WAIT_MS.length - 1)], MSG_FAILED);
    }

    /** As below, from now. Not used by the app since maps come as packs; kept with its tests. */
    public static long retryAfterMs(String header) { return retryAfterMs(header, System.currentTimeMillis()); }

    /**
     * How long a Retry-After header asks to wait, in milliseconds, as asked (not capped): "120" (seconds) or
     * "Wed, 21 Oct 2026 07:28:00 GMT" (until then). 0 for none, nonsense or a time that has passed.
     * Not used by the app since maps come as packs; kept with its tests.
     */
    public static long retryAfterMs(String header, long nowMs) {
        if (header == null) return 0;
        String h = header.trim();
        if (h.isEmpty() || h.length() > 64) return 0;
        boolean digits = true;
        for (int i = 0; i < h.length(); i++) digits &= h.charAt(i) >= '0' && h.charAt(i) <= '9';
        if (digits) {
            if (h.length() > 12) return Long.MAX_VALUE;
            return Long.parseLong(h) * 1000;
        }
        long at = httpDate(h);
        return at < 0 ? 0 : Math.max(0, at - nowMs);
    }

    private static final String[] HTTP_DATES = {"EEE, dd MMM yyyy HH:mm:ss zzz", "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy"};

    /** An HTTP date (the three forms the standard allows) as milliseconds; -1 when it is none. Not used by the app since maps come as packs; kept with its tests. */
    public static long httpDate(String text) {
        if (text == null) return -1;
        for (String f : HTTP_DATES) {
            try {
                java.text.SimpleDateFormat df = new java.text.SimpleDateFormat(f, Locale.US);
                df.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
                df.setLenient(false);
                java.text.ParsePosition pos = new java.text.ParsePosition(0);
                java.util.Date d = df.parse(text.trim(), pos);
                if (d != null && pos.getIndex() == text.trim().length()) return d.getTime();
            } catch (RuntimeException e) {
                // not this form
            }
        }
        return -1;
    }

    /** The store's own error codes that mean something else than "refused": no network, not with the app in the background, no room on the phone. */
    public static final int STORE_NETWORK = -6, STORE_BACKGROUND = -7, STORE_FULL = -10;

    /**
     * The store did not deliver a pack: its error code (0 = none given) and its sentence for the screen.
     *
     * @param screenVisible a screen of the app is shown: "not in the background" is then a plain refusal, which
     *                      opening the app does not help
     */
    public static Verdict onStoreError(int code, String message, boolean networkUp, boolean screenVisible, int failures) {
        if (code == STORE_FULL) return new Verdict(Action.STOP, 0, MSG_FULL);
        if (code == STORE_NETWORK || !networkUp) return onIoError(networkUp, failures);
        if (code == STORE_BACKGROUND && !screenVisible) return new Verdict(Action.STOP, 0, MSG_STORE_OPEN);
        return new Verdict(Action.STOP, 0, message);
    }

    /**
     * Is there nothing to fetch for this tile? The dates are those of the files on the phone, -1 = not there.
     *
     * @param update     fetch it again unless it is of this version's date "made" (0 = not known)
     * @param namesShip  its pack holds street names for it
     * @param packCopied its pack was fetched and copied a moment ago: what is still missing is not in it (an older map
     *                   may still be there: only an update copies over it)
     */
    public static boolean upToDate(boolean update, long made, long tileDate, boolean namesShip, long namesDate, boolean packCopied) {
        if (tileDate < 0) return false;
        if (packCopied && (!update || made > 0 && tileDate >= made)) return true;
        if (namesShip && namesDate < 0) return false;
        return !update || made > 0 && tileDate >= made && (!namesShip || namesDate >= made);
    }

    /** This tile's pack was fetched and copied a moment ago and the tile did not come with it: nothing to fetch the pack again for. */
    public static boolean notInPack(boolean update, long tileDate, boolean packCopied) { return packCopied && (!update || tileDate < 0); }

    /**
     * Of these tiles, the ones an update has to fetch: older than this version's maps ("made"), or without the
     * street names their pack holds. Not those in "absent": no pack has them. Dates as in {@link #upToDate}.
     */
    public static List<String> outdated(Collection<String> tiles, Set<String> absent, long made, ToLongFunction<String> tileDate,
                                        Predicate<String> namesShip, ToLongFunction<String> namesDate) {
        List<String> out = new ArrayList<>();
        for (String t : minus(tiles, absent)) if (!upToDate(true, made, tileDate.applyAsLong(t), namesShip.test(t), namesDate.applyAsLong(t), false)) out.add(t);
        return out;
    }

    /**
     * What fetching these tiles brings: the tiles, and every other tile of the pack of each one that is not in
     * "have" (null = fetch them all), because a pack is one download. Sizes are told and asked about for all of it.
     */
    public static Set<String> withPacks(Collection<String> tiles, Set<String> have, Map<String, String> packOf, Map<String, List<String>> tilesOf) {
        Set<String> out = new LinkedHashSet<>(tiles);
        for (String t : tiles) {
            if (have != null && have.contains(t)) continue;
            List<String> all = tilesOf.get(packOf.get(t));
            if (all != null) out.addAll(all);
        }
        return out;
    }

    /** The size of the biggest pack fetched for those of the tiles not in "have" (null = all of them), counting only what this version ships. */
    public static long largestPack(Collection<String> tiles, Set<String> have, Map<String, String> packOf, Map<String, List<String>> tilesOf, ToLongFunction<String> bytes) {
        long max = 0;
        Set<String> seen = new LinkedHashSet<>();
        for (String t : tiles) {
            String pack = have != null && have.contains(t) ? null : packOf.get(t);
            if (pack == null || !seen.add(pack)) continue;
            long sum = 0;
            for (String m : tilesOf.get(pack)) sum += bytes.applyAsLong(m);
            max = Math.max(max, sum);
        }
        return max;
    }

    /** Under the size of a download, when a pack brings more than the maps chosen; "" when it does not. */
    public static String extraNote(long chosenBytes, long allBytes) {
        long extra = allBytes - Math.max(0, chosenBytes);
        return extra < 500_000 ? "" : size(extra) + " of this is other maps that come with it.";
    }

    /** The same for the maps chosen and all that come: a chosen map that is on the phone already and comes again is not an "other" map. */
    public static String extraNote(Collection<String> chosen, Collection<String> all, ToLongFunction<Collection<String>> bytes) {
        return extraNote(0, bytes.applyAsLong(minus(all, new LinkedHashSet<>(chosen))));
    }

    /** The queued tiles that arrive with this pack: one download, so its progress is told for all of them together. */
    public static List<String> arriveWith(Collection<String> queue, String pack, Function<String, String> packOf) {
        List<String> out = new ArrayList<>();
        if (pack != null) for (String t : queue) if (pack.equals(packOf.apply(t))) out.add(t);
        return out;
    }

    /**
     * Bytes still to come for a queue: the whole pack, once, for every pack with a queued tile that is to be fetched
     * ("fetch"), because a pack always comes whole; of the others each tile's own size.
     */
    public static long toCome(Collection<String> queue, Predicate<String> fetch, Function<String, String> packOf, Function<String, List<String>> tilesOf, ToLongFunction<String> bytes) {
        Set<String> packs = new LinkedHashSet<>();
        for (String t : queue) {
            String pack = packOf.apply(t);
            if (pack != null && !packs.contains(pack) && fetch.test(t)) packs.add(pack);
        }
        long sum = 0;
        for (String pack : packs) for (String t : tilesOf.apply(pack)) sum += bytes.applyAsLong(t);
        for (String t : queue) if (!packs.contains(packOf.apply(t))) sum += bytes.applyAsLong(t);
        return sum;
    }

    /**
     * Does this map of a fetched pack go onto the phone? A new download takes all of them, they came at no cost. An
     * update leaves out one that is neither on the phone nor queued: the user deleted it.
     */
    public static boolean copied(boolean update, boolean onPhone, boolean queued) { return !update || onPhone || queued; }

    /** The packs one run of the download has fetched and copied, and the maps of them it left out on purpose (see {@link #copied}). */
    public static final class Fetched {
        private final Set<String> packs = new LinkedHashSet<>(), leftOut = new LinkedHashSet<>();

        public void pack(String pack) { packs.add(pack); }

        public void tile(String tile, boolean copied) { if (copied) leftOut.remove(tile); else leftOut.add(tile); }

        /** Did this map's pack come with all it has for it? Not when the map was left out: chosen later, its pack is fetched again. */
        public boolean has(String pack, String tile) { return packs.contains(pack) && !leftOut.contains(tile); }

        public void clear() { packs.clear(); leftOut.clear(); }
    }

    /**
     * What leaves the queue when the maps "gone" are deleted: those, and the maps that were only queued because they
     * come in the same packs, unless a queued map of that pack is one the user still wants ("needed").
     */
    public static Set<String> dropWith(Collection<String> queue, Collection<String> gone, Set<String> needed, Function<String, String> packOf) {
        Set<String> out = new LinkedHashSet<>(gone), packs = new LinkedHashSet<>();
        for (String t : gone) if (queue.contains(t) && packOf.apply(t) != null) packs.add(packOf.apply(t));
        for (String pack : packs) {
            List<String> mates = arriveWith(queue, pack, packOf);
            boolean wanted = false;
            for (String t : mates) wanted |= needed.contains(t) && !gone.contains(t);
            if (!wanted) out.addAll(mates);
        }
        return out;
    }

    /**
     * Room one pack takes while it is fetched and copied: the store's copy (0 when it is there already), the maps that
     * come new, and the biggest that is replaced (one at a time).
     */
    public static long packRoom(long storeCopy, long newBytes, long biggestReplaced) { return storeCopy + newBytes + biggestReplaced; }

    /** The packs asked of the store and not given back yet, as text ("a,b"), with one more or without one. */
    public static String packsNote(String stored, String pack, boolean there) {
        Set<String> all = new LinkedHashSet<>(packs(stored));
        if (there) all.add(pack); else all.remove(pack);
        return String.join(",", all);
    }

    /** Of the packs in that text, the ones no queued tile needs: the app was ended before it gave them back, and nothing else will. */
    public static List<String> packsLeft(String stored, Set<String> needed) { return minus(packs(stored), needed); }

    private static List<String> packs(String stored) {
        List<String> out = new ArrayList<>();
        if (stored != null) for (String p : stored.split(",")) if (!p.isEmpty()) out.add(p);
        return out;
    }

    /** A pack on its way: do bytes still arrive, and has the network been gone for so long that it is better to wait without it? */
    public static final class Arrival {
        public static final long LOST_MS = 60_000;
        private long bytes = -1, offlineSince = -1;
        private boolean whole;

        /** More of it is here than at the last look. */
        public boolean arrived(long done, long total) {
            whole = total > 0 && done >= total;
            if (done == bytes) return false;
            bytes = done;
            offlineSince = -1;
            return true;
        }

        /** No network at any look for {@link #LOST_MS}, and nothing arrived although something is still to come. now = a clock that only runs forward. */
        public boolean lost(boolean networkUp, long now) {
            if (networkUp) offlineSince = -1;
            else if (offlineSince < 0) offlineSince = now;
            return !whole && offlineSince >= 0 && now - offlineSince >= LOST_MS;
        }
    }

    // ---------------------------------------------------------------- what is remembered between runs

    /**
     * Go on by itself with a queue an earlier run of the app left? Only one that was cut short (no reason to
     * stop was kept: an error waits for "Resume") or that only waited for the app to be opened, and never onto a
     * metered connection without being asked.
     */
    public static boolean autoResume(String stopReason, boolean metered, boolean wifiOnly) {
        return (stopReason == null || stopReason.isEmpty() || stopReason.equals(MSG_STORE_OPEN)) && !(metered && !wifiOnly);
    }

    /** "E5_N45:2": how often this tile arrived damaged. */
    public static String badNote(String tile, int count) { return tile == null || Rd5.southWest(tile) == null || count <= 0 ? "" : tile + ":" + count; }

    /** How often this tile arrived damaged according to a stored {@link #badNote}; 0 for another tile or nonsense. */
    public static int badCount(String stored, String tile) {
        if (stored == null || tile == null) return 0;
        int c = stored.lastIndexOf(':');
        if (c <= 0 || !stored.substring(0, c).equals(tile)) return 0;
        try { return Math.max(0, Math.min(99, Integer.parseInt(stored.substring(c + 1)))); }
        catch (NumberFormatException e) { return 0; }
    }

    /** A tile that no pack had is asked for again after this many days. */
    public static final int ABSENT_DAYS = 7;

    /**
     * Tiles that no pack had, kept as "&lt;date of the catalogue&gt;|E5_N45@20441,E10_N45@20443"
     * (the day it was asked, in days since 1970): they are not asked for again until the app brings a newer
     * catalogue or {@link #ABSENT_DAYS} have passed. Empty for another catalogue or nonsense.
     */
    public static Set<String> absent(String stored, String listed, long today) { return absentDays(stored, listed, today).keySet(); }

    private static java.util.Map<String, Long> absentDays(String stored, String listed, long today) {
        java.util.Map<String, Long> out = new java.util.LinkedHashMap<>();
        if (stored == null || listed == null) return out;
        int bar = stored.indexOf('|');
        if (bar < 0 || !stored.substring(0, bar).equals(listed)) return out;
        for (String e : stored.substring(bar + 1).split(",")) {
            int at = e.indexOf('@');
            if (at <= 0 || Rd5.southWest(e.substring(0, at)) == null) continue;
            try {
                long day = Long.parseLong(e.substring(at + 1));
                if (today - day < ABSENT_DAYS && day <= today + 1) out.put(e.substring(0, at), day);
            } catch (NumberFormatException ignored) {
                // not an entry
            }
        }
        return out;
    }

    /** The stored form of {@link #absent} with one more tile, asked today. */
    public static String absentWith(String stored, String listed, long today, String tile) {
        java.util.Map<String, Long> all = absentDays(stored, listed, today);
        if (tile != null && Rd5.southWest(tile) != null) all.put(tile, today);
        StringBuilder sb = new StringBuilder(listed == null ? "" : listed).append('|');
        boolean first = true;
        for (java.util.Map.Entry<String, Long> e : all.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(e.getKey()).append('@').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * The tiles a pack really holds: the pack table lists the whole world's, "known" are the ones that were there
     * when this version's packs were made. Empty or null = not known: all of them.
     */
    public static List<String> shipped(Collection<String> packTiles, Set<String> known) {
        List<String> out = new ArrayList<>();
        for (String t : packTiles) if (known == null || known.isEmpty() || known.contains(t)) out.add(t);
        return out;
    }

    /** These tiles without the ones in "without" (null = none), in their order, each once. */
    public static List<String> minus(Collection<String> tiles, Set<String> without) {
        Set<String> out = new LinkedHashSet<>();
        if (tiles != null) for (String t : tiles) if (t != null && (without == null || !without.contains(t))) out.add(t);
        return new ArrayList<>(out);
    }

    /**
     * Part files a cancel left behind that may be deleted now: those of the dropped tiles that were not queued
     * again since (a new download of the same tile owns its part file).
     */
    public static List<String> toSweep(Collection<String> dropped, Collection<String> queue) {
        List<String> out = new ArrayList<>();
        if (dropped != null) for (String t : dropped) if (t != null && Rd5.southWest(t) != null && (queue == null || !queue.contains(t)) && !out.contains(t)) out.add(t);
        return out;
    }

    // ---------------------------------------------------------------- asking first, room, sizes

    /** Ask before starting? A big download, or one that would run over a metered connection. */
    public static boolean needsConfirm(long bytes, boolean metered, boolean wifiOnly) {
        return bytes > CONFIRM_BYTES || (metered && !wifiOnly && bytes > 0);
    }

    /** Wait instead of downloading now? "Wi-Fi only" is on and the connection is metered. */
    public static boolean waitsForWifi(boolean metered, boolean wifiOnly) { return wifiOnly && metered; }

    /** Is there room for this much, with {@link #SPARE_BYTES} to spare? */
    public static boolean fits(long bytes, long freeBytes) { return freeBytes - Math.max(0, bytes) >= SPARE_BYTES; }

    /** "0 MB", "61 MB", "999 MB", "1.8 GB", "12 GB": megabytes of 1,000,000 bytes, as shops and phones count. */
    public static String size(long bytes) {
        if (bytes <= 0) return "0 MB";
        long mb = Math.round(bytes / 1e6);
        if (mb < 1) return "1 MB";
        if (mb < 1000) return mb + " MB";
        long tenths = Math.round(bytes / 1e8);
        return tenths < 100 ? tenths / 10 + "." + tenths % 10 + " GB" : Math.round(bytes / 1e9) + " GB";
    }

    /** "61 MB to download", or "Already downloaded" when no file is missing. The screen never counts files. */
    public static String summary(int files, long bytes) {
        if (files <= 0) return "Already downloaded";
        return size(bytes) + " to download";
    }

    /** A running download in one line: "2 of 5, 34 MB of 99 MB" (the one being fetched of all, never the word "files"). */
    public static String progress(int filesDone, int filesTotal, long bytesDone, long bytesTotal) {
        return Math.min(filesTotal, filesDone + 1) + " of " + filesTotal + ", " + size(bytesDone) + " of " + size(Math.max(bytesDone, bytesTotal));
    }

    /** Progress in percent, 0 to 100; 0 when the total is unknown. */
    public static int percent(long done, long total) {
        if (total <= 0 || done <= 0) return 0;
        return (int) Math.max(0, Math.min(100, done * 100 / total));
    }
}
