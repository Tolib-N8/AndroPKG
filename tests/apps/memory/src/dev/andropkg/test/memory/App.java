package dev.andropkg.test.memory;

import android.app.Application;

/** Told of memory before the activities are. */
public class App extends Application {
    static byte[][] cache;  // what an app keeps for its pictures: dropped when it is hidden
    static boolean wasHidden;

    static void say(String s) { System.out.println("[memory] " + s); }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        say("app trim " + level);
        if (level >= TRIM_MEMORY_UI_HIDDEN) cache = null;
    }

    @Override public void onLowMemory() {
        super.onLowMemory();
        say("app low memory");
    }
}
