package dev.andropkg.system;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * android.app.INotificationManager: toasts. Since Android 11 text toasts are drawn by
 * SystemUI; here the same view (ToastPresenter's text toast) is shown in a TYPE_TOAST window
 * of the app's process. Custom-view toasts are shown by the app itself (Toast.TN) when told.
 * Notification channels and groups are kept (in memory) so apps can read them back.
 * Notifications become the host's notifications (HostNotifications). Ongoing, media and
 * group-summary ones are not shown (a player's is the lock screen's Now Playing).
 */
final class NotificationManagerImpl {
    private static final String TAG = "andropkg";
    private Handler mainHandler;  // created on first use: services start before the main Looper
    private final Map<IBinder, View> shown = new HashMap<>();

    private synchronized Handler main() {
        if (mainHandler == null) mainHandler = new Handler(Looper.getMainLooper());
        return mainHandler;
    }

    // ---- notifications (shown by the host: HostNotifications) ----

    static NotificationManagerImpl instance;

    private static final class Shown {
        String tag;
        int id;
        long time;
        Notification notification;
        boolean onHost;
        Runnable timeout;
    }
    private final Map<String, Shown> active = new LinkedHashMap<>();

    NotificationManagerImpl() {
        instance = this;
    }

    private static String key(String pkg, String tag, int id) {
        return pkg + ":" + (tag == null ? "" : tag) + ":" + id;
    }

    /** The number on the app's icon: notifications whose channel shows it. */
    private int badge() {  // (locked)
        int n = 0;
        for (Shown s : active.values()) {
            NotificationChannel c = channel(s.notification.getChannelId());
            if (s.onHost && (c == null || c.canShowBadge())) n += Math.max(1, s.notification.number);
        }
        return n;
    }

    /** ... for one that is not the app's own (a finished download). */
    synchronized int badgeNow() { return badge(); }

    private NotificationChannel channel(String id) {
        synchronized (channels) {
            return id == null ? null : channels.get(id);
        }
    }

    // enqueueNotificationWithTag(String pkg, String opPkg, String tag, int id, Notification n, int userId)
    public void enqueueNotificationWithTag(String pkg, String opPkg, String tag, int id, Notification n, int userId) {
        String key = key(pkg, tag, id);
        NotificationChannel channel = channel(n.getChannelId());
        if (channel == null && n.getChannelId() != null && AndroPkgSystem.appInfo.targetSdkVersion >= 26) {
            Log.e(TAG, "No Channel found for pkg=" + pkg + ", channelId=" + n.getChannelId() + ", id=" + id);
            return;  // as on Android
        }
        // (Not allowed, or the channel is off; before Android 13 the first notification has iOS ask.)
        if (!areNotificationsEnabled(pkg) || channel != null && channel.getImportance() == 0) return;
        Shown s = new Shown(), old;
        s.tag = tag;
        s.id = id;
        s.time = System.currentTimeMillis();
        s.notification = n;
        s.onHost = true;
        int badge;
        synchronized (this) {
            old = active.remove(key);
            active.put(key, s);
            badge = badge();
        }
        if (old != null && old.timeout != null) main().removeCallbacks(old.timeout);
        s.onHost = HostNotifications.post(key, n, channel, old != null, badge);
        if (!s.onHost && old != null && old.onHost) HostNotifications.cancel(key, badge - 1);
        if (n.getTimeoutAfter() > 0) {
            s.timeout = () -> cancelNotificationWithTag(pkg, opPkg, tag, id, userId);
            main().postDelayed(s.timeout, n.getTimeoutAfter());
        }
    }

    // cancelNotificationWithTag(String pkg, String opPkg, String tag, int id, int userId)
    public void cancelNotificationWithTag(String pkg, String opPkg, String tag, int id, int userId) {
        gone(key(pkg, tag, id));
    }

    /** No longer shown: the app took it back, or the user has seen it. */
    void gone(String key) {
        Shown s;
        int badge;
        synchronized (this) {
            s = active.remove(key);
            badge = badge();
        }
        if (s != null && s.timeout != null) main().removeCallbacks(s.timeout);
        HostNotifications.cancel(key, badge);
    }

    public void cancelAllNotifications(String pkg, int userId) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>(HostNotifications.keys());
        keys.removeIf(k -> !k.startsWith(pkg + ":"));  // (a finished download's is not the app's)
        synchronized (this) {
            keys.addAll(active.keySet());
        }
        for (String k : keys) gone(k);
    }

    // getAppActiveNotifications(String callingPkg, int userId): NotificationManager.getActiveNotifications
    public Object getAppActiveNotifications(String pkg, int userId) {
        List<Object> out = new ArrayList<>();
        synchronized (this) {
            for (Shown s : active.values()) {
                out.add(new android.service.notification.StatusBarNotification(pkg, pkg, s.id, s.tag,
                        android.os.Process.myUid(), android.os.Process.myPid(), 0, s.notification,
                        android.os.Process.myUserHandle(), s.time));
            }
        }
        return slice(out);
    }

    private static int durationMs(int duration) {
        return duration == 1 /* LENGTH_LONG */ ? 3500 : 2000;
    }

    // enqueueTextToast(String pkg, IBinder token, CharSequence text, int duration, boolean isUiContext,
    //     int displayId, ITransientNotificationCallback callback)
    public void enqueueTextToast(String pkg, IBinder token, CharSequence text, int duration, boolean isUiContext,
            int displayId, Object callback) {
        Log.i(TAG, "toast: " + text);
        main().post(() -> {
            Context ctx = (Context) Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentApplication");
            if (ctx == null) return;
            hide(token);
            View v = (View) Hidden.callStatic(Hidden.cls("android.widget.ToastPresenter"), "getTextToastView", ctx, text);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
            lp.type = 2005;  // TYPE_TOAST
            lp.width = lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.format = PixelFormat.TRANSLUCENT;
            lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            int id = ctx.getResources().getIdentifier("toast_y_offset", "dimen", "android");
            lp.y = id != 0 ? ctx.getResources().getDimensionPixelSize(id) : (int) (24 * ctx.getResources().getDisplayMetrics().density);
            lp.setTitle("Toast");
            ctx.getSystemService(WindowManager.class).addView(v, lp);
            shown.put(token, v);
            if (callback != null) Hidden.call(callback, "onToastShown");
            main().postDelayed(() -> {
                if (shown.get(token) == v) {
                    hide(token);
                    if (callback != null) Hidden.call(callback, "onToastHidden");
                }
            }, durationMs(duration));
        });
    }

    // enqueueToast(String pkg, IBinder token, ITransientNotification callback, int duration,
    //     boolean isUiContext, int displayId): a custom-view toast, shown by the app's Toast.TN.
    public void enqueueToast(String pkg, IBinder token, Object callback, int duration, boolean isUiContext,
            int displayId) {
        main().post(() -> {
            Hidden.call(callback, "show", new android.os.Binder());
            main().postDelayed(() -> Hidden.call(callback, "hide"), durationMs(duration));
        });
    }

    public void cancelToast(String pkg, IBinder token) {
        main().post(() -> hide(token));
    }

    private void hide(IBinder token) {
        View v = shown.remove(token);
        if (v != null && v.isAttachedToWindow()) {
            v.getContext().getSystemService(WindowManager.class).removeViewImmediate(v);
        }
    }

    public boolean areNotificationsEnabled(String pkg) { return HostPermissions.check(HostPermissions.NOTIFICATIONS) == 0; }
    public boolean areNotificationsEnabledForPackage(String pkg, int uid) { return areNotificationsEnabled(pkg); }
    public int getPackageImportance(String pkg) { return areNotificationsEnabled(pkg) ? 3 /* IMPORTANCE_DEFAULT */ : 0; }
    public boolean canUseFullScreenIntent(Object source) { return areNotificationsEnabled(null); }

    // ---- channels ------------------------------------------------------------------------
    private final Map<String, NotificationChannel> channels = new LinkedHashMap<>();
    private final Map<String, NotificationChannelGroup> groups = new LinkedHashMap<>();

    @SuppressWarnings("unchecked")
    private static <T> List<T> listOf(Object slice) {
        return slice == null ? new ArrayList<>() : (List<T>) Hidden.call(slice, "getList");
    }

    private static Object slice(List<?> list) {
        return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
    }

    public void createNotificationChannels(String pkg, Object slice) {
        synchronized (channels) {
            for (NotificationChannel c : NotificationManagerImpl.<NotificationChannel>listOf(slice)) {
                NotificationChannel old = channels.get(c.getId());
                if (old != null) {
                    // Like NotificationManagerService: an app may rename, lower importance, re-describe.
                    old.setName(c.getName());
                    old.setDescription(c.getDescription());
                    if (c.getImportance() < old.getImportance()) old.setImportance(c.getImportance());
                    if (old.getGroup() == null) old.setGroup(c.getGroup());
                } else {
                    channels.put(c.getId(), c);
                }
            }
        }
    }

    public void createNotificationChannelsForPackage(String pkg, int uid, Object slice) {
        createNotificationChannels(pkg, slice);
    }

    public void createNotificationChannelGroups(String pkg, Object slice) {
        synchronized (channels) {
            for (NotificationChannelGroup g : NotificationManagerImpl.<NotificationChannelGroup>listOf(slice)) {
                groups.put(g.getId(), g);
            }
        }
    }

    public NotificationChannel getNotificationChannel(String callingPkg, int userId, String pkg, String id) {
        synchronized (channels) {
            NotificationChannel c = channels.get(id);
            if (c == null && NotificationChannel.DEFAULT_CHANNEL_ID.equals(id)) {
                c = new NotificationChannel(id, "Miscellaneous", 3);
                channels.put(id, c);
            }
            return c;
        }
    }

    public NotificationChannel getNotificationChannelForPackage(String pkg, int uid, String id, String conv,
            boolean includeDeleted) {
        return getNotificationChannel(pkg, 0, pkg, id);
    }

    public NotificationChannel getConversationNotificationChannel(String callingPkg, int userId, String pkg,
            String id, boolean returnParent, String conversationId) {
        return getNotificationChannel(callingPkg, userId, pkg, id);
    }

    public Object getNotificationChannels(String callingPkg, String pkg, int userId) {
        synchronized (channels) { return slice(new ArrayList<>(channels.values())); }
    }

    public Object getNotificationChannelsForPackage(String pkg, int uid, boolean includeDeleted) {
        return getNotificationChannels(pkg, pkg, 0);
    }

    public int getNumNotificationChannelsForPackage(String pkg, int uid, boolean includeDeleted) {
        synchronized (channels) { return channels.size(); }
    }

    public void deleteNotificationChannel(String pkg, String id) {
        synchronized (channels) { channels.remove(id); }
    }

    public void updateNotificationChannelForPackage(String pkg, int uid, NotificationChannel c) {
        synchronized (channels) { channels.put(c.getId(), c); }
    }

    public NotificationChannelGroup getNotificationChannelGroup(String pkg, String id) {
        synchronized (channels) { return groups.get(id); }
    }

    public Object getNotificationChannelGroups(String pkg) {
        synchronized (channels) {
            List<NotificationChannelGroup> out = new ArrayList<>();
            for (NotificationChannelGroup g : groups.values()) {
                NotificationChannelGroup copy = g.clone();
                for (NotificationChannel c : channels.values()) {
                    if (g.getId().equals(c.getGroup())) Hidden.call(copy, "addChannel", c);
                }
                out.add(copy);
            }
            return slice(out);
        }
    }

    public void deleteNotificationChannelGroup(String pkg, String id) {
        synchronized (channels) {
            groups.remove(id);
            channels.values().removeIf(c -> id.equals(c.getGroup()));
        }
    }

    public boolean onlyHasDefaultChannel(String pkg, int uid) { return false; }

    // ---- do not disturb: iOS keeps it to itself. Off, with Android's own rules for what would get through

    private NotificationManager.Policy policy = new NotificationManager.Policy(
            NotificationManager.Policy.PRIORITY_CATEGORY_ALARMS | NotificationManager.Policy.PRIORITY_CATEGORY_MEDIA
                    | NotificationManager.Policy.PRIORITY_CATEGORY_CALLS | NotificationManager.Policy.PRIORITY_CATEGORY_REPEAT_CALLERS,
            NotificationManager.Policy.PRIORITY_SENDERS_STARRED, NotificationManager.Policy.PRIORITY_SENDERS_STARRED);

    public synchronized NotificationManager.Policy getNotificationPolicy(String pkg) { return policy; }
    public synchronized NotificationManager.Policy getConsolidatedNotificationPolicy() { return policy; }
}
