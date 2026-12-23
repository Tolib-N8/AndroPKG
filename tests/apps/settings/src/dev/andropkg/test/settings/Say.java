package dev.andropkg.test.settings;

import android.app.UiModeManager;
import android.content.Context;
import android.content.res.Configuration;
import android.text.format.DateFormat;
import android.util.Log;
import android.util.TypedValue;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** The phone's settings as an app sees them. */
final class Say {
    private static final Date NOON = new Date(1_700_000_000_000L);  // 2023-11-14 22:13:20 UTC

    static void log(String s) { Log.i("settings", "[settings] " + s); }

    static String all(Context c) {
        Configuration f = c.getResources().getConfiguration();
        boolean night = (f.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        float sp = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16, c.getResources().getDisplayMetrics())
                / c.getResources().getDisplayMetrics().density;
        return c.getString(R.string.hello) + " " + f.getLocales().toLanguageTags() + " default=" + Locale.getDefault().toLanguageTag()
                + (f.getLayoutDirection() == android.view.View.LAYOUT_DIRECTION_RTL ? " rtl" : " ltr")
                + (night ? " dark " : " light ") + Integer.toHexString(c.getColor(R.color.page))
                + " mode=" + c.getSystemService(UiModeManager.class).getNightMode()
                + " font=" + f.fontScale + " 16sp=" + Math.round(sp * 10) / 10f + "dp bold=" + f.fontWeightAdjustment
                + " " + time(c);
    }

    static String time(Context c) {
        return TimeZone.getDefault().getID() + " 24h=" + DateFormat.is24HourFormat(c) + " "
                + plain(DateFormat.getTimeFormat(c).format(NOON)) + " / "
                + plain(java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(NOON));
    }

    private static String plain(String s) { return s.replace('\u202f', ' ').replace('\u00a0', ' '); }
}
