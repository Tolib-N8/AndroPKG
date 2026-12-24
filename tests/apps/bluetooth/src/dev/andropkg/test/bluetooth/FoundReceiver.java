package dev.andropkg.test.bluetooth;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanResult;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.List;

/** Hears of devices that a scan with a PendingIntent has found. */
public class FoundReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        List<ScanResult> all = i.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
        MainActivity.events.add("intent " + (all == null ? null : all.size() + " " + all.get(0).getDevice().getName())
                + " type=" + i.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, -1));
    }
}
