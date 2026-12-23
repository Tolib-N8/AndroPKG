package dev.andropkg.system;

import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Face ID, Touch ID and the passcode as Android's: android.hardware.biometrics.IAuthService
 * (BiometricPrompt, BiometricManager), IFingerprintService (FingerprintManager), and the
 * keyguard's "is there a passcode" (ITrustManager).
 */
final class BiometricImpl {
    static final BiometricImpl INSTANCE = new BiometricImpl();

    // android.hardware.biometrics.BiometricConstants, BiometricAuthenticator, BiometricPrompt
    private static final int ERROR_CANCELED = 5, ERROR_LOCKOUT = 7, ERROR_USER_CANCELED = 10, ERROR_NO_BIOMETRICS = 11,
            ERROR_HW_NOT_PRESENT = 12, ERROR_NO_DEVICE_CREDENTIAL = 14;
    private static final int TYPE_CREDENTIAL = 1, TYPE_FACE = 8;
    private static final int DISMISSED_REASON_NEGATIVE = 2;
    private static final int BIOMETRIC_WEAK = 0xff, DEVICE_CREDENTIAL = 0x8000;
    private static final int RESULT_CREDENTIAL = 1, RESULT_BIOMETRIC = 2;

    interface Done { void result(int result); }

    private final Map<Integer, Done> waiting = new HashMap<>();
    private int nextId = 1;

    static int status(boolean credential) { return Device.present() ? Device.biometry(credential) : 1; }
    static boolean hasBiometrics() { return status(false) != 1; }

    void ask(String reason, String fallback, String cancel, boolean credential, Done done) {
        int id;
        synchronized (waiting) {
            waiting.put(id = nextId++, done);
        }
        if (Device.present()) Device.authenticate(id, reason, fallback, cancel, credential);
        else onResult(id, Device.AUTH_CANCELLED);
    }

    void onResult(int id, int result) {
        Done done;
        synchronized (waiting) {
            done = waiting.remove(id);
        }
        if (done != null) new Handler(Looper.getMainLooper()).post(() -> done.result(result));
    }

    private static String text(Object prompt, String getter) {
        Object v = Hidden.call(prompt, getter);
        return v == null || v.toString().isEmpty() ? null : v.toString();
    }

    private static String label(int res) { return android.content.res.Resources.getSystem().getString(res); }

    private static int error(int result, boolean credential) {
        switch (result) {
            case Device.AUTH_CANCELLED: return ERROR_USER_CANCELED;
            case Device.AUTH_LOCKED_OUT: case Device.AUTH_FAILED: return ERROR_LOCKOUT;
            case Device.AUTH_SYSTEM_CANCELLED: return ERROR_CANCELED;
            default:
                return credential ? ERROR_NO_DEVICE_CREDENTIAL
                        : status(false) == 2 ? ERROR_NO_BIOMETRICS : ERROR_HW_NOT_PRESENT;
        }
    }

    // ---- android.hardware.biometrics.IAuthService

    // authenticate(IBinder token, long sessionId, int userId, IBiometricServiceReceiver, String pkg, PromptInfo)
    public long authenticate(IBinder token, long session, int userId, Object receiver, String pkg, Object prompt) {
        int kinds = (int) Hidden.call(prompt, "getAuthenticators");
        boolean credential = (kinds & DEVICE_CREDENTIAL) != 0 || (boolean) Hidden.call(prompt, "isDeviceCredentialAllowed");
        boolean biometric = !credential || (kinds & BIOMETRIC_WEAK) != 0;
        StringBuilder reason = new StringBuilder();
        for (String getter : new String[] {"getTitle", "getSubtitle", "getDescription"}) {
            String t = text(prompt, getter);
            if (t != null) reason.append(reason.length() > 0 ? "\n" : "").append(t);
        }
        // Android's "negative" button is the app's own ("Use the password"), or Cancel.
        String negative = credential ? null : text(prompt, "getNegativeButtonText");
        boolean isCancel = negative == null || negative.equalsIgnoreCase(label(android.R.string.cancel));
        ask(reason.toString(), credential ? null : isCancel ? null : negative, isCancel ? negative : null, credential, r -> {
            if (r == Device.AUTH_OK) {
                Hidden.call(receiver, "onAuthenticationSucceeded", biometric ? RESULT_BIOMETRIC : RESULT_CREDENTIAL);
            } else if (r == Device.AUTH_FALLBACK || (r == Device.AUTH_CANCELLED && negative != null)) {
                Hidden.call(receiver, "onDialogDismissed", DISMISSED_REASON_NEGATIVE);
            } else {
                Hidden.call(receiver, "onError", biometric ? TYPE_FACE : TYPE_CREDENTIAL, error(r, credential), 0);
            }
        });
        return 1;
    }
    public void cancelAuthentication(IBinder token, String pkg, long request) {
        if (Device.present()) Device.cancelAuthentication();
    }
    /** BiometricManager.canAuthenticate */
    public int canAuthenticate(String pkg, int userId, int authenticators) {
        if ((authenticators & DEVICE_CREDENTIAL) != 0 && status(true) == 0) return 0;
        if ((authenticators & BIOMETRIC_WEAK) == 0) return ERROR_NO_DEVICE_CREDENTIAL;
        switch (status(false)) {
            case 0: case 3: return 0;  // (locked out: only trying tells)
            case 2: return ERROR_NO_BIOMETRICS;
            default: return ERROR_HW_NOT_PRESENT;
        }
    }
    public boolean hasEnrolledBiometrics(int userId, String pkg) { int s = status(false); return s == 0 || s == 3; }
    public List<Object> getSensorProperties(String pkg) { return new ArrayList<>(); }

    /** android.hardware.fingerprint.IFingerprintService: apps from before BiometricPrompt. */
    static final class Fingerprint {
        public boolean isHardwareDetected(int sensor, String pkg) { return hasBiometrics(); }
        public boolean isHardwareDetectedDeprecated(String pkg, String tag) { return hasBiometrics(); }
        public boolean hasEnrolledFingerprints(int userId, int sensor, String pkg) { return enrolled(); }
        public boolean hasEnrolledFingerprintsDeprecated(int userId, String pkg, String tag) { return enrolled(); }
        private static boolean enrolled() { return INSTANCE.hasEnrolledBiometrics(0, null); }

        // authenticate(IBinder token, long operationId, IFingerprintServiceReceiver, FingerprintAuthenticateOptions)
        public long authenticate(IBinder token, long operation, Object receiver, Object options) {
            CharSequence app = SystemIntents.app().getApplicationInfo().loadLabel(SystemIntents.app().getPackageManager());
            INSTANCE.ask(app.toString(), null, null, false, r -> {
                if (r == Device.AUTH_OK) Hidden.call(receiver, "onAuthenticationSucceeded", null, 0, true);
                else Hidden.call(receiver, "onError", error(r, false), 0);
            });
            return 1;
        }
        public void cancelAuthentication(IBinder token, String pkg, String tag, long request) {
            INSTANCE.cancelAuthentication(token, pkg, request);
        }
    }

    /** android.app.trust.ITrustManager: KeyguardManager's questions. */
    static final class Trust {
        public boolean isDeviceSecure(int userId, int displayId) { return status(true) == 0; }
        public boolean isDeviceLocked(int userId, int displayId) { return false; }
    }
}
