package dev.andropkg.test.notify;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

/** Opened by links and by notifications. */
public final class PageActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(new TextView(this));
        show("created", getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        show("told", intent);
    }

    private void show(String how, Intent i) {
        String what = i.getData() != null ? i.getData() + " " + i.getAction() + " " + i.getCategories()
                : "from " + i.getStringExtra("from");
        MainActivity.log("page " + how + " " + what + " root=" + isTaskRoot());
        ((TextView) ((android.view.ViewGroup) findViewById(android.R.id.content)).getChildAt(0)).setText(what);
    }
}
