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

    private static Note ringNote(String caller) {
        Note n = note(DIALER, caller, "Incoming call");
        n.category = "call"; n.ongoing = true; n.callType = NotifyRouter.CALL_TYPE_INCOMING; n.importance = 5;
        return n;
    }

    /** The content rule for a notification its app gave this visibility, on a phone with these settings. */
    private static int lock(int visibility, int sdk, int override, int channel, boolean otherProfile, boolean hides, boolean none) {
        Note n = note(CHAT, "Bo", "hi");
        n.visibility = visibility;
        NotifyRouter.lockScreen(n, sdk, override, channel, otherProfile, hides, none);
        return NotifyRouter.contentRule(n);
    }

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
        boolean d2 = r.posted(m, s, true, t + 9_900) == null && r.dueIn(t + 9_900) == 100 && r.due(true, t + 9_999) == null;
        Out second = r.due(true, t + 10_000);
        boolean d3 = second != null && second.c.equals("Bo: second") && r.dueIn(t + 10_001) == -1;
        boolean d4 = r.posted(m, s, true, t + 60_000) == null;          // same title, text and time again: a re-post, not a new message
        m.text = "third"; m.when++;
        boolean d5 = r.posted(m, s, true, t + 61_000) != null && r.posted(m, s, true, t + 75_000) == null;
        r.removed(m.key, s, true, t + 76_000);
        boolean d6 = r.posted(m, s, true, t + 78_000) != null;           // dismissed and posted again: new to the user too
        check(d1 && d2 && d3 && d4 && d5 && d6, "same notification key: a new text within 10 s goes out when they are over; an identical re-post never; after removal it counts as new");
        t += 100_000;

        chats(s);
        callChanges(s);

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
        // no ring before it: the side that is not just "Missed call" names the caller, whichever app and order
        String[][] quietMissed = {{"Ann Example", "Missed voice call", "Ann Example"}, {"Missed call", "Ann Example", "Ann Example"},
                {"Ann Example", "2 missed calls", "Ann Example"}, {"Chat", "Missed call from Ann Example", "Missed call from Ann Example"},
                {"Missed call", "Missed call", "Missed call"}, {"", "Missed call", "Missed call"}, {"Ann Example", "", "Ann Example"}};
        StringBuilder wrong = new StringBuilder();
        for (String[] q : quietMissed) for (String pkg : new String[]{CHAT, DIALER}) {
            Note qm = note(pkg, q[0], q[1]);
            qm.category = "missed_call";
            Out qo = new NotifyRouter().posted(qm, s, true, t);
            if (qo == null || qo.callState != Proto.CALL_MISSED || !qo.a.equals(q[2])) wrong.append(q[0]).append(" / ").append(q[1]).append("; ");
        }
        check(wrong.length() == 0, "a missed call that did not ring here is listed with its caller, name first or \"Missed call\" first " + wrong);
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

        // ---- missed calls: group summary and several notices for one call
        NotifyRouter ms = new NotifyRouter();
        Note sum = note(DIALER, "Missed call", "Ann Example"), child = note(DIALER, "Missed call", "Ann Example"), many = note(DIALER, "Missed calls", "3 missed calls");
        sum.channel = child.channel = many.channel = "phone_missed_call";
        sum.groupSummary = many.groupSummary = true;
        Out sumOut = ms.posted(sum, s, true, u), childOut = ms.posted(child, s, true, u + 50), manyOut = ms.posted(many, s, true, u + 100);
        check(sumOut == null && childOut != null && childOut.a.equals("Ann Example") && manyOut == null,
                "a missed call with a group summary beside it is listed once; \"3 missed calls\" never goes out as a caller");
        NotifyRouter mt = new NotifyRouter();
        Note ringAnn = ringNote("Ann Example"), again2 = note(DIALER, "Missed call", "Ann Example"), bo = note(DIALER, "Missed call", "Bo Example");
        again2.channel = bo.channel = "phone_missed_call";
        mt.posted(ringAnn, s, true, u);
        mt.removed(ringAnn.key, s, true, u + 5000);
        boolean bothOut = mt.posted(child, s, true, u + 5500) == null && mt.posted(again2, s, true, u + 5600) == null;
        check(bothOut && mt.posted(bo, s, true, u + 5700) != null, "a second notice for the call that rang on the dash is left out too, another caller's is not");

        // hidden content, or a ring without a name: one notice is left out, a second one may be another call's
        for (boolean hidden : new boolean[] {true, false}) {
            NotifyRouter hr = new NotifyRouter();
            Note ringH1 = ringNote(hidden ? "Ann Example" : ""), annH = note(DIALER, "Missed call", "Ann Example"), bobH = note(DIALER, "Missed call", "Bob Example");
            if (!hidden) ringH1.text = "";
            annH.channel = bobH.channel = "phone_missed_call";
            ringH1.lockScreenHidesPrivate = annH.lockScreenHidesPrivate = bobH.lockScreenHidesPrivate = hidden;
            Out rang = hr.posted(ringH1, s, true, u);
            hr.removed(ringH1.key, s, true, u + 5000);
            Out annOut = hr.posted(annH, s, true, u + 5500);
            annH.when++;                                          // the same notification, updated
            Out annAgain = hr.posted(annH, s, true, u + 5600), bobOut = hr.posted(bobH, s, true, u + 8000);
            check(rang != null && annOut == null && annAgain == null && bobOut != null && bobOut.callState == Proto.CALL_MISSED && bobOut.a.equals(hidden ? NotifyRouter.HIDDEN_MISSED : "Bob Example"),
                    (hidden ? "hidden content" : "a ring without a caller") + ": the missed notice of the call that rang is left out, that of a second call which never rang on the dash is shown");
        }

        // ---- the caller's name comes after the first ring notice
        NotifyRouter nm = new NotifyRouter();
        Note ringNo = ringNote("555 0100");
        Out no1 = nm.posted(ringNo, s, true, u);
        ringNo.title = "Ann Example";
        Out no2 = nm.posted(ringNo, s, true, u + 800);
        nm.removed(ringNo.key, s, true, u + 9000);
        Note byName = note(DIALER, "Missed call", "Ann Example"), byNumber = note(DIALER, "Missed call", "555 0100"), eve = note(DIALER, "Missed call", "Eve Example");
        byName.category = byNumber.category = eve.category = "missed_call";
        check(no1 != null && no1.a.equals("555 0100") && no2 == null && nm.posted(byName, s, true, u + 9500) == null && nm.posted(byNumber, s, true, u + 9600) == null
                        && nm.posted(eve, s, true, u + 9700) != null,
                "a ringing call whose name replaces the number: its missed notice is left out under either, another caller's is shown");

        check(NotifyRouter.justPosted(t, t) && NotifyRouter.justPosted(t - 4999, t) && !NotifyRouter.justPosted(t - 5000, t) && !NotifyRouter.justPosted(t + 60_000, t),
                "a message that comes while Android connects the listener is not noted as old: its own event shows it");

        // ---- old messages posted again
        NotifyRouter old = new NotifyRouter();
        Note unread = note(CHAT, "Ann", "two hours old"), oldMissed = note(DIALER, "Missed call", "Ann Example");
        oldMissed.category = "missed_call";
        boolean off1 = old.posted(unread, s, false, u) == null && old.posted(oldMissed, s, false, u) == null;
        long v = u + 7_200_000;
        boolean off2 = old.posted(unread, s, true, v) == null && old.posted(oldMissed, s, true, v) == null;
        Out fresh1 = old.posted(note(CHAT, "Bo", "new"), s, true, v + 10);
        old.reset(false);
        boolean off3 = old.posted(unread, s, true, v + 5000) == null;
        check(off1 && off2 && fresh1 != null && fresh1.c.equals("Bo: new") && off3,
                "a message or missed call that came while the dash was away is not shown as new when its app posts it again, nor is one after a link drop");
        NotifyRouter soonNew = new NotifyRouter();
        Note chat1 = note(CHAT, "Ann", "one");
        soonNew.posted(chat1, s, false, v);
        chat1.text = "two"; chat1.when++;
        Out two = soonNew.posted(chat1, s, true, v + 1000);
        soonNew.reset(false);
        chat1.text = "three"; chat1.when++;
        Out three = soonNew.posted(chat1, s, true, v + 4000);
        soonNew.removed(chat1.key, s, true, v + 5000);
        check(two != null && two.c.equals("Ann: two") && three != null && soonNew.posted(chat1, s, true, v + 8000) != null,
                "a new text in the same notification goes out right after connecting: the 10 s rule counts only what was sent on this link");

        // ---- the time goes back
        NotifyRouter back = new NotifyRouter();
        Note talk = note(CHAT, "Ann", "one");
        back.posted(talk, s, true, v);
        long w = v - 3_000_000;
        Out afterStep = back.posted(note(SMS_APP, "Bo", "after the step back"), s, true, w);
        talk.text = "two"; talk.when++;
        Out same = back.posted(talk, s, true, w + 2000);
        check(afterStep != null && same != null && same.c.equals("Ann: two") && back.dueIn(w + 2000) == -1,
                "a time before the last message (the clock was set back) neither holds the next message nor takes a new text for a repeat");
        Set<String> picked = new HashSet<>(List.of(SMS_APP));
        check(NotifyRouter.appsChosen(picked, SMS_APP) == 0 && NotifyRouter.appsChosen(picked, "") == 1 && NotifyRouter.appsChosen(picked, CHAT) == 1
                        && NotifyRouter.appsChosen(new HashSet<>(List.of(SMS_APP, CHAT)), SMS_APP) == 1 && NotifyRouter.appsChosen(new HashSet<>(), SMS_APP) == 0,
                "\"Choose apps\": the SMS app is not counted, its messages have their own switch");

        // ---- lock screen
        final int NO = NotifyRouter.VISIBILITY_NO_OVERRIDE, PRIV = NotifyRouter.VISIBILITY_PRIVATE, SECRET = NotifyRouter.VISIBILITY_SECRET, PUB = NotifyRouter.VISIBILITY_PUBLIC;
        check(lock(PRIV, 34, NO, NO, false, false, false) == NotifyRouter.SHOW && lock(PRIV, 34, PRIV, NO, false, true, false) == NotifyRouter.HIDE_CONTENT
                        && lock(PRIV, 34, SECRET, SECRET, false, false, false) == NotifyRouter.SKIP && lock(SECRET, 34, NO, NO, false, false, false) == NotifyRouter.SKIP
                        && lock(PRIV, 30, PRIV, PRIV, false, false, false) == NotifyRouter.HIDE_CONTENT && lock(PUB, 34, NO, NO, false, true, false) == NotifyRouter.SHOW,
                "lock screen: shown, content hidden by the phone or for the channel, secret by the channel or the app");
        check(lock(PRIV, 34, SECRET, NO, false, true, true) == NotifyRouter.HIDE_CONTENT && lock(PUB, 34, SECRET, NO, false, true, true) == NotifyRouter.HIDE_CONTENT
                        && lock(PRIV, 30, NO, NO, false, true, true) == NotifyRouter.HIDE_CONTENT && lock(PUB, 30, NO, NO, false, true, true) == NotifyRouter.HIDE_CONTENT
                        && lock(PRIV, 34, SECRET, SECRET, false, true, true) == NotifyRouter.SKIP && lock(SECRET, 34, SECRET, NO, false, true, true) == NotifyRouter.SKIP,
                "no notifications on the lock screen at all: the app's name only, on every Android version; a secret channel or app stays secret");
        check(lock(PRIV, 30, NO, NO, true, false, false) == NotifyRouter.HIDE_CONTENT && lock(PRIV, 34, NO, NO, true, false, false) == NotifyRouter.SHOW
                        && lock(PRIV, 34, SECRET, NO, true, false, false) == NotifyRouter.SKIP && lock(PRIV, 34, SECRET, NO, true, true, true) == NotifyRouter.SKIP,
                "work profile: before Android 12 its own setting cannot be read, so the app's name only; from 12 on the system's answer counts");

        check(dev.hodegos.proto.Policy.listenerSilent(false, true, 20_000) && !dev.hodegos.proto.Policy.listenerSilent(false, true, 19_999)
                        && !dev.hodegos.proto.Policy.listenerSilent(true, true, 60_000) && !dev.hodegos.proto.Policy.listenerSilent(false, false, 60_000),
                "notification access allowed but not connected by Android for 20 s: the user is told; not when it is connected or not allowed");

        // a company's policy, as Android 12 on (SECRET for every notification when none are shown) and before
        boolean policy = true;
        for (int sdk : new int[] {30, 34}) {
            for (int disabled : new int[] {NotifyRouter.POLICY_NO_NOTIFICATIONS, NotifyRouter.POLICY_NO_CONTENT, 0x7fffffff}) {
                boolean noneShown = (disabled & NotifyRouter.POLICY_NO_NOTIFICATIONS) != 0;
                policy &= lock(PRIV, sdk, sdk >= 31 && noneShown ? SECRET : NO, NO, false, NotifyRouter.policyHidesContent(disabled), NotifyRouter.policyShowsNone(disabled)) == NotifyRouter.HIDE_CONTENT;
            }
            policy &= lock(PRIV, sdk, NO, NO, false, NotifyRouter.policyHidesContent(2), NotifyRouter.policyShowsNone(2)) == NotifyRouter.SHOW;
        }
        check(policy && NotifyRouter.POLICY_NO_NOTIFICATIONS == 4 && NotifyRouter.POLICY_NO_CONTENT == 8,
                "a company's lock screen policy (no notifications, or no content): the app's name only, on every Android version; its other rules change nothing");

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

    /** The texts one chat, or several, get to the dash. */
    private static void chats(NotifyRouter.Settings s) {
        long t = 5_000_000;
        NotifyRouter r = new NotifyRouter();
        Note ann = note(CHAT, "Ann", "at the station"), bo = note(CHAT, "Bo", "hello"), cy = note(CHAT, "Cy", "hi");
        boolean first = r.posted(ann, s, true, t) != null;
        for (int i = 1; i <= 4; i++) { ann.text = "text " + i; ann.when++; first &= r.posted(ann, s, true, t + i * 1000) == null; }
        ann.text = "no, at the harbour"; ann.when++;
        first &= r.posted(ann, s, true, t + 5000) == null && r.posted(ann, s, true, t + 6000) == null;
        boolean other = r.posted(bo, s, true, t + 9000) != null;        // another chat need not wait, and the 2 s count for both
        boolean wait = r.dueIn(t + 9000) == 2000 && r.due(true, t + 10_999) == null;
        Out last = r.due(true, t + 11_000);
        check(first && other && wait && last != null && last.c.equals("Ann: no, at the harbour") && r.dueIn(t + 11_000) == -1,
                "quick texts in one chat: the first goes out at once, of the others the latest when 10 s are over, also when another chat writes meanwhile");

        r = new NotifyRouter();
        ann.text = "one"; ann.when++;
        r.posted(ann, s, true, t);
        ann.when++;
        boolean same = r.posted(ann, s, true, t + 1000) == null && r.dueIn(t + 1000) == -1;
        ann.text = "two"; ann.when++;
        r.posted(ann, s, true, t + 2000);
        ann.text = "one"; ann.when++;
        same &= r.posted(ann, s, true, t + 3000) == null && r.dueIn(t + 3000) == -1;
        ann.text = "two"; ann.when++;
        r.posted(ann, s, true, t + 4000);
        r.removed(ann.key, s, true, t + 5000);
        check(same && r.dueIn(t + 5000) == -1, "an update that looks the same on the dash is not sent, nor one the user has dismissed on the phone meanwhile");
        r.posted(ann, s, true, t + 20_000);
        ann.text = "three"; ann.when++;
        r.posted(ann, s, true, t + 21_000);
        check(r.due(false, t + 31_000) == null && r.dueIn(t + 31_000) == -1, "a waiting text is dropped when the dash disconnects");

        r = new NotifyRouter();
        r.posted(bo, s, true, t);
        ann.text = "four"; ann.when++;
        r.posted(ann, s, true, t + 300);
        ann.text = "five"; ann.when++;
        r.posted(ann, s, true, t + 600);
        Out five = r.due(true, t + 2000);
        r.posted(note(CHAT, "Dee", "x"), s, true, t + 12_000);
        ann.text = "six"; ann.when++;
        r.posted(ann, s, true, t + 12_100);
        r.posted(cy, s, true, t + 12_200);                            // takes the place of Ann's, whose older text is on the dash
        Out c = r.due(true, t + 14_000), six = r.due(true, t + 22_100);
        check(five != null && five.c.equals("Ann: five") && c != null && c.c.equals("Cy: hi") && six != null && six.c.equals("Ann: six"),
                "a text held for 2 s gives way to a newer one of its chat; pushed out by another chat it still comes, as the dash shows an older one");

        r = new NotifyRouter();
        r.posted(bo, s, true, t);
        r.posted(cy, s, true, t + 300);
        r.removed(bo.key, s, true, t + 400);
        boolean kept = r.dueIn(t + 400) == 1600;
        r.removed(cy.key, s, true, t + 500);
        check(kept && r.dueIn(t + 500) == -1 && r.due(true, t + 2000) == null, "a text held for 2 s is not sent when the user has dismissed it on the phone meanwhile");

        Note group = note(CHAT, "Sunday morning riders and coffee club (3 messages): Ann", "On my way");
        group.group = "Sunday morning riders and coffee club";
        Out g = new NotifyRouter().posted(group, s, true, t);
        Note shortName = note(CHAT, "Riders: Ann", "Hi"), longSender = note(SMS_APP, "Riders: " + "A".repeat(60), "Hi"), both = note(SMS_APP, "R".repeat(60) + ": " + "A".repeat(60), "Hi");
        shortName.group = longSender.group = "Riders";
        both.group = "R".repeat(60);
        Out g2 = new NotifyRouter().posted(shortName, s, true, t), g3 = new NotifyRouter().posted(longSender, s, true, t), g4 = new NotifyRouter().posted(both, s, true, t);
        check(g.c.equals("Sunday morning riders and coffee cl: Ann: On my way") && g2.c.equals("Riders: Ann: Hi")
                        && g3.a.equals("Riders: " + "A".repeat(32)) && g4.a.equals("R".repeat(18) + ": " + "A".repeat(20)),
                "a group chat with a long name: the name is cut, the sender stays (\"" + g.c + "\")");

        long[] times = {100, 200, 300};
        check(NotifyRouter.messageTime(times, new boolean[] {true, true, false}, 999) == 200 && NotifyRouter.messageTime(times, new boolean[] {true, true, true}, 999) == 300
                        && NotifyRouter.messageTime(times, new boolean[3], 999) == 999 && NotifyRouter.messageTime(new long[] {0}, new boolean[] {true}, 999) == 999
                        && NotifyRouter.messageTime(new long[0], new boolean[0], 999) == 999,
                "a chat's time is that of the last message somebody else wrote: the user's own answer does not make the message before it new");
    }

    private static boolean stop(Out o) { return o != null && o.callState == Proto.CALL_STOP; }

    /** Ringing notifications that change into something else, a second call, two apps ringing at once. */
    private static void callChanges(NotifyRouter.Settings s) {
        long t = 6_000_000;
        boolean stops = true;
        for (int i = 0; i < 3; i++) {
            NotifyRouter r = new NotifyRouter();
            Note n = ringNote("Ann Example");
            r.posted(n, s, true, t);
            n.callType = NotifyRouter.CALL_TYPE_UNKNOWN;
            if (i == 0) n.category = "";
            if (i == 1) n.visibility = NotifyRouter.VISIBILITY_SECRET;
            if (i == 2) { n.category = "missed_call"; n.title = "Missed call"; n.text = "Ann Example"; n.ongoing = false; }
            stops &= stop(r.posted(n, s, true, t + 4000)) && r.posted(n, s, true, t + 60_000) == null && r.removed(n.key, s, true, t + 70_000) == null;
        }
        check(stops, "the ringing notification loses its call category, becomes secret or the missed call's notice: STOP, once, and that notice is not listed again");

        // the same, but the dash has not listed the ring's caller, or the ring is too long ago
        boolean shown = true;
        for (int i = 0; i < 3; i++) {
            NotifyRouter r = new NotifyRouter();
            Note n = ringNote("Ann Example"), text = note(CHAT, "Bo", "hello");
            Out in = r.posted(n, s, true, t);
            if (i != 1) r.notListed(in);
            long u = t + (i == 1 ? NotifyRouter.RANG_MS : 4000);
            r.posted(text, s, true, u - 100);                       // the missed call does not wait for the 2 s of a message
            n.callType = NotifyRouter.CALL_TYPE_UNKNOWN; n.category = "missed_call"; n.title = "Missed call"; n.text = "Ann Example"; n.ongoing = false;
            shown &= stop(r.posted(n, s, true, u));
            text.key = "another chat"; text.text = "hi";
            shown &= r.posted(text, s, true, u + 5) == null && r.dueIn(u + 5) == 0;     // nor gives way to one
            Out m = r.due(i != 2, u + 20);
            shown &= i == 2 ? m == null && r.dueIn(u + 20) == -1
                    : m != null && hex(m).equals(Hex.of(Proto.callState(Proto.CALL_MISSED, "Ann Example"))) && r.dueIn(u + 20) > 0;
            shown &= r.posted(n, s, true, u + 60_000) == null;
        }
        check(shown, "... but when the ring did not list its caller, the missed call follows the STOP at once, and only once; not when the dash is gone");

        NotifyRouter w = new NotifyRouter();
        Note line = ringNote("Bob Example"), missed = note(DIALER, "Missed call", "Bob Example");
        missed.category = "missed_call";
        w.posted(line, s, true, t);
        line.title = "Ann Example"; line.callType = NotifyRouter.CALL_TYPE_ONGOING;
        check(stop(w.posted(line, s, true, t + 5000)) && w.posted(missed, s, true, t + 6000) == null,
                "a second call that is missed during a call, in the same notification: the ring listed its caller, the notice does not again");

        NotifyRouter y = new NotifyRouter();
        Note style = ringNote("Ann Example"), full = note(CHAT, "Bo", "Incoming");
        style.category = ""; style.foregroundService = true;
        full.callType = NotifyRouter.CALL_TYPE_INCOMING; full.fullScreen = true;
        Out in = y.posted(style, s, true, t);
        style.callType = NotifyRouter.CALL_TYPE_ONGOING;
        boolean ended = stop(y.posted(style, s, true, t + 3000));
        Out in2 = y.posted(full, s, true, t + 9000);
        full.callType = NotifyRouter.CALL_TYPE_ONGOING;
        check(in != null && in.callState == Proto.CALL_INCOMING && ended && in2 != null && in2.type == NotifyRouter.CALL && stop(y.posted(full, s, true, t + 12_000))
                        && NotifyRouter.skipReason(full) != null,
                "a call by Android's call style without the call category rings on the dash like any other, and is never sent as a message");

        NotifyRouter two = new NotifyRouter();
        Note a = ringNote("Ann Example"), b = ringNote("Bob Example");
        boolean rang = two.posted(a, s, true, t) != null && two.posted(b, s, true, t + 1000) != null;
        boolean quiet = two.posted(a, s, true, t + 2000) == null && two.posted(b, s, true, t + 3000) == null && two.removed(b.key, s, true, t + 4000) == null;
        check(rang && quiet && stop(two.removed(a.key, s, true, t + 5000)), "two calls ringing at once: each rings once, STOP when the last one ends");
    }
}
