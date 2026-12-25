package dev.andropkg.system;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.util.Log;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Broadcasts within the app, as ActivityManagerService's BroadcastQueue delivers them:
 * registered receivers (IIntentReceiver.performReceive) and the app's manifest receivers
 * (IApplicationThread.scheduleReceiver), asynchronously on the main thread. Sticky
 * broadcasts are kept and handed to matching registrations; ordered ones go from one receiver
 * to the next, with a result that each may change.
 */
final class Broadcasts {
    private static final String TAG = "andropkg";

    private static final class Registration {
        final Object receiver;  // IIntentReceiver
        final IntentFilter filter;

        Registration(Object receiver, IntentFilter filter) {
            this.receiver = receiver;
            this.filter = filter;
        }
    }

    private final List<Registration> registrations = new ArrayList<>();
    private final Map<String, Intent> sticky = new HashMap<>();
    private Handler mainHandler;

    private synchronized Handler main() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    private static boolean matches(IntentFilter f, Intent i) {
        return f.match(i.getAction(), i.getType(), i.getScheme(), i.getData(), i.getCategories(), TAG) >= 0;
    }

    private static IBinder binder(Object receiver) {
        return ((android.os.IInterface) receiver).asBinder();
    }

    /** What a sticky broadcast says before it is first sent. */
    synchronized void putSticky(Intent intent) { sticky.put(intent.getAction(), intent); }

    /** registerReceiver: returns the matching sticky broadcast, if any; the receiver gets them all. */
    synchronized Intent register(Object receiver, IntentFilter filter) {
        Intent first = null;
        for (Intent i : sticky.values()) {
            if (!matches(filter, i)) continue;
            if (first == null) first = i;
            if (receiver != null) {
                main().post(() -> receive(receiver, i, 0, null, null, false, true));
            }
        }
        if (receiver != null) registrations.add(new Registration(receiver, filter));
        return first;
    }

    synchronized void unregister(Object receiver) {
        IBinder b = binder(receiver);
        registrations.removeIf(r -> binder(r.receiver) == b);
    }

    /** To an IIntentReceiver. */
    static void receive(Object receiver, Intent i, int code, String data, Bundle extras, boolean ordered, boolean sticky) {
        Intent in = new Intent(i);
        if (receiver.getClass().getName().endsWith("$InnerReceiver")) {  // (LoadedApk's: the other one is a WTF in the log)
            Hidden.call(receiver, "performReceive", in, code, data, extras, ordered, sticky, !ordered /* assumeDelivered */, 0,
                    Process.myUid(), AndroPkgSystem.appInfo.packageName);
        } else {
            Hidden.call(receiver, "performReceive", in, code, data, extras, ordered, sticky, 0);
        }
    }

    private static void receive(ActivityInfo info, Intent in, int code, String data, Bundle extras, boolean ordered) {
        Intent i = new Intent(in).setComponent(new ComponentName(info.packageName, info.name));
        Object compat = Hidden.getField(Hidden.cls("android.content.res.CompatibilityInfo"), "DEFAULT_COMPATIBILITY_INFO");
        Hidden.call(AndroPkgSystem.appThread, "scheduleReceiver", i, info, compat, code, data, extras, ordered,
                !ordered /* assumeDelivered */, 0, AppProcess.state(), Process.myUid(), AndroPkgSystem.appInfo.packageName);
    }

    /** Delivers `intent` to the app's receivers; then to `resultTo`, if given. */
    int send(Intent intent, boolean isSticky, Object resultTo) {
        final Intent in = new Intent(intent);
        List<Object> dynamic = new ArrayList<>();
        synchronized (this) {
            if (isSticky && in.getAction() != null) sticky.put(in.getAction(), in);
            if (in.getComponent() == null) {
                for (Registration r : registrations) {
                    if (matches(r.filter, in)) dynamic.add(r.receiver);
                }
            }
        }
        List<ActivityInfo> manifest = manifestReceivers(in);
        if (dynamic.isEmpty() && manifest.isEmpty() && resultTo == null) return 0;
        Log.i(TAG, "broadcast " + in.getAction() + " -> " + (dynamic.size() + manifest.size()) + " receiver(s)");
        main().post(() -> {
            for (Object r : dynamic) receive(r, in, 0, null, null, false, false);
            for (ActivityInfo info : manifest) receive(info, in, 0, null, null, false);
            if (resultTo != null) receive(resultTo, in, 0, null, null, false, false);
        });
        return 0;  // ActivityManager.BROADCAST_SUCCESS
    }

    // ---- ordered ones -----------------------------------------------------------------------------

    private static final class Ordered {
        Intent intent;
        final List<Object> receivers = new ArrayList<>();  // IIntentReceivers, and ActivityInfos from the manifest
        final Map<Object, Integer> priorities = new HashMap<>();
        Object resultTo;
        int code;
        String data;
        Bundle extras;
        boolean waits;  // for the receiver that has it now
    }

    private final ArrayDeque<Ordered> ordered = new ArrayDeque<>();  // the first one is under way
    private static final int TIMEOUT_MS = 10000;  // (AMS's, in the foreground)

    int sendOrdered(Intent intent, Object resultTo, int code, String data, Bundle extras) {
        Ordered o = new Ordered();
        o.intent = new Intent(intent);
        o.resultTo = resultTo;
        o.code = code;
        o.data = data;
        o.extras = extras;
        List<ActivityInfo> manifest = manifestReceivers(o.intent, o.priorities);
        synchronized (this) {
            if (o.intent.getComponent() == null) {
                for (Registration r : registrations) {
                    if (!matches(r.filter, o.intent)) continue;
                    o.receivers.add(r.receiver);
                    o.priorities.put(r.receiver, r.filter.getPriority());
                }
            }
            o.receivers.addAll(manifest);
            o.receivers.sort((a, b) -> o.priorities.get(b) - o.priorities.get(a));  // (stable: registered ones first)
            Log.i(TAG, "ordered broadcast " + o.intent.getAction() + " -> " + o.receivers.size() + " receiver(s)");
            ordered.add(o);
            if (ordered.size() == 1) main().post(this::next);
        }
        return 0;
    }

    /** On the main thread: the next receiver of the first one. */
    private void next() {
        Ordered o;
        Object r;
        synchronized (this) {
            o = ordered.peek();
            if (o == null) return;
            r = o.receivers.isEmpty() ? null : o.receivers.remove(0);
            if (r == null) {
                ordered.remove();
                if (!ordered.isEmpty()) main().post(this::next);
            } else {
                o.waits = true;
            }
        }
        if (r == null) {
            if (o.resultTo != null) receive(o.resultTo, o.intent, o.code, o.data, o.extras, false, false);
            return;
        }
        int left = o.receivers.size();
        main().postDelayed(() -> {
            synchronized (this) {
                if (ordered.peek() != o || !o.waits || o.receivers.size() != left) return;
                o.waits = false;
            }
            Log.w(TAG, "ordered broadcast " + o.intent.getAction() + ": a receiver does not finish");
            next();
        }, TIMEOUT_MS);
        if (r instanceof ActivityInfo) receive((ActivityInfo) r, o.intent, o.code, o.data, o.extras, true);
        else receive(r, o.intent, o.code, o.data, o.extras, true, false);
    }

    /** IActivityManager.finishReceiver: from the one that had it. */
    synchronized void finished(int code, String data, Bundle extras, boolean abort) {
        Ordered o = ordered.peek();
        if (o == null || !o.waits) return;
        o.waits = false;
        o.code = code;
        o.data = data;
        o.extras = extras;
        if (abort && (o.intent.getFlags() & Intent.FLAG_RECEIVER_NO_ABORT) == 0) o.receivers.clear();
        main().post(this::next);
    }

    /** Manifest receivers: explicit, or implicit broadcasts aimed at the app's package. */
    private static List<ActivityInfo> manifestReceivers(Intent intent) { return manifestReceivers(intent, new HashMap<>()); }

    private static List<ActivityInfo> manifestReceivers(Intent intent, Map<Object, Integer> priorities) {
        List<ActivityInfo> out = new ArrayList<>();
        String pkg = AndroPkgSystem.appInfo.packageName;
        ComponentName c = intent.getComponent();
        for (Object r : AndroPkgSystem.components("receivers")) {
            ActivityInfo info = (ActivityInfo) Hidden.getField(r, "info");
            info.applicationInfo = AndroPkgSystem.appInfo;
            if (c != null) {
                if (!pkg.equals(c.getPackageName()) || !info.name.equals(c.getClassName())) continue;
                out.add(info);
                priorities.put(info, 0);
                continue;
            }
            if (!pkg.equals(intent.getPackage())) continue;
            @SuppressWarnings("unchecked")
            List<Object> filters = (List<Object>) Hidden.getField(r, "intents");
            for (Object f : filters) {
                if (matches((IntentFilter) f, intent)) {
                    out.add(info);
                    priorities.put(info, ((IntentFilter) f).getPriority());
                    break;
                }
            }
        }
        return out;
    }
}
