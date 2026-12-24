package dev.hodegos;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Backoff;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.LinkGate;
import dev.hodegos.proto.LinkUps;
import dev.hodegos.proto.Policy;
import dev.hodegos.proto.Proto;
import java.io.IOException;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Owns the link to the dash, as a foreground service so it survives the screens going to the background
 * (Google Maps is in front while riding): connect / close, auto-connect to the saved dash, clock sync at
 * connect (in the opening exchange), cached dash state, the navigation controller, queued face uploads at
 * connect and the weather feed (at connect and every 30 minutes while connected, also while the phone sleeps:
 * {@link #weatherAlarm}).
 *
 * Auto-connect: one try when the dash's Bluetooth link comes up (key on; {@link AclReceiver}, also when
 * the app is not running), when the app is opened, when Bluetooth is switched on, and on a timer that backs
 * off (30 s, 60 s, 2 min, then every 5 min) so a dash that is switched off is not paged all the time; while
 * one of the app's screens is visible it stays at 30 s ({@link App}). The
 * timer is an executor, which stands still while the phone sleeps, so every wait is backed by an inexact
 * alarm ({@link AutoAlarmReceiver}) that runs the try when the executor did not (at the longest wait and
 * with no screen visible, no sooner than 15 minutes later). Only a dash the phone is
 * paired with is tried, never while the user is pairing in the app and never while a connect the user asked
 * for is waiting its turn; a saved dash that is no longer paired, or that no longer knows this phone, is said so
 * ({@link #savedDashUnpaired}, {@link #savedDashForgotPhone}).
 * A connect the user asks for tries five times and takes over from an automatic try
 * that is in the way. After "Disconnect" nothing connects until the user chooses Connect again.
 *
 * Starting: the service shows its notification (startForeground) as the very first thing it does, in
 * onCreate, before anything that can fail. A later start calls startForeground again only when Android is
 * owed it (a start that promised a foreground service) or the "location" type has to change and may (a screen is
 * visible, or the parked spot may take it on "all the time"; {@link Policy#callStartForeground});
 * otherwise it only refreshes the notification, because Android 12 and later take the "location" type away from a service that calls startForeground with no screen
 * visible, in the middle of a ride. From a screen it is started plainly;
 * only a start from the background (the Bluetooth broadcast, an update, a restart of the phone) uses startForegroundService, which obliges it
 * to show that notification: Android ends the app if it does not, whether the service then stops or stays.
 * A service that cannot go to the foreground stops, gives up its place at once so the next start makes a
 * new one, and Home shows why.
 *
 * "Remember where I parked" ({@link ParkedSpot}): when the key goes off, or the link drops while the key was
 * on, the phone's position is saved as the parked spot. Android (10 and later) gives a position
 * to an app without the "all the time" location permission (optional here: asked for only from the "Find my
 * scooter" card in Settings, by a user who wants it) only while one of
 * its screens is visible or while it runs a foreground service of the type "location" that came to the
 * foreground while the app was allowed to see the position. So this service asks for the types
 * connectedDevice and location together when (and only when) the feature is on and location is allowed, and
 * falls back to connectedDevice alone whenever Android refuses the pair (Android 14 and later do, with a SecurityException,
 * when the service is started in the background without "all the time", e.g. by the key-on broadcast after the app was closed):
 * the link to the dash never depends on the position. Each time one of the app's screens becomes visible the
 * pair is asked for again, which is when Android grants it; it then holds until the service stops.
 *
 * An OpenStreetMap navigation ({@link OsmNavSource}) needs the same type for the whole ride, with the phone
 * locked in a pocket: the service holds "location" while the parked spot is on OR such a navigation is active.
 * A navigation is always started from a visible screen, which is when Android grants the type; the service
 * drops it again when the navigation ends (unless the parked spot wants it) and keeps it while one is paused,
 * so that it can go on at key on. The "all the time" permission is never used for it: a type taken on with no
 * screen visible serves the parked spot only ({@link #locationForNavigation}). While one runs, the notification
 * shows the next instruction and has a Stop button. The link to the dash never waits for a position or a route.
 *
 * Locks between this class and the navigation: notificationLock is taken by the main thread (goForeground)
 * and by the link's reader thread (refreshNotification), and inside it only lock-free calls are made into
 * {@link OsmNavSource} (active(), notificationLines(): volatile reads). OsmNavSource calls navUpdate with its
 * pushLock held and never with its monitor held; nothing here calls back into OsmNavSource's pushLock. The
 * order is therefore always OsmNavSource.pushLock, then NAV_LOCK (navUpdate), then the NavController's lock;
 * and OsmNavSource.pushLock, then notificationLock. NAV_LOCK and notificationLock are never held together.
 *
 * The screens reach it in-process: {@link #get()} for the running instance, static listeners for changes.
 * Only one app-level link exists at a time; connecting is serialized and closes the old link first.
 */
public final class DashService extends Service {
    static final String TAG = "Hodegos";
    static final String ACTION_QUIT = "dev.hodegos.action.QUIT", ACTION_CONNECT = "dev.hodegos.action.CONNECT",
            ACTION_DASH_UP = "dev.hodegos.action.DASH_UP", ACTION_AUTO_ALARM = "dev.hodegos.action.AUTO_ALARM",
            ACTION_WEATHER_ALARM = "dev.hodegos.action.WEATHER_ALARM";
    static final String ACTION_NAV_STOP = "dev.hodegos.action.NAV_STOP";
    private static final String EXTRA_ADDRESS = "address", EXTRA_DELAY = "delay_ms", EXTRA_PROMISED = "promised";
    private static final String CHANNEL = "link";
    /** BluetoothDevice's constant of API 36, written out so that the app also compiles with an older SDK. */
    private static final String ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING";
    private static final int NOTIFICATION_ID = 1;
    /** What Home shows when Android did not let the service start or go to the foreground. */
    static final String START_FAILED = "Hodegos could not start. Open the app";
    /** Auto-connect timer: wait after each failed try; the last one repeats. */
    static final long[] AUTO_RETRY_MS = {30_000, 60_000, 120_000, 300_000};
    private static final long WAKE_TRANSFER_MS = 10 * 60_000L, WAKE_NAVIGATION_MS = 6 * 3600_000L;
    /**
     * The alarm behind the auto-connect timer: set this long after the timer's own time (so the timer wins
     * while the phone is awake) and never sooner than ALARM_MIN_MS from now; the phone is kept awake for at
     * most AUTO_WAKE_MS for the try an alarm starts, and for one that follows an event (key on) in seconds.
     * A pairing that never reports its end stops holding auto-connect off after PAIRING_HOLD_MS; after a bond
     * it is held off PAIRED_HOLD_MS more, until the connect that follows is queued.
     */
    private static final long ALARM_SLACK_MS = 3000, ALARM_MIN_MS = 10_000, AUTO_WAKE_MS = 45_000;
    static final long PAIRING_HOLD_MS = 90_000, PAIRED_HOLD_MS = 5000;
    private static final int ALARM_REQUEST = 3, WEATHER_ALARM_REQUEST = 6;

    interface Listener {
        /** Connection, dash state or navigation changed. Any thread: go to the UI thread before touching views, settings or the package manager. */
        void onDashState();
    }

    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private static volatile DashService instance;
    /** Address of a device the user picked that does not look like a dash: saved as the dash once a connect to it has worked. */
    static volatile String saveWhenConnected;
    /** Name of the dash bonded by a scan in this app run. */
    static volatile String pairedName;
    /** Why the service is not running although it should be ("" = no problem). */
    private static volatile String startError = "";
    /** When a navigation update last tried to start the service (elapsed time; 0 = never). */
    private static volatile long navStartTriedAt;
    /** The user is pairing a dash in this app until then (elapsed time; 0 = not): auto-connect keeps out of it. */
    private static volatile long pairingUntil;
    /** Latest state from a navigation source, kept so a service started later picks it up. */
    private static volatile NavState sourceState = NavState.IDLE;

    private static final DateTimeFormatter LOG_TIME = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US);
    private static final int RECENT_MAX = 300;
    private static final ArrayDeque<String> recent = new ArrayDeque<>();

    // ---------------------------------------------------------------- static API for the screens and sources

    static DashService get() { return instance; }

    static void addListener(Listener l) { listeners.addIfAbsent(l); }

    static void removeListener(Listener l) { listeners.remove(l); }

    /** Tell every listener; one that throws does not stop the others or the (link) thread this runs on. */
    private static void notifyState() {
        for (Listener l : listeners) {
            try { l.onDashState(); }
            catch (Throwable t) { Log.w(TAG, "listener: " + t); }
        }
    }

    /** One file-transfer task on the link at a time: navigation and face uploads claim this. */
    static final LinkGate GATE = new LinkGate();
    static {
        // navigation ended or another transfer finished: a face that was queued while the link was busy goes out now
        GATE.setOnRelease(who -> { if (!LinkGate.FACES.equals(who)) linkFree(); });
        // a transfer or navigation task is open: the phone must not doze off in the middle of it
        GATE.setOnOwner(DashService::holdWake);
    }

    /** The link has room for a face upload again (as far as the caller knows): send what is queued. Any thread. */
    static void linkFree() {
        DashService s = instance;
        if (s == null || !s.isConnected()) return;
        try { Faces.sendPending(s); } catch (RuntimeException e) { Log.w(TAG, "queued faces: " + e); }
    }

    /**
     * Show a forwarded notification or call state on the dash (see notify/NotifyRouter). One thread sends them
     * in order. Like the riding-status poll, these are control-session commands in link frames of their own,
     * so they may go out while a file transfer runs (the self-tests poll the riding state during one).
     * The log names the kind and the dash's answer, never the content.
     */
    static void forward(dev.hodegos.notify.NotifyRouter.Out o) {
        DashService s = instance;
        if (o == null || s == null) return;
        try {
            s.notifyOut.execute(() -> {
                // A ringing call first puts its caller in the dash's list (Out.before). Until that is known to have
                // worked, the router is told it did not, so the call's missed-call notification is shown after all.
                boolean listed = o.before() == null;
                try {
                    Dash d = s.dash;
                    if (d == null || !s.isConnected()) return;
                    byte[] first = o.before();
                    if (first != null) {
                        // short wait: the ring is sent right behind it, and a dash that is slow to answer this
                        // one must not hold the caller screen back for 5 s
                        String went;
                        try {
                            Proto.Cmd f = d.request(first, dev.hodegos.notify.NotifyRouter.BEFORE_TIMEOUT_MS);
                            listed = f != null && f.status() == Proto.ST_OK;
                            went = f == null ? "no answer" : Proto.statusName(f.status());
                        } catch (IOException e) {       // the link stood still: the ring goes out behind it all the same
                            went = e.getMessage();
                        }
                        logLine("dash: caller to the notification list -> " + went);
                    }
                    Proto.Cmd r = d.request(o.command(), 5000);
                    // with the key off the dash shows nothing and answers INVALID_STATE: expected, not a fault
                    boolean keyOff = r != null && r.status() == Proto.ST_INVALID_STATE && !s.keyWasOn;
                    logLine("dash: " + o.describe() + (keyOff ? ": not shown, the key is off" : " -> " + (r == null ? "no answer" : Proto.statusName(r.status()))));
                } catch (IOException | RuntimeException e) {
                    logLine("dash: " + o.describe() + " not sent: " + e.getMessage());
                } finally {
                    if (!listed) NotificationRouter.RULES.notListed(o);
                }
            });
        } catch (RejectedExecutionException ignored) {     // service is stopping
            NotificationRouter.RULES.notListed(o);
        }
    }

    /** A face upload, a queued design or the weather changed: screens refresh like on any state change. */
    static void notifyFaces() { notifyState(); }

    /** Notification access came or went (Android tells the listener service a moment after the user's tap): the screens look again. */
    static void notifyAccessChanged() { notifyState(); }

    /** Log to logcat (tag Hodegos) and the in-app log. Never throws. */
    static void logLine(String msg) {
        Log.i(TAG, msg);
        String line = LocalTime.now().format(LOG_TIME) + " " + msg;
        synchronized (recent) {
            recent.add(line);
            while (recent.size() > RECENT_MAX) recent.poll();
        }
    }

    static List<String> recentLog() { synchronized (recent) { return new ArrayList<>(recent); } }

    static boolean hasBtPermission(Context c) {
        return Build.VERSION.SDK_INT < 31 || c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    /** "" or why the service could not start (for the status card on Home). */
    static String startError() { return startError; }

    private static final int NOTIFICATION_START_FAILED = 2, NOTIFICATION_RESTRICTED = 3;
    /** This process has taken the notification away once, or shown it itself. */
    private static volatile boolean startNoticeCleared;

    private static void setStartError(Context c, String e) {
        boolean same = e.equals(startError), stale = Policy.startNoticeStale(startError, e, startNoticeCleared);
        if (same && !stale) return;
        startNoticeCleared = true;
        startError = e;
        // The app is in the background when this happens, so Home cannot say it now: an ordinary notification
        // does (if notifications are allowed), and goes away when the service runs.
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (e.isEmpty()) nm.cancel(NOTIFICATION_START_FAILED);
            else {
                channel(nm);
                PendingIntent open = PendingIntent.getActivity(c, 2, new Intent(c, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                nm.notify(NOTIFICATION_START_FAILED, new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Hodegos")
                        .setContentText(e).setStyle(new Notification.BigTextStyle().bigText(e)).setContentIntent(open).setAutoCancel(true)
                        .setOnlyAlertOnce(true).build());
            }
        } catch (RuntimeException x) {
            Log.w(TAG, "start notice: " + x);
        }
        if (!same) notifyState();
    }

    /** Key on with battery use set to "Restricted": say what to change, with a button to the app's page in the phone's settings; or take that away. */
    private static void restrictedNotice(Context c, boolean show) {
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (!show) { nm.cancel(NOTIFICATION_RESTRICTED); return; }
            channel(nm);
            PendingIntent open = PendingIntent.getActivity(c, 7, Perms.appSettings(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            nm.notify(NOTIFICATION_RESTRICTED, new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Hodegos")
                    .setContentText(Perms.RESTRICTED).setStyle(new Notification.BigTextStyle().bigText(Perms.RESTRICTED)).setContentIntent(open)
                    .addAction(new Notification.Action.Builder(null, "Open settings", open).build()).setAutoCancel(true).setOnlyAlertOnce(true).build());
        } catch (RuntimeException e) {
            Log.w(TAG, "battery notice: " + e);
        }
    }

    private static void channel(NotificationManager nm) {
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Dash connection", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    /**
     * Ask Android to start the service. From a screen this is a plain start (the service then goes to the
     * foreground by itself, and may simply stop if it cannot). In the background Android refuses plain starts,
     * so the start then promises a foreground service. False when Android refused both.
     */
    private static boolean launch(Context c, Intent i) {
        Context app = c.getApplicationContext();
        try {
            try {
                app.startService(i);
            } catch (IllegalStateException inBackground) {
                app.startForegroundService(i.putExtra(EXTRA_PROMISED, true));
            }
            setStartError(app, "");
            return true;
        } catch (RuntimeException e) {          // background start not allowed, or the permission went away
            Log.w(TAG, "service start refused: " + e);
            setStartError(app, START_FAILED);
            return false;
        }
    }

    /** The service stopped itself because no dash was in reach ({@link #restNow}); over at the next start that is not navigation's. */
    private static volatile boolean rested;

    /**
     * Start the service if it is not running. False when it cannot start yet: Android 12+ needs the
     * Bluetooth permission for a connected-device foreground service, or the system refused the start.
     */
    static boolean start(Context c) {
        rested = false;
        if (instance != null) return true;
        if (!hasBtPermission(c)) return false;
        Config.setUserQuit(c, false);
        return launch(c, new Intent(c.getApplicationContext(), DashService.class));
    }

    /** Close the link and stop the service until the user starts it again. */
    static void quit(Context c) {
        // Quit ends a navigation too (also a paused one, also with a screen visible), and says nothing about it
        try { Osm.stop(); } catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
        Config.setUserQuit(c, true);
        setStartError(c.getApplicationContext(), "");
        restrictedNotice(c, false);
        cancelAutoAlarm(c);
        try { c.getApplicationContext().stopService(new Intent(c.getApplicationContext(), DashService.class)); }
        catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
        notifyState();
    }

    /**
     * The user chose to connect to this (bonded) dash, after delayMs: right after bonding the dash needs
     * about 3 s. Starts the service if needed and ends a "Disconnect" or "Quit" the user chose before.
     */
    static void requestConnect(Context c, String address, long delayMs) {
        if (address == null) return;
        Config.setUserDisconnected(c, false);
        DashService s = instance;
        if (s != null) { s.connectAsync(address, delayMs); return; }
        if (!hasBtPermission(c)) { logLine("Bluetooth permission missing"); return; }
        Config.setUserQuit(c, false);
        if (!launch(c, new Intent(c.getApplicationContext(), DashService.class)
                .setAction(ACTION_CONNECT).putExtra(EXTRA_ADDRESS, address).putExtra(EXTRA_DELAY, delayMs)))
            logLine("could not start the dash service");
    }

    /**
     * The saved dash's Bluetooth link came up (key on). Called by {@link AclReceiver} (which has checked that the
     * phone is paired with it), also in a process Android started just for that broadcast. Does nothing when the
     * user quit or disconnected, or is pairing a dash right now.
     */
    static void dashLinkUp(Context c) {
        if (Config.userQuit(c) || Config.userDisconnected(c) || !hasBtPermission(c)) return;
        if (pairingNow()) return;       // that link is the pairing's own: the connect follows 3 s after the bond
        DashService s = instance;
        if (s != null) { s.onDashLinkUp(); return; }
        // Android keeps the phone awake only for the broadcast: from here on until the try has run (autoTick), we do
        holdAutoWake(c, true);
        if (!launch(c, new Intent(c.getApplicationContext(), DashService.class).setAction(ACTION_DASH_UP))) holdAutoWake(c, false);
        restrictedNotice(c, Perms.backgroundRestricted(c));     // Android drops that start without an error then
    }

    /**
     * A new version of the app was installed, or the phone was restarted ({@link UpdateReceiver}). Android ended the
     * service for it and does not bring it back, and with the key on the dash's Bluetooth link may be up already, so
     * that no new one would: start it again, as key on does. With no dash in reach it stops by itself after
     * {@link Policy#REST_AFTER_MS}. why: for the activity log.
     */
    static void startAgain(Context c, String why) {
        String addr = Config.lastDash(c);
        if (addr == null || !Config.flag(c, Config.SETUP_DONE) || Config.userQuit(c) || Config.userDisconnected(c) || !hasBtPermission(c)) return;
        if (!Boolean.TRUE.equals(bluetoothOn(c)) || savedDashUnpaired(c)) return;
        logLine(why + ": starting again");
        start(c);
    }

    /**
     * The user is pairing a dash in this app (holdMs &gt; 0: for at most that long) or no longer is (0).
     * While it lasts auto-connect does not touch the saved dash: its try would get in the way of the bonding
     * and of the connect that follows 3 s after it.
     */
    static void pairing(long holdMs) {
        pairingUntil = holdMs <= 0 ? 0 : Math.max(1, SystemClock.elapsedRealtime() + holdMs);
    }

    /**
     * The saved dash is not paired with this phone any more (the user removed it in the phone's Bluetooth
     * settings, or the dash forgot the phone and Android dropped the pairing): auto-connect does not touch it,
     * and Home, the notification and the wizard say so instead of "waiting". Needs no running service. False
     * when it cannot be told: no dash saved, no permission, a pairing in progress, or Bluetooth off (Android
     * then reports every device as not paired).
     */
    static boolean savedDashUnpaired(Context c) {
        try {
            String addr = Config.lastDash(c);
            if (addr == null || !hasBtPermission(c) || pairingNow()) return false;
            BluetoothManager m = (BluetoothManager) c.getApplicationContext().getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            if (a == null || !a.isEnabled()) return false;
            return a.getRemoteDevice(addr).getBondState() == BluetoothDevice.BOND_NONE;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Address of the saved dash when Android has said that the dash no longer knows this phone (null: not said).
     * Android 16 and later keep the pairing on the phone then, and only the user can remove it: until that is done
     * a scan cannot pair again. In memory only: Android says it again at the next try.
     */
    private static volatile String forgotPhone;

    /** The dash with this address does not know this phone any more, and the phone still has its pairing. */
    static boolean dashForgotPhone(Context c, String addr) {
        if (addr == null || !addr.equals(forgotPhone)) return false;
        try {
            if (!hasBtPermission(c) || pairingNow()) return false;
            BluetoothManager m = (BluetoothManager) c.getApplicationContext().getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            if (a == null || !a.isEnabled()) return false;
            if (a.getRemoteDevice(addr).getBondState() == BluetoothDevice.BOND_BONDED) return true;
        } catch (RuntimeException e) {
            return false;
        }
        forgotPhone = null;         // the pairing is gone from the phone too: from here on it is an ordinary unpaired dash
        return false;
    }

    static boolean savedDashForgotPhone(Context c) { return dashForgotPhone(c, Config.lastDash(c)); }

    /** This dash knows the phone (paired just now, or connected): what Android said before is over. */
    static void knowsPhone(String addr) { if (addr != null && addr.equals(forgotPhone)) forgotPhone = null; }

    static boolean pairingNow() {
        long until = pairingUntil;
        return until != 0 && SystemClock.elapsedRealtime() < until;
    }

    private static PendingIntent autoAlarmIntent(Context app) {
        return PendingIntent.getBroadcast(app, ALARM_REQUEST, new Intent(app, AutoAlarmReceiver.class).setAction(ACTION_AUTO_ALARM),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * Back the auto-connect timer's next tick with an alarm that also goes off while the phone sleeps. Inexact
     * (Android may deliver it minutes late, and in deep sleep about once in nine minutes at most): it needs no
     * permission, and it is the backup, not the clock. One alarm at a time: a new one replaces the old.
     */
    private static void setAutoAlarm(Context c, long delayMs) {
        try {
            Context app = c.getApplicationContext();
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am == null) return;
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + Math.max(delayMs, ALARM_MIN_MS) + ALARM_SLACK_MS, autoAlarmIntent(app));
        } catch (RuntimeException e) {
            Log.w(TAG, "auto-connect alarm: " + e);
        }
    }

    static void cancelAutoAlarm(Context c) {
        try {
            Context app = c.getApplicationContext();
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am != null) am.cancel(autoAlarmIntent(app));
        } catch (RuntimeException e) {
            Log.w(TAG, "auto-connect alarm: " + e);
        }
    }

    /**
     * The backup alarm went off ({@link AutoAlarmReceiver}). With no service running there is nothing to do:
     * an alarm may not start a foreground service from the background, and key on is {@link AclReceiver}'s.
     */
    static void autoAlarm(Context c) {
        DashService s = instance;
        if (s == null || s.destroyed) return;
        s.onAutoAlarm();
    }

    /**
     * The alarm behind the next weather update (inexact, one at a time): the timers of the regular update and of a
     * new try stand still while the phone sleeps in a pocket. inMs &lt; 0 = none. Set by every update.
     */
    static void weatherAlarm(Context c, long inMs) {
        try {
            Context app = c.getApplicationContext();
            AlarmManager am = app.getSystemService(AlarmManager.class);
            if (am == null) return;
            PendingIntent p = PendingIntent.getBroadcast(app, WEATHER_ALARM_REQUEST, new Intent(app, AutoAlarmReceiver.class).setAction(ACTION_WEATHER_ALARM),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            if (inMs < 0) am.cancel(p);
            else am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + inMs + ALARM_SLACK_MS, p);
        } catch (RuntimeException e) {
            Log.w(TAG, "weather alarm: " + e);
        }
    }

    /** One of the app's screens came to the front: if the dash is not connected, look for it now instead of at the next timer tick. */
    static void appInForeground(Context c) {
        if (!Perms.backgroundRestricted(c)) restrictedNotice(c, false);
        DashService s = instance;
        if (s == null) {        // stopped itself while the dash was away: a screen in front starts it again, unless the user quit
            try {
                if (!Config.userQuit(c) && Config.flag(c, Config.SETUP_DONE) && Config.lastDash(c) != null) start(c);
            } catch (RuntimeException e) { Log.w(TAG, "start for a screen: " + e); }
            return;
        }
        if (s.destroyed) return;
        try { s.matchLocationType(); }      // the service may have been started in the background, without the "location" type
        catch (RuntimeException e) { Log.w(TAG, "location type: " + e); }
        if (s.dash != null || s.attempt != null) return;
        if (savedDashForgotPhone(c)) return;        // a try at every screen would bring Android's own message up each time
        s.linkUps.reset();
        s.kickAuto(300);
    }

    /**
     * The first of the app's screens became visible ({@link App}): the waits are 30 s from now on, so a tick
     * that is further away than that (the timer had backed off) is pulled in. The back-off itself is not reset.
     */
    static void screenShown() {
        DashService s = instance;
        if (s == null || s.destroyed) return;
        // a screen is visible: the moment Android lets the service take on the "location" type (parked spot)
        try { s.matchLocationType(); }
        catch (RuntimeException e) { Log.w(TAG, "location type: " + e); }
        synchronized (s.autoLock) {
            ScheduledFuture<?> f = s.autoNext;
            if (f != null && !f.isDone() && f.getDelay(TimeUnit.MILLISECONDS) > AUTO_RETRY_MS[0]) s.scheduleAuto(AUTO_RETRY_MS[0]);
        }
    }

    /**
     * "Remember where I parked" was switched, or the location permission changed (a screen of the app is in
     * front): the service takes on or drops the foreground-service type "location" to match. Main thread.
     */
    static void locationUseChanged() {
        DashService s = instance;
        if (s == null || s.destroyed) return;
        try { s.matchLocationType(); }
        catch (RuntimeException e) { Log.w(TAG, "location type: " + e); }
    }

    /**
     * For the parked spot only: true when the running service may read the phone's position with no screen visible (it
     * holds the "location" type for certain, location is allowed "all the time", or Android is older than 10).
     */
    static boolean locationInBackground() {
        DashService s = instance;
        return s != null && Policy.parkedSpotMayRead(true, Build.VERSION.SDK_INT, s.fgLocationSure, ParkedSpot.hasAlways(s));
    }

    /**
     * For a navigation: true when the running service gets positions with no screen visible and without the "all the
     * time" permission (it took the "location" type on while a screen was visible, or Android is older than 10).
     * The rule itself is {@link Policy#navigationMayRead}.
     */
    static boolean locationForNavigation() {
        DashService s = instance;
        return Policy.navigationMayRead(false, s != null, Build.VERSION.SDK_INT, s != null && s.fgLocationSure);
    }

    /**
     * A navigation source reports its state (null / inactive = ended). Reaches the dash when the service runs.
     * A source that owns the dash's navigation screen keeps it: what another source says meanwhile is ignored.
     */
    static void navUpdate(Context c, NavState s, String source) {
        if (s == null || !s.active) s = NavState.IDLE;
        final boolean osm = Osm.SOURCE.equals(source);
        final DashService svc;
        // "is an OpenStreetMap navigation active?" and handing the state on are one step: another source's state
        // can never slip in behind the first state of a navigation that has just begun
        synchronized (NAV_LOCK) {
            if (!osm && Osm.active()) return;
            sourceState = s;
            svc = instance;
            if (svc != null) svc.nav.update(s);
        }
        if (svc != null && osm) svc.refreshNotification();     // the next instruction, or back to the plain notice
        if (svc == null) {
            try {
                // e.g. the process was restarted for the listener. Updates come every second or so: while Android
                // refuses the start, ask again once a minute, not each time
                long now = SystemClock.elapsedRealtime();
                // not after the service stopped itself for want of a dash: key on or a screen starts it again
                if (s.active && !rested && !Config.userQuit(c) && Config.lastDash(c) != null
                        && Policy.mayRetryStart(!startError.isEmpty(), now, navStartTriedAt)) {
                    navStartTriedAt = Math.max(1, now);
                    start(c);
                }
            } catch (RuntimeException e) {
                Log.w(TAG, "start for navigation: " + e);
            }
            notifyState();
        }
    }

    /** The OpenStreetMap navigation that is running gives way to another: called after its last state and before the new one's first. */
    static void navNewTrip() {
        synchronized (NAV_LOCK) {
            DashService svc = instance;
            if (svc != null) svc.nav.newTrip();
        }
    }

    /** Around every state handed to the navigation controller; taken before the controller's own lock. */
    private static final Object NAV_LOCK = new Object();

    static NavState navState() { return sourceState; }

    // ---------------------------------------------------------------- wake lock

    private static PowerManager.WakeLock wake;      // guarded by the class

    /**
     * Keep the phone's processor awake while a file transfer or a navigation task is open on the link (the
     * gate has an owner), and only then. Every hold has a time limit, so a lock can never be left behind.
     */
    private static synchronized void holdWake(String gateOwner) {
        try {
            DashService s = instance;
            if (gateOwner == null || s == null) {
                if (wake != null && wake.isHeld()) wake.release();
                return;
            }
            if (wake == null) {
                PowerManager pm = (PowerManager) s.getApplicationContext().getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:link");
                wake.setReferenceCounted(false);
            }
            wake.acquire(LinkGate.NAVIGATION.equals(gateOwner) ? WAKE_NAVIGATION_MS : WAKE_TRANSFER_MS);
        } catch (RuntimeException e) {
            Log.w(TAG, "wake lock: " + e);
        }
    }

    private static PowerManager.WakeLock autoWake;  // guarded by the class

    /** Keep the processor awake for an auto-connect try that comes in a few seconds or now (at most AUTO_WAKE_MS), or let it go. */
    private static synchronized void holdAutoWake(Context c, boolean hold) {
        try {
            if (!hold) {
                if (autoWake != null && autoWake.isHeld()) autoWake.release();
                return;
            }
            if (autoWake == null) {
                PowerManager pm = (PowerManager) c.getApplicationContext().getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                autoWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:auto");
                autoWake.setReferenceCounted(false);
            }
            autoWake.acquire(AUTO_WAKE_MS);
        } catch (RuntimeException e) {
            Log.w(TAG, "wake lock: " + e);
        }
    }

    /**
     * May this instance touch what all instances share (the gate, the transfer wake lock, the notification
     * rules)? Not once a newer service instance has taken over: a service that is stopping finishes on a
     * background thread, and the user may have started the next one meanwhile.
     */
    private boolean ownsShared() {
        DashService i = instance;
        return i == null || i == this;
    }

    // ---------------------------------------------------------------- instance

    private final ExecutorService conn = Executors.newSingleThreadExecutor();
    private final ExecutorService notifyOut = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hodegos-notify");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService autoTimer = Executors.newSingleThreadScheduledExecutor();
    private final Backoff autoBackoff = new Backoff(AUTO_RETRY_MS);
    /** When the dash was last connected or last gave a sign of life (elapsedRealtime): see Policy.rest. */
    private volatile long idleSince = SystemClock.elapsedRealtime();
    /** The last link ended with Bluetooth off, and Bluetooth has not come on since: see Policy.restAfterMs. */
    private volatile boolean lostToBluetoothOff;
    private volatile boolean resting;
    private final Object autoLock = new Object(), connLock = new Object();
    private ScheduledFuture<?> autoNext;            // guarded by autoLock
    private int kicks;                              // guarded by autoLock
    /** The next tick was asked for by an event (kickAuto), not by the timer. */
    private boolean eventTry;                       // guarded by autoLock
    private volatile Dash dash;
    private volatile String dashAddress;
    private volatile Attempt attempt;
    /** Connects the user asked for that are waiting (their delay, or their turn) or running: auto-connect keeps out of their way. */
    private final AtomicInteger manualQueued = new AtomicInteger();
    /** When the last connect try ended. */
    private volatile long attemptEndedAt;
    /** What a "dash link is up" event leads to. */
    private final LinkUps linkUps = new LinkUps();
    private volatile boolean ready, destroyed, autoTrying, findBusy;
    /** startForeground has succeeded in this instance: Android has its notification. */
    private volatile boolean inForeground;
    /** The service is in the foreground with the type "location" besides connectedDevice (see the class comment). */
    private volatile boolean fgLocation;
    /** ...and it took that type on while one of the app's screens was visible, which is what makes Android hand out positions later, also without "all the time". */
    private volatile boolean fgLocationSure;
    /**
     * Parked spot, per link: the key is on as far as the poll has seen; the key was seen on at some point of
     * this link; the spot was saved at key off and the key was not on again since.
     */
    private volatile boolean keyWasOn, keyOnSeen, parkedAtKeyOff;
    /** Per link: the last riding poll showed the scooter riding (key on, speed), see noteSpeed. */
    private volatile boolean moving;
    /** A start that promised a foreground service arrived and the service could not go to the foreground yet. */
    private boolean owesForeground;
    private volatile String status = "Not connected";
    private BroadcastReceiver btStateRx, clockRx, bondRx;
    private NavController nav;
    private boolean shownConnected, shownUnpaired;      // guarded by notificationLock
    private String shownNav = "";                       // guarded by notificationLock
    private final Object notificationLock = new Object();

    /** A connect in progress: socket, sync and opening exchange. Another thread may cancel it. */
    private static final class Attempt {
        final String address;
        final boolean auto;
        final BtTransport bt;
        volatile Dash dash;
        volatile boolean cancelled, failedAtSocket;
        /** Why the link closed while this try was at its sync or opening exchange (null: it did not). */
        volatile String dropWhy;

        Attempt(String address, boolean auto, BtTransport bt) { this.address = address; this.auto = auto; this.bt = bt; }

        void cancel() {
            cancelled = true;
            Dash d = dash;
            if (d != null) d.close();   // ends the sync / opening exchange; closes the socket without waiting for a stuck one
            else bt.close();            // ends a socket connect in progress at once
        }
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        rested = false;
        forgotPhone = null;     // the dash may have been paired again while nobody listened; Android says it again at the next try
        // The notification before anything else that can fail: a start from the background has promised Android
        // a foreground service, and the app is ended if that promise is not kept. Where Android does not allow
        // it (restarted in the background) this fails quietly and onStartCommand deals with it.
        try { channel(getSystemService(NotificationManager.class)); }
        catch (RuntimeException e) { Log.w(TAG, "notification channel: " + e); }
        goForeground(false);
        nav = new NavController(new NavController.Host() {
            @Override public Dash dash() { Dash d = dash; return ready ? d : null; }
            @Override public void log(String msg) { logLine(msg); }
            @Override public void onNavChanged() { notifyState(); }
            // the gate is shared by all instances: one that has been destroyed leaves it to its successor
            @Override public boolean claimLink() { return !destroyed && GATE.claim(LinkGate.NAVIGATION); }
            @Override public void releaseLink(boolean taskWasOpen) { if (!destroyed) GATE.release(LinkGate.NAVIGATION, taskWasOpen); }
        }, new NavRenderer(this::battery));
        GATE.release(LinkGate.NAVIGATION, false);      // left over from an instance that was gone before its link had closed
        // one step with navUpdate: a state that ends the navigation meanwhile either finds this instance or is
        // the one read here; an ended navigation is never put back on the dash
        synchronized (NAV_LOCK) {
            instance = this;
            NavState s = sourceState;
            if (s.active) nav.update(s);
        }
        startAutoConnect();
        notifyState();
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        String action = i == null ? null : i.getAction();
        // First, whatever this start is for: a start that promised a foreground service must become one
        // before anything else, also when all it wants is to stop again.
        if (i != null && i.getBooleanExtra(EXTRA_PROMISED, false)) owesForeground = true;
        // Not at every start: with no screen visible (the notification's Stop, an alarm, the Bluetooth broadcast)
        // a second startForeground would cost the service its "location" type.
        boolean fg;
        if (Policy.callStartForeground(owesForeground, inForeground, locationAllowedNow(), wantsLocationType(), fgLocation, fgLocationSure)) fg = goForeground(true);
        else { refreshNotification(); fg = true; }
        if (ACTION_NAV_STOP.equals(action)) Osm.stop();     // "Stop" in the notification; the service goes on
        if (ACTION_QUIT.equals(action)) {
            Osm.stop();      // Quit ends a navigation too (also a paused one), without a notice
            Config.setUserQuit(this, true);
            stopSafely();
            return START_NOT_STICKY;
        }
        if (!fg) {
            // e.g. Android restarted the service after ending the app (i == null) and does not let it show its
            // notification from the background. Home says so; opening the app starts it properly.
            setStartError(this, START_FAILED);
            stopSafely();
            return START_NOT_STICKY;
        }
        setStartError(this, "");
        if (i == null) logLine("restarted by the system");
        if (ACTION_CONNECT.equals(action)) connectAsync(i.getStringExtra(EXTRA_ADDRESS), i.getLongExtra(EXTRA_DELAY, 0));
        else if (ACTION_DASH_UP.equals(action)) onDashLinkUp();
        return START_STICKY;
    }

    /**
     * Stop the service. A start that promised Android a foreground service (startForegroundService) has to show
     * its notification first: Android ends the app if it has not ("did not then call startForeground"), and it
     * does so whether the service stops or stays, so staying idle would not help. The notification is tried
     * once more here; if Android still refuses it, nothing the app can do prevents that. In every case this
     * instance gives up its place at once, so the next start makes a new service instead of finding this one
     * (start() returns early while an instance is known) and doing nothing.
     */
    private void stopSafely() {
        if (owesForeground && !goForeground(false)) logLine("stopping without the foreground notification the system expects");
        if (instance == this) instance = null;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        destroyed = true;               // before reading dash: connect() sets dash, then checks this
        if (instance == this) instance = null;
        synchronized (autoLock) { if (autoNext != null) autoNext.cancel(false); }
        autoTimer.shutdownNow();
        cancelAutoAlarm(this);
        weatherAlarm(this, -1);
        holdAutoWake(this, false);
        if (btStateRx != null) try { unregisterReceiver(btStateRx); } catch (Exception ignored) {}
        if (clockRx != null) try { unregisterReceiver(clockRx); } catch (Exception ignored) {}
        if (bondRx != null) try { unregisterReceiver(bondRx); } catch (Exception ignored) {}
        // Android took the service's notice away when it stopped; one that a link thread posted between that and
        // "destroyed" would stay for good
        synchronized (notificationLock) {
            try { if (instance == null) getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID); }
            catch (RuntimeException e) { Log.w(TAG, "notification: " + e); }
        }
        // without this service Android hands out no positions in the background: a navigation that is still
        // running (this was not Quit) is paused once no screen is left either
        try { Osm.serviceGone(); } catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
        conn.shutdownNow();
        notifyOut.shutdownNow();
        // Off the main thread (closing a socket and stopping the navigation worker may take a moment), and the
        // socket first: the dash accepts one link, and a service started right after this one must find it free.
        // closed() resets the gate, the wake lock and the notification rules for that link, unless a newer
        // instance owns them by then.
        final Dash d = dash;
        final Attempt a = attempt;
        final NavController n = nav;
        Thread t = new Thread(() -> {
            try { if (a != null) a.cancel(); } catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
            try { if (d != null) d.close(); } catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
            try { if (n != null) n.shutdown(3000); }    // the link is gone: this only ends the worker
            catch (RuntimeException e) { Log.w(TAG, "stop: " + e); }
            if (ownsShared()) {
                GATE.reset();               // nothing is open any more: also lets the wake lock go
                holdWake(null);
            }
            notifyState();
        }, "hodegos-stop");
        t.setDaemon(true);
        t.start();
        notifyState();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- notification

    private Notification notification(boolean connected, boolean unpaired) {
        return notice(connected, unpaired).addAction(quitAction()).build();
    }

    private Notification.Action quitAction() {
        PendingIntent quit = PendingIntent.getService(this, 1, new Intent(this, DashService.class).setAction(ACTION_QUIT),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, "Quit Hodegos", quit).build();
    }

    /** The service's notice without its buttons: what the link is doing; a tap opens Home. */
    private Notification.Builder notice(boolean connected, boolean unpaired) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, HomeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String state = connected ? "Connected to your dash" : unpaired ? "Not paired. Open Hodegos."
                : Config.userDisconnected(this) ? "Disconnected" : "Waiting for your dash";
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Hodegos")
                .setContentText(state)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE);
    }

    /** nav = {title, text} of a running OpenStreetMap navigation (the next instruction and what is left), or null. */
    private Notification notification(boolean connected, boolean unpaired, String[] nav) {
        if (nav == null) return notification(connected, unpaired);
        Notification.Builder b = notice(connected, unpaired).setContentTitle(nav[0]).setCategory(Notification.CATEGORY_NAVIGATION);
        if (!nav[1].isEmpty()) b.setContentText(nav[1]);
        PendingIntent navScreen = PendingIntent.getActivity(this, 4,
                Osm.navigateIntent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 5, new Intent(this, DashService.class).setAction(ACTION_NAV_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        b.setContentIntent(navScreen).addAction(new Notification.Action.Builder(null, "Stop navigation", stop).build());
        return b.addAction(quitAction()).build();
    }

    /**
     * Main thread (onCreate, onStartCommand). Shows the usual notification, or a bare one if that cannot be
     * built: what counts for Android is that startForeground is called. False when Android refuses that itself.
     * When the "location" type is held already and Android refuses to grant it again (a call from the
     * background), the service keeps what it holds and only refreshes the notification, unless this start
     * promised Android a foreground service: then the call without the type is made, as the promise needs.
     */
    private boolean goForeground(boolean say) {
        boolean wasSure = fgLocationSure;
        try {
            synchronized (notificationLock) {
                Notification n;
                try {
                    shownConnected = isConnected();
                    shownUnpaired = !shownConnected && (savedDashUnpaired(this) || savedDashForgotPhone(this));
                    String[] nav = Osm.notificationLines();
                    shownNav = nav == null ? "" : nav[0] + "\n" + nav[1];
                    n = notification(shownConnected, shownUnpaired, nav);
                } catch (RuntimeException e) {
                    Log.w(TAG, "notification: " + e);
                    n = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Hodegos").build();
                }
                if (Build.VERSION.SDK_INT >= 29) {
                    boolean loc = false, keep = false;
                    if (wantsLocationType()) {
                        // Android 14 throws here when the app may not see the position right now (a start from the
                        // background), older versions when the permission went away meanwhile: then without it.
                        try {
                            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                            loc = true;
                        } catch (RuntimeException e) {
                            keep = Policy.keepTypesAfterRefusal(fgLocation, inForeground, owesForeground);
                            Log.i(TAG, (keep ? "foreground: keeping the types held: " : "foreground without the location type: ") + e.getClass().getSimpleName());
                        }
                    }
                    if (keep) {
                        // still in the foreground with the types it has; falling back would give the "location" type away
                        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, n);
                    } else {
                        if (!loc) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
                        fgLocation = loc;
                        fgLocationSure = Policy.locationSure(loc, App.screenVisible());
                    }
                } else startForeground(NOTIFICATION_ID, n);
                inForeground = true;
            }
            owesForeground = false;
            // lost with no screen visible: a navigation has nothing left that gives it positions, as when the last screen goes
            if (wasSure && !fgLocationSure) Osm.screensGone();
            return true;
        } catch (RuntimeException e) {      // permission revoked, or a start from the background the system does not allow
            if (say) logLine("cannot run in the foreground: " + e.getMessage());
            else Log.w(TAG, "cannot run in the foreground: " + e);
            return false;
        }
    }

    /**
     * Should the service hold the "location" type? For the parked spot (with any location permission). Never throws.
     * Also while an OpenStreetMap navigation is active or paused (with precise location), but for that it is not
     * taken on with no screen visible ({@link Policy#wantsLocation}).
     */
    private boolean wantsLocationType() {
        try {
            if (Build.VERSION.SDK_INT < 29) return false;
            return Policy.wantsLocation(ParkedSpot.enabled(this) && ParkedSpot.hasPermission(this), Osm.wantsLocation(this),
                    App.screenVisible(), fgLocation);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Main thread. Drops the "location" type when it should not be there any more (the user switched the parked
     * spot off, or the navigation ended), and takes it on when it should be and was not yet taken on with a screen visible. Taking it on
     * is done by starting the service again from the screen, which leads to startForeground in onStartCommand
     * (a screen is visible and the type is not sure yet, so the start makes the call):
     * Android 11 decides at the start of a service whether it may see the position, Android 12 and later look
     * again at each startForeground, and this does both. A refusal changes nothing: goForeground falls back to
     * connectedDevice alone, and the next screen tries again.
     */
    private void matchLocationType() {
        if (Build.VERSION.SDK_INT < 29 || destroyed || Config.userQuit(this)) return;      // after Quit nothing may start it again
        if (!wantsLocationType()) {
            if (fgLocation) goForeground(false);
            return;
        }
        if (fgLocationSure || !locationAllowedNow()) return;    // wait for a screen
        try { startService(new Intent(this, DashService.class)); }
        catch (RuntimeException e) { goForeground(false); }
    }

    /** May the service take on the "location" type now? With a screen visible, or for the parked spot with location allowed "all the time". */
    private boolean locationAllowedNow() {
        return Policy.mayTakeLocation(App.screenVisible(), ParkedSpot.enabled(this) && ParkedSpot.hasAlways(this), fgLocation);
    }

    /** Not synchronized on the service: this runs on the link's reader thread. */
    private void refreshNotification() {
        synchronized (notificationLock) {
            boolean c = isConnected(), u = !c && (savedDashUnpaired(this) || savedDashForgotPhone(this));
            boolean same = c == shownConnected && u == shownUnpaired;
            String[] nav = Osm.notificationLines();
            String navKey = nav == null ? "" : nav[0] + "\n" + nav[1];
            same = same && navKey.equals(shownNav);
            shownNav = navKey;
            if (same || destroyed) return;
            shownConnected = c;
            shownUnpaired = u;
            Notification n = notification(c, u, nav);
            try { getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, n); }
            catch (RuntimeException e) { Log.w(TAG, "notification: " + e); }
        }
    }

    // ---------------------------------------------------------------- state for the screens

    /** The current link, also while it is still connecting; null when there is none. */
    Dash dash() { return dash; }

    /** Connected and the opening exchange (device info, clock, settings, riding status) is done. */
    boolean isConnected() { Dash d = dash; return d != null && ready && d.link.isRunning(); }

    /** A connect is under way (socket, sync or opening exchange). */
    boolean isConnecting() { return attempt != null || (dash != null && !ready); }

    /** A connect the user asked for is waiting its turn, or any connect is under way. */
    boolean connectPending() { return manualQueued.get() > 0 || isConnecting(); }

    NavController nav() { return nav; }

    int battery() {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return 255;
            int l = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), s = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            return l < 0 || s <= 0 ? 255 : l * 100 / s;
        } catch (RuntimeException e) {
            return 255;
        }
    }

    private void setStatus(String s) {
        status = s;
        notifyState();
    }

    /** Runs on the link's reader thread: must not throw. */
    private void onState() {
        try {
            Dash d = dash;
            if (d == null) return;
            Proto.Prefs pr = d.baseline;
            if (pr != null) Config.setDashUnits(this, pr.dist, pr.temp);     // km or miles, Celsius or Fahrenheit: for previews and new designs
            rememberFacts(d);
            Proto.Riding r = d.riding;
            if (r != null && ready) noteKey(r.keyOn != 0);
            if (r != null && ready) noteSpeed(r.keyOn != 0, r.speed);
            refreshNotification();
        } catch (RuntimeException e) {
            Log.w(TAG, "state: " + e);
        }
        notifyState();
    }

    /**
     * The key as the riding poll sees it. On -> off is the moment the scooter was parked: the phone is still on
     * it (the dash keeps its Bluetooth up for a while after, and the phone may walk away meanwhile), so the
     * parked spot is saved now. Runs on the link's reader thread: ParkedSpot.record only queues the work.
     */
    private void noteKey(boolean on) {
        if (on) {
            boolean turnedOn = Policy.keyTurnedOn(keyWasOn, true);
            keyWasOn = keyOnSeen = true;
            parkedAtKeyOff = false;
            if (turnedOn) Osm.keyOn();
            if (turnedOn) resumePausedNav();        // the link may have stayed up through the stop: key on is the ride going on
            return;
        }
        moving = false;
        if (!keyWasOn) return;
        keyWasOn = false;
        parkedAtKeyOff = true;
        Osm.keyOff();
        ParkedSpot.record(this, DashService::notifyState);
    }

    /**
     * The speed as the riding poll sees it, with the key on: the first poll that shows the scooter riding after
     * one that did not takes a paused navigation up again (paused with the key left on: a ferry, a long jam).
     * No GPS listener runs while paused, so this and key on are what notice the ride going on.
     */
    private void noteSpeed(boolean keyOn, int kmh) {
        boolean was = moving, now = keyOn && Policy.riding(kmh);
        moving = now;
        if (now && !was) resumePausedNav();
    }

    /** Reader thread: only posts to the main thread, and only when a navigation is paused. Must not throw. */
    private void resumePausedNav() {
        try { Osm.dashConnected(this); }
        catch (RuntimeException e) { Log.w(TAG, "navigation resume: " + e.getClass().getSimpleName()); }
    }

    /** What was last written by {@link #rememberFacts}: this runs at every riding poll and must not write each time. */
    private static volatile String factsKept = "";

    /** Keep what the dash says about itself for a problem report made while it is off (Config.DASH_*). */
    private void rememberFacts(Dash d) {
        Proto.DeviceInfo i = d.info;
        if (i == null) return;
        Proto.Prefs pr = d.baseline;
        String fw = i.fwMajor + "." + i.fwMinor + " (sync " + d.syncFw + ")", proto = i.protoMajor + "." + i.protoMinor + ", hardware " + i.hw;
        String langs = dev.hodegos.report.ReportBuilder.languageList(i.langBits), name = pr == null || pr.name == null ? "" : pr.name;
        String all = i.model + "|" + fw + "|" + proto + "|" + i.maxSpeed + "|" + langs + "|" + name;
        if (all.equals(factsKept)) return;
        factsKept = all;
        Config.p(this).edit().putString(Config.DASH_MODEL, i.model).putString(Config.DASH_FW, fw).putString(Config.DASH_PROTO, proto)
                .putInt(Config.DASH_MAX_SPEED, i.maxSpeed).putString(Config.DASH_LANGS, langs).putString(Config.DASH_USER_NAME, name).apply();
    }

    /** True / false, or null when the phone does not say (no Bluetooth, or not allowed to ask). */
    static Boolean bluetoothOn(Context c) {
        try {
            BluetoothManager m = (BluetoothManager) c.getApplicationContext().getSystemService(BLUETOOTH_SERVICE);
            BluetoothAdapter a = m == null ? null : m.getAdapter();
            return a == null ? null : a.isEnabled();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- connection

    private BluetoothAdapter adapter() { return ((BluetoothManager) getSystemService(BLUETOOTH_SERVICE)).getAdapter(); }

    /** A connect the user asked for (picker, pairing, Home): off the caller's thread, five tries. */
    private void connectAsync(String address, long delayMs) {
        if (address == null || destroyed) return;
        Dash cur = dash;
        // A try that was cancelled (Disconnect, then Connect at once) is still winding down: it is not "already
        // connecting". This request is queued behind it instead of being dropped.
        Attempt a = attempt;
        if (a != null && a.cancelled) a = null;
        boolean ending = a == null && attempt != null;
        if (cur != null && address.equals(dashAddress) && !ending) {       // connected to it, or connecting: nothing to do
            if (a != null) a.bt.tries = BtTransport.TRIES_MANUAL;
            logLine("already " + (isConnected() ? "connected" : "connecting"));
            return;
        }
        if (a != null && a.address.equals(address)) {           // an automatic try to the same dash is at its socket: let it try longer
            a.bt.tries = BtTransport.TRIES_MANUAL;
            logLine("already connecting");
            return;
        }
        manualQueued.incrementAndGet();     // from now until it has run, auto-connect stays out of the way
        try {
            conn.execute(() -> {
                try {
                    if (delayMs > 0) Thread.sleep(delayMs);
                    // the user may have chosen Disconnect or Quit while this waited
                    if (destroyed || Config.userDisconnected(this) || Config.userQuit(this)) {
                        logLine("connect dropped: disconnected meanwhile");
                        return;
                    }
                    connect(adapter().getRemoteDevice(address), false);
                } catch (InterruptedException ignored) {
                } catch (Exception e) {
                    logLine("connect failed: " + e.getMessage());
                } finally {
                    manualQueued.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {            // service is stopping
            manualQueued.decrementAndGet();
        }
    }

    /**
     * Open the link to this dash. One connect at a time (the picker and auto-connect
     * must not open two links). auto = one socket try and nothing if a link exists; otherwise five tries, and
     * an automatic try to another device that is in the way is cancelled rather than waited for. A request
     * for the dash that is already connected changes nothing.
     */
    void connect(BluetoothDevice d, boolean auto) throws Exception {
        final String addr = d.getAddress();
        Attempt joined = null;
        if (!auto) {
            Attempt a = attempt;
            if (a != null && !a.cancelled) {            // a cancelled try is neither joined nor in the way: it is ending
                if (a.address.equals(addr)) { a.bt.tries = BtTransport.TRIES_MANUAL; joined = a; }   // same dash: that try goes on as ours
                else if (a.auto) a.cancel();                                                         // in the way: do not wait behind it
            }
        }
        synchronized (connLock) {
            if (destroyed) throw new IOException("app closed");
            Dash old = dash;
            if (old != null && (auto || addr.equals(dashAddress))) return;      // already connected to it (a try that was running has finished)
            if (old != null) old.close();
            ready = false;
            String name;
            try { name = d.getName(); } catch (SecurityException e) { name = null; }
            // the try we joined already used some of the five socket connects: the user does not wait for five more
            int tries = auto ? BtTransport.TRIES_AUTO : BtTransport.TRIES_MANUAL;
            if (joined != null && joined.failedAtSocket) tries = Math.max(1, tries - joined.bt.made);
            Attempt me = new Attempt(addr, auto, new BtTransport(d, tries));
            attempt = me;
            if (!auto) setStatus("Connecting to " + (name == null ? "the dash" : name) + "\u2026");
            try {
                try { me.bt.open(); }
                catch (IOException e) { me.failedAtSocket = true; throw e; }
                Dash[] self = new Dash[1];
                Dash nd = new Dash(me.bt, new Dash.Events() {
                    @Override public void log(String msg) { logLine(msg); }
                    @Override public void onState() { DashService.this.onState(); }
                    @Override public void onClosed(String why) { closed(self[0], why); }
                });
                self[0] = nd;
                nd.battery = this::battery;
                me.dash = nd;
                dashAddress = addr;
                dash = nd;
                notifyState();
                if (destroyed || me.cancelled) {     // onDestroy or a manual connect came while the socket connected
                    nd.close();
                    throw new IOException(destroyed ? "app closed" : "connect canceled");
                }
                try {
                    nd.connect();           // sync, device info, clock (PHONE_STATE), settings, riding status
                } catch (Exception e) {
                    nd.close();             // frees the socket if the link is still up; closed() resets dash and status
                    throw e;
                }
                nd.startRidingPoll();
                ready = true;
                NotificationRouter.rebindIfSilent(this);        // directions and calls need the listener: make sure it is connected
                // The link may have gone down while the opening exchange ended: closed() has then cleared dash
                // (and ready, which the line above just set again), or is about to. No "connected" on a dead link.
                if (dash != nd || !nd.link.isRunning()) {
                    ready = false;
                    nd.close();
                    throw new IOException("the link dropped while connecting");
                }
            } catch (Exception e) {
                noteConnectFailed(me, e);
                if (dash == null && !auto) setStatus(Config.userDisconnected(this) ? "Disconnected (tap Connect)" : "Not connected");
                if (!auto) ensureAuto();    // the user's connect failed: the timer keeps looking (unless they disconnected)
                throw e;
            } finally {
                attempt = null;
                attemptEndedAt = android.os.SystemClock.elapsedRealtime();
            }
            autoBackoff.reset();
            linkUps.reset();
            knowsPhone(addr);
            cancelAutoAlarm(this);          // connected: no try to wake the phone for
            if (addr.equals(saveWhenConnected)) {
                saveWhenConnected = null;
                Config.setLastDash(this, addr);
            }
            Config.p(this).edit().putLong(Config.LAST_CONNECT_AT, System.currentTimeMillis()).apply();
            onState();
            nav.poke();                     // navigation was running when the link came (back) up: show it now
            try { Osm.dashConnected(this); }    // a paused navigation goes on with the key on
            catch (RuntimeException e) { Log.w(TAG, "navigation resume: " + e.getClass().getSimpleName()); }
            Faces.sendPending(this);        // designs the user asked to send "at the next connect"
            WeatherFeed.refresh(this, false);
        }
    }

    /**
     * For a problem report: when and why a connect last failed, kept apart from the last disconnect (a link
     * that was up and went down). Not recorded: a try that was cancelled, and an automatic try that found no
     * dash to open a socket to, which is simply what waiting for the key looks like.
     */
    private void noteConnectFailed(Attempt a, Exception e) {
        try {
            if (a.cancelled || destroyed || (a.auto && a.failedAtSocket)) return;
            String why = String.valueOf(e.getMessage()), drop = a.dropWhy;
            if (drop != null && !drop.isEmpty() && !drop.equals("closed by app")) why += " (link: " + drop + ")";
            Config.p(this).edit().putLong(Config.LAST_CONNECT_FAILED_AT, System.currentTimeMillis())
                    .putString(Config.LAST_CONNECT_FAILED_WHY, (a.failedAtSocket ? "no socket: " : "") + why).apply();
        } catch (RuntimeException ignored) {
        }
    }

    /** The user chose Disconnect: close the link and leave it closed until they choose Connect. */
    void disconnect() {
        Config.setUserDisconnected(this, true);
        lostToBluetoothOff = false;
        synchronized (autoLock) { if (autoNext != null) autoNext.cancel(false); }      // nothing looks for the dash until Connect
        cancelAutoAlarm(this);
        holdAutoWake(this, false);
        Attempt a = attempt;
        if (a != null) a.cancel();
        Dash cur = dash;
        if (cur != null) cur.close();
        else {
            setStatus("Disconnected (tap Connect)");
            scheduleAuto(Policy.REST_AFTER_MS);     // no try, only the look whether to stop (with a link up, closed() sets it)
        }
        refreshNotification();
    }

    /**
     * A Dash closed; only the current one changes the state (a late close of an old one must not drop the new).
     * Runs on whatever thread noticed (reader, sender, poll, a screen): must never throw.
     */
    private void closed(Dash which, String why) {
        try {
            logLine("disconnected: " + why);
            if (which == null || dash != which) return;
            boolean wasUp = ready;
            // For a problem report: when and why a link that was up went down. One that closed during its sync or
            // opening exchange is a failed connect: connect() records that, with this reason, and the last real
            // disconnect stays as it is.
            if (wasUp) {
                try {
                    Config.p(this).edit().putLong(Config.LAST_DISCONNECT_AT, System.currentTimeMillis())
                            .putString(Config.LAST_DISCONNECT_WHY, why == null ? "" : why).apply();
                } catch (RuntimeException ignored) {}
            } else {
                Attempt a = attempt;
                if (a != null && a.dash == which) a.dropWhy = why;
            }
            idleSince = SystemClock.elapsedRealtime();      // before dash = null: a tick right now must not take the ride for idle time
            dash = null;
            dashAddress = null;
            ready = false;
            if (wasUp) lostToBluetoothOff = Boolean.FALSE.equals(bluetoothOn(this)) && !Config.userDisconnected(this);
            weatherAlarm(this, -1);
            // Parked spot: a link that was up is gone. If the key was on during it and the spot was not already
            // saved at key off (the better moment), save it now. A link that only ever saw the key off (it came
            // up again after parking, or the service was restarted then) saves nothing: the phone is walking away
            // from a spot that is already right. Queued only; a failure there never comes back here.
            if (wasUp && dev.hodegos.geo.Parking.saveAtDrop(keyOnSeen, parkedAtKeyOff)) {
                Osm.keyOff();
                ParkedSpot.record(this, DashService::notifyState);
            }
            keyWasOn = false;
            keyOnSeen = false;
            parkedAtKeyOff = false;
            moving = false;
            if (ownsShared()) {             // not when a newer service instance has taken over meanwhile
                GATE.reset();               // every task on that link is gone with it (and the wake lock)
                NotificationRouter.RULES.reset(false);      // and so is a call the dash was told about
            }
            boolean byUser = false;
            try { byUser = Config.userDisconnected(this); } catch (RuntimeException ignored) {}
            status = byUser ? "Disconnected (tap Connect)" : "Not connected (" + why + ")";
            refreshNotification();
            // closed by the user: no timer runs, so one tick is set for the moment the service may stop
            if (!destroyed && byUser) scheduleAuto(Policy.REST_AFTER_MS + 1000);
            // A link that worked dropped: look again soon (a glitch), then the timer backs off (key off).
            // A connect that never got through does not start the waiting times over: that would page for ever.
            if (!destroyed && !byUser && wasUp) kickAuto(5000);
        } catch (Throwable t) {
            Log.w(TAG, "closed: " + t);
        }
        notifyState();
    }

    /**
     * Reconnect to the last dash on its own: when the dash's Bluetooth link comes up (key on, see
     * {@link AclReceiver}), when Bluetooth is switched on, and on a timer that waits longer after each failed
     * try (30 s, 60 s, 2 min, then every 5 min) and starts over at each of those events.
     */
    private void startAutoConnect() {
        btStateRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                try {
                    if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) {
                        kickAuto(3000);
                        lostToBluetoothOff = false;     // after the kick, which starts the idle time over
                    }
                    notifyState();          // Home says "Bluetooth off" while it is
                } catch (RuntimeException e) {
                    Log.w(TAG, "bluetooth state: " + e);
                }
            }
        };
        registerReceiver(btStateRx, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        clockRx = new BroadcastReceiver() {     // the phone's clock or time zone was set: the dash's clock follows
            @Override public void onReceive(Context c, Intent i) {
                Dash d = dash;
                if (d != null && isConnected()) d.sendClock();
            }
        };
        IntentFilter clock = new IntentFilter(Intent.ACTION_TIME_CHANGED);
        clock.addAction(Intent.ACTION_TIMEZONE_CHANGED);
        registerReceiver(clockRx, clock);
        if (Build.VERSION.SDK_INT >= 36) {
            bondRx = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    try { bondNews(i); }
                    catch (RuntimeException e) { Log.w(TAG, "pairing state: " + e); }
                }
            };
            IntentFilter bond = new IntentFilter(ACTION_KEY_MISSING);
            bond.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            registerReceiver(bondRx, bond, Context.RECEIVER_EXPORTED);      // Bluetooth is an app of its own, not "the system"
        }
        kickAuto(2000);
        autoTimer.scheduleWithFixedDelay(() -> {
            try { if (isConnected()) WeatherFeed.refresh(this, false); }
            catch (RuntimeException e) { Log.w(TAG, "weather timer: " + e); }
        }, WeatherFeed.PERIOD_MS, WeatherFeed.PERIOD_MS, TimeUnit.MILLISECONDS);
    }

    /** Android 16+: the saved dash no longer knows this phone, or its pairing on the phone changed. Main thread. */
    private void bondNews(Intent i) {
        BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        String addr = d == null ? null : d.getAddress();
        if (addr == null || !addr.equals(Config.lastDash(this))) return;
        if (!ACTION_KEY_MISSING.equals(i.getAction())) knowsPhone(addr);     // removed or made anew: a new start
        else if (!isConnected() && !addr.equals(forgotPhone)) {
            forgotPhone = addr;
            logLine("the dash no longer knows this phone: it has to be paired again");
        }
        refreshNotification();
        notifyState();
    }

    /** Something says the dash may be reachable now: try in delayMs and start the waiting times over. */
    private void kickAuto(long delayMs) {
        synchronized (autoLock) {
            autoBackoff.reset();
            kicks++;
            eventTry = true;
            idleSince = SystemClock.elapsedRealtime();
            // The timer stands still while the phone sleeps and the alarm behind it comes 13 s from now at the
            // earliest: for these few seconds and the try itself the phone stays awake (autoTick lets it go).
            if (!destroyed && alarmUseful()) holdAutoWake(this, true);
            scheduleAuto(delayMs);
        }
    }

    /** Make sure a timer tick is coming (after a link the user had closed, none is). */
    private void ensureAuto() {
        synchronized (autoLock) {
            if (destroyed || (autoNext != null && !autoNext.isDone())) return;
            scheduleAuto(nextAutoDelay());
        }
    }

    /** 30 s while one of the app's screens is visible, else the back-off's next step (Policy.autoRetryDelayMs). */
    private long nextAutoDelay() { return Policy.autoRetryDelayMs(App.screenVisible(), AUTO_RETRY_MS[0], autoBackoff); }

    private void scheduleAuto(long delayMs) {
        synchronized (autoLock) {
            if (destroyed) return;
            if (autoNext != null) autoNext.cancel(false);
            try { autoNext = autoTimer.schedule(this::autoTick, delayMs, TimeUnit.MILLISECONDS); }
            catch (RejectedExecutionException ignored) { return; }      // service is stopping
            // The executor's clock stands still while the phone sleeps: an alarm runs the tick if it has not
            // by then. Not while a try could do nothing anyway (Bluetooth off, no dash chosen, the dash not paired
            // any more, or not knowing this phone): switching Bluetooth on, choosing or pairing a dash starts the timer again. Then only one
            // alarm is set, for the moment the service may stop (Policy.tickAlarmMs).
            // Once the timer waits its longest (every 5 min) and no screen is visible, the alarm is set no sooner
            // than 15 minutes ahead (Policy.autoAlarmDelayMs): each tick the timer does run moves it on, so on a
            // sleeping phone, where the timer stands still, a try wakes it at most every 15 minutes. That is
            // enough for a backup: key on is seen by the manifest receiver (AclReceiver), which is the main way in.
            long alarm = Policy.tickAlarmMs(alarmUseful() && !savedDashForgotPhone(this), delayMs, App.screenVisible(), AUTO_RETRY_MS[AUTO_RETRY_MS.length - 1],
                    toRestMs());
            if (alarm >= 0) setAutoAlarm(this, alarm);
            else cancelAutoAlarm(this);
        }
    }

    /** From now until the service may stop; below 0 when that moment is past. */
    private long toRestMs() { return Policy.restAfterMs(lostToBluetoothOff) - (SystemClock.elapsedRealtime() - idleSince); }

    private boolean alarmUseful() {
        try {
            return Config.lastDash(this) != null && !Config.userDisconnected(this) && hasBtPermission(this)
                    && !Boolean.FALSE.equals(bluetoothOn(this)) && !savedDashUnpaired(this);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** The backup alarm: run the tick now, whatever the executor's timer thinks the time is. Main thread. */
    private void onAutoAlarm() {
        if (isConnected()) return;
        holdAutoWake(this, true);           // until the tick has run (autoTick lets it go), AUTO_WAKE_MS at most
        synchronized (autoLock) {
            if (destroyed) { holdAutoWake(this, false); return; }
            if (autoNext != null) autoNext.cancel(false);
            // A tick that is running right now schedules the next one when it ends and replaces this one.
            try { autoNext = autoTimer.schedule(this::autoTick, 0, TimeUnit.MILLISECONDS); }
            catch (RejectedExecutionException e) { holdAutoWake(this, false); }
        }
    }

    private void autoTick() {
        int before;
        // The look whether to stop comes before the try: the try takes up to a quarter of a minute, and the Bluetooth
        // link it may bring up for a moment would start a service that has just stopped again.
        boolean stop, event;
        synchronized (autoLock) {
            before = kicks;
            event = eventTry;
            eventTry = false;
            stop = !destroyed && restNow();
            if (stop) holdAutoWake(this, false);        // under the lock: a kick right after this one takes it again
        }
        if (stop) return;
        try {
            // a dash that no longer knows this phone is tried at an event (key on), in case it does after all, and not
            // on the timer: each try may bring up Android's own message about it
            if (event || !savedDashForgotPhone(this)) tryAutoConnect();
        } catch (Throwable t) {             // never let the timer die
            Log.w(TAG, "auto-connect: " + t);
        }
        try {
            synchronized (autoLock) {
                long again = linkUps.tryEnded(SystemClock.elapsedRealtime(), isConnected() || kicks != before);
                if (destroyed || kicks != before) return;       // something asked for an early try meanwhile: that one is scheduled
                if (again >= 0 && !Config.userDisconnected(this)) {
                    logLine("dash Bluetooth link came up during the try: trying again");
                    kickAuto(again);
                    return;
                }
                if (restNow()) return;
                // connected: closed() starts the timer again. Disconnected by the user: Connect does (a connect
                // that fails calls ensureAuto, one that works ends in closed() one day).
                if (isConnected()) cancelAutoAlarm(this);
                else if (Config.userDisconnected(this)) scheduleAuto(Policy.REST_AFTER_MS);    // no try, only the look whether to stop
                else {
                    // the next try, but not later than the moment the service may stop: without this the look
                    // whether to stop waits for the next try, which can be minutes after the rule's time
                    long toRest = toRestMs() + 500;
                    long next = nextAutoDelay();
                    scheduleAuto(toRest > 0 ? Math.min(next, Math.max(1000, toRest)) : next);
                }
            }
        } finally {
            boolean another;
            synchronized (autoLock) { another = kicks != before; }
            if (!another) holdAutoWake(this, false);        // else it is held for the try that comes next
        }
    }

    /**
     * The dash has been away long enough (Policy.rest): the service stops, and its notice goes with it. Nothing
     * runs while the scooter is parked; {@link AclReceiver} starts the service again at key on, and so does
     * opening the app. Not the same as Quit: that one stays stopped at key on.
     */
    private boolean restNow() {
        long after = Policy.restAfterMs(lostToBluetoothOff);       // read before idleSince: Bluetooth coming on sets that first
        if (resting || isConnected() || dash != null || attempt != null || autoTrying) return false;
        boolean busy = pairingNow() || manualQueued.get() > 0;
        busy |= Osm.active() || Osm.mayAutoResume();       // a pause that waits for Resume needs no service
        if (!Policy.rest(SystemClock.elapsedRealtime() - idleSince, after, App.screenVisible(), busy)) return false;
        resting = true;
        rested = true;
        logLine("no dash for " + after / 60_000 + " minutes: stopping until key on");
        cancelAutoAlarm(this);
        final int decidedAt = kicks;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                if (destroyed) return;
                // a screen, a connect or the key that came in between keeps the service
                boolean kicked;
                synchronized (autoLock) { kicked = kicks != decidedAt; }
                if (kicked || isConnected() || attempt != null || App.screenVisible()) {
                    resting = false;
                    rested = false;
                    // the tick that decided may not have returned yet, so not ensureAuto(): it would take that one for the next
                    if (!kicked) scheduleAuto(nextAutoDelay());
                    return;
                }
                stopSafely();
            } catch (RuntimeException e) {
                Log.w(TAG, "rest: " + e);
            }
        });
        return true;
    }

    /** The saved dash's Bluetooth link came up: the key, or the echo of our own connect ({@link LinkUps}). */
    private void onDashLinkUp() {
        if (destroyed || pairingNow() || manualQueued.get() > 0) return;     // the user's own connect is on its way
        synchronized (autoLock) {       // autoTick asks linkUps with it held, after its try: the event is seen by one of the two
            Attempt a = attempt;
            boolean auto = autoTrying || a != null && a.auto;
            if (!auto && (dash != null || a != null)) return;
            long now = SystemClock.elapsedRealtime(), ended = attemptEndedAt;
            // Our own try brings that link up as well, and the broadcast may arrive just after the try has failed
            long in = linkUps.up(now, auto, ended == 0 ? -1 : now - ended);
            if (in < 0) return;         // looked at when the try has ended, or often enough: the timer goes on at its own pace
            logLine("dash Bluetooth link is up: connecting");
            kickAuto(in);
        }
    }

    private void tryAutoConnect() {
        if (destroyed || dash != null || attempt != null || autoTrying) return;
        String addr = Config.lastDash(this);
        if (addr == null || Config.userDisconnected(this) || !hasBtPermission(this)) return;
        BluetoothAdapter a = adapter();
        if (a == null || !a.isEnabled()) return;
        BluetoothDevice dev = a.getRemoteDevice(addr);
        boolean bonded, pairing = pairingNow(), queued = manualQueued.get() > 0;
        try { bonded = dev.getBondState() == BluetoothDevice.BOND_BONDED; }
        catch (RuntimeException e) { bonded = false; }
        refreshNotification();              // the "Not paired" notice comes and goes with the pairing
        if (!Policy.autoConnectAllowed(bonded, pairing, queued)) {
            // A connect to a dash the phone is not paired with would start a pairing of its own, in the middle
            // of the user's pairing or out of the blue after they removed the dash in the phone's settings.
            if (!bonded && !pairing && !queued && dash == null && attempt == null) {
                String s = "Not connected (the dash is not paired with this phone)";
                if (!s.equals(status)) { logLine("auto-connect: the saved dash is not paired with this phone"); setStatus(s); }
            }
            return;
        }
        autoTrying = true;
        try {
            connect(dev, true);
            if (isConnected()) logLine("auto-connected");
        } catch (Exception e) {
            if (dash == null && attempt == null) setStatus("Not connected (waiting for the dash: key ON)");
        } finally {
            autoTrying = false;
        }
    }

    // ---------------------------------------------------------------- find my scooter

    static final String NOT_CONNECTED_FIND = "Not connected to your dash. Stay in range and try soon after key off.";

    /**
     * Blink the scooter's lights for about 10 s (PULSE_LIGHT on, then off). The dash only does this
     * with the key off; with the key on it answers INVALID_STATE. progress gets the text to show (any thread).
     */
    void findScooter(Consumer<String> progress) {
        if (findBusy) return;
        findBusy = true;
        Thread t = new Thread(() -> {
            try {
                Dash d = dash;
                if (d == null || !isConnected()) { progress.accept(NOT_CONNECTED_FIND); return; }
                Proto.Cmd r = null;
                String failed = "No answer from the dash.";
                try { r = d.request(Proto.pulseLight(true), 5000); }
                catch (IOException e) { failed = "Could not reach the dash: " + e.getMessage(); }
                if (r == null) {
                    progress.accept(failed);
                    d.lightsOffAfterAll();
                    progress.accept(failed);        // again: a tap meanwhile did nothing but show "Asking the dash"
                    return;
                }
                String st = Proto.statusName(r.status());
                logLine("find my scooter: " + st);
                if (r.status() == Proto.ST_INVALID_STATE) {
                    progress.accept("This works only with the key off.");
                    return;
                }
                if (r.status() != Proto.ST_OK) { progress.accept("The dash answered \"" + st.toLowerCase(Locale.US).replace('_', ' ') + "\"."); return; }
                progress.accept("Lights blinking for 10 seconds\u2026");
                try { Thread.sleep(10_000); } catch (InterruptedException ignored) {}
                Proto.Cmd off = d.request(Proto.pulseLight(false), 5000);
                progress.accept(off != null && off.status() == Proto.ST_OK ? "Done." : "Done. The dash did not confirm the lights are off.");
            } catch (Exception e) {
                progress.accept("Could not reach the dash: " + e.getMessage());
            } finally {
                findBusy = false;
            }
        }, "hodegos-find");
        t.setDaemon(true);
        t.start();
    }

}
