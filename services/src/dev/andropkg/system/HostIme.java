package dev.andropkg.system;

import android.content.res.Resources;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;
import java.util.ArrayList;

/**
 * The iOS keyboard as the app's input method. The host has a text view of its own, which iOS edits
 * (autocorrection, dictation, marked text, the cursor moved by the space bar); it holds the text
 * around the cursor of the Android editor. What iOS changes there comes as edits, which are done
 * through the editor's InputConnection as an Android keyboard would; what the app makes of them,
 * or does itself, goes back as the text there is now. Both number their text with `version`: an
 * edit of a text that has been replaced meanwhile is done relative to the cursor.
 *
 * Runs on the app's main thread (runtime/graphics/window_jni.cc calls it there).
 */
final class HostIme {
    private static final int AROUND = 2000;  // characters before and after the cursor
    private static final int SETTLE = 100;   // ms after which an editor has made up its mind (Compose: a frame or two)

    /** (There is no main looper yet when the runtime binds this class's natives.) */
    private static final class Main {
        static final Handler handler = new Handler(Looper.getMainLooper());
    }

    private static InputConnection connection;  // of the focused editor
    private static InputConnection fallback;    // where none has the focus: text becomes key events
    private static EditorInfo info;
    private static View view;
    private static boolean shown;  // what the app and the user want

    // The text both sides know, the selection, and what is being composed in it (-1: nothing).
    private static int version;
    private static String text = "";
    private static int selStart, selEnd, markStart = -1, markEnd = -1;
    private static int offset = -1;  // where `text` begins in the editor's; -1: the editor does not say
    private static long lastEdit;

    private HostIme() {}

    // ---- the app's side (InputMethodManagerImpl) ----

    static synchronized void fallback(InputConnection c) { fallback = c; }

    /** An editor has the focus (a null connection: a view that is none). */
    static synchronized void start(EditorInfo i, InputConnection c, View v) {
        info = i;
        connection = c;
        view = v;
        Main.handler.removeCallbacks(CHECK);
        Main.handler.removeCallbacks(BEGIN);
        Main.handler.post(BEGIN);
    }

    /** Whether it was shown already. */
    static synchronized boolean show() {
        boolean was = shown;
        shown = true;
        Main.handler.removeCallbacks(BEGIN);
        Main.handler.post(BEGIN);
        return was;
    }

    /** Whether it was shown. */
    static synchronized boolean hide() {
        boolean was = shown || WindowManagerImpl.imeShown;
        shown = false;
        if (was) Main.handler.post(() -> {
            if (!shown) nativeKeyboard(null);
        });
        return was;
    }

    static synchronized void selected(int start, int end) {
        boolean expected = offset >= 0 && start == offset + selStart && end == offset + selEnd;
        check(expected ? SETTLE : 0);
    }

    // ---- the host's side ----

    /** What the keyboard covers of the display, in pixels; -1: the user has put it away. */
    static void covers(int height) {
        if (height < 0) shown = false;
        WindowManagerImpl.imeCovers(Math.max(height, 0));
    }

    private static boolean backIsDown;

    /** BACK, before the app gets it: it puts the keyboard away. */
    static boolean back(int action) {
        if (action == KeyEvent.ACTION_DOWN) backIsDown = WindowManagerImpl.imeShown;
        if (!backIsDown) return false;
        View root = focusedRoot();
        KeyEvent e = key(action, KeyEvent.KEYCODE_BACK, KeyEvent.FLAG_FROM_SYSTEM | KeyEvent.FLAG_VIRTUAL_HARD_KEY);
        if ((root == null || !root.dispatchKeyEventPreIme(e)) && action == KeyEvent.ACTION_UP) hide();
        if (action == KeyEvent.ACTION_UP) backIsDown = false;
        return true;
    }

    /**
     * iOS has replaced `text` from `start` to `end` with `now`; then the selection is another and,
     * from `mark` to `markTo`, what is still being composed (-1: nothing). The selection before
     * was `was`..`wasTo`.
     */
    static void edit(int v, int start, int end, String now, int was, int wasTo, int sel, int selTo, int mark, int markTo) {
        InputConnection ic = connection();
        if (ic == null) return;
        lastEdit = SystemClock.uptimeMillis();
        if (plainKeys() || v != version || end > text.length()) {
            // The editor has only keys, or the text is another one: what it meant at the cursor.
            if (plainKeys()) {
                for (int i = was - start; i > 0; i--) sendKey(ic, KeyEvent.KEYCODE_DEL);
            } else if (was > start || end > wasTo) {
                ic.deleteSurroundingText(Math.max(was - start, 0), Math.max(end - wasTo, 0));
            }
            if (!now.isEmpty()) commit(ic, now);
            check(SETTLE);
            return;
        }
        String next = text.substring(0, start) + now + text.substring(end);
        ic.beginBatchEdit();
        if (markStart >= 0 && start >= markStart && end <= markEnd) {
            // Within what was being composed, all of which goes with it.
            String all = next.substring(markStart, next.length() - (text.length() - markEnd));
            if (mark == markStart && markTo == mark + all.length()) {
                ic.setComposingText(all, 1);
            } else {
                if (start != end || !now.isEmpty()) ic.commitText(all, 1); else ic.finishComposingText();
                if (mark >= 0 && offset >= 0) ic.setComposingRegion(offset + mark, offset + markTo);
            }
            place(ic, markStart + all.length(), sel, selTo);
        } else if (start == end && now.isEmpty()) {
            if (markStart >= 0 && mark < 0) ic.finishComposingText();
            if (mark >= 0 && offset >= 0) ic.setComposingRegion(offset + mark, offset + markTo);
            if (sel != selStart || selTo != selEnd) place(ic, -1, sel, selTo);
        } else if (now.isEmpty() && start != end && (end == selStart && end == selEnd)) {
            ic.deleteSurroundingText(end - start, 0);
            place(ic, start, sel, selTo);
        } else if (now.isEmpty() && start == selStart && start == selEnd) {
            ic.deleteSurroundingText(0, end - start);
            place(ic, start, sel, selTo);
        } else {
            if (start != selStart || end != selEnd) {  // a word corrected, mostly the one before the cursor
                if (offset >= 0) {
                    ic.setComposingRegion(offset + start, offset + end);
                } else {
                    ic.deleteSurroundingText(Math.max(selStart - start, 0), Math.max(end - selEnd, 0));
                }
            }
            if (mark == start && markTo == start + now.length()) ic.setComposingText(now, 1); else ic.commitText(now, 1);
            place(ic, start + now.length(), sel, selTo);
        }
        ic.endBatchEdit();
        text = next;
        selStart = sel;
        selEnd = selTo;
        markStart = mark;
        markEnd = markTo;
        check(SETTLE);
    }

    private static void place(InputConnection ic, int at, int sel, int selTo) {
        if ((sel != at || selTo != at) && offset >= 0) ic.setSelection(offset + sel, offset + selTo);
    }

    /** Text typed at the cursor. */
    static void commitText(String s) {
        InputConnection ic = connection();
        if (ic == null) return;
        commit(ic, s);
        check(SETTLE);
    }

    private static void commit(InputConnection ic, String s) { ic.commitText(s, 1); }

    /** Backspace where the host has nothing before the cursor: apps look for the key. */
    static void deleteBackward() {
        InputConnection ic = connection();
        if (ic == null) return;
        CharSequence selected = ic.getSelectedText(0), before = plainKeys() ? null : ic.getTextBeforeCursor(1, 0);
        if (selected != null && selected.length() > 0) {
            ic.commitText("", 1);
        } else if (before != null && before.length() > 0) {
            ic.deleteSurroundingTextInCodePoints(1, 0);
        } else {
            sendKey(ic, KeyEvent.KEYCODE_DEL);
        }
        check(SETTLE);
    }

    /** The return key where it is no new line: the editor's action, or the key itself. */
    static void enter() {
        InputConnection ic = connection();
        if (ic == null) return;
        int action = info == null ? EditorInfo.IME_ACTION_UNSPECIFIED : info.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (writesNewline()) {
            ic.commitText("\n", 1);
        } else if (info != null && info.actionLabel != null) {
            ic.performEditorAction(info.actionId);
        } else if (action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            ic.performEditorAction(action);
        } else {
            sendKey(ic, KeyEvent.KEYCODE_ENTER);
        }
        check(SETTLE);
    }

    // ---- the editor ----

    private static synchronized InputConnection connection() { return connection != null ? connection : fallback; }

    /** An editor that wants keys (a terminal, a game): TYPE_NULL. */
    private static boolean plainKeys() { return connection == null || info == null || info.inputType == InputType.TYPE_NULL; }

    private static boolean writesNewline() {
        if (info == null || (info.inputType & EditorInfo.TYPE_MASK_CLASS) != EditorInfo.TYPE_CLASS_TEXT
                || (info.inputType & EditorInfo.TYPE_TEXT_FLAG_MULTI_LINE) == 0) {
            return false;
        }
        int action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
        return (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0 || action == EditorInfo.IME_ACTION_NONE
                || action == EditorInfo.IME_ACTION_UNSPECIFIED;
    }

    private static KeyEvent key(int action, int code, int flags) {
        long now = SystemClock.uptimeMillis();
        return new KeyEvent(now, now, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, android.view.InputDevice.SOURCE_KEYBOARD);
    }

    private static void sendKey(InputConnection ic, int code) {
        int flags = KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE;
        ic.sendKeyEvent(key(KeyEvent.ACTION_DOWN, code, flags));
        ic.sendKeyEvent(key(KeyEvent.ACTION_UP, code, flags));
    }

    /** The host gets the kind of keyboard and the editor's text. */
    private static final Runnable BEGIN = () -> {
        if (!shown) return;
        nativeKeyboard(describe());
        read();
        report();
    };

    private static final Runnable CHECK = () -> {
        if (read()) report();
    };

    /** Later, whether the editor has the text and the cursor that the host believes. */
    private static void check(int delay) {
        Main.handler.removeCallbacks(CHECK);
        Main.handler.postDelayed(CHECK, Math.max(delay, lastEdit + SETTLE - SystemClock.uptimeMillis()));
    }

    /** Whether it has not. */
    private static boolean read() {
        InputConnection ic;
        synchronized (HostIme.class) {
            ic = connection;
        }
        String now = "";
        int start = 0, end = 0, from = -1;
        SurroundingText around = ic == null || plainKeys() ? null : ic.getSurroundingText(AROUND, AROUND, 0);
        if (around != null) {
            now = around.getText().toString();
            start = Math.min(around.getSelectionStart(), around.getSelectionEnd());
            end = Math.max(around.getSelectionStart(), around.getSelectionEnd());
            from = around.getOffset();
            if (from < 0) {  // (what InputConnection makes of getTextBeforeCursor, as with Compose)
                ExtractedText all = ic.getExtractedText(new ExtractedTextRequest(), 0);
                if (all != null && all.text != null) from = all.startOffset + Math.min(all.selectionStart, all.selectionEnd) - start;
            }
        }
        offset = from;
        if (now.equals(text) && start == selStart && end == selEnd) return false;
        text = now;
        selStart = start;
        selEnd = end;
        markStart = markEnd = -1;
        return true;
    }

    private static void report() {
        version++;
        nativeText(version, text, selStart, selEnd);
    }

    /** What the editor asks of the keyboard (EditorInfo), for the host's Keyboard.mm. */
    private static String describe() {
        int type = info == null ? 0 : info.inputType, variation = type & InputType.TYPE_MASK_VARIATION;
        String kind = "text", caps = "none", content = "";
        boolean secret = false, corrects = false;
        switch (type & InputType.TYPE_MASK_CLASS) {
            case InputType.TYPE_CLASS_NUMBER:
                kind = (type & InputType.TYPE_NUMBER_FLAG_SIGNED) != 0 ? "signed"
                        : (type & InputType.TYPE_NUMBER_FLAG_DECIMAL) != 0 ? "decimal" : "number";
                secret = variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD;
                break;
            case InputType.TYPE_CLASS_PHONE:
                kind = "phone";
                break;
            case InputType.TYPE_CLASS_DATETIME:
                kind = "signed";
                break;
            case InputType.TYPE_CLASS_TEXT:
                corrects = (type & InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) == 0;
                switch (variation) {
                    case InputType.TYPE_TEXT_VARIATION_URI:
                        kind = "url";
                        corrects = false;
                        break;
                    case InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS:
                    case InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS:
                        kind = "email";
                        corrects = false;
                        break;
                    case InputType.TYPE_TEXT_VARIATION_PASSWORD:
                    case InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD:
                        secret = true;
                        content = "password";
                        // fall through
                    case InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD:
                        kind = "ascii";
                        corrects = false;
                        break;
                    case InputType.TYPE_TEXT_VARIATION_FILTER:
                        corrects = false;
                        break;
                    default:
                }
                caps = (type & InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0 ? "characters"
                        : (type & InputType.TYPE_TEXT_FLAG_CAP_WORDS) != 0 ? "words"
                        : (type & InputType.TYPE_TEXT_FLAG_CAP_SENTENCES) != 0 ? "sentences" : "none";
                break;
            default:
                kind = "ascii";
        }
        if (info != null && (info.imeOptions & EditorInfo.IME_FLAG_FORCE_ASCII) != 0 && kind.equals("text")) kind = "ascii";
        String[] hints = view == null ? null : view.getAutofillHints();
        if (hints != null && hints.length > 0) content = hints[0].replace(' ', '_');
        String action, label = null;
        switch (info == null ? 0 : info.imeOptions & EditorInfo.IME_MASK_ACTION) {
            case EditorInfo.IME_ACTION_GO: action = "go"; break;
            case EditorInfo.IME_ACTION_SEARCH: action = "search"; break;
            case EditorInfo.IME_ACTION_SEND: action = "send"; break;
            case EditorInfo.IME_ACTION_NEXT: action = "next"; break;
            case EditorInfo.IME_ACTION_DONE: action = "done"; break;
            case EditorInfo.IME_ACTION_PREVIOUS: action = "previous"; break;
            default: action = "enter";
        }
        if (writesNewline()) {
            action = "newline";
        } else if (info != null && info.actionLabel != null) {
            label = info.actionLabel.toString();
        } else if (!action.equals("enter")) {
            Resources r = Resources.getSystem();
            int id = r.getIdentifier("ime_action_" + action, "string", "android");
            if (id != 0) label = r.getString(id);
        }
        return "kind=" + kind + (secret ? " secret=1" : "") + (corrects ? " corrects=1" : "") + " caps=" + caps + " action=" + action
                + (content.isEmpty() ? "" : " content=" + content) + (label == null ? "" : " label=" + label);
    }

    /** The view tree of the window with the focus. */
    @SuppressWarnings("unchecked")
    private static View focusedRoot() {
        Object global = Hidden.callStatic(Hidden.cls("android.view.WindowManagerGlobal"), "getInstance");
        synchronized (Hidden.getField(global, "mLock")) {
            ArrayList<View> views = (ArrayList<View>) Hidden.getField(global, "mViews");
            for (int i = views.size() - 1; i >= 0; i--) {
                if (views.get(i).hasWindowFocus()) return views.get(i);
            }
        }
        return null;
    }

    /** Shows the keyboard for such an editor; null: hides it. */
    private static native void nativeKeyboard(String editor);

    private static native void nativeText(int version, String text, int selStart, int selEnd);
}
