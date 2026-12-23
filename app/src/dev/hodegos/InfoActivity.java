package dev.hodegos;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Settings, About: "Privacy" (what Hodegos reads, keeps and sends, in plain words and at most three short points a
 * card; what a problem report leaves out) and "License" (a short summary of the GPL-3.0, the credits for
 * the data sources, and the full license texts, read from the assets the build copies in).
 */
public class InfoActivity extends Activity {
    static final String EXTRA_PAGE = "page", PRIVACY = "privacy", LICENSE = "license";
    private boolean alive;

    static void open(Activity a, String page) { a.startActivity(new Intent(a, InfoActivity.class).putExtra(EXTRA_PAGE, page)); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        if (LICENSE.equals(getIntent().getStringExtra(EXTRA_PAGE))) license(); else privacy();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        super.onDestroy();
    }

    private LinearLayout section(LinearLayout root, String title, String text) {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, title));
        TextView t = Ui.text(this, text, Ui.T_SMALL, Ui.DIM, false);
        t.setLineSpacing(0, 1.18f);
        card.addView(t);
        root.addView(card, Ui.block(this, 12));
        return card;
    }

    private void privacy() {
        LinearLayout root = Ui.screen(this, "Privacy", true);
        TextView lead = Ui.body(this, "No account, no ads, no analytics. Hodegos talks to your dash over Bluetooth and has no server of its own.");
        root.addView(lead, Ui.block(this, 4));
        boolean miles = Config.dashMiles(this);
        section(root, "Internet use",
                "Only when you use these:\n\n"
                + "\u2022 Weather and its city search.\n\n"
                + (PackSource.get(this) != null ? "\u2022 Offline map downloads, from Google Play.\n\n" : "")
                + "\u2022 Place search, through the phone's location service (Google's on most phones).\n\n"
                + "Nothing else. Routes are computed on the phone.");
        section(root, "Location",
                "Optional. \"All the time\" is asked only if you choose it for \"Remember where I parked\", and used only to save the parked spot. With the app closed, it reads location only to save the parked spot (when the key is turned off or the dash disconnects) and during a navigation you started.\n\n"
                + "\u2022 Approximate: weather by phone's location (rounded to about " + (miles ? "0.6 mi" : "1 km") + "), \"Around me\" map downloads.\n\n"
                + "\u2022 Precise: the parked spot and offline navigation.\n\n"
                + "\u2022 On Android 11 and older, Android also wants it for the Bluetooth scan that finds your dash.\n\n"
                + "\u2022 Positions stay on the phone, except as listed below.");
        section(root, "Notifications",
                "\u2022 Google Maps directions, to draw them on the dash.\n\n"
                + "\u2022 Calls, messages and app notifications only if you switch them on.\n\n"
                + "\u2022 Nothing is stored. What your lock screen hides stays hidden on the dash.");
        section(root, "Bluetooth, photos, the dash",
                "\u2022 Bluetooth: to find, pair with and talk to your dash.\n\n"
                + "\u2022 Photos: only one you pick.\n\n"
                + "\u2022 From the dash: model code, firmware and protocol version, top speed, languages, settings (with the name set on it), key on or off, current speed, odometer, current screen.");
        section(root, "Stored on the phone",
                "\u2022 Settings, your dash's Bluetooth address and name and what it reported about itself, your designs and photos, your scooter's make, model and year if you typed them.\n\n"
                + "\u2022 The latest parked spot,"
                + " recent places and favorites,"
                + " the weather city or last rough location.\n\n"
                + "\u2022 Offline maps.\n\n"
                + "\u2022 A short activity log without messages, positions or places.\n\n"
                + "Nothing goes into Android's backups. Uninstalling removes it all.");
        section(root, "What leaves the phone",
                "\u2022 To your dash: the time, the phone's battery level, designs, directions, weather and the notifications you chose.\n\n"
                + "\u2022 Open-Meteo, while weather is on: your rough location or city, and the city name you type."
        );
        section(root, "Other apps and services",
                "\u2022 The phone's location service, for weather by phone's location: the rough location"
                + "; for place search: the words you search for with the rough region you are in (not your position)"
                + ".\n\n"
                + (PackSource.get(this) != null ? "\u2022 Google Play, when you download offline maps: which maps you want.\n\n" : "")
                + "\u2022 \"Open in maps app\", \"Share\" and \"Report a problem\" go to an app you choose, only when you tap them.\n\n"
                + "Each of these services sees the phone's internet address. Nothing else leaves the phone.");
        section(root, "Sharing a design",
                "\"Share\" hands a file with the design and its photo to the app you choose.");
        LinearLayout report = section(root, "Reporting a problem",
                "Removed first: Bluetooth addresses, dash and phone names, coordinates, phone numbers, email addresses, file names.\n\n"
                + "Never included: messages, callers, roads, places, your city, design names and photos.\n\n"
                + "\"See what will be sent\" shows every line.");
        report.addView(Ui.secondary(this, "Report a problem", v -> ReportActivity.open(this)), Ui.block(this, 10));
    }

    private void license() {
        LinearLayout root = Ui.screen(this, "License", true);
        section(root, "In short",
                "Free software (GPL-3.0): use, study, share and change it. If you pass it on, pass on the same freedoms and the source code.\n\n"
                + "No warranty. The full text below is what counts.");
        String credits = "\u2022 Weather: Open-Meteo (CC BY 4.0).\n"
                + "\u2022 City search: Open-Meteo (GeoNames).\n";
        credits += "\u2022 Maps: \u00A9 OpenStreetMap contributors (ODbL).\n"
                + "\u2022 Street names: \u00A9 OpenStreetMap contributors (ODbL).\n"
                + "\u2022 Routing: BRouter (MIT).\n"
                + "\u2022 Distances in BRouter: cheap-ruler by Mapbox (ISC).\n"
                + "\u2022 Boundaries: Natural Earth.\n\n"
                + Osm.MAP_NOTE;
        section(root, "Credits", credits);
        LinearLayout card = Ui.card(this);
        card.addView(Ui.label(this, "GNU General Public License, version 3"));
        TextView full = Ui.text(this, "Loading\u2026", 13, Ui.DIM, false);
        full.setTypeface(Typeface.MONOSPACE);
        full.setTextIsSelectable(true);
        card.addView(full);
        root.addView(card, Ui.block(this, 12));
        LinearLayout other = Ui.card(this);
        other.addView(Ui.label(this, "Routing engine: BRouter (MIT License)"));
        TextView mit = Ui.text(this, "Loading\u2026", 13, Ui.DIM, false);
        mit.setTypeface(Typeface.MONOSPACE);
        mit.setTextIsSelectable(true);
        other.addView(mit);
        root.addView(other, Ui.block(this, 12));
        TextView notice = Ui.text(this, "", 13, Ui.DIM, false);
        notice.setTypeface(Typeface.MONOSPACE);
        notice.setTextIsSelectable(true);
        other.addView(notice, Ui.block(this, 12));
        new Thread(() -> {
            String text;
            try (InputStream in = getAssets().open("LICENSE-brouter.txt")) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                text = new String(o.toByteArray(), StandardCharsets.UTF_8).replace("\r", "").trim();
                text = text.replaceAll("(?<=\\S) *\\n(?=[^\\s])", " ");
            } catch (Exception e) {
                text = "The license text is missing from this build. It is the MIT License: https://opensource.org/license/mit";
            }
            final String t = text;
            runOnUiThread(() -> { if (alive) mit.setText(t); });
        }, "hodegos-license-2").start();
        // the notices for the code by others inside BRouter (cheap-ruler, ISC License)
        new Thread(() -> {
            String text;
            try (InputStream in = getAssets().open("NOTICE-brouter.txt")) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                text = new String(o.toByteArray(), StandardCharsets.UTF_8).replace("\r", "").trim();
                text = text.replaceAll("(?<=\\S) *\\n(?=[^\\s])", " ");
            } catch (Exception e) {
                text = "The notices for code inside BRouter are missing from this build. cheap-ruler is under the ISC License: https://github.com/mapbox/cheap-ruler";
            }
            final String t = text;
            runOnUiThread(() -> { if (alive) notice.setText(t); });
        }, "hodegos-license-3").start();
        new Thread(() -> {
            String text;
            try (InputStream in = getAssets().open("LICENSE.txt")) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
                text = new String(o.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
                // the file is wrapped for 80 columns: join the lines of each paragraph so it reads on a narrow screen
                text = text.replaceAll("(?<=\\S) *\\n(?=[^\\s])", " ").replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n +", "\n");
            } catch (Exception e) {
                text = "The license text is missing from this build. It is the GNU General Public License, version 3: https://www.gnu.org/licenses/gpl-3.0.txt";
            }
            final String t = text;
            runOnUiThread(() -> { if (alive) full.setText(t); });
        }, "hodegos-license").start();
    }
}
