package dev.andropkg.system;

import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Android's permissions. An app has those that its manifest names, as far as they are for apps. The camera, the
 * microphone, the location, notifications, Bluetooth, the contacts and the calendars are iOS's to give (natives:
 * host_permissions.mm): apps ask for them as they do on Android, and iOS asks the user, once; later answers are the same.
 */
final class HostPermissions {
    static final String CAMERA = "android.permission.CAMERA", MICROPHONE = "android.permission.RECORD_AUDIO",
            LOCATION = "android.permission.ACCESS_COARSE_LOCATION", PRECISE_LOCATION = "android.permission.ACCESS_FINE_LOCATION",
            NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS", BLUETOOTH = "android.permission.BLUETOOTH_CONNECT",
            SPEECH = "dev.andropkg.permission.SPEECH_RECOGNITION",  // (only iOS has it)
            CONTACTS = "android.permission.READ_CONTACTS", CALENDAR = "android.permission.READ_CALENDAR";
    private static final String[] KINDS =  // andropkg_permissions::Kind
            {CAMERA, MICROPHONE, LOCATION, PRECISE_LOCATION, NOTIFICATIONS, BLUETOOTH, SPEECH, CONTACTS, CALENDAR};

    private static final List<List<Runnable>> waiting = new ArrayList<>();
    static {
        for (String ignored : KINDS) waiting.add(new ArrayList<>());
    }

    private static int kindOf(String name) {
        for (int i = 0; i < KINDS.length; i++) if (KINDS[i].equals(name)) return i;
        if ("android.permission.ACCESS_BACKGROUND_LOCATION".equals(name)) return 2;
        if ("android.permission.BLUETOOTH_SCAN".equals(name) || "android.permission.BLUETOOTH_ADVERTISE".equals(name)) return 5;
        if ("android.permission.WRITE_CONTACTS".equals(name)) return 7;
        if ("android.permission.WRITE_CALENDAR".equals(name)) return 8;
        return -1;
    }

    /** What the manifest asks for; also what PackageParser adds for apps made for an older Android. */
    @SuppressWarnings("unchecked")
    static synchronized Set<String> declared() {
        if (declared == null) {
            declared = new LinkedHashSet<>((List<String>) Hidden.getField(AndroPkgSystem.parsedPackage, "requestedPermissions"));
            if (AndroPkgSystem.appInfo.targetSdkVersion < 33) declared.add(NOTIFICATIONS);
        }
        return declared;
    }

    private static Set<String> declared, forApps;

    /** Asked for in the manifest, and of a kind that an app can have. */
    private static synchronized boolean canHave(String name) {
        if (!declared().contains(name)) return false;
        if (forApps == null) {
            forApps = new HashSet<>();
            for (String n : NORMAL_AND_DANGEROUS.split(" ")) forApps.add(n.contains(".") ? n : "android.permission." + n);
            for (Object p : (List<?>) Hidden.getField(AndroPkgSystem.parsedPackage, "permissions")) {  // its own
                forApps.add(((android.content.pm.PermissionInfo) Hidden.getField(p, "info")).name);
            }
        }
        return forApps.contains(name);
    }

    /** PackageManager.PERMISSION_GRANTED (0) or DENIED (-1). */
    static int check(String name) {
        int kind = kindOf(name);
        if (kind != 6 && !canHave(name)) return -1;
        // (Before Android 6, permissions came with the installation; such an app never asks, and
        // iOS does when it opens the camera or the microphone.)
        if (kind < 0 || (kind != 6 && AndroPkgSystem.appInfo.targetSdkVersion < 23)) return 0;
        // (Before Android 12, Bluetooth came with the installation.)
        if (kind == 5 && AndroPkgSystem.appInfo.targetSdkVersion < 31) return 0;
        // (Before Android 13 an app may show notifications unless the user has said no.)
        boolean unasked = kind == 4 && AndroPkgSystem.appInfo.targetSdkVersion < 33;
        try {
            if (unasked) return nativeDenied(kind) ? -1 : 0;
            return nativeAllowed(kind) ? 0 : -1;
        } catch (UnsatisfiedLinkError e) {
            return 0;  // no host
        }
    }

    /** What iOS says, whatever the manifest does: for what Android's own apps do on the app's behalf. */
    static boolean hostAllows(String name) { return allowed(kindOf(name)); }

    /** iOS lets the app see contacts: all, or those that the user chose. */
    static boolean contactsAllowed() { return allowed(7); }

    static boolean calendarAllowed() { return allowed(8); }

    private static boolean allowed(int kind) {
        try {
            return nativeAllowed(kind);
        } catch (UnsatisfiedLinkError e) {
            return false;
        }
    }

    /** The user has told iOS that the app may not use Bluetooth. */
    static boolean bluetoothDenied() { return nativeDenied(5); }

    /** Activity.requestPermissions: nobody is asked about what the app cannot have. */
    static void requestForApp(String[] names, Runnable done) {
        List<String> l = new ArrayList<>();
        for (String n : names == null ? new String[0] : names) if (canHave(n)) l.add(n);
        request(l.toArray(new String[0]), done);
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

    // Android 14's permissions of the levels "normal" and "dangerous" (framework-res.apk's manifest). All others are for
    // apps signed with the platform's key.
    private static final String NORMAL_AND_DANGEROUS =
            "ACCEPT_HANDOVER ACCESS_BACKGROUND_LOCATION ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION "
            + "ACCESS_LOCATION_EXTRA_COMMANDS ACCESS_MEDIA_LOCATION ACCESS_NETWORK_STATE ACCESS_NOTIFICATION_POLICY "
            + "ACCESS_WIFI_STATE ACTIVITY_RECOGNITION ANSWER_PHONE_CALLS AUTHENTICATE_ACCOUNTS BLUETOOTH "
            + "BLUETOOTH_ADMIN BLUETOOTH_ADVERTISE BLUETOOTH_CONNECT BLUETOOTH_SCAN BODY_SENSORS "
            + "BODY_SENSORS_BACKGROUND BROADCAST_STICKY CALL_COMPANION_APP CALL_PHONE CAMERA CHANGE_NETWORK_STATE "
            + "CHANGE_WIFI_MULTICAST_STATE CHANGE_WIFI_STATE CREDENTIAL_MANAGER_QUERY_CANDIDATE_CREDENTIALS "
            + "CREDENTIAL_MANAGER_SET_ALLOWED_PROVIDERS CREDENTIAL_MANAGER_SET_ORIGIN DELIVER_COMPANION_MESSAGES "
            + "DETECT_SCREEN_CAPTURE DISABLE_KEYGUARD ENFORCE_UPDATE_OWNERSHIP EXPAND_STATUS_BAR FLASHLIGHT "
            + "FOREGROUND_SERVICE FOREGROUND_SERVICE_CAMERA FOREGROUND_SERVICE_CONNECTED_DEVICE "
            + "FOREGROUND_SERVICE_DATA_SYNC FOREGROUND_SERVICE_FILE_MANAGEMENT FOREGROUND_SERVICE_HEALTH "
            + "FOREGROUND_SERVICE_LOCATION FOREGROUND_SERVICE_MEDIA_PLAYBACK FOREGROUND_SERVICE_MEDIA_PROJECTION "
            + "FOREGROUND_SERVICE_MICROPHONE FOREGROUND_SERVICE_PHONE_CALL FOREGROUND_SERVICE_REMOTE_MESSAGING "
            + "FOREGROUND_SERVICE_SPECIAL_USE FOREGROUND_SERVICE_SYSTEM_EXEMPTED GET_ACCOUNTS GET_PACKAGE_SIZE "
            + "GET_TASKS HIDE_OVERLAY_WINDOWS HIGH_SAMPLING_RATE_SENSORS INTERNET KILL_BACKGROUND_PROCESSES "
            + "MANAGE_ACCOUNTS MANAGE_OWN_CALLS MODIFY_AUDIO_SETTINGS NEARBY_WIFI_DEVICES NFC "
            + "NFC_PREFERRED_PAYMENT_INFO NFC_TRANSACTION_EVENT PERSISTENT_ACTIVITY POST_NOTIFICATIONS "
            + "PROCESS_OUTGOING_CALLS QUERY_ALL_PACKAGES READ_BASIC_PHONE_STATE READ_CALENDAR READ_CALL_LOG "
            + "READ_CELL_BROADCASTS READ_CONTACTS READ_EXTERNAL_STORAGE READ_INSTALL_SESSIONS READ_MEDIA_AUDIO "
            + "READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_VISUAL_USER_SELECTED READ_NEARBY_STREAMING_POLICY "
            + "READ_PHONE_NUMBERS READ_PHONE_STATE READ_PROFILE READ_SMS READ_SOCIAL_STREAM READ_SYNC_SETTINGS "
            + "READ_SYNC_STATS READ_USER_DICTIONARY RECEIVE_BOOT_COMPLETED RECEIVE_MMS RECEIVE_SMS RECEIVE_WAP_PUSH "
            + "RECORD_AUDIO REORDER_TASKS REQUEST_COMPANION_PROFILE_GLASSES REQUEST_COMPANION_PROFILE_WATCH "
            + "REQUEST_COMPANION_RUN_IN_BACKGROUND REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND "
            + "REQUEST_COMPANION_USE_DATA_IN_BACKGROUND REQUEST_DELETE_PACKAGES REQUEST_IGNORE_BATTERY_OPTIMIZATIONS "
            + "REQUEST_OBSERVE_COMPANION_DEVICE_PRESENCE REQUEST_PASSWORD_COMPLEXITY RESTART_PACKAGES "
            + "RUN_USER_INITIATED_JOBS SEND_SMS SET_WALLPAPER SET_WALLPAPER_HINTS SUBSCRIBED_FEEDS_READ "
            + "SUBSCRIBED_FEEDS_WRITE TRANSMIT_IR UPDATE_PACKAGES_WITHOUT_USER_ACTION USE_BIOMETRIC USE_CREDENTIALS "
            + "USE_EXACT_ALARM USE_FINGERPRINT USE_FULL_SCREEN_INTENT USE_SIP UWB_RANGING VIBRATE WAKE_LOCK "
            + "WRITE_CALENDAR WRITE_CALL_LOG WRITE_CONTACTS WRITE_EXTERNAL_STORAGE WRITE_PROFILE WRITE_SMS "
            + "WRITE_SOCIAL_STREAM WRITE_SYNC_SETTINGS WRITE_USER_DICTIONARY com.android.alarm.permission.SET_ALARM "
            + "com.android.browser.permission.READ_HISTORY_BOOKMARKS "
            + "com.android.browser.permission.WRITE_HISTORY_BOOKMARKS "
            + "com.android.launcher.permission.INSTALL_SHORTCUT com.android.launcher.permission.UNINSTALL_SHORTCUT "
            + "com.android.voicemail.permission.ADD_VOICEMAIL ";

    private static native boolean nativeAllowed(int kind);
    private static native boolean nativeDenied(int kind);  // by the user: iOS does not ask again
    private static native void nativeRequest(int kind);
}
