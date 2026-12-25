package dev.andropkg.system;

import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Parcelable;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.IntConsumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Bluetooth Low Energy on iOS's CoreBluetooth (runtime/media/bluetooth.mm): the services behind
 * BluetoothAdapter, BluetoothLeScanner and BluetoothGatt. iOS tells no addresses: each device gets
 * one made from iOS's identifier for it, the same in every launch. Pairing is iOS's own business,
 * which begins when a device wants it; an app that asks for a bond hears that there is one.
 * Classic Bluetooth (serial ports, headsets) is not for iOS apps.
 *
 * Android's classes answer some calls through a SynchronousResultReceiver ("reply" below), and
 * expect the callbacks on another thread than the call's: they all come on `thread`, where the
 * state is, too.
 */
final class BluetoothImpl {
    private static final String TAG = "andropkg";

    // By iOS's identifiers, and numbers for characteristics and descriptors.
    static native int state();
    static native void askPower();
    static native void scan(String[] services, boolean duplicates);
    static native void stopScan();
    static native void connect(String id);
    static native void disconnect(String id);
    static native void discover(String id);
    static native void read(String id, int handle);
    static native void write(String id, int handle, byte[] value, boolean response);
    static native void rssi(String id);
    static native int mtu(String id);

    private static final int NOT_SUPPORTED = 11;  // BluetoothStatusCodes.FEATURE_NOT_SUPPORTED
    private static final int GATT_ERROR = 0x85, CONNECT_TIMEOUT_MS = 30_000, DISCOVERY_MS = 12_000, LOST_AFTER_MS = 10_000;
    private static final String CONFIGURATION = "00002902-0000-1000-8000-00805f9b34fb";
    private static final int KEPT = 200;  // devices remembered past the process

    private static Handler handler;

    private static synchronized Handler thread() {
        if (handler == null) {
            HandlerThread t = new HandlerThread("bluetooth");
            t.start();
            handler = new Handler(t.getLooper());
            handler.post(BluetoothImpl::load);
        }
        return handler;
    }

    private static void reply(Object receiver, Object value) { Hidden.call(receiver, "send", value); }

    // ---- the devices

    private static final class Remote {
        String id, address, name;
        boolean bonded;
        int link = BluetoothProfile.STATE_DISCONNECTED;
        volatile boolean asks;  // it is connected to a server here (Central)
        boolean discovering;
        int[] what;       // its services, as onServices has them; null: not known yet
        String[] uuids;
        final Set<Integer> descriptors = new HashSet<>();
        // Who waits for an answer, in order: "read 12", "write 12", "rssi" -> clients.
        final Map<String, ArrayDeque<Client>> waiting = new HashMap<>();
        final Map<Integer, ArrayDeque<byte[]>> writing = new HashMap<>();
        BluetoothDevice device() {
            return (BluetoothDevice) Hidden.newInstance(BluetoothDevice.class, address, 1 /* ADDRESS_TYPE_RANDOM */);
        }
    }

    private static final Map<String, Remote> byAddress = new LinkedHashMap<>();  // guarded by itself
    private static final Map<String, Remote> byId = new HashMap<>();             // likewise

    /** A "static random" address, made of iOS's identifier. */
    private static String address(String id) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8));
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < 6; i++) s.append(i == 0 ? "" : ":").append(String.format("%02X", i == 0 ? h[0] & 0xff | 0xC0 : h[i] & 0xff));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static Remote remote(String id, String name) {
        synchronized (byAddress) {
            Remote r = byId.get(id);
            if (r == null) {
                r = new Remote();
                r.id = id;
                r.address = address(id);
                byId.put(id, r);
            }
            byAddress.remove(r.address);  // (to the end: seen last)
            byAddress.put(r.address, r);
            if (name != null && !name.isEmpty()) r.name = name;
            return r;
        }
    }
    private static Remote known(String address) {
        synchronized (byAddress) {
            return byAddress.get(address);
        }
    }

    private static AtomicFile store() { return new AtomicFile(new File(AndroPkgSystem.dataDir, "andropkg_bluetooth.json")); }

    private static void load() {
        if (!store().getBaseFile().exists()) return;
        try {
            JSONArray all = new JSONArray(new String(store().readFully(), StandardCharsets.UTF_8));
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.getJSONObject(i);
                Remote r = remote(o.getString("id"), o.optString("name", null));
                r.bonded |= o.optBoolean("bonded");
            }
        } catch (java.io.IOException | JSONException e) {
            Log.w(TAG, "bluetooth devices", e);
        }
    }

    /** Apps keep an address and connect to it in a later launch, without looking for the device again. */
    private static void save() {
        JSONArray all = new JSONArray();
        synchronized (byAddress) {
            int skip = byAddress.size() - KEPT;
            for (Remote r : byAddress.values()) {
                if (skip-- > 0 && !r.bonded) continue;
                try {
                    all.put(new JSONObject().put("id", r.id).put("name", r.name).put("bonded", r.bonded));
                } catch (JSONException e) {
                    throw new AssertionError(e);
                }
            }
        }
        AtomicFile store = store();
        FileOutputStream out = null;
        try {
            out = store.startWrite();
            out.write(all.toString().getBytes(StandardCharsets.UTF_8));
            store.finishWrite(out);
        } catch (java.io.IOException e) {
            if (out != null) store.failWrite(out);
            Log.w(TAG, "bluetooth devices are not kept", e);
        }
    }

    private static void broadcast(Intent i) { AndroPkgSystem.broadcasts().send(i, false, null); }

    // ---- android.bluetooth.IBluetoothManager

    private static final Object ADAPTER =
            LocalService.create("android.bluetooth.IBluetooth", new Adapter()).queryLocalInterface("android.bluetooth.IBluetooth");
    private static final Object GATT =
            LocalService.create("android.bluetooth.IBluetoothGatt", new Gatt()).queryLocalInterface("android.bluetooth.IBluetoothGatt");
    private static final List<Object> stateCallbacks = new CopyOnWriteArrayList<>();
    private static int lastState = BluetoothAdapter.STATE_ON;

    static final class Manager {
        public Object registerAdapter(Object callback) { return ADAPTER; }
        public Object getBluetoothGatt() { return GATT; }
        public int getState() { return state(); }
        public void registerStateChangeCallback(Object callback) { stateCallbacks.add(callback); }
        public void unregisterStateChangeCallback(Object callback) { stateCallbacks.remove(callback); }
        /** Only the user turns it on: iOS shows them how. */
        public boolean enable(Object attribution) {
            if (state() != BluetoothAdapter.STATE_ON) askPower();
            return true;
        }
        public boolean enableNoAutoConnect(Object attribution) { return enable(attribution); }
        public boolean disable(Object attribution, boolean persist) { return false; }
        public String getAddress(Object attribution) { return "02:00:00:00:00:00"; }  // as Android tells apps
        public String getName(Object attribution) { return android.os.Build.MODEL; }
    }

    /** Settings and BluetoothAdapter.ACTION_REQUEST_ENABLE: `done` hears whether it is on in the end. */
    static void requestEnable(java.util.function.Consumer<Boolean> done) {
        if (state() == BluetoothAdapter.STATE_ON) {
            done.accept(true);
            return;
        }
        askPower();
        long until = SystemClock.uptimeMillis() + 30_000;
        thread().postDelayed(new Runnable() {
            @Override public void run() {
                boolean on = state() == BluetoothAdapter.STATE_ON;
                if (on || SystemClock.uptimeMillis() > until) done.accept(on);
                else thread().postDelayed(this, 500);
            }
        }, 500);
    }

    static void onState(int state) {
        thread().post(() -> {
            if (state == lastState) return;
            boolean on = state == BluetoothAdapter.STATE_ON;
            Log.i(TAG, "bluetooth: " + (on ? "on" : "off"));
            for (int s : new int[] {on ? BluetoothAdapter.STATE_TURNING_ON : BluetoothAdapter.STATE_TURNING_OFF, state}) {
                broadcast(new Intent(BluetoothAdapter.ACTION_STATE_CHANGED).putExtra(BluetoothAdapter.EXTRA_STATE, s)
                        .putExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, lastState));
                lastState = s;
            }
            if (!on) radioOff();
            for (Object c : stateCallbacks) Hidden.call(c, "onBluetoothStateChange", on);
        });
    }

    // ---- android.bluetooth.IBluetooth

    static final class Adapter {
        public void getState(Object receiver) { reply(receiver, state()); }
        public void getAddress(Object attribution, Object receiver) { reply(receiver, "02:00:00:00:00:00"); }
        public void getName(Object attribution, Object receiver) { reply(receiver, android.os.Build.MODEL); }
        // (Without them Android allows only the plainest scan. They are done here.)
        public void isOffloadedFilteringSupported(Object receiver) { reply(receiver, true); }
        public void isOffloadedScanBatchingSupported(Object receiver) { reply(receiver, true); }
        public void isMultiAdvertisementSupported(Object receiver) { reply(receiver, true); }
        // (Headphones are iOS's own business, those with LE Audio, too.)
        public void isLeAudioSupported(Object receiver) { reply(receiver, NOT_SUPPORTED); }
        public void isLeAudioBroadcastSourceSupported(Object receiver) { reply(receiver, NOT_SUPPORTED); }
        public void isLeAudioBroadcastAssistantSupported(Object receiver) { reply(receiver, NOT_SUPPORTED); }
        public void isDistanceMeasurementSupported(Object attribution, Object receiver) { reply(receiver, NOT_SUPPORTED); }
        public void getNameLengthForAdvertise(Object attribution, Object receiver) {
            reply(receiver, android.os.Build.MODEL.getBytes(StandardCharsets.UTF_8).length);
        }
        public void getScanMode(Object attribution, Object receiver) { reply(receiver, BluetoothAdapter.SCAN_MODE_CONNECTABLE); }

        public void getBondedDevices(Object attribution, Object receiver) {
            List<BluetoothDevice> all = new ArrayList<>();
            thread();
            synchronized (byAddress) {
                for (Remote r : byAddress.values()) if (r.bonded) all.add(r.device());
            }
            reply(receiver, all);
        }
        public void getBondState(BluetoothDevice d, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            reply(receiver, r != null && r.bonded ? BluetoothDevice.BOND_BONDED : BluetoothDevice.BOND_NONE);
        }
        public void createBond(BluetoothDevice d, int transport, Object oob192, Object oob256, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            reply(receiver, r != null);
            if (r != null) thread().post(() -> bond(r, true));
        }
        public void removeBond(BluetoothDevice d, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            reply(receiver, r != null && r.bonded);
            if (r != null) thread().post(() -> bond(r, false));
        }
        private static void bond(Remote r, boolean on) {
            if (r.bonded == on) return;
            r.bonded = on;
            save();
            int[] states = on ? new int[] {BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING, BluetoothDevice.BOND_BONDED}
                    : new int[] {BluetoothDevice.BOND_BONDED, BluetoothDevice.BOND_NONE};
            for (int i = 1; i < states.length; i++) {
                broadcast(new Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED).putExtra(BluetoothDevice.EXTRA_DEVICE, r.device())
                        .putExtra(BluetoothDevice.EXTRA_BOND_STATE, states[i])
                        .putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, states[i - 1]));
            }
        }

        public void getRemoteName(BluetoothDevice d, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            reply(receiver, r == null ? null : r.name);
        }
        public void getRemoteType(BluetoothDevice d, Object attribution, Object receiver) {
            reply(receiver, known(d.getAddress()) == null ? BluetoothDevice.DEVICE_TYPE_UNKNOWN : BluetoothDevice.DEVICE_TYPE_LE);
        }
        public void getRemoteClass(BluetoothDevice d, Object attribution, Object receiver) {
            reply(receiver, BluetoothClass.Device.Major.UNCATEGORIZED);
        }
        public void getConnectionState(BluetoothDevice d, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            reply(receiver, r != null && r.link == BluetoothProfile.STATE_CONNECTED ? 1 : 0);
        }
        public void getRemoteUuids(BluetoothDevice d, Object attribution, Object receiver) {
            Remote r = known(d.getAddress());
            List<ParcelUuid> all = new ArrayList<>();
            if (r != null && r.what != null) {
                for (int i = 0; i < r.uuids.length; i++) if (r.what[3 * i] == 0) all.add(ParcelUuid.fromString(r.uuids[i]));
            }
            reply(receiver, all.isEmpty() ? null : all);
        }

        // ---- "discovery": Android's looks for LE devices, too, and those are what iOS can find

        public void startDiscovery(Object attribution, Object receiver) {
            reply(receiver, true);
            thread().post(() -> {
                if (discovery == null) broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_STARTED));
                discovery = new HashSet<>();
                updateScan();
                thread().removeCallbacks(END_DISCOVERY);
                thread().postDelayed(END_DISCOVERY, DISCOVERY_MS);
            });
        }
        public void cancelDiscovery(Object attribution, Object receiver) {
            reply(receiver, true);
            thread().post(END_DISCOVERY);
        }
        public void isDiscovering(Object attribution, Object receiver) { reply(receiver, discovery != null); }
    }

    private static volatile Set<String> discovery;  // the addresses told about; null: none
    private static final Runnable END_DISCOVERY = () -> {
        if (discovery == null) return;
        discovery = null;
        updateScan();
        broadcast(new Intent(BluetoothAdapter.ACTION_DISCOVERY_FINISHED));
    };

    // ---- scanning

    private static final class Scan {
        int id;
        Object callback;       // IScannerCallback, or
        PendingIntent intent;  // where the results go
        ScanSettings settings;
        List<ScanFilter> filters;
        boolean started;
        final Map<String, ScanResult> last = new LinkedHashMap<>();  // of each device: first/lost, and batches
        Runnable flush;
    }

    private static final Map<Integer, Scan> scans = new LinkedHashMap<>();  // (on the thread)
    private static int nextId = 1;
    private static String scanning;  // what iOS looks for now

    private static synchronized int newId() { return nextId++; }

    private static void updateScan() {
        Set<String> services = new LinkedHashSet<>();
        boolean any = discovery != null, all = any, again = false;
        for (Scan s : scans.values()) {
            if (!s.started) continue;
            any = true;
            again |= s.settings.getCallbackType() != ScanSettings.CALLBACK_TYPE_FIRST_MATCH;
            all |= s.filters == null || s.filters.isEmpty();
            if (s.filters == null) continue;
            for (ScanFilter f : s.filters) {
                if (f.getServiceUuid() != null && f.getServiceUuidMask() == null) services.add(f.getServiceUuid().toString());
                else all = true;
            }
        }
        String[] which = all ? null : services.toArray(new String[0]);
        String now = any ? again + " " + Arrays.toString(which) : null;
        if (java.util.Objects.equals(now, scanning)) return;
        scanning = now;
        if (any) {
            scan(which, again);
        } else {
            stopScan();
            save();
        }
    }

    static void onFound(String id, String name, int rssi, byte[] record, boolean connectable) {
        long time = SystemClock.elapsedRealtimeNanos();
        thread().post(() -> {
            Remote r = remote(id, name);
            BluetoothDevice d = r.device();
            ScanResult result = new ScanResult(d, connectable ? 0x1B : 0x10 /* legacy; connectable, scannable */,
                    BluetoothDevice.PHY_LE_1M, ScanResult.PHY_UNUSED, ScanResult.SID_NOT_PRESENT, ScanResult.TX_POWER_NOT_PRESENT, rssi,
                    ScanResult.PERIODIC_INTERVAL_NOT_PRESENT, (ScanRecord) Hidden.callStatic(ScanRecord.class, "parseFromBytes", (Object) record), time);
            for (Scan s : new ArrayList<>(scans.values())) if (s.started && matches(s, result)) deliver(s, result);
            if (discovery != null && discovery.add(r.address)) {
                broadcast(new Intent(BluetoothDevice.ACTION_FOUND).putExtra(BluetoothDevice.EXTRA_DEVICE, d)
                        .putExtra(BluetoothDevice.EXTRA_RSSI, (short) rssi).putExtra(BluetoothDevice.EXTRA_NAME, r.name)
                        .putExtra(BluetoothDevice.EXTRA_CLASS, (Parcelable) Hidden.newInstance(BluetoothClass.class, BluetoothClass.Device.Major.UNCATEGORIZED)));
            }
        });
    }

    private static boolean matches(Scan s, ScanResult r) {
        if (s.filters == null || s.filters.isEmpty()) return true;
        for (ScanFilter f : s.filters) if (f.matches(r)) return true;
        return false;
    }

    private static void deliver(Scan s, ScanResult r) {
        int type = s.settings.getCallbackType();
        String address = r.getDevice().getAddress();
        boolean known = s.last.put(address, r) != null;
        if (s.settings.getReportDelayMillis() > 0) return;  // with the batch
        if ((type & ScanSettings.CALLBACK_TYPE_ALL_MATCHES) != 0) {
            if (s.callback != null) Hidden.call(s.callback, "onScanResult", r);
            else send(s, type, r);
        } else if (!known && (type & ScanSettings.CALLBACK_TYPE_FIRST_MATCH) != 0) {
            if (s.callback != null) Hidden.call(s.callback, "onFoundOrLost", true, r);
            else send(s, ScanSettings.CALLBACK_TYPE_FIRST_MATCH, r);
        }
    }

    private static void send(Scan s, int type, ScanResult... results) {
        try {
            s.intent.send(SystemIntents.app(), 0, new Intent()
                    .putParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, new ArrayList<>(Arrays.asList(results)))
                    .putExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, type));
        } catch (PendingIntent.CanceledException e) {
            end(s);
        }
    }

    private static void start(Scan s, ScanSettings settings, List<ScanFilter> filters) {
        s.settings = settings;
        s.filters = filters;
        s.started = true;
        long batch = settings.getReportDelayMillis();
        boolean lost = (settings.getCallbackType() & ScanSettings.CALLBACK_TYPE_MATCH_LOST) != 0;
        if (batch > 0 || lost) {
            long period = batch > 0 ? batch : LOST_AFTER_MS / 2;
            s.flush = new Runnable() {
                @Override public void run() {
                    if (batch > 0) flush(s); else lost(s);
                    thread().postDelayed(this, period);
                }
            };
            thread().postDelayed(s.flush, period);
        }
        updateScan();
    }

    private static void flush(Scan s) {
        List<ScanResult> all = new ArrayList<>(s.last.values());
        s.last.clear();
        if (all.isEmpty()) return;
        if (s.callback != null) Hidden.call(s.callback, "onBatchScanResults", all);
        else send(s, ScanSettings.CALLBACK_TYPE_ALL_MATCHES, all.toArray(new ScanResult[0]));
    }

    private static void lost(Scan s) {
        long before = SystemClock.elapsedRealtimeNanos() - LOST_AFTER_MS * 1_000_000L;
        for (ScanResult r : new ArrayList<>(s.last.values())) {
            if (r.getTimestampNanos() > before) continue;
            s.last.remove(r.getDevice().getAddress());
            if (s.callback != null) Hidden.call(s.callback, "onFoundOrLost", false, r);
            else send(s, ScanSettings.CALLBACK_TYPE_MATCH_LOST, r);
        }
    }

    private static void end(Scan s) {
        scans.remove(s.id);
        if (s.flush != null) thread().removeCallbacks(s.flush);
        updateScan();
    }

    // ---- android.bluetooth.IBluetoothGatt

    /** A BluetoothGatt of the app. */
    private static final class Client {
        int id;
        Object callback;  // IBluetoothGattCallback
        final Map<String, Boolean> links = new HashMap<>();  // address -> whether it is a direct connection (no "autoConnect")
        final Set<String> notified = new HashSet<>();        // "address handle"
        List<Object[]> reliable;                             // {handle, value} of a reliable write

        void tell(String what, Object... args) {
            try {
                Hidden.call(callback, what, args);
            } catch (RuntimeException e) {
                Log.w(TAG, "bluetooth: " + what, e);
            }
        }
    }

    private static final Map<Integer, Client> clients = new LinkedHashMap<>();  // (on the thread)

    private static List<Client> clientsOf(Remote r) {
        List<Client> all = new ArrayList<>();
        for (Client c : clients.values()) if (c.links.containsKey(r.address)) all.add(c);
        return all;
    }

    private static void await(Remote r, String what, Client c) {
        r.waiting.computeIfAbsent(what, k -> new ArrayDeque<>()).add(c);
    }
    private static Client answered(Remote r, String what) {
        ArrayDeque<Client> q = r.waiting.get(what);
        return q == null ? null : q.poll();
    }

    /** On the thread, for a client and a device it is connected to. */
    private interface On { void run(Client c, Remote r); }
    private static void on(int client, String address, On f) {
        thread().post(() -> {
            Client c = clients.get(client);
            Remote r = known(address);
            if (c != null && r != null && r.link == BluetoothProfile.STATE_CONNECTED && c.links.containsKey(address)) f.run(c, r);
        });
    }

    static final class Gatt {
        // -- scanning

        public void registerScanner(Object callback, Object source, Object attribution, Object receiver) {
            reply(receiver, null);
            Scan s = new Scan();
            s.id = newId();
            s.callback = callback;
            thread().post(() -> {
                scans.put(s.id, s);
                Hidden.call(callback, "onScannerRegistered", 0, s.id);
            });
        }
        public void unregisterScanner(int id, Object attribution, Object receiver) { stopScan(id, attribution, receiver); }
        public void startScan(int id, ScanSettings settings, List<ScanFilter> filters, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Scan s = scans.get(id);
                if (s == null) return;
                if (HostPermissions.bluetoothDenied()) {
                    Hidden.call(s.callback, "onScanManagerErrorCallback", ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED);
                } else {
                    start(s, settings, filters);
                }
            });
        }
        public void startScanForIntent(PendingIntent intent, ScanSettings settings, List<ScanFilter> filters, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                for (Scan s : scans.values()) if (intent.equals(s.intent)) return;
                Scan s = new Scan();
                s.id = newId();
                s.intent = intent;
                scans.put(s.id, s);
                start(s, settings, filters);
            });
        }
        public void stopScan(int id, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Scan s = scans.get(id);
                if (s != null) end(s);
            });
        }
        public void stopScanForIntent(PendingIntent intent, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                for (Scan s : new ArrayList<>(scans.values())) if (intent.equals(s.intent)) end(s);
            });
        }
        public void flushPendingBatchResults(int id, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Scan s = scans.get(id);
                if (s != null && s.started && s.settings.getReportDelayMillis() > 0) flush(s);
            });
        }
        /** For "first match" and "match lost": counted here, so there is no end of them. */
        public void numHwTrackFiltersAvailable(Object attribution, Object receiver) { reply(receiver, 32); }

        // -- connections

        public void getDevicesMatchingConnectionStates(int[] states, Object attribution, Object receiver) {
            List<BluetoothDevice> all = new ArrayList<>();
            synchronized (byAddress) {
                for (Remote r : byAddress.values()) {
                    int is = r.asks ? BluetoothProfile.STATE_CONNECTED : r.link;
                    for (int s : states) if (s == is && s != BluetoothProfile.STATE_DISCONNECTED) all.add(r.device());
                }
            }
            reply(receiver, all);
        }

        public void registerClient(ParcelUuid app, Object callback, boolean eatt, Object attribution, Object receiver) {
            reply(receiver, null);
            Client c = new Client();
            c.id = newId();
            c.callback = callback;
            thread().post(() -> {
                clients.put(c.id, c);
                c.tell("onClientRegistered", BluetoothGatt.GATT_SUCCESS, c.id);
            });
        }
        public void unregisterClient(int id, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Client c = clients.remove(id);
                if (c == null) return;
                for (String address : c.links.keySet()) leave(known(address));
            });
        }

        public void clientConnect(int id, String address, int type, boolean direct, int transport, boolean opportunistic, int phy,
                Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Client c = clients.get(id);
                if (c == null) return;
                Remote r = known(address);
                if (r == null || HostPermissions.bluetoothDenied()) {
                    // An address that iOS has not told: it cannot be looked for by that.
                    thread().postDelayed(() -> c.tell("onClientConnectionState", GATT_ERROR, id, false, address), 1000);
                    return;
                }
                c.links.put(address, direct);
                if (r.link == BluetoothProfile.STATE_CONNECTED) {
                    c.tell("onClientConnectionState", BluetoothGatt.GATT_SUCCESS, id, true, address);
                    return;
                }
                if (r.link == BluetoothProfile.STATE_DISCONNECTED) {
                    r.link = BluetoothProfile.STATE_CONNECTING;
                    connect(r.id);
                }
                // iOS waits for the device forever; Android does only for "autoConnect".
                if (direct) thread().postDelayed(() -> {
                    if (r.link != BluetoothProfile.STATE_CONNECTING || clients.get(id) != c || c.links.remove(address) == null) return;
                    leave(r);
                    c.tell("onClientConnectionState", GATT_ERROR, id, false, address);
                }, CONNECT_TIMEOUT_MS);
            });
        }
        public void clientDisconnect(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Client c = clients.get(id);
                Remote r = known(address);
                if (c == null || r == null || !c.links.containsKey(address)) return;
                if (r.link == BluetoothProfile.STATE_CONNECTED && clientsOf(r).size() == 1) {
                    c.links.put(address, true);  // (not again by itself)
                    disconnect(r.id);            // onConnection tells
                    return;
                }
                c.links.remove(address);
                leave(r);
                c.tell("onClientConnectionState", BluetoothGatt.GATT_SUCCESS, id, false, address);
            });
        }
        /** A client has gone: the last one ends the connection. */
        private static void leave(Remote r) {
            if (r == null || !clientsOf(r).isEmpty() || r.link == BluetoothProfile.STATE_DISCONNECTED) return;
            if (r.link == BluetoothProfile.STATE_CONNECTING) r.link = BluetoothProfile.STATE_DISCONNECTED;
            disconnect(r.id);
        }

        public void discoverServices(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> {
                if (r.what != null) {
                    c.tell("onSearchComplete", address, services(r), BluetoothGatt.GATT_SUCCESS);
                    return;
                }
                await(r, "services", c);
                if (r.discovering) return;
                r.discovering = true;
                discover(r.id);
            });
        }
        public void discoverServiceByUuid(int id, String address, ParcelUuid uuid, Object attribution, Object receiver) {
            discoverServices(id, address, attribution, receiver);
        }
        public void refreshDevice(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> r.what = null);
        }

        // -- reading and writing

        public void readCharacteristic(int id, String address, int handle, int auth, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> {
                await(r, "read " + handle, c);
                read(r.id, handle);
            });
        }
        public void readDescriptor(int id, String address, int handle, int auth, Object attribution, Object receiver) {
            readCharacteristic(id, address, handle, auth, attribution, receiver);
        }
        public void writeCharacteristic(int id, String address, int handle, int type, int auth, byte[] value, Object attribution, Object receiver) {
            reply(receiver, 0 /* BluetoothStatusCodes.SUCCESS */);
            byte[] copy = value.clone();
            on(id, address, (c, r) -> {
                if (c.reliable != null) {  // sent with endReliableWrite; the app compares what it hears
                    c.reliable.add(new Object[] {handle, copy});
                    c.tell("onCharacteristicWrite", address, BluetoothGatt.GATT_SUCCESS, handle, copy);
                    return;
                }
                put(r, handle, copy, c, type != BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            });
        }
        public void writeDescriptor(int id, String address, int handle, int auth, byte[] value, Object attribution, Object receiver) {
            reply(receiver, 0);
            byte[] copy = value.clone();
            on(id, address, (c, r) -> put(r, handle, copy, c, true));
        }
        private static void put(Remote r, int handle, byte[] value, Client c, boolean response) {
            await(r, "write " + handle, c);
            r.writing.computeIfAbsent(handle, k -> new ArrayDeque<>()).add(value);
            write(r.id, handle, value, response);
        }
        public void beginReliableWrite(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> c.reliable = new ArrayList<>());
        }
        public void endReliableWrite(int id, String address, boolean execute, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> {
                List<Object[]> all = c.reliable;
                c.reliable = null;
                if (all == null) return;
                // (Their own answers are not told: null waits for them.)
                if (execute) for (Object[] w : all) put(r, (Integer) w[0], (byte[]) w[1], NOBODY, true);
                c.tell("onExecuteWrite", address, BluetoothGatt.GATT_SUCCESS);
            });
        }
        public void registerForNotification(int id, String address, int handle, boolean on, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> {
                if (on) c.notified.add(address + " " + handle);
                else c.notified.remove(address + " " + handle);
            });
        }

        // -- the connection itself

        public void readRemoteRssi(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> {
                await(r, "rssi", c);
                rssi(r.id);
            });
        }
        /** iOS has agreed on the largest one already. */
        public void configureMTU(int id, String address, int mtu, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> c.tell("onConfigureMTU", address, mtu(r.id), BluetoothGatt.GATT_SUCCESS));
        }
        public void connectionParameterUpdate(int id, String address, int priority, Object attribution, Object receiver) {
            reply(receiver, null);
            int interval = priority == BluetoothGatt.CONNECTION_PRIORITY_HIGH ? 12 : 24;  // of 1.25 ms
            on(id, address, (c, r) -> c.tell("onConnectionUpdated", address, interval, 0, 500, BluetoothGatt.GATT_SUCCESS));
        }
        public void clientReadPhy(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> c.tell("onPhyRead", address, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_SUCCESS));
        }
        public void clientSetPreferredPhy(int id, String address, int tx, int rx, int options, Object attribution, Object receiver) {
            reply(receiver, null);
            on(id, address, (c, r) -> c.tell("onPhyUpdate", address, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_SUCCESS));
        }

        // -- being a device oneself

        public void registerServer(ParcelUuid app, Object callback, boolean eatt, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = new Server();
                s.id = newId();
                s.callback = callback;
                boolean denied = HostPermissions.bluetoothDenied();
                if (!denied) servers.put(s.id, s);
                s.tell("onServerRegistered", denied ? BluetoothGatt.GATT_FAILURE : BluetoothGatt.GATT_SUCCESS, s.id);
            });
        }
        public void unregisterServer(int id, Object attribution, Object receiver) {
            clearServices(id, attribution, receiver);
            thread().post(() -> servers.remove(id));
        }
        public void addService(int id, BluetoothGattService service, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = servers.get(id);
                if (s != null) serve(s, service);
            });
        }
        public void removeService(int id, int handle, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = servers.get(id);
                if (s != null && s.services.remove(handle) != null) stopServing(handle);
            });
        }
        public void clearServices(int id, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = servers.get(id);
                if (s == null) return;
                for (int handle : s.services.keySet()) stopServing(handle);
                s.services.clear();
            });
        }
        /** (iOS does not let an app ask for a connection from this side: whoever is there is.) */
        public void serverConnect(int id, String address, boolean direct, int transport, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = servers.get(id);
                if (s != null && centrals.containsKey(address)) s.tell("onServerConnectionState", BluetoothGatt.GATT_SUCCESS, id, true, address);
            });
        }
        /** (Nor end one: the app hears that it is over, until the other side asks for something again.) */
        public void serverDisconnect(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> gone(centrals.get(address)));
        }
        public void sendResponse(int id, String address, int request, int status, int offset, byte[] value, Object attribution, Object receiver) {
            reply(receiver, null);
            byte[] copy = value == null ? null : value.clone();
            thread().post(() -> answer(request, status, copy));
        }
        public void sendNotification(int id, String address, int handle, boolean confirm, byte[] value, Object attribution, Object receiver) {
            reply(receiver, 0 /* BluetoothStatusCodes.SUCCESS */);
            byte[] copy = value.clone();
            thread().post(() -> {
                Server s = servers.get(id);
                Central c = centrals.get(address);
                if (s == null) return;
                if (c == null || !c.subscribed.contains(handle)) {  // it goes nowhere, which the sender does not hear
                    s.tell("onNotificationSent", address, BluetoothGatt.GATT_SUCCESS);
                    return;
                }
                telling.add(status -> s.tell("onNotificationSent", address, status));
                tell(c.r.id, handle, copy);
            });
        }
        public void serverReadPhy(int id, String address, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Server s = servers.get(id);
                if (s != null) s.tell("onPhyRead", address, BluetoothDevice.PHY_LE_1M, BluetoothDevice.PHY_LE_1M, BluetoothGatt.GATT_SUCCESS);
            });
        }

        // -- advertising

        public void startAdvertisingSet(Object parameters, AdvertiseData data, AdvertiseData response, Object periodic, AdvertiseData periodicData,
                int duration, int events, int server, Object callback, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                Advertiser a = new Advertiser();
                a.id = newId();
                a.callback = callback;
                a.data = data;
                a.response = response;
                a.on = true;
                int cannot = HostPermissions.bluetoothDenied() ? AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR
                        : a.possible() ? 0 : AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED;
                if (cannot != 0) {
                    a.tell("onAdvertisingSetStarted", -1, 0, cannot);
                    return;
                }
                advertisers.put(a.id, a);
                updateAdvertising(status -> {
                    if (status != 0) advertisers.remove(a.id);
                    else a.endAfter(duration);
                    a.tell("onAdvertisingSetStarted", status == 0 ? a.id : -1, 0, status);
                });
            });
        }
        public void stopAdvertisingSet(Object callback, Object attribution, Object receiver) {
            reply(receiver, null);
            thread().post(() -> {
                for (Advertiser a : new ArrayList<>(advertisers.values())) {
                    if (a.callback != callback) continue;
                    advertisers.remove(a.id);
                    thread().removeCallbacks(a.end);
                    updateAdvertising(status -> {});
                    a.tell("onAdvertisingSetStopped", a.id);
                }
            });
        }
        private static void change(int id, java.util.function.Consumer<Advertiser> how, java.util.function.BiConsumer<Advertiser, Integer> then) {
            thread().post(() -> {
                Advertiser a = advertisers.get(id);
                if (a == null) return;
                how.accept(a);
                if (a.possible()) updateAdvertising(status -> then.accept(a, status));
                else then.accept(a, AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED);
            });
        }
        public void enableAdvertisingSet(int id, boolean on, int duration, int events, Object attribution, Object receiver) {
            reply(receiver, null);
            change(id, a -> a.on = on, (a, status) -> {
                a.endAfter(on ? duration : 0);
                a.tell("onAdvertisingEnabled", id, on, status);
            });
        }
        public void setAdvertisingData(int id, AdvertiseData data, Object attribution, Object receiver) {
            reply(receiver, null);
            change(id, a -> a.data = data, (a, status) -> a.tell("onAdvertisingDataSet", id, status));
        }
        public void setScanResponseData(int id, AdvertiseData data, Object attribution, Object receiver) {
            reply(receiver, null);
            change(id, a -> a.response = data, (a, status) -> a.tell("onScanResponseDataSet", id, status));
        }
        public void setAdvertisingParameters(int id, Object parameters, Object attribution, Object receiver) {
            reply(receiver, null);
            change(id, a -> {}, (a, status) -> a.tell("onAdvertisingParametersUpdated", id, 0, 0));
        }
        public void getOwnAddress(int id, Object attribution, Object receiver) {
            reply(receiver, null);
            change(id, a -> {}, (a, status) -> a.tell("onOwnAddressRead", id, 1 /* random */, "02:00:00:00:00:00"));
        }
    }

    // ---- being a device oneself (runtime/media/bluetooth_peripheral.mm)

    static native void serve(int handle, String uuid, boolean primary, int[] included, int[] what, String[] uuids, byte[][] values);
    static native void stopServing(int handle);
    static native void advertise(String name, String[] services, byte[] beacon);
    static native void stopAdvertising();
    static native void respond(int request, int status, byte[] value);
    static native void tell(String central, int handle, byte[] value);

    private static void call(Object callback, String what, Object... args) {
        try {
            Hidden.call(callback, what, args);
        } catch (RuntimeException e) {
            Log.w(TAG, "bluetooth: " + what, e);
        }
    }

    /** A BluetoothGattServer of the app. */
    private static final class Server {
        int id;
        Object callback;  // IBluetoothGattServerCallback
        final Map<Integer, BluetoothGattService> services = new LinkedHashMap<>();
        void tell(String what, Object... args) { call(callback, what, args); }

        BluetoothGattCharacteristic characteristic(int handle) {
            for (BluetoothGattService s : services.values()) {
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) if (c.getInstanceId() == handle) return c;
            }
            return null;
        }
    }

    /**
     * A phone or computer that uses a server here. iOS says neither that it has connected nor that it
     * has left: it is there from the first thing it asks for, and has gone when it wants no more
     * notifications and is quiet.
     */
    private static final class Central {
        Remote r;
        int mtu = 23;
        long heard;
        boolean listened;  // has had notifications
        final Set<Integer> subscribed = new HashSet<>();
    }

    private static final int QUIET_MS = 20_000, QUIET_AFTER_LISTENING_MS = 2_000;
    private static final Map<Integer, Server> servers = new LinkedHashMap<>();  // (on the thread)
    private static final Map<String, Central> centrals = new LinkedHashMap<>();  // likewise, by address
    private static final ArrayDeque<IntConsumer> telling = new ArrayDeque<>();   // notifications under way
    private static int nextHandle = 40, nextOwnRequest = 1 << 24;

    private static Server serverOf(int handle) {
        for (Server s : servers.values()) if (s.characteristic(handle) != null) return s;
        return null;
    }

    private static void serve(Server s, BluetoothGattService service) {
        List<Integer> what = new ArrayList<>();
        List<String> uuids = new ArrayList<>();
        List<byte[]> values = new ArrayList<>();
        int handle = nextHandle++;
        Hidden.call(service, "setInstanceId", handle);
        int[] included = service.getIncludedServices().stream().mapToInt(BluetoothGattService::getInstanceId).toArray();
        nextHandle += included.length;
        for (BluetoothGattCharacteristic c : service.getCharacteristics()) {
            nextHandle++;  // (its declaration)
            Hidden.call(c, "setInstanceId", nextHandle);
            java.util.Collections.addAll(what, 0, nextHandle++, c.getProperties(), c.getPermissions());
            uuids.add(c.getUuid().toString());
            values.add(null);
            for (BluetoothGattDescriptor d : c.getDescriptors()) {
                Hidden.call(d, "setInstanceId", nextHandle);
                java.util.Collections.addAll(what, 1, nextHandle++, 0, d.getPermissions());
                uuids.add(d.getUuid().toString());
                values.add(d.getValue());
            }
        }
        s.services.put(handle, service);
        serve(handle, service.getUuid().toString(), service.getType() == BluetoothGattService.SERVICE_TYPE_PRIMARY, included,
                what.stream().mapToInt(i -> i).toArray(), uuids.toArray(new String[0]), values.toArray(new byte[0][]));
    }

    static void onServed(int handle, int status) {
        thread().post(() -> {
            for (Server s : servers.values()) {
                BluetoothGattService service = s.services.get(handle);
                if (service == null) continue;
                if (status != 0) s.services.remove(handle);
                s.tell("onServiceAdded", status, service);
            }
        });
    }

    private static Central central(String id, int mtu) {
        Remote r = remote(id, null);
        Central c = centrals.get(r.address);
        if (c == null) {
            c = new Central();
            c.r = r;
            r.asks = true;
            if (centrals.isEmpty()) thread().postDelayed(LOOK_WHO_LEFT, 1000);
            centrals.put(r.address, c);
            broadcast(new Intent(BluetoothDevice.ACTION_ACL_CONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, r.device())
                    .putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_LE));
            for (Server s : servers.values()) s.tell("onServerConnectionState", BluetoothGatt.GATT_SUCCESS, s.id, true, r.address);
        }
        c.heard = SystemClock.uptimeMillis();
        if (c.mtu != mtu) {
            c.mtu = mtu;
            for (Server s : servers.values()) s.tell("onMtuChanged", r.address, mtu);
        }
        return c;
    }

    private static void gone(Central c) {
        if (c == null || centrals.remove(c.r.address) == null) return;
        c.r.asks = false;
        for (Server s : servers.values()) s.tell("onServerConnectionState", BluetoothGatt.GATT_SUCCESS, s.id, false, c.r.address);
        broadcast(new Intent(BluetoothDevice.ACTION_ACL_DISCONNECTED).putExtra(BluetoothDevice.EXTRA_DEVICE, c.r.device())
                .putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_LE));
    }

    private static final Runnable LOOK_WHO_LEFT = new Runnable() {
        @Override public void run() {
            long now = SystemClock.uptimeMillis();
            for (Central c : new ArrayList<>(centrals.values())) {
                if (c.subscribed.isEmpty() && now - c.heard > (c.listened ? QUIET_AFTER_LISTENING_MS : QUIET_MS)) gone(c);
            }
            if (!centrals.isEmpty()) thread().postDelayed(this, 1000);
        }
    };

    private static void radioOff() {
        for (Central c : new ArrayList<>(centrals.values())) gone(c);
        answers.clear();
        for (Advertiser a : advertisers.values()) thread().removeCallbacks(a.end);
        advertisers.clear();
        advertised = null;
    }

    // -- what is asked of a server

    /** Of the app, for one request of iOS's: a long write comes to the app in parts, and iOS wants one answer. */
    private static final class Answer {
        int left = 1, status;
    }

    private static final Map<Integer, Answer> answers = new HashMap<>();  // (on the thread)

    private static void answer(int request, int status, byte[] value) {
        Answer a = answers.get(request);
        if (a == null) return;  // (one that iOS answers itself, or a second answer)
        if (a.status == 0) a.status = status;
        if (--a.left > 0) return;
        answers.remove(request);
        respond(request, a.status, value);
    }

    /** @param value of a write; null: a read. @param index of @param count parts of a long write */
    static void onRequest(String id, int mtu, int request, int handle, int offset, byte[] value, int index, int count) {
        thread().post(() -> {
            Server s = serverOf(handle);
            if (s == null) {
                if (index == 0) respond(request, 1 /* invalid handle */, null);
                return;
            }
            Central c = central(id, mtu);
            if (index == 0) {
                Answer a = new Answer();
                if (count > 1) a.left = count + 1;  // and for "execute"
                answers.put(request, a);
            }
            if (value == null) {
                s.tell("onCharacteristicReadRequest", c.r.address, request, offset, offset > 0, handle);
                return;
            }
            // (iOS does not say whether the other side waits for an answer.)
            boolean waits = (s.characteristic(handle).getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
            s.tell("onCharacteristicWriteRequest", c.r.address, request, offset, value.length, count > 1, waits, handle, value);
            if (!waits) answer(request, 0, null);
            if (count > 1 && index == count - 1) s.tell("onExecuteWrite", c.r.address, request, true);
        });
    }

    /** iOS keeps the "client characteristic configuration" itself: the app hears of it as of a write. */
    static void onSubscribed(String id, int mtu, int handle, boolean on) {
        thread().post(() -> {
            Server s = serverOf(handle);
            if (s == null) return;
            Central c = central(id, mtu);
            c.listened = true;
            if (on) c.subscribed.add(handle);
            else c.subscribed.remove(handle);
            BluetoothGattCharacteristic what = s.characteristic(handle);
            BluetoothGattDescriptor d = what.getDescriptor(UUID.fromString(CONFIGURATION));
            if (d == null) return;
            boolean notifies = (what.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
            byte[] value = !on ? BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                    : notifies ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            s.tell("onDescriptorWriteRequest", c.r.address, nextOwnRequest++, 0, 2, false, true, (int) Hidden.call(d, "getInstanceId"), value.clone());
        });
    }

    static void onTold(int status) {
        thread().post(() -> {
            IntConsumer c = telling.poll();
            if (c != null) c.accept(status);
        });
    }

    // -- advertising: iOS has one advertisement for an app, with services and a name. All sets share it.

    private static final class Advertiser {
        int id;
        Object callback;  // IAdvertisingSetCallback
        AdvertiseData data, response;
        boolean on;
        final Runnable end = () -> {
            on = false;
            updateAdvertising(status -> {});
            tell("onAdvertisingEnabled", id, false, 0);
        };
        void tell(String what, Object... args) { call(callback, what, args); }

        /** @param duration of 10 ms; 0: until it is stopped */
        void endAfter(int duration) {
            thread().removeCallbacks(end);
            if (duration > 0) thread().postDelayed(end, duration * 10L);
        }

        /** Whether anything is left of it on iOS, which sends no data of an app's own. */
        boolean possible() {
            Advertisement all = new Advertisement();
            all.add(this);
            if (!all.lacks) return true;
            Log.w(TAG, "bluetooth: iOS advertises services and a name only, not other data");
            return all.name != null || all.beacon != null || !all.services.isEmpty();
        }
    }

    private static final class Advertisement {
        String name;
        final Set<String> services = new LinkedHashSet<>();
        byte[] beacon;  // an iBeacon's, from its UUID on
        boolean lacks;  // iOS cannot send all of it

        void add(Advertiser a) {
            for (AdvertiseData d : new AdvertiseData[] {a.data, a.response}) {
                if (d == null) continue;
                if (d.getIncludeDeviceName()) name = android.os.Build.MODEL;
                if (d.getServiceUuids() != null) for (ParcelUuid u : d.getServiceUuids()) services.add(u.toString());
                lacks |= !d.getServiceData().isEmpty();
                for (int i = 0; i < d.getManufacturerSpecificData().size(); i++) {
                    byte[] v = d.getManufacturerSpecificData().valueAt(i);
                    if (d.getManufacturerSpecificData().keyAt(i) == 0x4C && v.length == 23 && v[0] == 2 && v[1] == 0x15) {
                        beacon = Arrays.copyOfRange(v, 2, 23);
                    } else {
                        lacks = true;
                    }
                }
            }
        }
    }

    private static final Map<Integer, Advertiser> advertisers = new LinkedHashMap<>();  // (on the thread)
    private static final ArrayDeque<IntConsumer> starting = new ArrayDeque<>();         // who waits for onAdvertising
    private static String advertised;  // what iOS sends now

    private static void updateAdvertising(IntConsumer done) {
        Advertisement all = new Advertisement();
        boolean any = false;
        for (Advertiser a : advertisers.values()) {
            if (!a.on) continue;
            any = true;
            all.add(a);
        }
        String now = any ? all.name + " " + all.services + " " + Arrays.toString(all.beacon) : null;
        if (java.util.Objects.equals(now, advertised)) {
            done.accept(0);
            return;
        }
        advertised = now;
        if (!any) {
            stopAdvertising();
            done.accept(0);
            return;
        }
        starting.add(done);
        advertise(all.name, all.services.toArray(new String[0]), all.beacon);
    }

    static void onAdvertising(int status) {
        thread().post(() -> {
            if (status != 0) advertised = null;
            IntConsumer c = starting.poll();
            if (c != null) c.accept(status);
        });
    }

    private static final Client NOBODY = new Client();

    // ---- what CoreBluetooth tells

    static void onConnection(String id, boolean connected, int status) {
        thread().post(() -> {
            Remote r = remote(id, null);
            if (connected && clientsOf(r).isEmpty()) {  // nobody wants it any more
                disconnect(id);
                return;
            }
            boolean was = r.link == BluetoothProfile.STATE_CONNECTED;
            r.link = connected ? BluetoothProfile.STATE_CONNECTED : BluetoothProfile.STATE_DISCONNECTED;
            r.what = null;
            r.discovering = false;
            r.waiting.clear();
            r.writing.clear();
            if (connected) save();
            if (connected || was) {
                broadcast(new Intent(connected ? BluetoothDevice.ACTION_ACL_CONNECTED : BluetoothDevice.ACTION_ACL_DISCONNECTED)
                        .putExtra(BluetoothDevice.EXTRA_DEVICE, r.device()).putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_LE));
            }
            boolean again = false;
            for (Client c : clientsOf(r)) {
                if (!connected) {
                    c.reliable = null;
                    c.notified.removeIf(n -> n.startsWith(r.address));
                    if (c.links.get(r.address)) c.links.remove(r.address);
                    else again = true;  // "autoConnect": whenever it is around
                }
                c.tell("onClientConnectionState", status, c.id, connected, r.address);
            }
            if (again && !clientsOf(r).isEmpty() && lastState == BluetoothAdapter.STATE_ON) {
                r.link = BluetoothProfile.STATE_CONNECTING;
                thread().postDelayed(() -> {
                    if (r.link == BluetoothProfile.STATE_CONNECTING && !clientsOf(r).isEmpty()) connect(r.id);
                }, status == GATT_ERROR ? 2000 : 0);
            }
        });
    }

    /** @param what kind (0 service, 1 characteristic, 2 descriptor, 3 included service), handle, properties of each */
    static void onServices(String id, int status, int[] what, String[] uuids) {
        thread().post(() -> {
            Remote r = remote(id, null);
            r.discovering = false;
            r.what = what;
            r.uuids = uuids;
            r.descriptors.clear();
            for (int i = 0; what != null && i < uuids.length; i++) if (what[3 * i] == 2) r.descriptors.add(what[3 * i + 1]);
            for (Client c; (c = answered(r, "services")) != null; ) {
                c.tell("onSearchComplete", r.address, what == null ? new ArrayList<>() : services(r), status);
            }
        });
    }

    /** Each client's own: they keep values in them. */
    private static List<BluetoothGattService> services(Remote r) {
        List<BluetoothGattService> all = new ArrayList<>();
        BluetoothGattService s = null;
        BluetoothGattCharacteristic c = null;
        for (int i = 0; i < r.uuids.length; i++) {
            UUID uuid = UUID.fromString(r.uuids[i]);
            int handle = r.what[3 * i + 1], more = r.what[3 * i + 2];
            switch (r.what[3 * i]) {
                case 0:
                    all.add(s = (BluetoothGattService) Hidden.newInstance(BluetoothGattService.class, uuid, handle, more));
                    break;
                case 1:
                    s.addCharacteristic(c = (BluetoothGattCharacteristic) Hidden.newInstance(BluetoothGattCharacteristic.class, uuid, handle, more, 0));
                    break;
                case 2:
                    c.addDescriptor((BluetoothGattDescriptor) Hidden.newInstance(BluetoothGattDescriptor.class, uuid, handle, 0));
                    break;
                default:  // (BluetoothGatt finds the service that it stands for)
                    Hidden.call(s, "addIncludedService", Hidden.newInstance(BluetoothGattService.class, uuid, handle, more));
            }
        }
        return all;
    }

    static void onValue(String id, int handle, int status, byte[] value, boolean notified) {
        thread().post(() -> {
            Remote r = remote(id, null);
            if (notified) {
                for (Client c : clientsOf(r)) if (c.notified.contains(r.address + " " + handle)) c.tell("onNotify", r.address, handle, value);
                return;
            }
            Client c = answered(r, "read " + handle);
            if (c != null) c.tell(r.descriptors.contains(handle) ? "onDescriptorRead" : "onCharacteristicRead", r.address, status, handle, value);
        });
    }

    static void onWritten(String id, int handle, int status) {
        thread().post(() -> {
            Remote r = remote(id, null);
            ArrayDeque<byte[]> values = r.writing.get(handle);
            byte[] value = values == null ? null : values.poll();
            Client c = answered(r, "write " + handle);
            if (c == null || c == NOBODY) return;
            c.tell(r.descriptors.contains(handle) ? "onDescriptorWrite" : "onCharacteristicWrite", r.address, status, handle,
                    value == null ? new byte[0] : value);
        });
    }

    static void onRssi(String id, int rssi, int status) {
        thread().post(() -> {
            Remote r = remote(id, null);
            Client c = answered(r, "rssi");
            if (c != null) c.tell("onReadRemoteRssi", r.address, rssi, status);
        });
    }

    static void onServicesChanged(String id) {
        thread().post(() -> {
            Remote r = remote(id, null);
            r.what = null;
            for (Client c : clientsOf(r)) c.tell("onServiceChanged", r.address);
        });
    }
}
