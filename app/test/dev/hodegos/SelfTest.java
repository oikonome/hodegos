package dev.hodegos;

import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.nav.NavText;
import dev.hodegos.nav.UnitWatch;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.Link;
import dev.hodegos.proto.Proto;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * JVM self-tests (no Android, no phone, no dash): the navigation controller against a fake dash, the
 * navigation text parsers, dash faces, weather, the link gate, notification rules, link robustness, the
 * problem report and the units and parked-spot arithmetic. Everything is built on made-up values.
 */
public final class SelfTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    /** Runs every suite and returns the number of failures. */
    static int suites() throws Exception {
        System.out.println("== navigation controller against a fake dash (made-up roads)");
        navController();
        System.out.println("== navigation text parsers (distance, trip line)");
        navText();
        System.out.println("== designs: spec storage, theme packages, import validation, upload to a fake dash");
        FaceTests.designs();
        System.out.println("== weather: WMO codes, Open-Meteo answers, WEATHER_UPDATE bytes");
        FaceTests.weather();
        System.out.println("== one transfer task at a time (link gate)");
        FaceTests.gate();
        FaceTests.refusals();
        FaceTests.editing();
        System.out.println("== show on the dash: notification rules, de-duplication, rate limit, calls, command bytes");
        NotifyTests.run();
        System.out.println("== link robustness, privacy rules, elements on the screen");
        RobustTests.run();
        System.out.println("== report a problem: diagnostics sections, redaction, size cap, subject");
        ReportTests.run();
        System.out.println("== odometer unit, distance and direction, parked spot");
        GeoTests.run();
        System.out.println("== map arithmetic, tile rules");
        MapGeoTests.run();
        System.out.println("== offline maps and destinations: download queue, resume, back-off, shared files, places, shared text, arrival time, report");
        MapsTests.run();
        System.out.println("== a running navigation and the Navigate screen: foreground rules, GPS watch, hand-overs, search area, route line");
        NavUiTests.run();
        System.out.println("== texts the screens build: labels from other apps, offline maps wording");
        UiTextTests.run();
        System.out.println("== street names: names pack format, the road at a place, roads for the map, naming a route, texts");
        NamesTests.run();
        return failures + FaceTests.failures + NotifyTests.failures + RobustTests.failures + ReportTests.failures + GeoTests.failures
                + MapGeoTests.failures + MapsTests.failures + NavUiTests.failures + UiTextTests.failures + NamesTests.failures;
    }

    public static void main(String[] a) throws Exception {
        int f = suites();
        System.out.println(f == 0 ? "ALL PASS" : f + " FAILURE(S)");
        System.exit(f == 0 ? 0 : 1);
    }


    // ------------------------------------------------------------------ navigation controller


    interface Cond { boolean ok(); }

    static boolean waitFor(long ms, Cond c) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.ok()) return true; Thread.sleep(10); }
        return c.ok();
    }

    /** A clean fake dash (no injected faults) and a connected Dash on it. */
    static Object[] cleanDash(List<String> log) throws IOException { return fakeDash(log, false); }

    /** A fake dash and a connected Dash on it; faults = the link loses and repeats frames (see FakeDash). */
    static Object[] fakeDash(List<String> log, boolean faults) throws IOException {
        FakeDash.Pipe a2d = new FakeDash.Pipe(), d2a = new FakeDash.Pipe();
        FakeDash fd = new FakeDash(a2d, d2a, 7);
        if (!faults) fd.dropAppFrameEvery = fd.loseAckEvery = fd.dupDashFrameEvery = 0;
        fd.start();
        Dash dash = new Dash(new Link.Transport() {
            public InputStream in() { return d2a.in; }
            public OutputStream out() { return a2d.out; }
            public void close() { a2d.close(); }
        }, new Dash.Events() {
            public void log(String m) { synchronized (log) { log.add(m); } }
            public void onState() {}
            public void onClosed(String why) { synchronized (log) { log.add("closed: " + why); } }
        });
        if (faults) dash.link.timeoutMs = 400;
        dash.connect();
        return new Object[]{fd, dash};
    }

    /** Stand-in image bytes: deterministic per content, sized like the real images. */
    static byte[] fakeImage(String what, int size) {
        byte[] b = new byte[size];
        new java.util.Random(what.hashCode()).nextBytes(b);
        byte[] tag = what.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(tag, 0, b, 0, Math.min(tag.length, size));
        return b;
    }

    static NavState navState(int dist, String cur, String next, byte[] arrow) {
        NavState s = NavState.active(dist, cur, next);
        s.maneuverPng = arrow;
        s.eta = "10:42"; s.remainingTime = "12 min"; s.remainingDistance = "4.5 mi";
        return s;
    }

    static void navController() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c1 = cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash[] cur = {(Dash) c1[1]};
        int[] renders = new int[3];
        java.util.Map<String, java.util.Set<String>> roadSizes = new java.util.HashMap<>();
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { renders[0]++; return fakeImage("TURN:" + (s.maneuverPng == null ? "straight" : Hex.of(Hex.md5(s.maneuverPng))), 7000); }
            public byte[] roadImage(String t, int w, int h) {
                renders[1]++;
                synchronized (roadSizes) { roadSizes.computeIfAbsent(t, k -> new java.util.TreeSet<>()).add(w + "x" + h); }
                return fakeImage("ROAD:" + t, 3000);
            }
            public byte[] overallImage(NavState s) { renders[2]++; return fakeImage("ALL:" + s.eta + s.remainingTime + s.remainingDistance, 21000); }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return cur[0]; }
            public void log(String m) { synchronized (log) { log.add("nav: " + m); } }
            public void onNavChanged() {}
        }, rend);
        nc.minIntervalMs = 250; nc.retryMs = 150; nc.keepAliveMs = 300;

        byte[] straight = rend.turnImage(navState(0, null, null, null)), juniper = rend.roadImage("Juniper Lane", 0, 0),
                oldMill = rend.roadImage("Old Mill Road", 0, 0), all = rend.overallImage(navState(0, null, null, null));

        // first active state: task opened, four images uploaded once, one update
        nc.update(navState(400, "Juniper Lane", "Old Mill Road", null));
        check(waitFor(5000, () -> fd.navUpdateData.size() == 1) && fd.navBegin == 1, "first active state opens one navigation task (DATA/NAVIGATION BEGIN) and sends an update");
        Proto.Nav n = Proto.Nav.parse(fd.navUpdateData.get(0));
        check(fd.navUploadIds.equals(List.of(51, 52, 53, 54)), "four images uploaded once each with fileIds from 51: " + fd.navUploadIds);
        boolean sizes;
        synchronized (roadSizes) {
            sizes = roadSizes.get("Juniper Lane").equals(java.util.Set.of("0x0", "251x77")) && roadSizes.get("Old Mill Road").equals(java.util.Set.of("0x0", "265x92"));
        }
        check(sizes && NavController.CUR_ROAD_W == 251 && NavController.CUR_ROAD_H == 77 && NavController.NEXT_ROAD_W == 265 && NavController.NEXT_ROAD_H == 92,
                "road-name images are asked for in the dash's sizes: current road 251x77, next road 265x92");
        check(fd.navUpdateData.get(0).length == 42 && n.dist == 400 && n.blocks == 0xFFFF && n.icon == 24 && n.leftDrive == 1 && n.iconAfter == 0xFF
                        && n.overviewFile == 0 && n.bfX == 0 && n.bfY == 0 && n.nearViewFile == 0 && n.v2dX == 0 && n.v2dY == 0 && n.nextTurnX == 0
                        && n.nextTurnY == 0 && n.night == 0 && n.speedLimit == 0 && n.speedLimitUnit == 0 && n.nearCamera == 0 && n.cameraDist == 0 && n.angle == 0,
                "NAV_UPDATE 42 B: dist 400 m, blocks 0xFFFF, icon 24, leftDrive 1, iconAfter 0xFF, everything else 0");
        check(Hex.of(fd.navUpdateData.get(0)).equals("90010000ffff18" + "3300" + "3400" + "3500" + "3600" + "0000000000000000000000000000000001000000000000000000ff"),
                "NAV_UPDATE bytes match the 42-byte layout");
        check(Arrays.equals(fd.navFiles.get(n.nextTurnFile), straight) && Arrays.equals(fd.navFiles.get(n.curRoadFile), juniper)
                        && Arrays.equals(fd.navFiles.get(n.nextRoadFile), oldMill) && Arrays.equals(fd.navFiles.get(n.overallFile), all),
                "fileIds in the update point at the right images on the dash (turn, current road, next road, overall)");

        // distance only: no upload
        nc.update(navState(300, "Juniper Lane", "Old Mill Road", null));
        check(waitFor(5000, () -> fd.navUpdateData.size() == 2) && fd.navUploadIds.size() == 4 && Proto.Nav.parse(fd.navUpdateData.get(1)).dist == 300,
                "distance change: update sent, no image uploaded again");

        // where traffic keeps left the update says so; a state that does not know (a message) changes nothing
        List<Integer> sides = new ArrayList<>();
        Boolean[] hands = {true, null, false, null};
        for (int i = 0; i < hands.length; i++) {
            NavState x = navState(299 - i, "Juniper Lane", "Old Mill Road", null);
            x.leftHand = hands[i];
            int want = fd.navUpdateData.size() + 1;
            nc.update(x);
            waitFor(5000, () -> fd.navUpdateData.size() >= want);
            sides.add(Proto.Nav.parse(fd.navUpdateData.get(fd.navUpdateData.size() - 1)).leftDrive);
        }
        check(sides.equals(List.of(0, 0, 1, 1)), "driving side: 0 where traffic keeps left, 1 where it keeps right, as before while it is not known " + sides);
        fd.navUpdateData.subList(2, 6).clear();
        fd.navUpdateAt.subList(2, 6).clear();

        // Google Maps' titles in a unit not known here, counting down: no picture a step
        UnitWatch units = new UnitWatch();
        for (int d = 900; d >= 500; d -= 100) {
            String title = d + " xyz";
            NavState x = navState(-1, "Juniper Lane", NavText.turn(title, "Old Mill Road", units.seen(title) != null).road, null);
            int want = fd.navUpdateData.size() + 1;
            nc.update(x);
            waitFor(5000, () -> fd.navUpdateData.size() >= want);
        }
        check(fd.navUpdateData.size() == 7 && fd.navUploadIds.size() == 4, "a distance in an unknown unit that counts down five times: five updates, no image uploaded (" + fd.navUploadIds.size() + ")");
        fd.navUpdateData.subList(2, 7).clear();
        fd.navUpdateAt.subList(2, 7).clear();

        // new arrow and next road: two uploads; then back to the earlier road: its id is reused
        byte[] arrow = fakeImage("arrow-right", 900);
        nc.update(navState(250, "Juniper Lane", "Harbor Street", arrow));
        check(waitFor(5000, () -> fd.navUpdateData.size() == 3) && fd.navUploadIds.equals(List.of(51, 52, 53, 54, 55, 56)),
                "new arrow + new next road: exactly two more uploads: " + fd.navUploadIds);
        Proto.Nav n3 = Proto.Nav.parse(fd.navUpdateData.get(2));
        check(n3.curRoadFile == n.curRoadFile && n3.overallFile == n.overallFile && n3.nextTurnFile != n.nextTurnFile && n3.nextRoadFile != n.nextRoadFile
                && Arrays.equals(fd.navFiles.get(n3.nextRoadFile), rend.roadImage("Harbor Street", 0, 0)), "unchanged images keep their fileIds, changed ones get new ids");
        nc.update(navState(240, "Juniper Lane", "Old Mill Road", arrow));
        check(waitFor(5000, () -> fd.navUpdateData.size() == 4) && fd.navUploadIds.size() == 6
                && Proto.Nav.parse(fd.navUpdateData.get(3)).nextRoadFile == n.nextRoadFile, "content seen before reuses its fileId without an upload");
        nc.update(navState(230, "Old Mill Road", "Old Mill Road", arrow));
        check(waitFor(5000, () -> fd.navUpdateData.size() == 5) && fd.navUploadIds.size() == 6
                && Proto.Nav.parse(fd.navUpdateData.get(4)).curRoadFile == n.nextRoadFile, "same text for current and next road: one image, one id");

        // rate limit: a burst collapses to the latest state
        int before = fd.navUpdateData.size();
        long burstStart = System.currentTimeMillis();
        for (int d = 220; d >= 130; d -= 10) nc.update(navState(d, "Old Mill Road", "Old Mill Road", arrow));
        boolean gotLast = waitFor(5000, () -> !fd.navUpdateData.isEmpty() && Proto.Nav.parse(fd.navUpdateData.get(fd.navUpdateData.size() - 1)).dist == 130);
        Thread.sleep(400);
        int burst = fd.navUpdateData.size() - before;
        long minGap = Long.MAX_VALUE;
        for (int i = 1; i < fd.navUpdateAt.size(); i++) minGap = Math.min(minGap, fd.navUpdateAt.get(i) - fd.navUpdateAt.get(i - 1));
        check(gotLast && burst <= 2 && minGap >= 200, "rate limit: burst of 10 states -> " + burst + " update(s), the last one carries the latest (130 m); smallest gap between updates "
                + minGap + " ms (limit set to 250)");
        check(waitFor(3000, () -> fd.offerContinue > 0), "keep-alive FILE_OFFER CONTINUE while navigating: " + fd.offerContinue);

        // more distinct images than fileIds (pool lowered to 51..90 for the test): no id is ever overwritten; when
        // all are used the task is finished with DONE and a new one opened, and the images in use go out again
        check(NavController.FIRST_FILE_ID == 51 && NavController.LAST_FILE_ID == 250 && nc.lastFileId == 250, "navigation fileIds come from 51..250");
        nc.lastFileId = 90;
        nc.minIntervalMs = 0;
        boolean renewedOk = true;
        for (int i = 0; i < 45; i++) {
            int want = fd.navUpdateData.size() + 1;
            nc.update(navState(100, "Old Mill Road", "Test Road " + i, arrow));
            renewedOk &= waitFor(5000, () -> fd.navUpdateData.size() >= want);
        }
        int maxId = 0, minId = 99999;
        synchronized (fd.navUploadIds) { for (int id : fd.navUploadIds) { maxId = Math.max(maxId, id); minId = Math.min(minId, id); } }
        Proto.Nav nl = Proto.Nav.parse(fd.navUpdateData.get(fd.navUpdateData.size() - 1));
        // 6 ids were used before; 34 more fill 57..90; the 35th new image opens a new task: 4 images under 51..54, then 10 more
        check(renewedOk && minId == 51 && maxId == 90 && fd.navUploadIds.size() == 6 + 34 + 4 + 10, "51 distinct images: fileIds stay in 51..90 (max " + maxId + "), " + fd.navUploadIds.size() + " uploads");
        List<Integer> firstPass, afterPass;
        synchronized (fd.navUploadIds) { firstPass = new ArrayList<>(fd.navUploadIds.subList(0, 40)); afterPass = new ArrayList<>(fd.navUploadIds.subList(40, fd.navUploadIds.size())); }
        List<Integer> counting = new ArrayList<>(), second = new ArrayList<>();
        for (int id = 51; id <= 90; id++) counting.add(id);
        for (int id = 51; id <= 64; id++) second.add(id);
        long renewLogs, overwriteLogs;
        synchronized (log) {
            renewLogs = log.stream().filter(l -> l.contains("are used in this task; opening a new one")).count();
            overwriteLogs = log.stream().filter(l -> l.contains("overwriting")).count();
        }
        check(firstPass.equals(counting) && afterPass.equals(second) && renewLogs == 1 && overwriteLogs == 0 && nc.tasksRenewed == 1,
                "no fileId is used twice in a task; when all 40 are used a new task starts counting at 51 again (" + afterPass + "), logged once");
        check(fd.navBegin == 2 && fd.navDone == 1 && fd.navCancel == 0 && nc.isTaskOpen(), "the full task was finished with DONE and exactly one new task opened; nothing cancelled");
        check(Arrays.equals(fd.navFiles.get(nl.nextRoadFile), rend.roadImage("Test Road 44", 0, 0)) && Arrays.equals(fd.navFiles.get(nl.curRoadFile), oldMill)
                        && Arrays.equals(fd.navFiles.get(nl.nextTurnFile), rend.turnImage(navState(0, null, null, arrow))) && Arrays.equals(fd.navFiles.get(nl.overallFile), all),
                "in the new task the update's fileIds hold the right images (the ones in use were sent again)");
        nc.minIntervalMs = 250;
        check(fd.problems.isEmpty(), "no protocol problems " + fd.problems);

        // the dash says the key was switched: the riding status is read at once, not at the next poll
        {
            Dash d = cur[0];
            boolean was = d.riding != null && d.riding.keyOn != 0;
            fd.keyOn = !was;
            fd.sendUnsolicited(Proto.cmd(Proto.EVT_KEY_ON, Proto.NOTIFY, new byte[]{(byte) (was ? 0 : 1)}));
            long until = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < until && (d.riding == null || (d.riding.keyOn != 0) == was)) Thread.sleep(20);
            check(d.riding != null && (d.riding.keyOn != 0) == !was && d.ridingPollMs >= 5000,
                    "key event from the dash: the riding status is read at once (the poll alone would take " + d.ridingPollMs / 1000 + " s)");
            fd.keyOn = was;
        }

        // link drops mid-navigation, a state arrives while it is down, a new link comes up
        Dash old = cur[0];
        cur[0] = null;
        old.close();
        fd.stop();
        nc.update(navState(90, "Old Mill Road", "Quarry Avenue", arrow));
        Thread.sleep(500);
        check(!nc.isTaskOpen(), "link dropped: controller has no open task and keeps the latest state");
        Object[] c2 = cleanDash(log);
        FakeDash fd2 = (FakeDash) c2[0];
        cur[0] = (Dash) c2[1];
        check(waitFor(6000, () -> fd2.navUpdateData.size() >= 1) && fd2.navBegin == 1, "after reconnect: a new navigation task is opened by itself");
        Proto.Nav nr = Proto.Nav.parse(fd2.navUpdateData.get(0));
        check(nr.dist == 90 && fd2.navUploadIds.equals(List.of(51, 52, 53, 54)) && Arrays.equals(fd2.navFiles.get(nr.nextRoadFile), rend.roadImage("Quarry Avenue", 0, 0))
                && Arrays.equals(fd2.navFiles.get(nr.curRoadFile), oldMill), "after reconnect: images re-sent to the new link, update carries the latest state (90 m)");

        // end of navigation
        int updates = fd2.navUpdateData.size();
        nc.update(NavState.IDLE);
        check(waitFor(5000, () -> fd2.navDone == 1) && !nc.isTaskOpen(), "inactive state: task finished with DONE");
        Thread.sleep(400);
        check(fd2.navUpdateData.size() == updates && fd2.navCancel == 0, "no update after the end, nothing cancelled");
        nc.update(navState(500, "Harbor Street", "Juniper Lane", null));
        check(waitFor(5000, () -> fd2.navBegin == 2 && fd2.navUpdateData.size() == updates + 1), "a new trip opens a new task");
        nc.shutdown(5000);
        check(fd2.navDone == 2, "shutdown ends the open task with DONE");
        check(fd2.problems.isEmpty(), "second fake dash saw no protocol problems " + fd2.problems);
        cur[0].close();
        fd2.stop();
    }

    // ------------------------------------------------------------------ navigation texts

    static void dist(String text, int meters) {
        int got = NavText.turn(text, "Old Mill Road", false).meters;
        check(got == meters, "distance \"" + text.replace('\u00A0', '~').replace('\u202F', '~') + "\" -> " + got + " m" + (got == meters ? "" : " (expected " + meters + ")"));
    }

    static void trip(String text, String eta, String time, String dist) {
        NavText.Trip t = NavText.parseTrip(text);
        boolean ok = java.util.Objects.equals(t.eta, eta) && java.util.Objects.equals(t.remainingTime, time) && java.util.Objects.equals(t.remainingDistance, dist);
        check(ok, "trip \"" + (text == null ? "null" : text.replace('\u00A0', '~')) + "\" -> " + t);
    }

    /** The unit words Google Maps may use in the phone's language (spellings of the Unicode locale data). */
    static void mapsLanguages() {
        dist("300 \u516C\u5C3A", 300);              // Chinese (Taiwan), metres and kilometres
        dist("1.2 \u516C\u91CC", 1200);
        dist("300\u7C73", 300);                     // Chinese (China)
        dist("450 \u82F1\u5C3A", 137);              // feet, miles
        dist("1.2 \u82F1\u91CC", 1931);
        dist("300 \u043C", 300);                    // Russian and other Cyrillic
        dist("1,2 \u043A\u043C", 1200);
        dist("450 \u0444\u0442", 137);
        dist("300 \u03BC.", 300);                   // Greek, with the letter mu and with the micro sign
        dist("300 \u00B5.", 300);
        dist("1,2 \u03C7\u03BB\u03BC.", 1200);
        dist("300 \u0E21.", 300);                   // Thai
        dist("1.2 \u0E01\u0E21.", 1200);
        dist("300 \u05DE\u05F3", 300);              // Hebrew, with its own marks and with plain quotes
        dist("1.2 \u05E7\"\u05DE", 1200);
        dist("300 \u0645\u062A\u0631", 300);        // Arabic, also with Arabic digits, decimal sign and direction marks
        dist("\u200F\u0661\u066B\u0662 \u0643\u0645", 1200);
        dist("\u06F3\u06F0\u06F0 \u0645\u062A\u0631", 300);      // Persian digits
        dist("300 \u092E\u0940", 300);              // Hindi
        dist("1.2 \u0915\u093F\u0970\u092E\u0940\u0970", 1200);
        dist("300 \uBBF8\uD130", 300);              // Korean, written out
        dist("450 pies", 137);                      // Spanish, French, Portuguese feet and miles
        dist("0,3 millas", 483);
        dist("450 pi", 137);
        dist("450 p\u00E9s", 137);
        dist("1\u202F000 pi", 305);                 // thousands grouped with a space (French) or an apostrophe (Swiss)
        dist("1 000 pi \u00B7 Tourner \u00E0 droite", 305);
        dist("1\u2019000 m", 1000);
        dist("1 200 km", 1_200_000);
        dist("Sortie 12 300 m", -1);                // an exit's number is no thousand
        dist("300 \u1798", 300);                // Khmer
        dist("1.2 \u1782\u17B8\u17A1\u17BC\u1798\u17C9\u17C2\u178F\u17D2\u179A", 1200);
        dist("300 \u0EA1", 300);                // Lao
        dist("1.2 \u0E81\u0EA1", 1200);
        dist("300 \u1019\u102E\u1010\u102C", 300);             // Burmese
        dist("1.2 \u1000\u102E\u101C\u102D\u102F\u1019\u102E\u1010\u102C", 1200);
        dist("300 \u121C", 300);                // Amharic
        dist("1.2 \u12AA\u121C", 1200);
        dist("\u0DB8\u0DD3 300", 300);               // Sinhala, the unit in front
        dist("\u0D9A\u0DD2.\u0DB8\u0DD3 1.2", 1200);
        dist("300 \u0A2E\u0A40.", 300);              // Punjabi
        dist("1.2 \u0A15\u0A3F.\u0A2E\u0A40.", 1200);
        dist("1.2 \u0A95\u0ABF.\u0AAE\u0AC0.", 1200);           // Gujarati
        dist("300 \u09AE\u09BF\u099F\u09BE\u09B0", 300);            // Bengali
        dist("5 \u043C\u0438\u043D", -1);           // minutes are no metres
        dist("5 \u5206\u9418", -1);
        dist("12 \u092E\u093F\u0970", -1);
        trip("12 \u5206\u9418 \u00B7 4.5 \u516C\u91CC \u00B7 10:42", "10:42", "12 \u5206\u9418", "4.5 \u516C\u91CC");
        trip("1 \u0447 5 \u043C\u0438\u043D \u00B7 62 \u043A\u043C \u00B7 17:30", "17:30", "1 \u0447 5 \u043C\u0438\u043D", "62 \u043A\u043C");
        trip("12 \u03BB\u03B5\u03C0. \u00B7 4,5 \u03C7\u03BB\u03BC. \u00B7 17:30", "17:30", "12 \u03BB\u03B5\u03C0.", "4,5 \u03C7\u03BB\u03BC.");
        String[] zh = NavText.splitTitle("300 \u516C\u5C3A \u00B7 \u5411\u53F3\u8F49");
        check(zh != null && zh[0].equals("300 \u516C\u5C3A") && zh[1].equals("\u5411\u53F3\u8F49"), "a one-line title in Chinese is split into distance and instruction");
        check(Boolean.TRUE.equals(NavText.inMiles("200 yd")) && Boolean.TRUE.equals(NavText.inMiles("450 pies")) && Boolean.FALSE.equals(NavText.inMiles("300 \u516C\u5C3A"))
                        && Boolean.FALSE.equals(NavText.inMiles("1,2 \u043A\u043C")) && NavText.inMiles("Turn left onto High St") == null && NavText.inMiles(null) == null
                        && NavText.inMiles("Turn right onto 8 Mile Rd") == null,
                "the unit the title counts in: yards belong to miles, other languages count, a title without a distance names none");
    }

    private static void left(String eta, int now, String am, String pm, String time) {
        String got = NavText.timeUntil(eta, now, am == null ? null : new String[] {am, pm});
        check(java.util.Objects.equals(got, time), "arrival \"" + eta + "\" at " + now / 60 + ":" + now % 60 + (am == null ? "" : ", 12-hour clock") + " -> " + got);
    }

    /** Arrival times as other languages write them: the halves of the day in their words, a dot or an "h" for the colon. */
    static void mapsClocks() {
        int evening = 19 * 60 + 30, morning = 7 * 60 + 30;
        String[][] words = {
                {"\uC624\uC804", "\uC624\uD6C4", "\uC624\uD6C4 8:00 \uB3C4\uCC29", "\uC624\uC804 8:00 \uB3C4\uCC29"},      // Korean, in front of the number
                {"\u4E0A\u5348", "\u4E0B\u5348", "\u4E0B\u53488:00 \u62B5\u9054", "\u4E0A\u53488:00 \u62B5\u9054"},          // Chinese (Taiwan), without a space
                {"\u0635", "\u0645", "\u0627\u0644\u0648\u0635\u0648\u0644 8:00 \u0645", "\u0627\u0644\u0648\u0635\u0648\u0644 8:00 \u0635"},        // Arabic: one letter, which is in other words too
                {"\u0635", "\u0645", "\u0668:\u0660\u0660 \u0645", "\u0668:\u0660\u0660 \u0635"},             // with Arabic digits
                {"\u03C0.\u03BC.", "\u03BC.\u03BC.", "\u0386\u03C6\u03B9\u03BE\u03B7 8:00 \u03BC.\u03BC.", "\u0386\u03C6\u03B9\u03BE\u03B7 8:00 \u03C0.\u03BC."},       // Greek
                {"PG", "PTG", "Tiba 8:00 PTG", "Tiba 8:00 PG"},                         // Malay
        };
        for (String[] w : words) {
            left(w[2], evening, w[0], w[1], "30 min");
            left(w[3], morning, w[0], w[1], "30 min");
            left(w[3], evening, w[0], w[1], "12 hr 30 min");
        }
        left("8:00 PM", evening, "\uC624\uC804", "\uC624\uD6C4", "30 min");      // Maps in English on a Korean phone
        left("\u665A\u4E0A8:00", evening, "\u4E0A\u5348", "\u4E0B\u5348", "30 min");       // a word not known: the next 8:00
        left("8:00", evening, "AM", "PM", "30 min");
        left("20:00", evening, "AM", "PM", "30 min");
        left("8:00", 20 * 60 + 5, "AM", "PM", null);            // just past: not nearly 12 hours
        left("\uC624\uD6C4 12:10", 11 * 60 + 40, "\uC624\uC804", "\uC624\uD6C4", "30 min");
        left("8:00", evening, null, null, "12 hr 30 min");      // the 24-hour clock
        trip("\u0627\u0644\u0648\u0635\u0648\u0644 \u0668:\u0660\u0660 \u0645", "\u0627\u0644\u0648\u0635\u0648\u0644 \u0668:\u0660\u0660 \u0645", null, null);
        // Danish, Finnish, Indonesian; Canadian French
        for (String s : new String[] {"Ankomst 20.05", "Saapuu 20.05", "Tiba 20.05", "Arriv\u00E9e \u00E0 20 h 05", "20h05", "20.05"}) {
            trip(s, s, null, null);
            left(s, evening, null, null, "35 min");
        }
        trip("12 min \u00B7 5 km \u00B7 20.05", "20.05", "12 min", "5 km");
        trip("12 min \u00B7 5 km \u00B7 20\u00A0h\u00A005", "20 h 05", "12 min", "5 km");
        trip("1 h 05 min \u00B7 4.50 km \u00B7 20 h 05", "20 h 05", "1 h 05 min", "4.50 km");
        trip("1h05min \u00B7 12.50 mi \u00B7 20.05", "20.05", "1h05min", "12.50 mi");
        // every word for minutes makes it a duration
        for (String w : new String[] {"mins", "minutes", "Minuten", "minutos", "minuti", "menit", "perc", "dk", "\u043C\u0438\u043D"}) {
            trip("1 h 10 " + w + " \u00B7 45 km \u00B7 20:05", "20:05", "1 h 10 " + w, "45 km");
            left("1 h 10 " + w, evening, null, null, null);
        }
        trip("20 h 05 mercredi", "20 h 05 mercredi", null, null);
        // no word for minutes: the time written another way is the arrival, in either order
        trip("2 h 15 \u00B7 80 km \u00B7 20:45", "20:45", "2 h 15", "80 km");
        trip("20:45 \u00B7 2 h 15", "20:45", "2 h 15", null);
        // two times with an "h": the time left comes first, unless it looks more like a time of day
        trip("2 h 15 \u00B7 45 km \u00B7 20h45", "20h45", "2 h 15", "45 km");
        trip("2 h 15 \u00B7 45 km \u00B7 20 h 45", "20 h 45", "2 h 15", "45 km");
        trip("2 h 15 \u00B7 45 km \u00B7 9 h 45", "9 h 45", "2 h 15", "45 km");
        trip("20 h 45 \u00B7 2 h 15 \u00B7 45 km", "20 h 45", "2 h 15", "45 km");
        trip("20h45 \u00B7 1h05 \u00B7 45 km", "20h45", "1h05", "45 km");
        // one alone: the time left, but an arrival from ten hours on, with a zero or a word in front, without spaces, or beside a time left
        trip("2 h 15 \u00B7 45 km", null, "2 h 15", "45 km");
        trip("20 h 45 \u00B7 45 km", "20 h 45", null, "45 km");
        trip("09 h 05 \u00B7 45 km", "09 h 05", null, "45 km");
        trip("9h05 \u00B7 45 km", "9h05", null, "45 km");
        trip("Arriv\u00E9e \u00E0 9 h 05", "Arriv\u00E9e \u00E0 9 h 05", null, null);
        trip("12 min \u00B7 5 km \u00B7 9 h 05", "9 h 05", "12 min", "5 km");
        trip("9 h 05 \u00B7 12 min \u00B7 5 km", "9 h 05", "12 min", "5 km");
        // "10m" after the hours is no distance
        trip("20:45 \u00B7 1h10m \u00B7 45 km", "20:45", "1h10m", "45 km");
        trip("1h10m \u00B7 45 km \u00B7 20h45", "20h45", "1h10m", "45 km");
        // a number with a dot is the arrival only when no other time is there (Swedish: 2.15 mil are 21.5 km)
        trip("12 min \u00B7 2.15 mil \u00B7 20:45", "20:45", "12 min", null);
        trip("12 min \u00B7 2.15 mil \u00B7 20h45", "20h45", "12 min", null);
        trip("2 h 15 \u00B7 45 km \u00B7 20.45", "20.45", "2 h 15", "45 km");
        trip("20.05.2026", null, null, null);
        trip("30.05", null, null, null);
        trip("20.75", null, null, null);
        left("12.50 mi", evening, null, null, null);
        left("1 h 05 min", evening, null, null, null);
    }

    private static void turn(String title, String text, int meters, String distance, String road) {
        turn(title, text, false, meters, distance, road);
    }

    private static void turn(String title, String text, boolean unit, int meters, String distance, String road) {
        NavText.Turn t = NavText.turn(title, text, unit);
        check(t.meters == meters && java.util.Objects.equals(t.distanceText, distance) && java.util.Objects.equals(t.road, road),
                "title \"" + title + "\", text \"" + text + "\" -> " + t.meters + " m, \"" + t.distanceText + "\", road \"" + t.road + "\"");
    }

    /** What a whole notification says: a number in a street name is no distance, an unknown unit stays readable. */
    static void mapsTitles() {
        turn("1 mi", "Old Mill Road", 1609, "1 mi", "Old Mill Road");
        turn("In 400 ft", "Old Mill Road", 122, "In 400 ft", "Old Mill Road");
        turn("450 ft \u00B7 Turn right onto 8 Mile Rd", "", 137, "450 ft", "8 Mile Rd");
        turn("Turn right onto 8 Mile Rd", "", -1, null, "8 Mile Rd");
        turn("Turn right onto W 5 Mile Rd", "", -1, null, "W 5 Mile Rd");
        turn("Turn right onto 12 Mile Rd \u00B7 Lakeside", "", -1, null, "12 Mile Rd \u00B7 Lakeside");
        turn("Turn right onto Mill Rd", "", -1, null, "Mill Rd");
        turn("Head toward 8 Mile Rd", "", -1, null, "8 Mile Rd");
        turn("Rerouting...", "", -1, null, "Rerouting...");
        turn("", "", -1, null, null);
        // the distance with words around it, as some languages may write it; the text has the road
        turn("300 m sonra", "Old Mill Road", 300, "300 m sonra", "Old Mill Road");
        turn("300 m \u5148", "Old Mill Road", 300, "300 m \u5148", "Old Mill Road");
        turn("300 m \uD6C4", "Old Mill Road", 300, "300 m \uD6C4", "Old Mill Road");
        turn("in ca. 300 m", "Old Mill Road", 300, "in ca. 300 m", "Old Mill Road");
        turn("450 ft - Turn right", "Old Mill Road", 137, "450 ft - Turn right", "Old Mill Road");
        turn("450 ft, turn right", "Old Mill Road", 137, "450 ft, turn right", "Old Mill Road");
        turn("In 400 ft turn left", "Old Mill Road", 122, "In 400 ft turn left", "Old Mill Road");
        turn("In 400 ft turn left onto Mill Rd", "", 122, "In 400 ft", "Mill Rd");
        turn("450 ft - Turn right onto 8 Mile Rd", "", 137, "450 ft", "8 Mile Rd");
        turn("300 m sonra \u00B7 Mill Rd", "", 300, "300 m sonra", "Mill Rd");
        turn("Turn right onto 8 Mile Rd", "Lakeside", -1, null, "Lakeside");
        turn("8 Mile Rd", "Lakeside", -1, null, "Lakeside");
        turn("Stay on 8 mile rd", "", -1, null, "Stay on 8 mile rd");
        turn("8 mile Rd", "", -1, null, "8 mile Rd");
        turn("W 5 Mile Rd", "", -1, null, "W 5 Mile Rd");
        turn("300 M St NW", "", -1, null, "300 M St NW");
        // an instruction that begins with a capital letter, as German nouns do
        turn("450 ft Turn right onto Mill Rd", "", 137, "450 ft", "Mill Rd");
        turn("In 400 ft Turn right", "", 122, "In 400 ft", "Turn right");
        turn("300 m Richtung Berlin", "", 300, "300 m", "Richtung Berlin");
        turn("in 300 m Ziel erreicht", "", 300, "in 300 m", "Ziel erreicht");
        check(Boolean.TRUE.equals(NavText.inMiles("In 400 ft turn left")) && Boolean.FALSE.equals(NavText.inMiles("in ca. 300 m")) && NavText.inMiles("8 Mile Rd") == null,
                "the unit is found in a distance with words around it too");
        // a distance in an unknown unit stays out of the road, which goes to the dash as a picture
        turn("300 xyz.", "Old Mill Road", -1, "300 xyz.", "Old Mill Road");
        turn("300 xyz \u00B7 Turn right onto Mill Rd", "", true, -1, "300 xyz", "Mill Rd");
        turn("300 xyz \u00B7 Abcd", "", -1, null, "300 xyz \u00B7 Abcd");
        turn("5 min", "Old Mill Road", -1, null, "Old Mill Road");
        UnitWatch w = new UnitWatch();
        check(w.seen("300 xyz") == null && w.seen("300 xyz") == null && w.seen("200 xyz") == null && "xyz".equals(w.seen("100 xyz")) && "xyz".equals(w.seen("900 xyz")),
                "an unknown word that comes with three numbers, each lower than the last, is a unit and stays one at the next turn");
        w.reset();
        check(w.seen("100 xyz") == null, "... until the navigation ends");
        w = new UnitWatch();
        boolean quiet = true;
        for (String t : new String[] {"42 Broadway", "42 Broadway", "12 Ringstr.", "101 \u570B\u9053", "42 Broadway \u00B7 Lakeside", "7 Broadway", "8 Mile Rd", "Turn right onto 3 Elm", "10:42", "",
                "9 min", "8 min", "7 min", "300 m", "200 m", "100 m"}) quiet &= w.seen(t) == null;
        check(quiet, "house numbers, road numbers, times and known units name no unknown unit: nothing of an address gets into the log");
    }

    static void navText() {
        dist("500 ft", 152);
        dist("0.3 mi", 483);
        dist("0.1 mi", 161);
        dist("200 m", 200);
        dist("1.2 km", 1200);
        dist("1,2 km", 1200);
        dist("0,3 mi", 483);
        dist("500\u00A0ft", 152);
        dist("0.3\u202Fmi", 483);
        dist("1,000 ft", 305);
        dist("1.000 m", 1000);
        dist("1,234.5 km", 1234500);
        dist("0.250 km", 250);
        dist("12 mi", 19312);
        dist("1 mile", 1609);
        dist("2.5 miles", 4023);
        dist("300 feet", 91);
        dist("150 yd", 137);
        dist("800 meters", 800);
        dist("3 kilometres", 3000);
        dist("In 400 ft turn left", 122);
        dist("50M", 50);
        dist("5 min", -1);
        dist("Head north", -1);
        dist("10:42", -1);
        dist("", -1);
        dist("mi", -1);
        trip("12 min \u00B7 4.5 mi \u00B7 10:42 AM ETA", "10:42 AM", "12 min", "4.5 mi");
        trip("2 min \u00B7 0.3 mi \u00B7 10:17 AM ETA", "10:17 AM", "2 min", "0.3 mi");
        trip("10:42 AM ETA \u00B7 12 min \u00B7 4.5 mi", "10:42 AM", "12 min", "4.5 mi");
        trip("4.5\u00A0mi \u00B7 12\u00A0min \u00B7 ETA 22:05", "22:05", "12 min", "4.5 mi");
        trip("1 hr 5 min \u00B7 62 km \u00B7 17:30", "17:30", "1 hr 5 min", "62 km");
        long usual = dev.hodegos.proto.Policy.restAfterMs(false), btOff = dev.hodegos.proto.Policy.restAfterMs(true);
        check(!dev.hodegos.proto.Policy.rest(60_000, usual, false, false) && dev.hodegos.proto.Policy.rest(180_000, usual, false, false)
                        && !dev.hodegos.proto.Policy.rest(600_000, usual, true, false) && !dev.hodegos.proto.Policy.rest(600_000, usual, false, true),
                "the dash service stops after 3 minutes without the dash, not while a screen is visible or something needs it");
        check(!dev.hodegos.proto.Policy.rest(180_000, btOff, false, false) && !dev.hodegos.proto.Policy.rest(1_799_999, btOff, false, false)
                        && dev.hodegos.proto.Policy.rest(1_800_000, btOff, false, false)
                        && dev.hodegos.proto.Policy.tickAlarmMs(false, 5000, false, 300_000, btOff - 200_000) == 1_600_000,
                "... after 30 minutes when Bluetooth went off with the dash connected (it may come back with the key still on), with the alarm at that moment");
        trip("Arrive 8:59 AM", "8:59 AM", null, null);          // what Maps shows before the ride starts
        check("Old Mill Road".equals(NavText.startRoad("Head toward Old Mill Road")) && "Juniper Lane".equals(NavText.startRoad("Head north on Juniper Lane"))
                        && "Rerouting...".equals(NavText.startRoad("Rerouting...")) && "Head north".equals(NavText.startRoad("Head north")),
                "start instruction: \"Head toward Old Mill Road\" shows the road, other messages stay as they are");
        trip("1 h 5 min \u2022 1,2 km \u2022 9:05 PM", "9:05 PM", "1 h 5 min", "1,2 km");
        trip("12 min | 800 m", null, "12 min", "800 m");
        trip("3 min", null, "3 min", null);
        trip("Arriving", null, null, null);
        trip("", null, null, null);
        String[] tp = NavText.splitTitle("450 ft \u00B7 Turn right onto W Mill Rd");
        check(tp != null && tp[0].equals("450 ft") && tp[1].equals("Turn right onto W Mill Rd") && "W Mill Rd".equals(NavText.roadOf(tp[1]))
                        && NavText.splitTitle("450 ft") == null && NavText.splitTitle("Rerouting \u00B7 wait") == null
                        && "Make a U-turn".equals(NavText.roadOf("Make a U-turn")) && "Mill Rd".equals(NavText.roadOf("Turn right at the gas station (on the right) onto Mill Rd."))
                        && "A1 N ramp to Lakeside".equals(NavText.roadOf("Turn right onto the A1 N ramp to Lakeside")) && "Rerouting...".equals(NavText.roadOf(NavText.startRoad("Rerouting...")))
                        && "Mill Rd".equals(NavText.roadOf(NavText.startRoad("Use the left 2 lanes to turn left onto Mill Rd.")))
                         && "Route 9 E".equals(NavText.roadOf("Take exit 10 toward Route 9 E"))
                        && "Route 9 E".equals(NavText.roadOf("Take the ramp toward Lakeside and merge onto Route 9 E")) && "Mill Rd toward Lakeside".equals(NavText.roadOf("Turn right onto Mill Rd toward Lakeside"))
                        && Boolean.TRUE.equals(NavText.inMiles("450 ft")) && Boolean.FALSE.equals(NavText.inMiles("1.2 km")) && NavText.inMiles("soon") == null,
                "title with distance and instruction in one line: split, the road after onto / toward, the unit");
        check("12 min".equals(NavText.timeUntil("8:59 AM", 8 * 60 + 47, null)) && "1 hr 5 min".equals(NavText.timeUntil("20:59", 19 * 60 + 54, null))
                        && "2 hr".equals(NavText.timeUntil("12:10 AM", 22 * 60 + 10, null)) && "0 min".equals(NavText.timeUntil("12:05 PM", 12 * 60 + 5, null))
                        && "1 hr 5 min".equals(NavText.timeUntil("20:59 Ankunft", 19 * 60 + 54, null)) && "12 min".equals(NavText.timeUntil("8:59 p.m.", 20 * 60 + 47, null))
                        && "12 min".equals(NavText.timeUntil("8:59 Ankunft", 8 * 60 + 47, null))
                        && NavText.timeUntil("8:59 AM", 9 * 60 + 30, null) == null && NavText.timeUntil("soon", 0, null) == null && NavText.timeUntil("25:00", 0, null) == null,
                "time left from the arrival time alone: 8:59 AM at 8:47 is 12 min, over midnight, 24 h clock; an arrival time long past or no time gives none");
        // 20 min over 25 km into the next time zone, read as 80; 90 min over 120 km out of it, read as 30
        check(!NavText.plausibleTime(NavText.timeUntil("9:20 AM", 8 * 60, null), 25_000) && !NavText.plausibleTime(NavText.timeUntil("9:30 AM", 9 * 60, null), 120_000)
                        && NavText.plausibleTime("20 min", 25_000) && NavText.plausibleTime("1 hr 30 min", 120_000) && NavText.plausibleTime("1 hr", 40_000)
                        && NavText.plausibleTime("0 min", 3000) && NavText.plausibleTime("45 min", 2000) && NavText.plausibleTime("1 hr 20 min", -1) && NavText.plausibleTime(null, 25_000),
                "time left worked out from an arrival in another time zone: not shown when the distance left contradicts it");
        trip(null, null, null, null);
        java.util.function.ToDoubleFunction<String> tenEach = x -> x.length() * 10;
        check(Arrays.equals(NavText.twoLines("Rechts abbiegen auf Hauptstra\u00DFe", 220, tenEach), new String[] {"Rechts abbiegen auf", "Hauptstra\u00DFe"})
                        && Arrays.equals(NavText.twoLines("\u5411\u53F3\u8F49\u5165\u4E2D\u5C71\u8DEF", 40, tenEach), new String[] {"\u5411\u53F3\u8F49\u5165", "\u4E2D\u5C71\u8DEF"})
                        && Arrays.equals(NavText.twoLines("Keep left to stay on Mill Rd", 200, tenEach), new String[] {"Keep left to stay on", "Mill Rd"}),
                "a road text too long for one line takes two, broken at a space, in a script without spaces where the line is full");
        mapsLanguages();
        mapsClocks();
        mapsTitles();
        check(NavText.clean("  a\u00A0b\u202Fc ").equals("a b c"), "clean(): non-breaking spaces become spaces, trimmed");
        NavState s = NavState.active(1500, null, "Old Mill Road");
        check(s.distanceLabel().equals("1.5 km") && NavState.active(80, null, null).distanceLabel().equals("80 m"), "NavState distance label");
    }
}
