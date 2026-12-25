package dev.andropkg.test.stack;

import android.content.Intent;

public class Splash extends Step {
    @Override
    int color() { return 0xff008080; }

    @Override
    void front(int n) { startActivity(new Intent(this, First.class)); }
}
