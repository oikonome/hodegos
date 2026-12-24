package dev.hodegos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * A new version of Hodegos was installed, or the phone was restarted, perhaps with the key on: the dash service
 * starts again. These broadcasts are two of the few from which Android lets a foreground service start.
 */
public final class UpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i == null) return;
            if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) DashService.startAgain(c, "app updated");
            else if (Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) DashService.startAgain(c, "phone restarted");
        } catch (Throwable t) {         // a broadcast must never crash the app
            Log.w(DashService.TAG, "restart broadcast: " + t);
        }
    }
}
