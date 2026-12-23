package dev.hodegos.proto;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Link layer over any byte stream (RFCOMM socket on the phone, pipes in the JVM self-test).
 *
 * ONE stop-and-wait sequence space shared by both
 * sessions (app seq 0x00-0x7F, dash 0x80-0xFF). The dash takes control and file frames interleaved on
 * one counter (each data frame takes the next number, whichever session it belongs to), so the session byte
 * only routes the payload to a command stream. Frames from both sessions are queued FIFO; one data frame is in flight at a time;
 * 3 s timeout, one resend with the same seq, then the frame fails for its sender (seq is not advanced).
 * A frame that failed is still on its way: the stream loses nothing, so the dash may take and acknowledge it
 * later. It therefore keeps its number and its place, and is sent again every timeout, until that
 * acknowledgement comes; the frames behind it wait. (Another payload under the same number would be taken for a
 * repeat and dropped by the dash, while the late acknowledgement would count for it here.)
 * Three failures in a row (a frame failing, or two more timeouts while others wait behind it) close the link,
 * so that the app reconnects instead of talking to a dash that is gone. A write that never returns (the dash stopped
 * reading, the radio link is still up) stops the thread that counts those: whoever waits for a frame looks at that.
 *
 * Receive side: frames may be split across reads or packed several per read. A data frame is acked with
 * an ACK-only frame (seq = our current unsent seq, session 0). A duplicate (same seq as the last one)
 * is not delivered again; we ack it again so a lost ack cannot stall the dash.
 */
public final class Link {
    public interface Transport {
        InputStream in() throws IOException;
        OutputStream out() throws IOException;
        void close();
    }

    public interface Listener {
        /** Runs on the reader thread: do not block. */
        void onCommand(int session, Proto.Cmd c);
        void onEvent(String msg);
        void onClosed(String why);
    }

    public int timeoutMs = 3000, syncRetryMs = 5000, syncTries = 3;
    /** This many times in a row two timeouts without an acknowledgement, with something to send: the link is dead and is closed. */
    public static final int DEAD_AFTER_FAILED_FRAMES = 3;
    private final Watchdog unacked = new Watchdog(DEAD_AFTER_FAILED_FRAMES);
    /** The sync body is 0x27 bytes; anything far larger is not a sync reply. */
    private static final int MAX_SYNC_BODY = 1024;

    private final Transport transport;
    private final Listener listener;
    private InputStream in;
    private OutputStream out;
    private final Object lock = new Object(), writeLock = new Object();
    private volatile boolean running;
    private boolean closedReported;
    /** When the write that is running now began, 0 = none. */
    private volatile long writingSince;
    /** close() waits this long for the transport to close, then goes on without it. */
    private static final long CLOSE_WAIT_MS = 2000;

    // sequence state (guarded by lock)
    private int txSeq = 0, ackIndex = 0, lastRx = 0, expectedRx = 0x80;
    private final ArrayDeque<Out> queue = new ArrayDeque<>();
    private Out inflight;
    private long deadline;

    // sync
    private boolean syncMode = true;
    private final ByteArrayOutputStream syncBuf = new ByteArrayOutputStream();
    private byte[] syncReply;

    private final Frame.Parser parser = new Frame.Parser();
    private final Frame.CmdStream[] streams = {new Frame.CmdStream(), new Frame.CmdStream()};

    // counters for the UI / self-test
    public volatile int framesTx, framesRx, resends, failures, duplicates, badChecksums, seqWarnings;
    /** File-session frames the dash has acknowledged: goes up while a file transfer is making progress. */
    public volatile int fileFramesAcked;

    private static final class Out {
        final int session;
        final byte[] payload;
        int seq;
        boolean retried, done, ok;
        /** Timeouts since it failed while other frames waited behind it. */
        int heldUp;
        Out(int session, byte[] payload) { this.session = session; this.payload = payload; }
    }

    public Link(Transport t, Listener l) { transport = t; listener = l; }

    /**
     * Open the streams, run the device-info sync (raw 05 00000000 -> 85 len body) and start the link.
     * Returns the sync body (status u8, fw u16.u16, protocol, hw, MAC, ...).
     */
    public byte[] start() throws IOException {
        in = transport.in();
        out = transport.out();
        running = true;
        Thread r = new Thread(this::readLoop, "hodegos-reader");
        r.setDaemon(true);
        r.start();
        for (int i = 0; i < syncTries && running; i++) {
            write(new byte[]{0x05, 0, 0, 0, 0});
            synchronized (lock) {
                long end = Mono.ms() + syncRetryMs;
                while (syncReply == null && running) {
                    long w = end - Mono.ms();
                    if (w <= 0) break;
                    try { lock.wait(w); } catch (InterruptedException e) { throw new IOException(e); }
                }
                if (syncReply != null) {
                    Thread s = new Thread(this::sendLoop, "hodegos-sender");
                    s.setDaemon(true);
                    s.start();
                    return syncReply;
                }
            }
            listener.onEvent("no sync reply, retrying");
        }
        close("sync failed");
        throw new IOException("dash did not answer the sync request");
    }

    public boolean isRunning() { return running; }

    public void close(String why) {
        running = false;
        closeTransport();
        synchronized (lock) {
            if (inflight != null) { inflight.done = true; inflight = null; }
            for (Out o : queue) o.done = true;
            queue.clear();
            lock.notifyAll();
            if (closedReported) return;
            closedReported = true;
        }
        try { listener.onClosed(why); }
        catch (RuntimeException e) { /* a listener error must not kill the thread that noticed the link is gone */ }
    }

    /** On a thread of its own: closing a socket that is stuck may hang, and the caller (perhaps the main thread) must not. */
    private void closeTransport() {
        Thread t = new Thread(() -> {
            try { transport.close(); }
            catch (RuntimeException e) { /* the link is over all the same */ }
        }, "hodegos-close");
        t.setDaemon(true);
        t.start();
        try { t.join(CLOSE_WAIT_MS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Has one write been running for as long as it takes to call a silent dash dead? */
    private boolean writeStuck() {
        long since = writingSince;
        return since != 0 && Mono.ms() - since > 2L * timeoutMs * DEAD_AFTER_FAILED_FRAMES;
    }

    // ---------------------------------------------------------------- sending

    /** Send one link payload on a session; blocks until the dash acks it. */
    public void sendPayload(int session, byte[] payload) throws IOException {
        if (payload.length == 0 || payload.length > Proto.MAX_PAYLOAD) throw new IOException("bad payload size " + payload.length);
        Out o = new Out(session, payload);
        boolean stuck = false;
        synchronized (lock) {
            if (!running) throw new IOException("not connected");
            queue.add(o);
            lock.notifyAll();
            while (!o.done && !stuck) {
                try { lock.wait(1000); } catch (InterruptedException e) { throw new IOException(e); }
                stuck = !o.done && writeStuck();
            }
        }
        if (stuck) close("the dash stopped reading");       // outside the lock, as in sendLoop
        if (!o.ok) throw new IOException(running ? "dash did not ack frame (2 timeouts)" : "disconnected");
    }

    /**
     * Pack commands into as few payloads as possible (<= 11834 B each) and send them.
     * Each payload goes out as soon as it is full, so a lazily built Iterable is never held in memory whole.
     */
    public void send(int session, Iterable<byte[]> cmds) throws IOException {
        pack(cmds, p -> sendPayload(session, p));
    }

    public void send(int session, byte[]... cmds) throws IOException { send(session, Arrays.asList(cmds)); }

    public static List<byte[]> pack(Iterable<byte[]> cmds) throws IOException {
        List<byte[]> payloads = new ArrayList<>();
        pack(cmds, payloads::add);
        return payloads;
    }

    private interface PayloadSink { void accept(byte[] payload) throws IOException; }

    private static void pack(Iterable<byte[]> cmds, PayloadSink sink) throws IOException {
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        for (byte[] c : cmds) {
            if (c.length > Proto.MAX_PAYLOAD) throw new IOException("command too large: " + c.length);
            String no = Proto.neverSent(c);
            if (no != null) throw new IOException("refused to send: " + no);
            if (cur.size() + c.length > Proto.MAX_PAYLOAD) { sink.accept(cur.toByteArray()); cur.reset(); }
            cur.write(c, 0, c.length);
        }
        if (cur.size() > 0) sink.accept(cur.toByteArray());
    }

    private void sendLoop() {
        while (running) {
            byte[] toWrite = null;
            boolean dead = false;
            synchronized (lock) {
                long now = Mono.ms();
                if (inflight != null) {
                    if (now >= deadline) {
                        if (!inflight.retried) {
                            inflight.retried = true;
                            listener.onEvent(String.format("no ack for seq %02x, resending", inflight.seq));
                        } else if (!inflight.done) {        // its sender hears of it; the frame keeps its number (class comment)
                            failures++;
                            listener.onEvent(String.format("seq %02x failed after resend", inflight.seq));
                            inflight.done = true;
                            lock.notifyAll();
                            dead = unacked.fail();
                        } else if (!queue.isEmpty() && ++inflight.heldUp % 2 == 0) {
                            failures++;
                            dead = unacked.fail();
                        }
                        if (!dead) {
                            resends++;
                            toWrite = Frame.encode(inflight.seq, ackIndex, inflight.session, inflight.payload);
                            deadline = now + timeoutMs;
                        }
                    } else {
                        try { lock.wait(deadline - now); } catch (InterruptedException e) { return; }
                        continue;
                    }
                } else if (!queue.isEmpty()) {
                    inflight = queue.poll();
                    inflight.seq = txSeq;
                    toWrite = Frame.encode(inflight.seq, ackIndex, inflight.session, inflight.payload);
                    deadline = now + timeoutMs;
                } else {
                    try { lock.wait(); } catch (InterruptedException e) { return; }
                    continue;
                }
            }
            if (dead) {                         // outside the lock: close() takes it and calls the listener
                close("the dash stopped answering (" + DEAD_AFTER_FAILED_FRAMES + " times in a row no acknowledgement)");
                return;
            }
            try {
                write(toWrite);
                framesTx++;
            } catch (IOException e) {
                close("write failed: " + e.getMessage());
                return;
            }
        }
    }

    private void write(byte[] b) throws IOException {
        synchronized (writeLock) {
            writingSince = Mono.ms();
            try {
                out.write(b);
                out.flush();
            } finally {
                writingSince = 0;
            }
        }
    }

    private void sendAckOnly() throws IOException {
        byte[] f;
        synchronized (lock) { f = Frame.encode(txSeq, ackIndex, Proto.CONTROL, null); }
        write(f);
    }

    // ---------------------------------------------------------------- receiving

    private void readLoop() {
        byte[] buf = new byte[4096];
        String why = "connection closed";
        try {
            while (running) {
                int n = in.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                feed(buf, 0, n);
            }
        } catch (IOException e) {
            why = "read failed: " + e.getMessage();
        } catch (RuntimeException e) {
            // bytes this code did not expect: the link is closed and made anew, the app lives on
            why = "read failed: " + e.getClass().getSimpleName();
        }
        if (running) close(why);
    }

    /** Process received bytes (public for tests that bypass the reader thread). */
    public void feed(byte[] b, int off, int n) throws IOException {
        if (syncMode) {
            syncBuf.write(b, off, n);
            byte[] s = syncBuf.toByteArray();
            int p = 0;
            long len;
            while (true) {        // a stray 0x85 before the reply would give a huge length: skip it, keep looking
                while (p < s.length && (s[p] & 0xFF) != 0x85) p++;
                if (s.length - p < 5) return;
                len = Hex.u32(s, p + 1);
                if (len <= MAX_SYNC_BODY) break;
                p++;
            }
            if (s.length - p - 5 < len) return;
            byte[] body = new byte[(int) len];
            System.arraycopy(s, p + 5, body, 0, (int) len);
            synchronized (lock) {
                syncReply = body;
                syncMode = false;
                lock.notifyAll();
            }
            int rest = s.length - p - 5 - (int) len;
            if (rest <= 0) return;
            b = s; off = p + 5 + (int) len; n = rest;
        }
        for (Frame f : parser.feed(b, off, n)) handleFrame(f);
    }

    private void handleFrame(Frame f) throws IOException {
        framesRx++;
        synchronized (lock) {
            // the ack is compared by equality only
            if (inflight != null && f.ack == inflight.seq) {
                if (inflight.session == Proto.FILE) fileFramesAcked++;
                if (!inflight.done) inflight.ok = true;     // else it came too late for the sender
                inflight.done = true;
                inflight = null;
                unacked.ok();
                txSeq = (txSeq + 1) & 0x7F;
                lock.notifyAll();
            }
        }
        if (f.isAckOnly()) return;
        if (!f.checksumOk) { badChecksums++; listener.onEvent("bad checksum on dash frame, waiting for resend"); return; }
        if (f.session > 1) { listener.onEvent("frame for unknown session " + f.session); return; }
        boolean dup;
        synchronized (lock) {
            dup = f.seq == lastRx;
            if (dup) {
                duplicates++;
            } else {
                if (f.seq != expectedRx) {
                    seqWarnings++;
                    listener.onEvent(String.format("unexpected dash seq %02x (expected %02x), accepting", f.seq, expectedRx));
                }
                lastRx = f.seq;
                ackIndex = f.seq;
                expectedRx = f.seq >= 0xFF ? 0x80 : Math.max(0x80, f.seq + 1);
            }
        }
        sendAckOnly();
        if (dup) return;
        for (Proto.Cmd c : streams[f.session].feed(f.payload)) {
            try { listener.onCommand(f.session, c); }
            catch (RuntimeException e) { listener.onEvent("listener error: " + e); }
        }
    }
}
