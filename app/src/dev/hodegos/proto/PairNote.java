package dev.hodegos.proto;

/** The line under "Pair your dash" that says what a tap there is doing, and when it stops being true. Plain Java. */
public final class PairNote {
    private PairNote() {}

    public static final String BLUETOOTH_OFF = "Bluetooth is off.", LOCATION_OFF = "Location is off.";
    private static final String CONNECTING = "Connecting\u2026";
    /** The dash service may take this long to start and take a connect on. */
    public static final long START_MS = 5000;

    /** "Using MyDash. Connecting...": shown until that connect has ended. */
    public static String connecting(String what) { return what + ". " + CONNECTING; }

    public static boolean isConnecting(String note) { return note != null && note.endsWith(CONNECTING); }

    /**
     * The note to show now, null when it is over (the page then says what is saved).
     *
     * @param connectPending a connect is waiting its turn or under way
     * @param ageMs          since the note was made
     */
    public static String current(String note, boolean bluetoothOn, boolean locationOn, boolean connectPending, long ageMs) {
        if (note == null || note.isEmpty()) return null;
        if (note.equals(BLUETOOTH_OFF)) return bluetoothOn ? null : note;
        if (note.equals(LOCATION_OFF)) return locationOn ? null : note;
        return isConnecting(note) && !connectPending && ageMs >= START_MS ? null : note;
    }

    private static final String NO_ANSWER = "No answer from ";

    /**
     * {@link #current}, and what to say when the connect to a device that may not be a dash has failed.
     *
     * @param unproven  name of the picked device when it does not look like a dash and has not answered as one, else null
     * @param connected the dash is connected
     */
    public static String next(String note, String unproven, boolean connected, boolean bluetoothOn, boolean locationOn, boolean connectPending, long ageMs) {
        if (connected && note != null && note.startsWith(NO_ANSWER)) return null;
        String now = current(note, bluetoothOn, locationOn, connectPending, connected ? Long.MAX_VALUE : ageMs);
        boolean failed = now == null && !connected && isConnecting(note);
        return failed && unproven != null ? NO_ANSWER + unproven + ". Turn the key on and pick it again, or pick another." : now;
    }
}
