package dev.hodegos;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.os.PowerManager;
import android.os.SystemClock;
import dev.hodegos.proto.Dash;
import dev.hodegos.weather.Weather;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.HttpsURLConnection;

/**
 * Weather for the dash's weather screen: asks Open-Meteo for the weather at an approximate place (the
 * phone's coarse last-known location, or a city the user typed) and sends it to the dash with
 * WEATHER_UPDATE. Off until the user turns it on.
 *
 * What leaves the phone: latitude and longitude rounded to two decimals (about 1 km) to
 * api.open-meteo.com, or the typed city name to geocoding-api.open-meteo.com. No account, no key, no id.
 * With the phone's location, the same rounded position also goes to the phone's own geocoder, for the name of
 * the place (Android's Geocoder, usually an online service).
 */
final class WeatherFeed {
    private WeatherFeed() {}

    static final String ON = "weather_on", SOURCE = "weather_source", CITY = "weather_city", LAT = "weather_lat", LON = "weather_lon",
            LAST_AT = "weather_last_at", LAST_TEXT = "weather_last_text", LAST_ERROR = "weather_last_error", SEND_C = "weather_send_c",
            DEV_LAT = "weather_dev_lat", DEV_LON = "weather_dev_lon", DEV_AT = "weather_dev_at";
    static final String SRC_DEVICE = "device", SRC_CITY = "city";
    static final long PERIOD_MS = Weather.PERIOD_MS, FRESH_MS = 20 * 60_000L;
    /** A system location fix older than this is not "where the phone is" any more. */
    static final long FIX_MAX_AGE_MS = 6 * 3600_000L;

    private static final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "hodegos-weather");
        t.setDaemon(true);
        return t;
    });
    private static volatile Weather.Report last;
    private static volatile long lastAt;
    /** Worker thread only: when that report was fetched on the elapsed-time clock, which does not jump when the phone's clock is set. */
    private static long fetchedAt;
    private static volatile String lastKey = "";
    /** Worker thread only: tries in a row that did not reach the weather service or found it busy, and the next one waiting. */
    private static int failures;
    private static ScheduledFuture<?> retry;
    /** Worker thread only: when the phone last gave no position in time (elapsed-time clock), 0 = it did since, or "Update now" asks again. */
    private static long noFixAt;

    static boolean enabled(Context c) { return Config.flag(c, ON); }

    /** Still on, and still by the phone's location (device) or by a city? Asked again after every wait: the user may have changed it. */
    private static boolean wanted(Context c, boolean device) { return enabled(c) && SRC_DEVICE.equals(source(c)) == device; }

    /**
     * Where the weather is for. Until the user chooses: the phone's location when that is allowed (nothing to
     * type), else a city. The choice is stored when the user makes one, or once an update has used the phone's
     * location ({@link #update}).
     */
    static String source(Context c) {
        android.content.SharedPreferences p = Config.p(c);
        String s = p.getString(SOURCE, null);
        if (s != null) return s;
        return dev.hodegos.proto.Policy.weatherStartsWithPhone(false, !p.getString(CITY, "").isEmpty(), hasLocationPermission(c)) ? SRC_DEVICE : SRC_CITY;
    }

    static boolean hasLocationPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** A time for a status line, in the phone's own format (12 or 24 hours): "Fri 14:05", with the date: "Tue 15 Jan 14:05". */
    private static String when(Context c, long at, boolean withDate) {
        Date d = new Date(at);
        String time;
        try { time = android.text.format.DateFormat.getTimeFormat(c).format(d); }
        catch (RuntimeException e) { time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(d); }
        return new SimpleDateFormat(withDate ? "EEE d MMM" : "EEE", Locale.getDefault()).format(d) + " " + time;
    }

    /** One line for Settings and the Dash screens: what was last sent, when, or what is missing. */
    static String status(Context c) {
        SharedPreferences p = Config.p(c);
        if (!enabled(c)) return "Weather is off.";
        String err = p.getString(LAST_ERROR, "");
        long at = p.getLong(LAST_AT, 0);
        String ok = at == 0 ? "" : "Last update " + when(c, at, false) + ": " + p.getString(LAST_TEXT, "");
        if (!err.isEmpty()) return err + (ok.isEmpty() ? "" : "\n" + ok);
        return ok.isEmpty() ? "No update yet. It updates when the dash connects." : ok;
    }

    static void setCity(Context c, Weather.Place place) {
        Config.p(c).edit().putString(SOURCE, SRC_CITY).putString(CITY, place.label())
                .putString(LAT, String.valueOf(Weather.coarse(place.lat))).putString(LON, String.valueOf(Weather.coarse(place.lon))).apply();
    }

    /** GET over HTTPS, answer as text (at most 256 KB). */
    static String get(String url) throws IOException {
        HttpsURLConnection h = (HttpsURLConnection) new URL(url).openConnection();
        try {
            h.setConnectTimeout(10_000);
            h.setReadTimeout(15_000);
            h.setRequestProperty("Accept", "application/json");
            h.setRequestProperty("User-Agent", "Hodegos");
            int code = h.getResponseCode();
            InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream();
            if (in == null) throw Weather.httpError(code, null);
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (o.size() + n > 256 * 1024) throw new IOException("the weather service sent too much data");
                o.write(buf, 0, n);
            }
            String body = new String(o.toByteArray(), StandardCharsets.UTF_8);
            if (code >= 400) {
                IOException e = Weather.httpError(code, body);
                if (e instanceof Weather.Busy || !body.trim().startsWith("{")) throw e;
            }
            return body;
        } finally {
            h.disconnect();
        }
    }

    /** Places matching a typed name (blocking; call off the main thread). */
    static List<Weather.Place> search(String name) throws IOException {
        return Weather.parseGeocode(get(Weather.geocodeUrl(name)));
    }

    /**
     * Coarse position from the system: the newest last-known fix that is at most 6 hours old, else the first new
     * one that comes within 20 seconds, however rough (not waited for again for a few minutes after none came). Null when there is none, and null whenever no Hodegos screen is visible: the weather
     * timer also runs with Hodegos in the background, and "all the time" location, if the user allowed it for the
     * parked spot, is not used for the weather. In the background weather goes on with the place it remembered:
     * see {@link #place}.
     */
    private static Location deviceLocation(Context c) {
        if (!hasLocationPermission(c)) return null;
        if (!App.screenVisible()) return null;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;
        Location best = null;
        long now = System.currentTimeMillis();
        List<String> provs;
        try { provs = lm.getProviders(true); } catch (RuntimeException e) { return null; }
        for (String prov : provs) {
            try {
                Location l = lm.getLastKnownLocation(prov);
                if (l == null || now - l.getTime() > FIX_MAX_AGE_MS) continue;
                if (best == null || l.getTime() > best.getTime()) best = l;
            } catch (SecurityException | IllegalArgumentException ignored) {      // this provider is not for us (e.g. GPS with only coarse permission)
            }
        }
        if (best != null) return best;
        if (!Weather.waitForFix(noFixAt, SystemClock.elapsedRealtime())) return null;
        ParkedSpot.Fix f = ParkedSpot.locate(c, 20_000, Float.MAX_VALUE);
        if (!App.screenVisible()) return null;      // left while it waited: this position may have come through "all the time"
        // with Location off nothing was waited for: asked again as soon as it may be on
        noFixAt = f == null && Perms.locationOn(c) ? SystemClock.elapsedRealtime() : 0;
        return f == null ? null : f.location;
    }

    /**
     * Where "Phone's location" is: {lat, lon, time of the fix}, rounded to about 1 km. A fresh system fix is
     * remembered (rounded, in the app's settings); when there is none (always so with no Hodegos screen visible) the
     * remembered one is used and its time tells how old it is. Null when there never was one.
     */
    private static double[] place(Context c) {
        SharedPreferences p = Config.p(c);
        Location l = deviceLocation(c);
        if (!wanted(c, true)) return null;                // switched off, or a city chosen, while the phone looked for its position
        if (l != null) {
            double lat = Weather.coarse(l.getLatitude()), lon = Weather.coarse(l.getLongitude());
            long at = l.getTime() > 0 ? l.getTime() : System.currentTimeMillis();
            p.edit().putString(DEV_LAT, String.valueOf(lat)).putString(DEV_LON, String.valueOf(lon)).putLong(DEV_AT, at).apply();
            return new double[]{lat, lon, at};
        }
        if (!hasLocationPermission(c)) return null;       // permission taken away: do not go on using an old place silently
        try {
            return new double[]{Double.parseDouble(p.getString(DEV_LAT, "")), Double.parseDouble(p.getString(DEV_LON, "")), p.getLong(DEV_AT, 0)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * A screen of Hodegos is visible: only then is the phone's approximate location read for the weather (Hodegos's
     * own rule, stricter than Android's: see {@link #deviceLocation}).
     * Remember it for the updates that run in the background, and update now if {@link Weather#updateOnOpen} says so.
     * For a city: only try again after an update that failed. When there is still no place, a failure that said to
     * open Hodegos says what is wrong now ({@link Weather#noPlaceOnOpen}).
     */
    static void rememberLocation(Context context) {
        Context c = context.getApplicationContext();
        if (!enabled(c)) return;
        SharedPreferences p = Config.p(c);
        if (!SRC_DEVICE.equals(source(c))) {
            if (!p.getString(LAST_ERROR, "").isEmpty() && !p.getString(LAT, "").isEmpty()) refresh(c, false);
            return;
        }
        worker.execute(() -> {
            try {
                double[] at = place(c);
                if (at == null) {
                    if (!wanted(c, true) || !App.screenVisible()) return;       // changed or left meanwhile
                    String now = Weather.noPlaceOnOpen(p.getString(LAST_ERROR, ""), hasLocationPermission(c), Perms.locationOn(c));
                    if (now != null) fail(c, now);
                } else if (Weather.updateOnOpen(!p.getString(LAST_ERROR, "").isEmpty(), p.getString(LAST_TEXT, ""), lastKey, at[0] + "," + at[1],
                        System.currentTimeMillis() - (long) at[2] <= FIX_MAX_AGE_MS, connected())) refresh(c, false);
            } catch (RuntimeException ignored) {}
        });
    }

    /** Name of the place at these (already rounded) coordinates from the phone's geocoder, "Here" when it has none.
     *  Asked for in English (Locale.US): the dash gets the name in plain ASCII (Weather.placeForDash). */
    private static String placeName(Context c, double lat, double lon) {
        try {
            if (!Geocoder.isPresent()) return "Here";
            List<Address> as = new Geocoder(c, Locale.US).getFromLocation(lat, lon, 1);
            if (as != null && !as.isEmpty()) {
                Address a = as.get(0);
                for (String n : new String[]{a.getLocality(), a.getSubAdminArea(), a.getAdminArea()}) if (n != null && !Weather.ascii(n).isEmpty()) return n.trim();
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return "Here";
    }

    private static void fail(Context c, String msg) {
        Config.p(c).edit().putString(LAST_ERROR, msg).apply();
        DashService.logLine("weather: " + msg);
        DashService.notifyFaces();
    }

    /**
     * Fetch (unless a report younger than 20 minutes for the same place is at hand and force is false) and
     * send it to the dash if connected. Runs on its own thread; returns at once.
     */
    static void refresh(Context context, boolean force) {
        Context c = context.getApplicationContext();
        if (!enabled(c)) return;
        worker.execute(() -> { failures = 0; if (force) noFixAt = 0; run(c, force); });
    }

    private static final long WAKE_MS = 60_000;

    /**
     * The alarm behind the timers went off ({@link DashService#weatherAlarm}): the update they have not run while the
     * phone slept. The phone is kept awake until it is done, WAKE_MS at most.
     */
    static void alarm(Context context) {
        Context c = context.getApplicationContext();
        if (!enabled(c) || !connected()) return;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        PowerManager.WakeLock wake = pm == null ? null : pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hodegos:weather");
        if (wake != null) wake.acquire(WAKE_MS);
        worker.execute(() -> {
            try {
                if (retry == null) failures = 0;        // the regular update; else it is the next try after a failure, which counts on
                run(c, false);
            } finally {
                try { if (wake != null && wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}      // its time ran out just now
            }
        });
    }

    /** Worker thread: an update, and the alarm behind the one that comes next. */
    private static void run(Context c, boolean force) {
        try { update(c, force); }
        finally { DashService.weatherAlarm(c, Weather.alarmInMs(connected(), enabled(c), retry == null ? -1 : Math.max(0, retry.getDelay(TimeUnit.MILLISECONDS)))); }
    }

    private static boolean connected() { DashService s = DashService.get(); return s != null && s.isConnected(); }

    /** Worker thread: the service could not be reached, or is busy. With the dash connected, try again soon (Weather.retryDelayMs); a connect or the timer starts over. */
    private static void retryLater(Context c) {
        long in = Weather.retryDelayMs(++failures);
        if (in > 0 && connected()) retry = worker.schedule(() -> { if (connected()) run(c, false); }, in, TimeUnit.MILLISECONDS);
    }

    /** Worker thread: {@link #refresh} itself. */
    private static void update(Context c, boolean force) {
        if (retry != null) { retry.cancel(false); retry = null; }
        if (!enabled(c)) return;                    // switched off since this was asked for
        try {
            SharedPreferences p = Config.p(c);
            double lat, lon;
            String place, note = "";
            boolean device = SRC_DEVICE.equals(source(c));
            if (device) {
                boolean visible = App.screenVisible();      // without a screen the location is not even asked for
                double[] at = place(c);
                if (!wanted(c, true)) return;
                if (at == null) {
                    fail(c, Weather.noPlace(hasLocationPermission(c), Perms.locationOn(c), visible && App.screenVisible()));
                    return;
                }
                // used now, so it stays the choice: when the permission ends, the status says so instead of "No city chosen"
                if (!p.contains(SOURCE)) p.edit().putString(SOURCE, SRC_DEVICE).apply();
                lat = at[0];
                lon = at[1];
                place = null;
                long age = System.currentTimeMillis() - (long) at[2];
                if (age > FIX_MAX_AGE_MS) {
                    // honest about it: this is where the phone was, not necessarily where it is
                    note = "\nFor where the phone was " + (at[2] > 0 ? "on " + when(c, (long) at[2], true) : "earlier")
                            + ". " + Weather.OPEN_TO_UPDATE;
                }
            } else {
                try {
                    lat = Double.parseDouble(p.getString(LAT, ""));
                    lon = Double.parseDouble(p.getString(LON, ""));
                } catch (NumberFormatException e) {
                    fail(c, "No city chosen. Choose one in Settings.");
                    return;
                }
                place = p.getString(CITY, "");
                int comma = place.indexOf(',');
                if (comma > 0) place = place.substring(0, comma);
            }
            String key = lat + "," + lon;
            Weather.Report r = last;
            if (force || r == null || !key.equals(lastKey) || SystemClock.elapsedRealtime() - fetchedAt > FRESH_MS) {
                r = Weather.parseForecast(get(Weather.forecastUrl(lat, lon)));
                if (!wanted(c, device)) return;
                r.place = place != null ? place : placeName(c, lat, lon);
                last = r;
                lastAt = System.currentTimeMillis();
                fetchedAt = SystemClock.elapsedRealtime();
                lastKey = key;
            }
            if (!wanted(c, device)) return;
            failures = 0;
            DashService svc = DashService.get();
            Dash d = svc != null && svc.isConnected() ? svc.dash() : null;
            boolean f = Config.dashFahrenheit(c);      // the dash's own unit, as read at the last connect
            String text = r.place + ", " + Weather.show(r.tempC, f) + ", " + Weather.NAMES[r.cond].toLowerCase(Locale.US);
            if (d != null) {
                try {
                    d.send(Weather.command(r, Config.flag(c, SEND_C)));  // the dash acks at link level and sends no reply
                    text += " (sent to the dash)";
                } catch (IOException e) {
                    text += " (could not send it to the dash)";
                }
            } else text += " (dash not connected)";
            text += note;
            p.edit().putLong(LAST_AT, lastAt).putString(LAST_TEXT, text).putString(LAST_ERROR, "").apply();
            DashService.logLine("weather: " + (d != null ? "sent" : "fetched") + ", condition " + r.cond + ", " + r.slots + " forecast slots");
            DashService.notifyFaces();
        } catch (IOException e) {
            if (!enabled(c)) return;
            String m = e.getMessage() == null ? "" : e.getMessage();
            boolean answered = m.startsWith("the weather service") || m.startsWith("the place");
            fail(c, answered ? "Weather: " + m + "." : "Could not reach the weather service. Check your internet.");
            if (!answered || e instanceof Weather.Busy) retryLater(c);
        } catch (RuntimeException e) {
            fail(c, "Weather update failed: " + e);
        }
    }
}
