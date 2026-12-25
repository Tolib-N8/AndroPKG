package dev.andropkg.test.stack;

import android.content.Intent;

public class Second extends Step {
    @Override
    int color() { return 0xff0000ff; }

    @Override
    void front(int n) {
        if (n == 1) startActivity(new Intent(this, First.class).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT).putExtra("n", 7));
        else finish();
    }
}
