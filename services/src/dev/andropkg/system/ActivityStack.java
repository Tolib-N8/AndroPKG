package dev.andropkg.system;

import android.app.ActivityManager;
import android.app.TaskInfo;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Binder;
import android.os.IBinder;
import android.util.Log;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The app's one task: a back stack of activities, driven with the same ClientTransactions
 * ActivityTaskManagerService sends, in the same order:
 *
 *   start B over A:  A pause -> B launch+resume -> A stop
 *   finish B:        B pause -> A resume (restart/start/resume) [+ result] -> B destroy
 *
 * Transactions run in order on the app's main thread, so the lifecycle interleaves exactly
 * as on a device.
 */
final class ActivityStack {
    private static final String TAG = "andropkg";

    static final class Record {
        final IBinder token;
        final ActivityInfo info;
        final Intent intent;
        Record resultTo;      // (cleared when FORWARD_RESULT hands the result on)
        String resultWho;
        int requestCode;
        final List<Object> pendingResults = new ArrayList<>();  // ResultInfo, delivered on resume
        boolean finishing;
        boolean translucent;  // windowIsTranslucent / windowIsFloating: what's under it shows
        boolean paused;       // sent PauseActivityItem, not resumed since
        boolean stopped;      // sent StopActivityItem (no longer visible)
        boolean waiting;      // for something the host shows over it (pauseForResult)
        int orientation;      // ActivityInfo.SCREEN_ORIENTATION_*: the manifest's, or setRequestedOrientation's
        Configuration config;    // the display as this activity was last told of it
        Object sizeBuckets;   // SizeConfigurationBuckets: the sizes its resources tell apart

        Record(ActivityInfo info, Intent intent, Record resultTo, String resultWho, int requestCode) {
            this.token = new ActivityToken(info.name);
            this.info = info;
            this.orientation = info.screenOrientation;
            this.intent = intent;
            this.resultTo = resultTo;
            this.resultWho = resultWho;
            this.requestCode = requestCode;
        }
    }

    private final List<Record> stack = new ArrayList<>();  // bottom .. top
    private final java.util.Set<IBinder> alive = new java.util.HashSet<>();  // not yet destroyed
    private boolean hidden;  // the iOS app is in the background

    synchronized Record find(IBinder token) {
        for (Record r : stack) {
            if (r.token == token) return r;
        }
        return null;
    }

    private static void pause(Record r) {
        if (r.paused) return;
        r.paused = true;
        AndroPkgSystem.schedule(r.token, null, pauseItem(false));
    }

    private static void stop(Record r) {
        if (r.stopped) return;
        r.stopped = true;
        AndroPkgSystem.schedule(r.token, null, stopItem());
    }

    /** Stops what `r`, now in front, hides; those not meant to be come back to (noHistory) are over. */
    private void hideBelow(Record r) {
        if (r.translucent) return;
        for (Record below : new ArrayList<>(stack)) {
            if (below == r) continue;
            boolean noHistory = (below.intent.getFlags() & Intent.FLAG_ACTIVITY_NO_HISTORY) != 0
                    || (below.info.flags & ActivityInfo.FLAG_NO_HISTORY) != 0;
            if (noHistory) finish(below.token, 0, null);  // (ActivityRecord.stopIfPossible)
            else stop(below);
        }
    }

    /** Pauses `r` for good: it is destroyed next. (One that is paused or stopped already is not brought back for it.) */
    private static void pauseToFinish(Record r) {
        if (!r.paused) AndroPkgSystem.schedule(r.token, null, pauseItem(true));
        r.paused = true;
    }

    /** Resumes `r` with the results waiting for it; not while the host shows something over it. */
    private void resume(Record r) {
        if (r.waiting) return;
        updateOrientation();
        r.paused = r.stopped = false;
        if (configure(r, true)) return;  // (the display was turned while it was not shown: started again)
        AndroPkgSystem.schedule(r.token, takeResults(r), resumeItem(false));
    }

    // ---- the display's orientation ----

    /** What the activities shown want, from the top one down (WindowContainer.getOrientation). */
    private int orientation() {
        for (int i = stack.size() - 1; i >= 0; i--) {
            Record r = stack.get(i);
            if (r.orientation == ActivityInfo.SCREEN_ORIENTATION_BEHIND) continue;
            if (!r.translucent || r.orientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) return r.orientation;
        }
        return ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    /** Turns the display if the activity in front or the way the device is held asks for it. */
    synchronized void updateOrientation() {
        if (stack.isEmpty() || hidden || !DisplayRotation.apply(orientation())) return;
        configurationChanged();
    }

    /** The process, then every activity shown (the others when they are), then the windows. */
    synchronized void configurationChanged() {
        AndroPkgSystem.schedule(null, Hidden.callStatic(
                Hidden.cls("android.app.servertransaction.ConfigurationChangeItem"), "obtain",
                WindowManagerImpl.displayConfiguration(), 0), null);
        for (Record r : new ArrayList<>(stack)) {
            if (!r.stopped) configure(r, !r.paused);
        }
        DisplayRotation.announce();
        WindowManagerImpl.resizeWindows();
    }

    /**
     * Tells an activity about the display's configuration if it is another one than it knows: it
     * gets onConfigurationChanged if its manifest names every change (configChanges), and is
     * created again with its saved state otherwise (ActivityRecord.ensureActivityConfiguration):
     * true, and it is resumed then (if `resumed`) with the results that waited for it.
     */
    private static boolean configure(Record r, boolean resumed) {
        Configuration now = WindowManagerImpl.displayConfiguration();
        Configuration before = r.config;
        if (before == null || r.finishing) return false;
        int changes = (int) Hidden.callStatic(Hidden.cls("android.window.SizeConfigurationBuckets"), "filterDiff",
                before.diff(now), before, now, r.sizeBuckets) & ~0x20000000 /* CONFIG_WINDOW_CONFIGURATION */;
        if (before.equals(now)) return false;
        r.config = now;
        int handled = (int) Hidden.call(r.info, "getRealConfigChanged");
        if ((changes & ~handled) == 0) {
            AndroPkgSystem.schedule(r.token, Hidden.callStatic(
                    Hidden.cls("android.app.servertransaction.ActivityConfigurationChangeItem"), "obtain",
                    WindowManagerImpl.displayOverride()), null);
            return false;
        }
        Log.i(TAG, "relaunch " + r.info.name + " for 0x" + Integer.toHexString(changes & ~handled));
        Object merged = Hidden.newInstance(Hidden.cls("android.util.MergedConfiguration"));
        Hidden.call(merged, "setConfiguration", now, WindowManagerImpl.displayOverride());
        List<Object> results = null;
        if (resumed && !r.pendingResults.isEmpty()) {
            results = new ArrayList<>(r.pendingResults);
            r.pendingResults.clear();
        }
        AndroPkgSystem.schedule(r.token,
                Hidden.callStatic(Hidden.cls("android.app.servertransaction.ActivityRelaunchItem"), "obtain",
                        results, null, changes, merged, false /* preserveWindow */),
                resumed ? resumeItem(false) : pauseItem(false));
        return true;
    }

    synchronized void setOrientation(IBinder token, int orientation) {
        Record r = find(token);
        if (r == null || r.orientation == orientation) return;
        r.orientation = orientation;
        updateOrientation();
    }

    /** Whether `token`'s activity is one the user sees (or is about to). */
    synchronized boolean isShown(IBinder token) {
        Record r = find(token);
        return r != null && !r.stopped;
    }

    synchronized int getOrientation(IBinder token) {
        Record r = find(token);
        return r != null ? r.orientation : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    }

    synchronized void setSizeBuckets(IBinder token, Object buckets) {
        Record r = find(token);
        if (r != null) r.sizeBuckets = buckets;
    }

    /** The task went behind (iOS app backgrounded): pause and stop the top activity. */
    synchronized void background() {
        hidden = true;
        Record top = top();
        if (top == null) return;
        pause(top);
        stop(top);
    }

    /** Back to front: the top activity restarts and resumes. */
    synchronized void foreground() {
        hidden = false;
        if (top() != null) resume(top());
    }

    /** The activities of the task, the top one last. */
    synchronized List<IBinder> tokens() {
        List<IBinder> tokens = new ArrayList<>();
        for (Record r : stack) tokens.add(r.token);
        return tokens;
    }

    synchronized boolean isRoot(IBinder token) {
        return !stack.isEmpty() && stack.get(0).token == token;
    }

    /** True once every activity ever started has been destroyed. */
    synchronized boolean isEmpty() {
        return stack.isEmpty() && alive.isEmpty();
    }

    private Record top() {
        return stack.isEmpty() ? null : stack.get(stack.size() - 1);
    }

    /** ActivityInfo of the app's activity that handles `intent`, or null. */
    static ActivityInfo resolve(Intent intent) {
        ComponentName c = intent.getComponent();
        if (c == null && intent.getPackage() != null && !AndroPkgSystem.appInfo.packageName.equals(intent.getPackage())) {
            return null;  // another app's
        }
        if (c != null) {
            if (!AndroPkgSystem.appInfo.packageName.equals(c.getPackageName())) return null;
            for (ActivityInfo ai : AndroPkgSystem.activityInfos()) {
                if (ai.name.equals(c.getClassName())) return ai;
            }
            return null;
        }
        ActivityInfo best = null;
        long found = -1;
        for (Object a : AndroPkgSystem.components("activities")) {
            @SuppressWarnings("unchecked")
            List<Object> filters = (List<Object>) Hidden.getField(a, "intents");
            for (Object o : filters) {
                IntentFilter f = (IntentFilter) o;
                int match = f.match(intent.getAction(), intent.getType(), intent.getScheme(), intent.getData(),
                        intent.getCategories(), TAG);
                if (match < 0) continue;
                // The highest priority; then one that is meant to be found like this; then the closest match.
                long rank = (f.getPriority() + 1000L) << 33 | (f.hasCategory(Intent.CATEGORY_DEFAULT) ? 1L << 32 : 0) | match;
                if (rank <= found) continue;
                found = rank;
                best = (ActivityInfo) Hidden.getField(a, "info");
            }
        }
        if (best != null) best.applicationInfo = AndroPkgSystem.appInfo;
        return best;
    }

    /**
     * Starts `info` per the intent flags and launch mode; returns ActivityManager.START_SUCCESS
     * (or START_DELIVERED_TO_TOP when an existing instance got the intent via onNewIntent).
     *   CLEAR_TASK (+NEW_TASK): the task is emptied first (TaskStackBuilder does this).
     *   CLEAR_TOP / singleTask / singleInstance: an existing instance becomes the top; it gets
     *     onNewIntent if it is single-top (flag or launchMode), else it is recreated.
     *   REORDER_TO_FRONT: an existing instance is moved to the top and gets onNewIntent.
     *   SINGLE_TOP / singleTop: the top instance gets onNewIntent instead of a new copy.
     */
    synchronized int start(ActivityInfo info, Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        if (intent.getComponent() == null) {
            intent = new Intent(intent).setComponent(new ComponentName(info.packageName, info.name));
        }
        int flags = intent.getFlags();
        boolean singleTop = (flags & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0
                || info.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP;
        boolean singleTask = info.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
                || info.launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE
                || info.launchMode == 4 /* LAUNCH_SINGLE_INSTANCE_PER_TASK */;
        List<Record> doomed = new ArrayList<>();
        if ((flags & Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0 && (flags & Intent.FLAG_ACTIVITY_NEW_TASK) != 0) {
            doomed.addAll(stack);
        } else if ((flags & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0 || singleTask) {
            Record existing = null;
            for (int i = stack.size() - 1; i >= 0 && existing == null; i--) {
                if (stack.get(i).info.name.equals(info.name)) existing = stack.get(i);
            }
            if (existing != null) {
                doomed.addAll(stack.subList(stack.indexOf(existing) + 1, stack.size()));
                if (singleTop || singleTask) {
                    clear(doomed, existing);
                    deliverNewIntent(existing, intent);
                    return 3;  // START_DELIVERED_TO_TOP
                }
                doomed.add(existing);
            }
        } else if (singleTop && top() != null && top().info.name.equals(info.name)) {
            deliverNewIntent(top(), intent);
            return 3;
        } else if ((flags & Intent.FLAG_ACTIVITY_REORDER_TO_FRONT) != 0) {
            for (int i = stack.size() - 1; i >= 0; i--) {
                Record r = stack.get(i);
                if (!r.info.name.equals(info.name)) continue;
                Record prev = top();
                if (r != prev) {
                    Log.i(TAG, "to front " + info.name + " over " + prev.info.name);
                    stack.remove(r);
                    stack.add(r);
                    WindowManagerImpl.toFront(r.token);
                    pause(prev);
                }
                deliverNewIntent(r, intent);
                hideBelow(r);
                return 3;
            }
        }
        Record caller = resultTo != null ? find(resultTo) : null;
        Record r;
        if ((flags & Intent.FLAG_ACTIVITY_FORWARD_RESULT) != 0 && caller != null) {
            // The caller passes its own result request on: this activity answers the caller's caller.
            r = new Record(info, intent, caller.resultTo, caller.resultWho, caller.requestCode);
            caller.resultTo = null;
            caller.requestCode = -1;
        } else {
            r = new Record(info, intent, requestCode >= 0 ? caller : null, resultWho, requestCode);
        }
        Record prev = top();
        stack.removeAll(doomed);
        stack.add(r);
        alive.add(r.token);
        Log.i(TAG, "start " + info.name + (prev != null ? " over " + prev.info.name : "")
                + (doomed.isEmpty() ? "" : " (clearing " + doomed.size() + ")"));
        if (prev != null && doomed.contains(prev)) pauseToFinish(prev);
        else if (prev != null) pause(prev);
        // As ActivityRecord.occludesParent: a translucent or floating activity (dialogs, login
        // overlays, trampolines) leaves the ones under it visible (paused, not stopped) down to
        // the first opaque one; an opaque one stops everything under it that is still visible.
        r.translucent = isTranslucentOrFloating(info);
        // An opaque activity comes up the way it wants to be seen; those under it hear of the
        // turn only when they are shown again.
        DisplayRotation.apply(orientation());
        Configuration config = WindowManagerImpl.displayConfiguration();
        r.config = new Configuration(config);
        Object launch = Hidden.callStatic(Hidden.cls("android.app.servertransaction.LaunchActivityItem"),
                "obtain", intent, System.identityHashCode(r), info, config, WindowManagerImpl.displayOverride(), 0 /* deviceId */,
                null /* referrer */, null, AppProcess.state(), null, null, null, null, null,
                true /* isForward */, null, new Binder() /* assistToken */,
                AndroPkgSystem.activityClientController, new Binder() /* shareableActivityToken */, false, null);
        AndroPkgSystem.schedule(r.token, launch, resumeItem(true));
        hideBelow(r);
        for (Record below : stack) {
            if (below != r && !below.stopped) configure(below, false);
        }
        DisplayRotation.announce();
        for (Record d : doomed) destroy(d);
        return 0;
    }

    /** Finishes `doomed` (the activities above `newTop`, top first) and resumes `newTop`. */
    private void clear(List<Record> doomed, Record newTop) {
        if (doomed.isEmpty()) return;
        Record prev = top();
        stack.removeAll(doomed);
        Log.i(TAG, "clear " + doomed.size() + " above " + newTop.info.name);
        pauseToFinish(prev);
        resume(newTop);
        for (int i = doomed.size() - 1; i >= 0; i--) destroy(doomed.get(i));
    }

    private void destroy(Record r) {
        r.finishing = true;
        AndroPkgSystem.schedule(r.token, null,
                Hidden.callStatic(Hidden.cls("android.app.servertransaction.DestroyActivityItem"), "obtain", true, 0));
    }

    /** onNewIntent for an existing activity (paused around the call if it is resumed). */
    private void deliverNewIntent(Record r, Intent intent) {
        Log.i(TAG, "new intent for " + r.info.name);
        Object referrer = Hidden.newInstance(Hidden.cls("com.android.internal.content.ReferrerIntent"),
                intent, AndroPkgSystem.appInfo.packageName);
        Object item = Hidden.callStatic(Hidden.cls("android.app.servertransaction.NewIntentItem"), "obtain",
                Collections.singletonList(referrer), true);
        r.waiting = false;  // (a sign-in page's answer comes this way)
        updateOrientation();
        r.paused = r.stopped = false;
        configure(r, true);
        AndroPkgSystem.schedule(r.token, item, resumeItem(false));
    }

    /** Finishes `token`'s activity, delivering its result; true if it existed. */
    synchronized boolean finish(IBinder token, int resultCode, Intent data) {
        Record r = find(token);
        // Already on its way out (e.g. cleared by CLEAR_TASK): finish() succeeded, as on Android.
        if (r == null) return alive.contains(token);
        if (r.finishing) return true;
        r.finishing = true;
        boolean wasTop = r == top();
        stack.remove(r);
        Log.i(TAG, "finish " + r.info.name);
        Record next = top();
        pauseToFinish(r);
        // As ActivityRecord.sendResult: the result waits at the activity that asked for it and
        // arrives when that one resumes (whichever activity finishes, top or not).
        if (r.resultTo != null && r.requestCode >= 0 && stack.contains(r.resultTo)) {
            r.resultTo.pendingResults.add(Hidden.newInstance(Hidden.cls("android.app.ResultInfo"), r.resultWho,
                    r.requestCode, resultCode, data));
        }
        if (wasTop && next != null && !hidden) resume(next);  // (or on return)
        AndroPkgSystem.schedule(r.token, null,
                Hidden.callStatic(Hidden.cls("android.app.servertransaction.DestroyActivityItem"), "obtain", true, 0));
        return true;
    }

    /**
     * Up navigation (Activity.navigateUpTo): finishes `token`'s activity and everything above
     * the nearest instance of `dest` below it; that parent gets onNewIntent if it is single-top
     * (or the intent says CLEAR_TOP), and the result. Without such a parent only `token` goes.
     */
    synchronized boolean navigateUpTo(IBinder token, Intent dest, int resultCode, Intent resultData) {
        Record r = find(token);
        if (r == null) return false;
        int start = stack.indexOf(r);
        int parentIndex = start - 1;
        Record parent = null;
        ComponentName c = dest != null ? dest.getComponent() : null;
        if (c != null) {
            for (int i = start - 1; i >= 0; i--) {
                if (stack.get(i).info.name.equals(c.getClassName())) {
                    parent = stack.get(i);
                    parentIndex = i;
                    break;
                }
            }
        }
        List<Record> doomed = new ArrayList<>(stack.subList(parentIndex + 1, stack.size()));
        Log.i(TAG, "navigate up from " + r.info.name + (parent != null ? " to " + parent.info.name : ""));
        if (parent == null) return finish(token, resultCode, resultData);
        clear(doomed, parent);
        boolean singleTop = parent.info.launchMode != ActivityInfo.LAUNCH_MULTIPLE
                || (dest.getFlags() & Intent.FLAG_ACTIVITY_CLEAR_TOP) != 0;
        if (singleTop) deliverNewIntent(parent, dest);
        return true;
    }

    /** Activity.finishAffinity: `token`'s activity and those right under it that belong with it. */
    synchronized boolean finishAffinity(IBinder token) {
        Record r = find(token);
        if (r == null) return false;
        List<Record> doomed = new ArrayList<>();
        for (int i = stack.indexOf(r); i >= 0; i--) {
            if (!Objects.equals(stack.get(i).info.taskAffinity, r.info.taskAffinity)) break;
            doomed.add(stack.get(i));
        }
        finish(doomed);
        return true;
    }

    /** ActivityManager.AppTask.finishAndRemoveTask. */
    synchronized void finishTask() {
        List<Record> all = new ArrayList<>(stack);
        Collections.reverse(all);
        finish(all);
    }

    /** Finishes activities, given from the top down; what is then in front is resumed. */
    private void finish(List<Record> doomed) {
        Record prev = top();
        Log.i(TAG, "finish " + doomed.size() + " of " + stack.size() + " activities");
        stack.removeAll(doomed);
        if (doomed.contains(prev)) {
            pauseToFinish(prev);
            if (top() != null && !hidden) resume(top());
        }
        for (Record r : doomed) destroy(r);
    }

    /** Activity.finishActivity: those that `token`'s activity has started for this result. */
    synchronized void finishStarted(IBinder token, String resultWho, int requestCode) {
        for (Record r : new ArrayList<>(stack)) {
            if (r.resultTo != null && r.resultTo.token == token && r.requestCode == requestCode
                    && Objects.equals(r.resultWho, resultWho)) {
                finish(r.token, 0, null);
            }
        }
    }

    // ---- what the app is told of its task ----

    static final int TASK = 1;  // (it has one)

    private static ComponentName component(Record r) {
        return new ComponentName(r.info.packageName, r.info.name);
    }

    /** The activity that waits for the result of `token`'s, or null. */
    synchronized ComponentName caller(IBinder token) {
        Record r = find(token);
        return r != null && r.resultTo != null ? component(r.resultTo) : null;
    }

    synchronized boolean isTop(IBinder token) {
        return top() != null && top().token == token;
    }

    /** Fills in what ActivityManager tells of the task; false if it has no activity any more. */
    synchronized boolean describe(TaskInfo t) {
        if (stack.isEmpty()) return false;
        Record root = stack.get(0), top = top();
        t.taskId = TASK;
        t.isRunning = true;
        t.numActivities = stack.size();
        t.baseIntent = new Intent(root.intent);
        t.baseActivity = t.origActivity = component(root);
        t.topActivity = component(top);
        t.taskDescription = new ActivityManager.TaskDescription();
        Hidden.setField(t, "realActivity", t.baseActivity);
        Hidden.setField(t, "topActivityInfo", top.info);
        Hidden.setField(t, "isVisible", !hidden);
        Hidden.setField(t, "isFocused", !hidden);
        Hidden.setField(t, "topActivityType", 1 /* ACTIVITY_TYPE_STANDARD */);
        Hidden.setField(t, "lastActiveTime", android.os.SystemClock.elapsedRealtime());
        return true;
    }

    /** ActivityManager.getRunningTasks: the app's, and the home screen over it while iOS shows that. */
    synchronized List<ActivityManager.RunningTaskInfo> running(int max) {
        List<ActivityManager.RunningTaskInfo> all = new ArrayList<>();
        if (hidden && max > 0) {
            ActivityManager.RunningTaskInfo home = new ActivityManager.RunningTaskInfo();
            home.id = home.taskId = TASK + 1;
            home.isRunning = true;
            home.numActivities = home.numRunning = 1;
            home.baseIntent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            home.baseActivity = home.topActivity = new ComponentName("com.android.launcher3",
                    "com.android.launcher3.uioverrides.QuickstepLauncher");
            Hidden.setField(home, "topActivityType", 2 /* ACTIVITY_TYPE_HOME */);
            all.add(home);
        }
        ActivityManager.RunningTaskInfo t = new ActivityManager.RunningTaskInfo();
        if (all.size() < max && describe(t)) {
            t.id = TASK;
            t.numRunning = t.numActivities;
            all.add(t);
        }
        return all;
    }

    /** ActivityManager.AppTask.getTaskInfo, getRecentTasks; null without an activity. */
    ActivityManager.RecentTaskInfo recent() {
        ActivityManager.RecentTaskInfo t = new ActivityManager.RecentTaskInfo();
        if (!describe(t)) return null;
        t.id = t.persistentId = TASK;
        return t;
    }

    synchronized void destroyed(IBinder token) {
        Record r = find(token);
        if (r != null) stack.remove(r);
        alive.remove(token);
    }

    private static Object pauseItem(boolean finished) {
        // PauseActivityItem.obtain(finished, userLeaving, configChanges, dontReport, autoEnteringPip)
        return Hidden.callStatic(Hidden.cls("android.app.servertransaction.PauseActivityItem"), "obtain",
                finished, !finished, 0, false, false);
    }

    private static Object resumeItem(boolean forward) {
        return Hidden.callStatic(Hidden.cls("android.app.servertransaction.ResumeActivityItem"), "obtain",
                forward, false);
    }

    /**
     * A gallery pick (ACTION_GET_CONTENT / PICK / PICK_IMAGES): shown as the iOS photo picker
     * instead of a real activity. The calling activity is paused, as it would be for a chooser,
     * and gets its onActivityResult when the picker returns (content:// URIs, or CANCELED).
     */
    synchronized boolean startPicker(Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        final Record caller = pauseForResult(resultTo);
        final boolean images = PhotoPicker.imagesOnly(intent);
        final boolean multiple = PhotoPicker.allowsMultiple(intent);
        final String who = resultWho;
        final int code = requestCode;
        int reqId = PhotoPicker.register(paths -> onPicked(caller, who, code, images, multiple, paths));
        if (!HostBridge.pickMedia(reqId, multiple, images)) PhotoPicker.deliver(reqId, null);  // no host: cancel
        return true;
    }

    private void onPicked(Record caller, String resultWho, int requestCode, boolean images, boolean multiple,
            String[] paths) {
        synchronized (this) {
            int resultCode = 0;  // RESULT_CANCELED
            Intent data = null;
            if (paths != null && paths.length > 0) {
                MediaStoreProvider ms = MediaStoreProvider.instance();
                List<android.net.Uri> uris = new ArrayList<>();
                for (String p : paths) {
                    android.net.Uri u = ms != null ? ms.addPicked(new java.io.File(p)) : null;
                    if (u != null) uris.add(u);
                }
                if (!uris.isEmpty()) {
                    resultCode = -1;  // RESULT_OK
                    data = new Intent();
                    data.setData(uris.get(0));
                    data.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    if (multiple || uris.size() > 1) {
                        android.content.ClipData clip = new android.content.ClipData("picked",
                                new String[] {images ? "image/*" : "*/*"}, new android.content.ClipData.Item(uris.get(0)));
                        for (int i = 1; i < uris.size(); i++) clip.addItem(new android.content.ClipData.Item(uris.get(i)));
                        data.setClipData(clip);
                    }
                }
            }
            Log.i(TAG, "picker result " + (resultCode == -1 ? "OK " + (data != null ? data.getData() : null) : "CANCELED"));
            deliverResult(caller, resultWho, requestCode, resultCode, data);
        }
    }

    /** The activity that asks for something shown outside the app, paused meanwhile (null: none asks). */
    private Record pauseForResult(IBinder resultTo) {  // (locked)
        Record caller = resultTo != null ? find(resultTo) : null;
        if (caller != null) {
            pause(caller);
            caller.waiting = true;
        }
        return caller;
    }

    /** ... and resumed with the answer. */
    private void deliverResult(Record caller, String resultWho, int requestCode, int resultCode, Intent data) {  // (locked)
        if (caller == null || !stack.contains(caller)) return;
        caller.waiting = false;
        if (requestCode >= 0) {
            caller.pendingResults.add(Hidden.newInstance(Hidden.cls("android.app.ResultInfo"),
                    resultWho, requestCode, resultCode, data));
        }
        // (Another activity was started meanwhile, or the user is in another iOS app: on return.)
        if (caller == top() && !hidden) resume(caller);
    }

    /** What a system app would show (SystemIntents): the asking activity waits for it, paused, and gets its result. */
    synchronized void startOutside(SystemIntents.Request request, IBinder resultTo, String resultWho, int requestCode) {
        final Record caller = pauseForResult(resultTo);
        Log.i(TAG, "outside: " + request.kind);
        SystemIntents.show(request, answer -> {
            Intent data = request.answer.result(answer);
            Log.i(TAG, "outside: " + request.kind + " done" + (data != null ? ", OK" : ""));
            synchronized (this) {
                deliverResult(caller, resultWho, requestCode, data != null ? -1 : 0, data);
            }
        });
    }

    /** Something that takes several of the host's screens, with a result at the end (once, on any thread). */
    interface Flow { void run(Outcome answer); }
    interface Outcome { void done(int resultCode, Intent data); }

    void startFlow(IBinder resultTo, String resultWho, int requestCode, Flow flow) {
        final Record caller;
        synchronized (this) {
            caller = pauseForResult(resultTo);
        }
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        flow.run((resultCode, data) -> main.post(() -> {
            synchronized (this) {
                deliverResult(caller, resultWho, requestCode, resultCode, data);
            }
        }));
    }

    /**
     * ACTION_IMAGE_CAPTURE / ACTION_VIDEO_CAPTURE: the iOS camera screen. The photo or video goes
     * where EXTRA_OUTPUT says; without it, a photo comes back as a small bitmap ("data") and a
     * video is kept in the gallery.
     */
    synchronized boolean startCapture(Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        final Record caller = pauseForResult(resultTo);
        final boolean video = PhotoPicker.isVideoCapture(intent);
        final Object output = intent.getParcelableExtra("output");  // MediaStore.EXTRA_OUTPUT
        int reqId = PhotoPicker.register(paths -> {
            Intent data = paths != null && paths.length > 0
                    ? captured(new java.io.File(paths[0]), video, (android.net.Uri) output) : null;
            Log.i(TAG, "camera result " + (data != null ? "OK" : "CANCELED"));
            synchronized (this) {
                deliverResult(caller, resultWho, requestCode, data != null ? -1 : 0, data);
            }
        });
        if (!HostBridge.captureMedia(reqId, video)) PhotoPicker.deliver(reqId, null);  // no host: cancel
        return true;
    }

    /** Hands the captured file over as the camera app does; null if it cannot be written. */
    private static Intent captured(java.io.File file, boolean video, android.net.Uri output) {
        Intent data = new Intent();
        if (output == null && video) {
            MediaStoreProvider ms = MediaStoreProvider.instance();
            java.io.File kept = new java.io.File("/storage/emulated/0/DCIM/Camera", file.getName());
            kept.getParentFile().mkdirs();
            android.net.Uri uri = copy(file, kept) && ms != null ? ms.addPicked(kept) : null;
            file.delete();
            if (uri == null) return null;
            return data.setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        }
        boolean ok = true;
        if (output == null) {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(file.getPath(), o);
            o.inJustDecodeBounds = false;
            o.inSampleSize = Math.max(1, Math.max(o.outWidth, o.outHeight) / 256);
            android.graphics.Bitmap thumbnail = android.graphics.BitmapFactory.decodeFile(file.getPath(), o);
            ok = thumbnail != null;
            data.setAction("inline-data").putExtra("data", thumbnail);
        } else {
            android.app.Application app = (android.app.Application) Hidden.callStatic(
                    Hidden.cls("android.app.ActivityThread"), "currentApplication");
            try (java.io.OutputStream out = app.getContentResolver().openOutputStream(output)) {
                java.nio.file.Files.copy(file.toPath(), out);
            } catch (Exception e) {
                Log.w(TAG, "the camera's result cannot be written to " + output, e);
                ok = false;
            }
            if (video) data.setData(output);
        }
        file.delete();
        return ok ? data : null;
    }

    private static boolean copy(java.io.File from, java.io.File to) {
        try {
            java.nio.file.Files.copy(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (java.io.IOException e) {
            Log.w(TAG, "copy to " + to, e);
            return false;
        }
    }

    /**
     * Activity.requestPermissions: Android shows its permission dialogs over the activity. Here
     * iOS asks the user, about what is its to allow (HostPermissions); of the rest, the app has what it can have.
     */
    synchronized boolean requestPermissions(Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        final Record caller = pauseForResult(resultTo);
        final String[] names = intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES");
        Runnable answer = () -> {
            int[] results = new int[names == null ? 0 : names.length];
            for (int i = 0; i < results.length; i++) results[i] = HostPermissions.check(names[i]);
            Intent data = new Intent(intent.getAction())
                    .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES", names)
                    .putExtra("android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS", results);
            synchronized (this) {
                deliverResult(caller, resultWho, requestCode, -1, data);
            }
        };
        HostPermissions.requestForApp(names, answer);
        return true;
    }

    /** ActivityInfo.isTranslucentOrFloating, from the activity's theme. */
    static boolean isTranslucentOrFloating(ActivityInfo info) {
        try {
            android.content.Context app = (android.content.Context) Hidden.callStatic(
                    Hidden.cls("android.app.ActivityThread"), "currentApplication");
            if (app == null) return false;
            Resources.Theme theme = app.getResources().newTheme();
            int themeRes = info.getThemeResource();
            if (themeRes != 0) theme.applyStyle(themeRes, true);
            android.content.res.TypedArray a = theme.obtainStyledAttributes(new int[] {
                    android.R.attr.windowIsTranslucent, android.R.attr.windowIsFloating,
                    android.R.attr.windowSwipeToDismiss});
            try {
                boolean translucent = a.getBoolean(0, false);
                boolean floating = a.getBoolean(1, false);
                boolean swipe = !a.hasValue(0) && a.getBoolean(2, false);
                return translucent || floating || swipe;
            } finally {
                a.recycle();
            }
        } catch (Throwable t) {
            Log.w(TAG, "theme of " + info.name, t);
            return false;
        }
    }

    /** An ActivityResultItem with the results waiting for `r` (null if none). */
    private static Object takeResults(Record r) {
        if (r.pendingResults.isEmpty()) return null;
        List<Object> results = new ArrayList<>(r.pendingResults);
        r.pendingResults.clear();
        return Hidden.callStatic(Hidden.cls("android.app.servertransaction.ActivityResultItem"), "obtain", results);
    }

    private static Object stopItem() {
        return Hidden.callStatic(Hidden.cls("android.app.servertransaction.StopActivityItem"), "obtain", 0);
    }
}
