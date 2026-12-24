package dev.hodegos.proto;

/**
 * Small yes/no decisions of the app, kept free of Android types so tools/selftest.sh covers them: when
 * auto-connect may try and how long it waits, when a denied permission counts as "Android no longer asks",
 * how often a failed service start is tried again.
 */
public final class Policy {
    private Policy() {}

    /**
     * A permission request that comes back denied this fast was answered by Android itself, without showing
     * its question: a person cannot read and tap a dialog in that time.
     */
    public static final long NO_DIALOG_MS = 350;
    /** This many denials in a row with nothing to explain count as "Android no longer asks", however slowly they came back. */
    public static final int DENIALS_BLOCKED = 2;
    /**
     * With no screen of the app visible and the auto-connect timer at its longest wait, the backup alarm (the
     * only thing that runs a try while the phone sleeps) goes off no sooner than this after the last try.
     */
    public static final long ALARM_CAPPED_MIN_MS = 15 * 60_000L;
    /** While Android refuses to start the dash service, a navigation update asks again at most this often. */
    public static final long START_RETRY_MS = 60_000;

    /** Android connects an allowed notification listener within seconds, after a crash of the app within about ten. */
    public static final long LISTENER_SILENT_MS = 20_000;

    /** Tell the user to switch notification access off and on? It is allowed, but Android has left the listener unconnected this long. */
    public static boolean listenerSilent(boolean connected, boolean allowed, long msSinceNoticed) {
        return allowed && !connected && msSinceNoticed >= LISTENER_SILENT_MS;
    }

    // ---------------------------------------------------------------- setup wizard

    /** After the user was sent to a system dialog or settings page, the wizard looks this often, for this long, whether what it shows has changed. */
    public static final long WIZARD_POLL_MS = 500, WIZARD_POLL_FOR_MS = 10_000;

    /** Look again? Android can report a grant (notification access above all) a moment after its dialog has closed. */
    public static boolean wizardPollOn(long msSinceAsked) { return msSinceAsked >= 0 && msSinceAsked < WIZARD_POLL_FOR_MS; }

    /**
     * Is the wizard's fixed bottom button the step's own action ("Allow", "Scan for my dash") instead of
     * "Next"? While the action is still needed and the user has not tried it yet on this step. After one try
     * (a "no" in Android's dialog) the button is "Next" again: nothing here has to be granted to go on, and the
     * action stays on the page, right under the title.
     */
    public static boolean wizardBottomIsAction(boolean actionNeeded, boolean triedOnce) { return actionNeeded && !triedOnce; }

    /**
     * The one closing line of the wizard's Permissions step, "" while something required is still missing (the
     * Allow button and the chips say that). Required = Bluetooth and notifications; location is optional.
     * Exactly one line, and it never says "all allowed" under a "Not allowed" chip.
     */
    public static String permissionsVerdict(boolean requiredMissing, boolean preciseLocation, boolean anyLocation, boolean locationAskable) {
        if (requiredMissing) return "";
        if (preciseLocation) return "All allowed.";
        String set = "Bluetooth and notifications are allowed. ";
        if (anyLocation) return set + "Location is approximate.";
        if (locationAskable) return set + "Location is optional.";
        return set + "Location is not allowed. You can allow it later in the phone's settings.";
    }

    /**
     * Weather: does "Phone's location" start out chosen instead of a typed city? When the phone's location is
     * allowed and the user has chosen neither a source nor a city yet. A choice the user made is never changed.
     */
    public static boolean weatherStartsWithPhone(boolean sourceChosen, boolean cityChosen, boolean locationAllowed) {
        return !sourceChosen && !cityChosen && locationAllowed;
    }

    // ---------------------------------------------------------------- connecting

    /**
     * May auto-connect open a link to the saved dash now? Only to a dash the phone is paired with (a connect
     * to one that is not starts a pairing of its own), never while the user is pairing in this app, and never
     * while a connect the user asked for is waiting its few seconds after bonding: that one must be the first
     * to reach the dash.
     */
    public static boolean autoConnectAllowed(boolean bonded, boolean pairingInProgress, boolean manualConnectQueued) {
        return bonded && !pairingInProgress && !manualConnectQueued;
    }

    /**
     * Has Android stopped asking for a permission? Only when the request was denied, Android has nothing to
     * explain (it says that both before the first request and after "don't ask again") and the answer came
     * back without a dialog having been on the screen. A dialog the user dismissed (back, a tap outside)
     * also returns "denied, nothing to explain", but only after the user had time to do that: not blocked.
     * msSinceRequest &lt; 0 = not known when the request was made (the screen was rebuilt meanwhile): not blocked.
     */
    public static boolean permissionBlocked(boolean granted, boolean rationale, long msSinceRequest) {
        return !granted && !rationale && msSinceRequest >= 0 && msSinceRequest < NO_DIALOG_MS;
    }

    /**
     * How many requests for a permission in a row have now come back "denied, nothing to explain": one more
     * than before, or none after a grant or once Android has something to explain (it then still asks).
     */
    public static int permissionDenials(boolean granted, boolean rationale, int before) {
        return granted || rationale ? 0 : Math.max(0, before) + 1;
    }

    /**
     * The same question with the second sign: the fast answer above, or the DENIALS_BLOCKED-th such denial in
     * a row (denialsInARow = permissionDenials() of this answer). The fast answer alone misses a phone that
     * takes longer than NO_DIALOG_MS to say no; without the count its button would then do nothing for ever.
     * Two dialogs dismissed in a row also end here: the settings page is then offered instead of a third.
     */
    public static boolean permissionBlocked(boolean granted, boolean rationale, long msSinceRequest, int denialsInARow) {
        return permissionBlocked(granted, rationale, msSinceRequest) || !granted && !rationale && denialsInARow >= DENIALS_BLOCKED;
    }

    /** With no dash and no screen of the app visible, the dash service stays this long, then stops until key on. */
    public static final long REST_AFTER_MS = 3 * 60_000L;
    /** The same when the link went because Bluetooth was switched off: the key may still be on, and only the running service hears Bluetooth come back. */
    public static final long REST_BLUETOOTH_OFF_MS = 30 * 60_000L;

    /** How long the service stays without the dash. lostToBluetoothOff: the last link ended with Bluetooth off, and it has not come on since. */
    public static long restAfterMs(boolean lostToBluetoothOff) { return lostToBluetoothOff ? REST_BLUETOOTH_OFF_MS : REST_AFTER_MS; }

    /**
     * Should the dash service stop now? Yes once the dash has been away for afterMs ({@link #restAfterMs}; idleMs: since it was
     * last connected or last gave a sign of life), unless a screen of the app is visible or something still
     * needs the service (busy: a pairing, a connect the user asked for, a navigation of the app's own that runs or can still go on by itself).
     * The dash's Bluetooth link coming up at key on starts the service again.
     */
    public static boolean rest(long idleMs, long afterMs, boolean screenVisible, boolean busy) {
        return !screenVisible && !busy && idleMs >= afterMs;
    }

    /**
     * How long from now the alarm behind an auto-connect wait of timerDelayMs should go off (before the
     * caller's own slack). Normally the same time. With no screen visible and the wait at the schedule's cap
     * (capMs), not before ALARM_CAPPED_MIN_MS: a sleeping phone is then woken for a try at most every 15 minutes.
     */
    public static long autoAlarmDelayMs(long timerDelayMs, boolean screenVisible, long capMs) {
        return !screenVisible && timerDelayMs >= capMs ? Math.max(timerDelayMs, ALARM_CAPPED_MIN_MS) : timerDelayMs;
    }

    /**
     * The alarm behind the auto-connect timer's next tick, -1 = none. While a try can do something (tryUseful), as
     * {@link #autoAlarmDelayMs}. While it cannot (Bluetooth off, "Disconnect", the dash not paired) nothing needs to
     * wake the phone but the look whether the service may stop: one alarm at that moment (toRestMs from now), or the
     * service and its notice would stay for as long as the phone sleeps. That moment already past with a screen
     * visible: the next tick, for the phone may be locked before it.
     */
    public static long tickAlarmMs(boolean tryUseful, long timerDelayMs, boolean screenVisible, long capMs, long toRestMs) {
        if (tryUseful) return autoAlarmDelayMs(timerDelayMs, screenVisible, capMs);
        if (toRestMs > 0) return Math.max(timerDelayMs, toRestMs);
        return screenVisible ? timerDelayMs : -1;
    }

    /**
     * The wait before the next automatic connect try: the first step of the schedule for as long as one of the
     * app's screens is visible (the user is looking at "Waiting"), else the back-off's next step. The back-off
     * does not move while a screen is visible and goes on from where it was once none is.
     */
    public static long autoRetryDelayMs(boolean screenVisible, long firstStepMs, Backoff backoff) {
        return screenVisible ? firstStepMs : backoff.next();
    }

    /**
     * Should a navigation update try to start the dash service? Always when no start has failed; while a start
     * error is showing, once per START_RETRY_MS (lastTryAt = 0: never tried).
     */
    public static boolean mayRetryStart(boolean startErrorSet, long now, long lastTryAt) {
        return !startErrorSet || lastTryAt == 0 || now - lastTryAt >= START_RETRY_MS;
    }

    /**
     * The start error is set to what it was (now = was). Is the notification about a failed start to be taken away
     * all the same? Once per process, when there is no error: Android keeps the notification an earlier process
     * of the app left, and this process does not know of it.
     */
    public static boolean startNoticeStale(String was, String now, boolean clearedBefore) {
        return now.isEmpty() && was.isEmpty() && !clearedBefore;
    }

    // ---------------------------------------------------------------- foreground service and location type

    /**
     * Should a start of the dash service call startForeground now, instead of only updating its notification?
     * Android 12 and later look again at each startForeground whether the app may use the position "while in
     * use": called with no screen visible, the type "location" is lost (silently on 12 and 13, with an error
     * on 14), which would end the positions of a ride in progress. So: always when the service is not in the
     * foreground yet or the start promised one (startForegroundService); otherwise only when the type may be
     * taken on now ({@link #mayTakeLocation}: a screen is visible, as a rule) and there is a type to change (take
     * "location" on, take it on again where it is not sure, or drop it).
     */
    public static boolean callStartForeground(boolean owed, boolean inForeground, boolean mayTake, boolean wantsLocation,
                                              boolean holdsLocation, boolean locationSure) {
        if (owed || !inForeground) return true;
        if (!mayTake) return false;
        return wantsLocation != holdsLocation || (wantsLocation && !locationSure);
    }

    /**
     * Should the dash service have the type "location"? For the parked spot always (parkedSpot: it is on and
     * location is allowed). For a navigation (active or paused) only with a screen visible, or when the service
     * holds the type already: with no screen Android would grant it only through the "all the time" permission,
     * which is there for the parked spot alone.
     */
    public static boolean wantsLocation(boolean parkedSpot, boolean navigation, boolean screenVisible, boolean holdsLocation) {
        return parkedSpot || (navigation && (screenVisible || holdsLocation));
    }

    /**
     * Is the type "location" a sure one: will Android go on handing out positions with no screen visible, also without
     * the "all the time" permission? Only when the service got it (granted) while a screen of the app was visible. A
     * call from the background that Android let pass (up to 13, or because "all the time" is allowed) is not.
     */
    public static boolean locationSure(boolean granted, boolean screenVisible) { return granted && screenVisible; }

    /** Android 10 is the first that asks for the type "location" (and has "all the time"); before it a running service is enough. */
    private static final int SDK_LOCATION_TYPE = 29;

    /**
     * May a navigation use the phone's position now? With a screen visible, or while the dash service runs and
     * holds the type "location" for sure ({@link #locationSure}). There is no parameter for "all the time" on purpose:
     * that permission is for the parked spot only.
     */
    public static boolean navigationMayRead(boolean screenVisible, boolean serviceRuns, int sdk, boolean locationSure) {
        return screenVisible || (serviceRuns && (sdk < SDK_LOCATION_TYPE || locationSure));
    }

    /** The same for the parked spot, with no screen visible: here location allowed "all the time" (always) counts too. */
    public static boolean parkedSpotMayRead(boolean serviceRuns, int sdk, boolean locationSure, boolean always) {
        return serviceRuns && (always || navigationMayRead(false, true, sdk, locationSure));
    }

    /**
     * May the service take the type "location" on now? With a screen visible; with none only for the parked spot
     * with location allowed "all the time" (parkedAlways), and only while the type is not held yet.
     */
    public static boolean mayTakeLocation(boolean screenVisible, boolean parkedAlways, boolean holdsLocation) {
        return screenVisible || (parkedAlways && !holdsLocation);
    }

    /**
     * startForeground with the type "location" was refused. Keep what the service holds (only refresh the
     * notification) when it holds that type already and owes Android nothing; else fall back to the call
     * without the type, which is what a start from the background needs.
     */
    public static boolean keepTypesAfterRefusal(boolean holdsLocation, boolean inForeground, boolean owed) {
        return holdsLocation && inForeground && !owed;
    }

    // ---------------------------------------------------------------- a navigation without positions

    /**
     * No position for GPS_WAIT_MS: the phone says "Waiting for GPS". For GPS_DASH_WAIT_MS: the dash says so too
     * (until then it keeps the last instruction: a tunnel). For NO_SIGNAL_PAUSE_MS, or NO_SIGNAL_PAUSE_LINKED_MS
     * while the dash is connected (the key is on: a ferry, a long tunnel jam): the navigation is paused.
     */
    public static final long GPS_WAIT_MS = 60_000, GPS_DASH_WAIT_MS = 5 * 60_000L, NO_SIGNAL_PAUSE_MS = 20 * 60_000L,
            NO_SIGNAL_PAUSE_LINKED_MS = 60 * 60_000L;
    /**
     * A navigation that has not moved further than IDLE_MOVE_M for IDLE_PAUSE_MS is paused (fuel, lunch), with
     * the dash connected after IDLE_PAUSE_LINKED_MS. A paused one is forgotten after PAUSED_END_MS.
     */
    public static final long IDLE_PAUSE_MS = 45 * 60_000L, IDLE_PAUSE_LINKED_MS = 120 * 60_000L, PAUSED_END_MS = 12 * 3_600_000L;
    public static final double IDLE_MOVE_M = 100;
    /**
     * The navigation's wake lock: held for WAKE_HOLD_MS and taken again every WAKE_RENEW_MS by the watch for as
     * long as the navigation is active, so the watch (a timer that stands still while the phone sleeps) always
     * reaches its thresholds. Behind it an alarm on the elapsed-time clock, set again at every renewal for
     * WATCH_ALARM_MS later: should the watch stand still all the same, the alarm wakes the phone and runs it.
     */
    public static final long WAKE_HOLD_MS = 30 * 60_000L, WAKE_RENEW_MS = 5 * 60_000L, WATCH_ALARM_MS = 10 * 60_000L;
    /**
     * With no screen and no dash service that keeps its positions coming, a navigation is paused after this (the user
     * may be in the phone's Location settings). Until then it gets no positions either.
     */
    public static final long NO_BACKGROUND_GRACE_MS = 2 * 60_000L;
    public static final int GPS_OK = 0, GPS_WAITING = 1, GPS_WAITING_DASH = 2, GPS_PAUSE = 3;

    /**
     * What to do about the time since the last position (or since the start, with none yet). Not while
     * "Arrived" shows. linked = the dash is connected.
     */
    public static int gpsWatch(long msSinceFix, boolean arrived, boolean linked) {
        if (arrived || msSinceFix < GPS_WAIT_MS) return GPS_OK;
        if (msSinceFix >= (linked ? NO_SIGNAL_PAUSE_LINKED_MS : NO_SIGNAL_PAUSE_MS)) return GPS_PAUSE;
        return msSinceFix >= GPS_DASH_WAIT_MS ? GPS_WAITING_DASH : GPS_WAITING;
    }

    /** Has the navigation stood still for too long? msSinceMoved = since the position last left the IDLE_MOVE_M circle. */
    public static boolean idleTooLong(long msSinceMoved, boolean linked) { return msSinceMoved >= (linked ? IDLE_PAUSE_LINKED_MS : IDLE_PAUSE_MS); }

    /**
     * Has the phone left the IDLE_MOVE_M circle? Only when the distance is more than the position itself may be off
     * (accuracyM, 0 = not given): a stray position in a house must not start the count again all night.
     */
    public static boolean idleMoved(double distanceM, double accuracyM) { return distanceM > IDLE_MOVE_M + Math.max(0, accuracyM); }

    /** Take the wake lock again? lastAt = when it was last taken (same clock as now). */
    public static boolean renewWake(long now, long lastAt) { return now - lastAt >= WAKE_RENEW_MS; }

    /** Is a navigation paused at pausedAt (elapsed-time clock) too old to take up again? */
    public static boolean pauseExpired(long now, long pausedAt) { return now - pausedAt >= PAUSED_END_MS; }

    /** A pause older than this no longer goes on by itself (key on, link up): only "Resume" takes it up again. */
    public static final long AUTO_RESUME_MAX_MS = 3 * 3_600_000L;

    /**
     * May a paused navigation go on by itself when the dash connects or the key is switched on? Only when the
     * pause is younger than AUTO_RESUME_MAX_MS (later it is another ride) and Android hands out positions right
     * now without the "all the time" permission (that one is for the parked spot only): a screen of the app is
     * visible, or the dash service took the "location" type on while one was (serviceLocation). Otherwise it
     * waits for "Resume", which opens a screen and has the whole PAUSED_END_MS.
     */
    public static boolean autoResume(boolean paused, long pausedForMs, boolean screenVisible, boolean serviceLocation) {
        return paused && pausedForMs < AUTO_RESUME_MAX_MS && (screenVisible || serviceLocation);
    }

    /** A plan left on the Navigate screen without Start counts this long after the screen was last visible. */
    public static final long PLAN_FRESH_MS = 10 * 60_000L;

    /**
     * Does a new destination planned on the Navigate screen keep a paused navigation from going on by itself? While
     * that screen is visible, and for PLAN_FRESH_MS after (the phone went into a pocket); later the plan no longer counts.
     */
    public static boolean planHoldsResume(boolean plan, boolean screenVisible, long sinceVisibleMs) {
        return plan && (screenVisible || sinceVisibleMs < PLAN_FRESH_MS);
    }

    /**
     * Can a paused navigation still go on by itself, now or later? Only so long does the dash service stay for it
     * ({@link #rest}): a pause that waits for "Resume" needs no service. there = {@link #pausedThere} at the pause.
     */
    public static boolean mayAutoResume(boolean paused, boolean there, long pausedForMs) {
        return paused && !there && pausedForMs < AUTO_RESUME_MAX_MS;
    }

    /** A navigation paused with no more than this to go was over: the rider had parked (a garage hides the last metres from the GPS). */
    public static final double PAUSED_THERE_M = 300;

    /**
     * Was the navigation over in all but name when it paused? Then it does not go on by itself at the next key on,
     * which would lead the rider back to the place just left; Resume still takes it up. routeLeftM = metres of
     * route left, below 0 with no route; directM = from the last position to the destination, NaN with none.
     */
    public static boolean pausedAtDestination(double routeLeftM, double directM) {
        return (routeLeftM >= 0 && routeLeftM <= PAUSED_THERE_M) || directM <= PAUSED_THERE_M;
    }

    /** Key off this long with the destination all but reached: the rider was there (a gate or a red light is shorter). */
    public static final long PARKED_THERE_MS = 5 * 60_000L;

    /** Was the rider parked at the destination? thereAt = the key-off time (elapsed-time clock) when {@link #pausedAtDestination} held then, else 0. */
    public static boolean parkedThere(long thereAt, long now) { return thereAt != 0 && now - thereAt >= PARKED_THERE_MS; }

    /**
     * Key on: is a navigation that still runs over? Only with the last position still there (thereNow): thereAt
     * is also set by a link that drops with the key on, and that rider may have gone past and be far on by now.
     */
    public static boolean overAtKeyOn(boolean thereNow, long thereAt, long now) { return thereNow && parkedThere(thereAt, now); }

    /** At the pause: only Resume takes it up again. The phone may have walked away from the scooter parked there. */
    public static boolean pausedThere(boolean thereNow, long thereAt, long now) { return thereNow || parkedThere(thereAt, now); }

    /** The riding poll's speed (km/h) from which the scooter is clearly riding, not being pushed or a sensor twitch. */
    public static final int RIDING_KMH = 10;

    public static boolean riding(int kmh) { return kmh >= RIDING_KMH; }

    /** The riding poll's key went from off (or not yet seen on this link) to on. */
    public static boolean keyTurnedOn(boolean wasOn, boolean on) { return on && !wasOn; }

    // ---------------------------------------------------------------- map downloads: the wait before the next try

    /**
     * How long a download still has to wait before its next try: the "not before" time a failure left in the settings (wall clock, so it
     * outlives the app). 0 when that time has come, when none is kept, or when it lies further ahead than any
     * wait the app grants (maxMs): the clock was changed, and a download must not wait for years.
     */
    public static long downloadWaitMs(long notBeforeMs, long nowMs, long maxMs) {
        long left = notBeforeMs - nowMs;
        return notBeforeMs <= 0 || left <= 0 || left > maxMs ? 0 : left;
    }

    /** Can the user give notification access at all? Android 8 to 10 refuse it on phones with little memory (Android Go). */
    public static boolean notificationAccessPossible(int sdk, boolean lowRam) { return sdk > 29 || !lowRam; }

    /**
     * "Blink the lights" with no dash connected: what stands in the way, "" when trying again near the scooter can
     * help. The first thing to do about it is named.
     */
    public static String blinkBlocked(boolean dashSaved, boolean quit, boolean bluetoothOff, boolean disconnected) {
        return !dashSaved ? "No dash paired. Pair it from the home screen."
                : quit ? "Hodegos is stopped. Start it from the home screen."
                : bluetoothOff ? "Bluetooth is off. Turn it on and try again."
                : disconnected ? "Disconnected. Connect from the home screen." : "";
    }
}
