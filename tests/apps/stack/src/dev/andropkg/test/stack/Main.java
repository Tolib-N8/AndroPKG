package dev.andropkg.test.stack;

import android.content.Intent;

/**
 * The task's activities and their windows. Main starts Splash, which is not to be come back to (noHistory);
 * First, Second, and First again, moved to the front (FLAG_ACTIVITY_REORDER_TO_FRONT). Then what is on top of
 * what: a dialog shown in onCreate, before its activity has a window (Early); one that an activity shows under
 * another (Over). The app is debuggable. Logs "[stack] ..." for scripts/test-mac.sh, whose script looks at the colors.
 */
public class Main extends Step {
    @Override
    int color() { return 0xff808080; }

    @Override
    void front(int n) {
        say("main in front, " + n);
        if (n == 1) startActivity(new Intent(this, Splash.class));
        if (n == 2) startActivity(new Intent(this, Early.class));
        if (n == 3) startActivity(new Intent(this, Over.class));
        if (n == 3) getWindow().getDecorView().postDelayed(() -> dialog("dialog of main", 0xffffff00), 1000);
        if (n == 4 && System.getProperty("andropkg.test.autofinish") != null) getWindow().getDecorView().postDelayed(this::finish, 3000);
    }
}
