package dev.hodegos.notify;

import dev.hodegos.proto.Proto;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Decides which phone notifications reach the dash and as what: a text message (SMS 0x14), an app
 * notification (APP_NOTICE 0x15) or a call state (CALL_STATE 0x13). Plain Java with no Android
 * types, so tools/selftest.sh covers every rule. Keeps only what the rules need while the app runs
 * (notification keys with a time, a hash of the last text, the last caller); nothing is stored.
 *
 * Rules:
 * - nothing while the dash is not connected, and nothing from Hodegos itself;
 * - calls: a ringing call notification (category "call") gives INCOMING with the caller (switch "calls");
 *   when it goes away or stops ringing, STOP with an empty caller (a name there gets INVALID_DATA from the
 *   dash); a missed-call notification gives MISSED (switch "missed"), except the one for the call that just
 *   rang on the dash: ringing already put that caller in the dash's list ({@link Out#before});
 * - never forwarded: ongoing and foreground-service notifications, group summaries, silent ones
 *   (importance low or min), media players, navigation, and those with neither title nor text;
 * - the default SMS app goes out as SMS (switch "sms"); other apps as APP_NOTICE when the "apps"
 *   switch is on and the user ticked the app;
 * - an update of a notification that was forwarded less than 10 s ago is dropped, and so is a re-post with
 *   the same title, text and time;
 * - at most one message every 2 s: of those arriving in between, only the latest is kept and sent when the
 *   2 s are over. Call states are not held back (a STOP must not be lost), and do not count for the limit;
 * - what the phone would not show on its lock screen is not shown on the dash either ({@link #contentRule}):
 *   a secret notification is skipped; one whose content the lock screen hides goes out as the app's name and
 *   "New notification" (a call as "Incoming call" / "Missed call"), without sender or text;
 * - title (sender, caller, app name) cut to 40 characters, text to 120. Sent as UTF-8 as is: which
 *   characters the dash can draw is not known.
 */
public final class NotifyRouter {
    public static final long DEDUPE_MS = 10_000, RATE_MS = 2_000;
    /**
     * The missed-call notification of a call that rang on the dash is left out when it comes within RANG_MS of
     * the ring's start and, once the ringing has ended, within RANG_ENDED_MS of that end (the phone posts it
     * within a second or two; a call the user declined posts none, and must not eat a later caller's notice).
     */
    public static final long RANG_MS = 120_000, RANG_ENDED_MS = 15_000;
    /** How long the dash gets to answer {@link Out#before}: short, the ring itself waits behind it. */
    public static final long BEFORE_TIMEOUT_MS = 1500;
    public static final int TITLE_MAX = 40, TEXT_MAX = 120;
    public static final String CATEGORY_CALL = "call", CATEGORY_MISSED_CALL = "missed_call", CATEGORY_NAVIGATION = "navigation",
            CATEGORY_TRANSPORT = "transport";
    /** Android's IMPORTANCE_LOW: shown without sound. That and below is "silent". */
    public static final int IMPORTANCE_LOW = 2;
    /** Notification.CallStyle call types (extra "android.callType"). */
    public static final int CALL_TYPE_UNKNOWN = -1, CALL_TYPE_INCOMING = 1, CALL_TYPE_ONGOING = 2, CALL_TYPE_SCREENING = 3;

    /** Android's Notification.VISIBILITY_* values. */
    public static final int VISIBILITY_PUBLIC = 1, VISIBILITY_PRIVATE = 0, VISIBILITY_SECRET = -1;
    /** Results of {@link #contentRule}. */
    public static final int SHOW = 0, HIDE_CONTENT = 1, SKIP = 2;
    public static final String HIDDEN_TEXT = "New notification", HIDDEN_CALL = "Incoming call", HIDDEN_MISSED = "Missed call";

    /** What the rules need to know about one notification. */
    public static final class Note {
        public String key = "", pkg = "", appName = "", category = "", channel = "", title = "", text = "";
        public boolean ongoing, foregroundService, groupSummary, media, fullScreen;
        /** Importance from the system's ranking; -1 when unknown (then it is not treated as silent). */
        public int importance = -1;
        public int callType = CALL_TYPE_UNKNOWN, actions;
        /** The notification's own timestamp. */
        public long when;
        /**
         * Lock-screen visibility as it applies to this notification: the app's own (PRIVATE unless the app said
         * otherwise) or, when the user set one for the app or channel, that.
         */
        public int visibility = VISIBILITY_PRIVATE;
        /**
         * The phone hides the content of private notifications on its lock screen (the user chose "hide
         * sensitive content", for everything or for this app's channel).
         */
        public boolean lockScreenHidesPrivate;
    }

    /**
     * How much of a notification may be shown on the dash, which anybody near the scooter can read like a
     * lock screen: SKIP for a secret one, HIDE_CONTENT (app name only) for a private one when the phone hides
     * private content on its lock screen, SHOW otherwise. A public one is always shown.
     * (Nearly every app leaves its notifications "private", so hiding all of those would hide every message;
     * the phone's own lock-screen setting is what says whether the user wants their content kept out of sight.)
     */
    public static int contentRule(Note n) {
        if (n.visibility <= VISIBILITY_SECRET) return SKIP;
        if (n.visibility == VISIBILITY_PRIVATE && n.lockScreenHidesPrivate) return HIDE_CONTENT;
        return SHOW;
    }

    /** The user's switches and what the phone says about its default apps. */
    public static final class Settings {
        /** calls = show a ringing call; missed = show a missed call. */
        public boolean calls, missed, sms, apps;
        /** Packages the user ticked in "Choose apps". */
        public Set<String> allowed = java.util.Collections.emptySet();
        public String ownPkg = "", smsPkg = "", dialerPkg = "";
    }

    public static final int SMS = 1, APP = 2, CALL = 3;

    /** One command for the dash. */
    public static final class Out {
        public final int type, callState;
        /** SMS: sender, message. APP: app id, app name, text. CALL: caller ("" for STOP). */
        public final String a, b, c;

        Out(int type, int callState, String a, String b, String c) { this.type = type; this.callState = callState; this.a = a; this.b = b; this.c = c; }

        /**
         * A command to send just before {@link #command}, or null. A ringing call has one: the dash shows its
         * caller screen only while its notification list has an entry, and "No Notifications" when the list is
         * empty. So the caller is put in the list first.
         */
        public byte[] before() {
            return type == CALL && callState == Proto.CALL_INCOMING ? Proto.callState(Proto.CALL_MISSED, a) : null;
        }

        public byte[] command() {
            switch (type) {
                case SMS: return Proto.sms(a, b);
                case APP: return Proto.appNotice(a, b, c);
                default: return Proto.callState(callState, callState == Proto.CALL_STOP ? null : a);
            }
        }

        /** For the log: what kind, never the content. */
        public String describe() {
            switch (type) {
                case SMS: return "text message";
                case APP: return "app notification";
                default: return callState == Proto.CALL_INCOMING ? "incoming call" : callState == Proto.CALL_STOP ? "call ended" : "missed call";
            }
        }
    }

    private static final class Seen {
        long at;
        int signature;
    }

    private final Map<String, Seen> seen = new HashMap<>();
    private String ringingKey, lastCaller = "";
    private long lastCallerAt, lastSentAt = Long.MIN_VALUE / 2;
    /**
     * The call that last rang on the dash: when the ring started (0 = none), when it ended (0 = still ringing),
     * its caller as sent ("" when the phone hides content, or the phone named nobody) and the app it came from.
     */
    private long rangAt, rangEndedAt;
    private String rangCaller = "", rangPkg = "";
    private Out held;

    // ---------------------------------------------------------------- text

    /** One line, no control characters, at most max characters (never half of a surrogate pair). */
    public static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").replaceAll(" {2,}", " ").trim();
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max)).trim();
    }

    /** Ringing: the call style says so, or (older phones, no call style) it looks like the incoming-call notification. */
    public static boolean ringing(Note n) {
        if (!CATEGORY_CALL.equals(n.category)) return false;
        if (n.callType == CALL_TYPE_INCOMING) return true;
        if (n.callType != CALL_TYPE_UNKNOWN) return false;
        String ch = n.channel == null ? "" : n.channel.toLowerCase(java.util.Locale.US);
        if (ch.contains("ongoing") || ch.contains("outgoing")) return false;
        return ch.contains("incoming") || (n.fullScreen && n.actions >= 2);
    }

    public static boolean missedCall(Note n, Settings s) {
        if (CATEGORY_MISSED_CALL.equals(n.category)) return true;
        String ch = n.channel == null ? "" : n.channel.toLowerCase(java.util.Locale.US);
        return !s.dialerPkg.isEmpty() && s.dialerPkg.equals(n.pkg) && ch.contains("missed");
    }

    /** Why a notification is never forwarded as a message, or null when it may be. */
    public static String skipReason(Note n) {
        if (n.ongoing) return "ongoing";
        if (n.foregroundService) return "foreground service";
        if (n.groupSummary) return "group summary";
        if (n.importance >= 0 && n.importance <= IMPORTANCE_LOW) return "silent";
        if (n.media || CATEGORY_TRANSPORT.equals(n.category)) return "media";
        if (CATEGORY_NAVIGATION.equals(n.category)) return "navigation";
        if (CATEGORY_CALL.equals(n.category)) return "call in progress";
        if (clip(n.title, TITLE_MAX).isEmpty() && clip(n.text, TEXT_MAX).isEmpty()) return "empty";
        return null;
    }

    // ---------------------------------------------------------------- events

    /**
     * A notification was posted or updated. Returns the command to send now, or null. A message that is held
     * back for the 2 s limit comes out of {@link #due} later; {@link #dueIn} says when.
     */
    public synchronized Out posted(Note n, Settings s, boolean connected, long now) {
        if (n == null || n.key == null || n.pkg == null || n.pkg.equals(s.ownPkg)) return null;
        prune(now);
        int rule = contentRule(n);
        if (rule == SKIP) return null;
        boolean hide = rule == HIDE_CONTENT;
        if (CATEGORY_CALL.equals(n.category)) return call(n, s, connected, now, hide);
        if (missedCall(n, s)) {
            if (!s.missed || !connected || duplicate(n, now)) return null;
            String title = clip(n.title, TITLE_MAX), text = clip(n.text, TITLE_MAX), caller;
            // this very call rang on the dash a moment ago, which already put the caller in the dash's list
            if (rangOnDash(n, title, text, hide, now)) { forgetRing(); remember(n, now); return null; }
            // the stock dialer writes "Missed call" as the title and the caller as the text; others the other way round
            if (hide) caller = HIDDEN_MISSED;
            else if (!lastCaller.isEmpty() && now - lastCallerAt < 120_000 && (title.contains(lastCaller) || text.contains(lastCaller))) caller = lastCaller;
            else caller = !text.isEmpty() ? text : title;
            remember(n, now);
            return new Out(CALL, Proto.CALL_MISSED, caller, "", "");
        }
        if (!connected || skipReason(n) != null) return null;
        Out o;
        String app = clip(n.appName == null || n.appName.isEmpty() ? n.pkg : n.appName, TITLE_MAX);
        if (!s.smsPkg.isEmpty() && s.smsPkg.equals(n.pkg)) {
            if (!s.sms) return null;
            // hidden content: no sender and no message, so it goes out as the messaging app's name only
            o = hide ? new Out(APP, 0, n.pkg, app, HIDDEN_TEXT) : new Out(SMS, 0, clip(n.title, TITLE_MAX), clip(n.text, TEXT_MAX), "");
        } else {
            if (!s.apps || !s.allowed.contains(n.pkg)) return null;
            String title = clip(n.title, TITLE_MAX), text = clip(n.text, TEXT_MAX);
            // the command has one text field: "who: what", still within the text limit
            String body = hide ? HIDDEN_TEXT : title.isEmpty() ? text : text.isEmpty() ? title : clip(title + ": " + text, TEXT_MAX);
            o = new Out(APP, 0, n.pkg, app, body);
        }
        if (duplicate(n, now)) return null;
        remember(n, now);
        if (now - lastSentAt >= RATE_MS) {
            lastSentAt = now;
            held = null;
            return o;
        }
        held = o;               // replaces an older held one: the latest wins
        return null;
    }

    /** A notification went away. Returns STOP when it was the ringing call. */
    public synchronized Out removed(String key, Settings s, boolean connected, long now) {
        if (key == null) return null;
        seen.remove(key);
        if (!key.equals(ringingKey)) return null;
        ringingKey = null;
        // missed or declined, the phone does not say which: a missed-call notice for it has to follow shortly
        if (rangAt != 0 && rangEndedAt == 0) rangEndedAt = now;
        return s.calls && connected ? new Out(CALL, Proto.CALL_STOP, "", "", "") : null;
    }

    /** The held-back message when its time has come, else null. */
    public synchronized Out due(boolean connected, long now) {
        if (held == null) return null;
        if (!connected) { held = null; return null; }
        if (now - lastSentAt < RATE_MS) return null;
        Out o = held;
        held = null;
        lastSentAt = now;
        return o;
    }

    /** Milliseconds until {@link #due} has something, or -1 when nothing is held. */
    public synchronized long dueIn(long now) {
        return held == null ? -1 : Math.max(0, RATE_MS - (now - lastSentAt));
    }

    /** The link or the listener is gone: forget everything. Returns STOP if a call was ringing on the dash and it can still be told. */
    public synchronized Out reset(boolean connected) {
        boolean wasRinging = ringingKey != null;
        ringingKey = null;
        held = null;
        seen.clear();
        forgetRing();           // a new link starts with an empty list on the dash's side of this bookkeeping too
        return wasRinging && connected ? new Out(CALL, Proto.CALL_STOP, "", "", "") : null;
    }

    /**
     * The sender could not put this command's caller in the dash's list ({@link Out#before} was not sent or not
     * accepted): the missed-call notification of that call must then be shown, not left out.
     */
    public synchronized void notListed(Out o) {
        if (o != null && o.type == CALL && o.callState == Proto.CALL_INCOMING) forgetRing();
    }

    // ---------------------------------------------------------------- internals

    private void forgetRing() {
        rangAt = rangEndedAt = 0;
        rangCaller = rangPkg = "";
    }

    /**
     * Is this missed-call notification the one of the call that rang on the dash? In time ({@link #RANG_MS},
     * {@link #RANG_ENDED_MS}) and the same call: it names the ring's caller (the same test as for
     * {@link #lastCaller}), or, where there is no name to compare (content hidden, or the phone named nobody),
     * it comes from the same app as the ring.
     */
    private boolean rangOnDash(Note n, String title, String text, boolean hide, long now) {
        if (rangAt == 0) return false;
        if (now - rangAt >= RANG_MS || (rangEndedAt != 0 && now - rangEndedAt >= RANG_ENDED_MS)) { forgetRing(); return false; }
        if (hide || rangCaller.isEmpty()) return rangPkg.equals(n.pkg);
        return title.contains(rangCaller) || text.contains(rangCaller);
    }

    private Out call(Note n, Settings s, boolean connected, long now, boolean hide) {
        boolean ring = ringing(n);
        if (ring) {
            String caller = clip(n.title, TITLE_MAX);
            if (caller.isEmpty()) caller = clip(n.text, TITLE_MAX);
            if (hide) caller = HIDDEN_CALL;         // and the real name is not kept for a missed-call notification either
            lastCaller = hide ? "" : caller;
            lastCallerAt = now;
            if (n.key.equals(ringingKey)) return null;          // the same ringing notification, posted again
            if (!s.calls || !connected) return null;
            ringingKey = n.key;
            rangAt = now;
            rangEndedAt = 0;
            rangCaller = hide ? "" : caller;
            rangPkg = n.pkg;
            return new Out(CALL, Proto.CALL_INCOMING, caller, "", "");
        }
        if (n.key.equals(ringingKey)) {                         // answered: the notification turned into the ongoing call
            ringingKey = null;
            forgetRing();                                       // no missed-call notice follows an answered call
            return s.calls && connected ? new Out(CALL, Proto.CALL_STOP, "", "", "") : null;
        }
        return null;
    }

    private static int signature(Note n) {
        return java.util.Objects.hash(n.title, n.text, n.when);
    }

    private boolean duplicate(Note n, long now) {
        Seen x = seen.get(n.key);
        if (x == null) return false;
        return now - x.at < DEDUPE_MS || x.signature == signature(n);
    }

    private void remember(Note n, long now) {
        Seen x = seen.get(n.key);
        if (x == null) seen.put(n.key, x = new Seen());
        x.at = now;
        x.signature = signature(n);
    }

    /** Keys of notifications that were never reported as removed must not pile up. */
    private void prune(long now) {
        if (seen.size() < 200) return;
        for (Iterator<Seen> it = seen.values().iterator(); it.hasNext();) if (now - it.next().at > 3_600_000L) it.remove();
    }
}
