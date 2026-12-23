package dev.hodegos.nav;

/**
 * Is the word after the number in a title a unit of distance that {@link NavText} does not know, or part of an address
 * ("42 Broadway")? A distance counts down: the word is a unit once it came with three numbers, each lower than the one
 * before. Only such a word may be written to the log. Forgets everything when a navigation ends. Plain Java.
 */
public final class UnitWatch {
    static final int TIMES = 3;

    private String word, unit;
    private double last;
    private int lower;

    /** A title was shown. Returns its unit word when it has one that is not known and surely is a unit, else null. */
    public String seen(String title) {
        String[] u = NavText.unknownUnit(title);
        if (u == null) return null;
        double v;
        try { v = NavText.number(u[0], true); } catch (RuntimeException e) { return null; }
        if (!u[1].equals(word)) { word = u[1]; lower = 1; }
        else if (v < last) lower++;
        else if (v > last) lower = 1;
        last = v;
        if (lower >= TIMES) unit = word;
        return word.equals(unit) ? unit : null;
    }

    public void reset() { word = unit = null; lower = 0; }
}
