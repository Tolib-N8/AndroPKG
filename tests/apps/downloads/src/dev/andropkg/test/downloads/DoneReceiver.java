package dev.andropkg.test.downloads;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

public class DoneReceiver extends BroadcastReceiver {
    static final BlockingQueue<Long> done = new LinkedBlockingQueue<>();

    @Override
    public void onReceive(Context c, Intent i) { done.add(i.getLongExtra("extra_download_id", -1)); }
}
