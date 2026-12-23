package dev.hodegos;

import dev.hodegos.nav.NavController;
import dev.hodegos.nav.NavState;
import dev.hodegos.proto.Dash;
import dev.hodegos.proto.DashAnswer;
import dev.hodegos.proto.FileTransfer;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.LinkGate;
import dev.hodegos.proto.Proto;
import dev.hodegos.proto.QueueRetry;
import dev.hodegos.theme.DesignArchive;
import dev.hodegos.theme.DesignStore;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.Json;
import dev.hodegos.theme.PhotoSize;
import dev.hodegos.theme.SamePlace;
import dev.hodegos.theme.ThemePackage;
import dev.hodegos.theme.ThemeSpec;
import dev.hodegos.weather.Weather;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Self-tests for the dash faces: design model and storage, theme packages, design file
 * import validation, uploads against FakeDash, weather mapping / parsing / command bytes, the link gate.
 * No Android and no network: images come from a stub painter, Open-Meteo answers are canned.
 */
final class FaceTests {
    static int failures;

    private static void check(boolean ok, String what) {
        System.out.println((ok ? "  PASS " : "  FAIL ") + what);
        if (!ok) failures++;
    }

    /** Stand-in for the Android renderer: bytes that depend on everything visible in the spec, like real images do. */
    static final class StubPainter implements ThemePackage.Painter {
        int calls;

        private static String look(ThemeSpec s) {
            ThemeSpec c = s.copy();
            c.id = "";
            c.name = "";
            c.style = "";
            return c.toJson();
        }

        @Override public byte[] background(ThemeSpec s) { calls++; return SelfTest.fakeImage("bg|" + look(s), 15000); }

        @Override public byte[] glyph(ThemeSpec s, String set, int index) {
            calls++;
            return SelfTest.fakeImage(set + "|" + index + "|" + look(s), 300 + 97 * index);
        }

        @Override public int[] cell(ThemeSpec s, String set) { return new int[]{21, 28}; }
    }

    static List<ThemeSpec> allBuiltIns() {
        List<ThemeSpec> l = new ArrayList<>();
        for (String k : ThemeSpec.KINDS) l.addAll(Designs.builtIn(k));
        return l;
    }

    private static boolean throwsJson(String json) {
        try { ThemeSpec.fromJson(json); return false; } catch (Json.Error e) { return true; }
    }

    private static byte[] zip(Object... nameThenBytes) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(o)) {
            for (int i = 0; i < nameThenBytes.length; i += 2) {
                z.putNextEntry(new ZipEntry((String) nameThenBytes[i]));
                z.write((byte[]) nameThenBytes[i + 1]);
                z.closeEntry();
            }
        }
        return o.toByteArray();
    }

    private static String importError(byte[] file) {
        try { DesignArchive.read(new ByteArrayInputStream(file)); return null; }
        catch (IOException e) { return String.valueOf(e); }
    }

    private static void rmTree(File f) {
        File[] fs = f.listFiles();
        if (fs != null) for (File c : fs) rmTree(c);
        f.delete();
    }

    static void designs() throws Exception {
        // ---- JSON
        Object rt = Json.parse("{\"a\":[1,2.5,\"x\\n\\u00e9\",true,null],\"b\":{\"c\":-3}}");
        check(Json.write(rt).equals("{\"a\":[1,2.5,\"x\\n\u00e9\",true,null],\"b\":{\"c\":-3}}"), "JSON read/write round trip keeps key order and types");
        boolean deep = false, trailing = false;
        try { Json.parse("[".repeat(200) + "]".repeat(200)); } catch (Json.Error e) { deep = true; }
        try { Json.parse("{} x"); } catch (Json.Error e) { trailing = true; }
        check(deep && trailing, "JSON reader refuses deep nesting and trailing text");

        // ---- spec model
        List<ThemeSpec> all = allBuiltIns();
        int clocks = Designs.builtIn(ThemeSpec.CLOCK).size(), speedos = Designs.builtIn(ThemeSpec.SPEEDOMETER).size(), weathers = Designs.builtIn(ThemeSpec.WEATHER).size();
        check(clocks >= 4 && speedos >= 3 && weathers >= 3, "built-in designs: " + clocks + " clocks, " + speedos + " speedometers, " + weathers + " weather faces");
        boolean same = true;
        for (ThemeSpec s : all) same &= ThemeSpec.fromJson(s.toJson()).toJson().equals(s.toJson());
        for (String k : ThemeSpec.KINDS) { ThemeSpec b = Designs.blank(k); same &= ThemeSpec.fromJson(b.toJson()).toJson().equals(b.toJson()); }
        check(same, "every built-in and blank design survives JSON save/load unchanged");
        ThemeSpec wild = Designs.make(ThemeSpec.CLOCK, "midnight", 0x00123456);
        wild.el(ThemeSpec.DATE).x = 99999; wild.el(ThemeSpec.DATE).y = -5000; wild.el(ThemeSpec.DATE).size = 900;
        wild.digitSize = 4000; wild.font = "comic"; wild.dim = 500; wild.barType = 77; wild.photo = "../../secret.jpg"; wild.bgMode = ThemeSpec.BG_PHOTO;
        wild.name = "x".repeat(300) + "\u0007";
        wild.normalize();
        ThemeSpec.Elem de = wild.el(ThemeSpec.DATE);
        double far = Math.hypot(de.x - 240, de.y - 240);
        check(far <= 206 && de.size == 44 && wild.digitSize == ThemeSpec.DIGIT_MAX && wild.font.equals("sans") && wild.dim == 90 && wild.barType == 6
                        && wild.photo.isEmpty() && wild.bgMode.equals(ThemeSpec.BG_SOLID) && wild.name.length() == 40 && (wild.accent >>> 24) == 0xFF,
                "normalize(): element pulled inside the round screen (" + (int) far + " px from centre), sizes/font/dim clamped, bad photo name dropped, name cut");
        check(throwsJson("{\"kind\":\"clock\"}") && throwsJson("{\"hodegosDesign\":1,\"kind\":\"radar\"}") && throwsJson("{\"hodegosDesign\":99,\"kind\":\"clock\"}") && throwsJson("[1]"),
                "not a design / unknown kind / newer version / not an object are refused");
        ThemeSpec hostile = ThemeSpec.fromJson("{\"hodegosDesign\":1,\"kind\":\"weather\",\"name\":7,\"background\":{\"mode\":\"photo\",\"photo\":\"/etc/passwd\",\"dim\":\"x\"},"
                + "\"digits\":[1,2],\"elements\":{\"temp\":{\"x\":1e99,\"y\":null,\"size\":-4,\"show\":\"yes\"},\"date\":{\"show\":true}}}");
        check(hostile.photo.isEmpty() && !hostile.hasPhoto() && hostile.el(ThemeSpec.TEMP).size == 28 && !hostile.elems.containsKey(ThemeSpec.DATE)
                && Math.hypot(hostile.el(ThemeSpec.TEMP).x - 240, hostile.el(ThemeSpec.TEMP).y - 240) <= 206, "wrong types and out-of-range values in a design file fall back to safe values");

        // ---- storage
        File dir = Files.createTempDirectory("hodegos-designs").toFile();
        try {
            DesignStore store = new DesignStore(dir);
            ThemeSpec mine = Designs.make(ThemeSpec.SPEEDOMETER, "neon", Designs.ACCENTS[4]);
            mine.name = "Night ride";
            mine.el(ThemeSpec.ODOMETER).y = 360;
            byte[] jpg = SelfTest.fakeImage("photo", 70_000);
            jpg[0] = (byte) 0xFF; jpg[1] = (byte) 0xD8;
            mine.photo = store.addPhoto(jpg);
            mine.bgMode = ThemeSpec.BG_PHOTO;
            ThemeSpec saved = store.save(mine);
            ThemeSpec back = store.load(saved.id);
            check(saved.id.startsWith("u") && back != null && back.toJson().equals(saved.toJson()) && back.name.equals("Night ride")
                    && back.el(ThemeSpec.ODOMETER).y == 360 && back.hasPhoto() && java.util.Arrays.equals(store.readPhoto(back.photo), jpg),
                    "design save/load round trip (id " + (saved.id.length() > 3 ? "assigned" : "?") + ", elements, photo by MD5 name)");
            back.accent = Designs.ACCENTS[2];
            ThemeSpec again = store.save(back);
            ThemeSpec dup = store.duplicate(again);
            store.save(Designs.make(ThemeSpec.CLOCK, "dusk", Designs.ACCENTS[0]));
            check(again.id.equals(saved.id) && !dup.id.equals(saved.id) && dup.name.equals("Night ride copy")
                    && store.list(ThemeSpec.SPEEDOMETER).size() == 2 && store.list(ThemeSpec.CLOCK).size() == 1 && store.list(null).size() == 3,
                    "saving again keeps the id, duplicate makes a new one, list filters by kind");
            store.delete(saved.id);
            store.delete(dup.id);
            store.collectPhotos(null);
            boolean badId = false;
            try { store.delete("../x"); } catch (IllegalArgumentException e) { badId = true; }
            check(store.load(saved.id) == null && store.readPhoto(back.photo) == null && badId && store.photoFile("../../x.jpg") == null,
                    "delete removes the design, unused photos are collected, path-like ids and photo names are refused");

            // a phone that ran out of space left half a photo under the final name
            File half = store.photoFile(Hex.of(Hex.md5(jpg)) + ".jpg");
            Files.write(half.toPath(), java.util.Arrays.copyOf(jpg, 20_000));
            String mended = store.addPhoto(jpg);
            check(java.util.Arrays.equals(store.readPhoto(mended), jpg) && half.getParentFile().list().length == 1,
                    "a photo that was cut short is written again, not taken as complete, and nothing else is left in the folder");

            // ---- design files (export / import)
            ThemeSpec ex = Designs.make(ThemeSpec.WEATHER, "dusk", Designs.ACCENTS[5]);
            ex.name = "Evening";
            ex.id = "u123abc";
            ex.photo = store.addPhoto(jpg);
            ex.bgMode = ThemeSpec.BG_PHOTO;
            byte[] file = DesignArchive.write(ex, jpg);
            DesignArchive.Imported im = DesignArchive.read(new ByteArrayInputStream(file));
            im.spec.photo = store.addPhoto(im.photo);
            ThemeSpec ex2 = ex.copy();
            ex2.id = "";
            check(im.photo != null && java.util.Arrays.equals(im.photo, jpg) && im.spec.id.isEmpty() && im.spec.normalize().toJson().equals(ex2.toJson()),
                    "design file export -> import gives the same design and photo, without the sender's id (" + file.length + " B)");
            byte[] plain = DesignArchive.write(Designs.make(ThemeSpec.CLOCK, "neon", Designs.ACCENTS[1]), null);
            DesignArchive.Imported ip = DesignArchive.read(new ByteArrayInputStream(plain));
            check(ip.photo == null && ip.spec.kind.equals(ThemeSpec.CLOCK) && ip.spec.style.equals("neon"), "design file without a photo");
            byte[] dj = ex.toJson().getBytes(StandardCharsets.UTF_8);
            String[] bad = {
                    importError("hello".getBytes()),
                    importError(zip("photo.jpg", jpg)),
                    importError(zip("design.json", dj, "../evil.sh", new byte[]{1})),
                    importError(zip("design.json", dj, "sub/photo.jpg", jpg)),
                    importError(zip("design.json", dj, "photo.jpg", jpg, "extra.txt", new byte[]{1})),
                    importError(zip("design.json", new byte[DesignArchive.MAX_DESIGN + 1])),
                    importError(zip("design.json", dj, "photo.jpg", new byte[DesignArchive.MAX_PHOTO + 1])),
                    importError(zip("design.json", dj, "photo.jpg", "not a jpeg".getBytes())),
                    importError(zip("design.json", "{\"hodegosDesign\":1,\"kind\":\"radar\"}".getBytes())),
                    importError(zip("design.json", "{broken".getBytes())),
                    importError(new byte[DesignArchive.MAX_ARCHIVE + 1]),
                    importError(zip("DESIGN.JSON", dj)),
                    importError(java.util.Arrays.copyOf(file, file.length / 2))};
            int refused = 0;
            for (String b : bad) if (b != null) refused++;
            check(refused == bad.length, "import refuses: not a zip, no design, path traversal, sub-folder, extra entry, oversize design (zip bomb), oversize photo, "
                    + "non-JPEG photo, unknown kind, broken JSON, oversize file, wrong entry name, truncated file (" + refused + "/" + bad.length + ")");
            DesignArchive.Imported sneaky = DesignArchive.read(new ByteArrayInputStream(zip("design.json",
                    "{\"hodegosDesign\":1,\"kind\":\"clock\",\"id\":\"../../x\",\"background\":{\"mode\":\"photo\",\"photo\":\"../../../data/x.jpg\"}}".getBytes())));
            check(sneaky.spec.id.isEmpty() && sneaky.spec.photo.isEmpty() && !sneaky.spec.bgMode.equals(ThemeSpec.BG_PHOTO) && sneaky.photo == null,
                    "a design file cannot name files on this phone (id and photo path ignored)");
            // what the user reads about a file that broke on the way: plain words, not the reader's own
            List<String> odd2 = new ArrayList<>();
            for (int cut : new int[]{file.length / 2, file.length / 4, 60})
                if (!"java.io.IOException: the design file is damaged".equals(importError(java.util.Arrays.copyOf(file, cut)))) odd2.add(cut + ": " + importError(java.util.Arrays.copyOf(file, cut)));
            for (String s : new String[]{"{broken", "", "{\"hodegosDesign\":1", "[1]"})
                if (!"java.io.IOException: the design file is damaged".equals(importError(zip("design.json", s.getBytes())))) odd2.add(s + ": " + importError(zip("design.json", s.getBytes())));
            String newer = importError(zip("design.json", "{\"hodegosDesign\":99,\"kind\":\"clock\"}".getBytes()));
            check(odd2.isEmpty() && newer != null && newer.contains("made by a newer version of Hodegos"), "a cut-off or unreadable design file is called damaged, one of a newer version says so " + odd2);

            // a phone that is full: words without a path, and nothing half-written stays
            ThemeSpec stuck = store.save(Designs.make(ThemeSpec.CLOCK, "neon", Designs.ACCENTS[0]));
            File inWay = new File(dir, stuck.id + ".json");
            inWay.delete();
            Files.createDirectories(new File(inWay, "x").toPath());        // the finished file cannot take its place
            String full = null;
            try { store.save(stuck); } catch (IOException e) { full = e.getMessage(); }
            rmTree(inWay);
            check("the phone may be out of space".equals(full) && !java.util.Arrays.asList(dir.list()).contains(stuck.id + ".json.tmp") && dir.list((d, n) -> n.endsWith(".tmp")).length == 0,
                    "a design that cannot be written: plain words (" + full + "), no half-written file left");
            ThemeSpec smile = Designs.blank(ThemeSpec.CLOCK);
            smile.name = "x".repeat(32) + "\uD83D\uDEF5 ride";
            String copied = store.duplicate(smile).name;
            check(copied.equals("x".repeat(32) + " copy") && store.list(ThemeSpec.CLOCK).stream().anyMatch(s -> s.name.equals(copied)), "the copy of a long name never ends in half an emoji: " + copied);

            String keepUnit = ThemeSpec.defaultUnit;
            ThemeSpec km = Designs.make(ThemeSpec.SPEEDOMETER, "dusk", Designs.ACCENTS[0]), odd = km.copy();
            km.unit = "km/h";
            odd.unit = "knots";
            byte[] kmFile = DesignArchive.write(km, null), oddFile = DesignArchive.write(odd, null);
            ThemeSpec.defaultUnit = "mph";
            String gotMph = DesignArchive.read(new ByteArrayInputStream(kmFile)).spec.unit, gotOdd = DesignArchive.read(new ByteArrayInputStream(oddFile)).spec.unit;
            km.unit = "mph";
            byte[] mphFile = DesignArchive.write(km, null);
            ThemeSpec.defaultUnit = "km/h";
            String gotKm = DesignArchive.read(new ByteArrayInputStream(mphFile)).spec.unit;
            ThemeSpec.defaultUnit = keepUnit;
            check(gotMph.equals("mph") && gotKm.equals("km/h") && gotOdd.equals("knots"),
                    "an imported speedometer is labelled with this dash's unit, not the sender's: " + gotMph + ", " + gotKm + "; any other label stays: " + gotOdd);
            String manifest = new String(Files.readAllBytes(new File("app/AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
            check(manifest.contains("<data android:mimeType=\"" + DesignArchive.MIME + "\" />"),
                    "a design is shared with a file type the app itself opens when the address does not show the file name (" + DesignArchive.MIME + ")");
            String app = "dev.hodegos.";
            check(Designs.importMayOpen(List.of()) && Designs.importMayOpen(List.of(app + "DashScreensActivity")) && Designs.importMayOpen(List.of(app + "HomeActivity"))
                            && Designs.importMayOpen(List.of(app + "ImportActivity", app + "SettingsActivity"))
                            && !Designs.importMayOpen(List.of(app + "ThemeEditorActivity")) && !Designs.importMayOpen(List.of(app + "ImportActivity", app + "PhotoCropActivity"))
                            && !Designs.importMayOpen(List.of("com.example.picker.PickActivity")),
                    "a design opened from a file does not close a design being edited: Dash screens opens only when no editor, photo or picker is on top");
            check(DesignArchive.fileName(ex).equals("Evening-weather.hodegos") && DesignArchive.fileName(new ThemeSpec(ThemeSpec.CLOCK)).equals("design-clock.hodegos")
                    && !DesignArchive.fileName(ThemeSpec.fromJson("{\"hodegosDesign\":1,\"kind\":\"clock\",\"name\":\"../a/b\"}")).contains("/"), "share file names are plain");
        } finally {
            rmTree(dir);
        }

        // ---- a screen built anew: where a screen reader goes on
        List<String> was = List.of("Back", "Date", "Size", "24", "Weekday", "Size", "Glow");
        check(SamePlace.find(was, 5, was) == 5 && SamePlace.find(was, 5, List.of("Back", "Date", "Size", "24", "More", "Weekday", "Size", "Glow")) == 6,
                "the same control again, also when others came in before it and another has the same name");
        check(SamePlace.find(was, 5, List.of("Back", "Date", "Weekday", "Size", "Glow")) == 3, "with fewer controls of that name: the last of them");
        check(SamePlace.find(List.of("A", "Color, red", "Remove", "B"), 1, List.of("A", "Color, blue", "Remove", "B")) == 1
                && SamePlace.find(List.of("A", "Photo", "Remove", "B"), 2, List.of("A", "Photo", "B")) == 2 && SamePlace.find(List.of("A", "Remove"), 1, List.of("A")) == 0,
                "a control that is gone or has another name: what stands in its place now");
        check(SamePlace.find(was, -1, was) == -1 && SamePlace.find(was, 3, List.of()) == -1 && SamePlace.find(List.of("X"), 0, List.of("A", "B")) == 0, "nothing to go to, and a wholly new screen");

        // ---- packages
        StubPainter painter = new StubPainter();
        Set<String> ids = new HashSet<>();
        String problems = "";
        int built = 0;
        for (ThemeSpec s : all) {
            for (int accent : new int[]{Designs.ACCENTS[0], Designs.ACCENTS[4]}) {
                ThemeSpec v = Designs.make(s.kind, s.style, accent);
                ThemePackage p = ThemePackage.build(v, painter);
                built++;
                ids.add(p.contentIdHex());
                String pr = p.problem();
                if (pr != null) problems += v.id + ": " + pr + "; ";
                if (!Hex.of(Hex.md5(p.cfg)).equals(p.contentIdHex()) || !p.cfgName.equals(p.contentIdHex() + ".cfg")) problems += v.id + ": contentId != MD5(cfg); ";
                if (p.location != v.location()) problems += v.id + ": location; ";
            }
        }
        check(problems.isEmpty(), built + " packages: cfg is valid JSON, contentId = MD5(cfg), every referenced file listed and uploaded once, files named by MD5, cfg last " + problems);
        check(ids.size() == built, "distinct designs and accents give distinct contentIds: " + ids.size() + "/" + built);

        ThemePackage clock = ThemePackage.build(Designs.make(ThemeSpec.CLOCK, "midnight", Designs.ACCENTS[0]), painter);
        ThemePackage speedo = ThemePackage.build(Designs.make(ThemeSpec.SPEEDOMETER, "midnight", Designs.ACCENTS[0]), painter);
        ThemePackage weather = ThemePackage.build(Designs.make(ThemeSpec.WEATHER, "midnight", Designs.ACCENTS[0]), painter);
        check(clock.files.size() == 42 && speedo.files.size() == 22 && weather.files.size() == 31 && clock.location == Proto.LOC_CLOCK
                        && speedo.location == Proto.LOC_SPEEDOMETER && weather.location == Proto.LOC_WEATHER,
                "file counts: clock " + clock.files.size() + " (42), speedometer " + speedo.files.size() + " (22), weather " + weather.files.size() + " (31)");
        ThemeSpec base = Designs.make(ThemeSpec.SPEEDOMETER, "dusk", Designs.ACCENTS[0]);
        String id0 = ThemePackage.build(base, painter).contentIdHex();
        ThemeSpec e1 = base.copy(); Designs.setAccent(e1, Designs.ACCENTS[3]);
        ThemeSpec e2 = base.copy(); e2.el(ThemeSpec.ODOMETER).y += 4;
        ThemeSpec e3 = base.copy(); e3.el(ThemeSpec.BAR).show = false;
        ThemeSpec e4 = base.copy(); e4.barType = 2;
        ThemeSpec e5 = base.copy(); e5.digitSize += 6;
        ThemeSpec e6 = base.copy(); e6.name = "Renamed"; e6.id = "u1";
        Set<String> edits = new HashSet<>();
        for (ThemeSpec e : new ThemeSpec[]{base, e1, e2, e3, e4, e5}) edits.add(ThemePackage.build(e, painter).contentIdHex());
        check(edits.size() == 6 && ThemePackage.build(base.copy(), painter).contentIdHex().equals(id0) && ThemePackage.build(e6, painter).contentIdHex().equals(id0),
                "every edit (accent, position, hide element, bar style, digit size) gives a new contentId; the same design again, or only renamed, gives the same one");
        List<Object> pos = ThemePackage.odometerPositions(new ThemeSpec.Elem(true, 240, 350, 28), new int[]{21, 28});
        check(Json.write(pos).startsWith("[{\"x\":177,\"y\":336},{\"x\":198,\"y\":336},{\"x\":219,\"y\":336},{\"x\":240,\"y\":336},{\"x\":261,\"y\":336},") && pos.size() == 6,
                "odometer positions for 21x28 digits centred at 240,350 are 177..261, y 336");
        ThemeSpec an = Designs.make(ThemeSpec.CLOCK, "analog", Designs.ACCENTS[0]);
        String anCfg = new String(ThemePackage.build(an, painter).cfg, StandardCharsets.UTF_8);
        check(anCfg.contains("\"name\":\"WatchHandWidget\",\"hourColor\":\"#f4f1ea\"") && anCfg.contains("\"watchHandType\":1") && !anCfg.contains("ClockDigitWidget"),
                "analog clock uses WatchHandWidget with colours and type, no digit images");
        ThemeSpec wf = Designs.make(ThemeSpec.WEATHER, "midnight", Designs.ACCENTS[0]);
        wf.el(ThemeSpec.FORECAST).show = true; wf.el(ThemeSpec.PLACE).show = true; wf.el(ThemeSpec.CONDITION).show = false;
        ThemePackage wfp = ThemePackage.build(wf, painter);
        String wfc = new String(wfp.cfg, StandardCharsets.UTF_8);
        check(wfp.problem() == null && wfc.contains("{\"name\":\"LocationWidget\",\"centerX\":240,\"centerY\":420,\"textColor\":\"#FFB4BFD0\"}")
                        && wfc.contains("{\"name\":\"ForecastWidget\",\"centerX\":240,\"centerY\":380,\"type\":\"bottom\",\"weatherIconColor\":\"#b4bfd0\",\"weatherIconType\":1}")
                        && !wfc.contains("ConditionTextWidget"), "weather options: place and forecast widgets added, hidden condition text left out");

        // ---- upload against the fake dash
        List<String> log = new ArrayList<>();
        Object[] o = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) o[0];
        Dash dash = (Dash) o[1];
        dash.ridingPollMs = 1_000_000;
        FileTransfer ft = new FileTransfer(dash);
        FileTransfer.Result r1 = ft.uploadPackage(clock.location, clock.contentId, clock.files, null);
        check("OK".equals(r1.status) && fd.filesOk == 42 && fd.filesBad == 0 && fd.themes.contains(Proto.LOC_CLOCK + "/" + clock.contentIdHex()),
                "built-in clock uploaded to the fake dash: " + r1 + " (size, CRC32, MD5 of every file verified there)");
        FileTransfer.Result r2 = ft.uploadPackage(clock.location, clock.contentId, clock.files, null);
        ThemePackage clock2 = ThemePackage.build(Designs.make(ThemeSpec.CLOCK, "midnight", Designs.ACCENTS[2]), painter);
        FileTransfer.Result r3 = ft.uploadPackage(clock2.location, clock2.contentId, clock2.files, null);
        check("EXIST".equals(r2.status) && "OK".equals(r3.status), "the same design again -> EXIST, another accent -> " + r3.status);
        FileTransfer.Result r4 = ft.uploadPackage(weather.location, weather.contentId, weather.files, null);
        FileTransfer.Result r5 = ft.uploadPackage(speedo.location, speedo.contentId, speedo.files, null);
        check("OK".equals(r4.status) && "OK".equals(r5.status) && fd.filesBad == 0, "built-in weather face and speedometer uploaded: " + r4.status + ", " + r5.status);
        byte[] photo = SelfTest.fakeImage("gallery", 84_000);
        FileTransfer.XFile pf = FileTransfer.XFile.photo(photo, 0);
        byte[] galleryId = FileTransfer.galleryId(List.of(pf));
        check(pf.data.length == photo.length + 1 && pf.data[photo.length] == 0 && pf.path.equals(Hex.of(Hex.md5(pf.data)) + ".jpg")
                        && FileTransfer.XFile.photo(photo, 5).data[photo.length] == 5 && !java.util.Arrays.equals(FileTransfer.XFile.photo(photo, 5).ident, pf.ident)
                        && java.util.Arrays.equals(galleryId, Hex.md5(pf.path.getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
                        && !java.util.Arrays.equals(FileTransfer.galleryId(List.of(pf, FileTransfer.XFile.photo(photo, 1))), galleryId),
                "gallery photo file: the picture plus one byte for its slot, named by the MD5 of both; the task is named by the MD5 of the file names");
        int before = fd.filesOk;
        FileTransfer.Result r6 = ft.uploadPackage(Proto.LOC_GALLERY, galleryId, List.of(pf), null);
        check("OK".equals(r6.status) && fd.filesOk == before + 1 && fd.themes.contains(Proto.LOC_GALLERY + "/" + Hex.of(galleryId)), "gallery photo (84 KB JPEG stand-in) uploaded: " + r6);
        check("OK".equals(ft.remove(Proto.LOC_GALLERY)) && fd.themes.stream().noneMatch(k -> k.startsWith(Proto.LOC_GALLERY + "/")), "gallery photo removed");

        // the same over a bad link: frames, acknowledgements and answers get lost or arrive twice
        List<String> badLog = new ArrayList<>();
        Object[] bad = SelfTest.fakeDash(badLog, true);
        FakeDash bfd = (FakeDash) bad[0];
        Dash bdash = (Dash) bad[1];
        bdash.ridingPollMs = 1_000_000;
        FileTransfer.Result b1 = new FileTransfer(bdash).uploadPackage(speedo.location, speedo.contentId, speedo.files, null);
        check("OK".equals(b1.status) && bfd.filesOk == speedo.files.size() && bfd.filesBad == 0 && bdash.link.resends > 0 && bdash.link.duplicates > 0
                        && bdash.link.failures == 0 && bfd.problems.isEmpty() && badLog.stream().noneMatch(s -> s.startsWith("closed: ")),
                "speedometer uploaded over a link that loses and repeats frames: " + b1 + ", " + bdash.link.resends + " resends, " + bdash.link.duplicates + " duplicates, every file whole " + bfd.problems);
        bdash.close();
        bfd.stop();

        // weather data on the same link: a notify-style send (the dash acks at link level only)
        Weather.Report rep = new Weather.Report();
        rep.place = "Testville"; rep.tempC = 0; rep.cond = Weather.MOSTLY_CLOUDY; rep.slots = 3;
        rep.fcTempC[0] = 1; rep.fcTempC[1] = 1.2; rep.fcTempC[2] = 1.7;
        rep.fcCond[0] = Weather.SNOW; rep.fcCond[1] = Weather.CLOUDY; rep.fcCond[2] = Weather.CLOUDY;
        byte[] cmd = Weather.command(rep, false);
        dash.send(cmd);
        boolean got = SelfTest.waitFor(3000, () -> fd.lastWeather != null);
        String want = "09" + Hex.of("Testville".getBytes()) + "00".repeat(23) + "ff00" + "2000" + "0500" + "2200" + "0800" + "2200" + "0200" + "2300" + "0200";
        check(got && Hex.of(fd.lastWeather).equals(want) && fd.lastWeather.length == 51,
                "WEATHER_UPDATE bytes: 51 B, place str8pad(32), no AQI, 32\u00B0F cond 5, forecast 34/8 34/2 35/2");
        check(fd.problems.isEmpty() && log.stream().noneMatch(s -> s.startsWith("closed: ")), "fake dash saw no protocol problems " + fd.problems);
        dash.close();
        fd.stop();
    }

    static void weather() throws Exception {
        int[][] map = {{0, 0}, {1, 1}, {2, 5}, {3, 2}, {45, 7}, {48, 7}, {51, 3}, {53, 3}, {55, 3}, {56, 3}, {57, 3}, {61, 3}, {63, 4}, {65, 4}, {66, 4}, {67, 4},
                {71, 8}, {73, 8}, {75, 8}, {77, 8}, {80, 3}, {81, 4}, {82, 4}, {85, 8}, {86, 8}, {95, 6}, {96, 6}, {99, 6}, {42, 2}, {-1, 2}};
        String wrong = "";
        Set<Integer> seen = new HashSet<>();
        for (int[] m : map) { int c = Weather.fromWmo(m[0]); seen.add(c); if (c != m[1]) wrong += m[0] + "->" + c + " "; }
        check(wrong.isEmpty() && seen.size() == 9 && Weather.NAMES.length == 9, "all 28 WMO weather codes map to the dash's 9 condition codes (0..8), every code is reachable, unknown -> cloudy " + wrong);

        String canned = "{\"latitude\":40.25,\"longitude\":-90.75,\"generationtime_ms\":0.05,\"utc_offset_seconds\":-21600,\"timezone\":\"America/Chicago\","
                + "\"timezone_abbreviation\":\"CST\",\"elevation\":182.0,\"current_units\":{\"time\":\"iso8601\",\"interval\":\"seconds\",\"temperature_2m\":\"\u00B0C\",\"weather_code\":\"wmo code\"},"
                + "\"current\":{\"time\":\"2030-01-15T10:30\",\"interval\":900,\"temperature_2m\":-0.2,\"weather_code\":2},"
                + "\"hourly_units\":{\"time\":\"iso8601\",\"temperature_2m\":\"\u00B0C\",\"weather_code\":\"wmo code\"},"
                + "\"hourly\":{\"time\":[\"2030-01-15T10:00\",\"2030-01-15T11:00\",\"2030-01-15T12:00\",\"2030-01-15T13:00\",\"2030-01-15T14:00\",\"2030-01-15T15:00\"],"
                + "\"temperature_2m\":[-0.6,1.1,1.3,1.9,2.4,2.0],\"weather_code\":[3,71,3,3,61,95]}}";
        Weather.Report r = Weather.parseForecast(canned);
        check(r.tempC == -0.2 && r.cond == Weather.MOSTLY_CLOUDY && r.slots == 3 && r.time.equals("2030-01-15T10:30")
                        && r.fcTempC[0] == 1.1 && r.fcCond[0] == Weather.SNOW && r.fcTempC[1] == 1.3 && r.fcCond[1] == Weather.CLOUDY && r.fcTempC[2] == 1.9 && r.fcCond[2] == Weather.CLOUDY,
                "Open-Meteo forecast answer parsed: now -0.2\u00B0C mostly cloudy, next three hours 11:00 12:00 13:00 (the 10:00 slot before 'now' is skipped)");
        r.place = "Springfield";
        byte[] f = Weather.command(r, false), c = Weather.command(r, true);
        check(Hex.of(f).endsWith("ff00" + "2000" + "0500" + "2200" + "0800" + "2200" + "0200" + "2300" + "0200")
                        && Hex.of(c).endsWith("ff00" + "0000" + "0500" + "0100" + "0800" + "0100" + "0200" + "0200" + "0200") && f.length == 61,
                "command from that report: 32/34/34/35 \u00B0F on the wire (default), 0/1/1/2 with the send-Celsius switch");
        Weather.Report cold = Weather.parseForecast("{\"current\":{\"time\":\"2030-02-05T03:15\",\"temperature_2m\":-25.4,\"weather_code\":75},\"hourly\":{\"time\":[\"2030-02-05T04:00\"],\"temperature_2m\":[-26],\"weather_code\":[77]}}");
        byte[] cc = Weather.command(cold, false);
        check(cold.slots == 1 && Weather.toF(-25.4) == -14 && Hex.of(cc).endsWith("ff00" + "f2ff" + "0800" + "f1ff" + "0800" + "ff00ff00" + "ff00ff00"),
                "negative temperatures are i16, missing forecast slots are sent as none (0xFF)");
        String[] broken = {"", "nonsense", "{}", "{\"error\":true,\"reason\":\"Latitude must be in range of -90 to 90\"}", "{\"current\":{\"temperature_2m\":\"warm\",\"weather_code\":1}}",
                "{\"current\":{\"temperature_2m\":900,\"weather_code\":1}}"};
        int refused = 0;
        for (String b : broken) { try { Weather.parseForecast(b); } catch (IOException e) { refused++; } }
        check(refused == broken.length, "unusable forecast answers are refused with a message (" + refused + "/" + broken.length + ")");

        List<Weather.Place> ps = Weather.parseGeocode("{\"results\":[{\"id\":1234567,\"name\":\"Springfield\",\"latitude\":39.5,\"longitude\":-89.5,\"elevation\":182.0,"
                + "\"country_code\":\"US\",\"admin1\":\"Illinois\",\"country\":\"United States\"},{\"name\":\"Springfield Township\",\"latitude\":40.0,\"longitude\":-90.0,\"country\":\"United States\"},"
                + "{\"name\":\"Nowhere\",\"latitude\":\"x\"}],\"generationtime_ms\":0.6}");
        check(ps.size() == 2 && ps.get(0).label().equals("Springfield, Illinois, United States") && ps.get(0).lat == 39.5 && ps.get(1).label().equals("Springfield Township, United States")
                && Weather.parseGeocode("{\"generationtime_ms\":0.3}").isEmpty(), "place search answer parsed (2 usable places, none found -> empty list)");
        check(Weather.retryDelayMs(1) == 60_000 && Weather.retryDelayMs(2) == 3 * 60_000 && Weather.retryDelayMs(3) == 10 * 60_000 && Weather.retryDelayMs(4) == -1 && Weather.retryDelayMs(0) == -1,
                "weather service not reached: tried again after 1, 3 and 10 minutes, then at the next regular update");
        IOException limit = Weather.httpError(429, "{\"error\":true,\"reason\":\"Too many requests. Try again in one minute.\"}");
        check(limit instanceof Weather.Busy && limit.getMessage().equals("the weather service refused: Too many requests. Try again in one minute")
                        && Weather.httpError(503, "<html>") instanceof Weather.Busy && Weather.httpError(502, null) instanceof Weather.Busy
                        && !(Weather.httpError(400, "{\"error\":true,\"reason\":\"No such value\"}") instanceof Weather.Busy)
                        && !(Weather.httpError(404, "") instanceof Weather.Busy) && Weather.httpError(404, "").getMessage().equals("the weather service answered 404"),
                "a weather service that is busy (429, 5xx) is asked again soon, other refusals are not");
        String advice = "Springfield, 32\u00B0F, clear\nFor where the phone was earlier. " + Weather.OPEN_TO_UPDATE;
        check(Weather.updateOnOpen(false, advice, "39.5,-89.5", "40.0,-90.0", true, false) && Weather.updateOnOpen(false, advice, "", "39.5,-89.5", true, false)
                        && Weather.updateOnOpen(false, "Springfield, 32\u00B0F, clear", "39.5,-89.5", "40.0,-90.0", true, true) && Weather.updateOnOpen(true, "", "", "39.5,-89.5", false, false),
                "opening the app updates the weather after a failure, when its status said to open the app, and when the dash shows another place");
        check(!Weather.updateOnOpen(false, advice, "39.5,-89.5", "39.5,-89.5", false, true) && !Weather.updateOnOpen(false, "Springfield", "39.5,-89.5", "39.5,-89.5", true, true)
                        && !Weather.updateOnOpen(false, "Springfield", "39.5,-89.5", "40.0,-90.0", true, false) && !Weather.updateOnOpen(false, "", "", "40.0,-90.0", true, true),
                "... and not with nothing newer known, for the same place, or for another place with no dash to show it");
        check(Weather.alarmInMs(true, true, -1) == 30 * 60_000 && Weather.alarmInMs(true, true, 60_000) == 60_000
                        && Weather.alarmInMs(false, true, 60_000) == -1 && Weather.alarmInMs(true, false, -1) == -1,
                "weather: an alarm stands behind the next update or the next try, only with the dash connected and the weather on");
        check(Weather.waitForFix(0, 1000) && !Weather.waitForFix(1000, 1000) && !Weather.waitForFix(1000, 300_999) && Weather.waitForFix(1000, 301_000),
                "a phone that gave no position is not waited for again at every screen, only five minutes later");
        check(!Weather.noPlace(true, true, true).contains("Switch Location on") && Weather.noPlace(true, false, true).contains("Switch Location on")
                        && Weather.noPlace(true, false, false).contains("Switch Location on") && Weather.noPlace(true, true, false).contains("Open Hodegos once")
                        && Weather.noPlace(false, true, true).contains("not allowed"),
                "weather with no place: \"Switch Location on\" only when it is off");
        String once = Weather.noPlace(true, true, false);
        check(Weather.noPlace(true, true, true).equals(Weather.noPlaceOnOpen(once, true, true)) && Weather.noPlace(true, false, true).equals(Weather.noPlaceOnOpen(once, true, false))
                        && Weather.noPlace(false, true, true).equals(Weather.noPlaceOnOpen(once, false, true))
                        && Weather.noPlace(true, true, true).equals(Weather.noPlaceOnOpen(Weather.noPlace(true, false, true), true, true)),
                "\"Open Hodegos once\" goes when Hodegos is open and there is still no place: it then says what is wrong");
        check(Weather.noPlaceOnOpen("", true, true) == null && Weather.noPlaceOnOpen("Could not reach the weather service. Check your internet.", true, true) == null
                        && Weather.noPlaceOnOpen(Weather.noPlace(true, true, true), true, true) == null,
                "... and no other failure is replaced, nor the same text written again");
        String url = Weather.forecastUrl(40.251234, -90.754321);
        check(url.equals("https://api.open-meteo.com/v1/forecast?latitude=40.25&longitude=-90.75&current=temperature_2m,weather_code&hourly=temperature_2m,weather_code&forecast_hours=6&timezone=auto")
                && Weather.geocodeUrl(" S\u00E3o Paulo ").endsWith("&name=S%C3%A3o+Paulo"), "requests: coordinates rounded to 2 decimals (about 1 km), place names URL-encoded");
        String longPlace = Weather.placeForDash("Llanfairpwllgwyngyllgogerychwyrndrobwllllantysiliogogogoch");
        String multi = Weather.placeForDash("\u6771\u4EAC\u90FD\u65B0\u5BBF\u533A\u897F\u65B0\u5BBF\u4E8C\u4E01\u76EE\u516B\u756A");
        String accented = Weather.placeForDash("S\u00E3o Jos\u00E9 do Rio Preto, S\u00E3o Paulo, Brasil");
        check(longPlace.getBytes(StandardCharsets.UTF_8).length == 31 && multi.isEmpty() && accented.equals("Sao Jose do Rio Preto, Sao Paul")
                && Weather.show(-0.2, true).equals("32\u00B0F") && Weather.show(-0.2, false).equals("0\u00B0C"),
                "place name sent as plain ASCII, cut to 31 bytes (a name with no ASCII form is left out); temperatures shown in the dash's unit");
    }

    /** What the user is told, and whether a queued design is kept, when the dash refuses a file after it took BEGIN. */
    static void refusals() throws Exception {
        List<String> log = new ArrayList<>();
        Object[] c = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) c[0];
        Dash dash = (Dash) c[1];
        List<FileTransfer.XFile> files = List.of(FileTransfer.XFile.byMd5("png", SelfTest.fakeImage("x", 3000)));
        String[] want = {"NO_MEMORY", "MOVING", "CORRUPT"};
        for (int i = 0; i < 3; i++) {
            fd.refuseFile = i == 0 ? 1 : i == 1 ? 25 : 0;
            fd.refuseFileEnd = i == 2 ? 24 : 0;
            String got = "taken";
            try { new FileTransfer(dash).uploadPackage(Proto.LOC_CLOCK, Hex.md5(want[i].getBytes()), files, null); }
            catch (FileTransfer.Refused e) { got = Proto.statusName(e.status); }
            catch (java.io.IOException e) { got = "dropped: " + e.getMessage(); }
            check(got.equals(want[i]), "a file refused at its " + (i == 2 ? "end" : "start") + " with " + want[i] + " is told apart from a dropped connection (" + got + ")");
        }
        check(DashAnswer.words("NO_MEMORY", "clock").contains("no room") && !DashAnswer.passing("NO_MEMORY") && DashAnswer.words("MOVING", "clock").contains("moving")
                        && DashAnswer.passing("MOVING") && !DashAnswer.passing("CORRUPT") && !DashAnswer.passing("DONE:CORRUPT") && DashAnswer.passing("DONE:BUSY") && DashAnswer.passing(null),
                "no room or a bad file: the queued design is given up with the reason; the scooter moving or a busy dash: it stays queued");
        dash.close();
        fd.stop();

        QueueRetry q = new QueueRetry();
        check(q.afterRun(false, "a", "a", true) == 30_000 && q.afterRun(false, "b", "b", true) == -1, "a queued design the dash cannot take just now is tried again after 30 s; one timer for all of them");
        q.fired();
        long second = q.afterRun(false, "a", "a", true);
        q.fired();
        long third = q.afterRun(false, "a", "a", true);
        q.fired();
        check(second == 120_000 && third == 300_000 && q.afterRun(false, "a", "a", true) == 300_000, "... then after 2 min and every 5 min, not in a loop");
        q.fired();
        check(q.afterRun(false, "a", "a", false) == -1 && q.afterRun(false, "a", null, true) == -1 && q.afterRun(true, "a", null, true) == -1,
                "... not while the link is down or busy (its end sends the queue) and not when nothing is queued any more");
        check(q.afterRun(false, "a", "b", true) == 0 && q.afterRun(true, "a", "b", true) == 0 && q.afterRun(false, "a", "b", false) == -1, "another design queued meanwhile goes out at once");
        check(q.afterRun(false, "a", "a", true) == 30_000, "... and one that went out starts the waiting times over");
        check(QueueRetry.settled(null, "c", null) && QueueRetry.settled("c", "c", null) && QueueRetry.settled("b", "c", "b") && !QueueRetry.settled("d", "c", "b") && !QueueRetry.settled("b", "c", null),
                "a design sent by hand also ends the wait of one queued before it; one queued while it was on its way still goes");
    }

    /** What the design screens decide without Android: the unit, the decorations, room for the forecast, how far a photo is reduced. */
    static void editing() {
        String keep = ThemeSpec.defaultUnit;
        ThemeSpec.defaultUnit = "mph";
        ThemeSpec guessed = Designs.make(ThemeSpec.SPEEDOMETER, "dusk", Designs.ACCENTS[0]), own = guessed.copy(), clock = Designs.make(ThemeSpec.CLOCK, "dusk", Designs.ACCENTS[0]);
        own.id = "u1";
        ThemeSpec.defaultUnit = "km/h";
        check(Designs.adoptUnit(guessed) && guessed.unit.equals("km/h") && !Designs.adoptUnit(guessed) && !Designs.adoptUnit(own) && own.unit.equals("mph") && !Designs.adoptUnit(clock)
                && !Designs.adoptUnit(null), "a built-in speedometer made with a guessed unit gets the dash's; the user's own designs keep theirs");
        ThemeSpec.defaultUnit = keep;

        ThemeSpec hands = Designs.make(ThemeSpec.CLOCK, "analog", Designs.ACCENTS[0]), digits = Designs.make(ThemeSpec.CLOCK, "classic", Designs.ACCENTS[0]);
        check(List.of(hands.decos()).contains("dial") && hands.decoShown().equals("dial") && !List.of(digits.decos()).contains("dial") && digits.decoShown().equals("ticks")
                && digits.deco.equals("dial"), "the dial is offered only with clock hands; elsewhere a stored one shows as ticks and stays stored");

        ThemeSpec w = Designs.blank(ThemeSpec.WEATHER);
        w.switchElement(ThemeSpec.PLACE, true);
        boolean still = w.el(ThemeSpec.CONDITION).y == 374 && w.el(ThemeSpec.PLACE).y == 420;
        w.switchElement(ThemeSpec.FORECAST, true);
        boolean apart = apart(w);
        w.normalize();
        ThemeSpec v = Designs.blank(ThemeSpec.WEATHER);     // the other order, the words last
        v.switchElement(ThemeSpec.CONDITION, false);
        v.switchElement(ThemeSpec.FORECAST, true);
        v.switchElement(ThemeSpec.PLACE, true);
        v.switchElement(ThemeSpec.CONDITION, true);
        check(still && apart && apart(w) && apart(v), "weather: the condition and the place name move out of the way of the forecast row (y "
                + w.el(ThemeSpec.CONDITION).y + " and " + w.el(ThemeSpec.PLACE).y + "), whatever is switched on last");
        ThemeSpec big = Designs.blank(ThemeSpec.WEATHER);
        big.el(ThemeSpec.CONDITION).size = 44;
        big.switchElement(ThemeSpec.FORECAST, true);
        check(big.el(ThemeSpec.CONDITION).y == 374 && big.el(ThemeSpec.CONDITION).x == 240, "... words too large for any free place stay where they are");

        ThemeSpec placed = Designs.blank(ThemeSpec.WEATHER);
        placed.el(ThemeSpec.FORECAST).show = true;
        placed.el(ThemeSpec.CONDITION).y = 325;
        placed.switchElement(ThemeSpec.TEMP, false);
        placed.switchElement(ThemeSpec.TEMP, true);
        placed.switchElement(ThemeSpec.PLACE, true);
        check(placed.el(ThemeSpec.CONDITION).y == 325, "... switching something else on leaves the condition where the user put it");

        ThemeSpec glow = Designs.make(ThemeSpec.CLOCK, "midnight", Designs.ACCENTS[0]);
        String plain = glow.bgMode;
        glow.bgMode = ThemeSpec.BG_PHOTO;
        ThemeSpec mine = glow.copy();
        mine.id = "u2";
        mine.bgMode = ThemeSpec.BG_PHOTO;
        boolean kept = Designs.backgroundUnder(mine, ThemeSpec.BG_LINEAR).equals(ThemeSpec.BG_LINEAR);
        mine.bgMode = ThemeSpec.BG_SOLID;
        check(!plain.equals(ThemeSpec.BG_SOLID) && Designs.backgroundUnder(glow, ThemeSpec.BG_SOLID).equals(plain) && kept
                && Designs.backgroundUnder(mine, ThemeSpec.BG_LINEAR).equals(ThemeSpec.BG_SOLID),
                "under a photo: a built-in design's own background, the kept one of the user's design, and the one chosen last without a photo");

        check(PhotoSize.sample(4000, 3000, 2048, false) == 2 && PhotoSize.sample(480, 480, 2048, false) == 1 && PhotoSize.sample(12000, 2000, 2048, false) == 4
                        && PhotoSize.sample(1080, 12000, 2048, false) == 4 && PhotoSize.sample(12000, 2000, 1024, true) == 16 && PhotoSize.sample(12000, 9000, 2048, false) == 8,
                "photos: a panorama keeps enough rows for the dash's screen, no side over 4096; after running out of memory only the longer side counts");
    }

    /** No two parts of a weather face lie on each other. */
    private static boolean apart(ThemeSpec s) {
        List<String> keys = new ArrayList<>(s.elems.keySet());
        for (String a : keys) for (String b : keys) {
            if (a.compareTo(b) >= 0 || !s.shows(a) || !s.shows(b)) continue;
            int[] m = ThemeSpec.halfExtent(a, s.el(a).size, s.unit), n = ThemeSpec.halfExtent(b, s.el(b).size, s.unit);
            if (Math.abs(s.el(a).x - s.el(b).x) < m[0] + n[0] && Math.abs(s.el(a).y - s.el(b).y) < m[1] + n[1]) return false;
        }
        return true;
    }

    static void gate() throws Exception {
        LinkGate g = new LinkGate();
        check(g.claim(LinkGate.FACES) && g.claim(LinkGate.FACES) && !g.claim(LinkGate.NAVIGATION) && LinkGate.FACES.equals(g.owner()), "a second claimant is refused while the first holds the gate");
        g.release(LinkGate.NAVIGATION);
        boolean still = LinkGate.FACES.equals(g.owner());
        g.release(LinkGate.FACES);
        check(still && g.owner() == null && g.claim(LinkGate.NAVIGATION), "only the owner can release; then the next one gets it");
        g.reset();

        List<String> log = new ArrayList<>();
        Object[] o = SelfTest.cleanDash(log);
        FakeDash fd = (FakeDash) o[0];
        Dash dash = (Dash) o[1];
        dash.ridingPollMs = 1_000_000;
        check(g.claim(LinkGate.FACES), "a face upload holds the gate");
        NavController nc = new NavController(new NavController.Host() {
            public Dash dash() { return dash; }
            public void log(String m) { synchronized (log) { log.add(m); } }
            public void onNavChanged() {}
            public boolean claimLink() { return g.claim(LinkGate.NAVIGATION); }
            public void releaseLink() { g.release(LinkGate.NAVIGATION); }
        }, new NavController.Renderer() {
            public byte[] turnImage(NavState s) { return SelfTest.fakeImage("turn", 900); }
            public byte[] roadImage(String t, int w, int h) { return SelfTest.fakeImage("road" + t, 700); }
            public byte[] overallImage(NavState s) { return null; }
        });
        nc.minIntervalMs = 100; nc.retryMs = 150;
        nc.update(NavState.active(300, "Juniper Lane", "Old Mill Road"));
        Thread.sleep(600);
        check(fd.navBegin == 0 && !nc.isTaskOpen() && fd.navUpdateData.isEmpty(), "navigation does not open its task while a face upload has the link");
        g.release(LinkGate.FACES);
        check(SelfTest.waitFor(4000, () -> fd.navUpdateData.size() == 1) && fd.navBegin == 1 && LinkGate.NAVIGATION.equals(g.owner()), "it starts by itself once the link is free, and then holds the gate");
        check(!g.claim(LinkGate.FACES), "a face upload is refused while navigation is on the dash: \"" + LinkGate.busyText(g.owner()) + "\"");
        nc.update(NavState.IDLE);
        check(SelfTest.waitFor(4000, () -> fd.navDone == 1 && g.owner() == null) && g.claim(LinkGate.FACES), "navigation ended (DONE): the gate is free again");
        nc.shutdown(2000);
        check(fd.problems.isEmpty(), "fake dash saw no protocol problems " + fd.problems);
        dash.close();
        fd.stop();
    }
}
