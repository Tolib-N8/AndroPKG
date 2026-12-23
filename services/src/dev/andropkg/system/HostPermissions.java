package dev.andropkg.system;

import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;

/**
 * Android's runtime permissions. Every one is granted, but the camera, the microphone and the location
 * are iOS's to give (natives: host_permissions.mm): apps ask for them as they do on Android, and iOS asks the
 * user, once; later answers are the same.
 */
final class HostPermissions {
    static final String CAMERA = "android.permission.CAMERA", MICROPHONE = "android.permission.RECORD_AUDIO",
            LOCATION = "android.permission.ACCESS_COARSE_LOCATION", PRECISE_LOCATION = "android.permission.ACCESS_FINE_LOCATION";
    private static final String[] KINDS = {CAMERA, MICROPHONE, LOCATION, PRECISE_LOCATION};  // andropkg_permissions::Kind

    private static final List<List<Runnable>> waiting = new ArrayList<>();
    static {
        for (String ignored : KINDS) waiting.add(new ArrayList<>());
    }

    private static int kindOf(String name) {
        for (int i = 0; i < KINDS.length; i++) if (KINDS[i].equals(name)) return i;
        if ("android.permission.ACCESS_BACKGROUND_LOCATION".equals(name)) return 2;
        return -1;
    }

    /** PackageManager.PERMISSION_GRANTED (0) or DENIED (-1). */
    static int check(String name) {
        int kind = kindOf(name);
        // (Before Android 6, permissions came with the installation; such an app never asks, and
        // iOS does when it opens the camera or the microphone.)
        if (kind < 0 || AndroPkgSystem.appInfo.targetSdkVersion < 23) return 0;
        try {
            return nativeAllowed(kind) ? 0 : -1;
        } catch (UnsatisfiedLinkError e) {
            return 0;  // no host
        }
    }

    /** Has iOS ask the user for those of `names` it has not yet; `done` runs on the main thread, or at once. */
    static void request(String[] names, Runnable done) {
        request(names == null ? new String[0] : names, 0, done);
    }

    private static void request(String[] names, int from, Runnable done) {
        int i = from;
        while (i < names.length && kindOf(names[i]) < 0) i++;
        if (i == names.length) {
            done.run();
            return;
        }
        int next = i + 1, kind = kindOf(names[i]);
        synchronized (waiting) {
            waiting.get(kind).add(() -> request(names, next, done));  // one question after the other
        }
        try {
            nativeRequest(kind);
        } catch (UnsatisfiedLinkError e) {
            onAnswer(kind);
        }
    }

    // Called by host_permissions.mm, on any thread.
    private static void onAnswer(int kind) {
        Runnable[] waiters;
        synchronized (waiting) {
            waiters = waiting.get(kind).toArray(new Runnable[0]);
            waiting.get(kind).clear();
        }
        Handler main = new Handler(Looper.getMainLooper());
        for (Runnable w : waiters) main.post(w);
    }

    private static native boolean nativeAllowed(int kind);
    private static native void nativeRequest(int kind);
}
