package dev.andropkg.test.rotation;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.Bundle;

/** Created again for each way the device is held, with its state; opens the others one by one. */
public final class MainActivity extends Activity {
    private int created, step;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        created = state != null ? state.getInt("created") + 1 : 0;
        step = state != null ? state.getInt("step") : 0;
        Way.log("main created " + created + " " + Way.describe(this));
        if (state == null) {
            DisplayManager dm = getApplication().getSystemService(DisplayManager.class);
            dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int id) {}
                @Override public void onDisplayRemoved(int id) {}
                @Override public void onDisplayChanged(int id) {
                    Way.log("display changed: rotation " + dm.getDisplay(id).getRotation());
                }
            }, null);
            getApplication().registerComponentCallbacks(new android.content.ComponentCallbacks() {
                @Override public void onConfigurationChanged(Configuration c) {
                    Way.log("application " + Way.orientation(c));
                }
                @Override public void onLowMemory() {}
            });
        }
        Way.Corners v = new Way.Corners(this, "main");
        v.onTap = this::next;
        setContentView(v);
    }

    private void next() {
        Class<?>[] steps = {PlayerActivity.class, LandscapeActivity.class, PortraitActivity.class};
        if (step == steps.length) {
            finish();
            return;
        }
        startActivityForResult(new Intent(this, steps[step++]), step);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        Way.log("main result " + request + " " + (data != null ? data.getStringExtra("said") : "none"));
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("created", created);
        state.putInt("step", step);
    }

    @Override protected void onResume() {
        super.onResume();
        Way.log("main resumed " + Way.orientation(getResources().getConfiguration()));
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        Way.log("main destroyed" + (isChangingConfigurations() ? " to change" : isFinishing() ? " for good" : ""));
    }
}
