package dev.andropkg.test.ndkcamera;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.File;

/**
 * libcamera2ndk from native code (jni/ndkcamera/camera.c) on the test camera, whose picture has a red,
 * a green, a blue and a white quarter, clockwise from the sensor's top left; one log line per step.
 */
public class MainActivity extends Activity {
    static {
        System.loadLibrary("ndkcamera");
    }

    static native String list();
    static native String fromJava(Object characteristics);
    static native String denied();
    static native String open();
    static native String requests();
    static native String preview(Surface s);
    static native String photo(String path);
    static native String sessions();
    static native String taken();
    static native String close();

    private TextureView view;

    private void log(String s) {
        Log.i("NdkCameraTest", "[ndkcam] " + s);
    }

    private static char quarter(Bitmap b, int x, int y) {
        int p = b.getPixel(x, y);
        boolean r = Color.red(p) > 150, g = Color.green(p) > 150, bl = Color.blue(p) > 150;
        return r && g && bl ? 'W' : r && !g && !bl ? 'R' : g && !r && !bl ? 'G' : bl && !r && !g ? 'B' : '?';
    }

    /** Clockwise from the top left. */
    private static String quarters(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        return "" + quarter(b, w / 4, h / 4) + quarter(b, 3 * w / 4, h / 4) + quarter(b, 3 * w / 4, 3 * h / 4)
                + quarter(b, w / 4, 3 * h / 4);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new TextureView(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(480, 640));
        setContentView(root);
        log("list: " + list());
        try {
            CameraManager manager = (CameraManager) getSystemService(Context.CAMERA_SERVICE);
            CameraCharacteristics c = manager.getCameraCharacteristics("0");
            log("java: " + fromJava(c) + " " + fromJava("no camera's"));
        } catch (Exception e) {
            log("WRONG " + e);
        }
        log("denied: " + denied());
        requestPermissions(new String[] {Manifest.permission.CAMERA}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        new Thread(() -> {
            log("open: " + open());
            log("requests: " + requests());
            for (int i = 0; i < 100 && !view.isAvailable(); i++) SystemClock.sleep(20);
            view.getSurfaceTexture().setDefaultBufferSize(1280, 960);
            log("preview: " + preview(new Surface(view.getSurfaceTexture())));
            runOnUiThread(() -> log("view: " + quarters(view.getBitmap())));
            File file = new File(getCacheDir(), "photo.jpg");
            log("photo: " + photo(file.getPath()));
            Bitmap b = BitmapFactory.decodeFile(file.getPath());
            log("jpeg: " + (b == null ? "none" : b.getWidth() + "x" + b.getHeight() + " " + quarters(b)));
            log("sessions: " + sessions());
            log("taken: " + taken());
            log("close: " + close());
            log("done");
        }).start();
    }
}
