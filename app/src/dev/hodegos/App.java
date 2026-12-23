package dev.hodegos;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

/**
 * Knows whether one of Hodegos's screens is visible (started): the dash service keeps looking for the dash
 * every 30 s while the user is looking at the app, and backs off only when no screen is.
 * An OpenStreetMap navigation that runs without the dash service keeping its positions coming gets none once the last screen was
 * left and is paused two minutes later, and a paused one goes on when the Navigate screen is opened from its "Navigation paused" notification.
 */
public final class App extends Application implements Application.ActivityLifecycleCallbacks {
    /** Screens between onStart and onStop. Main thread only writes it. */
    private static volatile int started;

    static boolean screenVisible() { return started > 0; }

    @Override
    public void onCreate() {
        super.onCreate();
        registerActivityLifecycleCallbacks(this);
        try { Osm.appStarted(this); }
        catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "app start: " + e.getClass().getSimpleName()); }
    }

    @Override
    public void onActivityStarted(Activity a) {
        try { Perms.forgetGranted(a); }         // back from the phone's settings, maybe
        catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "permissions: " + e.getClass().getSimpleName()); }
        if (started++ == 0) {
            try { DashService.screenShown(); }
            catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "screen shown: " + e); }
            try { Osm.screensShown(); }
            catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "screens shown: " + e.getClass().getSimpleName()); }
        }
    }

    @Override
    public void onActivityStopped(Activity a) {
        if (started > 0) started--;
        // the last screen is gone: a navigation that has no dash service to keep its positions coming is paused, later
        if (started == 0) {
            try { Osm.screensGone(); }
            catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "screens gone: " + e.getClass().getSimpleName()); }
        }
    }

    @Override public void onActivityCreated(Activity a, Bundle b) {}
    @Override
    public void onActivityResumed(Activity a) {
        try {
            Osm.activityResumed(a);
        } catch (RuntimeException e) {
            android.util.Log.w(DashService.TAG, "navigation resume: " + e.getClass().getSimpleName());
        }
    }
    @Override public void onActivityPaused(Activity a) {}
    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
    @Override public void onActivityDestroyed(Activity a) {}
}
