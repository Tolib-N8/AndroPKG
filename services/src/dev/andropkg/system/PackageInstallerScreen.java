package dev.andropkg.system;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.File;
import java.util.Collections;

/**
 * Android's package installer app (com.android.packageinstaller): an app hands over an APK it has
 * downloaded (ACTION_VIEW of one, ACTION_INSTALL_PACKAGE) or a package to remove. The host asks
 * the user (SystemApps.mm "install", "installed", "install-failed", "uninstall"); the app then is
 * in AndroPkg's list, as one from a store is (PackageInstallerImpl).
 */
final class PackageInstallerScreen {
    private static final String TAG = "andropkg-installer";
    static final String APK = "application/vnd.android.package-archive";
    private static final String ACTION_INSTALL = "android.intent.action.INSTALL_PACKAGE",
            ACTION_UNINSTALL = "android.intent.action.UNINSTALL_PACKAGE";
    private static final int RESULT_OK = -1, RESULT_CANCELED = 0, RESULT_FAILED = 1;  // (Activity.RESULT_FIRST_USER)

    private PackageInstallerScreen() {}

    /** Whether the intent is for the package installer (whoever it names). */
    static boolean takes(Intent intent, String type) {
        String a = intent.getAction(), scheme = intent.getScheme();
        if (a == null || scheme == null) return false;
        if (a.equals(Intent.ACTION_DELETE) || a.equals(ACTION_UNINSTALL)) return scheme.equals("package");
        if (!scheme.equals("content") && !scheme.equals("file")) return false;
        return a.equals(ACTION_INSTALL) || a.equals(Intent.ACTION_VIEW) && APK.equals(type != null ? type : intent.getType());
    }

    /** Takes its place over the asking activity, which gets the result. */
    static void start(Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        boolean uninstall = "package".equals(intent.getScheme());
        boolean wantsResult = intent.getBooleanExtra(Intent.EXTRA_RETURN_RESULT, false);
        Log.i(TAG, (uninstall ? "uninstall " : "install ") + intent.getData());
        AndroPkgSystem.stack.startFlow(resultTo, resultWho, requestCode, answer -> {
            Handler main = new Handler(Looper.getMainLooper());
            Runnable work = uninstall ? () -> uninstall(intent.getData().getSchemeSpecificPart(), answer)
                    : () -> install(intent.getData(), wantsResult, answer);
            Thread t = new Thread(() -> {
                try {
                    work.run();
                } catch (RuntimeException e) {
                    Log.w(TAG, "installer", e);
                    main.post(() -> answer.done(RESULT_FAILED, null));
                }
            }, "package-installer");
            t.setDaemon(true);
            t.start();
        });
    }

    /** Asks the user something; `then` gets "yes" on a thread of its own. */
    private interface Then { void run(boolean yes); }
    private static void ask(SystemIntents.Request r, Then then) {
        SystemIntents.show(r, a -> new Thread(() -> then.run(a != null && a.length > 0), "package-installer").start());
    }

    private static void install(Uri apk, boolean wantsResult, ActivityStack.Outcome answer) {
        File dir = new File(PackageInstallerImpl.stagingRoot(), "opened");
        SystemIntents.delete(dir);
        File file = SystemIntents.copyOut(apk, APK, dir);
        PackageManager pm = SystemIntents.app().getPackageManager();
        PackageInfo pi = file == null ? null : pm.getPackageArchiveInfo(file.getPath(), 0);
        if (pi == null || pi.applicationInfo == null) {
            failed(null, "damaged", dir, wantsResult, answer);
            return;
        }
        String pkg = pi.packageName, label = label(pi.applicationInfo, file, pm);
        PackageInfo had = pkg.equals(AndroPkgSystem.appInfo.packageName) ? AndroPkgSystem.packageInfo
                : PackageInstallerImpl.packageInfo(pkg, 0);
        Log.i(TAG, "opened " + pkg + " " + pi.versionName + (had != null ? " over " + had.versionName : ""));
        if (had != null && had.getLongVersionCode() > pi.getLongVersionCode()) {  // (INSTALL_FAILED_VERSION_DOWNGRADE)
            failed(label, "older", dir, wantsResult, answer);
            return;
        }
        ask(new SystemIntents.Request("install").arg("label", label).arg("version", pi.versionName)
                .arg("update", had != null ? "1" : null), yes -> {
            if (!yes) {
                SystemIntents.delete(dir);
                answer.done(RESULT_CANCELED, null);
                return;
            }
            try {
                PackageInstallerImpl.install(pkg, Collections.singletonList(file));
            } catch (Exception e) {
                Log.w(TAG, "installing " + pkg, e);
                failed(label, "space", dir, wantsResult, answer);
                return;
            }
            SystemIntents.delete(dir);
            Log.i(TAG, "installed " + pkg);
            PackageInstallerImpl.installed(pkg, AndroPkgSystem.appInfo.packageName, had != null);
            if (wantsResult) {
                answer.done(RESULT_OK, new Intent().putExtra("android.intent.extra.INSTALL_RESULT", 1));
                return;
            }
            // (The host relaunches into it on "open".)
            ask(new SystemIntents.Request("installed").arg("label", label)
                    .arg("path", PackageInstallerImpl.apkOf(pkg).getPath()), open -> answer.done(RESULT_OK, null));
        });
    }

    private static void failed(String label, String why, File dir, boolean wantsResult, ActivityStack.Outcome answer) {
        SystemIntents.delete(dir);
        Log.w(TAG, "not installed: " + why);
        Intent result = !wantsResult ? null : new Intent().putExtra("android.intent.extra.INSTALL_RESULT",
                why.equals("damaged") ? -2 /* INVALID_APK */ : why.equals("older") ? -25 /* VERSION_DOWNGRADE */ : -4 /* STORAGE */);
        ask(new SystemIntents.Request("install-failed").arg("label", label).arg("why", why),
                yes -> answer.done(RESULT_FAILED, result));
    }

    private static void uninstall(String pkg, ActivityStack.Outcome answer) {
        PackageInfo had = PackageInstallerImpl.packageInfo(pkg, 0);
        if (had == null) {
            Log.w(TAG, "not uninstalled: " + pkg + (pkg.equals(AndroPkgSystem.appInfo.packageName) ? " runs" : " is not there"));
            answer.done(RESULT_FAILED, null);
            return;
        }
        String label = label(had.applicationInfo, PackageInstallerImpl.apkOf(pkg), SystemIntents.app().getPackageManager());
        ask(new SystemIntents.Request("uninstall").arg("label", label), yes -> {
            boolean gone = yes && PackageInstallerImpl.remove(pkg);
            if (gone) Log.i(TAG, "uninstalled " + pkg);
            answer.done(gone ? RESULT_OK : yes ? RESULT_FAILED : RESULT_CANCELED, null);
        });
    }

    private static String label(ApplicationInfo info, File apk, PackageManager pm) {
        info.sourceDir = info.publicSourceDir = apk.getPath();
        try {
            return pm.getApplicationLabel(info).toString();
        } catch (RuntimeException e) {
            Log.w(TAG, "label of " + info.packageName, e);
            return info.packageName;
        }
    }
}
