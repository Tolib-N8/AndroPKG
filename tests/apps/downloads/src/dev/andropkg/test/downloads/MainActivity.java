package dev.andropkg.test.downloads;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.NetworkInterface;
import java.util.Arrays;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The network as apps see it, DownloadManager, and installing what was downloaded. */
public class MainActivity extends Activity {
    private ConnectivityManager cm;
    private DownloadManager dm;
    private Server server;
    private final LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("Downloads");
        setContentView(t);
        cm = getSystemService(ConnectivityManager.class);
        dm = getSystemService(DownloadManager.class);
        network();
        new Thread(() -> {
            try {
                server = new Server(getPreferences(0).getInt("port", 0));
                server.start();
                try (InputStream in = getAssets().open("inner.apk")) {
                    server.files.put("/inner.apk", bytes(in));
                }
                if (leftFromLastRun()) return;
                downloads();
                install();
                left();
            } catch (Throwable e) {
                Say.log("WRONG " + android.util.Log.getStackTraceString(e));
            }
            Say.log("done");
        }).start();
    }

    // ---- the network ----

    private String now() {
        NetworkInfo i = cm.getActiveNetworkInfo();
        NetworkCapabilities c = cm.getNetworkCapabilities(cm.getActiveNetwork());
        return i == null ? "none" + (c == null && cm.getActiveNetwork() == null ? "" : " WRONG") : i.getTypeName()
                + (i.getSubtypeName().isEmpty() ? "" : "/" + i.getSubtypeName()) + (i.isConnected() ? "" : " not connected")
                + " wifi=" + c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                + " cell=" + c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                + " validated=" + c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                + " metered=" + cm.isActiveNetworkMetered() + " saver=" + cm.getRestrictBackgroundStatus();
    }

    private final class Told extends ConnectivityManager.NetworkCallback {
        final String who;
        Told(String who) { this.who = who; }
        private void say(String what) { Say.log(who + ": " + what); }
        @Override public void onAvailable(Network n) { say("available"); }
        @Override public void onLost(Network n) { say("lost"); }
        @Override public void onUnavailable() { say("unavailable"); }
        @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
            say("capabilities " + (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi" : "other")
                    + (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ? "" : " metered"));
        }
        @Override public void onLinkPropertiesChanged(Network n, LinkProperties l) {
            say("link " + l.getLinkAddresses().size() + " address(es), " + l.getDnsServers().size() + " dns, "
                    + l.getRoutes().size() + " route(s)");
        }
    }

    private void network() {
        Say.log("network " + now());
        try {
            LinkProperties l = cm.getLinkProperties(cm.getActiveNetwork());
            if (l != null) {
                Say.log("interface there: " + (NetworkInterface.getByName(l.getInterfaceName()) != null) + " addresses="
                        + (l.getLinkAddresses().size() > 0) + " dns=" + (l.getDnsServers().size() > 0) + " route="
                        + (l.getRoutes().size() > 0));
            }
            WifiManager w = getSystemService(WifiManager.class);
            DhcpInfo d = w.getDhcpInfo();
            Say.log("wifi on=" + w.isWifiEnabled() + " ssid=" + w.getConnectionInfo().getSSID() + " ip="
                    + (w.getConnectionInfo().getIpAddress() == d.ipAddress) + (d.ipAddress != 0) + " mask="
                    + Integer.bitCount(d.netmask) + " gateway=" + (d.gateway != 0));
        } catch (Exception e) {
            Say.log("WRONG " + e);
        }
        cm.registerDefaultNetworkCallback(new Told("default"));
        cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), new Told("wifi"));
        cm.requestNetwork(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_BLUETOOTH).build(),
                new Told("bluetooth"), 300);
        registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                NetworkInfo n = i.getParcelableExtra(ConnectivityManager.EXTRA_NETWORK_INFO);
                Say.log("CONNECTIVITY_CHANGE" + (isInitialStickyBroadcast() ? " (sticky)" : "") + " " + n.getTypeName() + " "
                        + n.getState() + " none=" + i.getBooleanExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, false));
            }
        }, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
    }

    // ---- downloads ----

    private DownloadManager.Request request(String path) { return new DownloadManager.Request(Uri.parse(server.url(path))); }

    private long finished(long id, int seconds) throws Exception {
        Long got = DoneReceiver.done.poll(seconds, TimeUnit.SECONDS);
        if (got == null || got != id) Say.log("WRONG: told of " + got + " instead of " + id);
        return id;
    }

    /** "status/reason bytes of total, type, title, uri". */
    private String state(long id) {
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterById(id))) {
            if (!c.moveToFirst()) return "gone";
            return c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) + "/"
                    + c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)) + " "
                    + c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)) + " of "
                    + c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)) + ", "
                    + c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_MEDIA_TYPE)) + ", "
                    + c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TITLE)) + ", "
                    + c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
        }
    }

    private static byte[] bytes(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = new byte[1 << 16];
        for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        return out.toByteArray();
    }

    private byte[] content(long id) throws Exception {
        try (InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(dm.openDownloadedFile(id))) {
            return bytes(in);
        }
    }

    private void downloads() throws Exception {
        for (File f : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).listFiles() == null
                ? new File[0] : Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).listFiles()) {
            if (f.getName().startsWith("andropkg-test")) f.delete();
        }
        // Where the system keeps it, named by the server; the app's headers go along.
        long plain = finished(dm.enqueue(request("/plain").addRequestHeader("X-Test", "a: b")), 10);
        Say.log("plain " + state(plain) + " = " + new String(content(plain)) + " " + dm.getMimeTypeForDownloadedFile(plain)
                + " " + (dm.getUriForDownloadedFile(plain) != null));
        long moved = finished(dm.enqueue(request("/moved").setTitle("Moved").setDescription("d")), 10);
        Say.log("moved " + state(moved));
        Say.log("missing " + state(finished(dm.enqueue(request("/missing")), 10)));
        Say.log("loop " + state(finished(dm.enqueue(request("/loop")), 10)));

        // Into shared storage, with progress told; the name is taken the second time.
        AtomicInteger changes = new AtomicInteger();
        ContentObserver o = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean self) { changes.incrementAndGet(); }
        };
        getContentResolver().registerContentObserver(Uri.parse("content://downloads/my_downloads"), true, o);
        for (int i = 0; i < 2; i++) {
            long id = finished(dm.enqueue(request("/slow")
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "andropkg-test.dat")), 20);
            Say.log("public " + state(id) + " " + Arrays.equals(content(id), Server.DATA));
        }
        Say.log("changes " + (changes.get() >= 8));
        getContentResolver().unregisterContentObserver(o);

        // The server hangs up halfway: it goes on from there by itself.
        long cut = dm.enqueue(request("/cut").setDestinationInExternalFilesDir(this, null, "cut.dat"));
        Thread.sleep(1500);
        Say.log("cut " + state(cut).split(",")[0]);
        finished(cut, 20);
        Say.log("cut " + state(cut).split(",")[0] + " " + Arrays.equals(content(cut), Server.DATA));

        // Removed in the middle.
        long gone = dm.enqueue(request("/slow").setDestinationInExternalFilesDir(this, null, "gone.dat"));
        Thread.sleep(700);
        String before = state(gone);
        Say.log("remove " + before.split("/")[0] + " " + dm.remove(gone) + " " + state(gone) + " file="
                + new File(getExternalFilesDir(null), "gone.dat").exists());
        Thread.sleep(500);
        try (Cursor c = dm.query(new DownloadManager.Query().setFilterByStatus(DownloadManager.STATUS_FAILED))) {
            Say.log("failed ones " + c.getCount());
        }

        // An app's own file in the list.
        File own = new File(getExternalFilesDir(null), "own.txt");
        java.nio.file.Files.write(own.toPath(), "own".getBytes());
        long added = dm.addCompletedDownload("Own", "of the app", true, "text/plain", own.getPath(), own.length(), false);
        Say.log("added " + state(added).split(", con")[0].split(", file")[0]);

        // What waits for the network (the test's script takes it away and gives it back).
        JobScheduler jobs = getSystemService(JobScheduler.class);
        Say.log("ready for no network");
        for (int i = 0; i < 80 && cm.getActiveNetworkInfo() != null; i++) Thread.sleep(100);
        Say.log("network " + now());
        jobs.schedule(new JobInfo.Builder(1, new ComponentName(this, NetJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
        long waits = dm.enqueue(request("/plain?waits").setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI));
        Thread.sleep(400);
        Say.log("waits " + state(waits).split(" ")[0]);
        for (int i = 0; i < 80 && cm.getActiveNetworkInfo() == null; i++) Thread.sleep(100);
        Say.log("network " + now());
        Thread.sleep(600);
        Say.log("waits " + state(waits).split(" ")[0]);
        jobs.schedule(new JobInfo.Builder(2, new ComponentName(this, NetJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
        for (int i = 0; i < 80 && !now().startsWith("WIFI"); i++) Thread.sleep(100);
        finished(waits, 10);
        Say.log("network " + now() + "; waits " + state(waits).split(" ")[0]);
        jobs.cancel(2);
    }

    // ---- installing ----

    private String start(Intent i) throws Exception {
        runOnUiThread(() -> startActivityForResult(i, 7));
        return results.poll(20, TimeUnit.SECONDS);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        results.add(result + (data != null ? " " + data.getIntExtra("android.intent.extra.INSTALL_RESULT", 0) : ""));
    }

    private String version(String pkg) {
        try {
            PackageInfo p = getPackageManager().getPackageInfo(pkg, 0);
            return p.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "none";
        }
    }

    private void install() throws Exception {
        BroadcastReceiver told = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                Say.log(i.getAction() + " " + i.getData() + (i.getBooleanExtra(Intent.EXTRA_REPLACING, false) ? " replacing" : ""));
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addDataScheme("package");
        registerReceiver(told, f);
        String inner = "dev.andropkg.test.inner";
        long apk = finished(dm.enqueue(request("/inner.apk")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)), 10);
        Uri uri = dm.getUriForDownloadedFile(apk);
        Say.log("apk " + state(apk).split(", ")[1] + " " + getContentResolver().getType(uri));
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Say.log("installer " + view.resolveActivity(getPackageManager()) + " may=" + getPackageManager().canRequestPackageInstalls());
        Say.log("before " + version(inner));
        Say.log("install " + start(view) + " -> " + version(inner));
        Say.log("again " + start(new Intent("android.intent.action.INSTALL_PACKAGE", uri).putExtra(Intent.EXTRA_RETURN_RESULT, true))
                + " -> " + version(inner));
        File bad = new File(getExternalFilesDir(null), "own.txt");
        Say.log("bad " + start(new Intent("android.intent.action.INSTALL_PACKAGE", dm.getUriForDownloadedFile(
                dm.addCompletedDownload("Bad", "no APK", false, "application/vnd.android.package-archive", bad.getPath(), 3, false)))
                .putExtra(Intent.EXTRA_RETURN_RESULT, true)));
        Say.log("uninstall " + start(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + inner))) + " -> " + version(inner));
        Say.log("nothing to uninstall " + start(new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + inner))));
        runOnUiThread(() -> startActivity(new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)));
        Thread.sleep(500);
    }

    // ---- one that the process does not live to see ----

    private void left() throws Exception {
        long id = dm.enqueue(request("/slower").setDestinationInExternalFilesDir(this, null, "left.dat"));
        getPreferences(0).edit().putLong("left", id).putInt("port", server.socket.getLocalPort()).commit();
        Thread.sleep(1000);
        Say.log("left " + state(id).split(",")[0].split(" ")[0]);
    }

    private boolean leftFromLastRun() throws Exception {
        long id = getPreferences(0).getLong("left", 0);
        if (id == 0) return false;
        getPreferences(0).edit().remove("left").commit();
        finished(id, 30);
        Say.log("left " + state(id).split(",")[0] + " " + Arrays.equals(content(id), Server.DATA));
        long[] all = new long[50];
        int n = 0;
        try (Cursor c = dm.query(new DownloadManager.Query())) {
            while (c.moveToNext()) all[n++] = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID));
        }
        Say.log("cleared " + (n > 5) + " " + (dm.remove(Arrays.copyOf(all, n)) == n));
        Say.log("done");
        return true;
    }
}
