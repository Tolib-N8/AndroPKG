package dev.andropkg.system;

import android.content.Intent;

/**
 * Picking an image or video from the gallery, or taking one: an app's ACTION_GET_CONTENT /
 * ACTION_PICK / ACTION_PICK_IMAGES intent is shown as the iOS photo picker (host-app), and the
 * chosen files come back as content:// URIs (MediaStoreProvider); ACTION_IMAGE_CAPTURE and
 * ACTION_VIDEO_CAPTURE are shown as the iOS camera. The flow lives in ActivityStack, which
 * owns the activity that waits for the result; this class classifies the intent and holds the
 * callbacks a pick is in flight for.
 */
final class PhotoPicker {
    interface Callback { void onResult(String[] paths); }  // null or empty: cancelled

    private static final java.util.Map<Integer, Callback> pending = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger(1);

    private PhotoPicker() {}

    static int register(Callback cb) {
        int id = seq.getAndIncrement();
        pending.put(id, cb);
        return id;
    }

    static void deliver(int id, String[] paths) {
        Callback cb = pending.remove(id);
        if (cb != null) cb.onResult(paths);
    }

    static final String ACTION_PICK_IMAGES = "android.provider.action.PICK_IMAGES";

    /** Whether the intent asks to choose an image or video from the gallery (any file: Files, SystemIntents). */
    static boolean isPickIntent(Intent intent) {
        String a = intent.getAction();
        if (a == null) return false;
        if (a.equals(ACTION_PICK_IMAGES)) return true;  // ActivityResultContracts.PickVisualMedia
        if (a.equals(Intent.ACTION_PICK) && intent.getData() != null) {  // on a media uri
            String d = intent.getData().toString();
            return d.contains("images") || d.contains("video");
        }
        if (!a.equals(Intent.ACTION_GET_CONTENT) && !a.equals(Intent.ACTION_OPEN_DOCUMENT) && !a.equals(Intent.ACTION_PICK)) {
            return false;
        }
        java.util.List<String> types = SystemIntents.mimeTypes(intent);
        for (String t : types) {
            if (!t.startsWith("image/") && !t.startsWith("video/")) return false;
        }
        return !types.isEmpty();
    }

    /** Whether the intent asks the camera app for a photo or a video. */
    static boolean isCaptureIntent(Intent intent) {
        String a = intent.getAction();
        return "android.media.action.IMAGE_CAPTURE".equals(a) || "android.media.action.IMAGE_CAPTURE_SECURE".equals(a)
                || isVideoCapture(intent);
    }

    static boolean isVideoCapture(Intent intent) {
        return "android.media.action.VIDEO_CAPTURE".equals(intent.getAction());
    }

    /** The app that has these on Android, as SystemIntents describes one; null for other intents. */
    static String[] appFor(Intent intent) {
        String[] app = isCaptureIntent(intent)
                ? new String[] {"com.android.camera2", "com.android.camera.CaptureActivity", "Camera"}
                : isPickIntent(intent) ? new String[] {"com.android.providers.media.module",
                        "com.android.providers.media.photopicker.PhotoPickerActivity", "Photos"} : null;
        // (An app may name the activity it found before; not one of another package.)
        String named = intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
        return app != null && (named == null || named.equals(app[0])) ? app : null;
    }

    static boolean imagesOnly(Intent intent) {
        java.util.List<String> types = SystemIntents.mimeTypes(intent);
        for (String t : types) {
            if (!t.startsWith("image/")) return false;
        }
        return !types.isEmpty();  // (PICK_IMAGES without a type: videos too)
    }

    static boolean allowsMultiple(Intent intent) {
        return intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                || intent.hasExtra("android.provider.extra.PICK_IMAGES_MAX");
    }
}
