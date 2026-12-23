package dev.andropkg.system;

import android.util.Log;

/**
 * Calls into the iOS host (runtime/media/notifications.mm registers the natives; the host
 * implements them in host-app main.mm).
 */
final class HostBridge {
    private static final String TAG = "andropkg";

    private HostBridge() {}

    private static native void nativeOpenApp(String path);

    private static native boolean nativePickMedia(int requestId, boolean multiple, boolean imagesOnly);

    private static native boolean nativeCaptureMedia(int requestId, boolean video);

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

    private static android.os.Handler main;

    /** The host calls this when the picker (or camera) finishes (paths null/empty = cancelled). On the main thread. */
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
