package dev.andropkg.system;

import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * What is on the screen, for the test scripts (ANDROPKG_TEST_SCRIPT, runtime/graphics/window_jni.cc):
 * "press TEXT" touches what shows TEXT, "views" logs everything. Compose draws its elements by itself and
 * tells of them as a screen reader sees them.
 */
final class TestViews {
    private static final String TAG = "andropkg-views";

    private TestViews() {}

    private static final class Item {
        String text, about;
        final Rect at = new Rect();
    }

    /** Where to touch what shows `text` (or is described with it): x << 32 | y, or -1. */
    static long find(String text) {
        String want = text.toLowerCase(Locale.ROOT);
        List<Item> items = onMain(true);
        Item best = null;
        for (int i = items.size() - 1; i >= 0; i--) {  // (the top window first)
            Item it = items.get(i);
            if (it.text == null || it.at.isEmpty()) continue;
            String has = it.text.toLowerCase(Locale.ROOT);
            if (has.equals(want)) { best = it; break; }
            if (has.contains(want) && (best == null || it.text.length() < best.text.length())) best = it;
        }
        if (best == null) return -1;
        return (long) best.at.centerX() << 32 | best.at.centerY();
    }

    static void dump() {
        for (Item it : onMain(false)) Log.i(TAG, it.about);
    }

    private static List<Item> onMain(boolean touchable) {
        FutureTask<List<Item>> all = new FutureTask<>(() -> all(touchable));
        new Handler(Looper.getMainLooper()).post(all);
        try {
            return all.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable at = new Throwable("where it is");
            at.setStackTrace(Looper.getMainLooper().getThread().getStackTrace());
            Log.w(TAG, "the main thread is busy", at);
            return new ArrayList<>();
        }
    }

    /** The bottom window first; `touchable`: only those that no dialog above them keeps the touches from. */
    private static List<Item> all(boolean touchable) {
        List<Item> out = new ArrayList<>();
        Object global = Hidden.callStatic(Hidden.cls("android.view.WindowManagerGlobal"), "getInstance");
        List<View> roots = new ArrayList<>();
        for (Object root : (List<?>) Hidden.getField(global, "mViews")) roots.add((View) root);
        roots.sort((a, b) -> Integer.compare(WindowManagerImpl.position(a.getWindowToken()), WindowManagerImpl.position(b.getWindowToken())));
        for (View v : roots) {
            if (v.getVisibility() != View.VISIBLE || v.getWindowVisibility() != View.VISIBLE) continue;
            int flags = ((WindowManager.LayoutParams) v.getLayoutParams()).flags;
            if (touchable && (flags & (WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)) == 0) out.clear();
            add(v, "", out);
        }
        return out;
    }

    private static void add(View v, String indent, List<Item> out) {
        Item it = new Item();
        CharSequence s = v instanceof TextView ? ((TextView) v).getText() : null;
        if (s == null || s.length() == 0) s = v.getContentDescription();
        if ((s == null || s.length() == 0) && v instanceof TextView) s = ((TextView) v).getHint();
        if (s != null && s.length() > 0) it.text = s.toString();
        boolean seen = v.isShown() && v.getGlobalVisibleRect(it.at);
        if (!seen) it.at.setEmpty();
        int[] window = new int[2], screen = new int[2];
        v.getLocationInWindow(window);
        v.getLocationOnScreen(screen);
        it.at.offset(screen[0] - window[0], screen[1] - window[1]);
        String about = v.toString();
        it.about = indent + about.substring(about.lastIndexOf('.', about.indexOf('{')) + 1)
                + (v.getPaddingTop() + v.getPaddingBottom() + v.getPaddingLeft() + v.getPaddingRight() > 0
                        ? " padding " + v.getPaddingLeft() + "," + v.getPaddingTop() + "," + v.getPaddingRight() + "," + v.getPaddingBottom() : "")
                + (it.text != null ? " \"" + shortened(it.text) + "\"" : "") + (seen ? "" : " (not seen)");
        out.add(it);
        AccessibilityNodeProvider nodes = v.getAccessibilityNodeProvider();
        if (nodes != null && seen) addNode(nodes, AccessibilityNodeProvider.HOST_VIEW_ID, indent + "  ", out, 0);
        if (!(v instanceof ViewGroup)) return;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) add(((ViewGroup) v).getChildAt(i), indent + "  ", out);
    }

    private static void addNode(AccessibilityNodeProvider nodes, int id, String indent, List<Item> out, int depth) {
        AccessibilityNodeInfo n = depth < 60 ? nodes.createAccessibilityNodeInfo(id) : null;
        if (n == null) return;
        if (id != AccessibilityNodeProvider.HOST_VIEW_ID) {
            Item it = new Item();
            CharSequence s = n.getText();
            if (s == null || s.length() == 0) s = n.getContentDescription();
            if (s != null && s.length() > 0) it.text = s.toString();
            n.getBoundsInScreen(it.at);
            it.about = indent + "node " + n.getClassName() + " " + it.at.toShortString() + (n.isClickable() ? " clickable" : "")
                    + (it.text != null ? " \"" + shortened(it.text) + "\"" : "");
            out.add(it);
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            int child = (int) ((long) Hidden.call(n, "getChildId", i) >> 32);
            if (child != id && child != AccessibilityNodeProvider.HOST_VIEW_ID) addNode(nodes, child, indent + "  ", out, depth + 1);
        }
    }

    private static String shortened(String s) {
        s = s.replace('\n', ' ');
        return s.length() > 70 ? s.substring(0, 70) + "..." : s;
    }
}
