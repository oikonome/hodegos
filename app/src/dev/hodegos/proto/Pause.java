package dev.hodegos.proto;

/**
 * A wait that another thread can end at once: the pause between two socket connects, the delay before a
 * connect that was asked for "in 3 s". Unlike Thread.sleep it needs no interrupt (the waiting thread may be
 * one of an executor's), and a cancel that comes before the wait makes the wait return immediately.
 * Once cancelled it stays cancelled.
 */
public final class Pause {
    private boolean cancelled;

    /** Wait up to ms. True when the time passed, false when cancelled (before or during the wait) or interrupted. */
    public synchronized boolean sleep(long ms) {
        long end = System.nanoTime() + ms * 1_000_000L;
        try {
            while (!cancelled) {
                long left = (end - System.nanoTime()) / 1_000_000L;
                if (left <= 0) return true;
                wait(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    public synchronized void cancel() {
        cancelled = true;
        notifyAll();
    }

    public synchronized boolean isCancelled() { return cancelled; }
}
