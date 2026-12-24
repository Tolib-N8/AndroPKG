package dev.andropkg.system;

import android.util.Log;

/**
 * Calls into the iOS host (runtime/media/host_bridge.mm registers the natives; the host
 * implements them in host-app main.mm and SystemApps.mm).
 */
final class HostBridge {
    private static final String TAG = "andropkg";

    private HostBridge() {}

    private static native void nativeOpenApp(String path);

    private static native boolean nativePickMedia(int requestId, boolean multiple, boolean imagesOnly);

    private static native boolean nativeCaptureMedia(int requestId, boolean video);

    private static native boolean nativeRequest(int requestId, String kind, String[] args);

    private static native boolean nativeCanOpen(String url);

    private static native String nativeOpenBookmark(String bookmark);

    /**
     * Opens another installed app (its APK, or a split install's directory): one ART per
     * process, so the host asks the user, then relaunches into it. False where the host can't.
     */
    static boolean openApp(String path) {
        try {
            nativeOpenApp(path);
            return true;
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "cannot open " + path + " from here (no host bridge)");
            return false;
        }
    }

    /** Shows the host photo picker; false where the host has none (the Mac's dalvikvm). */
    static boolean pickMedia(int requestId, boolean multiple, boolean imagesOnly) {
        try {
            return nativePickMedia(requestId, multiple, imagesOnly);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Shows the host's camera screen, which answers as the picker does. */
    static boolean captureMedia(int requestId, boolean video) {
        try {
            return nativeCaptureMedia(requestId, video);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Shows one of iOS's screens (SystemIntents.Request), which answers as the picker does. */
    static boolean request(int requestId, String kind, String[] args) {
        try {
            return nativeRequest(requestId, kind, args);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Whether an iOS app opens links like this one. */
    static boolean canOpen(String url) {
        try {
            return nativeCanOpen(url);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** Gets access to the file of a security-scoped bookmark again: its path now, or null. */
    static String openBookmark(String bookmark) {
        try {
            return nativeOpenBookmark(bookmark);
        } catch (UnsatisfiedLinkError e) {
            return null;
        }
    }

    private static native void nativeShortcuts(String items, String app);

    /** The icon's quick actions: a JSON array of {"id", "title"}. */
    static void shortcuts(String items, String app) {
        try {
            nativeShortcuts(items, app);
        } catch (UnsatisfiedLinkError e) {
            // (no host)
        }
    }

    private static native void nativeKeepRunning(boolean on);

    private static final java.util.Set<String> busy = new java.util.HashSet<>();

    /** While someone has something to finish, the app runs on for a while in the background (iOS: about 30 s). */
    static void keepRunning(String who, boolean on) {
        synchronized (busy) {
            boolean was = !busy.isEmpty();
            if (on) busy.add(who);
            else busy.remove(who);
            if (was == !busy.isEmpty()) return;
            try {
                nativeKeepRunning(on);
            } catch (UnsatisfiedLinkError e) {
                // (no host)
            }
        }
    }

    private static native void nativeSystemBars(boolean status, boolean navigation, boolean darkIcons);

    private static int bars = -1;

    /** The status bar (with dark or light icons) and the home indicator show or hide with Android's bars. */
    static void systemBars(boolean status, boolean navigation, boolean darkIcons) {
        int now = (status ? 1 : 0) | (navigation ? 2 : 0) | (darkIcons ? 4 : 0);
        if (now == bars) return;
        try {
            nativeSystemBars(status, navigation, darkIcons);
            bars = now;
            Log.i(TAG, "system bars: status " + (status ? darkIcons ? "dark" : "light" : "hidden")
                    + ", navigation " + (navigation ? "shown" : "hidden"));
        } catch (UnsatisfiedLinkError e) {
            // (before the first window: told again then)
        }
    }

    private static android.os.Handler main;

    /** The host's browser asks about a link of a sign-in page (SystemIntents). */
    static String signInGoesTo(String url) {
        try {
            return SystemIntents.signInGoesTo(url);
        } catch (RuntimeException e) {
            Log.w(TAG, "signInGoesTo", e);
            return null;
        }
    }

    /** The host calls this when the picker (or another of its screens) finishes (null/empty = cancelled). */
    static void onMediaPicked(int requestId, String[] paths) {
        if (main == null) main = new android.os.Handler(android.os.Looper.getMainLooper());
        main.post(() -> {
            try {
                PhotoPicker.deliver(requestId, paths);
            } catch (Throwable t) {
                Log.w(TAG, "onMediaPicked", t);
            }
        });
    }
}
