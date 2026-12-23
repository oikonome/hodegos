package dev.hodegos.weather;

import dev.hodegos.proto.Proto;
import dev.hodegos.theme.Json;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Weather for the dash's weather screen: Open-Meteo requests and answers, the mapping from WMO weather
 * codes to the dash's nine condition codes, and the WEATHER_UPDATE command. Plain Java, no network in here: the caller fetches the URL.
 */
public final class Weather {
    private Weather() {}

    /** The dash's condition codes (0..8). */
    public static final int CLEAR = 0, FEW_CLOUDS = 1, CLOUDY = 2, LIGHT_RAIN = 3, RAIN = 4, MOSTLY_CLOUDY = 5,
            THUNDERSTORM = 6, FOG = 7, SNOW = 8;

    /** Hodegos's own names for the nine conditions, by code. */
    public static final String[] NAMES = {"Clear", "Few clouds", "Cloudy", "Light rain", "Rain", "Mostly cloudy", "Thunderstorm", "Fog", "Snow"};

    public static final String FORECAST_HOST = "api.open-meteo.com", GEOCODE_HOST = "geocoding-api.open-meteo.com";

    /**
     * WMO weather interpretation code (Open-Meteo "weather_code") to the dash's condition code.
     * 0 clear; 1 mainly clear; 2 partly cloudy; 3 overcast; 45/48 fog; 51-57 drizzle; 61-67 rain;
     * 71-77 snow; 80-82 showers; 85/86 snow showers; 95-99 thunderstorm. Unknown codes show as cloudy.
     */
    public static int fromWmo(int wmo) {
        switch (wmo) {
            case 0: return CLEAR;
            case 1: return FEW_CLOUDS;
            case 2: return MOSTLY_CLOUDY;
            case 3: return CLOUDY;
            case 45: case 48: return FOG;
            case 51: case 53: case 55: case 56: case 57: return LIGHT_RAIN;
            case 61: case 80: return LIGHT_RAIN;
            case 63: case 65: case 66: case 67: case 81: case 82: return RAIN;
            case 71: case 73: case 75: case 77: case 85: case 86: return SNOW;
            case 95: case 96: case 99: return THUNDERSTORM;
            default: return CLOUDY;
        }
    }

    /** Current weather and the next three hours. Temperatures in degrees Celsius. */
    public static final class Report {
        public String place = "";
        public double tempC;
        public int cond;
        public final double[] fcTempC = new double[3];
        public final int[] fcCond = new int[3];
        /** How many of the three forecast slots are filled. */
        public int slots;
        /** Local time of the observation as Open-Meteo gives it, e.g. "2030-01-15T10:30". */
        public String time = "";
    }

    public static final class Place {
        public String name = "", region = "";
        public double lat, lon;

        public String label() { return region.isEmpty() ? name : name + ", " + region; }
    }

    /** Coordinates are rounded to two decimals (about 1 km) before they go into any request. */
    public static double coarse(double v) { return Math.round(v * 100.0) / 100.0; }

    public static String forecastUrl(double lat, double lon) {
        return String.format(Locale.US, "https://%s/v1/forecast?latitude=%.2f&longitude=%.2f"
                + "&current=temperature_2m,weather_code&hourly=temperature_2m,weather_code&forecast_hours=6&timezone=auto",
                FORECAST_HOST, coarse(lat), coarse(lon));
    }

    /** Waits before the weather is asked for again after the service could not be reached: the internet is often back within minutes. */
    private static final long[] RETRY_MS = {60_000, 3 * 60_000L, 10 * 60_000L};

    /** How long to wait after this many failures in a row (1 = the first), -1 = no more tries before the next regular update. */
    public static long retryDelayMs(int failures) {
        return failures < 1 || failures > RETRY_MS.length ? -1 : RETRY_MS[failures - 1];
    }

    /** The regular update while the dash is connected. */
    public static final long PERIOD_MS = 30 * 60_000L;

    /**
     * When the alarm behind the next update goes off (the timers stand still while the phone sleeps), -1 = none:
     * no dash connected, or the weather is off. retryInMs = until the next try after a failure, -1 = none waits.
     */
    public static long alarmInMs(boolean connected, boolean on, long retryInMs) {
        return !connected || !on ? -1 : retryInMs >= 0 ? retryInMs : PERIOD_MS;
    }

    /** Ends the status of an update for a remembered place. */
    public static final String OPEN_TO_UPDATE = "Open Hodegos to update the location.";

    /**
     * A screen was opened and the phone's place is known: update the weather now? After a failed update; when the
     * last one was for an old place and told the user to open the app (this is them doing it); and, with the
     * dash connected, when the last report was for another place.
     *
     * @param lastText the last update's status, "" for none
     * @param lastKey  the place the last report was for, "" for none
     * @param fresh    the place is where the phone is now, not a remembered one
     */
    public static boolean updateOnOpen(boolean failed, String lastText, String lastKey, String key, boolean fresh, boolean connected) {
        if (failed) return true;
        if (!fresh) return false;
        return lastText.endsWith(OPEN_TO_UPDATE) || connected && !lastKey.isEmpty() && !lastKey.equals(key);
    }

    /** The phone gave no position although it was waited for: not waited for again for this long. */
    public static final long NO_FIX_MS = 5 * 60_000L;

    /** Wait for a position now? failedAt = when that last failed, on the clock of now (0 = it has not). */
    public static boolean waitForFix(long failedAt, long now) { return failedAt == 0 || now - failedAt >= NO_FIX_MS; }

    /** Why there is no weather by the phone's location, and what to do. screenVisible: the phone was asked for a position. */
    public static String noPlace(boolean allowed, boolean locationOn, boolean screenVisible) {
        if (!allowed) return "Location is not allowed. Allow it, or choose a city in Settings.";
        if (!locationOn) return "The phone gave no location. Switch Location on, or choose a city in Settings.";
        if (screenVisible) return "The phone gave no location. Try again later, or choose a city in Settings.";
        return "Hodegos does not know where the phone is yet. Open Hodegos once, or choose a city in Settings.";
    }

    /**
     * A screen is open and the phone still gave no place: the text to show instead of the last failure, null = leave
     * that as it is. "Open Hodegos once" must not stand there while Hodegos is open, nor "Switch Location on" once it is on.
     */
    public static String noPlaceOnOpen(String lastError, boolean allowed, boolean locationOn) {
        boolean ours = false;
        for (int i = 0; i < 8; i++) ours |= noPlace((i & 1) != 0, (i & 2) != 0, (i & 4) != 0).equals(lastError);
        String now = noPlace(allowed, locationOn, true);
        return ours && !now.equals(lastError) ? now : null;
    }

    public static String geocodeUrl(String name) {
        try {
            return "https://" + GEOCODE_HOST + "/v1/search?count=5&language=en&format=json&name=" + URLEncoder.encode(name.trim(), "UTF-8");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The service cannot answer right now (too many requests, a fault of its own): worth another try soon. */
    public static final class Busy extends IOException {
        Busy(String message) { super(message); }
    }

    /** What an HTTP error answer (code 400 and up) means: {@link Busy} for 429 and 5xx, else an answer that will not change. body may be null. */
    public static IOException httpError(int code, String body) {
        String reason = "";
        try { if (body != null) reason = Json.str(Json.parseObject(body), "reason", "").trim(); }
        catch (Json.Error ignored) {}       // an error page of some server on the way
        if (reason.endsWith(".")) reason = reason.substring(0, reason.length() - 1);
        String m = reason.isEmpty() ? "the weather service answered " + code : "the weather service refused: " + reason;
        return code == 429 || code >= 500 ? new Busy(m) : new IOException(m);
    }

    /** Parse an Open-Meteo /v1/forecast answer. Throws IOException with a plain message when it is not usable. */
    public static Report parseForecast(String json) throws IOException {
        Map<String, Object> root;
        try { root = Json.parseObject(json); }
        catch (Json.Error e) { throw new IOException("the weather service sent something unreadable"); }
        if (Json.bool(root, "error", false)) throw new IOException("the weather service refused: " + Json.str(root, "reason", "unknown reason"));
        Map<String, Object> cur = Json.obj(root, "current");
        double t = Json.num(cur, "temperature_2m", Double.NaN), code = Json.num(cur, "weather_code", Double.NaN);
        if (Double.isNaN(t) || Double.isNaN(code) || t < -90 || t > 70) throw new IOException("the weather service sent no current weather");
        Report r = new Report();
        r.tempC = t;
        r.cond = fromWmo((int) code);
        r.time = Json.str(cur, "time", "");
        Map<String, Object> h = Json.obj(root, "hourly");
        List<Object> times = Json.arr(h, "time"), temps = Json.arr(h, "temperature_2m"), codes = Json.arr(h, "weather_code");
        if (times != null && temps != null && codes != null) {
            for (int i = 0; i < times.size() && r.slots < 3; i++) {
                String at = Json.strAt(times, i);
                double ht = Json.numAt(temps, i), hc = Json.numAt(codes, i);
                // the next three full hours after the observation ("2030-01-15T11:00" sorts as text)
                if (at == null || at.compareTo(r.time) <= 0 || Double.isNaN(ht) || Double.isNaN(hc) || ht < -90 || ht > 70) continue;
                r.fcTempC[r.slots] = ht;
                r.fcCond[r.slots] = fromWmo((int) hc);
                r.slots++;
            }
        }
        return r;
    }

    /** Parse an Open-Meteo geocoding answer; an empty list when nothing was found. */
    public static List<Place> parseGeocode(String json) throws IOException {
        Map<String, Object> root;
        try { root = Json.parseObject(json); }
        catch (Json.Error e) { throw new IOException("the place search sent something unreadable"); }
        List<Place> out = new ArrayList<>();
        List<Object> rs = Json.arr(root, "results");
        if (rs == null) return out;
        for (Object o : rs) {
            Map<String, Object> m = Json.obj(o);
            double lat = Json.num(m, "latitude", Double.NaN), lon = Json.num(m, "longitude", Double.NaN);
            String name = Json.str(m, "name", "");
            if (Double.isNaN(lat) || Double.isNaN(lon) || Math.abs(lat) > 90 || Math.abs(lon) > 180 || name.isEmpty()) continue;
            Place p = new Place();
            p.name = name;
            String admin = Json.str(m, "admin1", ""), country = Json.str(m, "country", "");
            p.region = admin.isEmpty() ? country : country.isEmpty() ? admin : admin + ", " + country;
            p.lat = lat;
            p.lon = lon;
            out.add(p);
        }
        return out;
    }

    public static int toF(double c) { return (int) Math.round(c * 9.0 / 5.0 + 32.0); }

    /** Temperature as text in the unit the dash is set to. */
    public static String show(double c, boolean fahrenheit) {
        return fahrenheit ? toF(c) + "\u00B0F" : Math.round(c) + "\u00B0C";
    }

    /**
     * Plain ASCII form of a name: accents dropped ("Z\u00FCrich" -> "Zurich"), a few letters spelled out, anything
     * else that is not ASCII left out. The dash writes the place name in its own typeface and which
     * characters that has is not known, so only ASCII is sent.
     */
    public static String ascii(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n.length(); i++) {
            char ch = n.charAt(i);
            if (ch < 0x80) { b.append(ch < 0x20 || ch == 0x7F ? ' ' : ch); continue; }
            switch (ch) {
                case '\u00DF': b.append("ss"); break;
                case '\u00E6': b.append("ae"); break;
                case '\u00C6': b.append("Ae"); break;
                case '\u0153': b.append("oe"); break;
                case '\u0152': b.append("Oe"); break;
                case '\u00F8': b.append('o'); break;
                case '\u00D8': b.append('O'); break;
                case '\u0142': b.append('l'); break;
                case '\u0141': b.append('L'); break;
                case '\u0111': case '\u00F0': b.append('d'); break;
                case '\u0110': case '\u00D0': b.append('D'); break;
                case '\u00FE': b.append("th"); break;
                case '\u00DE': b.append("Th"); break;
                case '\u0131': b.append('i'); break;
                case '\u2018': case '\u2019': b.append('\''); break;
                case '\u2010': case '\u2011': case '\u2012': case '\u2013': case '\u2014': b.append('-'); break;
                case '\u00A0': b.append(' '); break;
                default:        // combining marks and everything without an ASCII form: left out
            }
        }
        return b.toString().replaceAll(" {2,}", " ").trim();
    }

    /** The place name as it goes into the command: ASCII ({@link #ascii}), at most 31 bytes. */
    public static String placeForDash(String s) {
        if (s == null) return "";
        s = ascii(s);
        while (s.getBytes(StandardCharsets.UTF_8).length > 31) s = s.substring(0, s.offsetByCodePoints(s.length(), -1));
        return s.trim();
    }

    /**
     * WEATHER_UPDATE for a report. The dash is always sent degrees Fahrenheit and shows them in
     * its own unit setting; sendCelsius is a switch for dashes that turn out not to convert.
     * Air quality is not sent (0xFF = none). Missing forecast slots are sent as "none".
     */
    public static byte[] command(Report r, boolean sendCelsius) {
        int[][] fc = new int[3][];
        for (int i = 0; i < r.slots && i < 3; i++) fc[i] = new int[]{wire(r.fcTempC[i], sendCelsius), r.fcCond[i]};
        return Proto.weather(placeForDash(r.place), null, wire(r.tempC, sendCelsius), r.cond, fc);
    }

    private static int wire(double c, boolean celsius) { return celsius ? (int) Math.round(c) : toF(c); }
}
