package dev.hodegos.proto;

/**
 * What to do when Android says that the dash's Bluetooth link came up (key on): try to connect, and when.
 * Our own tries bring that link up too, so an event during or right after one may be only its echo; or it is the
 * key, turned on just then, in front of a dash that refuses connects for its first few seconds. The two cannot be
 * told apart, so both get another try, but not more than MAX in WINDOW_MS: a dash that is in range and keeps
 * refusing must not be tried in circles. An event with no try near it is counted apart from those, with the same
 * limit: a dash that has just refused a few of our own tries is still tried at once when its key is turned on.
 */
public final class LinkUps {
    public static final long KICK_MS = 1500, AGAIN_MS = 3000, ECHO_MS = 3000, WINDOW_MS = 10 * 60_000L;
    public static final int MAX = 3;

    /** How often a try was given within WINDOW_MS. */
    private static final class Count {
        long since;
        int kicks;

        long next(long now, long delayMs) {
            if (now - since > WINDOW_MS) { kicks = 0; since = now; }
            return ++kicks > MAX ? -1 : delayMs;
        }
    }

    private final Count echoes = new Count(), keys = new Count();
    private boolean missed;

    /**
     * The link came up. autoTry = an automatic try is running: the event is kept for {@link #tryEnded}.
     * msSinceTry = since the last try ended (&lt; 0: none yet). Returns in how many ms to try, -1 = not now.
     */
    public synchronized long up(long now, boolean autoTry, long msSinceTry) {
        if (autoTry) { missed = true; return -1; }
        return msSinceTry >= 0 && msSinceTry < ECHO_MS ? echoes.next(now, AGAIN_MS) : keys.next(now, KICK_MS);
    }

    /** An automatic try has ended. settled = it connected, or another try is on its way anyway. Returns as {@link #up}. */
    public synchronized long tryEnded(long now, boolean settled) {
        boolean again = missed && !settled;
        missed = false;
        return again ? echoes.next(now, AGAIN_MS) : -1;
    }

    /** A connect worked, or the user opened the app: the counts start over. */
    public synchronized void reset() { echoes.kicks = keys.kicks = 0; }
}
