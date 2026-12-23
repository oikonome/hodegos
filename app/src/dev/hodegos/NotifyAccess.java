package dev.hodegos;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/**
 * Asking for notification access the short way. Instead of sending the user to Android's "Notification
 * access" list to find Hodegos and switch it on, the paired dash is registered with Android as this app's
 * companion device (CompanionDeviceManager), and an app with a companion device may ask for notification
 * access with a system dialog: "Allow". The first time Android shows two questions in a row: may Hodegos
 * manage the dash, then may it read notifications. Later only the second.
 *
 * The association is made for the saved dash only: a filter on its Bluetooth address and "single device",
 * which makes Android look among the devices the phone is already paired with, so it works with the key off.
 * Nothing else is asked of the association: no extra permissions, and connecting to the dash
 * does not depend on it.
 *
 * Whenever this cannot work, the settings page opens instead: the phone has no companion-device support,
 * no dash is paired yet, Bluetooth is off or not allowed, the user says no to the first question, or Android
 * reports an error. On Android 11+ that is Hodegos's own page under notification access, else the list.
 *
 * API levels: CompanionDeviceManager, AssociationRequest, BluetoothDeviceFilter,
 * requestNotificationAccess, getAssociations and associate(request, callback, handler) with
 * Callback.onDeviceFound exist since 26 (the app's minimum). From 33: associate(request, executor, callback),
 * Callback.onAssociationPending / onAssociationCreated and getMyAssociations. ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS: 30.
 */
final class NotifyAccess {
    private NotifyAccess() {}

    private static final String TAG = DashService.TAG;
    /**
     * Request code of Android's "may Hodegos manage this device" dialog. Every screen that calls {@link #request} passes its onActivityResult on.
     * Not {@link Pairing#REQ_ENABLE}'s: the setup screen passes its results to both.
     */
    static final int REQ_ASSOCIATE = 7302;
    /** Said next to every button that starts this. */
    static final String HOW = "If a settings page opens, switch on \"Hodegos\" there and come back.";

    /**
     * A request is running (main thread only): from "Allow" until Android's first question is answered, the
     * settings page was opened instead, or Android did not answer in time. While it runs, another tap on
     * "Allow" does nothing (two association requests would put two dialogs up).
     */
    private static boolean pending;
    /** When {@link #request} last ran (elapsed time), and how soon after that another tap is taken for the same tap. */
    private static long lastRequestAt = -10_000;
    private static final long DOUBLE_TAP_MS = 700;
    /** Counts requests, so a late callback of an earlier one is told apart. */
    private static int generation;
    /**
     * The screen the request runs for. Held weakly, and not by the callback given to Android (which Android
     * may keep): no screen is kept alive. When the screen is made anew while Android's question is up (the
     * phone was turned), the new one takes over in {@link #onActivityResult}.
     */
    private static java.lang.ref.WeakReference<Activity> target = new java.lang.ref.WeakReference<>(null);
    private static final Handler main = new Handler(Looper.getMainLooper());
    /** No answer from Android to an association request after this long: the settings page it is. */
    private static final long ASSOCIATE_TIMEOUT_MS = 25_000;
    private static final Runnable timeout = () -> {
        if (!pending) return;
        Activity a = live();
        end();
        Log.i(TAG, "notification access: no answer to the companion request");
        if (a != null) openSettings(a);
    };

    /** The request's screen if it can still show something, else null. */
    private static Activity live() {
        Activity a = target.get();
        return a == null || a.isFinishing() || a.isDestroyed() ? null : a;
    }

    /** Said where this phone cannot give the access at all. */
    static final String IMPOSSIBLE = "This phone does not allow notification access.";

    /** Can this phone give the access? (Policy.notificationAccessPossible) */
    static boolean possible(Context c) {
        ActivityManager am = c.getSystemService(ActivityManager.class);
        return dev.hodegos.proto.Policy.notificationAccessPossible(Build.VERSION.SDK_INT, am != null && am.isLowRamDevice());
    }

    /** Ask for notification access: the system dialog where possible, else the settings page. Main thread. */
    static void request(Activity a) {
        if (Config.notificationAccess(a)) return;
        // One at a time: a second tap while Android prepares or shows its question is ignored. A request whose
        // screen is gone without an answer (finished under the dialog) does not block the next one.
        if (pending && live() != null) return;
        // ...and a double tap is one tap, also where no request is kept open (the dash is already this app's
        // companion device and Android's dialog is asked for directly)
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastRequestAt < DOUBLE_TAP_MS) return;
        lastRequestAt = now;
        end();
        if (!possible(a)) {
            new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Not possible on this phone")
                    .setMessage(IMPOSSIBLE + " Google Maps directions, calls and texts cannot show on the dash. Navigation with OpenStreetMap can.")
                    .setPositiveButton("OK", null).show();
            return;
        }
        try {
            if (dialog(a)) return;
        } catch (RuntimeException e) {                  // whatever a phone maker's Android does here: the settings page still works
            Log.w(TAG, "notification access: " + e.getClass().getSimpleName());
        }
        end();
        openSettings(a);
    }

    /** Android's settings: Hodegos's own page under notification access (Android 11+), else the list of apps, else the settings. */
    static void openSettings(Activity a) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                a.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                        .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, component(a).flattenToString()));
                return;
            } catch (RuntimeException ignored) {        // some phones have no such page
            }
        }
        try { a.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
        catch (RuntimeException e) {
            try { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) {}
        }
    }

    private static ComponentName component(Context c) { return new ComponentName(c, NotificationRouter.class); }

    private static void end() {
        pending = false;
        generation++;
        target.clear();
        main.removeCallbacks(timeout);
    }

    /** Android's answers to one association request. Knows its request by number only: it must not hold a screen. */
    private static final class Answers extends CompanionDeviceManager.Callback {
        private final int gen;
        Answers(int gen) { this.gen = gen; }
        private boolean current() { return pending && gen == generation; }
        /** Android 8 to 12: the dialog to show. */
        @Override public void onDeviceFound(IntentSender chooser) { if (current()) show(chooser); }
        /** Android 13+: the same under its new name. */
        @Override public void onAssociationPending(IntentSender chooser) { if (current()) show(chooser); }
        /**
         * Android 13+: the user said yes (onActivityResult says so too; whichever comes first asks for the access).
         * With the screen gone (it is being made anew), onActivityResult of the new one does it.
         */
        @Override public void onAssociationCreated(AssociationInfo info) {
            Activity a = current() ? live() : null;
            if (a != null) associatedNow(a);
        }
        @Override public void onFailure(CharSequence error) {
            if (!current()) return;
            Activity a = live();
            end();
            Log.i(TAG, "notification access: no companion association");     // the reason may name the device: not logged
            if (a != null) openSettings(a);
        }
    }

    /** True when a system dialog is on its way (or a result is awaited); false = use the settings page. */
    private static boolean dialog(Activity a) {
        if (!a.getPackageManager().hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) return false;
        String addr = Config.lastDash(a);
        if (addr == null || !DashService.hasBtPermission(a)) return false;
        CompanionDeviceManager cdm = a.getSystemService(CompanionDeviceManager.class);
        if (cdm == null) return false;
        if (associated(cdm, addr)) return ask(a, cdm);
        // Android looks for a single device among the paired ones: only a dash the phone is paired with, with Bluetooth on
        BluetoothManager bm = (BluetoothManager) a.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm == null ? null : bm.getAdapter();
        if (ad == null || !ad.isEnabled() || ad.getRemoteDevice(addr).getBondState() != BluetoothDevice.BOND_BONDED) return false;
        AssociationRequest req = new AssociationRequest.Builder()
                .addDeviceFilter(new BluetoothDeviceFilter.Builder().setAddress(addr).build())
                .setSingleDevice(true).build();
        pending = true;
        target = new java.lang.ref.WeakReference<>(a);
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, ASSOCIATE_TIMEOUT_MS);
        CompanionDeviceManager.Callback cb = new Answers(generation);
        if (Build.VERSION.SDK_INT >= 33) cdm.associate(req, a.getApplicationContext().getMainExecutor(), cb);
        else cdm.associate(req, cb, main);
        return true;
    }

    private static void show(IntentSender chooser) {
        main.removeCallbacks(timeout);          // from here on the user decides, in their own time
        Activity a = live();
        if (a == null) { end(); return; }
        try {
            a.startIntentSenderForResult(chooser, REQ_ASSOCIATE, null, 0, 0, 0);
        } catch (IntentSender.SendIntentException | RuntimeException e) {
            end();
            openSettings(a);
        }
    }

    /**
     * Pass every onActivityResult of a screen that calls {@link #request} through here. True when it was ours.
     * The screen that gets the result is the one to go on with, whichever screen object asked: Android makes
     * the screen anew when the phone is turned while its question is up, and hands the answer to the new one.
     */
    static boolean onActivityResult(Activity a, int code, int result) {
        if (code != REQ_ASSOCIATE) return false;
        if (!pending) return true;              // already dealt with (onAssociationCreated came first), or the app was restarted meanwhile
        target = new java.lang.ref.WeakReference<>(a);
        if (result == Activity.RESULT_OK) associatedNow(a);
        else {
            // "Don't allow" on the first question. The access itself can still be given by hand: say where.
            end();
            if (!Config.notificationAccess(a) && !a.isFinishing() && !a.isDestroyed()) openSettings(a);
        }
        return true;
    }

    /** The dash is this app's companion device now: ask for the access (once, though two callbacks report it). */
    private static void associatedNow(Activity a) {
        if (!pending) return;
        end();
        if (a.isFinishing() || a.isDestroyed() || Config.notificationAccess(a)) return;
        try {
            CompanionDeviceManager cdm = a.getSystemService(CompanionDeviceManager.class);
            if (cdm != null && ask(a, cdm)) return;
        } catch (RuntimeException e) {
            Log.w(TAG, "notification access: " + e.getClass().getSimpleName());
        }
        openSettings(a);
    }

    /** The system's "Allow Hodegos to access notifications?" dialog. False when Android would not show it. */
    private static boolean ask(Activity a, CompanionDeviceManager cdm) {
        try {
            cdm.requestNotificationAccess(component(a));
            return true;
        } catch (RuntimeException e) {          // "no association", or a phone whose Android left this out
            Log.w(TAG, "notification access dialog: " + e.getClass().getSimpleName());
            return false;
        }
    }

    /** Is the dash already this app's companion device? */
    @SuppressWarnings("deprecation")
    private static boolean associated(CompanionDeviceManager cdm, String addr) {
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                for (AssociationInfo i : cdm.getMyAssociations())
                    if (i.getDeviceMacAddress() != null && addr.equalsIgnoreCase(i.getDeviceMacAddress().toString())) return true;
                return false;
            }
            for (String s : cdm.getAssociations()) if (addr.equalsIgnoreCase(s)) return true;
        } catch (RuntimeException ignored) {
        }
        return false;
    }
}
