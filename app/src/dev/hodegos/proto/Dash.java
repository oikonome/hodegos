package dev.hodegos.proto;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

/**
 * A connected dash: request/reply matching on top of {@link Link}, dash-initiated commands
 * (0xC5 -> PHONE_STATE, everything acked by the link), cached state (device info, settings, riding status).
 * Pure Java; the Android app and the JVM self-test both use it.
 */
public final class Dash implements Link.Listener {
    public interface Events {
        void log(String msg);
        /** Device info / riding / settings / screen changed. */
        void onState();
        void onClosed(String why);
    }

    public final Link link;
    private final Events events;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hodegos-dash");
        t.setDaemon(true);
        return t;
    });
    private final List<Waiter> waiters = Collections.synchronizedList(new ArrayList<>());

    public volatile String syncFw = "?";
    public volatile Proto.DeviceInfo info;
    public volatile Proto.Riding riding;
    public volatile Proto.Prefs baseline;
    public volatile int screen = -1;
    public volatile long ridingPollMs = 10_000;
    public IntSupplier battery = () -> 255;
    private volatile boolean polling;

    private static final class Waiter {
        final Predicate<Proto.Cmd> match;
        Proto.Cmd result;
        Waiter(Predicate<Proto.Cmd> m) { match = m; }
    }

    public Dash(Link.Transport t, Events ev) {
        events = ev;
        link = new Link(t, this);
    }

    public static Predicate<Proto.Cmd> replyTo(int id) { return c -> c.id == id && c.isReply(); }

    /** Sync, then the opening exchange: device info, clock, settings read, riding. */
    public void connect() throws IOException {
        byte[] s = link.start();
        if (s.length >= 6) syncFw = Hex.u16(s, 1) + "." + Hex.u16(s, 3);
        events.log("sync OK, dash fw " + syncFw);
        List<Proto.Cmd> r = requestBatch(Proto.CONTROL,
                List.of(Proto.read(Proto.DASH_INFO), phoneStateNow(), Proto.dashSettings(new Proto.Prefs()), Proto.read(Proto.RIDE_STATE)),
                List.of(replyTo(Proto.DASH_INFO), replyTo(Proto.PHONE_STATE), replyTo(Proto.DASH_SETTINGS), replyTo(Proto.RIDE_STATE)),
                10_000);
        events.log("opening exchange: " + r);
        // Without the device info or the answer to the clock sync this is not a working link (the dash is
        // half awake, or something else answered the sync): fail, so the caller closes it and tries again.
        if (r.get(0) == null || r.get(1) == null)
            throw new IOException("the dash did not answer the opening exchange (" + (r.get(0) == null ? "device info" : "clock") + ")");
        events.onState();
    }

    public void close() {
        polling = false;
        link.close("closed by app");        // -> onClosed(), which also stops the worker
        worker.shutdownNow();               // and when the link was closed before: still no thread left behind
    }

    /** PHONE_STATE for now. */
    public byte[] phoneStateNow() {
        Calendar c = Calendar.getInstance();
        return Proto.phoneState(c, battery.getAsInt());
    }

    /** Send one command and wait for the first matching command from the dash; null on timeout. */
    public Proto.Cmd request(byte[] cmd, Predicate<Proto.Cmd> match, long timeoutMs) throws IOException {
        return requestBatch(Proto.sessionOf(cmd[2] & 0xFF), List.of(cmd), List.of(match), timeoutMs).get(0);
    }

    /** Send and wait for the default reply (same id, reply attribute). */
    public Proto.Cmd request(byte[] cmd, long timeoutMs) throws IOException {
        return request(cmd, replyTo(cmd[2] & 0xFF), timeoutMs);
    }

    /**
     * Send several commands in one go (packed into as few frames as fit) and wait for one reply per matcher.
     * Waiters are registered before sending: replies can arrive before the link ack is processed.
     * Entries of the result are null where nothing matched in time.
     */
    public List<Proto.Cmd> requestBatch(int session, List<byte[]> cmds, List<Predicate<Proto.Cmd>> matches, long timeoutMs) throws IOException {
        List<Waiter> ws = new ArrayList<>();
        for (Predicate<Proto.Cmd> m : matches) ws.add(new Waiter(m));
        waiters.addAll(ws);
        try {
            link.send(session, cmds);
            long end = System.currentTimeMillis() + timeoutMs;
            synchronized (waiters) {
                while (true) {
                    boolean all = true;
                    for (Waiter w : ws) if (w.result == null) all = false;
                    long left = end - System.currentTimeMillis();
                    if (all || left <= 0 || !link.isRunning()) break;
                    try { waiters.wait(left); } catch (InterruptedException e) { throw new IOException(e); }
                }
            }
        } finally {
            waiters.removeAll(ws);
        }
        List<Proto.Cmd> out = new ArrayList<>();
        for (Waiter w : ws) out.add(w.result);
        return out;
    }

    /** Send without waiting for a reply (NOTIFY commands like NAV_UPDATE). Blocks until the link ack. */
    public void send(byte[]... cmds) throws IOException {
        link.send(Proto.sessionOf(cmds[0][2] & 0xFF), cmds);
    }

    // ---------------------------------------------------------------- Link.Listener

    @Override
    public void onCommand(int session, Proto.Cmd c) {
        boolean taken = false;
        synchronized (waiters) {
            for (Waiter w : waiters) {
                if (w.result == null && w.match.test(c)) { w.result = c; taken = true; break; }
            }
            if (taken) waiters.notifyAll();
        }
        int st = c.status();
        boolean changed = false;
        switch (c.id) {
            case Proto.DASH_INFO:
                if (st == 0 && c.data.length >= 8) { info = Proto.DeviceInfo.parse(c.data); changed = true; }
                break;
            case Proto.RIDE_STATE:
                if (st == 0 && c.data.length >= 11) { riding = Proto.Riding.parse(c.data); changed = true; }
                break;
            case Proto.DASH_SETTINGS:
                if (st == 0 && c.data.length >= 11) {
                    Proto.Prefs p = Proto.Prefs.parse(c.data, 2);
                    if (baseline == null) { baseline = p; events.log("settings baseline: " + baseline); }
                    changed = true;
                }
                break;
            case Proto.EVT_TIME_WANTED:
                events.log("dash asked for the time, sending PHONE_STATE");
                try {
                    worker.execute(() -> {
                        try { request(phoneStateNow(), 5000); } catch (IOException | RuntimeException e) { events.log("time reply failed: " + e.getMessage()); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException ignored) {     // the link is closing
                }
                break;
            case Proto.EVT_KEY_ON:
            case Proto.EVT_RIDE:
                // the key was switched, or the scooter started or stopped moving: read the riding status now
                // instead of at the next poll, so the key going off is known at once
                if (c.isReply()) break;
                try {
                    worker.execute(() -> {
                        try { request(Proto.read(Proto.RIDE_STATE), ridingReplyMs); }
                        catch (IOException | RuntimeException e) { events.log("riding status after a dash event failed: " + e.getMessage()); }
                    });
                } catch (java.util.concurrent.RejectedExecutionException ignored) {     // the link is closing
                }
                break;
            case Proto.EVT_DESIGN_SHOWN:
                if (c.data.length >= 1) { screen = c.data[0] & 0xFF; changed = true; events.log("dash screen: " + (screenLabel(screen) != null ? screenLabel(screen) : "screen " + screen)); }
                break;
            default:
                if (!taken && !c.isReply()) events.log("dash sent " + c);
        }
        if (changed) events.onState();
    }

    @Override
    public void onEvent(String msg) { events.log("link: " + msg); }

    @Override
    public void onClosed(String why) {
        polling = false;
        worker.shutdownNow();               // one executor per connection: do not leave its thread behind
        synchronized (waiters) { waiters.notifyAll(); }
        events.onClosed(why);
    }

    /** Riding polls in a row that failed (see {@link #pollFailed}) after which the link counts as dead and is closed. */
    public static final int DEAD_AFTER_FAILED_POLLS = 3;
    private final Watchdog pollDog = new Watchdog(DEAD_AFTER_FAILED_POLLS);
    /** How long a riding poll waits for its answer. */
    public volatile long ridingReplyMs = 5000;

    /**
     * Does a riding poll count against the link? Only when it got no answer AND nothing at all arrived from the
     * dash since the poll before it (any frame, also a bare acknowledgement, shows the dash is there) AND no
     * file transfer made progress in that time. A dash that is busy storing a design may leave the poll
     * unanswered for as long as the transfer runs: that must not close a link that is working.
     */
    public static boolean pollFailed(boolean answered, boolean heardFromDash, boolean transferProgress) {
        return !answered && !heardFromDash && !transferProgress;
    }

    /** Poll RIDE_STATE every ridingPollMs (about 10 s). */
    public void startRidingPoll() {
        if (polling) return;
        polling = true;
        Thread t = new Thread(() -> {
            int rxSeen = link.framesRx, fileSeen = link.fileFramesAcked;
            while (polling && link.isRunning()) {
                boolean answered = false;
                String problem = "no answer";
                try {
                    Thread.sleep(ridingPollMs);
                    if (!polling) break;
                    answered = request(Proto.read(Proto.RIDE_STATE), ridingReplyMs) != null;
                } catch (Exception e) {
                    problem = String.valueOf(e.getMessage());
                }
                if (!polling || !link.isRunning()) break;
                int rx = link.framesRx, file = link.fileFramesAcked;
                boolean heard = rx != rxSeen, transfer = file != fileSeen;
                rxSeen = rx;
                fileSeen = file;
                if (answered) { pollDog.ok(); continue; }
                if (!pollFailed(false, heard, transfer)) {
                    pollDog.ok();
                    events.log("riding poll: " + problem + (transfer ? " (a file transfer is running)" : " (the dash is still sending)"));
                    continue;
                }
                events.log("riding poll: " + problem + ", and nothing else from the dash");
                if (pollDog.fail()) {
                    events.log("the dash stopped answering: closing the link");
                    link.close("the dash stopped answering (" + DEAD_AFTER_FAILED_POLLS + " polls without a reply)");
                    break;
                }
            }
        }, "hodegos-poll");
        t.setDaemon(true);
        t.start();
    }

    /** The screen in words for the phone's UI, or null for one the app has no word for (it is then not shown). */
    public static String screenLabel(int v) {
        switch (v) {
            case 4: return "Navigation"; case 8: return "Weather"; case 16: return "Clock"; case 32: return "Speedometer";
            case 128: return "Photo";
            default: return null;
        }
    }

}
