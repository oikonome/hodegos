package dev.hodegos;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import dev.hodegos.theme.ThemeSpec;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A design file (".hodegos") opened from a file manager or a messenger. The file is read and checked
 * (DesignImport), then the user is asked "Import design '...'?"; only after "Import" is anything stored.
 * A file that is not a Hodegos design gets a plain message. Shows nothing but its dialogs: "Reading\u2026"
 * at once (the file comes from another app, which may take its time), and a message instead when that app
 * has not handed the file over after READ_TIMEOUT_MS.
 */
public class ImportActivity extends Activity {
    /** How long the app that holds the file gets to hand it over. */
    static final long READ_TIMEOUT_MS = 15_000;

    private boolean alive;
    private AlertDialog dialog;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable readTimeout;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        alive = true;
        Intent i = getIntent();
        final Uri uri = i != null && Intent.ACTION_VIEW.equals(i.getAction()) ? i.getData() : null;
        String scheme = uri == null ? null : uri.getScheme();
        if (uri == null || !("content".equals(scheme) || "file".equals(scheme))) { finish(); return; }
        if (!Config.flag(this, Config.SETUP_DONE)) {
            message("Finish setting up Hodegos first, then open the design file again.");
            return;
        }
        // Whichever comes first, the file or the time limit, decides; the other is ignored.
        final AtomicBoolean settled = new AtomicBoolean();
        final Thread reader = new Thread(() -> {
            DesignImport.Checked got = null;
            String error = null;
            try { got = DesignImport.read(getApplicationContext(), uri); }
            catch (Exception e) { error = DesignImport.words(e); }
            final DesignImport.Checked d = got;
            final String err = error;
            runOnUiThread(() -> {
                if (!settled.compareAndSet(false, true)) return;
                main.removeCallbacks(readTimeout);
                if (!alive || isFinishing()) return;
                closeDialog();
                if (d == null) message(err);
                else ask(d);
            });
        }, "hodegos-import");
        reader.setDaemon(true);
        readTimeout = () -> {
            if (!settled.compareAndSet(false, true)) return;
            reader.interrupt();         // helps where the provider's read can be interrupted; if not, the thread ends when it does
            if (!alive || isFinishing()) return;
            closeDialog();
            message("The file could not be read. Save it to the phone first.");
        };
        dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setMessage("Reading\u2026")
                .setOnCancelListener(x -> {         // back or a tap outside: give up
                    settled.set(true);
                    main.removeCallbacks(readTimeout);
                    reader.interrupt();
                    finish();
                }).show();
        main.postDelayed(readTimeout, READ_TIMEOUT_MS);
        reader.start();
    }

    /** Take the current dialog away without ending the activity (dismissing is not cancelling). */
    private void closeDialog() {
        AlertDialog d = dialog;
        dialog = null;
        if (d != null && d.isShowing()) d.dismiss();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        if (readTimeout != null) main.removeCallbacks(readTimeout);
        if (dialog != null && dialog.isShowing()) dialog.dismiss();
        super.onDestroy();
    }

    private void message(String text) {
        dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Hodegos").setMessage(text)
                .setPositiveButton("OK", null).setOnDismissListener(x -> finish()).show();
    }

    private void ask(DesignImport.Checked d) {
        dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Import design \u201C" + d.spec.name + "\u201D?")
                .setMessage("A " + Faces.noun(d.spec.kind) + " design" + (d.photo != null ? " with a photo" : "")
                        + ". It is added to your designs, not sent to the dash.")
                .setPositiveButton("Import", (x, w) -> store(d))
                .setNegativeButton("Cancel", null)
                .setOnDismissListener(x -> { if (dialog != null && !storing) finish(); })
                .show();
    }

    private boolean storing;

    private void store(DesignImport.Checked d) {
        storing = true;
        new Thread(() -> {
            ThemeSpec saved = null;
            String error = null;
            try { saved = DesignImport.save(getApplicationContext(), d); }
            catch (Exception e) { error = DesignImport.words(e); }
            final ThemeSpec s = saved;
            final String err = error;
            runOnUiThread(() -> {
                storing = false;
                if (!alive || isFinishing()) return;
                if (s == null) { message(err); return; }
                Faces.setSelected(this, s);         // shown when the Dash screens open; the send queue is left alone
                startActivity(new Intent(this, DashScreensActivity.class).putExtra(DashScreensActivity.EXTRA_TAB, s.kind)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
                finish();
            });
        }, "hodegos-import").start();
    }
}
