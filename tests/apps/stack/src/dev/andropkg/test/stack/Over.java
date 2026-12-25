package dev.andropkg.test.stack;

import android.os.Bundle;
import android.view.Gravity;
import android.widget.FrameLayout;

/** It covers the left half only; what is under it shows on the right. */
public class Over extends Step {
    @Override
    int color() { return 0; }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout all = new FrameLayout(this);
        all.addView(label("over", 0xff00ffff), new FrameLayout.LayoutParams(540, -1, Gravity.LEFT));
        setContentView(all);
    }

    @Override
    void front(int n) {}
}
