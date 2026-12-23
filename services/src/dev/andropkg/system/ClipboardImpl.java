package dev.andropkg.system;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * android.content.IClipboard on iOS's pasteboard. A clip the app copied comes back to it as it was
 * (links to content, intents); other apps get its text, HTML and picture. What another app copied
 * is read only when this one pastes: iOS asks the user then.
 */
final class ClipboardImpl {
    private static final String TAG = "andropkg";

    private final Map<IBinder, Object> listeners = new LinkedHashMap<>();
    private ClipData own;       // the last clip of this app,
    private int ownCount = -1;  // current while the pasteboard's count is this
    private int toldCount = -1;

    ClipboardImpl() {
        Device.onClip.add(this::changed);
    }

    private static int count() { return Device.present() ? Device.clipCount() : 0; }

    private synchronized ClipData own() {
        return own != null && (!Device.present() || Device.clipCount() == ownCount) ? own : null;
    }

    public void setPrimaryClip(ClipData clip, String pkg, String tag, int userId, int deviceId) {
        synchronized (this) {
            own = clip;
        }
        copyOut(clip);
        changed();
    }
    public void setPrimaryClipAsPackage(ClipData clip, String pkg, String tag, int userId, int deviceId, String source) {
        setPrimaryClip(clip, pkg, tag, userId, deviceId);
    }
    public void clearPrimaryClip(String pkg, String tag, int userId, int deviceId) {
        synchronized (this) {
            own = null;
        }
        if (Device.present()) ownCount = Device.setClip(null, null, null, false);
        changed();
    }

    private void copyOut(ClipData clip) {
        if (!Device.present()) return;
        StringBuilder text = new StringBuilder();
        String html = null;
        Uri picture = null;
        ContentResolver resolver = SystemIntents.app() == null ? null : SystemIntents.app().getContentResolver();
        for (int i = 0; i < clip.getItemCount(); i++) {
            ClipData.Item item = clip.getItemAt(i);
            if (html == null) html = item.getHtmlText();
            CharSequence t = item.getText();
            Uri uri = item.getUri();
            if (t == null && uri != null) {
                String type = resolver == null || !"content".equals(uri.getScheme()) ? null : resolver.getType(uri);
                if (type != null && type.startsWith("image/")) {
                    picture = uri;
                    continue;
                }
                t = uri.toString();
            }
            if (t == null && item.getIntent() != null) t = item.getIntent().toUri(android.content.Intent.URI_INTENT_SCHEME);
            if (t == null) continue;
            if (text.length() > 0) text.append('\n');
            text.append(t);
        }
        android.os.PersistableBundle extras = clip.getDescription().getExtras();
        boolean sensitive = extras != null && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE);
        String plain = text.length() > 0 ? text.toString() : null;
        ownCount = Device.setClip(plain, html, null, sensitive);
        if (picture == null) return;
        Uri from = picture;
        String withHtml = html;
        new Thread(() -> {  // (its provider may be the app's own, on the main thread)
            try (InputStream in = resolver.openInputStream(from)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[1 << 16];
                for (int n; (n = in.read(buffer)) > 0; ) bytes.write(buffer, 0, n);
                synchronized (this) {
                    if (own == clip) ownCount = Device.setClip(plain, withHtml, bytes.toByteArray(), sensitive);
                }
            } catch (Exception e) {
                Log.w(TAG, "clipboard: cannot read " + from + ": " + e);
            }
        }, "clipboard").start();
    }

    public boolean hasPrimaryClip(String pkg, String tag, int userId, int deviceId) {
        return own() != null || (Device.present() && Device.clipKinds() != 0);
    }
    public boolean hasClipboardText(String pkg, String tag, int userId, int deviceId) {
        ClipData c = own();
        if (c != null) return c.getItemCount() > 0 && c.getItemAt(0).getText() != null && c.getItemAt(0).getText().length() > 0;
        return Device.present() && (Device.clipKinds() & (Device.CLIP_TEXT | Device.CLIP_URL)) != 0;
    }
    public ClipDescription getPrimaryClipDescription(String pkg, String tag, int userId, int deviceId) {
        ClipData c = own();
        if (c != null) return c.getDescription();
        int kinds = Device.present() ? Device.clipKinds() : 0;
        return kinds == 0 ? null : new ClipDescription("", types(kinds));
    }

    private static String[] types(int kinds) {
        List<String> types = new ArrayList<>();
        if ((kinds & (Device.CLIP_TEXT | Device.CLIP_URL)) != 0) types.add(ClipDescription.MIMETYPE_TEXT_PLAIN);
        if ((kinds & Device.CLIP_HTML) != 0) types.add(ClipDescription.MIMETYPE_TEXT_HTML);
        if ((kinds & Device.CLIP_IMAGE) != 0) types.add("image/png");
        return types.toArray(new String[0]);
    }

    public ClipData getPrimaryClip(String pkg, String tag, int userId, int deviceId) {
        ClipData c = own();
        if (c != null) return new ClipData(c);
        int kinds = Device.present() ? Device.clipKinds() : 0;
        if (kinds == 0) return null;
        ClipData.Item item = null;
        if ((kinds & (Device.CLIP_TEXT | Device.CLIP_URL)) != 0) {
            String text = Device.clipText(false);
            String html = text != null && (kinds & Device.CLIP_HTML) != 0 ? Device.clipText(true) : null;
            if (text != null) item = new ClipData.Item(text, html, null, null);
        }
        if (item == null && (kinds & Device.CLIP_IMAGE) != 0) {
            byte[] image = Device.clipImage();
            Uri uri = image == null ? null : store(image);
            if (uri != null) item = new ClipData.Item(uri);
        }
        return item == null ? null : new ClipData("", types(kinds), item);  // (null: the user did not allow it)
    }

    /** A picture from the pasteboard, as content the app can open. */
    private static Uri store(byte[] image) {
        try {
            File f = new File(AndroPkgSystem.dataDir + "/cache", "andropkg-pasted/" + System.currentTimeMillis()
                    + (image.length > 1 && image[0] == (byte) 0xff ? ".jpg" : ".png"));
            f.getParentFile().mkdirs();
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(image);
            }
            return DocumentsImpl.uriOf(f);
        } catch (Exception e) {
            Log.w(TAG, "clipboard: no picture", e);
            return null;
        }
    }

    public synchronized void addPrimaryClipChangedListener(Object listener, String pkg, String tag, int userId, int deviceId) {
        if (toldCount < 0) toldCount = count();
        listeners.put(((android.os.IInterface) listener).asBinder(), listener);
    }
    public synchronized void removePrimaryClipChangedListener(Object listener, String pkg, String tag, int userId, int deviceId) {
        listeners.remove(((android.os.IInterface) listener).asBinder());
    }

    /** Also when the app comes back: iOS does not tell of what was copied meanwhile. */
    void changed() {
        List<Object> to;
        synchronized (this) {
            int now = count();
            if (Device.present() && now == toldCount) return;
            toldCount = now;
            to = new ArrayList<>(listeners.values());
        }
        new Handler(Looper.getMainLooper()).post(() -> {
            for (Object l : to) Hidden.call(l, "dispatchPrimaryClipChanged");
        });
    }
}
