package dev.andropkg.system;

import android.graphics.Insets;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.IInterface;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.List;

/**
 * android.hardware.display.IDisplayManager: one built-in display, the iOS screen the app runs
 * on. Its geometry comes from system properties the host sets (andropkg.display.*), for the way
 * the device is normally held; DisplayRotation turns it.
 */
final class DisplayManagerImpl {
    final int naturalWidth = intProp("andropkg.display.width", 1080);
    final int naturalHeight = intProp("andropkg.display.height", 2400);
    final int dpi = intProp("andropkg.display.dpi", 420);
    // System bars: the host's safe area (iOS status bar / Dynamic Island, home indicator), in
    // pixels. Default (macOS dev loop): a 24 dp status bar, no navigation bar. Held sideways, an
    // iPhone has no status bar and a lower home indicator.
    private final int portraitTop = intProp("andropkg.display.insetTop", dpi * 24 / 160);
    private final int portraitBottom = intProp("andropkg.display.insetBottom", 0);
    private final int landscapeTop = intProp("andropkg.display.landscapeInsetTop", portraitTop);
    private final int landscapeBottom = intProp("andropkg.display.landscapeInsetBottom", portraitBottom);
    /** How far the Dynamic Island (or notch) and its surroundings reach into the screen; 0: none. */
    private final int cutoutDepth = intProp("andropkg.display.cutout", 0);

    // As the display is turned now (main thread; read anywhere).
    volatile int rotation;  // Surface.ROTATION_*
    volatile int sequence = 1;  // counts the turns (Configuration.seq)
    volatile int width = naturalWidth, height = naturalHeight;
    volatile int insetTop = portraitTop, insetBottom = portraitBottom;
    volatile DisplayCutout cutout = cutout();

    // Pictures a second: what the front window wants (0: as many as there are), and what there are.
    private float wanted;
    private volatile float refreshRate = HostSettings.hz();
    private float told = 60;  // to the screen's clock (vsync.h), once there is one
    private boolean clock;

    private final List<Object> callbacks = new ArrayList<>();  // IDisplayManagerCallback

    void rotate(int to) {
        boolean sideways = (to & 1) != 0;
        rotation = to;
        sequence++;
        width = sideways ? naturalHeight : naturalWidth;
        height = sideways ? naturalWidth : naturalHeight;
        insetTop = width > height ? landscapeTop : portraitTop;
        insetBottom = width > height ? landscapeBottom : portraitBottom;
        cutout = cutout();
    }

    // ---- the refresh rate: 120 Hz with ProMotion, but 60 in low power mode, or if the app wants that

    private static final int MODE_60 = 1, MODE_MOST = 2;

    private static Display.Mode[] modes(int width, int height) {
        float most = HostSettings.mostHz();
        if (most <= 60) return new Display.Mode[] {mode(MODE_60, width, height, most)};
        return new Display.Mode[] {mode(MODE_60, width, height, 60, most), mode(MODE_MOST, width, height, most, 60)};
    }
    private static Display.Mode mode(int id, int width, int height, float hz, float... others) {
        return (Display.Mode) Hidden.newInstance(Display.Mode.class, id, width, height, hz, others, new int[0]);
    }

    /** The visible windows, the top one last: LayoutParams.preferredDisplayModeId and preferredRefreshRate. */
    void windows(Iterable<WindowManager.LayoutParams> visible) {
        float want = 0;
        for (WindowManager.LayoutParams a : visible) {
            if (a.preferredDisplayModeId == MODE_60) want = 60;
            else if (a.preferredDisplayModeId == MODE_MOST) want = HostSettings.mostHz();
            else if (a.preferredRefreshRate > 0) want = a.preferredRefreshRate;
        }
        wanted = want;
        updateRate();
    }

    void updateRate() {
        float hz = wanted > 0 && wanted < 61 ? Math.min(60, HostSettings.hz()) : HostSettings.hz();
        if (clock && hz != told) WindowManagerImpl.nativeSetFrameRate(told = hz);
        if (hz == refreshRate) return;
        refreshRate = hz;
        changed();
    }

    /** The first window has a surface: WindowManagerImpl has its natives. */
    void hasSurface() {
        if (clock) return;
        clock = true;
        updateRate();
    }

    /** What an app window can use: the display without the navigation bar and the cutout. */
    Rect appBounds() {
        Rect r = new Rect(0, 0, width, height - insetBottom);
        DisplayCutout c = cutout;
        if (c != null) {
            r.left = Math.max(r.left, c.getSafeInsetLeft());
            r.top = Math.max(r.top, c.getSafeInsetTop());
            r.right = Math.min(r.right, width - c.getSafeInsetRight());
            r.bottom = Math.min(r.bottom, height - c.getSafeInsetBottom());
        }
        return r;
    }

    private DisplayCutout cutout() {
        if (cutoutDepth <= 0) return null;
        int half = dpi * 63 / 160;  // (the island is 126 points long)
        Rect across = new Rect(width / 2 - half, 0, width / 2 + half, cutoutDepth);
        Rect along = new Rect(0, height / 2 - half, cutoutDepth, height / 2 + half);
        switch (rotation) {
            case 1: return new DisplayCutout(Insets.of(cutoutDepth, 0, 0, 0), along, null, null, null);
            case 2:
                across.offset(0, height - cutoutDepth);
                return new DisplayCutout(Insets.of(0, 0, 0, cutoutDepth), null, null, null, across);
            case 3:
                along.offset(width - cutoutDepth, 0);
                return new DisplayCutout(Insets.of(0, 0, cutoutDepth, 0), null, null, along, null);
            default: return new DisplayCutout(Insets.of(0, cutoutDepth, 0, 0), null, across, null, null);
        }
    }

    public synchronized void registerCallback(Object callback) { registerCallbackWithEventMask(callback, 0); }
    public synchronized void registerCallbackWithEventMask(Object callback, long mask) {
        for (Object c : callbacks) if (((IInterface) c).asBinder() == ((IInterface) callback).asBinder()) return;
        callbacks.add(callback);
    }

    /** Tells DisplayManager's listeners, and has the app's Display objects look again. */
    void changed() {
        List<Object> to;
        synchronized (this) {
            to = new ArrayList<>(callbacks);
        }
        for (Object c : to) {
            try {
                Hidden.call(c, "onDisplayEvent", Display.DEFAULT_DISPLAY, 2 /* EVENT_DISPLAY_CHANGED */);
            } catch (RuntimeException e) {
                Log.w("andropkg", "display listener", e);
            }
        }
    }

    private static int intProp(String key, int def) {
        try {
            return Integer.parseInt(System.getProperty(key, String.valueOf(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // No Wi-Fi displays (Miracast): the status a device without the feature reports (MediaRouter
    // reads it when it's created).
    public Object getWifiDisplayStatus() {
        return Hidden.newInstance(Hidden.cls("android.hardware.display.WifiDisplayStatus"));
    }

    /** The display's outline: all of it (Display.getShape; what the corners cut off is not told). */
    Object shape() {
        return Hidden.call(Hidden.callStatic(Hidden.cls("android.view.DisplayShape"), "createDefaultDisplayShape",
                naturalWidth, naturalHeight, false), "setRotation", rotation);
    }

    public Object getHdrConversionMode() { return getHdrConversionModeSetting(); }
    public Object getHdrConversionModeSetting() {
        return Hidden.newInstance(Hidden.cls("android.hardware.display.HdrConversionMode"), 0 /* HDR_CONVERSION_UNSUPPORTED */);
    }

    /** What the screen's composer can do by itself: nothing to count on. */
    public Object getOverlaySupport() { return Hidden.newInstance(Hidden.cls("android.hardware.OverlayProperties"), 0L); }

    public Object getDisplayInfo(int displayId) {
        if (displayId != Display.DEFAULT_DISPLAY) return null;
        Object info = Hidden.newInstance(Hidden.cls("android.view.DisplayInfo"));
        final float hz = refreshRate;
        Display.Mode[] modes = modes(naturalWidth, naturalHeight);
        set(info, "layerStack", 0);
        set(info, "type", 1 /* Display.TYPE_INTERNAL */);
        set(info, "displayId", Display.DEFAULT_DISPLAY);
        set(info, "name", "Built-in Screen");
        set(info, "uniqueId", "local:0");
        Rect app = appBounds();
        set(info, "appWidth", app.width());
        set(info, "appHeight", app.height());
        set(info, "smallestNominalAppWidth", Math.min(width, height));
        set(info, "smallestNominalAppHeight", Math.min(width, height));
        set(info, "largestNominalAppWidth", Math.max(width, height));
        set(info, "largestNominalAppHeight", Math.max(width, height));
        set(info, "logicalWidth", width);
        set(info, "logicalHeight", height);
        set(info, "rotation", rotation);
        set(info, "displayCutout", cutout);
        set(info, "displayShape", shape());
        set(info, "modeId", hz > 60 ? MODE_MOST : MODE_60);
        set(info, "defaultModeId", modes[modes.length - 1].getModeId());
        set(info, "renderFrameRate", hz);
        set(info, "supportedModes", modes);
        set(info, "colorMode", 0);
        set(info, "supportedColorModes", new int[] {0});
        set(info, "userDisabledHdrTypes", new int[0]);
        // (No HDR types: what the app draws is shown as SDR. Nits as on most phones.)
        set(info, "hdrCapabilities", Hidden.newInstance(Display.HdrCapabilities.class, new int[0], 500f, 500f, 0f));
        set(info, "logicalDensityDpi", dpi);
        set(info, "physicalXDpi", (float) dpi);
        set(info, "physicalYDpi", (float) dpi);
        set(info, "presentationDeadlineNanos", (long) (1_000_000_000 / hz));
        set(info, "state", Display.STATE_ON);
        set(info, "committedState", Display.STATE_ON);
        set(info, "ownerPackageName", "");
        set(info, "brightnessMinimum", 0f);
        set(info, "brightnessMaximum", 1f);
        set(info, "brightnessDefault", 0.5f);
        set(info, "hdrSdrRatio", 1f);
        set(info, "flags", 1 /* FLAG_SUPPORTS_PROTECTED_BUFFERS */ | 2 /* FLAG_SECURE */);
        return info;
    }

    public int[] getDisplayIds(boolean includeDisabled) { return new int[] {Display.DEFAULT_DISPLAY}; }
    public Point getStableDisplaySize() { return new Point(naturalWidth, naturalHeight); }
    public boolean isUidPresentOnDisplay(int uid, int displayId) { return true; }

    private static void set(Object target, String field, Object value) {
        try {
            Hidden.setField(target, field, value);
        } catch (IllegalStateException e) {
            // Field not in this release.
        }
    }
}
