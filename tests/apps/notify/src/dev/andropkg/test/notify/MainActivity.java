package dev.andropkg.test.notify;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.widget.TextView;
import java.util.Arrays;

/** Notifications of each kind; what the user does with them comes to Answers and PageActivity. */
public final class MainActivity extends Activity {
    private static final int MUTABLE = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE,
            FIXED = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
    /** On a real phone, at night: only those without a sound. */
    private static final boolean QUIET = "quiet".equals(System.getenv("ANDROPKG_TEST_STEPS"));
    private NotificationManager nm;

    static void log(String s) { Log.i("notify", "[notify] " + s); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        nm = getSystemService(NotificationManager.class);
        TextView v = new TextView(this);
        v.setText("notifications");
        setContentView(v);
        boolean allowed = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        log("created allowed=" + allowed + " enabled=" + nm.areNotificationsEnabled());
        if (allowed) post();
        else requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 7);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        log("asked " + request + " " + Arrays.toString(results) + " enabled=" + nm.areNotificationsEnabled());
        post();
    }

    private static PendingIntent page(Context c, String from) {
        return PendingIntent.getActivity(c, from.hashCode(), new Intent(c, PageActivity.class).putExtra("from", from), FIXED);
    }

    private static PendingIntent answer(Context c, String what, int flags) {
        return PendingIntent.getBroadcast(c, what.hashCode(),
                new Intent(c, Answers.class).setAction("answer." + what).putExtra("what", what), flags);
    }

    private static Bitmap color(int w, int h, int color) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        b.eraseColor(color);
        return b;
    }

    /** A messenger's: who, what, an answer typed into it. */
    static void message(Context c, String text, boolean again) {
        Person me = new Person.Builder().setName("Me").build(), ann = new Person.Builder().setName("Ann").build();
        Notification.MessagingStyle style = new Notification.MessagingStyle(me)
                .addMessage("Are you there?", 1000, ann).addMessage(text, 2000, again ? null : ann);
        RemoteInput input = new RemoteInput.Builder("reply").setLabel("Your answer").build();
        Icon icon = Icon.createWithResource(c, android.R.drawable.ic_menu_send);
        Notification n = new Notification.Builder(c, "chats").setSmallIcon(android.R.drawable.ic_dialog_email)
                .setStyle(style).setGroup("ann").setOnlyAlertOnce(true).setLargeIcon(color(48, 48, 0xff00ff00))
                .setContentIntent(page(c, "chat")).setAutoCancel(true).setDeleteIntent(answer(c, "swiped", FIXED))
                .addAction(new Notification.Action.Builder(icon, "Reply", answer(c, "reply", MUTABLE)).addRemoteInput(input).build())
                .addAction(new Notification.Action.Builder(icon, "Mark as read", answer(c, "mark", FIXED)).build())
                .addAction(new Notification.Action.Builder(icon, "Open", page(c, "button")).build()).build();
        c.getSystemService(NotificationManager.class).notify("chat", 1, n);
    }

    static void active(Context c, String when) {
        StringBuilder b = new StringBuilder();
        for (StatusBarNotification s : c.getSystemService(NotificationManager.class).getActiveNotifications()) {
            b.append(' ').append(s.getTag()).append('/').append(s.getId());
        }
        log("active " + when + ":" + b);
    }

    private Notification.Builder plain(String channel, String title, String text) {
        return new Notification.Builder(this, channel).setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title).setContentText(text);
    }

    private void post() {
        nm.createNotificationChannel(new NotificationChannel("chats", "Chats", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel("news", "News", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel quiet = new NotificationChannel("unseen", "Unseen", NotificationManager.IMPORTANCE_DEFAULT);
        quiet.setShowBadge(false);
        nm.createNotificationChannel(quiet);
        nm.createNotificationChannel(new NotificationChannel("off", "Off", NotificationManager.IMPORTANCE_NONE));
        nm.notify(2, plain("news", "Picture", "of the day").setSubText("News").setStyle(new Notification.BigPictureStyle()
                .bigPicture(color(320, 200, 0xffff0000))).setContentIntent(page(this, "news")).setAutoCancel(true).build());
        nm.notify(3, plain("news", "Long", "short").setStyle(new Notification.BigTextStyle().bigText("a much longer text")).build());
        if (QUIET) {
            active(this, "now");
            new Handler(Looper.getMainLooper()).postDelayed(() -> nm.cancelAll(), 6000);
            return;
        }
        nm.notify(4, plain("unseen", "Mail", "3 new").setStyle(
                new Notification.InboxStyle().addLine("one").addLine("two").addLine("three")).setTimeoutAfter(1500).build());
        nm.notify(5, plain("chats", "Summary", "of the group").setGroup("ann").setGroupSummary(true).build());
        nm.notify(6, plain("chats", "Loading", "50%").setProgress(100, 50, false).build());
        nm.notify(7, plain("nowhere", "No channel", "is not shown").build());
        nm.notify(8, plain("off", "Channel off", "is not shown").build());
        message(this, "Hello?", false);
        // (iOS shows its time while the app is in the back.)
        getSystemService(AlarmManager.class).setAlarmClock(
                new AlarmManager.AlarmClockInfo(System.currentTimeMillis() + 3600_000, null), answer(this, "alarm", FIXED));
        active(this, "now");
        new Handler(Looper.getMainLooper()).postDelayed(() -> active(this, "later"), 2000);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        log("destroyed");
    }
}
