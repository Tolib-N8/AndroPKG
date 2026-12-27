package dev.andropkg.system;

import android.app.UiModeManager;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.TimeZone;
import java.util.function.Supplier;

/**
 * What the user has set on the iPhone, as Android's own settings: the languages and the region,
 * the time zone, 12 or 24 hours, dark mode, the size and weight of text; and how often its screen
 * shows another picture, which low power mode changes. The host tells them when
 * it starts the runtime (-Dandropkg.phone) and whenever they change, as "name=value ...": see
 * main.mm. Over them come the app's own choices: its language (LocaleManager) and its night mode
 * (UiModeManager).
 */
final class HostSettings {
    private static final String TAG = "andropkg";

    /** Without a host: as a new Android phone. */
    private static LocaleList locales = LocaleList.forLanguageTags("en-US");
    private static String zone = "GMT";
    private static boolean hour24 = true, night, bold, keyboard;
    private static float fontScale = 1;
    /** Pictures a second: now, and at most. */
    private static volatile float hz = 60, mostHz = 60;

    private static LocaleList appLocales = LocaleList.getEmptyLocaleList();
    private static int appNight = UiModeManager.MODE_NIGHT_AUTO;  // (follows the phone)

    private HostSettings() {}

    private static void read(String settings) {
        for (String s : settings == null ? new String[0] : settings.split(" ")) {
            int eq = s.indexOf('=');
            if (eq <= 0 || eq == s.length() - 1) continue;
            String v = s.substring(eq + 1);
            switch (s.substring(0, eq)) {
                case "locales": locales = LocaleList.forLanguageTags(v); break;
                case "zone": zone = v; break;
                case "hour24": hour24 = v.equals("1"); break;
                case "night": night = v.equals("1"); break;
                case "font": fontScale = Float.parseFloat(v); break;
                case "bold": bold = v.equals("1"); break;
                case "hz":
                    String[] rates = v.split("/");
                    hz = Float.parseFloat(rates[0]);
                    mostHz = Math.max(hz, Float.parseFloat(rates[rates.length - 1]));
                    break;
                case "kbd":
                    keyboard = v.equals("1");
                    InputManagerImpl.INSTANCE.present(InputManagerImpl.KEYBOARD, keyboard);
                    break;
                case "mouse": InputManagerImpl.INSTANCE.present(InputManagerImpl.MOUSE, v.equals("1")); break;
                case "net": ConnectivityManagerImpl.INSTANCE.changed(v); break;
                default: Log.w(TAG, "unknown setting " + s);
            }
        }
    }

    /** Before anything asks for a language or the time. */
    static void init() {
        read(System.getProperty("andropkg.phone"));
        LocaleList.setDefault(locales);
        Hidden.callStatic(Hidden.cls("dalvik.system.RuntimeHooks"), "setTimeZoneIdSupplier",
                (Supplier<String>) () -> zone);
        TimeZone.setDefault(null);
        properties();
    }

    private static void properties() {
        Class<?> p = Hidden.cls("android.os.SystemProperties");
        Hidden.callStatic(p, "set", "persist.sys.timezone", zone);
        Hidden.callStatic(p, "set", "persist.sys.locale", locales.get(0).toLanguageTag());
    }

    /** What goes over the display's configuration. */
    static void apply(Configuration c) {
        c.setLocales(languages());
        boolean dark = appNight == UiModeManager.MODE_NIGHT_YES || appNight != UiModeManager.MODE_NIGHT_NO && night;
        c.uiMode = Configuration.UI_MODE_TYPE_NORMAL
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        c.fontScale = fontScale;
        c.fontWeightAdjustment = bold ? 300 : 0;  // (as Android's "Bold text")
        c.keyboard = keyboard ? Configuration.KEYBOARD_QWERTY : Configuration.KEYBOARD_NOKEYS;
        c.hardKeyboardHidden = keyboard ? Configuration.HARDKEYBOARDHIDDEN_NO : Configuration.HARDKEYBOARDHIDDEN_YES;
        c.keyboardHidden = Configuration.KEYBOARDHIDDEN_NO;
    }

    /** The app's languages, then the phone's. */
    private static LocaleList languages() {
        if (appLocales.isEmpty()) return locales;
        java.util.LinkedHashSet<java.util.Locale> all = new java.util.LinkedHashSet<>();
        for (int i = 0; i < appLocales.size(); i++) all.add(appLocales.get(i));
        for (int i = 0; i < locales.size(); i++) all.add(locales.get(i));
        return new LocaleList(all.toArray(new java.util.Locale[0]));
    }

    static LocaleList phoneLocales() { return locales; }
    static LocaleList appLocales() { return appLocales; }
    static float fontScale() { return fontScale; }
    static float hz() { return hz; }
    static float mostHz() { return mostHz; }
    static String hours() { return hour24 ? "24" : "12"; }
    static int nightMode() { return night ? UiModeManager.MODE_NIGHT_YES : UiModeManager.MODE_NIGHT_NO; }

    /** ActivityThread's core settings: java.text goes by the first. */
    static Bundle core() {
        Bundle b = new Bundle();
        b.putString(Settings.System.TIME_12_24, hours());
        return b;
    }

    // ---- they change ----

    /** From the host, on the main thread (window_jni.cc). */
    static void changed(String settings) {
        LocaleList oldLocales = locales;
        String oldZone = zone;
        boolean oldHours = hour24, oldNight = night, oldBold = bold, oldKeyboard = keyboard;
        float oldFont = fontScale;
        read(settings);
        WindowManagerImpl.display.updateRate();
        boolean language = !locales.equals(oldLocales), time = !zone.equals(oldZone);
        boolean look = night != oldNight || bold != oldBold || fontScale != oldFont || keyboard != oldKeyboard;
        if (!language && !time && hour24 == oldHours && !look) return;
        Log.i(TAG, "phone settings: " + settings);
        properties();
        Broadcasts broadcasts = AndroPkgSystem.broadcasts();
        if (time) {
            Hidden.call(AndroPkgSystem.appThread, "updateTimeZone");
            broadcasts.send(new Intent(Intent.ACTION_TIMEZONE_CHANGED).putExtra(Intent.EXTRA_TIMEZONE, zone), false, null);
        }
        if (hour24 != oldHours) {
            Hidden.call(AndroPkgSystem.appThread, "updateTimePrefs", hour24 ? 1 : 0);
            ContentServiceImpl.INSTANCE.changed(Settings.System.getUriFor(Settings.System.TIME_12_24));
            broadcasts.send(new Intent(Intent.ACTION_TIME_CHANGED)
                    .putExtra("android.intent.extra.TIME_PREF_24_HOUR_FORMAT", hour24 ? 1 : 0), false, null);
        }
        if (fontScale != oldFont) ContentServiceImpl.INSTANCE.changed(Settings.System.getUriFor(Settings.System.FONT_SCALE));
        if (language || look) configurationChanged();
        if (language) broadcasts.send(new Intent(Intent.ACTION_LOCALE_CHANGED), false, null);
    }

    private static void configurationChanged() {
        WindowManagerImpl.display.sequence++;
        AndroPkgSystem.stack.configurationChanged();
        AndroPkgSystem.broadcasts().send(new Intent(Intent.ACTION_CONFIGURATION_CHANGED), false, null);
    }

    // ---- the app's own ----

    private static File file() { return new File(AndroPkgSystem.dataDir, "andropkg_settings"); }

    /** The app's choices from its last runs. */
    static void load() {
        if (!file().exists()) return;
        try (DataInputStream in = new DataInputStream(new FileInputStream(file()))) {
            appLocales = LocaleList.forLanguageTags(in.readUTF());
            appNight = in.readInt();
        } catch (IOException e) {
            Log.w(TAG, "the app's settings are unreadable", e);
        }
        if (!appLocales.isEmpty()) LocaleList.setDefault(languages());
    }

    private static void save() {
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(file()))) {
            out.writeUTF(appLocales.toLanguageTags());
            out.writeInt(appNight);
        } catch (IOException e) {
            Log.w(TAG, "the app's settings are not kept", e);
        }
    }

    static void setAppLocales(LocaleList l) {
        if (l == null) l = LocaleList.getEmptyLocaleList();
        if (l.equals(appLocales)) return;
        appLocales = l;
        Log.i(TAG, "the app's languages: " + l.toLanguageTags());
        save();
        new Handler(Looper.getMainLooper()).post(HostSettings::configurationChanged);
    }

    static void setAppNight(int mode) {
        if (mode == appNight) return;
        appNight = mode;
        save();
        new Handler(Looper.getMainLooper()).post(HostSettings::configurationChanged);
    }

    // ---- the clock ----

    private static Handler clock;
    private static final Runnable tick = new Runnable() {
        @Override public void run() {
            AndroPkgSystem.broadcasts().send(new Intent(Intent.ACTION_TIME_TICK).addFlags(
                    Intent.FLAG_RECEIVER_REGISTERED_ONLY | Intent.FLAG_RECEIVER_FOREGROUND), false, null);
            next();
        }
        private void next() { clock.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000); }
    };

    /** ACTION_TIME_TICK at each full minute, while the app is in front. */
    static void ticking(boolean on) {
        if (clock == null) clock = new Handler(Looper.getMainLooper());
        clock.removeCallbacks(tick);
        if (on) clock.postDelayed(tick, 60_000 - System.currentTimeMillis() % 60_000);
    }

    /** android.app.IUiModeManager. */
    static final class UiMode {
        public int getCurrentModeType() { return Configuration.UI_MODE_TYPE_NORMAL; }
        public int getNightMode() { return nightMode(); }
        public void setApplicationNightMode(int mode) { setAppNight(mode); }
        public boolean isNightModeLocked() { return false; }
        public boolean isUiModeLocked() { return false; }
        public float getContrast() { return 0; }
    }
}
