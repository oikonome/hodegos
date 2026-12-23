package dev.hodegos.geo;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * "Remember where I parked": the small decisions and wordings, kept free of Android so tools/selftest.sh
 * covers them. Nothing here logs or formats a position.
 */
public final class Parking {
    private Parking() {}

    /**
     * A position the phone already had is taken as the parked spot when it is at most this old and this good.
     * Ten seconds, not a minute: a scooter does 250 m in ten seconds at 90 km/h, and a minute-old position
     * with its "accurate to 10 m" would put the pin far back up the road while claiming to be exact.
     */
    public static final long FRESH_FIX_MS = 10_000;
    public static final float GOOD_ACCURACY_M = 50;
    /**
     * With no new position in time, one the phone had at most this long ago is still better than none. It is
     * saved as a rough spot ({@link #rough}): its accuracy says how good it was then, not where the scooter is.
     */
    public static final long USABLE_FIX_MS = 5 * 60_000L;
    /** The phone's position on the Find screen: one this young is not given up for a much worse newer one. */
    public static final long LIVE_KEEP_MS = 10_000;
    /** Why the last spot could not be saved (kept with the time; shown on the Find screen). */
    public static final int MISSED_NONE = 0, MISSED_BACKGROUND = 1, MISSED_NO_LOCATION = 2, MISSED_NOT_ALLOWED = 3;
    /** How long to wait for a new position. */
    public static final long FIX_TIMEOUT_MS = 20_000;
    /** A parking that could not be saved came this much later than the saved spot: the scooter has probably moved since. */
    public static final long MOVED_SINCE_MS = 3 * 60_000L;

    /**
     * The link to the dash dropped: save the spot now? Only when the key was seen on during this link and no
     * save at key off followed (savedAtKeyOff is cleared when the key goes on again). Not after a save at key
     * off: the phone has walked away with its owner since then (the dash keeps its Bluetooth up for a while),
     * and the spot taken at key off is the better one. And not on a link that never saw the key on (it came up
     * again after key off, or the service was restarted then): the phone walking out of range of a parked
     * scooter must not move a good spot to wherever the owner is by then.
     */
    public static boolean saveAtDrop(boolean keyOnSeen, boolean savedAtKeyOff) { return keyOnSeen && !savedAtKeyOff; }

    /** A position this old when it was taken for the parked spot is a stand-in: saved as rough, with no accuracy claimed. */
    public static boolean rough(long ageMs) { return ageMs < 0 || ageMs > FRESH_FIX_MS; }

    /**
     * The phone's position on the Find screen got a new value: use it instead of the one shown? Yes, the newest
     * wins, so the screen follows the phone. Except when the new one is far worse (three times the old radius and more
     * than 50 m, typically a cell-tower position arriving between two GPS ones) while the old one is still
     * under ten seconds old. Accuracy 0 or less = the phone did not say (taken as very poor).
     */
    public static boolean takeNewFix(float oldAccuracyM, long oldAgeMs, float newAccuracyM) {
        if (oldAgeMs < 0 || oldAgeMs >= LIVE_KEEP_MS) return true;
        float o = oldAccuracyM > 0 ? oldAccuracyM : 10_000, n = newAccuracyM > 0 ? newAccuracyM : 10_000;
        return n <= Math.max(3 * o, GOOD_ACCURACY_M);
    }

    /**
     * The line on the Find screen when the last try to save the spot failed, "" when there is nothing to say
     * (no failure, or a spot was saved after it). Says what really happened: Android gives no position to an
     * app whose service was started in the background (here: by the dash's Bluetooth coming up) unless it has
     * the "all the time" location permission, which is optional in Hodegos; once one of its screens was
     * open, the running service keeps seeing the position for the rest of the ride.
     */
    public static String missedNote(long missedAt, int why, long spotAt) {
        if (missedAt <= 0 || why == MISSED_NONE || missedAt <= spotAt) return "";
        if (why == MISSED_BACKGROUND)
            return "The last spot could not be saved: Hodegos was started in the background. Open Hodegos once before you ride, or allow location \"all the time\" in Settings.";
        if (why == MISSED_NOT_ALLOWED) return "The last spot could not be saved: location was not allowed.";
        return "The last spot could not be saved: the phone gave no location.";
    }

    /** Is a position the phone had before good enough to be the parked spot without waiting for a new one? */
    public static boolean freshEnough(long ageMs, float accuracyM) {
        return ageMs >= 0 && ageMs <= FRESH_FIX_MS && accuracyM > 0 && accuracyM <= GOOD_ACCURACY_M;
    }

    /** No new position came: may the last one the phone had stand in? */
    public static boolean usable(long ageMs) { return ageMs >= 0 && ageMs <= USABLE_FIX_MS; }

    /** An older position beats a poor new one only up to this age, and is taken to be off by this much more per second. */
    public static final long KEEP_LAST_MS = 60_000;
    public static final float DRIFT_M_PER_S = 15;

    /**
     * How far off a position the phone had, ageMs old, may be by now: its radius plus how far the scooter may have
     * gone since. Float.MAX_VALUE for one not to be kept: too old, or the phone did not say how accurate it is.
     */
    public static float keepRadius(float accuracyM, long ageMs) {
        if (!(accuracyM > 0) || ageMs < 0 || ageMs > KEEP_LAST_MS) return Float.MAX_VALUE;
        return accuracyM + DRIFT_M_PER_S * ageMs / 1000;
    }

    /**
     * Only a poor new position came (a garage: no GPS, a cell tower's answer a kilometre wide): is the one the phone
     * had when it was asked, ageMs old then, still the better parked spot? Yes when its radius, plus how far the
     * scooter may have gone since, is smaller. Accuracy 0 or less = the phone did not say: no reason to keep the last
     * one, and very poor for the new one.
     */
    public static boolean keepLast(float lastAccuracyM, long ageMs, float newAccuracyM) {
        float n = newAccuracyM > 0 ? newAccuracyM : 10_000;
        return n > GOOD_ACCURACY_M && keepRadius(lastAccuracyM, ageMs) < n;
    }

    /** The saved spot is clearly older than the last parking that could not be saved: the scooter was ridden in between. */
    public static boolean movedSince(long spotAt, long missedAt) { return spotAt > 0 && missedAt - spotAt > MOVED_SINCE_MS; }

    /** "Parked today 9:16 AM", "Parked yesterday 5:02 PM", "Parked Mon, Jan 14, 5:02 PM", with the year when it is another one. */
    public static String parkedLabel(long at, long now, ZoneId zone, boolean clock24) {
        ZonedDateTime t = Instant.ofEpochMilli(at).atZone(zone);
        LocalDate day = t.toLocalDate(), today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        String time = t.format(DateTimeFormatter.ofPattern(clock24 ? "HH:mm" : "h:mm a", Locale.US));
        String when;
        if (day.equals(today)) when = "today";
        else if (day.equals(today.minusDays(1))) when = "yesterday";
        else when = t.format(DateTimeFormatter.ofPattern(day.getYear() == today.getYear() ? "EEE, MMM d," : "MMM d, yyyy,", Locale.US));
        return "Parked " + when + " " + time;
    }

    /** What the Find screen says instead of an accuracy for a rough spot. */
    public static final String ROUGH = "Approximate: the phone had no fresh location when you parked.";

    /** "Accurate to about 30 ft" / "about 10 m"; "" when the phone did not say; for a rough spot "Approximate: ..." and no figure. */
    public static String accuracyLabel(float accuracyM, boolean miles, boolean rough) {
        if (rough) return ROUGH;
        return accuracyLabel(accuracyM, miles);
    }

    public static String accuracyLabel(float accuracyM, boolean miles) {
        if (Float.isNaN(accuracyM) || accuracyM <= 0) return "";
        return "Accurate to about " + Units.distance(Math.max(accuracyM, 5), miles);
    }
}
