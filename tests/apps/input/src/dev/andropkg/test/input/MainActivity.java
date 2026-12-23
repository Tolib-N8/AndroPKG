package dev.andropkg.test.input;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.hardware.BatteryState;
import android.hardware.input.InputManager;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ListView;
import java.util.Arrays;
import java.util.Locale;

/** A keyboard, a mouse, a stylus and a game controller, as apps see them. */
public class MainActivity extends Activity implements InputManager.InputDeviceListener {
    private InputManager input;
    private EditText text;
    private ListView list;
    private int repeats;

    static void log(String s) { Log.i("input", "[input] " + s); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        FrameLayout f = new FrameLayout(this);
        text = new EditText(this);
        text.setOnFocusChangeListener((v, on) -> log("text focus " + on));
        add(f, text, 0, 100, 1000, 180);
        add(f, button("A"), 0, 300, 500, 180);
        add(f, button("B"), 500, 300, 500, 180);
        list = new ListView(this);
        String[] rows = new String[200];
        for (int i = 0; i < rows.length; i++) rows[i] = "row " + i;
        list.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, rows));
        list.setItemsCanFocus(false);
        add(f, list, 0, 600, 1000, 1000);
        Pad pad = new Pad();
        add(f, pad, 0, 1700, 1000, 300);
        setContentView(f);
        input = getSystemService(InputManager.class);
        input.registerInputDeviceListener(this, null);
        int[] ids = InputDevice.getDeviceIds();
        log("devices " + Arrays.toString(ids));
        for (int id : ids) log(describe(InputDevice.getDevice(id)));
        config("start", getResources().getConfiguration());
    }

    private static void add(FrameLayout f, View v, int x, int y, int w, int h) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h);
        p.leftMargin = x;
        p.topMargin = y;
        f.addView(v, p);
    }

    private Button button(String name) {
        Button b = new Button(this);
        b.setText(name);
        b.setOnClickListener(v -> log("clicked " + name));
        b.setOnFocusChangeListener((v, on) -> log(name + " focus " + on));
        return b;
    }

    private static String describe(InputDevice d) {
        StringBuilder s = new StringBuilder("device " + d.getId() + " \"" + d.getName() + "\" sources=" + Integer.toHexString(d.getSources())
                + " keyboard=" + d.getKeyboardType() + " external=" + d.isExternal() + " axes=" + d.getMotionRanges().size());
        if (d.getId() >= 10) {
            BatteryState b = d.getBatteryState();
            s.append(String.format(Locale.US, " vendor=%04x product=%04x number=%d keys=%s battery=%b %.2f rumble=%b", d.getVendorId(),
                    d.getProductId(), d.getControllerNumber(), Arrays.toString(d.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_L2,
                            KeyEvent.KEYCODE_A)), b.isPresent(), b.getCapacity(), d.getVibrator().hasVibrator()));
        }
        return s.toString();
    }

    private static void config(String when, Configuration c) {
        log("config " + when + ": keyboard=" + c.keyboard + " hidden=" + c.hardKeyboardHidden);
    }

    @Override
    public void onInputDeviceAdded(int id) {
        InputDevice d = InputDevice.getDevice(id);
        log("added " + describe(d));
        if (id >= 10) d.getVibrator().vibrate(VibrationEffect.createOneShot(200, 128));
    }

    @Override
    public void onInputDeviceRemoved(int id) { log("removed " + id); }

    @Override
    public void onInputDeviceChanged(int id) { log("changed " + describe(InputDevice.getDevice(id))); }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        config("changed", c);
    }

    // ---- keys ----

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getRepeatCount() > 0) repeats++;
        if (e.getRepeatCount() < 2) {
            log("key " + (e.getAction() == 0 ? "down " : "up ") + KeyEvent.keyCodeToString(e.getKeyCode()).substring(8)
                    + (e.getUnicodeChar() > 32 ? " '" + (char) e.getUnicodeChar() + "'" : "") + " device=" + e.getDeviceId()
                    + (e.getDevice() == null ? " WRONG: none" : "") + (e.isCtrlPressed() ? " ctrl" : "") + (e.isShiftPressed() ? " shift" : "")
                    + (e.isLongPress() ? " long" : "") + (e.isCanceled() ? " cancelled" : "")
                    + ((e.getFlags() & KeyEvent.FLAG_FALLBACK) != 0 ? " fallback" : ""));
        }
        boolean handled = super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_UP) {
            log("text \"" + text.getText() + "\" at " + text.getSelectionStart() + "-" + text.getSelectionEnd() + " repeated=" + (repeats >= 4 && repeats <= 12)
                    + (repeats == 0 ? " never" : ""));
            repeats = 0;
        }
        return handled;
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_P && e.getRepeatCount() == 0) {
            AlertDialog dialog = new AlertDialog.Builder(this).setMessage("Paused").setPositiveButton("OK", (d, w) -> log("resumed")).create();
            dialog.setOnKeyListener((d, c, k) -> {
                View focus = dialog.getCurrentFocus();
                log("dialog: " + (k.getAction() == 0 ? "down " : "up ") + KeyEvent.keyCodeToString(c).substring(8) + " on "
                        + (focus instanceof Button ? ((Button) focus).getText() : String.valueOf(focus)));
                return false;
            });
            dialog.show();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyShortcut(int code, KeyEvent e) {
        log("shortcut " + KeyEvent.keyCodeToString(code));
        return true;
    }

    @Override
    public void onBackPressed() { log("back"); }

    // ---- a controller's sticks ----

    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        if (e.isFromSource(InputDevice.SOURCE_JOYSTICK)) {
            log(String.format(Locale.US, "stick device=%d x=%.2f y=%.2f z=%.2f rz=%.2f hat=%.0f,%.0f triggers=%.2f,%.2f", e.getDeviceId(),
                    e.getX(), e.getY(), e.getAxisValue(MotionEvent.AXIS_Z), e.getAxisValue(MotionEvent.AXIS_RZ),
                    e.getAxisValue(MotionEvent.AXIS_HAT_X), e.getAxisValue(MotionEvent.AXIS_HAT_Y),
                    e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_RTRIGGER)));
        }
        return super.onGenericMotionEvent(e);
    }

    // ---- pointers ----

    private final class Pad extends View {
        Pad() {
            super(MainActivity.this);
            setBackgroundColor(0xffccddee);
            setOnClickListener(v -> log("pad clicked"));
            setOnContextClickListener(v -> {
                log("pad context click");
                return true;
            });
        }

        private void say(String how, MotionEvent e) {
            log(how + " " + MotionEvent.actionToString(e.getAction()) + String.format(Locale.US, " %.0f,%.0f", e.getX(), e.getY()) + " tool="
                    + e.getToolType(0) + " buttons=" + e.getButtonState() + (e.getActionButton() != 0 ? " button=" + e.getActionButton() : "")
                    + " device=" + e.getDeviceId() + String.format(Locale.US, " pressure=%.1f tilt=%.1f", e.getPressure(), e.getAxisValue(MotionEvent.AXIS_TILT)));
        }

        @Override
        public boolean onHoverEvent(MotionEvent e) {
            say("hover", e);
            return super.onHoverEvent(e);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            say("touch", e);
            return super.onTouchEvent(e);
        }

        @Override
        public boolean onGenericMotionEvent(MotionEvent e) {
            if (e.getAction() == MotionEvent.ACTION_SCROLL || e.getActionButton() != 0) say("generic", e);
            if (e.getAction() == MotionEvent.ACTION_SCROLL) log("first row " + list.getFirstVisiblePosition());
            return super.onGenericMotionEvent(e);
        }
    }
}
