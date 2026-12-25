package dev.andropkg.system;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The iPhone itself (natives: runtime/media/device.mm): pasteboard, haptics, battery, screen,
 * Face ID, location. The services that Android's managers talk to are made of it. Without a host
 * (`present()` false) they answer like a device that has none of these.
 */
final class Device {
    private Device() {}

    private static volatile boolean bound;

    /** (The natives are bound with the first window: services are made before.) */
    static boolean present() {
        if (bound) return true;
        try {
            hasVibrator();
            return bound = true;
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    // The pasteboard: what it has (a set of these), and its contents.
    static final int CLIP_TEXT = 1, CLIP_HTML = 2, CLIP_URL = 4, CLIP_IMAGE = 8;
    static native int clipCount();
    static native int clipKinds();
    static native String clipText(boolean html);
    static native byte[] clipImage();
    static native int setClip(String text, String html, byte[] image, boolean sensitive);

    // Haptics: five floats an event (0 a tap or 1 a buzz, start s, length s, strength, sharpness).
    static native boolean hasVibrator();
    /** `device`: 0 the iPhone, else a game controller (InputManagerImpl's ids). */
    static native void vibrate(int device, float[] events, float loopFrom, float loopTo);
    static native void cancelVibration(int device);

    /** {battery level 0..100 or -1, charging, full, low power mode, thermal state 0..3} */
    static native int[] power();
    static native void keepScreenOn(boolean on);
    static native void proximity(boolean on);
    static native void brightness(float value);

    /** 0: ready, 1: no hardware, 2: nothing enrolled, 3: locked out. */
    static native int biometry(boolean credential);
    static final int AUTH_OK = 0, AUTH_CANCELLED = 1, AUTH_FALLBACK = 2, AUTH_LOCKED_OUT = 3, AUTH_FAILED = 5,
            AUTH_SYSTEM_CANCELLED = 6;
    static native void authenticate(int id, String reason, String fallback, String cancel, boolean credential);
    static native void cancelAuthentication();

    /** onLocation's nine numbers and the time in ms, or null. */
    static native double[] lastLocation();
    static native void startLocation(boolean precise, double distance);
    static native void stopLocation();
    static native void geocode(int id, double latitude, double longitude, String name, String locale);

    /** What the network has brought and taken: {bytes in, packets in, bytes out, packets out}, then of these the mobile network's. */
    static native long[] traffic(boolean sinceAppStarted);

    // ---- called by device.mm, on any thread

    static final CopyOnWriteArrayList<Runnable> onBattery = new CopyOnWriteArrayList<>(),
            onClip = new CopyOnWriteArrayList<>();

    private static void onAuthenticated(int id, int result) { BiometricImpl.INSTANCE.onResult(id, result); }

    /** latitude, longitude, altitude, accuracy, vertical accuracy, speed, its accuracy, course, its accuracy. */
    private static void onLocation(double[] v, long timeMs) { LocationManagerImpl.INSTANCE.onLocation(v, timeMs); }

    private static void onGeocoded(int id, String[] places, double[] points) {
        LocationManagerImpl.INSTANCE.onGeocoded(id, places, points);
    }

    private static void onBattery() { for (Runnable r : onBattery) r.run(); }

    private static void onClipChanged() { for (Runnable r : onClip) r.run(); }
}
