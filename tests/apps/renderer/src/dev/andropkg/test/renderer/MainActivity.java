package dev.andropkg.test.renderer;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapRegionDecoder;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Movie;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.RenderNode;
import android.graphics.Shader;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.Animatable2;
import android.graphics.drawable.AnimatedImageDrawable;
import android.graphics.drawable.AnimatedVectorDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.Gravity;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewAnimationUtils;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** What views draw is recorded once and played: who draws again, and what the tree does by itself. */
public class MainActivity extends Activity {
    private static final int RED = 0xffff0000, GREEN = 0xff00ff00, BLUE = 0xff0000ff, WHITE = 0xffffffff;
    /** 8x8, three pictures: red for 200 ms, green for 300, blue for 400. */
    private static final String GIF = "R0lGODlhCAAIAIEAAP8AAAD/AAAA/////yH/C05FVFNDQVBFMi4wAwEAAAAh+QQAFAAAACwAAAAACAAIAAACJQQIECBAgAABAgQIECBAgAABAgQIECBAgAABAgQIECBAgAABAgUAIfkEAB4AAAAsAAAAAAgACAAAAiVMmDBhwoQJEyZMmDBhwoQJEyZMmDBhwoQJEyZMmDBhwoQJEyYFACH5BAAoAAAALAAAAAAIAAgAAAIllChRokSJEiVKlChRokSJEiVKlChRokSJEiVKlChRokSJEiVKBQA7";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    /** Where the content begins in the window: below a phone's cutout. */
    private int top;

    private static void log(String s) { Log.i("RendererTest", "[renderer] " + s); }

    private interface Step { String run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("RendererTest", "[renderer] " + name + ": " + t, t);
        }
        try {
            ui(root::removeAllViews);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        root = new FrameLayout(this);
        root.setBackgroundColor(WHITE);
        setContentView(root);
        ui.postDelayed(() -> new Thread(this::steps, "steps").start(), 500);
    }

    /** Runs it on the main thread and waits. */
    private void ui(Runnable r) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        ui.post(() -> { try { r.run(); } finally { done.countDown(); } });
        done.await();
    }
    /** Waits for that many frames to be over. */
    private void frames(int n) throws InterruptedException {
        for (int i = 0; i < n; i++) {
            CountDownLatch done = new CountDownLatch(1);
            ui.post(() -> Choreographer.getInstance().postFrameCallback(t -> ui.post(done::countDown)));
            done.await();
        }
    }
    /** The content's colour there. */
    private int pixel(int x, int y) throws InterruptedException {
        Bitmap b = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        CountDownLatch done = new CountDownLatch(1);
        PixelCopy.request(getWindow(), new Rect(x, top + y, x + 1, top + y + 1), b, r -> done.countDown(), ui);
        done.await(3, TimeUnit.SECONDS);
        return b.getPixel(0, 0);
    }
    private String hex(int x, int y) throws InterruptedException { return Integer.toHexString(pixel(x, y)); }

    private void add(View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.leftMargin = x;
        p.topMargin = y;
        root.addView(v, p);
    }

    /** Counts how often it draws. */
    private static class Counting extends View {
        int draws, color;
        boolean hardware;
        String canvas;
        Counting(Context c, int color) { super(c); this.color = color; }
        @Override protected void onDraw(Canvas c) {
            draws++;
            hardware = c.isHardwareAccelerated();
            canvas = c.getClass().getSimpleName();
            c.drawColor(color);
        }
    }

    private void steps() {
        int[] content = new int[2];
        root.getLocationInWindow(content);
        top = content[1];
        step("views", () -> {
            Counting a = new Counting(this, RED), b = new Counting(this, GREEN);
            ui(() -> { add(a, 0, 0, 100, 100); add(b, 100, 0, 100, 100); });
            frames(2);
            int a1 = a.draws, b1 = b.draws;
            String before = hex(50, 50) + "," + hex(150, 50);
            ui(() -> { a.color = BLUE; a.invalidate(); });
            frames(2);
            String after = hex(50, 50) + "," + hex(150, 50);
            ui(() -> { b.setTranslationX(200); b.setAlpha(0.5f); });
            frames(2);
            return "hardware=" + (a.hardware && a.isHardwareAccelerated()) + " canvas=" + a.canvas + " " + before + " -> " + after
                    + " drawn=" + (a.draws - a1) + "," + (b.draws - b1) + " moved: " + hex(150, 50) + "," + hex(350, 50)
                    + " drawn=" + (b.draws - b1);
        });
        step("scrolling", () -> {
            ScrollView[] s = new ScrollView[1];
            Counting[] rows = new Counting[40];
            ui(() -> {
                LinearLayout list = new LinearLayout(this);
                list.setOrientation(LinearLayout.VERTICAL);
                for (int i = 0; i < rows.length; i++) {
                    rows[i] = new Counting(this, i % 2 == 0 ? RED : BLUE);
                    list.addView(rows[i], 400, 100);
                }
                s[0] = new ScrollView(this);
                s[0].addView(list);
                add(s[0], 0, 0, 400, 1000);
            });
            frames(2);
            int before = 0, after = 0;
            for (Counting r : rows) before += r.draws;
            String at = hex(200, 50);
            for (int i = 0; i < 10; i++) {
                ui(() -> s[0].scrollBy(0, 10));
                frames(1);
            }
            frames(1);
            for (Counting r : rows) after += r.draws;
            return at + " -> " + hex(200, 50) + " drawn again=" + (after - before);
        });
        step("shadow", () -> {
            View v = new View(this);
            ui(() -> {
                v.setBackgroundColor(WHITE);
                v.setElevation(40);
                add(v, 200, 200, 300, 300);
            });
            frames(2);
            int under = Color.red(pixel(350, 515)), away = Color.red(pixel(350, 1000));
            ui(() -> v.setElevation(0));
            frames(2);
            return "under it darker=" + (under < 245) + " far=" + away + " without=" + Color.red(pixel(350, 515));
        });
        step("clip", () -> {
            View v = new View(this);
            ui(() -> {
                v.setBackgroundColor(RED);
                v.setOutlineProvider(new ViewOutlineProvider() {
                    @Override public void getOutline(View view, Outline o) { o.setOval(0, 0, view.getWidth(), view.getHeight()); }
                });
                v.setClipToOutline(true);
                add(v, 0, 0, 200, 200);
            });
            frames(2);
            return hex(100, 100) + "," + hex(5, 5);
        });
        step("reveal", () -> {
            View v = new View(this);
            CountDownLatch end = new CountDownLatch(1);
            ui(() -> {
                v.setBackgroundColor(BLUE);
                add(v, 0, 0, 400, 400);
            });
            frames(2);
            long[] t = new long[1];
            int[] mid = new int[2];
            ui(() -> {
                android.animation.Animator a = ViewAnimationUtils.createCircularReveal(v, 200, 200, 0, 300);
                a.setDuration(600);
                a.addListener(new android.animation.AnimatorListenerAdapter() {
                    @Override public void onAnimationEnd(android.animation.Animator x) { end.countDown(); }
                });
                t[0] = SystemClock.uptimeMillis();
                a.start();
            });
            Thread.sleep(200);
            mid[0] = pixel(200, 200);
            mid[1] = pixel(5, 5);
            boolean ended = end.await(3, TimeUnit.SECONDS);
            long took = SystemClock.uptimeMillis() - t[0];
            frames(2);
            return Integer.toHexString(mid[0]) + "," + Integer.toHexString(mid[1]) + " ended=" + ended + " in time="
                    + (took > 500 && took < 1500) + " then " + hex(5, 5);
        });
        step("ripple", () -> {
            View v = new View(this);
            ui(() -> {
                v.setBackground(new RippleDrawable(ColorStateList.valueOf(0xff000000), new ColorDrawable(GREEN), null));
                v.setClickable(true);
                add(v, 0, 0, 400, 400);
            });
            frames(2);
            String before = hex(200, 200);
            ui(() -> { v.drawableHotspotChanged(200, 200); v.setPressed(true); });
            Thread.sleep(500);
            int held = pixel(200, 200);
            ui(() -> v.setPressed(false));
            Thread.sleep(900);
            return before + " pressed darker=" + (Color.green(held) < 230) + " after=" + hex(200, 200);
        });
        step("vector", () -> {
            View v = new View(this);
            AnimatedVectorDrawable[] d = new AnimatedVectorDrawable[1];
            AtomicInteger events = new AtomicInteger();
            CountDownLatch end = new CountDownLatch(1);
            ui(() -> {
                d[0] = (AnimatedVectorDrawable) getDrawable(R.drawable.turning);
                d[0].registerAnimationCallback(new Animatable2.AnimationCallback() {
                    @Override public void onAnimationStart(Drawable x) { events.addAndGet(1); }
                    @Override public void onAnimationEnd(Drawable x) { events.addAndGet(10); end.countDown(); }
                });
                v.setBackground(d[0]);
                add(v, 0, 0, 400, 400);
            });
            frames(2);
            String before = hex(100, 200) + "," + hex(300, 200);
            ui(d[0]::start);
            boolean ended = end.await(3, TimeUnit.SECONDS);
            frames(3);
            return before + " -> " + hex(100, 200) + "," + hex(300, 200) + " ended=" + ended + " events=" + events + " running="
                    + d[0].isRunning();
        });
        step("layers", () -> {
            Counting inside = new Counting(this, RED);
            FrameLayout group = new FrameLayout(this);
            ui(() -> {
                group.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                group.addView(inside, 100, 100);
                add(group, 0, 0, 200, 200);
            });
            frames(2);
            String before = hex(50, 50) + "," + hex(150, 150);
            int draws = inside.draws;
            ui(() -> { group.setTranslationX(300); group.setAlpha(0.5f); });
            frames(2);
            String moved = hex(50, 50) + "," + hex(350, 50) + " drawn=" + (inside.draws - draws);
            ui(() -> { inside.color = BLUE; inside.invalidate(); });
            frames(2);
            String changed = hex(350, 50);
            ui(() -> {
                group.setLayerType(View.LAYER_TYPE_NONE, null);
                group.setAlpha(1);
                group.setTranslationX(0);
                inside.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            });
            frames(2);
            String software = hex(50, 50) + " hardware=" + inside.hardware;
            return before + " moved " + moved + " changed " + changed + " software " + software;
        });
        step("effect", () -> {
            Counting v = new Counting(this, RED);
            ui(() -> {
                root.setClipChildren(false);
                add(v, 100, 100, 200, 200);
                v.setRenderEffect(RenderEffect.createBlurEffect(20, 20, Shader.TileMode.DECAL));
            });
            frames(2);
            int edge = pixel(103, 200), out = pixel(90, 200);
            int e = Color.green(edge), o = Color.green(out);
            ui(() -> v.setRenderEffect(null));
            frames(2);
            ui(() -> root.setClipChildren(true));
            return "edge=" + (e > 60 && e < 200) + " outside=" + (o > 100 && o < 255) + " without=" + hex(103, 200) + "," + hex(90, 200);
        });
        step("node", () -> {
            RenderNode node = new RenderNode("mine");
            node.setPosition(0, 0, 100, 100);
            Runnable red = () -> { Canvas c = node.beginRecording(); c.drawColor(RED); node.endRecording(); };
            Runnable blue = () -> { Canvas c = node.beginRecording(); c.drawColor(BLUE); node.endRecording(); };
            AtomicInteger draws = new AtomicInteger();
            View v = new View(this) {
                @Override protected void onDraw(Canvas c) { draws.incrementAndGet(); c.drawRenderNode(node); }
            };
            View other = new View(this);
            ui(() -> { red.run(); add(v, 0, 0, 100, 100); add(other, 300, 0, 10, 10); });
            frames(2);
            String before = hex(50, 50);
            int n = draws.get();
            // The node's view isn't invalidated: any frame of the window shows what is recorded.
            ui(() -> { blue.run(); node.setTranslationX(20); other.setBackgroundColor(GREEN); });
            frames(2);
            return before + " -> " + hex(50, 50) + "," + hex(5, 50) + " drawn=" + (draws.get() - n);
        });
        step("surface view", () -> {
            SurfaceView v = new SurfaceView(this);
            FrameLayout group = new FrameLayout(this);
            CountDownLatch drawn = new CountDownLatch(1);
            v.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override public void surfaceCreated(SurfaceHolder h) {}
                @Override public void surfaceDestroyed(SurfaceHolder h) {}
                @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
                    Canvas c = h.lockHardwareCanvas();
                    c.drawColor(GREEN);
                    log("surface canvas hardware=" + c.isHardwareAccelerated());
                    h.unlockCanvasAndPost(c);
                    drawn.countDown();
                }
            });
            ui(() -> { group.addView(v, 200, 200); add(group, 0, 0, 200, 200); });
            drawn.await(3, TimeUnit.SECONDS);
            frames(3);
            int[] at = new int[2];
            ui(() -> group.setTranslationY(500));
            frames(3);
            v.getLocationInSurface(at);
            // The hole moved with it (what is shown there: the script's "surface at").
            String hole = hex(100, 600) + "," + hex(100, 100);
            log("surface moved to " + (at[1] - top));
            Thread.sleep(1500);
            return hole;
        });
        step("texture view", () -> {
            TextureView v = new TextureView(this);
            CountDownLatch there = new CountDownLatch(1);
            AtomicInteger updates = new AtomicInteger();
            v.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { there.countDown(); }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) {}
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { updates.incrementAndGet(); }
            });
            ui(() -> add(v, 0, 0, 200, 200));
            there.await(3, TimeUnit.SECONDS);
            StringBuilder seen = new StringBuilder();
            for (int color : new int[] {RED, BLUE}) {
                Canvas c = v.lockCanvas();
                c.drawColor(color);
                v.unlockCanvasAndPost(c);
                frames(3);
                seen.append(hex(100, 100)).append(' ');
            }
            ui(() -> {
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.setScale(0.5f, 1);
                v.setTransform(m);
            });
            frames(3);
            return seen + "scaled " + hex(50, 100) + "," + hex(150, 100) + " updates=" + updates;
        });
        step("animated image", () -> {
            byte[] gif = Base64.decode(GIF, 0);
            AnimatedImageDrawable d = (AnimatedImageDrawable) ImageDecoder.decodeDrawable(
                    ImageDecoder.createSource(ByteBuffer.wrap(gif)),
                    (decoder, info, source) -> decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE));
            View v = new View(this);
            AtomicInteger ends = new AtomicInteger();
            ui(() -> {
                d.setRepeatCount(0);
                d.registerAnimationCallback(new Animatable2.AnimationCallback() {
                    @Override public void onAnimationEnd(Drawable x) { ends.incrementAndGet(); }
                });
                v.setBackground(d);
                add(v, 0, 0, 200, 200);
            });
            frames(2);  // (its clock starts when it is first drawn)
            ui(d::start);
            StringBuilder seen = new StringBuilder();
            String last = "";
            long end = SystemClock.uptimeMillis() + 1800;
            while (SystemClock.uptimeMillis() < end) {
                String now = hex(100, 100);
                if (!now.equals(last)) seen.append(last.isEmpty() ? "" : ">").append(last = now);
                Thread.sleep(20);
            }
            return d.getIntrinsicWidth() > 0 ? seen + " ends=" + ends + " running=" + d.isRunning() : "no size";
        });
        step("busy", () -> {  // what goes on by itself does so while the app's thread has no time for it
            View turning = new View(this), playing = new View(this);
            AnimatedImageDrawable gif = (AnimatedImageDrawable) ImageDecoder.decodeDrawable(
                    ImageDecoder.createSource(ByteBuffer.wrap(Base64.decode(GIF, 0))));
            CountDownLatch end = new CountDownLatch(1);
            ui(() -> {
                turning.setBackgroundResource(R.drawable.sliding);
                playing.setBackground(gif);
                add(turning, 0, 0, 400, 400);
                add(playing, 400, 0, 200, 200);
            });
            frames(2);
            String before = hex(100, 200) + "," + hex(500, 100);
            ui(() -> {
                AnimatedVectorDrawable d = (AnimatedVectorDrawable) turning.getBackground();
                d.registerAnimationCallback(new Animatable2.AnimationCallback() {
                    @Override public void onAnimationEnd(Drawable x) { end.countDown(); }
                });
                d.start();
                gif.start();
            });
            frames(2);
            ui.post(() -> SystemClock.sleep(900));
            Thread.sleep(600);
            android.os.HandlerThread other = new android.os.HandlerThread("copies");
            other.start();
            Bitmap b = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888);
            CountDownLatch copied = new CountDownLatch(1);
            PixelCopy.request(getWindow(), new Rect(0, top, 600, top + 400), b, r -> copied.countDown(), new Handler(other.getLooper()));
            copied.await(3, TimeUnit.SECONDS);
            boolean busy = end.getCount() == 1;
            boolean ended = end.await(3, TimeUnit.SECONDS);
            ui(gif::stop);
            return before + " meanwhile " + Integer.toHexString(b.getPixel(100, 200)) + ","
                    + Integer.toHexString(b.getPixel(500, 100)) + " busy=" + busy + " ended=" + ended;
        });
        step("storm", () -> {  // windows, layers and spinners that come and go while frames are being drawn
            java.util.Random random = new java.util.Random(7);
            List<android.app.Dialog> open = new ArrayList<>();
            int rounds = 0;
            for (long end = SystemClock.uptimeMillis() + 4000; SystemClock.uptimeMillis() < end; rounds++) {
                ui(() -> {
                    if (root.getChildCount() > 6) root.removeViewAt(random.nextInt(root.getChildCount()));
                    android.widget.ProgressBar p = new android.widget.ProgressBar(this);
                    p.setLayerType(random.nextInt(3), null);
                    add(p, random.nextInt(500), random.nextInt(900), 100 + random.nextInt(200), 100 + random.nextInt(200));
                    View any = root.getChildAt(random.nextInt(root.getChildCount()));
                    any.setLayerType(random.nextInt(3), null);
                    any.animate().alpha(random.nextFloat()).rotationBy(90).setDuration(100).withLayer();
                    if (open.size() > 2 || (!open.isEmpty() && random.nextBoolean())) {
                        open.remove(random.nextInt(open.size())).dismiss();
                    } else {
                        android.app.Dialog d = new android.app.Dialog(this);
                        d.setContentView(new android.widget.ProgressBar(this), new android.view.ViewGroup.LayoutParams(300, 300));
                        d.show();
                        open.add(d);
                    }
                });
                Thread.sleep(random.nextInt(25));
            }
            ui(() -> { for (android.app.Dialog d : open) d.dismiss(); root.removeAllViews(); });
            frames(5);
            return "rounds>50=" + (rounds > 50) + " then " + hex(200, 200);
        });
        step("movie", () -> {
            byte[] gif = Base64.decode(GIF, 0);
            Movie m = Movie.decodeByteArray(gif, 0, gif.length);
            Movie s = Movie.decodeStream(new ByteArrayInputStream(gif));
            Bitmap b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            StringBuilder seen = new StringBuilder();
            for (int t : new int[] {0, 250, 600, 10}) {
                m.setTime(t);
                m.draw(c, 0, 0);
                seen.append(Integer.toHexString(b.getPixel(4, 4))).append(' ');
            }
            byte[] bad = {1, 2, 3, 4};
            return m.width() + "x" + m.height() + " " + m.duration() + " ms " + seen + "stream=" + s.duration() + " bad="
                    + Movie.decodeByteArray(bad, 0, 4);
        });
        step("region", () -> {
            Bitmap big = Bitmap.createBitmap(400, 200, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(big);
            Paint p = new Paint();
            c.drawColor(RED);
            p.setColor(BLUE);
            c.drawRect(200, 0, 400, 200, p);
            StringBuilder out = new StringBuilder();
            for (Bitmap.CompressFormat f : new Bitmap.CompressFormat[] {Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.JPEG}) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                big.compress(f, 100, bytes);
                BitmapRegionDecoder d = BitmapRegionDecoder.newInstance(bytes.toByteArray(), 0, bytes.size());
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inSampleSize = 2;
                Bitmap part = d.decodeRegion(new Rect(100, 0, 300, 100), o);
                int l = part.getPixel(10, 20), r = part.getPixel(90, 20);
                out.append(f).append(' ').append(d.getWidth()).append('x').append(d.getHeight()).append(" part ")
                        .append(part.getWidth()).append('x').append(part.getHeight()).append(" red=").append(Color.red(l) > 240 && Color.blue(l) < 15)
                        .append(" blue=").append(Color.blue(r) > 240 && Color.red(r) < 15).append("; ");
                d.recycle();
            }
            return out.toString();
        });
        if (root.isHardwareAccelerated()) step("callbacks", () -> {
            Counting v = new Counting(this, RED);
            AtomicInteger commits = new AtomicInteger(), metrics = new AtomicInteger();
            long[] total = new long[1];
            HandlerThread t = new HandlerThread("metrics");
            t.start();
            Window.OnFrameMetricsAvailableListener l = (w, m, dropped) -> {
                metrics.incrementAndGet();
                total[0] = m.getMetric(FrameMetrics.TOTAL_DURATION);
            };
            ui(() -> {
                getWindow().addOnFrameMetricsAvailableListener(l, new Handler(t.getLooper()));
                add(v, 0, 0, 100, 100);
                root.getViewTreeObserver().registerFrameCommitCallback(commits::incrementAndGet);
            });
            frames(3);
            ui(() -> { v.color = BLUE; v.invalidate(); });
            frames(3);
            ui(() -> getWindow().removeOnFrameMetricsAvailableListener(l));
            int n = metrics.get();
            ui(v::invalidate);
            frames(3);
            t.quitSafely();
            return "commits=" + commits + " metrics>1=" + (n > 1) + " total>0=" + (total[0] > 0) + " after=" + (metrics.get() - n);
        });
        step("sync group", () -> {
            Counting v = new Counting(this, RED);
            CountDownLatch done = new CountDownLatch(1);
            ui(() -> add(v, 0, 0, 100, 100));
            frames(2);
            boolean[] added = new boolean[1];
            ui(() -> {
                android.window.SurfaceSyncGroup g = new android.window.SurfaceSyncGroup("test");
                added[0] = g.add(root.getRootSurfaceControl(), () -> v.setBackgroundColor(GREEN));
                android.view.SurfaceControl.Transaction x = new android.view.SurfaceControl.Transaction();
                x.addTransactionCommittedListener(Runnable::run, done::countDown);
                g.addTransaction(x);
                g.markSyncReady();
            });
            return "added=" + added[0] + " done=" + done.await(3, TimeUnit.SECONDS);
        });
        step("window", () -> {
            Counting v = new Counting(this, RED);
            Window[] w = new Window[1];
            ui(() -> {
                android.view.WindowManager.LayoutParams p = new android.view.WindowManager.LayoutParams(200, 200);
                p.flags |= android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                p.gravity = Gravity.TOP | Gravity.LEFT;
                getWindowManager().addView(v, p);
            });
            frames(3);
            String s = "accelerated=" + v.isHardwareAccelerated() + " canvas=" + v.hardware;
            ui(() -> getWindowManager().removeViewImmediate(v));
            return s;
        });
        step("speed", this::speed);
        log("done");
        ui.post(this::finish);
    }

    /** How long the main thread works on a frame of a list that scrolls. */
    private String speed() throws Exception {
        ScrollView[] s = new ScrollView[1];
        ui(() -> {
            LinearLayout list = new LinearLayout(this);
            list.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < 60; i++) {
                LinearLayout row = new LinearLayout(this);
                row.setPadding(20, 20, 20, 20);
                row.setBackgroundColor(i % 2 == 0 ? 0xffeeeeee : WHITE);
                View icon = new View(this);
                GradientDrawable g = new GradientDrawable();
                g.setColor(BLUE);
                g.setCornerRadius(30);
                icon.setBackground(g);
                row.addView(icon, 120, 120);
                LinearLayout texts = new LinearLayout(this);
                texts.setOrientation(LinearLayout.VERTICAL);
                for (int k = 0; k < 3; k++) {
                    TextView t = new TextView(this);
                    t.setText("Row " + i + ", line " + k + " of what it says");
                    t.setTextColor(0xff202020);
                    texts.addView(t);
                }
                row.addView(texts);
                list.addView(row);
            }
            s[0] = new ScrollView(this);
            s[0].addView(list);
            add(s[0], 0, 0, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        });
        frames(5);
        long[] cpu = new long[2];
        String times = System.getenv("ANDROPKG_TEST_FRAMES");  // (more, for a profiler)
        int n = times == null ? 200 : Integer.parseInt(times);
        ui(() -> cpu[0] = android.os.Debug.threadCpuTimeNanos());
        long start = System.nanoTime();
        for (int i = 0; i < n; i++) {
            int dy = i / 100 % 2 == 0 ? 24 : -24;
            ui(() -> s[0].scrollBy(0, dy));
            frames(1);
        }
        long wall = System.nanoTime() - start;
        ui(() -> cpu[1] = android.os.Debug.threadCpuTimeNanos());
        return String.format(java.util.Locale.ROOT, "%.2f ms of the main thread for a frame, %.1f frames a second",
                (cpu[1] - cpu[0]) / 1e6 / n, n * 1e9 / wall);
    }
}
