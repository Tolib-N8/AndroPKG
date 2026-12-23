package dev.andropkg.test.device;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.concurrent.LinkedBlockingQueue;

/** Alarms with a PendingIntent, also those set by the last run of the app. */
public class AlarmReceiver extends BroadcastReceiver {
    static final LinkedBlockingQueue<Intent> got = new LinkedBlockingQueue<>();

    @Override
    public void onReceive(Context context, Intent intent) {
        if ("kept".equals(intent.getAction())) {
            MainActivity.log("alarm from the last run: " + intent.getStringExtra("text"));
        } else {
            got.add(intent);
        }
    }
}
