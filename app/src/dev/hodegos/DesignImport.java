package dev.hodegos;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import dev.hodegos.theme.DesignArchive;
import dev.hodegos.theme.Designs;
import dev.hodegos.theme.ThemeSpec;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reading a shared design file (".hodegos"), for the Import tile and for a file opened from another app.
 * Everything in the file is checked (DesignArchive: two known entries, bounded sizes, every value of the
 * design clamped); a photo is decoded and encoded again here, so no byte of the file's picture is stored
 * as it came. Nothing is written until {@link #save}.
 */
final class DesignImport {
    private DesignImport() {}

    /** A checked design, not stored yet. */
    static final class Checked {
        ThemeSpec spec;
        /** Re-encoded 480x480 JPEG, or null. */
        byte[] photo;
    }

    /** Read and check. Blocking: call off the UI thread. Throws IOException with words for the user. */
    static Checked read(Context c, Uri uri) throws IOException {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("the file could not be opened");
            DesignArchive.Imported im = DesignArchive.read(in);
            Checked out = new Checked();
            out.spec = im.spec;
            if (im.photo != null) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(im.photo, 0, im.photo.length, o);
                if (o.outWidth != PhotoCropActivity.OUT || o.outHeight != PhotoCropActivity.OUT) throw new IOException("the photo in the design file is not usable");
                Bitmap raw = BitmapFactory.decodeByteArray(im.photo, 0, im.photo.length);
                if (raw == null) throw new IOException("the photo in the design file is not usable");
                Bitmap sq = Bitmap.createScaledBitmap(raw, PhotoCropActivity.OUT, PhotoCropActivity.OUT, true);
                out.photo = PhotoCropActivity.jpeg(sq, 92);
                if (sq != raw) raw.recycle();
                sq.recycle();
            }
            if (out.spec.name.isEmpty()) out.spec.name = Designs.defaultName(out.spec.kind);
            return out;
        } catch (SecurityException e) {
            throw new IOException("the file could not be opened");
        } catch (OutOfMemoryError e) {
            throw new IOException("the photo in the design file is too large");
        } catch (RuntimeException e) {
            throw new IOException("the file is not a Hodegos design");
        }
    }

    /** Store a checked design (and its photo) as one of the user's own. */
    static ThemeSpec save(Context c, Checked d) throws IOException {
        return Faces.store(c).saveWithPhoto(d.spec, d.photo);
    }

    /** The error in words for a result line. */
    static String words(Throwable e) {
        return "Could not import: " + (e.getMessage() != null ? e.getMessage() : "the file is not a Hodegos design") + ".";
    }
}
