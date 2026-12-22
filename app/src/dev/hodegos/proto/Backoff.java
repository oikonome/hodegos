package dev.hodegos.proto;

/**
 * A retry schedule: each failed try waits longer than the one before, up to the last step, which repeats.
 * Used for auto-connect (30 s, 60 s, 2 min, then every 5 min) and for re-opening a navigation task the dash
 * refused (2 s, 5 s, 15 s, then every 30 s). Not thread-safe by itself: callers use it from one thread or
 * under their own lock.
 */
public final class Backoff {
    private final long[] steps;
    private int next;

    public Backoff(long... stepsMs) {
        if (stepsMs.length == 0) throw new IllegalArgumentException("no steps");
        steps = stepsMs.clone();
    }

    /** How long to wait before the next try; moves on to the following step (the last one repeats). */
    public synchronized long next() {
        long d = steps[next];
        if (next < steps.length - 1) next++;
        return d;
    }

    /** Something changed (the dash's Bluetooth link came up, the app was opened, a try worked): start over with the first step. */
    public synchronized void reset() { next = 0; }

    /** The wait next() would return, without moving on. */
    public synchronized long peek() { return steps[next]; }
}
