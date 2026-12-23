package dev.hodegos;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * The alarm behind the dash service's auto-connect timer. That timer is an executor, whose clock stands
 * still while the phone sleeps; each of its waits is backed by an inexact alarm, and when one goes off the
 * service runs the try at once. Not exported: only the app's own alarm reaches it. Does nothing when the
 * service is not running ({@link AclReceiver} is what starts it at key on). The weather's timer has such an
 * alarm too, while the dash is connected.
 */
public final class AutoAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        try {
            if (i == null) return;
            if (DashService.ACTION_AUTO_ALARM.equals(i.getAction())) DashService.autoAlarm(c);
            else if (DashService.ACTION_WEATHER_ALARM.equals(i.getAction())) WeatherFeed.alarm(c);
        } catch (Throwable t) {         // a broadcast must never crash the app
            Log.w(DashService.TAG, "alarm: " + t);
        }
    }
}
