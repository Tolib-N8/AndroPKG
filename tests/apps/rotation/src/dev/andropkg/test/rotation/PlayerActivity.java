package dev.andropkg.test.rotation;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Bundle;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowInsets;
import android.widget.FrameLayout;

/** Handles the turns itself: stays, with a SurfaceView; asks for landscape and the whole screen. */
public final class PlayerActivity extends Activity {
    private int taps;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Way.log("player created " + (state != null ? "AGAIN " : "") + Way.describe(this));
        FrameLayout f = new FrameLayout(this);
        Way.Corners v = new Way.Corners(this, "player");
        v.onTap = this::tapped;
        f.addView(v);
        SurfaceView s = new SurfaceView(this);
        s.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {}
            @Override public void surfaceDestroyed(SurfaceHolder h) {}
            @Override public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
                Way.log("surface " + w + "x" + hh);
                Canvas c = h.lockCanvas();
                c.drawColor(w > hh ? Color.MAGENTA : Color.CYAN);
                h.unlockCanvasAndPost(c);
            }
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -1);
        lp.setMargins(300, 300, 300, 300);
        f.addView(s, lp);
        setContentView(f);
    }

    private void tapped() {
        switch (taps++) {
            case 0:
                setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
                Way.log("player asks for " + getRequestedOrientation());
                getWindow().getInsetsController().hide(WindowInsets.Type.systemBars());
                break;
            case 1:
                getWindow().getInsetsController().show(WindowInsets.Type.systemBars());
                AlertDialog d = new AlertDialog.Builder(this).setTitle("Turned?").setCancelable(false)
                        .setPositiveButton("Yes", (x, y) -> Way.log("dialog answered")).create();
                d.show();
                d.getButton(AlertDialog.BUTTON_POSITIVE).post(() -> {
                    android.view.View b = d.getButton(AlertDialog.BUTTON_POSITIVE);
                    int[] at = new int[2];
                    b.getLocationOnScreen(at);
                    Way.log("dialog button at " + at[0] + "," + at[1]);
                });
                break;
            default:
                setResult(RESULT_OK, new Intent().putExtra("said", "played"));
                finish();
        }
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        Way.log("player told " + Way.describe(this));
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        Way.log("player destroyed");
    }
}
