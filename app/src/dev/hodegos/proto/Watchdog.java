package dev.hodegos.proto;

/**
 * Counts failures in a row. The link is given up after {@code limit} of them (three riding polls without an
 * answer, or three frames the dash never acknowledged), so a dead link is closed and auto-connect takes over
 * instead of the app showing "Connected" for ever. Any success starts the count again.
 */
public final class Watchdog {
    private final int limit;
    private int failed;

    public Watchdog(int limit) { this.limit = Math.max(1, limit); }

    /** One more failure. True when this was the last straw (reported once: the count starts again). */
    public synchronized boolean fail() {
        if (++failed < limit) return false;
        failed = 0;
        return true;
    }

    public synchronized void ok() { failed = 0; }

    public synchronized int failed() { return failed; }
}
