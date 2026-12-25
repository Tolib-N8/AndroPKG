package dev.andropkg.system;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.database.Cursor;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.ContextThemeWrapper;
import java.util.ArrayList;
import java.util.List;

/**
 * RingtoneManager.ACTION_RINGTONE_PICKER, the system's Sounds app on Android: the sounds of a kind in a
 * dialog over the activity that asks. One that is touched is heard; OK answers with its address.
 */
final class RingtonePicker {
    static final String PACKAGE = "com.android.soundpicker";

    private RingtonePicker() {}

    static boolean takes(Intent intent) { return RingtoneManager.ACTION_RINGTONE_PICKER.equals(intent.getAction()); }

    static boolean start(Intent intent, IBinder resultTo, String resultWho, int requestCode, ActivityStack stack) {
        String named = intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
        if (!takes(intent) || (named != null && !named.equals(PACKAGE))) return false;
        Object thread = Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentActivityThread");
        Activity over = resultTo == null ? null : (Activity) Hidden.call(thread, "getActivity", resultTo);
        stack.startFlow(resultTo, resultWho, requestCode, answer -> new Handler(Looper.getMainLooper()).post(() -> {
            if (over == null || over.isFinishing()) answer.done(Activity.RESULT_CANCELED, null);
            else show(over, intent, answer);
        }));
        return true;
    }

    private static void show(Activity over, Intent intent, ActivityStack.Outcome answer) {
        int type = intent.getIntExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, -1);
        boolean notification = type == RingtoneManager.TYPE_NOTIFICATION, alarm = type == RingtoneManager.TYPE_ALARM;
        Uri standard = intent.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI);
        if (standard == null) {
            standard = notification ? Settings.System.DEFAULT_NOTIFICATION_URI
                    : alarm ? Settings.System.DEFAULT_ALARM_ALERT_URI : Settings.System.DEFAULT_RINGTONE_URI;
        }
        List<CharSequence> names = new ArrayList<>();
        List<Uri> sounds = new ArrayList<>();
        if (intent.getBooleanExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)) {
            names.add(text("ringtone_default"));
            sounds.add(standard);
        }
        if (intent.getBooleanExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)) {
            names.add(text("ringtone_silent"));
            sounds.add(null);
        }
        RingtoneManager all = new RingtoneManager(over);
        if (type != -1) all.setType(type);
        Uri had = intent.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI);
        // (Asked with an address the app had saved, or with none: "None" is checked.)
        int[] checked = {sounds.indexOf(had)};
        Cursor c = all.getCursor();
        int known = had == null ? -1 : all.getRingtonePosition(had);
        for (int i = 0; c.moveToPosition(i); i++) {
            if (i == known && checked[0] < 0) checked[0] = names.size();
            names.add(c.getString(RingtoneManager.TITLE_COLUMN_INDEX));
            sounds.add(all.getRingtoneUri(i));
        }

        CharSequence title = intent.getCharSequenceExtra(RingtoneManager.EXTRA_RINGTONE_TITLE);
        if (title == null) {
            title = text(notification ? "ringtone_picker_title_notification" : alarm ? "ringtone_picker_title_alarm" : "ringtone_picker_title");
        }
        boolean dark = (over.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        Ringtone[] heard = {null};
        boolean[] ok = {false};
        AlertDialog dialog = new AlertDialog.Builder(new ContextThemeWrapper(over, dark
                ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert))
                .setTitle(title)
                .setSingleChoiceItems(names.toArray(new CharSequence[0]), checked[0], (d, which) -> {
                    checked[0] = which;
                    if (heard[0] != null) heard[0].stop();
                    heard[0] = sounds.get(which) == null ? null : RingtoneManager.getRingtone(over, sounds.get(which));
                    if (heard[0] != null) heard[0].play();
                })
                .setPositiveButton(android.R.string.ok, (d, which) -> ok[0] = true)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnDismissListener(d -> {
            if (heard[0] != null) heard[0].stop();
            Uri picked = checked[0] < 0 ? null : sounds.get(checked[0]);
            Log.i("andropkg", "sound picked: " + (ok[0] ? picked : "cancelled"));
            answer.done(ok[0] ? Activity.RESULT_OK : Activity.RESULT_CANCELED,
                    ok[0] ? new Intent().putExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, picked) : null);
        });
        dialog.show();
    }

    /** One of the framework's own words for this, in the user's language. */
    private static String text(String name) {
        Resources r = Resources.getSystem();
        return r.getString(r.getIdentifier(name, "string", "android"));
    }
}
