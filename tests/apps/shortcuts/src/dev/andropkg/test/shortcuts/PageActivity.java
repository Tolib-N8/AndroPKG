package dev.andropkg.test.shortcuts;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/** What the shortcuts open. */
public class PageActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView t = new TextView(this);
        t.setText("Page");
        setContentView(t);
        Log.i("ShortcutsTest", "[shortcuts] page " + getIntent().getAction() + " " + getIntent().getStringExtra("to")
                + " " + getIntent().getLongExtra("number", 0));
    }
}
