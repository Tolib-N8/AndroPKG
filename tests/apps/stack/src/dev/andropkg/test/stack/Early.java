package dev.andropkg.test.stack;

import android.os.Bundle;

/** Its dialog's window is there before its own: which is under it all the same. */
public class Early extends Step {
    @Override
    int color() { return 0xffff00ff; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        dialog("early dialog", 0xffff0000).setOnCancelListener(d -> finish());
    }

    @Override
    void front(int n) {}
}
