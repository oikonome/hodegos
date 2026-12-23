package dev.hodegos.theme;

import java.util.List;

/**
 * A screen (or a part of it) was built anew: which control stands where the user was? Controls are known by
 * name only, in the order a screen reader goes through them. Pure Java: the views are KeepPlace's business.
 */
public final class SamePlace {
    private SamePlace() {}

    /**
     * Index in after of what the user was at (before.get(at)): the control of the same name (of several with that
     * name, the same one in order); when it is gone, what now follows the nearest control before it that is still
     * there. -1 when there is nothing to go to.
     */
    public static int find(List<String> before, int at, List<String> after) {
        if (at < 0 || at >= before.size() || after.isEmpty()) return -1;
        int same = nth(after, before.get(at), count(before, at), true);
        if (same >= 0) return same;
        for (int i = at - 1; i >= 0; i--) {
            int near = nth(after, before.get(i), count(before, i), false);
            if (near >= 0) return Math.min(near + 1, after.size() - 1);
        }
        return 0;
    }

    /** How many entries up to and including at have its name. */
    private static int count(List<String> l, int at) {
        int n = 0;
        for (int i = 0; i <= at; i++) if (l.get(i).equals(l.get(at))) n++;
        return n;
    }

    /** Index of the n-th entry of that name; with fewer of them the last one (orLast) or -1. */
    private static int nth(List<String> l, String name, int n, boolean orLast) {
        int last = -1;
        for (int i = 0; i < l.size(); i++) {
            if (!l.get(i).equals(name)) continue;
            last = i;
            if (--n == 0) return i;
        }
        return orLast ? last : -1;
    }
}
