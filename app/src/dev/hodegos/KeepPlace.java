package dev.hodegos;

import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import dev.hodegos.theme.SamePlace;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps a screen reader (and a keyboard) where it was when a screen builds its controls anew after a change.
 * The control the user was at is removed with the others, and TalkBack would start again at the top of the
 * screen; here the new control in its place ({@link SamePlace}) gets the focus. The control is also remembered
 * while a dialog or another screen is in front, because a change made there is drawn before this screen is back.
 * Without a screen reader or a keyboard this does nothing. {@link #say} is for a result whose line is built with the page.
 */
final class KeepPlace {
    /** After a dialog closed TalkBack chooses a place of its own first; ours comes after that. */
    private static final long AFTER_DIALOG_MS = 300;

    private final ViewGroup root;
    /** The control a screen reader was at last, or was just sent to. */
    private View at;
    private boolean running;
    /** Waits to be spoken, or null. */
    private String words;

    /** root = the whole screen, app bar included. */
    KeepPlace(ViewGroup root) {
        this.root = root;
        root.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public boolean onRequestSendAccessibilityEvent(ViewGroup host, View child, AccessibilityEvent e) {
                if (e.getEventType() == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) {
                    View v = focused(host);
                    if (v != null) at = v;
                }
                return super.onRequestSendAccessibilityEvent(host, child, e);
            }
        });
    }

    private boolean reader() {
        AccessibilityManager m = root.getContext().getSystemService(AccessibilityManager.class);
        return m != null && m.isEnabled() && m.isTouchExplorationEnabled();
    }

    /** Run build, which removes controls and adds new ones, and go on at the same place. */
    void keep(Runnable build) {
        boolean reader = reader(), keys = !root.isInTouchMode();
        if (running || !(reader || keys)) { build.run(); return; }
        View spoken = null;
        if (reader) { spoken = focused(root); if (spoken == null) spoken = at; }
        View typed = keys ? root.findFocus() : null;
        List<View> before = stops(root);
        List<String> names = names(before);
        boolean reading = spoken != null && spoken.isAccessibilityFocused();
        int s = indexOf(before, spoken), t = indexOf(before, typed);
        running = true;
        try { build.run(); }
        finally { running = false; }
        if (s < 0 && t < 0) return;
        List<View> after = stops(root);
        List<String> now = names(after);
        if (t >= 0 && !after.contains(before.get(t))) {
            int i = SamePlace.find(names, t, now);
            if (i >= 0) after.get(i).requestFocus();
        }
        if (s >= 0 && !after.contains(before.get(s))) {
            int i = SamePlace.find(names, s, now);
            if (i >= 0) go(after.get(i));
        } else if (s >= 0 && reading && !spoken.isAccessibilityFocused()) go(before.get(s));    // taken off and put back (a map): that drops the focus too
    }

    /** A new page: a screen reader goes on at this control (its title). */
    void start(View v) { if (v != null && reader()) go(v); }

    // lint: moving the focus is what this class is for, and only where the control it was on has been removed or a new page begins
    @android.annotation.SuppressLint("AccessibilityFocus")
    private void go(View v) {
        at = v;
        boolean away = !root.hasWindowFocus();
        later(() -> {
            // what TalkBack chose by itself meanwhile must not count as the user's move
            if (away && v.isShown()) at = v;
            if (at != v || !v.isShown()) return;        // the user is elsewhere by now, or it was built anew again
            v.requestRectangleOnScreen(new Rect(0, 0, v.getWidth(), v.getHeight()), true);
            v.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
        });
    }

    /**
     * Speak a result, after the focus has moved. A live region that is built with its text in it stays silent.
     * Of several that wait for this screen to be in front again, only the last.
     */
    void say(String s) {
        if (s.isEmpty() || !reader()) return;
        boolean waits = words != null;
        words = s;
        if (!waits) later(() -> { String w = words; words = null; root.announceForAccessibility(w); });
    }

    /** Next, or once the dialog or screen in front is gone. */
    private void later(Runnable r) {
        if (root.hasWindowFocus()) { root.post(r); return; }
        root.getViewTreeObserver().addOnWindowFocusChangeListener(new ViewTreeObserver.OnWindowFocusChangeListener() {
            @Override public void onWindowFocusChanged(boolean has) {
                if (!has) return;
                root.getViewTreeObserver().removeOnWindowFocusChangeListener(this);
                root.postDelayed(r, AFTER_DIALOG_MS);
            }
        });
    }

    private static View focused(View v) {
        if (v.isAccessibilityFocused()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) { View f = focused(g.getChildAt(i)); if (f != null) return f; }
        }
        return null;
    }

    /** What a screen reader stops at, in order: a tappable group is one stop, a plain text is one too. */
    private static List<View> stops(ViewGroup g) {
        List<View> l = new ArrayList<>();
        stops(g, l);
        return l;
    }

    private static void stops(ViewGroup g, List<View> l) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View v = g.getChildAt(i);
            if (v.getVisibility() != View.VISIBLE) continue;
            if (v instanceof ViewGroup && !v.isClickable()) stops((ViewGroup) v, l);
            else if (v.isClickable() || v.isFocusable() || !name(v).isEmpty()) l.add(v);
        }
    }

    private static List<String> names(List<View> l) {
        List<String> n = new ArrayList<>();
        for (View v : l) n.add(name(v));
        return n;
    }

    /** The tag where a control has one (its description changes with its value or state), else what it says. */
    private static String name(View v) {
        if (v.getTag() instanceof String) return (String) v.getTag();
        CharSequence s = v.getContentDescription();
        if (s == null && v instanceof TextView) s = ((TextView) v).getText();
        return s == null ? "" : s.toString();
    }

    private static int indexOf(List<View> l, View v) {
        while (v != null) {
            int i = l.indexOf(v);
            if (i >= 0) return i;
            v = v.getParent() instanceof View ? (View) v.getParent() : null;
        }
        return -1;
    }
}
