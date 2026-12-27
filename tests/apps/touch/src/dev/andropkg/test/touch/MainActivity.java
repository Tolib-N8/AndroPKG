package dev.andropkg.test.touch;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import java.util.ArrayList;
import java.util.List;

/**
 * Multi-touch: a two-finger pinch (ANDROPKG_TEST_SCRIPT "pinch") must arrive as DOWN,
 * POINTER_DOWN, moves with both fingers, POINTER_UP, UP, and make ScaleGestureDetector zoom.
 * One that glides evenly ("glide") must be as even from frame to frame, whenever its places arrive.
 */
public class MainActivity extends Activity {
    static final String TAG = "TouchTest";
    int maxPointers, pointerDowns, pointerUps, moves;
    float scale = 1f;
    float at = Float.NaN;  // of the one finger
    final List<float[]> frames = new ArrayList<>();  // {ms, y} as each was drawn
    long begun;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ScaleGestureDetector detector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                scale *= d.getScaleFactor();
                return true;
            }
        });
        View view = new View(this) {
            @Override public boolean onTouchEvent(MotionEvent e) {
                detector.onTouchEvent(e);
                glide(e);
                maxPointers = Math.max(maxPointers, e.getPointerCount());
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_POINTER_DOWN: pointerDowns++; break;
                    case MotionEvent.ACTION_POINTER_UP: pointerUps++; break;
                    case MotionEvent.ACTION_MOVE: if (e.getPointerCount() == 2) moves += 1 + e.getHistorySize(); break;
                    case MotionEvent.ACTION_UP:
                        Log.i(TAG, "[touch] pointers=" + maxPointers + " pointerDown=" + pointerDowns + " pointerUp="
                                + pointerUps + " twoFingerMoves=" + (moves > 5) + " zoomed=" + (scale > 1.5f));
                        break;
                }
                return true;
            }
        };
        view.setBackgroundColor(0xff202020);
        setContentView(view);
    }

    void glide(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            frames.clear();
            begun = System.nanoTime();
            at = e.getY();
            Choreographer.getInstance().postFrameCallback(this::frame);
        } else if (e.getActionMasked() == MotionEvent.ACTION_MOVE && e.getPointerCount() == 1) {
            at = e.getY();
        } else if (!Float.isNaN(at)) {
            at = Float.NaN;
            if (e.getActionMasked() == MotionEvent.ACTION_UP) report();
        }
    }

    void frame(long time) {
        if (Float.isNaN(at)) return;
        frames.add(new float[] {(time - begun) / 1e6f, at});
        Choreographer.getInstance().postFrameCallback(this::frame);
    }

    /** How much the speed from frame to frame differs from that of the whole way, which the finger had all the time. */
    void report() {
        int from = 5, to = frames.size() - 5;
        if (to - from < 10) return;
        float[] a = frames.get(from), b = frames.get(to);
        float speed = (b[1] - a[1]) / (b[0] - a[0]);
        double sum = 0;
        for (int i = from; i < to; i++) {
            float[] f = frames.get(i), g = frames.get(i + 1);
            double off = (g[1] - f[1]) / (g[0] - f[0]) / speed - 1;
            sum += off * off;
        }
        double uneven = Math.sqrt(sum / (to - from));
        Log.i(TAG, String.format(java.util.Locale.US, "[touch] glide: frames>30=%b even=%b (%.0f %%, %.1f ms a frame)",
                frames.size() > 30, uneven < 0.25, uneven * 100, (b[0] - a[0]) / (to - from)));
    }
}
