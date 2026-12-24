package dev.andropkg.test.notify;

/** Never opened by a link: it is not exported. */
public final class InnerActivity extends android.app.Activity {
    @Override protected void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        MainActivity.log("WRONG: opened from outside");
        finish();
    }
}
