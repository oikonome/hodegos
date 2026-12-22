package dev.hodegos.proto;

/**
 * One file-transfer task on the link at a time. Navigation (a task that stays open for the whole route),
 * face uploads (themes, gallery photo) and any other transfer each claim the gate before they open a
 * task and release it when the task is closed; a second claimant is refused and tells the user who has it.
 * Plain commands (clock, settings, weather data, riding status, forwarded notifications and calls) do not need
 * the gate: they travel on the control session in frames of their own, like the riding-status poll.
 */
public final class LinkGate {
    public static final String NAVIGATION = "navigation", FACES = "faces";

    private String owner;
    /** Somebody else asked for the gate while the current owner held it. */
    private boolean contended;
    private volatile java.util.function.Consumer<String> onRelease;
    private java.util.function.Consumer<String> onOwner;

    /**
     * Called with the new owner (null = free) each time the gate changes hands, under the gate's lock so the
     * calls arrive in order: keep it short and never call back into the gate. The app holds a wake lock
     * while somebody owns the gate.
     */
    public synchronized void setOnOwner(java.util.function.Consumer<String> l) { onOwner = l; }

    private void owner(String who) {
        if (java.util.Objects.equals(owner, who)) return;
        owner = who;
        if (onOwner != null) {
            try { onOwner.accept(who); } catch (RuntimeException ignored) {}
        }
    }

    /**
     * Called (outside the gate's lock, on the releasing thread) with the former owner when the gate becomes free
     * and somebody may be waiting for it: a task that was really open has ended, or a claim was refused while
     * the gate was held. Not called for an owner that only tried to open a task, failed and let go with nobody
     * waiting: a refused navigation BEGIN that is retried must not set off a round of queued uploads each time.
     */
    public void setOnRelease(java.util.function.Consumer<String> l) { onRelease = l; }

    /** True when who now holds the gate (also when it already did). */
    public synchronized boolean claim(String who) {
        if (owner != null && !owner.equals(who)) { contended = true; return false; }
        owner(who);
        return true;
    }

    /** The owner's task has ended: free the gate and tell the listener. */
    public void release(String who) { release(who, true); }

    /**
     * Free the gate. taskEnded = a task that was open on the dash is closed now; false = the owner never got
     * its task open (the listener then hears of it only if somebody was refused meanwhile).
     */
    public void release(String who, boolean taskEnded) {
        boolean tell;
        synchronized (this) {
            if (!who.equals(owner)) return;
            owner(null);
            tell = taskEnded || contended;
            contended = false;
        }
        java.util.function.Consumer<String> l = onRelease;
        if (tell && l != null) l.accept(who);
    }

    /** Who holds the gate, or null. */
    public synchronized String owner() { return owner; }

    /** The link is gone: every task on it is gone too. */
    public synchronized void reset() { owner(null); contended = false; }

    /** Why a claim failed, in words for the user. */
    public static String busyText(String owner) {
        if (NAVIGATION.equals(owner)) return "Navigation is showing on the dash. End the route first, then send again.";
        if (FACES.equals(owner)) return "Another design is being sent. Wait for it to finish.";
        return "The dash is busy.";
    }
}
