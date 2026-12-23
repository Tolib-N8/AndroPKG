package dev.andropkg.system.webview;

import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.WebView;
import android.widget.TextView;

import dev.andropkg.system.Hidden;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Where a WebView's page is: iOS's view of it lies below the display's picture, where the window
 * has a hole (runtime/graphics/web_layers.h), so that what the app draws over the page is seen.
 * Above the picture, over everything, where a hole won't do: the page is translucent and has more
 * than a plain colour behind it, or the view fades or is drawn into a layer.
 */
final class Placement {
    static final int HIDDEN = 0, ABOVE = 1, BELOW = 2;

    int place = -1;
    final int[] at = new int[9];  // the view and what is seen of it (left, top, right, bottom), the display's width
    float alpha;                  // (above)
    long window;                  // its SurfaceControl's native object
    int[] covers = {};            // rectangles of views over it that take touches
    int background;               // behind the page

    private final WebView view;
    private final Rect rect = new Rect();
    private final int[] onScreen = new int[2], inWindow = new int[2];
    private static final Map<Class<?>, Boolean> touchable = new HashMap<>();

    Placement(WebView view) { this.view = view; }

    /** Looks where the view is now, for a page with this background. Whether anything is new. */
    boolean update(int color) {
        int wasPlace = place, wasBackground = background;
        long wasWindow = window;
        float wasAlpha = alpha;
        int[] was = at.clone(), wasCovers = covers;
        place = look(color);
        if (place == HIDDEN) return wasPlace != HIDDEN;
        return place != wasPlace || window != wasWindow || alpha != wasAlpha || background != wasBackground
                || !Arrays.equals(at, was) || !Arrays.equals(covers, wasCovers);
    }

    private int look(int color) {
        if (!view.isAttachedToWindow() || !view.isShown() || view.getWindowVisibility() != View.VISIBLE
                || !view.getGlobalVisibleRect(rect)) {
            return HIDDEN;
        }
        view.getLocationOnScreen(onScreen);
        view.getLocationInWindow(inWindow);
        int dx = onScreen[0] - inWindow[0], dy = onScreen[1] - inWindow[1];
        at[0] = onScreen[0];
        at[1] = onScreen[1];
        at[2] = at[0] + view.getWidth();
        at[3] = at[1] + view.getHeight();
        at[4] = rect.left + dx;
        at[5] = rect.top + dy;
        at[6] = rect.right + dx;
        at[7] = rect.bottom + dy;
        at[8] = view.getResources().getDisplayMetrics().widthPixels;
        alpha = 1;
        boolean layer = false;
        for (View v = view; v != null; v = parent(v)) {
            alpha *= v.getAlpha() * v.getTransitionAlpha();
            layer |= v.getLayerType() != View.LAYER_TYPE_NONE;
        }
        Integer behind = color >>> 24 == 0xff ? (Integer) color : behind(color);
        background = behind != null ? behind : color;
        Object root = Hidden.call(view, "getViewRootImpl");
        Object surface = root != null ? Hidden.call(root, "getSurfaceControl") : null;
        window = surface != null ? (long) Hidden.getField(surface, "mNativeObject") : 0;
        if (alpha <= 0) return HIDDEN;
        if (behind == null || layer || alpha < 1 || window == 0) return ABOVE;
        covers = covers(dx, dy);
        return BELOW;
    }

    private static View parent(View v) {
        ViewParent p = v.getParent();
        return p instanceof View ? (View) p : null;
    }

    /** Whether `other`, a child of the same parent, is drawn after `v`. */
    private static boolean over(ViewGroup parent, int other, View v) {
        float a = parent.getChildAt(other).getZ(), b = v.getZ();
        return a != b ? a > b : other > parent.indexOfChild(v);
    }

    // ---- what is behind a translucent page

    /** The colour that is seen through `color`; null: a picture, or other views. */
    private Integer behind(int color) {
        Rect other = new Rect();
        Drawable own = view.getBackground();
        if (own != null && !(own instanceof ColorDrawable)) return null;
        if (own != null) color = blend(color, ((ColorDrawable) own).getColor());
        for (View v = view; color >>> 24 != 0xff; ) {
            ViewParent p = v.getParent();
            if (!(p instanceof ViewGroup)) return null;
            ViewGroup g = (ViewGroup) p;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c != v && c.getVisibility() == View.VISIBLE && !over(g, i, v) && c.getGlobalVisibleRect(other)
                        && Rect.intersects(other, rect)) {
                    return null;
                }
            }
            Drawable d = g.getBackground();
            if (d instanceof ColorDrawable) {
                color = blend(color, ((ColorDrawable) d).getColor());
            } else if (d != null) {
                return null;
            }
            v = g;
        }
        return color;
    }

    private static int blend(int over, int under) {
        int a = over >>> 24, b = (under >>> 24) * (255 - a) / 255, sum = a + b;
        if (sum == 0) return 0;
        int c = sum << 24;
        for (int shift = 0; shift < 24; shift += 8) {
            c |= (((over >> shift & 0xff) * a + (under >> shift & 0xff) * b) / sum) << shift;
        }
        return c;
    }

    // ---- what is over the page

    private int[] covers(int dx, int dy) {
        List<Rect> all = new ArrayList<>();
        for (int i = 0; i < view.getChildCount(); i++) collect(view.getChildAt(i), all);
        for (View v = view; v.getParent() instanceof ViewGroup; v = (View) v.getParent()) {
            ViewGroup g = (ViewGroup) v.getParent();
            for (int i = 0; i < g.getChildCount(); i++) {
                if (g.getChildAt(i) != v && over(g, i, v)) collect(g.getChildAt(i), all);
            }
        }
        int[] r = new int[all.size() * 4];
        for (int i = 0; i < all.size(); i++) {
            Rect c = all.get(i);
            r[4 * i] = c.left + dx;
            r[4 * i + 1] = c.top + dy;
            r[4 * i + 2] = c.right + dx;
            r[4 * i + 3] = c.bottom + dy;
        }
        return r;
    }

    /** Those that would use a touch. (The others that do are noticed when the page's WebView doesn't get it.) */
    private void collect(View v, List<Rect> all) {
        Rect r = new Rect();
        if (v.getVisibility() != View.VISIBLE || !v.getGlobalVisibleRect(r) || !r.intersect(rect)) return;
        if (takesTouches(v)) {
            all.add(r);
        } else if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), all);
        }
    }

    private static boolean takesTouches(View v) {
        if (v.isClickable() || v.isLongClickable() || v.isContextClickable() || v instanceof WebView) return true;
        Object listeners = Hidden.getField(v, "mListenerInfo");
        if (listeners != null && Hidden.getField(listeners, "mOnTouchListener") != null) return true;
        if (v instanceof ViewGroup) {  // one that scrolls
            return v.canScrollVertically(1) || v.canScrollVertically(-1) || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1);
        }
        return v.isEnabled() && touchable.computeIfAbsent(v.getClass(), c -> {
            try {
                Class<?> by = c.getMethod("onTouchEvent", MotionEvent.class).getDeclaringClass();
                return by != View.class && by != TextView.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        });
    }
}
