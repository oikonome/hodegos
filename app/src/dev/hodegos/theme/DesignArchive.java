package dev.hodegos.theme;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * A design as one shareable file (".hodegos"): a zip holding "design.json" (the {@link ThemeSpec}) and,
 * when the design has a photo background, "photo.jpg" (480x480 JPEG).
 *
 * Reading is strict because such files come from other people: only those two entry names, each at most
 * once, bounded sizes while inflating (a small zip cannot expand into something huge), no paths, and the
 * spec goes through {@link ThemeSpec#fromMap}, which clamps every value. Nothing in the file chooses a
 * file name on this phone: the caller stores the photo under the MD5 of its bytes.
 */
public final class DesignArchive {
    private DesignArchive() {}

    /** MIME: the plain "unknown file" type, which ImportActivity accepts; as a zip the file would be offered to zip viewers only. */
    public static final String EXT = "hodegos", MIME = "application/octet-stream";
    public static final String ENTRY_DESIGN = "design.json", ENTRY_PHOTO = "photo.jpg";
    public static final int MAX_ARCHIVE = 1024 * 1024, MAX_DESIGN = 64 * 1024, MAX_PHOTO = 600 * 1024;

    public static final class Imported {
        /** The design with no id and no photo reference: the caller saves the photo and sets spec.photo. */
        public ThemeSpec spec;
        /** JPEG bytes, or null. Still to be decoded and checked for size by the caller. */
        public byte[] photo;
    }

    public static byte[] write(ThemeSpec spec, byte[] photoJpeg) throws IOException {
        ThemeSpec s = spec.copy();
        s.id = "";
        boolean withPhoto = s.hasPhoto() && photoJpeg != null;
        if (!withPhoto && ThemeSpec.BG_PHOTO.equals(s.bgMode)) s.bgMode = ThemeSpec.BG_SOLID;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(o)) {
            z.putNextEntry(new ZipEntry(ENTRY_DESIGN));
            z.write(s.toJson().getBytes(StandardCharsets.UTF_8));
            z.closeEntry();
            if (withPhoto) {
                if (photoJpeg.length > MAX_PHOTO) throw new IOException("the photo is too large to share");
                z.putNextEntry(new ZipEntry(ENTRY_PHOTO));
                z.write(photoJpeg);
                z.closeEntry();
            }
        }
        return o.toByteArray();
    }

    /** Read at most max bytes; more than that is an error. */
    private static byte[] bounded(InputStream in, int max, String what) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (o.size() + n > max) throw new IOException(what + " is too large");
            o.write(buf, 0, n);
        }
        return o.toByteArray();
    }

    public static Imported read(InputStream raw) throws IOException {
        byte[] all = bounded(raw, MAX_ARCHIVE, "the file");
        if (all.length < 4 || all[0] != 'P' || all[1] != 'K') throw new IOException("not a Hodegos design file");
        byte[] design = null, photo = null;
        int entries = 0;
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(all))) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (++entries > 2) throw new IOException("unexpected extra content in the design file");
                String n = e.getName();
                if (e.isDirectory() || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0 || n.contains(".."))
                    throw new IOException("unexpected content in the design file");
                if (ENTRY_DESIGN.equals(n) && design == null) design = bounded(z, MAX_DESIGN, "the design");
                else if (ENTRY_PHOTO.equals(n) && photo == null) photo = bounded(z, MAX_PHOTO, "the photo");
                else throw new IOException("unexpected content in the design file");
            }
        } catch (java.util.zip.ZipException | java.io.EOFException | IllegalArgumentException e) {
            throw new IOException("the design file is damaged");
        }
        if (design == null) throw new IOException("not a Hodegos design file");
        java.util.Map<String, Object> m;
        try { m = Json.parseObject(new String(design, StandardCharsets.UTF_8)); }
        catch (Json.Error e) { throw new IOException("the design file is damaged"); }
        Imported r = new Imported();
        try {
            r.spec = ThemeSpec.fromMap(m);
        } catch (Json.Error e) {
            throw new IOException("cannot read the design: " + e.getMessage());
        }
        r.spec.id = "";
        // the label is only painted: the dash fills in the digits in its own unit, whatever the sender's dash used
        if (r.spec.unit.equals("km/h") || r.spec.unit.equals("mph")) r.spec.unit = ThemeSpec.defaultUnit;
        boolean wantsPhoto = ThemeSpec.BG_PHOTO.equals(Json.str(Json.obj(m, "background"), "mode", ""));
        r.spec.photo = "";
        if (photo != null) {
            if (photo.length < 4 || (photo[0] & 0xFF) != 0xFF || (photo[1] & 0xFF) != 0xD8) throw new IOException("the photo in the design file is not a JPEG");
            if (wantsPhoto) r.photo = photo;
        }
        r.spec.bgMode = r.photo != null ? ThemeSpec.BG_PHOTO : ThemeSpec.BG_PHOTO.equals(r.spec.bgMode) ? ThemeSpec.BG_SOLID : r.spec.bgMode;
        return r;
    }

    /** A safe file name for sharing a design: letters, digits, dash; never empty. */
    public static String fileName(ThemeSpec s) {
        String n = s.name.replaceAll("[^A-Za-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (n.isEmpty()) n = "design";
        if (n.length() > 32) n = n.substring(0, 32);
        return n + "-" + s.kind + "." + EXT;
    }
}
