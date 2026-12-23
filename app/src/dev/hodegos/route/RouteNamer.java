package dev.hodegos.route;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Puts street names on a computed route. The routing data has none; a {@link NameSource} (the names packs)
 * says which road lies at a place. The route is sampled every {@link #STEP_M}; each sample asks for the road
 * at its place that runs the route's way. Between two manoeuvres the samples vote: a name must hold over
 * several samples in a row to count, so a road crossed, a bridge overhead or a gap in the data does not
 * rename the stretch, while a road that changes its name half way does.
 *
 * The result: every segment's road ({@link Route#roadAt}, the "current road"), and for each manoeuvre the road
 * before it and the road it leads onto ({@link Maneuver#roadBefore}, {@link Maneuver#roadAfter}). Onto a slip
 * road the exit number and signed destination are given instead ("Exit 10 toward Lakeview"). With the names
 * known, bends that are part of a wide junction are left out ({@link #BEND_BEFORE_TURN_M}).
 *
 * Without a source, or where it knows nothing, the route is returned as it is. Plain Java; nothing is logged.
 */
public final class RouteNamer {
    private RouteNamer() {}

    /** Metres between samples. */
    public static final double STEP_M = 12;
    /** A route is never sampled more often than this (a very long one gets wider steps). */
    public static final int MAX_SAMPLES = 40_000;
    /** A sample takes the name most of its neighbours within this many samples to either side have. */
    public static final int SMOOTH = 3;
    /** The road a manoeuvre leads onto is named by what the route runs on within this many metres after it. */
    public static final double AFTER_M = 150;
    /** A bend on the same road this close before a turn, or this close after one, is part of the junction and no instruction of its own. */
    public static final double BEND_BEFORE_TURN_M = 30, BEND_AFTER_TURN_M = 25;

    /** The same route with names, or the route itself when there are none to give. */
    public static Route name(Route r, NameSource source) {
        if (r == null || source == null || !(r.totalMeters > 0)) return r;
        int n = r.size();
        int count = (int) Math.max(1, Math.min(MAX_SAMPLES, Math.ceil(r.totalMeters / STEP_M)));
        double step = r.totalMeters / count;
        String[] label = new String[count], exit = new String[count];
        Map<String, String> one = new HashMap<>();
        double[] at = new double[2];
        boolean any = false;
        for (int k = 0; k < count; k++) {
            double along = (k + 0.5) * step;
            int seg = r.segmentAt(along);
            r.pointAt(along, at);
            Names.Hit h = source.lookup(at[0], at[1], r.bearing(seg), r.kindAt(seg));
            if (h == null) continue;
            label[k] = same(one, RoadText.road(h.name, h.ref));
            if (h.kind == Names.LINK) exit[k] = same(one, RoadText.exit(h.exit, h.destinationRef, h.destination));
            any |= label[k] != null || exit[k] != null;
        }
        if (!any) return r;

        // stretches: from one manoeuvre to the next (a roundabout is a stretch of its own)
        boolean[] cut = new boolean[count + 1];
        cut[0] = cut[count] = true;
        for (Maneuver m : r.maneuvers) {
            cut[sample(r.metersAt(m.index), step, count)] = true;
            cut[sample(r.metersAt(m.throughIndex), step, count)] = true;
        }
        String[] smooth = new String[count];
        for (int a = 0; a < count; ) {
            int b = a + 1;
            while (!cut[b]) b++;
            smooth(label, smooth, a, b);
            a = b;
        }

        String[] roads = new String[n];
        for (int i = 0; i < n - 1; i++) {
            double mid = (r.metersAt(i) + r.metersAt(i + 1)) / 2;
            roads[i] = smooth[Math.min(count - 1, (int) (mid / step))];
        }
        int window = (int) Math.max(1, Math.round(AFTER_M / step));
        List<Maneuver> named = new ArrayList<>();
        for (Maneuver m : r.maneuvers) {
            int kb = sample(r.metersAt(m.index), step, count) - 1, ka = sample(r.metersAt(m.throughIndex), step, count);
            String before = kb >= 0 ? smooth[kb] : null, after = null;
            if (m.type != Maneuver.ARRIVE && ka < count) {
                int end = ka + 1;
                while (!cut[end]) end++;
                end = Math.min(end, ka + window);
                for (int k = ka; k < end && after == null; k++) after = smooth[k];
                if (m.type != Maneuver.ROUNDABOUT && m.type != Maneuver.UTURN && m.type != Maneuver.STRAIGHT) {
                    // a slip road names the turn only when at least half of the stretch lies on it: a few metres of
                    // link in a road that goes on do not rename the road
                    String sign = majority(exit, ka, end, false);
                    int votes = 0;
                    for (int k = ka; k < end; k++) if (exit[k] == sign) votes++;
                    if (sign != null && votes * 2 >= end - ka) after = sign;
                    // a ramp the names know nothing of takes the name of the road beside it, the one being left
                    else if ((m.type == Maneuver.EXIT_LEFT || m.type == Maneuver.EXIT_RIGHT) && after != null && after.equals(before)) after = null;
                }
            }
            named.add(m.named(before != null ? before : m.roadBefore, after != null ? after : m.roadAfter));
        }
        return r.withRoads(roads, withoutBends(r, named));
    }

    /**
     * The manoeuvres without the bends inside a wide junction: where a divided road is crossed the engine gives a
     * "slight right" on the road being ridden and the real turn a few metres on, or a turn and then a bend back on
     * the road just entered. The turn is what the rider must know from afar. A bend is left out only when it stays
     * on one road known by name, and never at a slip road, motorway or trunk road, where it can be a fork.
     */
    private static List<Maneuver> withoutBends(Route r, List<Maneuver> ms) {
        List<Maneuver> out = new ArrayList<>(ms);
        for (int i = out.size() - 1; i >= 0; i--) {
            Maneuver m = out.get(i);
            if (!isBend(m.type) || m.roadBefore == null || !m.roadBefore.equals(m.roadAfter) || canFork(r.kindAt(m.index - 1)) || canFork(r.kindAt(m.index))) continue;
            double at = r.metersAt(m.index);
            // from the end: the bends after this one are gone already
            boolean beforeTurn = i + 1 < out.size() && isTurn(out.get(i + 1).type) && r.metersAt(out.get(i + 1).index) - at <= BEND_BEFORE_TURN_M;
            int k = i - 1;
            while (k > 0 && isBend(out.get(k).type)) k--;
            boolean afterTurn = k >= 0 && isTurn(out.get(k).type) && at - r.metersAt(out.get(k).index) <= BEND_AFTER_TURN_M;
            if (beforeTurn || afterTurn) out.remove(i);
        }
        return out;
    }

    private static boolean isBend(int type) {
        return type == Maneuver.SLIGHT_LEFT || type == Maneuver.SLIGHT_RIGHT || type == Maneuver.KEEP_LEFT || type == Maneuver.KEEP_RIGHT || type == Maneuver.STRAIGHT;
    }

    private static boolean isTurn(int type) {
        return type == Maneuver.LEFT || type == Maneuver.RIGHT || type == Maneuver.SHARP_LEFT || type == Maneuver.SHARP_RIGHT || type == Maneuver.UTURN;
    }

    private static boolean canFork(int kind) { return kind == Names.LINK || kind == Names.MOTORWAY || kind == Names.TRUNK; }

    /** The sample boundary nearest to this distance along the route. */
    private static int sample(double meters, double step, int count) {
        return (int) Math.max(0, Math.min(count, Math.round(meters / step)));
    }

    private static String same(Map<String, String> one, String s) {
        if (s == null || s.isEmpty()) return null;
        String known = one.get(s);
        if (known == null) { one.put(s, s); known = s; }
        return known;
    }

    /**
     * The votes of one stretch, samples a (inclusive) to b (exclusive). A short stretch has one name: the one
     * most of its samples have, if at least a third of them do. A long one is smoothed sample by sample: each
     * takes what most of the samples within {@link #SMOOTH} of it say ("no name" is a vote too).
     */
    private static void smooth(String[] label, String[] out, int a, int b) {
        int len = b - a;
        if (len <= 2 * SMOOTH + 1) {
            String m = majority(label, a, b, true);
            for (int k = a; k < b; k++) out[k] = m;
            return;
        }
        for (int k = a; k < b; k++) {
            int from = Math.max(a, k - SMOOTH), to = Math.min(b, k + SMOOTH + 1);
            String best = label[k];
            int bestVotes = 0;
            for (int i = from; i < to; i++) if (label[i] == best) bestVotes++;
            for (int i = from; i < to; i++) {
                String c = label[i];
                if (c == best) continue;
                int votes = 0;
                for (int j = from; j < to; j++) if (label[j] == c) votes++;
                if (votes > bestVotes) { best = c; bestVotes = votes; }
            }
            out[k] = best;
        }
    }

    /**
     * The text most of the samples a to b carry, nulls not counted; null when there is none, when it has fewer
     * than two votes among more than two samples, or (third = true) when fewer than a third of the samples carry it.
     */
    private static String majority(String[] label, int a, int b, boolean third) {
        String best = null;
        int bestVotes = 0;
        for (int i = a; i < b; i++) {
            String c = label[i];
            if (c == null || c == best) continue;
            int votes = 0;
            for (int j = a; j < b; j++) if (label[j] == c) votes++;
            if (votes > bestVotes) { best = c; bestVotes = votes; }
        }
        int len = b - a;
        if (best == null || (len > 2 && bestVotes < 2) || (third && bestVotes * 3 < len)) return null;
        return best;
    }
}
