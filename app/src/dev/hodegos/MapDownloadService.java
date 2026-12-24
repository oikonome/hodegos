package dev.hodegos;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import dev.hodegos.route.Downloads;

/**
 * Keeps the app alive while {@link MapDownloader} works, and shows its progress with a Cancel button. A
 * foreground service of the type "dataSync", started only from the "Offline maps" screen (or the setup
 * wizard) while that is visible; it stops itself when the download ends, stops or is cancelled.
 *
 * Its own service and not the dash service: that one is of the type "connectedDevice", which Android 14 grants
 * only with the Bluetooth permission and a dash to talk to, and it has its own life (Quit, auto-start at key
 * on). Maps must download before a dash is paired, and a download must not keep the dash link alive or end
 * with it. Not restarted by Android after the app was ended: the queue is kept, and opening "Offline maps"
 * goes on with it.
 */
public final class MapDownloadService extends Service {
    static final String ACTION_CANCEL = "dev.hodegos.action.MAPS_CANCEL";
    private static final String CHANNEL = "maps";
    private static final int NOTIFICATION_ID = 10, NOTIFICATION_STOPPED = 11;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable changed = () -> main.post(this::update);
    private boolean foreground, timedOut;
    private String shown = "";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Map downloads", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        } catch (RuntimeException e) {
            Log.w(DashService.TAG, "map download channel: " + e.getClass().getSimpleName());
        }
        MapDownloader.addListener(changed);
    }

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && ACTION_CANCEL.equals(i.getAction())) MapDownloader.cancel(this);
        update();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        MapDownloader.removeListener(changed);
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /**
     * Android 15 limits a "dataSync" foreground service to six hours a day for an app that targets it, calls
     * this when the time is up and ends the app unless the service leaves the foreground within seconds. The
     * download stops with a reason the user sees and keeps its queue. (No @Override: the method is not in
     * older SDKs.)
     */
    public void onTimeout(int startId, int fgsType) {
        Log.w(DashService.TAG, "map download: the system ended the foreground time");
        String why = "Android ended today's download time. Tap Resume later.";
        // said here: this service is gone before the worker has stopped
        if (MapDownloader.status(this).active()) stoppedNotice(why);
        timedOut = true;
        MapDownloader.systemStop(why);
        try {
            if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
        } catch (RuntimeException ignored) {}
        stopSelf();
    }

    private PendingIntent open() {
        return PendingIntent.getActivity(this, 10, new Intent(this, MapsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** It stopped while the user may be elsewhere: say why, once. */
    private void stoppedNotice(String why) {
        try {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_STOPPED, new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat).setContentTitle("Map download stopped")
                    .setContentText(why).setStyle(new Notification.BigTextStyle().bigText(why)).setContentIntent(open()).setAutoCancel(true).setOnlyAlertOnce(true).build());
        } catch (RuntimeException e) {
            Log.w(DashService.TAG, "map download notice: " + e.getClass().getSimpleName());
        }
    }

    /** Main thread. The notification follows the download; when it is over, so is the service. */
    private void update() {
        MapDownloader.Status s = MapDownloader.status(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (!s.active()) {
            if (s.state == MapDownloader.STOPPED && !s.message.isEmpty()) stoppedNotice(s.message);
            if (foreground) { stopForeground(STOP_FOREGROUND_REMOVE); foreground = false; }
            stopSelf();
            return;
        }
        if (timedOut) return;       // queued before onTimeout: it would take the "stopped" notice away and go to the foreground again
        boolean waiting = s.state == MapDownloader.WAITING;
        int pct = Downloads.percent(s.bytesDone, s.bytesTotal);
        String text = waiting ? s.message : s.progress();
        String key = text + "|" + pct;
        if (foreground && key.equals(shown)) return;
        shown = key;
        try {
            PendingIntent cancel = PendingIntent.getService(this, 11, new Intent(this, MapDownloadService.class).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(waiting ? "Map download paused" : "Downloading maps").setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setProgress(100, pct, false).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                    .setCategory(Notification.CATEGORY_PROGRESS).setContentIntent(open())
                    .addAction(new Notification.Action.Builder(null, "Cancel", cancel).build()).build();
            if (!foreground) {
                nm.cancel(NOTIFICATION_STOPPED);
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
                else startForeground(NOTIFICATION_ID, n);
                foreground = true;
            } else nm.notify(NOTIFICATION_ID, n);
        } catch (RuntimeException e) {
            // Android did not let the service go to the foreground (started while no screen was visible): the
            // download goes on for as long as the app lives, and "Offline maps" continues it otherwise
            Log.w(DashService.TAG, "map download in the background: " + e.getClass().getSimpleName());
            if (!foreground) stopSelf();
        }
    }
}
