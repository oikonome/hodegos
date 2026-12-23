package dev.hodegos;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import dev.hodegos.theme.DesignArchive;
import java.io.File;
import java.io.FileNotFoundException;

/**
 * Hands a file the user chose to share to the app they chose: an exported design, or the diagnostics of a
 * problem report for their mail app. Serves only files directly inside the app's cache/share folder whose
 * name has one of the two known shapes, read-only, and only to apps holding the one-time permission the
 * share intent grants (the provider is not exported).
 */
public final class ShareProvider extends ContentProvider {
    static final String AUTHORITY = "dev.hodegos.share";
    /** A design file as DesignArchive.fileName makes it; the diagnostics of a problem report as {@link #reportName} makes it. */
    private static final String DESIGN_NAME = "[A-Za-z0-9][A-Za-z0-9-]{0,48}\\.hodegos", REPORT_NAME = "hodegos-diagnostics-[0-9]{8}-[0-9]{6}\\.txt";

    static File dir(Context c) { return new File(c.getCacheDir(), "share"); }

    /** The provider's name follows the installed package (a store build has another package name than this source). */
    static Uri uriFor(android.content.Context c, String name) {
        return new Uri.Builder().scheme("content").authority(c.getPackageName() + ".share").appendPath(name).build();
    }

    /** File name for the diagnostics of a problem report made now. */
    static String reportName() {
        return "hodegos-diagnostics-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date()) + ".txt";
    }

    static boolean isReport(String name) { return name != null && name.matches(REPORT_NAME); }

    private File file(Uri uri) throws FileNotFoundException {
        String n = uri.getLastPathSegment();
        if (n == null || uri.getPathSegments().size() != 1 || !(n.matches(DESIGN_NAME) || n.matches(REPORT_NAME)))
            throw new FileNotFoundException("no such file");
        File dir = dir(getContext()), f = new File(dir, n);
        try {
            // the name can hold no separator; this also refuses a link somebody put into the folder
            if (!f.getCanonicalFile().getParentFile().equals(dir.getCanonicalFile())) throw new FileNotFoundException("no such file");
        } catch (java.io.IOException | RuntimeException e) {
            throw new FileNotFoundException("no such file");
        }
        if (!f.isFile()) throw new FileNotFoundException("no such file");
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String sel, String[] args, String sort) {
        String[] cols = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        try {
            File f = file(uri);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
            }
            c.addRow(row);
        } catch (FileNotFoundException ignored) {
        }
        return c;
    }

    @Override public String getType(Uri uri) { return isReport(uri.getLastPathSegment()) ? "text/plain" : DesignArchive.MIME; }

    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }

    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }

    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
