package dev.andropkg.test.stack;

import android.content.Intent;

public class First extends Step {
    @Override
    int color() { return 0xff00ff00; }

    @Override
    void front(int n) {
        if (n == 1) startActivity(new Intent(this, Second.class));
        else finish();
    }
}
