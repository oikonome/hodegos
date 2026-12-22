package dev.hodegos.proto;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Calendar;

/**
 * Command packets ("a5 5a"): constants, builders for the dash's
 * payload layouts, and parsers for the dash's replies.
 */
public final class Proto {
    private Proto() {}

    // attributes
    public static final int READ = 0x01, WRITE = 0x02, WRITE_MULTIPLE = 0x06, REPLY = 0x08, NOTIFY = 0x10;

    // sessions
    public static final int CONTROL = 0, FILE = 1;

    // command ids
    public static final int PHONE_STATE = 0x02, DASH_SETTINGS = 0x04, DASH_INFO = 0x05, NAV_UPDATE = 0x08,
            WEATHER_UPDATE = 0x09, FILE_OFFER = 0x0A, FILE_ACTION = 0x0B, RIDE_STATE = 0x0C, FILE_DATA = 0x0D,
            PULSE_LIGHT = 0x0E, CALL_STATE = 0x13, SMS = 0x14, APP_NOTICE = 0x15,
            EVT_DESIGN_SHOWN = 0xC1, EVT_RIDE = 0xC2, EVT_KEY_ON = 0xC3, EVT_TIME_WANTED = 0xC5;

    /**
     * Commands this app never sends, whoever asks: they can change or erase what runs on the dash. Factory
     * reset (0x0F), firmware upgrade (0x10), a write to the factory record (0x11), the factory test (0x12), and
     * any file task for the firmware (0x800) or resource (0x900) location. Null = may be sent; else why not.
     */
    public static String neverSent(byte[] c) {
        if (c == null || c.length < 10) return "not a command";
        int id = c[2] & 0xFF, attr = c[3] & 0xFF;
        if (id == 0x0F) return "factory reset";
        if (id == 0x10) return "firmware upgrade";
        if (id == 0x11 && (attr & READ) == 0) return "write to the factory record";
        if (id == 0x12) return "factory test";
        if (id == FILE_OFFER && c.length >= 16) {
            int loc = Hex.u16(c, 14);
            if (loc == 0x800 || loc == 0x900) return "file task for the dash's firmware or resources";
        }
        return null;
    }

    /** Commands that travel on the file session. Everything else is control. */
    public static int sessionOf(int id) { return id == 0x03 || id == FILE_ACTION || id == FILE_DATA ? FILE : CONTROL; }

    // reply status
    public static final int ST_OK = 0, ST_INVALID_STATE = 5, ST_DEVICE = 14, ST_EXIST = 21;

    public static String statusName(int s) {
        switch (s) {
            case 0: return "OK"; case 1: return "NO_MEMORY"; case 2: return "NOT_FOUND"; case 3: return "NOT_SUPPORTED";
            case 5: return "INVALID_STATE"; case 6: return "INVALID_LENGTH"; case 8: return "INVALID_DATA";
            case 10: return "TIMEOUT"; case 13: return "BUSY"; case 14: return "DEVICE"; case 15: return "DELETE";
            case 16: return "CANCEL"; case 21: return "EXIST"; case 23: return "INVALID_ID"; case 24: return "CORRUPT";
            case 25: return "MOVING"; default: return "STATUS_" + s;
        }
    }

    public static String cmdName(int id) {
        switch (id) {
            case 0x02: return "PHONE_STATE"; case 0x04: return "DASH_SETTINGS";
            case 0x05: return "DASH_INFO"; case 0x08: return "NAV_UPDATE"; case 0x09: return "WEATHER_UPDATE";
            case 0x0A: return "FILE_OFFER"; case 0x0B: return "FILE_ACTION"; case 0x0C: return "RIDE_STATE";
            case 0x0D: return "FILE_DATA"; case 0x0E: return "PULSE_LIGHT";
            case 0x13: return "CALL_STATE"; case 0x14: return "SMS"; case 0x15: return "APP_NOTICE";
            case 0xC1: return "EVT_DESIGN_SHOWN";
            case 0xC2: return "EVT_RIDE"; case 0xC3: return "EVT_KEY_ON"; case 0xC5: return "EVT_TIME_WANTED";
            default: return String.format("CMD_%02x", id);
        }
    }

    // file transfer values
    public static final int TYPE_DATA = 1, TYPE_FILE = 2;
    public static final int LOC_NAVIGATION = 0x100, LOC_CLOCK = 0x200, LOC_WEATHER = 0x300, LOC_SPEEDOMETER = 0x400,
            LOC_GALLERY = 0x600;
    public static final int OFFER_BEGIN = 1, OFFER_CONTINUE = 2, OFFER_DONE = 3, OFFER_REMOVE = 4, OFFER_RESET = 5, OFFER_CANCEL = 6;
    public static final int OP_UPDATE = 1, OP_UPDATE_END = 2, OP_DELETE = 3, OP_CANCEL = 4;
    /** File data per FILE_DATA command (a multiple of 4). */
    public static final int CHUNK = 11816;
    /** Link payload limit. */
    public static final int MAX_PAYLOAD = 11834;

    // call status byte codes
    public static final int CALL_INCOMING = 1, CALL_STOP = 2, CALL_MISSED = 3;

    /** A decoded command packet. data = bytes after the 10-byte header. */
    public static final class Cmd {
        public final int id, attr;
        public final byte[] data;
        public Cmd(int id, int attr, byte[] data) { this.id = id; this.attr = attr; this.data = data; }
        public boolean isReply() { return (attr & REPLY) != 0; }
        /** u16 reply status, or -1 when this is not a reply / too short. */
        public int status() { return isReply() && data.length >= 2 ? Hex.u16(data, 0) : -1; }
        public String toString() {
            return cmdName(id) + String.format("[%02x]", attr) + (status() >= 0 ? " " + statusName(status()) : "") + " len=" + data.length;
        }
    }

    // ---------------------------------------------------------------- builders

    public static byte[] cmd(int id, int attr, byte[] data) {
        if (data == null) data = new byte[0];
        byte[] c = new byte[10 + data.length];
        c[0] = (byte) 0xA5; c[1] = 0x5A; c[2] = (byte) id; c[3] = (byte) attr;
        Hex.put32(c, 6, data.length);
        System.arraycopy(data, 0, c, 10, data.length);
        return c;
    }

    public static byte[] read(int id) { return cmd(id, READ, null); }

    /** PHONE_STATE: local time (yy-2000, month, day, hour, min, sec, dow Mon=1..Sun=7) + phone state. */
    public static byte[] phoneState(int year, int month, int day, int hour, int min, int sec, int dow,
                                    int gps, int net, int gpsAccuracy, int battery, int map) {
        byte[] d = {(byte) (year - 2000), (byte) month, (byte) day, (byte) hour, (byte) min, (byte) sec, (byte) dow,
                (byte) gps, (byte) net, (byte) gpsAccuracy, (byte) battery, (byte) map};
        return cmd(PHONE_STATE, WRITE, d);
    }

    /** PHONE_STATE for a calendar time. gps/net 2 = full, accuracy/battery 255 = unknown. */
    public static byte[] phoneState(Calendar c, int battery) {
        int dow = c.get(Calendar.DAY_OF_WEEK);            // Sun=1..Sat=7
        dow = dow == Calendar.SUNDAY ? 7 : dow - 1;        // dash: Mon=1..Sun=7
        return phoneState(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH),
                c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND), dow, 2, 2, 255, battery, 1);
    }

    /**
     * DASH_SETTINGS values. "Don't change" values are not uniform:
     * 0xFF for units/time format/breathing/default dashboard/notifyOnNav, 0 for language
     * and shutdown, 252 for brightness
     * (255 there means AUTO). name null = 0xFF (no name).
     */
    public static final class Prefs {
        public int dist = 0xFF, temp = 0xFF, timeFmt = 0xFF, breath = 0xFF, bright = 252, defDash = 0xFF,
                lang = 0, shutdown = 0, notifyOnNav = 0xFF;
        public String name;

        public byte[] encode() {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            for (int v : new int[]{dist, temp, timeFmt, breath, bright, defDash, lang, shutdown}) o.write(v);
            if (name == null) o.write(0xFF);
            else { byte[] s = str8Limit(name, 58); o.write(s, 0, s.length); }
            o.write(notifyOnNav);
            return o.toByteArray();
        }

        /** Parse a DASH_SETTINGS reply (data after the u16 status) or a DASH_SETTINGS write payload (off = 0). */
        public static Prefs parse(byte[] d, int off) {
            Prefs p = new Prefs();
            p.dist = d[off] & 0xFF; p.temp = d[off + 1] & 0xFF; p.timeFmt = d[off + 2] & 0xFF; p.breath = d[off + 3] & 0xFF;
            p.bright = d[off + 4] & 0xFF; p.defDash = d[off + 5] & 0xFF; p.lang = d[off + 6] & 0xFF; p.shutdown = d[off + 7] & 0xFF;
            int o = off + 8;
            int n = d[o] & 0xFF;
            if (n == 0xFF) { p.name = null; o += 1; }
            else { p.name = new String(d, o + 1, n, StandardCharsets.UTF_8); o += 1 + n; }
            p.notifyOnNav = o < d.length ? d[o] & 0xFF : 0xFF;
            return p;
        }

        /** The numeric settings by name, in wire order (notifyOnNav comes after the name on the wire). */
        public static final String[] FIELDS = {"dist", "temp", "timefmt", "breath", "bright", "defdash", "lang", "shutdown", "notifyOnNav"};

        public int get(String key) {
            switch (key) {
                case "dist": return dist;
                case "temp": return temp;
                case "timefmt": return timeFmt;
                case "breath": return breath;
                case "bright": return bright;
                case "defdash": return defDash;
                case "lang": return lang;
                case "shutdown": return shutdown;
                case "notifyOnNav": return notifyOnNav;
                default: throw new IllegalArgumentException("unknown setting " + key);
            }
        }

        /** Without the name (it is user data and stays out of logs). */
        public String toString() {
            StringBuilder sb = new StringBuilder();
            for (String k : FIELDS) sb.append(k).append('=').append(get(k)).append(' ');
            return sb.append("name=").append(name == null ? "(none)" : "(" + name.length() + " chars)").toString();
        }
    }

    public static byte[] dashSettings(Prefs p) { return cmd(DASH_SETTINGS, WRITE, p.encode()); }

    public static byte[] pulseLight(boolean on) { return cmd(PULSE_LIGHT, WRITE, new byte[]{(byte) (on ? 1 : 0)}); }

    public static byte[] callState(int status, String caller) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(status);
        write(o, str16(caller, false));
        return cmd(CALL_STATE, WRITE, o.toByteArray());
    }

    public static byte[] sms(String sender, String text) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write(o, str16(sender, false));
        write(o, str16(text, false));
        return cmd(SMS, WRITE, o.toByteArray());
    }

    public static byte[] appNotice(String appId, String appName, String text) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write(o, str16(appId, true));
        write(o, str16(appName, false));
        write(o, str16(text, false));
        return cmd(APP_NOTICE, WRITE, o.toByteArray());
    }

    /** WEATHER_UPDATE. aqi null = none (0xFF). forecast entries null = 0xFF/0xFF. Condition codes: 0..8. */
    public static byte[] weather(String location, Integer aqi, int temp, int cond, int[][] forecast) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write(o, str8Pad(location, 32));
        write(o, le16(aqi == null ? 0xFF : aqi));
        write(o, le16(temp));
        write(o, le16(cond));
        for (int i = 0; i < 3; i++) {
            int[] f = forecast != null && i < forecast.length ? forecast[i] : null;
            write(o, le16(f == null ? 0xFF : f[0]));
            write(o, le16(f == null ? 0xFF : f[1]));
        }
        return cmd(WEATHER_UPDATE, WRITE, o.toByteArray());
    }

    /** NAV_UPDATE fields (42-byte layout, speed camera block enabled). */
    public static final class Nav {
        public long dist;
        public int blocks, icon, nextTurnFile, curRoadFile, nextRoadFile, overallFile, overviewFile, bfX, bfY,
                nearViewFile, v2dX, v2dY, nextTurnX, nextTurnY, leftDrive, night, speedLimit, speedLimitUnit,
                nearCamera, cameraDist, angle, iconAfter = 0xFF;

        public byte[] encode() {
            byte[] d = new byte[42];
            Hex.put32(d, 0, dist);
            Hex.put16(d, 4, blocks);
            d[6] = (byte) icon;
            int[] s = {nextTurnFile, curRoadFile, nextRoadFile, overallFile, overviewFile, bfX, bfY, nearViewFile, v2dX, v2dY,
                    nextTurnX, nextTurnY};
            for (int i = 0; i < s.length; i++) Hex.put16(d, 7 + 2 * i, s[i]);
            d[31] = (byte) leftDrive; d[32] = (byte) night;
            Hex.put16(d, 33, speedLimit); d[35] = (byte) speedLimitUnit;
            d[36] = (byte) nearCamera; Hex.put16(d, 37, cameraDist);
            Hex.put16(d, 39, angle); d[41] = (byte) iconAfter;
            return d;
        }

        public static Nav parse(byte[] d) {
            Nav n = new Nav();
            n.dist = Hex.u32(d, 0); n.blocks = Hex.u16(d, 4); n.icon = d[6] & 0xFF;
            int[] s = new int[12];
            for (int i = 0; i < 12; i++) s[i] = Hex.s16(d, 7 + 2 * i);
            n.nextTurnFile = s[0]; n.curRoadFile = s[1]; n.nextRoadFile = s[2]; n.overallFile = s[3]; n.overviewFile = s[4];
            n.bfX = s[5]; n.bfY = s[6]; n.nearViewFile = s[7]; n.v2dX = s[8]; n.v2dY = s[9]; n.nextTurnX = s[10]; n.nextTurnY = s[11];
            n.leftDrive = d[31] & 0xFF; n.night = d[32] & 0xFF; n.speedLimit = Hex.u16(d, 33); n.speedLimitUnit = d[35] & 0xFF;
            n.nearCamera = d[36] & 0xFF; n.cameraDist = Hex.u16(d, 37); n.angle = Hex.s16(d, 39); n.iconAfter = d[41] & 0xFF;
            return n;
        }
    }

    public static byte[] navigation(Nav n) { return cmd(NAV_UPDATE, NOTIFY, n.encode()); }

    /**
     * FILE_OFFER. total is written only for FILE tasks
     * (DATA tasks carry 4 zero bytes). tail = 16-byte contentId (theme MD5) or null for 16 zero bytes.
     */
    public static byte[] fileOffer(int task, int type, int location, long total, int attr, byte[] tail) {
        byte[] d = new byte[27];
        Hex.put16(d, 0, task);
        Hex.put16(d, 2, type);
        Hex.put16(d, 4, location);
        if (type == TYPE_FILE) Hex.put32(d, 6, total);
        d[10] = (byte) attr;
        if (tail != null) System.arraycopy(tail, 0, d, 11, Math.min(16, tail.length));
        return cmd(FILE_OFFER, WRITE, d);
    }

    /** 16-byte file identity for navigation images: fileId u16 + 14 zero bytes. */
    public static byte[] fileIdIdent(int fileId) { byte[] b = new byte[16]; Hex.put16(b, 0, fileId); return b; }

    /** FILE_ACTION. path null/empty = 00 00. */
    public static byte[] fileAction(int task, int op, int xfer, byte[] ident16, long crc, long size, String path) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        write(o, le16(task));
        write(o, le16(op));
        write(o, le16(xfer));
        write(o, ident16);
        byte[] b = new byte[8];
        Hex.put32(b, 0, crc);
        Hex.put32(b, 4, size);
        write(o, b);
        if (path == null || path.isEmpty()) write(o, new byte[2]);
        else write(o, str16(path, true));
        return cmd(FILE_ACTION, WRITE, o.toByteArray());
    }

    /** FILE_DATA: task, xfer, u16 1, chunk. */
    public static byte[] fileChunk(int task, int xfer, byte[] file, int off, int len) {
        byte[] d = new byte[6 + len];
        Hex.put16(d, 0, task);
        Hex.put16(d, 2, xfer);
        Hex.put16(d, 4, 1);
        System.arraycopy(file, off, d, 6, len);
        return cmd(FILE_DATA, WRITE, d);
    }

    // ---------------------------------------------------------------- strings

    /** str16: u16 length + bytes (UTF-8, or US-ASCII for ids/paths). Empty/null = 00 00. */
    public static byte[] str16(String s, boolean ascii) {
        if (s == null || s.isEmpty()) return new byte[2];
        byte[] b = s.getBytes(ascii ? StandardCharsets.US_ASCII : StandardCharsets.UTF_8);
        byte[] r = new byte[2 + b.length];
        Hex.put16(r, 0, b.length);
        System.arraycopy(b, 0, r, 2, b.length);
        return r;
    }

    /** str8 with a byte limit: drop trailing characters until the UTF-8 form fits. Empty = 00. */
    public static byte[] str8Limit(String s, int max) {
        while (s != null && !s.isEmpty()) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            if (b.length <= max) {
                byte[] r = new byte[1 + b.length];
                r[0] = (byte) b.length;
                System.arraycopy(b, 0, r, 1, b.length);
                return r;
            }
            s = s.substring(0, s.offsetByCodePoints(s.length(), -1));     // a whole character, also an emoji's pair
        }
        return new byte[]{0};
    }

    /** str8 padded: u8 length + bytes truncated to n + zero padding, always 1+n bytes. */
    public static byte[] str8Pad(String s, int n) {
        byte[] r = new byte[1 + n];
        if (s == null || s.isEmpty()) return r;
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        int len = Math.min(n, b.length);
        while (len > 0 && len < b.length && (b[len] & 0xC0) == 0x80) len--;      // not in the middle of a character
        r[0] = (byte) len;
        System.arraycopy(b, 0, r, 1, len);
        return r;
    }

    static byte[] le16(int v) { return new byte[]{(byte) v, (byte) (v >> 8)}; }

    static void write(ByteArrayOutputStream o, byte[] b) { o.write(b, 0, b.length); }

    // ---------------------------------------------------------------- reply parsers

    /** DASH_INFO reply, only the non-identifying fields (no MAC, serial or PIN). */
    public static final class DeviceInfo {
        public int fwMajor, fwMinor, protoMajor, protoMinor, hw;
        public String model = "";
        public int maxSpeed = -1;
        public byte[] langBits = new byte[16];

        public static DeviceInfo parse(byte[] data) {
            DeviceInfo i = new DeviceInfo();
            int o = 2;
            i.fwMajor = Hex.u16(data, o); i.fwMinor = Hex.u16(data, o + 2);
            i.protoMajor = (data[o + 4] >> 4) & 15; i.protoMinor = data[o + 4] & 15; i.hw = data[o + 5] & 0xFF;
            if (data.length >= o + 36) System.arraycopy(data, o + 20, i.langBits, 0, 16);
            if (data.length >= o + 50) {
                i.model = new String(data, o + 38, 10, StandardCharsets.US_ASCII).replace("\0", "").trim();
                i.maxSpeed = Hex.u16(data, o + 48);
            }
            return i;
        }

        /** Whether the bit field says this language id is supported. */
        public boolean supportsLanguage(int id) {
            return id > 0 && id < 128 && (langBits[id / 8] & (1 << (id % 8))) != 0;
        }

        public String toString() { return "fw " + fwMajor + "." + fwMinor + " proto " + protoMajor + "." + protoMinor + " model " + model; }
    }

    /** RIDE_STATE reply. */
    public static final class Riding {
        public int keyOn, stopDuration, maxSpeed, speed;
        public long odometer;

        public static Riding parse(byte[] data) {
            Riding r = new Riding();
            r.keyOn = data[2] & 0xFF; r.odometer = Hex.u32(data, 3); r.stopDuration = Hex.u16(data, 7);
            r.maxSpeed = data[9] & 0xFF; r.speed = data[10] & 0xFF;
            return r;
        }

        public String toString() { return "key " + (keyOn != 0 ? "ON" : "off") + ", odometer " + odometer + ", speed " + speed + ", max " + maxSpeed; }
    }

    /** True if this command is a reply of the given id carrying the given task id (FILE_OFFER / FILE_ACTION replies). */
    public static boolean isTaskReply(Cmd c, int id, int task) {
        return c.id == id && c.isReply() && c.data.length >= 4 && Hex.u16(c.data, 2) == task;
    }
}
