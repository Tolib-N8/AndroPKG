package dev.andropkg.test.speech;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;

/** What the app finds of itself through the package manager. */
public class Parts {
    public static class Low extends Service {
        @Override public IBinder onBind(Intent i) { return null; }
    }
    public static class High extends Low {}
    public static class Heard extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {}
    }
}
