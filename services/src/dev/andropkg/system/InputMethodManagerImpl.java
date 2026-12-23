package dev.andropkg.system;

import android.os.IBinder;
import android.os.ResultReceiver;
import android.view.WindowManager.LayoutParams;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import java.util.ArrayList;
import java.util.List;

/**
 * com.android.internal.view.IInputMethodManager: what InputMethodManagerService does for the app,
 * with one input method, the iOS keyboard (HostIme). (The framework calls with its lock held:
 * HostIme does its work later.)
 */
final class InputMethodManagerImpl {
    private static final int IS_TEXT_EDITOR = 2;  // StartInputFlags
    private static final int VIEW_HAS_FOCUS = 1;

    private final Object session = LocalService.create("com.android.internal.inputmethod.IInputMethodSession", new Session()).iface;
    private IBinder window;  // the one with the focus
    private int sequence;

    public void addClient(Object client, Object fallbackConnection, int displayId) {
        HostIme.fallback(connection(fallbackConnection));
    }

    /** (The app's own object: its connection is used as it is.) */
    private static InputConnection connection(Object remote) {
        return remote == null ? null : (InputConnection) Hidden.call(remote, "getInputConnection");
    }

    /** Another view, or another window, has the focus, or the view has started anew with its text. */
    public Object startInputOrWindowGainedFocus(int reason, Object client, IBinder token, int flags, int softInputMode,
            int windowFlags, EditorInfo info, Object connection, Object accessibility, int targetSdk, int userId,
            Object backDispatcher) {
        boolean editor = (flags & IS_TEXT_EDITOR) != 0;
        boolean sameWindow = token == window;
        window = token;
        if (info != null) HostIme.start(info, connection(connection), servedView(connection));
        if (!sameWindow) {
            // What a window wants of the keyboard as it gets the focus.
            boolean forward = (softInputMode & LayoutParams.SOFT_INPUT_IS_FORWARD_NAVIGATION) != 0;
            boolean resizes = (softInputMode & LayoutParams.SOFT_INPUT_MASK_ADJUST) == LayoutParams.SOFT_INPUT_ADJUST_RESIZE;
            boolean mayShow = targetSdk < 28 || (flags & VIEW_HAS_FOCUS) != 0 && editor;
            boolean show = false, hide = false;
            switch (softInputMode & LayoutParams.SOFT_INPUT_MASK_STATE) {
                case LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED:
                    hide = (!editor || !resizes) && LayoutParams.mayUseInputMethod(windowFlags);
                    show = editor && resizes && forward;
                    break;
                case LayoutParams.SOFT_INPUT_STATE_HIDDEN:
                    hide = forward;
                    break;
                case LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN:
                    hide = true;
                    break;
                case LayoutParams.SOFT_INPUT_STATE_VISIBLE:
                    show = forward && mayShow;
                    break;
                case LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE:
                    show = mayShow;
                    break;
                default:  // UNCHANGED
            }
            WindowManagerImpl.setImeTarget(token, show, hide);
            if (show) HostIme.show();
            if (hide) HostIme.hide();
        }
        Class<?> result = Hidden.cls("com.android.internal.inputmethod.InputBindResult");
        if (info == null) return Hidden.getField(result, "NO_EDITOR");
        return Hidden.newInstance(result, 0 /* SUCCESS_WITH_IME_SESSION */, session, null, null,
                "dev.andropkg/.HostIme", ++sequence, null, false);
    }

    private static android.view.View servedView(Object connection) {
        return connection == null ? null : (android.view.View) Hidden.call(connection, "getServedView");
    }

    public boolean showSoftInput(Object client, IBinder token, Object statsToken, int flags, int lastClickToolType,
            ResultReceiver receiver, int reason) {
        if (token != window) return false;
        boolean was = HostIme.show();
        if (receiver != null) receiver.send(was ? InputMethodManager.RESULT_UNCHANGED_SHOWN : InputMethodManager.RESULT_SHOWN, null);
        return true;
    }

    public boolean hideSoftInput(Object client, IBinder token, Object statsToken, int flags, ResultReceiver receiver, int reason) {
        if (token != window) return false;
        boolean was = HostIme.hide();
        if (receiver != null) receiver.send(was ? InputMethodManager.RESULT_HIDDEN : InputMethodManager.RESULT_UNCHANGED_HIDDEN, null);
        return was;
    }

    public int getInputMethodWindowVisibleHeight(Object client) { return WindowManagerImpl.imeShown ? WindowManagerImpl.imeHeight : 0; }

    public List<Object> getInputMethodList(int userId, int directBootAwareness) { return new ArrayList<>(); }
    public List<Object> getEnabledInputMethodList(int userId) { return new ArrayList<>(); }

    /** IInputMethodSession: what the framework tells the input method about the editor. */
    static final class Session {
        public void updateSelection(int oldStart, int oldEnd, int start, int end, int composingStart, int composingEnd) {
            HostIme.selected(start, end);
        }

        /** The view has other text, and its connection is still good. */
        public void invalidateInput(EditorInfo info, Object connection, int sessionId) {
            HostIme.start(info, connection(connection), servedView(connection));
        }
    }
}
