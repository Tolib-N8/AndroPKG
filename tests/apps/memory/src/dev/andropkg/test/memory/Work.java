package dev.andropkg.test.memory;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** A service that goes to the foreground, as a player's does. */
public class Work extends Service {
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("work", "Work", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "work").setContentTitle("Working")
                .setSmallIcon(android.R.drawable.ic_media_play).build());
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
