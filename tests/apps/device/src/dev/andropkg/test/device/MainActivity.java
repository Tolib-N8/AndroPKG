package dev.andropkg.test.device;

import android.Manifest;
import android.app.Activity;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The phone itself: clipboard, vibration, power, battery, alarms, Face ID, location. On the Mac
 * (and with ANDROPKG_TEST_DEVICE) a pretend device logs what is asked of it as "device: ...".
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    static final String TAG = "DeviceTest";

    static void log(String s) { Log.i(TAG, "[device] " + s); }

    interface Step { void run() throws Exception; }

    private View view;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new View(this);
        setContentView(view);
        PackageManager pm = getPackageManager();
        log("features gps=" + pm.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)
                + " fingerprint=" + pm.hasSystemFeature(PackageManager.FEATURE_FINGERPRINT));
        LocationManager lm = getSystemService(LocationManager.class);
        try {
            lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            log("location allowed already");
        } catch (SecurityException e) {
            log("location not allowed yet");
        }
        if (!wanted("location")) {
            new Thread(this::all, "device-test").start();
            return;
        }
        requestPermissions(new String[] {Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        log("permissions " + Arrays.toString(results));
        new Thread(this::all, "device-test").start();
    }

    /** ANDROPKG_TEST_STEPS: only these, for a real phone whose user is not there to answer. */
    private static boolean wanted(String name) {
        String only = System.getenv("ANDROPKG_TEST_STEPS");
        return only == null || Arrays.asList(only.split(",")).contains(name);
    }

    private void step(String name, Step s) {
        if (!wanted(name)) return;
        try {
            s.run();
        } catch (Throwable t) {
            log("WRONG: " + name + ": " + t);
            Log.w(TAG, name, t);
        }
    }

    private void onMain(Step s) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Throwable[] failed = {null};
        runOnUiThread(() -> {
            try {
                s.run();
            } catch (Throwable t) {
                failed[0] = t;
            }
            done.countDown();
        });
        done.await();
        if (failed[0] != null) throw new RuntimeException(failed[0]);
    }

    private void all() {
        step("clipboard", this::clipboard);
        step("vibration", this::vibration);
        step("haptics", () -> Thread.sleep(500));  // (the window must be there)
        step("haptics", () -> onMain(() -> log("haptic feedback " + view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK))));
        step("power", this::power);
        step("battery", this::battery);
        step("alarms", this::alarms);
        step("biometrics", this::biometrics);
        step("prompts", this::prompts);
        step("location", this::location);
        step("geocoder", this::geocoder);
        log("done");
        runOnUiThread(this::finish);
    }

    private static String text(ClipData c) { return c == null ? null : String.valueOf(c.getItemAt(0).getText()); }

    private void clipboard() throws Exception {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        log("clip from outside: has=" + cm.hasPrimaryClip() + " text=" + cm.hasText()
                + " " + (cm.hasPrimaryClip() ? cm.getPrimaryClipDescription().getMimeType(0) : "-") + " \""
                + text(cm.getPrimaryClip()) + "\"");
        AtomicInteger told = new AtomicInteger();
        cm.addPrimaryClipChangedListener(told::incrementAndGet);
        cm.setPrimaryClip(ClipData.newPlainText("a label", "own text"));
        log("clip own: " + cm.getPrimaryClipDescription().getLabel() + ", " + text(cm.getPrimaryClip()));
        cm.setPrimaryClip(ClipData.newHtmlText("page", "bold", "<b>bold</b>"));
        ClipData html = cm.getPrimaryClip();
        log("clip html: " + html.getItemAt(0).getHtmlText() + " " + html.getDescription().hasMimeType("text/html"));
        ClipData secret = ClipData.newPlainText("", "pass");
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
        secret.getDescription().setExtras(extras);
        cm.setPrimaryClip(secret);
        cm.setPrimaryClip(new ClipData("link", new String[] {"text/uri-list"}, new ClipData.Item(Uri.parse("https://example.com/a"))));
        log("clip uri: " + cm.getPrimaryClip().getItemAt(0).getUri() + " as text: "
                + cm.getPrimaryClip().getItemAt(0).coerceToText(this));
        android.content.ContentValues values = new android.content.ContentValues();
        values.put("_display_name", "copied.png");
        values.put("mime_type", "image/png");
        Uri picture = getContentResolver().insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        try (java.io.OutputStream out = getContentResolver().openOutputStream(picture)) {
            android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
        }
        long asked = SystemClock.uptimeMillis();
        String type = getContentResolver().getType(picture);
        log("type of a picture " + type + " at once=" + (SystemClock.uptimeMillis() - asked < 1000));
        cm.setPrimaryClip(ClipData.newUri(getContentResolver(), "picture", picture));
        Thread.sleep(300);
        log("clip picture: " + cm.getPrimaryClipDescription().getMimeType(0) + " "
                + picture.equals(cm.getPrimaryClip().getItemAt(0).getUri()));
        getContentResolver().delete(picture, null, null);
        cm.clearPrimaryClip();
        Thread.sleep(200);
        log("clip cleared: has=" + cm.hasPrimaryClip() + " told=" + told.get());
    }

    private void vibration() throws Exception {
        Vibrator v = getSystemService(Vibrator.class);
        log("vibrator has=" + v.hasVibrator() + " amplitude=" + v.hasAmplitudeControl() + " effects="
                + Arrays.toString(v.areEffectsSupported(VibrationEffect.EFFECT_CLICK, VibrationEffect.EFFECT_TICK))
                + " primitives=" + v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK));
        v.vibrate(20);
        v.vibrate(VibrationEffect.createOneShot(300, 128));
        v.vibrate(new long[] {0, 100, 50, 200}, -1);
        v.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK));
        v.vibrate(VibrationEffect.startComposition().addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 0.5f, 100).compose());
        v.vibrate(new long[] {500, 500}, 0);  // until cancelled
        Thread.sleep(50);
        v.cancel();
        onMain(() -> log("haptic feedback " + view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)));
    }

    private void power() throws Exception {
        PowerManager pm = getSystemService(PowerManager.class);
        log("power interactive=" + pm.isInteractive() + " save=" + pm.isPowerSaveMode() + " unrestricted="
                + pm.isIgnoringBatteryOptimizations(getPackageName()) + " proximity="
                + pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) + " thermal="
                + pm.getCurrentThermalStatus());
        PowerManager.WakeLock cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "test:cpu");
        cpu.acquire(1000);
        PowerManager.WakeLock screen = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "test:screen");
        screen.acquire();
        screen.release();
        cpu.release();
        log("locks held " + cpu.isHeld() + screen.isHeld());
        onMain(() -> {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            WindowManager.LayoutParams p = getWindow().getAttributes();
            p.screenBrightness = 0.25f;
            getWindow().setAttributes(p);
        });
        Thread.sleep(200);
        onMain(() -> {
            WindowManager.LayoutParams p = getWindow().getAttributes();
            p.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            p.flags &= ~WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            getWindow().setAttributes(p);
        });
        Thread.sleep(200);
    }

    private void battery() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        BatteryManager bm = getSystemService(BatteryManager.class);
        log("battery " + i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) + "/" + i.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                + " status=" + i.getIntExtra(BatteryManager.EXTRA_STATUS, -1) + " plugged="
                + i.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) + " capacity="
                + bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) + " charging=" + bm.isCharging());
    }

    private PendingIntent alarm(String action, String text) {
        return PendingIntent.getBroadcast(this, 7, new Intent(this, AlarmReceiver.class).setAction(action).putExtra("text", text),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
    }

    private void alarms() throws Exception {
        AlarmManager am = getSystemService(AlarmManager.class);
        CountDownLatch heard = new CountDownLatch(1);
        long at = SystemClock.elapsedRealtime() + 300;
        long[] late = {0};
        am.setExact(AlarmManager.ELAPSED_REALTIME, at, "test", () -> {
            late[0] = SystemClock.elapsedRealtime() - at;
            heard.countDown();
        }, new Handler(Looper.getMainLooper()));
        log("alarm listener " + heard.await(5, TimeUnit.SECONDS) + " in time=" + (late[0] >= 0 && late[0] < 200)
                + " exact=" + am.canScheduleExactAlarms());

        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 5000, alarm("once", "first"));
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 200, alarm("once", "second"));  // instead
        Intent once = AlarmReceiver.got.poll(3, TimeUnit.SECONDS);
        log("alarm intent " + (once == null ? null : once.getStringExtra("text")));

        am.setRepeating(AlarmManager.RTC, System.currentTimeMillis() - 150_000, 60_000, alarm("again", "repeating"));
        Intent again = AlarmReceiver.got.poll(3, TimeUnit.SECONDS);
        log("alarm repeating count=" + (again == null ? -1 : again.getIntExtra(Intent.EXTRA_ALARM_COUNT, 0)));
        am.cancel(alarm("again", null));

        long morning = System.currentTimeMillis() + 3_600_000;
        am.setAlarmClock(new AlarmManager.AlarmClockInfo(morning, null), alarm("clock", null));
        log("alarm clock " + (am.getNextAlarmClock() != null && am.getNextAlarmClock().getTriggerTime() == morning));
        am.cancel(alarm("clock", null));
        log("alarm clock cancelled " + (am.getNextAlarmClock() == null) + " more=" + AlarmReceiver.got.size());

        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 60_000, alarm("kept", "never"));
        am.cancel(alarm("kept", null));
    }

    /** For the next run of the app: due when it starts, or soon after. */
    @Override
    protected void onDestroy() {
        getSystemService(AlarmManager.class).set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 1500, alarm("kept", "hello again"));
        super.onDestroy();
        log("destroyed");
    }

    private void biometrics() throws Exception {
        BiometricManager bm = getSystemService(BiometricManager.class);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        log("biometrics strong=" + bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) + " weak="
                + bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) + " passcode="
                + bm.canAuthenticate(BiometricManager.Authenticators.DEVICE_CREDENTIAL) + " secure=" + km.isDeviceSecure()
                + km.isKeyguardSecure() + " locked=" + km.isDeviceLocked());
    }

    private void prompts() throws Exception {
        LinkedBlockingQueue<String> said = new LinkedBlockingQueue<>();
        BiometricPrompt.AuthenticationCallback callback = new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) {
                said.add("succeeded by " + r.getAuthenticationType());
            }
            @Override public void onAuthenticationError(int code, CharSequence text) { said.add("error " + code); }
            @Override public void onAuthenticationFailed() { said.add("failed"); }
        };
        onMain(() -> new BiometricPrompt.Builder(this).setTitle("Open the vault").setSubtitle("of the test")
                .setNegativeButton("Use the password", getMainExecutor(), (d, w) -> said.add("password"))
                .build().authenticate(new CancellationSignal(), getMainExecutor(), callback));
        log("prompt " + said.poll(120, TimeUnit.SECONDS));
        onMain(() -> new BiometricPrompt.Builder(this).setTitle("Pay")
                .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build().authenticate(new CancellationSignal(), getMainExecutor(), callback));
        log("prompt with passcode " + said.poll(120, TimeUnit.SECONDS));
    }

    private static String at(Location l) {
        return l == null ? null : l.getProvider() + " " + Math.round(l.getLatitude() * 100) / 100.0 + ","
                + Math.round(l.getLongitude() * 100) / 100.0 + " accurate=" + (l.getAccuracy() > 0 && l.getAccuracy() < 200)
                + " recent=" + (Math.abs(System.currentTimeMillis() - l.getTime()) < 120_000)
                + (l.getElapsedRealtimeNanos() <= SystemClock.elapsedRealtimeNanos() ? "" : " IN THE FUTURE");
    }

    private void location() throws Exception {
        LocationManager lm = getSystemService(LocationManager.class);
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, l -> {}, Looper.getMainLooper());
                log("WRONG: location without the permission");
            } catch (SecurityException e) {
                log("location refused");
            }
            return;
        }
        log("location enabled=" + lm.isLocationEnabled() + " gps=" + lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                + " providers=" + lm.getProviders(true));
        log("location last " + at(lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)));
        LinkedBlockingQueue<Location> got = new LinkedBlockingQueue<>();
        LocationListener listener = got::add;
        onMain(() -> lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, listener));
        Location a = got.poll(30, TimeUnit.SECONDS), b = got.poll(20, TimeUnit.SECONDS);
        log("location updates " + at(a) + " more=" + (b != null && b.getTime() >= a.getTime()));
        lm.removeUpdates(listener);
        got.clear();
        Thread.sleep(600);
        log("location removed " + (got.size() == 0));
        CountDownLatch once = new CountDownLatch(1);
        lm.getCurrentLocation(LocationManager.FUSED_PROVIDER, null, getMainExecutor(), l -> {
            log("location current " + at(l));
            once.countDown();
        });
        if (!once.await(40, TimeUnit.SECONDS)) log("WRONG: no current location");
        lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0, 0, alarm("location", null));
        Intent i = AlarmReceiver.got.poll(30, TimeUnit.SECONDS);
        log("location intent " + at(i == null ? null : (Location) i.getParcelableExtra(LocationManager.KEY_LOCATION_CHANGED)));
        lm.removeUpdates(alarm("location", null));
    }

    private void geocoder() throws Exception {
        Geocoder g = new Geocoder(this, Locale.ENGLISH);
        List<Address> here = g.getFromLocation(41.3111, 69.2797, 1);
        log("geocoder " + Geocoder.isPresent() + " " + (here.isEmpty() ? null : here.get(0).getCountryCode() + ", "
                + here.get(0).getLocality() + ": " + here.get(0).getAddressLine(0)));
        // (Apple's maps know other places in some countries: one they have there.)
        if (here.isEmpty()) here = g.getFromLocation(30.6586, 104.0648, 1);
        if (!here.isEmpty()) log("geocoder says " + here.get(0));
        List<Address> named = g.getFromLocationName("Tashkent", 1);
        log("geocoder by name " + (named.isEmpty() ? null : Math.round(named.get(0).getLatitude()) + ","
                + Math.round(named.get(0).getLongitude())));
    }
}
