package btools.router;

/**
 * HODEGOS CODE, not part of BRouter. It lives in BRouter's package only because the turn hints of a computed
 * track ({@link VoiceHint}) keep their fields package-private; this class reads them and nothing else, so
 * the vendored sources under app/third_party/brouter stay unmodified. Used by dev.hodegos.route.BRouterRouter.
 */
public final class HodegosTrackAccess {
    private HodegosTrackAccess() {}

    /** BRouter's turn commands (VoiceHint's constants, which are package-private too). */
    public static final int C = VoiceHint.C, TL = VoiceHint.TL, TSLL = VoiceHint.TSLL, TSHL = VoiceHint.TSHL, TR = VoiceHint.TR,
            TSLR = VoiceHint.TSLR, TSHR = VoiceHint.TSHR, KL = VoiceHint.KL, KR = VoiceHint.KR, TLU = VoiceHint.TLU,
            TRU = VoiceHint.TRU, OFFR = VoiceHint.OFFR, RNDB = VoiceHint.RNDB, RNLB = VoiceHint.RNLB, TU = VoiceHint.TU,
            BL = VoiceHint.BL, EL = VoiceHint.EL, ER = VoiceHint.ER, END = VoiceHint.END;

    /** Number of turn hints of the track; 0 when it has none. */
    public static int hintCount(OsmTrack t) { return t == null || t.voiceHints == null || t.voiceHints.list == null ? 0 : t.voiceHints.list.size(); }

    public static int command(OsmTrack t, int i) { return t.voiceHints.list.get(i).cmd; }

    /** Index into t.nodes of the point the hint is for. */
    public static int indexInTrack(OsmTrack t, int i) { return t.voiceHints.list.get(i).indexInTrack; }

    /** Roundabout exit number; negative for a left-hand (clockwise) roundabout, 0 when not a roundabout. */
    public static int roundaboutExit(OsmTrack t, int i) { return t.voiceHints.list.get(i).getExitNumber(); }

    /** OSM tags of the way taken after the hint ("highway=motorway_link oneway=yes"), "" when unknown. */
    public static String wayAfter(OsmTrack t, int i) { return tags(t.voiceHints.list.get(i).goodWay); }

    /** OSM tags of the way before the hint, "" when unknown. */
    public static String wayBefore(OsmTrack t, int i) { return tags(t.voiceHints.list.get(i).oldWay); }

    /**
     * True when the way arriving at track point i (from point i - 1) is a roundabout (junction=roundabout, as
     * the profile classifies it). False for point 0 and for anything unknown.
     */
    public static boolean onRoundabout(OsmTrack t, int i) {
        if (t == null || t.nodes == null || i <= 0 || i >= t.nodes.size()) return false;
        MessageData m = t.nodes.get(i).message;
        return m != null && m.isRoundabout();
    }

    /** OSM tags of the way arriving at track point i, "" when unknown. */
    public static String wayAt(OsmTrack t, int i) {
        return t == null || t.nodes == null || i < 0 || i >= t.nodes.size() ? "" : tags(t.nodes.get(i).message);
    }

    /**
     * The ways that go on from track point i: the one the route takes first, then every other one that may be
     * ridden from there (none when nothing is known of the point). For each its OSM tags go into "tags" and its
     * angle to the road ridden into "turns" (degrees, right positive).
     */
    public static void waysFrom(OsmTrack t, int i, java.util.List<String> tags, java.util.List<Float> turns) {
        if (t == null || t.nodes == null || i <= 0 || i >= t.nodes.size() - 1) return;
        OsmPathElement at = t.nodes.get(i);
        MessageData taken = t.nodes.get(i + 1).message;
        OsmTrack.OsmPathElementHolder h = t.getFromDetourMap(at.getIdFromPos());
        if (taken == null || h == null) return;
        tags.add(tags(taken));
        turns.add(taken.turnangle);
        for (; h != null; h = h.nextHolder) {
            // back along the other way to its first piece, the one that begins at the point (as OsmTrack.startSection does)
            OsmPathElement e = h.node;
            while (e != null && e.origin != null && (e.origin.getILat() != at.getILat() || e.origin.getILon() != at.getILon())) e = e.origin;
            if (e == null || e.origin == null || e.message == null || e.message.isBadOneway()) continue;
            tags.add(tags(e.message));
            turns.add(e.message.turnangle);
        }
    }

    /** How much the route turns at track point i, degrees, right positive; 0 when unknown. */
    public static float turnAt(OsmTrack t, int i) {
        MessageData m = t == null || t.nodes == null || i < 0 || i + 1 >= t.nodes.size() ? null : t.nodes.get(i + 1).message;
        return m == null ? 0 : m.turnangle;
    }

    /** Do other ways meet the route at track point i, also ones that may not be ridden from there? */
    public static boolean isJunction(OsmTrack t, int i) {
        return t != null && t.nodes != null && i > 0 && i < t.nodes.size() - 1 && t.getFromDetourMap(t.nodes.get(i).getIdFromPos()) != null;
    }

    private static String tags(MessageData m) { return m == null || m.wayKeyValues == null ? "" : m.wayKeyValues; }
}
