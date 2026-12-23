package dev.hodegos;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.widget.ArrayAdapter;
import dev.hodegos.proto.PairNote;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Finding and bonding the dash, used by the setup wizard: the list of
 * paired devices, classic discovery, createBond on the picked device, then a connect through
 * {@link DashService} (3 s after a fresh bond: the dash refuses RFCOMM right after bonding).
 */
final class Pairing {
    interface Host {
        void log(String msg);
        /** Short progress text ("Pairing with ..."), "" when what it said is over. UI thread. */
        void status(String msg);
    }

    static final int REQ_BT = 1, REQ_SCAN = 2;
    /** Request code of Android's "Turn on Bluetooth?" question. */
    static final int REQ_ENABLE = 7301;

    private final Activity act;
    private final Host host;
    private BroadcastReceiver scanRx;
    /** "Scan" was tapped and a permission had to be asked first: the scan starts when the answer comes. */
    private boolean scanWaiting;
    /** createBond was called and its result has not come: DashService holds auto-connect off meanwhile. */
    private boolean bonding;
    /** Address of the device createBond was last called on: only its bond result counts. */
    private String bondAddress;
    /** See {@link #unproven()}. */
    private String unproven;
    /** "Turn Bluetooth on" was tapped for a scan: the scan starts when Bluetooth is on. */
    private boolean scanAfterEnable;

    Pairing(Activity a, Host h) { act = a; host = h; }

    static BluetoothAdapter adapter(Context c) { return ((BluetoothManager) c.getSystemService(Context.BLUETOOTH_SERVICE)).getAdapter(); }

    /** The dash is found by its Bluetooth name. */
    static boolean looksLikeDash(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n != null && n.toLowerCase(Locale.US).contains("noodoe");
        } catch (SecurityException e) {
            return false;
        }
    }

    private static String nameOf(BluetoothDevice d) {
        try { String n = d.getName(); return n == null ? "(no name)" : n; }
        catch (SecurityException e) { return "(no name)"; }
    }

    /** Already paired devices that look like a dash (empty without the Bluetooth permission). */
    static List<BluetoothDevice> bondedDashes(Context c) {
        List<BluetoothDevice> out = new ArrayList<>();
        if (!DashService.hasBtPermission(c)) return out;
        try {
            BluetoothAdapter a = adapter(c);
            if (a != null && a.isEnabled()) for (BluetoothDevice d : a.getBondedDevices()) if (looksLikeDash(d)) out.add(d);
        } catch (SecurityException ignored) {
        }
        return out;
    }

    /**
     * Android's own "Turn on Bluetooth?" question. It needs BLUETOOTH_CONNECT on Android 12+: without it the
     * permission is asked for instead; on a phone without that question the Bluetooth settings open.
     */
    static void enableBluetooth(Activity a) {
        if (!DashService.hasBtPermission(a)) {
            Perms.request(a, REQ_BT, "Nearby devices", Manifest.permission.BLUETOOTH_CONNECT);
            return;
        }
        try {
            a.startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
        } catch (RuntimeException e) {          // no such question on this phone, or the permission went away
            openBluetoothSettings(a);
        }
    }

    static void openBluetoothSettings(Activity a) {
        try { a.startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)); }
        catch (RuntimeException e) { android.util.Log.w(DashService.TAG, "Bluetooth settings: " + e.getClass().getSimpleName()); }
    }

    /** Call from the activity's onActivityResult: Bluetooth was switched on for a scan, which starts now. */
    void onActivityResult(int req, int res) {
        if (req != REQ_ENABLE || !scanAfterEnable) return;
        scanAfterEnable = false;
        if (res == Activity.RESULT_OK) scanAndPair();
    }

    /** Ask for BLUETOOTH_CONNECT (Android 12+) if not granted; true when it was missing. */
    boolean requestBtPermissionIfNeeded() {
        if (DashService.hasBtPermission(act)) return false;
        Perms.request(act, REQ_BT, "Nearby devices", Manifest.permission.BLUETOOTH_CONNECT);
        return true;
    }

    static String scanPermission() {
        return Build.VERSION.SDK_INT >= 31 ? Manifest.permission.BLUETOOTH_SCAN : Manifest.permission.ACCESS_FINE_LOCATION;
    }

    /** Discovery needs BLUETOOTH_SCAN on Android 12+, location before that; true when it was missing. */
    boolean requestScanPermissionIfNeeded() {
        if (act.checkSelfPermission(scanPermission()) == PackageManager.PERMISSION_GRANTED) return false;
        Perms.request(act, REQ_SCAN, Build.VERSION.SDK_INT >= 31 ? "Nearby devices" : "Location", scanPermission());
        return true;
    }

    /**
     * The activity got an answer to a permission request (call from onRequestPermissionsResult, after
     * Perms.noteResult): a scan that was waiting for it starts now if everything it needs is allowed.
     */
    void onPermissionResult() {
        if (!scanWaiting) return;
        scanWaiting = false;
        if (!DashService.hasBtPermission(act)) return;
        if (act.checkSelfPermission(scanPermission()) != PackageManager.PERMISSION_GRANTED) {
            host.status(Build.VERSION.SDK_INT >= 31 ? "Scanning needs the \"Nearby devices\" permission."
                    : "Scanning needs the location permission.");
            return;
        }
        scanAndPair();
    }

    void stopScan() {
        BroadcastReceiver r = scanRx;
        scanRx = null;
        if (bonding) {              // given up before the result came (Cancel, the screen was closed): auto-connect may go on
            bonding = false;
            DashService.pairing(0);
        }
        if (r != null) try { act.unregisterReceiver(r); } catch (Exception ignored) {}
        try { BluetoothAdapter a = adapter(act); if (a != null) a.cancelDiscovery(); } catch (SecurityException ignored) {}
    }

    /** Name of the device last used when it does not look like a dash (null: it does, or it is the saved one). */
    String unproven() { return unproven; }

    /**
     * Use an already bonded device: remember it and connect. One that does not look like a dash (headphones
     * picked under "Show all") is remembered only once it has answered as one: {@link DashService#saveWhenConnected}.
     */
    void use(BluetoothDevice d, long delayMs) {
        boolean dash = looksLikeDash(d) || d.getAddress().equals(Config.lastDash(act));
        unproven = dash ? null : nameOf(d);
        DashService.saveWhenConnected = dash ? null : d.getAddress();
        if (dash) Config.setLastDash(act, d.getAddress());
        DashService.requestConnect(act, d.getAddress(), delayMs);
    }

    /** Said where the dash has lost its side of the pairing and Android kept the phone's. */
    static final String FORGOT_PHONE = "The dash no longer knows this phone. Forget the dash in Bluetooth settings, then pair again.";

    /**
     * The user picked a device this phone is paired with: connect. When Android has said that the dash no longer knows
     * this phone, that cannot work (nor can pairing it again, while the phone keeps its side): say what to do.
     * Only the user removes a pairing.
     */
    void useBonded(BluetoothDevice d) {
        Runnable go = () -> {
            use(d, 0);
            host.status(PairNote.connecting("Using " + nameOf(d)));
        };
        if (!DashService.dashForgotPhone(act, d.getAddress())) { go.run(); return; }
        host.status("");
        new AlertDialog.Builder(act).setTitle("Pair the dash again").setMessage(FORGOT_PHONE)
                .setPositiveButton("Bluetooth settings", (x, y) -> openBluetoothSettings(act))
                .setNeutralButton("Connect anyway", (x, y) -> go.run())
                .setNegativeButton("Cancel", null).show();
    }

    /**
     * First-time pairing: classic discovery, then createBond on the
     * picked device; when the bond completes, connect. The dash may show a code to confirm.
     */
    void scanAndPair() {
        if (requestBtPermissionIfNeeded() || requestScanPermissionIfNeeded()) {     // the scan starts by itself when the permission is given
            scanWaiting = true;
            host.log("scan: waiting for the permission");
            return;
        }
        scanWaiting = false;
        BluetoothAdapter a = adapter(act);
        if (a == null || !a.isEnabled()) {
            host.log("Bluetooth is off");
            host.status(PairNote.BLUETOOTH_OFF);
            if (a == null) return;
            new AlertDialog.Builder(act).setTitle("Bluetooth is off")
                    .setPositiveButton("Turn Bluetooth on", (x, y) -> { scanAfterEnable = true; enableBluetooth(act); })
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        if (Perms.scanNeedsLocation() && !Perms.locationOn(act)) {
            // Android 8 to 11: discovery runs but reports no device while Location is off
            host.log("scan: Location is off");
            host.status(PairNote.LOCATION_OFF);
            new AlertDialog.Builder(act).setTitle("Switch Location on")
                    .setMessage("Scanning for your dash needs Location on, only while pairing.")
                    .setPositiveButton("Open Location settings", (x, y) -> Perms.openLocationSettings(act))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        host.status("Scanning\u2026");      // not what an earlier try left there ("Bluetooth is off.")
        stopScan();
        // found: everything the scan saw. shown: what the list shows, row by row: the likely dashes, then either
        // one "Show all" row (null) or, after a tap on it, the other devices.
        List<BluetoothDevice> found = new ArrayList<>(), shown = new ArrayList<>();
        final boolean[] showAll = {false};
        ArrayAdapter<String> rows = new ArrayAdapter<>(act, android.R.layout.simple_list_item_1, new ArrayList<>());
        final Runnable list = () -> {
            rows.setNotifyOnChange(false);
            rows.clear();
            shown.clear();
            int others = 0;
            for (BluetoothDevice f : found) if (looksLikeDash(f)) { shown.add(f); rows.add(nameOf(f)); } else others++;
            if (showAll[0]) {
                for (BluetoothDevice f : found) if (!looksLikeDash(f)) { shown.add(f); rows.add(nameOf(f)); }
            } else if (others > 0) {
                shown.add(null);
                rows.add("Show all (" + others + " more)");
            }
            rows.notifyDataSetChanged();
        };
        AlertDialog dlg = new AlertDialog.Builder(act).setTitle("Scanning\u2026 keep the key on")
                .setAdapter(rows, null).setNegativeButton("Cancel", (x, y) -> { stopScan(); host.status(""); })
                .setOnCancelListener(x -> { stopScan(); host.status(""); })        // Back, or a tap beside the dialog
                .setPositiveButton("Scan again", (x, y) -> { stopScan(); scanAndPair(); }).create();
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String action = i.getAction();
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (BluetoothDevice.ACTION_FOUND.equals(action) && d != null && d.getName() != null) {
                    for (BluetoothDevice f : found) if (f.getAddress().equals(d.getAddress())) return;
                    found.add(d);
                    list.run();
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    boolean any = false;
                    for (BluetoothDevice f : found) if (looksLikeDash(f)) any = true;
                    if (dlg.isShowing()) {
                        dlg.setTitle(found.isEmpty() ? "Nothing found. Is the key on?" : any ? "Pick your dash" : "No dash found. Is the key on?");
                        android.widget.Button again = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
                        if (again != null) again.setVisibility(android.view.View.VISIBLE);
                    }
                    if (found.isEmpty() && Perms.scanNeedsLocation() && !Perms.locationOn(act)) host.status("Nothing found. Switch Location on and scan again.");
                } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action) && d != null && d.getAddress().equals(bondAddress)) {
                    int st = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                    if (st == BluetoothDevice.BOND_BONDED) {
                        host.log("paired with the dash");
                        DashService.knowsPhone(d.getAddress());
                        DashService.pairedName = d.getName();
                        Config.p(act).edit().putString(Config.PAIRED_NAME, d.getName()).apply();
                        // auto-connect stays off a little longer: until the connect below is queued in the service
                        bonding = false;
                        DashService.pairing(DashService.PAIRED_HOLD_MS);
                        stopScan();
                        host.status(PairNote.connecting("Paired with " + nameOf(d)));
                        use(d, 3000);       // give the dash a moment after bonding
                    } else if (st == BluetoothDevice.BOND_NONE && i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1) == BluetoothDevice.BOND_BONDING) {
                        host.log("pairing failed or was refused");
                        host.status("Pairing failed. Try again.");
                        stopScan();
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        act.registerReceiver(rx, f);
        scanRx = rx;
        dlg.getListView().setOnItemClickListener((parent, view, pos, id) -> {
            BluetoothDevice d = pos >= 0 && pos < shown.size() ? shown.get(pos) : null;
            if (d == null) { showAll[0] = true; list.run(); return; }       // the "Show all" row
            a.cancelDiscovery();
            dlg.dismiss();
            if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
                stopScan();
                useBonded(d);
                return;
            }
            host.status("Pairing with " + d.getName() + "\u2026 (confirm the code on phone and dash)");
            // Auto-connect must not page the dash in the middle of this (the address may still be the saved
            // one of a dash that was "forgotten"): held off until the bond's result, 90 s at most.
            bonding = true;
            bondAddress = d.getAddress();
            DashService.pairing(DashService.PAIRING_HOLD_MS);
            boolean asked = d.createBond();
            host.log("pairing: createBond=" + asked);
            if (!asked) { bonding = false; DashService.pairing(0); host.status("Pairing failed. Try again."); }
        });
        dlg.show();
        boolean started = a.startDiscovery();
        host.log("scanning: " + started);
        // "Scan again" appears when the scan is over (or never started)
        android.widget.Button again = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        if (again != null && started) again.setVisibility(android.view.View.GONE);
        if (!started) dlg.setTitle("The scan could not start. Is Bluetooth on?");
    }

}
