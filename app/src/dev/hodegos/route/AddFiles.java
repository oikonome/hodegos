package dev.hodegos.route;

import java.util.Collection;

/**
 * Adding map files of the user's own (a build without a store): what became of each file, in words, and whether
 * an add is running. One object for the whole app, not one per screen: the copy goes on when the screen is left,
 * and the next screen has to know about it and gets its result. Plain Java.
 */
public final class AddFiles {
    public enum Result {
        ADDED,
        /** Not named like a map file, or it failed its check. */
        NOT_A_MAP,
        /** No room on the phone for it: nothing is wrong with the file. */
        FULL,
        /** It could not be read or put in place: nothing is known about the file. */
        FAILED
    }

    private boolean running;
    private String note;

    /** False when an add is running already: its half-copied files must be left alone. */
    public synchronized boolean begin() {
        if (running) return false;
        running = true;
        note = null;
        return true;
    }

    public synchronized boolean running() { return running; }

    public synchronized void end(Collection<Result> results) {
        running = false;
        note = words(results);
    }

    /** What the last add came to, once; null when there is nothing (more) to say. */
    public synchronized String takeNote() {
        String n = note;
        note = null;
        return n;
    }

    /** Is there no room for a file of this size? Never for a size that is not known (0 or less). */
    public static boolean tooBig(long size, long freeBytes) { return size > 0 && !Downloads.fits(size, freeBytes); }

    /** "Added 2 map files. 1 file is not a map for Hodegos." */
    public static String words(Collection<Result> results) {
        int[] n = new int[Result.values().length];
        for (Result r : results) n[r.ordinal()]++;
        int added = n[Result.ADDED.ordinal()], bad = n[Result.NOT_A_MAP.ordinal()], full = n[Result.FULL.ordinal()], failed = n[Result.FAILED.ordinal()];
        String s = added == 0 ? "" : added == 1 ? "Added 1 map file. " : "Added " + added + " map files. ";
        if (bad > 0) s += bad == 1 ? "1 file is not a map for Hodegos. " : bad + " files are not maps for Hodegos. ";
        if (full > 0) s += "Not enough storage for " + files(full) + ". Free up space. ";
        if (failed > 0) s += files(failed) + " could not be copied. Try again. ";
        return s.trim();
    }

    private static String files(int n) { return n == 1 ? "1 file" : n + " files"; }
}
