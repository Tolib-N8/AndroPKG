package dev.andropkg.test.rotation;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.WindowManager;

/** Always sideways, whichever side is up, over the whole display with the cutout, as games are. */
public final class LandscapeActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Way.log("landscape created " + (state != null ? "AGAIN " : "") + Way.describe(this));
        Way.Corners v = new Way.Corners(this, "landscape");
        v.onTap = () -> {
            setResult(RESULT_OK, new Intent().putExtra("said", "sideways"));
            finish();
        };
        getWindow().getAttributes().layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setDecorFitsSystemWindows(false);
        setContentView(v);
    }
}
