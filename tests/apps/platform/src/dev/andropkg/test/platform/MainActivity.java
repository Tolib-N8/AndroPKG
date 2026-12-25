package dev.andropkg.test.platform;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/**
 * Platform services an app expects from the system: connectivity (+ callback), notification
 * channels, uncompressed-asset file descriptors, the accelerometer, and startActivities with
 * a singleTop activity. Logs "[platform] ..." lines for scripts/test-mac.sh (whose script
 * feeds an "accel" sample).
 */
public class MainActivity extends Activity {
    static final String TAG = "PlatformTest";
    private SensorManager sensors;

    private final SensorEventListener accel = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent e) {
            Log.i(TAG, "[platform] accel " + Math.round(e.values[0]) + "," + Math.round(e.values[1]) + ","
                    + Math.round(e.values[2]));
            sensors.unregisterListener(this);
        }

        @Override
        public void onAccuracyChanged(Sensor s, int accuracy) {}
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView text = new TextView(this);
        text.setText("platform");
        setContentView(text);
        // Config.HARDWARE (image loaders such as Coil use it): pixels must survive the copy.
        android.graphics.Bitmap src = android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888);
        src.eraseColor(0xff00ff00);
        android.graphics.Bitmap hw = src.copy(android.graphics.Bitmap.Config.HARDWARE, false);
        android.graphics.Bitmap back = hw == null ? null : hw.copy(android.graphics.Bitmap.Config.ARGB_8888, false);
        Log.i(TAG, "[platform] hardware bitmap pixel=" + (back == null ? "null" : Integer.toHexString(back.getPixel(1, 1))));
        // Bitmaps in parcels (MediaSession queues, notifications, Intents carry them).
        android.os.Parcel parcel = android.os.Parcel.obtain();
        src.writeToParcel(parcel, 0);
        parcel.setDataPosition(0);
        android.graphics.Bitmap copy = android.graphics.Bitmap.CREATOR.createFromParcel(parcel);
        parcel.recycle();
        Log.i(TAG, "[platform] parcel bitmap " + copy.getWidth() + "x" + copy.getHeight() + " pixel="
                + Integer.toHexString(copy.getPixel(2, 2)));
        Memory.run(this);
        Packages.run(this);
        // RenderNodes drawn into a software canvas (Compose's GraphicsLayer does this).
        android.graphics.RenderNode outer = new android.graphics.RenderNode("outer");
        android.graphics.RenderNode inner = new android.graphics.RenderNode("inner");
        inner.setPosition(0, 0, 4, 4);
        inner.setTranslationX(4);
        android.graphics.RecordingCanvas ic = inner.beginRecording();
        ic.drawColor(0xff0000ff);
        inner.endRecording();
        outer.setPosition(0, 0, 8, 4);
        android.graphics.RecordingCanvas oc = outer.beginRecording();
        oc.drawColor(0xffff0000);
        oc.drawRenderNode(inner);
        outer.endRecording();
        android.graphics.Bitmap target = android.graphics.Bitmap.createBitmap(8, 4, android.graphics.Bitmap.Config.ARGB_8888);
        String rn;
        try {
            new android.graphics.Canvas(target).drawRenderNode(outer);
            rn = Integer.toHexString(target.getPixel(1, 1)) + "," + Integer.toHexString(target.getPixel(6, 1));
        } catch (RuntimeException e) {
            rn = e.toString();
        }
        Log.i(TAG, "[platform] software renderNode " + rn);
        // A RenderEffect only applies through a layer: the node turns green if it has one.
        android.graphics.RenderNode fx = new android.graphics.RenderNode("fx");
        fx.setPosition(0, 0, 8, 4);
        android.graphics.RecordingCanvas fc = fx.beginRecording();
        fc.drawColor(0xffff0000);
        fx.endRecording();
        fx.setRenderEffect(android.graphics.RenderEffect.createColorFilterEffect(
                new android.graphics.PorterDuffColorFilter(0xff00ff00, android.graphics.PorterDuff.Mode.SRC_IN)));
        android.graphics.Bitmap fxTarget = android.graphics.Bitmap.createBitmap(8, 4, android.graphics.Bitmap.Config.ARGB_8888);
        new android.graphics.Canvas(fxTarget).drawRenderNode(fx);
        Log.i(TAG, "[platform] renderNode layer effect " + Integer.toHexString(fxTarget.getPixel(3, 2)));
        // Network service discovery: a manager (no exception storm), discovery that finds nothing.
        android.net.nsd.NsdManager nsd = getSystemService(android.net.nsd.NsdManager.class);
        try {  // a notification (the host shows it; the Mac logs it)
            android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
            nm.createNotificationChannel(new android.app.NotificationChannel("test", "Test",
                    android.app.NotificationManager.IMPORTANCE_DEFAULT));
            android.app.Notification n = new android.app.Notification.Builder(this, "test")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("andropkg").setContentText("notification test").build();
            nm.notify(7, n);
            if (System.getenv("ANDROPKG_TEST_KEEP_NOTIFICATION") == null) nm.cancel(7);
            Log.i(TAG, "[platform] notification posted=true");
        } catch (RuntimeException e) {
            Log.i(TAG, "[platform] notification posted=" + e);
        }
        try {  // a zip downloaded into the cache (F-Droid's index): temp file, write, ZipFile
            java.io.File tmp = java.io.File.createTempFile("dl-", "", getCacheDir());
            try (java.io.InputStream in = new java.io.FileInputStream(getPackageCodePath());
                 java.io.OutputStream out = new java.io.FileOutputStream(tmp)) {
                byte[] chunk = new byte[8192];
                for (int n; (n = in.read(chunk)) > 0; ) out.write(chunk, 0, n);
            }
            int entries;
            try (java.util.zip.ZipFile z = new java.util.zip.ZipFile(tmp)) {
                entries = z.size();
            }
            tmp.delete();
            Log.i(TAG, "[platform] cache zip entries>0=" + (entries > 0));
        } catch (Exception e) {
            Log.i(TAG, "[platform] cache zip failed: " + e);
        }
        try {  // ImageDecoder (Coil 3's decoder): a PNG from a file in the cache and from bytes
            android.graphics.Bitmap idSrc = android.graphics.Bitmap.createBitmap(8, 6, android.graphics.Bitmap.Config.ARGB_8888);
            idSrc.eraseColor(0xff336699);
            java.io.ByteArrayOutputStream idPng = new java.io.ByteArrayOutputStream();
            idSrc.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, idPng);
            java.io.File idF = new java.io.File(getCacheDir(), "img.idPng");
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(idF)) {
                o.write(idPng.toByteArray());
            }
            android.graphics.Bitmap idA = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(idF));
            android.graphics.Bitmap idB = android.graphics.ImageDecoder.decodeBitmap(
                    android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(idPng.toByteArray())));
            Log.i(TAG, "[platform] imagedecoder file=" + idA.getWidth() + "x" + idA.getHeight() + " bytes=" + idB.getWidth() + "x" + idB.getHeight());
        } catch (Throwable e) {
            Log.i(TAG, "[platform] imagedecoder failed: " + e);
            Log.w(TAG, "imagedecoder", e);
        }
        try {  // /proc/self/status from Java (apps check memory and TracerPid)
            String tracer = "?";
            int threads = 0;
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/self/status"))) {
                for (String l; (l = r.readLine()) != null; ) {
                    if (l.startsWith("TracerPid:")) tracer = l.substring(10).trim();
                    if (l.startsWith("Threads:")) threads = Integer.parseInt(l.substring(8).trim());
                }
            }
            Log.i(TAG, "[platform] proc status tracer=" + tracer + " threads>0=" + (threads > 0));
        } catch (Exception e) {
            Log.i(TAG, "[platform] proc status failed: " + e);
        }
        {  // the WebView package (androidx.webkit's check before showing web content)
            android.content.pm.PackageInfo wv = android.webkit.WebView.getCurrentWebViewPackage();
            Log.i(TAG, "[platform] webview package=" + (wv != null ? wv.packageName : null));
            android.webkit.WebStorage.getInstance().deleteAllData();
            android.webkit.GeolocationPermissions.getInstance().clearAll();
            Log.i(TAG, "[platform] webview storage ok");
        }
        Log.i(TAG, "[platform] debug heap>0=" + (android.os.Debug.getNativeHeapAllocatedSize() > 0)
                + " pss>0=" + (android.os.Debug.getPss() > 0));
        Log.i(TAG, "[platform] nsd manager=" + (nsd != null));
        try {  // Spotify: discovery through the INsdServiceConnector sub-service
            nsd.discoverServices("_spotify-connect._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD,
                    new android.net.nsd.NsdManager.DiscoveryListener() {
                        public void onStartDiscoveryFailed(String t, int e) {}
                        public void onStopDiscoveryFailed(String t, int e) {}
                        public void onDiscoveryStarted(String t) {}
                        public void onDiscoveryStopped(String t) {}
                        public void onServiceFound(android.net.nsd.NsdServiceInfo i) {}
                        public void onServiceLost(android.net.nsd.NsdServiceInfo i) {}
                    });
            Log.i(TAG, "[platform] nsd discover=true");
        } catch (RuntimeException e) {
            Log.i(TAG, "[platform] nsd discover=" + e);
        }

        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Network net = cm.getActiveNetwork();
        NetworkCapabilities caps = net != null ? cm.getNetworkCapabilities(net) : null;
        Log.i(TAG, "[platform] network internet=" + (caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)));
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                Log.i(TAG, "[platform] network callback available");
                cm.unregisterNetworkCallback(this);
            }
        });

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("c1", "Channel one", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel c1 = nm.getNotificationChannel("c1");
        Log.i(TAG, "[platform] channel " + (c1 != null ? c1.getName() + " importance=" + c1.getImportance() : "missing"));

        try (AssetFileDescriptor fd = getAssets().openFd("data.bin")) {
            Log.i(TAG, "[platform] asset fd length=" + fd.getLength());
        } catch (Exception e) {
            Log.e(TAG, "[platform] asset fd failed", e);
        }

        sensors = getSystemService(SensorManager.class);
        Sensor a = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Log.i(TAG, "[platform] accelerometer " + (a != null ? a.getName() : "missing"));
        if (a != null) sensors.registerListener(accel, a, SensorManager.SENSOR_DELAY_GAME);

        if (System.getenv("ANDROPKG_TEST_PICKER") != null) {  // device-only: the iOS photo picker
            getWindow().getDecorView().postDelayed(() -> {
                Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
                pick.setType("image/*");
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                startActivityForResult(pick, 4242);
            }, 2000);
        }
        getWindow().getDecorView().postDelayed(() -> startActivities(new Intent[] {
            new Intent(this, SecondActivity.class).putExtra("n", 1),
            new Intent(this, SecondActivity.class).putExtra("n", 2),
        }), 1500);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        Log.i(TAG, "[platform] asked " + request + " " + java.util.Arrays.toString(results));
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != 4242) return;
        android.net.Uri u = data != null ? data.getData() : null;
        if (resultCode != RESULT_OK || u == null) {
            Log.i(TAG, "[platform] picked canceled");
            return;
        }
        try (java.io.InputStream in = getContentResolver().openInputStream(u)) {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeStream(in, null, o);
            Log.i(TAG, "[platform] picked " + u + " decoded=" + o.outWidth + "x" + o.outHeight);
        } catch (Exception e) {
            Log.e(TAG, "[platform] picked open failed", e);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (SecondActivity.finished && System.getProperty("andropkg.test.autofinish") != null) finish();
    }

    @Override
    protected void onDestroy() {
        Log.i(TAG, "[platform] done");
        super.onDestroy();
    }
}
