package dev.andropkg.system;

import android.content.Intent;

/**
 * Picking an image or video from the gallery: an app's ACTION_GET_CONTENT / ACTION_PICK /
 * ACTION_PICK_IMAGES intent is shown as the iOS photo picker (host-app), and the chosen files
 * come back as content:// URIs (MediaStoreProvider). The flow lives in ActivityStack, which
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

    /** Whether the intent asks to choose an image or video from the gallery. */
    static boolean isPickIntent(Intent intent) {
        String a = intent.getAction();
        if (a == null) return false;
        if (a.equals(ACTION_PICK_IMAGES)) return true;  // ActivityResultContracts.PickVisualMedia
        if (a.equals(Intent.ACTION_GET_CONTENT) || a.equals(Intent.ACTION_PICK)) {
            String t = intent.getType();
            if (t != null && (t.startsWith("image/") || t.startsWith("video/") || t.equals("*/*"))) return true;
            String d = intent.getData() != null ? intent.getData().toString() : null;  // ACTION_PICK on a media uri
            return d != null && (d.contains("images") || d.contains("video"));
        }
        return false;
    }

    static boolean imagesOnly(Intent intent) {
        String t = intent.getType();
        if (ACTION_PICK_IMAGES.equals(intent.getAction())) return t == null || t.startsWith("image/");
        return t != null && t.startsWith("image/");
    }

    static boolean allowsMultiple(Intent intent) {
        return intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                || intent.hasExtra("android.provider.extra.PICK_IMAGES_MAX");
    }
}
