package dev.hodegos.proto;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * File / image transfer.
 *
 * control session: FILE_OFFER BEGIN (contentId, total) -> reply (EXIST = already on the dash)
 * file session, per group of up to 6 files: FILE_ACTION UPDATE -> reply(received offset);
 *   FILE_DATA chunks of <= 11816 B (round-robin across the group, packed into frames);
 *   FILE_ACTION UPDATE_END -> reply(received == size)
 * control session: FILE_OFFER CONTINUE every 10 s while the task is open, DONE (or CANCEL) at the end.
 */
public final class FileTransfer {
    /** The dash answered the start or the end of a file with a status that is neither OK nor EXIST: it does not take the file. */
    public static final class Refused extends IOException {
        public final int status;
        /** At the start, before any of its data. */
        public final boolean atStart;
        Refused(String message, int status, boolean atStart) { super(message); this.status = status; this.atStart = atStart; }
    }

    public interface Progress { void progress(String msg); }

    /** A file to send: identity is MD5 + path (themes, gallery) or a 16-bit fileId and no path (navigation). */
    public static final class XFile {
        public final byte[] data, ident;
        public final String path;
        public final long crc;
        public final int fileId;

        private XFile(byte[] data, byte[] ident, String path, int fileId) {
            this.data = data; this.ident = ident; this.path = path; this.fileId = fileId; crc = Hex.fileCrc(data);
        }

        /** Theme/gallery file; path is the name the dash stores, normally "<md5>.<ext>". */
        public static XFile named(String path, byte[] data) { return new XFile(data, Hex.md5(data), path, -1); }

        /** Theme/gallery file named "<md5>.<ext>". */
        public static XFile byMd5(String ext, byte[] data) { return named(Hex.of(Hex.md5(data)) + "." + ext, data); }

        /** A gallery photo as the dash stores it: the JPEG followed by one byte, its slot (0 to 5). Named "<md5>.jpg", the slot byte included. */
        public static XFile photo(byte[] jpg, int slot) {
            if (slot < 0 || slot > 5) throw new IllegalArgumentException("photo slot " + slot);
            byte[] b = java.util.Arrays.copyOf(jpg, jpg.length + 1);
            b[jpg.length] = (byte) slot;
            return byMd5("jpg", b);
        }

        public static XFile nav(int fileId, byte[] data) { return new XFile(data, Proto.fileIdIdent(fileId), null, fileId); }

        public String label() { return path != null ? path : "fileId " + fileId; }
    }

    /** The contentId of a gallery task: the MD5 of its photos' file names, one after the other in slot order. */
    public static byte[] galleryId(List<XFile> photos) {
        StringBuilder names = new StringBuilder();
        for (XFile f : photos) names.append(f.path);
        return Hex.md5(names.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    public static final class Result {
        public String status = "OK";      // OK, EXIST, or an error
        public int task, files, skipped;
        public long bytes, ms;

        public boolean ok() { return "OK".equals(status) || "EXIST".equals(status); }

        public String toString() {
            return status + " task=" + task + " files=" + files + (skipped > 0 ? " (dash had " + skipped + ")" : "")
                    + " bytes=" + bytes + " ms=" + ms;
        }
    }

    /** Task ids: u16, started away from 1 so ids from an earlier app run are not reused right away. */
    private static final AtomicInteger NEXT_TASK = new AtomicInteger(100 + (int) (System.currentTimeMillis() / 1000 % 30000));

    private final Dash dash;
    public int maxParallel = 6;
    public long offerTimeoutMs = 20_000, actionTimeoutMs = 15_000, keepAliveMs = 10_000;

    public FileTransfer(Dash d) { dash = d; }

    /** FILE_OFFER request for a task; null when the dash did not reply in time. */
    private Proto.Cmd offer(int task, int type, int location, long total, int attr, byte[] tail) throws IOException {
        return dash.request(Proto.fileOffer(task, type, location, total, attr, tail),
                c -> Proto.isTaskReply(c, Proto.FILE_OFFER, task), offerTimeoutMs);
    }

    private static String statusOf(Proto.Cmd r) { return r == null ? "TIMEOUT" : Proto.statusName(r.status()); }

    /** An open transfer task. close() cancels it on the dash if it is still open (the failure path). */
    public final class Task implements AutoCloseable {
        public final int id, type, location;
        public final long total;
        public final byte[] tail;
        public String beginStatus;
        private int nextXfer = 1;
        private volatile boolean open;
        private Thread keepAlive;
        private final Object sleepLock = new Object();

        Task(int type, int location, long total, byte[] tail) {
            id = NEXT_TASK.getAndIncrement() & 0xFFFF;
            this.type = type; this.location = location; this.total = total; this.tail = tail;
        }

        private Proto.Cmd offer(int attr) throws IOException {
            return FileTransfer.this.offer(id, type, location, total, attr, tail);
        }

        void begin() throws IOException {
            Proto.Cmd r = offer(Proto.OFFER_BEGIN);
            beginStatus = statusOf(r);
            if (r == null || r.status() != Proto.ST_OK) return;
            open = true;
            keepAlive = new Thread(() -> {
                while (open) {
                    try {
                        synchronized (sleepLock) {      // finish() wakes us; it never interrupts a CONTINUE in flight
                            long end = Mono.ms() + keepAliveMs;
                            for (long w = keepAliveMs; open && w > 0; w = end - Mono.ms()) sleepLock.wait(w);
                        }
                        if (open) offer(Proto.OFFER_CONTINUE);
                    } catch (InterruptedException e) {
                        return;
                    } catch (IOException e) {
                        // one unacked frame on a live link must not end the keep-alive
                        if (!dash.link.isRunning()) return;
                    }
                }
            }, "hodegos-keepalive");
            keepAlive.setDaemon(true);
            keepAlive.start();
        }

        /** Send files in groups of maxParallel. Returns the number the dash already had (EXIST). */
        public int sendFiles(List<XFile> files, Progress p) throws IOException { return sendFiles(files, p, null); }

        /** The same; existed (if not null) gets the files the dash did not take because it answered EXIST. */
        public int sendFiles(List<XFile> files, Progress p, List<XFile> existed) throws IOException {
            int skipped = 0;
            for (int g = 0; g < files.size(); g += maxParallel) {
                List<XFile> group = files.subList(g, Math.min(files.size(), g + maxParallel));
                skipped += sendGroup(group, p, existed);
                if (p != null) p.progress("sent " + Math.min(files.size(), g + maxParallel) + "/" + files.size() + " files");
            }
            return skipped;
        }

        private int sendGroup(List<XFile> group, Progress p, List<XFile> existed) throws IOException {
            int n = group.size();
            int[] xfer = new int[n];
            long[] offset = new long[n];
            boolean[] skip = new boolean[n];
            List<byte[]> cmds = new ArrayList<>();
            List<Predicate<Proto.Cmd>> m = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                XFile f = group.get(i);
                xfer[i] = nextXfer++ & 0xFFFF;
                cmds.add(Proto.fileAction(id, Proto.OP_UPDATE, xfer[i], f.ident, f.crc, f.data.length, f.path));
                m.add(actionReply(xfer[i]));
            }
            List<Proto.Cmd> rs = dash.requestBatch(Proto.FILE, cmds, m, actionTimeoutMs);
            int skipped = 0;
            for (int i = 0; i < n; i++) {
                Proto.Cmd r = rs.get(i);
                if (r == null) throw new IOException("no FILE_ACTION UPDATE reply for " + group.get(i).label());
                if (r.status() == Proto.ST_EXIST) { skip[i] = true; skipped++; if (existed != null) existed.add(group.get(i)); continue; }
                if (r.status() != Proto.ST_OK) throw new Refused("FILE_ACTION UPDATE " + group.get(i).label() + ": " + Proto.statusName(r.status()), r.status(), true);
                offset[i] = r.data.length >= 10 ? Hex.u32(r.data, 6) : 0;   // resume offset
                if (offset[i] > group.get(i).data.length) offset[i] = 0;
            }
            // chunks, round-robin across files (one chunk of each file per pass),
            // built as the link packs them rather than all at once
            Iterator<byte[]> chunks = new Iterator<>() {
                int i;

                @Override public boolean hasNext() {
                    for (int k = 0; k < n; k++) {
                        int j = (i + k) % n;
                        if (!skip[j] && offset[j] < group.get(j).data.length) return true;
                    }
                    return false;
                }

                @Override public byte[] next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    while (true) {
                        int j = i;
                        i = (i + 1) % n;
                        XFile f = group.get(j);
                        if (skip[j] || offset[j] >= f.data.length) continue;
                        int len = (int) Math.min(Proto.CHUNK, f.data.length - offset[j]);
                        byte[] c = Proto.fileChunk(id, xfer[j], f.data, (int) offset[j], len);
                        offset[j] += len;
                        return c;
                    }
                }
            };
            dash.link.send(Proto.FILE, () -> chunks);
            cmds.clear();
            m.clear();
            List<Integer> idx = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (skip[i]) continue;
                XFile f = group.get(i);
                cmds.add(Proto.fileAction(id, Proto.OP_UPDATE_END, xfer[i], f.ident, f.crc, f.data.length, f.path));
                m.add(actionReply(xfer[i]));
                idx.add(i);
            }
            if (cmds.isEmpty()) return skipped;
            rs = dash.requestBatch(Proto.FILE, cmds, m, actionTimeoutMs);
            for (int k = 0; k < idx.size(); k++) {
                XFile f = group.get(idx.get(k));
                Proto.Cmd r = rs.get(k);
                if (r == null) throw new IOException("no UPDATE_END reply for " + f.label());
                if (r.status() != Proto.ST_OK && r.status() != Proto.ST_EXIST)
                    throw new Refused("UPDATE_END " + f.label() + ": " + Proto.statusName(r.status()), r.status(), false);
                long got = r.data.length >= 10 ? Hex.u32(r.data, 6) : -1;
                if (r.status() == Proto.ST_OK && got >= 0 && got != f.data.length)
                    throw new IOException("UPDATE_END " + f.label() + ": dash received " + got + "/" + f.data.length + " bytes");
                if (got != f.data.length && p != null) p.progress(f.label() + ": dash reports " + got + "/" + f.data.length + " bytes");
            }
            return skipped;
        }

        private Predicate<Proto.Cmd> actionReply(int x) {
            return c -> Proto.isTaskReply(c, Proto.FILE_ACTION, id) && c.data.length >= 6 && Hex.u16(c.data, 4) == x;
        }

        /** Close the task with DONE (or CANCEL). Returns the reply status name. */
        public String finish(int attr) throws IOException {
            open = false;
            if (keepAlive != null && keepAlive != Thread.currentThread()) {
                synchronized (sleepLock) { sleepLock.notifyAll(); }
                // Let a CONTINUE already in flight take its own reply: FILE_OFFER replies carry only the task id,
                // so the DONE/CANCEL waiter below would otherwise take the CONTINUE reply as its answer.
                try { keepAlive.join(offerTimeoutMs + 10_000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
            }
            return statusOf(offer(attr));
        }

        /** CANCEL the task if it is still open (never finished); errors are ignored. */
        @Override
        public void close() {
            if (!open) return;
            try { finish(Proto.OFFER_CANCEL); } catch (IOException ignored) {}
        }

        /** Open on the dash; false once the link it was opened on is gone (a reconnect needs a new task). */
        public boolean isOpen() { return open && dash.link.isRunning(); }
    }

    /** Open a task. Check beginStatus / isOpen(): EXIST means the dash already has this contentId. */
    public Task begin(int type, int location, long total, byte[] tail) throws IOException {
        Task t = new Task(type, location, total, tail);
        t.begin();
        return t;
    }

    /** Theme or gallery package: BEGIN(contentId, total) -> all files -> DONE. */
    public Result uploadPackage(int location, byte[] contentId, List<XFile> files, Progress p) throws IOException {
        long t0 = Mono.ms();
        Result res = new Result();
        long total = 0;
        for (XFile f : files) total += f.data.length;
        try (Task t = begin(Proto.TYPE_FILE, location, total, contentId)) {     // close(): CANCEL if sending fails
            res.task = t.id;
            if (!t.open) {              // not isOpen(): a link drop right after BEGIN must fail in sendFiles, not report OK
                res.status = t.beginStatus;
                res.ms = Mono.ms() - t0;
                return res;
            }
            res.skipped = t.sendFiles(files, p);
            res.files = files.size();
            res.bytes = total;
            String done = t.finish(Proto.OFFER_DONE);
            if (!"OK".equals(done)) res.status = "DONE:" + done;
        }
        res.ms = Mono.ms() - t0;
        return res;
    }

    /** FILE_OFFER REMOVE for a location (safe to send at every connect). Returns the status name. */
    public String remove(int location) throws IOException {
        return statusOf(offer(NEXT_TASK.getAndIncrement() & 0xFFFF, Proto.TYPE_FILE, location, 0, Proto.OFFER_REMOVE, null));
    }
}
