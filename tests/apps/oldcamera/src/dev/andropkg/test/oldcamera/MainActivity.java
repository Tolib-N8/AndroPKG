package dev.andropkg.test.oldcamera;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.media.ExifInterface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.opengl.GLUtils;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.List;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * android.hardware.Camera as apps before Camera2 use it (and barcode scanners still do): the back
 * camera's preview in an OpenGL texture (left; right: a bitmap's texture, whose binding the camera's
 * must not disturb), preview callbacks, focus, a photo; then, on a tap, the front camera's preview
 * on a SurfaceView (below). The test camera's picture has red, green, blue and white quarters,
 * clockwise from the sensor's top left.
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity implements GLSurfaceView.Renderer, SurfaceHolder.Callback {
    static final String TAG = "OldCameraTest";
    static final int WIDTH = 640, HEIGHT = 480;

    private GLSurfaceView gl;
    private SurfaceView view;
    private Camera camera;
    private boolean allowed, focused, viewReady;
    private int callbacks;
    private long started;

    static void log(String s) { Log.i(TAG, "[oldcam] " + s); }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        FrameLayout root = new FrameLayout(this);
        gl = new GLSurfaceView(this);
        gl.setEGLContextClientVersion(2);
        gl.setRenderer(this);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(1080, 720, Gravity.TOP | Gravity.LEFT);
        top.topMargin = 300;
        root.addView(gl, top);
        view = new SurfaceView(this);
        view.getHolder().addCallback(this);
        FrameLayout.LayoutParams below = new FrameLayout.LayoutParams(540, 720, Gravity.TOP | Gravity.LEFT);
        below.topMargin = 1100;
        root.addView(view, below);
        root.setOnClickListener(v -> front());
        setContentView(root);

        log("cameras=" + Camera.getNumberOfCameras());
        for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            log(i + " facing=" + info.facing + " orientation=" + info.orientation);
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            try {
                Camera.open(0).release();
                log("WRONG: opened without the permission");
            } catch (RuntimeException e) {
                log("without permission: " + e.getMessage());
            }
        }
        requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        allowed = results.length == 1 && results[0] == PackageManager.PERMISSION_GRANTED;
        log("allowed=" + allowed);
        back();
    }

    // ---- the back camera -----------------------------------------------------------------------

    private void back() {
        if (!allowed || texture == null || camera != null || started != 0) return;
        started = System.nanoTime();
        camera = Camera.open();
        camera.setErrorCallback((error, c) -> log("WRONG: error " + error));
        Camera.Parameters p = camera.getParameters();
        Camera.Size largest = p.getSupportedPictureSizes().get(0);
        log("previews=" + p.getSupportedPreviewSizes().size() + " picture=" + largest.width + "x" + largest.height
                + " focus=" + p.getSupportedFocusModes() + " flash=" + p.getSupportedFlashModes()
                + " zoom=" + p.isZoomSupported() + " " + p.getZoomRatios().get(0) + ".."
                + p.getZoomRatios().get(p.getMaxZoom()) + " angle=" + Math.round(p.getHorizontalViewAngle())
                + " areas=" + p.getMaxNumFocusAreas());
        p.setPreviewSize(123, 456);
        try {
            camera.setParameters(p);
            log("WRONG: took a preview of 123x456");
        } catch (RuntimeException e) {
            log("bad size: " + e.getMessage());
        }
        p = camera.getParameters();
        p.setPreviewSize(WIDTH, HEIGHT);
        p.setPictureSize(1920, 1440);
        p.setRotation(90);
        p.setZoom(0);
        p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
        p.setFocusAreas(Collections.singletonList(new Camera.Area(new Rect(-100, -100, 100, 100), 1000)));
        camera.setParameters(p);
        p = camera.getParameters();
        log("set " + p.getPreviewSize().width + "x" + p.getPreviewSize().height + " area="
                + p.getFocusAreas().get(0).rect + " format=" + p.getPreviewFormat());
        try {
            camera.setPreviewTexture(texture);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        camera.setDisplayOrientation(90);
        int size = WIDTH * HEIGHT * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
        camera.addCallbackBuffer(new byte[size]);
        camera.addCallbackBuffer(new byte[size]);
        camera.setPreviewCallbackWithBuffer((data, c) -> {
            if (++callbacks == 1) {
                log("nv21 " + data.length + " " + yuv(data, 0.25f, 0.25f, false) + yuv(data, 0.75f, 0.25f, false)
                        + yuv(data, 0.75f, 0.75f, false) + yuv(data, 0.25f, 0.75f, false));
            }
            c.addCallbackBuffer(data);
            if (callbacks == 30) c.autoFocus((ok, c2) -> {
                log("focused=" + ok);
                focused = true;
                c2.takePicture(() -> log("shutter"), null, this::picture);
            });
        });
        camera.startPreview();
    }

    /** The colour of the callback's picture at a point: R, G, B, W. */
    private static String yuv(byte[] d, float fx, float fy, boolean yv12) {
        int x = (int) (WIDTH * fx) & ~1, row = (int) (HEIGHT * fy) & ~1;
        int y = d[row * WIDTH + x] & 0xff, u, v;
        int chroma = WIDTH * HEIGHT;
        if (yv12) {
            int stride = WIDTH / 2, at = row / 2 * stride + x / 2;
            v = d[chroma + at] & 0xff;
            u = d[chroma + stride * HEIGHT / 2 + at] & 0xff;
        } else {
            v = d[chroma + row / 2 * WIDTH + x] & 0xff;
            u = d[chroma + row / 2 * WIDTH + x + 1] & 0xff;
        }
        float r = y + 1.402f * (v - 128), g = y - 0.344f * (u - 128) - 0.714f * (v - 128), b = y + 1.772f * (u - 128);
        return name(Color.rgb(clamp(r), clamp(g), clamp(b)));
    }

    private static int clamp(float v) { return Math.max(0, Math.min(255, Math.round(v))); }

    private static String name(int c) {
        boolean r = Color.red(c) > 128, g = Color.green(c) > 128, b = Color.blue(c) > 128;
        return r && g && b ? "W" : r && !g && !b ? "R" : !r && g && !b ? "G" : !r && !g && b ? "B" : "?";
    }

    private void picture(byte[] jpeg, Camera c) {
        Bitmap b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        int w = b.getWidth(), h = b.getHeight(), orientation = -1;
        try {
            orientation = new ExifInterface(new ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0);
        } catch (IOException e) {
            log("WRONG: " + e);
        }
        log("photo " + w + "x" + h + " orientation=" + orientation + " " + name(b.getPixel(w / 4, h / 4))
                + name(b.getPixel(w * 3 / 4, h / 4)) + name(b.getPixel(w * 3 / 4, h * 3 / 4))
                + name(b.getPixel(w / 4, h * 3 / 4)));
        c.startPreview();  // (it stopped for the photo)
        log("back camera done");
    }

    // ---- the front camera ----------------------------------------------------------------------

    private void front() {
        if (camera != null) {
            camera.setPreviewCallbackWithBuffer(null);
            camera.stopPreview();
            camera.release();
            try {
                camera.startPreview();
                log("WRONG: used after release");
            } catch (RuntimeException e) {
                log("after release: " + e.getMessage());
            }
        }
        camera = Camera.open(1);
        Camera.Parameters p = camera.getParameters();
        p.setPreviewSize(WIDTH, HEIGHT);
        p.setPreviewFormat(ImageFormat.YV12);
        camera.setParameters(p);
        try {
            camera.setPreviewDisplay(view.getHolder());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        camera.setDisplayOrientation((360 - 270) % 360);  // (as Camera.setDisplayOrientation documents)
        camera.setOneShotPreviewCallback((data, c) -> log("yv12 " + data.length + " " + yuv(data, 0.25f, 0.25f, true)
                + yuv(data, 0.75f, 0.25f, true) + yuv(data, 0.75f, 0.75f, true) + yuv(data, 0.25f, 0.75f, true)));
        camera.startPreview();
        log("front camera started");
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (camera != null) camera.release();
        camera = null;
    }

    @Override public void surfaceCreated(SurfaceHolder h) { viewReady = true; }
    @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int he) {}
    @Override public void surfaceDestroyed(SurfaceHolder h) { viewReady = false; }

    // ---- OpenGL --------------------------------------------------------------------------------

    private static final String VERTEX = "uniform mat4 uMatrix; attribute vec4 aPosition; attribute vec4 aTexture;\n"
            + "varying vec2 vTexture;\n"
            + "void main() { gl_Position = aPosition; vTexture = (uMatrix * aTexture).xy; }\n";
    private static final String FRAGMENT = "precision mediump float; varying vec2 vTexture;\n"
            + "uniform SAMPLER sTexture;\nvoid main() { gl_FragColor = texture2D(sTexture, vTexture); }\n";

    private volatile SurfaceTexture texture;
    private int external, picture, externalProgram, pictureProgram, width, height, frames;
    private long lastTimestamp;
    private FloatBuffer quad;

    private static int program(String fragment) {
        int p = GLES20.glCreateProgram();
        String[] sources = {VERTEX, fragment};
        int[] types = {GLES20.GL_VERTEX_SHADER, GLES20.GL_FRAGMENT_SHADER}, ok = new int[1];
        for (int i = 0; i < 2; i++) {
            int s = GLES20.glCreateShader(types[i]);
            GLES20.glShaderSource(s, sources[i]);
            GLES20.glCompileShader(s);
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) log("WRONG: shader: " + GLES20.glGetShaderInfoLog(s));
            GLES20.glAttachShader(p, s);
        }
        GLES20.glLinkProgram(p);
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) log("WRONG: program: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig config) {
        externalProgram = program("#extension GL_OES_EGL_image_external : require\n"
                + FRAGMENT.replace("SAMPLER", "samplerExternalOES"));
        pictureProgram = program(FRAGMENT.replace("SAMPLER", "sampler2D"));
        int[] t = new int[2], size = new int[1], type = new int[1];
        GLES20.glGetActiveUniform(externalProgram, GLES20.glGetUniformLocation(externalProgram, "sTexture") == 0 ? 0 : 1,
                size, 0, type, 0);
        String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        log("external extension=" + extensions.contains("GL_OES_EGL_image_external"));
        GLES20.glGenTextures(2, t, 0);
        external = t[0];
        picture = t[1];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, external);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        Bitmap b = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.YELLOW);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, picture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
        int[] bound = new int[2];
        GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, bound, 0);
        GLES20.glGetIntegerv(GLES11Ext.GL_TEXTURE_BINDING_EXTERNAL_OES, bound, 1);
        log("bindings apart=" + (bound[0] == picture && bound[1] == external));
        float[] v = {-1, -1, 0, 0, 1, -1, 1, 0, -1, 1, 0, 1, 1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(v);
        SurfaceTexture st = new SurfaceTexture(external);
        st.setOnFrameAvailableListener(s -> gl.requestRender());
        texture = st;
        runOnUiThread(this::back);
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int w, int h) {
        width = w;
        height = h;
    }

    private void draw(int program, float[] matrix, int left, int w) {
        GLES20.glViewport(left, 0, w, height);
        GLES20.glUseProgram(program);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uMatrix"), 1, false, matrix, 0);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTexture"), 0);
        int[] at = {GLES20.glGetAttribLocation(program, "aPosition"), GLES20.glGetAttribLocation(program, "aTexture")};
        for (int i = 0; i < 2; i++) {
            quad.position(i * 2);
            GLES20.glVertexAttribPointer(at[i], 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(at[i]);
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private String pixel(float fx, float fy) {  // fy from the top
        ByteBuffer p = ByteBuffer.allocateDirect(4);
        GLES20.glReadPixels((int) (width * fx), (int) (height * (1 - fy)), 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, p);
        return name(Color.rgb(p.get(0) & 0xff, p.get(1) & 0xff, p.get(2) & 0xff));
    }

    @Override
    public void onDrawFrame(GL10 unused) {
        GLES20.glClearColor(0, 0, 0, 1);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        // The bitmap's texture stays bound to unit 0 all the time, next to the camera's.
        texture.updateTexImage();
        long timestamp = texture.getTimestamp();
        if (timestamp == 0) return;  // no frame yet
        float[] matrix = new float[16], identity = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
        texture.getTransformMatrix(matrix);
        draw(externalProgram, matrix, 0, width / 2);
        draw(pictureProgram, identity, width / 2, width / 2);
        if (++frames == 1) {
            log("texture " + pixel(0.125f, 0.25f) + pixel(0.375f, 0.25f) + pixel(0.375f, 0.75f) + pixel(0.125f, 0.75f)
                    + " error=" + GLES20.glGetError() + " age=" + (System.nanoTime() - timestamp) / 1000000 + "ms");
        }
        if (frames > 1 && timestamp < lastTimestamp) log("WRONG: time goes backwards");
        lastTimestamp = timestamp;
        if (frames == 60) log("texture fps=" + Math.round(60e9 / (System.nanoTime() - started)));
    }
}
