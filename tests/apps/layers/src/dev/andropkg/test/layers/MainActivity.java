package dev.andropkg.test.layers;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Layers of an app's own, made with SurfaceControl and (jni/layers/layers.c) ASurfaceControl on a
 * SurfaceView and on the window. Each check has a cell of 200 x 200 pixels on the view; the test
 * script looks at the screen's pixels.
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    static {
        System.loadLibrary("layers");
    }

    static native void halves(HardwareBuffer b, int top, int bottom);
    static native String nativeLayers(Surface parent, int x, int y);
    static native String later(Surface parent, int x, int y);
    static native String fromJava(SurfaceControl control, SurfaceControl.Transaction transaction, int x, int y);

    private static final long USAGE = HardwareBuffer.USAGE_CPU_READ_OFTEN | HardwareBuffer.USAGE_CPU_WRITE_OFTEN
            | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE;
    private static final int RED = 0xffff0000, GREEN = 0xff00ff00, BLUE = 0xff0000ff, YELLOW = 0xffffff00,
            GREY = 0xff404040;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SurfaceView view;
    private boolean started;

    private void log(String s) { Log.i("LayersTest", "[layers] " + s); }

    private interface Step { String run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("LayersTest", "[layers] " + name + ": " + t, t);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(1000, 1000));
        root.setOnClickListener(v -> dialogs(0));  // (once the script has looked at the pixels)
        setContentView(root);
    }

    @Override public void surfaceCreated(SurfaceHolder h) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) {}
    @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        Canvas c = h.lockCanvas();
        c.drawColor(GREY);
        h.unlockCanvasAndPost(c);
        if (started) return;
        started = true;
        new Thread(this::run).start();
    }

    private SurfaceControl layer(String name, SurfaceControl parent) {
        return new SurfaceControl.Builder().setName(name).setParent(parent).build();
    }
    private static HardwareBuffer buffer(int w, int h, int top, int bottom) {
        HardwareBuffer b = HardwareBuffer.create(w, h, HardwareBuffer.RGBA_8888, 1, USAGE);
        halves(b, top, bottom);
        return b;
    }

    private void run() {
        SurfaceControl parent = view.getSurfaceControl();
        int[] at = new int[2];
        view.getLocationOnScreen(at);
        log("view at " + at[0] + "," + at[1] + " " + view.getWidth() + "x" + view.getHeight());

        // Drawn on a canvas, half transparent: blue over the view's grey. (0, 0)
        step("canvas", () -> {
            SurfaceControl sc = new SurfaceControl.Builder().setName("canvas").setParent(parent)
                    .setBufferSize(160, 160).setFormat(PixelFormat.TRANSLUCENT).build();
            Surface s = new Surface(sc);
            Canvas c = s.lockCanvas(null);
            String size = c.getWidth() + "x" + c.getHeight();
            c.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR);
            c.drawRect(0, 0, 160, 80, paint(BLUE));
            s.unlockCanvasAndPost(c);
            new SurfaceControl.Transaction().setPosition(sc, 20, 20).setAlpha(sc, 0.5f).setVisibility(sc, true).apply();
            return size + " valid=" + sc.isValid() + " " + s.isValid();
        });
        // A buffer, moved and twice as large. (1, 0)
        step("buffer", () -> {
            SurfaceControl sc = layer("buffer", parent);
            HardwareBuffer b = buffer(80, 80, RED, GREEN);
            CountDownLatch committed = new CountDownLatch(1);
            new SurfaceControl.Transaction().setBuffer(sc, b).setPosition(sc, 220, 20).setScale(sc, 2, 2)
                    .setVisibility(sc, true).addTransactionCommittedListener(Runnable::run, committed::countDown).apply();
            b.close();
            return "committed=" + committed.await(2, TimeUnit.SECONDS);
        });
        // The lower part of a buffer, turned clockwise, over a place of another size. (2, 0)
        step("geometry", () -> {
            SurfaceControl sc = layer("geometry", parent);
            HardwareBuffer b = buffer(80, 80, RED, GREEN);
            new SurfaceControl.Transaction().setBuffer(sc, b)
                    .setGeometry(sc, new Rect(0, 20, 80, 80), new Rect(420, 20, 580, 180), Surface.ROTATION_90)
                    .setVisibility(sc, true).apply();
            return "";
        });
        // Buffers come back when they are not shown any more. (3, 0)
        step("released", () -> {
            SurfaceControl sc = layer("released", parent);
            AtomicInteger back = new AtomicInteger();
            HardwareBuffer one = buffer(160, 160, RED, RED), two = buffer(160, 160, YELLOW, BLUE);
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            t.setBuffer(sc, one, null, fence -> back.addAndGet(fence.isValid() ? 100 : 1));
            t.setPosition(sc, 620, 20).setVisibility(sc, true).apply();
            Thread.sleep(100);
            int before = back.get();
            t.setBuffer(sc, two, null, fence -> back.addAndGet(10)).apply();
            for (int i = 0; i < 100 && back.get() == before; i++) Thread.sleep(10);
            return before + " " + back.get();
        });
        // Which is over which: yellow (1) under blue (2), though made later; red (-1) under the view's
        // own picture, where nothing is to be seen of it. (4, 0)
        step("order", () -> {
            SurfaceControl group = layer("group", parent);
            SurfaceControl blue = layer("blue", group), yellow = layer("yellow", group), red = layer("red", parent);
            new SurfaceControl.Transaction().setPosition(group, 820, 20).setLayer(group, 5)
                    .setBuffer(blue, buffer(80, 80, BLUE, BLUE)).setLayer(blue, 2).setPosition(blue, 40, 40)
                    .setBuffer(yellow, buffer(160, 160, YELLOW, YELLOW)).setLayer(yellow, 1).setCrop(yellow, new Rect(0, 0, 120, 160))
                    .setBuffer(red, buffer(200, 200, RED, RED)).setLayer(red, -1).setPosition(red, 800, 0)
                    .setVisibility(group, true).setVisibility(blue, true).setVisibility(yellow, true).setVisibility(red, true)
                    .apply();
            return "";
        });
        // Nothing shows before apply(); merged with another one it does; what is let go of stays with its
        // parent, what is taken out does not. (0, 1), (1, 1)
        step("transactions", () -> {
            SurfaceControl merged = layer("merged", parent), kept = layer("kept", parent), gone = layer("gone", parent),
                    never = layer("never", parent);
            SurfaceControl.Transaction a = new SurfaceControl.Transaction(), b = new SurfaceControl.Transaction(),
                    c = new SurfaceControl.Transaction();
            a.setBuffer(merged, buffer(160, 160, RED, RED)).setPosition(merged, 20, 220).setVisibility(merged, true);
            b.setBuffer(kept, buffer(160, 80, GREEN, GREEN)).setPosition(kept, 220, 220).setVisibility(kept, true);
            b.setBuffer(gone, buffer(160, 80, RED, RED)).setPosition(gone, 220, 300).setVisibility(gone, true);
            c.setBuffer(never, buffer(200, 200, RED, RED)).setPosition(never, 200, 200).setVisibility(never, true).setLayer(never, 9);
            b.merge(a);
            b.apply();
            c.close();
            Thread.sleep(50);
            new SurfaceControl.Transaction().reparent(gone, null).apply();
            kept.release();
            gone.release();
            return "valid=" + kept.isValid() + " " + merged.isValid();
        });
        step("native", () -> nativeLayers(view.getHolder().getSurface(), 400, 200));
        step("later", () -> later(view.getHolder().getSurface(), 800, 200));
        step("from java", () -> {
            SurfaceControl sc = layer("java", parent);
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            String s = fromJava(sc, t, 0, 400);
            t.setVisibility(sc, true).apply();
            return s;
        });
        // On the window itself, over its views. (its lower part)
        step("window", () -> {
            SurfaceControl sc = new SurfaceControl.Builder().setName("over all").setBufferSize(200, 200).build();
            CountDownLatch done = new CountDownLatch(1);
            Surface s = new Surface(sc);
            Canvas c = s.lockCanvas(null);
            c.drawColor(BLUE);
            s.unlockCanvasAndPost(c);
            runOnUiThread(() -> {
                SurfaceControl.Transaction t = getWindow().getRootSurfaceControl().buildReparentTransaction(sc);
                t.setPosition(sc, 100, 1100).setLayer(sc, 1).setVisibility(sc, true);
                log("on draw: " + getWindow().getRootSurfaceControl().applyTransactionOnDraw(t));
                view.invalidate();
                done.countDown();
            });
            return "" + done.await(2, TimeUnit.SECONDS);
        });
        log("shown");
    }

    // Windows that come and go must not keep their buffers (each is as large as the screen).
    private void dialogs(int n) {
        Dialog d = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        d.setContentView(new View(this) {
            private int frames;
            @Override protected void onDraw(Canvas c) {
                c.drawColor(Color.rgb(frames++ % 256, 0, 0));
                invalidate();
            }
        });
        d.show();
        if (n == 30) {
            ui.postDelayed(() -> log("done"), 2500);
            return;
        }
        ui.postDelayed(() -> {
            d.dismiss();
            ui.postDelayed(() -> dialogs(n + 1), 30);
        }, 120);
    }

    private static Paint paint(int color) {
        Paint p = new Paint();
        p.setColor(color);
        return p;
    }
}
