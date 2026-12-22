package dev.hodegos;

import dev.hodegos.notify.NotifyRouter;
import dev.hodegos.notify.NotifyRouter.Note;
import dev.hodegos.notify.NotifyRouter.Out;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.LinkGate;
import dev.hodegos.proto.Proto;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import dev.hodegos.weather.Weather;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Self-tests for "Show on the dash": which notifications are forwarded and as what (NotifyRouter), the
 * 10 s de-duplication, the 2 s limit, truncation, the call sequence and the exact command bytes. Made-up
 * names and texts only. Also small pure-Java helpers (ASCII place names, slider clamp,
 * experimental marks, the gate's release callback).
 */
final class NotifyTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static final String SMS_APP = "com.example.sms", CHAT = "com.example.chat", OTHER = "com.example.shop", DIALER = "com.example.dialer";

    private static NotifyRouter.Settings all() {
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

    private static Note note(String pkg, String title, String text) {
        Note n = new Note();
        n.key = "0|" + pkg + "|" + (++keys);
        n.pkg = pkg;
        n.appName = pkg.equals(CHAT) ? "Chat" : pkg;
        n.title = title;
        n.text = text;
        n.importance = 3;
        n.when = 1000 + keys;
        return n;
    }

    private static String hex(Out o) { return o == null ? "null" : Hex.of(o.command()); }

    static void run() throws Exception {
        NotifyRouter.Settings s = all();
        long t = 1_000_000;

        // ---- command bytes
        check(Hex.of(Proto.sms("Ann", "Hi")).equals("a55a14020000090000000300416e6e02004869")
                        && Hex.of(Proto.appNotice("com.x", "X", "hi")).equals("a55a150200000e000000" + "0500636f6d2e78" + "010058" + "02006869")
                        && Hex.of(Proto.callState(Proto.CALL_INCOMING, "Bo")).equals("a55a1302000005000000" + "01" + "0200426f")
                        && Hex.of(Proto.callState(Proto.CALL_MISSED, "Bo")).equals("a55a1302000005000000" + "03" + "0200426f")
                        && Hex.of(Proto.callState(Proto.CALL_STOP, null)).equals("a55a1302000003000000" + "02" + "0000"),
                "command bytes: SMS (sender, message), APP_NOTICE (appId, appName, text), CALL_STATE incoming / missed / stop with empty caller");
        check(Hex.of(Proto.sms("Zo\u00EB", "\u2603")).equals("a55a140200000b000000" + "04005a6fc3ab" + "0300e29883"), "text goes out as UTF-8, lengths count bytes");

        // ---- what is forwarded as what
        NotifyRouter r = new NotifyRouter();
        Out sms = r.posted(note(SMS_APP, "Ann Example", "See you at 5"), s, true, t);
        check(sms != null && sms.type == NotifyRouter.SMS && hex(sms).equals(Hex.of(Proto.sms("Ann Example", "See you at 5"))), "default SMS app -> SMS with sender and message");
        Out app = r.posted(note(CHAT, "Bo", "On my way"), s, true, t += 3000);
        check(app != null && app.type == NotifyRouter.APP && hex(app).equals(Hex.of(Proto.appNotice(CHAT, "Chat", "Bo: On my way"))),
                "ticked app -> APP_NOTICE with package, app name and \"title: text\"");
        check(r.posted(note(OTHER, "Sale", "50% off"), s, true, t += 3000) == null, "an app the user did not tick is not forwarded");
        check(r.posted(note("dev.hodegos", "Hodegos", "Connected to dash"), s, true, t += 3000) == null, "Hodegos' own notifications are not forwarded");
        check(r.posted(note(CHAT, "Bo", "x"), s, false, t += 3000) == null && r.dueIn(t) < 0, "nothing while the dash is not connected (and nothing is kept for later)");

        NotifyRouter.Settings off = all();
        off.sms = false; off.apps = false;
        boolean a1 = r.posted(note(SMS_APP, "Ann", "hi"), off, true, t += 3000) == null, a2 = r.posted(note(CHAT, "Bo", "hi"), off, true, t += 3000) == null;
        NotifyRouter.Settings smsOffAppTicked = all();
        smsOffAppTicked.sms = false;
        smsOffAppTicked.allowed.add(SMS_APP);
        check(a1 && a2 && r.posted(note(SMS_APP, "Ann", "hi"), smsOffAppTicked, true, t += 3000) == null,
                "switches off -> nothing; the SMS app follows the text-message switch only, also when ticked as an app");

        // ---- never forwarded
        List<String> leaked = new ArrayList<>();
        String[] kinds = {"ongoing", "foreground service", "group summary", "silent (low)", "silent (min)", "media session", "transport category", "navigation", "empty"};
        for (String k : kinds) {
            Note n = note(CHAT, "Title", "Text");
            switch (k) {
                case "ongoing": n.ongoing = true; break;
                case "foreground service": n.foregroundService = true; break;
                case "group summary": n.groupSummary = true; break;
                case "silent (low)": n.importance = 2; break;
                case "silent (min)": n.importance = 1; break;
                case "media session": n.media = true; break;
                case "transport category": n.category = "transport"; break;
                case "navigation": n.category = "navigation"; break;
                default: n.title = " \n "; n.text = "";
            }
            if (r.posted(n, s, true, t += 3000) != null || NotifyRouter.skipReason(n) == null) leaked.add(k);
        }
        Note unknownImportance = note(CHAT, "Bo", "ranking unknown");
        unknownImportance.importance = -1;
        check(leaked.isEmpty() && r.posted(unknownImportance, s, true, t += 3000) != null,
                "skipped: ongoing, foreground service, group summary, silent, media, navigation, empty " + leaked + "; unknown importance is not taken for silent");

        // ---- de-duplication
        r = new NotifyRouter();
        Note m = note(CHAT, "Bo", "first");
        boolean d1 = r.posted(m, s, true, t += 20_000) != null;
        m.text = "second"; m.when++;
        boolean d2 = r.posted(m, s, true, t + 9_999) == null;
        boolean d3 = r.posted(m, s, true, t + 10_000) != null;
        boolean d4 = r.posted(m, s, true, t + 60_000) == null;          // same title, text and time again: a re-post, not a new message
        m.text = "third"; m.when++;
        boolean d5 = r.posted(m, s, true, t + 61_000) != null && r.posted(m, s, true, t + 75_000) == null;
        r.removed(m.key, s, true, t + 76_000);
        boolean d6 = r.posted(m, s, true, t + 78_000) != null;           // dismissed and posted again: new to the user too
        check(d1 && d2 && d3 && d4 && d5 && d6, "same notification key: an update within 10 s is dropped, after 10 s it goes out; an identical re-post never; after removal it counts as new");
        t += 100_000;

        // ---- 2 s limit: extras dropped, the latest kept
        r = new NotifyRouter();
        Out o1 = r.posted(note(CHAT, "A", "1"), s, true, t);
        Out o2 = r.posted(note(CHAT, "B", "2"), s, true, t + 300);
        Out o3 = r.posted(note(CHAT, "C", "3"), s, true, t + 900);
        boolean early = r.due(true, t + 1_999) == null && r.dueIn(t + 900) == 1_100;
        Out late = r.due(true, t + 2_000);
        boolean again = r.due(true, t + 2_001) == null && r.dueIn(t + 2_001) < 0;
        Out next = r.posted(note(CHAT, "D", "4"), s, true, t + 3_000);
        check(o1 != null && o2 == null && o3 == null && early && late != null && late.c.equals("C: 3") && again && next == null
                        && r.due(true, t + 4_000) != null,
                "at most one message per 2 s: the first goes out at once, of the next two only the latest is sent when the 2 s are over, and the limit then starts again");
        r = new NotifyRouter();
        r.posted(note(CHAT, "A", "1"), s, true, t += 50_000);
        r.posted(note(CHAT, "B", "2"), s, true, t + 100);
        check(r.due(false, t + 5_000) == null && r.dueIn(t + 5_000) < 0, "a held message is dropped when the dash disconnects meanwhile");
        t += 50_000;

        // ---- truncation
        String longTitle = "T".repeat(39) + "\uD83D\uDE00\uD83D\uDE00", longText = "x".repeat(300);
        r = new NotifyRouter();
        Out cut = r.posted(note(SMS_APP, longTitle, "line one\n\tline two  " + longText), s, true, t);
        check(cut != null && cut.a.codePointCount(0, cut.a.length()) == 40 && cut.a.endsWith("\uD83D\uDE00") && cut.b.length() == 120 && cut.b.startsWith("line one line two x"),
                "sender cut to 40 characters (never through an emoji), text to 120, line breaks and tabs become one space");
        r = new NotifyRouter();
        Out cutApp = r.posted(note(CHAT, "T".repeat(60), longText), s, true, t += 5000);
        check(cutApp != null && cutApp.c.length() == 120 && cutApp.c.startsWith("T".repeat(40) + ": x") && cutApp.b.equals("Chat"), "app notification: \"title: text\" within 120 characters, title part at most 40");

        // ---- calls
        r = new NotifyRouter();
        Note ring = note(DIALER, "Cy Example", "Incoming call");
        ring.category = "call"; ring.ongoing = true; ring.callType = NotifyRouter.CALL_TYPE_INCOMING; ring.importance = 5;
        Out in = r.posted(ring, s, true, t += 5000);
        boolean repost = r.posted(ring, s, true, t + 500) == null;
        Out stop = r.removed(ring.key, s, true, t + 4000);
        check(in != null && hex(in).equals(Hex.of(Proto.callState(Proto.CALL_INCOMING, "Cy Example"))) && repost
                        && stop != null && hex(stop).equals("a55a1302000003000000020000") && r.removed(ring.key, s, true, t + 4100) == null,
                "ringing call -> INCOMING with the caller, once; when the notification goes away -> STOP with an empty caller, once");
        Note missed = note(DIALER, "Missed call", "Cy Example");
        missed.category = "missed_call";
        check(in != null && in.before() != null && Hex.of(in.before()).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, "Cy Example")))
                        && stop != null && stop.before() == null,
                "a ringing call first puts the caller in the dash's list (MISSED with the caller), then rings: the dash shows its caller screen only with a non-empty list");
        Out swallowed = r.posted(missed, s, true, t + 4200);
        NotifyRouter fresh = new NotifyRouter();
        Out mc = fresh.posted(missed, s, true, t + 4200);
        check(swallowed == null && mc != null && hex(mc).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, "Cy Example"))) && mc.before() == null
                        && fresh.posted(missed, s, true, t + 4300) == null,
                "missed-call notification -> MISSED with the caller, once (calls are not held back by the 2 s limit); "
                        + "not again when that call just rang on the dash, which already listed the caller");
        // the swallow belongs to the call that rang: another caller's missed call still goes out, and the ring's own is still left out after it
        NotifyRouter rr = new NotifyRouter();
        long u = t + 1_000_000;
        Note ringA = note(DIALER, "Cy Example", "Incoming call");
        ringA.category = "call"; ringA.ongoing = true; ringA.callType = NotifyRouter.CALL_TYPE_INCOMING; ringA.importance = 5;
        Note missedOther = note(DIALER, "Missed call", "Eve Example"), missedA = note(DIALER, "Missed call", "Cy Example");
        missedOther.category = missedA.category = "missed_call";
        boolean rangA = rr.posted(ringA, s, true, u) != null;
        Out other = rr.posted(missedOther, s, true, u + 2000);
        rr.removed(ringA.key, s, true, u + 3000);
        Out own = rr.posted(missedA, s, true, u + 3500);
        check(rangA && other != null && hex(other).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, "Eve Example"))) && own == null,
                "the missed-call notice left out after a ring is the one naming that caller: another caller's missed call in between is shown");
        // declined: the ringing notification goes away and no missed notice follows; a later missed call, even from the same number, is shown
        NotifyRouter rd = new NotifyRouter();
        Note ringD = note(DIALER, "Cy Example", "Incoming call");
        ringD.category = "call"; ringD.ongoing = true; ringD.callType = NotifyRouter.CALL_TYPE_INCOMING; ringD.importance = 5;
        Note laterSame = note(DIALER, "Missed call", "Cy Example");
        laterSame.category = "missed_call";
        rd.posted(ringD, s, true, u);
        rd.removed(ringD.key, s, true, u + 5000);
        Out later = rd.posted(laterSame, s, true, u + 5000 + NotifyRouter.RANG_ENDED_MS);
        NotifyRouter rd2 = new NotifyRouter();
        rd2.posted(ringD, s, true, u);
        rd2.removed(ringD.key, s, true, u + 5000);
        Out soon = rd2.posted(laterSame, s, true, u + 5000 + NotifyRouter.RANG_ENDED_MS - 1);
        check(later != null && soon == null && NotifyRouter.RANG_ENDED_MS == 15_000,
                "a declined call (ringing ends, no missed notice follows) does not eat a missed call that comes more than 15 s after the ringing ended");
        // reset (link gone), and a ring whose caller could not be put in the dash's list: the missed notice is shown
        NotifyRouter rs = new NotifyRouter();
        rs.posted(ringA, s, true, u);
        rs.reset(false);
        Out afterReset = rs.posted(missedA, s, true, u + 2000);
        NotifyRouter rn = new NotifyRouter();
        Out inN = rn.posted(ringA, s, true, u);
        rn.notListed(inN);
        rn.removed(ringA.key, s, true, u + 1000);
        Out afterNotListed = rn.posted(missedA, s, true, u + 2000);
        NotifyRouter rk = new NotifyRouter();
        rk.posted(ringA, s, true, u);
        rk.notListed(sms);                              // some other command failing changes nothing
        rk.removed(ringA.key, s, true, u + 1000);
        Out keptSwallow = rk.posted(missedA, s, true, u + 2000);
        check(afterReset != null && afterNotListed != null && keptSwallow == null,
                "after a link drop, or when the caller could not be put in the dash's list, the missed-call notice is shown; an unrelated failed command changes nothing");
        // content hidden: no name to compare, so the app decides; another app's missed call is still shown
        NotifyRouter rh = new NotifyRouter();
        Note ringH = note(DIALER, "Cy Example", "Incoming call");
        ringH.category = "call"; ringH.ongoing = true; ringH.callType = NotifyRouter.CALL_TYPE_INCOMING; ringH.importance = 5; ringH.lockScreenHidesPrivate = true;
        Note missedChat = note(CHAT, "Missed call", "Flo Example"), missedH = note(DIALER, "Missed call", "Cy Example");
        missedChat.category = missedH.category = "missed_call";
        missedChat.lockScreenHidesPrivate = missedH.lockScreenHidesPrivate = true;
        Out inH = rh.posted(ringH, s, true, u);
        Out chatMissed = rh.posted(missedChat, s, true, u + 1000);
        Out hiddenOwn = rh.posted(missedH, s, true, u + 1500);
        check(inH != null && Hex.of(inH.before()).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, NotifyRouter.HIDDEN_CALL)))
                        && chatMissed != null && hex(chatMissed).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, NotifyRouter.HIDDEN_MISSED))) && hiddenOwn == null,
                "hidden content: the missed notice left out is the one from the app that rang; another app's is shown (as \"Missed call\", no name)");
        check(NotifyRouter.BEFORE_TIMEOUT_MS == 1500, "the caller-to-the-list command before a ring waits 1.5 s for its answer, not 5 s");
        Note missed2 = note(DIALER, "Dee Example", "Missed call");
        missed2.channel = "phone_missed_call";
        Note ring2 = note(DIALER, "Dee Example", "");
        ring2.category = "call"; ring2.ongoing = true; ring2.channel = "phone_incoming_call";
        r = new NotifyRouter();
        Out in2 = r.posted(ring2, s, true, t += 60_000);
        ring2.channel = "phone_ongoing_call"; ring2.callType = NotifyRouter.CALL_TYPE_ONGOING;
        Out answered = r.posted(ring2, s, true, t + 3000);
        Out none = r.removed(ring2.key, s, true, t + 90_000);
        Out mc2 = r.posted(missed2, s, true, t + 95_000);
        check(in2 != null && in2.callState == Proto.CALL_INCOMING && answered != null && answered.callState == Proto.CALL_STOP && none == null
                        && hex(answered).equals("a55a1302000003000000020000") && answered.a.isEmpty()
                        && mc2 != null && mc2.a.equals("Dee Example"),
                "no call style (older phones): the incoming channel counts as ringing; answered (same notification turns into the ongoing call) -> STOP with an empty caller; "
                        + "missed call by the dialer's channel name, caller taken from the side that names the last caller");
        Note active = note(DIALER, "Cy Example", "Ongoing call");
        active.category = "call"; active.ongoing = true; active.callType = NotifyRouter.CALL_TYPE_ONGOING;
        Note outgoing = note(DIALER, "Cy Example", "Dialing");
        outgoing.category = "call"; outgoing.ongoing = true; outgoing.channel = "phone_outgoing_call"; outgoing.fullScreen = true; outgoing.actions = 2;
        Note chatCall = note(CHAT, "Bo", "Incoming voice call");
        chatCall.category = "call"; chatCall.fullScreen = true; chatCall.actions = 2;
        r = new NotifyRouter();
        boolean quiet = r.posted(active, s, true, t += 200_000) == null && r.posted(outgoing, s, true, t + 10) == null;
        Out cc = r.posted(chatCall, s, true, t + 20);
        NotifyRouter.Settings noCalls = all();
        noCalls.calls = false; noCalls.missed = false;
        NotifyRouter r2 = new NotifyRouter();
        boolean offOk = r2.posted(ring, noCalls, true, t) == null && r2.removed(ring.key, noCalls, true, t + 1) == null && r2.posted(missed, noCalls, true, t + 2) == null;
        NotifyRouter r3 = new NotifyRouter();
        boolean resetStop = r3.posted(ring, s, true, t) != null && hex(r3.reset(true)).equals("a55a1302000003000000020000") && r3.reset(true) == null;
        NotifyRouter r4 = new NotifyRouter();
        r4.posted(ring, s, true, t);
        boolean dropQuiet = r4.reset(false) == null && r4.removed(ring.key, s, true, t + 5) == null;
        check(quiet && cc != null && cc.callState == Proto.CALL_INCOMING && cc.a.equals("Bo") && offOk && resetStop && dropQuiet,
                "a call in progress or an outgoing call is never shown; a messenger's ringing call counts as a call; switches off -> nothing; "
                        + "listener gone while ringing -> STOP; link gone -> forgotten without a command");
        check(in.describe().equals("incoming call") && stop.describe().equals("call ended") && mc.describe().equals("missed call") && sms.describe().equals("text message")
                && !app.describe().contains(CHAT) && !app.describe().contains("Bo"), "log lines name the kind only, never the app, sender or text");

        // ---- helpers
        check(Weather.ascii("Z\u00FCrich").equals("Zurich") && Weather.ascii("S\u00E3o Paulo").equals("Sao Paulo") && Weather.ascii("Stra\u00DFburg \u00D8rsted").equals("Strassburg Orsted")
                        && Weather.ascii("\u0141\u00F3d\u017A").equals("Lodz") && Weather.ascii("\u6771\u4EAC").isEmpty() && Weather.placeForDash("Krak\u00F3w\n").equals("Krakow")
                        && Weather.placeForDash("Llanfairpwllgwyngyllgogerychwyrndrobwllllantysiliogogogoch").length() == 31,
                "place names are folded to plain ASCII for the dash (accents dropped, sharp s and slashed letters spelled out, other scripts left out)");
        check(ThemeSpec.clampAxis(240, 240) == 240 && ThemeSpec.clampAxis(999, 240) == 445 && ThemeSpec.clampAxis(0, 240) == 35 && ThemeSpec.clampAxis(999, 445) == 240,
                "position sliders: a centre stays inside the radius of " + ThemeSpec.MAX_RADIUS + " (the element's own size: see RobustTests)");
        ThemeSpec wf = Designs.make(ThemeSpec.WEATHER, "midnight", Designs.ACCENTS[0]);
        boolean plain = Designs.experimental(wf) == null && Designs.experimental(Designs.make(ThemeSpec.CLOCK, "midnight", Designs.ACCENTS[0])) == null
                && Designs.experimental(Designs.make(ThemeSpec.SPEEDOMETER, "dusk", Designs.ACCENTS[0])) == null;
        wf.el(ThemeSpec.PLACE).show = true; wf.el(ThemeSpec.FORECAST).show = true;
        String an = Designs.experimental(Designs.make(ThemeSpec.CLOCK, "analog", Designs.ACCENTS[0])), bar = Designs.experimental(Designs.make(ThemeSpec.SPEEDOMETER, "neon", Designs.ACCENTS[0]));
        check(plain && an != null && an.startsWith("Experimental: the clock hands are ") && bar != null && bar.contains("this speed bar style is ")
                        && String.valueOf(Designs.experimental(wf)).contains("the place name and the forecast row are "),
                "designs name their experimental dash-drawn parts (hands, place name, forecast row, bar styles other than the standard one); plain ones have none");
        String keep = ThemeSpec.defaultUnit;
        ThemeSpec.defaultUnit = "mph";
        boolean mph = Designs.make(ThemeSpec.SPEEDOMETER, "midnight", Designs.ACCENTS[0]).unit.equals("mph") && Designs.blank(ThemeSpec.SPEEDOMETER).unit.equals("mph")
                && ThemeSpec.fromJson(new ThemeSpec(ThemeSpec.SPEEDOMETER).toJson().replace("\"unit\":\"mph\"", "\"unit\":\"km/h\"")).unit.equals("km/h");
        ThemeSpec.defaultUnit = keep;
        check(mph && new ThemeSpec(ThemeSpec.SPEEDOMETER).unit.equals("km/h"), "new speedometer designs take the dash's unit (mph when the dash is set to miles); a saved design keeps its own");
        LinkGate g = new LinkGate();
        List<String> freed = new ArrayList<>();
        g.setOnRelease(freed::add);
        g.claim(LinkGate.NAVIGATION);
        g.release(LinkGate.FACES);
        g.release(LinkGate.NAVIGATION);
        g.release(LinkGate.NAVIGATION);
        g.claim(LinkGate.FACES);
        g.reset();
        check(freed.size() == 1 && freed.get(0).equals(LinkGate.NAVIGATION) && g.owner() == null,
                "the gate reports each real release once with the former owner (queued faces are sent then); not a release by a non-owner, not a link reset");
    }
}
