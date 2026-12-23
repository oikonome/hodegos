package dev.hodegos;

import dev.hodegos.proto.Frame;
import dev.hodegos.proto.Hex;
import dev.hodegos.proto.Proto;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A simulated dash for the JVM self-test. Speaks the same link protocol from the other side and injects
 * faults: random read/write splitting, several frames per write, lost app frames (no ack, so the app must
 * resend), lost acks (the fake dash resends, so the app sees duplicates), duplicated dash frames, dash
 * commands split across frames, non-zero reserved byte. It verifies every received file by size, CRC32
 * (zero-padded to 4) and MD5. All values are synthetic.
 */
final class FakeDash {
    /** In-memory byte pipe. */
    static final class Pipe {
        private final LinkedBlockingQueue<byte[]> q = new LinkedBlockingQueue<>();
        private volatile boolean closed;
        private byte[] cur;
        private int pos;

        final InputStream in = new InputStream() {
            @Override public int read() throws IOException {
                byte[] b = new byte[1];
                return read(b, 0, 1) < 0 ? -1 : b[0] & 0xFF;
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                while (cur == null || pos >= cur.length) {
                    if (closed && q.isEmpty()) return -1;
                    try { cur = q.poll(50, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { throw new IOException(e); }
                    pos = 0;
                }
                int n = Math.min(len, cur.length - pos);
                System.arraycopy(cur, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        final OutputStream out = new OutputStream() {
            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public void write(byte[] b, int off, int len) throws IOException {
                if (closed) throw new IOException("pipe closed");
                byte[] c = new byte[len];
                System.arraycopy(b, off, c, 0, len);
                q.add(c);
            }
        };

        void close() { closed = true; }
    }

    // fault injection knobs
    int dropAppFrameEvery = 9, loseAckEvery = 7, dupDashFrameEvery = 5, splitReplyEvery = 3;

    private final Pipe fromApp, toApp;
    private final Random rnd;
    private final Frame.Parser parser = new Frame.Parser();
    private final Frame.CmdStream[] streams = {new Frame.CmdStream(), new Frame.CmdStream()};
    private final LinkedBlockingQueue<Object[]> outQ = new LinkedBlockingQueue<>();   // {session, payload}
    private final Object ackLock = new Object();
    private int mySeq = 0x80, lastRx = -1, acked = -1, appDataFrames, myFrames;
    private final Set<Integer> droppedOnce = new HashSet<>();
    private volatile boolean running = true;

    // dash state
    int dist = 1, temp = 1, timeFmt = 0, breath = 1, bright = 255, defDash = 0, lang = 1, shutdown = 252, notifyOnNav = 0;
    String name = "Test Dash";
    /** What the dash says about itself. */
    int fwMajor = 1, fwMinor = 23;
    String model = "TESTMODEL";
    /** Told about every command before it is answered, and about every file that arrived whole. */
    interface Watcher {
        void command(Proto.Cmd c);
        void file(int location, int task, byte[] ident, byte[] data);
        default void note(String what) {}
    }
    /**
     * A dash that forgets a task which had no file traffic for this long (0 = never forgets). A CONTINUE does
     * not count as traffic. Files for a forgotten task are refused with INVALID_STATE.
     */
    volatile long idleTaskDropMs;
    volatile int tasksDropped;
    private final Map<Integer, Long> lastTraffic = new HashMap<>();
    volatile Watcher watcher;
    boolean keyOn = false;
    final Set<String> themes = new HashSet<>();
    final Map<Integer, byte[]> navFiles = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Object[]> files = new HashMap<>();     // "task/xfer" -> {ident, crc, size, ByteArrayOutputStream, chunks}
    private final Map<Integer, Object[]> tasks = new HashMap<>();    // task -> {location, contentId hex, files ok}

    // results
    int filesOk, filesBad, phoneState, offerContinue, navUpdates, notifications, c5Sent, maxChunksPerFile;
    long bytesReceived;
    /** Navigation: tasks opened / finished, every fileId upload in order, every NAV_UPDATE payload in order. */
    volatile int navBegin, navDone, navCancel, navBeginRefused;
    /** Answer a navigation BEGIN with INVALID_STATE (no task is opened), as a dash that is busy would. */
    volatile boolean refuseNavBegin;
    /**
     * A dash that is busy or gone: no answer to RIDE_STATE while a file task is open / ever (frames are still
     * acknowledged), a pause after every file chunk (a slow dash: makes a transfer long), or nothing at all any
     * more, not even acknowledgements (mute).
     */
    volatile boolean quietPollsWhileTaskOpen, ignorePolls, mute;
    /** PHONE_STATE is counted and not answered. */
    volatile boolean ignoreClock;
    volatile int chunkDelayMs;
    volatile int pollsAnswered, pollsIgnored;
    /** A link that stands still: nothing the app writes is read, and nothing is lost; all of it arrives once this is false again. */
    volatile boolean stalled;
    /** Statuses the dash answers a file's start / its end with, although it took BEGIN (0: it takes files). */
    volatile int refuseFile, refuseFileEnd;
    /** Navigation fileIds the dash answers FILE_ACTION UPDATE for with EXIST (it takes no data for them), and how often it did. */
    final Set<Integer> existNavIds = java.util.concurrent.ConcurrentHashMap.newKeySet();
    volatile int navExistAnswers;
    final List<Integer> navUploadIds = java.util.Collections.synchronizedList(new ArrayList<>());
    final List<byte[]> navUpdateData = java.util.Collections.synchronizedList(new ArrayList<>());
    final List<Long> navUpdateAt = java.util.Collections.synchronizedList(new ArrayList<>());
    final List<String> problems = new ArrayList<>();
    /** Data of the last WEATHER_UPDATE. */
    volatile byte[] lastWeather;

    FakeDash(Pipe fromApp, Pipe toApp, long seed) {
        this.fromApp = fromApp; this.toApp = toApp; rnd = new Random(seed);
    }

    void start() {
        Thread r = new Thread(this::readLoop, "fake-dash-reader");
        r.setDaemon(true);
        r.start();
        Thread s = new Thread(this::sendLoop, "fake-dash-sender");
        s.setDaemon(true);
        s.start();
    }

    void stop() { running = false; toApp.close(); }

    // ---------------------------------------------------------------- wire

    private synchronized void writeSplit(byte[] b) throws IOException {   // one writer at a time, like a real socket
        int pos = 0;
        while (pos < b.length) {
            int n = rnd.nextInt(4) == 0 ? 1 + rnd.nextInt(Math.min(40, b.length - pos)) : b.length - pos;
            toApp.out.write(b, pos, n);
            pos += n;
        }
    }

    private byte[] frame(int seq, int ack, int session, byte[] payload) {
        byte[] f = Frame.encode(seq, ack, session, payload);
        f[4] = 0x40;                               // the dash always sets the ACK bit
        f[8] = (byte) (1 + rnd.nextInt(254));     // and writes a varying reserved byte
        return f;
    }

    private void readLoop() {
        byte[] buf = new byte[3000];
        try {
            // first sync
            byte[] s = new byte[5];
            int got = 0;
            while (got < 5) { int n = fromApp.in.read(s, got, 5 - got); if (n < 0) return; got += n; }
            if (!Hex.of(s).equals("0500000000")) problems.add("bad sync request " + Hex.of(s));
            byte[] body = new byte[0x27];
            Hex.put16(body, 1, fwMajor); Hex.put16(body, 3, fwMinor);   // protocol 0.0, hw 0, MAC zeros
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            o.write(0x85); byte[] l = new byte[4]; Hex.put32(l, 0, body.length); o.write(l); o.write(body);
            writeSplit(o.toByteArray());
            while (running) {
                int n = fromApp.in.read(buf, 0, 1 + rnd.nextInt(buf.length - 1));
                if (n < 0) return;
                while (stalled && running) try { Thread.sleep(5); } catch (InterruptedException e) { return; }
                for (Frame f : parser.feed(buf, 0, n)) onFrame(f);
            }
        } catch (IOException e) {
            if (running) problems.add("fake dash read: " + e);
        }
    }

    private void onFrame(Frame f) throws IOException {
        if (mute) return;
        if (!f.checksumOk) { problems.add("app frame with bad checksum"); return; }
        if (f.reserved != 0) problems.add("app frame with reserved byte " + f.reserved);
        synchronized (ackLock) {
            if (f.ack == mySeq && acked != mySeq) {
                if (loseAckEvery > 0 && rnd.nextInt(loseAckEvery) == 0) { /* pretend we never saw it */ }
                else { acked = mySeq; ackLock.notifyAll(); }
            }
        }
        if (f.isAckOnly()) return;
        if (f.seq < 0 || f.seq > 0x7F) problems.add("app seq out of range " + f.seq);
        appDataFrames++;
        if (dropAppFrameEvery > 0 && appDataFrames % dropAppFrameEvery == 0 && droppedOnce.add(f.seq)) return;  // "lost"
        boolean dup = f.seq == lastRx;
        lastRx = f.seq;
        byte[] ack;
        synchronized (ackLock) { ack = frame(mySeq, lastRx, 0, null); }
        writeSplit(ack);
        if (dup) return;
        List<byte[]> replies = new ArrayList<>();
        for (Proto.Cmd c : streams[f.session].feed(f.payload)) handle(c, replies);
        if (!replies.isEmpty()) {
            ByteArrayOutputStream p = new ByteArrayOutputStream();
            for (byte[] r : replies) p.write(r, 0, r.length);
            outQ.add(new Object[]{f.session, p.toByteArray()});
        }
    }

    private void sendLoop() {
        try {
            while (running) {
                Object[] item = outQ.poll(50, TimeUnit.MILLISECONDS);
                if (item == null) continue;
                int session = (Integer) item[0];
                byte[] p = (byte[]) item[1];
                List<byte[]> parts = new ArrayList<>();
                if (splitReplyEvery > 0 && p.length > 12 && rnd.nextInt(splitReplyEvery) == 0) {
                    int cut = 1 + rnd.nextInt(p.length - 1);              // split a command across two frames
                    parts.add(java.util.Arrays.copyOfRange(p, 0, cut));
                    parts.add(java.util.Arrays.copyOfRange(p, cut, p.length));
                } else parts.add(p);
                for (byte[] part : parts) sendStopAndWait(session, part);
            }
        } catch (Exception e) {
            if (running) problems.add("fake dash send: " + e);
        }
    }

    private void sendStopAndWait(int session, byte[] payload) throws IOException, InterruptedException {
        int seq;
        synchronized (ackLock) { seq = mySeq; }
        for (int attempt = 0; attempt < 6 && running; attempt++) {
            byte[] f;
            synchronized (ackLock) { f = frame(seq, lastRx < 0 ? 0 : lastRx, session, payload); }
            myFrames++;
            if (dupDashFrameEvery > 0 && myFrames % dupDashFrameEvery == 0) {
                byte[] two = new byte[f.length * 2];                    // same frame twice in one write
                System.arraycopy(f, 0, two, 0, f.length);
                System.arraycopy(f, 0, two, f.length, f.length);
                writeSplit(two);
            } else writeSplit(f);
            synchronized (ackLock) {
                long end = System.currentTimeMillis() + 300;
                while (acked != seq && System.currentTimeMillis() < end) ackLock.wait(50);
                if (acked == seq) { mySeq = mySeq == 0xFF ? 0x80 : mySeq + 1; return; }
            }
        }
        problems.add("app never acked dash frame " + seq);
    }

    void sendUnsolicited(byte[] cmd) { outQ.add(new Object[]{0, cmd}); }

    // ---------------------------------------------------------------- commands

    private static byte[] reply(Proto.Cmd req, int status, byte[] rest) {
        byte[] d = new byte[2 + (rest == null ? 0 : rest.length)];
        Hex.put16(d, 0, status);
        if (rest != null) System.arraycopy(rest, 0, d, 2, rest.length);
        return Proto.cmd(req.id, Proto.REPLY | req.attr, d);
    }

    private byte[] prefsBytes() {
        Proto.Prefs p = new Proto.Prefs();
        p.dist = dist; p.temp = temp; p.timeFmt = timeFmt; p.breath = breath; p.bright = bright; p.defDash = defDash;
        p.lang = lang; p.shutdown = shutdown; p.name = name; p.notifyOnNav = notifyOnNav;
        return p.encode();
    }

    private void handle(Proto.Cmd c, List<byte[]> out) {
        byte[] d = c.data;
        Watcher w = watcher;
        if (w != null) w.command(c);
        long now = System.currentTimeMillis();
        if (idleTaskDropMs > 0) {
            for (java.util.Iterator<Map.Entry<Integer, Object[]>> it = tasks.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<Integer, Object[]> e = it.next();
                Long at = lastTraffic.get(e.getKey());
                if (at != null && now - at > idleTaskDropMs) {
                    it.remove();
                    tasksDropped++;
                    if (w != null) w.note("task " + e.getKey() + " forgotten after " + (now - at) / 1000 + " s without file traffic");
                }
            }
        }
        switch (c.id) {
            case Proto.DASH_INFO: {
                byte[] r = new byte[80];
                Hex.put16(r, 0, fwMajor); Hex.put16(r, 2, fwMinor);
                r[20] = 0x12;                                            // languages 1 (English) and 4 (German)
                byte[] m = model.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                System.arraycopy(m, 0, r, 38, Math.min(m.length, 10));
                Hex.put16(r, 48, 120);
                out.add(reply(c, 0, r));
                break;
            }
            case Proto.PHONE_STATE:
                phoneState++;
                if (ignoreClock) break;
                if (d.length != 12) problems.add("PHONE_STATE length " + d.length);
                out.add(reply(c, 0, null));
                if (c5Sent == 0) { c5Sent++; out.add(Proto.cmd(Proto.EVT_TIME_WANTED, Proto.READ, null)); }
                break;
            case Proto.DASH_SETTINGS: {
                Proto.Prefs p = Proto.Prefs.parse(d, 0);
                if (p.dist != 0xFF) dist = p.dist;
                if (p.temp != 0xFF) temp = p.temp;
                if (p.timeFmt != 0xFF) timeFmt = p.timeFmt;
                if (p.breath != 0xFF) breath = p.breath;
                if (p.bright != 252) bright = p.bright;
                if (p.defDash != 0xFF) defDash = p.defDash;
                if (p.lang != 0) lang = p.lang;
                if (p.shutdown != 0) shutdown = p.shutdown;
                if (p.name != null) name = p.name;
                if (p.notifyOnNav != 0xFF) notifyOnNav = p.notifyOnNav;
                out.add(reply(c, 0, prefsBytes()));
                break;
            }
            case Proto.RIDE_STATE: {
                if (ignorePolls || (quietPollsWhileTaskOpen && !tasks.isEmpty())) { pollsIgnored++; break; }
                pollsAnswered++;
                byte[] r = new byte[9];
                r[0] = (byte) (keyOn ? 1 : 0);
                Hex.put32(r, 1, 1234);
                out.add(reply(c, 0, r));
                break;
            }
            case Proto.PULSE_LIGHT:
                out.add(reply(c, keyOn ? Proto.ST_INVALID_STATE : 0, new byte[]{d[0]}));
                break;
            case Proto.CALL_STATE: case Proto.SMS: case Proto.APP_NOTICE: case Proto.WEATHER_UPDATE:
                if (c.id == Proto.WEATHER_UPDATE) lastWeather = d;
                notifications++;
                out.add(reply(c, 0, null));
                break;
            case Proto.NAV_UPDATE:
                navUpdates++;
                navUpdateData.add(d);
                navUpdateAt.add(System.currentTimeMillis());
                if (d.length != 42) problems.add("NAV_UPDATE length " + d.length);
                if (idleTaskDropMs == 0 && tasks.values().stream().noneMatch(t -> (Integer) t[0] == Proto.LOC_NAVIGATION)) problems.add("NAV_UPDATE without an open navigation task");
                break;
            case Proto.FILE_OFFER: {
                int task = Hex.u16(d, 0), loc = Hex.u16(d, 4), attr = d[10];
                String cid = Hex.of(d, 11, 16);
                int status = 0;
                if (attr == Proto.OFFER_BEGIN) {
                    if (loc == Proto.LOC_NAVIGATION && refuseNavBegin) { status = Proto.ST_INVALID_STATE; navBeginRefused++; }
                    else if (themes.contains(loc + "/" + cid) && !cid.equals("00000000000000000000000000000000")) status = Proto.ST_EXIST;
                    else { tasks.put(task, new Object[]{loc, cid}); lastTraffic.put(task, now); if (loc == Proto.LOC_NAVIGATION) navBegin++; }
                } else if (attr == Proto.OFFER_CONTINUE) {
                    offerContinue++;
                } else if (attr == Proto.OFFER_DONE) {
                    Object[] t = tasks.remove(task);
                    if (t == null) status = 5;
                    else {
                        if (loc == Proto.LOC_NAVIGATION) navDone++;
                        themes.add(t[0] + "/" + t[1]);
                        byte[] n = new byte[67];
                        n[0] = (byte) (loc == Proto.LOC_CLOCK ? 16 : loc == Proto.LOC_GALLERY ? 128 : loc == Proto.LOC_WEATHER ? 8 : loc == Proto.LOC_SPEEDOMETER ? 32 : 0);
                        out.add(Proto.cmd(Proto.EVT_DESIGN_SHOWN, Proto.NOTIFY, n));
                    }
                } else if (attr == Proto.OFFER_CANCEL) {
                    if (tasks.remove(task) != null && loc == Proto.LOC_NAVIGATION) navCancel++;
                } else if (attr == Proto.OFFER_REMOVE) {
                    themes.removeIf(k -> k.startsWith(loc + "/"));
                }
                byte[] r = new byte[3];
                Hex.put16(r, 0, task);
                r[2] = (byte) attr;
                out.add(reply(c, status, r));
                break;
            }
            case Proto.FILE_ACTION: {
                int task = Hex.u16(d, 0), op = Hex.u16(d, 2), xfer = Hex.u16(d, 4);
                byte[] ident = java.util.Arrays.copyOfRange(d, 6, 22);
                long crc = Hex.u32(d, 22), size = Hex.u32(d, 26);
                String key = task + "/" + xfer;
                long received = 0;
                int status = 0;
                boolean navIdent = true;
                for (int i = 2; i < 16; i++) if (ident[i] != 0) navIdent = false;
                lastTraffic.put(task, now);
                // noted as a problem; the answer stays the same
                if (idleTaskDropMs == 0 && op == Proto.OP_UPDATE && !tasks.containsKey(task)) problems.add("file for task " + task + ", which is not open");
                if (idleTaskDropMs > 0 && op == Proto.OP_UPDATE && !tasks.containsKey(task)) {
                    status = Proto.ST_INVALID_STATE;
                } else if (op == Proto.OP_UPDATE && refuseFile != 0) {
                    status = refuseFile;
                } else if (op == Proto.OP_UPDATE_END && refuseFileEnd != 0) {
                    status = refuseFileEnd;
                    files.remove(key);
                } else if (op == Proto.OP_UPDATE && navIdent && existNavIds.contains(Hex.u16(ident, 0))) {
                    status = Proto.ST_EXIST;
                    navExistAnswers++;
                } else if (op == Proto.OP_UPDATE) {
                    files.put(key, new Object[]{ident, crc, size, new ByteArrayOutputStream(), new int[1]});
                } else if (op == Proto.OP_UPDATE_END) {
                    Object[] f = files.remove(key);
                    if (f == null) status = 2;
                    else {
                        byte[] data = ((ByteArrayOutputStream) f[3]).toByteArray();
                        received = data.length;
                        boolean md5Ident = false;
                        for (int i = 2; i < 16; i++) if (ident[i] != 0) md5Ident = true;
                        boolean ok = data.length == size && Hex.fileCrc(data) == crc
                                && (!md5Ident || java.util.Arrays.equals(Hex.md5(data), ident));
                        if (ok) { filesOk++; bytesReceived += data.length; } else { filesBad++; status = 24; }
                        Object[] t = tasks.get(task);
                        if (ok && w != null) w.file(t == null ? -1 : (Integer) t[0], task, ident, data);
                        if (!md5Ident) { navFiles.put(Hex.u16(ident, 0), data); navUploadIds.add(Hex.u16(ident, 0)); }
                        maxChunksPerFile = Math.max(maxChunksPerFile, ((int[]) f[4])[0]);
                    }
                }
                byte[] r = new byte[8];
                Hex.put16(r, 0, task); Hex.put16(r, 2, xfer); Hex.put32(r, 4, received);
                out.add(reply(c, status, r));
                break;
            }
            case Proto.FILE_DATA: {
                int task = Hex.u16(d, 0), xfer = Hex.u16(d, 2);
                Object[] f = files.get(task + "/" + xfer);
                lastTraffic.put(task, now);
                int len = d.length - 6;
                long cum = 0;
                if (f == null) problems.add("chunk for unknown file " + task + "/" + xfer);
                else {
                    ByteArrayOutputStream b = (ByteArrayOutputStream) f[3];
                    b.write(d, 6, len);
                    cum = b.size();
                    ((int[]) f[4])[0]++;
                    if (len > Proto.CHUNK) problems.add("chunk larger than 11816: " + len);
                }
                if (chunkDelayMs > 0) try { Thread.sleep(chunkDelayMs); } catch (InterruptedException ignored) {}
                byte[] r = new byte[14];
                Hex.put16(r, 0, task); Hex.put16(r, 2, xfer); Hex.put16(r, 4, 1); Hex.put32(r, 6, len); Hex.put32(r, 10, cum);
                out.add(reply(c, 0, r));
                break;
            }
            default:
                problems.add("fake dash got unexpected " + c);
        }
    }
}
