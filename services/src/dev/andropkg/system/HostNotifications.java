package dev.andropkg.system;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Parcelable;
import android.util.AtomicFile;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Android notifications as iOS shows them (natives: runtime/media/notifications.mm): title and
 * text as the notification's style has them, a picture, buttons, an answer typed into it, the
 * channel's importance, groups and the badge. What the user does with one is sent to the app:
 * its PendingIntents are kept in a file, since iOS shows notifications longer than the process
 * lives and starts the app again for them.
 */
final class HostNotifications {
    private static final String TAG = "andropkg";
    private static final int VERSION = 1, MOST_ACTIONS = 4;

    /** What the user can do with a notification. */
    private static final class Kept {
        boolean autoCancel;
        byte[] content, delete;
        final List<byte[]> actions = new ArrayList<>();
        final List<String> answers = new ArrayList<>();  // each action's RemoteInput result key ("": none)
    }

    private static final Map<String, Kept> kept = new LinkedHashMap<>();
    private static boolean loaded;

    private HostNotifications() {}

    /** Posts or updates one. False: iOS has no place for it (a player's, a running service's, a group's summary). */
    static boolean post(String key, Notification n, NotificationChannel channel, boolean update, int badge) {
        Bundle x = n.extras != null ? n.extras : new Bundle();
        String template = x.getString(Notification.EXTRA_TEMPLATE, "");
        int running = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE | Notification.FLAG_GROUP_SUMMARY;
        boolean progress = x.getInt(Notification.EXTRA_PROGRESS_MAX) > x.getInt(Notification.EXTRA_PROGRESS)
                || x.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE);
        if (template.contains("MediaStyle") || (n.flags & running) != 0 || progress) return false;
        int importance = channel != null ? channel.getImportance() : 3 /* IMPORTANCE_DEFAULT */;
        try {
            JSONObject o = new JSONObject();
            o.put("key", key);
            o.put("app", AndroPkgSystem.apkPath);
            describe(o, n, x, template);
            if (o.optString("title").isEmpty() && o.optString("body").isEmpty()) return false;
            boolean quiet = importance < 3 || update && (n.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0;
            o.put("sound", !quiet);
            o.put("passive", importance < 3);
            o.put("badge", badge);
            String group = n.getGroup() != null ? n.getGroup() : n.getChannelId();
            if (group != null) o.put("thread", group);
            File picture = picture(n, x);
            if (picture != null) {  // (as the host knows it)
                o.put("picture", AndroPkgSystem.hostDataDir + picture.getPath().substring(AndroPkgSystem.dataDir.length()));
            }
            o.put("actions", keep(key, n));
            Log.i(TAG, "notification " + key + " [" + n.getChannelId() + "]: " + o.optString("title"));
            nativePost(o.toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        } catch (UnsatisfiedLinkError e) {
            Log.i(TAG, "notification (no host yet)");
        }
        return true;
    }

    private static String text(Bundle x, String name) {
        CharSequence s = x.getCharSequence(name);
        return s == null ? "" : s.toString();
    }

    /** Title, subtitle and body, as SystemUI would show it expanded. */
    private static void describe(JSONObject o, Notification n, Bundle x, String template) throws JSONException {
        String title = text(x, Notification.EXTRA_TITLE), body = text(x, Notification.EXTRA_TEXT);
        String subtitle = text(x, Notification.EXTRA_SUB_TEXT);
        if (template.contains("MessagingStyle")) {
            Parcelable[] all = x.getParcelableArray(Notification.EXTRA_MESSAGES);
            List<Notification.MessagingStyle.Message> messages =
                    Notification.MessagingStyle.Message.getMessagesFromBundleArray(all);
            if (!messages.isEmpty()) {
                Notification.MessagingStyle.Message last = messages.get(messages.size() - 1);
                Person sender = last.getSenderPerson();
                String who = sender != null && sender.getName() != null ? sender.getName().toString() : "";
                String conversation = text(x, Notification.EXTRA_CONVERSATION_TITLE);
                title = conversation.isEmpty() ? who.isEmpty() ? title : who : conversation;
                subtitle = conversation.isEmpty() ? subtitle : who;
                body = last.getText() != null ? last.getText().toString() : "";
            }
        } else if (template.contains("InboxStyle")) {
            CharSequence[] lines = x.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (lines != null && lines.length > 0) body = String.join("\n", lines);
        } else if (!text(x, Notification.EXTRA_BIG_TEXT).isEmpty()) {
            body = text(x, Notification.EXTRA_BIG_TEXT);
        }
        String bigTitle = text(x, Notification.EXTRA_TITLE_BIG);
        if (!bigTitle.isEmpty()) title = bigTitle;
        o.put("title", title);
        o.put("subtitle", subtitle);
        o.put("body", body);
    }

    /** The big picture, or the large icon (a sender's face), as a file iOS takes over. */
    private static File picture(Notification n, Bundle x) {
        Bitmap b = null;
        try {
            Object picture = x.get(Notification.EXTRA_PICTURE);
            Icon icon = picture instanceof Bitmap ? Icon.createWithBitmap((Bitmap) picture)
                    : x.get("android.pictureIcon") instanceof Icon ? (Icon) x.get("android.pictureIcon") : n.getLargeIcon();
            Context app = SystemIntents.app();
            Drawable d = icon == null || app == null ? null : icon.loadDrawable(app);
            if (d == null) return null;
            int w = Math.max(1, d.getIntrinsicWidth()), h = Math.max(1, d.getIntrinsicHeight());
            float scale = Math.min(1f, 1024f / Math.max(w, h));
            b = Bitmap.createBitmap(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)), Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, b.getWidth(), b.getHeight());
            d.draw(new Canvas(b));
            File f = File.createTempFile("andropkg-notification", ".png", cache());
            try (FileOutputStream out = new FileOutputStream(f)) {
                b.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
            return f;
        } catch (Exception e) {
            Log.w(TAG, "a notification's picture", e);
            return null;
        } finally {
            if (b != null) b.recycle();
        }
    }

    private static File cache() {
        File dir = new File(AndroPkgSystem.dataDir, "cache");
        dir.mkdirs();
        return dir;
    }

    // ---- what the user does with it ----

    /** Keeps the notification's PendingIntents; its buttons for the host. */
    private static JSONArray keep(String key, Notification n) throws JSONException {
        Kept k = new Kept();
        k.autoCancel = (n.flags & Notification.FLAG_AUTO_CANCEL) != 0;
        k.content = AndroPkgSystem.senders.keep(n.contentIntent);
        k.delete = AndroPkgSystem.senders.keep(n.deleteIntent);
        JSONArray buttons = new JSONArray();
        for (Notification.Action a : n.actions != null ? n.actions : new Notification.Action[0]) {
            byte[] intent = AndroPkgSystem.senders.keep(a.actionIntent);
            if (intent == null || a.title == null || a.isContextual() || buttons.length() == MOST_ACTIONS) continue;
            RemoteInput input = null;
            for (RemoteInput r : a.getRemoteInputs() != null ? a.getRemoteInputs() : new RemoteInput[0]) {
                if (input == null && r.getAllowFreeFormInput()) input = r;
            }
            k.actions.add(intent);
            k.answers.add(input != null ? input.getResultKey() : "");
            JSONObject b = new JSONObject().put("title", a.title.toString());
            b.put("opens", AndroPkgSystem.senders.typeOf(a.actionIntent) == PendingIntents.TYPE_ACTIVITY);
            b.put("deletes", a.getSemanticAction() == Notification.Action.SEMANTIC_ACTION_DELETE);
            b.put("locked", a.isAuthenticationRequired());
            if (input != null) b.put("answer", input.getLabel() != null ? input.getLabel().toString() : "");
            buttons.put(b);
        }
        synchronized (kept) {
            load();
            kept.remove(key);  // (to the end)
            kept.put(key, k);
            save();
        }
        return buttons;
    }

    static void cancel(String key, int badge) {
        synchronized (kept) {
            load();
            if (kept.remove(key) != null) save();
        }
        try {
            nativeCancel(key, badge);
        } catch (UnsatisfiedLinkError e) {
            // (none was posted yet)
        }
    }

    /** Those the app has shown that may still be there, also from its last runs. */
    static List<String> keys() {
        synchronized (kept) {
            load();
            return new ArrayList<>(kept.keySet());
        }
    }

    /**
     * From the host, on any thread: the user opened the notification (action -1), swiped it away
     * (-2), or used one of its buttons, perhaps with an answer.
     */
    static void answered(String key, int action, String text) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            Kept k;
            synchronized (kept) {
                load();
                k = kept.get(key);
            }
            Log.i(TAG, "notification " + key + (action == -1 ? " opened" : action == -2 ? " swiped away" : " button " + action)
                    + (text != null ? ": " + text : "") + (k == null ? " (unknown)" : ""));
            if (k == null) return;
            byte[] intent = action == -1 ? k.content : action == -2 ? k.delete
                    : action >= 0 && action < k.actions.size() ? k.actions.get(action) : null;
            PendingIntent p = AndroPkgSystem.senders.restore(intent);
            if (action == -2 || action == -1 && k.autoCancel) NotificationManagerImpl.instance.gone(key);
            if (p == null) return;
            Intent fill = null;
            if (text != null && action >= 0 && !k.answers.get(action).isEmpty()) {
                fill = new Intent();
                Bundle result = new Bundle();
                result.putCharSequence(k.answers.get(action), text);
                RemoteInput.addResultsToIntent(
                        new RemoteInput[] {new RemoteInput.Builder(k.answers.get(action)).build()}, fill, result);
                RemoteInput.setResultsSource(fill, RemoteInput.SOURCE_FREE_FORM_INPUT);
            }
            try {
                p.send(SystemIntents.app(), 0, fill);
            } catch (PendingIntent.CanceledException e) {
                Log.w(TAG, "notification intent cancelled: " + key);
            }
        });
    }

    // ---- past the process ----

    private static AtomicFile store() { return new AtomicFile(new File(AndroPkgSystem.dataDir, "andropkg_notifications")); }

    private static void write(DataOutputStream d, byte[] b) throws java.io.IOException {
        d.writeInt(b == null ? -1 : b.length);
        if (b != null) d.write(b);
    }

    private static byte[] read(DataInputStream d) throws java.io.IOException {
        int n = d.readInt();
        if (n < 0) return null;
        byte[] b = new byte[n];
        d.readFully(b);
        return b;
    }

    private static void save() {  // (locked)
        while (kept.size() > 200) kept.remove(kept.keySet().iterator().next());
        AtomicFile store = store();
        FileOutputStream out = null;
        try {
            out = store.startWrite();
            DataOutputStream d = new DataOutputStream(new java.io.BufferedOutputStream(out));
            d.writeInt(VERSION);
            d.writeInt(kept.size());
            for (Map.Entry<String, Kept> e : kept.entrySet()) {
                Kept k = e.getValue();
                d.writeUTF(e.getKey());
                d.writeBoolean(k.autoCancel);
                write(d, k.content);
                write(d, k.delete);
                d.writeInt(k.actions.size());
                for (int i = 0; i < k.actions.size(); i++) {
                    write(d, k.actions.get(i));
                    d.writeUTF(k.answers.get(i));
                }
            }
            d.flush();
            store.finishWrite(out);
        } catch (java.io.IOException e) {
            if (out != null) store.failWrite(out);
            Log.w(TAG, "notifications are not kept", e);
        }
    }

    private static void load() {  // (locked)
        if (loaded) return;
        loaded = true;
        if (!store().getBaseFile().exists()) return;
        try (DataInputStream d = new DataInputStream(new java.io.BufferedInputStream(store().openRead()))) {
            if (d.readInt() != VERSION) return;
            for (int n = d.readInt(); n > 0; n--) {
                String key = d.readUTF();
                Kept k = new Kept();
                k.autoCancel = d.readBoolean();
                k.content = read(d);
                k.delete = read(d);
                for (int a = d.readInt(); a > 0; a--) {
                    k.actions.add(read(d));
                    k.answers.add(d.readUTF());
                }
                kept.put(key, k);
            }
        } catch (java.io.IOException e) {
            Log.w(TAG, "kept notifications unreadable", e);
        }
    }

    static native void nativePost(String json);
    static native void nativeCancel(String key, int badge);

    /** iOS shows it at `when` (ms since 1970) if the app is not in front then; when = 0: no longer. */
    static native void nativeSchedule(String key, String title, String body, long when);
}
