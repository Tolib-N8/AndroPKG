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
}
