package dev.andropkg.test.ndkmedia;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;

import java.io.File;

/** libmediandk from native code (jni/ndkmedia/media.c); one log line per step. */
public class MainActivity extends Activity {
    static {
        System.loadLibrary("ndkmedia");
    }

    static native String formats();
    static native String encode(String path);
    static native String extract();
    static native String decodeToImages();
    static native String play(Surface s);
    static native String images();
    static native String audio();
    static native String surfaces();
    static native String wrong();

    private void log(String s) {
        Log.i("NdkMediaTest", "[ndkmedia] " + s);
    }

    private static boolean bright(Bitmap b, int x, int y) {
        int p = b.getPixel(x, y);
        return Color.red(p) > 240 && Color.green(p) > 240 && Color.blue(p) > 240;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextureView view = new TextureView(this);
        FrameLayout root = new FrameLayout(this);
        root.addView(view, new FrameLayout.LayoutParams(240, 320));
        setContentView(root);
        new Thread(() -> {
            log("formats: " + formats());
            log("encode: " + encode(new File(getCacheDir(), "film.mp4").getPath()));
            log("extract: " + extract());
            log("decode: " + decodeToImages());
            for (int i = 0; i < 100 && !view.isAvailable(); i++) SystemClock.sleep(20);
            log("play: " + play(new Surface(view.getSurfaceTexture())));
            runOnUiThread(() -> {
                Bitmap b = view.getBitmap();
                log("view: " + b.getWidth() + "x" + b.getHeight() + " right=" + bright(b, 220, 160) + " left="
                        + bright(b, 20, 160) + " top=" + bright(b, 100, 10) + " bottom=" + bright(b, 100, 310));
            });
            log("images: " + images());
            log("audio: " + audio());
            log("surfaces: " + surfaces());
            log("wrong: " + wrong());
            log("done");
        }).start();
    }
}
