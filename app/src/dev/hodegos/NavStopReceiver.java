package dev.hodegos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * "Stop" of the "Navigation paused" notification. Declared in the manifest, so it also works when the app's
 * process ended and left the notification behind: the notification goes, and a navigation that is paused
 * (or running) is stopped. Not exported: only the app's own notification reaches it.
 */
public final class NavStopReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i == null || !OsmNavSource.ACTION_DISCARD.equals(i.getAction())) return;
            OsmNavSource.cancelPausedNotice(c);
            OsmNavSource.get().stop();
        } catch (Throwable t) {         // a broadcast must never crash the app
            Log.w(DashService.TAG, "navigation stop: " + t.getClass().getSimpleName());
        }
    }
}
