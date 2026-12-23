package dev.andropkg.system;

import android.os.IBinder;
import android.os.VibrationEffect;
import java.util.ArrayList;
import java.util.List;

/**
 * android.os.IVibratorManagerService: one vibrator, the iPhone's haptics. Waveforms become buzzes,
 * Android's ready effects and primitives taps. Views' performHapticFeedback comes here, too.
 */
final class VibratorImpl {
    static final VibratorImpl INSTANCE = new VibratorImpl();

    // android.hardware.vibrator.IVibrator
    private static final long CAP_AMPLITUDE_CONTROL = 1 << 2, CAP_COMPOSE_EFFECTS = 1 << 5;
    private static final int CLICK = 0, DOUBLE_CLICK = 1, TICK = 2, THUD = 3, POP = 4, HEAVY_CLICK = 5, TEXTURE_TICK = 21;

    private IBinder playing;

    public int[] getVibratorIds() { return present() ? new int[] {0} : new int[0]; }

    private static boolean present() { return Device.present() && Device.hasVibrator(); }

    public Object getVibratorInfo(int id) {
        if (!present() || id != 0) return null;
        Object b = Hidden.newInstance(Hidden.cls("android.os.VibratorInfo$Builder"), 0);
        Hidden.call(b, "setCapabilities", CAP_AMPLITUDE_CONTROL | CAP_COMPOSE_EFFECTS);
        Hidden.call(b, "setSupportedEffects", (Object) new int[] {CLICK, DOUBLE_CLICK, TICK, THUD, POP, HEAVY_CLICK, TEXTURE_TICK});
        for (int p = 1; p <= 8; p++) Hidden.call(b, "setSupportedPrimitive", p, primitiveMs(p));
        Hidden.call(b, "setCompositionSizeMax", 100);
        Hidden.call(b, "setPrimitiveDelayMax", 10000);
        return Hidden.call(b, "build");
    }

    public boolean isVibrating(int id) { return false; }

    // vibrate(int uid, int displayId, String opPkg, CombinedVibration, VibrationAttributes, String reason, IBinder token)
    public void vibrate(int uid, int displayId, String pkg, Object vibration, Object attributes, String reason, IBinder token) {
        VibrationEffect effect = present() ? effectOf(vibration) : null;
        if (effect == null) return;
        synchronized (this) {
            playing = token;
        }
        play(effect, 0);
    }

    /** A CombinedVibration's effect, for the one vibrator there is. */
    static VibrationEffect effectOf(Object vibration) {
        if (vibration == null) return null;
        String type = vibration.getClass().getName();
        if (type.endsWith("$Mono")) return (VibrationEffect) Hidden.call(vibration, "getEffect");
        Object effects = type.endsWith("$Stereo") ? Hidden.call(vibration, "getEffects") : null;  // (one each, or in turns: the first)
        if (!(effects instanceof android.util.SparseArray) || ((android.util.SparseArray<?>) effects).size() == 0) return null;
        return (VibrationEffect) ((android.util.SparseArray<?>) effects).valueAt(0);
    }

    public void cancelVibrate(int usageFilter, IBinder token) {
        synchronized (this) {
            if (playing != token && token != null) return;
            playing = null;
        }
        if (present()) Device.cancelVibration(0);
    }

    private static final class Events {
        final List<Float> v = new ArrayList<>();
        float at;  // s

        void tap(float strength, float sharpness) { add(0, 0, strength, sharpness); }
        void add(float kind, float length, float strength, float sharpness) {
            for (float x : new float[] {kind, at, length, Math.max(0, Math.min(1, strength)), sharpness}) v.add(x);
        }
    }

    /** On the iPhone (0) or a game controller. */
    static synchronized void play(VibrationEffect effect, int device) {
        Events e = new Events();
        List<?> segments = (List<?>) Hidden.call(effect, "getSegments");
        int repeat = (int) Hidden.call(effect, "getRepeatIndex");
        float loopFrom = 0;
        for (int i = 0; i < segments.size(); i++) {
            if (i == repeat) loopFrom = e.at;
            add(e, segments.get(i));
        }
        if (e.v.isEmpty()) return;
        float[] events = new float[e.v.size()];
        for (int i = 0; i < events.length; i++) events[i] = e.v.get(i);
        Device.vibrate(device, events, loopFrom, repeat >= 0 ? e.at : 0);
    }

    private static void add(Events e, Object segment) {
        String type = segment.getClass().getSimpleName();
        if (type.equals("StepSegment") || type.equals("RampSegment")) {
            float seconds = (long) Hidden.call(segment, "getDuration") / 1000f;
            float strength = (float) Hidden.call(segment, type.equals("StepSegment") ? "getAmplitude" : "getEndAmplitude");
            if (strength < 0) strength = 0.7f;  // VibrationEffect.DEFAULT_AMPLITUDE
            if (strength > 0 && seconds > 0) {
                // A motor hardly gets going in so little time: apps mean a tap.
                if (seconds <= 0.04f) e.tap(Math.max(strength, 0.4f), 0.5f);
                else e.add(1, seconds, strength, 0.3f);
            }
            e.at += seconds;
        } else if (type.equals("PrebakedSegment")) {
            int strength = (int) Hidden.call(segment, "getEffectStrength");  // light, medium, strong
            effect(e, (int) Hidden.call(segment, "getEffectId"), strength == 0 ? 0.7f : strength == 2 ? 1.2f : 1);
        } else if (type.equals("PrimitiveSegment")) {
            e.at += (int) Hidden.call(segment, "getDelay") / 1000f;
            primitive(e, (int) Hidden.call(segment, "getPrimitiveId"), (float) Hidden.call(segment, "getScale"));
        }
    }

    private static void effect(Events e, int id, float scale) {
        switch (id) {
            case TICK: e.tap(0.45f * scale, 0.8f); break;
            case TEXTURE_TICK: e.tap(0.3f * scale, 0.9f); break;
            case DOUBLE_CLICK:
                e.tap(0.7f * scale, 0.6f);
                e.at += 0.12f;
                e.tap(0.7f * scale, 0.6f);
                break;
            case THUD: case HEAVY_CLICK: e.tap(scale, 0.3f); break;
            default:
                if (id >= 6 && id <= 20) e.add(1, 1, 0.8f * scale, 0.4f);  // the ringtones
                else e.tap(0.7f * scale, 0.6f);
        }
        e.at += 0.02f;
    }

    private static int primitiveMs(int id) {
        switch (id) {  // VibrationEffect.Composition.PRIMITIVE_*
            case 2: return 100;  // THUD
            case 3: return 150;  // SPIN
            case 4: return 150;  // QUICK_RISE
            case 5: return 300;  // SLOW_RISE
            case 6: return 100;  // QUICK_FALL
            default: return 12;  // CLICK, TICK, LOW_TICK
        }
    }

    private static void primitive(Events e, int id, float scale) {
        float seconds = primitiveMs(id) / 1000f;
        switch (id) {
            case 0: return;
            case 1: e.tap(0.7f * scale, 0.6f); break;
            case 2: e.tap(scale, 0.1f); break;
            case 7: e.tap(0.45f * scale, 0.8f); break;
            case 8: e.tap(0.45f * scale, 0.2f); break;
            default: e.add(1, seconds, 0.6f * scale, 0.5f);
        }
        e.at += seconds;
    }

    /** View.performHapticFeedback (IWindowSession), by HapticFeedbackConstants as PhoneWindowManager maps them. */
    boolean feedback(int constant) {
        if (!present()) return false;
        int effect;
        switch (constant) {
            case 0: case 10001: case 10002: effect = HEAVY_CLICK; break;  // LONG_PRESS
            case 1: case 3: case 12: case 16: case 25: effect = CLICK; break;  // VIRTUAL_KEY, KEYBOARD_TAP, GESTURE_START, CONFIRM
            case 17: effect = DOUBLE_CLICK; break;  // REJECT
            case 9: case 27: effect = TEXTURE_TICK; break;  // TEXT_HANDLE_MOVE, SEGMENT_FREQUENT_TICK
            case 4: case 5: case 6: case 7: case 8: case 13: case 21: case 22: case 23: case 24: case 26:
                effect = TICK; break;
            default: return false;
        }
        Events e = new Events();
        effect(e, effect, 1);
        float[] events = new float[e.v.size()];
        for (int i = 0; i < events.length; i++) events[i] = e.v.get(i);
        Device.vibrate(0, events, 0, 0);
        return true;
    }
}
