package dev.hodegos.proto;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Link frames ("5a ff"):
 * magic(2) len u16(2) control(1) seq(1) ack(1) session(1) reserved(1) [payload checksum].
 */
public final class Frame {
    public static final int HDR = 9, MAX_FRAME = 11844;
    public static final int CTL_ACK = 0x40;

    public final int control, seq, ack, session, reserved;
    public final byte[] payload;     // empty for ACK-only frames
    public final boolean checksumOk;
    public final byte[] raw;         // the whole frame as received

    Frame(int control, int seq, int ack, int session, int reserved, byte[] payload, boolean ok, byte[] raw) {
        this.control = control; this.seq = seq; this.ack = ack; this.session = session; this.reserved = reserved;
        this.payload = payload; this.checksumOk = ok; this.raw = raw;
    }

    public boolean isAckOnly() { return payload.length == 0; }

    /** (256 - sum(payload)) & 0xFF. */
    public static int checksum(byte[] p, int off, int len) {
        int s = 0;
        for (int i = 0; i < len; i++) s += p[off + i] & 0xFF;
        return (256 - (s & 0xFF)) & 0xFF;
    }

    /**
     * Encode a frame as the dash expects it: control byte 0x40 when ackIndex > 0 (the dash's
     * sequence numbers are 0x80..0xFF, so this is "anything received yet"), reserved byte 0.
     * payload null/empty gives a 9-byte ACK-only frame.
     */
    public static byte[] encode(int seq, int ackIndex, int session, byte[] payload) {
        int n = payload == null ? 0 : payload.length;
        int len = n == 0 ? HDR : n + 10;
        byte[] f = new byte[len];
        f[0] = 0x5A; f[1] = (byte) 0xFF;
        Hex.put16(f, 2, len);
        f[4] = (byte) (ackIndex > 0 ? CTL_ACK : 0);
        f[5] = (byte) seq;
        f[6] = (byte) ackIndex;
        f[7] = (byte) session;
        f[8] = 0;
        if (n > 0) {
            System.arraycopy(payload, 0, f, HDR, n);
            f[HDR + n] = (byte) checksum(payload, 0, n);
        }
        return f;
    }

    public String toString() {
        return String.format("%s seq=%02x ack=%02x sess=%d %s", (control & CTL_ACK) != 0 ? "ACK" : "--", seq, ack, session,
                payload.length == 0 ? "ACK-ONLY" : "DATA " + payload.length + "B" + (checksumOk ? "" : " BAD-CHECKSUM"));
    }

    /**
     * Byte-stream splitter. Feed raw socket reads in any chunking; complete frames come out.
     * Bytes that are not a frame start are skipped and counted (junk).
     */
    public static final class Parser {
        private byte[] buf = new byte[4096];
        private int rd, wr;            // unparsed bytes are buf[rd..wr)
        public long junk;

        public List<Frame> feed(byte[] b, int off, int len) {
            if (wr + len > buf.length) {              // compact, then grow if still too small
                System.arraycopy(buf, rd, buf, 0, wr - rd);
                wr -= rd;
                rd = 0;
                if (wr + len > buf.length) buf = Arrays.copyOf(buf, Math.max(buf.length * 2, wr + len));
            }
            System.arraycopy(b, off, buf, wr, len);
            wr += len;
            List<Frame> out = new ArrayList<>();
            int pos = rd;
            while (true) {
                int start = pos;
                while (start < wr - 1 && !((buf[start] & 0xFF) == 0x5A && (buf[start + 1] & 0xFF) == 0xFF)) start++;
                if (start >= wr - 1) {                 // no magic; keep a trailing 0x5a
                    int keep = wr > pos && (buf[wr - 1] & 0xFF) == 0x5A ? 1 : 0;
                    junk += Math.max(0, wr - pos - keep);
                    pos = wr - keep;
                    break;
                }
                junk += start - pos;
                if (wr - start < HDR) { pos = start; break; }
                int flen = Hex.u16(buf, start + 2);
                if (flen < HDR || flen == HDR + 1 || flen > MAX_FRAME) { junk += 2; pos = start + 2; continue; }
                if (wr - start < flen) { pos = start; break; }
                int n = flen == HDR ? 0 : flen - 10;
                byte[] p = Arrays.copyOfRange(buf, start + HDR, start + HDR + n);
                boolean ok = n == 0 || checksum(p, 0, n) == (buf[start + HDR + n] & 0xFF);
                byte[] raw = Arrays.copyOfRange(buf, start, start + flen);
                out.add(new Frame(buf[start + 4] & 0xFF, buf[start + 5] & 0xFF, buf[start + 6] & 0xFF,
                        buf[start + 7] & 0xFF, buf[start + 8] & 0xFF, p, ok, raw));
                pos = start + flen;
            }
            rd = pos;
            if (rd == wr) rd = wr = 0;
            return out;
        }

        public int pending() { return wr - rd; }
    }

    /**
     * Command reassembly for one session: link payloads are concatenated and split on "a5 5a" + u32 length.
     * The dash splits commands across frames, so a command can complete several frames later.
     */
    public static final class CmdStream {
        private final ByteArrayOutputStream acc = new ByteArrayOutputStream();
        public long desync;

        public List<Proto.Cmd> feed(byte[] payload) {
            acc.write(payload, 0, payload.length);
            byte[] b = acc.toByteArray();
            List<Proto.Cmd> out = new ArrayList<>();
            int pos = 0;
            while (b.length - pos >= 10) {
                if ((b[pos] & 0xFF) != 0xA5 || (b[pos + 1] & 0xFF) != 0x5A) { pos++; desync++; continue; }
                long dlen = Hex.u32(b, pos + 6);
                if (dlen > 16 * 1024 * 1024) { pos++; desync++; continue; }
                if (b.length - pos < 10 + dlen) break;
                byte[] data = new byte[(int) dlen];
                System.arraycopy(b, pos + 10, data, 0, (int) dlen);
                out.add(new Proto.Cmd(b[pos + 2] & 0xFF, b[pos + 3] & 0xFF, data));
                pos += 10 + (int) dlen;
            }
            acc.reset();
            acc.write(b, pos, b.length - pos);
            return out;
        }

        public int pending() { return acc.size(); }
    }
}
