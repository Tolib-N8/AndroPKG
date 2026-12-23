package dev.andropkg.test.rotation;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.util.Log;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;

/** What an activity can know about the way the display is turned, and a view that shows it. */
final class Way {
    private Way() {}

    static void log(String s) { Log.i("RotationTest", "[rotation] " + s); System.out.println("[rotation] " + s); }

    static String orientation(Configuration c) {
        return c.orientation == Configuration.ORIENTATION_LANDSCAPE ? "landscape"
                : c.orientation == Configuration.ORIENTATION_PORTRAIT ? "portrait" : "?";
    }

    static String describe(Activity a) {
        Configuration c = a.getResources().getConfiguration();
        Display d = a.getWindowManager().getDefaultDisplay();
        Point size = new Point(), real = new Point();
        d.getSize(size);
        d.getRealSize(real);
        Rect bounds = a.getWindowManager().getCurrentWindowMetrics().getBounds();
        return orientation(c) + " " + a.getString(R.string.way) + " rotation=" + d.getRotation() + " real=" + real.x + "x"
                + real.y + " size=" + size.x + "x" + size.y + " window=" + bounds.width() + "x" + bounds.height()
                + " metrics=" + a.getResources().getDisplayMetrics().widthPixels + " dp=" + c.screenWidthDp + "x"
                + c.screenHeightDp + " sw=" + c.smallestScreenWidthDp
                + " app=" + orientation(a.getApplication().getResources().getConfiguration());
    }

    static String insets(WindowInsets i) {
        Insets bars = i.getInsets(WindowInsets.Type.systemBars());
        DisplayCutout c = i.getDisplayCutout();
        return "bars=" + bars.left + "," + bars.top + "," + bars.right + "," + bars.bottom
                + " status=" + i.isVisible(WindowInsets.Type.statusBars())
                + " cutout=" + (c == null ? "none" : c.getSafeInsetLeft() + "," + c.getSafeInsetTop() + ","
                + c.getSafeInsetRight() + "," + c.getSafeInsetBottom());
    }

    /** A white page with a coloured square in each corner; says where it is touched. */
    static final class Corners extends View {
        final String name;
        Runnable onTap;
        private final Paint p = new Paint();
        private String last = "";

        Corners(Context c, String name) {
            super(c);
            this.name = name;
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight(), s = 200;
            canvas.drawColor(Color.WHITE);
            square(canvas, Color.RED, 0, 0, s);
            square(canvas, Color.GREEN, w - s, 0, s);
            square(canvas, Color.BLUE, 0, h - s, s);
            square(canvas, Color.YELLOW, w - s, h - s, s);
            int[] at = new int[2];
            getLocationOnScreen(at);
            String now = w + "x" + h + " at " + at[0] + "," + at[1] + " " + insets(getRootWindowInsets());
            if (!now.equals(last)) log(name + " drawn " + (last = now));
        }

        private void square(Canvas canvas, int color, int x, int y, int s) {
            p.setColor(color);
            canvas.drawRect(x, y, x + s, y + s, p);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() != MotionEvent.ACTION_UP) return true;
            log(name + " touched " + (int) e.getX() + "," + (int) e.getY());
            if (onTap != null) onTap.run();
            return true;
        }
    }
}
