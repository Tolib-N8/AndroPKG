package dev.andropkg.test.bluetooth;

import android.app.Activity;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.ParcelUuid;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Bluetooth LE with the pretend devices of runtime/media/bluetooth.mm. */
public class MainActivity extends Activity {
    static final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private static final UUID HEART = of("180d"), RATE = of("2a37"), PLACE = of("2a38"), CONTROL = of("2a39"), BATTERY = of("180f"),
            LEVEL = of("2a19"), CONFIGURATION = of("2902"), DESCRIPTION = of("2901"),
            SERIAL = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"), RX = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
            TX = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"), SECRET = UUID.fromString("6e400004-b5a3-f393-e0a9-e50e24dcca9e");

    private static UUID of(String s) { return UUID.fromString("0000" + s + "-0000-1000-8000-00805f9b34fb"); }

    private BluetoothManager manager;
    private BluetoothAdapter adapter;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("Bluetooth");
        setContentView(t);
        manager = getSystemService(BluetoothManager.class);
        adapter = manager.getAdapter();
        PackageManager pm = getPackageManager();
        log("adapter " + (adapter != null) + " enabled=" + adapter.isEnabled()
                + " address=" + adapter.getAddress() + " bonded=" + adapter.getBondedDevices().size()
                + " feature=" + pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) + " permission="
                + (checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED));
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED);
        for (String a : new String[] {BluetoothDevice.ACTION_ACL_DISCONNECTED, BluetoothDevice.ACTION_BOND_STATE_CHANGED,
                BluetoothDevice.ACTION_FOUND, BluetoothAdapter.ACTION_DISCOVERY_STARTED, BluetoothAdapter.ACTION_DISCOVERY_FINISHED,
                BluetoothAdapter.ACTION_STATE_CHANGED}) {
            f.addAction(a);
        }
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                log("broadcast " + i.getAction().replaceAll(".*\\.", "") + (d == null ? "" : " " + d.getName())
                        + (i.hasExtra(BluetoothDevice.EXTRA_BOND_STATE) ? " " + i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, 0) : "")
                        + (i.hasExtra(BluetoothAdapter.EXTRA_STATE) ? " " + i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) : "")
                        + (i.hasExtra(BluetoothDevice.EXTRA_RSSI) ? " rssi=" + i.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) 0) : ""));
            }
        }, f);
        requestPermissions(new String[] {"android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT",
                "android.permission.BLUETOOTH_ADVERTISE"}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        log("permissions " + Arrays.toString(results));
        if (results[0] != PackageManager.PERMISSION_GRANTED) {
            adapter.getBluetoothLeScanner().startScan(new ScanCallback() {
                @Override public void onScanFailed(int error) { log("scan failed " + error); }
            });
            return;
        }
        if (!adapter.isEnabled()) {
            startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2);
            return;
        }
        new Thread(() -> {
            try {
                if (getPreferences(0).contains("address")) again(getPreferences(0).getString("address", null));
                else first();
            } catch (Throwable e) {
                log("FAILED " + e);
                e.printStackTrace();
            }
            log("done");
        }).start();
    }

    private void first() throws Exception {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        List<ScanResult> found = new ArrayList<>();
        ScanCallback all = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) {
                synchronized (found) {
                    for (ScanResult o : found) if (o.getDevice().equals(r.getDevice())) return;
                    found.add(r);
                }
                ScanRecord s = r.getScanRecord();
                events.add("scan " + r.getDevice().getName() + " type=" + type + " rssi=" + r.getRssi() + " connectable=" + r.isConnectable()
                        + " name=" + s.getDeviceName() + " uuids=" + s.getServiceUuids() + " made=" + Integer.toHexString(s.getManufacturerSpecificData().keyAt(0)) + Arrays.toString(s.getManufacturerSpecificData().valueAt(0))
                        + " battery=" + Arrays.toString(s.getServiceData(new ParcelUuid(BATTERY))) + " power=" + s.getTxPowerLevel()
                        + " flags=" + s.getAdvertiseFlags() + " bytes=" + s.getBytes().length);
            }
            @Override public void onScanFailed(int error) { events.add("scan failed " + error); }
        };
        scanner.startScan(all);
        expect("scan Pulse 7 type=1 rssi=-50 connectable=true name=Pulse 7 uuids=[0000180d-0000-1000-8000-00805f9b34fb, " + SERIAL
                + "] made=1234[1, 2, 3] battery=[87] power=-4 flags=6 bytes=62");
        expect("scan null type=1 rssi=-80 connectable=false name=null uuids=null made=499[5, 6] battery=null power=-2147483648 flags=6 bytes=62");
        scanner.stopScan(all);

        // By service, once, in batches, and with an intent.
        ScanFilter heart = new ScanFilter.Builder().setServiceUuid(new ParcelUuid(HEART)).build();
        ScanCallback once = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult r) { events.add("once " + r.getDevice().getName() + " type=" + type); }
        };
        scanner.startScan(Collections.singletonList(heart),
                new ScanSettings.Builder().setCallbackType(ScanSettings.CALLBACK_TYPE_FIRST_MATCH).build(), once);
        expect("once Pulse 7 type=2");
        scanner.stopScan(once);
        ScanCallback batches = new ScanCallback() {
            @Override public void onBatchScanResults(List<ScanResult> r) { events.add("batch " + r.size()); }
        };
        scanner.startScan(null, new ScanSettings.Builder().setReportDelay(300).build(), batches);
        expect("batch 2");
        scanner.stopScan(batches);
        events.clear();
        PendingIntent intent = PendingIntent.getBroadcast(this, 1, new Intent(this, FoundReceiver.class), PendingIntent.FLAG_MUTABLE);
        scanner.startScan(Collections.singletonList(new ScanFilter.Builder().setDeviceName("Pulse 7").build()),
                new ScanSettings.Builder().build(), intent);
        expect("intent 1 Pulse 7 type=1");
        scanner.stopScan(intent);
        Thread.sleep(200);
        events.clear();
        adapter.startDiscovery();
        Thread.sleep(200);
        log("discovering " + adapter.isDiscovering());
        adapter.cancelDiscovery();

        BluetoothDevice device = found.get(0).getDevice();
        log("device type=" + device.getType() + " bond=" + device.getBondState() + " address "
                + device.getAddress().matches("[C-F][0-9A-F](:[0-9A-F]{2}){5}"));
        getPreferences(0).edit().putString("address", device.getAddress()).commit();
        device.createBond();
        connection(device);

        // An address that was never found.
        BluetoothGatt nobody = adapter.getRemoteDevice("C0:00:00:00:00:01").connectGatt(this, false, new Callback("nobody"));
        expect("nobody state 0 status=133");
        nobody.close();
        server();
    }

    private static final UUID NOTES = UUID.fromString("a1b20001-0000-4000-8000-00805f9b0001"), TEXT = UUID.fromString("a1b20002-0000-4000-8000-00805f9b0002"),
            NEWS = UUID.fromString("a1b20003-0000-4000-8000-00805f9b0003"), QUIET = UUID.fromString("a1b20004-0000-4000-8000-00805f9b0004");

    /** The phone as a device: a service of its own, which the pretend guest uses. */
    private void server() throws Exception {
        BluetoothGattServer[] server = new BluetoothGattServer[1];
        byte[] text = "What the notes say, and it takes three packets to say it.".getBytes(StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream written = new java.io.ByteArrayOutputStream();
        server[0] = manager.openGattServer(this, new BluetoothGattServerCallback() {
            private String id(UUID u) { return u.toString().substring(4, 8); }
            @Override public void onConnectionStateChange(BluetoothDevice d, int status, int state) {
                events.add("guest state " + state + " status=" + status + " now=" + manager.getConnectedDevices(BluetoothProfile.GATT_SERVER).contains(d));
            }
            @Override public void onServiceAdded(int status, BluetoothGattService s) {
                events.add("added " + id(s.getUuid()) + " status=" + status + " kept=" + (server[0].getService(NOTES) == s));
            }
            @Override public void onMtuChanged(BluetoothDevice d, int mtu) { events.add("guest mtu " + mtu); }
            @Override public void onCharacteristicReadRequest(BluetoothDevice d, int request, int offset, BluetoothGattCharacteristic c) {
                events.add("guest reads " + id(c.getUuid()) + " from " + offset);
                server[0].sendResponse(d, request, BluetoothGatt.GATT_SUCCESS, offset, Arrays.copyOfRange(text, offset, text.length));
            }
            @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int request, BluetoothGattCharacteristic c, boolean prepared,
                    boolean answer, int offset, byte[] value) {
                events.add("guest writes " + id(c.getUuid()) + " at " + offset + " prepared=" + prepared + " answer=" + answer + " "
                        + new String(value, StandardCharsets.UTF_8));
                if (prepared) written.write(value, 0, value.length);
                if (answer) server[0].sendResponse(d, request, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            @Override public void onExecuteWrite(BluetoothDevice d, int request, boolean execute) {
                events.add("guest executes " + execute + " " + written);
                server[0].sendResponse(d, request, 0x80, 0, null);
            }
            private int told;
            private void tell(BluetoothDevice d) {
                BluetoothGattCharacteristic c = server[0].getService(NOTES).getCharacteristic(NEWS);
                server[0].notifyCharacteristicChanged(d, c, false, ("news " + ++told).getBytes(StandardCharsets.UTF_8));
            }
            @Override public void onDescriptorWriteRequest(BluetoothDevice d, int request, BluetoothGattDescriptor x, boolean prepared,
                    boolean answer, int offset, byte[] value) {
                events.add("guest writes descriptor " + id(x.getUuid()) + " of " + id(x.getCharacteristic().getUuid()) + " " + Arrays.toString(value));
                if (answer) server[0].sendResponse(d, request, BluetoothGatt.GATT_SUCCESS, offset, value);
                if (value[0] != 0) tell(d);
            }
            @Override public void onNotificationSent(BluetoothDevice d, int status) {
                events.add("told " + told + " status=" + status);
                if (told < 3) tell(d);
            }
        });
        log("server " + (server[0] != null));
        BluetoothGattService notes = new BluetoothGattService(NOTES, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic t = new BluetoothGattCharacteristic(TEXT,
                BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE);
        BluetoothGattDescriptor about = new BluetoothGattDescriptor(DESCRIPTION, BluetoothGattDescriptor.PERMISSION_READ);
        about.setValue("Notes".getBytes(StandardCharsets.UTF_8));
        t.addDescriptor(about);
        BluetoothGattCharacteristic news = new BluetoothGattCharacteristic(NEWS, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0);
        news.addDescriptor(new BluetoothGattDescriptor(CONFIGURATION, BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE));
        notes.addCharacteristic(t);
        notes.addCharacteristic(news);
        notes.addCharacteristic(new BluetoothGattCharacteristic(QUIET, BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE));
        server[0].addService(notes);
        expect("added 0001 status=0 kept=true");

        BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
        AdvertiseSettings settings = new AdvertiseSettings.Builder().setConnectable(true).build();
        log("advertiser " + (advertiser != null) + " multiple=" + adapter.isMultipleAdvertisementSupported()
                + " le audio=" + adapter.isLeAudioSupported());
        advertiser.startAdvertising(settings, new AdvertiseData.Builder().addServiceData(new ParcelUuid(BATTERY), new byte[] {50}).build(),
                new Advertising("data"));
        expect("data advertising failed 5");
        Advertising on = new Advertising("notes");
        advertiser.startAdvertising(settings, new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(NOTES)).build(),
                new AdvertiseData.Builder().setIncludeDeviceName(true).build(), on);
        expect("notes advertising");
        expect("guest state 2 status=0 now=true");
        for (int at : new int[] {0, 22, 44}) expect("guest reads 0002 from " + at);
        expect("guest writes 0002 at 0 prepared=false answer=true hello");
        expect("guest writes 0002 at 0 prepared=true answer=true a value that is to");
        expect("guest writes 0002 at 18 prepared=true answer=true o long for one pac");
        expect("guest writes 0002 at 36 prepared=true answer=true ket of the guest");
        expect("guest executes true a value that is too long for one packet of the guest");
        expect("guest writes descriptor 2902 of 0003 [1, 0]");
        for (int i = 1; i <= 3; i++) expect("told " + i + " status=0");
        expect("guest writes descriptor 2902 of 0003 [0, 0]");
        expect("guest writes 0004 at 0 prepared=false answer=false quiet");
        expect("guest state 0 status=0 now=false");
        advertiser.stopAdvertising(on);
        server[0].close();
        // One that ends by itself.
        advertiser.startAdvertising(new AdvertiseSettings.Builder().setTimeout(200).build(),
                new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(HEART)).build(), new Advertising("short"));
        expect("short advertising");
        Thread.sleep(500);
        String more = events.poll(100, TimeUnit.MILLISECONDS);
        log(more == null ? "nobody comes" : "WRONG more: " + more);
    }

    private static class Advertising extends AdvertiseCallback {
        final String who;
        Advertising(String who) { this.who = who; }
        @Override public void onStartSuccess(AdvertiseSettings s) { events.add(who + " advertising"); }
        @Override public void onStartFailure(int error) { events.add(who + " advertising failed " + error); }
    }

    private void connection(BluetoothDevice device) throws Exception {
        BluetoothGatt gatt = device.connectGatt(this, false, new Callback("gatt"), BluetoothDevice.TRANSPORT_LE);
        expect("gatt state 2 status=0");
        log("connected " + manager.getConnectedDevices(BluetoothProfile.GATT).size() + " state="
                + manager.getConnectionState(device, BluetoothProfile.GATT));
        gatt.discoverServices();
        expect("gatt services 3 status=0");
        for (BluetoothGattService s : gatt.getServices()) {
            log("service " + s.getUuid() + " #" + s.getInstanceId() + " type=" + s.getType() + " includes=" + s.getIncludedServices().size());
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                StringBuilder d = new StringBuilder();
                for (BluetoothGattDescriptor x : c.getDescriptors()) d.append(' ').append(x.getUuid().toString(), 4, 8);
                log("  characteristic " + c.getUuid() + " #" + c.getInstanceId() + " properties=" + c.getProperties() + d);
            }
        }
        gatt.requestMtu(517);
        expect("gatt mtu 185 status=0");
        gatt.readRemoteRssi();
        expect("gatt rssi -48 status=0");
        BluetoothGattService heart = gatt.getService(HEART);
        gatt.readCharacteristic(heart.getCharacteristic(PLACE));
        expect("gatt read 2a38 [1] status=0");
        BluetoothGattCharacteristic rate = heart.getCharacteristic(RATE);
        gatt.readDescriptor(rate.getDescriptor(DESCRIPTION));
        expect("gatt descriptor 2901 Пульс status=0");
        // Notifications.
        log("notify " + gatt.setCharacteristicNotification(rate, true) + " " + gatt.writeDescriptor(rate.getDescriptor(CONFIGURATION),
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE));
        expect("gatt wrote descriptor 2902 status=0");
        expect("gatt changed 2a37 [0, 60]");
        expect("gatt changed 2a37 [0, 61]");
        gatt.setCharacteristicNotification(rate, false);
        gatt.writeDescriptor(rate.getDescriptor(CONFIGURATION), BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
        String e;
        while ((e = events.poll(5, TimeUnit.SECONDS)) != null && e.startsWith("gatt changed")) continue;
        log("quiet: " + e);
        // The old way to write (value in the object), and the new one.
        BluetoothGattService serial = gatt.getService(SERIAL);
        BluetoothGattCharacteristic rx = serial.getCharacteristic(RX), tx = serial.getCharacteristic(TX);
        gatt.setCharacteristicNotification(tx, true);
        BluetoothGattDescriptor d = tx.getDescriptor(CONFIGURATION);
        d.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
        gatt.writeDescriptor(d);
        expect("gatt wrote descriptor 2902 status=0");
        gatt.readDescriptor(d);
        expect("gatt descriptor 2902 [2, 0] status=0");
        log("write " + gatt.writeCharacteristic(rx, "hello".getBytes(StandardCharsets.UTF_8), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT));
        expect("gatt wrote dcca9e status=0");
        expect("gatt changed dcca9e HELLO");
        rx.setValue("again");
        rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        gatt.writeCharacteristic(rx);
        expect("gatt wrote dcca9e status=0");
        expect("gatt changed dcca9e AGAIN");
        gatt.beginReliableWrite();
        gatt.writeCharacteristic(rx, "sure".getBytes(StandardCharsets.UTF_8), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        expect("gatt wrote dcca9e status=0");
        gatt.executeReliableWrite();
        expect("gatt reliable status=0");
        expect("gatt changed dcca9e SURE");
        gatt.readCharacteristic(serial.getCharacteristic(SECRET));
        expect("gatt read dcca9e [] status=5");
        // A second user of the same device; the first one leaves, the device ends it.
        BluetoothGatt second = device.connectGatt(this, false, new Callback("second"));
        expect("second state 2 status=0");
        gatt.disconnect();
        expect("gatt state 0 status=0");
        gatt.close();
        second.discoverServices();
        expect("second services 3 status=0");
        second.writeCharacteristic(second.getService(HEART).getCharacteristic(CONTROL), new byte[] {(byte) 0xff},
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        expect("second wrote 2a39 status=0");
        expect("second state 0 status=19");
        second.close();
    }

    /** A later launch: the address, and the bond, are still known. */
    private void again(String address) throws Exception {
        BluetoothDevice d = adapter.getRemoteDevice(address);
        log("again " + d.getName() + " bond=" + d.getBondState() + " bonded=" + adapter.getBondedDevices().contains(d));
        BluetoothGatt gatt = d.connectGatt(this, true, new Callback("again"));
        expect("again state 2 status=0");
        gatt.discoverServices();
        expect("again services 3 status=0");
        // "autoConnect": comes back by itself.
        gatt.writeCharacteristic(gatt.getService(HEART).getCharacteristic(CONTROL), new byte[] {(byte) 0xff},
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        expect("again wrote 2a39 status=0");
        expect("again state 0 status=19");
        expect("again state 2 status=0");
        gatt.disconnect();
        expect("again state 0 status=0");
        gatt.close();
        String more = events.poll(500, TimeUnit.MILLISECONDS);
        log(more == null ? "quiet" : "WRONG more: " + more);
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) { log("enable " + result + " enabled=" + adapter.isEnabled()); }

    private class Callback extends BluetoothGattCallback {
        final String who;
        Callback(String who) { this.who = who; }
        private String text(UUID u, byte[] v) {
            return u.equals(TX) || u.equals(DESCRIPTION) ? new String(v, StandardCharsets.UTF_8) : Arrays.toString(v);
        }
        private String id(UUID u) { return u.toString().startsWith("0000") ? u.toString().substring(4, 8) : u.toString().substring(30); }
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) { events.add(who + " state " + state + " status=" + status); }
        @Override public void onServicesDiscovered(BluetoothGatt g, int status) { events.add(who + " services " + g.getServices().size() + " status=" + status); }
        @Override public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v, int status) {
            events.add(who + " read " + id(c.getUuid()) + " " + text(c.getUuid(), v) + " status=" + status);
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) { events.add(who + " wrote " + id(c.getUuid()) + " status=" + status); }
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] v) {
            events.add(who + " changed " + id(c.getUuid()) + " " + text(c.getUuid(), v));
        }
        @Override public void onDescriptorRead(BluetoothGatt g, BluetoothGattDescriptor d, int status, byte[] v) {
            events.add(who + " descriptor " + id(d.getUuid()) + " " + text(d.getUuid(), v) + " status=" + status);
        }
        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) { events.add(who + " wrote descriptor " + id(d.getUuid()) + " status=" + status); }
        @Override public void onReadRemoteRssi(BluetoothGatt g, int rssi, int status) { events.add(who + " rssi " + rssi + " status=" + status); }
        @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) { events.add(who + " mtu " + mtu + " status=" + status); }
        @Override public void onReliableWriteCompleted(BluetoothGatt g, int status) { events.add(who + " reliable status=" + status); }
    }

    private static void expect(String what) throws InterruptedException {
        String e = events.poll(10, TimeUnit.SECONDS);
        log(what.equals(e) ? e : "WRONG " + e + ", not " + what);
    }

    private static void log(String s) { android.util.Log.i("bluetooth", "[bluetooth] " + s); }
}
