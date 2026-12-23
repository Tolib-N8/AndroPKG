package dev.andropkg.system;

import android.os.LocaleList;

/** android.app.ILocaleManager: the phone's languages and the app's own (AppCompat's per-app language). */
final class LocaleManagerImpl {
    public void setApplicationLocales(String pkg, int userId, LocaleList locales, boolean fromDelegate) {
        HostSettings.setAppLocales(locales);
    }

    public LocaleList getApplicationLocales(String pkg, int userId) { return HostSettings.appLocales(); }

    public LocaleList getSystemLocales() { return HostSettings.phoneLocales(); }
}
