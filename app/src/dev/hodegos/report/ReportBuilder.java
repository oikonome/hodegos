package dev.hodegos.report;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the text of a problem report ("Report a problem"): the subject, the message body and the
 * diagnostics that may be attached. Pure Java, no Android: the app fills a {@link Data} and the self-test
 * does the same with made-up values.
 *
 * The diagnostics are meant to be safe to mail to a stranger. Two things make them so:
 * 1. {@link Data} has no field for anything personal (no place, no name of a design, no notification text),
 *    so the app cannot put one in by accident.
 * 2. Every free text that comes from outside this class (the app's event log, what the dash reported, why
 *    the link closed) goes through {@link #redact}: Bluetooth addresses, the id at the end of a dash's
 *    Bluetooth name, the names given in {@link Data#secret}, coordinates, e-mail addresses, phone numbers,
 *    file paths and the details of web addresses are replaced by a word in square brackets.
 * What the user types (what happened, the scooter) is theirs to word and is not touched.
 */
public final class ReportBuilder {
    private ReportBuilder() {}

    /** The diagnostics never exceed this many bytes (UTF-8). */
    public static final int MAX_BYTES = 64 * 1024;
    /** At most this many lines of the app's event log, the newest ones. */
    public static final int MAX_LOG_LINES = 200;
    /** A log line longer than this is cut. */
    public static final int MAX_LINE = 300;
    /** The subject quotes this many characters of "What happened?". */
    public static final int SUBJECT_CHARS = 60;
    /** "What happened?" needs at least this many words. */
    public static final int MIN_WORDS = 3;
    /** A message handed over inside a mailto: address is kept below this many characters (mail apps differ in what they accept). */
    public static final int MAILTO_MAX = 6000;

    /** What the app knows, as plain values. Booleans that can be "not needed on this phone" are Boolean: null = not needed. */
    public static final class Data {
        public String appVersion = "?";
        public int versionCode;
        public String generatedAt = "";
        public String androidRelease = "?";
        public int sdk;
        public String manufacturer = "?", phoneModel = "?", locale = "?";

        public String navSource = "?";
        public boolean weatherOn, weatherCelsius;
        /** "a chosen city" or "the phone's location": the kind only, never the place. */
        public String weatherSource = "";
        public boolean fwdCalls, fwdMissed, fwdSms, fwdApps;
        public int fwdAppCount = -1;
        /** "Remember where I parked": is it on, and is a spot saved. Yes or no only: there is no field for the spot itself. */
        public boolean parkOn, parkSaved;

        /**
         * Offline maps: how many map files are on the phone and how big they are together, and whether the phone
         * has a place search. Counts only: a file's name would say which region it covers, so there is no field for one.
         */
        public int osmFiles = -1;
        public long osmBytes;
        public Boolean placeSearch;

        public Boolean permBluetooth, permNotifications, permNotificationAccess, permLocation, permPreciseLocation;
        /** Battery use set to "Restricted": Android does not start the app at key on. */
        public Boolean batteryRestricted;

        /** e.g. "connected", "waiting for the dash". */
        public String linkState = "?";
        public Boolean bluetoothOn;
        public boolean navigating;

        /** What the dash reported at the last connect ("" = never read). */
        public String dashModel = "", dashFirmware = "", dashProtocol = "", dashLanguages = "", dashDistance = "", dashTemperature = "";
        public int dashMaxSpeed = -1;
        public String lastConnect = "", lastDisconnect = "", lastDisconnectReason = "";
        /** A connect that did not get through (kept apart from the last time a working link went down). */
        public String lastFailedConnect = "", lastFailedConnectReason = "";

        /** Screen ("Clock") to the built-in design's name, "custom", "photo" or "none". */
        public final Map<String, String> designs = new LinkedHashMap<>();

        /** The app's event log, oldest first, one "HH:mm:ss message" per entry. */
        public List<String> log = new ArrayList<>();

        final Map<String, String> secrets = new LinkedHashMap<>();

        /** A text that must not appear anywhere in the report (the dash's name, the phone's Bluetooth name) and what to write instead. */
        public Data secret(String value, String placeholder) {
            if (value == null) return this;
            String v = value.trim();
            // one or two characters would match inside ordinary words and tell nothing about anybody
            if (v.length() >= 3) secrets.put(v, placeholder);
            return this;
        }
    }

    // ---------------------------------------------------------------- redaction

    private static final String HEX = "[0-9A-Fa-f]";
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
    /** aa:bb:cc:dd:ee:ff, AA-BB-CC-DD-EE-FF, and the same twelve digits written without separators. */
    private static final Pattern MAC = Pattern.compile("(?<!" + HEX + ")(?:" + HEX + "{2}[:-]){5}" + HEX + "{2}(?!" + HEX + ")"
            + "|(?<![0-9A-Za-z])(?=" + HEX + "*[A-Fa-f])(?=" + HEX + "*[0-9])" + HEX + "{12}(?![0-9A-Za-z])");
    /** A web address keeps its host and loses the rest (a weather request carries the place in its query). */
    private static final Pattern URL = Pattern.compile("(?i)\\b(https?)://([A-Za-z0-9.-]+)(?::\\d+)?[^\\s\"'<>)]*");
    private static final Pattern URI = Pattern.compile("(?i)\\b(?:content|file)://[^\\s\"'<>)]*");
    private static final String NUM = "[-+]?\\d{1,3}[.,]\\d{2,}";
    private static final String DEG = "(?:\\s?°)?(?:\\s?[NSEWnsew]\\b)?";
    /** Two decimal numbers side by side: "12.3456, -23.4567", "12.3456 -23.4567", "12,3456;-23,4567", "12.34° N 23.46° E". */
    private static final Pattern COORDS = Pattern.compile("(?<![\\w.,])" + NUM + DEG + "\\s*[,;/ ]\\s*" + NUM + DEG + "(?![\\w]|[.,]\\d)");
    private static final Pattern LATLON = Pattern.compile("(?i)\\b(lat|lon|lng|latitude|longitude)\\b(\\s*[=:]?\\s*)[-+]?\\d{1,3}(?:[.,]\\d+)?");
    /** +44 20 7946 0958, +1 (555) 555-0100, +4915112345678. */
    private static final Pattern PHONE_INTL = Pattern.compile("(?<![\\w+])\\+\\d(?:[ ().-]{0,2}\\d){6,14}(?!\\d)");
    /** (555) 555-0100, 555-555-0100, 555.555.0100, 020 7946 0958. Not a date (2030-01-15) and not a time. */
    private static final Pattern PHONE_LOCAL = Pattern.compile("(?<![\\w.:/+-])(?:\\(\\d{2,5}\\)[ .-]?|\\d{2,5}[ .-])\\d{2,4}[ .-]\\d{3,4}(?![\\w:/-]|\\.\\d)");
    private static final Pattern LONG_NUMBER = Pattern.compile("(?<![\\w.])\\d{9,}(?![\\w]|\\.\\d)");
    /** The six hex digits a dash puts at the end of its Bluetooth name (they come from its address): Name-1A2B3C, Name_1a2b3c. */
    private static final Pattern NAME_ID = Pattern.compile("(?<=[A-Za-z0-9][-_])" + HEX + "{6}(?![0-9A-Za-z])");
    /** The same after a space ("Name 1A2B3C"): only with digits and letters mixed, so a plain number or a word stays. */
    private static final Pattern NAME_ID_SPACED = Pattern.compile("(?<=[A-Za-z] )(?=" + HEX + "*\\d)(?=" + HEX + "*[A-Fa-f])" + HEX + "{6}(?![0-9A-Za-z])");
    /** /data/user/0/..., /storage/emulated/0/..., /home/someone/...: an absolute path of two or more parts. */
    private static final Pattern PATH = Pattern.compile("(?<![\\w.:/\\]])(?:/[\\w.@%+~-]+){2,}/?");

    /** The name of an offline map file (E005_N45, with or without .rd5): it says which part of the world the user rides in. */
    private static final Pattern MAP_FILE = Pattern.compile("(?<![0-9A-Za-z])[EW]\\d{1,3}_[NS]\\d{1,2}(?:\\.rd5(?:\\.part)?)?(?![0-9A-Za-z])");

    /** Replace everything that could identify the user, the phone, the dash or a place. Never returns null. */
    public static String redact(String s, Map<String, String> secrets) {
        if (s == null || s.isEmpty()) return "";
        if (secrets != null && !secrets.isEmpty()) {
            List<String> keys = new ArrayList<>(secrets.keySet());
            keys.sort(Comparator.comparingInt(String::length).reversed());      // the longest first: one name may contain another
            for (String k : keys) {
                if (k == null || k.trim().length() < 3) continue;
                s = Pattern.compile(Pattern.quote(k.trim()), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                        .matcher(s).replaceAll(Matcher.quoteReplacement(secrets.get(k)));
            }
        }
        s = EMAIL.matcher(s).replaceAll("[email]");
        s = URL.matcher(s).replaceAll("$1://$2/[...]");
        s = URI.matcher(s).replaceAll("[path]");
        s = MAP_FILE.matcher(s).replaceAll("[map file]");
        s = MAC.matcher(s).replaceAll("[address]");
        s = LATLON.matcher(s).replaceAll("$1$2[location]");
        s = COORDS.matcher(s).replaceAll("[location]");
        s = PHONE_INTL.matcher(s).replaceAll("[phone]");
        s = PHONE_LOCAL.matcher(s).replaceAll("[phone]");
        s = NAME_ID.matcher(s).replaceAll("[id]");
        s = NAME_ID_SPACED.matcher(s).replaceAll("[id]");
        s = PATH.matcher(s).replaceAll("[path]");
        s = LONG_NUMBER.matcher(s).replaceAll("[number]");
        return s;
    }

    private static final Pattern LOG_LINE = Pattern.compile("^(\\d\\d:\\d\\d:\\d\\d )?(.*)$", Pattern.DOTALL);

    /**
     * One line of the app's event log, made safe. Besides {@link #redact}:
     * the lines of a pairing name the Bluetooth device the user picked (any device in range, perhaps
     * somebody's headphones): the name is left out.
     */
    public static String logLine(String line, Map<String, String> secrets) {
        if (line == null) return "";
        Matcher m = LOG_LINE.matcher(oneLine(line));
        if (!m.matches()) return "";
        String time = m.group(1) == null ? "" : m.group(1), msg = m.group(2);
        if (msg.startsWith("paired with ")) msg = "paired with [device]";
        else if (msg.startsWith("pairing with ")) {
            Matcher bond = Pattern.compile(": createBond=(true|false)$").matcher(msg);
            msg = "pairing with [device]" + (bond.find() ? bond.group() : msg.endsWith(" failed or was refused") ? " failed or was refused" : "");
        } else {
            msg = redact(msg, secrets);
        }
        if (msg.length() > MAX_LINE) msg = cut(msg, MAX_LINE) + "\u2026";
        return time + msg;
    }

    // ---------------------------------------------------------------- the diagnostics text

    private static final String LOG_HEAD = "== Recent activity (the app's own log, newest last)";

    /** The diagnostics: every section, then the newest log lines. At most {@link #MAX_BYTES} bytes of UTF-8. */
    public static String diagnostics(Data d) {
        StringBuilder h = new StringBuilder();
        Map<String, String> sec = d.secrets;
        h.append("Hodegos diagnostics\n");
        h.append("Made by the app on this phone. No names, places, addresses, messages or routes are in it.\n\n");
        h.append("== App\n");
        kv(h, "Version", value(d.appVersion, 40) + " (" + d.versionCode + ")");
        if (!value(d.generatedAt, 40).isEmpty()) kv(h, "Report made", value(d.generatedAt, 40));
        h.append("\n== Phone\n");
        kv(h, "Android", value(d.androidRelease, 40) + " (SDK " + d.sdk + ")");
        kv(h, "Phone", (value(d.manufacturer, 60) + " " + value(d.phoneModel, 60)).trim());
        kv(h, "Language", value(d.locale, 40));
        h.append("\n== Settings\n");
        kv(h, "Navigation source", value(d.navSource, 60));
        kv(h, "Weather", d.weatherOn ? "on, for " + (value(d.weatherSource, 60).isEmpty() ? "?" : value(d.weatherSource, 60))
                + (d.weatherCelsius ? ", sent in Celsius" : "") : "off");
        kv(h, "Show missed calls", onOff(d.fwdMissed));
        kv(h, "Show incoming calls", onOff(d.fwdCalls));
        kv(h, "Show text messages", onOff(d.fwdSms));
        kv(h, "Show app notifications", onOff(d.fwdApps) + (d.fwdApps && d.fwdAppCount >= 0 ? " (" + d.fwdAppCount + " apps chosen)" : ""));
        kv(h, "Remember where I parked", onOff(d.parkOn) + (d.parkOn ? d.parkSaved ? ", a spot is saved" : ", no spot saved" : ""));
        kv(h, "Offline maps", d.osmFiles < 0 ? "unknown" : d.osmFiles == 0 ? "none"
                : d.osmFiles + ", " + Math.max(0, Math.round(d.osmBytes / 1e6)) + " MB");
        kv(h, "Place search on the phone", yesNo(d.placeSearch));
        h.append("\n== Permissions\n");
        kv(h, "Bluetooth (nearby devices)", yesNo(d.permBluetooth));
        kv(h, "Notifications", yesNo(d.permNotifications));
        kv(h, "Notification access", yesNo(d.permNotificationAccess));
        kv(h, "Location (approximate)", yesNo(d.permLocation));
        kv(h, "Location (precise)", yesNo(d.permPreciseLocation));
        kv(h, "Battery use restricted", yesNo(d.batteryRestricted));
        h.append("\n== Connection\n");
        kv(h, "Now", free(d.linkState, 80, sec));
        kv(h, "Bluetooth", d.bluetoothOn == null ? "unknown" : d.bluetoothOn ? "on" : "off");
        kv(h, "Navigating", d.navigating ? "yes" : "no");
        kv(h, "Last connect", orNever(value(d.lastConnect, 40)));
        kv(h, "Last disconnect", orNever(value(d.lastDisconnect, 40)));
        kv(h, "Reason", orUnknown(free(d.lastDisconnectReason, 200, sec)));
        kv(h, "Last failed connect", orNever(value(d.lastFailedConnect, 40)));
        if (!d.lastFailedConnect.isEmpty()) kv(h, "Why it failed", orUnknown(free(d.lastFailedConnectReason, 200, sec)));
        h.append("\n== Dash (as read at the last connect)\n");
        kv(h, "Model code", orUnknown(free(d.dashModel, 40, sec)));
        kv(h, "Firmware", orUnknown(free(d.dashFirmware, 40, sec)));
        kv(h, "Protocol", orUnknown(free(d.dashProtocol, 20, sec)));
        kv(h, "Max speed", d.dashMaxSpeed >= 0 ? String.valueOf(d.dashMaxSpeed) : "unknown");
        kv(h, "Languages", orUnknown(free(d.dashLanguages, 400, sec)));
        kv(h, "Distance unit", orUnknown(value(d.dashDistance, 20)));
        kv(h, "Temperature unit", orUnknown(value(d.dashTemperature, 20)));
        h.append("\n== Designs on the dash (a built-in one by name, your own as \"custom\")\n");
        if (d.designs.isEmpty()) h.append("none\n");
        for (Map.Entry<String, String> e : d.designs.entrySet()) kv(h, value(e.getKey(), 30), orUnknown(value(e.getValue(), 80)));
        h.append('\n');
        String head = h.toString();
        if (bytes(head) > MAX_BYTES - 200) head = cutBytes(head, MAX_BYTES - 200) + "\n";       // cannot happen with the limits above; the cap holds anyway

        List<String> lines = new ArrayList<>();
        List<String> log = d.log == null ? new ArrayList<>() : d.log;
        int from = Math.max(0, log.size() - MAX_LOG_LINES);
        for (int i = from; i < log.size(); i++) {
            String l = logLine(log.get(i), sec);
            if (!l.isEmpty()) lines.add(l);
        }
        // the cap: the oldest lines go first, the header always stays
        int budget = MAX_BYTES - bytes(head) - bytes(LOG_HEAD) - 120;       // 120: the note about lines left out, and the line ends
        int used = 0, first = lines.size();
        while (first > 0) {
            int n = bytes(lines.get(first - 1)) + 1;
            if (used + n > budget) break;
            used += n;
            first--;
        }
        int left = from + first;
        StringBuilder out = new StringBuilder(head).append(LOG_HEAD).append('\n');
        if (lines.isEmpty()) out.append("(nothing logged since the app started)\n");
        else if (left > 0) out.append("(").append(left).append(left == 1 ? " older line" : " older lines").append(" left out)\n");
        for (int i = first; i < lines.size(); i++) out.append(lines.get(i)).append('\n');
        return out.toString();
    }

    // ---------------------------------------------------------------- subject, body, checks

    /** null when "What happened?" says enough to act on, else what to tell the user. */
    public static String problemWith(String whatHappened) {
        String w = whatHappened == null ? "" : whatHappened.trim();
        if (w.isEmpty()) return "Please describe what happened.";
        int words = 0;
        for (String part : w.split("\\s+")) if (part.codePoints().anyMatch(Character::isLetterOrDigit)) words++;
        if (words < MIN_WORDS) return "Please describe what happened in a few words.";
        return null;
    }

    /** "Hodegos 1.0 report: " and the first {@link #SUBJECT_CHARS} characters of what happened, on one line. */
    public static String subject(String version, String whatHappened) {
        String w = oneLine(whatHappened == null ? "" : whatHappened).replaceAll("\\s+", " ").trim();
        String head = "Hodegos " + value(version, 40) + " report";
        if (w.isEmpty()) return head;
        boolean more = w.codePointCount(0, w.length()) > SUBJECT_CHARS;
        return head + ": " + (more ? cut(w, SUBJECT_CHARS).trim() + "\u2026" : w);
    }

    /** How the diagnostics travel with the message. */
    public static final int DIAG_NONE = 0, DIAG_ATTACHED = 1, DIAG_BELOW = 2;

    /** The message: a short header, the answers as typed, the scooter. */
    public static String body(String version, int versionCode, String whatHappened, String expected, String make, String model, String year, int diag) {
        StringBuilder b = new StringBuilder();
        b.append("Hodegos ").append(value(version, 40)).append(" (").append(versionCode).append(") problem report\n\n");
        b.append("What happened:\n").append(typed(whatHappened, "(nothing written)")).append("\n\n");
        b.append("What I expected:\n").append(typed(expected, "(not answered)")).append("\n\n");
        b.append("My scooter:\n");
        b.append("Make: ").append(typed(make, "(not given)")).append('\n');
        b.append("Model: ").append(typed(model, "(not given)")).append('\n');
        b.append("Year: ").append(typed(year, "(not given)")).append("\n\n");
        b.append(diag == DIAG_ATTACHED ? "Diagnostics: attached."
                : diag == DIAG_BELOW ? "Diagnostics: below." : "Diagnostics: not included.").append('\n');
        return b.toString();
    }

    /** Message and diagnostics as one text (for the clipboard, and for a mail app that takes no attachment). */
    public static String withDiagnostics(String body, String diagnostics) {
        if (diagnostics == null || diagnostics.isEmpty()) return body;
        return body + "\n----------------------------------------\n" + diagnostics;
    }

    /**
     * The same, at most max characters long: what the user wrote always stays (cut only if it alone is too
     * long), the diagnostics lose their end (the log, whose start is the oldest part) and say so.
     */
    public static String limited(String body, String diagnostics, int max) {
        String all = withDiagnostics(body, diagnostics);
        if (all.length() <= max) return all;
        String note = "\n[cut here: the rest did not fit into this message]\n";
        if (body.length() + note.length() + 200 >= max || diagnostics == null || diagnostics.isEmpty())
            return cut(body, Math.max(0, max - note.length())) + note;
        String sep = "\n----------------------------------------\n";
        return body + sep + cut(diagnostics, max - body.length() - sep.length() - note.length()) + note;
    }

    // ---------------------------------------------------------------- small helpers

    private static void kv(StringBuilder b, String k, String v) { b.append(k).append(": ").append(v).append('\n'); }

    private static String onOff(boolean b) { return b ? "on" : "off"; }

    private static String yesNo(Boolean b) { return b == null ? "not needed on this Android version" : b ? "yes" : "no"; }

    private static String orUnknown(String s) { return s.isEmpty() ? "unknown" : s; }

    private static String orNever(String s) { return s.isEmpty() ? "never" : s; }

    private static String typed(String s, String empty) {
        String t = s == null ? "" : s.replace("\r\n", "\n").replace('\r', '\n').trim();
        return t.isEmpty() ? empty : t;
    }

    /** Control characters and line breaks become spaces: a value stays on its own line. */
    private static String oneLine(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> b.appendCodePoint(Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029 ? ' ' : cp));
        return b.toString();
    }

    /** A value the app made itself (a version, a label): one line, limited length. */
    private static String value(String s, int max) {
        if (s == null) return "";
        String t = oneLine(s).trim();
        return t.codePointCount(0, t.length()) > max ? cut(t, max) : t;
    }

    /** A text from outside (the dash, an error message): one line, redacted, limited length. */
    private static String free(String s, int max, Map<String, String> secrets) {
        if (s == null) return "";
        return value(redact(oneLine(s), secrets), max);
    }

    /** The first n characters, never half of a pair (emoji). */
    static String cut(String s, int n) {
        if (n <= 0) return "";
        if (s.codePointCount(0, s.length()) <= n) return s;
        return s.substring(0, s.offsetByCodePoints(0, n));
    }

    private static int bytes(String s) { return s.getBytes(StandardCharsets.UTF_8).length; }

    private static String cutBytes(String s, int max) {
        int n = Math.min(s.codePointCount(0, s.length()), max);
        String t = cut(s, n);
        while (bytes(t) > max) t = cut(t, --n);
        return t;
    }

    /** Language ids (1 = the first) from the dash's bit field, as "1, 2, 5"; "" when none is set. */
    public static String languageList(byte[] bits) {
        if (bits == null) return "";
        StringBuilder b = new StringBuilder();
        for (int id = 1; id < bits.length * 8 && id < 128; id++) {
            if ((bits[id / 8] & (1 << (id % 8))) == 0) continue;
            if (b.length() > 0) b.append(", ");
            b.append(id);
        }
        return b.toString();
    }

    /** For tests and the screen: does this text still hold something {@link #redact} would change? */
    public static boolean isClean(String s, Map<String, String> secrets) { return redact(s, secrets).equals(s); }
}
