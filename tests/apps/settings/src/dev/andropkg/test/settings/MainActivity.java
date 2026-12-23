package dev.andropkg.test.settings;

import android.app.Activity;
import android.app.LocaleManager;
import android.app.UiModeManager;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.provider.Settings;
import android.widget.TextView;
import java.util.Collection;

/** Says what the phone's settings are, each time it is created; then changes the app's own. */
public final class MainActivity extends Activity {
    private static int created;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Say.log("main " + created++ + " " + Say.all(this));
        TextView v = new TextView(this);
        v.setText(R.string.hello);
        v.setBackgroundColor(getColor(R.color.page));
        // Taps: up, the kept activity; in the middle, the app's own language; down, its own night.
        v.setOnTouchListener((w, e) -> {
            if (e.getActionMasked() != android.view.MotionEvent.ACTION_UP) return true;
            float y = e.getY() / w.getHeight();
            if (y < 0.33f) startActivity(new Intent(this, KeptActivity.class));
            else if (y < 0.66f) own();
            else getSystemService(UiModeManager.class).setApplicationNightMode(UiModeManager.MODE_NIGHT_YES);
            return true;
        });
        setContentView(v);
        if (state == null) once();
    }

    private void own() {
        LocaleManager l = getSystemService(LocaleManager.class);
        l.setApplicationLocales(LocaleList.forLanguageTags("fr-CA"));
        Say.log("own language " + l.getApplicationLocales().toLanguageTags() + " of the phone's "
                + l.getSystemLocales().toLanguageTags());
    }

    private void once() {
        String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        Say.log("id " + (id.matches("[0-9a-f]{16}") && !id.equals("a11d0a2f0d0e0001") ? "ok " : "WRONG ") + id);
        Say.log("agent " + System.getProperty("http.agent"));
        Say.log("build " + android.os.Build.DISPLAY + " " + android.os.Build.FINGERPRINT);
        IntentFilter f = new IntentFilter();
        for (String a : new String[] {Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_LOCALE_CHANGED,
                Intent.ACTION_CONFIGURATION_CHANGED, Intent.ACTION_TIME_TICK}) f.addAction(a);
        getApplicationContext().registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                Say.log("told " + i.getAction().substring(i.getAction().lastIndexOf('.') + 1)
                        + (i.hasExtra("time-zone") ? " " + i.getStringExtra("time-zone") : "") + " " + Say.time(c));
            }
        }, f);
        watch("list", Notes.URI, false);
        watch("tree", Notes.URI, true);
        watch("row 0", Uri.withAppendedPath(Notes.URI, "0"), false);
        watch("other", Uri.parse("content://dev.andropkg.test.settings.others/notes"), true);
        Cursor c = getContentResolver().query(Notes.URI, null, null, null);
        c.registerContentObserver(new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean self) {
                c.requery();
                Cursor again = getContentResolver().query(Notes.URI, null, null, null);
                Say.log("cursor changed: " + again.getCount() + " note(s)");
                again.close();
            }
        });
        ContentValues v = new ContentValues();
        v.put("text", "first");
        getContentResolver().insert(Notes.URI, v);
        getContentResolver().notifyChange(Notes.URI, null, ContentObserverFlags.UPDATE);
    }

    private static final class ContentObserverFlags { static final int UPDATE = 1 << 3; }

    private void watch(String name, Uri uri, boolean descendants) {
        ContentObserver o = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean self, Collection<Uri> uris, int flags) {
                Say.log("observer " + name + ": " + uris + " flags=" + flags + " self=" + self);
            }
        };
        getContentResolver().registerContentObserver(uri, descendants, o);
    }
}
