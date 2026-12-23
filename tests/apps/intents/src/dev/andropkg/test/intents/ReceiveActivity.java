package dev.andropkg.test.intents;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

public class ReceiveActivity extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i("IntentsTest", "[intents] WRONG: shared with itself");
        finish();
    }
}
