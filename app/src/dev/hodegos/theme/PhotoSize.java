package dev.hodegos.theme;

/** How far a picture is reduced while it is read. */
public final class PhotoSize {
    private PhotoSize() {}

    /** The dash's screen, and the longest side a phone's graphics chip is sure to draw. */
    private static final int SCREEN = 480, LONGEST = 4096;

    /**
     * The power of two a w x h picture is divided by so that its longer side is at most maxSide. A panorama or a long
     * screenshot is divided less, so that its shorter side still fills the dash's screen, as long as it takes no more
     * memory than a maxSide x maxSide picture. small = memory ran out before: only maxSide counts.
     */
    public static int sample(int w, int h, int maxSide, boolean small) {
        int s = 1, longer = Math.max(w, h), shorter = Math.min(w, h);
        while (longer / s > maxSide) {
            if (!small && shorter / (s * 2) < SCREEN && longer / s <= LONGEST && (long) (w / s) * (h / s) <= (long) maxSide * maxSide) break;
            s *= 2;
        }
        return s;
    }
}
