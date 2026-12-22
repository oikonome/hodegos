package dev.hodegos;

import android.app.Notification;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Telephony;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.telecom.TelecomManager;
import android.util.Log;
import dev.hodegos.notify.NotifyRouter;
import java.util.HashMap;
import java.util.Map;

/**
 * The app's notification listener (the "Hodegos" entry under Android's notification access). It hands every
 * notification to its consumers:
 * - {@link GoogleMapsSource}: Google Maps' navigation notification becomes the directions on the dash;
 * - "Show on the dash" (Settings): calls, text messages and the notifications of apps the user ticked are
 *   shown on the dash. What is forwarded is decided by {@link NotifyRouter} (plain Java, self-tested);
 *   this class only collects what that needs from Android and passes the result to {@link DashService}.
 *
 * Privacy: notifications are read only to show them on the dash. Nothing is stored (the router keeps keys,
 * times and a hash in memory for its rules), nothing leaves the phone except over Bluetooth to the dash, and
 * with every "Show on the dash" switch off the content of other apps' notifications is not even read.
 * Calls are followed through the dialer's notifications only: no phone-state or call-log permission.
 */
public final class NotificationRouter extends NotificationListenerService {
    private static final String TAG = "Hodegos";
    /** One set of rules per process: the dash service resets it when the link drops. */
    static final NotifyRouter RULES = new NotifyRouter();

    private GoogleMapsSource maps;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable dueCheck = this::sendDue;
    private final Map<String, String> appNames = new HashMap<>();
    private String smsPkg = "", dialerPkg = "";
    private long defaultsAt;

    /** Android has connected this listener: notification access is allowed, whatever the settings still say. */
    private static volatile boolean bound;

    /**
     * True while Android has this listener connected. The screens' "notification access: allowed?" may be true
     * a few seconds before Android's own list says so; {@link DashService}'s listeners are told when it changes.
     */
    static boolean listenerBound() { return bound; }

    /**
     * Notification access is allowed, yet Android has not connected the listener, so no notification
     * arrives: ask Android to connect it. Never throws.
     */
    static void rebindIfSilent(Context c) {
        try {
            if (bound || !Config.notificationAccess(c)) return;
            requestRebind(new android.content.ComponentName(c, NotificationRouter.class));
            Log.i(TAG, "notification access is allowed but not connected: asked Android to connect it");
        } catch (RuntimeException e) {
            Log.w(TAG, "rebind: " + e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        maps = new GoogleMapsSource(this);
    }

    @Override
    public void onListenerConnected() {
        bound = true;
        DashService.notifyAccessChanged();
        try {
            // only navigation is picked up from what is already there; old messages are not replayed to the dash
            StatusBarNotification[] all = getActiveNotifications();
            if (all != null) for (StatusBarNotification sbn : all) maps.posted(sbn);
        } catch (Throwable t) {
            Log.w(TAG, "listener connect: " + t);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn, RankingMap ranking) {
        if (sbn == null) return;
        maps.posted(sbn);
        try {
            if (maps.following(sbn.getKey()) || !Config.forwardingOn(this)) return;
            long now = System.currentTimeMillis();
            NotifyRouter.Out o = RULES.posted(note(sbn, ranking), settings(now), connected(), now);
            if (o != null) DashService.forward(o);
            schedule(now);
        } catch (Throwable t) {         // another app's notification must never crash the listener
            Log.w(TAG, "forward: " + t);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) { onNotificationPosted(sbn, null); }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        maps.removed(sbn);
        try {
            long now = System.currentTimeMillis();
            NotifyRouter.Out o = RULES.removed(sbn.getKey(), settings(now), connected(), now);
            if (o != null) DashService.forward(o);
        } catch (Throwable t) {
            Log.w(TAG, "removed: " + t);
        }
    }

    @Override
    public void onListenerDisconnected() {
        bound = false;
        DashService.notifyAccessChanged();
        maps.stop();
        try {
            main.removeCallbacks(dueCheck);
            NotifyRouter.Out o = RULES.reset(connected());      // a call that was ringing on the dash: tell it to stop
            if (o != null) DashService.forward(o);
        } catch (Throwable t) {
            Log.w(TAG, "listener disconnect: " + t);
        }
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(dueCheck);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- the 2 s limit

    private void schedule(long now) {
        long in = RULES.dueIn(now);
        main.removeCallbacks(dueCheck);
        if (in >= 0) main.postDelayed(dueCheck, in + 20);
    }

    private void sendDue() {
        try {
            long now = System.currentTimeMillis();
            NotifyRouter.Out o = RULES.due(connected(), now);
            if (o != null) DashService.forward(o);
            schedule(now);
        } catch (Throwable t) {
            Log.w(TAG, "due: " + t);
        }
    }

    // ---------------------------------------------------------------- Android -> rules

    private static boolean connected() {
        DashService s = DashService.get();
        return s != null && s.isConnected();
    }

    private NotifyRouter.Settings settings(long now) {
        if (now - defaultsAt > 60_000 || now < defaultsAt) {        // the default apps rarely change: ask once a minute at most
            defaultsAt = now;
            smsPkg = defaultSmsPackage(this);
            dialerPkg = defaultDialerPackage(this);
        }
        NotifyRouter.Settings s = new NotifyRouter.Settings();
        s.calls = Config.flag(this, Config.FWD_CALLS);
        s.missed = Config.flag(this, Config.FWD_MISSED);
        s.sms = Config.flag(this, Config.FWD_SMS);
        s.apps = Config.flag(this, Config.FWD_APPS);
        if (s.apps) s.allowed = Config.forwardedApps(this);
        s.ownPkg = getPackageName();
        s.smsPkg = smsPkg;
        s.dialerPkg = dialerPkg;
        return s;
    }

    /** The phone's default SMS app, "" when there is none (tablets) or it cannot be told. */
    static String defaultSmsPackage(Context c) {
        try {
            String p = Telephony.Sms.getDefaultSmsPackage(c);
            return p == null ? "" : p;
        } catch (RuntimeException e) {
            return "";
        }
    }

    static String defaultDialerPackage(Context c) {
        try {
            TelecomManager tm = (TelecomManager) c.getSystemService(Context.TELECOM_SERVICE);
            String p = tm == null ? null : tm.getDefaultDialerPackage();
            return p == null ? "" : p;
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static volatile long lockAt;
    private static volatile boolean lockHides;

    /**
     * Does this phone keep the content of notifications off its lock screen (the system setting "Sensitive
     * notifications" / "Show sensitive content" off, or no notifications on the lock screen at all)? Then the
     * dash, which anybody near the scooter can read, shows the app's name only. Asked at most every 30 s.
     * False when the phone does not let an app read the setting.
     */
    static boolean lockScreenHidesContent(Context c) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (lockAt != 0 && now - lockAt < 30_000) return lockHides;
        boolean hides = false;
        try {
            android.content.ContentResolver cr = c.getContentResolver();
            hides = android.provider.Settings.Secure.getInt(cr, "lock_screen_allow_private_notifications", 1) == 0
                    || android.provider.Settings.Secure.getInt(cr, "lock_screen_show_notifications", 1) == 0;
        } catch (RuntimeException e) {          // not readable on this phone
            hides = false;
        }
        lockHides = hides;
        lockAt = now;
        return hides;
    }

    private static String text(Bundle extras, String key) {
        try {
            CharSequence cs = extras.getCharSequence(key);          // often a SpannableString: not getString
            return cs == null ? "" : cs.toString();
        } catch (RuntimeException e) {
            return "";
        }
    }

    private String appName(String pkg) {
        String n = appNames.get(pkg);
        if (n != null) return n;
        try {
            PackageManager pm = getPackageManager();
            n = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Exception e) {
            n = pkg;
        }
        if (appNames.size() > 200) appNames.clear();
        appNames.put(pkg, n);
        return n;
    }

    private NotifyRouter.Note note(StatusBarNotification sbn, RankingMap rankingMap) {
        NotifyRouter.Note x = new NotifyRouter.Note();
        Notification n = sbn.getNotification();
        x.key = sbn.getKey();
        x.pkg = sbn.getPackageName();
        if (n == null) { x.ongoing = true; return x; }      // nothing to show
        x.category = n.category == null ? "" : n.category;
        x.channel = n.getChannelId() == null ? "" : n.getChannelId();
        x.ongoing = sbn.isOngoing() || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
        x.foregroundService = (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;
        x.groupSummary = (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        x.fullScreen = n.fullScreenIntent != null;
        x.actions = n.actions == null ? 0 : n.actions.length;
        x.when = n.when;
        Bundle ex = n.extras;
        if (ex != null) {
            x.title = text(ex, Notification.EXTRA_TITLE);
            if (x.title.isEmpty()) x.title = text(ex, Notification.EXTRA_TITLE_BIG);
            x.text = text(ex, Notification.EXTRA_TEXT);
            if (x.text.isEmpty()) x.text = text(ex, Notification.EXTRA_BIG_TEXT);
            String template = ex.getString(Notification.EXTRA_TEMPLATE, "");
            x.media = ex.containsKey(Notification.EXTRA_MEDIA_SESSION) || template.contains("MediaStyle");
            int ct = ex.getInt("android.callType", 0);          // Notification.CallStyle, Android 12+: 1 incoming, 2 ongoing, 3 screening
            x.callType = ct == 0 ? NotifyRouter.CALL_TYPE_UNKNOWN : ct;
        }
        // What the phone would show of this on its lock screen decides what the dash shows (NotifyRouter.contentRule):
        // the app's own choice, unless the user set one for the app's channel in the system settings.
        x.visibility = n.visibility;
        try {
            RankingMap rm = rankingMap != null ? rankingMap : getCurrentRanking();
            Ranking r = new Ranking();
            if (rm != null && rm.getRanking(x.key, r)) {
                x.importance = r.getImportance();
                int over = r.getLockscreenVisibilityOverride();
                if (over == Notification.VISIBILITY_PUBLIC || over == Notification.VISIBILITY_PRIVATE || over == Notification.VISIBILITY_SECRET) {
                    // the user's choice for the channel can only make it more private than the app asked for
                    x.visibility = Math.min(x.visibility, over);
                    if (over == Notification.VISIBILITY_PRIVATE) x.lockScreenHidesPrivate = true;     // "hide sensitive content" for this channel
                }
            }
        } catch (RuntimeException ignored) {            // importance stays unknown: not treated as silent
        }
        if (lockScreenHidesContent(this)) x.lockScreenHidesPrivate = true;
        x.appName = appName(x.pkg);
        return x;
    }
}
