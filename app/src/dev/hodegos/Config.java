package dev.hodegos;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import dev.hodegos.notify.NotifyRouter;
import dev.hodegos.theme.ThemeSpec;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * App settings (SharedPreferences "hodegos"). They stay on the phone, except what the user sends in a problem
 * report (the dash's model and firmware version, among the lines shown before sending).
 */
final class Config {
    private Config() {}

    static final String LAST = "last", PAIRED_NAME = "paired_name", SETUP_DONE = "setup_done",
            FWD_CALLS = "fwd_calls", FWD_MISSED = "fwd_missed", FWD_SMS = "fwd_sms", FWD_APPS = "fwd_apps", FWD_APP_LIST = "fwd_app_list",
            DASH_DIST = "dash_dist", DASH_TEMP = "dash_temp",
            USER_QUIT = "user_quit", USER_DISCONNECTED = "user_disconnected";
    static final String NAV_SOURCE = "nav_source", SOURCE_GOOGLE = "google", SOURCE_OSM = "osm";
    /** Where the source code is published ("Source code" in Settings). */
    static final String SOURCE_URL = "https://github.com/oikonome/hodegos";
    /** Optional donations to the makers; opened in the browser, never inside the app. */
    static final String DONATE_URL = "https://hodegos.oikonome.com/donate/";
    /** Where "Report a problem" addresses its e-mail. The app sends nothing itself: the user's mail app does. */
    static final String REPORT_EMAIL = "hodegos@oikonome.com";
    /** The scooter as typed into "Report a problem", remembered for the next report. */
    static final String SCOOTER_MAKE = "scooter_make", SCOOTER_MODEL = "scooter_model", SCOOTER_YEAR = "scooter_year";
    /**
     * What the dash reported at the last connect, kept so a problem report can say it while the dash is off:
     * model code, firmware, protocol version, top speed, supported languages, when the link last came up and
     * went down and why (a link that had been up), and when and why a connect last failed. DASH_USER_NAME (the name set on the dash) is kept only to strike it from a report.
     */
    static final String DASH_MODEL = "dash_model", DASH_FW = "dash_fw", DASH_PROTO = "dash_proto", DASH_MAX_SPEED = "dash_max_speed",
            DASH_LANGS = "dash_langs", DASH_USER_NAME = "dash_user_name", LAST_CONNECT_AT = "last_connect_at",
            LAST_DISCONNECT_AT = "last_disconnect_at", LAST_DISCONNECT_WHY = "last_disconnect_why",
            LAST_CONNECT_FAILED_AT = "last_connect_failed_at", LAST_CONNECT_FAILED_WHY = "last_connect_failed_why";

    static SharedPreferences p(Context c) {
        SharedPreferences p = c.getApplicationContext().getSharedPreferences("hodegos", Context.MODE_PRIVATE);
        if (!unitsLoaded) loadUnits(p);
        return p;
    }

    // ---------------------------------------------------------------- the dash's units

    private static volatile boolean unitsLoaded;
    private static volatile boolean miles, fahrenheit;

    /**
     * The dash's distance and temperature units as last read from it (DASH_SETTINGS at connect), kept so previews
     * and new designs are right while the dash is off. Never read yet: guessed from the phone's region.
     */
    private static void loadUnits(SharedPreferences p) {
        String country = Locale.getDefault().getCountry();
        int d = p.getInt(DASH_DIST, -1), t = p.getInt(DASH_TEMP, -1);
        miles = d >= 0 ? d == 1 : Arrays.asList("US", "GB", "LR", "MM").contains(country);
        fahrenheit = t >= 0 ? t == 1 : Arrays.asList("US", "BS", "BZ", "KY", "PW", "LR", "FM", "MH").contains(country);
        ThemeSpec.defaultUnit = miles ? "mph" : "km/h";
        ThemeRenderer.fahrenheit = fahrenheit;
        unitsLoaded = true;
    }

    /** The dash reported its settings: dist 0 km / 1 miles, temp 0 Celsius / 1 Fahrenheit. Other values are ignored. */
    static void setDashUnits(Context c, int dist, int temp) {
        SharedPreferences p = p(c);
        if ((dist != 0 && dist != 1) || (temp != 0 && temp != 1)) return;
        if (p.getInt(DASH_DIST, -1) == dist && p.getInt(DASH_TEMP, -1) == temp) return;
        p.edit().putInt(DASH_DIST, dist).putInt(DASH_TEMP, temp).apply();
        miles = dist == 1;
        fahrenheit = temp == 1;
        ThemeSpec.defaultUnit = miles ? "mph" : "km/h";
        ThemeRenderer.fahrenheit = fahrenheit;
        Faces.adoptUnit(c);
    }

    /** True when the dash's units have been read at least once (else they are a guess from the phone's region). */
    static boolean dashUnitsKnown(Context c) { return p(c).contains(DASH_TEMP); }

    static boolean dashMiles(Context c) { p(c); return miles; }

    static boolean dashFahrenheit(Context c) { p(c); return fahrenheit; }

    // ---------------------------------------------------------------- apps whose notifications go to the dash

    /** Messaging apps that are ticked until the user chooses for themselves (those that are installed). */
    private static final String[] MESSENGERS = {"com.whatsapp", "com.whatsapp.w4b", "org.thoughtcrime.securesms", "org.telegram.messenger",
            "com.facebook.orca", "com.google.android.apps.messaging", "com.samsung.android.messaging", "com.viber.voip", "com.tencent.mm",
            "jp.naver.line.android", "com.discord", "ch.threema.app", "im.vector.app", "com.google.android.apps.dynamite", "com.Slack",
            "com.microsoft.teams", "com.skype.raider", "com.kakao.talk"};
    private static volatile Set<String> defaultApps;

    /** Packages whose notifications reach the dash when "App notifications" is on: the user's choice, else the installed messengers. */
    static Set<String> forwardedApps(Context c) {
        Set<String> stored = p(c).getStringSet(FWD_APP_LIST, null);
        if (stored != null) return new HashSet<>(stored);
        Set<String> d = defaultApps;
        if (d == null) {
            d = new HashSet<>();
            for (String pkg : MESSENGERS) {
                try { c.getPackageManager().getApplicationInfo(pkg, 0); d.add(pkg); }
                catch (Exception ignored) {}      // not installed (or not visible to us)
            }
            defaultApps = d;
        }
        return new HashSet<>(d);
    }

    /** How many apps the user finds ticked in "Choose apps". */
    static int forwardedAppCount(Context c) { return NotifyRouter.appsChosen(forwardedApps(c), NotificationRouter.defaultSmsPackage(c)); }

    static void setForwardedApps(Context c, Set<String> pkgs) { p(c).edit().putStringSet(FWD_APP_LIST, new HashSet<>(pkgs)).apply(); }

    /** True when any "Show on the dash" switch is on. */
    static boolean forwardingOn(Context c) {
        SharedPreferences p = p(c);
        return p.getBoolean(FWD_CALLS, false) || p.getBoolean(FWD_MISSED, false) || p.getBoolean(FWD_SMS, false) || p.getBoolean(FWD_APPS, false);
    }

    // ---------------------------------------------------------------- what the user last chose about the link

    /** The user quit (notification or home screen): nothing starts the service until they start it again. Survives a restart of the app. */
    static boolean userQuit(Context c) { return flag(c, USER_QUIT); }

    static void setUserQuit(Context c, boolean v) { if (userQuit(c) != v) set(c, USER_QUIT, v); }

    /** The user chose Disconnect: no auto-connect until they choose Connect again. */
    static boolean userDisconnected(Context c) { return flag(c, USER_DISCONNECTED); }

    static void setUserDisconnected(Context c, boolean v) { if (userDisconnected(c) != v) set(c, USER_DISCONNECTED, v); }

    static String lastDash(Context c) { return p(c).getString(LAST, null); }

    static void setLastDash(Context c, String address) { p(c).edit().putString(LAST, address).apply(); }

    /** Google Maps, or offline navigation. */
    static String navSource(Context c) { return p(c).getString(NAV_SOURCE, SOURCE_GOOGLE); }

    static String navSourceLabel(Context c) {
        return SOURCE_OSM.equals(navSource(c)) ? "OpenStreetMap (offline)" : "Google Maps";
    }

    static boolean flag(Context c, String key) { return p(c).getBoolean(key, false); }

    static void set(Context c, String key, boolean v) { p(c).edit().putBoolean(key, v).apply(); }

    /** True when the user has given Hodegos notification access (Google Maps' directions; calls, texts and app notifications). */
    static boolean notificationAccess(Context c) {
        if (NotificationRouter.listenerBound()) return true;       // Android has the listener connected: its list may say so a moment later
        String on;
        try { on = android.provider.Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners"); }
        catch (RuntimeException e) { return false; }      // not readable on this phone
        if (on == null) return false;
        String me = new ComponentName(c, NotificationRouter.class).flattenToString();
        String meShort = new ComponentName(c, NotificationRouter.class).flattenToShortString();
        for (String s : on.split(":")) if (s.equals(me) || s.equals(meShort)) return true;
        return false;
    }
}
