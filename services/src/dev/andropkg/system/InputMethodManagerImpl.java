package dev.andropkg.system;

import android.Manifest;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.LocaleList;
import android.os.ResultReceiver;
import android.view.WindowManager.LayoutParams;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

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
                KEYBOARD, ++sequence, null, false);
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

    // The iOS keyboard goes by the name of Android's own one: apps look whether they know the keyboard.
    static final String KEYBOARD_PACKAGE = "com.android.inputmethod.latin", KEYBOARD = KEYBOARD_PACKAGE + "/.LatinIME";

    private static Object keyboard() {
        ServiceInfo service = new ServiceInfo();
        service.packageName = KEYBOARD_PACKAGE;
        service.name = KEYBOARD_PACKAGE + ".LatinIME";
        service.exported = true;
        service.permission = Manifest.permission.BIND_INPUT_METHOD;
        service.nonLocalizedLabel = "Keyboard";
        service.applicationInfo = new ApplicationInfo();
        service.applicationInfo.packageName = KEYBOARD_PACKAGE;
        service.applicationInfo.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
        ResolveInfo found = new ResolveInfo();
        found.serviceInfo = service;
        return Hidden.newInstance(InputMethodInfo.class, found, false, null, subtypes(), 0, true);
    }

    /** Its languages: the ones the user has chosen for the phone. */
    private static List<Object> subtypes() {
        List<Object> all = new ArrayList<>();
        LocaleList locales = LocaleList.getDefault();
        for (int i = 0; i < locales.size(); i++) {
            Locale l = locales.get(i);
            all.add(new InputMethodSubtype.InputMethodSubtypeBuilder().setSubtypeId(i + 1).setSubtypeMode("keyboard")
                    .setSubtypeLocale(l.toString()).setLanguageTag(l.toLanguageTag()).setIsAsciiCapable(true).build());
        }
        return all;
    }

    public List<Object> getInputMethodList(int userId, int directBootAwareness) { return getEnabledInputMethodList(userId); }
    public List<Object> getEnabledInputMethodList(int userId) {
        return new ArrayList<>(Collections.singletonList(keyboard()));  // (which apps sort and filter)
    }
    public Object getCurrentInputMethodInfoAsUser(int userId) { return keyboard(); }
    public List<Object> getEnabledInputMethodSubtypeList(String id, boolean implicitly, int userId) {
        return id == null || KEYBOARD.equals(id) ? subtypes() : new ArrayList<>();
    }
    public Object getCurrentInputMethodSubtype(int userId) { return subtypes().get(0); }
    public Object getLastInputMethodSubtype(int userId) { return subtypes().get(0); }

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
