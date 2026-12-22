package dev.hodegos;

import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.notify.NotifyRouter;
import dev.hodegos.notify.NotifyRouter.Note;
import dev.hodegos.notify.NotifyRouter.Out;
import dev.hodegos.proto.Backoff;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.FileTransfer;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.Link;
import dev.hodegos.proto.LinkGate;
import dev.hodegos.proto.Pause;
import dev.hodegos.proto.Policy;
import dev.hodegos.proto.Proto;
import dev.hodegos.proto.Watchdog;
import dev.hodegos.theme.Json;
import dev.hodegos.theme.ThemePackage;
import dev.hodegos.theme.ThemeSpec;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Self-tests for the plain-Java rules: the retry schedules, the liveness count,
 * the gate's release rule, the navigation BEGIN back-off, keeping every theme element on the 480 pixel
 * screen and the lock-screen rule for forwarded notifications.
 * Made-up names and texts only.
 */
final class RobustTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    static void run() throws Exception {
        schedules();
        gate();
        clamping();
        visibility();
        neverSent();
        navBeginBackoff();
        navFileIdExists();
        navTaskForgotten();
        pollWatchdog();
        policies();
    }

    // ---------------------------------------------------------------- riding poll during a transfer, dead link

    private static void pollWatchdog() throws Exception {
        check(Dash.pollFailed(false, false, false) && !Dash.pollFailed(true, false, false) && !Dash.pollFailed(false, true, false)
                        && !Dash.pollFailed(false, false, true) && !Dash.pollFailed(false, true, true),
                "riding poll: counts against the link only when unanswered AND nothing else came from the dash AND no file transfer made progress");

        List<String> log = new ArrayList<>();
        Object[] c = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c[0];
        Dash dash = (Dash) c[1];
        fd.quietPollsWhileTaskOpen = true;      // the dash is busy storing files: no RIDE_STATE answers
        fd.chunkDelayMs = 120;                  // and slow, so the transfer lasts for many polls
        dash.ridingPollMs = 80;
        dash.ridingReplyMs = 120;
        dash.startRidingPoll();
        java.util.Random rnd = new java.util.Random(11);
        List<FileTransfer.XFile> files = new ArrayList<>();
        for (int i = 0; i < 20; i++) { byte[] b = new byte[Proto.CHUNK]; rnd.nextBytes(b); files.add(FileTransfer.XFile.byMd5("png", b)); }
        FileTransfer ft = new FileTransfer(dash);
        ft.keepAliveMs = 300;
        FileTransfer.Result r = ft.uploadPackage(Proto.LOC_CLOCK, Hex.md5("poll test".getBytes()), files, null);
        int ignored = fd.pollsIgnored, answered = fd.pollsAnswered;
        boolean up = dash.link.isRunning();
        boolean again = SelfTest.waitFor(3000, () -> fd.pollsAnswered > answered);
        boolean neverClosed;
        synchronized (log) { neverClosed = log.stream().noneMatch(l -> l.startsWith("closed:")); }
        check("OK".equals(r.status) && fd.filesOk == 20 && fd.filesBad == 0 && ignored >= DEAD_POLLS + 1 && up && again && neverClosed,
                "a dash that answers no riding poll during a file transfer: the upload completes and the link stays up (" + ignored
                        + " polls unanswered in " + r.ms + " ms, " + r.status + ", " + fd.filesOk + " files), polls are answered again afterwards");

        // frames still acknowledged, polls never answered, no transfer: the dash is there, the link stays
        fd.quietPollsWhileTaskOpen = false;
        fd.ignorePolls = true;
        int from = fd.pollsIgnored;
        boolean many = SelfTest.waitFor(5000, () -> fd.pollsIgnored >= from + 2 * DEAD_POLLS);
        check(many && dash.link.isRunning(), "a dash that acknowledges frames but answers no poll is still there: the link stays up ("
                + (fd.pollsIgnored - from) + " polls unanswered)");

        // nothing at all from the dash any more: the link is closed
        dash.link.timeoutMs = 100;
        fd.mute = true;
        boolean closed = SelfTest.waitFor(8000, () -> !dash.link.isRunning());
        String why;
        synchronized (log) { why = log.stream().filter(l -> l.startsWith("closed:")).findFirst().orElse(""); }
        check(closed && why.contains("the dash stopped answering"), "a dash that sends nothing any more: the link is closed (" + why + ")");
        dash.close();
        fd.stop();
    }

    private static final int DEAD_POLLS = Dash.DEAD_AFTER_FAILED_POLLS;

    // ---------------------------------------------------------------- small decisions (Policy), cancellable wait (Pause)

    private static void policies() throws Exception {
        check(Policy.autoConnectAllowed(true, false, false) && !Policy.autoConnectAllowed(false, false, false)
                        && !Policy.autoConnectAllowed(true, true, false) && !Policy.autoConnectAllowed(true, false, true)
                        && !Policy.autoConnectAllowed(false, true, true),
                "auto-connect: only to a dash the phone is paired with, not while a pairing is in progress, not while a connect the user asked for is queued");
        check(Policy.wizardBottomIsAction(true, false) && !Policy.wizardBottomIsAction(true, true) && !Policy.wizardBottomIsAction(false, false)
                        && !Policy.wizardBottomIsAction(false, true),
                "setup wizard: the fixed bottom button is the step's action while that is still needed and not yet tried; \"Next\" once done or after one try");
        check(Policy.WIZARD_POLL_MS == 500 && Policy.wizardPollOn(0) && Policy.wizardPollOn(9_999) && !Policy.wizardPollOn(10_000) && !Policy.wizardPollOn(-1),
                "setup wizard: after a system dialog the step is looked at again every 500 ms for 10 s (a grant can be reported late)");
        String vAll = Policy.permissionsVerdict(false, true, true, true), vBlocked = Policy.permissionsVerdict(false, false, false, false),
                vAsk = Policy.permissionsVerdict(false, false, false, true), vApprox = Policy.permissionsVerdict(false, false, true, true);
        check(vAll.equals("All allowed.") && Policy.permissionsVerdict(true, true, true, true).isEmpty() && Policy.permissionsVerdict(true, false, false, false).isEmpty()
                        && !vBlocked.contains("All allowed") && vBlocked.contains("Bluetooth and notifications are allowed") && vBlocked.contains("Location is not allowed") && vBlocked.endsWith("in the phone's settings.")
                        && !vAsk.contains("All allowed") && vAsk.contains("optional") && !vApprox.contains("All allowed") && vApprox.contains("approximate")
                        && Policy.permissionsVerdict(false, true, true, false).equals(vAll),
                "setup wizard, permissions: one closing line; \"All allowed\" only with precise location, never when location was declined or is blocked; none while something required is missing");
        check(Policy.weatherStartsWithPhone(false, false, true) && !Policy.weatherStartsWithPhone(false, false, false) && !Policy.weatherStartsWithPhone(true, false, true)
                        && !Policy.weatherStartsWithPhone(false, true, true) && !Policy.weatherStartsWithPhone(true, true, false),
                "weather: \"Phone's location\" starts out chosen when location is allowed and the user has chosen neither a source nor a city; a typed city otherwise");
        check(Policy.permissionBlocked(false, false, 40) && Policy.permissionBlocked(false, false, 349)
                        && !Policy.permissionBlocked(false, false, 350) && !Policy.permissionBlocked(false, false, 4000)
                        && !Policy.permissionBlocked(false, true, 40) && !Policy.permissionBlocked(true, false, 40)
                        && !Policy.permissionBlocked(false, false, -1),
                "permission: \"Android no longer asks\" only when the denial came back within 350 ms with nothing to explain; a dialog the user dismissed, a"
                        + " denial Android would explain, a grant and an answer of unknown age are not");
        // the count: a slow "no" (400 ms) is not blocked the first time, but is the second time in a row
        int c1 = Policy.permissionDenials(false, false, 0), c2 = Policy.permissionDenials(false, false, c1);
        check(c1 == 1 && c2 == 2 && !Policy.permissionBlocked(false, false, 400, c1) && Policy.permissionBlocked(false, false, 400, c2)
                        && Policy.permissionBlocked(false, false, -1, c2) && Policy.permissionBlocked(false, false, 40, c1)
                        && Policy.permissionDenials(true, false, c2) == 0 && Policy.permissionDenials(false, true, c2) == 0
                        && Policy.permissionDenials(false, false, Policy.permissionDenials(false, true, c2)) == 1
                        && !Policy.permissionBlocked(true, false, 400, 5) && !Policy.permissionBlocked(false, true, 400, 5)
                        && Policy.permissionDenials(false, false, -3) == 1,
                "permission: the second denial in a row with nothing to explain counts as blocked however slowly it came (no dead button); the fast path still"
                        + " works at the first; a grant or a denial Android would explain starts the count over");
        long cap = 300_000;
        check(Policy.autoAlarmDelayMs(30_000, false, cap) == 30_000 && Policy.autoAlarmDelayMs(120_000, false, cap) == 120_000
                        && Policy.autoAlarmDelayMs(cap, false, cap) == 900_000 && Policy.autoAlarmDelayMs(cap, true, cap) == cap
                        && Policy.autoAlarmDelayMs(300, false, cap) == 300 && Policy.ALARM_CAPPED_MIN_MS == 15 * 60_000L,
                "auto-connect alarm: follows the timer, except with no screen visible and the timer at its 5 min cap: then no sooner than 15 min");
        Backoff ab = new Backoff(30_000, 60_000, 120_000, 300_000);
        List<Long> waits = new ArrayList<>();
        for (int i = 0; i < 3; i++) waits.add(Policy.autoRetryDelayMs(true, 30_000, ab));       // a screen is visible
        for (int i = 0; i < 5; i++) waits.add(Policy.autoRetryDelayMs(false, 30_000, ab));      // no screen any more
        waits.add(Policy.autoRetryDelayMs(true, 30_000, ab));                                   // visible again
        waits.add(Policy.autoRetryDelayMs(false, 30_000, ab));
        check(waits.equals(List.of(30_000L, 30_000L, 30_000L, 30_000L, 60_000L, 120_000L, 300_000L, 300_000L, 30_000L, 300_000L)),
                "auto-connect: every 30 s while a screen of the app is visible, backing off (from where it was) when none is: " + waits);
        long t = 1_000_000;
        check(Policy.mayRetryStart(false, t, t - 5) && Policy.mayRetryStart(true, t, 0) && !Policy.mayRetryStart(true, t, t - 1000)
                        && !Policy.mayRetryStart(true, t, t - 59_999) && Policy.mayRetryStart(true, t, t - 60_000),
                "service start from a navigation update: always while no start has failed; while one has, once per 60 s");

        Pause p = new Pause();
        long t0 = System.nanoTime();
        boolean full = p.sleep(60);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        Pause q = new Pause();
        boolean[] got = {true};
        long[] took = {0};
        Thread w = new Thread(() -> { long a = System.nanoTime(); got[0] = q.sleep(10_000); took[0] = (System.nanoTime() - a) / 1_000_000; });
        w.start();
        Thread.sleep(80);
        q.cancel();
        w.join(3000);
        long t1 = System.nanoTime();
        boolean after = q.sleep(10_000);
        long ms2 = (System.nanoTime() - t1) / 1_000_000;
        check(full && ms >= 55 && ms < 2000 && !w.isAlive() && !got[0] && took[0] < 2000 && !after && ms2 < 500 && q.isCancelled() && !p.isCancelled(),
                "the wait between two connect tries: lasts its time (" + ms + " ms of 60), ends at once when cancelled (" + took[0]
                        + " ms of 10000), and does not start once cancelled");
    }

    // ---------------------------------------------------------------- back-off and watchdog

    private static void schedules() {
        Backoff b = new Backoff(30_000, 60_000, 120_000, 300_000);
        List<Long> got = new ArrayList<>();
        for (int i = 0; i < 6; i++) got.add(b.next());
        boolean seq = got.equals(List.of(30_000L, 60_000L, 120_000L, 300_000L, 300_000L, 300_000L));
        b.reset();
        boolean again = b.peek() == 30_000 && b.next() == 30_000 && b.peek() == 60_000;
        boolean empty;
        try { new Backoff(); empty = false; } catch (IllegalArgumentException e) { empty = true; }
        check(seq && again && empty, "auto-connect waits 30 s, 60 s, 2 min, then 5 min each time; a reset starts over at 30 s: " + got);
        Backoff n = new Backoff(NavController.BEGIN_RETRY_MS);
        check(n.next() == 2000 && n.next() == 5000 && n.next() == 15000 && n.next() == 30000 && n.next() == 30000,
                "a refused navigation BEGIN is retried after 2 s, 5 s, 15 s, then every 30 s");

        Watchdog w = new Watchdog(3);
        boolean a = !w.fail() && !w.fail() && w.failed() == 2;
        w.ok();
        boolean c = w.failed() == 0 && !w.fail() && !w.fail() && w.fail() && w.failed() == 0 && !w.fail();
        check(a && c && Dash.DEAD_AFTER_FAILED_POLLS == 3 && dev.hodegos.proto.Link.DEAD_AFTER_FAILED_FRAMES == 3,
                "the link is given up at the 3rd failure in a row (polls, frames): two then a success do nothing, and it is reported once");
    }

    // ---------------------------------------------------------------- gate

    private static void gate() {
        LinkGate g = new LinkGate();
        List<String> freed = new ArrayList<>(), owners = new ArrayList<>();
        g.setOnRelease(freed::add);
        g.setOnOwner(o -> owners.add(String.valueOf(o)));
        // a BEGIN that fails with nobody waiting: no "link is free" round
        for (int i = 0; i < 5; i++) { g.claim(LinkGate.NAVIGATION); g.release(LinkGate.NAVIGATION, false); }
        boolean quiet = freed.isEmpty();
        // the same, but a face upload was refused meanwhile: it must hear that the gate is free
        g.claim(LinkGate.NAVIGATION);
        boolean refused = !g.claim(LinkGate.FACES);
        g.release(LinkGate.NAVIGATION, false);
        boolean told = freed.size() == 1;
        // and that is not remembered for the next failed BEGIN
        g.claim(LinkGate.NAVIGATION);
        g.release(LinkGate.NAVIGATION, false);
        boolean once = freed.size() == 1;
        // a task that was open ends: always told
        g.claim(LinkGate.NAVIGATION);
        g.release(LinkGate.NAVIGATION, true);
        check(quiet && refused && told && once && freed.size() == 2 && g.owner() == null,
                "gate: a failed BEGIN frees the link without a round of queued uploads, unless one was refused meanwhile; an ended task always tells");
        owners.clear();
        g.claim(LinkGate.FACES);
        g.claim(LinkGate.FACES);
        g.claim(LinkGate.NAVIGATION);
        g.release(LinkGate.NAVIGATION);
        g.release(LinkGate.FACES);
        g.claim(LinkGate.NAVIGATION);
        g.reset();
        g.reset();
        check(owners.equals(List.of(LinkGate.FACES, "null", LinkGate.NAVIGATION, "null")),
                "gate: each change of owner is reported once, in order (the wake lock is held exactly while there is one): " + owners);
    }

    // ---------------------------------------------------------------- elements on the screen

    private static boolean onScreen(ThemeSpec s, String key) {
        ThemeSpec.Elem e = s.el(key);
        int[] half = ThemeSpec.halfExtent(key, e.size, s.unit);
        boolean x = 2 * half[0] >= ThemeSpec.SCREEN ? e.x == ThemeSpec.CENTER : e.x - half[0] >= 0 && e.x + half[0] <= ThemeSpec.SCREEN;
        boolean y = 2 * half[1] >= ThemeSpec.SCREEN ? e.y == ThemeSpec.CENTER : e.y - half[1] >= 0 && e.y + half[1] <= ThemeSpec.SCREEN;
        return x && y;
    }

    /** A PNG header (nothing more) that says width x height: all the package builder reads of a glyph. */
    private static byte[] pngHeader(int w, int h, int salt) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] sig = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R'};
        o.write(sig, 0, sig.length);
        for (int v : new int[]{w, h}) { o.write(v >>> 24); o.write(v >>> 16); o.write(v >>> 8); o.write(v); }
        o.write(8); o.write(6); o.write(0); o.write(0); o.write(0);
        o.write(salt >>> 8); o.write(salt);         // so every glyph is a different file
        return o.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static void centers(Object v, List<int[]> out) {
        if (v instanceof Map) {
            Map<String, Object> m = (Map<String, Object>) v;
            if (m.containsKey("centerX")) out.add(new int[]{Json.integer(m, "centerX", -1), Json.integer(m, "centerY", -1)});
            for (Object c : m.values()) centers(c, out);
        } else if (v instanceof List) {
            for (Object c : (List<Object>) v) centers(c, out);
        }
    }

    private static void clamping() {
        String[][] keys = {{ThemeSpec.CLOCK, ThemeSpec.DATE, ThemeSpec.WEEKDAY}, {ThemeSpec.SPEEDOMETER, ThemeSpec.UNIT, ThemeSpec.ODOMETER},
                {ThemeSpec.WEATHER, ThemeSpec.TEMP, ThemeSpec.CONDITION, ThemeSpec.PLACE, ThemeSpec.FORECAST}};
        boolean all = true, stable = true, slider = true;
        int cases = 0;
        for (String[] k : keys) {
            for (int i = 1; i < k.length; i++) {
                int[] r = ThemeSpec.sizeRange(k[i]);
                for (int size : new int[]{r[0], (r[0] + r[1]) / 2, r[1]}) {
                    for (int x = -60; x <= 540; x += 40) for (int y = -60; y <= 540; y += 40) {
                        ThemeSpec s = new ThemeSpec(k[0]);
                        ThemeSpec.Elem e = s.el(k[i]);
                        e.show = true; e.size = size; e.x = x; e.y = y;
                        s.normalize();
                        cases++;
                        if (!onScreen(s, k[i])) all = false;
                        int nx = s.el(k[i]).x, ny = s.el(k[i]).y;
                        s.normalize();
                        if (s.el(k[i]).x != nx || s.el(k[i]).y != ny) stable = false;
                        // what the editor's sliders do: clamp one axis at a time; normalize() must agree with the result
                        ThemeSpec.Elem el = s.el(k[i]);
                        el.x = s.clampAxis(k[i], true, x);
                        el.y = s.clampAxis(k[i], false, y);
                        int sx = el.x, sy = el.y;
                        s.normalize();
                        if (s.el(k[i]).x != sx || s.el(k[i]).y != sy || !onScreen(s, k[i])) slider = false;
                    }
                }
            }
        }
        check(all && stable, "every movable element, at its smallest, middle and largest size and pushed to any position, ends up whole on the 480 pixel screen ("
                + cases + " cases; normalizing twice changes nothing)");
        check(slider, "position sliders: a value the editor clamps is left unchanged by normalize() and keeps the element on the screen");

        // a wide date at the right edge moves in by its half width; a small unit label may sit close to the edge
        ThemeSpec c = new ThemeSpec(ThemeSpec.CLOCK);
        ThemeSpec.Elem d = c.el(ThemeSpec.DATE);
        d.show = true; d.size = ThemeSpec.sizeRange(ThemeSpec.DATE)[1]; d.x = 445; d.y = 240;
        c.normalize();
        int half = ThemeSpec.halfExtent(ThemeSpec.DATE, d.size, "")[0];
        check(c.el(ThemeSpec.DATE).x == Math.max(240, 480 - half) && c.el(ThemeSpec.DATE).x < 445 && ThemeSpec.fit(10, 30) == 30 && ThemeSpec.fit(470, 30) == 450
                        && ThemeSpec.fit(100, 30) == 100 && ThemeSpec.fit(0, 300) == 240,
                "a date at the right edge moves in by half its width (x 445 -> " + c.el(ThemeSpec.DATE).x + "); an element wider than the screen is centred");

        // the built-in designs keep their layout: none sits too close to the edge
        boolean builtIns = true;
        for (ThemeSpec s : FaceTests.allBuiltIns()) for (String key : s.elems.keySet()) if (ThemeSpec.movable(key) && s.el(key).show && !onScreen(s, key)) builtIns = false;
        check(builtIns, "every built-in design has all its elements on the screen");

        // the package: positions are clamped again with the real image sizes
        check(java.util.Arrays.equals(ThemePackage.pngSize(pngHeader(300, 40, 1)), new int[]{300, 40}) && ThemePackage.pngSize(new byte[24]) == null
                        && ThemePackage.pngSize(pngHeader(0, 40, 1)) == null && ThemePackage.pngSize(null) == null,
                "image sizes are read from the PNG header; anything else gives none");
        ThemePackage.Painter wide = new ThemePackage.Painter() {
            int n;
            public byte[] background(ThemeSpec s) { return SelfTest.fakeImage("bg", 9000); }
            public byte[] glyph(ThemeSpec s, String set, int index) { return pngHeader(ThemePackage.SET_CONDITION.equals(set) ? 400 : 150, 120, ++n); }
            public int[] cell(ThemeSpec s, String set) { return new int[]{90, 60}; }
        };
        ThemeSpec w = new ThemeSpec(ThemeSpec.WEATHER);
        for (String key : new String[]{ThemeSpec.TEMP, ThemeSpec.PLACE, ThemeSpec.FORECAST}) w.el(key).show = false;
        ThemeSpec.Elem ce = w.el(ThemeSpec.CONDITION);
        ce.show = true; ce.size = ThemeSpec.sizeRange(ThemeSpec.CONDITION)[0]; ce.x = 240; ce.y = 445;
        int specY = w.copy().normalize().el(ThemeSpec.CONDITION).y;        // where the design itself allows it (by its own estimate)
        List<int[]> cs = new ArrayList<>();
        centers(Json.parse(new String(ThemePackage.build(w, wide).cfg, java.nio.charset.StandardCharsets.UTF_8)), cs);
        boolean cond = specY > 420 && cs.size() == 1 && cs.get(0)[0] == 240 && cs.get(0)[1] == 420;     // 120 high: its centre at most 60 from the bottom
        ce.x = 420; ce.y = 240;
        int specX = w.copy().normalize().el(ThemeSpec.CONDITION).x;
        cs.clear();
        centers(Json.parse(new String(ThemePackage.build(w, wide).cfg, java.nio.charset.StandardCharsets.UTF_8)), cs);
        cond &= specX > 280 && cs.size() == 1 && cs.get(0)[0] == 280 && cs.get(0)[1] == 240;            // 400 wide: its centre at most 200 from the right
        w.el(ThemeSpec.CONDITION).show = false;
        w.el(ThemeSpec.TEMP).show = true;
        w.el(ThemeSpec.TEMP).x = 400;
        cs.clear();
        centers(Json.parse(new String(ThemePackage.build(w, wide).cfg, java.nio.charset.StandardCharsets.UTF_8)), cs);
        check(cond && cs.size() == 1 && cs.get(0)[0] == 240,
                "theme package: a widget's centre is moved in by half the real image size (a 400 px wide text: x " + specX + " -> 280; 120 px high: y " + specY
                        + " -> 420); three 150 px digits and the degree sign do not fit, so they are centred");
        ThemeSpec.Elem oe = new ThemeSpec.Elem(true, 440, 475, 28);
        List<Object> pos = ThemePackage.odometerPositions(oe, new int[]{40, 50});
        boolean odo = pos.size() == 6;
        for (int i = 0; i < pos.size(); i++) {
            Map<String, Object> m = Json.obj(pos.get(i));
            odo &= Json.integer(m, "x", -1) == 240 + 40 * i && Json.integer(m, "y", -1) == 430;
        }
        oe.x = 240; oe.y = 240;
        Map<String, Object> first = Json.obj(ThemePackage.odometerPositions(oe, new int[]{21, 28}).get(0));
        check(odo && Json.integer(first, "x", -1) == 240 - 63 && Json.integer(first, "y", -1) == 226,
                "theme package: the six odometer cells are moved onto the screen as a row (x 240..440, y 430 for 40x50 cells at the corner); a centred row is not moved");
    }

    // ---------------------------------------------------------------- lock-screen rule

    private static final String CHAT = "com.example.chat", SMS_APP = "com.example.sms", DIALER = "com.example.dialer";

    private static NotifyRouter.Settings settings() {
        NotifyRouter.Settings s = new NotifyRouter.Settings();
        s.calls = s.missed = s.sms = s.apps = true;
        Set<String> a = new HashSet<>();
        a.add(CHAT);
        s.allowed = a;
        s.ownPkg = "dev.hodegos";
        s.smsPkg = SMS_APP;
        s.dialerPkg = DIALER;
        return s;
    }

    private static int keys;

    private static Note note(String pkg, String title, String text, int visibility, boolean phoneHides) {
        Note n = new Note();
        n.key = "0|" + pkg + "|v" + (++keys);
        n.pkg = pkg;
        n.appName = pkg.equals(CHAT) ? "Chat" : pkg.equals(SMS_APP) ? "Messages" : pkg;
        n.title = title;
        n.text = text;
        n.importance = 3;
        n.when = 5000 + keys;
        n.visibility = visibility;
        n.lockScreenHidesPrivate = phoneHides;
        return n;
    }

    private static void visibility() {
        NotifyRouter.Settings s = settings();
        long t = 9_000_000;
        Note pub = note(CHAT, "Ann", "See you at six", NotifyRouter.VISIBILITY_PUBLIC, true);
        Note priv = note(CHAT, "Ann", "See you at six", NotifyRouter.VISIBILITY_PRIVATE, false);
        Note hidden = note(CHAT, "Ann", "See you at six", NotifyRouter.VISIBILITY_PRIVATE, true);
        Note secret = note(CHAT, "Ann", "See you at six", NotifyRouter.VISIBILITY_SECRET, false);
        check(NotifyRouter.contentRule(pub) == NotifyRouter.SHOW && NotifyRouter.contentRule(priv) == NotifyRouter.SHOW
                        && NotifyRouter.contentRule(hidden) == NotifyRouter.HIDE_CONTENT && NotifyRouter.contentRule(secret) == NotifyRouter.SKIP
                        && new Note().visibility == NotifyRouter.VISIBILITY_PRIVATE,
                "lock-screen rule: secret is skipped; private is shown, or reduced to the app name when the phone hides private content on its lock screen; public is shown");

        NotifyRouter r = new NotifyRouter();
        Out o1 = r.posted(secret, s, true, t);
        Out o2 = r.posted(hidden, s, true, t += 5000);
        String h2 = o2 == null ? "" : Hex.of(o2.command());
        check(o1 == null && o2 != null && o2.type == NotifyRouter.APP && h2.equals(Hex.of(Proto.appNotice(CHAT, "Chat", NotifyRouter.HIDDEN_TEXT)))
                        && !h2.contains(Hex.of("Ann".getBytes())) && !h2.contains(Hex.of("six".getBytes())),
                "a secret notification is not forwarded; a hidden one goes out as the app's name and \"New notification\", without sender or text");
        Out o3 = new NotifyRouter().posted(priv, s, true, t += 5000);
        check(o3 != null && Hex.of(o3.command()).contains(Hex.of("See you at six".getBytes())),
                "a private notification on a phone that shows content on its lock screen is forwarded in full (most apps never set a visibility)");
        Out o4 = new NotifyRouter().posted(note(SMS_APP, "Ben", "Running late", NotifyRouter.VISIBILITY_PRIVATE, true), s, true, t += 5000);
        String h4 = o4 == null ? "" : Hex.of(o4.command());
        check(o4 != null && o4.type == NotifyRouter.APP && !h4.contains(Hex.of("Ben".getBytes())) && !h4.contains(Hex.of("late".getBytes()))
                        && h4.contains(Hex.of(NotifyRouter.HIDDEN_TEXT.getBytes())),
                "a hidden text message goes out as an app notification without the sender or the message");
        Out o5 = new NotifyRouter().posted(note(SMS_APP, "Ben", "Running late", NotifyRouter.VISIBILITY_SECRET, false), s, true, t += 5000);
        check(o5 == null, "a secret text message is not forwarded");
    }

    // ---------------------------------------------------------------- what is never sent

    private static void neverSent() {
        boolean blocked = true, free = true;
        for (byte[] c : new byte[][]{Proto.cmd(0x0F, Proto.WRITE, null), Proto.cmd(0x10, Proto.WRITE, new byte[4]), Proto.cmd(0x11, Proto.WRITE, new byte[139]),
                Proto.cmd(0x12, Proto.WRITE, new byte[]{1}), Proto.fileOffer(7, Proto.TYPE_FILE, 0x800, 400_000, Proto.OFFER_BEGIN, null),
                Proto.fileOffer(7, Proto.TYPE_FILE, 0x900, 400_000, Proto.OFFER_BEGIN, null), Proto.fileOffer(7, Proto.TYPE_FILE, 0x800, 0, Proto.OFFER_REMOVE, null), new byte[3], null}) {
            blocked &= Proto.neverSent(c) != null;
            if (c != null && c.length >= 10) {
                try { Link.pack(List.of(Proto.read(Proto.RIDE_STATE), c)); blocked = false; } catch (java.io.IOException e) { blocked &= e.getMessage().startsWith("refused to send"); }
            }
        }
        for (byte[] c : new byte[][]{Proto.read(Proto.RIDE_STATE), Proto.read(Proto.DASH_INFO), Proto.cmd(0x11, Proto.READ, null), Proto.sms("Ann Example", "Hello"),
                Proto.fileOffer(7, Proto.TYPE_FILE, Proto.LOC_CLOCK, 50_000, Proto.OFFER_BEGIN, null), Proto.fileOffer(8, Proto.TYPE_DATA, Proto.LOC_NAVIGATION, 0, Proto.OFFER_BEGIN, null),
                Proto.fileOffer(9, Proto.TYPE_FILE, Proto.LOC_GALLERY, 60_000, Proto.OFFER_BEGIN, null), Proto.phoneState(2030, 1, 15, 9, 30, 0, 2, 2, 2, 255, 80, 0)})
            free &= Proto.neverSent(c) == null;
        check(blocked, "never sent, also on request: factory reset, firmware upgrade, a write to the factory record, the factory test, any task for the firmware or resource location");
        check(free, "everything the app uses is still sent: clock, riding status, device facts, messages, face, photo and navigation tasks");
    }

    // ---------------------------------------------------------------- navigation BEGIN back-off

    private static void navBeginBackoff() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c1 = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash dash = (Dash) c1[1];
        LinkGate g = new LinkGate();
        int[] freed = {0}, gaveBack = {0};
        g.setOnRelease(w -> freed[0]++);
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("T", 2000); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("R" + t, 1000); }
            public byte[] overallImage(NavState s) { return SelfTest.fakeImage("A", 3000); }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add("nav: " + m); } }
            public void onNavChanged() {}
            public boolean claimLink() { return g.claim(LinkGate.NAVIGATION); }
            public void releaseLink() { g.release(LinkGate.NAVIGATION); }
            public void releaseLink(boolean taskWasOpen) { if (!taskWasOpen) gaveBack[0]++; g.release(LinkGate.NAVIGATION, taskWasOpen); }
        }, rend);
        nc.minIntervalMs = 100; nc.retryMs = 100; nc.keepAliveMs = 300;
        fd.refuseNavBegin = true;
        nc.update(SelfTest.navState(400, "Juniper Lane", "Old Mill Road", null));
        boolean first = SelfTest.waitFor(3000, () -> fd.navBeginRefused == 1);
        for (int i = 0; i < 8; i++) { Thread.sleep(150); nc.update(SelfTest.navState(390 - i * 10, "Juniper Lane", "Old Mill Road", null)); }
        // 1.2 s of updates and wake-ups every 100 ms: still the one BEGIN (the next is due 2 s after the first)
        check(first && fd.navBeginRefused == 1 && gaveBack[0] == 1 && freed[0] == 0 && g.owner() == null && fd.navBegin == 0,
                "navigation: a refused BEGIN is not repeated at every update (1 BEGIN in 1.2 s of updates), and giving the link back starts no round of queued uploads");
        fd.refuseNavBegin = false;
        boolean opened = SelfTest.waitFor(4000, () -> fd.navBegin == 1 && fd.navUpdates >= 1);
        check(opened && fd.navBeginRefused == 1 && LinkGate.NAVIGATION.equals(g.owner()),
                "navigation: the next BEGIN comes about 2 s after the refused one and opens the task (" + fd.navBeginRefused + " refused, " + fd.navBegin + " opened)");
        nc.update(NavState.IDLE);
        boolean ended = SelfTest.waitFor(4000, () -> fd.navDone + fd.navCancel >= 1 && g.owner() == null);
        check(ended && freed[0] == 1, "navigation: ending the open task frees the link and tells the queue once");
        nc.shutdown(1000);
        dash.close();
    }

    // ---------------------------------------------------------------- navigation: the dash forgets an idle task

    private static void navTaskForgotten() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c1 = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash dash = (Dash) c1[1];
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("T", 2000); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("R" + t, 1000); }
            public byte[] overallImage(NavState s) { return SelfTest.fakeImage("A", 3000); }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add("nav: " + m); } }
            public void onNavChanged() {}
        }, rend);
        nc.minIntervalMs = 50; nc.retryMs = 100; nc.keepAliveMs = 150;
        fd.idleTaskDropMs = 500;        // CONTINUE every 150 ms does not keep the task
        nc.update(SelfTest.navState(400, "Juniper Lane", "Old Mill Road", null));
        boolean sent = SelfTest.waitFor(5000, () -> fd.navUpdates >= 1);
        Thread.sleep(900);              // a quiet stretch: no new picture, only CONTINUEs
        int before = fd.navUpdates;
        nc.update(SelfTest.navState(300, "Juniper Lane", "Harbor Street", null));
        boolean again = SelfTest.waitFor(8000, () -> fd.navBegin == 2 && fd.navUpdates > before
                && fd.navFiles.values().stream().anyMatch(f -> Arrays.equals(f, rend.roadImage("Harbor Street", 0, 0))));
        check(sent && again && fd.tasksDropped >= 1 && nc.tasksLost == 1 && fd.offerContinue >= 3,
                "navigation: a dash that forgets the idle task refuses the next picture; a new task is opened and the picture arrives (tasks forgotten "
                        + fd.tasksDropped + ", reopened " + nc.tasksLost + ", BEGINs " + fd.navBegin + ")");
        nc.shutdown(2000);
        dash.close();
    }

    // ---------------------------------------------------------------- navigation: EXIST for a fileId

    private static void navFileIdExists() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c1 = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c1[0];
        Dash dash = (Dash) c1[1];
        NavController.Renderer rend = new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("T", 2000); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("R" + t, 1000); }
            public byte[] overallImage(NavState s) { return SelfTest.fakeImage("A", 3000); }
        };
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add("nav: " + m); } }
            public void onNavChanged() {}
        }, rend);
        nc.minIntervalMs = 50; nc.retryMs = 100; nc.keepAliveMs = 300;
        fd.existNavIds.add(53);         // the dash claims to have fileId 53 already
        nc.update(SelfTest.navState(400, "Juniper Lane", "Old Mill Road", null));
        boolean sent = SelfTest.waitFor(5000, () -> fd.navUpdates >= 1);
        Proto.Nav n = sent ? Proto.Nav.parse(fd.navUpdateData.get(0)) : new Proto.Nav();
        boolean said;
        synchronized (log) { said = log.stream().anyMatch(l -> l.contains("answered EXIST for fileId 53")); }
        check(sent && fd.navExistAnswers == 1 && fd.navUploadIds.equals(List.of(51, 52, 54, 55)) && n.nextTurnFile == 51 && n.curRoadFile == 52
                        && n.nextRoadFile == 55 && n.overallFile == 54 && !fd.navFiles.containsKey(53)
                        && Arrays.equals(fd.navFiles.get(55), rend.roadImage("Old Mill Road", 0, 0)) && said && nc.imagesUploaded == 4,
                "navigation: EXIST for a fileId is not \"already uploaded\": it is logged and the image goes out again under a fresh id (uploads "
                        + fd.navUploadIds + ", next road now fileId " + n.nextRoadFile + ")");
        // EXIST for many ids in a row: an update gives up after three, the next wake-up goes on with fresh ids, no id is tried twice
        for (int id = 56; id <= 62; id++) fd.existNavIds.add(id);
        nc.update(SelfTest.navState(300, "Juniper Lane", "Harbor Street", null));
        boolean sent2 = SelfTest.waitFor(8000, () -> fd.navUpdates >= 2);
        Proto.Nav n2 = sent2 ? Proto.Nav.parse(fd.navUpdateData.get(fd.navUpdateData.size() - 1)) : new Proto.Nav();
        boolean gaveUp;
        synchronized (log) { gaveUp = log.stream().anyMatch(l -> l.contains("answers EXIST for every new navigation fileId")); }
        check(sent2 && fd.navExistAnswers == 8 && n2.nextRoadFile == 63 && n2.curRoadFile == 52 && gaveUp
                        && Arrays.equals(fd.navFiles.get(63), rend.roadImage("Harbor Street", 0, 0)) && fd.navUploadIds.equals(List.of(51, 52, 54, 55, 63)),
                "navigation: seven fileIds refused with EXIST one after the other: each is tried once, the image arrives under the next free id ("
                        + n2.nextRoadFile + ") and only then is the update sent");
        check(fd.problems.isEmpty(), "navigation EXIST test: no protocol problems " + fd.problems);
        nc.shutdown(2000);
        dash.close();
        fd.stop();
    }
}
