package dev.andropkg.system;

import android.content.pm.ActivityInfo;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

/**
 * Which way up the display is, as WindowManagerService's DisplayRotation decides it: by what the
 * activity in front asks for and how the device is held. The host then turns the iOS screen the
 * same way (window_jni.cc: once the windows are drawn for it).
 */
final class DisplayRotation {
    private static int device;  // how the device is held (Surface.ROTATION_*), as iOS tells it
    private static Handler handler;
    private static final Runnable drawn = () -> WindowManagerImpl.nativeDisplayDrawn();

    private DisplayRotation() {}

    private static boolean landscape(int rotation) {
        return (rotation & 1) != 0 != (WindowManagerImpl.display.naturalWidth > WindowManagerImpl.display.naturalHeight);
    }

    /** The rotation for an activity's screenOrientation. */
    private static int rotationFor(int orientation, int now) {
        boolean wide = WindowManagerImpl.display.naturalWidth > WindowManagerImpl.display.naturalHeight;
        int upright = wide ? Surface.ROTATION_90 : Surface.ROTATION_0;
        int sideways = wide ? Surface.ROTATION_0 : Surface.ROTATION_90;
        switch (orientation) {
            case ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:  // (either side up, as iOS apps do it)
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
            case ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
                return landscape(device) ? device : landscape(now) ? now : sideways;
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
                return landscape(device) ? device : (sideways + 2) % 4;
            case ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
            case ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:  // (an iPhone is never upside down)
                return upright;
            case ActivityInfo.SCREEN_ORIENTATION_NOSENSOR:
                return Surface.ROTATION_0;
            case ActivityInfo.SCREEN_ORIENTATION_LOCKED:
                return now;
            default:
                return device == Surface.ROTATION_180 ? now : device;
        }
    }

    /** Turns the display if `orientation` needs it; true if its configuration is another one now. */
    static boolean apply(int orientation) {
        DisplayManagerImpl display = WindowManagerImpl.display;
        try {
            device = WindowManagerImpl.nativeDeviceRotation();
        } catch (UnsatisfiedLinkError e) {
            // (not before the first window)
        }
        int to = rotationFor(orientation, display.rotation);
        if (to == display.rotation) return false;
        Log.i("andropkg", "display turned: " + display.rotation * 90 + " -> " + to * 90);
        display.rotate(to);
        try {
            WindowManagerImpl.tellDisplay();
            if (handler == null) handler = new Handler(Looper.getMainLooper());
            handler.removeCallbacks(drawn);
            handler.postDelayed(drawn, 800);  // even if some window does not draw
        } catch (UnsatisfiedLinkError e) {
            // (before the first window, which comes up right at once)
        }
        announce = true;
        return true;
    }

    private static boolean announce;

    /** Tells the listeners: after the new configuration is on its way, which Display.getRotation() goes by. */
    static void announce() {
        if (!announce) return;
        announce = false;
        WindowManagerImpl.display.changed();
        WindowManagerImpl.rotationChanged(WindowManagerImpl.display.rotation);
    }
}
