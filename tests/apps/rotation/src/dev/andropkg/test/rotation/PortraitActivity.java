package dev.andropkg.test.rotation;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Always upright. */
public final class PortraitActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Way.log("portrait created " + (state != null ? "AGAIN " : "") + Way.describe(this));
        Way.Corners v = new Way.Corners(this, "portrait");
        v.onTap = () -> {
            setResult(RESULT_OK, new Intent().putExtra("said", "upright"));
            finish();
        };
        setContentView(v);
    }
}
