package dev.hodegos;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import dev.hodegos.theme.PhotoSize;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * Crop a picked picture to the round dash screen: drag to move, pinch to zoom inside a round mask, then
 * "Use photo" renders 480x480 and stores it as a JPEG in the design store's photo folder.
 *
 * Intent data = the picture's content Uri (from the system picker; no storage permission involved).
 * Extra "max_kb" > 0: tune the JPEG quality so the file is at most that size (the gallery photo, 100).
 * Result: extra "photo" = the stored file's name.
 */
public class PhotoCropActivity extends Activity {
    static final String EXTRA_MAX_KB = "max_kb", RESULT_PHOTO = "photo";
    static final int OUT = 480;

    /** Open the system photo picker (Android 13+) or the document picker for images. */
    static void pick(Activity a, int requestCode) {
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) i = new Intent(MediaStore.ACTION_PICK_IMAGES);
        else i = new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        try { a.startActivityForResult(i, requestCode); }
        catch (RuntimeException e) {
            try { a.startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), requestCode); }
            catch (RuntimeException none) { android.widget.Toast.makeText(a, "No app on this phone can pick a photo.", android.widget.Toast.LENGTH_LONG).show(); }
        }
    }

    private CropView crop;
    private TextView note;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.BG);
        root.addView(Ui.appBar(this, "Position your photo", true));
        note = Ui.body(this, "Drag to move, pinch to zoom. The circle is what the dash shows.");
        note.setPadding(Ui.dp(this, Ui.GRID), 0, Ui.dp(this, Ui.GRID), Ui.dp(this, 8));
        note.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);        // it also says what went wrong
        root.addView(note);
        crop = new CropView(this);
        root.addView(crop, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, Ui.GRID), Ui.dp(this, 12), Ui.dp(this, Ui.GRID), Ui.dp(this, 12));
        bar.addView(Ui.oneLine(Ui.secondary(this, "Cancel", v -> finish())), Ui.share(this, false));
        Button use = Ui.primary(this, "Use photo", v -> use());
        bar.addView(Ui.oneLine(use), Ui.share(this, true));
        crop.setContentDescription("Your photo with the round outline of the dash screen. Drag to move it, pinch to zoom.");
        root.addView(bar);
        setContentView(root);
        Ui.edgeToEdge(this, root);

        Uri uri = getIntent().getData();
        use.setEnabled(false);
        new Thread(() -> {
            Bitmap bmp = uri == null ? null : load(this, uri, 2048);
            runOnUiThread(() -> {
                if (bmp == null) { note.setText("This picture could not be opened. Choose another one."); note.setTextColor(Ui.WARN); return; }
                crop.set(bmp);
                use.setEnabled(true);
            });
        }, "hodegos-photo").start();
    }

    private void use() {
        Bitmap out = crop.render();
        if (out == null) return;
        int maxKb = getIntent().getIntExtra(EXTRA_MAX_KB, 0);
        byte[] jpg = maxKb > 0 ? jpegUnder(out, maxKb * 1024) : jpeg(out, 92);
        out.recycle();
        try {
            String name = Faces.store(this).addPhoto(jpg);
            setResult(RESULT_OK, new Intent().putExtra(RESULT_PHOTO, name));
            finish();
        } catch (Exception e) {
            note.setText("Could not save the photo: " + e.getMessage());
            note.setTextColor(Ui.WARN);
        }
    }

    static byte[] jpeg(Bitmap b, int quality) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.JPEG, quality, o);
        return o.toByteArray();
    }

    /** The best quality whose file is at most max bytes (95 down to 40). A simple picture stays smaller than that. */
    static byte[] jpegUnder(Bitmap b, int max) {
        byte[] j = null;
        for (int q = 95; q >= 40; q -= 5) {
            j = jpeg(b, q);
            if (j.length <= max) break;
        }
        return j;
    }

    /**
     * Decode a picture from a content Uri, upright, downsampled ({@link PhotoSize}: a phone
     * camera's 50 or 100 megapixels would not fit in memory at full size). Null on failure. When memory still
     * runs out, one more try at half the size.
     */
    static Bitmap load(Context c, Uri uri, int maxSide) {
        try {
            return decode(c, uri, maxSide, false);
        } catch (OutOfMemoryError e) {
            try { return decode(c, uri, Math.max(480, maxSide / 2), true); }
            catch (Exception | OutOfMemoryError e2) { return null; }
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Exactly one of two ways turns the picture upright, never both:
     * Android 9+ (API 28): ImageDecoder, which applies the EXIF orientation itself (mirrored ones too);
     * Android 8 (API 26-27), or when ImageDecoder cannot read the file: BitmapFactory, which ignores the
     * orientation, followed by the EXIF matrix.
     */
    private static Bitmap decode(Context c, Uri uri, int maxSide, boolean small) throws Exception {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                return android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(c.getContentResolver(), uri), (dec, info, src) -> {
                    dec.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);     // drawn through a software canvas later
                    dec.setTargetSampleSize(PhotoSize.sample(info.getSize().getWidth(), info.getSize().getHeight(), maxSide, small));
                });
            } catch (java.io.IOException | RuntimeException e) {
                // fall through: the result above is gone, so the older path below is still the only rotation
            }
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = PhotoSize.sample(o.outWidth, o.outHeight, maxSide, small);
        Bitmap bmp;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) { bmp = BitmapFactory.decodeStream(in, null, d); }
        if (bmp == null) return null;
        Matrix m = null;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in != null) m = uprightMatrix(new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL));
        } catch (Exception ignored) {       // no EXIF data (PNG, WebP without it): as decoded
        }
        if (m != null) {
            Bitmap r = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
            if (r != bmp) bmp.recycle();
            bmp = r;
        }
        return bmp;
    }

    /** The transform that turns a picture with this EXIF orientation upright; null when it already is. All eight values, the mirrored ones included. */
    static Matrix uprightMatrix(int orientation) {
        Matrix m = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: m.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: m.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: m.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: m.setRotate(90); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_90: m.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: m.setRotate(270); m.postScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_270: m.setRotate(270); break;
            default: return null;
        }
        return m;
    }

    /** The picture under a round window; the window is the largest circle that fits the view with a margin. */
    static final class CropView extends View {
        private Bitmap bmp;
        private final Matrix m = new Matrix();
        private final Paint img = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG), shade = new Paint(), ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final ScaleGestureDetector pinch;
        private float cx, cy, radius, scale = 1, tx, ty, minScale = 1, lastX, lastY;
        private boolean dragging;
        private final Path mask = new Path();

        CropView(Context c) {
            super(c);
            shade.setColor(0xB3060A12);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(c, 2));
            ring.setColor(Ui.ACCENT);
            pinch = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override public boolean onScale(ScaleGestureDetector d) {
                    float ns = Math.max(minScale, Math.min(minScale * 8, scale * d.getScaleFactor())), k = ns / scale;
                    // zoom about the fingers
                    tx = d.getFocusX() - (d.getFocusX() - tx) * k;
                    ty = d.getFocusY() - (d.getFocusY() - ty) * k;
                    scale = ns;
                    clampAndDraw();
                    return true;
                }
            });
        }

        void set(Bitmap b) {
            bmp = b;
            fit();
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            // a turned or unfolded screen: the same part of the picture stays in the circle, at the same zoom
            boolean placed = bmp != null && radius > 0;
            float zoom = scale / minScale, px = (cx - tx) / scale, py = (cy - ty) / scale;
            cx = w / 2f;
            cy = h / 2f;
            radius = Math.min(w, h) / 2f - Ui.dp(getContext(), 20);
            mask.reset();
            mask.addRect(0, 0, w, h, Path.Direction.CW);
            mask.addCircle(cx, cy, radius, Path.Direction.CCW);
            fit();
            if (!placed || radius <= 0) return;
            scale = minScale * zoom;
            tx = cx - px * scale;
            ty = cy - py * scale;
            clampAndDraw();
        }

        private void fit() {
            if (bmp == null || radius <= 0) return;
            minScale = Math.max(2 * radius / bmp.getWidth(), 2 * radius / bmp.getHeight());
            scale = minScale;
            tx = cx - bmp.getWidth() * scale / 2f;
            ty = cy - bmp.getHeight() * scale / 2f;
            clampAndDraw();
        }

        /** The picture always covers the whole circle. */
        private void clampAndDraw() {
            if (bmp == null) return;
            float w = bmp.getWidth() * scale, h = bmp.getHeight() * scale;
            tx = Math.min(cx - radius, Math.max(cx + radius - w, tx));
            ty = Math.min(cy - radius, Math.max(cy + radius - h, ty));
            invalidate();
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastX = e.getX(); lastY = e.getY(); dragging = true;
                    break;
                case MotionEvent.ACTION_POINTER_DOWN: case MotionEvent.ACTION_POINTER_UP:
                    dragging = false;       // two fingers: the pinch moves the picture
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (dragging && e.getPointerCount() == 1 && !pinch.isInProgress()) {
                        tx += e.getX() - lastX;
                        ty += e.getY() - lastY;
                        clampAndDraw();
                    }
                    lastX = e.getX(); lastY = e.getY();
                    if (e.getPointerCount() == 1 && !pinch.isInProgress()) dragging = true;
                    break;
                default:
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawColor(0xFF060A12);
            if (bmp != null) {
                m.setScale(scale, scale);
                m.postTranslate(tx, ty);
                c.drawBitmap(bmp, m, img);
            }
            c.drawPath(mask, shade);
            c.drawCircle(cx, cy, radius, ring);
        }

        /** The square around the circle as a 480x480 bitmap. */
        Bitmap render() {
            if (bmp == null || radius <= 0) return null;
            Bitmap out = Bitmap.createBitmap(OUT, OUT, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            c.drawColor(Color.BLACK);
            float k = OUT / (2 * radius);
            Matrix x = new Matrix();
            x.setScale(scale, scale);
            x.postTranslate(tx - (cx - radius), ty - (cy - radius));
            x.postScale(k, k);
            c.drawBitmap(bmp, x, img);
            return out;
        }
    }
}
