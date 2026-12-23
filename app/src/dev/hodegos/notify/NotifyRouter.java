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
 * - a chat keeps one notification and updates it. An update that would look the same on the dash is dropped when it
 *   comes within 10 s of the last one sent; one with a new text waits until the 10 s are over, and of several the
 *   latest goes out. A re-post with the same title, text and time is dropped, also of one that came while the dash
 *   was not connected;
 * - at most one message every 2 s: of those of several chats arriving in between, only the latest is kept and sent
 *   when the 2 s are over. Call states are not held back (a STOP must not be lost), and do not count for the limit;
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
        /** The notification's own timestamp; for a chat that of its latest message ({@link #messageTime}). */
        public long when;
        /** A group chat's name, "" when there is none: the title is then "name: sender". */
        public String group = "";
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

    /** Android's Ranking.VISIBILITY_NO_OVERRIDE: nothing chosen for the channel. */
    public static final int VISIBILITY_NO_OVERRIDE = -1000;

    /**
     * What the phone would show of this on its lock screen: sets visibility (which holds the app's own choice so
     * far) and lockScreenHidesPrivate.
     *
     * @param override     the ranking's lock-screen choice (Android 12 on), before that the channel's
     * @param channel      the channel's own choice
     * @param otherProfile the notification belongs to another user of the phone, such as the work profile
     * @param hidesContent the phone-wide setting hides the content of private notifications
     * @param showsNone    the phone-wide setting shows no notifications on the lock screen at all
     */
    public static void lockScreen(Note n, int sdk, int override, int channel, boolean otherProfile, boolean hidesContent, boolean showsNone) {
        // "no notifications on the lock screen" reaches us as SECRET for every notification from Android 12 on. That is
        // the phone-wide setting, for which the dash shows the app's name; only a channel or app set to secret is skipped.
        if (override == VISIBILITY_SECRET && channel != VISIBILITY_SECRET && showsNone && !otherProfile) override = VISIBILITY_PRIVATE;
        if (override == VISIBILITY_PUBLIC || override == VISIBILITY_PRIVATE || override == VISIBILITY_SECRET) {
            // the user's choice for the channel can only make it more private than the app asked for
            n.visibility = Math.min(n.visibility, override);
            if (override == VISIBILITY_PRIVATE) n.lockScreenHidesPrivate = true;     // "hide sensitive content" for this channel
        }
        if (showsNone) n.visibility = Math.min(n.visibility, VISIBILITY_PRIVATE);
        // before Android 12 nothing says what the other profile's own setting or its company's policy hides
        if (hidesContent || showsNone || (otherProfile && sdk < 31)) n.lockScreenHidesPrivate = true;
    }

    /** Android's DevicePolicyManager.KEYGUARD_DISABLE_*: a company's rules for the lock screen of its phones. */
    public static final int POLICY_NO_NOTIFICATIONS = 1 << 2, POLICY_NO_CONTENT = 1 << 3;

    /** The policy shows no notifications on the lock screen at all ("showsNone" of {@link #lockScreen}). disabled = the features it switches off. */
    public static boolean policyShowsNone(int disabled) { return (disabled & POLICY_NO_NOTIFICATIONS) != 0; }

    /** The policy hides the content of private notifications there ("hidesContent"); so does one that shows none. */
    public static boolean policyHidesContent(int disabled) { return (disabled & (POLICY_NO_NOTIFICATIONS | POLICY_NO_CONTENT)) != 0; }

    /** The user's switches and what the phone says about its default apps. */
    public static final class Settings {
        /** calls = show a ringing call; missed = show a missed call. */
        public boolean calls, missed, sms, apps;
        /** Packages the user ticked in "Choose apps". */
        public Set<String> allowed = java.util.Collections.emptySet();
        public String ownPkg = "", smsPkg = "", dialerPkg = "";
    }

    /** How many of the apps "App notifications" sends: not the SMS app, whose messages have their own switch. */
    public static int appsChosen(Set<String> apps, String smsPkg) { return apps.size() - (apps.contains(smsPkg) ? 1 : 0); }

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

        private int hash() { return java.util.Objects.hash(type, a, b, c); }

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
        /** Went to the dash on this link (or waits in {@link #held}): the {@link #DEDUPE_MS} rule applies. */
        boolean sent;
        /** What this link's dash was sent last, as a hash (0 = nothing), and a newer text waiting for the 10 s to be over. */
        int shown;
        Out update;
    }

    private final Map<String, Seen> seen = new HashMap<>();
    /** The notifications that ring now; more than one when two apps ring at once. */
    private final Set<String> ringing = new java.util.HashSet<>();
    private String lastCaller = "";
    private long lastCallerAt, lastSentAt = Long.MIN_VALUE / 2;
    /**
     * The call that last rang on the dash: when the ring started (0 = none), when it ended (0 = still ringing),
     * its caller as sent ("" when the phone hides content, or the phone named nobody), the last name it was changed
     * to while ringing (a dialer may post the number first and the name when it has found it; "" = never) and the
     * app it came from; the key of its notification, and that of the missed-call notice left out for it by the app
     * alone ("" = none yet).
     */
    private long rangAt, rangEndedAt;
    private String rangCaller = "", rangName = "", rangPkg = "", rangKey = "", rangNotice = "";
    private Out held;
    private String heldKey = "";
    /** The missed call whose ringing notification became its notice, when the ring did not list it: it goes out right after the STOP. */
    private Out missedNext;

    // ---------------------------------------------------------------- text

    /** One line, no control characters, at most max characters (never half of a surrogate pair). */
    public static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").replaceAll(" {2,}", " ").trim();
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max)).trim();
    }

    /**
     * The title for the dash. That of a group chat is "group: sender", and cutting its end would lose the sender: when
     * it is too long, the group's name is cut instead.
     */
    static String title(Note n) {
        String t = clip(n.title, Integer.MAX_VALUE), g = clip(n.group, Integer.MAX_VALUE);
        int colon = g.isEmpty() || !t.startsWith(g) ? -1 : t.indexOf(": ", g.length());     // the app may add "(3 messages)" to the name
        if (colon < 0 || t.codePointCount(0, t.length()) <= TITLE_MAX) return clip(t, TITLE_MAX);
        String sender = clip(t.substring(colon + 2), Math.max(TITLE_MAX / 2, TITLE_MAX - 2 - g.codePointCount(0, g.length())));
        return clip(g, TITLE_MAX - 2 - sender.codePointCount(0, sender.length())) + ": " + sender;
    }

    /**
     * The time that tells a chat's new message from the same one posted again (after the user's own answer, say): that
     * of the latest message somebody else wrote. when = the notification's own time, for one without such messages.
     */
    public static long messageTime(long[] times, boolean[] fromOthers, long when) {
        for (int i = times.length - 1; i >= 0; i--) if (fromOthers[i]) return times[i] > 0 ? times[i] : when;
        return when;
    }

    /** A call, by its category or by Android's call style, which an app may use without the category. */
    private static boolean isCall(Note n, Settings s) {
        return CATEGORY_CALL.equals(n.category) || (n.callType != CALL_TYPE_UNKNOWN && !missedCall(n, s));
    }

    /** Ringing: the call style says so, or (older phones, no call style) it looks like the incoming-call notification. */
    public static boolean ringing(Note n) {
        if (n.callType == CALL_TYPE_INCOMING) return true;
        if (!CATEGORY_CALL.equals(n.category)) return false;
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
        if (CATEGORY_CALL.equals(n.category) || n.callType != CALL_TYPE_UNKNOWN) return "call in progress";
        if (clip(n.title, TITLE_MAX).isEmpty() && clip(n.text, TEXT_MAX).isEmpty()) return "empty";
        return null;
    }

    // ---------------------------------------------------------------- events

    /**
     * A notification was posted or updated. Returns the command to send now, or null. A message that is held
     * back for the 2 s limit comes out of {@link #due} later; {@link #dueIn} says when. While the dash is not
     * connected, the notification is only noted, so that it is not taken for new when its app posts it again.
     * now, here and below, is a clock that does not follow the phone's (that one may be set back at any time);
     * a time before the last message is still taken for "long ago", so it can never hold messages back.
     */
    public synchronized Out posted(Note n, Settings s, boolean connected, long now) {
        if (n == null || n.key == null || n.pkg == null || n.pkg.equals(s.ownPkg)) return null;
        prune(now);
        int rule = contentRule(n);
        boolean hide = rule == HIDE_CONTENT, call = isCall(n, s);
        if (ringing.contains(n.key) && (rule == SKIP || !call)) {
            // the ringing notification became something else: the missed call's notice, or one that says nothing of a call
            Out stop = ringOver(n.key, s, connected, now);
            if (rule != SKIP && missedCall(n, s) && !n.groupSummary) {
                if (!rangOnDash(n, clip(n.title, TITLE_MAX), clip(n.text, TITLE_MAX), hide, now) && s.missed && connected) missedNext = missed(n, hide, now);
                remember(n, now, connected);
            }
            return stop;
        }
        if (rule == SKIP) return null;
        if (call) return call(n, s, connected, now, hide);
        if (missedCall(n, s)) {
            // a summary names no call of its own: "3 missed calls", or the same caller as the notification beside it
            if (n.groupSummary || !s.missed) return null;
            if (!connected) { remember(n, now, false); return null; }
            if (duplicate(n, now)) return null;
            String title = clip(n.title, TITLE_MAX), text = clip(n.text, TITLE_MAX);
            // this very call rang on the dash a moment ago, which already put the caller in the dash's list (the ring
            // is not forgotten here: the phone may post more than one notice for the call)
            if (rangOnDash(n, title, text, hide, now)) { remember(n, now, true); return null; }
            remember(n, now, true);
            return missed(n, hide, now);
        }
        if (skipReason(n) != null) return null;
        Out o;
        String app = clip(n.appName == null || n.appName.isEmpty() ? n.pkg : n.appName, TITLE_MAX);
        if (!s.smsPkg.isEmpty() && s.smsPkg.equals(n.pkg)) {
            if (!s.sms) return null;
            // hidden content: no sender and no message, so it goes out as the messaging app's name only
            o = hide ? new Out(APP, 0, n.pkg, app, HIDDEN_TEXT) : new Out(SMS, 0, title(n), clip(n.text, TEXT_MAX), "");
        } else {
            if (!s.apps || !s.allowed.contains(n.pkg)) return null;
            String title = title(n), text = clip(n.text, TEXT_MAX);
            // the command has one text field: "who: what", still within the text limit
            String body = hide ? HIDDEN_TEXT : title.isEmpty() ? text : text.isEmpty() ? title : clip(title + ": " + text, TEXT_MAX);
            o = new Out(APP, 0, n.pkg, app, body);
        }
        if (!connected) { remember(n, now, false); return null; }
        Seen x = seen.get(n.key);
        if (x != null && x.signature == signature(n)) return null;
        boolean waits = held != null && heldKey.equals(n.key);      // the dash has not seen it yet: the new text takes its place
        if (x != null && x.sent && !waits && within(now, x.at, DEDUPE_MS)) {
            x.signature = signature(n);
            x.update = o.hash() == x.shown ? null : o;
            return null;
        }
        remember(n, now, true);
        x = seen.get(n.key);
        x.update = null;
        if (!within(now, lastSentAt, RATE_MS)) {
            hold(null, n.key);
            lastSentAt = now;
            x.shown = o.hash();
            return o;
        }
        hold(o, n.key);         // replaces an older held one: the latest wins
        return null;
    }

    /** The listener has just been connected: a notification posted this short a time before still gets its own "posted" event. */
    public static final long JUST_POSTED_MS = 5000;

    /** Is a notification that is there when the listener is connected too new to be noted as old? */
    public static boolean justPosted(long postedAt, long now) { return now >= postedAt && now - postedAt < JUST_POSTED_MS; }

    /** A notification went away, and with it a text of it that still waits. Returns STOP when it was the ringing call. */
    public synchronized Out removed(String key, Settings s, boolean connected, long now) {
        if (key == null) return null;
        seen.remove(key);
        if (key.equals(heldKey)) held = null;
        return ringing.contains(key) ? ringOver(key, s, connected, now) : null;
    }

    /** A missed call that follows its STOP, the held-back message, or a chat's newer text, when its time has come, else null. There may be another one after it. */
    public synchronized Out due(boolean connected, long now) {
        if (!connected) {
            held = missedNext = null;
            for (Seen x : seen.values()) x.update = null;
            return null;
        }
        if (missedNext != null) {                   // calls do not wait for the 2 s of the messages
            Out m = missedNext;
            missedNext = null;
            return m;
        }
        if (within(now, lastSentAt, RATE_MS)) return null;
        Seen x = nextUpdate();                      // it has waited longer than the held one
        Out o;
        if (x != null && !within(now, x.at, DEDUPE_MS)) {
            o = x.update;
            x.update = null;
            x.at = now;
        } else {
            if (held == null) return null;
            o = held;
            held = null;
            x = seen.get(heldKey);
        }
        if (x != null) x.shown = o.hash();
        lastSentAt = now;
        return o;
    }

    /** Milliseconds until {@link #due} has something, or -1 when nothing is held. */
    public synchronized long dueIn(long now) {
        if (missedNext != null) return 0;
        Seen first = held != null ? null : nextUpdate();
        if (held == null && first == null) return -1;
        return Math.max(left(now, lastSentAt, RATE_MS), first == null ? 0 : left(now, first.at, DEDUPE_MS));
    }

    /** The chat whose newer text is the first to go out, null when none waits. */
    private Seen nextUpdate() {
        Seen first = null;
        for (Seen x : seen.values()) if (x.update != null && (first == null || x.at < first.at)) first = x;
        return first;
    }

    /**
     * Keep this message for the end of the 2 s (null = none, one of this key goes out now). The message of another chat
     * that it replaces is not sent, unless the dash shows an older one of that chat: then it waits as its update.
     */
    private void hold(Out o, String key) {
        Seen x = held == null || heldKey.equals(key) ? null : seen.get(heldKey);
        if (x != null && x.shown != 0) x.update = held;
        else if (x != null) x.sent = false;
        held = o;
        heldKey = key;
    }

    /** The link or the listener is gone: forget everything but which messages are old. Returns STOP if a call was ringing on the dash and it can still be told. */
    public synchronized Out reset(boolean connected) {
        boolean wasRinging = !ringing.isEmpty();
        ringing.clear();
        held = missedNext = null;
        for (Seen x : seen.values()) { x.sent = false; x.shown = 0; x.update = null; }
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
        rangCaller = rangName = rangPkg = rangKey = rangNotice = "";
    }

    /** This notification rings no more. STOP, unless another one still rings: the dash has one caller screen for both. */
    private Out ringOver(String key, Settings s, boolean connected, long now) {
        ringing.remove(key);
        // missed or declined, the phone does not say which: a missed-call notice for it has to follow shortly
        if (key.equals(rangKey) && rangEndedAt == 0) rangEndedAt = now;
        return ringing.isEmpty() && s.calls && connected ? new Out(CALL, Proto.CALL_STOP, "", "", "") : null;
    }

    /**
     * Is this missed-call notification the one of the call that rang on the dash? In time ({@link #RANG_MS},
     * {@link #RANG_ENDED_MS}) and the same call: it names the ring's caller (the same test as for
     * {@link #lastCaller}), or, where there is no name to compare (content hidden, or the phone named nobody),
     * it comes from the same app as the ring. Without a name only one notification is left out for a ring: the next
     * one may be of a call that did not ring on the dash.
     */
    private boolean rangOnDash(Note n, String title, String text, boolean hide, long now) {
        if (rangAt == 0) return false;
        if (now - rangAt >= RANG_MS || (rangEndedAt != 0 && now - rangEndedAt >= RANG_ENDED_MS)) { forgetRing(); return false; }
        if (hide || rangCaller.isEmpty()) {
            if (!rangPkg.equals(n.pkg)) return false;
            if (rangNotice.isEmpty()) rangNotice = n.key;
            return rangNotice.equals(n.key);
        }
        return title.contains(rangCaller) || text.contains(rangCaller) || (!rangName.isEmpty() && (title.contains(rangName) || text.contains(rangName)));
    }

    /** A text that only says that a call was missed ("Missed voice call", "2 missed calls"), not whose. English only: other languages keep the text. */
    private static final java.util.regex.Pattern MISSED_LABEL =
            java.util.regex.Pattern.compile("(\\d+ )?missed ((voice|video|audio|phone|group) )?calls?( \\(\\d+\\))?\\.?", java.util.regex.Pattern.CASE_INSENSITIVE);

    private static boolean missedLabel(String s) { return MISSED_LABEL.matcher(s.trim()).matches(); }

    /** The missed call for the dash's list. */
    private Out missed(Note n, boolean hide, long now) {
        String title = clip(n.title, TITLE_MAX), text = clip(n.text, TITLE_MAX), caller;
        // the stock dialer writes "Missed call" as the title and the caller as the text; others the other way round
        if (hide) caller = HIDDEN_MISSED;
        else if (!lastCaller.isEmpty() && now - lastCallerAt < 120_000 && (title.contains(lastCaller) || text.contains(lastCaller))) caller = lastCaller;
        else caller = text.isEmpty() || (!title.isEmpty() && missedLabel(text) && !missedLabel(title)) ? title : text;
        return new Out(CALL, Proto.CALL_MISSED, caller, "", "");
    }

    private Out call(Note n, Settings s, boolean connected, long now, boolean hide) {
        boolean ring = ringing(n);
        if (ring) {
            String caller = clip(n.title, TITLE_MAX);
            if (caller.isEmpty()) caller = clip(n.text, TITLE_MAX);
            if (hide) caller = HIDDEN_CALL;         // and the real name is not kept for a missed-call notification either
            lastCaller = hide ? "" : caller;
            lastCallerAt = now;
            if (ringing.contains(n.key)) {                      // the same ringing notification, posted again
                if (n.key.equals(rangKey) && !hide && !caller.equals(rangCaller)) rangName = caller;
                return null;
            }
            if (!s.calls || !connected) return null;
            ringing.add(n.key);
            rangAt = now;
            rangEndedAt = 0;
            rangCaller = hide ? "" : caller;
            rangName = rangNotice = "";
            rangPkg = n.pkg;
            rangKey = n.key;
            return new Out(CALL, Proto.CALL_INCOMING, caller, "", "");
        }
        if (!ringing.contains(n.key)) return null;
        // the notification turned into the call in progress: this one was answered, or it was a second call and the first
        // one goes on. A missed-call notice then follows for the second, told by its caller; without a name it is shown
        Out stop = ringOver(n.key, s, connected, now);
        if (n.key.equals(rangKey) && rangCaller.isEmpty()) forgetRing();
        return stop;
    }

    /** Is "at" less than ms ago? */
    private static boolean within(long now, long at, long ms) { return now >= at && now - at < ms; }

    /** What is left of the ms that began at "at". */
    private static long left(long now, long at, long ms) { return within(now, at, ms) ? ms - (now - at) : 0; }

    private static int signature(Note n) {
        return java.util.Objects.hash(n.title, n.text, n.when);
    }

    /** For a missed call: nothing is kept for later, a call has no newer text. */
    private boolean duplicate(Note n, long now) {
        Seen x = seen.get(n.key);
        if (x == null) return false;
        return (x.sent && within(now, x.at, DEDUPE_MS)) || x.signature == signature(n);
    }

    private void remember(Note n, long now, boolean sent) {
        Seen x = seen.get(n.key);
        if (x == null) seen.put(n.key, x = new Seen());
        x.at = now;
        x.signature = signature(n);
        x.sent = sent;
    }

    /** Keys of notifications that were never reported as removed must not pile up. */
    private void prune(long now) {
        if (seen.size() < 200) return;
        for (Iterator<Seen> it = seen.values().iterator(); it.hasNext();) if (now - it.next().at > 3_600_000L) it.remove();
    }
}
