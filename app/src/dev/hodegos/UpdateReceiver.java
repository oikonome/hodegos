package dev.hodegos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * A new version of Hodegos was installed, perhaps with the key on and the dash connected: the dash service
 * starts again. This broadcast is one of the few from which Android lets a foreground service start.
 */
public final class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i != null && Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) DashService.appUpdated(c);
        } catch (Throwable t) {         // a broadcast must never crash the app
            Log.w(DashService.TAG, "update broadcast: " + t);
        }
    }
}
