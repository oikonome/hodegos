package dev.hodegos;

import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.nav.NavText;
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
    static Object[] cleanDash(List<String> log) throws IOException {
        // also used by FaceTests
        FakeDash.Pipe a2d = new FakeDash.Pipe(), d2a = new FakeDash.Pipe();
        FakeDash fd = new FakeDash(a2d, d2a, 7);
        fd.dropAppFrameEvery = fd.loseAckEvery = fd.dupDashFrameEvery = 0;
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
        int got = NavText.parseDistanceMeters(text);
        check(got == meters, "distance \"" + text.replace('\u00A0', '~').replace('\u202F', '~') + "\" -> " + got + " m" + (got == meters ? "" : " (expected " + meters + ")"));
    }

    static void trip(String text, String eta, String time, String dist) {
        NavText.Trip t = NavText.parseTrip(text);
        boolean ok = java.util.Objects.equals(t.eta, eta) && java.util.Objects.equals(t.remainingTime, time) && java.util.Objects.equals(t.remainingDistance, dist);
        check(ok, "trip \"" + (text == null ? "null" : text.replace('\u00A0', '~')) + "\" -> " + t);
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
        check(NavText.parseDistanceMeters(null) == -1, "distance null -> -1");
        trip("12 min \u00B7 4.5 mi \u00B7 10:42 AM ETA", "10:42 AM", "12 min", "4.5 mi");
        trip("2 min \u00B7 0.3 mi \u00B7 10:17 AM ETA", "10:17 AM", "2 min", "0.3 mi");
        trip("10:42 AM ETA \u00B7 12 min \u00B7 4.5 mi", "10:42 AM", "12 min", "4.5 mi");
        trip("4.5\u00A0mi \u00B7 12\u00A0min \u00B7 ETA 22:05", "22:05", "12 min", "4.5 mi");
        trip("1 hr 5 min \u00B7 62 km \u00B7 17:30", "17:30", "1 hr 5 min", "62 km");
        check(!dev.hodegos.proto.Policy.rest(60_000, false, false) && dev.hodegos.proto.Policy.rest(180_000, false, false)
                        && !dev.hodegos.proto.Policy.rest(600_000, true, false) && !dev.hodegos.proto.Policy.rest(600_000, false, true),
                "the dash service stops after 3 minutes without the dash, not while a screen is visible or something needs it");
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
                        && Boolean.TRUE.equals(NavText.inMiles("450 ft")) && Boolean.FALSE.equals(NavText.inMiles("1.2 km")) && NavText.inMiles("soon") == null,
                "title with distance and instruction in one line: split, the road after onto / toward, the unit");
        check("12 min".equals(NavText.timeUntil("8:59 AM", 8 * 60 + 47)) && "1 hr 5 min".equals(NavText.timeUntil("20:59", 19 * 60 + 54))
                        && "2 hr".equals(NavText.timeUntil("12:10 AM", 22 * 60 + 10)) && "0 min".equals(NavText.timeUntil("12:05 PM", 12 * 60 + 5))
                        && "1 hr 5 min".equals(NavText.timeUntil("20:59 Ankunft", 19 * 60 + 54)) && "12 min".equals(NavText.timeUntil("8:59 p.m.", 20 * 60 + 47))
                        && "12 min".equals(NavText.timeUntil("8:59 Ankunft", 8 * 60 + 47))
                        && NavText.timeUntil("8:59 AM", 9 * 60 + 30) == null && NavText.timeUntil("soon", 0) == null && NavText.timeUntil("25:00", 0) == null,
                "time left from the arrival time alone: 8:59 AM at 8:47 is 12 min, over midnight, 24 h clock; an arrival time long past or no time gives none");
        trip(null, null, null, null);
        check(NavText.clean("  a\u00A0b\u202Fc ").equals("a b c"), "clean(): non-breaking spaces become spaces, trimmed");
        NavState s = NavState.active(1500, null, "Old Mill Road");
        check(s.distanceLabel().equals("1.5 km") && NavState.active(80, null, null).distanceLabel().equals("80 m"), "NavState distance label");
    }
}
