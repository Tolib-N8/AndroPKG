package dev.andropkg.test.components;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class PingReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i(MainActivity.TAG, "[components] manifest receiver got " + intent.getAction());
        if (isOrderedBroadcast()) setResult(getResultCode() + 1, getResultData() + " manifest", null);
    }
}
