package dev.hodegos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.Proto;
import dev.hodegos.report.ReportBuilder;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Settings, "Report a problem": what happened, what was expected, the scooter's make, model and year, and
 * (unless unticked) diagnostics the user can read first. Hodegos sends nothing itself: "Send by email"
 * opens the user's mail app with the message addressed to {@link Config#REPORT_EMAIL} and the diagnostics
 * attached as a text file (through {@link ShareProvider}, read-only, for that one app). Without a mail app
 * that takes an attachment the diagnostics go into the message text; without any mail app the report can
 * be copied. The text itself is made by {@link ReportBuilder}, which also takes out anything personal.
 */
public class ReportActivity extends Activity {
    private static final int ID_WHAT = 0x7001, ID_EXPECTED = 0x7002, ID_MAKE = 0x7003, ID_MODEL = 0x7004, ID_YEAR = 0x7005, ID_ATTACH = 0x7006;
    /** Attachments of earlier reports stay this long: the mail app reads the file only when the user presses send there. */
    private static final long KEEP_ATTACHMENT_MS = 24 * 3600_000L;
    static final String SEND_NOTE = "Opens your email app. Nothing is sent until you press send there.";

    private EditText what, expected, make, model, year;
    private CheckBox attach;
    private TextView whatError, status;
    private LinearLayout fallback;
    private ScrollView scroll;
    /** The typed texts as they last went to a mail app or the clipboard: Back does not ask about these. */
    private String handedOver = "";
    /** The diagnostics as the user last saw them ("See what will be sent"): what is sent is that very text. */
    private String shown;

    static void open(Activity a) { a.startActivity(new Intent(a, ReportActivity.class)); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = Ui.screen(this, "Report a problem", true);
        scroll = (ScrollView) root.getParent();
        SharedPreferences p = Config.p(this);

        root.addView(Ui.body(this, "Tell us what went wrong. " + SEND_NOTE), Ui.block(this, 4));

        LinearLayout c1 = Ui.card(this);
        c1.addView(labelFor(Ui.label(this, "What happened?"), ID_WHAT));
        what = Ui.input(this, "For example: the dash still shows the old clock.", 4);
        what.setId(ID_WHAT);
        what.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4000)});
        c1.addView(what, Ui.block(this, 6));
        whatError = Ui.text(this, Ui.T_SMALL, Ui.WARN, false);
        Ui.show(whatError, false);
        c1.addView(whatError, Ui.block(this, 6));
        root.addView(c1, Ui.block(this, 12));

        LinearLayout c2 = Ui.card(this);
        c2.addView(labelFor(Ui.label(this, "What did you expect? (optional)"), ID_EXPECTED));
        expected = Ui.input(this, "What should have happened instead.", 2);
        expected.setId(ID_EXPECTED);
        expected.setFilters(new InputFilter[]{new InputFilter.LengthFilter(2000)});
        c2.addView(expected, Ui.block(this, 6));
        root.addView(c2, Ui.block(this, 12));

        LinearLayout c3 = Ui.card(this);
        c3.addView(Ui.label(this, "Your scooter"));
        c3.addView(Ui.small(this, "Optional. Helps us know which scooters work."));
        make = field(c3, "Make", ID_MAKE, p.getString(Config.SCOOTER_MAKE, ""), 40);
        model = field(c3, "Model", ID_MODEL, p.getString(Config.SCOOTER_MODEL, ""), 40);
        year = field(c3, "Year", ID_YEAR, p.getString(Config.SCOOTER_YEAR, ""), 4);
        year.setInputType(InputType.TYPE_CLASS_NUMBER);
        root.addView(c3, Ui.block(this, 12));

        LinearLayout c4 = Ui.card(this);
        c4.addView(Ui.label(this, "Diagnostics"));
        attach = Ui.check(this, "Attach diagnostics (recommended)", true, (v, on) -> {});
        attach.setId(ID_ATTACH);
        c4.addView(attach);
        c4.addView(Ui.small(this, "App version, phone model, settings, dash details and recent activity. "
                + "No names, addresses, places, messages or routes."));
        c4.addView(Ui.secondary(this, "See what will be sent", v -> preview()), Ui.block(this, 10));
        root.addView(c4, Ui.block(this, 12));

        root.addView(Ui.primary(this, "Send by email", v -> send()), Ui.block(this, 16));
        TextView note = Ui.small(this, "The report goes to " + Config.REPORT_EMAIL + ".");
        root.addView(note, Ui.block(this, 8));
        status = Ui.text(this, Ui.T_SMALL, Ui.OK, false);
        Ui.show(status, false);
        root.addView(status, Ui.block(this, 8));

        fallback = Ui.card(this);
        fallback.addView(Ui.text(this, "No email app took the report.", Ui.T_BODY, Ui.WARN, true));
        fallback.addView(Ui.text(this, "Copy it and paste it into an email to:", Ui.T_SMALL, Ui.DIM, false));
        TextView addr = Ui.text(this, Config.REPORT_EMAIL, Ui.T_BODY, Ui.TEXT, true);
        addr.setTextIsSelectable(true);
        fallback.addView(addr);
        fallback.addView(Ui.secondary(this, "Copy report", v -> copy()), Ui.block(this, 10));
        Ui.show(fallback, false);
        root.addView(fallback, Ui.block(this, 12));

        root.addView(Ui.quiet(this, "Copy the report instead", v -> copy()), Ui.block(this, 8));
        deleteOldAttachments();
    }

    /** The label of a field. A description on the field itself would be read instead of what is typed in it. */
    private static TextView labelFor(TextView label, int id) {
        label.setLabelFor(id);
        return label;
    }

    private EditText field(LinearLayout into, String name, int id, String value, int max) {
        into.addView(labelFor(Ui.text(this, name, Ui.T_SMALL, Ui.DIM, true), id), Ui.block(this, 10));
        EditText e = Ui.input(this, "", 1);
        e.setId(id);
        e.setText(value);
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        into.addView(e, Ui.block(this, 2));
        return e;
    }

    @Override
    protected void onStart() {
        super.onStart();
        DashService.appInForeground(this);
    }

    @Override
    protected void onPause() {
        rememberScooter();
        super.onPause();
    }

    @Override
    protected void onStop() {
        shown = null;       // back from the mail app later: a new report gets new diagnostics
        super.onStop();
    }

    private String typed() { return text(what) + text(expected); }

    @Override
    public void onBackPressed() {
        if (typed().isEmpty() || typed().equals(handedOver)) { super.onBackPressed(); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Discard the report?")
                .setPositiveButton("Keep writing", null)
                .setNegativeButton("Discard", (d, w) -> finish()).show();
    }

    private static String text(EditText e) { return e.getText() == null ? "" : e.getText().toString().trim(); }

    private void rememberScooter() {
        if (make == null) return;
        SharedPreferences p = Config.p(this);
        String mk = text(make), md = text(model), yr = text(year);
        if (mk.equals(p.getString(Config.SCOOTER_MAKE, "")) && md.equals(p.getString(Config.SCOOTER_MODEL, "")) && yr.equals(p.getString(Config.SCOOTER_YEAR, ""))) return;
        p.edit().putString(Config.SCOOTER_MAKE, mk).putString(Config.SCOOTER_MODEL, md).putString(Config.SCOOTER_YEAR, yr).apply();
    }

    // ---------------------------------------------------------------- the texts

    private String[] version() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return new String[]{String.valueOf(pi.versionName), String.valueOf(pi.versionCode)};
        } catch (Exception e) {
            return new String[]{"?", "0"};
        }
    }

    private static int number(String s) { try { return Integer.parseInt(s); } catch (NumberFormatException e) { return 0; } }

    /** The diagnostics for this report: the text the user looked at on this visit to the screen, if they did, else made now. */
    private String diagnostics() {
        return shown != null ? shown : ReportBuilder.diagnostics(collect(this));
    }

    private String body(int diag) {
        String[] v = version();
        return ReportBuilder.body(v[0], number(v[1]), text(what), text(expected), text(make), text(model), text(year), diag);
    }

    private static String when(long ms) { return ms <= 0 ? "" : new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms)); }

    /**
     * Everything the diagnostics say, read from the settings and the running service. Nothing personal has a
     * place in {@link ReportBuilder.Data}; the names the app knows (the dash's, the phone's, the weather city,
     * the user's designs) are handed over only as texts to strike from the log.
     */
    static ReportBuilder.Data collect(Context c) {
        ReportBuilder.Data d = new ReportBuilder.Data();
        SharedPreferences p = Config.p(c);
        try {
            android.content.pm.PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            d.appVersion = String.valueOf(pi.versionName);
            d.versionCode = pi.versionCode;
        } catch (Exception ignored) {
        }
        d.generatedAt = when(System.currentTimeMillis());
        d.androidRelease = String.valueOf(Build.VERSION.RELEASE);
        d.sdk = Build.VERSION.SDK_INT;
        d.manufacturer = String.valueOf(Build.MANUFACTURER);
        d.phoneModel = String.valueOf(Build.MODEL);
        d.locale = Locale.getDefault().toLanguageTag();

        d.navSource = Config.navSourceLabel(c);
        d.weatherOn = WeatherFeed.enabled(c);
        d.weatherSource = WeatherFeed.SRC_DEVICE.equals(WeatherFeed.source(c)) ? "the phone's location" : "a chosen city";
        d.weatherCelsius = Config.flag(c, WeatherFeed.SEND_C);
        d.fwdCalls = Config.flag(c, Config.FWD_CALLS);
        d.fwdMissed = Config.flag(c, Config.FWD_MISSED);
        d.fwdSms = Config.flag(c, Config.FWD_SMS);
        d.fwdApps = Config.flag(c, Config.FWD_APPS);
        try { d.fwdAppCount = Config.forwardedAppCount(c); } catch (RuntimeException ignored) {}
        d.parkOn = ParkedSpot.enabled(c);           // yes or no, and whether a spot is saved: never the spot
        d.parkSaved = d.parkOn && ParkedSpot.saved(c);

        d.permBluetooth = Build.VERSION.SDK_INT < 31 ? null
                : (Boolean) (Perms.granted(c, Manifest.permission.BLUETOOTH_CONNECT) && Perms.granted(c, Manifest.permission.BLUETOOTH_SCAN));
        try {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            d.permNotifications = Build.VERSION.SDK_INT >= 33 ? Perms.granted(c, Manifest.permission.POST_NOTIFICATIONS) : nm != null && nm.areNotificationsEnabled();
        } catch (RuntimeException e) {
            d.permNotifications = false;
        }
        d.permNotificationAccess = Config.notificationAccess(c);
        d.batteryRestricted = Build.VERSION.SDK_INT < 28 ? null : (Boolean) Perms.backgroundRestricted(c);
        d.permLocation = WeatherFeed.hasLocationPermission(c);
        d.permPreciseLocation = ParkedSpot.hasFine(c);

        DashService s = DashService.get();
        Dash dash = s == null ? null : s.dash();
        boolean connected = s != null && s.isConnected();
        if (s == null) d.linkState = Config.userQuit(c) ? "stopped by the user" : !DashService.hasBtPermission(c) ? "not running: no Bluetooth permission"
                : !DashService.startError().isEmpty() ? "not running: the system did not let it start" : "not running";
        else if (connected) d.linkState = "connected";
        else if (Config.lastDash(c) == null) d.linkState = "no dash paired";
        else if (s.isConnecting()) d.linkState = "connecting";
        else if (Config.userDisconnected(c)) d.linkState = "disconnected by the user";
        else d.linkState = "waiting for the dash";
        d.bluetoothOn = DashService.bluetoothOn(c);
        try { d.navigating = (s != null ? s.nav().current() : DashService.navState()).active; } catch (RuntimeException ignored) {}
        // offline maps: how many files and how big together, never which (their names say where the user rides)
        try {
            int files = Osm.installedFiles(c);
            long bytes = Osm.installedBytes(c);
            d.osmFiles = files;
            d.osmBytes = bytes;
        } catch (RuntimeException ignored) {}
        try { d.placeSearch = android.location.Geocoder.isPresent(); } catch (RuntimeException ignored) {}

        d.dashModel = p.getString(Config.DASH_MODEL, "");
        d.dashFirmware = p.getString(Config.DASH_FW, "");
        d.dashProtocol = p.getString(Config.DASH_PROTO, "");
        d.dashMaxSpeed = p.getInt(Config.DASH_MAX_SPEED, -1);
        d.dashLanguages = p.getString(Config.DASH_LANGS, "");
        if (Config.dashUnitsKnown(c)) {
            d.dashDistance = Config.dashMiles(c) ? "miles" : "km";
            d.dashTemperature = Config.dashFahrenheit(c) ? "Fahrenheit" : "Celsius";
        }
        d.lastConnect = when(p.getLong(Config.LAST_CONNECT_AT, 0));
        d.lastDisconnect = when(p.getLong(Config.LAST_DISCONNECT_AT, 0));
        d.lastDisconnectReason = p.getString(Config.LAST_DISCONNECT_WHY, "");
        d.lastFailedConnect = when(p.getLong(Config.LAST_CONNECT_FAILED_AT, 0));
        d.lastFailedConnectReason = p.getString(Config.LAST_CONNECT_FAILED_WHY, "");

        // the designs: a built-in one by the name of its style, anything else only as "custom"
        for (String kind : ThemeSpec.KINDS) {
            String screen = kind.substring(0, 1).toUpperCase(Locale.US) + kind.substring(1), v = "none (the dash's own)";
            try {
                ThemeSpec spec = Faces.applied(c, kind);
                if (spec != null) {
                    v = Designs.isBuiltIn(spec) ? Designs.label(spec.style) : "custom";
                    if (!Designs.isBuiltIn(spec)) d.secret(spec.name, "[design]");
                }
                ThemeSpec waiting = Faces.pending(c, kind);
                if (waiting != null) {
                    v += ", another waits to be sent";
                    if (!Designs.isBuiltIn(waiting)) d.secret(waiting.name, "[design]");
                }
            } catch (RuntimeException e) {
                v = "unknown";
            }
            d.designs.put(screen, v);
        }
        d.designs.put("Photo", Faces.appliedPhoto(c) != null ? "a photo" : "none");

        // names the app knows and the report must not hold
        d.secret(p.getString(Config.PAIRED_NAME, null), "[dash]").secret(DashService.pairedName, "[dash]");
        d.secret(p.getString(Config.DASH_USER_NAME, null), "[dash name]");
        Proto.Prefs pr = dash == null ? null : dash.baseline;
        if (pr != null) d.secret(pr.name, "[dash name]");
        String last = Config.lastDash(c);
        d.secret(last, "[address]");
        String city = p.getString(WeatherFeed.CITY, "");
        d.secret(city, "[place]");
        for (String part : city.split(",")) d.secret(part, "[place]");
        try {
            BluetoothManager bm = (BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter a = bm == null ? null : bm.getAdapter();
            if (a != null && DashService.hasBtPermission(c)) {
                d.secret(a.getName(), "[phone name]");
                if (last != null) d.secret(a.getRemoteDevice(last).getName(), "[dash]");
            }
        } catch (RuntimeException ignored) {       // no permission, Bluetooth off
        }
        for (String key : new String[]{"device_name", "bluetooth_name"}) {
            try { d.secret(android.provider.Settings.Global.getString(c.getContentResolver(), key), "[phone name]"); } catch (RuntimeException ignored) {}
            try { d.secret(android.provider.Settings.Secure.getString(c.getContentResolver(), key), "[phone name]"); } catch (RuntimeException ignored) {}
        }
        d.log = DashService.recentLog();
        return d;
    }

    // ---------------------------------------------------------------- see what will be sent

    private void preview() {
        String text = shown = ReportBuilder.diagnostics(collect(this));
        TextView t = Ui.text(this, text, 12, Ui.DIM, false);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        ScrollView sv = new ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(attach.isChecked() ? "Diagnostics that will be sent" : "Diagnostics (not attached now)")
                .setView(sv).setPositiveButton("Close", null).show();
    }

    // ---------------------------------------------------------------- send, or copy

    /** Checks "What happened?"; shows what is missing and returns false when it does not say enough. */
    private boolean ready() {
        String problem = ReportBuilder.problemWith(text(what));
        whatError.setText(problem == null ? "" : problem);
        Ui.show(whatError, problem != null);
        if (problem != null) {
            what.requestFocus();
            scroll.smoothScrollTo(0, 0);
            whatError.announceForAccessibility(problem);
        }
        return problem == null;
    }

    private void say(String msg, int color) {
        status.setText(msg);
        status.setTextColor(color);
        Ui.show(status, true);
        status.announceForAccessibility(msg);
    }

    private void deleteOldAttachments() {
        try {
            File[] old = ShareProvider.dir(this).listFiles();
            long cutoff = System.currentTimeMillis() - KEEP_ATTACHMENT_MS;
            if (old != null) for (File f : old) if (ShareProvider.isReport(f.getName()) && f.lastModified() < cutoff) f.delete();
        } catch (RuntimeException ignored) {
        }
    }

    /** Write the diagnostics into cache/share and return the address the mail app may read them at. */
    private Uri attachment(String diagnostics) throws IOException {
        File dir = ShareProvider.dir(this);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no room to prepare the file");
        String name = ShareProvider.reportName();
        Files.write(new File(dir, name).toPath(), diagnostics.getBytes(StandardCharsets.UTF_8));
        return ShareProvider.uriFor(this, name);
    }

    private void send() {
        if (!ready()) return;
        rememberScooter();
        Ui.show(fallback, false);
        boolean withDiag = attach.isChecked();
        String diag = withDiag ? diagnostics() : "";
        String subject = ReportBuilder.subject(version()[0], text(what));

        // 1. a mail app that takes the message with the diagnostics as an attached file
        try {
            Intent send = new Intent(Intent.ACTION_SEND).setType("message/rfc822")
                    .putExtra(Intent.EXTRA_EMAIL, new String[]{Config.REPORT_EMAIL})
                    .putExtra(Intent.EXTRA_SUBJECT, subject)
                    .putExtra(Intent.EXTRA_TEXT, body(withDiag ? ReportBuilder.DIAG_ATTACHED : ReportBuilder.DIAG_NONE));
            if (withDiag) {
                Uri uri = attachment(diag);
                send.putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri("Hodegos diagnostics", uri));
            }
            // only apps that write e-mail (those that answer mailto:), not every app that can share a file
            send.setSelector(new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")));
            startActivity(send);
            handedOver = typed();
            say("Your email app has the report. Press send there.", Ui.OK);
            return;
        } catch (IOException | RuntimeException e) {       // no such app, or the file could not be written
            DashService.logLine("report: no email app took the attachment (" + e.getClass().getSimpleName() + ")");
        }

        // 2. any mail app, the diagnostics inside the message text (shortened to what such an address may carry)
        try {
            String text = ReportBuilder.limited(body(withDiag ? ReportBuilder.DIAG_BELOW : ReportBuilder.DIAG_NONE), diag, ReportBuilder.MAILTO_MAX);
            Uri mailto = Uri.parse("mailto:" + Config.REPORT_EMAIL + "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(text.replace("\n", "\r\n")));
            startActivity(new Intent(Intent.ACTION_SENDTO, mailto));
            handedOver = typed();
            say("Your email app has the report. Press send there.", Ui.OK);
            return;
        } catch (RuntimeException e) {
            DashService.logLine("report: no email app on this phone (" + e.getClass().getSimpleName() + ")");
        }

        // 3. nothing writes e-mail here: the user copies the report
        Ui.show(status, false);
        Ui.show(fallback, true);
        fallback.announceForAccessibility("No email app took the report. Use Copy report.");
        scroll.post(() -> scroll.smoothScrollTo(0, fallback.getBottom()));
    }

    private void copy() {
        if (!ready()) return;
        rememberScooter();
        boolean withDiag = attach.isChecked();
        String all = "To: " + Config.REPORT_EMAIL + "\nSubject: " + ReportBuilder.subject(version()[0], text(what)) + "\n\n"
                + ReportBuilder.withDiagnostics(body(withDiag ? ReportBuilder.DIAG_BELOW : ReportBuilder.DIAG_NONE), withDiag ? diagnostics() : "");
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("Hodegos report", all));
            handedOver = typed();
            say("Copied. Paste it into an email to " + Config.REPORT_EMAIL + ". Nothing was sent.", Ui.OK);
        } catch (RuntimeException e) {
            say("Could not copy the report on this phone.", Ui.WARN);
        }
    }
}
