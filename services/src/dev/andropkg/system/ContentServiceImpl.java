package dev.andropkg.system;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;

/**
 * android.content.IContentService: who watches which content:// URIs, told of changes
 * (ContentResolver.notifyChange, Cursor.setNotificationUri), as ContentService does it. There is
 * nothing to sync with.
 */
final class ContentServiceImpl {
    static final ContentServiceImpl INSTANCE = new ContentServiceImpl();

    private static final class Watch {
        Uri uri;
        boolean descendants;
        Object observer;  // IContentObserver
        IBinder binder;
    }

    private final List<Watch> watches = new ArrayList<>();
    private Handler handler;

    // registerContentObserver(Uri, boolean notifyForDescendants, IContentObserver, int userHandle, int targetSdk)
    public void registerContentObserver(Uri uri, boolean descendants, Object observer, int user, int targetSdk) {
        if (uri == null || observer == null) throw new IllegalArgumentException("You must pass a valid uri and observer");
        Watch w = new Watch();
        w.uri = uri;
        w.descendants = descendants;
        w.observer = observer;
        w.binder = ((IInterface) observer).asBinder();
        synchronized (this) {
            watches.add(w);
        }
    }

    public synchronized void unregisterContentObserver(Object observer) {
        IBinder b = ((IInterface) observer).asBinder();
        watches.removeIf(w -> w.binder == b);
    }

    /**
     * As ContentService's tree: a watch on the URI itself or one under it (the change is said of
     * everything below, unless NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS), or on one above it that asked
     * for descendants.
     */
    private static boolean concerns(Watch w, Uri changed, int flags) {
        if (!java.util.Objects.equals(w.uri.getAuthority(), changed.getAuthority())) return false;
        List<String> a = w.uri.getPathSegments(), b = changed.getPathSegments();
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) if (!a.get(i).equals(b.get(i))) return false;
        if (a.size() == b.size()) return true;
        return a.size() < b.size() ? w.descendants
                : (flags & ContentResolver.NOTIFY_SKIP_NOTIFY_FOR_DESCENDANTS) == 0;
    }

    // notifyChange(Uri[], IContentObserver, boolean observerWantsSelfNotifications, int flags,
    //     int userHandle, int targetSdk, String callingPackage)
    public void notifyChange(Uri[] uris, Object observer, boolean wantsSelf, int flags, int user, int targetSdk, String pkg) {
        IBinder self = observer == null ? null : ((IInterface) observer).asBinder();
        List<Watch> all;
        synchronized (this) {
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            all = new ArrayList<>(watches);
        }
        for (Watch w : all) {
            List<Uri> changed = new ArrayList<>();
            for (Uri u : uris) if (concerns(w, u, flags)) changed.add(u);
            boolean own = w.binder == self;
            if (changed.isEmpty() || own && !wantsSelf) continue;
            // (The observer's transport posts to its own handler; without one it runs right there: not in
            // the middle of what the caller is doing.)
            handler.post(() -> Hidden.call(w.observer, "onChangeEtc", own, changed.toArray(new Uri[0]), flags, user));
        }
    }

    /** One of the system's own. */
    void changed(Uri uri) { notifyChange(new Uri[] {uri}, null, false, 0, 0, 0, null); }

    public boolean getMasterSyncAutomatically() { return true; }
    public boolean getMasterSyncAutomaticallyAsUser(int user) { return true; }
}
