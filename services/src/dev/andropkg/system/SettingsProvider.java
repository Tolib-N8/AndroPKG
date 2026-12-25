package dev.andropkg.system;

import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The "settings" content provider (Settings.Global/Secure/System) in process. Settings is read
 * through IContentProvider.call("GET_<table>", name) and written with "PUT_<table>"; values the
 * app writes persist for the process lifetime.
 */
final class SettingsProvider {
    static final String AUTHORITY = "settings";

    private final Map<String, Map<String, String>> tables = new HashMap<>();

    SettingsProvider() {
        Map<String, String> global = table("global");
        global.put("device_provisioned", "1");
        global.put("window_animation_scale", "1.0");
        global.put("transition_animation_scale", "1.0");
        global.put("animator_duration_scale", "1.0");
        global.put("auto_time", "1");
        global.put("auto_time_zone", "1");
        global.put("adb_enabled", "0");
        global.put("development_settings_enabled", "0");
        global.put("airplane_mode_on", "0");
        Map<String, String> secure = table("secure");
        secure.put("user_setup_complete", "1");
        secure.put("default_input_method", InputMethodManagerImpl.KEYBOARD);
        secure.put("enabled_input_methods", InputMethodManagerImpl.KEYBOARD);
        secure.put("tts_default_synth", Speech.PACKAGE);
        secure.put("voice_recognition_service", Speech.EARS.flattenToString());
        Map<String, String> system = table("system");
        system.put("screen_brightness", "128");
        system.put("haptic_feedback_enabled", "1");
        system.put("sound_effects_enabled", "0");
    }

    private Map<String, String> table(String name) {
        return tables.computeIfAbsent(name, k -> new HashMap<>());
    }

    // IContentProvider.call(AttributionSource, String authority, String method, String arg, Bundle)
    public synchronized Bundle call(Object attributionSource, String authority, String method, String arg,
            Bundle extras) {
        int sep = method.indexOf('_');
        if (sep < 0) return null;
        String op = method.substring(0, sep);
        String name = method.substring(sep + 1).toLowerCase();
        Map<String, String> t = table(name);
        Bundle result = new Bundle();
        switch (op) {
            case "GET":
                result.putString("value", t.containsKey(arg) ? t.get(arg) : live(arg));
                return result;
            case "PUT":
                String value = extras == null ? null : extras.getString("value");
                if (!Objects.equals(t.put(arg, value), value)) changed(name, arg);
                return result;
            case "DELETE":
                boolean was = t.remove(arg) != null;
                if (was) changed(name, arg);
                result.putInt("result", was ? 1 : 0);
                return result;
            default:
                return null;
        }
    }

    /** Whoever watches Settings.<table>.getUriFor(name), or the whole table. */
    private static void changed(String table, String name) {
        ContentServiceImpl.INSTANCE.changed(new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(table).appendPath(name).build());
    }

    /** What is not the same for everyone, or may change. */
    private static String live(String name) {
        switch (name) {
            case "android_id": return androidId();
            case "font_scale": return String.valueOf(HostSettings.fontScale());
            case "time_12_24": return HostSettings.hours();
            case "ringtone": return sound("ringtones");
            case "notification_sound": return sound("notifications");
            case "alarm_alert": return sound("alarms");
            default: return null;
        }
    }

    private static String sound(String kind) {
        Uri sound = MediaStoreProvider.systemSound(kind);
        return sound == null ? null : sound.toString();
    }

    /** content://settings/system/{ringtone, notification_sound, alarm_alert}[_cache]: the sound that is the default. */
    public AssetFileDescriptor openAssetFile(Object attribution, Uri uri, String mode, Object cancel) throws FileNotFoundException {
        String name = uri.getLastPathSegment(), sound = null;
        if (name != null) {
            synchronized (this) {
                String key = name.replace("_cache", "");
                sound = table("system").getOrDefault(key, live(key));
            }
        }
        if (sound == null || !mode.equals("r")) throw new FileNotFoundException("No sound at " + uri);
        return SystemIntents.app().getContentResolver().openAssetFileDescriptor(Uri.parse(sound), "r");
    }

    public AssetFileDescriptor openTypedAssetFile(Object attribution, Uri uri, String type, Bundle opts, Object cancel)
            throws FileNotFoundException {
        return openAssetFile(attribution, uri, "r", cancel);
    }

    public ParcelFileDescriptor openFile(Object attribution, Uri uri, String mode, Object cancel) throws FileNotFoundException {
        return openAssetFile(attribution, uri, mode, cancel).getParcelFileDescriptor();
    }

    private static String androidId;

    /** Settings.Secure.ANDROID_ID: random for each app, and the same from then on. */
    private static String androidId() {
        if (androidId != null) return androidId;
        File file = new File(AndroPkgSystem.hostDataDir + "_android_id");
        try {
            if (!file.exists()) {
                // (One that ran before there was a file keeps what it was told: it may know its user by it.)
                boolean old = new File(AndroPkgSystem.dataDir, "shared_prefs").exists();
                String id = old ? "a11d0a2f0d0e0001" : String.format("%016x", new SecureRandom().nextLong());
                Files.write(file.toPath(), id.getBytes(StandardCharsets.US_ASCII));
            }
            androidId = new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII);
        } catch (IOException e) {
            Log.w("andropkg", "no android_id file", e);
            androidId = String.format("%016x", new SecureRandom().nextLong());
        }
        return androidId;
    }

    /** android.app.ContentProviderHolder handed out by IActivityManager.getContentProvider. */
    Object holder() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.providers.settings.SettingsProvider";
        info.packageName = "com.android.providers.settings";
        info.exported = true;
        info.applicationInfo = new android.content.pm.ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.SYSTEM_UID;
        Object holder = Hidden.newInstance(Hidden.cls("android.app.ContentProviderHolder"), info);
        LocalService.LocalBinder binder = LocalService.create("android.content.IContentProvider", this);
        Hidden.setField(holder, "provider", binder.iface);
        Hidden.setField(holder, "connection", new Binder());
        Hidden.setField(holder, "noReleaseNeeded", true);
        return holder;
    }
}
