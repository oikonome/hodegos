package dev.hodegos;

import dev.hodegos.report.ReportBuilder;
import dev.hodegos.report.ReportBuilder.Data;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Self-tests for "Report a problem": the diagnostics have every section, nothing personal survives the
 * redaction (adversarial inputs), the size cap drops the oldest log lines and keeps the header, the subject
 * is cut. Made-up names, numbers, addresses and places only.
 */
final class ReportTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static final Map<String, String> NONE = new LinkedHashMap<>();

    private static String r(String s) { return ReportBuilder.redact(s, NONE); }

    private static Data sample() {
        Data d = new Data();
        d.appVersion = "0.8"; d.versionCode = 8; d.generatedAt = "2030-01-15 10:11";
        d.androidRelease = "15"; d.sdk = 35; d.manufacturer = "Acme"; d.phoneModel = "Phone 9"; d.locale = "en-US";
        d.navSource = "Google Maps";
        d.weatherOn = true; d.weatherSource = "a chosen city";
        d.fwdMissed = true; d.fwdApps = true; d.fwdAppCount = 3;
        d.permBluetooth = true; d.permNotifications = false; d.permNotificationAccess = true; d.permLocation = null;
        d.linkState = "waiting for the dash"; d.bluetoothOn = true;
        d.dashModel = "XY300"; d.dashFirmware = "1.23 (sync 1.23)"; d.dashProtocol = "1.2"; d.dashMaxSpeed = 180; d.dashLanguages = "1, 2, 5";
        d.dashDistance = "km"; d.dashTemperature = "Celsius";
        d.lastConnect = "2030-01-15 09:58"; d.lastDisconnect = "2030-01-15 10:05"; d.lastDisconnectReason = "read failed, socket might closed";
        d.lastFailedConnect = "2030-01-15 10:07"; d.lastFailedConnectReason = "the dash did not answer the opening exchange (clock)";
        d.designs.put("Clock", "Midnight"); d.designs.put("Speedometer", "custom"); d.designs.put("Weather", "none"); d.designs.put("Photo", "photo");
        d.log.add("09:58:01 sync OK, dash fw 1.23");
        d.log.add("09:58:02 opening exchange: [DASH_INFO[02] OK len=40]");
        d.log.add("10:05:00 disconnected: read failed");
        return d;
    }

    static void run() {
        sections();
        addresses();
        names();
        places();
        people();
        pathsAndLinks();
        keepsUseful();
        logLines();
        sizeCap();
        subjectAndBody();
        parkedSpot();
    }

    /** "Remember where I parked": the report says whether it is on and whether a spot is saved, and can say nothing more. */
    private static void parkedSpot() {
        Data d = sample();
        String off = ReportBuilder.diagnostics(d);
        d.parkOn = true;
        String on = ReportBuilder.diagnostics(d);
        d.parkSaved = true;
        d.permPreciseLocation = true;
        d.batteryRestricted = true;
        String saved = ReportBuilder.diagnostics(d);
        check(off.contains("Remember where I parked: off\n") && on.contains("Remember where I parked: on, no spot saved\n")
                        && saved.contains("Remember where I parked: on, a spot is saved\n") && saved.contains("Location (precise): yes") && saved.contains("Battery use restricted: yes"),
                "parked spot in the diagnostics: on or off, and whether a spot is saved");
        // no field of the report's data can hold a position: no number with a fraction anywhere in it
        boolean numeric = false;
        for (java.lang.reflect.Field f : Data.class.getDeclaredFields()) {
            Class<?> t = f.getType();
            String n = f.getName().toLowerCase();
            if (t == double.class || t == float.class || t == Double.class || t == Float.class || n.contains("lat") && !n.contains("late") || n.contains("lon")
                    || n.contains("spot") || n.contains("position")) { numeric = true; System.out.println("       field: " + f.getName()); }
        }
        check(!numeric, "parked spot: the report's data has no field that could hold a position (no decimal number, nothing named for one)");
        // should a position ever reach the app's log or a reason text, it is struck like any other
        d.log.add("10:09:00 parked spot saved at 12.345612, -23.456777 (accuracy 8.0)");
        d.log.add("10:09:01 open geo:12.345612,-23.456777?q=12.345612,-23.456777(Parked%20scooter)");
        d.log.add("10:09:02 spot lat=12.345612 lon=-23.456777");
        d.log.add("10:09:03 tile https://maps.example.org/17/12345/54321.png failed");
        d.lastDisconnectReason = "closed near 12.345612,-23.456777";
        String t = ReportBuilder.diagnostics(d);
        check(!t.contains("12.34") && !t.contains("23.45") && t.contains("parked spot saved at [location]")
                        && !t.contains("12345") && !t.contains("54321") && t.contains("https://maps.example.org/[...]")
                        && t.contains("Reason: closed near [location]"),
                "parked spot: coordinates in any spelling (plain, a geo: address, lat= and lon=) do not survive in a report");
    }

    private static void sections() {
        String t = ReportBuilder.diagnostics(sample());
        boolean all = true;
        for (String s : new String[]{"Hodegos diagnostics", "== App", "Version: 0.8 (8)", "Report made: 2030-01-15 10:11", "== Phone", "Android: 15 (SDK 35)",
                "Phone: Acme Phone 9", "Language: en-US", "== Settings", "Weather: on, for a chosen city",
                "Navigation source: Google Maps",
                "Show missed calls: on", "Show incoming calls: off", "Show text messages: off", "Show app notifications: on (3 apps chosen)",
                "== Permissions", "Bluetooth (nearby devices): yes", "Notifications: no", "Notification access: yes",
                "Location (approximate): not needed on this Android version", "== Connection", "Now: waiting for the dash", "Bluetooth: on",
                "Last connect: 2030-01-15 09:58", "Last disconnect: 2030-01-15 10:05", "Reason: read failed, socket might closed",
                "Last failed connect: 2030-01-15 10:07", "Why it failed: the dash did not answer the opening exchange (clock)",
                "== Dash (as read at the last connect)", "Model code: XY300", "Firmware: 1.23 (sync 1.23)", "Protocol: 1.2", "Max speed: 180",
                "Languages: 1, 2, 5", "Distance unit: km", "Temperature unit: Celsius", "== Designs on the dash", "Clock: Midnight",
                "Speedometer: custom", "Weather: none", "Photo: photo", "== Recent activity", "09:58:01 sync OK, dash fw 1.23", "10:05:00 disconnected: read failed"}) {
            if (!t.contains(s)) { all = false; System.out.println("       missing: " + s); }
        }
        check(all, "diagnostics: every section and value is there, log lines keep their time");
        Data e = new Data();
        String empty = ReportBuilder.diagnostics(e);
        check(empty.contains("Model code: unknown") && empty.contains("Last connect: never") && empty.contains("Weather: off")
                && empty.contains("Last failed connect: never") && !empty.contains("Why it failed")
                && empty.contains("(nothing logged since the app started)") && empty.contains("== Designs on the dash") && !empty.contains("null"),
                "diagnostics: a fresh install (nothing read from a dash yet) gives a complete report without \"null\"");
        check(ReportBuilder.languageList(new byte[]{0x26, 0x01}).equals("1, 2, 5, 8") && ReportBuilder.languageList(new byte[16]).isEmpty()
                && ReportBuilder.languageList(null).isEmpty(), "language list from the dash's bit field (id 0 is not a language)");
    }

    private static void addresses() {
        String[] macs = {"AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff", "Aa:bB:0c:1D:e2:F3", "AA-BB-CC-DD-EE-FF", "aa-bb-cc-dd-ee-ff", "00:11:22:33:44:55", "A1B2C3D4E5F6", "a1b2c3d4e5f6"};
        boolean ok = true;
        for (String m : macs) {
            for (String line : new String[]{m, "connect failed: " + m, "device=" + m + ", rssi", "(" + m + ")", "\"" + m + "\"", "to " + m + ".", m + " " + m}) {
                String out = r(line);
                if (out.toLowerCase().contains(m.toLowerCase()) || !out.contains("[address]")) { ok = false; System.out.println("       kept: " + line.replace(m, "<mac>")); }
            }
        }
        check(ok, "Bluetooth addresses go: upper and lower case, colons, dashes, no separators, in brackets, quotes and sentences");
        check(r("connect to AA:BB:CC:DD:EE:FF failed").equals("connect to [address] failed"), "the words around an address stay");
    }

    private static void names() {
        boolean ok = true;
        for (String n : new String[]{"Dashname-1A2B3C", "Dashname_1a2b3c", "Dashname 1A2B3C", "DASH-00FF7E", "dash-123456", "My Dash-ABCDEF"}) {
            String id = n.substring(n.length() - 6), out = r("found " + n + " nearby");
            if (out.contains(id) || !out.contains("[id]")) { ok = false; System.out.println("       kept the id of: " + n); }
        }
        check(ok, "the six hex digits at the end of a dash's Bluetooth name go (dash, underscore, space; upper and lower case)");
        check(r("odometer 123456 km").equals("odometer 123456 km") && r("a decade ago").equals("a decade ago") && r("bytes=482131 ms=5210").equals("bytes=482131 ms=5210"),
                "a plain six-digit number or a word made of hex letters is not taken for one");
        Data d = sample();
        d.secret("Bobs Scooter", "[dash name]").secret("Dashname-1A2B3C", "[dash]").secret("Carol's Phone", "[phone name]").secret("ab", "[x]").secret(null, "[y]");
        d.log.add("10:06:00 status of BOBS SCOOTER and bobs scooter");
        d.log.add("10:06:01 talking to dashname-1a2b3c from Carol's Phone");
        d.log.add("10:06:02 cab fabric about");
        d.dashModel = "Bobs Scooter";
        d.lastDisconnectReason = "link to Dashname-1A2B3C lost (AA:BB:CC:DD:EE:FF)";
        d.lastFailedConnectReason = "no socket: AA:BB:CC:DD:EE:FF refused (Dashname-1A2B3C)";
        String t = ReportBuilder.diagnostics(d), low = t.toLowerCase();
        check(!low.contains("bobs scooter") && !low.contains("dashname") && !low.contains("1a2b3c") && !low.contains("carol") && !low.contains("aa:bb")
                && t.contains("status of [dash name] and [dash name]") && t.contains("talking to [dash] from [phone name]")
                && t.contains("Model code: [dash name]") && t.contains("Reason: link to [dash] lost ([address])")
                && t.contains("Why it failed: no socket: [address] refused ([dash])"),
                "the dash's own name, its Bluetooth name and the phone's name go wherever they appear, whatever the case");
        check(t.contains("cab fabric about"), "a one- or two-letter name is not used as a filter (it would eat ordinary words)");
    }

    private static void places() {
        boolean ok = true;
        for (String c : new String[]{"12.3456, -23.4567", "12.3456,-23.4567", "12.3456 -23.4567", "-34.5678 145.6789", "12.34,-23.46", "12.3456; -23.4567",
                "12,3456; -23,4567", "12.3456\u00B0 N, 23.4567\u00B0 W", "12.3456N 23.4567W", "+12.3456 / -23.4567", "(12.3456, -23.4567)", "12.3456, 65.4321"}) {
            String out = r("weather for " + c + " failed");
            if (out.contains("12.3") || out.contains("12,3") || out.contains("23.4") || out.contains("23,4") || out.contains("65.4") || !out.contains("[location]")) {
                ok = false; System.out.println("       kept: " + c);
            }
        }
        check(ok, "coordinates go: comma, space, semicolon, slash, decimal commas, degree signs, brackets");
        String q = r("GET https://api.example.com/v1/forecast?latitude=12.34&longitude=-23.46&current=temp failed");
        String kv = r("lat=12.3 lon=-23.4 latitude: 12 Longitude -23.46 lng=12");
        check(!q.contains("12.34") && !q.contains("23.46") && q.contains("https://api.example.com/[...]") && !kv.matches(".*\\d.*"),
                "a web address keeps only its host; lat=/lon= values go even with one decimal or none");
    }

    private static void people() {
        boolean ok = true;
        for (String p : new String[]{"+1 555 555 0100", "+1 (555) 555-0100", "+15555550100", "+44 20 7946 0958", "+49 151 12345678", "+33.1.23.45.67.89",
                "+1-555-555-0100", "(555) 555-0100", "555-555-0100", "555.555.0100", "020 7946 0958", "5555550100"}) {
            String out = r("call from " + p + " ended");
            String digits = p.replaceAll("\\D", "");
            if (out.replaceAll("\\D", "").contains(digits.substring(digits.length() - 4)) || !(out.contains("[phone]") || out.contains("[number]"))) {
                ok = false; System.out.println("       kept: " + p);
            }
        }
        check(ok, "phone numbers go: +country with spaces, brackets, dashes, dots or nothing; local forms; a bare run of digits");
        boolean mail = true;
        for (String e : new String[]{"ann@example.com", "Ann.Example+tag@mail.example.co.uk", "a_b-c%d@example-host.org", "<ann@example.com>"}) {
            String out = r("from " + e + " now");
            if (out.contains("@") || out.toLowerCase().contains("ann") && !e.startsWith("a_b") || !out.contains("[email]")) { mail = false; System.out.println("       kept: " + e); }
        }
        check(mail, "e-mail addresses go (plus tags, sub-domains, angle brackets)");
    }

    private static void pathsAndLinks() {
        String a = r("java.io.FileNotFoundException: /data/user/0/dev.hodegos/files/designs/photos/ann-holiday.jpg (No such file)");
        String b = r("saved to /storage/emulated/0/Android/data/dev.hodegos/files/notes-20300115-101112.txt");
        String c = r("open content://com.android.providers.media.documents/document/image%3A1234 and file:///home/ann/x.png");
        String d = r("/home/ann/code/x");
        check(!a.contains("ann") && !a.contains("/data") && a.contains("[path]") && a.contains("(No such file)") && !b.contains("emulated") && b.contains("saved to [path]")
                && !c.contains("providers") && !c.contains("ann") && d.equals("[path]"), "file paths and content:// addresses go (they can hold a user or a file name)");
        check(r("loaded 12 designs from files/designs.json").equals("loaded 12 designs from files/designs.json") && r("sent 3/10").equals("sent 3/10"),
                "a short relative name and a count like 3/10 stay");
    }

    private static void keepsUseful() {
        boolean ok = true;
        for (String s : new String[]{"sync OK, dash fw 1.23", "opening exchange: [DASH_INFO[02] OK len=40, PHONE_STATE[02] OK len=2]",
                "settings baseline: dist=1 temp=1 timefmt=0 breath=0 bright=100 defdash=1 lang=0 shutdown=0 notifyOnNav=0 name=(4 chars)",
                "face upload 0x800100: OK task=3 files=12 bytes=48000 ms=5000", "navigation task not opened: BUSY, next try in 30 s",
                "weather: sent, condition 3, 4 forecast slots", "dash: text message -> OK", "report made 2030-01-15 10:11:12", "fw 1.23 proto 1.2 model XY300",
                "queued clock: Done. The dash has your new clock (48 KB in 5 s).", "navigation ended (15 updates, 3 images sent since start of the app)",
                "Hodegos 0.7 (7)", "dash screen: Speedometer", "12 of 200", "restarted by the system"}) {
            if (!r(s).equals(s)) { ok = false; System.out.println("       changed: " + s + " -> " + r(s)); }
        }
        check(ok, "the lines the app really writes pass unchanged (versions, counts, dates, times, status words)");
        check(ReportBuilder.isClean("sync OK", NONE) && !ReportBuilder.isClean("to AA:BB:CC:DD:EE:FF", NONE) && r(null).isEmpty() && r("").isEmpty()
                && r(r("x AA:BB:CC:DD:EE:FF +1 555 555 0100 a@b.cd 12.34, -23.46 /a/b/c")).equals(r("x AA:BB:CC:DD:EE:FF +1 555 555 0100 a@b.cd 12.34, -23.46 /a/b/c")),
                "redacting twice changes nothing more; null and empty are fine");
    }

    private static void logLines() {
        check(ReportBuilder.logLine("10:00:00 paired with Ann's Headphones", NONE).equals("10:00:00 paired with [device]")
                && ReportBuilder.logLine("10:00:01 pairing with Ann's Headphones failed or was refused", NONE).equals("10:00:01 pairing with [device] failed or was refused")
                && ReportBuilder.logLine("10:00:02 pairing with Ann's: createBond=x: createBond=true", NONE).equals("10:00:02 pairing with [device]: createBond=true")
                && ReportBuilder.logLine("paired with X", NONE).equals("paired with [device]"),
                "pairing lines lose the name of the Bluetooth device the user picked");
        String multi = ReportBuilder.logLine("10:00:05 first\nsecond\r\n\tthird \u2028fourth", NONE);
        String longLine = ReportBuilder.logLine("10:00:06 " + "x".repeat(1000), NONE);
        check(!multi.contains("\n") && !multi.contains("\r") && multi.startsWith("10:00:05 first second") && longLine.length() == 9 + ReportBuilder.MAX_LINE + 1 && longLine.endsWith("\u2026")
                && ReportBuilder.logLine(null, NONE).isEmpty(), "a log entry stays one line and is cut at " + ReportBuilder.MAX_LINE + " characters");
        Data d = sample();
        d.log = new ArrayList<>();
        for (int i = 0; i < 450; i++) d.log.add(String.format("10:%02d:%02d line %d", i / 60, i % 60, i));
        String t = ReportBuilder.diagnostics(d);
        check(!t.contains(" line 249\n") && t.contains(" line 250\n") && t.contains(" line 449\n") && t.contains("(250 older lines left out)")
                && t.indexOf(" line 250\n") < t.indexOf(" line 449\n"), "only the newest " + ReportBuilder.MAX_LOG_LINES + " log lines go in, oldest first, and the report says how many were left out");
    }

    private static void sizeCap() {
        Data d = sample();
        d.log = new ArrayList<>();
        for (int i = 0; i < 200; i++) d.log.add(String.format("11:%02d:%02d entry-%03d ", i / 60, i % 60, i) + "\u00E9\u4E2D\uD83D\uDE00".repeat(70));     // long lines of 2-, 3- and 4-byte characters
        String t = ReportBuilder.diagnostics(d);
        int size = t.getBytes(StandardCharsets.UTF_8).length;
        int kept = 0, firstKept = -1;
        for (int i = 0; i < 200; i++) if (t.contains(String.format("entry-%03d ", i))) { kept++; if (firstKept < 0) firstKept = i; }
        check(size <= ReportBuilder.MAX_BYTES && size > ReportBuilder.MAX_BYTES - 2000, "size cap: the diagnostics are at most 64 KB of UTF-8 (" + size + " bytes) and use the room there is");
        check(kept > 0 && kept < 200 && firstKept == 200 - kept && t.contains("entry-199 ") && t.contains("(" + firstKept + " older lines left out)"),
                "size cap: the oldest log lines are dropped, the newest " + kept + " stay in order");
        check(t.startsWith("Hodegos diagnostics") && t.contains("== Dash (as read at the last connect)") && t.contains("Model code: XY300") && t.contains("Photo: photo")
                && t.indexOf("== Recent activity") > t.indexOf("== Designs on the dash"), "size cap: the header with every section stays whole");
        Data huge = sample();
        huge.dashLanguages = "9".repeat(5000); huge.lastDisconnectReason = "why ".repeat(5000); huge.dashModel = "M".repeat(5000); huge.linkState = "s".repeat(5000);
        for (int i = 0; i < 2000; i++) huge.designs.put("Screen" + i, "x".repeat(500));
        huge.log = new ArrayList<>();
        for (int i = 0; i < 5000; i++) huge.log.add("12:00:00 " + "y".repeat(5000));
        int hs = ReportBuilder.diagnostics(huge).getBytes(StandardCharsets.UTF_8).length;
        check(hs <= ReportBuilder.MAX_BYTES, "size cap: holds even when every value is absurdly long (" + hs + " bytes)");
        Data one = sample();
        one.log = new ArrayList<>(List.of("13:00:00 only line"));
        check(ReportBuilder.diagnostics(one).endsWith("13:00:00 only line\n") && !ReportBuilder.diagnostics(one).contains("left out"), "a short log is all there, with no note");
    }

    private static void subjectAndBody() {
        String what = "The clock design did not appear on the dash after I pressed send, and then the app said it was waiting";
        String s = ReportBuilder.subject("0.7", what);
        check(s.equals("Hodegos 0.7 report: " + what.substring(0, 60).trim() + "\u2026") && s.length() <= 20 + 60 + 1,
                "subject: \"Hodegos <version> report:\" and the first 60 characters of what happened");
        check(ReportBuilder.subject("0.7", "Short one").equals("Hodegos 0.7 report: Short one") && ReportBuilder.subject("0.7", "  two\n lines\t here ").equals("Hodegos 0.7 report: two lines here")
                && ReportBuilder.subject("0.7", "").equals("Hodegos 0.7 report") && ReportBuilder.subject("0.7", null).equals("Hodegos 0.7 report")
                && ReportBuilder.subject("0.7", "x".repeat(60)).equals("Hodegos 0.7 report: " + "x".repeat(60)),
                "subject: short text as it is, line breaks become spaces, exactly 60 characters are not cut");
        String emoji = ReportBuilder.subject("0.7", "a".repeat(59) + "\uD83D\uDE00\uD83D\uDE00");
        check(emoji.endsWith("\uD83D\uDE00\u2026") && emoji.codePointCount(0, emoji.length()) == 20 + 61, "subject: the cut never splits an emoji");
        check(ReportBuilder.problemWith("") != null && ReportBuilder.problemWith("   \n") != null && ReportBuilder.problemWith(null) != null && ReportBuilder.problemWith("broken") != null
                && ReportBuilder.problemWith("it broke") != null && ReportBuilder.problemWith("!!! ??? ...") != null && ReportBuilder.problemWith("clock not shown") == null
                && ReportBuilder.problemWith("La pantalla qued\u00F3 negra") == null, "\"What happened?\" is required and needs a few words");
        String body = ReportBuilder.body("0.7", 7, " It broke at 5.\nTwice. ", "", "Acme", "Rider 300", null, ReportBuilder.DIAG_ATTACHED);
        check(body.startsWith("Hodegos 0.7 (7) problem report\n") && body.contains("What happened:\nIt broke at 5.\nTwice.\n") && body.contains("What I expected:\n(not answered)")
                && body.contains("Make: Acme\n") && body.contains("Model: Rider 300\n") && body.contains("Year: (not given)\n") && body.contains("Diagnostics: attached.")
                && ReportBuilder.body("0.7", 7, "x", "y", "", "", "", ReportBuilder.DIAG_NONE).contains("Diagnostics: not included.")
                && ReportBuilder.body("0.7", 7, "x", "y", "", "", "2021", ReportBuilder.DIAG_BELOW).contains("Year: 2021\n\nDiagnostics: below."),
                "message body: header, the answers as typed, make, model and year, and how the diagnostics travel");
        String diag = ReportBuilder.diagnostics(sample());
        String full = ReportBuilder.withDiagnostics(body, diag);
        String lim = ReportBuilder.limited(body, diag + "z".repeat(20000), 3000);
        String tiny = ReportBuilder.limited("b".repeat(5000), diag, 3000);
        check(full.startsWith(body) && full.endsWith(diag) && ReportBuilder.withDiagnostics(body, "").equals(body) && ReportBuilder.limited(body, diag, 100000).equals(full)
                && lim.length() <= 3000 && lim.startsWith(body) && lim.contains("== App") && lim.contains("[cut here") && !lim.endsWith("z")
                && tiny.length() <= 3000 && tiny.contains("[cut here"),
                "inline fallback: message first, then the diagnostics, cut to a safe length with a note");
    }
}
