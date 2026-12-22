package dev.hodegos.proto;

import java.security.MessageDigest;
import java.util.zip.CRC32;

/** Byte helpers. Everything on the wire is little-endian. No android.* imports in this package. */
public final class Hex {
    private Hex() {}

    private static final char[] D = "0123456789abcdef".toCharArray();

    public static String of(byte[] b) { return of(b, 0, b.length); }

    public static String of(byte[] b, int off, int len) {
        char[] c = new char[len * 2];
        for (int i = 0; i < len; i++) {
            int v = b[off + i] & 0xFF;
            c[2 * i] = D[v >> 4];
            c[2 * i + 1] = D[v & 15];
        }
        return new String(c);
    }

    public static int u16(byte[] b, int o) { return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8; }

    public static int s16(byte[] b, int o) { return (short) u16(b, o); }

    public static long u32(byte[] b, int o) { return (u16(b, o) | (long) u16(b, o + 2) << 16) & 0xFFFFFFFFL; }

    public static void put16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >> 8); }

    public static void put32(byte[] b, int o, long v) { put16(b, o, (int) v); put16(b, o + 2, (int) (v >> 16)); }

    public static byte[] md5(byte[] data) {
        try { return MessageDigest.getInstance("MD5").digest(data); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /**
     * File CRC as the dash checks it: crc32(file + zero pad to a multiple of 4).
     */
    public static long fileCrc(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data, 0, data.length);
        int pad = (4 - data.length % 4) % 4;
        if (pad > 0) c.update(new byte[pad], 0, pad);
        return c.getValue();
    }
}
