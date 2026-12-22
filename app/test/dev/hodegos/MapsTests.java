package dev.hodegos;

import dev.hodegos.nav.ArrowArt;
import dev.hodegos.nav.NavState;
import dev.hodegos.report.ReportBuilder;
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
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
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
        arrival();
        waiting();
        tileCheck();
        regionNames();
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
                && !Downloads.autoResume("", true, false),
                "after a restart: a download cut short goes on; one that stopped for a reason, or onto mobile data unasked, does not");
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
            Regions.Region one = r.byId("us-ks");
            String name = one == null ? null : r.nameFor(one.tiles.get(0));
            boolean state = false;
            if (name != null) for (Regions.Region s : r.statesOf("usa")) state |= s.name.equals(name);
            check(state && r.nameFor("E0_S90") == null && r.nameFor(null) == null && r.nameFor("nonsense") == null,
                    "a missing map file is named by its state or province (" + name + "), not by its file name");
        } catch (Exception e) {
            check(false, "region names: " + e);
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
