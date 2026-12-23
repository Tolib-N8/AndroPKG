package dev.andropkg.system;

import android.os.IBinder;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * android.hardware.input.IInputManager: the input devices an app can see. The screen and the
 * virtual keyboard (KeyCharacterMap.VIRTUAL_KEYBOARD: the IME's KeyEvents and
 * KeyCharacterMap.load(-1) need it) are always there; a keyboard and a mouse or trackpad when the
 * iPhone has one (HostSettings: "kbd", "mouse"); game controllers as the host tells of them
 * (runtime/graphics/window_jni.cc andropkg_input_device). The ids are window_jni.cc's, too.
 */
final class InputManagerImpl {
    static final InputManagerImpl INSTANCE = new InputManagerImpl();
    private static final String TAG = "andropkg";

    static final int SCREEN = 2, KEYBOARD = 3, MOUSE = 4;
    private static final int GAMEPAD_SOURCES = InputDevice.SOURCE_JOYSTICK | InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_KEYBOARD;
    private static final int[] GAMEPAD_KEYS = {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_START,
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_MODE};

    /** One device, and what the host said of it. */
    private static final class Entry {
        private InputDevice device;
        int generation;
        Map<String, String> about = new HashMap<>();

        boolean gamepad() { return "gamepad".equals(about.get("kind")); }

        /** (Not before it is asked for: the settings come before the display is there.) */
        InputDevice device(int id) {
            if (device == null) device = build(id, this);
            return device;
        }
    }

    private final TreeMap<Integer, Entry> devices = new TreeMap<>();
    private final List<Object> listeners = new ArrayList<>();
    private int generation;

    private InputManagerImpl() {
        add(KeyCharacterMap.VIRTUAL_KEYBOARD, new HashMap<>());
        add(SCREEN, new HashMap<>());
    }

    // ---- they come and go ----

    private void add(int id, Map<String, String> about) {
        Entry e = new Entry();
        e.about = about;
        e.generation = ++generation;
        devices.put(id, e);
    }

    private static InputDevice build(int id, Entry e) {
        Object b = Hidden.newInstance(Hidden.cls("android.view.InputDevice$Builder"));
        Hidden.call(b, "setId", id);
        Hidden.call(b, "setGeneration", e.generation);
        // (Virtual.kcm, as Generic.kcm a US keyboard. Text typed into an editor comes from iOS, in the user's layout.)
        Hidden.call(b, "setKeyCharacterMap", Hidden.callStatic(KeyCharacterMap.class, "obtainEmptyMap", KeyCharacterMap.VIRTUAL_KEYBOARD));
        String name = "Virtual", descriptor = "andropkg-virtual-keyboard";
        int sources = InputDevice.SOURCE_KEYBOARD, type = InputDevice.KEYBOARD_TYPE_ALPHABETIC;
        if (id == SCREEN) {
            name = "Touchscreen";
            descriptor = "andropkg-screen";
            sources = InputDevice.SOURCE_TOUCHSCREEN;
            type = InputDevice.KEYBOARD_TYPE_NONE;
            DisplayManagerImpl d = WindowManagerImpl.display;
            float w = Math.min(d.width, d.height), h = Math.max(d.width, d.height);
            range(b, MotionEvent.AXIS_X, sources, 0, w - 1);
            range(b, MotionEvent.AXIS_Y, sources, 0, h - 1);
            range(b, MotionEvent.AXIS_PRESSURE, sources, 0, 1);
            range(b, MotionEvent.AXIS_SIZE, sources, 0, 1);
        } else if (id == KEYBOARD) {
            name = "Keyboard";
            descriptor = "andropkg-keyboard";
            Hidden.call(b, "setExternal", true);
        } else if (id == MOUSE) {
            name = "Mouse";
            descriptor = "andropkg-mouse";
            sources = InputDevice.SOURCE_MOUSE;
            type = InputDevice.KEYBOARD_TYPE_NONE;
            Hidden.call(b, "setExternal", true);
            range(b, MotionEvent.AXIS_X, sources, 0, WindowManagerImpl.display.width - 1);
            range(b, MotionEvent.AXIS_Y, sources, 0, WindowManagerImpl.display.height - 1);
            range(b, MotionEvent.AXIS_VSCROLL, sources, -1, 1);
            range(b, MotionEvent.AXIS_HSCROLL, sources, -1, 1);
        } else if (e.gamepad()) {
            name = e.about.getOrDefault("name", "Controller");
            // (The same one again has the same descriptor: apps keep a player's settings by it.)
            descriptor = "andropkg-gamepad-" + Integer.toHexString((name + e.about.get("vendor") + e.about.get("product")).hashCode())
                    + "-" + number(e, "number", 1);
            sources = GAMEPAD_SOURCES;
            type = InputDevice.KEYBOARD_TYPE_NON_ALPHABETIC;
            Hidden.call(b, "setExternal", true);
            Hidden.call(b, "setVendorId", number(e, "vendor", 0));
            Hidden.call(b, "setProductId", number(e, "product", 0));
            Hidden.call(b, "setControllerNumber", number(e, "number", 1));
            Hidden.call(b, "setHasVibrator", e.about.containsKey("rumble"));
            Hidden.call(b, "setHasBattery", e.about.containsKey("battery"));
            for (int axis : new int[] {MotionEvent.AXIS_X, MotionEvent.AXIS_Y, MotionEvent.AXIS_Z, MotionEvent.AXIS_RZ,
                    MotionEvent.AXIS_HAT_X, MotionEvent.AXIS_HAT_Y}) {
                range(b, axis, InputDevice.SOURCE_JOYSTICK, -1, 1);
            }
            for (int axis : new int[] {MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_BRAKE, MotionEvent.AXIS_GAS}) {
                range(b, axis, InputDevice.SOURCE_JOYSTICK, 0, 1);
            }
        }
        Hidden.call(b, "setName", name);
        Hidden.call(b, "setDescriptor", descriptor);
        Hidden.call(b, "setSources", sources);
        Hidden.call(b, "setKeyboardType", type);
        return (InputDevice) Hidden.call(b, "build");
    }

    private static void range(Object builder, int axis, int source, float min, float max) {
        Hidden.call(builder, "addMotionRange", axis, source, min, max, 0f, 0f, 0f);
    }

    private static int number(Entry e, String what, int otherwise) {
        String v = e.about.get(what);
        return v == null ? otherwise : Integer.parseInt(v);
    }

    /** There is a keyboard, or a mouse, or there is none any more. */
    void present(int id, boolean there) {
        synchronized (this) {
            if (there == devices.containsKey(id)) return;
            if (there) add(id, new HashMap<>());
            else devices.remove(id);
        }
        tell(id, there);
    }

    /** "id=10 kind=gamepad vendor=1118 product=736 battery=80 rumble=1 name=Xbox Wireless Controller"; "id=10": gone. */
    void changed(String description) {
        Map<String, String> about = new HashMap<>();
        int name = description.indexOf("name=");
        if (name >= 0) {
            about.put("name", description.substring(name + 5));
            description = description.substring(0, name);
        }
        for (String s : description.trim().split(" ")) {
            int eq = s.indexOf('=');
            if (eq > 0) about.put(s.substring(0, eq), s.substring(eq + 1));
        }
        int id = Integer.parseInt(about.get("id"));
        synchronized (this) {
            if (about.containsKey("kind")) {
                Entry old = devices.get(id);
                if (old != null && sameButBattery(old.about, about)) {
                    old.about = about;  // (its battery: nobody is told, whoever asks gets it)
                    return;
                }
                add(id, about);
            } else if (devices.remove(id) == null) {
                return;
            }
        }
        tell(id, about.containsKey("kind"));
    }

    private static boolean sameButBattery(Map<String, String> a, Map<String, String> b) {
        Map<String, String> x = new HashMap<>(a), y = new HashMap<>(b);
        for (String k : new String[] {"battery", "charging"}) {
            if (x.containsKey(k) != y.containsKey(k) && k.equals("battery")) return false;
            x.remove(k);
            y.remove(k);
        }
        return x.equals(y);
    }

    private void tell(int id, boolean there) {
        int[] idsAndGenerations;
        Object[] told;
        synchronized (this) {
            Entry e = devices.get(id);
            Log.i(TAG, "input device " + id + (there ? ": " + e.device(id).getName() : " is gone"));
            idsAndGenerations = new int[devices.size() * 2];
            int i = 0;
            for (Map.Entry<Integer, Entry> d : devices.entrySet()) {
                idsAndGenerations[i++] = d.getKey();
                idsAndGenerations[i++] = d.getValue().generation;
            }
            told = listeners.toArray();
        }
        for (Object l : told) Hidden.call(l, "onInputDevicesChanged", (Object) idsAndGenerations);
    }

    /** What a key that no view wanted does instead: its code, and its meta state << 32; 0: nothing. */
    static long fallback(int device, int keyCode, int meta) {
        // (Escape goes back, as it did until Android 13: an iPhone has no other key for it.)
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && KeyEvent.metaStateHasNoModifiers(meta)) return KeyEvent.KEYCODE_BACK;
        KeyCharacterMap map = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        Object action = Hidden.call(map, "getFallbackAction", keyCode, meta);
        if (action == null) return 0;
        int code = (int) Hidden.getField(action, "keyCode"), state = (int) Hidden.getField(action, "metaState");
        if (code == KeyEvent.KEYCODE_HOME) return 0;  // (iOS's own)
        return code | (long) state << 32;
    }

    // ---- IInputManager ----

    public synchronized Object getInputDevice(int id) {
        Entry e = devices.get(id);
        return e == null ? null : e.device(id);
    }

    public synchronized int[] getInputDeviceIds() {
        int[] ids = new int[devices.size()];
        int i = 0;
        for (int id : devices.keySet()) ids[i++] = id;
        return ids;
    }

    public synchronized boolean isInputDeviceEnabled(int id) { return devices.containsKey(id); }
    public int isInTabletMode() { return 0; }  // SWITCH_STATE_OFF
    public int isMicMuted() { return 0; }

    public synchronized void registerInputDevicesChangedListener(Object listener) { listeners.add(listener); }

    /** For InputDevice.hasKeys, and KeyCharacterMap.deviceHasKeys (-1: any device). */
    public synchronized boolean hasKeys(int id, int sourceMask, int[] keyCodes, boolean[] there) {
        for (Map.Entry<Integer, Entry> d : devices.entrySet()) {
            if (id >= 0 && d.getKey() != id) continue;
            for (int i = 0; i < keyCodes.length; i++) {
                if (d.getKey() == KEYBOARD) {
                    int k = keyCodes[i];
                    there[i] |= k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9 || k >= KeyEvent.KEYCODE_DPAD_UP && k <= KeyEvent.KEYCODE_DPAD_RIGHT
                            || k >= KeyEvent.KEYCODE_A && k <= KeyEvent.KEYCODE_PLUS && k != KeyEvent.KEYCODE_SYM && k != KeyEvent.KEYCODE_EXPLORER
                                    && k != KeyEvent.KEYCODE_ENVELOPE && k != KeyEvent.KEYCODE_NUM && k != KeyEvent.KEYCODE_HEADSETHOOK
                                    && k != KeyEvent.KEYCODE_FOCUS
                            || k >= KeyEvent.KEYCODE_ESCAPE && k <= KeyEvent.KEYCODE_FORWARD_DEL || k == KeyEvent.KEYCODE_CTRL_LEFT
                            || k == KeyEvent.KEYCODE_CTRL_RIGHT || k >= KeyEvent.KEYCODE_F1 && k <= KeyEvent.KEYCODE_F12;
                } else if (d.getValue().gamepad()) {
                    for (int k : GAMEPAD_KEYS) there[i] |= k == keyCodes[i];
                }
            }
        }
        return true;
    }

    public int getKeyCodeForKeyLocation(int device, int keyCode) { return keyCode; }

    public Object getBatteryState(int id) {
        Object s = Hidden.newInstance(Hidden.cls("android.hardware.input.IInputDeviceBatteryState"));
        Entry e;
        synchronized (this) {
            e = devices.get(id);
        }
        boolean there = e != null && e.about.containsKey("battery");
        Hidden.setField(s, "deviceId", id);
        Hidden.setField(s, "updateTime", SystemClock.uptimeMillis());
        Hidden.setField(s, "isPresent", there);
        Hidden.setField(s, "status", !there ? 1 /* BATTERY_STATUS_UNKNOWN */ : e.about.containsKey("charging") ? 2 : 3 /* DISCHARGING */);
        Hidden.setField(s, "capacity", there ? number(e, "battery", 0) / 100f : Float.NaN);
        return s;
    }

    // ---- a controller's rumble ----

    public synchronized int[] getVibratorIds(int id) {
        Entry e = devices.get(id);
        return e != null && e.about.containsKey("rumble") ? new int[] {0} : new int[0];
    }

    public void vibrate(int id, VibrationEffect effect, IBinder token) {
        if (getVibratorIds(id).length > 0) VibratorImpl.play(effect, id);
    }

    public void vibrateCombined(int id, Object vibration, IBinder token) {
        VibrationEffect effect = VibratorImpl.effectOf(vibration);
        if (effect != null) vibrate(id, effect, token);
    }

    public void cancelVibrate(int id, IBinder token) {
        if (getVibratorIds(id).length > 0) Device.cancelVibration(id);
    }

    public boolean isVibrating(int id) { return false; }
    public Object getSensorList(int id) { return java.lang.reflect.Array.newInstance(Hidden.cls("android.hardware.input.InputSensorInfo"), 0); }
    public List<?> getLights(int id) { return new ArrayList<>(); }
}
