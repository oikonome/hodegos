package dev.hodegos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

/**
 * Asking for runtime permissions in one place. Android stops showing its question after the user has
 * denied a permission (twice, or once with "Don't ask again"): a request then returns "denied" at once and
 * the button seems dead. Hodegos notices that (denied, Android says there is nothing to explain, and the
 * answer came back at once, without a dialog) and from then on sends the user to the app's page in the
 * system settings, with a sentence saying what to do there. A dialog the user only dismissed (back, a tap
 * outside) also comes back "denied, nothing to explain", but not at once: that is not taken for blocked
 * (Policy.permissionBlocked). A phone slow to say no would slip through that, so the denials with nothing to
 * explain are also counted per permission (kept across runs): the second in a row counts as blocked, a grant
 * or a denial Android would explain starts the count over. Also: is Location switched on (Android 8 to 11 need it to find Bluetooth devices).
 */
final class Perms {
    private Perms() {}

    private static String key(String perm) { return "perm_blocked_" + perm; }

    private static String countKey(String perm) { return "perm_denied_" + perm; }

    /** When requestPermissions was last called (elapsed time; 0 = not in this run of the app). */
    private static volatile long askedAt;

    static boolean granted(Context c, String perm) { return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }

    /** Android will not ask for this permission any more: only the system settings can grant it. */
    static boolean blocked(Activity a, String perm) {
        if (granted(a, perm)) return false;
        return Config.p(a).getBoolean(key(perm), false) && !a.shouldShowRequestPermissionRationale(perm);
    }

    /**
     * Forget past refusals of what is allowed now. Allowed in the phone's settings, it never came through noteResult;
     * when Android later takes it back (an unused app, "Ask every time"), it asks again, and so must Hodegos.
     */
    static void forgetGranted(Context c) {
        android.content.SharedPreferences prefs = Config.p(c);
        android.content.SharedPreferences.Editor e = null;
        for (String p : new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.POST_NOTIFICATIONS,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION}) {
            if (!prefs.contains(key(p)) && !prefs.contains(countKey(p)) || !granted(c, p)) continue;
            if (e == null) e = prefs.edit();
            e.remove(key(p)).remove(countKey(p));
        }
        if (e != null) e.apply();
    }

    static boolean anyBlocked(Activity a, String... perms) {
        for (String p : perms) if (blocked(a, p)) return true;
        return false;
    }

    /** Call from onRequestPermissionsResult: remembers which permissions Android refuses to ask for again. */
    static void noteResult(Activity a, String[] perms, int[] results) {
        if (perms == null || results == null) return;
        long asked = askedAt, took = asked == 0 ? -1 : android.os.SystemClock.elapsedRealtime() - asked;
        askedAt = 0;
        android.content.SharedPreferences prefs = Config.p(a);
        android.content.SharedPreferences.Editor e = prefs.edit();
        for (int i = 0; i < perms.length && i < results.length; i++) {
            boolean granted = results[i] == PackageManager.PERMISSION_GRANTED, rationale = a.shouldShowRequestPermissionRationale(perms[i]);
            int denials = dev.hodegos.proto.Policy.permissionDenials(granted, rationale, prefs.getInt(countKey(perms[i]), 0));
            e.putInt(countKey(perms[i]), denials);
            e.putBoolean(key(perms[i]), dev.hodegos.proto.Policy.permissionBlocked(granted, rationale, took, denials));
        }
        e.apply();
    }

    /** What to do on the settings page, for a row or a dialog. name = the permission as Android's settings call it. */
    static String blockedText(String name) {
        return "Android no longer asks. In the phone's settings: Permissions, " + name + ", Allow.";
    }

    /** The same for precise location. With approximate location allowed, "Allow" is set already: what is missing is a switch below it. */
    static String blockedLocationText(Context c) {
        return ParkedSpot.hasPermission(c) && !ParkedSpot.hasFine(c)
                ? "Android no longer asks. In the phone's settings: Permissions, Location, switch on \"Use precise location\"." : blockedText("Location");
    }

    /**
     * Ask for these permissions. When Android would not show its question any more, explain and offer the
     * app's page in the system settings instead. name = the permission as Android's settings call it
     * ("Nearby devices", "Location", "Notifications").
     */
    static void request(Activity a, int code, String name, String... perms) {
        if (!anyBlocked(a, perms)) {
            askedAt = Math.max(1, android.os.SystemClock.elapsedRealtime());
            a.requestPermissions(perms, code);
            return;
        }
        new AlertDialog.Builder(a, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Allow it in the phone's settings")
                .setMessage(blockedText(name))
                .setPositiveButton("Open settings", (d, w) -> openAppSettings(a))
                .setNegativeButton("Cancel", null).show();
    }

    /**
     * For a button on the page: ask, or, when Android no longer asks, open the app's page in the system settings
     * at once (the button then reads "Open the phone's settings" and the page says what to tap there).
     */
    static void requestOrOpen(Activity a, int code, String... perms) {
        if (anyBlocked(a, perms)) { openAppSettings(a); return; }
        askedAt = Math.max(1, android.os.SystemClock.elapsedRealtime());
        a.requestPermissions(perms, code);
    }

    /** The app's page in the phone's settings. */
    static Intent appSettings(Context c) {
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.getPackageName(), null));
    }

    static void openAppSettings(Activity a) {
        try {
            a.startActivity(appSettings(a));
        } catch (RuntimeException e) {
            try { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) {}
        }
    }

    // ---------------------------------------------------------------- battery use "Restricted"

    /** The setting's name differs: "Restricted" beside "Optimized" up to Android 13, a switch "Allow background usage" after it. */
    static final String RESTRICTED = "Battery use is restricted, so Hodegos may not start at key on. In the phone's settings: Battery, allow background usage or choose \"Optimized\".";

    /** Android keeps the app from starting in the background (Android 9+): at key on nothing happens, and nothing reports an error. */
    static boolean backgroundRestricted(Context c) {
        if (Build.VERSION.SDK_INT < 28) return false;
        try {
            android.app.ActivityManager am = c.getSystemService(android.app.ActivityManager.class);
            return am != null && am.isBackgroundRestricted();
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- Android 8 to 11: location for a Bluetooth scan

    /** Before Android 12 a scan for Bluetooth devices finds nothing unless the app may use location and Location is on. */
    static boolean scanNeedsLocation() { return Build.VERSION.SDK_INT < 31; }

    static boolean locationOn(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
                return lm == null || lm.isLocationEnabled();
            }
            return Settings.Secure.getInt(c.getContentResolver(), Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) != Settings.Secure.LOCATION_MODE_OFF;
        } catch (RuntimeException e) {
            return true;        // cannot tell: let the scan try
        }
    }

    /** Battery Saver is on and, on this phone, stops all positions while the screen is off (Android 9+; the provider still counts as on). */
    static boolean saverStopsGps(Context c) {
        if (Build.VERSION.SDK_INT < 28) return false;
        try {
            android.os.PowerManager pm = c.getSystemService(android.os.PowerManager.class);
            int mode = pm == null || !pm.isPowerSaveMode() ? 0 : pm.getLocationPowerSaveMode();
            return mode == android.os.PowerManager.LOCATION_MODE_GPS_DISABLED_WHEN_SCREEN_OFF || mode == android.os.PowerManager.LOCATION_MODE_ALL_DISABLED_WHEN_SCREEN_OFF;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static void openSaverSettings(Activity a) {
        try { a.startActivity(new Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)); }
        catch (RuntimeException e) {
            try { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) {}
        }
    }

    static void openLocationSettings(Activity a) {
        try { a.startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
        catch (RuntimeException e) {
            try { a.startActivity(new Intent(Settings.ACTION_SETTINGS)); } catch (RuntimeException ignored) {}
        }
    }
}
