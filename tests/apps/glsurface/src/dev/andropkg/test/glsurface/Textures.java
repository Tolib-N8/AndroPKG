package dev.andropkg.test.glsurface;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.ETC1;
import android.opengl.ETC1Util;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Pictures as textures, off screen (EGL14, a pbuffer): bitmaps (GLUtils), ETC1, and what is drawn or
 * decoded into a SurfaceTexture, as video effect pipelines and Flutter's texture views use it.
 */
class Textures {
    private static final int SIZE = 64;
    private static final String VERTEX = "uniform mat4 uMatrix; attribute vec4 aPosition; attribute vec4 aTexture;\n"
            + "varying vec2 vTexture;\n"
            + "void main() { gl_Position = aPosition; vTexture = (uMatrix * aTexture).xy; }\n";
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    /** Pictures uploaded from memory have their top row at t = 0. */
    private static final float[] FLIP = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

    private final Context context;
    private int external, plain;

    Textures(Context context) { this.context = context; }

    static void log(String s) { Log.i(MainActivity.TAG, "[gltex] " + s); }

    void run() {
        try {
            withoutContext();
            EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            EGL14.eglInitialize(display, new int[1], 0, new int[1], 0);
            EGLConfig[] config = new EGLConfig[1];
            EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE}, 0, config, 0, 1, new int[1], 0);
            EGLContext gl = EGL14.eglCreateContext(display, config[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            EGLSurface pbuffer = EGL14.eglCreatePbufferSurface(display, config[0],
                    new int[] {EGL14.EGL_WIDTH, SIZE, EGL14.EGL_HEIGHT, SIZE, EGL14.EGL_NONE}, 0);
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, gl);
            String fragment = "precision mediump float; varying vec2 vTexture;\n"
                    + "uniform SAMPLER sTexture;\nvoid main() { gl_FragColor = texture2D(sTexture, vTexture); }\n";
            external = program("#extension GL_OES_EGL_image_external : require\n"
                    + fragment.replace("SAMPLER", "mediump samplerExternalOES"));
            plain = program(fragment.replace("SAMPLER", "sampler2D"));
            bitmaps();
            etc1();
            canvas();
            rendered(display, config[0], gl, pbuffer);
            video();
            log("done error=" + GLES20.glGetError());
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(display, pbuffer);
            EGL14.eglDestroyContext(display, gl);
        } catch (Throwable t) {
            Log.e(MainActivity.TAG, "[gltex] WRONG", t);
        }
    }

    private static int program(String fragment) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, MainActivity.Renderer.shader(GLES20.GL_VERTEX_SHADER, VERTEX));
        GLES20.glAttachShader(p, MainActivity.Renderer.shader(GLES20.GL_FRAGMENT_SHADER, fragment));
        GLES20.glLinkProgram(p);
        return p;
    }

    private static int newTexture() {
        int[] t = new int[1];
        GLES20.glGenTextures(1, t, 0);
        return t[0];
    }

    /** Draws the texture bound to unit 0; the colours of its quarters, clockwise from the top left. */
    private static String draw(int program, float[] matrix) {
        float[] v = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1};
        FloatBuffer quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v);
        GLES20.glViewport(0, 0, SIZE, SIZE);
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        GLES20.glUseProgram(program);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMatrix"), 1, false, matrix, 0);
        String[] names = {"aPosition", "aTexture"};
        for (int i = 0; i < 2; i++) {
            int at = GLES20.glGetAttribLocation(program, names[i]);
            quad.position(i * 2);
            GLES20.glVertexAttribPointer(at, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(at);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        int q = SIZE / 4;
        return pixel(q, q * 3) + pixel(q * 3, q * 3) + pixel(q * 3, q) + pixel(q, q);
    }

    private static String pixel(int x, int y) {
        ByteBuffer p = ByteBuffer.allocateDirect(4);
        GLES20.glReadPixels(x, y, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, p);
        boolean r = (p.get(0) & 0xff) > 128, g = (p.get(1) & 0xff) > 128, b = (p.get(2) & 0xff) > 128;
        return r && g && b ? "W" : r && g ? "Y" : r && b ? "M" : r ? "R" : g && !b ? "G" : b && !g ? "B" : "?";
    }

    /** Red, green, blue and white quarters, clockwise from the top left. */
    private static void quarters(Canvas c, int w, int h) {
        Paint p = new Paint();
        int[] colors = {Color.RED, Color.GREEN, Color.WHITE, Color.BLUE};
        for (int i = 0; i < 4; i++) {
            p.setColor(colors[i]);
            c.drawRect(i % 2 * w / 2f, i / 2 * h / 2f, (i % 2 + 1) * w / 2f, (i / 2 + 1) * h / 2f, p);
        }
    }

    private void bitmaps() {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        for (Bitmap.Config config : new Bitmap.Config[] {Bitmap.Config.ARGB_8888, Bitmap.Config.RGB_565}) {
            Bitmap b = Bitmap.createBitmap(32, 32, config);
            quarters(new Canvas(b), 32, 32);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, newTexture());
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
            String all = draw(plain, FLIP);
            Bitmap part = Bitmap.createBitmap(16, 16, config);
            part.eraseColor(Color.YELLOW);
            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 16, 16, part);
            log("bitmap " + config + " " + all + " part=" + draw(plain, FLIP) + " format="
                    + (GLUtils.getInternalFormat(b) == (config == Bitmap.Config.RGB_565 ? GLES20.GL_RGB : GLES20.GL_RGBA)));
        }
    }

    private void etc1() {
        int w = 30, h = 18;  // (not whole blocks)
        ByteBuffer rgb = ByteBuffer.allocateDirect(w * h * 3).order(ByteOrder.nativeOrder());
        for (int i = 0; i < w * h; i++) {
            rgb.put((byte) (i % w * 8)).put((byte) (i / w * 14)).put((byte) 100);
        }
        rgb.position(0);
        ETC1Util.ETC1Texture t = ETC1Util.compressTexture(rgb, w, h, 3, w * 3);
        ByteBuffer back = ByteBuffer.allocateDirect(w * h * 3).order(ByteOrder.nativeOrder());
        ETC1.decodeImage(t.getData(), back, w, h, 3, w * 3);
        int worst = 0;
        for (int i = 0; i < w * h * 3; i++) worst = Math.max(worst, Math.abs((rgb.get(i) & 0xff) - (back.get(i) & 0xff)));
        ByteBuffer header = ByteBuffer.allocateDirect(ETC1.ETC_PKM_HEADER_SIZE).order(ByteOrder.nativeOrder());
        ETC1.formatHeader(header, w, h);
        log("etc1 bytes=" + t.getData().remaining() + " close=" + (worst < 24) + " header=" + ETC1.isValid(header) + " "
                + ETC1.getWidth(header) + "x" + ETC1.getHeight(header));
    }

    private static void withoutContext() {
        SurfaceTexture st = new SurfaceTexture(1);
        try {
            st.updateTexImage();
            log("WRONG: updateTexImage without a context");
        } catch (IllegalStateException e) {
            log("no context: " + e.getMessage());
        }
        st.release();
        log("released=" + st.isReleased());
    }

    private void canvas() throws Exception {
        int first = newTexture(), second = newTexture(), other = newTexture();
        SurfaceTexture st = new SurfaceTexture(first);
        st.setDefaultBufferSize(100, 60);
        Surface surface = new Surface(st);
        Canvas c = surface.lockCanvas(null);
        String size = c.getWidth() + "x" + c.getHeight();
        quarters(c, c.getWidth(), c.getHeight());
        surface.unlockCanvasAndPost(c);
        // The other target of the same unit keeps its texture.
        Bitmap yellow = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
        yellow.eraseColor(Color.YELLOW);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, other);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, yellow, 0);
        st.updateTexImage();
        float[] m = new float[16];
        st.getTransformMatrix(m);
        int[] bound = new int[1], type = new int[1], count = new int[1];
        GLES20.glGetIntegerv(GLES11Ext.GL_TEXTURE_BINDING_EXTERNAL_OES, bound, 0);
        log("canvas " + size + " " + draw(external, m) + " 2d=" + draw(plain, IDENTITY) + " again=" + draw(external, m)
                + " upside down=" + draw(external, IDENTITY) + " bound=" + (bound[0] == first));
        int[] uniforms = new int[1];
        GLES20.glGetProgramiv(external, GLES20.GL_ACTIVE_UNIFORMS, uniforms, 0);
        for (int i = 0; i < uniforms[0]; i++) {
            String name = GLES20.glGetActiveUniform(external, i, count, 0, type, 0);
            if (name.equals("sTexture")) log("uniform external=" + (type[0] == GLES11Ext.GL_SAMPLER_EXTERNAL_OES));
        }
        // Its next texture, in the same unit.
        st.detachFromGLContext();
        log("deleted=" + !GLES20.glIsTexture(first));
        c = surface.lockCanvas(null);
        c.drawColor(Color.MAGENTA);
        surface.unlockCanvasAndPost(c);
        st.attachToGLContext(second);
        st.updateTexImage();
        st.getTransformMatrix(m);
        log("attached " + draw(external, m));
        surface.release();
        st.release();
    }

    /** Drawn by OpenGL into the SurfaceTexture (video editors, CameraX effects). */
    private void rendered(EGLDisplay display, EGLConfig config, EGLContext gl, EGLSurface pbuffer) {
        SurfaceTexture st = new SurfaceTexture(newTexture());
        st.setDefaultBufferSize(SIZE, SIZE);
        Surface surface = new Surface(st);
        EGLSurface window = EGL14.eglCreateWindowSurface(display, config, surface, new int[] {EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(display, window, window, gl);
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
        float[][] colors = {{1, 0, 0}, {0, 1, 0}, {1, 1, 1}, {0, 0, 1}};
        for (int i = 0; i < 4; i++) {
            GLES20.glScissor(i % 2 * SIZE / 2, (1 - i / 2) * SIZE / 2, SIZE / 2, SIZE / 2);
            GLES20.glClearColor(colors[i][0], colors[i][1], colors[i][2], 1);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        }
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        EGLExt.eglPresentationTimeANDROID(display, window, 12345678);
        EGL14.eglSwapBuffers(display, window);
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, gl);
        st.updateTexImage();
        float[] m = new float[16];
        st.getTransformMatrix(m);
        log("rendered " + draw(external, m) + " at " + st.getTimestamp());
        EGL14.eglDestroySurface(display, window);
        surface.release();
        st.release();
    }

    private void video() throws Exception {
        long start = System.nanoTime();
        int texture = newTexture();
        SurfaceTexture st = new SurfaceTexture(texture);
        Semaphore frames = new Semaphore(0);
        HandlerThread thread = new HandlerThread("frames");
        thread.start();
        st.setOnFrameAvailableListener(s -> frames.release(), new Handler(thread.getLooper()));
        Surface surface = new Surface(st);
        MediaExtractor extractor = new MediaExtractor();
        try (AssetFileDescriptor fd = context.getAssets().openFd("yellow.mp4.bin")) {
            extractor.setDataSource(fd.getFileDescriptor(), fd.getStartOffset(), fd.getLength());
        }
        MediaFormat format = extractor.getTrackFormat(0);
        extractor.selectTrack(0);
        MediaCodec codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        codec.configure(format, surface, null, 0);
        codec.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int shown = 0, timely = 0, yellow = 0;
        float[] m = new float[16];
        boolean sent = false;
        while (System.nanoTime() - start < 10e9) {
            int in = sent ? -1 : codec.dequeueInputBuffer(1000);
            if (in >= 0) {
                int n = extractor.readSampleData(codec.getInputBuffer(in), 0);
                codec.queueInputBuffer(in, 0, Math.max(n, 0), Math.max(0, extractor.getSampleTime()),
                        n < 0 ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                sent = n < 0;
                extractor.advance();
            }
            int out = codec.dequeueOutputBuffer(info, 1000);
            if (out < 0) continue;
            codec.releaseOutputBuffer(out, info.size != 0 || (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            // Each frame is taken before the next one is shown, as transcoders do.
            if (!frames.tryAcquire(2, TimeUnit.SECONDS)) break;
            st.updateTexImage();
            st.getTransformMatrix(m);
            if (shown++ == 0) log("first video frame after " + (System.nanoTime() - start) / 1000000 + " ms");
            if (st.getTimestamp() == info.presentationTimeUs * 1000) timely++;
            if (draw(external, m).equals("YYYY")) yellow++;
        }
        log("video frames=" + shown + " timestamps=" + timely + " yellow=" + yellow);
        codec.release();
        extractor.release();
        surface.release();
        st.release();
        thread.quit();
    }
}
