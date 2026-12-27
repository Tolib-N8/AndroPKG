package dev.andropkg.system;

import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.DisplayCutout;
import android.view.SurfaceControl;
import android.view.WindowInsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * android.view.IWindowManager and the per-client IWindowSession: what WindowManagerService
 * does for one app. Every window covers the display; each gets a SurfaceControl whose
 * buffer the host shows (no compositor: iOS composes the result).
 */
final class WindowManagerImpl {
    private static final String TAG = "andropkg";
    static final boolean DEBUG = System.getProperty("andropkg.debug.window") != null;

    static DisplayManagerImpl display;
    private static final Session session = new Session();
    private final LocalService.LocalBinder sessionBinder = LocalService.create("android.view.IWindowSession", session);

    WindowManagerImpl(DisplayManagerImpl display) {
        WindowManagerImpl.display = display;
    }

    // IWindowManager
    public Object openSession(Object callback) { return sessionBinder.iface; }
    public float getCurrentAnimatorScale() { return 1f; }
    public int getInitialDisplayDensity(int displayId) { return display.dpi; }
    public int getBaseDisplayDensity(int displayId) { return display.dpi; }
    public boolean hasNavigationBar(int displayId) { return false; }
    public boolean isKeyguardLocked() { return false; }
    public boolean isKeyguardSecure(int userId) { return BiometricImpl.status(true) == 0; }
    public int getDefaultDisplayRotation() { return display.rotation; }
    public boolean isRotationFrozen() { return false; }
    public boolean isDisplayRotationFrozen(int displayId) { return false; }

    /** Whether the screen was touched last: a key leaves touch mode, and the next window shows its focus. */
    private static boolean touchMode = true;

    public boolean isInTouchMode(int displayId) { return touchMode; }
    public void setInTouchMode(boolean on, int displayId) { touchMode = on; }
    public void setInTouchModeOnAllDisplays(boolean on) { touchMode = on; }

    // Rotation watchers (IRotationWatcher).
    private static final List<Object> watchers = new ArrayList<>();
    public int watchRotation(Object watcher, int displayId) {
        synchronized (watchers) {
            watchers.add(watcher);
        }
        return display.rotation;
    }
    public void removeRotationWatcher(Object watcher) {
        synchronized (watchers) {
            watchers.removeIf(w -> ((android.os.IInterface) w).asBinder() == ((android.os.IInterface) watcher).asBinder());
        }
    }

    // getWindowInsets(int displayId, IBinder token, InsetsState out): WindowMetrics.getWindowInsets
    public boolean getWindowInsets(int displayId, IBinder token, Object outInsetsState) {
        fillInsets(outInsetsState);
        return false;  // (the display is not round)
    }

    /** The display was turned: its watchers hear it, and its windows are laid out again. */
    static void rotationChanged(int rotation) {
        List<Object> to;
        synchronized (watchers) {
            to = new ArrayList<>(watchers);
        }
        for (Object w : to) {
            try {
                Hidden.call(w, "onRotationChanged", rotation);
            } catch (RuntimeException e) {
                Log.w(TAG, "rotation watcher", e);
            }
        }
    }

    /** After the activities know their new configuration (ActivityStack.updateOrientation). */
    static void resizeWindows() { session.resizeAll(true); }

    private static int toldRotation = -1;

    /** Has the compositor lay out for the display as it is turned now. */
    static void tellDisplay() {
        if (toldRotation == display.rotation) return;
        nativeSetDisplay(display.width, display.height, display.rotation);
        toldRotation = display.rotation;
    }

    /**
     * The display as an app window's Configuration sees it (bounds, size in dp, density), as
     * DisplayContent computes it: the app bounds leave out the navigation bar and the cutout, the
     * size in dp the status bar too.
     */
    static void applyDisplay(Configuration config) {
        int w = display.width, h = display.height, dpi = display.dpi;
        Rect app = display.appBounds();
        config.densityDpi = dpi;
        config.screenWidthDp = app.width() * 160 / dpi;
        config.screenHeightDp = (app.bottom - Math.max(app.top, display.insetTop)) * 160 / dpi;
        config.smallestScreenWidthDp = Math.min(w, h) * 160 / dpi;
        config.orientation = h >= w ? Configuration.ORIENTATION_PORTRAIT : Configuration.ORIENTATION_LANDSCAPE;
        int layout = (int) Hidden.callStatic(Configuration.class, "resetScreenLayout", config.screenLayout);
        config.screenLayout = (int) Hidden.callStatic(Configuration.class, "reduceScreenLayout", layout,
                Math.max(w, h) * 160 / dpi, Math.min(w, h) * 160 / dpi);
        Object wc = Hidden.getField(config, "windowConfiguration");
        Rect bounds = new Rect(0, 0, w, h);
        Hidden.call(wc, "setBounds", bounds);
        Hidden.call(wc, "setAppBounds", app);
        Hidden.call(wc, "setMaxBounds", bounds);
        Hidden.call(wc, "setWindowingMode", 1 /* WINDOWING_MODE_FULLSCREEN */);
        Hidden.call(wc, "setRotation", display.rotation);
        Hidden.call(wc, "setDisplayRotation", display.rotation);
        Hidden.setField(config, "seq", display.sequence);  // (which of two configurations is newer)
    }

    /** The display frame and the system bars an app window must keep clear of. */
    static void fillInsets(Object insetsState) {
        int w = display.width, h = display.height;
        Hidden.call(insetsState, "setDisplayFrame", new Rect(0, 0, w, h));
        Hidden.call(insetsState, "setDisplayShape", display.shape());
        addBar(insetsState, 0, WindowInsets.Type.statusBars(), new Rect(0, 0, w, display.insetTop));
        addBar(insetsState, 1, WindowInsets.Type.navigationBars(), new Rect(0, h - display.insetBottom, w, h));
        addBar(insetsState, 0, WindowInsets.Type.ime(), new Rect(0, h - Math.min(imeHeight, h * 2 / 3), w, h));
        DisplayCutout cutout = display.cutout;
        if (cutout != null) {
            Hidden.call(insetsState, "setDisplayCutout", cutout);
            int type = WindowInsets.Type.displayCutout();
            addBar(insetsState, 0, type, new Rect(0, 0, cutout.getSafeInsetLeft(), h));
            addBar(insetsState, 1, type, new Rect(0, 0, w, cutout.getSafeInsetTop()));
            addBar(insetsState, 2, type, new Rect(w - cutout.getSafeInsetRight(), 0, w, h));
            addBar(insetsState, 3, type, new Rect(0, h - cutout.getSafeInsetBottom(), w, h));
        }
    }

    private static void addBar(Object insetsState, int index, int type, Rect frame) {
        int id = (int) Hidden.callStatic(Hidden.cls("android.view.InsetsSource"), "createId", null, index, type);
        if (frame.isEmpty()) {
            Hidden.call(insetsState, "removeSource", id);
            return;
        }
        // (A new one each time: the window keeps those it was given last, and compares.)
        Object source = Hidden.newInstance(Hidden.cls("android.view.InsetsSource"), id, type);
        Hidden.call(source, "setFrame", frame);
        Hidden.call(source, "setVisible", type == WindowInsets.Type.ime() ? imeShown
                : (type & WindowInsets.Type.systemBars() & ~shownBars) == 0);
        Hidden.call(insetsState, "addSource", source);
    }

    /** The system bars shown now (WindowInsets.Type): the app in front may hide them. */
    static int shownBars = WindowInsets.Type.systemBars();

    /** The keyboard: how much of the display it covers from below (hidden, it keeps its size). */
    static int imeHeight;
    static boolean imeShown;
    private static IBinder imeTarget;  // the window it types into: that one shows and hides it, animated

    static void imeCovers(int height) { session.imeCovers(height); }
    /** The windows of an activity that has come to the front. */
    static void toFront(IBinder activity) {
        if (android.os.Looper.getMainLooper().isCurrentThread()) session.toFront(activity);
        else new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> session.toFront(activity));
    }
    /** How far up a window is (by its IWindow), -1: it is not there. */
    static int position(IBinder window) { return session.position(window); }
    static void setImeTarget(IBinder window, boolean show, boolean hide) { session.setImeTarget(window, show, hide); }

    /** The process's configuration: the phone's settings, on this display. */
    static Configuration displayConfiguration() {
        Configuration c = new Configuration(android.content.res.Resources.getSystem().getConfiguration());
        HostSettings.apply(c);
        applyDisplay(c);
        return c;
    }

    /** What an activity's own configuration says over the process's: the display, nothing else. */
    static Configuration displayOverride() {
        Configuration c = new Configuration();
        applyDisplay(c);
        return c;
    }

    /** android.view.IWindowSession: window frames, z-order and surfaces, as WMS computes them. */
    static final class Session {
        /** One window of the app: what WMS's WindowState tracks. */
        private static final class Win {
            final int id;
            final Object window;  // IWindow
            final IBinder client;
            final Win parent;  // sub-windows (panels, popups): the window they are attached to
            final android.view.WindowManager.LayoutParams attrs = new android.view.WindowManager.LayoutParams();
            int requestedVisibleTypes = android.view.WindowInsets.Type.systemBars();
            SurfaceControl sc;
            boolean visible;
            int requestedWidth = -1, requestedHeight = -1;
            final Rect frame = new Rect();
            final Object configuration = Hidden.newInstance(Hidden.cls("android.util.MergedConfiguration"));  // reported last

            Win(int id, Object window, Win parent, android.view.WindowManager.LayoutParams attrs) {
                this.id = id;
                this.window = window;
                this.client = key(window);
                this.parent = parent;
                this.attrs.copyFrom(attrs);
            }

            /** Itself, or the window its parents come from. */
            Win root() { return parent != null ? parent.root() : this; }
        }

        private final Map<IBinder, Win> windows = java.util.Collections.synchronizedMap(new HashMap<>());
        private final List<Win> order = new ArrayList<>();  // the same, the topmost last (synchronized: any thread may have windows)
        private int nextId = 1;
        private final Object layout = Hidden.newInstance(Hidden.cls("android.view.WindowLayout"));

        private static IBinder key(Object window) {
            return ((android.os.IInterface) window).asBinder();
        }

        private static boolean isSubWindow(int type) {
            return type >= 1000 && type <= 1999;  // FIRST_SUB_WINDOW .. LAST_SUB_WINDOW
        }

        /** How far above the window it belongs to a sub-window is (WindowManagerPolicy.getSubWindowLayerFromTypeLw). */
        private static int subLayer(int type) {
            switch (type) {
                case 1001: return -2;  // TYPE_APPLICATION_MEDIA: below it
                case 1004: return -1;  // TYPE_APPLICATION_MEDIA_OVERLAY
                case 1002: return 2;   // TYPE_APPLICATION_SUB_PANEL
                case 1005: return 3;   // TYPE_APPLICATION_ABOVE_SUB_PANEL
                default: return 1;     // PANEL, ATTACHED_DIALOG
            }
        }

        /** Application windows, then system ones: toasts, then overlays. */
        private static int layer(Win root) {
            return root.attrs.type < 1000 ? 0 : root.attrs.type == android.view.WindowManager.LayoutParams.TYPE_TOAST ? 1 : 2;
        }

        /**
         * Puts a new window where WMS has it. The windows of an activity are together, in the order of the
         * activities; its own is under its others, whichever came first (a dialog from onCreate is there
         * before it). Sub-windows are around the one they belong to.
         */
        private void insert(Win w) {
            List<IBinder> activities = AndroPkgSystem.stack.tokens();
            synchronized (order) {
                order.add(placeFor(w, activities), w);
            }
            tellOrder();
        }

        private int placeFor(Win w, List<IBinder> activities) {
            if (w.parent != null) {
                Win root = w.root();
                int sub = subLayer(w.attrs.type), at = order.indexOf(root);
                if (sub < 0) {
                    while (at > 0 && order.get(at - 1).root() == root && subLayer(order.get(at - 1).attrs.type) >= sub) at--;
                } else {
                    for (at++; at < order.size() && order.get(at).root() == root && subLayer(order.get(at).attrs.type) <= sub; ) at++;
                }
                return at;
            }
            int first = -1, last = -1, over = -1, end = order.size();
            int mine = activities.indexOf(w.attrs.token);
            for (int i = 0; i < order.size(); i++) {
                Win root = order.get(i).root();
                if (layer(root) > layer(w)) {
                    end = i;
                    break;
                }
                if (layer(w) != 0) continue;
                if (w.attrs.token != null && root.attrs.token == w.attrs.token) {
                    if (first < 0) first = i;
                    last = i + 1;
                } else if (mine >= 0 && over < 0 && activities.indexOf(root.attrs.token) > mine) {
                    over = i;
                }
            }
            if (first < 0) return over >= 0 ? over : end;
            return w.attrs.type == android.view.WindowManager.LayoutParams.TYPE_BASE_APPLICATION ? first : last;
        }

        /** An activity has come to the front: its windows with it. */
        void toFront(IBinder token) {
            synchronized (order) {
                List<Win> its = new ArrayList<>(order);
                its.removeIf(w -> w.root().attrs.token != token);
                order.removeAll(its);
                int end = 0;
                while (end < order.size() && layer(order.get(end).root()) == 0) end++;
                order.addAll(end, its);
            }
            tellOrder();
        }

        private List<Win> all() {
            synchronized (order) {
                return new ArrayList<>(order);
            }
        }

        private int position(Win w) {
            synchronized (order) {
                return order.indexOf(w);
            }
        }

        private void tellOrder() {
            List<Win> all = all();
            int[] ids = new int[all.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = all.get(i).id;
            try {
                nativeSetOrder(ids);
            } catch (UnsatisfiedLinkError e) {
                // (No window has a surface yet: each comes with its place then.)
            }
        }

        int position(IBinder window) { return position(windows.get(window)); }

        // addToDisplayAsUser(IWindow, LayoutParams, int viewVisibility, int displayId, int userId,
        //     int requestedVisibleTypes, InputChannel out, InsetsState out,
        //     InsetsSourceControl.Array out, Rect attachedFrame out, float[] sizeCompatScale out)
        public int addToDisplayAsUser(Object window, Object attrs, int viewVisibility, int displayId, int userId,
                int requestedVisibleTypes, Object outInputChannel, Object outInsetsState,
                Object outActiveControls, Rect outAttachedFrame, float[] outSizeCompatScale) {
            android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) attrs;
            Win parent = isSubWindow(lp.type) && lp.token != null ? windows.get(lp.token) : null;
            Win w = new Win(nextId++, window, parent, lp);
            w.requestedVisibleTypes = requestedVisibleTypes;
            windows.put(w.client, w);
            insert(w);
            // The window's input channel names it: the runtime routes input by this id.
            if (outInputChannel != null) Hidden.setField(outInputChannel, "mPtr", (long) w.id);
            Log.i(TAG, "window added: " + lp.getTitle() + (DEBUG ? " type=" + lp.type + " at " + position(w) + " of " + windows.size() : ""));
            fillInsets(outInsetsState);
            if (outActiveControls != null) Hidden.call(outActiveControls, "set", controls(w, false));
            if (outAttachedFrame != null) {
                if (parent != null) outAttachedFrame.set(parent.frame); else outAttachedFrame.setEmpty();
            }
            if (outSizeCompatScale != null && outSizeCompatScale.length > 0) outSizeCompatScale[0] = 1f;
            // ADD_OKAY, and the window is visible (the activity is in front).
            Class<?> g = Hidden.cls("android.view.WindowManagerGlobal");
            return (int) Hidden.getField(g, "ADD_FLAG_APP_VISIBLE") | (int) Hidden.getField(g, "ADD_FLAG_USE_BLAST")
                    | (touchMode ? (int) Hidden.getField(g, "ADD_FLAG_IN_TOUCH_MODE") : 0);
        }

        public int addToDisplay(Object window, Object attrs, int viewVisibility, int displayId,
                int requestedVisibleTypes, Object outInputChannel, Object outInsetsState,
                Object outActiveControls, Rect outAttachedFrame, float[] outSizeCompatScale) {
            return addToDisplayAsUser(window, attrs, viewVisibility, displayId, 0, requestedVisibleTypes,
                    outInputChannel, outInsetsState, outActiveControls, outAttachedFrame, outSizeCompatScale);
        }

        public void updateRequestedVisibleTypes(Object window, int types) {
            Win w = windows.get(key(window));
            if (w == null || w.requestedVisibleTypes == types) return;
            w.requestedVisibleTypes = types;
            updateBars();
        }

        // relayout(IWindow, LayoutParams, int reqW, int reqH, int viewVisibility, int flags, int seq,
        //     int lastSyncSeqId, ClientWindowFrames out, MergedConfiguration out, SurfaceControl out,
        //     InsetsState out, InsetsSourceControl.Array out, Bundle out)
        public int relayout(Object window, Object attrs, int requestedWidth, int requestedHeight,
                int viewVisibility, int flags, int seq, int lastSyncSeqId, Object outFrames,
                Object outMergedConfiguration, SurfaceControl outSurfaceControl, Object outInsetsState,
                Object outActiveControls, Bundle outSyncSeqIdBundle) {
            Win w = windows.get(key(window));
            if (w == null) return 0;
            if (attrs != null) w.attrs.copyFrom((android.view.WindowManager.LayoutParams) attrs);
            w.requestedWidth = requestedWidth;
            w.requestedHeight = requestedHeight;
            boolean visible = w.visible = viewVisibility == 0 /* VISIBLE */;
            updateBars();  // (what the window looks for may show or hide them)
            Object frames = outFrames != null ? outFrames
                    : Hidden.newInstance(Hidden.cls("android.window.ClientWindowFrames"));
            place(w, frames);
            if (DEBUG) {
                Log.i(TAG, "relayout " + w.attrs.getTitle() + " req=" + requestedWidth + "x" + requestedHeight
                        + " vis=" + viewVisibility + " frame=" + w.frame);
            }
            // (A window being hidden keeps the configuration it has: its activity would take another
            // one for its own, which is to be created again for it when it is next shown.)
            if (visible && isShown(w)) fillConfiguration(w.configuration);
            if (outMergedConfiguration != null) Hidden.call(outMergedConfiguration, "setTo", w.configuration);
            if (outInsetsState != null) fillInsets(outInsetsState);
            if (outActiveControls != null) Hidden.call(outActiveControls, "set", controls(w, showsIme(w)));

            // The surface: the frame plus surface insets (room for the window's own shadow).
            Rect si = (Rect) Hidden.getField(w.attrs, "surfaceInsets");
            int sw = Math.max(1, w.frame.width() + si.left + si.right);
            int sh = Math.max(1, w.frame.height() + si.top + si.bottom);
            int result = 0;
            screenChanged();
            if (visible && outSurfaceControl != null) {
                if (w.sc == null) {
                    w.sc = new SurfaceControl.Builder().setName("andropkg:" + w.attrs.getTitle())
                            .setBufferSize(sw, sh).build();
                    display.hasSurface();
                    result |= (int) Hidden.getField(Hidden.cls("android.view.WindowManagerGlobal"),
                            "RELAYOUT_RES_FIRST_TIME");
                }
                Hidden.call(outSurfaceControl, "copyFrom", w.sc, "relayout");
            }
            if (w.sc != null) {
                float dim = (w.attrs.flags & android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0
                        ? w.attrs.dimAmount : 0f;
                tellDisplay();
                nativeSetWindow(w.id, (long) Hidden.getField(w.sc, "mNativeObject"),
                        w.frame.left, w.frame.top, w.frame.width(), w.frame.height(),
                        w.frame.left - si.left, w.frame.top - si.top, sw, sh,
                        position(w), w.attrs.flags, dim, visible);
                updateBars();  // (the first window: the host can be told now)
            }
            return result;
        }

        /** The same from a window that has worked out its frame by itself (as place does) and waits for nothing. */
        public void relayoutAsync(Object window, Object attrs, int requestedWidth, int requestedHeight, int viewVisibility,
                int flags, int seq, int lastSyncSeqId) {
            relayout(window, attrs, requestedWidth, requestedHeight, viewVisibility, flags, seq, lastSyncSeqId,
                    null, null, null, null, null, null);
        }

        /** The window's frame, exactly as WMS computes it (WindowLayout is shared with the client). */
        private void place(Win w, Object frames) {
            Rect full = new Rect(0, 0, display.width, display.height);
            Hidden.setField(frames, "attachedFrame", w.parent != null ? new Rect(w.parent.frame) : null);
            Object state = Hidden.newInstance(Hidden.cls("android.view.InsetsState"));
            fillInsets(state);
            Rect clear = new Rect();  // of the cutout: where windows that do not ask for more stay
            Hidden.call(state, "getDisplayCutoutSafe", clear);
            Hidden.call(layout, "computeFrames", w.attrs, state, clear, full, 1 /* WINDOWING_MODE_FULLSCREEN */,
                    w.requestedWidth, w.requestedHeight, w.requestedVisibleTypes, 1f, frames);
            w.frame.set((Rect) Hidden.getField(frames, "frame"));
        }

        /** Whether the activity the window belongs to is on the screen, as far as the system goes. */
        private boolean isShown(Win w) {
            while (w.parent != null) w = w.parent;
            IBinder token = w.attrs.token;
            return !(token instanceof ActivityToken) || AndroPkgSystem.stack.isShown(token);
        }

        private static void fillConfiguration(Object merged) {
            Hidden.call(merged, "setConfiguration", displayConfiguration(), displayOverride());
        }

        /** IWindow.resized for the windows there are: another display size, other system bars. */
        void resizeAll(boolean layoutAgain) {
            List<Win> all = all();
            all.sort((a, b) -> Boolean.compare(a.parent != null, b.parent != null));  // (a parent's frame before its panels')
            for (Win w : all) {
                if (!w.visible || !isShown(w)) continue;  // it asks again when it is shown
                Object frames = Hidden.newInstance(Hidden.cls("android.window.ClientWindowFrames"));
                place(w, frames);
                fillConfiguration(w.configuration);
                Object state = Hidden.newInstance(Hidden.cls("android.view.InsetsState"));
                fillInsets(state);
                try {
                    // resized(frames, reportDraw, mergedConfiguration, insetsState, forceLayout,
                    //     alwaysConsumeSystemBars, displayId, syncSeqId, dragResizing)
                    Hidden.call(w.window, "resized", frames, false, w.configuration, state, layoutAgain, false, 0, -1, false);
                } catch (RuntimeException e) {
                    Log.w(TAG, "window " + w.attrs.getTitle() + " is not resized", e);
                }
            }
        }

        private SurfaceControl imeLeash;  // what the framework animates; iOS moves the keyboard itself

        private static boolean showsIme(Win w) { return (w.requestedVisibleTypes & WindowInsets.Type.ime()) != 0; }

        /**
         * InsetsSourceControl[]: what the window may move of the screen. (Copies: it releases them.)
         * If the keyboard is there and the window has not asked for it, or the other way round, it
         * shows or hides it.
         */
        private Object controls(Win w, boolean there) {
            Class<?> c = Hidden.cls("android.view.InsetsSourceControl");
            Object all = java.lang.reflect.Array.newInstance(c, w.client == imeTarget ? 1 : 0);
            if (w.client != imeTarget) return all;
            if (imeLeash == null) imeLeash = new SurfaceControl.Builder().setName("andropkg:ime").setBufferSize(1, 1).build();
            int id = (int) Hidden.getField(Hidden.cls("android.view.InsetsSource"), "ID_IME");
            java.lang.reflect.Array.set(all, 0, Hidden.newInstance(c, id, WindowInsets.Type.ime(),
                    Hidden.newInstance(SurfaceControl.class, imeLeash, "ime"), there,
                    new android.graphics.Point(0, display.height - imeHeight), android.graphics.Insets.of(0, 0, 0, imeHeight)));
            return all;
        }

        private void controlChanged(Win w, boolean there) {
            Object state = Hidden.newInstance(Hidden.cls("android.view.InsetsState"));
            fillInsets(state);
            Hidden.call(w.window, "insetsControlChanged", state, controls(w, there));
        }

        /** The window with the focus gets the keyboard: to show it, to hide it, or as it is. */
        void setImeTarget(IBinder window, boolean show, boolean hide) {
            if (window == imeTarget) return;
            Win old = windows.get(imeTarget), now = windows.get(window);
            imeTarget = window;
            if (old != null) controlChanged(old, false);
            if (now == null) return;
            controlChanged(now, show || hide ? showsIme(now) : imeShown);
            if (imeShown && show) Hidden.call(now.window, "showInsets", WindowInsets.Type.ime(), true, null);
        }

        void imeCovers(int height) {
            boolean show = height > 0;
            if (show == imeShown && (!show || height == imeHeight)) return;
            imeShown = show;
            Win target = windows.get(imeTarget);
            if (show && height != imeHeight) {
                imeHeight = height;
                if (target != null) controlChanged(target, showsIme(target));
            }
            Log.i(TAG, show ? "keyboard: " + height : "keyboard: hidden");
            if (!show && target != null) Hidden.call(target.window, "hideInsets", WindowInsets.Type.ime(), true, null);
            resizeAll(false);
            if (show && target != null) Hidden.call(target.window, "showInsets", WindowInsets.Type.ime(), true, null);
        }

        /** The top window that fills the display says which system bars show, as in WMS's DisplayPolicy. */
        private void updateBars() {
            Win front = null;
            for (Win w : all()) {
                if (!w.visible || w.attrs.type >= 1000) continue;
                if (w.attrs.width != -1 || w.attrs.height != -1) continue;  // MATCH_PARENT
                front = w;
            }
            if (front == null) return;
            int bars = front.requestedVisibleTypes & WindowInsets.Type.systemBars();
            int appearance = (int) Hidden.getField(Hidden.getField(front.attrs, "insetsFlags"), "appearance");
            HostBridge.systemBars((bars & WindowInsets.Type.statusBars()) != 0,
                    (bars & WindowInsets.Type.navigationBars()) != 0,
                    (appearance & android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS) != 0);
            if (bars == shownBars) return;
            shownBars = bars;
            resizeAll(false);
        }

        public void finishDrawing(Object window, SurfaceControl.Transaction postDrawTransaction, int seqId) {
            if (postDrawTransaction != null) postDrawTransaction.apply();
        }

        public void remove(Object window) {
            Win w = windows.remove(key(window));
            if (w == null) return;
            synchronized (order) {
                order.remove(w);
            }
            tellOrder();
            updateBars();
            screenChanged();
            if (w.sc != null) {
                nativeRemoveWindow(w.id);
                w.sc.release();  // (its pictures go when its ViewRootImpl has let go of it too)
            }
            Log.i(TAG, "window removed: " + w.attrs.getTitle());
            if (DEBUG) Log.i(TAG, "removed from", new Throwable());
        }

        /** What the windows want of the screen: the top one last. */
        private void screenChanged() {
            List<android.view.WindowManager.LayoutParams> attrs = new ArrayList<>();
            for (Win w : all()) {
                if (w.visible) attrs.add(w.attrs);
            }
            PowerImpl.INSTANCE.windows(attrs);
            display.windows(attrs);
        }

        public boolean performHapticFeedback(int constant, boolean always) { return VibratorImpl.INSTANCE.feedback(constant); }
        public void performHapticFeedbackAsync(int constant, boolean always) { VibratorImpl.INSTANCE.feedback(constant); }
    }

    // Native (runtime/graphics/window_jni.cc): the host-side window table — composition, input
    // routing and focus. Registered when the first SurfaceControl is created.
    static native void nativeSetWindow(int id, long surfaceControl, int frameX, int frameY, int frameW,
            int frameH, int surfaceX, int surfaceY, int surfaceW, int surfaceH, int z, int flags, float dim,
            boolean visible);

    static native void nativeRemoveWindow(int id);

    /** All windows, the topmost last. */
    static native void nativeSetOrder(int[] ids);

    /** The display has another size and rotation: shown once the windows are drawn for it. */
    static native void nativeSetDisplay(int width, int height, int rotation);

    /** ... or now, drawn or not. */
    static native void nativeDisplayDrawn();

    /** The display's pictures a second, as many as are wanted. */
    static native void nativeSetFrameRate(float hz);

    /** How the device is held (Surface.ROTATION_*). */
    static native int nativeDeviceRotation();
}
