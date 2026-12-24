package dev.andropkg.test.frames;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.HardwareBufferRenderer;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RecordingCanvas;
import android.graphics.RenderNode;
import android.graphics.SurfaceTexture;
import android.hardware.HardwareBuffer;
import android.hardware.SyncFence;
import android.media.Image;
import android.media.ImageReader;
import android.media.ImageWriter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.util.Log;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.time.Duration;

/**
 * Pictures that Java, native code and OpenGL share: HardwareBuffer, the bitmaps around it,
 * ImageReader and ImageWriter, HardwareBufferRenderer, EGL images (jni/frames/frames.c), and copies
 * of what is on the screen (PixelCopy, TextureView.getBitmap).
 */
public class MainActivity extends Activity {
    static native String buffers();
    static native void paint(HardwareBuffer b, int argb);
    static native int pixel(HardwareBuffer b, int x, int y);
    static native HardwareBuffer make(int argb);
    static native String bitmap(Bitmap b);
    static native String es2();
    static native String draw(Surface s, int frames);
    static native String images(HardwareBuffer source, int version);

    private static final long USAGE = HardwareBuffer.USAGE_CPU_READ_OFTEN | HardwareBuffer.USAGE_CPU_WRITE_OFTEN
            | HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE | HardwareBuffer.USAGE_GPU_COLOR_OUTPUT;
    private static final int GREEN = 0xff20a040;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView text;
    private TextureView texture;
    private SurfaceView surface, glOpaque, glClear;
    private TextureView glTexture;

    private void log(String s) {
        Log.i("FramesTest", "[frames] " + s);
        text.append(s + "\n");
    }

    private interface Step { String run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("FramesTest", "[frames] " + name + ": " + t, t);
        }
    }
    private static String hex(int c) { return String.format("%08x", c); }

    /** A pixel of a bitmap of any kind. */
    private static String at(Bitmap b, int x, int y) {
        if (b == null) return "null";
        Bitmap copy = b.getConfig() == Bitmap.Config.HARDWARE ? b.copy(Bitmap.Config.ARGB_8888, false) : b;
        return hex(copy.getPixel(x, y));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        System.loadLibrary("frames");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        FrameLayout pictures = new FrameLayout(this);
        texture = new TextureView(this);
        surface = new SurfaceView(this);
        pictures.addView(texture, new FrameLayout.LayoutParams(200, 100));
        FrameLayout.LayoutParams right = new FrameLayout.LayoutParams(200, 100);
        right.leftMargin = 220;
        pictures.addView(surface, right);
        View patch = new View(this);
        patch.setBackgroundColor(GREEN);
        FrameLayout.LayoutParams third = new FrameLayout.LayoutParams(200, 100);
        third.leftMargin = 440;
        pictures.addView(patch, third);
        patch.setTag("patch");
        root.addView(pictures, new LinearLayout.LayoutParams(-1, 100));
        // For OpenGL, over yellow: an opaque SurfaceView, a transparent one on top, a transparent TextureView.
        FrameLayout drawn = new FrameLayout(this);
        drawn.setBackgroundColor(Color.YELLOW);
        glOpaque = new SurfaceView(this);
        glClear = new SurfaceView(this);
        glClear.setZOrderOnTop(true);
        glClear.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        glTexture = new TextureView(this);
        glTexture.setOpaque(false);
        View[] views = {glOpaque, glClear, glTexture};
        for (int i = 0; i < 3; i++) {
            FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(200, 200);
            p.leftMargin = 220 * i;
            drawn.addView(views[i], p);
        }
        root.addView(drawn, new LinearLayout.LayoutParams(-1, 200));
        text = new TextView(this);
        text.setTextSize(9);
        root.addView(text);
        root.setPadding(0, 200, 0, 0);
        setContentView(root);

        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                Canvas c = texture.lockCanvas();
                halves(c, w, h, Color.RED, Color.BLUE);
                texture.unlockCanvasAndPost(c);
            }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture s) {}
        });
        surface.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int ht) {
                Canvas c = h.lockCanvas();
                halves(c, w, ht, Color.MAGENTA, Color.CYAN);
                h.unlockCanvasAndPost(c);
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
        });
        ui.postDelayed(this::shared, 800);
    }

    private static void halves(Canvas c, int w, int h, int left, int right) {
        Paint p = new Paint();
        p.setColor(left);
        c.drawRect(0, 0, w / 2f, h, p);
        p.setColor(right);
        c.drawRect(w / 2f, 0, w, h, p);
    }

    private void shared() {
        step("native buffers", MainActivity::buffers);
        step("java buffer", () -> {
            HardwareBuffer b = HardwareBuffer.create(64, 48, HardwareBuffer.RGBA_8888, 1, USAGE);
            paint(b, 0xff336699);
            Parcel p = Parcel.obtain();
            p.writeParcelable(b, 0);
            p.setDataPosition(0);
            HardwareBuffer other = p.readParcelable(getClassLoader(), HardwareBuffer.class);
            p.recycle();
            String s = b.getWidth() + "x" + b.getHeight() + " format=" + b.getFormat() + " layers=" + b.getLayers()
                    + " usage=" + (b.getUsage() == USAGE) + " pixel=" + hex(pixel(b, 63, 47))
                    + " parcel=" + hex(pixel(other, 5, 5)) + " id=" + (other.getId() == b.getId());
            b.close();
            s += " closed=" + b.isClosed() + " kept=" + hex(pixel(other, 6, 6));
            other.close();
            return s + " supported=" + HardwareBuffer.isSupported(10, 10, HardwareBuffer.RGBA_8888, 1, USAGE);
        });
        step("bitmap of a buffer", () -> {
            HardwareBuffer b = make(0xffaa5511);
            Bitmap bm = Bitmap.wrapHardwareBuffer(b, ColorSpace.get(ColorSpace.Named.SRGB));
            String s = bm.getConfig() + " " + bm.getWidth() + "x" + bm.getHeight() + " " + at(bm, 39, 29);
            HardwareBuffer again = bm.getHardwareBuffer();
            s += " same=" + (again.getId() == b.getId());
            b.close();
            again.close();
            return s + " drawn=" + drawn(bm) + " native=" + bitmap(bm);
        });
        step("buffer of a bitmap", () -> {
            Bitmap soft = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888);
            soft.eraseColor(0xff0a141e);
            Bitmap hard = soft.copy(Bitmap.Config.HARDWARE, false);
            HardwareBuffer b = hard.getHardwareBuffer();
            String s = b.getWidth() + "x" + b.getHeight() + " " + hex(pixel(b, 19, 9));
            b.close();
            return s;
        });
        step("reader", this::reader);
        step("writer", this::writer);
        step("camera to encoder", this::passed);
        step("renderer", this::renderer);
        step("es2", MainActivity::es2);
        for (int version = 2; version <= 3; version++) {
            int v = version;
            if (v == 3 && System.getenv("ANDROPKG_GLES2_ONLY") != null) break;
            step("images " + v, () -> {
                HardwareBuffer b = make(0xffcc8844);
                String s = images(b, v);
                b.close();
                return s;
            });
        }
        step("gl to a reader", () -> {
            ImageReader r = ImageReader.newInstance(60, 40, PixelFormat.RGBA_8888, 3);
            String s = draw(r.getSurface(), 2);
            Image i = r.acquireLatestImage();
            Image.Plane p = i.getPlanes()[0];
            s += " " + hex(p.getBuffer().getInt(0)) + " " + hex(p.getBuffer().getInt(39 * p.getRowStride() + 4 * 59));
            i.close();
            r.close();
            return s;  // RRGGBBAA
        });
        step("gl to views", () -> draw(glOpaque.getHolder().getSurface(), 100) + ", "
                + draw(glClear.getHolder().getSurface(), 2) + ", " + draw(new Surface(glTexture.getSurfaceTexture()), 2));
        step("gl in a texture view", () -> {
            Bitmap b = glTexture.getBitmap();
            return at(b, 100, 20) + " " + at(b, 100, 180);
        });
        int[] where = new int[2];
        glOpaque.getLocationOnScreen(where);
        log("gl views at " + where[0] + "," + where[1]);
        step("texture view", () -> {
            Bitmap b = texture.getBitmap();
            Bitmap small = texture.getBitmap(20, 10);
            return b.getWidth() + "x" + b.getHeight() + " " + at(b, 10, 50) + " " + at(b, 190, 50) + " small "
                    + at(small, 2, 5) + " " + at(small, 17, 5);
        });
        copies();
    }

    private static String drawn(Bitmap b) {
        Bitmap to = Bitmap.createBitmap(10, 10, Bitmap.Config.ARGB_8888);
        new Canvas(to).drawBitmap(b.copy(Bitmap.Config.ARGB_8888, false), 0, 0, null);
        return at(to, 9, 9);
    }

    private String reader() throws Exception {
        ImageReader r = ImageReader.newInstance(80, 60, PixelFormat.RGBA_8888, 2, USAGE);
        Canvas c = r.getSurface().lockCanvas(null);
        c.drawColor(0xff112233);
        r.getSurface().unlockCanvasAndPost(c);
        Image i = r.acquireNextImage();
        HardwareBuffer b = i.getHardwareBuffer();
        String s = b.getWidth() + "x" + b.getHeight() + " " + hex(pixel(b, 79, 59)) + " bitmap "
                + at(Bitmap.wrapHardwareBuffer(b, null), 1, 1);
        b.close();
        i.close();
        r.close();
        ImageReader opaque = ImageReader.newInstance(80, 60, ImageFormat.PRIVATE, 2,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        c = opaque.getSurface().lockCanvas(null);
        c.drawColor(0xff445566);
        opaque.getSurface().unlockCanvasAndPost(c);
        i = opaque.acquireLatestImage();
        b = i.getHardwareBuffer();
        s += " private " + at(Bitmap.wrapHardwareBuffer(b, null), 40, 30) + " planes=" + planes(i);
        b.close();
        i.close();
        opaque.close();
        return s;
    }

    private static String planes(Image i) {
        try {
            return "" + i.getPlanes().length;
        } catch (IllegalStateException e) {
            return "none";
        }
    }

    private static void yuv(Image i, int y, int u, int v) {
        int[] values = {y, u, v};
        for (int p = 0; p < 3; p++) {
            Image.Plane plane = i.getPlanes()[p];
            ByteBuffer b = plane.getBuffer();
            int w = p == 0 ? i.getWidth() : i.getWidth() / 2, h = p == 0 ? i.getHeight() : i.getHeight() / 2;
            for (int row = 0; row < h; row++) {
                for (int x = 0; x < w; x++) {
                    b.put(row * plane.getRowStride() + x * plane.getPixelStride(), (byte) values[p]);
                }
            }
        }
    }
    private static String yuvAt(Image i, int x, int y) {
        StringBuilder s = new StringBuilder();
        for (int p = 0; p < 3; p++) {
            Image.Plane plane = i.getPlanes()[p];
            int px = p == 0 ? x : x / 2, py = p == 0 ? y : y / 2;
            s.append(p == 0 ? "" : "/")
                    .append(plane.getBuffer().get(py * plane.getRowStride() + px * plane.getPixelStride()) & 0xff);
        }
        return s.toString();
    }

    /** Pictures an app makes itself go to a surface: a preview, an encoder; here an ImageReader. */
    private String writer() throws Exception {
        ImageReader r = ImageReader.newInstance(64, 48, ImageFormat.YUV_420_888, 3);
        ImageWriter w = ImageWriter.newInstance(r.getSurface(), 2, ImageFormat.YUV_420_888);
        StringBuilder s = new StringBuilder("format=" + w.getFormat() + " max=" + w.getMaxImages());
        for (int n = 1; n <= 3; n++) {
            Image i = w.dequeueInputImage();
            yuv(i, 50 * n, 100, 150);
            i.setTimestamp(n * 1000L);
            w.queueInputImage(i);
            Image got = r.acquireNextImage();
            s.append(' ').append(yuvAt(got, 63, 47)).append('@').append(got.getTimestamp());
            got.close();
        }
        w.close();
        r.close();
        ImageReader rgba = ImageReader.newInstance(16, 16, PixelFormat.RGBA_8888, 2);
        w = ImageWriter.newInstance(rgba.getSurface(), 2);
        Image i = w.dequeueInputImage();
        ByteBuffer b = i.getPlanes()[0].getBuffer();
        while (b.remaining() >= 4) b.putInt(0x11223344);  // R, G, B, A
        w.queueInputImage(i);
        Image got = rgba.acquireNextImage();
        s.append(" rgba ").append(got.getWidth()).append('x').append(got.getHeight()).append(' ')
                .append(hex(got.getPlanes()[0].getBuffer().getInt(4)));
        got.close();
        w.close();
        rgba.close();
        return s.toString();
    }

    /** An ImageReader's picture queued into a writer as it is (camera zero-shutter-lag, CameraX). */
    private String passed() throws Exception {
        ImageReader from = ImageReader.newInstance(64, 48, ImageFormat.PRIVATE, 2,
                HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        ImageReader to = ImageReader.newInstance(64, 48, PixelFormat.RGBA_8888, 2);
        ImageWriter w = ImageWriter.newInstance(to.getSurface(), 2);
        boolean[] released = {false};
        w.setOnImageReleasedListener(x -> released[0] = true, ui);
        Canvas c = from.getSurface().lockCanvas(null);
        c.drawColor(0xff708090);
        from.getSurface().unlockCanvasAndPost(c);
        Image i = from.acquireNextImage();
        w.queueInputImage(i);
        String s = "";
        try {
            i.getTimestamp();
        } catch (IllegalStateException e) {
            s = "taken ";
        }
        Image got = to.acquireNextImage();
        s += hex(got.getPlanes()[0].getBuffer().getInt(0));
        got.close();
        ui.postDelayed(() -> {
            log("writer released " + released[0]);
            w.close();
            from.close();
            to.close();
        }, 300);
        return s;
    }

    private String renderer() throws Exception {
        HardwareBuffer b = HardwareBuffer.create(100, 100, HardwareBuffer.RGBA_8888, 1, USAGE);
        HardwareBufferRenderer r = new HardwareBufferRenderer(b);
        RenderNode node = new RenderNode("content");
        node.setPosition(0, 0, 100, 100);
        RecordingCanvas c = node.beginRecording();
        c.drawColor(0xff101010);
        Paint p = new Paint();
        p.setColor(0xffee2211);
        c.drawRect(new Rect(40, 40, 60, 60), p);
        node.endRecording();
        r.setContentRoot(node);
        StringBuilder s = new StringBuilder();
        r.obtainRenderRequest().draw(Runnable::run, result -> {
            boolean done = result.getFence().await(Duration.ofSeconds(1));
            s.append("status=").append(result.getStatus()).append(" fence=").append(done).append(' ')
                    .append(result.getFence().getSignalTime() != SyncFence.SIGNAL_TIME_PENDING);
        });
        for (int i = 0; i < 100 && s.length() == 0; i++) Thread.sleep(10);
        s.append(' ').append(hex(pixel(b, 5, 5))).append(' ').append(hex(pixel(b, 50, 50)));
        r.close();
        b.close();
        return s.toString();
    }

    private void copies() {
        int[] left = {4};
        Bitmap gl = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
        PixelCopy.request(glOpaque, gl, result -> {
            log("copy of a gl view: " + result + " " + at(gl, 10, 2) + " " + at(gl, 10, 18));
            if (--left[0] == 0) finished();
        }, ui);
        Bitmap window = Bitmap.createBitmap(getWindow().getDecorView().getWidth(),
                getWindow().getDecorView().getHeight(), Bitmap.Config.ARGB_8888);
        View patch = getWindow().getDecorView().findViewWithTag("patch");
        int[] at = new int[2];
        patch.getLocationInWindow(at);
        PixelCopy.request(getWindow(), window, result -> {
            log("copy of the window: " + result + " " + at(window, at[0] + 100, at[1] + 50));
            if (--left[0] == 0) finished();
        }, ui);
        Bitmap view = Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888);
        PixelCopy.request(surface, view, result -> {
            log("copy of a surface: " + result + " " + at(view, 10, 25) + " " + at(view, 90, 25));
            if (--left[0] == 0) finished();
        }, ui);
        Bitmap part = Bitmap.createBitmap(30, 30, Bitmap.Config.RGB_565);
        PixelCopy.request(getWindow(), new Rect(at[0], at[1], at[0] + 60, at[1] + 60), part, result -> {
            log("copy of a part: " + result + " " + at(part, 0, 0) + " " + at(part, 29, 29));
            if (--left[0] == 0) finished();
        }, ui);
    }

    private void finished() {
        ui.postDelayed(() -> log("done"), 500);
    }
}
