package dev.andropkg.test.keyboard;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.telephony.PhoneNumberFormattingTextWatcher;
import android.text.InputFilter;
import android.text.InputType;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsAnimation;
import android.view.WindowManager;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/**
 * The keyboard as an input method: which one a field asks for, what is typed, corrected and
 * composed, what the app itself does with the text, showing and hiding, and the window's insets.
 * A keyboard's function keys tell the app what to do.
 */
public class MainActivity extends Activity {
    private static void log(String s) { Log.i("keyboard", "[keyboard] " + s); }

    private final List<View> fields = new ArrayList<>();
    private InputMethodManager imm;
    private LinearLayout root;
    private EditText message;
    private int next;

    /** Tells of every change, of keys, and of the focus. */
    private final class Field extends EditText {
        final String name;

        Field(String name, int type, int options) {
            super(MainActivity.this);
            this.name = name;
            setHint(name);
            setInputType(type);
            setImeOptions(options);
            setOnEditorActionListener((v, action, event) -> {
                log(name + " action " + action + (event == null ? "" : " key"));
                if (action != EditorInfo.IME_ACTION_SEND) return false;
                log("sent \"" + getText() + "\"");
                setText("");
                return true;
            });
        }

        @Override
        protected void onTextChanged(CharSequence s, int start, int before, int count) {
            if (name != null) log(name + " \"" + s + "\" at " + start + ": " + before + " -> " + count);
        }

        @Override
        protected void onSelectionChanged(int start, int end) {
            if (name != null) log(name + " cursor " + start + "-" + end);
        }

        @Override
        public boolean onKeyPreIme(int code, KeyEvent e) {
            if (code == KeyEvent.KEYCODE_BACK) log(name + " back before the keyboard, " + e.getAction());
            return super.onKeyPreIme(code, e);
        }

        @Override
        public boolean onKeyDown(int code, KeyEvent e) {
            if (code == KeyEvent.KEYCODE_DEL || code == KeyEvent.KEYCODE_ENTER) log(name + " key " + KeyEvent.keyCodeToString(code));
            return super.onKeyDown(code, e);
        }

        String state() {
            return name + " \"" + getText() + "\" " + getSelectionStart() + "-" + getSelectionEnd() + " composing "
                    + BaseInputConnection.getComposingSpanStart(getText()) + "-" + BaseInputConnection.getComposingSpanEnd(getText());
        }
    }

    /** A terminal, say: an editor that wants keys. */
    private final class Keys extends View {
        Keys(Context c) {
            super(c);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override public boolean onCheckIsTextEditor() { return true; }
        @Override public InputConnection onCreateInputConnection(EditorInfo info) {
            info.inputType = InputType.TYPE_NULL;
            return new BaseInputConnection(this, false);
        }

        @Override
        public boolean onKeyDown(int code, KeyEvent e) {
            if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) return false;
            log("keys " + KeyEvent.keyCodeToString(code) + (e.getUnicodeChar() == 0 ? "" : " '" + (char) e.getUnicodeChar() + "'"));
            return true;
        }

        @Override
        public boolean onKeyMultiple(int code, int count, KeyEvent e) {
            log("keys \"" + e.getCharacters() + "\"");
            return true;
        }
    }

    private Field field(String name, int type, int options) {
        Field f = new Field(name, type, options);
        fields.add(f);
        return f;
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        imm = getSystemService(InputMethodManager.class);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        int text = InputType.TYPE_CLASS_TEXT, number = InputType.TYPE_CLASS_NUMBER;
        field("text", text | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, EditorInfo.IME_ACTION_NEXT);
        field("decimal", number | InputType.TYPE_NUMBER_FLAG_DECIMAL, EditorInfo.IME_ACTION_DONE);
        field("password", text | InputType.TYPE_TEXT_VARIATION_PASSWORD, EditorInfo.IME_ACTION_GO);
        field("email", text | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, EditorInfo.IME_ACTION_NEXT).setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        field("phone", InputType.TYPE_CLASS_PHONE, EditorInfo.IME_ACTION_SEARCH).addTextChangedListener(new PhoneNumberFormattingTextWatcher("US"));
        field("five", text | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 0).setFilters(new InputFilter[] {new InputFilter.LengthFilter(5)});
        for (View f : fields) list.addView(f);
        fields.add(new Keys(this));
        list.addView(fields.get(fields.size() - 1), new LinearLayout.LayoutParams(-1, 100));

        list.addView(field("lines", text | InputType.TYPE_TEXT_FLAG_MULTI_LINE, 0));
        message = field("message", text | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT, EditorInfo.IME_ACTION_SEND);
        root.addView(message);
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            log("insets ime " + insets.isVisible(WindowInsets.Type.ime()) + " " + insets.getInsets(WindowInsets.Type.ime()).bottom);
            return v.onApplyWindowInsets(insets);
        });
        root.setWindowInsetsAnimationCallback(new WindowInsetsAnimation.Callback(WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            private int steps, last;

            @Override
            public WindowInsetsAnimation.Bounds onStart(WindowInsetsAnimation a, WindowInsetsAnimation.Bounds bounds) {
                steps = 0;
                if ((a.getTypeMask() & WindowInsets.Type.ime()) != 0) log("animation from " + bounds.getLowerBound().bottom + " to " + bounds.getUpperBound().bottom);
                return bounds;
            }

            @Override
            public WindowInsets onProgress(WindowInsets insets, List<WindowInsetsAnimation> running) {
                steps++;
                last = insets.getInsets(WindowInsets.Type.ime()).bottom;
                return insets;
            }

            @Override
            public void onEnd(WindowInsetsAnimation a) {
                if ((a.getTypeMask() & WindowInsets.Type.ime()) != 0) log("animation over at " + last + ", steps: " + (steps > 5 ? "many" : "" + steps));
            }
        });
        log("ready");
    }

    private void focus(View v) {
        v.requestFocus();
        ResultReceiver receiver = new ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override protected void onReceiveResult(int code, Bundle data) { log("show result " + code); }
        };
        log("show " + imm.showSoftInput(v, 0, receiver));
    }

    private void state() {
        View f = getCurrentFocus();
        Rect visible = new Rect();
        root.getWindowVisibleDisplayFrame(visible);
        log("state " + (f instanceof Field ? ((Field) f).state() : f instanceof Keys ? "keys" : "none") + " active=" + imm.isActive(f)
                + " accepting=" + imm.isAcceptingText());
        log("window " + visible.height() + " message bottom " + bottom(message) + " ime=" + root.getRootWindowInsets().isVisible(WindowInsets.Type.ime()));
    }

    private int bottom(View v) {
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        return at[1] + v.getHeight();
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        View f = getCurrentFocus();
        switch (code) {
            case KeyEvent.KEYCODE_F1: focus(fields.get(next++ % fields.size())); return true;
            case KeyEvent.KEYCODE_F2: log("hide " + imm.hideSoftInputFromWindow(root.getWindowToken(), 0)); return true;
            case KeyEvent.KEYCODE_F3: root.getWindowInsetsController().show(WindowInsets.Type.ime()); return true;
            case KeyEvent.KEYCODE_F4: root.getWindowInsetsController().hide(WindowInsets.Type.ime()); return true;
            case KeyEvent.KEYCODE_F5: ((TextView) f).setText("from the app"); return true;
            case KeyEvent.KEYCODE_F6: ((EditText) f).setSelection(4); return true;
            case KeyEvent.KEYCODE_F7: dialog(); return true;
            case KeyEvent.KEYCODE_F8: getWindow().setDecorFitsSystemWindows(false); return true;
            case KeyEvent.KEYCODE_F9: state(); return true;
            default: return super.onKeyDown(code, e);
        }
    }

    private void dialog() {
        Field name = new Field("name", InputType.TYPE_CLASS_TEXT, EditorInfo.IME_ACTION_DONE);
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Name").setView(name)
                .setPositiveButton("OK", (x, w) -> log("named \"" + name.getText() + "\"")).create();
        log("dialog");
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        d.setOnDismissListener(x -> log("dialog dismissed"));
        name.setOnEditorActionListener((v, action, event) -> {
            log("dialog bottom " + bottom(d.getWindow().getDecorView()));
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            return true;
        });
        name.requestFocus();
        d.show();
    }

    @Override
    public void onBackPressed() {
        log("back");
        super.onBackPressed();
    }
}
