package dev.hodegos;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import dev.hodegos.proto.Link;
import dev.hodegos.proto.Pause;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/** RFCOMM to the dash's SPP service. */
final class BtTransport implements Link.Transport {
    /** The dash listens on the standard Serial Port Profile UUID. */
    static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    /** A connect the user asked for, or the one right after pairing: the dash refuses the first RFCOMM connects for a few seconds. */
    static final int TRIES_MANUAL = 5;
    /** Auto-connect: one try. The timer comes back later; paging a dash that is switched off again and again only keeps the radio busy. */
    static final int TRIES_AUTO = 1;

    private final BluetoothDevice device;
    /** May be raised while open() runs (the user tapped Connect during an automatic try). */
    volatile int tries;
    private volatile BluetoothSocket socket, pending;
    private volatile boolean closed;
    /** The 2 s between two tries; close() ends it at once. */
    private final Pause between = new Pause();
    /** How many socket connects open() has made so far. */
    volatile int made;

    BtTransport(BluetoothDevice d, int tries) { device = d; this.tries = tries; }

    /** Connect the socket, trying up to {@link #tries} times 2 s apart. close() from another thread ends it at once. */
    void open() throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= tries && !closed; attempt++) {
            BluetoothSocket t = device.createRfcommSocketToServiceRecord(SPP_UUID);
            pending = t;
            try {
                if (closed) throw new IOException("connect canceled");
                made = attempt;
                t.connect();
                socket = t;
                pending = null;
                if (closed) { close(); break; }     // cancelled just as it connected
                return;
            } catch (IOException e) {
                last = e;
                pending = null;
                try { t.close(); } catch (IOException ignored) {}
                if (closed || attempt >= tries) break;
                if (!between.sleep(2000)) break;        // cancelled (close()) or interrupted
            }
        }
        if (closed) throw new IOException("connect canceled");
        throw last != null ? last : new IOException("connect interrupted");
    }

    @Override public InputStream in() throws IOException {
        BluetoothSocket s = socket;
        if (s == null) throw new IOException("not connected");
        return s.getInputStream();
    }

    @Override public OutputStream out() throws IOException {
        BluetoothSocket s = socket;
        if (s == null) throw new IOException("not connected");
        return s.getOutputStream();
    }

    /** Also cancels a connect in progress: closing the socket makes connect() fail at once, and the wait between two tries ends. */
    @Override public void close() {
        closed = true;
        between.cancel();
        for (BluetoothSocket s : new BluetoothSocket[]{pending, socket}) {
            if (s != null) try { s.close(); } catch (IOException ignored) {}
        }
    }
}
