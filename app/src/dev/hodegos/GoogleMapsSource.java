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
        String[] parts = NavText.splitTitle(title);
        String distTitle = parts != null ? parts[0] : title;
        int meters = NavText.parseDistanceMeters(distTitle);
        NavText.Trip trip = NavText.parseTrip(sub);
        boolean following = sbn.getKey().equals(activeKey);
        boolean looksLikeNav = Notification.CATEGORY_NAVIGATION.equals(n.category) || meters >= 0 || !trip.isEmpty();
        if (!sbn.isOngoing() || !(following || looksLikeNav)) {
            if (following) end();       // the navigation notification turned into something else (arrived)
            return;
        }
        activeKey = sbn.getKey();
        NavState s = new NavState();
        s.active = true;
        s.distanceToTurnMeters = meters;
        s.distanceText = meters >= 0 ? distTitle : null;
        // with no distance in the title (rerouting, searching for GPS, ...) the title is the message to show; at the
        // turn itself newer Google Maps drops the distance ("Turn right onto Mill Rd"): the road is taken from that too
        s.nextRoad = !road.isEmpty() ? road : parts != null ? NavText.roadOf(parts[1]) : meters < 0 && !title.isEmpty() ? NavText.roadOf(NavText.startRoad(title)) : null;
        s.eta = trip.eta;
        s.remainingTime = trip.remainingTime;
        if (s.remainingTime == null && s.eta != null) {
            // newer Google Maps writes the arrival time only: the time left follows from the clock
            java.util.Calendar now = java.util.Calendar.getInstance();
            s.remainingTime = NavText.timeUntil(s.eta, now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE));
        }
        s.remainingDistance = trip.remainingDistance;
        if (s.remainingDistance == null) s.remainingDistance = progressLeft(extras, distTitle);
        s.maneuverPng = iconPng(icon);
        String signature = title + "\n" + road + "\n" + sub + "\n" + (lastIconPixels == null || s.maneuverPng == null ? "-" : Hex.of(lastIconPixels));
        if (signature.equals(lastSignature) && DashService.navState().active) return;
        lastSignature = signature;
        DashService.navUpdate(ctx, s, SOURCE);
    }

    /**
     * The distance left, from the progress bar of newer Google Maps' notification, where it has one
     * (progressMax = the length of the route in metres, progress = the metres ridden). Null without such a bar.
     * Written in the unit the title counts in.
     */
    private static String progressLeft(Bundle extras, String distTitle) {
        try {
            String template = extras.getString(Notification.EXTRA_TEMPLATE, "");
            int max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0), done = extras.getInt(Notification.EXTRA_PROGRESS, 0);
            if (!template.endsWith("ProgressStyle") || max < 100 || done < 0 || done > max) return null;
            Boolean miles = NavText.inMiles(distTitle);
            if (miles == null) miles = "US".equals(java.util.Locale.getDefault().getCountry());
            return dev.hodegos.geo.Units.distance(max - done, miles);
        } catch (RuntimeException e) {
            return null;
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
