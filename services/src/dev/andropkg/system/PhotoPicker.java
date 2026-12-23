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

    /** Whether the intent asks the camera app for a photo or a video. */
    static boolean isCaptureIntent(Intent intent) {
        String a = intent.getAction();
        return "android.media.action.IMAGE_CAPTURE".equals(a) || "android.media.action.IMAGE_CAPTURE_SECURE".equals(a)
                || isVideoCapture(intent);
    }

    static boolean isVideoCapture(Intent intent) {
        return "android.media.action.VIDEO_CAPTURE".equals(intent.getAction());
    }

    /**
     * A chooser around one of these intents (Intent.createChooser): there is nothing to choose
     * between, so the intent itself. Otherwise the intent unchanged.
     */
    static Intent unwrapChooser(Intent intent) {
        if (!Intent.ACTION_CHOOSER.equals(intent.getAction())) return intent;
        Object target = intent.getParcelableExtra(Intent.EXTRA_INTENT);
        if (!(target instanceof Intent)) return intent;
        Intent t = (Intent) target;
        return isPickIntent(t) || isCaptureIntent(t) ? t : intent;
    }

    /**
     * The system app that would handle the intent on Android, for apps that look first
     * (Intent.resolveActivity); null for other intents.
     */
    static android.content.pm.ActivityInfo systemApp(Intent intent) {
        boolean capture = isCaptureIntent(intent);
        if (!capture && !isPickIntent(intent)) return null;
        // (An app may name the activity it found before; not one of another package.)
        String pkg = capture ? "com.android.camera2" : "com.android.providers.media.module";
        String named = intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
        if (named != null && !named.equals(pkg)) return null;
        android.content.pm.ActivityInfo ai = new android.content.pm.ActivityInfo();
        ai.packageName = pkg;
        ai.name = capture ? "com.android.camera.CaptureActivity" : "com.android.providers.media.photopicker.PhotoPickerActivity";
        ai.nonLocalizedLabel = capture ? "Camera" : "Photos";
        ai.exported = true;
        ai.applicationInfo = new android.content.pm.ApplicationInfo();
        ai.applicationInfo.packageName = pkg;
        ai.applicationInfo.processName = ai.processName = pkg;
        ai.applicationInfo.nonLocalizedLabel = ai.nonLocalizedLabel;
        ai.applicationInfo.flags = android.content.pm.ApplicationInfo.FLAG_SYSTEM;
        return ai;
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
