package dev.andropkg.system;

import android.content.Intent;
import android.os.BatteryManager;
import android.os.IBinder;
import android.view.WindowManager;
import java.util.HashMap;
import java.util.Map;

/**
 * Power: android.os.IPowerManager (wake locks, power saving), what windows ask of the screen, and
 * the battery (ACTION_BATTERY_CHANGED, BatteryManager).
 */
final class PowerImpl {
    static final PowerImpl INSTANCE = new PowerImpl();

    private static final int LEVEL_MASK = 0xffff, PARTIAL = 1, SCREEN_DIM = 6, SCREEN_BRIGHT = 10, FULL = 26, PROXIMITY = 32;

    private final Map<IBinder, Integer> locks = new HashMap<>();  // -> level
    private boolean windowKeepsOn, screenOn, proximity;
    private float brightness = -1;
    private int[] told;  // the last battery broadcast's

    // ---- android.os.IPowerManager

    public boolean isInteractive() { return true; }
    public boolean isDisplayInteractive(int displayId) { return true; }
    public boolean isPowerSaveMode() { return power()[3] != 0; }
    public Object getPowerSaveState(int service) {
        boolean on = isPowerSaveMode();
        Object b = Hidden.newInstance(Hidden.cls("android.os.PowerSaveState$Builder"));
        Hidden.call(b, "setBatterySaverEnabled", on);
        Hidden.call(b, "setGlobalBatterySaverEnabled", on);
        return Hidden.call(b, "build");
    }
    public boolean isWakeLockLevelSupported(int level) {
        return level == PARTIAL || level == SCREEN_DIM || level == SCREEN_BRIGHT || level == FULL || level == PROXIMITY;
    }
    public float getBrightnessConstraint(int constraint) { return constraint == 0 ? 0f : constraint == 1 ? 1f : 0.5f; }

    public void acquireWakeLock(IBinder lock, int flags, String tag, String pkg, android.os.WorkSource ws, String history,
            int displayId, Object callback) {
        synchronized (this) {
            locks.put(lock, flags & LEVEL_MASK);
        }
        update();
    }
    public void acquireWakeLockAsync(IBinder lock, int flags, String tag, String pkg, android.os.WorkSource ws, String history) {
        acquireWakeLock(lock, flags, tag, pkg, ws, history, 0, null);
    }
    public void acquireWakeLockWithUid(IBinder lock, int flags, String tag, String pkg, int uid, int displayId, Object callback) {
        acquireWakeLock(lock, flags, tag, pkg, null, null, displayId, callback);
    }
    public void releaseWakeLock(IBinder lock, int flags) {
        synchronized (this) {
            locks.remove(lock);
        }
        update();
    }
    public void releaseWakeLockAsync(IBinder lock, int flags) { releaseWakeLock(lock, flags); }

    // ---- the screen

    /** What the visible windows ask for: FLAG_KEEP_SCREEN_ON, screenBrightness (< 0: the user's). */
    void windows(Iterable<WindowManager.LayoutParams> visible) {
        boolean keep = false;
        float bright = -1;
        for (WindowManager.LayoutParams a : visible) {
            keep |= (a.flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0;
            if (a.screenBrightness >= 0) bright = Math.min(1, a.screenBrightness);
        }
        boolean changed;
        synchronized (this) {
            windowKeepsOn = keep;
            changed = bright != brightness;
            brightness = bright;
        }
        update();
        if (changed && Device.present()) Device.brightness(bright);
    }

    /** iOS keeps an app's brightness: the user's comes back while the app is not in front. */
    void hostVisible(boolean visible) {
        if (brightness >= 0 && Device.present()) Device.brightness(visible ? brightness : -1);
    }

    private synchronized void update() {
        HostBridge.keepRunning("wake lock", locks.containsValue(PARTIAL));
        if (!Device.present()) return;
        boolean on = windowKeepsOn, near = false;
        for (int level : locks.values()) {
            on |= level == SCREEN_DIM || level == SCREEN_BRIGHT || level == FULL;
            near |= level == PROXIMITY;
        }
        if (on != screenOn) Device.keepScreenOn(screenOn = on);
        if (near != proximity) Device.proximity(proximity = near);
    }

    // ---- the battery

    private static int[] power() { return Device.present() ? Device.power() : new int[] {-1, 0, 0, 0, 0}; }

    private final java.util.List<Runnable> watchers = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Runs `r` whenever the battery's state has changed. */
    void watch(Runnable r) { watchers.add(r); }
    /** (Yes where the battery is unknown.) */
    boolean charging() {
        int[] p = power();
        return p[0] < 0 || p[1] != 0;
    }

    void startBattery(Broadcasts broadcasts) {
        broadcasts.putSticky(battery(power()));
        if (!Device.present()) return;
        Device.onBattery.add(() -> {
            int[] p = power();
            boolean plugged, saving;
            synchronized (this) {
                if (java.util.Arrays.equals(p, told)) return;
                plugged = told != null && told[1] != p[1];
                saving = told != null && told[3] != p[3];
                told = p;
            }
            broadcasts.send(battery(p), true, null);
            for (Runnable r : watchers) r.run();
            if (plugged) broadcasts.send(new Intent(p[1] != 0 ? Intent.ACTION_POWER_CONNECTED : Intent.ACTION_POWER_DISCONNECTED), false, null);
            if (saving) broadcasts.send(new Intent("android.os.action.POWER_SAVE_MODE_CHANGED"), false, null);
        });
    }

    private static int status(int[] p) {
        return p[0] < 0 ? BatteryManager.BATTERY_STATUS_UNKNOWN : p[2] != 0 ? BatteryManager.BATTERY_STATUS_FULL
                : p[1] != 0 ? BatteryManager.BATTERY_STATUS_CHARGING : BatteryManager.BATTERY_STATUS_DISCHARGING;
    }

    private static Intent battery(int[] p) {
        int level = p[0] < 0 ? 50 : p[0];
        return new Intent(Intent.ACTION_BATTERY_CHANGED)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_REPLACE_PENDING)
                .putExtra(BatteryManager.EXTRA_STATUS, status(p))
                .putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
                .putExtra(BatteryManager.EXTRA_PRESENT, true)
                .putExtra(BatteryManager.EXTRA_LEVEL, level)
                .putExtra(BatteryManager.EXTRA_BATTERY_LOW, level <= 15 && p[1] == 0)
                .putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_PLUGGED, p[1] != 0 ? BatteryManager.BATTERY_PLUGGED_USB : 0)
                .putExtra(BatteryManager.EXTRA_VOLTAGE, 3900)
                .putExtra(BatteryManager.EXTRA_TEMPERATURE, 280)
                .putExtra(BatteryManager.EXTRA_TECHNOLOGY, "Li-ion");
    }

    /** android.os.IBatteryPropertiesRegistrar */
    static final class Properties {
        public int getProperty(int id, Object property) {
            int[] p = power();
            long v = Long.MIN_VALUE;
            if (id == BatteryManager.BATTERY_PROPERTY_CAPACITY && p[0] >= 0) v = p[0];
            if (id == BatteryManager.BATTERY_PROPERTY_STATUS) v = status(p);
            Hidden.call(property, "setLong", v);
            return v == Long.MIN_VALUE ? -1 : 0;
        }
    }

    /** com.android.internal.app.IBatteryStats */
    static final class Stats {
        public boolean isCharging() { return power()[1] != 0; }
        public long computeChargeTimeRemaining() { return -1; }
    }

    /** android.os.IDeviceIdleController: nothing here is held back by Doze. */
    static final class Idle {
        public boolean isPowerSaveWhitelistApp(String name) { return true; }
        public boolean isPowerSaveWhitelistExceptIdleApp(String name) { return true; }
    }

    /** android.os.IThermalService */
    static final class Thermal {
        private static final int[] STATUS = {0, 1, 3, 4};  // nominal, fair, serious, critical -> NONE, LIGHT, SEVERE, CRITICAL
        public int getCurrentThermalStatus() { return STATUS[Math.min(Math.max(power()[4], 0), 3)]; }
        public float getThermalHeadroom(int seconds) { return Float.NaN; }
    }
}
