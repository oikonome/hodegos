package dev.hodegos;

import android.content.Context;
import com.google.android.play.core.assetpacks.AssetPackException;
import com.google.android.play.core.assetpacks.AssetPackLocation;
import com.google.android.play.core.assetpacks.AssetPackManager;
import com.google.android.play.core.assetpacks.AssetPackManagerFactory;
import com.google.android.play.core.assetpacks.AssetPackState;
import com.google.android.play.core.assetpacks.AssetPackStateUpdateListener;
import java.io.File;
import java.io.IOException;
import java.util.Collections;

/**
 * The store's side of {@link PackSource}: Google Play's on-demand asset packs. Only in the build made for
 * Google Play, which carries Play's asset delivery library (under Google's terms, not part of Hodegos).
 */
final class PlayPacks extends PackSource {
    // AssetPackStatus
    private static final int PENDING = 1, DOWNLOADING = 2, TRANSFERRING = 3, COMPLETED = 4, FAILED = 5, CANCELED = 6,
            WAITING_FOR_WIFI = 7, NOT_INSTALLED = 8, REQUIRES_USER_CONFIRMATION = 9;

    PlayPacks() {}

    @Override
    File fetch(Context c, String pack, Progress p) throws IOException, InterruptedException {
        final AssetPackManager m = AssetPackManagerFactory.getInstance(c.getApplicationContext());
        File here = dir(m, pack);
        if (here != null) return here;
        final Object wake = new Object();
        final AssetPackState[] last = new AssetPackState[1];
        final Exception[] failed = new Exception[1];
        AssetPackStateUpdateListener l = s -> {
            if (!pack.equals(s.name())) return;
            synchronized (wake) { last[0] = s; wake.notifyAll(); }
        };
        m.registerListener(l);
        try {
            m.fetch(Collections.singletonList(pack))
                    .addOnSuccessListener(states -> {
                        AssetPackState s = states.packStates().get(pack);
                        if (s != null) synchronized (wake) { if (last[0] == null) last[0] = s; wake.notifyAll(); }
                    })
                    .addOnFailureListener(e -> { synchronized (wake) { failed[0] = e; wake.notifyAll(); } });
            int seen = -1;
            long since = android.os.SystemClock.elapsedRealtime();
            while (true) {
                AssetPackState s;
                synchronized (wake) {
                    if (failed[0] != null) throw new StoreError(failed[0] instanceof AssetPackException ? ((AssetPackException) failed[0]).getErrorCode() : 0,
                            "Google Play could not start the download.");
                    s = last[0];
                    // every state that is not an end is waited on, also one this code does not know
                    if (s == null || !ended(s.status())) wake.wait(1000);
                    s = last[0];
                    if (s != null && s.status() != seen) { seen = s.status(); since = android.os.SystemClock.elapsedRealtime(); }
                }
                if (p.cancelled()) {
                    m.cancel(Collections.singletonList(pack));
                    throw new IOException("cancelled");
                }
                if (s == null) continue;
                switch (s.status()) {
                    case COMPLETED:
                        here = dir(m, pack);
                        if (here == null) throw new IOException("Google Play delivered the map, but it is not on the phone.");
                        return here;
                    case FAILED:
                        throw new StoreError(s.errorCode(), "Google Play could not deliver the map (error " + s.errorCode() + ").");
                    case CANCELED:
                        // also what Play still says about a fetch this app has just cancelled itself (Cancel, then
                        // Download again; Wi-Fi gone and back): an end only when it stays
                        if (android.os.SystemClock.elapsedRealtime() - since > 10_000) throw new IOException("Google Play cancelled the download.");
                        break;
                    case WAITING_FOR_WIFI:
                    case REQUIRES_USER_CONFIRMATION:
                        // not left pending: Play would fetch it later into its own storage, where nothing copies it
                        try { m.cancel(Collections.singletonList(pack)); } catch (RuntimeException ignored) {}
                        throw new NeedsWifi();
                    case NOT_INSTALLED:
                        // also what Play says for a moment about a pack this app has just removed and asks for
                        // again, and before a download begins: an end only when it stays
                        if (android.os.SystemClock.elapsedRealtime() - since > 20_000)
                            throw new IOException("Google Play does not have this map for this version of Hodegos.");
                        break;
                    case PENDING:
                    case DOWNLOADING:
                    case TRANSFERRING:
                        p.at(s.bytesDownloaded(), s.totalBytesToDownload());
                        break;
                    default:        // a state Play has added since: waited on, but not for ever
                        if (android.os.SystemClock.elapsedRealtime() - since > 120_000) {
                            try { m.cancel(Collections.singletonList(pack)); } catch (RuntimeException ignored) {}
                            throw new IOException("Google Play did not deliver the map (state " + s.status() + ").");
                        }
                }
            }
        } finally {
            m.unregisterListener(l);
        }
    }

    private static boolean ended(int status) {
        return status == COMPLETED || status == FAILED || status == WAITING_FOR_WIFI
                || status == REQUIRES_USER_CONFIRMATION;
    }

    private static File dir(AssetPackManager m, String pack) {
        AssetPackLocation l = m.getPackLocation(pack);
        if (l == null || l.assetsPath() == null) return null;
        File d = new File(l.assetsPath());
        return d.isDirectory() ? d : null;
    }

    @Override
    boolean here(Context c, String pack) {
        try { return dir(AssetPackManagerFactory.getInstance(c.getApplicationContext()), pack) != null; }
        catch (RuntimeException e) { return false; }
    }

    @Override
    void remove(Context c, String pack) {
        try { AssetPackManagerFactory.getInstance(c.getApplicationContext()).removePack(pack); }
        catch (RuntimeException ignored) {}
    }
}
