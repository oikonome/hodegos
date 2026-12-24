package dev.hodegos;

import dev.hodegos.proto.Policy;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.Places;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Self-tests for the texts and labels the screens build from plain code: labels handed over by other apps
 * (reserved names and their look-alikes never reach the screen), and the Offline maps wording (megabytes, never
 * a count of files; what to do when storage is short). Made-up places only.
 */
final class UiTextTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static String read(String file) throws java.io.IOException { return new String(Files.readAllBytes(new File(file).toPath()), StandardCharsets.UTF_8); }

    static void run() throws java.io.IOException {
        // ---- labels from other apps
        check(Places.externalLabel("Cafe Luna").equals("Cafe Luna") && Places.externalLabel("Mill Rd. 12, Unit #4 (rear)").equals("Mill Rd. 12, Unit #4 (rear)"),
                "outside label: plain Latin text, digits and common punctuation are kept");
        check(Places.externalLabel("Caf\u00E9 Luna").equals("Caf\u00E9 Luna"), "outside label: an accented Latin letter is kept");
        check(Places.externalLabel("Home").isEmpty() && Places.externalLabel(" work ").isEmpty() && Places.externalLabel("PARKED SCOOTER").isEmpty(),
                "outside label: Home, Work and Parked scooter are dropped (the coordinates are shown)");
        // Cyrillic о and е, Greek omicron, full-width letters, an accent: all made to read "Home" / "Work"
        check(Places.externalLabel("H\u043Em\u0435").isEmpty() && Places.externalLabel("H\u03BFme").isEmpty() && Places.externalLabel("W\u043Erk").isEmpty(),
                "outside label: Cyrillic and Greek look-alikes of a reserved name are dropped");
        check(Places.externalLabel("\uFF28\uFF4F\uFF4D\uFF45").isEmpty() && Places.externalLabel("H\u00F3me").isEmpty() && Places.externalLabel("Parked sco\u00F6ter").isEmpty(),
                "outside label: full-width and accented spellings of a reserved name are dropped");
        check(Places.externalLabel("\u041C\u043E\u0441\u043A\u0432\u0430").isEmpty() && Places.externalLabel("\u6771\u4EAC\u99C5").isEmpty(),
                "outside label: a label in another script is dropped, not shown next to Latin names it could imitate");
        check(Places.reserved("H\u00F3me") && Places.reserved("\uFF37\uFF4F\uFF52\uFF4B") && !Places.reserved("Homer") && !Places.reserved("Workshop"),
                "reserved names are compared without accents and width forms; longer words are not reserved");
        Places p = new Places();
        p.addRecent("", 40.2503, -90.7501);
        check(p.recent().size() == 1 && p.recent().get(0).name.isEmpty() && Places.coordinates(40.2503, -90.7501).equals("40.2503, -90.7501"),
                "a place from another app is kept in Recent without its label: shown as 40.2503, -90.7501");

        // ---- the lights cannot blink, notification access cannot be given
        check(Policy.blinkBlocked(false, true, true, true).startsWith("No dash paired") && Policy.blinkBlocked(true, true, true, true).startsWith("Hodegos is stopped")
                        && Policy.blinkBlocked(true, false, true, true).startsWith("Bluetooth is off") && Policy.blinkBlocked(true, false, false, true).startsWith("Disconnected")
                        && Policy.blinkBlocked(true, false, false, false).isEmpty(),
                "blink the lights: with no dash, after Quit, with Bluetooth off or after Disconnect it says so, not \"try soon after key off\"");
        check(!Policy.notificationAccessPossible(29, true) && Policy.notificationAccessPossible(29, false) && Policy.notificationAccessPossible(30, true),
                "notification access: not possible on a low-memory phone with Android 10 or older, else it is asked for");

        // ---- offline maps wording
        check(Downloads.summary(3, 61_000_000).equals("61 MB to download") && Downloads.summary(1, 1_800_000_000L).equals("1.8 GB to download")
                && Downloads.summary(0, 0).equals("Already downloaded"), "offline maps: \"61 MB to download\", no count of files");
        long day = 24L * 60 * 60 * 1000, now = 1_800_000_000_000L;
        check(Downloads.updateDue(now - 93 * day, now) && !Downloads.updateDue(now - 91 * day, now) && !Downloads.updateDue(now, now) && !Downloads.updateDue(0, now)
                && !Downloads.updateDue(Long.MAX_VALUE, now) && !Downloads.updateDue(now + day, now) && Downloads.MSG_UPDATE.equals("Over 3 months old. An update is available."),
                "offline maps: a map older than about three months gets \"" + Downloads.MSG_UPDATE + "\"; a newer one, an unknown date or a date in the future does not");
        String[] msgs = {Downloads.MSG_FULL, Downloads.MSG_GONE, Downloads.MSG_BAD, Downloads.MSG_FAILED, Downloads.MSG_BUSY, Downloads.MSG_REFUSED, Downloads.MSG_NO_NETWORK};
        boolean plain = true;
        for (String m : msgs) if (m.toLowerCase(java.util.Locale.US).matches(".*\\b(file|files|tile|tiles)\\b.*") || m.length() > 70) plain = false;
        check(plain, "offline maps: no message says \"file\" or \"tile\", none is longer than 70 characters");
        check(Downloads.MSG_FULL.equals("Not enough storage. Free up space or pick a smaller area.") && Downloads.MSG_GONE.equals("This map is not available right now."),
                "offline maps: a full phone and a missing map say what to do");
        check(Downloads.stuckNote(false, false, "", true).isEmpty() && Downloads.stuckNote(true, false, Downloads.MSG_WIFI, true).equals("Waiting for Wi-Fi.")
                && Downloads.stuckNote(false, true, Downloads.MSG_FULL, true).equals("Download stopped. " + Downloads.MSG_FULL),
                "offline maps: a screen reader is told why a download waits or stopped, and nothing while it runs");
        check(Downloads.stuckNote(true, false, Downloads.MSG_WIFI, false).isEmpty() && Downloads.stuckNote(true, false, Downloads.MSG_NO_NETWORK, false).equals("Waiting for the internet."),
                "offline maps: after \"Use mobile data\" a screen reader is not told of the wait for Wi-Fi, but still of a missing network");

        // ---- renaming a favorite: the dialog says why not
        Places fav = new Places();
        fav.setFavourite("Home", 10, 20);
        fav.setFavourite("Gym", 11, 21);
        check(fav.renameRefused("Gym", " home ").equals("Another favorite has that name.") && fav.renameRefused("Gym", "  ").equals("Type a name.")
                && fav.renameRefused("Gym", "Club").isEmpty() && fav.renameRefused("Gym", "GYM").isEmpty() && fav.renameRefused("Gone", "Home").isEmpty(),
                "favorites: a name in use or an empty one is refused with the reason; a new name, or its own in other letters, is not");

        // ---- what the screens' own code must have (no phone here to look at them)
        String src = "app/src/dev/hodegos/", rebuilt = "";
        for (File f : new File(src).listFiles()) {
            String code = f.getName().endsWith("Activity.java") ? read(f.getPath()) : "";
            if (code.contains("removeAllViews()") && !code.contains("place.keep(")) rebuilt += " " + f.getName();
        }
        check(rebuilt.isEmpty(), "every screen that builds its controls anew keeps a screen reader's place" + rebuilt);
        check(read(src + "FindActivity.java").contains("EXTRA_EXCLUDE_COMPONENTS") && read("app/AndroidManifest.xml").replaceAll("\\s+", " ")
                        .matches(".*<queries>.*<action android:name=\"android.intent.action.VIEW\" /> <data android:scheme=\"geo\" />.*</queries>.*"),
                "\"Open in maps app\" leaves Hodegos itself out, and Android lets it see the maps apps");
        String dash = read(src + "DashScreensActivity.java");
        check(!dash.contains("result.setMaxLines"), "the result under \"Send to dash\" is never cut");
        check(dash.matches("(?s).*Faces\\.queue\\(this, sel\\);\\s+sayState\\(\\);.*") && dash.contains("Faces.cancelPending(this, tab); sayState();"),
                "a design queued for the dash, or taken back, is answered to a screen reader");
        check(read(src + "NavigateActivity.java").contains("if (results != null && !found.isEmpty()) place.say("),
                "a search that ends after another place was picked is not spoken");
    }
}
