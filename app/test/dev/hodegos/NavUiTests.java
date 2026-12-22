package dev.hodegos;

import dev.hodegos.geo.RouteLine;
import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.Policy;
import dev.hodegos.proto.Proto;
import dev.hodegos.route.GeoUri;
import dev.hodegos.route.Places;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Self-tests for a running navigation and the Navigate screen: when the dash
 * service calls startForeground, the watch over a navigation without positions, the wake lock's renewal,
 * labels and words handed over by other apps, the area a place search names, the parked scooter never being a
 * recent place, the route line's drawing arithmetic, and the navigation controller not carrying a trip's
 * overview into the next one. Made-up places only.
 */
final class NavUiTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    static void run() throws Exception {
        foreground();
        watch();
        names();
        handover();
        searchBox();
        parked();
        routeLine();
        nextTrip();
        renewalLimits();
    }

    private static void foreground() {
        // owed, inForeground, mayTake, wantsLocation, holdsLocation, locationSure
        check(Policy.callStartForeground(false, false, false, false, false, false) && Policy.callStartForeground(true, true, false, true, true, true),
                "foreground: startForeground is called when the service is not in the foreground yet, and whenever a start promised it");
        check(!Policy.callStartForeground(false, true, false, true, true, true) && !Policy.callStartForeground(false, true, false, true, false, false)
                        && !Policy.callStartForeground(false, true, false, false, true, true),
                "foreground: when the type may not be taken on now, a later start (the notification's Stop, an alarm, the Bluetooth broadcast) never calls it again: a ride keeps its location type");
        check(Policy.callStartForeground(false, true, true, true, false, false) && Policy.callStartForeground(false, true, true, true, true, false)
                        && Policy.callStartForeground(false, true, true, false, true, true),
                "foreground: with a screen visible it is called to take the location type on, to make it sure, or to drop it");
        check(!Policy.callStartForeground(false, true, true, true, true, true) && !Policy.callStartForeground(false, true, true, false, false, false),
                "foreground: with a screen visible and nothing to change, only the notification is refreshed");
        check(Policy.keepTypesAfterRefusal(true, true, false) && !Policy.keepTypesAfterRefusal(false, true, false) && !Policy.keepTypesAfterRefusal(true, false, false)
                        && !Policy.keepTypesAfterRefusal(true, true, true),
                "foreground: a refused location type keeps what is held; the fall-back is only for a service that holds nothing or owes Android the call");
        // parkedSpot, navigation, screenVisible, holdsLocation
        check(Policy.wantsLocation(false, true, true, false) && Policy.wantsLocation(false, true, false, true) && !Policy.wantsLocation(false, true, false, false)
                        && !Policy.wantsLocation(false, false, true, true),
                "location type: a navigation takes it on only with a screen visible, and keeps it with the screen off");
        check(Policy.wantsLocation(true, false, false, false) && Policy.wantsLocation(true, true, false, false) && Policy.wantsLocation(true, false, true, true),
                "location type: the parked spot wants it always, also at key on in the background");
        // screenVisible, parkedAlways, holdsLocation
        check(Policy.mayTakeLocation(true, false, false) && Policy.mayTakeLocation(true, true, true) && !Policy.mayTakeLocation(false, false, false)
                        && Policy.mayTakeLocation(false, true, false) && !Policy.mayTakeLocation(false, true, true),
                "location type: with no screen visible only the parked spot with \"all the time\" takes it on, and a type held is left alone");
    }

    private static void watch() {
        long min = 60_000;
        check(Policy.GPS_WAIT_MS == min && Policy.GPS_DASH_WAIT_MS == 5 * min && Policy.gpsWatch(0, false, false) == Policy.GPS_OK && Policy.gpsWatch(min - 1, false, false) == Policy.GPS_OK
                        && Policy.gpsWatch(min, false, false) == Policy.GPS_WAITING && Policy.gpsWatch(5 * min - 1, false, true) == Policy.GPS_WAITING
                        && Policy.gpsWatch(5 * min, false, false) == Policy.GPS_WAITING_DASH && Policy.gpsWatch(5 * min, false, true) == Policy.GPS_WAITING_DASH,
                "no positions: fine for a minute, then \"Waiting for GPS\" on the phone; the dash keeps its instruction for five minutes (a tunnel)");
        check(Policy.gpsWatch(20 * min - 1, false, false) == Policy.GPS_WAITING_DASH && Policy.gpsWatch(20 * min, false, false) == Policy.GPS_PAUSE
                        && Policy.gpsWatch(20 * min, false, true) == Policy.GPS_WAITING_DASH && Policy.gpsWatch(60 * min - 1, false, true) == Policy.GPS_WAITING_DASH
                        && Policy.gpsWatch(60 * min, false, true) == Policy.GPS_PAUSE && Policy.gpsWatch(Long.MAX_VALUE / 2, false, false) == Policy.GPS_PAUSE,
                "no positions for 20 minutes pause the navigation (60 with the dash connected); nothing ends it");
        check(Policy.gpsWatch(60 * min, true, false) == Policy.GPS_OK && Policy.gpsWatch(min, true, true) == Policy.GPS_OK, "no positions while \"Arrived\" shows: nothing to do, the navigation is ending anyway");
        check(!Policy.idleTooLong(0, false) && !Policy.idleTooLong(45 * min - 1, false) && Policy.idleTooLong(45 * min, false) && !Policy.idleTooLong(45 * min, true)
                        && !Policy.idleTooLong(120 * min - 1, true) && Policy.idleTooLong(120 * min, true) && Policy.IDLE_MOVE_M == 100,
                "standing still: inside a 100 m circle for 45 minutes pauses (2 hours with the dash connected)");
        long longest = Math.max(Policy.NO_SIGNAL_PAUSE_LINKED_MS, Policy.IDLE_PAUSE_LINKED_MS);
        check(Policy.WAKE_RENEW_MS < Policy.WATCH_ALARM_MS && Policy.WATCH_ALARM_MS < Policy.WAKE_HOLD_MS && !Policy.renewWake(1000, 1000)
                        && !Policy.renewWake(1000 + Policy.WAKE_RENEW_MS - 1, 1000) && Policy.renewWake(1000 + Policy.WAKE_RENEW_MS, 1000)
                        && Policy.NO_BACKGROUND_GRACE_MS < Policy.WAKE_HOLD_MS - Policy.WAKE_RENEW_MS && longest < Policy.PAUSED_END_MS,
                "wake lock: the watch takes it again every 5 minutes, well inside its 30; the alarm behind the watch goes off after 10, before the lock runs out");
        check(!Policy.pauseExpired(1000, 1000) && !Policy.pauseExpired(1000 + 12 * 60 * min - 1, 1000) && Policy.pauseExpired(1000 + 12 * 60 * min, 1000),
                "a paused navigation is forgotten after 12 hours");
        check(!Policy.autoResume(false, 0, true, true) && !Policy.autoResume(true, 0, false, false) && Policy.autoResume(true, 0, true, false) && Policy.autoResume(true, min, false, true),
                "key on: a paused navigation goes on by itself only when Android hands out positions without \"all the time\" (a screen, or the service's location type taken on with one)");
        check(Policy.AUTO_RESUME_MAX_MS == 3 * 60 * min && Policy.autoResume(true, 3 * 60 * min - 1, true, true) && !Policy.autoResume(true, 3 * 60 * min, true, true)
                        && !Policy.autoResume(true, 11 * 60 * min, true, true) && !Policy.pauseExpired(1000 + 11 * 60 * min, 1000),
                "... and only for 3 hours: an older pause waits for Resume, which has the whole 12");
        check(Policy.keyTurnedOn(false, true) && !Policy.keyTurnedOn(true, true) && !Policy.keyTurnedOn(true, false) && !Policy.keyTurnedOn(false, false)
                        && !Policy.riding(0) && !Policy.riding(Policy.RIDING_KMH - 1) && Policy.riding(Policy.RIDING_KMH) && Policy.RIDING_KMH >= 5,
                "a paused navigation is looked at again when the key goes from off to on, and at the first poll that shows the scooter riding");
        String approx = Policy.permissionsVerdict(false, false, true, true);
        check(approx.contains("approximate") && !approx.contains("All allowed"),
                "setup wizard: with approximate location the closing line says so and is not \"All allowed\"");
    }

    private static void names() {
        String rtl = "Bank\u202E knaB", zw = "Ho\u200Bme", bidi = "\u2066Work\u2069";
        check(Places.cleanName(rtl).equals("Bank knaB") && Places.cleanName(zw).equals("Home") && Places.cleanName(bidi).equals("Work")
                        && Places.cleanName("a\u0000b\tc\n\nd\u00A0e").equals("a b c d e") && Places.cleanName(null).isEmpty() && Places.cleanName(" \u202E ").isEmpty(),
                "place names: format characters (text direction, zero width) are removed, control characters and white space become one space");
        String longName = "x".repeat(39) + "\uD83D\uDE00" + "tail";
        String cut = Places.cleanName(longName);
        check(cut.length() <= Places.MAX_NAME && !Character.isHighSurrogate(cut.charAt(cut.length() - 1)), "place names: cut at 40 characters, never in the middle of a character pair");
        check(Places.reserved("home") && Places.reserved(" WORK ") && Places.reserved("Parked  scooter") && Places.reserved(zw) && !Places.reserved("Homestead") && !Places.reserved(""),
                "reserved names: Home, Work and Parked scooter, whatever the case, the spacing or hidden characters");
        check(Places.externalLabel("Home").isEmpty() && Places.externalLabel("parked scooter").isEmpty() && Places.externalLabel("H\u200Dome").isEmpty()
                        && Places.externalLabel("Cafe Luna").equals("Cafe Luna") && Places.externalLabel(null).isEmpty(),
                "a label from another app is never one of the app's own names; any other label is kept, cleaned");
        check(Places.cleanQuery("y".repeat(500)).length() == Places.MAX_QUERY && Places.cleanQuery(" 12  Mill\nRoad\u202E ").equals("12 Mill Road"),
                "words for the search box: one clean line, at most 120 characters");
        Places p = new Places();
        for (int i = 0; i < Places.MAX_FAVOURITES; i++) p.setFavourite("Fav " + i, 10 + i * 0.01, 20);
        check(p.favouritesFull("One more") && !p.favouritesFull("fav 3") && !p.setFavourite("One more", 11, 21) && p.setFavourite("Fav 3", 11, 21) && !new Places().favouritesFull("x"),
                "favourites: a full list is told apart from a missing name (30 is the limit; replacing one still works)");
        p.addRecent("Somewhere", 12, 22);
        p.clearAll();
        check(p.isEmpty() && Places.parse(p.toJson()).isEmpty(), "\"Clear all places\" leaves no recent place and no favourite");
    }

    private static void handover() {
        GeoUri.Handover addr = GeoUri.handover(true, "geo:0,0?q=12+Mill+Road%2C+Springfield"), plain = GeoUri.handover(true, "geo:40.25031,-90.75012"),
                home = GeoUri.handover(true, "geo:0,0?q=40.25031,-90.75012(Home)"), cafe = GeoUri.handover(true, "geo:0,0?q=40.25031,-90.75012(Cafe%20Luna)"),
                web = GeoUri.handover(true, "https://example.org/?q=40.25031,-90.75012"), none = GeoUri.handover(true, null), bare = GeoUri.handover(true, "geo:0,0");
        check(addr.place == null && addr.query.equals("12 Mill Road, Springfield") && !addr.empty(),
                "geo:0,0?q=street address (Contacts, Calendar): no place, the address goes to the search box: \"" + addr.query + "\"");
        check(plain.place != null && Math.abs(plain.place.lat - 40.25031) < 1e-9 && plain.label.isEmpty() && plain.query.isEmpty(), "geo: with coordinates is a place, no label, no search");
        check(home.place != null && home.label.isEmpty() && cafe.place != null && cafe.label.equals("Cafe Luna"),
                "a geo: link labelled \"Home\" arrives without that label; another label is kept");
        check(web.empty() && none.empty() && bare.place != null && bare.place.lat == 0, "a link that is not geo:, or nothing at all, gives nothing; a bare geo:0,0 is that place");
        GeoUri.Handover text = GeoUri.handover(false, "Dinner at Luna, 12 Mill Road"), coords = GeoUri.handover(false, "Meet here: 40.25031, -90.75012 (Work)"),
                ctrl = GeoUri.handover(false, "Luna\u0000\u202E\n\n Mill Road"), blank = GeoUri.handover(false, "  \n "), huge = GeoUri.handover(false, "z".repeat(5000));
        check(text.place == null && text.query.equals("Dinner at Luna, 12 Mill Road") && coords.place != null && coords.query.isEmpty() && coords.label.isEmpty(),
                "shared text: with coordinates it is a place, without them the text goes to the search box");
        check(ctrl.query.equals("Luna Mill Road") && blank.empty() && huge.query.length() == Places.MAX_QUERY,
                "shared text for the search box: control and format characters removed, cut to 120 characters, blank text is nothing");
        check(GeoUri.searchText("geo:0,0?z=12").isEmpty() && GeoUri.searchText("geo:0,0?q=").isEmpty() && GeoUri.searchText("geo:0,0?q=%E4%B8%AD%E5%9B%BD").equals("\u4E2D\u56FD")
                        && GeoUri.searchText("40.25031,-90.75012").isEmpty() && GeoUri.searchText(null).isEmpty(),
                "search words: none for a geo: address without q=, none when the text holds coordinates; percent-encoded words are decoded");
        Random rnd = new Random(13);
        String alphabet = "geo:0,?q=&%+()-.19 aZ\u202E\u0000\n\uD83D";
        boolean ok = true;
        for (int i = 0; i < 3000 && ok; i++) {
            StringBuilder sb = new StringBuilder();
            for (int k = rnd.nextInt(40); k > 0; k--) sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            for (boolean link : new boolean[] {true, false}) {
                try {
                    GeoUri.Handover h = GeoUri.handover(link, sb.toString());
                    ok &= h != null && h.label != null && h.query != null && h.query.length() <= Places.MAX_QUERY && h.label.length() <= Places.MAX_NAME
                            && !Places.reserved(h.label) && h.query.indexOf('\u202E') < 0 && h.query.indexOf('\n') < 0
                            && (h.place == null || dev.hodegos.geo.Geo.valid(h.place.lat, h.place.lon));
                } catch (RuntimeException e) {
                    ok = false;
                }
            }
        }
        check(ok, "3000 random hand-overs, as link and as text: never an error, never a reserved label, never a hidden or control character in the search words");
    }

    private static void searchBox() {
        double[] a = GeoUri.searchBox(40.25031, -90.75012), b = GeoUri.searchBox(39.6, -90.6), c = GeoUri.searchBox(41.4, -90.4);
        check(Arrays.equals(a, b) && !Arrays.equals(a, c), "place search area: two positions in the same degree cell name the same box; the next cell another");
        boolean whole = true;
        for (double v : a) whole &= v == Math.rint(v);
        check(whole && a[0] <= 40.25031 - 2.4 && a[2] >= 40.25031 + 2.4 && a[1] <= -90.75012 - 2.4 && a[3] >= -90.75012 + 2.4,
                "place search area: corners on whole degrees, at least 2.4 degrees to every side of the phone: " + Arrays.toString(a));
        boolean ok = true;
        Random rnd = new Random(7);
        for (int i = 0; i < 2000; i++) {
            double lat = -89.9 + rnd.nextDouble() * 179.8, lon = -179.9 + rnd.nextDouble() * 359.8;
            double[] x = GeoUri.searchBox(lat, lon);
            ok &= x[0] >= -90 && x[2] <= 90 && x[1] >= -180 && x[3] <= 180 && x[0] < x[2] && x[1] < x[3] && x[0] <= lat && x[2] >= lat && x[1] <= lon && x[3] >= lon
                    && Arrays.equals(x, GeoUri.searchBox(Math.rint(lat), Math.rint(lon)));
        }
        check(ok, "place search area: for 2000 random positions the box is on the globe, holds the position, and is the box of its cell's centre (it says nothing more exact)");
    }

    private static void parked() {
        Places p = new Places();
        p.addRecent("Cafe Luna", 10, 20);
        p.addRecent(Places.PARKED, 11, 21);
        p.addRecent("parked scooter", 12, 22);
        check(p.recent().size() == 1 && p.recent().get(0).name.equals("Cafe Luna"), "the parked scooter is never kept as a recent place");
        String old = "{\"recent\":[{\"name\":\"Parked scooter\",\"lat\":11,\"lon\":21},{\"name\":\"Cafe Luna\",\"lat\":10,\"lon\":20}],\"favourites\":[]}";
        Places q = Places.parse(old);
        check(q.recent().size() == 1 && q.recent().get(0).name.equals("Cafe Luna") && !q.removeParked() && !Places.parse(q.toJson()).toJson().contains("Parked"),
                "a \"Parked scooter\" entry in a stored value is dropped when the places are read");
    }

    private static final class Count implements RouteLine.Sink {
        int moves, lines;
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE, minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        private void see(float x, float y) { minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y); }
        @Override public void moveTo(float x, float y) { moves++; see(x, y); }
        @Override public void lineTo(float x, float y) { lines++; see(x, y); }
    }

    private static void routeLine() {
        int w = 1000, h = 800;
        double world = 256 * Math.pow(2, 14);
        // a short route through the middle of the view
        RouteLine shortLine = new RouteLine(new double[] {40.000, 40.001, 40.002}, new double[] {-90.000, -90.001, -90.000});
        double cx = dev.hodegos.geo.Mercator.x(-90.0005), cy = dev.hodegos.geo.Mercator.y(40.001);
        Count c1 = new Count();
        int n1 = shortLine.draw(cx, cy, world, w, h, c1);
        check(n1 == 2 && c1.moves == 1 && c1.lines == 2 && c1.minX > 0 && c1.maxX < w && c1.minY > 0 && c1.maxY < h, "route line: a route inside the view is one stroke through all its points");
        // the same view, a route far away
        RouteLine far = new RouteLine(new double[] {10, 10.1, 10.2}, new double[] {20, 20.1, 20.2});
        Count c2 = new Count();
        check(far.draw(cx, cy, world, w, h, c2) == 0 && c2.moves == 0, "route line: a route nowhere near the view draws nothing");
        // one long straight segment across the view, both ends far outside: drawn, cut to a box around the view
        RouteLine across = new RouteLine(new double[] {40.001, 40.001}, new double[] {-100, -80});
        Count c3 = new Count();
        int n3 = across.draw(cx, cy, world, w, h, c3);
        check(n3 == 1 && c3.minX >= -1001 && c3.maxX <= 2001 && c3.minX < 0 && c3.maxX > w && Math.abs(c3.minY - h / 2f) < 2,
                "route line: a long straight stretch across the view is drawn although both ends are far away, cut to one screen beyond each side");
        // 30 000 points: looked at from afar they shrink to a few strokes, zoomed in only the part in view is drawn
        int n = 30_000;
        double[] la = new double[n], lo = new double[n];
        for (int i = 0; i < n; i++) { la[i] = 40 + i * 0.00002 + 0.00001 * Math.sin(i / 3.0); lo[i] = -90 + i * 0.00003; }
        RouteLine big = new RouteLine(la, lo);
        double mx = (big.minX + big.maxX) / 2, my = (big.minY + big.maxY) / 2;
        Count farOut = new Count(), closeUp = new Count();
        big.draw(mx, my, 256 * Math.pow(2, 8), w, h, farOut);
        big.draw(mx, my, 256 * Math.pow(2, 17), w, h, closeUp);
        check(big.size() == n && farOut.lines >= 1 && farOut.lines < 200 && closeUp.lines > 0 && closeUp.lines < 5000 && closeUp.minX >= -1001 && closeUp.maxX <= 2001,
                "route line: 30 000 points are thinned to what the zoom shows (" + farOut.lines + " strokes from afar, " + closeUp.lines + " close up), nothing outside the box");
        // across the date line: neighbours stay neighbours, and the line is found from either side
        RouteLine date = new RouteLine(new double[] {10, 10, 10}, new double[] {179.99, -179.99, -179.97});
        check(date.maxX - date.minX < 0.001, "route line: a route across the date line stays in one piece (" + (date.maxX - date.minX) + " of the world wide)");
        Count east = new Count(), west = new Count();
        date.draw(dev.hodegos.geo.Mercator.x(179.995), dev.hodegos.geo.Mercator.y(10), world, w, h, east);
        date.draw(dev.hodegos.geo.Mercator.x(-179.98), dev.hodegos.geo.Mercator.y(10), world, w, h, west);
        check(east.lines == 2 && west.lines == 2 && east.moves == 1 && west.moves == 1, "route line: it is drawn whole from a view on either side of the date line");
        check(new RouteLine(new double[] {1}, new double[] {1}).draw(0.5, 0.5, world, w, h, new Count()) == 0 && shortLine.draw(cx, cy, world, 0, 0, new Count()) == 0,
                "route line: one point, or a view without a size, draws nothing");
    }

    /** A trip's overview picture (arrival time, time and distance left) must not show on the next trip. */
    private static void nextTrip() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c1 = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash dash = (Dash) c1[1];
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("TURN", 700); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("ROAD:" + t, 300); }
            public byte[] overallImage(NavState s) { return SelfTest.fakeImage("ALL:" + s.eta + s.remainingTime + s.remainingDistance, 2100); }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add(m); } }
            public void onNavChanged() {}
        }, rend);
        nc.minIntervalMs = 50; nc.retryMs = 150; nc.keepAliveMs = 300;       // overallMinIntervalMs stays at its 60 s
        NavState first = NavState.active(400, "Juniper Lane", "Old Mill Road");
        first.eta = "10:42"; first.remainingTime = "12 min"; first.remainingDistance = "4.5 mi";
        nc.update(first);
        boolean one = SelfTest.waitFor(5000, () -> fd.navUpdateData.size() == 1);
        nc.update(NavState.IDLE);
        boolean done = SelfTest.waitFor(5000, () -> fd.navDone == 1);
        NavState second = NavState.active(900, "Harbor Street", "Quarry Avenue");
        second.eta = "11:30"; second.remainingTime = "48 min"; second.remainingDistance = "31 mi";
        nc.update(second);
        boolean two = SelfTest.waitFor(5000, () -> fd.navUpdateData.size() == 2);
        Proto.Nav n = two ? Proto.Nav.parse(fd.navUpdateData.get(1)) : new Proto.Nav();
        check(one && done && two && Arrays.equals(fd.navFiles.get(n.overallFile), rend.overallImage(second)),
                "a new navigation right after the last one shows its own overview (arrival 11:30), not the previous trip's");
        nc.shutdown(5000);
        check(fd.problems.isEmpty(), "fake dash saw no protocol problems " + fd.problems);
        dash.close();
        fd.stop();
    }

    private static NavController controller(Dash dash, List<String> log) {
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("TURN", 700); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("ROAD:" + t, 300); }
            public byte[] overallImage(NavState s) { return null; }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add(m); } }
            public void onNavChanged() {}
        }, rend);
        nc.minIntervalMs = 20; nc.retryMs = 100; nc.keepAliveMs = 300;
        return nc;
    }

    private static boolean send(NavController nc, FakeDash fd, String road) throws Exception {
        int want = fd.navUpdateData.size() + 1;
        nc.update(NavState.active(100, "Juniper Lane", road));
        return SelfTest.waitFor(5000, () -> fd.navUpdateData.size() >= want);
    }

    /** A new task for fresh fileIds must not turn into DONE/BEGIN and uploads without end when the dash does not play along. */
    private static void renewalLimits() throws Exception {
        // 1. the dash keeps a task's files across DONE: the new task's first uploads are answered EXIST
        List<String> log = new ArrayList<>();
        Object[] c1 = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash dash = (Dash) c1[1];
        NavController nc = controller(dash, log);
        nc.lastFileId = 58;         // 51..58
        boolean ok = true;
        for (int i = 0; i < 6; i++) ok &= send(nc, fd, "Road " + i);        // turn, current road, six next roads: all eight ids
        check(ok && nc.tasksRenewed == 0 && fd.navUploadIds.size() == 8 && !nc.newImagesOff(), "renewal limit: eight images fill the task's eight fileIds");
        for (int id = 51; id <= 250; id++) fd.existNavIds.add(id);          // from here on the dash "still has" every id
        for (int i = 6; i < 16; i++) ok &= send(nc, fd, "Road " + i);
        Thread.sleep(300);
        long said;
        synchronized (log) { said = log.stream().filter(l -> l.contains("no new images on this link")).count(); }
        Proto.Nav n = Proto.Nav.parse(fd.navUpdateData.get(fd.navUpdateData.size() - 1));
        check(ok && nc.tasksRenewed == 1 && fd.navBegin == 2 && fd.navDone == 1 && nc.newImagesOff() && said == 1,
                "the dash answers EXIST in the new task: exactly one renewal, then no further task (BEGIN " + fd.navBegin + ", DONE " + fd.navDone + "), logged once");
        check(fd.navExistAnswers <= 3 && fd.navUploadIds.size() == 8 && n.dist == 100 && n.nextRoadFile == 0 && n.nextTurnFile == 0 && nc.isTaskOpen(),
                "... and no id is burnt after that: " + fd.navExistAnswers + " EXIST answers in ten updates, which still go out, without images");
        nc.shutdown(5000);
        check(fd.problems.isEmpty(), "renewal limit: no protocol problems " + fd.problems);
        dash.close();
        fd.stop();

        // 2. the ids run out again right after a renewal that worked: no second renewal within renewMinMs
        List<String> log2 = new ArrayList<>();
        Object[] c2 = SelfTest.cleanDash(log2);
        FakeDash fd2 = (FakeDash) c2[0];
        Dash dash2 = (Dash) c2[1];
        NavController nc2 = controller(dash2, log2);
        nc2.lastFileId = 58;
        ok = true;
        for (int i = 0; i < 30; i++) ok &= send(nc2, fd2, "Lane " + i);
        Proto.Nav n2 = Proto.Nav.parse(fd2.navUpdateData.get(fd2.navUpdateData.size() - 1));
        long said2;
        synchronized (log2) { said2 = log2.stream().filter(l -> l.contains("no new images on this link")).count(); }
        // 8 ids, the renewal's 3 (turn, current road, "Lane 6"), then 5 more next roads fill the second task
        check(ok && nc2.tasksRenewed == 1 && fd2.navBegin == 2 && fd2.navDone == 1 && nc2.newImagesOff() && said2 == 1 && fd2.navUploadIds.size() == 16,
                "ids used up twice in a row: one renewal, no second one inside " + nc2.renewMinMs / 60_000 + " minutes (" + fd2.navUploadIds.size() + " uploads in 30 updates)");
        check(n2.nextRoadFile == 0 && n2.nextTurnFile != 0 && n2.curRoadFile != 0 && Arrays.equals(fd2.navFiles.get(n2.nextTurnFile), SelfTest.fakeImage("TURN", 700)),
                "... updates go on with the images the dash has (the arrow, the current road) and none for the new road");
        nc2.shutdown(5000);
        check(fd2.problems.isEmpty(), "renewal limit (2): no protocol problems " + fd2.problems);
        dash2.close();
        fd2.stop();

        // 2b. only one of the new task's first uploads is answered EXIST: an id the dash holds, not a stale id space
        List<String> log4 = new ArrayList<>();
        Object[] c4 = SelfTest.cleanDash(log4);
        FakeDash fd4 = (FakeDash) c4[0];
        Dash dash4 = (Dash) c4[1];
        NavController nc4 = controller(dash4, log4);
        nc4.lastFileId = 58;
        ok = true;
        for (int i = 0; i < 6; i++) ok &= send(nc4, fd4, "Way " + i);
        fd4.existNavIds.add(52);            // the new task's turn is 51, its current road 52, its next road 53
        ok &= send(nc4, fd4, "Way 6");
        Proto.Nav n4 = Proto.Nav.parse(fd4.navUpdateData.get(fd4.navUpdateData.size() - 1));
        boolean again;
        synchronized (log4) { again = log4.stream().anyMatch(l -> l.contains("answered EXIST for fileId 52")); }
        check(ok && nc4.tasksRenewed == 1 && !nc4.newImagesOff() && fd4.navExistAnswers == 1 && again && n4.curRoadFile != 0 && n4.curRoadFile != 52
                        && n4.nextTurnFile != 0 && n4.nextRoadFile != 0,
                "one of three first uploads of a new task answered EXIST: images stay on, that image goes out under another id (" + n4.curRoadFile + ")");
        check(NavController.allExist(true, 3, 3) && !NavController.allExist(true, 3, 1) && !NavController.allExist(false, 3, 3) && !NavController.allExist(true, 0, 0)
                        && NavController.allExist(true, 1, 1), "images are switched off after a new task only when all of its first uploads are answered EXIST");
        nc4.shutdown(5000);
        check(fd4.problems.isEmpty(), "renewal limit (2b): no protocol problems " + fd4.problems);
        dash4.close();
        fd4.stop();

        // 3. a failed update counts for the rate limit: EXIST for every id is not retried at full speed
        List<String> log3 = new ArrayList<>();
        Object[] c3 = SelfTest.cleanDash(log3);
        FakeDash fd3 = (FakeDash) c3[0];
        Dash dash3 = (Dash) c3[1];
        NavController nc3 = controller(dash3, log3);
        nc3.minIntervalMs = 400; nc3.retryMs = 50;
        for (int id = 51; id <= 250; id++) fd3.existNavIds.add(id);
        nc3.update(NavState.active(100, "Juniper Lane", "Old Mill Road"));
        Thread.sleep(1000);
        long gaveUp;
        synchronized (log3) { gaveUp = log3.stream().filter(l -> l.contains("answers EXIST for every new navigation fileId")).count(); }
        check(gaveUp >= 1 && gaveUp <= 4 && fd3.navExistAnswers <= 4 * 9, "a failed update is tried again after the minimum interval, not at once: " + gaveUp + " tries in a second at 400 ms ("
                + fd3.navExistAnswers + " EXIST answers)");
        // poke(): wakes the worker, never changes the state
        NavState before = nc3.current();
        nc3.update(NavState.IDLE);
        nc3.poke();
        check(before.active && !nc3.current().active && SelfTest.waitFor(3000, () -> !nc3.isTaskOpen()), "poke() after the end shows nothing again: the state stays \"ended\"");
        nc3.shutdown(5000);
        dash3.close();
        fd3.stop();
    }
}
