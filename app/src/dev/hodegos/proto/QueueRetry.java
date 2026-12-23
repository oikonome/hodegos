package dev.hodegos.proto;

/**
 * When to try a queued design again after a run that left something in the queue. The dash may refuse for reasons
 * that pass (busy, the scooter moving) and does not say when they have: the design goes again after 30 s, 2 min,
 * then every 5 min while the link is up. One timer for all kinds: a run sends everything that is queued.
 */
public final class QueueRetry {
    private final Backoff backoff = new Backoff(30_000, 120_000, 300_000);
    private boolean set;

    /**
     * A run has ended. tried = the queue entry it read, queued = the entry there now (null: none), linkFree = the
     * dash is connected and nothing holds the link. Returns 0 = send the queue now, -1 = no timer (none is needed, or
     * one is running), else set one for this many ms and call {@link #fired} when it goes off.
     */
    public synchronized long afterRun(boolean ok, String tried, String queued, boolean linkFree) {
        if (ok) backoff.reset();
        if (queued == null || !linkFree) return -1;
        if (!queued.equals(tried)) { backoff.reset(); return 0; }
        if (ok || set) return -1;
        set = true;
        return backoff.next();
    }

    /**
     * A design has reached the dash: is the one waiting in the queue (null: none) done with? Yes when it is the same
     * one, or when it already waited as the user tapped Send (before): the later choice counts. One queued while this
     * one was on its way still has to go.
     */
    public static boolean settled(String queued, String sent, String before) {
        return queued == null || queued.equals(sent) || queued.equals(before);
    }

    public synchronized void fired() { set = false; }
}
