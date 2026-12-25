package dev.andropkg.system;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

/**
 * The host app's own lifecycle, as the app's task sees it: iOS moving the app to the
 * background is the task going behind another (top activity paused and stopped); coming
 * back resumes it. Called by native code on the app's main thread.
 */
final class HostApp {
    private static boolean visible = true;

    private HostApp() {}

    /** The user has changed something on the phone. */
    static void phoneChanged(String settings) { HostSettings.changed(settings); }

    /** The keyboard covers another part of the display. */
    static void keyboardCovers(int height) { HostIme.covers(height); }

    /** A game controller has come or gone. */
    static void inputDevice(String description) { InputManagerImpl.INSTANCE.changed(description); }

    /** No view wanted this key: the one it stands in for (window_jni.cc). */
    static long fallbackKey(int device, int keyCode, int meta) { return InputManagerImpl.fallback(device, keyCode, meta); }

    /** The device is held another way (WindowManagerImpl.nativeDeviceRotation). */
    static void deviceTurned() { AndroPkgSystem.stack.updateOrientation(); }

    /**
     * The link another iOS app has opened (a scheme from the APK's intent filters:
     * scripts/convert-ipa.sh), for the activity that takes it; null if there is none.
     */
    static Intent takeLink() {
        boolean shortcut = isShortcut();
        String url = Os.getenv("ANDROPKG_LINK");
        if (url == null) return null;
        try {
            Os.unsetenv("ANDROPKG_LINK");
        } catch (ErrnoException e) {
            throw new IllegalStateException(e);
        }
        if (shortcut) return shortcut(Shortcuts.intents(url));
        Uri uri = Uri.parse(url).normalizeScheme();
        Intent intent = new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                .addCategory(Intent.CATEGORY_DEFAULT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityInfo info = ActivityStack.resolve(intent);
        Log.i("andropkg", "link " + uri.getScheme() + ": " + (info == null ? "nothing opens it" : info.name));
        if (info == null || !info.exported) return null;
        intent.removeCategory(Intent.CATEGORY_DEFAULT);
        return intent.setClassName(info.packageName, info.name);
    }

    /** The link is one of the app's shortcuts: a quick action of the icon. */
    static boolean isShortcut() {
        String url = Os.getenv("ANDROPKG_LINK");
        return url != null && url.startsWith(Shortcuts.LINK + ":");
    }

    private static Intent shortcut(Intent[] intents) {
        if (intents.length == 0) return null;
        ActivityInfo info = ActivityStack.resolve(intents[0]);
        if (info == null) return null;
        for (int i = 1; i < intents.length; i++) {
            Intent above = intents[i];
            new Handler(Looper.getMainLooper()).post(() -> AndroPkgSystem.startActivity(above, null, null, null, -1));
        }
        return intents[0].setClassName(info.packageName, info.name);
    }

    static void openLink() {
        Intent link = takeLink();
        if (link != null) AndroPkgSystem.startActivity(link, null, null, null, -1);
    }

    /** iOS needs memory (window_jni.cc). */
    static void lowMemory() { AppProcess.lowMemory(); }

    static void setVisible(boolean v) {
        if (v == visible) return;
        visible = v;
        Log.i("andropkg", v ? "host: foreground" : "host: background");
        PowerImpl.INSTANCE.hostVisible(v);
        AlarmManagerImpl.INSTANCE.hostVisible(v);
        HostSettings.ticking(v);
        if (v) {
            AlarmManagerImpl.INSTANCE.arm();
            DownloadsProvider.resume();
            AndroPkgSystem.clipboard.changed();
            AppProcess.shown();
            AndroPkgSystem.stack.foreground();
        } else {
            AndroPkgSystem.stack.background();
            AppProcess.hidden();
        }
    }
}
