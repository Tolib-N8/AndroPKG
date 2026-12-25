package dev.andropkg.system;

import android.Manifest;
import android.app.Notification;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.app.job.JobWorkItem;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * android.app.job.IJobScheduler (JobScheduler; WorkManager's SystemJobScheduler on API 23+,
 * which most apps use for their background work: syncs, uploads, refreshes).
 *
 * Jobs of the one app run in-process, as JobSchedulerService runs them: after the job's minimum
 * latency (a periodic job: every interval), its JobService is bound and IJobService.startJob
 * gets JobParameters whose callback is ours (jobFinished, dequeueWork, ...). A job that needs a
 * network, or the charger, waits for it, and is stopped when it goes; other constraints (idle,
 * battery, storage) count as met, and past its deadline a job runs anyway. Jobs live as long as
 * the process, as WorkManager re-schedules its work on every start. An app may keep jobs apart
 * in namespaces (JobScheduler.forNamespace, as WorkManager does), each with ids of its own.
 */
final class JobSchedulerImpl {
    private static final String TAG = "andropkg-jobs";
    private static final int RESULT_SUCCESS = 1;

    private final class Job {
        final String namespace;  // null: the app's own
        final JobInfo info;
        final List<JobWorkItem> work = new ArrayList<>();
        int nextWorkId = 1;
        boolean running, cancelled;
        boolean waiting;     // for what it needs
        long deadline;       // (uptime; 0: none)
        Object service;      // IJobService
        Object params;       // JobParameters
        ServiceConnection connection;
        Integer notification;  // (setNotification) the one that goes when the job ends
        final Runnable start = this::run;

        Job(String namespace, JobInfo info) {
            this.namespace = namespace;
            this.info = info;
        }

        int id() {
            return info.getId();
        }

        /** Whether what it needs is there. */
        boolean ready() {
            return ConnectivityManagerImpl.INSTANCE.satisfies(info.getRequiredNetwork())
                    && (!info.isRequireCharging() || PowerImpl.INSTANCE.charging());
        }

        /** Has the service stop it (which answers acknowledgeStopMessage). */
        void stop(int reason) {
            if (service == null || params == null) return;
            try {
                Hidden.call(params, "setStopReason", reason, 0, "");
                Hidden.call(service, "stopJob", params);
            } catch (Throwable t) {
                Log.w(TAG, "stopJob " + id(), t);
            }
        }

        /** JobService.setNotification: what it shows while it runs (null: nothing more). */
        void notify(Notification n, int id, boolean untilEnd) {
            String pkg = AndroPkgSystem.appInfo.packageName;
            NotificationManagerImpl to = NotificationManagerImpl.instance;
            Integer old = notification;
            notification = n != null && untilEnd ? id : null;
            if (old != null && (n == null || old != id)) to.cancelNotificationWithTag(pkg, pkg, null, old, 0);
            if (n != null) to.enqueueNotificationWithTag(pkg, pkg, null, id, n, 0);
        }

        void run() {
            boolean ready = ready() || deadline != 0 && SystemClock.uptimeMillis() >= deadline;
            synchronized (JobSchedulerImpl.this) {
                if (cancelled || running || jobs.get(key(namespace, id())) != this) return;
                if (!ready && !waiting) Log.i(TAG, "job " + id() + " waits for " + (ConnectivityManagerImpl.INSTANCE
                        .satisfies(info.getRequiredNetwork()) ? "the charger" : "a network"));
                waiting = !ready;
                if (waiting) return;
                running = true;
            }
            Context app = app();
            if (app == null) {  // not up yet: later
                synchronized (JobSchedulerImpl.this) {
                    running = false;
                }
                handler().postDelayed(start, 1000);
                return;
            }
            ComponentName c = info.getService();
            connection = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    try {
                        service = Hidden.callStatic(Hidden.cls("android.app.job.IJobService$Stub"), "asInterface", binder);
                        params = parameters(Job.this);
                        Log.i(TAG, "job " + id() + " (" + c.getShortClassName() + ") starts");
                        Hidden.call(service, "startJob", params);
                    } catch (Throwable t) {
                        Log.w(TAG, "job " + id() + " (" + c.getShortClassName() + ") failed to start", t);
                        finished(Job.this, false);
                    }
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {}
            };
            boolean bound = app.bindService(new Intent().setComponent(c), connection, Context.BIND_AUTO_CREATE);
            if (!bound) {
                Log.w(TAG, "job " + id() + ": cannot bind " + c);
                finished(this, false);
            }
        }
    }

    private static String key(String namespace, int id) { return id + "/" + (namespace == null ? "" : namespace); }

    private final Map<String, Job> jobs = new HashMap<>();
    // (Created on first use: the services are installed before the main looper exists.)
    private Handler mainHandler;

    private synchronized Handler handler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
            ConnectivityManagerImpl.INSTANCE.watch(this::constraints);
            PowerImpl.INSTANCE.watch(() -> mainHandler.post(this::constraints));
        }
        return mainHandler;
    }

    /** The network or the charger came or went. */
    private void constraints() {
        List<Job> all;
        synchronized (this) {
            all = new ArrayList<>(jobs.values());
        }
        for (Job j : all) {
            if (j.waiting) {
                if (j.ready()) j.run();
            } else if (j.running && !j.ready() && !(j.deadline != 0 && SystemClock.uptimeMillis() >= j.deadline)
                    && j.service != null && j.params != null) {
                Log.i(TAG, "job " + j.id() + " stopped: what it needs is gone");
                j.stop(ConnectivityManagerImpl.INSTANCE.satisfies(j.info.getRequiredNetwork())
                        ? JobParameters.STOP_REASON_CONSTRAINT_CHARGING : JobParameters.STOP_REASON_CONSTRAINT_CONNECTIVITY);
            }
        }
    }

    private static Context app() {
        try {
            return (Context) Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentApplication");
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- IJobScheduler ----

    public int schedule(String namespace, JobInfo info) {
        add(namespace, info, null);
        return RESULT_SUCCESS;
    }

    public int enqueue(String namespace, JobInfo info, JobWorkItem work) {
        add(namespace, info, work);
        return RESULT_SUCCESS;
    }

    public int scheduleAsPackage(String namespace, JobInfo info, String pkg, int userId, String tag) {
        return schedule(namespace, info);
    }

    public void cancel(String namespace, int id) {
        Job job;
        synchronized (this) {
            job = jobs.remove(key(namespace, id));
        }
        if (job != null) stop(job);
    }

    public void cancelAll() {
        for (Job j : take(j -> true)) stop(j);
    }

    public void cancelAllInNamespace(String namespace) {
        for (Job j : take(j -> Objects.equals(j.namespace, namespace))) stop(j);
    }

    private synchronized List<Job> take(Predicate<Job> which) {
        List<Job> taken = new ArrayList<>();
        for (Job j : jobs.values()) if (which.test(j)) taken.add(j);
        jobs.values().removeAll(taken);
        return taken;
    }

    public synchronized JobInfo getPendingJob(String namespace, int id) {
        Job j = jobs.get(key(namespace, id));
        return j != null ? j.info : null;
    }

    public Object getAllPendingJobsInNamespace(String namespace) {
        return slice(pending().getOrDefault(namespace, new ArrayList<>()));
    }

    /** Map<namespace, ParceledListSlice<JobInfo>> */
    public Map<String, Object> getAllPendingJobs() {
        Map<String, Object> all = new HashMap<>();
        pending().forEach((namespace, jobs) -> all.put(namespace, slice(jobs)));
        return all;
    }

    /** JobScheduler.PENDING_JOB_REASON_*. */
    public synchronized int getPendingJobReason(String namespace, int id) {
        Job j = jobs.get(key(namespace, id));
        if (j == null) return -2;  // INVALID_JOB_ID
        if (j.running) return -1;  // EXECUTING
        if (!j.waiting) return j.info.getMinLatencyMillis() > 0 || j.info.isPeriodic() ? 9 /* CONSTRAINT_MINIMUM_LATENCY */ : 0;
        return ConnectivityManagerImpl.INSTANCE.satisfies(j.info.getRequiredNetwork()) ? 5 /* CONSTRAINT_CHARGING */
                : 6 /* CONSTRAINT_CONNECTIVITY */;
    }

    public boolean canRunUserInitiatedJobs(String pkg) { return true; }
    public boolean hasRunUserInitiatedJobsPermission(String pkg, int userId) { return true; }

    private synchronized Map<String, List<JobInfo>> pending() {
        Map<String, List<JobInfo>> all = new HashMap<>();
        for (Job j : jobs.values()) all.computeIfAbsent(j.namespace, n -> new ArrayList<>()).add(j.info);
        return all;
    }

    private static Object slice(List<JobInfo> list) {
        return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
    }

    // ---- scheduling ----

    /** As JobSchedulerService: what an app is told when it asks for a job that can't be. */
    private static void enforceValid(JobInfo info) {
        ComponentName c = info.getService();
        ServiceInfo service = null;
        for (ServiceInfo s : AndroPkgSystem.<ServiceInfo>infos("services")) {
            if (s.packageName.equals(c.getPackageName()) && s.name.equals(c.getClassName())) service = s;
        }
        if (service == null) throw new IllegalArgumentException("No such service " + c);
        if (!JobService.PERMISSION_BIND.equals(service.permission)) {
            throw new IllegalArgumentException("Scheduled service " + c + " does not require " + JobService.PERMISSION_BIND + " permission");
        }
        if (info.isPersisted() && denied(Manifest.permission.RECEIVE_BOOT_COMPLETED)) {
            throw new IllegalArgumentException("Requested job cannot be persisted without holding "
                    + Manifest.permission.RECEIVE_BOOT_COMPLETED + " permission");
        }
        if (info.isUserInitiated() && denied(Manifest.permission.RUN_USER_INITIATED_JOBS)) {
            throw new SecurityException(Manifest.permission.RUN_USER_INITIATED_JOBS + " required to schedule user-initiated jobs.");
        }
        if (info.getRequiredNetwork() == null || AndroPkgSystem.appInfo.targetSdkVersion < 34) return;
        for (String permission : new String[] {Manifest.permission.INTERNET, Manifest.permission.ACCESS_NETWORK_STATE}) {
            if (denied(permission)) throw new SecurityException(permission + " required for jobs with a connectivity constraint");
        }
    }

    private static boolean denied(String permission) { return HostPermissions.check(permission) != 0; }

    private void add(String namespace, JobInfo info, JobWorkItem work) {
        enforceValid(info);
        Job job;
        boolean plan;
        synchronized (this) {
            job = jobs.get(key(namespace, info.getId()));
            if (job != null && work != null && !job.cancelled) {
                job.work.add(work);  // enqueue() onto a job that exists: more work for it
                plan = !job.running;
            } else {
                if (job != null) {
                    job.cancelled = true;
                    handler().removeCallbacks(job.start);
                    if (job.running) stop(job);
                }
                job = new Job(namespace, info);
                if (work != null) job.work.add(work);
                jobs.put(key(namespace, info.getId()), job);
                plan = true;
            }
        }
        if (plan) {
            long delay = info.isPeriodic() ? 0 : Math.max(0, info.getMinLatencyMillis());
            handler().removeCallbacks(job.start);
            handler().postDelayed(job.start, delay);
            if ((Boolean) Hidden.call(info, "hasLateConstraint") && !info.isPeriodic()) {
                job.deadline = SystemClock.uptimeMillis() + info.getMaxExecutionDelayMillis();
                handler().postDelayed(job.start, info.getMaxExecutionDelayMillis());
            }
        }
    }

    private void stop(Job job) {
        job.cancelled = true;
        handler().removeCallbacks(job.start);
        job.stop(JobParameters.STOP_REASON_CANCELLED_BY_APP);
        unbind(job);
    }

    private void unbind(Job job) {
        ServiceConnection c = job.connection;
        job.connection = null;
        job.service = null;
        Context app = app();
        if (c != null && app != null) {
            handler().post(() -> {
                try {
                    app.unbindService(c);
                } catch (RuntimeException e) {
                    // already unbound
                }
            });
        }
    }

    private void finished(Job job, boolean reschedule) {
        Log.i(TAG, "job " + job.id() + " finished" + (reschedule ? " (retry)" : ""));
        job.notify(null, 0, false);
        long delay = -1;
        synchronized (this) {
            job.running = false;
            if (job.cancelled) {
                // stopped or replaced
            } else if (reschedule) {
                delay = Math.max(1000, job.info.getInitialBackoffMillis());
            } else if (job.info.isPeriodic()) {
                delay = Math.max(15 * 60 * 1000L, job.info.getIntervalMillis());
            } else if (!job.work.isEmpty()) {
                delay = 0;  // work enqueued while it ran
            } else {
                jobs.remove(key(job.namespace, job.id()), job);
            }
        }
        unbind(job);
        if (delay >= 0) handler().postDelayed(job.start, delay);
    }

    // ---- JobParameters and its IJobCallback ----

    private Object parameters(Job job) throws Exception {
        IBinder callback = LocalService.create("android.app.job.IJobCallback", new Callback(job));
        JobInfo i = job.info;
        PersistableBundle extras = i.getExtras();
        for (Constructor<?> k : Class.forName("android.app.job.JobParameters").getDeclaredConstructors()) {
            Class<?>[] p = k.getParameterTypes();
            if (p.length < 4 || p[0] != IBinder.class) continue;
            Object[] a = new Object[p.length];
            boolean[] flags = {!job.ready(), i.isExpedited(), i.isUserInitiated()};  // (the first: past its deadline)
            int ints = 0, booleans = 0;
            for (int n = 0; n < p.length; n++) {
                Class<?> t = p[n];
                if (n == 0) a[n] = callback;
                else if (t == String.class) a[n] = job.namespace;
                else if (t == int.class) a[n] = ints++ == 0 ? i.getId() : 0;
                else if (t == PersistableBundle.class) a[n] = extras;
                else if (t == android.os.Bundle.class) a[n] = i.getTransientExtras();
                else if (t == android.content.ClipData.class) a[n] = i.getClipData();
                else if (t == boolean.class) a[n] = flags[booleans++];
                else if (t == android.net.Network.class) {
                    a[n] = i.getRequiredNetwork() != null ? ConnectivityManagerImpl.INSTANCE.network() : null;
                } else a[n] = null;  // trigger URIs/authorities
            }
            k.setAccessible(true);
            return k.newInstance(a);
        }
        throw new IllegalStateException("no JobParameters constructor");
    }

    /** android.app.job.IJobCallback: the job's calls back to the scheduler. */
    final class Callback {
        private final Job job;

        Callback(Job job) { this.job = job; }

        public void acknowledgeStartMessage(int jobId, boolean ongoing) {
            if (!ongoing) finished(job, false);  // onStartJob returned false: done
        }

        public void acknowledgeStopMessage(int jobId, boolean reschedule) { finished(job, reschedule); }
        public void jobFinished(int jobId, boolean reschedule) { finished(job, reschedule); }

        public JobWorkItem dequeueWork(int jobId) {
            synchronized (JobSchedulerImpl.this) {
                if (job.cancelled || job.work.isEmpty()) return null;
                JobWorkItem w = job.work.remove(0);
                try {
                    Hidden.setField(w, "mWorkId", job.nextWorkId++);
                } catch (RuntimeException e) {
                    // (older field name)
                }
                return w;
            }
        }

        public boolean completeWork(int jobId, int workId) {
            return true;
        }

        public void setNotification(int jobId, int id, Notification n, int endPolicy) {
            job.notify(n, id, endPolicy == JobService.JOB_END_NOTIFICATION_POLICY_REMOVE);
        }
    }
}
