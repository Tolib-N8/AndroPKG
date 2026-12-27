package dev.andropkg.test.refresh;

import android.app.Activity;
import android.graphics.Canvas;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * How many pictures a second the display shows: what it is said to do, and how often frames come. The window
 * asks for less (preferredRefreshRate, preferredDisplayModeId), then a surface (Surface.setFrameRate), then
 * the phone changes to low power mode and back, which the test script does once this has said "ready".
 */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, DisplayManager.DisplayListener {
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();
    private Surface surface;
    private int told;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        SurfaceView v = new SurfaceView(this);
        v.getHolder().addCallback(this);
        setContentView(v);
        getSystemService(DisplayManager.class).registerDisplayListener(this, null);
        measure("at first");
        step("window wants 60", () -> window(60, 0));
        step("window wants mode 2", () -> window(0, 2));
        step("window wants mode 1", () -> window(0, 1));
        step("window wants nothing", () -> window(0, 0));
        step("surface wants 60", () -> surface(60, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT));
        step("a film of 24", () -> surface(24, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE));
        step("surface wants 30", () -> surface(30, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT));
        step("surface wants nothing", () -> surface(0, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT));
        steps.add(() -> log("ready"));
    }

    private static void log(String s) { Log.i("RefreshTest", "[refresh] " + s); }

    private void step(String name, Runnable change) {
        steps.add(() -> {
            change.run();
            measure(name);
        });
    }

    private void window(float hz, int mode) {
        WindowManager.LayoutParams a = getWindow().getAttributes();
        a.preferredRefreshRate = hz;
        a.preferredDisplayModeId = mode;
        getWindow().setAttributes(a);
    }

    private void surface(float hz, int compatibility) {
        surface.setFrameRate(hz, compatibility);
        Canvas c = surface.lockCanvas(null);
        c.drawColor(0xff204060);
        surface.unlockCanvasAndPost(c);
    }

    /** Half of 40 frames come at least so soon after the one before; the first few are the old rate's. */
    private void measure(String name) {
        final long[] before = {0};
        final List<Long> took = new ArrayList<>();
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            int frames;
            @Override public void doFrame(long time) {
                if (++frames > 10) took.add(time - before[0]);
                before[0] = time;
                if (frames < 50) {
                    Choreographer.getInstance().postFrameCallback(this);
                    return;
                }
                Collections.sort(took);
                say(name, 1e9 / took.get(took.size() / 2));
                Runnable next = steps.poll();
                if (next != null) next.run();
            }
        });
    }

    private void say(String name, double hz) {
        Display d = getDisplay();
        StringBuilder modes = new StringBuilder();
        for (Display.Mode m : d.getSupportedModes()) modes.append(' ').append(m.getModeId()).append('=').append(Math.round(m.getRefreshRate()));
        log(String.format(Locale.US, "%s: %.0f frames, display %.0f mode %d of%s", name, hz, d.getRefreshRate(),
                d.getMode().getModeId(), modes));
    }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {}
    @Override public void onDisplayChanged(int id) {
        told++;
        if (steps.isEmpty()) measure("told " + told);
    }

    @Override public void surfaceCreated(SurfaceHolder h) { surface = h.getSurface(); }
    @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) {}
}
