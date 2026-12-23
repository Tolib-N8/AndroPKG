package dev.andropkg.test.intents;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

public class RedirectActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i("IntentsTest", "[intents] redirect " + getIntent().getAction() + " code=" + getIntent().getData().getQueryParameter("code"));
        finish();
    }
}
