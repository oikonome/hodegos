package dev.hodegos;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Key on: the dash's Bluetooth link to the phone comes up, Android sends ACL_CONNECTED, and Hodegos
 * connects, also when the app was not running (Android may start it for this broadcast, and allows a
 * foreground service to start from it). Only for the saved dash, only when the phone is paired with it (the
 * link also comes up while a dash is being paired: the connect then follows the bond, see Pairing), and not
 * after the user quit or disconnected.
 */
public final class AclReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i == null || !BluetoothDevice.ACTION_ACL_CONNECTED.equals(i.getAction())) return;
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String last = Config.lastDash(c);
            if (d == null || last == null || !last.equals(d.getAddress())) return;
            if (!Config.flag(c, Config.SETUP_DONE) || !DashService.hasBtPermission(c)) return;
            if (d.getBondState() != BluetoothDevice.BOND_BONDED) return;
            DashService.dashLinkUp(c);
        } catch (Throwable t) {         // a broadcast must never crash the app
            Log.w(DashService.TAG, "dash link broadcast: " + t);
        }
    }
}
