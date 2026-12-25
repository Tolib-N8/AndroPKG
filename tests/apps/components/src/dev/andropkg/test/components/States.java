package dev.andropkg.test.components;

import android.app.Activity;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.IBinder;
import android.util.Log;
import java.util.List;

/**
 * Components that are off: in the manifest (android:enabled="false") and by setComponentEnabledSetting(). They are
 * not found, not started and told nothing until they are switched on; what was set is still so after a restart
 * (scripts/test-mac.sh runs the app again over the same data).
 */
final class States {
    private States() {}

    static final String ACTION = "dev.andropkg.test.STATE", AUTHORITY = "dev.andropkg.test.off";

    /** Of one kind each, all off in the manifest. */
    public static final class OffReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context c, Intent i) { say("the receiver got " + i.getStringExtra("n")); }
    }

    public static final class OffService extends Service {
        @Override
        public IBinder onBind(Intent i) { return null; }

        @Override
        public int onStartCommand(Intent i, int flags, int id) {
            say("the service got " + i.getStringExtra("n"));
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    public static final class OffProvider extends ContentProvider {
        @Override
        public boolean onCreate() { return true; }
        @Override
        public String getType(Uri uri) { return "text/off"; }
        @Override
        public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
        @Override
        public Uri insert(Uri uri, ContentValues v) { return null; }
        @Override
        public int delete(Uri uri, String s, String[] a) { return 0; }
        @Override
        public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
    }

    private static void say(String s) { Log.i(MainActivity.TAG, "[components] states: " + s); }

    private static String names(List<ResolveInfo> list) {
        StringBuilder b = new StringBuilder();
        for (ResolveInfo r : list) {
            String n = r.activityInfo != null ? r.activityInfo.name : r.serviceInfo.name;
            b.append(b.length() == 0 ? "" : ",").append(n.substring(Math.max(n.lastIndexOf('.'), n.lastIndexOf('$')) + 1));
        }
        return "[" + b + "]";
    }

    /** What is found: receivers, services, the provider, the icons of the launcher, the one it starts. */
    private static String found(Activity a, int flags) {
        PackageManager pm = a.getPackageManager();
        Intent icon = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(a.getPackageName());
        ComponentName start = pm.getLaunchIntentForPackage(a.getPackageName()).getComponent();
        return names(pm.queryBroadcastReceivers(new Intent(ACTION), flags)) + names(pm.queryIntentServices(new Intent(ACTION).setPackage(a.getPackageName()), flags))
                + (pm.resolveContentProvider(AUTHORITY, flags) != null) + names(pm.queryIntentActivities(icon, flags)) + start.getShortClassName();
    }

    static void run(Activity a) {
        PackageManager pm = a.getPackageManager();
        ComponentName receiver = new ComponentName(a, OffReceiver.class), service = new ComponentName(a, OffService.class),
                provider = new ComponentName(a, OffProvider.class), alias = new ComponentName(a, a.getPackageName() + ".OtherIcon"),
                main = new ComponentName(a, MainActivity.class);
        int on = PackageManager.COMPONENT_ENABLED_STATE_ENABLED, off = PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
        say("started from " + a.getIntent().getComponent().getShortClassName() + ", set are " + pm.getComponentEnabledSetting(receiver)
                + pm.getComponentEnabledSetting(service) + pm.getComponentEnabledSetting(provider) + pm.getComponentEnabledSetting(alias)
                + pm.getComponentEnabledSetting(main));
        say("found " + found(a, 0));
        if (pm.getComponentEnabledSetting(alias) == on) {  // (the second run: everything back as it was)
            for (ComponentName c : new ComponentName[] {receiver, service, provider, alias, main}) {
                pm.setComponentEnabledSetting(c, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP);
            }
            say("at last " + found(a, 0));
            return;
        }
        say("with those that are off " + found(a, PackageManager.MATCH_DISABLED_COMPONENTS));
        BroadcastReceiver changes = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                String[] names = i.getStringArrayExtra(Intent.EXTRA_CHANGED_COMPONENT_NAME_LIST);
                say("changed " + i.getData() + " " + names.length + " " + names[0].substring(names[0].lastIndexOf('.') + 1)
                        + " " + i.getBooleanExtra(Intent.EXTRA_DONT_KILL_APP, false));
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        a.registerReceiver(changes, f);
        a.sendBroadcast(new Intent(ACTION).setClass(a, OffReceiver.class).putExtra("n", "too early"));
        say("service " + a.startService(new Intent(a, OffService.class).putExtra("n", "too early")) + ", type "
                + a.getContentResolver().getType(Uri.parse("content://" + AUTHORITY)));
        for (ComponentName c : new ComponentName[] {receiver, service, provider, alias}) {
            pm.setComponentEnabledSetting(c, on, PackageManager.DONT_KILL_APP);
        }
        pm.setComponentEnabledSetting(main, off, PackageManager.DONT_KILL_APP);
        say("now found " + found(a, 0));
        a.sendBroadcast(new Intent(ACTION).setClass(a, OffReceiver.class).putExtra("n", "a broadcast"));
        say("now service " + (a.startService(new Intent(a, OffService.class).putExtra("n", "an intent")) != null) + ", type "
                + a.getContentResolver().getType(Uri.parse("content://" + AUTHORITY)));
        for (ComponentName wrong : new ComponentName[] {new ComponentName(a, "nobody"), new ComponentName("com.example", "x")}) {
            try {
                pm.setComponentEnabledSetting(wrong, on, 0);
                say("set " + wrong);
            } catch (IllegalArgumentException | SecurityException e) {
                say("not set: " + e.getClass().getSimpleName());
            }
        }
    }
}
