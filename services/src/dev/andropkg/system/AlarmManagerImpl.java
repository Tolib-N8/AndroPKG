package dev.andropkg.system;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.AtomicFile;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * android.app.IAlarmManager. Alarms go off while the app runs; those that come due while iOS has
 * it suspended or closed go off as soon as it is back (alarms with a PendingIntent are kept in a
 * file, as on Android they outlive the process).
 */
final class AlarmManagerImpl {
    static final AlarmManagerImpl INSTANCE = new AlarmManagerImpl();

    private static final String TAG = "andropkg-alarm";
    private static final long MIN_INTERVAL = 60_000, LONGEST_WAIT = 600_000;  // (the wall clock may be set)
    private static final int VERSION = 1;

    private static final class Alarm {
        int type;
        long when, interval;  // `when` by the clock of `type`
        PendingIntent operation;
        Object listener;  // IAlarmListener
        String tag;
        AlarmManager.AlarmClockInfo clock;

        boolean wall() { return type == AlarmManager.RTC || type == AlarmManager.RTC_WAKEUP; }
        long now() { return wall() ? System.currentTimeMillis() : SystemClock.elapsedRealtime(); }
        long wait_() { return when - now(); }
    }

    private final List<Alarm> alarms = new ArrayList<>();
    private Handler handler;
    private boolean started;  // the application is up
    private PendingIntents senders;
    private final Runnable check = this::check;

    void init(PendingIntents senders) { this.senders = senders; }

    // ---- android.app.IAlarmManager

    // set(String pkg, int type, long trigger, long window, long interval, int flags, PendingIntent,
    //     IAlarmListener, String tag, WorkSource, AlarmClockInfo)
    public void set(String pkg, int type, long trigger, long window, long interval, int flags, PendingIntent operation,
            Object listener, String tag, android.os.WorkSource source, AlarmManager.AlarmClockInfo clock) {
        if (operation == null && listener == null) return;
        Alarm a = new Alarm();
        a.type = type;
        a.when = trigger;
        a.interval = interval > 0 ? Math.max(interval, MIN_INTERVAL) : 0;
        a.operation = operation;
        a.listener = listener;
        a.tag = tag;
        a.clock = clock;
        synchronized (this) {
            drop(operation, listener);
            alarms.add(a);
            if (operation != null) save();
        }
        clockChanged(clock);
        arm();
    }

    public void remove(PendingIntent operation, Object listener) {
        boolean clock;
        synchronized (this) {
            clock = drop(operation, listener);
            if (operation != null) save();
        }
        if (clock) clockChanged(this);
        arm();
    }

    public void removeAll(String pkg) {
        synchronized (this) {
            alarms.clear();
            save();
        }
        arm();
    }

    public boolean canScheduleExactAlarms(String pkg) { return true; }
    public boolean hasScheduleExactAlarm(String pkg, int userId) { return true; }
    public long getNextWakeFromIdleTime() { return Long.MAX_VALUE; }
    public int getConfigVersion() { return 1; }

    public synchronized AlarmManager.AlarmClockInfo getNextAlarmClock(int userId) {
        Alarm next = null;
        for (Alarm a : alarms) if (a.clock != null && (next == null || a.when < next.when)) next = a;
        return next == null ? null : next.clock;
    }

    private static void clockChanged(Object clock) {
        if (clock != null) AndroPkgSystem.broadcasts().send(new Intent(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED), false, null);
    }

    /** Whether one of them was an alarm clock. */
    private boolean drop(PendingIntent operation, Object listener) {  // (locked)
        boolean[] clock = {false};
        IBinder b = listener == null ? null : ((IInterface) listener).asBinder();
        alarms.removeIf(a -> {
            boolean same = operation != null ? operation.equals(a.operation)
                    : a.listener != null && ((IInterface) a.listener).asBinder() == b;
            clock[0] |= same && a.clock != null;
            return same;
        });
        return clock[0];
    }

    // ---- going off

    /** The application is up: what was kept from its last run counts, too. */
    void start() {
        synchronized (this) {
            handler = new Handler(Looper.getMainLooper());
            started = true;
            load();
        }
        arm();
    }

    /** The app is in front again: the time went on meanwhile, the handler's clock may not have. */
    void arm() {
        synchronized (this) {
            if (!started) return;
            handler.removeCallbacks(check);
            long wait = Long.MAX_VALUE;
            for (Alarm a : alarms) wait = Math.min(wait, a.wait_());
            if (wait != Long.MAX_VALUE) handler.postDelayed(check, Math.max(0, Math.min(wait, LONGEST_WAIT)));
        }
    }

    private void check() {
        List<Alarm> due = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        synchronized (this) {
            boolean kept = false;
            for (Alarm a : new ArrayList<>(alarms)) {
                long late = -a.wait_();
                if (late < 0) continue;
                due.add(a);
                kept |= a.operation != null;
                if (a.interval > 0) {
                    long times = 1 + late / a.interval;
                    a.when += times * a.interval;
                    counts.add((int) times);
                } else {
                    alarms.remove(a);
                    counts.add(1);
                }
            }
            if (kept) save();
        }
        for (int i = 0; i < due.size(); i++) fire(due.get(i), counts.get(i));
        arm();
    }

    private void fire(Alarm a, int count) {
        Log.i(TAG, "alarm " + (a.tag != null ? a.tag : String.valueOf(a.operation)));
        try {
            if (a.listener != null) {
                Hidden.call(a.listener, "doAlarm", LocalService.create("android.app.IAlarmCompleteListener", new Object()).iface);
            } else {
                a.operation.send(SystemIntents.app(), 0, new Intent().putExtra(Intent.EXTRA_ALARM_COUNT, count));
            }
        } catch (PendingIntent.CanceledException e) {
            synchronized (this) {
                alarms.remove(a);
                save();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "alarm failed", e);
        }
        if (a.clock != null) clockChanged(a.clock);
    }

    // ---- past the process

    private static AtomicFile store() { return new AtomicFile(new File(AndroPkgSystem.dataDir, "andropkg_alarms")); }

    private void save() {  // (locked)
        if (!started) return;  // (nothing may be forgotten before it is loaded)
        AtomicFile store = store();
        FileOutputStream out = null;
        try {
            out = store.startWrite();
            DataOutputStream d = new DataOutputStream(new java.io.BufferedOutputStream(out));
            d.writeInt(VERSION);
            for (Alarm a : alarms) {
                int[] details = a.operation == null ? null : senders.detailsOf(target(a.operation));
                if (details == null) continue;
                byte[] intent = bytes(senders.intentOf(target(a.operation)), a.clock);
                if (intent == null) continue;
                d.writeInt(a.wall() ? a.type : a.type - AlarmManager.ELAPSED_REALTIME_WAKEUP);  // as wall time
                d.writeLong(System.currentTimeMillis() + a.wait_());
                d.writeLong(a.interval);
                for (int i = 0; i < 3; i++) d.writeInt(details[i]);
                d.writeInt(intent.length);
                d.write(intent);
            }
            d.writeInt(-1);
            d.flush();
            store.finishWrite(out);
        } catch (Exception e) {
            if (out != null) store.failWrite(out);
            Log.w(TAG, "alarms are not kept", e);
        }
    }

    private static Object target(PendingIntent p) { return Hidden.call(p, "getTarget"); }

    private static byte[] bytes(Intent intent, AlarmManager.AlarmClockInfo clock) {
        Parcel p = Parcel.obtain();
        try {
            intent.writeToParcel(p, 0);
            p.writeLong(clock == null ? 0 : clock.getTriggerTime());
            return p.marshall();
        } catch (RuntimeException e) {  // (a binder or a file among the extras)
            Log.w(TAG, "alarm not kept: " + intent + ": " + e);
            return null;
        } finally {
            p.recycle();
        }
    }

    private void load() {  // (locked)
        File f = store().getBaseFile();
        if (!f.exists()) return;
        Context app = SystemIntents.app();
        try (DataInputStream d = new DataInputStream(new java.io.BufferedInputStream(store().openRead()))) {
            if (d.readInt() != VERSION) return;
            for (int type; (type = d.readInt()) != -1; ) {
                Alarm a = new Alarm();
                a.type = type;
                a.when = d.readLong();
                a.interval = d.readLong();
                int kind = d.readInt(), request = d.readInt(), flags = d.readInt();
                byte[] b = new byte[d.readInt()];
                d.readFully(b);
                Parcel p = Parcel.obtain();
                p.unmarshall(b, 0, b.length);
                p.setDataPosition(0);
                Intent intent = Intent.CREATOR.createFromParcel(p);
                intent.setExtrasClassLoader(app.getClassLoader());
                long clock = p.readLong();
                p.recycle();
                flags &= ~(PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_UPDATE_CURRENT);
                Object sender = senders.get(kind, new Intent[] {intent}, request, flags);
                a.operation = (PendingIntent) Hidden.newInstance(PendingIntent.class, sender);
                if (clock != 0) a.clock = new AlarmManager.AlarmClockInfo(clock, null);
                // (Set again already while the app started: that one counts.)
                boolean known = false;
                for (Alarm other : alarms) known |= a.operation.equals(other.operation);
                if (!known) alarms.add(a);
            }
        } catch (Exception e) {
            Log.w(TAG, "kept alarms unreadable", e);
        }
        Log.i(TAG, alarms.size() + " alarm(s) from before");
    }
}
