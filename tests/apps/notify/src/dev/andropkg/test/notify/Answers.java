package dev.andropkg.test.notify;

import android.app.NotificationManager;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/** What the user did with a notification. */
public final class Answers extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        Bundle typed = RemoteInput.getResultsFromIntent(i);
        String text = typed == null ? "none" : String.valueOf(typed.getCharSequence("reply"));
        MainActivity.log("answer " + i.getStringExtra("what") + " text=" + text);
        if (typed != null) {  // as messengers do: the notification goes on with the answer in it
            MainActivity.message(c, "me: " + text, true);
        } else if ("mark".equals(i.getStringExtra("what"))) {
            c.getSystemService(NotificationManager.class).cancel("chat", 1);
        }
        MainActivity.active(c, "after " + i.getStringExtra("what"));
    }
}
