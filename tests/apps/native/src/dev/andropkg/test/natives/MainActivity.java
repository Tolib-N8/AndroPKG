package dev.andropkg.test.natives;

import android.app.Activity;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.TextView;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * What native code asks the platform itself (jni/natives/natives.c), and the sensors from both
 * sides. In the tests on the Mac a script moves the sensors (ANDROPKG_TEST_SENSORS); on a phone
 * they are the phone's own, and are checked against each other.
 */
public class MainActivity extends Activity implements SensorEventListener {
    static native String sensorList();
    static native void listen(int[] types, boolean callback);
    static native String heard();
    static native String frames();
    static native String fences();
    static native String pictures(String dir, byte[] gif);
    static native String fonts();
    static native String phone();
    static native String networks(long handle);
    static native String timers();
    static native String threads();
    static native String texts(String dir);
    static native String sockets(String dir);
    static native String system();

    private static final boolean PRETEND = System.getenv("ANDROPKG_TEST_SENSORS") != null;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<Integer, SensorEvent> last = new TreeMap<>();
    private final Map<Integer, Integer> counts = new TreeMap<>();
    private final StringBuilder accuracies = new StringBuilder();
    private SensorManager sensors;
    private TextView text;

    private void log(String s) {
        Log.i("NativeTest", "[native] " + s);
        text.append(s + "\n");
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        text = new TextView(this);
        text.setTextSize(9);
        setContentView(text);
        System.loadLibrary("natives");
        sensors = getSystemService(SensorManager.class);
        StringBuilder all = new StringBuilder();
        for (Sensor s : sensors.getSensorList(Sensor.TYPE_ALL)) {
            all.append(' ').append(s.getType()).append(s.isWakeUpSensor() ? "w" : "")
                    .append(s.getReportingMode() == Sensor.REPORTING_MODE_CONTINUOUS ? "" : "/" + s.getReportingMode());
        }
        log("java sensors" + all);
        log("native sensors " + sensorList());
        // One type at a slow rate from Java and at a fast one from native code: the fast one counts.
        for (int type : PRETEND ? new int[] {1, 2, 8, 11, 18, 19} : new int[] {1, 2, 3, 4, 9, 10, 11, 14, 15, 16, 20}) {
            Sensor s = sensors.getDefaultSensor(type);
            if (s != null) sensors.registerListener(this, s, PRETEND ? SensorManager.SENSOR_DELAY_NORMAL : SensorManager.SENSOR_DELAY_GAME);
        }
        listen(PRETEND ? new int[] {1, 11, 19} : new int[] {1, 11}, false);
        ui.postDelayed(this::heardSensors, 3000);
    }

    @Override public void onSensorChanged(SensorEvent e) {
        last.put(e.sensor.getType(), e);
        counts.merge(e.sensor.getType(), 1, Integer::sum);
    }
    @Override public void onAccuracyChanged(Sensor s, int accuracy) {
        accuracies.append(' ').append(s.getType()).append(':').append(accuracy);
    }

    private static String f(float... v) {
        StringBuilder s = new StringBuilder();
        for (float x : v) s.append(s.length() == 0 ? "" : ",").append(String.format(Locale.US, "%.2f", x));
        return s.toString();
    }

    private void heardSensors() {
        log("native heard " + heard());
        for (SensorEvent e : last.values()) {
            log("java heard " + e.sensor.getType() + " n=" + (PRETEND ? counts.get(e.sensor.getType()) : counts.get(e.sensor.getType()) > 50)
                    + " " + f(e.values) + " accuracy=" + e.accuracy);
        }
        log("accuracies" + accuracies);
        if (PRETEND) {  // someone who comes later learns what an on-change sensor says now
            sensors.registerListener(new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) { log("late listener " + f(e.values)); }
                @Override public void onAccuracyChanged(Sensor s, int accuracy) {}
            }, sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY), SensorManager.SENSOR_DELAY_NORMAL);
        } else {
            agree();
        }
        listen(new int[] {1}, true);
        ui.postDelayed(this::rest, 1200);
    }

    private float[] of(int type) { return last.containsKey(type) ? last.get(type).values : new float[6]; }

    /** A phone's sensors tell one story: the rotation vector takes gravity up and the field north. */
    private void agree() {
        float[] r = new float[9], g = of(Sensor.TYPE_GRAVITY), m = of(Sensor.TYPE_MAGNETIC_FIELD), a = of(1), l = of(10);
        for (int type : new int[] {Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR}) {
            SensorManager.getRotationMatrixFromVector(r, of(type));
            log("world by " + type + ": gravity " + f(times(r, g)) + " field " + f(times(r, m)));
        }
        SensorManager.getRotationMatrix(r, null, g, m);
        float[] byField = SensorManager.getOrientation(r, new float[3]), o = of(Sensor.TYPE_ORIENTATION);
        log("azimuth by field " + f((float) Math.toDegrees(byField[0]), (float) Math.toDegrees(byField[1]), (float) Math.toDegrees(byField[2]))
                + " orientation " + f(o[0], o[1], o[2]));
        log("acceleration " + f(a[0], a[1], a[2]) + " = gravity + linear " + f(g[0] + l[0], g[1] + l[1], g[2] + l[2]));
        float[] u = of(14);
        log("field " + f(m[0], m[1], m[2]) + " = raw - bias " + f(u[0] - u[3], u[1] - u[4], u[2] - u[5]));
    }

    private static float[] times(float[] r, float[] v) {
        return new float[] {r[0] * v[0] + r[1] * v[1] + r[2] * v[2], r[3] * v[0] + r[4] * v[1] + r[5] * v[2],
                r[6] * v[0] + r[7] * v[1] + r[8] * v[2]};
    }

    private void rest() {
        log("by callback " + heard());
        sensors.unregisterListener(this);
        log("frames " + frames());
        log("fences " + fences());
        log("pictures " + pictures(getCacheDir().getPath(), GIF));
        log("fonts " + fonts());
        log("phone " + phone());
        Network n = getSystemService(ConnectivityManager.class).getActiveNetwork();
        log("networks " + networks(n == null ? 0 : n.getNetworkHandle()));
        log("timers " + timers());
        log("threads " + threads());
        log("texts" + texts(getCacheDir().getPath()));
        log("sockets" + sockets(getCacheDir().getPath()));
        log("system " + system());
        log("done");
        if (System.getProperty("andropkg.test.autofinish") != null) finish();
    }

    /** 1x1, for ever: red for 50 ms, blue for 100 ms. */
    private static final byte[] GIF = {
        'G', 'I', 'F', '8', '9', 'a', 1, 0, 1, 0, (byte) 0x80, 0, 0, (byte) 0xFF, 0, 0, 0, 0, (byte) 0xFF,
        0x21, (byte) 0xFF, 11, 'N', 'E', 'T', 'S', 'C', 'A', 'P', 'E', '2', '.', '0', 3, 1, 0, 0, 0,
        0x21, (byte) 0xF9, 4, 4, 5, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x44, 1, 0,
        0x21, (byte) 0xF9, 4, 4, 10, 0, 0, 0, 0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4C, 1, 0, 0x3B};
}
