package dev.andropkg.test.settings;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.widget.TextView;

/** Lives through every change. */
public final class KeptActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Say.log("kept created " + Say.all(this));
        TextView v = new TextView(this) {
            @Override protected void onConfigurationChanged(Configuration c) {
                super.onConfigurationChanged(c);
                Say.log("view told " + c.getLocales().toLanguageTags() + " font=" + c.fontScale);
            }
        };
        v.setText(R.string.hello);
        v.setOnClickListener(w -> finish());
        setContentView(v);
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        Say.log("kept told " + Say.all(this));
    }
}
