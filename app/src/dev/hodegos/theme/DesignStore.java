package dev.hodegos.theme;

import dev.hodegos.proto.Hex;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The user's own designs on the phone: one JSON file per design in a folder of the app's private files,
 * and their background photos (480x480 JPEG, named by MD5) in "photos" below it.
 */
public final class DesignStore {
    public static final int MAX_DESIGNS = 200;

    private final File dir, photos;

    public DesignStore(File dir) {
        this.dir = dir;
        this.photos = new File(dir, "photos");
    }

    private File file(String id) {
        if (id == null || !id.matches("u[0-9a-z]{1,40}")) throw new IllegalArgumentException("bad design id");
        return new File(dir, id + ".json");
    }

    /** Every stored design of a kind (null = all), oldest first. Unreadable files are skipped. */
    public synchronized List<ThemeSpec> list(String kind) {
        List<ThemeSpec> out = new ArrayList<>();
        File[] fs = dir.listFiles((d, n) -> n.endsWith(".json"));
        if (fs == null) return out;
        java.util.Arrays.sort(fs, (a, b) -> a.getName().compareTo(b.getName()));
        for (File f : fs) {
            try {
                if (f.length() > DesignArchive.MAX_DESIGN) continue;
                ThemeSpec s = ThemeSpec.fromJson(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                s.id = f.getName().substring(0, f.getName().length() - 5);
                if (kind == null || kind.equals(s.kind)) out.add(s);
            } catch (IOException | RuntimeException ignored) {
            }
        }
        return out;
    }

    public synchronized ThemeSpec load(String id) {
        try {
            ThemeSpec s = ThemeSpec.fromJson(new String(Files.readAllBytes(file(id).toPath()), StandardCharsets.UTF_8));
            s.id = id;
            return s;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Store a design; one without a stored id (new, built-in or imported) gets a new id. Returns the stored copy. */
    public synchronized ThemeSpec save(ThemeSpec in) throws IOException {
        ThemeSpec s = in.copy().normalize();
        if (!s.id.matches("u[0-9a-z]{1,40}")) {
            if (list(null).size() >= MAX_DESIGNS) throw new IOException("there are already " + MAX_DESIGNS + " designs; delete one first");
            String id;
            do {
                id = "u" + Long.toString(System.currentTimeMillis(), 36) + Long.toString((long) (Math.random() * 46656), 36);
            } while (file(id).exists());
            s.id = id;
        }
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create the designs folder");
        write(file(s.id), s.toJson().getBytes(StandardCharsets.UTF_8));
        return s;
    }

    /** Write a file whole or not at all: nothing half-written stays when the phone is full. */
    private static void write(File f, byte[] data) throws IOException {
        File tmp = new File(f.getPath() + ".tmp");
        try {
            Files.write(tmp.toPath(), data);
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {           // its own words are a path on the phone
            tmp.delete();
            throw new IOException("the phone may be out of space", e);
        }
    }

    public synchronized ThemeSpec duplicate(ThemeSpec s) throws IOException {
        ThemeSpec c = s.copy();
        c.id = "";
        String n = c.name.isEmpty() ? Designs.defaultName(c.kind) : c.name;
        c.name = (n.length() > 33 ? n.substring(0, Character.isHighSurrogate(n.charAt(32)) ? 32 : 33) : n) + " copy";       // never half an emoji
        return save(c);
    }

    public synchronized void delete(String id) {
        file(id).delete();
    }

    // ---------------------------------------------------------------- photos

    public File photoFile(String name) {
        if (name == null || !name.matches("[0-9a-f]{32}\\.jpg")) return null;
        return new File(photos, name);
    }

    /** Store a background photo under the MD5 of its bytes and return that name. */
    public synchronized String addPhoto(byte[] jpeg) throws IOException {
        if (jpeg == null || jpeg.length < 4 || jpeg.length > DesignArchive.MAX_PHOTO) throw new IOException("the photo is too large");
        if (!photos.isDirectory() && !photos.mkdirs()) throw new IOException("cannot create the photo folder");
        String name = Hex.of(Hex.md5(jpeg)) + ".jpg";
        File f = new File(photos, name);
        if (f.length() != jpeg.length) write(f, jpeg);        // not there, or cut short when the phone was full
        return name;
    }

    /**
     * Store an imported design together with its photo as one step: nothing else (a delete, a clean-up of
     * unused photos) can come between the two. If the design cannot be saved, a photo that was added for it
     * and that no stored design uses is removed again.
     */
    public synchronized ThemeSpec saveWithPhoto(ThemeSpec in, byte[] jpeg) throws IOException {
        if (jpeg == null) return save(in);
        File f = new File(photos, Hex.of(Hex.md5(jpeg)) + ".jpg");
        boolean existed = f.exists();
        ThemeSpec s = in.copy();
        s.photo = addPhoto(jpeg);
        s.bgMode = ThemeSpec.BG_PHOTO;
        try {
            return save(s);
        } catch (IOException | RuntimeException e) {
            if (!existed) {
                boolean used = false;
                for (ThemeSpec o : list(null)) if (s.photo.equals(o.photo)) used = true;
                if (!used) f.delete();
            }
            throw e;
        }
    }

    public byte[] readPhoto(String name) {
        File f = photoFile(name);
        try { return f != null && f.isFile() ? Files.readAllBytes(f.toPath()) : null; }
        catch (IOException e) { return null; }
    }

    /** Delete photos no stored design uses. keep = names still needed elsewhere (a design being edited, the applied faces). */
    public synchronized void collectPhotos(Set<String> keep) {
        Set<String> used = new HashSet<>();
        if (keep != null) used.addAll(keep);
        for (ThemeSpec s : list(null)) if (!s.photo.isEmpty()) used.add(s.photo);
        File[] fs = photos.listFiles();
        if (fs == null) return;
        for (File f : fs) if (!used.contains(f.getName())) f.delete();
    }
}
