package dev.hodegos.proto;

/**
 * Milliseconds for waits and intervals. Unlike System.currentTimeMillis() it never jumps: the phone corrects its
 * clock while the app runs (network time, the user), and a wait measured with that clock would then last as
 * much longer as the clock was set back. Only differences mean something; every value is far above 0, so a
 * time of 0 can stand for "never".
 */
public final class Mono {
    private Mono() {}

    private static final long START = System.nanoTime(), BASE_MS = 30L * 24 * 3_600_000;

    public static long ms() { return BASE_MS + (System.nanoTime() - START) / 1_000_000L; }
}
