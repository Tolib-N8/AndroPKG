package dev.andropkg.system;

import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;

/**
 * One open camera of the host (runtime/media/camera.mm registers the natives): frames as the
 * sensor sees them, and photos. CameraDeviceUserImpl speaks Camera2 on top of it, LegacyCamera
 * the old android.hardware.Camera.
 */
final class CameraHal {
    private static final String TAG = "andropkg-camera";

    /** What the host says about a camera. */
    static final class Info {
        boolean front, flash, autofocus;
        int orientation;  // clockwise degrees that turn the sensor's picture upright in portrait
        float maxZoom, focalLength, aperture;
        int photoWidth, photoHeight;  // the largest photo; also the active array Camera2 sees
    }

    interface Client {
        /** On the camera's frame thread; the frame may be posted to surfaces (post) until it returns. */
        void onFrame(long timestampNs, boolean focusing, long exposureNs, int iso);

        /** A photo for a surface is there. */
        void onPicture(int id, boolean ok);

        /** A photo taken without a surface; null if it failed. */
        default void onJpeg(int id, byte[] jpeg) {}

        void onError(boolean notAllowed);
    }

    static final int FLASH_OFF = 0, FLASH_ON = 1, FLASH_AUTO = 2;

    private static Info[] infos;

    /** The host's cameras; none where there is no host (natives not registered). */
    static synchronized Info[] list() {
        if (infos != null) return infos;
        int[] v;
        try {
            v = nativeList();
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "no camera here (no host)");
            return new Info[0];  // (not remembered: natives may be registered later)
        }
        final int fields = 9;
        Info[] list = new Info[v.length / fields];
        for (int i = 0; i < list.length; i++) {
            Info c = list[i] = new Info();
            int o = i * fields;
            c.front = v[o] != 0;
            c.orientation = v[o + 1];
            c.flash = v[o + 2] != 0;
            c.autofocus = v[o + 3] != 0;
            c.maxZoom = v[o + 4] / 100f;
            c.focalLength = v[o + 5] / 1000f;
            c.aperture = v[o + 6] / 100f;
            c.photoWidth = v[o + 7];
            c.photoHeight = v[o + 8];
        }
        return infos = list;
    }

    static final String PERMISSION = "android.permission.CAMERA";
    private static final java.util.List<Runnable> permissionWaiters = new java.util.ArrayList<>();

    /**
     * PackageManager.PERMISSION_GRANTED (0) or DENIED (-1). Every permission is granted, but the
     * camera's is iOS's to give: apps ask for it (requestPermission) as they do on Android.
     */
    static int checkPermission(String name) {
        // (Before Android 6, permissions came with the installation; such an app never asks, and
        // iOS does when it opens the camera.)
        if (!PERMISSION.equals(name) || AndroPkgSystem.appInfo.targetSdkVersion < 23) return 0;
        try {
            return nativePermission() ? 0 : -1;
        } catch (UnsatisfiedLinkError e) {
            return 0;
        }
    }

    /** Has iOS ask the user if it has not yet; `done` runs on the main thread. */
    static void requestPermission(Runnable done) {
        synchronized (permissionWaiters) {
            permissionWaiters.add(done);
        }
        try {
            nativeRequestPermission();
        } catch (UnsatisfiedLinkError e) {
            onPermission();
        }
    }

    // Called by camera.mm, on any thread.
    private static void onPermission() {
        Runnable[] waiters;
        synchronized (permissionWaiters) {
            waiters = permissionWaiters.toArray(new Runnable[0]);
            permissionWaiters.clear();
        }
        Handler main = new Handler(android.os.Looper.getMainLooper());
        for (Runnable w : waiters) main.post(w);
    }

    private static Handler callbacks;

    /**
     * Where the camera service calls the app's camera2 objects from. On Android those calls come
     * from another process and never hold up the caller, which may hold locks they take.
     */
    static synchronized Handler callbackHandler() {
        if (callbacks == null) {
            HandlerThread t = new HandlerThread("CameraCallbacks");
            t.start();
            callbacks = new Handler(t.getLooper());
        }
        return callbacks;
    }

    private final Client client;
    private final long handle;

    CameraHal(int index, Client client) {
        this.client = client;
        handle = nativeOpen(index, this);
        if (handle == 0) throw new IllegalArgumentException("no camera " + index);
    }

    void close() { nativeClose(handle); }

    /** Starts frames that cover width x height with its aspect ratio (again: with a new size). */
    void start(int width, int height) { nativeStart(handle, width, height); }

    void stop() { nativeStop(handle); }

    void setControls(float zoom, float exposureBias, boolean torch, boolean exposureLock) {
        nativeControls(handle, zoom, exposureBias, torch, exposureLock);
    }

    /** Focuses (and exposes) at a point, 0..1 in the sensor's picture: once, or from now on. */
    void focus(float x, float y, boolean continuous) { nativeFocus(handle, x, y, continuous); }

    /**
     * In onFrame: the frame goes to `surface` as a stream of width x height, turned `rotation`
     * degrees clockwise and then mirrored.
     */
    void post(Surface surface, int width, int height, int rotation, boolean mirror, long timestampNs) {
        nativePost(handle, surface, width, height, rotation, mirror, timestampNs);
    }

    /** In onFrame: the frame as the sensor sees it, as NV21 or YV12. False if `to` is too small. */
    boolean copy(byte[] to, int width, int height, boolean yv12) {
        return nativeCopy(handle, to, width, height, yv12);
    }

    /**
     * A JPEG for `surface`; onPicture(id) follows once it is there. Without a surface, onJpeg(id)
     * has it. False if it cannot be taken.
     */
    boolean takePicture(int id, Surface surface, int width, int height, int quality, int orientation, int flash,
            long timestampNs) {
        return nativeTakePicture(handle, id, surface, width, height, quality, orientation, flash, timestampNs);
    }

    static boolean setTorch(int index, boolean on) { return nativeTorch(index, on); }

    // Called by camera.mm.
    private void onFrame(long timestampNs, boolean focusing, long exposureNs, int iso) {
        client.onFrame(timestampNs, focusing, exposureNs, iso);
    }

    private void onPicture(int id, boolean ok) { client.onPicture(id, ok); }

    private void onJpeg(int id, byte[] jpeg) { client.onJpeg(id, jpeg); }

    private void onError(boolean notAllowed) { client.onError(notAllowed); }

    private static native int[] nativeList();
    private static native boolean nativePermission();
    private static native void nativeRequestPermission();
    private static native long nativeOpen(int index, CameraHal callback);
    private static native void nativeClose(long handle);
    private static native void nativeStart(long handle, int width, int height);
    private static native void nativeStop(long handle);
    private static native void nativeControls(long handle, float zoom, float ev, boolean torch, boolean aeLock);
    private static native void nativeFocus(long handle, float x, float y, boolean continuous);
    private static native void nativePost(long handle, Surface surface, int width, int height, int rotation,
            boolean mirror, long timestampNs);
    private static native boolean nativeCopy(long handle, byte[] to, int width, int height, boolean yv12);
    private static native boolean nativeTakePicture(long handle, int id, Surface surface, int width, int height,
            int quality, int orientation, int flash, long timestampNs);
    private static native boolean nativeTorch(int index, boolean on);
}
