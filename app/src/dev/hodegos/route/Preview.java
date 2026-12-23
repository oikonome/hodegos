package dev.hodegos.route;

import java.util.Collection;

/**
 * The Navigate screen's look at a route before the start: must it be made again now that another position has
 * come? The first one may be from a position minutes old, or the screen may have been left open and come back
 * to somewhere else. Plain Java.
 */
public final class Preview {
    private Preview() {}

    /** A destination closer than this is "already there". */
    public static final double THERE_M = 30;
    /** A route is made again once the position it began at is this old and the phone this far from it (plus the new position's accuracy). */
    public static final long OLD_MS = 30_000;
    public static final double MOVED_M = 200;

    /**
     * @param near      the preview says "You are already there" (which keeps Start disabled); false = it has a route or an error
     * @param movedM    from the position the preview was made from to the new one
     * @param toDestM   from the new position to the destination
     * @param fromAgeMs how long ago the position the preview was made from was taken
     * @param accuracyM of the new position, 0 = unknown
     */
    public static boolean again(boolean near, double movedM, double toDestM, long fromAgeMs, float accuracyM) {
        if (near) return toDestM >= THERE_M && movedM >= THERE_M;
        return fromAgeMs >= OLD_MS && movedM >= MOVED_M + Math.max(0, accuracyM);
    }

    /**
     * Does the route on the screen stay, and usable by Start, while another one is computed? Yes when only the phone
     * has moved; no when the user asked (asked: the "avoid" switches changed, or the destination is new).
     */
    public static boolean keep(boolean asked, boolean hasRoute) { return hasRoute && !asked; }

    /**
     * Is a route that failed for want of a map (lacking) made again? Yes when a map is on the phone now (has) that
     * was not there when it was tried (had): a download went on behind the open screen.
     */
    public static boolean mapCame(boolean lacking, Collection<String> had, Collection<String> has) { return lacking && !had.containsAll(has); }

    /** Is the map fitted around a route that has just come? Not when it replaces one the user has moved the map over. */
    public static boolean fit(boolean first, boolean userMovedMap) { return first || !userMovedMap; }
}
