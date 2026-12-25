package dev.andropkg.test.stack;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

/** An activity that says what happens to it and shows its name on a color. */
abstract class Step extends Activity {
    static final String TAG = "StackTest";

    abstract int color();

    /** It is in front, for the n-th time. */
    abstract void front(int n);

    private int times;

    static void say(String s) { Log.i(TAG, "[stack] " + s); }

    private void said(String s) { say(getClass().getSimpleName() + " " + s); }

    TextView label(String text, int color) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        v.setPadding(0, 200, 0, 0);
        v.setBackgroundColor(color);
        return v;
    }

    /** Of 900x900 pixels in the middle; nothing is dimmed behind it. */
    Dialog dialog(String text, int color) {
        Dialog d = new Dialog(this);
        d.requestWindowFeature(Window.FEATURE_NO_TITLE);
        d.setContentView(label(text, color));
        d.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        d.getWindow().setLayout(900, 900);
        d.show();
        return d;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        said("create");
        setContentView(label(getClass().getSimpleName(), color()));
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        said("new intent " + i.getIntExtra("n", 0));
    }

    @Override
    protected void onRestart() { super.onRestart(); said("restart"); }

    @Override
    protected void onResume() {
        super.onResume();
        said("resume");
        int n = ++times;
        View v = getWindow().getDecorView();
        v.postDelayed(() -> front(n), 300);
    }

    @Override
    protected void onPause() { super.onPause(); said("pause"); }

    @Override
    protected void onStop() { super.onStop(); said("stop"); }

    @Override
    protected void onDestroy() { super.onDestroy(); said("destroy"); }
}
