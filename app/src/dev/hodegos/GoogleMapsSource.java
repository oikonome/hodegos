package dev.hodegos;

import android.app.Notification;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.content.Context;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import dev.hodegos.nav.NavState;
import dev.hodegos.nav.NavText;
import dev.hodegos.nav.UnitWatch;
import dev.hodegos.proto.Hex;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;

/**
 * Navigation source: Google Maps' ongoing navigation notification, read through notification access.
 *
 * Its shape: package com.google.android.apps.maps, ongoing; extras android.title = distance to the next
 * manoeuvre ("1 mi"), android.text = road name / instruction, android.subText = time left, distance left and
 * arrival ("10 min · 5 mi · 10:00 AM ETA"), large icon = the manoeuvre arrow. The shape depends on the version
 * of Google Maps, so every field is optional and nothing here may throw. Notifications of every other app are
 * ignored here and nothing is stored.
 *
 * One of the consumers of {@link NotificationRouter}, the app's notification listener service.
 */
final class GoogleMapsSource {
    static final String MAPS = "com.google.android.apps.maps", TAG = "HGNAV", SOURCE = "Google Maps";

    private final Context ctx;

    GoogleMapsSource(Context c) { ctx = c; }

    /** Key of the notification we are following, null when not navigating. */
    private String activeKey;
    private byte[] lastIconPixels, lastIconPng;
    /** What the last delivered state was built from: Maps re-posts the same notification often. */
    private String lastSignature;
    /** Does Maps count in miles? As in the last title that had a distance; null until one had. */
    private Boolean miles;
    /** Finds the units {@link NavText} does not know, and the one last reported in the log. */
    private final UnitWatch units = new UnitWatch();
    private String unknownUnit;

    /** A notification was posted or updated (any app: others are ignored). Never throws. */
    void posted(StatusBarNotification sbn) {
        try { handle(sbn); } catch (Throwable t) { Log.w(TAG, "posted: " + t); }
    }

    void removed(StatusBarNotification sbn) {
        try {
            if (sbn == null || !MAPS.equals(sbn.getPackageName())) return;
            if (sbn.getKey().equals(activeKey)) end();
        } catch (Throwable t) {
            Log.w(TAG, "removed: " + t);
        }
    }

    /** The listener lost its connection: navigation can no longer be followed. */
    void stop() {
        try { end(); } catch (Throwable t) { Log.w(TAG, "disconnect: " + t); }
    }

    /** True for the notification that is being shown as navigation. */
    boolean following(String key) { return key != null && key.equals(activeKey); }

    private void end() {
        if (activeKey == null) return;
        activeKey = null;
        lastSignature = null;
        units.reset();
        lastIconPixels = null;
        lastIconPng = null;
        DashService.navUpdate(ctx, NavState.IDLE, SOURCE);
    }

    private static String text(Bundle extras, String key) {
        if (extras == null) return "";
        try {
            CharSequence cs = extras.getCharSequence(key);      // SpannableString in practice: not getString
            return NavText.clean(cs);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void handle(StatusBarNotification sbn) {
        if (sbn == null || !MAPS.equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n == null) return;
        Bitmap icon = largeIcon(n);
        if (!Config.SOURCE_GOOGLE.equals(Config.navSource(ctx))) {
            if (activeKey != null) end();
            return;
        }
        Bundle extras = n.extras;
        String title = text(extras, Notification.EXTRA_TITLE), road = text(extras, Notification.EXTRA_TEXT),
                sub = text(extras, Notification.EXTRA_SUB_TEXT);
        // newer Google Maps: distance and instruction share the title, there is no text, and the trip line has the arrival time only
        NavText.Turn turn = NavText.turn(title, road, false);
        NavText.Trip trip = NavText.parseTrip(sub);
        boolean following = sbn.getKey().equals(activeKey);
        boolean looksLikeNav = Notification.CATEGORY_NAVIGATION.equals(n.category) || turn.meters >= 0 || !trip.isEmpty();
        if (!sbn.isOngoing() || !(following || looksLikeNav)) {
            if (following) end();       // the navigation notification turned into something else (arrived)
            return;
        }
        activeKey = sbn.getKey();
        String unknown = units.seen(title);
        if (unknown != null) {
            turn = NavText.turn(title, road, true);
            if (!unknown.equals(unknownUnit)) DashService.logLine("Google Maps: distance in an unknown unit: " + unknown);
            unknownUnit = unknown;
        }
        NavState s = new NavState();
        s.active = true;
        s.distanceToTurnMeters = turn.meters;
        s.distanceText = turn.distanceText;
        s.nextRoad = turn.road;
        s.eta = trip.eta;
        s.remainingTime = trip.remainingTime;
        int left = progressLeft(extras);
        if (s.remainingTime == null && s.eta != null) {
            // newer Google Maps writes the arrival time only: the time left follows from the clock
            java.util.Calendar now = java.util.Calendar.getInstance();
            s.remainingTime = NavText.timeUntil(s.eta, now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE),
                    android.text.format.DateFormat.is24HourFormat(ctx) ? null : java.text.DateFormatSymbols.getInstance().getAmPmStrings());
            if (!NavText.plausibleTime(s.remainingTime, left)) s.remainingTime = null;
        }
        s.remainingDistance = trip.remainingDistance;
        // the notification does not say where the rider is; the phone's time zone names the country
        s.leftHand = dev.hodegos.geo.DrivingSide.leftZone(java.util.TimeZone.getDefault().getID());
        Boolean inMiles = NavText.inMiles(turn.distanceText);
        if (inMiles != null) miles = inMiles;
        // in the unit the title counts in; at the turn itself, where newer Google Maps' title has no distance, in that
        // of the last title that had one, before the first one in the dash's
        if (s.remainingDistance == null && left >= 0) s.remainingDistance = dev.hodegos.geo.Units.distance(left, miles != null ? miles : Config.dashMiles(ctx));
        s.maneuverPng = iconPng(icon);
        // the time and the distance left can change while the texts stay the same (they come from the clock and the progress bar)
        String signature = title + "\n" + road + "\n" + sub + "\n" + s.remainingTime + "\n" + s.remainingDistance + "\n" + s.leftHand + "\n" + (lastIconPixels == null || s.maneuverPng == null ? "-" : Hex.of(lastIconPixels));
        if (signature.equals(lastSignature) && DashService.navState().active) return;
        lastSignature = signature;
        DashService.navUpdate(ctx, s, SOURCE);
    }

    /**
     * The metres left, from the progress bar of newer Google Maps' notification, where it has one
     * (progressMax = the length of the route in metres, progress = the metres ridden). -1 without such a bar.
     */
    private static int progressLeft(Bundle extras) {
        try {
            String template = extras.getString(Notification.EXTRA_TEMPLATE, "");
            int max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0), done = extras.getInt(Notification.EXTRA_PROGRESS, 0);
            if (!template.endsWith("ProgressStyle") || max < 100 || done < 0 || done > max) return -1;
            return max - done;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- icon

    private Bitmap largeIcon(Notification n) {
        try {
            Icon ic = n.getLargeIcon();
            if (ic != null) {
                Drawable d = ic.loadDrawable(ctx);
                Bitmap b = toBitmap(d);
                if (b != null) return b;
            }
            Object o = n.extras == null ? null : n.extras.get(Notification.EXTRA_LARGE_ICON);
            if (o instanceof Bitmap) return (Bitmap) o;
            if (o instanceof Icon) return toBitmap(((Icon) o).loadDrawable(ctx));
        } catch (Throwable t) {
            Log.w(TAG, "large icon: " + t);
        }
        return null;
    }

    private static Bitmap toBitmap(Drawable d) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable && ((BitmapDrawable) d).getBitmap() != null) return ((BitmapDrawable) d).getBitmap();
        int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : 96, h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : 96;
        if (w > 512 || h > 512) { float k = 512f / Math.max(w, h); w = Math.max(1, (int) (w * k)); h = Math.max(1, (int) (h * k)); }
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        d.setBounds(0, 0, w, h);
        d.draw(new Canvas(b));
        return b;
    }

    /** PNG of the arrow; the same pixels as last time give the same bytes without compressing again. */
    private byte[] iconPng(Bitmap b) {
        if (b == null) return null;
        try {
            Bitmap src = b.getConfig() == Bitmap.Config.ARGB_8888 ? b : b.copy(Bitmap.Config.ARGB_8888, false);
            if (src == null) return null;
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0 || w > 1024 || h > 1024) return null;
            int[] px = new int[w * h];
            src.getPixels(px, 0, w, 0, 0, w, h);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(8 + px.length * 4);
            bb.putInt(w).putInt(h);
            bb.asIntBuffer().put(px);
            byte[] pixels = Hex.md5(bb.array());
            if (lastIconPng != null && Arrays.equals(pixels, lastIconPixels)) return lastIconPng;
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            if (!src.compress(Bitmap.CompressFormat.PNG, 100, o)) return null;
            lastIconPixels = pixels;
            lastIconPng = o.toByteArray();
            return lastIconPng;
        } catch (Throwable t) {
            Log.w(TAG, "icon png: " + t);
            return null;
        }
    }

}
