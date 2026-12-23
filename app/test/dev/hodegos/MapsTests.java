package dev.hodegos;

import dev.hodegos.nav.ArrowArt;
import dev.hodegos.nav.NavState;
import dev.hodegos.report.ReportBuilder;
import dev.hodegos.route.AddFiles;
import dev.hodegos.route.BRouterRouter;
import dev.hodegos.route.ChosenMaps;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.GeoUri;
import dev.hodegos.route.Guide;
import dev.hodegos.route.Maneuver;
import dev.hodegos.route.NavSession;
import dev.hodegos.route.Places;
import dev.hodegos.route.Rd5;
import dev.hodegos.route.Regions;
import dev.hodegos.theme.Json;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Self-tests for the offline-maps screen and what belongs to it: the download rules (queue order, continuing
 * a file, what each server answer means, waits and retries, asking first, room), which files the chosen maps
 * share, recent places and favourites, destinations in shared text, the arrival time, the "waiting" picture,
 * the check of a downloaded file, and what the problem report may say about maps. Made-up places only.
 */
final class MapsTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static Set<String> set(String... s) { return new HashSet<>(Arrays.asList(s)); }

    private static List<String> list(String... s) { return new ArrayList<>(Arrays.asList(s)); }

    static void run() {
        queue();
        resume();
        wholeFiles();
        tileNames();
        failuresAndWaits();
        askingAndRoom();
        notBefore();
        chosen();
        places();
        sharedText();
        mapLinks();
        arrival();
        waiting();
        tileCheck();
        regionNames();
        shippedMaps();
        packRules();
        packSizes();
        packMates();
        addingFiles();
        check("E5_N45".equals(Downloads.tileOfFile("E5_N45.rd5")) && "E5_N45".equals(Downloads.tileOfFile("E5_N45.names")) && Downloads.tileOfFile("E5_N45.rd5.part") == null
                && Downloads.tileOfFile("E5_N45.names.part") == null && Downloads.tileOfFile("E5_N45") == null && Downloads.tileOfFile("x.rd5") == null && Downloads.tileOfFile(null) == null,
                "moving the maps to another folder takes the maps and their street names, not half-downloaded files");
        report();
    }

    private static void queue() {
        check(Downloads.partName("E5_N45").equals("E5_N45.rd5.part"), "download: part-file name of a tile");
        check(Downloads.userAgent("0.12").equals("Hodegos/0.12 (Android)") && Downloads.userAgent(null).equals("Hodegos/0 (Android)")
                && Downloads.userAgent("1.0\r\nX: y").equals("Hodegos/1.0Xy (Android)"), "download: user agent names the app and version, nothing can be injected");
        List<String> o = Downloads.order(list("E35_N45", "E40_N45", "E35_N40", "E40_N45", "../etc", null, "E30_N45"),
                set("E35_N40"), set("E30_N45"), false);
        check(o.equals(list("E30_N45", "E35_N45", "E40_N45")), "queue: installed files skipped, a begun file first, no doubles, bad names dropped");
        check(Downloads.order(list("E35_N45", "E35_N40"), set("E35_N40"), set(), true).equals(list("E35_N45", "E35_N40")),
                "queue: an update takes installed files too");
        check(Downloads.order(null, null, null, false).isEmpty() && Downloads.order(list("E35_N45"), null, null, false).size() == 1,
                "queue: nothing wanted, nothing known");
        check(Downloads.merge(list("E35_N45", "E40_N45"), list("E40_N45", "W110_N45")).equals(list("E35_N45", "E40_N45", "W110_N45"))
                && Downloads.merge(null, null).isEmpty(), "queue: adding to a running download keeps the order and adds no doubles");
    }

    private static void resume() {
        Downloads.Plan p = Downloads.onResponse(206, 1000, 4000, "bytes 1000-4999/5000");
        check(p.how == Downloads.Start.APPEND && p.total == 5000, "resume: 206 from where the part file ends is appended");
        check(Downloads.onResponse(206, 1000, 4000, "bytes 0-4999/5000").how == Downloads.Start.DROP_PART
                && Downloads.onResponse(206, 1000, 4000, null).how == Downloads.Start.DROP_PART
                && Downloads.onResponse(206, 1000, 4000, "bytes 1000-4999/9999").how == Downloads.Start.DROP_PART
                && Downloads.onResponse(206, 1000, 4000, "garbage").how == Downloads.Start.DROP_PART,
                "resume: a 206 for another range, without a range or with sizes that do not add up starts the file again");
        p = Downloads.onResponse(206, 10, 90, "bytes 10-99/*");
        check(p.how == Downloads.Start.APPEND && p.total == 100, "resume: total unknown in the range, taken from the length");
        p = Downloads.onResponse(200, 1000, 5000, null);
        check(p.how == Downloads.Start.RESTART && p.total == 5000 && Downloads.onResponse(200, 0, -1, null).total == -1,
                "resume: 200 means the whole file again (the server's copy changed, or it ignores ranges)");
        check(Downloads.onResponse(304, 0, -1, null).how == Downloads.Start.CURRENT && Downloads.onResponse(416, 1000, -1, null).how == Downloads.Start.DROP_PART
                && Downloads.onResponse(500, 0, -1, null).how == Downloads.Start.ERROR && Downloads.onResponse(302, 0, -1, null).how == Downloads.Start.ERROR,
                "resume: 304 is current, 416 drops the part file, anything else is an error");
        check(Downloads.complete(5000, 5000) && !Downloads.complete(4999, 5000) && !Downloads.complete(5001, 5000) && !Downloads.complete(0, -1)
                && Downloads.complete(10, -1), "a file is complete only at exactly the announced size (and never empty)");
        check(Downloads.resumeOffset(-5) == 0 && Downloads.resumeOffset(77) == 77 && Downloads.percent(50, 200) == 25 && Downloads.percent(5, 0) == 0
                && Downloads.percent(300, 200) == 100, "resume offset and progress percent stay in range");
        String pr = Downloads.progress(1, 5, 34_000_000, 99_000_000);
        check(pr.equals("2 of 5, " + Downloads.size(34_000_000) + " of " + Downloads.size(99_000_000)) && !pr.contains("file")
                && Downloads.progress(5, 5, 10, 5).startsWith("5 of 5, ") && Downloads.progress(0, 1, 0, 0).startsWith("1 of 1, "),
                "download progress: \"" + pr + "\", never past the total, no \"files\"");
    }

    private static void wholeFiles() {
        check(Downloads.wholePart(5000, 5000) && !Downloads.wholePart(4999, 5000) && !Downloads.wholePart(5001, 5000) && !Downloads.wholePart(5000, -1)
                && !Downloads.wholePart(0, 0) && Downloads.overlongPart(5001, 5000) && !Downloads.overlongPart(5000, 5000) && !Downloads.overlongPart(9, -1),
                "a part as long as the server announced is the whole file (never renamed); a longer one is dropped");
        check(Downloads.unsatisfiedTotal("bytes */5000") == 5000 && Downloads.unsatisfiedTotal(" Bytes * / 5000 ") == 5000 && Downloads.unsatisfiedTotal("bytes 0-1/5000") == -1
                && Downloads.unsatisfiedTotal("bytes */*") == -1 && Downloads.unsatisfiedTotal("bytes */-5") == -1 && Downloads.unsatisfiedTotal(null) == -1
                && Downloads.unsatisfiedTotal("bytes */99999999999999999999") == -1, "416: the file's size from \"bytes */5000\"");
        check(Downloads.wholeOn416(5000, -1, "bytes */5000") && !Downloads.wholeOn416(6000, 6000, "bytes */5000") && !Downloads.wholeOn416(4000, -1, "bytes */5000")
                && Downloads.wholeOn416(5000, 5000, null) && !Downloads.wholeOn416(5000, -1, null) && !Downloads.wholeOn416(0, 0, "bytes */0"),
                "416: a part exactly as long as the server's file is installed, any other is fetched again");
        long mb = 1024 * 1024;
        // a 400 MB part, the server sends the rebuilt 500 MB file from the start, 300 MB free: the part goes first, then it fits
        check(Downloads.roomFor(Downloads.Start.RESTART, 500 * mb, 400 * mb) == 500 * mb && Downloads.roomFor(Downloads.Start.APPEND, 500 * mb, 400 * mb) == 100 * mb
                && Downloads.roomFor(Downloads.Start.RESTART, -1, 0) == 0 && Downloads.roomFor(Downloads.Start.APPEND, 5, 9) == 0
                && !Downloads.fits(Downloads.roomFor(Downloads.Start.RESTART, 500 * mb, 400 * mb), 300 * mb)
                && Downloads.fits(Downloads.roomFor(Downloads.Start.RESTART, 500 * mb, 400 * mb), (300 + 400) * mb),
                "room: a file sent from the beginning needs all of itself, after the old part is deleted");
        check(Downloads.bodyLimit(5000, 9) == 5000 && Downloads.bodyLimit(-1, 100 * mb) == 200 * mb && Downloads.bodyLimit(-1, mb) == 33 * mb
                && Downloads.bodyLimit(-1, 0) == Downloads.MAX_UNSIZED_BYTES && Downloads.bodyLimit(0, -1) == Downloads.MAX_UNSIZED_BYTES,
                "a file without a size is read up to about twice the catalogue's, never without an end");
        try {
            Regions r = Regions.parse("{\"regions\":[{\"id\":\"a\",\"name\":\"A\",\"tiles\":[\"E35_N45\",\"E40_N45\",\"E+5_N05\"]}]}",
                    "{\"listed\":\"x\",\"tiles\":{\"E35_N45\":100,\"E40_N45\":700,\"W110_N45\":300,\"E+5_N05\":9,\"W0_N0\":9}}");
            check(r.largestBytes(list("E35_N45", "E40_N45", "W110_N45")) == 700 && r.bytes(list("E35_N45", "E40_N45", "W110_N45")) == 1100
                    && r.largestBytes(list()) == 0 && r.largestBytes(null) == 0 && r.largestBytes(list("E0_N0")) == 0,
                    "update: room for the biggest file is enough, not for all of them");
            check(r.tileCount() == 3 && !r.exists("E+5_N05") && !r.exists("W0_N0") && r.byId("a").tiles.equals(list("E35_N45", "E40_N45")),
                    "catalogue: names that are not spelled like a tile are left out");
        } catch (RuntimeException e) {
            check(false, "catalogue test: " + e);
        }
    }

    private static void tileNames() {
        String[] bad = {"E+5_N05", "E-5_N5", "W0_N0", "E0_S0", "E05_N5", "E5_N05", "E005_N5", "E5_N+5", "E5_N-5", "\u0665E_N5", "E\u0665_N5", "E5_N\u0665", "E\uFF15_N5",
                "E5_N5 ", " E5_N5", "E5_N5\n", "e5_n5", "E5-N5", "E5_N5.rd5", "E5_N5/..", "../E5_N5", "E1000_N5", "E5_N100", "E180_N0", "W185_N0", "E0_N90", "E0_S95", "E3_N5",
                "E5_N3", "E_N5", "E5_N", "", "_", "E5__N5", "E5_N5_N5", "E35_N45\u0000"};
        boolean none = Rd5.southWest(null) == null;
        for (String b : bad) none &= Rd5.southWest(b) == null;
        check(none, "tile names: one spelling only (no sign, no leading zero, ASCII digits, W0 and S0 are E0 and N0)");
        boolean all = true;
        int count = 0;
        for (int lon = -180; lon <= 175; lon += 5) for (int lat = -90; lat <= 85; lat += 5) {
            String name = Rd5.tileName(lat + 1, lon + 1);
            int[] sw = Rd5.southWest(name);
            all &= sw != null && sw[0] == lat && sw[1] == lon;
            count++;
        }
        check(all && count == 72 * 36 && Arrays.equals(Rd5.southWest("W180_S90"), new int[] {-90, -180}) && Arrays.equals(Rd5.southWest("E175_N85"), new int[] {85, 175})
                && Arrays.equals(Rd5.southWest("E0_N0"), new int[] {0, 0}) && Arrays.equals(Rd5.southWest("W5_S5"), new int[] {-5, -5}),
                "tile names: every tile of the globe keeps its name");
        boolean threw = false;
        try { Rd5.fileName("../../x"); } catch (IllegalArgumentException e) { threw = true; }
        boolean threw2 = false;
        try { Downloads.partName("E+5_N05"); } catch (IllegalArgumentException e) { threw2 = true; }
        boolean threw3 = false;
        try { Downloads.partName(null); } catch (IllegalArgumentException e) { threw3 = true; }
        check(threw && threw2 && threw3 && Rd5.fileName("E0_S5").equals("E0_S5.rd5"), "a name that is not a tile never becomes a file name or an address");
        check(Rd5.missing(new File("/nonexistent-hodegos"), list("E35_N45", "../x", "W0_N0")).equals(list("E35_N45")), "missing files: only tiles are looked for");
        ChosenMaps c = ChosenMaps.parse("{\"chosen\":[{\"id\":\"a\",\"name\":\"A\",\"tiles\":[\"E35_N45\",\"E+5_N05\",\"W0_N0\",\"../x\"]}]}");
        check(c.get("a") != null && c.get("a").tiles.equals(list("E35_N45")), "chosen maps: stored names that are not tiles are dropped");
    }

    private static void failuresAndWaits() {
        Downloads.Verdict v = Downloads.onHttpError(403, 0, null);
        check(v.action == Downloads.Action.STOP && v.message.equals(Downloads.MSG_REFUSED) && Downloads.onHttpError(401, 0, null).action == Downloads.Action.STOP,
                "403: stop at once, no retry");
        check(Downloads.onHttpError(404, 0, null).action == Downloads.Action.SKIP && Downloads.onHttpError(410, 2, null).action == Downloads.Action.SKIP,
                "404: that file is skipped, the rest goes on");
        Downloads.Verdict a = Downloads.onHttpError(429, 0, null), b = Downloads.onHttpError(503, 1, null), c = Downloads.onHttpError(429, 2, null),
                d = Downloads.onHttpError(503, 3, null);
        check(a.action == Downloads.Action.RETRY && a.waitMs == 30_000 && b.waitMs == 60_000 && c.waitMs == 120_000 && d.action == Downloads.Action.STOP
                && d.message.equals(Downloads.MSG_BUSY), "429/503: wait 30 s, 60 s, 120 s, then stop (three retries at most)");
        check(Downloads.onHttpError(429, 0, "90").waitMs == 90_000 && Downloads.onHttpError(429, 0, "5").waitMs == 30_000
                && Downloads.onHttpError(503, 0, "300").waitMs == Downloads.MAX_RETRY_AFTER_MS && Downloads.onHttpError(503, 0, "soon").waitMs == 30_000
                && Downloads.retryAfterMs("-3") == 0 && Downloads.retryAfterMs(null) == 0 && Downloads.retryAfterMs("") == 0 && Downloads.retryAfterMs("\u0663\u0660") == 0,
                "Retry-After: honoured when longer than our wait, up to five minutes, nonsense ignored");
        Downloads.Verdict lng = Downloads.onHttpError(503, 0, "301"), huge = Downloads.onHttpError(429, 1, "99999999999999999999");
        check(lng.action == Downloads.Action.STOP && lng.message.equals(Downloads.MSG_BUSY) && huge.action == Downloads.Action.STOP
                && Downloads.onHttpError(500, 0, "99999").action == Downloads.Action.RETRY,
                "Retry-After longer than five minutes: stop with \"busy\", not a retry after five");
        long now = 1_792_553_280_000L;       // Wed, 21 Oct 2026 03:28:00 GMT
        check(Downloads.httpDate("Wed, 21 Oct 2026 03:28:00 GMT") == now && Downloads.httpDate("Wednesday, 21-Oct-26 03:28:00 GMT") == now
                && Downloads.httpDate("Wed Oct 21 03:28:00 2026") == now && Downloads.httpDate("tomorrow") == -1 && Downloads.httpDate(null) == -1
                && Downloads.httpDate("Wed, 21 Oct 2026 03:28:00 GMT; x") == -1, "HTTP dates: the three forms, nothing else");
        check(Downloads.retryAfterMs("Wed, 21 Oct 2026 03:30:00 GMT", now) == 120_000 && Downloads.retryAfterMs("Wed, 21 Oct 2026 03:00:00 GMT", now) == 0
                && Downloads.onHttpError(503, 0, "Wed, 21 Oct 2026 03:30:00 GMT", now).waitMs == 120_000
                && Downloads.onHttpError(503, 0, "Wed, 21 Oct 2026 03:28:10 GMT", now).waitMs == 30_000
                && Downloads.onHttpError(429, 0, "Wed, 21 Oct 2026 09:28:00 GMT", now).action == Downloads.Action.STOP,
                "Retry-After as a date: waited until then, a past date ignored, a far one stops");
        Downloads.Verdict e0 = Downloads.onHttpError(500, 0, null), e2 = Downloads.onHttpError(502, 2, null), e3 = Downloads.onHttpError(500, 3, null);
        check(e0.action == Downloads.Action.RETRY && e0.waitMs == 5_000 && e2.waitMs == 45_000 && e3.action == Downloads.Action.STOP
                && e3.message.equals(Downloads.MSG_FAILED), "other server errors: 5 s, 15 s, 45 s, then stop");
        Downloads.Verdict n = Downloads.onIoError(false, 2), i1 = Downloads.onIoError(true, 1), i3 = Downloads.onIoError(true, 3);
        check(n.action == Downloads.Action.PAUSE && Downloads.onIoError(false, 99).action == Downloads.Action.PAUSE && i1.action == Downloads.Action.RETRY
                && i1.waitMs == 15_000 && i3.action == Downloads.Action.STOP, "connection lost: pause without counting; a broken transfer with internet: retry, then stop");
        boolean increasing = true;
        for (int f = 1; f < Downloads.MAX_RETRIES; f++) {
            increasing &= Downloads.onHttpError(503, f, null).waitMs > Downloads.onHttpError(503, f - 1, null).waitMs
                    && Downloads.onIoError(true, f).waitMs > Downloads.onIoError(true, f - 1).waitMs;
        }
        check(increasing && Downloads.MAX_RETRIES == 3 && Downloads.onHttpError(503, -1, null).waitMs == 30_000, "waits grow with every failure");
        // what is kept across restarts of the app
        check(Downloads.autoResume("", false, true) && Downloads.autoResume(null, false, false) && Downloads.autoResume("", true, true)
                && !Downloads.autoResume(Downloads.MSG_REFUSED, false, true) && !Downloads.autoResume(Downloads.MSG_BAD, false, false)
                && !Downloads.autoResume("", true, false)
                && Downloads.autoResume(Downloads.MSG_STORE_OPEN, false, false) && !Downloads.autoResume(Downloads.MSG_STORE_OPEN, true, false),
                "after a restart: a download cut short goes on; so does one that waited for the app to be opened; one that stopped for another reason, or onto mobile data unasked, does not");
        check(Downloads.badNote("E35_N45", 2).equals("E35_N45:2") && Downloads.badCount("E35_N45:2", "E35_N45") == 2 && Downloads.badCount("E35_N45:2", "E40_N45") == 0
                && Downloads.badCount("", "E35_N45") == 0 && Downloads.badCount(null, "E35_N45") == 0 && Downloads.badCount("E35_N45:x", "E35_N45") == 0
                && Downloads.badCount("E35_N45:-4", "E35_N45") == 0 && Downloads.badNote("../x", 1).isEmpty() && Downloads.badNote("E35_N45", 0).isEmpty(),
                "damaged file: the count is kept per tile, nonsense counts as none");
        String ab = Downloads.absentWith("", "2030-01-19", 20000, "E35_N45");
        ab = Downloads.absentWith(ab, "2030-01-19", 20002, "E40_N45");
        ab = Downloads.absentWith(ab, "2030-01-19", 20002, "../etc");
        check(ab.equals("2030-01-19|E35_N45@20000,E40_N45@20002") && Downloads.absent(ab, "2030-01-19", 20003).equals(set("E35_N45", "E40_N45"))
                && Downloads.absent(ab, "2030-01-19", 20007).equals(set("E40_N45")) && Downloads.absent(ab, "2030-01-19", 20009).isEmpty()
                && Downloads.absent(ab, "2030-02-05", 20003).isEmpty() && Downloads.absent(null, "x", 1).isEmpty() && Downloads.absent("junk", "junk", 1).isEmpty()
                && Downloads.absent("d|E35_N45@x,E+5_N05@3,E40_N45", "d", 4).isEmpty() && Downloads.absent("d|E35_N45@90", "d", 4).isEmpty()
                && Downloads.absentWith(ab, "2030-02-05", 20003, "W110_N45").equals("2030-02-05|W110_N45@20003"),
                "404: the tile is remembered for this catalogue, forgotten with a new one or after a week");
        check(Downloads.order(Downloads.minus(list("E35_N45", "E40_N45", "W110_N45", "W110_N45", null), set("E40_N45")), set(), set(), false).equals(list("E35_N45", "W110_N45"))
                && Downloads.minus(null, null).isEmpty() && Downloads.minus(list("E35_N45"), null).size() == 1,
                "404: a remembered tile is not queued again");
        check(Downloads.toSweep(list("E35_N45", "E40_N45", "W110_N45"), list("E40_N45")).equals(list("E35_N45", "W110_N45"))
                && Downloads.toSweep(list("E35_N45", "E35_N45", "x/../y", null), null).equals(list("E35_N45")) && Downloads.toSweep(null, list("E35_N45")).isEmpty(),
                "cancel: only the dropped tiles' part files go, not one that was queued again");
        Downloads.Verdict l = Downloads.local(Downloads.Action.STOP, -5, Downloads.MSG_FULL);
        check(l.action == Downloads.Action.STOP && l.waitMs == 0 && l.message.equals(Downloads.MSG_FULL) && l.message.startsWith("Not enough storage."), "storage full: stop with a plain message");
    }

    /** A wait before the next try is kept as a wall-clock "not before" time, so a restarted app waits the rest. */
    private static void notBefore() {
        long now = 1_800_000_000_000L, max = Downloads.MAX_RETRY_AFTER_MS;
        check(dev.hodegos.proto.Policy.downloadWaitMs(0, now, max) == 0 && dev.hodegos.proto.Policy.downloadWaitMs(now - 1, now, max) == 0
                && dev.hodegos.proto.Policy.downloadWaitMs(now, now, max) == 0, "download wait: none kept, or its time has come -> ask now");
        check(dev.hodegos.proto.Policy.downloadWaitMs(now + 90_000, now, max) == 90_000 && dev.hodegos.proto.Policy.downloadWaitMs(now + max, now, max) == max,
                "download wait: the app was ended during a Retry-After -> the next run waits the rest (90 s)");
        check(dev.hodegos.proto.Policy.downloadWaitMs(now + max + 1, now, max) == 0 && dev.hodegos.proto.Policy.downloadWaitMs(Long.MAX_VALUE, now, max) == 0
                && dev.hodegos.proto.Policy.downloadWaitMs(-5, now, max) == 0, "download wait: further ahead than any wait the app grants (the clock was changed) -> not waited for");
    }

    private static void askingAndRoom() {
        long mb = 1024 * 1024;
        check(!Downloads.needsConfirm(499 * mb, false, true) && Downloads.needsConfirm(501 * mb, false, true) && Downloads.needsConfirm(mb, true, false)
                && !Downloads.needsConfirm(mb, true, true) && !Downloads.needsConfirm(0, true, false),
                "ask first: above 500 MB, or on a metered connection when Wi-Fi only is off");
        check(Downloads.waitsForWifi(true, true) && !Downloads.waitsForWifi(false, true) && !Downloads.waitsForWifi(true, false), "Wi-Fi only: a metered connection waits");
        check(Downloads.fits(100 * mb, 151 * mb) && !Downloads.fits(100 * mb, 149 * mb) && !Downloads.fits(0, 10 * mb) && Downloads.fits(-5, 60 * mb)
                && Downloads.fits(5000 * mb, Long.MAX_VALUE), "room: the download plus 50 MB to spare must fit");
        check(Downloads.size(0).equals("0 MB") && Downloads.size(1).equals("1 MB") && Downloads.size(61_400_000).equals("61 MB")
                && Downloads.size(999_400_000L).equals("999 MB") && Downloads.size(1_840_000_000L).equals("1.8 GB") && Downloads.size(23_400_000_000L).equals("23 GB"),
                "sizes: \"61 MB\", \"1.8 GB\", \"23 GB\"");
        check(Downloads.summary(3, 240_000_000).equals("240 MB to download") && Downloads.summary(1, 61_000_000).equals("61 MB to download")
                && Downloads.summary(0, 0).equals("Already downloaded"), "\"X MB to download\"");
    }

    private static void chosen() {
        ChosenMaps c = new ChosenMaps();
        check(c.put("aa-north", "Northland", list("E35_N45", "E40_N45", "E35_N40", "E40_N40")) && c.put("aa-west", "Westland", list("E30_N40", "E30_N45", "E35_N40", "E35_N45"))
                && !c.put("x", "Nothing", list()) && !c.put("", "No id", list("E35_N45")) && !c.put("y", "Bad", list("../../etc", "nonsense")),
                "chosen maps: kept by id; nothing without an id or without real tile names");
        check(c.references("E35_N45") == 2 && c.references("E40_N45") == 1 && c.references("E0_N0") == 0 && c.needed().size() == 6,
                "chosen maps: a file two regions share counts twice and is stored once");
        check(new HashSet<>(c.onlyNeededBy("aa-north")).equals(set("E40_N45", "E40_N40")), "deleting one region frees only what the other does not need");
        check(c.orphans(list("E35_N45", "E5_N45", "E5_N45")).equals(list("E5_N45")) && c.missing("aa-west", set("E30_N40", "E35_N40")).equals(list("E30_N45", "E35_N45"))
                && c.missing("nope", set()).isEmpty(), "files no choice accounts for; files a choice still lacks");
        ChosenMaps back = ChosenMaps.parse(c.toJson());
        check(back.all().size() == 2 && back.get("aa-north").name.equals("Northland") && back.get("aa-west").tiles.equals(c.get("aa-west").tiles), "chosen maps survive being stored");
        List<String> gone = c.remove("aa-north");
        check(new HashSet<>(gone).equals(set("E40_N45", "E40_N40")) && c.get("aa-north") == null && c.references("E35_N45") == 1
                && new HashSet<>(c.remove("aa-west")).equals(set("E30_N40", "E30_N45", "E35_N40", "E35_N45")) && c.isEmpty() && c.remove("aa-west").isEmpty(),
                "delete: shared files stay until the last region that needs them goes");
        check(c.extend(ChosenMaps.EXTRA, "Files for a route", list("E35_N45")) && c.extend(ChosenMaps.EXTRA, "Another name", list("E40_N45", "E35_N45"))
                && c.get(ChosenMaps.EXTRA).tiles.equals(list("E35_N45", "E40_N45")) && c.get(ChosenMaps.EXTRA).name.equals("Files for a route"),
                "files fetched for a route collect in one entry");
        boolean never = true;
        for (String bad : new String[] {null, "", "{", "[]", "{\"chosen\":5}", "{\"chosen\":[5,null,{\"id\":\"a\"},{\"id\":\"b\",\"tiles\":[1,\"E35_N45\",null]}]}", "\u0000\uFFFF"}) {
            try { ChosenMaps.parse(bad); } catch (Throwable t) { never = false; }
        }
        ChosenMaps odd = ChosenMaps.parse("{\"chosen\":[{\"id\":\"b\",\"name\":\"  A   long\\n name \",\"tiles\":[1,\"E35_N45\",null]}]}");
        check(never && odd.all().size() == 1 && odd.get("b").tiles.equals(list("E35_N45")) && odd.get("b").name.equals("A long name"),
                "damaged stored choices never throw; what can be read is kept");
    }

    private static void places() {
        Places p = new Places();
        for (int i = 0; i < 14; i++) p.addRecent("Place " + i, 10 + i * 0.01, 20);
        check(p.recent().size() == Places.MAX_RECENT && p.recent().get(0).name.equals("Place 13") && p.recent().get(9).name.equals("Place 4"),
                "recent: the last ten, newest first");
        p.addRecent("", 10.0500001, 20);      // Place 5 again, without a name
        check(p.recent().size() == 10 && p.recent().get(0).name.equals("Place 5") && p.recent().get(1).name.equals("Place 13"),
                "recent: the same place again moves to the top, keeps its name and is not listed twice");
        p.addRecent("Nowhere", 95, 20);
        p.addRecent("Nowhere", Double.NaN, 20);
        check(p.recent().size() == 10 && p.recent().get(0).name.equals("Place 5"), "recent: impossible coordinates are not kept");
        check(p.setFavourite("Cabin", 11, 21) && p.setFavourite("work", 12, 22) && p.setFavourite(" HOME ", 13, 23) && !p.setFavourite("  ", 1, 1)
                && !p.setFavourite("Moon", 91, 0), "favourites: need a name and real coordinates");
        List<Places.Place> f = p.favourites();
        check(f.size() == 3 && f.get(0).name.equals("Home") && f.get(1).name.equals("Work") && f.get(2).name.equals("Cabin"), "favourites: Home and Work first");
        check(p.setFavourite("cabin", 14, 24) && p.favourites().size() == 3 && p.favourite("CABIN").lat == 14, "favourites: saving under a name again replaces the place");
        check(p.replacedBy("home", 14, 24) == p.favourite("Home") && p.replacedBy("Home", 13.0001, 23) == null && p.replacedBy("New", 14, 24) == null,
                "favourites: saving asks first only when the name stands for another place");
        check(p.renameFavourite("Cabin", "Lake house") && p.favourite("Cabin") == null && p.favourite("Lake house").lat == 14
                && !p.renameFavourite("Lake house", "Home") && !p.renameFavourite("Nope", "X") && !p.renameFavourite("Lake house", " ")
                && p.renameFavourite("Lake house", "lake house"), "favourites: rename, not onto another one's name");
        check(p.deleteFavourite("WORK") && !p.deleteFavourite("Work") && p.favourites().size() == 2, "favourites: delete");
        Places back = Places.parse(p.toJson());
        check(back.recent().size() == 10 && back.favourites().size() == 2 && back.favourite("Home").lon == 23 && back.recent().get(0).name.equals("Place 5"),
                "places survive being stored");
        String longName = "A very long name that goes on and on and on and on and on";
        check(Places.cleanName(longName).length() <= Places.MAX_NAME && Places.cleanName(" a\n\tb\u0000c ").equals("a b c") && Places.cleanName(null).isEmpty()
                && Places.coordinates(40.25031, -90.75012).equals("40.2503, -90.7501"), "names are cut and cleaned; a place without a name shows its coordinates");
        boolean never = true;
        for (String bad : new String[] {null, "", "{", "{\"recent\":7,\"favourites\":[3,{\"name\":5,\"lat\":\"x\"},{\"name\":\"Far\",\"lat\":300,\"lon\":1}]}", "[]"}) {
            try { if (!Places.parse(bad).isEmpty()) never = false; } catch (Throwable t) { never = false; }
        }
        for (int i = 0; i < 40; i++) back.setFavourite("F" + i, 1, 1);
        check(never && back.favourites().size() == Places.MAX_FAVOURITES, "damaged stored places give an empty list, never an error; the list has an upper limit");
        back.clearRecent();
        boolean favouritesStay = back.recent().isEmpty() && !back.isEmpty();
        back.clearAll();
        check(favouritesStay && back.isEmpty(), "clear recent keeps the favourites; clear all empties both");
    }

    private static void sharedText() {
        GeoUri a = GeoUri.find("40.25031,-90.75012"), b = GeoUri.find("Meet me here: 40.25031, -90.75012 at noon"),
                c = GeoUri.find("Look geo:40.5,-90.25?z=15 now"), d = GeoUri.find("geo:0,0?q=40.25031,-90.75012(Shop)");
        check(a != null && Math.abs(a.lat - 40.25031) < 1e-9 && Math.abs(a.lon + 90.75012) < 1e-9 && b != null && Math.abs(b.lat - 40.25031) < 1e-9
                && c != null && c.lat == 40.5 && c.lon == -90.25 && d != null && Math.abs(d.lat - 40.25031) < 1e-9,
                "shared text: bare \"lat,lon\", a pair inside a sentence, a geo: link inside a sentence, a geo: link with q=");
        String[] none = {null, "", "hello", "call 555-0100", "version 1.2,3.4", "buy 12,34 of them", "3.14159", "95.12345,10.12345", "10.12345,190.12345",
                "about 1.5,2.5 units", "geo:abc", "https://example.com/?a=1,2", "NaN,NaN", "1e999,5.000", "40.25031;-90.75012 ",
                "x40.25031,-90.75012", "40.25031,-90.75012x"};
        boolean ok = true;
        StringBuilder which = new StringBuilder();
        for (String s : none) {
            try { if (GeoUri.find(s) != null) { ok = false; which.append(" [").append(s).append(']'); } } catch (Throwable t) { ok = false; which.append(" threw:").append(s); }
        }
        check(ok, "shared text without coordinates gives nothing: words, phone numbers, version numbers, whole numbers, out-of-range values" + which);
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100_000; i++) huge.append("9.");
        GeoUri late = GeoUri.find(huge + " 40.25031,-90.75012"), early = GeoUri.find("40.25031,-90.75012 " + huge);
        check(late == null && early != null && GeoUri.MAX_TEXT == 2000, "shared text: only the first 2000 characters are read, however long it is");
        boolean never = true;
        java.util.Random rnd = new java.util.Random(12);
        for (int i = 0; i < 3000 && never; i++) {
            StringBuilder s = new StringBuilder();
            String alphabet = "0123456789.,-+ geo:?q=()&;NaNInfinityeE\n\u0000%z";
            for (int k = rnd.nextInt(40); k > 0; k--) s.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            try {
                GeoUri g = GeoUri.find(s.toString());
                if (g != null && !(Math.abs(g.lat) <= 90 && Math.abs(g.lon) <= 180)) never = false;
            } catch (Throwable t) { never = false; }
        }
        check(never, "3000 random texts: never an error, never coordinates off the globe");
    }

    private static void link(String text, double lat, double lon, String query) {
        GeoUri.Handover h = GeoUri.handover(false, text);
        boolean ok = h.query.equals(query) && (Double.isNaN(lat) ? h.place == null : h.place != null && Math.abs(h.place.lat - lat) < 1e-9 && Math.abs(h.place.lon - lon) < 1e-9);
        check(ok, "map link " + text.replace('\n', ' ') + " -> " + (h.place == null ? "no place" : h.place.lat + "," + h.place.lon) + ", search \"" + h.query + "\"");
    }

    /** What a phone without a place search makes of a shared text; label = null: words, no place. */
    private static void near(String text, String label) {
        GeoUri.Handover h = GeoUri.handover(false, text, false);
        check(label == null ? h.place == null && !h.query.isEmpty() : h.place != null && Math.abs(h.place.lat - 40.25031) < 1e-9
                        && Math.abs(h.place.lon + 90.75012) < 1e-9 && h.label.equals(label) && h.query.isEmpty(),
                "no place search: " + text + " -> " + (h.place == null ? "no place" : h.label));
    }

    /** Links of Google Maps: the pin or the destination, never the middle of the map or the start of a route. */
    private static void mapLinks() {
        final double no = Double.NaN;
        String g = "https://www.google.com/maps";
        link(g + "/place/Luna+Cafe/@40.25,-90.7525,17z/data=!3m1!4b1!4m6!3m5!1s0x54:0x34!8m2!3d40.2506!4d-90.75!16s%2Fm%2F01", 40.2506, -90.75, "");
        link("Look: " + g + "/place/40%C2%B015'01.1%22N+90%C2%B045'00.4%22W/@40.2,-90.7,17z/data=!8m2!3d40.25031!4d-90.75012 nice", 40.25031, -90.75012, "");
        link(g + "/place/40.25031,-90.75012/@40.2222,-90.7111,17z", 40.25031, -90.75012, "");
        link(g + "/place/Luna+Cafe,+12+Mill+Road/@40.25,-90.7525,17z", no, no, "Luna Cafe, 12 Mill Road");
        link(g + "/dir/40.6062,-90.3321/40.25031,-90.75012/", 40.25031, -90.75012, "");
        link(g + "/dir/40.6062,-90.3321/40.4444,-90.4444/40.25031,-90.75012/@40.4,-90.5,12z/data=!3m1!4b1", 40.25031, -90.75012, "");
        link(g + "/dir//40.25031,-90.75012/@40.4,-90.5,12z", 40.25031, -90.75012, "");
        link(g + "/dir/40.6062,-90.3321//@40.4444,-90.5555,12z", no, no, "");
        link(g + "/dir/40.6062,-90.3321//", no, no, "");
        // one stop and no empty place for another: it is the destination
        link(g + "/dir/40.25031,-90.75012", 40.25031, -90.75012, "");
        link(g + "/dir/40.25031,-90.75012/@40.4444,-90.5555,12z", 40.25031, -90.75012, "");
        link(g + "/dir/Luna+Cafe/", no, no, "Luna Cafe");
        link(g + "/dir/Luna+Cafe/@40.4444,-90.5555,12z/data=!4m7!4m6!1m5!1m1!1s0x3:0x4!2m2!1d-90.75012!2d40.25031", 40.25031, -90.75012, "");
        link(g + "/dir/Mill+Road/Luna+Cafe/@40.4444,-90.5555,12z/data=!4m14!4m13!1m5!1m1!1s0x1:0x2!2m2!1d-90.3321!2d40.6062!1m5!1m1!1s0x3:0x4!2m2!1d-90.75012!2d40.25031!3e0",
                40.25031, -90.75012, "");
        // the destination's own numbers are missing: its name is searched for
        link(g + "/dir/Mill+Road/Luna+Cafe/@40.4444,-90.5555,12z/data=!4m14!4m13!1m5!1m1!1s0x1:0x2!2m2!1d-90.3321!2d40.6062!1m0!3e0", no, no, "Luna Cafe");
        link(g + "/dir/?api=1&origin=40.6062,-90.3321&destination=40.25031,-90.75012&travelmode=driving", 40.25031, -90.75012, "");
        link(g + "/dir/?api=1&origin=40.6062%2C-90.3321&destination=40.25031%2C-90.75012", 40.25031, -90.75012, "");
        link(g + "/dir/?api=1&origin=40.6062,-90.3321&destination=Luna+Cafe", no, no, "Luna Cafe");
        link(g + "/dir/?api=1&origin=40.6062,-90.3321", no, no, "");
        link("https://maps.google.com/maps?saddr=40.6062,-90.3321&daddr=40.25031,-90.75012", 40.25031, -90.75012, "");
        link("https://maps.google.com/?q=40.25031,-90.75012", 40.25031, -90.75012, "");
        link("https://maps.google.co.uk/maps?ll=40.4444,-90.5555&q=loc:40.25031,-90.75012", 40.25031, -90.75012, "");
        link(g + "/search/?api=1&query=40.25031%2C-90.75012", 40.25031, -90.75012, "");
        link(g + "/search/?api=1&query=Luna+Cafe&query_place_id=abc", no, no, "Luna Cafe");
        link(g + "/@40.25031,-90.75012,15z", 40.25031, -90.75012, "");         // nothing but the map's middle
        link("https://maps.apple.com/?saddr=40.6062,-90.3321&daddr=40.25031,-90.75012", 40.25031, -90.75012, "");
        link("https://maps.apple.com/?ll=40.25031,-90.75012&q=Luna", 40.25031, -90.75012, "");
        link("https://example.org/?at=40.25031,-90.75012", 40.25031, -90.75012, "");
        link("At 40.25031,-90.75012, see " + g + "/@40.4444,-90.5555,12z", 40.25031, -90.75012, "");
        // a place named by degrees, minutes and seconds
        link(g + "/place/40%C2%B030'00.0%22N+90%C2%B015'00.0%22W/@40.4444,-90.5555,17z", 40.5, -90.25, "");
        link(g + "/place/40%C2%B030'00.0%22S,+90%C2%B015'00.0%22E/", -40.5, 90.25, "");
        link(g + "/place/40%C2%B075'00.0%22N+90%C2%B015'00.0%22W/", no, no, "40\u00B075'00.0\"N 90\u00B015'00.0\"W");
        // several stops in an old link: the last one
        link("https://maps.google.com/maps?saddr=40.6062,-90.3321&daddr=40.4444,-90.4444+to:40.25031,-90.75012", 40.25031, -90.75012, "");
        link("https://maps.google.com/maps?saddr=Oak+Street&daddr=Mill+Road%20to%3ALuna+Cafe", no, no, "Luna Cafe");
        // shared without https://
        link("www.google.com/maps/dir/40.6062,-90.3321/40.25031,-90.75012", 40.25031, -90.75012, "");
        link("See google.co.uk/maps/place/Luna/@40.4444,-90.5555,12z/data=!8m2!3d40.25031!4d-90.75012", 40.25031, -90.75012, "");
        link("maps.google.com/?q=Luna+Cafe&ll=40.4444,-90.5555", no, no, "Luna Cafe");
        link("https://example.org/maps.google.com/?q=Luna&at=40.25031,-90.75012", 40.25031, -90.75012, "");
        // another site's route to a place in words: not its start
        link("https://maps.apple.com/?saddr=40.6062,-90.3321&daddr=12+Mill+Road", no, no, "12 Mill Road");
        link("https://maps.apple.com/?daddr=12+Mill+Road", no, no, "12 Mill Road");
        link("Dinner at Luna https://example.org/?destination=x1", no, no, "Dinner at Luna");
        // OpenStreetMap: the marker, and the end of a route, never its start
        String o = "https://www.openstreetmap.org/";
        link(o + "?mlat=40.25031&mlon=-90.75012#map=17/40.4444/-90.5555", 40.25031, -90.75012, "");
        link(o + "directions?engine=graphhopper_car&route=40.6062%2C-90.3321%3B40.25031%2C-90.75012#map=12/40.4444/-90.5555", 40.25031, -90.75012, "");
        link(o + "directions?route=40.6062,-90.3321;40.4444,-90.4444;40.25031,-90.75012", 40.25031, -90.75012, "");
        link(o + "directions?from=40.6062%2C-90.3321&to=40.25031%2C-90.75012", 40.25031, -90.75012, "");
        link(o + "directions?from=40.6062%2C-90.3321&to=12+Mill+Road", no, no, "12 Mill Road");
        link(o + "directions?route=40.6062%2C-90.3321%3B", no, no, "");
        link(o + "directions?route=40.6062%2C-90.3321", no, no, "");
        link(o + "directions?from=40.6062%2C-90.3321", no, no, "");
        link(o + "search?query=40.25031%2C-90.75012", 40.25031, -90.75012, "");
        // degrees in shared text, and typed into the search box
        link("40\u00B030'00.0\"N 90\u00B015'00.0\"W\nhttps://maps.app.goo.gl/AbCdEf123456", 40.5, -90.25, "");
        link("Meet at 40\u00B030\u203200\u2033S, 90\u00B015\u203200\u2033E, not 41.1234,-91.1234", -40.5, 90.25, "");
        link("Meet at 40.25031,-90.75012, not 40\u00B030'00.0\"N 90\u00B015'00.0\"W", 40.25031, -90.75012, "");
        link("140\u00B030'00.0\"N 90\u00B015'00.0\"W", no, no, "140\u00B030'00.0\"N 90\u00B015'00.0\"W");
        GeoUri typed = GeoUri.parse(" 40\u00B030' 0\" N, 90\u00B015' 0\" W ");
        check(typed != null && Math.abs(typed.lat - 40.5) < 1e-9 && Math.abs(typed.lon + 90.25) < 1e-9, "a place typed in degrees, minutes and seconds needs no search");
        // a phone without a place search: the middle of the map, said to be near; never that of a route
        near(g + "/place/Luna+Cafe/@40.25031,-90.75012,17z", "Near Luna Cafe");
        near("https://maps.google.com/?q=Luna+Cafe&sll=40.6062,-90.3321&ll=40.25031,-90.75012", "Near Luna Cafe");
        near(g + "/place/Home?ll=40.25031,-90.75012", "Near the shared place");
        near(g + "/dir/Mill+Road/Luna+Cafe/@40.25031,-90.75012,12z", null);
        near("https://maps.google.com/?saddr=Mill+Road&daddr=Luna+Cafe&ll=40.25031,-90.75012", null);
        near("Luna Cafe", null);
        // the app's own share: a name and a short link, which holds no place
        link("Luna Cafe\nhttps://maps.app.goo.gl/AbCdEf123456?g_st=ac", no, no, "Luna Cafe");
        link("https://maps.app.goo.gl/AbCdEf123456", no, no, "");
        link("HTTP://example.org/a Dinner at Luna", no, no, "Dinner at Luna");
    }

    private static void arrival() {
        TimeZone utc = TimeZone.getTimeZone("UTC"), plus2 = TimeZone.getTimeZone("GMT+02:00");
        long t = 1_797_000_000_000L;            // some day; made a round start below
        long start = t - Math.floorMod(t, 86_400_000L) + 16 * 3600_000L + 50 * 60_000L;       // 16:50 UTC
        check(Guide.arrival(start, 15 * 60, utc, false).equals("5:05 PM") && Guide.arrival(start, 15 * 60, utc, true).equals("17:05")
                && Guide.arrival(start, 15 * 60, plus2, true).equals("19:05"), "arrival: now plus the trip time, in the phone's zone and clock style");
        check(Guide.arrival(start, 8 * 3600, utc, true).equals("00:50") && Guide.arrival(start, 8 * 3600, utc, false).equals("12:50 AM")
                && Guide.arrival(start, 19 * 3600 + 10 * 60, utc, false).equals("12:00 PM") && Guide.arrival(start, -50, utc, true).equals("16:50"),
                "arrival: past midnight, noon and midnight in 12-hour style, never before now");
        check(Guide.summary(12_300, 15 * 60, start, utc, false, false).equals("12 km \u00B7 15 min \u00B7 5:05 PM")
                && Guide.summary(161_000, 2 * 3600 + 5 * 60, start, utc, true, true).equals("100 mi \u00B7 2 h 5 min \u00B7 18:55"),
                "route in one line: distance, time, arrival (" + Guide.summary(161_000, 2 * 3600 + 5 * 60, start, utc, true, true) + ")");
    }

    private static void waiting() {
        NavState w = NavSession.message(NavSession.TEXT_WAITING_GPS);
        check(w.active && w.maneuver == Maneuver.WAITING && "Waiting for GPS".equals(w.nextRoad) && w.distanceToTurnMeters < 0,
                "\"Waiting for GPS\" is a state with the waiting picture and no distance");
        ArrowArt.Art dots = ArrowArt.of(Maneuver.WAITING, 0), straight = ArrowArt.of(Maneuver.STRAIGHT, 0);
        check(dots.fills.size() == 3 && dots.main.isEmpty() && !dots.signature().equals(straight.signature())
                && dots.signature().equals(ArrowArt.of(Maneuver.WAITING, 3).signature()),
                "finding a route shows three dots, not a straight-ahead arrow");
    }

    private static void tileCheck() {
        try {
            File dir = Files.createTempDirectory("hodegos-check").toFile();
            File tiny = new File(dir, "E35_N45.rd5"), junk = new File(dir, "E40_N45.rd5");
            Files.write(tiny.toPath(), new byte[] {1, 2, 3});
            byte[] noise = new byte[4096];
            new java.util.Random(5).nextBytes(noise);
            Files.write(junk.toPath(), noise);
            String a = BRouterRouter.checkTile(tiny, null), b = BRouterRouter.checkTile(junk, null), c = BRouterRouter.checkTile(new File(dir, "missing.rd5"), null),
                    d = BRouterRouter.checkTile(null, null);
            check("too short".equals(a) && b != null && "too short".equals(c) && "too short".equals(d),
                    "downloaded file check: a stub, random bytes and a missing file are refused (" + b + ")");
            boolean noPlace = true;
            for (String s : new String[] {a, b, c}) noPlace &= !s.contains("_N45") && !s.contains(dir.getName());
            check(noPlace, "the reason never names the file");
            tiny.delete();
            junk.delete();
            dir.delete();
        } catch (Exception e) {
            check(false, "downloaded file check: " + e);
        }
    }

    private static void regionNames() {
        try {
            Regions r = Regions.parse(new String(Files.readAllBytes(new File("app/assets/routing/regions.json").toPath()), StandardCharsets.UTF_8),
                    new String(Files.readAllBytes(new File("app/assets/routing/tiles.json").toPath()), StandardCharsets.UTF_8));
            String name = r.nameFor("W85_N25");
            check("Florida".equals(name) && r.nameFor("E0_S90") == null && r.nameFor(null) == null && r.nameFor("nonsense") == null,
                    "a missing map file is named by its state or province (" + name + "), not by its file name");
            // New York City, Washington, Cincinnati, and a map California shares with Mexico
            check(r.nameFor("W75_N40") == null && r.nameFor("W80_N35") == null && r.nameFor("W85_N35") == null && r.nameFor("W120_N30") == null && r.nameFor("E5_N45") == null,
                    "a map several states or countries share gets no name: it would be another state's");
        } catch (Exception e) {
            check(false, "region names: " + e);
        }
    }

    /** The catalogue is the whole world's, the packs of this version hold a part of it. */
    private static void shippedMaps() {
        try {
            Regions r = Regions.parse(new String(Files.readAllBytes(new File("app/assets/routing/regions.json").toPath()), StandardCharsets.UTF_8),
                    new String(Files.readAllBytes(new File("app/assets/routing/tiles.json").toPath()), StandardCharsets.UTF_8));
            Map<String, Object> index = Json.parseObject(new String(Files.readAllBytes(new File("app/assets/routing/packs.json").toPath()), StandardCharsets.UTF_8));
            Set<String> named = Json.obj(index, "names").keySet(), shipped = new HashSet<>(), listed = new HashSet<>();
            for (Object p : Json.obj(index, "packs").values()) {
                List<String> tiles = new ArrayList<>();
                for (Object t : Json.arr(Json.obj(p), "tiles")) tiles.add(String.valueOf(t));
                listed.addAll(tiles);
                shipped.addAll(Downloads.shipped(tiles, named));
            }
            check(shipped.equals(named) && listed.size() > shipped.size() && Downloads.shipped(list("E5_N45", "E10_N45"), set("E10_N45")).equals(list("E10_N45"))
                    && Downloads.shipped(list("E5_N45"), set()).equals(list("E5_N45")), "packs: " + shipped.size() + " of the " + listed.size() + " maps in the table are in this version's packs; without that list all of them count");
            Regions o = r.offered(shipped);
            boolean none = true, some = true;
            long usa = 0;
            for (Regions.Region x : r.all()) {
                long bytes = 0;
                for (String t : x.tiles) if (shipped.contains(t)) bytes += r.tileBytes(t);
                Regions.Region y = o.byId(x.id);
                if (bytes == 0 || bytes < x.bytes / 10) none &= y == null;
                else some &= y != null && y.bytes == bytes && y.tiles.equals(x.tiles) && y.name.equals(x.name);
                if (x.id.equals("usa")) usa = bytes;
            }
            check(none && some && usa > 1_000_000_000L && o.byId("usa").bytes == r.byId("usa").bytes && o.countries().size() < r.countries().size()
                            && !o.partly(o.byId("usa").tiles) && !r.partly(r.byId("can").tiles) && o.byId("can") != null && o.partly(o.byId("can").tiles),
                    "maps on offer: only countries and states with a map in the packs (" + o.countries().size() + " of " + r.countries().size() + " countries), sized by what will come; Canada is there in part");
            check(o.world() == null && r.world() != null && r.offered(r.tileNames()).world().bytes == r.world().bytes && r.offered(null) == r && r.offered(set()) == r,
                    "maps on offer: \"Entire world\" only when no country is left out");
            Regions small = Regions.parse("{\"regions\":[{\"id\":\"aaa\",\"name\":\"Aland\",\"tiles\":[\"E5_N45\",\"E10_N45\"]},{\"id\":\"bbb\",\"name\":\"Bland\",\"tiles\":[\"E15_N45\"]}]}",
                    "{\"listed\":\"some day\",\"tiles\":{\"E5_N45\":10,\"E10_N45\":20,\"E15_N45\":40}}").offered(set("E10_N45"));
            check(small.countries().size() == 1 && small.byId("aaa").bytes == 20 && small.bytes(list("E5_N45", "E15_N45")) == 0 && small.exists("E15_N45")
                    && small.existing(list("E15_N45")).size() == 1, "maps on offer: a map that is not in the packs still exists, it only has nothing to download");
        } catch (Exception e) {
            check(false, "maps on offer: " + e);
        }
    }

    /** The size told for a download or an update is that of the whole packs, as they come. */
    private static void packSizes() {
        try {
            Regions r = Regions.parse(new String(Files.readAllBytes(new File("app/assets/routing/regions.json").toPath()), StandardCharsets.UTF_8),
                    new String(Files.readAllBytes(new File("app/assets/routing/tiles.json").toPath()), StandardCharsets.UTF_8));
            Map<String, Object> index = Json.parseObject(new String(Files.readAllBytes(new File("app/assets/routing/packs.json").toPath()), StandardCharsets.UTF_8));
            Set<String> named = Json.obj(index, "names").keySet();
            Map<String, String> packOf = new HashMap<>();
            Map<String, List<String>> tilesOf = new HashMap<>();
            for (Map.Entry<String, Object> p : Json.obj(index, "packs").entrySet()) {
                List<String> tiles = new ArrayList<>();
                for (Object t : Json.arr(Json.obj(p.getValue()), "tiles")) tiles.add(String.valueOf(t));
                tiles = Downloads.shipped(tiles, named);
                for (String t : tiles) packOf.put(t, p.getKey());
                tilesOf.put(p.getKey(), tiles);
            }
            List<String> one = list("W110_N45");
            Set<String> all = Downloads.withPacks(one, set(), packOf, tilesOf);
            check(all.size() == 8 && all.containsAll(tilesOf.get(packOf.get("W110_N45"))) && r.bytes(all) > 10 * r.bytes(one),
                    "one small map brings its whole pack: " + Downloads.size(r.bytes(one)) + " of " + Downloads.size(r.bytes(all)) + ", without street names");
            check(Downloads.withPacks(one, set("W110_N45"), packOf, tilesOf).equals(set("W110_N45")) && Downloads.withPacks(list("E0_S90"), null, packOf, tilesOf).equals(set("E0_S90"))
                    && Downloads.withPacks(one, null, packOf, tilesOf).equals(all), "... but not when it is on the phone already; a map in no pack brings only itself");
            // Hawaii: a few MB in two packs, one of which also holds land far bigger than the islands
            Map<String, Object> names = Json.obj(index, "names");
            java.util.function.ToLongFunction<String> size = t -> r.tileBytes(t) + (names.get(t) instanceof Number ? ((Number) names.get(t)).longValue() : 0);
            List<String> hawaii = r.byId("us-hi").tiles;
            long own = 0, comes = 0, table = 0;
            for (String t : hawaii) own += size.applyAsLong(t);
            for (String t : Downloads.withPacks(hawaii, set(), packOf, tilesOf)) comes += size.applyAsLong(t);
            for (Object p : Json.obj(index, "packs").values()) if (Json.arr(Json.obj(p), "tiles").contains("W155_N15")) table = ((Number) Json.obj(p).get("bytes")).longValue();
            long room = Downloads.largestPack(hawaii, set(), packOf, tilesOf, size);
            check(own < 6_000_000 && comes > 10 * own && Downloads.extraNote(own, comes).equals(Downloads.size(comes - own) + " of this is other maps that come with it."),
                    "Hawaii is " + Downloads.size(own) + " and " + Downloads.size(comes) + " come: the screen says what the rest is");
            check(room > 0 && room <= comes && table > 2 * room && Downloads.largestPack(hawaii, new HashSet<>(hawaii), packOf, tilesOf, size) == 0
                    && Downloads.largestPack(list("E0_S90"), null, packOf, tilesOf, size) == 0,
                    "the room for the store's copy counts only the maps this version ships: " + Downloads.size(room) + ", not the " + Downloads.size(table) + " of the world's table");
        } catch (Exception e) {
            check(false, "pack sizes: " + e);
        }
        long made = 5000;
        Map<String, Long> tile = Map.of("W110_N45", 5000L, "W105_N45", 4000L, "W100_N45", 5000L, "W95_N45", 4000L), names = Map.of("W110_N45", 5000L, "W105_N45", 4000L, "W95_N45", 4000L);
        List<String> old = Downloads.outdated(list("W110_N45", "W105_N45", "W100_N45", "W95_N45"), set("W95_N45"), made, t -> tile.getOrDefault(t, -1L), t -> true, t -> names.getOrDefault(t, -1L));
        check(old.equals(list("W105_N45", "W100_N45")), "an update fetches only old maps and those without their street names, none that no pack has");
    }

    /** What a pack brings besides the maps asked for: told once in the progress, and dropped with them. */
    private static void packMates() {
        Map<String, String> packOf = Map.of("E5_N45", "m_a", "E10_N45", "m_a", "E15_N45", "m_a", "E20_N45", "m_b");
        List<String> queue = list("E5_N45", "E20_N45", "E10_N45", "E15_N45");
        check(Downloads.arriveWith(queue, "m_a", packOf::get).equals(list("E5_N45", "E10_N45", "E15_N45")) && Downloads.arriveWith(queue, "m_c", packOf::get).isEmpty()
                && Downloads.arriveWith(list("E0_N0"), null, packOf::get).isEmpty(), "progress: every queued map of a pack is counted with the pack it arrives in");
        Map<String, List<String>> tilesOf = Map.of("m_a", list("E5_N45", "E10_N45", "E15_N45"), "m_b", list("E20_N45"));
        java.util.function.ToLongFunction<String> size = t -> t.equals("E5_N45") ? 100 : t.equals("E10_N45") ? 20 : t.equals("E15_N45") ? 3 : 1000;
        check(Downloads.toCome(list("E10_N45", "E20_N45"), t -> true, packOf::get, tilesOf::get, size) == 1123
                && Downloads.toCome(list("E10_N45", "E15_N45"), t -> t.equals("E15_N45"), packOf::get, tilesOf::get, size) == 123
                && Downloads.toCome(list("E10_N45", "E15_N45"), t -> false, packOf::get, tilesOf::get, size) == 23
                && Downloads.toCome(list("E0_N0"), t -> true, t -> null, tilesOf::get, t -> 7) == 7 && Downloads.toCome(list(), t -> true, packOf::get, tilesOf::get, size) == 0,
                "what is still to come counts a pack whole and once, also when a part of it is on the phone already");
        check(Downloads.copied(false, false, false) && Downloads.copied(true, true, false) && Downloads.copied(true, false, true) && !Downloads.copied(true, false, false),
                "an update does not bring back a map of the pack that the user deleted");
        Downloads.Fetched run = new Downloads.Fetched();
        run.tile("E5_N45", true);
        run.tile("E10_N45", false);
        boolean before = run.has("m_a", "E5_N45");
        run.pack("m_a");
        boolean left = Downloads.notInPack(false, -1, run.has("m_a", "E10_N45")), sea = Downloads.notInPack(false, -1, run.has("m_a", "E15_N45"));
        run.tile("E10_N45", true);
        check(!before && run.has("m_a", "E5_N45") && !left && sea && run.has("m_a", "E10_N45") && !run.has("m_b", "E20_N45"),
                "a map an update left out and the user chose meanwhile is fetched, not called \"not available\"");
        run.clear();
        check(!run.has("m_a", "E5_N45"), "the next run of the download fetches a pack anew");
        dev.hodegos.route.ChosenMaps two = new dev.hodegos.route.ChosenMaps();
        two.put("around-100", "Around me, 60 mi", list("E5_N45"));
        two.put("around-200000", "Around me, 60 mi", list("E20_N45"));
        two.put("around-300000", "Around me, 30 mi", list("E20_N45"));
        two.put("extra", "Maps for a route", list("E20_N45"));
        List<String> shown = new ArrayList<>(), later = new ArrayList<>();
        for (dev.hodegos.route.ChosenMaps.Entry e : two.all()) shown.add(two.shownName(e, ms -> "day " + ms / 86_400_000, ms -> "ms " + ms));
        two.put("around-200060", "Around me, 60 mi", list("E10_N45"));
        for (dev.hodegos.route.ChosenMaps.Entry e : two.all()) later.add(two.shownName(e, ms -> "day " + ms / 86_400_000, ms -> "ms " + ms));
        check(shown.equals(list("Around me, 60 mi, day 0", "Around me, 60 mi, day 2", "Around me, 30 mi", "Maps for a route"))
                && later.get(0).equals("Around me, 60 mi, day 0") && later.get(1).equals("Around me, 60 mi, ms 200000000") && later.get(4).equals("Around me, 60 mi, ms 200060000"),
                "two circles of one size are told apart by their day, or by the time on one day " + later);
        check(Downloads.dropWith(queue, list("E5_N45"), set("E20_N45"), packOf::get).equals(set("E5_N45", "E10_N45", "E15_N45"))
                && Downloads.dropWith(queue, list("E5_N45"), set("E15_N45"), packOf::get).equals(set("E5_N45"))
                && Downloads.dropWith(list("E20_N45"), list("E5_N45"), set(), packOf::get).equals(set("E5_N45"))
                && Downloads.dropWith(list("E0_N0"), list("E0_N0"), set(), t -> null).equals(set("E0_N0")),
                "deleting a map whose download stopped also drops what was queued only because it comes along, not what another choice needs");
        check(Downloads.extraNote(5_000_000, 5_000_000).isEmpty() && Downloads.extraNote(5_000_000, 5_100_000).isEmpty() && Downloads.extraNote(0, 0).isEmpty()
                && Downloads.extraNote(5_000_000, 62_000_000).equals("57 MB of this is other maps that come with it."), "a download of only the chosen maps carries no note");
        java.util.function.ToLongFunction<java.util.Collection<String>> mb1 = all -> all.size() * 1_000_000L;
        check(Downloads.extraNote(list("E5_N45", "E10_N45"), list("E5_N45", "E10_N45"), mb1).isEmpty()
                && Downloads.extraNote(list("E5_N45", "E10_N45"), list("E5_N45", "E10_N45", "E15_N45"), mb1).equals("1 MB of this is other maps that come with it."),
                "a chosen map that is on the phone and comes again with its pack is not called another map");
        check(Downloads.waitsFor(true, false, false) == null && Downloads.waitsFor(false, true, true).equals(Downloads.MSG_NO_NETWORK) && Downloads.waitsFor(true, true, false).equals(Downloads.MSG_WIFI)
                && Downloads.waitsFor(true, false, true).equals(Downloads.MSG_STORE_WIFI) && Downloads.waitsFor(true, true, true).equals(Downloads.MSG_STORE_WIFI) && !Downloads.MSG_STORE_WIFI.equals(Downloads.MSG_WIFI),
                "a pack Google Play sends only over Wi-Fi is said as such: \"Use mobile data\" would not help");
        long mb = 1_000_000, free = 300 * mb;
        check(!Downloads.fits(Downloads.packRoom(200 * mb, 200 * mb, 0), free) && Downloads.fits(Downloads.packRoom(0, 200 * mb, 0), free) && Downloads.fits(Downloads.packRoom(120 * mb, 0, 60 * mb), free),
                "a pack is fetched only when it fits twice, or is on the phone already; an update needs room for one map more");
    }

    /** Map files of the user's own: what is said about each, and one add at a time for the whole app. */
    private static void addingFiles() {
        AddFiles.Result ok = AddFiles.Result.ADDED, bad = AddFiles.Result.NOT_A_MAP, full = AddFiles.Result.FULL, failed = AddFiles.Result.FAILED;
        check(AddFiles.words(List.of(ok)).equals("Added 1 map file.") && AddFiles.words(List.of(ok, bad, ok)).equals("Added 2 map files. 1 file is not a map for Hodegos.")
                && AddFiles.words(List.of(bad, bad)).equals("2 files are not maps for Hodegos.") && AddFiles.words(List.of()).isEmpty(), "added map files: how many, and how many are no maps");
        check(AddFiles.words(List.of(full)).equals("Not enough storage for 1 file. Free up space.") && AddFiles.words(List.of(failed)).equals("1 file could not be copied. Try again.")
                && AddFiles.words(List.of(ok, full, full)).equals("Added 1 map file. Not enough storage for 2 files. Free up space."),
                "added map files: a full phone or a file that cannot be read is not called a wrong file");
        check(AddFiles.tooBig(100_000_000, 120_000_000) && !AddFiles.tooBig(100_000_000, 200_000_000) && !AddFiles.tooBig(0, 0) && !AddFiles.tooBig(-1, 0) && !AddFiles.tooBig(100, Long.MAX_VALUE),
                "added map files: one that does not fit is not begun; one of unknown size is tried");
        AddFiles a = new AddFiles();
        boolean first = !a.running() && a.takeNote() == null && a.begin() && a.running(), second = a.begin();
        a.end(List.of(ok));
        check(first && !second && !a.running() && "Added 1 map file.".equals(a.takeNote()) && a.takeNote() == null && a.begin(),
                "added map files: a second add does not begin while one runs; the result is told once, by whichever screen is open");
    }

    /** A map from a pack: when there is nothing to fetch for it, what the store's failures mean, and a pack that stopped arriving. */
    private static void packRules() {
        long made = 5000;
        check(Downloads.upToDate(false, made, 3000, true, 3000, false) && !Downloads.upToDate(false, made, -1, true, -1, false)
                && !Downloads.upToDate(false, made, 5000, true, -1, false) && Downloads.upToDate(false, made, 5000, false, -1, false),
                "a map without the street names its pack holds is not finished: Resume fetches them");
        check(Downloads.upToDate(true, made, 5000, true, 5000, false) && !Downloads.upToDate(true, made, 4000, true, 4000, false)
                && !Downloads.upToDate(true, made, 5000, true, -1, false) && !Downloads.upToDate(true, made, 5000, true, 4000, false)
                && !Downloads.upToDate(true, 0, 5000, true, 5000, false), "an update skips a map only when the map and its street names are this version's");
        check(Downloads.upToDate(false, made, 5000, true, -1, true) && Downloads.upToDate(true, made, 5000, true, 4000, true)
                && !Downloads.upToDate(false, made, -1, true, -1, true) && !Downloads.upToDate(true, 0, 5000, true, 5000, true),
                "a pack that was just copied is not fetched again for street names that failed their check");
        check(!Downloads.upToDate(true, made, 4000, true, 4000, true) && Downloads.upToDate(false, made, 4000, true, 4000, true),
                "... but an update still renews an old map whose pack was copied for a missing map beside it");
        check(Downloads.setupNote(false, false, "").equals("The map is downloading.") && Downloads.setupNote(true, false, "Waiting for Wi-Fi").equals("Waiting for Wi-Fi.")
                && Downloads.setupNote(true, false, Downloads.MSG_BUSY).equals(Downloads.MSG_BUSY) && Downloads.setupNote(true, false, "").equals("Download paused.")
                && Downloads.setupNote(false, true, "").equals("Download stopped.") && Downloads.setupNote(false, true, Downloads.MSG_FULL).equals("Download stopped. " + Downloads.MSG_FULL),
                "setup wizard: \"The map is downloading\" only while it is; else what it waits for or why it stopped");
        check(Downloads.setupMissing(0, 0).equals("No offline maps yet: no directions.") && Downloads.setupMissing(0, 2).equals("Offline map not downloaded yet: no directions.")
                && Downloads.setupMissing(1, 0).isEmpty() && Downloads.setupMissing(1, 3).isEmpty(),
                "setup wizard, last step: a map that is still to come counts as missing");
        check(Downloads.notInPack(true, -1, true) && Downloads.notInPack(false, -1, true) && !Downloads.notInPack(true, 4000, true) && !Downloads.notInPack(true, -1, false),
                "a map its pack turned out not to have does not fetch the pack again, in an update neither");
        String one = Downloads.packsNote("", "m_a", true), two = Downloads.packsNote(one, "m_b", true);
        check(one.equals("m_a") && two.equals("m_a,m_b") && Downloads.packsNote(two, "m_b", true).equals(two) && Downloads.packsNote(two, "m_a", false).equals("m_b")
                && Downloads.packsNote(one, "m_a", false).isEmpty() && Downloads.packsNote(null, "m_a", false).isEmpty(),
                "a pack asked of the store is remembered until it is given back");
        check(Downloads.packsLeft(two, set("m_b")).equals(list("m_a")) && Downloads.packsLeft(two, set()).equals(list("m_a", "m_b")) && Downloads.packsLeft(two, set("m_a", "m_b")).isEmpty()
                && Downloads.packsLeft("", set()).isEmpty() && Downloads.packsLeft(null, set()).isEmpty(),
                "a pack the app did not live to give back goes when nothing queued needs it (after a cancel: all of them)");
        Downloads.Verdict net = Downloads.onStoreError(Downloads.STORE_NETWORK, "x", true, true, 0), off = Downloads.onStoreError(Downloads.STORE_NETWORK, "x", false, true, 0),
                full = Downloads.onStoreError(Downloads.STORE_FULL, "x", true, true, 0), other = Downloads.onStoreError(-3, "Store says no.", true, false, 0),
                hidden = Downloads.onStoreError(Downloads.STORE_BACKGROUND, "Store says no.", true, false, 0), shown = Downloads.onStoreError(Downloads.STORE_BACKGROUND, "Store says no.", true, true, 0);
        check(net.action == Downloads.Action.RETRY && net.waitMs == 5000 && off.action == Downloads.Action.PAUSE && Downloads.MSG_NO_NETWORK.equals(off.message)
                && Downloads.onStoreError(Downloads.STORE_NETWORK, "x", true, true, Downloads.MAX_RETRIES).action == Downloads.Action.STOP
                && Downloads.onStoreError(0, "x", false, true, 9).action == Downloads.Action.PAUSE,
                "the store lost the network: waits for it, or tries again a few times; never an end at the first failure");
        check(full.action == Downloads.Action.STOP && full.message.equals(Downloads.MSG_FULL) && Downloads.onStoreError(Downloads.STORE_FULL, "x", false, true, 0).message.equals(Downloads.MSG_FULL)
                && other.action == Downloads.Action.STOP && other.message.equals("Store says no."), "the store found the phone full: said as such; any other refusal stops with its own message");
        check(hidden.action == Downloads.Action.STOP && hidden.message.equals(Downloads.MSG_STORE_OPEN) && shown.action == Downloads.Action.STOP && shown.message.equals("Store says no.")
                && !Downloads.autoResume(shown.message, false, true),
                "the store refuses while the app is in the background: says to open it; the same with a screen shown is a plain refusal, not tried again by itself");
        // on mobile data without "Wi-Fi only" opening the screen starts nothing, so the text names the button instead
        check(Downloads.MSG_STORE_OPEN.contains("Resume it in Offline maps") && !Downloads.MSG_STORE_OPEN.contains("Open Offline maps") && !Downloads.autoResume(Downloads.MSG_STORE_OPEN, true, false),
                "the text of that stop points to Resume, never promises that opening the screen is enough");
        check(Downloads.filesToAdd(list()).isEmpty() && Downloads.filesToAdd(list("E5_N45")).equals("Missing map file: E5_N45.rd5. Add it with \"Add map files\" below.")
                && Downloads.filesToAdd(list("E5_N45", "E10_N45")).equals("Missing map files: E5_N45.rd5, E10_N45.rd5. Add them with \"Add map files\" below."),
                "a build without a store names the map files that are missing");
        notices();
        Downloads.Arrival a = new Downloads.Arrival();
        boolean ok = a.arrived(0, 0) && !a.arrived(0, 300) && a.arrived(100, 300) && !a.arrived(100, 300);
        check(ok, "a pack on its way keeps the phone awake only while bytes arrive");
        boolean early = false;
        for (long t = 0; t < 59_000; t += 1000) early |= a.lost(false, t);
        boolean blip = a.lost(true, 59_000) || a.lost(false, 60_000) || a.lost(false, 119_000), gone = a.lost(false, 120_000);
        a.arrived(200, 300);
        boolean again = a.lost(false, 121_000);
        a.arrived(300, 300);
        check(!early && !blip && gone && !again && !a.lost(false, 999_000), "a pack is given up for now after a minute without any network, not after a short gap, while bytes still come or when all of it is here");
    }

    /** The app carries BRouter's NOTICE, not its sources: every copyright notice in the polygon code has to be in it. */
    private static void notices() {
        try {
            File dir = new File("app/third_party/brouter");
            String notice = new String(Files.readAllBytes(new File(dir, "NOTICE").toPath()), StandardCharsets.UTF_8).replaceAll("\\s+", " "),
                    code = new String(Files.readAllBytes(new File(dir, "brouter-core/btools/router/OsmNogoPolygon.java").toPath()), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("/\\*+\\s*(Copyright.*?)\\s*\\*+/", java.util.regex.Pattern.DOTALL).matcher(code);
            int found = 0, missing = 0;
            while (m.find()) { found++; if (!notice.contains(m.group(1).replaceAll("\\s+", " "))) missing++; }
            check(found == 4 && missing == 0, "the copyright notices of the polygon code are in the NOTICE the app shows");
        } catch (java.io.IOException e) {
            check(false, "the third-party notices can be read (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static void report() {
        ReportBuilder.Data d = new ReportBuilder.Data();
        String unknown = ReportBuilder.diagnostics(d);
        d.osmFiles = 0;
        d.placeSearch = false;
        String none = ReportBuilder.diagnostics(d);
        d.osmFiles = 1; d.osmBytes = 61_400_000;
        String one = ReportBuilder.diagnostics(d);
        d.osmFiles = 7; d.osmBytes = 1_840_000_000L;
        d.placeSearch = true;
        d.navigating = true;
        d.navSource = "OpenStreetMap (offline)";
        String many = ReportBuilder.diagnostics(d);
        check(unknown.contains("Offline maps: unknown\n") && none.contains("Offline maps: none\n") && one.contains("Offline maps: 1, 61 MB\n")
                && many.contains("Offline maps: 7, 1840 MB\n"), "report: offline maps as a count and a size");
        check(none.contains("Place search on the phone: no\n") && many.contains("Place search on the phone: yes\n") && many.contains("Navigating: yes")
                && many.contains("OpenStreetMap (offline)"), "report: place search yes or no, navigating yes or no, the source");
        boolean clean = true;
        for (String t : new String[] {unknown, none, one, many}) clean &= !t.matches("(?s).*[EW]\\d{1,3}_[NS]\\d{1,2}.*") && !t.contains(".rd5") && !t.toLowerCase().contains("destination");
        check(clean, "report: no map file names, no destination");
        // the fields the report can carry about maps are a count, a size and a yes/no: nothing that could hold a place
        boolean fields = true;
        try {
            fields = ReportBuilder.Data.class.getField("osmFiles").getType() == int.class && ReportBuilder.Data.class.getField("osmBytes").getType() == long.class
                    && ReportBuilder.Data.class.getField("placeSearch").getType() == Boolean.class;
            for (java.lang.reflect.Field f : ReportBuilder.Data.class.getFields()) {
                String n = f.getName().toLowerCase();
                if (n.contains("tile") || n.contains("dest") || n.contains("recent") || n.contains("favourite") || n.contains("search") && f.getType() == String.class) fields = false;
            }
        } catch (ReflectiveOperationException e) {
            fields = false;
        }
        check(fields, "report: no field for tile names, destinations, recent places, favourites or search text");
        String line = ReportBuilder.logLine("10:11:12 map download: E35_N45.rd5 failed, E5_N45 next, E35_N45.rd5.part kept", Collections.emptyMap());
        check(!line.contains("E35_N45") && !line.contains("E5_N45") && line.contains("[map file]") && line.contains("map download")
                && ReportBuilder.redact("WEST_N1 and E5_Nx stay, mode W1_N2x too", null).equals("WEST_N1 and E5_Nx stay, mode W1_N2x too"),
                "report: a map file name that reached the log anyway is blanked (" + line + ")");
    }
}
