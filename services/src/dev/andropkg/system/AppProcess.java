package dev.andropkg.system;

import android.app.ActivityManager;
import android.content.ComponentCallbacks2;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.util.Collections;
import java.util.List;

/**
 * The app's process as ActivityManagerService keeps it: in the foreground or not, which decides how its
 * memory is looked after, and what ActivityManager tells an app of its process and of the phone's memory.
 */
final class AppProcess {
    private static final String TAG = "andropkg";
    // ActivityManager.PROCESS_STATE_*
    private static final int TOP = 2, FOREGROUND_SERVICE = 4, CACHED_ACTIVITY = 16;

    /** In the background iOS ends large apps first. One above this (in KB) is asked for its caches, too. */
    private static final long LARGE = 300 << 10;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean visible = true;
    private static volatile int lastTrim;

    private AppProcess() {}

    static int state() {
        return visible ? TOP : AndroPkgSystem.appServices.inForeground() ? FOREGROUND_SERVICE : CACHED_ACTIVITY;
    }

    /** ART collects differently in the background: all of the heap, and what is free goes back to iOS. */
    static void stateChanged() {
        Hidden.call(AndroPkgSystem.appThread, "setProcessState", state());
    }

    /** The app comes to the front. */
    static void shown() {
        visible = true;
        lastTrim = 0;
        MAIN.removeCallbacks(HIDDEN);
        MAIN.removeCallbacks(STILL_HIDDEN);
        MAIN.removeCallbacks(DONE);
        DONE.run();
        stateChanged();
    }

    /** The app has gone to the background, and its activities are about to stop. */
    static void hidden() {
        visible = false;
        HostBridge.keepRunning("memory", true);  // (iOS would soon suspend the app)
        MAIN.post(HIDDEN);
    }

    private static final Runnable HIDDEN = () -> {
        trim(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
        stateChanged();
        MAIN.postDelayed(AppProcess.STILL_HIDDEN, 1000);
    };

    private static final Runnable STILL_HIDDEN = () -> {
        long size = Debug.getPss();
        Log.i(TAG, "in the background with " + (size >> 10) + " MB");
        if (size > LARGE && state() == CACHED_ACTIVITY) {
            trim(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND);
            new Thread(() -> Runtime.getRuntime().gc(), "background-gc").start();
        }
        MAIN.postDelayed(AppProcess.DONE, 1000);
    };

    private static final Runnable DONE = () -> HostBridge.keepRunning("memory", false);

    /** iOS has little memory left, for all apps or for this one: it ends some next. */
    static void lowMemory() {
        Log.i(TAG, "low memory, at " + (Debug.getPss() >> 10) + " MB");
        trim(visible ? ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL : ComponentCallbacks2.TRIM_MEMORY_COMPLETE);
        Hidden.call(activityThread(), "handleLowMemory");  // (collects garbage, too)
    }

    /** onTrimMemory for everything in the app that has it, and the renderer (on the main thread). */
    private static void trim(int level) {
        lastTrim = level;
        Hidden.call(activityThread(), "handleTrimMemory", level);
    }

    private static Object activityThread() {
        return Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentActivityThread");
    }

    // ---- what ActivityManager tells ----

    /** ActivityManager.getMyMemoryState. */
    static void describe(ActivityManager.RunningAppProcessInfo p) {
        p.processName = AndroPkgSystem.appInfo.processName;
        p.pid = Process.myPid();
        p.uid = Process.myUid();
        p.pkgList = new String[] {AndroPkgSystem.appInfo.packageName};
        p.lastTrimLevel = lastTrim;
        int state = state();
        Hidden.setField(p, "processState", state);
        p.importance = (int) Hidden.callStatic(p.getClass(), "procStateToImportance", state);
    }

    /** ActivityManager.getRunningAppProcesses: apps get to see only their own. */
    static List<ActivityManager.RunningAppProcessInfo> running() {
        ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo();
        describe(p);
        return Collections.singletonList(p);
    }

    /** ActivityManager.getMemoryInfo. What is available is what iOS still lets the app have. */
    static void phoneMemory(ActivityManager.MemoryInfo m) {
        m.totalMem = (long) Hidden.callStatic(Process.class, "getTotalMemory");
        m.availMem = (long) Hidden.callStatic(Process.class, "getFreeMemory");
        m.threshold = 126 << 20;  // (ProcessList's, for a cached app)
        m.lowMemory = m.availMem < m.threshold;
        long advertised = 1L << 30;
        while (advertised < m.totalMem) advertised += advertised < 4L << 30 ? 1L << 30 : 2L << 30;
        Hidden.setField(m, "advertisedMem", advertised);
    }

    /** ActivityManager.getProcessMemoryInfo. */
    static Debug.MemoryInfo[] memoryOf(int[] pids) {
        Debug.MemoryInfo[] all = new Debug.MemoryInfo[pids.length];
        for (int i = 0; i < pids.length; i++) {
            all[i] = new Debug.MemoryInfo();
            if (pids[i] == Process.myPid()) Debug.getMemoryInfo(all[i]);
        }
        return all;
    }
}
