package dev.andropkg.test.signals;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/**
 * Linux signals and system calls as native code uses them: garbage collectors that stop threads (Unity,
 * Mono), Go's runtime, crash reporters (jni/signals).
 */
public class MainActivity extends Activity {
    static native String actions();
    static native String delivery();
    static native String world();
    static native String waiting();
    static native String faults();
    static native String context();
    static native String stacks();
    static native String locals();
    static native String timers();
    static native String smallStack();
    static native String calls(String dir);
    static native String memory(String dir);
    static native void reporter();
    static native void crash();

    private TextView text;

    private void log(String s) {
        Log.i("SignalsTest", "[signals] " + s);
        text.append(s + "\n");
    }

    private static int deep(int n) { return deep(n + 1) + 1; }

    /** Java's own faults still belong to ART, with the app's handlers behind its own. */
    private static String javaFaults() {
        String s = "", nothing = System.getProperty("andropkg.test.nothing");
        try { s += nothing.length(); } catch (NullPointerException e) { s += "null"; }
        try { s += deep(0); } catch (StackOverflowError e) { s += " overflow"; }
        return s;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        text = new TextView(this);
        text.setTextSize(9);
        setContentView(text);
        System.loadLibrary("signals");
        new Thread(() -> {
            String dir = getFilesDir().getPath();
            show("actions " + actions());
            show("delivery " + delivery());
            show("world " + world());
            show("waiting " + waiting());
            show("faults " + faults());
            show("java " + javaFaults());
            show("context " + context());
            show("stacks " + stacks());
            show("locals " + locals());
            show("timers " + timers());
            show("small stack " + smallStack());
            show("calls " + calls(dir));
            show("memory " + memory(dir));
            show("java " + javaFaults());
            show("done");
            if (System.getProperty("andropkg.test.crash") != null) {
                reporter();
                crash();
            }
        }).start();
    }

    private void show(String s) { runOnUiThread(() -> log(s)); }
}
