package dev.andropkg.test.memory;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Debug;
import android.os.Process;
import android.widget.TextView;
import java.util.Arrays;
import java.util.List;

/**
 * What ActivityManager tells an app of itself and of the phone's memory, and what the app is told when it
 * goes to the background and when memory runs out: "bg", "fg" and "lowmem" of the test script. The last
 * one starts SecondActivity twice: this one finishes it, then it finishes both.
 */
public class MainActivity extends Activity {
    private ActivityManager manager;
    private int resumed;

    private static void say(String s) { App.say(s); }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Memory");
        setContentView(t);
        manager = getSystemService(ActivityManager.class);
        ask("phone", this::phone);
        ask("process", this::process);
        ask("tasks", this::tasks);
        startForegroundService(new Intent(this, Work.class));
        t.postDelayed(() -> {
            ask("services", this::services);
            stopService(new Intent(this, Work.class));
        }, 300);
    }

    private static void ask(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            say(what + " FAILED " + e);
        }
    }

    private void phone() {
        say("class " + manager.getMemoryClass() + " large " + manager.getLargeMemoryClass() + " low ram "
                + manager.isLowRamDevice());
        ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(m);
        say("phone total>1GB " + (m.totalMem > 1L << 30) + " available " + (m.availMem > 1 << 20 && m.availMem < m.totalMem)
                + " threshold>0 " + (m.threshold > 0) + " low " + m.lowMemory);
    }

    private void process() {
        for (ActivityManager.RunningAppProcessInfo p : manager.getRunningAppProcesses()) {
            say("process " + p.processName + " mine " + (p.pid == Process.myPid() && p.uid == Process.myUid())
                    + " importance " + p.importance + " packages " + Arrays.toString(p.pkgList));
        }
        Debug.MemoryInfo m = manager.getProcessMemoryInfo(new int[] {Process.myPid()})[0];
        say("pss>10MB " + (m.getTotalPss() > 10000) + " java>1MB " + (m.dalvikPss > 1000) + " native>1MB "
                + (m.nativePss > 1000) + " summary>0 " + (Integer.parseInt(m.getMemoryStat("summary.total-pss")) > 0));
        Debug.MemoryInfo own = new Debug.MemoryInfo();
        Debug.getMemoryInfo(own);
        say("own pss>10MB " + (own.getTotalPss() > 10000));
    }

    private void tasks() {
        ActivityManager.RunningTaskInfo t = manager.getRunningTasks(1).get(0);
        say("task top " + t.topActivity.flattenToShortString() + " base " + t.baseActivity.getShortClassName()
                + " activities " + t.numActivities + " id is mine " + (t.id == getTaskId()));
    }

    private void services() {
        List<ActivityManager.RunningServiceInfo> all = manager.getRunningServices(Integer.MAX_VALUE);
        say("services " + all.size());
        for (ActivityManager.RunningServiceInfo s : all) {
            say("service " + s.service.equals(new ComponentName(this, Work.class)) + " started " + s.started
                    + " foreground " + s.foreground + " mine " + (s.pid == Process.myPid()));
        }
    }

    private static int importance() {
        ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(p);
        return p.importance;
    }

    /** Uses 60 MB of the heap for a while, then only the cache does. */
    private static void fill() {
        App.cache = new byte[60000][];
        for (int i = 0; i < App.cache.length; i++) App.cache[i] = new byte[1000];
    }

    @Override protected void onResume() {
        super.onResume();
        say("resumed " + ++resumed + ", importance " + importance());
        if (resumed == 1) fill();
    }

    @Override protected void onStop() {
        super.onStop();
        App.wasHidden = true;
        long before = Debug.getPss();
        say("stopped, importance " + importance());
        new Thread(() -> {
            try {
                Thread.sleep(1200);
            } catch (InterruptedException e) {
                return;
            }
            long gone = (before - Debug.getPss()) >> 10;
            say("hidden, importance " + importance() + ", gave back 50 MB " + (gone >= 50) + " (" + gone + " MB of "
                    + (before >> 10) + ")");
        }).start();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        say("activity trim " + level + ", importance " + importance());
        if (level != TRIM_MEMORY_RUNNING_CRITICAL) return;
        startActivityForResult(new Intent(this, SecondActivity.class), 7);
        getWindow().getDecorView().postDelayed(() -> finishActivity(7), 600);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        say("second finished for " + request + " canceled " + (result == RESULT_CANCELED) + ", to back "
                + moveTaskToBack(false) + ", root " + isTaskRoot());
        startActivity(new Intent(this, SecondActivity.class).putExtra("end", true));
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        say("first destroyed");
    }
}
