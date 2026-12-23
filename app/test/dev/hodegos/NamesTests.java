package dev.hodegos;

import dev.hodegos.nav.NavState;
import dev.hodegos.route.Downloads;
import dev.hodegos.route.Fix;
import dev.hodegos.route.Guide;
import dev.hodegos.route.Maneuver;
import dev.hodegos.route.NamePacks;
import dev.hodegos.route.NameSource;
import dev.hodegos.route.Names;
import dev.hodegos.route.RoadText;
import dev.hodegos.route.Route;
import dev.hodegos.route.RouteMatcher;
import dev.hodegos.route.RouteNamer;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TimeZone;

/**
 * Self-tests for street names in offline navigation: the names pack format (written by NamesWriter, read by
 * route/Names), finding the road at a place (parallel roads, a crossing, direction, cell and tile borders,
 * damaged files), naming a route by the vote of its samples, and the texts. Made-up places and names only.
 */
final class NamesTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    // a made-up origin inside tile E20_N10; metres east / north of it
    private static final double LAT0 = 12.3, LON0 = 22.7, M_PER_DEG = 111_195;
    private static double lat(double northM) { return LAT0 + northM / M_PER_DEG; }
    private static double lon(double eastM) { return LON0 + eastM / (M_PER_DEG * Math.cos(Math.toRadians(LAT0))); }

    /** East, north metre pairs as latitude, longitude pairs. */
    private static double[] ll(double... en) {
        double[] out = new double[en.length];
        for (int i = 0; i < en.length; i += 2) { out[i] = lat(en[i + 1]); out[i + 1] = lon(en[i]); }
        return out;
    }

    private static File write(File dir, String tile, NamesWriter w) throws IOException {
        File f = new File(dir, tile + ".names");
        Files.write(f.toPath(), w.bytes());
        return f;
    }

    private static String name(NameSource s, double eastM, double northM, double bearing, int kind) {
        Names.Hit h = s.lookup(lat(northM), lon(eastM), bearing, kind);
        return h == null ? null : RoadText.road(h.name, h.ref);
    }

    static void run() {
        File dir = null;
        try {
            dir = Files.createTempDirectory("hodegos-names").toFile();
            format(dir);
            geometry(dir);
            borders(dir);
            damaged(dir);
            naming(dir);
        } catch (IOException e) {
            check(false, "names tests: " + e);
        } finally {
            if (dir != null) {
                File[] fs = dir.listFiles();
                if (fs != null) for (File f : fs) f.delete();
                dir.delete();
            }
        }
        texts();
    }

    private static void format(File dir) throws IOException {
        NamesWriter w = new NamesWriter(20, 10);
        w.road("Old Mill Road", "", Names.STREET, false, "", "", ll(0, 0, 500, 0));
        w.road("", "R 100;R 200", Names.TRUNK, true, "", "", ll(0, 200, 500, 200));
        w.road("", "", Names.LINK, true, "10;20", "M 10 West;R 400|Riverton;Harbor City", ll(0, 400, 500, 400));
        w.road("Rue de l'\u00C9glise \u2116 5", "D 100", Names.TERTIARY, false, "", "", ll(0, 600, 500, 600));
        for (int i = 0; i < 300; i++) w.road("Numbered Street " + i, "", Names.STREET, false, "", "", ll(0, 1000 + 100 * i, 200, 1000 + 100 * i));
        File f = write(dir, "E20_N10", w);
        Names n = Names.open(f, "E20_N10");
        boolean header = n != null && n.west == 20 && n.south == 10 && n.buildDay == 20_800 && n.sourceDay == 20_799 && n.pieces == w.pieces && n.strings == 308
                && n.covers(12.3, 22.7) && !n.covers(9.9, 22.7);
        check(header && n.verify() && Names.check(f, "E20_N10") == null && Names.fileName("E20_N10").equals("E20_N10.names"),
                "names pack: a pack written by the test writer opens: tile, dates, " + (n == null ? 0 : n.pieces) + " pieces and " + (n == null ? 0 : n.strings) + " strings as written, checksum right");
        if (n == null) return;
        Names.Hit a = n.lookup(lat(1), lon(250), 90, Names.ANY), b = n.lookup(lat(201), lon(250), 90, Names.ANY), c = n.lookup(lat(399), lon(250), 90, Names.ANY),
                d = n.lookup(lat(600), lon(250), 270, Names.ANY);
        check(a != null && a.name.equals("Old Mill Road") && a.ref.isEmpty() && a.kind == Names.STREET && !a.oneWay && a.distanceM < 2.5
                        && b != null && b.name.isEmpty() && b.ref.equals("R 100;R 200") && b.kind == Names.TRUNK && b.oneWay,
                "names pack: a road comes back with its name, ref, class and one-way bit, " + (a == null ? "?" : Math.round(a.distanceM * 10) / 10.0) + " m from a place 1 m beside it");
        check(c != null && c.kind == Names.LINK && c.exit.equals("10;20") && c.destinationRef.equals("M 10 West;R 400") && c.destination.equals("Riverton;Harbor City") && c.name.isEmpty()
                        && d != null && d.name.equals("Rue de l'\u00C9glise \u2116 5") && d.ref.equals("D 100"),
                "names pack: a slip road carries its exit number and what its sign names (a road, a place); names keep their accents and signs");
        boolean all = true;
        for (int i = 0; i < 300; i++) all &= ("Numbered Street " + i).equals(name(n, 100, 1000 + 100 * i, 90, Names.ANY));
        check(all, "names pack: 300 more names, in three string chunks, all read back (more than the reader keeps in memory at once)");
        check(Names.open(f, "E25_N10") == null && Names.check(f, "E25_N10") != null && Names.open(new File(dir, "none.names")) == null
                        && n.lookup(Double.NaN, 22.7, 0, Names.ANY) == null && n.lookup(40, 40, 0, Names.ANY) == null,
                "names pack: a pack is not opened as another tile's; no file, a place far outside the tile and a place that is not one give nothing");
        n.close();
        check(n.lookup(lat(1), lon(250), 90, Names.ANY) == null && !n.verify(), "names pack: a closed pack answers nothing and does not throw");
        check(Names.kindOf("motorway") == Names.MOTORWAY && Names.kindOf("trunk_link") == Names.LINK && Names.kindOf("residential") == Names.STREET
                        && Names.kindOf("track") == Names.SERVICE && Names.kindOf("footway") == Names.ANY && Names.kindOf(null) == Names.ANY,
                "names pack: road classes from OpenStreetMap highway values");
    }

    private static void geometry(File dir) throws IOException {
        NamesWriter w = new NamesWriter(20, 10);
        // two parallel roads 14 m apart
        w.road("Frontage Road", "", Names.STREET, false, "", "", ll(0, 0, 800, 0));
        w.road("", "M 10", Names.MOTORWAY, true, "", "", ll(0, 14, 800, 14));
        // a road crossing both at a right angle, and a bridge over them at 20 degrees to them
        w.road("Cross Street", "", Names.STREET, false, "", "", ll(400, -300, 400, 300));
        w.road("Skew Bridge", "", Names.SECONDARY, false, "", "", ll(100, -64, 300, 9, 500, 82));
        // one way eastwards, and its other carriageway westwards 10 m north
        w.road("Harbor Drive", "", Names.PRIMARY, true, "", "", ll(0, 1000, 800, 1000));
        w.road("Harbor Drive West", "", Names.PRIMARY, true, "", "", ll(800, 1010, 0, 1010));
        // two roads on the same line (a double-deck bridge)
        w.road("Lower Deck", "", Names.STREET, false, "", "", ll(0, 2000, 800, 2000));
        w.road("", "R 400", Names.TRUNK, false, "", "", ll(0, 2000, 800, 2000));
        // a long diagonal through many cells
        w.road("Long Diagonal", "", Names.TERTIARY, false, "", "", ll(0, 3000, 9000, 9000));
        Names n = Names.open(write(dir, "E20_N10", w), "E20_N10");
        if (n == null) { check(false, "names: the geometry pack opens"); return; }
        check("Frontage Road".equals(name(n, 200, 3, 90, Names.ANY)) && "M 10".equals(name(n, 200, 11, 90, Names.ANY)) && "Frontage Road".equals(name(n, 200, 6, 90, Names.ANY))
                        && "M 10".equals(name(n, 200, 8, 90, Names.ANY)),
                "names: of two parallel roads 14 m apart the nearer one is the road, whatever side of it the place lies");
        check("M 10".equals(name(n, 200, 6, 90, Names.MOTORWAY)) && "Frontage Road".equals(name(n, 200, 8, 90, Names.STREET)) && "Frontage Road".equals(name(n, 200, 1, 90, Names.MOTORWAY)),
                "names: between the two, the class of road the route is on decides; right on one of them the class asked for does not move it to the other");
        check("Frontage Road".equals(name(n, 400, 0, 90, Names.ANY)) && "Cross Street".equals(name(n, 400, 0, 0, Names.ANY)) && "Cross Street".equals(name(n, 400, 0, 180, Names.ANY))
                        && "M 10".equals(name(n, 400, 14, 90, Names.ANY)) && "Frontage Road".equals(name(n, 276, 0, 90, Names.ANY)) && "Skew Bridge".equals(name(n, 276, 0, 70, Names.ANY)),
                "names: at a crossing, and under a bridge at 20 degrees, the road that runs the way of travel is the road");
        check("Frontage Road".equals(name(n, 200, 0, 270, Names.ANY)) && name(n, 200, 14, 270, Names.MOTORWAY) != null && !"M 10".equals(name(n, 200, 14, 270, Names.ANY))
                        && "Harbor Drive".equals(name(n, 300, 1004, 90, Names.ANY)) && "Harbor Drive West".equals(name(n, 300, 1004, 270, Names.ANY))
                        && "Harbor Drive West".equals(name(n, 300, 1001, 270, Names.ANY)),
                "names: a two-way road is found in both directions, a one-way road only its own way (the other carriageway is the road the other way)");
        check(name(n, 200, 1000, 0, Names.ANY) == null && name(n, 700, -22, 90, Names.ANY) != null && name(n, 700, -27, 90, Names.ANY) == null
                        && name(n, 200, 1000, 45, Names.ANY) == null && "Harbor Drive".equals(name(n, 200, 1000, 62, Names.ANY)),
                "names: no road further than 25 m, none running more than 30 degrees off the way of travel");
        check("Lower Deck".equals(name(n, 300, 2000, 90, Names.STREET)) && "R 400".equals(name(n, 300, 2000, 90, Names.TRUNK)),
                "names: of two roads on the same line the one of the class asked for is taken");
        int found = 0, asked = 0;
        double worst = 0;
        for (double e = 5; e < 9000; e += 7) {
            double nn = 3000 + e * 6000 / 9000;
            Names.Hit h = n.lookup(lat(nn), lon(e), Math.toDegrees(Math.atan2(9000, 6000)), Names.ANY);
            asked++;
            if (h != null && h.name.equals("Long Diagonal")) { found++; worst = Math.max(worst, h.distanceM); }
        }
        check(found == asked && worst < 2.5 && w.pieces > 20, "names: a road cut into " + (w.pieces - 9) + " pieces at cell borders is found at every one of " + asked
                + " places along it, never more than " + Math.round(worst * 10) / 10.0 + " m off (the grid is 1.7 m)");
        // from many threads at once
        final Names shared = n;
        final int[] wrong = {0};
        Thread[] ts = new Thread[4];
        for (int t = 0; t < ts.length; t++) {
            final int seed = t;
            ts[t] = new Thread(() -> {
                Random r = new Random(seed);
                for (int i = 0; i < 3000; i++) {
                    double e = r.nextDouble() * 9000;
                    Names.Hit h = shared.lookup(lat(3000 + e * 6000 / 9000), lon(e), 56.3, Names.ANY);
                    if (h == null || !h.name.equals("Long Diagonal")) synchronized (wrong) { wrong[0]++; }
                }
            });
            ts[t].start();
        }
        try { for (Thread t : ts) t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        check(wrong[0] == 0, "names: four threads asking at once (12,000 lookups over 100 cells, more than are kept) all get the right road");
        // the roads of an area, for drawing a map
        final java.util.Set<String> all = new java.util.TreeSet<>(), main = new java.util.TreeSet<>();
        final double[] far = {0};
        final int[] bad = {0};
        final double s0 = lat(-400), w0 = lon(-100), n0 = lat(2100), e0 = lon(900);
        int cellsAll = n.roads(s0, w0, n0, e0, Names.SERVICE, 10_000, (pack, kind, nameId, refId, lonLat, points) -> {
            all.add(pack.text(nameId) + "|" + pack.text(refId) + "|" + kind);
            if (points < 2) bad[0]++;
            // a piece lies in a cell that touches the box: never further out than one cell (1/128 degree)
            for (int i = 0; i < points; i++) far[0] = Math.max(far[0], Math.max(Math.max(w0 - lonLat[2 * i], lonLat[2 * i] - e0), Math.max(s0 - lonLat[2 * i + 1], lonLat[2 * i + 1] - n0)));
        });
        int cellsMain = n.roads(s0, w0, n0, e0, Names.PRIMARY, 10_000, (pack, kind, nameId, refId, lonLat, points) -> main.add(pack.text(nameId) + "|" + pack.text(refId) + "|" + kind));
        check(cellsAll > 0 && cellsMain == cellsAll && bad[0] == 0 && far[0] <= 1.0 / 128 + 1e-9
                        && all.contains("Frontage Road||" + Names.STREET) && all.contains("|M 10|" + Names.MOTORWAY) && all.contains("Skew Bridge||" + Names.SECONDARY)
                        && all.contains("Lower Deck||" + Names.STREET) && all.contains("|R 400|" + Names.TRUNK) && !all.contains("Long Diagonal||" + Names.TERTIARY)
                        && main.equals(new java.util.TreeSet<>(java.util.Arrays.asList("|M 10|" + Names.MOTORWAY, "Harbor Drive||" + Names.PRIMARY, "Harbor Drive West||" + Names.PRIMARY, "|R 400|" + Names.TRUNK))),
                "names: the roads of an area for drawing: every road of the cells that touch it with name, number and class, none from further away, and only the main ones when asked");
        final int[] got = {0};
        check(n.roads(s0, w0, n0, e0, Names.SERVICE, 2, (pack, kind, nameId, refId, lonLat, points) -> got[0]++) == -1 && got[0] == 0
                        && n.roads(lat(0) - 3, lon(0) + 8, lat(0) - 2.9, lon(0) + 8.1, Names.SERVICE, 10_000, (pack, kind, nameId, refId, lonLat, points) -> got[0]++) == 0 && got[0] == 0
                        && n.roads(n0, w0, s0, e0, Names.SERVICE, 10_000, null) == 0,
                "names: an area that needs more cells than allowed gives nothing and says so; one outside the tile, or no receiver, gives nothing");
        // the main roads of the whole pack, for a wide map
        dev.hodegos.route.Overview ov = dev.hodegos.route.Overview.build(n);
        final java.util.Set<String> wide = new java.util.TreeSet<>();
        final int[] pts = {0};
        if (ov != null) ov.roads(s0, w0, n0, e0, Names.SECONDARY, (kind, ref, lonLat, points) -> { wide.add(kind + ":" + ref); pts[0] += points; });
        File ovFile = new File(dir, "E20_N10.overview");
        boolean saved = ov != null && ov.save(ovFile, 123, 456);
        dev.hodegos.route.Overview back = dev.hodegos.route.Overview.load(ovFile, 123, 456);
        final java.util.Set<String> wide2 = new java.util.TreeSet<>();
        if (back != null) back.roads(s0, w0, n0, e0, Names.TRUNK, (kind, ref, lonLat, points) -> wide2.add(kind + ":" + ref));
        check(ov != null && ov.pieces() >= 5 && pts[0] >= 2 * wide.size()
                        && wide.equals(new java.util.TreeSet<>(java.util.Arrays.asList(Names.MOTORWAY + ":M 10", Names.TRUNK + ":R 400", Names.PRIMARY + ":", Names.SECONDARY + ":")))
                        && saved && back != null && back.pieces() == ov.pieces()
                        && wide2.equals(new java.util.TreeSet<>(java.util.Arrays.asList(Names.MOTORWAY + ":M 10", Names.TRUNK + ":R 400")))
                        && dev.hodegos.route.Overview.load(ovFile, 124, 456) == null && dev.hodegos.route.Overview.load(new File(dir, "none.overview"), 1, 1) == null,
                "names: the overview for a wide map holds the main roads with their numbers and no streets, comes back the same from its file, and a file made from another state of the pack is not used");
        ovFile.delete();
        n.close();
    }

    private static void borders(File dir) throws IOException {
        // the tiles E20_N10 and E15_N10 meet at longitude 20; a road crosses there, another runs along the border
        double la = 12.3;
        double mPerLon = M_PER_DEG * Math.cos(Math.toRadians(la));
        NamesWriter east = new NamesWriter(20, 10), west = new NamesWriter(15, 10);
        double[] across = {la, 20 - 600 / mPerLon, la, 20 + 600 / mPerLon};
        east.road("Border Crossing East", "", Names.STREET, false, "", "", across);
        west.road("Border Crossing West", "", Names.STREET, false, "", "", across);
        // drawn 8 m inside the western tile, running north
        west.road("Meridian Road", "", Names.STREET, false, "", "", la - 0.01, 20 - 8 / mPerLon, la + 0.01, 20 - 8 / mPerLon);
        File fe = write(dir, "E20_N10", east), fw = write(dir, "E15_N10", west);
        NamePacks packs = new NamePacks(dir);
        boolean ok = true;
        int n = 0;
        for (double m = -590; m <= 590; m += 5, n++) {
            Names.Hit h = packs.lookup(la, 20 + m / mPerLon, 90, Names.ANY);
            ok &= h != null && h.name.equals(m < 0 ? "Border Crossing West" : "Border Crossing East");
        }
        check(ok && east.pieces == 1 && west.pieces >= 2, "names: a road crossing from one tile into the next is found at all " + n + " places along it, each side from its own pack (each pack holds only its part)");
        Names.Hit beside = packs.lookup(la + 0.005, 20 + 4 / mPerLon, 0, Names.ANY);
        check(beside != null && beside.name.equals("Meridian Road") && Math.abs(beside.distanceM - 12) < 2.5 && packs.has("E20_N10") && packs.has("E15_N10") && !packs.has("E25_N10") && !packs.has("nonsense"),
                "names: a place just inside one tile finds the road drawn just inside the next");
        // one pack goes away: its side has no names, the other still has
        fw.delete();
        Names.Hit stale = packs.lookup(la, 20 - 300 / mPerLon, 90, Names.ANY);
        packs.refresh();
        check(stale != null && packs.lookup(la, 20 - 300 / mPerLon, 90, Names.ANY) == null && packs.lookup(la, 20 + 300 / mPerLon, 90, Names.ANY) != null && !packs.has("E15_N10"),
                "names: a tile without a pack has no names, and that is no error; the tile beside it keeps its own");
        // a pack appears, then is replaced: the next refresh (the next route) sees it
        NamesWriter again = new NamesWriter(15, 10);
        again.road("Renamed Road", "", Names.STREET, false, "", "", across);
        write(dir, "E15_N10", again);
        packs.refresh();
        Names.Hit h1 = packs.lookup(la, 20 - 300 / mPerLon, 90, Names.ANY);
        NamesWriter third = new NamesWriter(15, 10);
        third.road("Renamed Again Road", "", Names.STREET, false, "", "", across);
        File f3 = write(dir, "E15_N10", third);
        f3.setLastModified(f3.lastModified() + 5000);
        packs.refresh();
        Names.Hit h2 = packs.lookup(la, 20 - 300 / mPerLon, 90, Names.ANY);
        check(h1 != null && h1.name.equals("Renamed Road") && h2 != null && h2.name.equals("Renamed Again Road"),
                "names: a pack put into the folder while the app runs is used after the next refresh, and so is one that replaced it");
        // the map on the screen asks for roads, not for names: it finds a map that arrived without anybody calling refresh()
        NamePacks drawn = new NamePacks(dir);
        File absent = new File(dir, "E25_N10.names");
        Names.RoadSink none = (pack, kind, nameId, refId, lonLat, points) -> {};
        int before = drawn.roads(la - 0.01, 27, la + 0.01, 27.02, Names.SERVICE, 1000, none);
        boolean noWide = drawn.overview("E25_N10", null) == null;
        String listed = drawn.listing();
        NamesWriter came = new NamesWriter(25, 10);
        came.road("New Map Road", "", Names.PRIMARY, false, "", "", la, 27, la, 27.02);
        write(dir, "E25_N10", came);
        int after = drawn.roads(la - 0.01, 27, la + 0.01, 27.02, Names.SERVICE, 1000, none);
        boolean wide = drawn.overview("E25_N10", null) != null;
        String withIt = drawn.listing();
        absent.setLastModified(absent.lastModified() + 5000);
        String renewed = drawn.listing();
        absent.delete();
        check(!listed.equals(withIt) && !withIt.equals(renewed) && drawn.listing().equals(listed) && new NamePacks(new File(dir, "nowhere")).listing().isEmpty(),
                "names: a map that came, was renewed or went is noticed, so pictures that cross its border are drawn again");
        int gone = drawn.roads(la - 0.01, 27, la + 0.01, 27.02, Names.SERVICE, 1000, none);
        check(before == 0 && noWide && after > 0 && wide && gone == 0, "names: a map downloaded or deleted while a map screen is open shows on it (" + before + ", then " + after + ", then " + gone + " cells)");
        // an island or the far north: streets, but no main road for the wide map
        NamesWriter small = new NamesWriter(25, 10);
        small.road("Only Road", "", Names.STREET, false, "", "", la, 27, la, 27.02);
        write(dir, "E25_N10", small);
        check(drawn.overview("E25_N10", null) == null && drawn.has("E25_N10") && !drawn.has("E30_N10"),
                "names: a map without main roads has nothing for the wide map, but is known to be there (no \"No offline map here\")");
        absent.delete();
        drawn.close();
        // more tiles than are kept open
        boolean many = true;
        for (int i = 0; i < 10; i++) {
            NamesWriter w = new NamesWriter(30 + 5 * i, 10);
            w.road("Road " + i, "", Names.STREET, false, "", "", la, 32 + 5 * i, la, 32.01 + 5 * i);
            write(dir, "E" + (30 + 5 * i) + "_N10", w);
        }
        for (int round = 0; round < 2; round++) for (int i = 0; i < 10; i++) {
            Names.Hit h = packs.lookup(la, 32.005 + 5 * i, 90, Names.ANY);
            many &= h != null && h.name.equals("Road " + i);
        }
        check(many, "names: ten tiles' packs asked in turn (only " + NamePacks.OPEN_MAX + " are kept open) all answer");
        packs.close();
        fe.delete();
    }

    private static void damaged(File dir) throws IOException {
        NamesWriter w = new NamesWriter(20, 10);
        for (int i = 0; i < 40; i++) w.road("Street " + i, "R " + i, Names.STREET, false, "", "", ll(0, 100 * i, 3000, 100 * i + 50));
        w.road("Far Street", "", Names.STREET, false, "", "", ll(0, 30_000, 3000, 30_000));
        byte[] good = w.bytes();
        File f = new File(dir, "E20_N10.names");
        // cut short at every length class
        int opened = 0, threw = 0;
        for (int len : new int[] {0, 1, 63, 64, 65, 200, good.length / 2, good.length - 1}) {
            Files.write(f.toPath(), Arrays.copyOf(good, len));
            try {
                Names n = Names.open(f, "E20_N10");
                if (n != null) { opened++; n.close(); }
            } catch (Throwable t) { threw++; }
        }
        byte[] longer = Arrays.copyOf(good, good.length + 10);
        Files.write(f.toPath(), longer);
        boolean longerRefused = Names.open(f) == null;
        check(opened == 0 && threw == 0 && longerRefused, "names: a file cut short (8 lengths, from empty to one byte missing) or with bytes behind its end is not opened, and nothing throws");
        // one byte wrong, everywhere in turn through the header and tables, then at random
        Random r = new Random(7);
        int refused = 0, answered = 0, wrongName = 0, caught = 0, tries = 0;
        for (int i = 0; i < 700; i++) {
            int at = i < 300 ? i : r.nextInt(good.length);
            if (at >= good.length) continue;
            byte[] bad = good.clone();
            bad[at] ^= (byte) (1 + r.nextInt(255));
            Files.write(f.toPath(), bad);
            tries++;
            try {
                Names n = Names.open(f, "E20_N10");
                if (n == null) { refused++; continue; }
                if (n.verify()) caught++;       // must not happen: the checksum covers the whole file
                for (int k = 0; k < 40; k += 3) {
                    Names.Hit h = n.lookup(lat(100 * k + 25), lon(1500), 89, Names.ANY);
                    if (h != null) { answered++; if (!h.name.isEmpty() && !h.name.startsWith("Street ")) wrongName++; }
                }
                n.close();
            } catch (Throwable t) { threw++; }
        }
        check(threw == 0 && refused > 50 && caught == 0, "names: one byte changed, " + tries + " times over: never an exception (" + refused + " not opened, the rest answer "
                + answered + " lookups or none); the checksum check tells all but " + caught);
        // a file of noise, and a real one cut short while it is open
        byte[] noise = new byte[5000];
        r.nextBytes(noise);
        noise[0] = 'H'; noise[1] = 'N'; noise[2] = 'A'; noise[3] = 'M';
        Files.write(f.toPath(), noise);
        boolean noiseRefused = Names.open(f) == null && Names.check(f, "E20_N10") != null;
        Files.write(f.toPath(), good);
        Names n = Names.open(f, "E20_N10");
        boolean before = n != null && n.lookup(lat(25), lon(1500), 89, Names.ANY) != null;
        Files.write(f.toPath(), Arrays.copyOf(good, 100));
        Names.Hit after = null;
        boolean quiet = true;
        try { if (n != null) after = n.lookup(lat(30_000), lon(1500), 90, Names.ANY); } catch (Throwable t) { quiet = false; }
        check(noiseRefused && before && quiet && after == null && n != null && !n.verify(), "names: noise with the right first bytes is refused; a pack cut short while open answers nothing more, without an exception");
        if (n != null) n.close();
        f.delete();
    }

    /** A route through places given as east, north metres, a point every 20 m, with manoeuvres at the corners given. */
    private static Route route(int[] types, double... en) {
        List<double[]> pts = new ArrayList<>();
        List<Maneuver> ms = new ArrayList<>();
        for (int i = 0; i + 3 < en.length; i += 2) {
            double len = Math.hypot(en[i + 2] - en[i], en[i + 3] - en[i + 1]);
            int n = Math.max(1, (int) Math.round(len / 20));
            for (int k = i == 0 ? 0 : 1; k <= n; k++) pts.add(new double[] {en[i] + (en[i + 2] - en[i]) * k / n, en[i + 1] + (en[i + 3] - en[i + 1]) * k / n});
            int corner = i / 2 + 1;
            if (corner < types.length && types[corner] != 0) ms.add(new Maneuver(pts.size() - 1, types[corner]));
        }
        double[] la = new double[pts.size()], lo = new double[pts.size()];
        for (int i = 0; i < la.length; i++) { la[i] = lat(pts.get(i)[1]); lo[i] = lon(pts.get(i)[0]); }
        return new Route(la, lo, null, ms);
    }

    private static String roadAtMeters(Route r, double m) { return r.roadAt(r.segmentAt(m)); }

    /** The types left of three instructions on a road from west to east, "gap" metres apart, the road having the second name from the first instruction on. */
    private static String bent(File dir, int kind, String before, String after, double gap, int... types) throws IOException {
        NamesWriter w = new NamesWriter(20, 10);
        if (before != null) w.road(before, "", kind, false, "", "", ll(0, 0, 400, 0));
        if (after != null) w.road(after, "", kind, false, "", "", ll(400, 0, 900, 0));
        w.road("Far Road", "", kind, false, "", "", ll(900, 0, 1200, 0));
        File f = new File(dir, "bend.bin");
        Files.write(f.toPath(), w.bytes());
        Names n = Names.open(f, "E20_N10");
        List<Maneuver> ms = new ArrayList<>();
        double[] at = {0, 200, 400, 400 + gap, 400 + 2 * gap, 900, 1200}, la = new double[at.length], lo = new double[at.length];
        byte[] kinds = new byte[at.length];
        for (int i = 0; i < at.length; i++) { la[i] = lat(0); lo[i] = lon(at[i]); kinds[i] = (byte) kind; }
        for (int i = 0; i < types.length; i++) if (types[i] != 0) ms.add(new Maneuver(2 + i, types[i]));
        StringBuilder s = new StringBuilder();
        for (Maneuver m : RouteNamer.name(new Route(la, lo, null, ms).withKinds(kinds), n).maneuvers) s.append(m.type).append(' ');
        n.close();
        f.delete();
        return s.toString().trim();
    }

    /** Bends inside a wide junction are no instructions of their own; a fork, another road or a road without a name is. */
    private static void bends(File dir) throws IOException {
        int st = Names.SECONDARY, sr = Maneuver.SLIGHT_RIGHT, go = Maneuver.STRAIGHT, l = Maneuver.LEFT, end = Maneuver.ARRIVE;
        String mill = "Mill Road";
        check(bent(dir, st, mill, mill, 20, sr, l).equals(l + " " + end) && bent(dir, st, mill, mill, 14, sr, go, l).equals(l + " " + end)
                        && bent(dir, st, mill, mill, 20, l, sr).equals(l + " " + end) && bent(dir, st, mill, mill, 12, l, sr, go).equals(l + " " + end),
                "naming: a bend on the same road up to 30 m before a turn, or up to 25 m after one, is no instruction: the turn is shown from afar");
        check(bent(dir, st, mill, "Quarry Avenue", 20, sr, l).equals(sr + " " + l + " " + end) && bent(dir, st, null, null, 20, sr, l).equals(sr + " " + l + " " + end)
                        && bent(dir, st, mill, mill, 40, sr, l).equals(sr + " " + l + " " + end) && bent(dir, st, mill, mill, 28, l, sr).equals(l + " " + sr + " " + end)
                        && bent(dir, Names.TRUNK, mill, mill, 20, sr, l).equals(sr + " " + l + " " + end) && bent(dir, Names.LINK, mill, mill, 20, l, sr).equals(l + " " + sr + " " + end)
                        && bent(dir, st, mill, mill, 20, sr, Maneuver.ROUNDABOUT).equals(sr + " " + Maneuver.ROUNDABOUT + " " + end),
                "naming: a bend onto another road, on a road without a name, further from the turn, on a trunk road or a slip road, or before a roundabout is still said");
    }

    private static void naming(File dir) throws IOException {
        NamesWriter w = new NamesWriter(20, 10);
        // the road ridden first: named, with a 24 m bridge of another name in it, then renamed at 400 m
        w.road("Old Mill Road", "", Names.STREET, false, "", "", ll(-50, 0, 200, 0));
        w.road("Mill Bridge", "", Names.STREET, false, "", "", ll(200, 0, 224, 0));
        w.road("Old Mill Road", "", Names.STREET, false, "", "", ll(224, 0, 400, 0));
        w.road("Quarry Avenue", "", Names.STREET, false, "", "", ll(400, 0, 800, 0));
        // roads that only cross it, one of them at a slant and running alongside for 30 m
        w.road("Cross Street", "", Names.STREET, false, "", "", ll(300, -200, 300, 200));
        w.road("Slant Street", "", Names.STREET, false, "", "", ll(520, -40, 560, -2, 590, 2, 640, 60));
        // the road turned onto: its first 40 m have no name
        w.road("Juniper Lane", "", Names.TERTIARY, false, "", "", ll(700, 40, 700, 520));
        // a slip road with an exit number, then a numbered road without a name
        w.road("", "", Names.LINK, true, "10", "Riverton;Harbor City", ll(700, 500, 900, 700));
        w.road("", "R 100;R 200;R 300", Names.MOTORWAY, true, "", "", ll(900, 700, 1500, 700));
        w.road("", "R 100;R 200;R 300", Names.MOTORWAY, true, "", "", ll(1500, 712, 900, 712));
        Names n = Names.open(write(dir, "E20_N10", w), "E20_N10");
        if (n == null) { check(false, "naming: the pack opens"); return; }
        Route plain = route(new int[] {0, Maneuver.LEFT, Maneuver.EXIT_RIGHT, Maneuver.KEEP_LEFT}, 0, 0, 700, 0, 700, 500, 900, 700, 1500, 700);
        Route r = RouteNamer.name(plain, n);
        List<Maneuver> ms = r.maneuvers;
        check(r != plain && r.hasRoads() && !plain.hasRoads() && ms.size() == 4 && plain.maneuvers.size() == 4 && r.size() == plain.size() && r.totalMeters == plain.totalMeters,
                "naming: a route gets names without anything else about it changing (" + ms.size() + " manoeuvres, " + r.size() + " points)");
        check("Old Mill Road".equals(roadAtMeters(r, 100)) && "Old Mill Road".equals(roadAtMeters(r, 212)) && "Old Mill Road".equals(roadAtMeters(r, 300)) && "Old Mill Road".equals(roadAtMeters(r, 350)),
                "naming: a 24 m bridge with a name of its own and a street crossing do not rename the road: the stretch votes (\"" + roadAtMeters(r, 212) + "\" on the bridge)");
        check("Quarry Avenue".equals(roadAtMeters(r, 460)) && "Quarry Avenue".equals(roadAtMeters(r, 575)) && "Quarry Avenue".equals(roadAtMeters(r, 680)),
                "naming: a road that changes its name half way does change on the dash (\"" + roadAtMeters(r, 460) + "\" from 400 m on), and a street running alongside for 30 m does not");
        Maneuver left = ms.get(0), exit = ms.get(1), keep = ms.get(2), arrive = ms.get(3);
        check(left.type == Maneuver.LEFT && "Quarry Avenue".equals(left.roadBefore) && "Juniper Lane".equals(left.roadAfter),
                "naming: the turn is onto \"" + left.roadAfter + "\" from \"" + left.roadBefore + "\", though the first 40 m after it have no name");
        check(exit.type == Maneuver.EXIT_RIGHT && "Juniper Lane".equals(exit.roadBefore) && "Exit 10 toward Riverton".equals(exit.roadAfter) && roadAtMeters(r, 1300) == null,
                "naming: onto a slip road the exit number and the first destination are given: \"" + exit.roadAfter + "\"");
        check(keep.type == Maneuver.KEEP_LEFT && "R 100 / R 200".equals(keep.roadAfter) && arrive.type == Maneuver.ARRIVE && "R 100 / R 200".equals(arrive.roadBefore) && arrive.roadAfter == null
                        && "R 100 / R 200".equals(roadAtMeters(r, 1700)),
                "naming: a road without a name shows its number, the first two of several: \"" + keep.roadAfter + "\"");
        bends(dir);
        // a few metres of slip road in a street that goes on do not rename the street turned onto
        NamesWriter wSlip = new NamesWriter(20, 10);
        wSlip.road("Birch Road", "", Names.STREET, false, "", "", ll(0, 0, 300, 0));
        wSlip.road("Main Street", "", Names.STREET, false, "", "", ll(300, 0, 300, 60));
        wSlip.road("", "", Names.LINK, true, "", "Riverton", ll(300, 60, 300, 90));
        wSlip.road("Main Street", "", Names.STREET, false, "", "", ll(300, 90, 300, 600));
        File slip = new File(dir, "slip.bin");
        Files.write(slip.toPath(), wSlip.bytes());
        Names nSlip = Names.open(slip, "E20_N10");
        Route rSlip = nSlip == null ? null : RouteNamer.name(route(new int[] {0, Maneuver.LEFT}, 0, 0, 300, 0, 300, 600), nSlip);
        check(rSlip != null && "Main Street".equals(rSlip.maneuvers.get(0).roadAfter),
                "naming: 30 m of slip road in the street turned onto do not rename it (\"" + (rSlip == null ? null : rSlip.maneuvers.get(0).roadAfter) + "\")");
        if (nSlip != null) nSlip.close();
        slip.delete();
        // a ramp without a sign or a name, beside the motorway it leaves: that road is not where it leads
        NamesWriter wRamp = new NamesWriter(20, 10);
        wRamp.road("Valley Parkway", "", Names.MOTORWAY, true, "", "", ll(0, 0, 2000, 0));
        File ramp = new File(dir, "ramp.bin");
        Files.write(ramp.toPath(), wRamp.bytes());
        Names nRamp = Names.open(ramp, "E20_N10");
        Maneuver bare = nRamp == null ? null : RouteNamer.name(route(new int[] {0, Maneuver.EXIT_RIGHT}, 0, 0, 500, 0, 900, -15, 1200, -200), nRamp).maneuvers.get(0);
        check(bare != null && bare.type == Maneuver.EXIT_RIGHT && "Valley Parkway".equals(bare.roadBefore) && bare.roadAfter == null,
                "naming: an exit onto a ramp the names do not know is just \"Take the exit\", not the road being left");
        if (nRamp != null) nRamp.close();
        ramp.delete();

        // what the dash and the phone get
        TimeZone utc = TimeZone.getTimeZone("UTC");
        Guide g = new Guide(r, false, utc, true);
        RouteMatcher m = new RouteMatcher(r);
        long t = 1_800_000_000_000L;
        Fix f = new Fix(lat(0), lon(100), 5, 90, 10, t);
        NavState s = g.update(m.match(f), f);
        String line1 = RoadText.line(Maneuver.text(s.maneuver, s.roundaboutExit), s.nextRoad);
        check(s.maneuver == Maneuver.LEFT && "Juniper Lane".equals(s.nextRoad) && "Old Mill Road".equals(s.currentRoad) && s.distanceToTurnMeters == 600 && line1.equals("Turn left \u00B7 Juniper Lane"),
                "naming: the dash gets the arrow, 600 m, the next road \"" + s.nextRoad + "\" and the current road \"" + s.currentRoad + "\"; the phone writes \"" + line1 + "\"");
        f = new Fix(lat(0), lon(108), 5, 90, 10, t + 1000);
        NavState same = g.update(m.match(f), f);
        f = new Fix(lat(0), lon(455), 5, 90, 10, t + 35_000);
        NavState s2 = g.update(m.match(f), f);
        check(same == s && s2 != s && "Quarry Avenue".equals(s2.currentRoad) && "Juniper Lane".equals(s2.nextRoad), "naming: the current road changes to \"" + s2.currentRoad + "\" where the road is renamed; a fix that changes nothing is no new state");
        f = new Fix(lat(300), lon(700), 5, 0, 10, t + 100_000);
        NavState s3 = g.update(m.match(f), f);
        String line3 = RoadText.line(Maneuver.text(s3.maneuver, s3.roundaboutExit), s3.nextRoad);
        check(s3.maneuver == Maneuver.EXIT_RIGHT && "Juniper Lane".equals(s3.currentRoad) && line3.equals("Take the exit \u00B7 Exit 10 toward Riverton"), "naming: before the slip road the phone writes \"" + line3 + "\"");
        f = new Fix(lat(600), lon(800), 5, 45, 10, t + 130_000);
        NavState s4 = g.update(m.match(f), f);
        check(s4.maneuver == Maneuver.KEEP_LEFT && s4.currentRoad == null && "R 100 / R 200".equals(s4.nextRoad), "naming: on the nameless slip road the current road is empty and the next is the road's number");

        // nothing to give: the route is returned as it is
        NamesWriter far = new NamesWriter(20, 10);
        far.road("Elsewhere Road", "", Names.STREET, false, "", "", ll(50_000, 0, 51_000, 0));
        Names none = Names.open(write(dir, "E20_N10", far), "E20_N10");
        Route unnamed = RouteNamer.name(plain, none);
        Guide g0 = new Guide(unnamed, false, utc, true);
        f = new Fix(lat(0), lon(100), 5, 90, 10, t);
        NavState s0 = g0.update(new RouteMatcher(unnamed).match(f), f);
        check(RouteNamer.name(plain, null) == plain && unnamed == plain && RouteNamer.name(null, n) == null && "Turn left".equals(s0.nextRoad) && s0.currentRoad == null,
                "naming: without a pack, or with one that knows no road of the route, the route is the same object and the dash shows \"" + s0.nextRoad + "\"");
        if (none != null) none.close();

        // manoeuvres closer together than a sample, a roundabout, a U-turn at the start: named without mixing up the stretches
        NamesWriter w2 = new NamesWriter(20, 10);
        w2.road("First Street", "", Names.STREET, false, "", "", ll(0, 0, 300, 0));
        w2.road("Short Link Road", "", Names.STREET, false, "", "", ll(300, 0, 300, 30));
        w2.road("Second Street", "", Names.STREET, false, "", "", ll(300, 30, 900, 30));
        w2.road("Ring Road", "", Names.STREET, true, "", "", ll(900, 30, 915, 45, 930, 30));
        w2.road("Third Street", "", Names.STREET, false, "", "", ll(930, 30, 1400, 30));
        Names n2 = Names.open(write(dir, "E20_N10", w2), "E20_N10");
        Route plain2 = route(new int[] {0, Maneuver.LEFT, Maneuver.RIGHT, 0, 0}, 0, 0, 300, 0, 300, 30, 900, 30, 915, 45, 930, 30, 1400, 30);
        // the roundabout: from the point at 900,30 to the point at 930,30
        int in = -1, out = -1;
        for (int i = 0; i < plain2.size(); i++) {
            if (in < 0 && Math.abs(plain2.lon(i) - lon(900)) < 1e-7 && Math.abs(plain2.lat(i) - lat(30)) < 1e-7) in = i;
            if (Math.abs(plain2.lon(i) - lon(930)) < 1e-7 && Math.abs(plain2.lat(i) - lat(30)) < 1e-7) out = i;
        }
        List<Maneuver> with = new ArrayList<>(plain2.maneuvers);
        with.add(new Maneuver(in, Maneuver.ROUNDABOUT, 2, false, null, null, out, 0f));
        with.add(new Maneuver(0, Maneuver.UTURN));
        double[] la = new double[plain2.size()], lo = new double[plain2.size()];
        for (int i = 0; i < la.length; i++) { la[i] = plain2.lat(i); lo[i] = plain2.lon(i); }
        Route r2 = RouteNamer.name(new Route(la, lo, null, with), n2);
        Maneuver uturn = r2.maneuvers.get(0), l2 = r2.maneuvers.get(1), r3 = r2.maneuvers.get(2), ring = r2.maneuvers.get(3), end = r2.maneuvers.get(4);
        check(uturn.type == Maneuver.UTURN && "First Street".equals(uturn.roadAfter) && uturn.roadBefore == null
                        && l2.type == Maneuver.LEFT && "First Street".equals(l2.roadBefore) && "Short Link Road".equals(l2.roadAfter)
                        && r3.type == Maneuver.RIGHT && "Second Street".equals(r3.roadAfter),
                "naming: two turns 30 m apart each get their own road (\"" + l2.roadAfter + "\", then \"" + r3.roadAfter + "\"); a U-turn at the start names the road ridden back on");
        check(ring.type == Maneuver.ROUNDABOUT && ring.throughIndex == out && "Second Street".equals(ring.roadBefore) && "Third Street".equals(ring.roadAfter) && "Third Street".equals(end.roadBefore),
                "naming: a roundabout leads onto the road after its exit (\"" + ring.roadAfter + "\"), not onto the ring's own name");
        // the names survive what the router does to a route afterwards
        Route moved = r.withGaps(12, 34).withStartOneWay(true).startingAt(lat(0), lon(-30));
        check(moved.hasRoads() && "Juniper Lane".equals(moved.maneuvers.get(0).roadAfter) && "Old Mill Road".equals(roadAtMeters(moved, 130)) && roadAtMeters(moved, 10) == null
                        && moved.size() == r.size() + 1 && "Quarry Avenue".equals(roadAtMeters(moved, 490)),
                "naming: the names stay on a route that is given its gaps, its one-way start or a first point before it");
        if (n2 != null) n2.close();
        n.close();

        // through the directory of packs, as the router does it
        NamePacks packs = new NamePacks(dir);
        write(dir, "E20_N10", w);
        packs.refresh();
        Route viaDir = RouteNamer.name(plain, packs);
        check("Juniper Lane".equals(viaDir.maneuvers.get(0).roadAfter) && Downloads.namesMark(packs.has("E20_N10")).equals("Street names: yes") && Downloads.namesMark(packs.has("E25_N10")).equals("Street names: no")
                        && Downloads.namesMark(2, 3).equals("Street names: partly") && Downloads.namesMark(3, 3).equals("Street names: yes") && Downloads.namesMark(0, 3).equals("Street names: no"),
                "naming: the same names through the folder of packs; the maps screen can say \"" + Downloads.namesMark(true) + "\" / \"" + Downloads.namesMark(false) + "\"");
        packs.close();
    }

    private static void texts() {
        check(RoadText.road("Mill Road", "R 100").equals("Mill Road") && RoadText.road("", "R 100").equals("R 100") && RoadText.road(null, "M 10").equals("M 10")
                        && RoadText.road("", "").isEmpty() && RoadText.road("  Old   Mill\tRoad ", null).equals("Old Mill Road")
                        && RoadText.ref("R 400;R 500;R 600").equals("R 400 / R 500") && RoadText.ref(" M 10 ; ").equals("M 10") && RoadText.ref(null).isEmpty(),
                "road text: the name as OpenStreetMap spells it, else the number (\"R 100\", \"M 10\"; \"R 400 / R 500\" for a road with several)");
        check(RoadText.exit("10", "M 10 West", "Riverton").equals("Exit 10 toward Riverton") && RoadText.exit("10", "", "").equals("Exit 10") && RoadText.exit("", "", "Riverton;Harbor City").equals("toward Riverton")
                        && RoadText.exit("20A;20B", null, null).equals("Exit 20A") && RoadText.exit("", "", "").isEmpty() && RoadText.exit(null, null, null).isEmpty()
                        && RoadText.exit("", "M 10 West;R 400", "Riverton").equals("M 10 West toward Riverton") && RoadText.exit("", "M 10 West", "").equals("M 10 West")
                        && RoadText.exit("10", "R 100", "").equals("Exit 10 toward R 100"),
                "road text: a slip road is \"Exit 10 toward Riverton\", \"Exit 10\", \"M 10 West toward Riverton\", \"M 10 West\" or \"toward Riverton\"");
        check(RoadText.abbreviate("North Marble Boulevard").equals("N Marble Blvd") && RoadText.abbreviate("North Street").equals("North St") && RoadText.abbreviate("Avenue A").equals("Avenue A")
                        && RoadText.abbreviate("West Mill Road").equals("W Mill Rd") && RoadText.abbreviate("Broadway").equals("Broadway") && RoadText.abbreviate("R 100").equals("R 100")
                        && RoadText.abbreviate("Exit 10 toward Mont d'Azur").equals("Exit 10 toward Mont d'Azur") && RoadText.abbreviate("East Cedar Way").equals("E Cedar Way")
                        && RoadText.abbreviate("Southeast Boulevard").equals("Southeast Blvd") && RoadText.abbreviate("toward North Lantern Street").equals("toward N Lantern St")
                        && RoadText.abbreviate("South Street North").equals("South St North") && RoadText.abbreviate("North Court Lane").equals("North Ct Ln") && RoadText.abbreviate("West Lane Road").equals("West Ln Rd")
                        && RoadText.abbreviate("North Lane").equals("North Ln"),
                "road text: the street-sign short form (\"" + RoadText.abbreviate("North Marble Boulevard") + "\"); a name is never shortened to nothing but abbreviations");
        check(Arrays.equals(RoadText.variants("North Marble Boulevard"), new String[] {"North Marble Boulevard", "N Marble Blvd"})
                        && Arrays.equals(RoadText.variants("Exit 10 toward Riverton Valley Road"), new String[] {"Exit 10 toward Riverton Valley Road", "Exit 10 toward Riverton Valley Rd", "Exit 10"})
                        && Arrays.equals(RoadText.variants("R 400 / R 500"), new String[] {"R 400 / R 500", "R 400"}) && Arrays.equals(RoadText.variants("M 10 West toward Riverton"), new String[] {"M 10 West toward Riverton", "M 10 West"}) && Arrays.equals(RoadText.variants("Broadway"), new String[] {"Broadway"})
                        && Arrays.equals(RoadText.variants(null), new String[] {""}),
                "road text: for a picture too narrow, the forms from whole to shortest: the name, its short form, then without the destination or the second number");
        check(RoadText.line("Turn left", "Mill Road").equals("Turn left \u00B7 Mill Road") && RoadText.line("Turn left", "Turn left").equals("Turn left") && RoadText.line("", "Finding route").equals("Finding route")
                        && RoadText.line("Continue", "").equals("Continue") && RoadText.line("Continue", "Quarry Avenue").equals("Continue \u00B7 Quarry Avenue") && RoadText.line(null, null).isEmpty(),
                "road text: the phone's line is \"Turn left \u00B7 Mill Road\"; without a name it is the instruction alone");
        String astral = "B".repeat(RoadText.MAX_CHARS - 2) + "\uD83D\uDE00\uD83D\uDE00", cutAstral = RoadText.road(astral, "");
        check(cutAstral.length() == RoadText.MAX_CHARS - 1 && cutAstral.endsWith("B\u2026"), "road text: the cut never leaves half of a character (an emoji at the limit goes whole)");
        String longName = "A".repeat(200);
        check(RoadText.road(longName, "").length() == RoadText.MAX_CHARS && RoadText.road("Line one\nLine two\u0007", "").equals("Line one Line two"),
                "road text: a name of absurd length is cut, line breaks and control characters become spaces");
        check(Downloads.NAMES_BASE_URL.isEmpty() && Downloads.namesUrl("E35_N45") == null && Downloads.namesUrl("", "E35_N45") == null && Downloads.namesUrl("http://example.org/", "E35_N45") == null
                        && "https://example.org/names/E35_N45.names".equals(Downloads.namesUrl("https://example.org/names/", "E35_N45"))
                        && "https://example.org/names/E35_N45.names".equals(Downloads.namesUrl("https://example.org/names", "E35_N45"))
                        && Downloads.namesPartName("E35_N45").equals("E35_N45.names.part"),
                "names download: switched off while no address is set (no request is made); with one, a tile's pack is <address>/<tile>.names over https only");
        boolean refused;
        try { Downloads.namesUrl("https://example.org/", "../x"); refused = false; } catch (IllegalArgumentException e) { refused = true; }
        check(refused, "names download: a name that is not a tile never becomes an address");
    }
}
