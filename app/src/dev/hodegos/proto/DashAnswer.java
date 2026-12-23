package dev.hodegos.proto;

/** A refusal of the dash ({@link Proto#statusName}, or "DONE:" and a status name for the end of a task) in words, and whether it may pass. */
public final class DashAnswer {
    private DashAnswer() {}

    /** what = "clock", "photo"... */
    public static String words(String status, String what) {
        if (status == null) status = "TIMEOUT";
        if (status.startsWith("DONE:")) status = status.substring(5);
        switch (status) {
            case "TIMEOUT": return "The dash did not answer. Check that the key is on and try again.";
            case "NO_MEMORY": return "The dash says it has no room for this " + what + ".";
            case "BUSY": return "The dash says it is busy. Try again in a moment.";
            case "MOVING": return "The dash refuses while the scooter is moving. Stop first.";
            case "INVALID_STATE": return "The dash cannot take a " + what + " right now. Try again in a moment.";
            case "INVALID_DATA": case "CORRUPT": case "INVALID_LENGTH":
                return "The dash did not accept this " + what + " (it answered \"" + status.toLowerCase(java.util.Locale.US).replace('_', ' ') + "\").";
            default: return "The dash answered \"" + status.toLowerCase(java.util.Locale.US).replace('_', ' ') + "\".";
        }
    }

    /** Statuses that can be different a moment later. */
    public static boolean passing(String status) {
        if (status == null) return true;
        if (status.startsWith("DONE:")) status = status.substring(5);
        return "TIMEOUT".equals(status) || "BUSY".equals(status) || "MOVING".equals(status) || "INVALID_STATE".equals(status);
    }
}
