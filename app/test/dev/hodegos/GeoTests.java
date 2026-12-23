package dev.hodegos;

import dev.hodegos.geo.Geo;
import dev.hodegos.geo.Parking;
import dev.hodegos.geo.Units;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * Self-tests for the plain-Java side of "Find my scooter" and the odometer unit: km to miles as the dash
 * shows it, walking distances in both units, distance and compass direction, and when the parked spot is
 * saved. Made-up places only.
 */
final class GeoTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    private static boolean near(double a, double b, double tol) { return Math.abs(a - b) <= tol; }

    static void run() {
        units();
        direction();
        parking();
    }

    private static void units() {
        check(Units.kmToMiles(2000) == 1242 && Units.odometer(2000, true).equals("1242 mi") && Units.odometer(2000, false).equals("2000 km"),
                "odometer: the dash reports km; 2000 km reads 1242 mi on a dash set to miles, 2000 km otherwise");
        check(Units.kmToMiles(0) == 0 && Units.kmToMiles(1) == 0 && Units.kmToMiles(2) == 1 && Units.kmToMiles(-5) == 0
                        && Units.kmToMiles(160934) == 99999 && Units.kmToMiles(999999) == 621370 && Units.odometer(-3, false).equals("0 km"),
                "odometer: whole miles, rounded down like an odometer; nothing below zero");
        check(Units.distance(73.152, true).equals("240 ft") && Units.distance(10, true).equals("35 ft") && Units.distance(150, true).equals("490 ft")
                        && Units.distance(482.8, true).equals("0.3 mi") && Units.distance(1609.344, true).equals("1.0 mi") && Units.distance(20_000, true).equals("12 mi"),
                "walking distance in miles: feet (rounded to 5 or 10) below a tenth of a mile, then miles");
        check(Units.distance(73.152, false).equals("75 m") && Units.distance(240, false).equals("240 m") && Units.distance(1400, false).equals("1.4 km")
                        && Units.distance(12_300, false).equals("12 km") && Units.distance(-1, false).equals("0 m") && Units.distance(Double.NaN, true).equals("0 ft"),
                "walking distance in km: metres below a kilometre, then km; a bad value is zero, not a crash");
        check(Units.distance(994, false).equals("990 m") && Units.distance(996, false).equals("1.0 km") && Units.distance(999.9, false).equals("1.0 km")
                        && Units.distance(9940, false).equals("9.9 km") && Units.distance(9960, false).equals("10 km") && Units.distance(9999, false).equals("10 km")
                        && Units.distance(10_000, false).equals("10 km"),
                "walking distance in km at the unit boundaries: \"1.0 km\" not \"1000 m\", \"10 km\" not \"10.0 km\"");
        double mile = 1609.344;
        check(Units.distance(9.94 * mile, true).equals("9.9 mi") && Units.distance(9.96 * mile, true).equals("10 mi") && Units.distance(9.999 * mile, true).equals("10 mi")
                        && Units.distance(0.0999 * mile, true).equals("530 ft") && Units.distance(0.1 * mile, true).equals("0.1 mi") && Units.distance(0.96 * mile, true).equals("1.0 mi"),
                "walking distance in miles at the unit boundaries: \"10 mi\" not \"10.0 mi\"; feet up to a tenth of a mile");
    }

    private static void direction() {
        check(near(Geo.distance(0, 0, 1, 0), 111_195, 20) && near(Geo.distance(10, 20, 10, 20), 0, 0.001)
                        && near(Geo.distance(12.0, 23.0, 12.0, 24.0), 111_195 * Math.cos(Math.toRadians(12)), 60),
                "distance: one degree of latitude is 111.2 km, one of longitude shrinks with the latitude, a place is 0 m from itself");
        check(near(Geo.bearing(0, 0, 1, 0), 0, 0.01) && near(Geo.bearing(0, 0, 0, 1), 90, 0.01) && near(Geo.bearing(0, 0, -1, 0), 180, 0.01)
                        && near(Geo.bearing(0, 0, 0, -1), 270, 0.01) && near(Geo.bearing(10, 10, 11, 9), 315, 1),
                "bearing: north 0, east 90, south 180, west 270, clockwise");
        String[] want = {"north", "northeast", "east", "southeast", "south", "southwest", "west", "northwest"};
        boolean ok = true;
        for (int i = 0; i < 8; i++) ok &= Geo.compass(i * 45).equals(want[i]) && Geo.compass(i * 45 + 22.4).equals(want[i]) && Geo.compass(i * 45 - 22.4).equals(want[i]);
        check(ok && Geo.compass(359).equals("north") && Geo.compass(-45).equals("northwest") && Geo.compass(720 + 90).equals("east"),
                "compass: eight directions, each 45 degrees wide, also for bearings below 0 and above 360");
        // 73 m to the northwest of "here"
        double lat = 40, lon = -100, d = 73.152 / Math.sqrt(2), dLat = d / 111_195.0, dLon = d / (111_195.0 * Math.cos(Math.toRadians(lat)));
        check(Geo.describe(lat, lon, lat + dLat, lon - dLon, true).equals("240 ft northwest") && Geo.describe(lat, lon, lat + dLat, lon - dLon, false).equals("75 m northwest")
                        && Geo.describe(lat, lon, lat - 0.02, lon, false).equals("2.2 km south"),
                "from here to the scooter in words: \"240 ft northwest\", in the dash's unit");
        check(Geo.describe(lat, lon, lat + 0.00003, lon, true).equals("Less than 30 ft away") && Geo.describe(lat, lon, lat, lon, false).equals("Less than 10 m away"),
                "standing next to it: no direction is claimed");
        check(Geo.valid(12, 23) && !Geo.valid(91, 0) && !Geo.valid(0, 181) && !Geo.valid(Double.NaN, 0), "a position outside the globe is not a position");
    }

    private static void parking() {
        // saveAtDrop(key seen on during this link, saved at key off and the key not on again)
        check(Parking.saveAtDrop(true, false) && !Parking.saveAtDrop(true, true) && !Parking.saveAtDrop(false, false) && !Parking.saveAtDrop(false, true),
                "parked spot at a link drop: saved when the key was on during this link and no save at key off followed; not after a save at key off "
                        + "(the phone has walked away since), and not on a link that only ever saw the key off (a flap or a restart after parking)");
        // the same through a ride, with the service's three flags: key on, off (saved), link flaps, phone walks out of range
        boolean seen = false, savedAtOff = false;
        seen = true; savedAtOff = false;                // key on
        boolean dropWhileRiding = Parking.saveAtDrop(seen, savedAtOff);
        savedAtOff = true;                              // key off: saved there
        boolean dropAfterKeyOff = Parking.saveAtDrop(seen, savedAtOff);
        seen = false; savedAtOff = false;               // the link closed, a new one comes up with the key off
        boolean dropOfSecondLink = Parking.saveAtDrop(seen, savedAtOff);
        seen = true; savedAtOff = false;                // key on again on that link
        boolean dropAfterKeyOnAgain = Parking.saveAtDrop(seen, savedAtOff);
        check(dropWhileRiding && !dropAfterKeyOff && !dropOfSecondLink && dropAfterKeyOnAgain,
                "parked spot through a ride: link lost while riding saves; after key off it does not; a second link that never saw the key on does not overwrite; key on again does");
        check(Parking.FRESH_FIX_MS == 10_000 && Parking.freshEnough(0, 8) && Parking.freshEnough(10_000, 50) && !Parking.freshEnough(10_001, 8) && !Parking.freshEnough(60_000, 8)
                        && !Parking.freshEnough(1000, 51) && !Parking.freshEnough(1000, 0) && !Parking.freshEnough(-1, 8)
                        && Parking.usable(5 * 60_000) && !Parking.usable(5 * 60_000 + 1) && !Parking.usable(-1),
                "parked spot: a position the phone already has counts only when it is ten seconds old at most and good to 50 m (a minute-old one is far up the road); "
                        + "with nothing new, one up to 5 minutes old stands in");
        check(!Parking.rough(0) && !Parking.rough(10_000) && Parking.rough(10_001) && Parking.rough(60_000) && Parking.rough(5 * 60_000) && Parking.rough(-1),
                "parked spot: a stand-in older than ten seconds is saved as rough");
        check(Parking.accuracyLabel(9.144f, true, true).equals(Parking.ROUGH) && Parking.accuracyLabel(0, false, true).equals(Parking.ROUGH)
                        && Parking.ROUGH.startsWith("Approximate") && !Parking.ROUGH.matches(".*\\d.*")
                        && Parking.accuracyLabel(9.144f, true, false).equals("Accurate to about 30 ft") && Parking.accuracyLabel(0, true, false).isEmpty(),
                "parked spot: a rough spot says \"Approximate\" and claims no accuracy figure; a fresh one says how accurate");
        check(Parking.takeNewFix(8, 2000, 12) && Parking.takeNewFix(8, 2000, 50) && !Parking.takeNewFix(8, 2000, 51) && !Parking.takeNewFix(8, 9999, 800)
                        && Parking.takeNewFix(8, 10_000, 800) && Parking.takeNewFix(8, 30_000, 2000) && Parking.takeNewFix(40, 2000, 120) && !Parking.takeNewFix(40, 2000, 121)
                        && Parking.takeNewFix(0, 2000, 500) && !Parking.takeNewFix(8, 2000, 0) && Parking.takeNewFix(8, -1, 800),
                "the phone's position on the Find screen: the newest position wins, also a less accurate one; only one far worse (over 3 times the radius and over 50 m) "
                        + "waits while the one shown is under ten seconds old");
        check(Parking.keepLast(8, 40_000, 1200) && Parking.keepLast(8, 60_000, 1200) && !Parking.keepLast(8, 60_001, 1200) && !Parking.keepLast(8, 40_000, 600)
                        && Parking.keepLast(8, 40_000, 0) && !Parking.keepLast(0, 5000, 1200) && !Parking.keepLast(8, -1, 1200)
                        && !Parking.keepLast(8, 0, 50) && Parking.keepLast(8, 0, 51),
                "parked spot in a garage: a cell tower's position does not replace the good one from at most a minute before, unless the scooter may have gone further since");
        check(Parking.keepRadius(8, 40_000) == 608 && Parking.keepRadius(8, 40_000) < Parking.keepRadius(1200, 3000)
                        && Parking.keepRadius(30, 1000) < Parking.keepRadius(8, 40_000)
                        && Parking.keepRadius(8, 60_001) == Float.MAX_VALUE && Parking.keepRadius(0, 1000) == Float.MAX_VALUE && Parking.keepRadius(8, -1) == Float.MAX_VALUE,
                "parked spot in a garage: of the positions the phone had, a good one 40 s old is held on to rather than a cell tower's from just now");
        check(!Parking.movedSince(1000, 1000) && !Parking.movedSince(1000, 1000 + 3 * 60_000) && Parking.movedSince(1000, 1001 + 3 * 60_000)
                        && !Parking.movedSince(0, 999_999_999) && !Parking.movedSince(999_999_999, 0),
                "parked spot: a parking that could not be saved well after the spot shown means the scooter may have moved");
        String bg = Parking.missedNote(5000, Parking.MISSED_BACKGROUND, 1000), noLoc = Parking.missedNote(5000, Parking.MISSED_NO_LOCATION, 0);
        check(bg.contains("could not be saved") && bg.contains("started in the background") && bg.contains("Open Hodegos once before you ride")
                        && noLoc.contains("could not be saved") && noLoc.contains("gave no location") && !noLoc.contains("background")
                        && Parking.missedNote(0, Parking.MISSED_BACKGROUND, 0).isEmpty() && Parking.missedNote(5000, Parking.MISSED_NONE, 0).isEmpty()
                        && Parking.missedNote(5000, Parking.MISSED_BACKGROUND, 5000).isEmpty() && Parking.missedNote(5000, Parking.MISSED_BACKGROUND, 9000).isEmpty(),
                "parked spot not saved: the Find screen says so and why (started in the background: open the app before riding; or no location); "
                        + "nothing once a spot was saved after it");
        String notAllowed = Parking.missedNote(5000, Parking.MISSED_NOT_ALLOWED, 1000);
        check(notAllowed.contains("could not be saved") && notAllowed.contains("not allowed") && !notAllowed.contains("gave no location")
                        && Parking.missedNote(5000, Parking.MISSED_NOT_ALLOWED, 9000).isEmpty(),
                "parked spot not saved because location was not allowed: said as such");
        ZoneId zone = ZoneId.of("America/Chicago");
        long now = ZonedDateTime.of(2030, 1, 19, 14, 30, 0, 0, zone).toInstant().toEpochMilli();
        long today = ZonedDateTime.of(2030, 1, 19, 9, 16, 0, 0, zone).toInstant().toEpochMilli();
        long yesterday = ZonedDateTime.of(2030, 1, 18, 17, 2, 0, 0, zone).toInstant().toEpochMilli();
        long monday = ZonedDateTime.of(2030, 1, 14, 17, 2, 0, 0, zone).toInstant().toEpochMilli();
        long lastYear = ZonedDateTime.of(2029, 7, 4, 0, 5, 0, 0, zone).toInstant().toEpochMilli();
        check(Parking.parkedLabel(today, now, zone, false).equals("Parked today 9:16 AM") && Parking.parkedLabel(today, now, zone, true).equals("Parked today 09:16")
                        && Parking.parkedLabel(yesterday, now, zone, false).equals("Parked yesterday 5:02 PM") && Parking.parkedLabel(yesterday, now, zone, true).equals("Parked yesterday 17:02")
                        && Parking.parkedLabel(monday, now, zone, false).equals("Parked Mon, Jan 14, 5:02 PM") && Parking.parkedLabel(lastYear, now, zone, false).equals("Parked Jul 4, 2029, 12:05 AM"),
                "parked spot: \"Parked today 9:16 AM\", yesterday, an earlier day by name and date, another year with the year; 12 or 24 hour clock");
        // the same moment is "yesterday" or "today" depending on where the phone is
        long lateUtc = ZonedDateTime.of(2030, 1, 19, 1, 0, 0, 0, ZoneId.of("UTC")).toInstant().toEpochMilli();
        check(Parking.parkedLabel(lateUtc, now, zone, false).equals("Parked yesterday 7:00 PM") && Parking.parkedLabel(lateUtc, now, ZoneId.of("UTC"), true).equals("Parked today 01:00"),
                "parked spot: \"today\" and \"yesterday\" follow the phone's time zone");
        check(Parking.accuracyLabel(9.144f, true).equals("Accurate to about 30 ft") && Parking.accuracyLabel(12, false).equals("Accurate to about 10 m")
                        && Parking.accuracyLabel(2000, true).equals("Accurate to about 1.2 mi") && Parking.accuracyLabel(0, true).isEmpty() && Parking.accuracyLabel(Float.NaN, false).isEmpty(),
                "parked spot: how accurate, in the dash's unit; nothing when the phone did not say");
    }
}
