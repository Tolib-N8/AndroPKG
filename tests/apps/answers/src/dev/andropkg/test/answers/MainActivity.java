package dev.andropkg.test.answers;

import android.app.Activity;
import android.app.NotificationManager;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.drm.DrmManagerClient;
import android.media.AudioPresentation;
import android.media.MediaActionSound;
import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaDrm;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaParser;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.UnsupportedSchemeException;
import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.TrafficStats;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.opengl.EGL14;
import android.opengl.EGL15;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLSync;
import android.opengl.GLES20;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;
import android.os.StatFs;
import android.os.UserManager;
import android.provider.Settings;
import android.security.KeyChain;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.util.Log;
import android.util.Pair;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.view.inspector.WindowInspector;
import android.widget.ListView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * What the system's smaller services say, and what platform classes do that few apps use: no SIM card, one
 * keyboard, jobs in namespaces, sockets with a name, content protection that is not there, ringtones.
 */
public class MainActivity extends Activity {
    private static final String TAG = "AnswersTest";
    private static final UUID WIDEVINE = new UUID(0xEDEF8BA979D64ACEL, 0xA3C827DCD51D21EDL);

    public static final class Other extends Activity {}

    /** Runs until it is stopped. */
    public static final class Work extends JobService {
        static final BlockingQueue<String> events = new LinkedBlockingQueue<>();
        @Override public boolean onStartJob(JobParameters p) {
            events.add("start " + p.getJobNamespace() + "/" + p.getJobId() + " " + p.getExtras().getString("name"));
            return true;
        }
        @Override public boolean onStopJob(JobParameters p) {
            events.add("stop " + p.getJobNamespace() + "/" + p.getJobId() + " reason " + p.getStopReason());
            return false;
        }
    }

    private interface Step { String run() throws Exception; }

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = t.toString();
        }
        Log.i(TAG, "[answers] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView v = new TextView(this);
        v.setText("answers");
        setContentView(v);
        new Thread(this::run, "test").start();
    }

    private void run() {
        String pkg = getPackageName();
        step("sim", () -> {
            TelephonyManager t = getSystemService(TelephonyManager.class);
            List<?> active = getSystemService(SubscriptionManager.class).getActiveSubscriptionInfoList();
            return "state " + t.getSimState() + " default " + SubscriptionManager.getDefaultSubscriptionId() + " data "
                    + SubscriptionManager.getActiveDataSubscriptionId() + " carrier " + t.getSimCarrierId() + " country ["
                    + t.getNetworkCountryIso() + "][" + t.getSimCountryIso() + "] operator [" + t.getSimOperator() + "] active "
                    + (active == null ? 0 : active.size());
        });
        step("wifi", () -> {
            WifiManager w = getApplicationContext().getSystemService(WifiManager.class);
            StringBuilder s = new StringBuilder("of " + w.getMaxSignalLevel() + ":");
            for (int rssi : new int[] {-50, -60, -70, -80, -95}) s.append(" ").append(w.calculateSignalLevel(rssi));
            return s.toString();
        });
        step("launcher", () -> {
            LauncherApps l = getSystemService(LauncherApps.class);
            StringBuilder s = new StringBuilder();
            for (LauncherActivityInfo i : l.getActivityList(null, Process.myUserHandle())) {
                s.append(i.getComponentName().flattenToShortString()).append(" ").append(i.getLabel()).append(" ")
                        .append(i.getBadgedIcon(0) != null).append(" ").append(i.getApplicationInfo().packageName.equals(pkg)).append(" ");
            }
            ComponentName other = new ComponentName(this, Other.class);
            return s + "other " + l.getActivityList("com.android.settings", Process.myUserHandle()).size() + " enabled "
                    + l.isPackageEnabled(pkg, Process.myUserHandle()) + l.isActivityEnabled(other, Process.myUserHandle())
                    + l.isActivityEnabled(new ComponentName(pkg, "none"), Process.myUserHandle()) + " "
                    + l.resolveActivity(new Intent().setComponent(other), Process.myUserHandle()).getLabel() + " "
                    + l.getApplicationInfo(pkg, 0, Process.myUserHandle()).targetSdkVersion;
        });
        step("me", () -> "bucket " + getSystemService(UsageStatsManager.class).getAppStandbyBucket() + " admin "
                + getSystemService(UserManager.class).isAdminUser() + " name " + pkg.equals(getPackageManager().getNameForUid(Process.myUid()))
                + " other " + getPackageManager().getNameForUid(1) + " full screen "
                + getSystemService(NotificationManager.class).canUseFullScreenIntent());
        step("display", () -> {
            Display d = getDisplay();
            return "hdr " + d.getHdrCapabilities().getSupportedHdrTypes().length + " " + d.isHdr();
        });
        step("focus", () -> {
            AccessibilityManager a = getSystemService(AccessibilityManager.class);
            return Integer.toHexString(a.getAccessibilityFocusColor()) + " " + (a.getAccessibilityFocusStrokeWidth() > 1);
        });
        step("keyboard", () -> {
            InputMethodManager m = getSystemService(InputMethodManager.class);
            InputMethodInfo i = m.getEnabledInputMethodList().get(0);
            InputMethodSubtype t = m.getCurrentInputMethodSubtype();
            List<InputMethodSubtype> all = m.getEnabledInputMethodSubtypeList(i, true);
            return i.getId() + " " + i.getId().equals(Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD))
                    + " " + i.loadLabel(getPackageManager()) + " " + m.getInputMethodList().size() + " " + i.getSubtypeCount() + "/" + all.size()
                    + " " + t.getMode() + " " + t.getLanguageTag().equals(Locale.getDefault().toLanguageTag()) + " voice "
                    + m.getShortcutInputMethodsAndSubtypes().size();
        });
        step("folders", () -> {
            String data = Environment.getDataDirectory() + "/data/" + pkg + "/databases";
            new File(data).mkdirs();
            SQLiteDatabase.openOrCreateDatabase(data + "/answers.db", null).close();
            StatFs s = new StatFs(Environment.getDataDirectory().getPath());
            return Environment.getDataDirectory() + " " + Environment.getRootDirectory() + " " + getDatabasePath("answers.db").isFile() + " "
                    + (s.getAvailableBytes() > 0 && s.getTotalBytes() >= s.getAvailableBytes()) + " "
                    + (Environment.getDataDirectory().getUsableSpace() > 0) + " "
                    + new File(Environment.getRootDirectory(), "fonts").isDirectory() + " " + System.getenv("ANDROID_DATA") + " "
                    + new File("/data").isDirectory();
        });
        step("namespaces", this::namespaces);
        step("bad jobs", this::badJobs);
        step("keychain", this::keychain);
        step("traffic", () -> {
            long all = TrafficStats.getTotalRxBytes(), mine = TrafficStats.getUidRxBytes(Process.myUid());
            return (all > 0) + " " + (mine >= 0 && mine <= all) + " " + (TrafficStats.getMobileTxPackets() >= 0) + " "
                    + TrafficStats.getUidTxBytes(1);
        });
        step("sockets", this::sockets);
        step("sockets in files", this::fileSockets);
        step("datagrams", Datagrams::udp);
        step("socket options", Datagrams::options);
        step("datagram channels", Datagrams::channels);
        step("descriptors", this::descriptors);
        step("egl", this::egl);
        step("drm", this::drm);
        step("parser", this::parser);
        step("sounds", this::sounds);
        step("sound picker", this::pickSound);
        step("shutter", () -> {
            MediaActionSound s = new MediaActionSound();
            s.load(MediaActionSound.FOCUS_COMPLETE);
            s.play(MediaActionSound.FOCUS_COMPLETE);
            Thread.sleep(300);
            s.release();
            return "played " + MediaActionSound.mustPlayShutterSound();
        });
        Log.i(TAG, "[answers] done");
        runOnUiThread(this::finish);
    }

    private final BlockingQueue<String> picked = new LinkedBlockingQueue<>();

    @Override protected void onActivityResult(int request, int result, Intent data) {
        Uri u = data == null ? null : data.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI);
        picked.add(request + " " + result + " " + (data == null ? "nothing" : u == null ? "silence" : u.toString()));
    }

    /** The system's list of sounds, as a user goes through it: the third one, silence, cancelled. */
    private String pickSound() throws Exception {
        Intent ask = new Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION);
        StringBuilder s = new StringBuilder(getPackageManager().resolveActivity(ask, 0).activityInfo.packageName);
        Uri last = null;
        for (int turn = 0; turn < 3; turn++) {
            Intent now = new Intent(ask);
            if (turn > 0) now.putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, last);
            if (turn == 2) now.putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, false).putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Which one?");
            int request = turn;
            runOnUiThread(() -> startActivityForResult(now, request));
            ListView list = null;
            for (int i = 0; i < 100 && list == null; i++) {
                Thread.sleep(50);
                for (View window : WindowInspector.getGlobalWindowViews()) {
                    if (list == null) list = (ListView) find(window, ListView.class);
                }
            }
            if (list == null) return s + ", no list in turn " + turn;
            ListView l = list;
            Thread.sleep(300);
            s.append(", ").append(l.getCount()).append(" of ").append(l.getItemAtPosition(0)).append('/').append(l.getItemAtPosition(1))
                    .append('/').append(l.getItemAtPosition(2)).append(" checked ").append(l.getCheckedItemPosition());
            int choose = turn == 0 ? 2 : 1;
            runOnUiThread(() -> l.performItemClick(l.getChildAt(choose), choose, choose));
            Thread.sleep(300);
            runOnUiThread(() -> l.getRootView().findViewById(button(request)).performClick());
            String result = picked.poll(5, TimeUnit.SECONDS);
            if (turn == 0 && result != null && result.startsWith("0 -1 content:")) {
                last = Uri.parse(result.substring(5));
                Ringtone r = RingtoneManager.getRingtone(this, last);
                result = "0 -1 " + r.getTitle(this);
            }
            s.append(" -> ").append(result);
        }
        return s.toString();
    }
    private static int button(int turn) { return turn == 2 ? android.R.id.button2 : android.R.id.button1; }

    private static View find(View v, Class<?> type) {
        if (type.isInstance(v)) return v;
        for (int i = 0; v instanceof ViewGroup && i < ((ViewGroup) v).getChildCount(); i++) {
            View found = find(((ViewGroup) v).getChildAt(i), type);
            if (found != null) return found;
        }
        return null;
    }

    /** Two parts of an app (a library's and its own) may give their jobs the same numbers. */
    private String namespaces() throws Exception {
        JobScheduler plain = getSystemService(JobScheduler.class), a = plain.forNamespace("a"), b = plain.forNamespace("b");
        plain.cancelInAllNamespaces();
        ComponentName work = new ComponentName(this, Work.class);
        JobScheduler[] in = {plain, a, b};
        for (int i = 0; i < in.length; i++) {
            android.os.PersistableBundle name = new android.os.PersistableBundle();
            name.putString("name", "job " + i);
            JobInfo.Builder job = new JobInfo.Builder(7, work).setExtras(name);
            if (i == 1) job.setMinimumLatency(3600_000); else job.setOverrideDeadline(0);
            in[i].schedule(job.build());
        }
        StringBuilder s = new StringBuilder();
        List<String> started = new ArrayList<>();
        for (int i = 0; i < 2; i++) started.add(Work.events.poll(5, TimeUnit.SECONDS));
        Collections.sort(started);
        s.append(started).append(" pending");
        Map<String, List<JobInfo>> all = plain.getPendingJobsInAllNamespaces();
        for (String n : new String[] {null, "a", "b"}) {
            List<JobInfo> l = all.get(n);
            s.append(" ").append(n).append("=").append(l == null ? "-" : l.get(0).getExtras().getString("name"));
        }
        s.append("; ").append(a.getNamespace()).append(" ").append(a.getAllPendingJobs().size()).append(" reasons ")
                .append(a.getPendingJobReason(7)).append(" ").append(b.getPendingJobReason(7)).append(" ").append(b.getPendingJobReason(8));
        b.cancel(7);
        s.append("; ").append(Work.events.poll(5, TimeUnit.SECONDS)).append(" left ").append(plain.getPendingJobsInAllNamespaces().size());
        plain.cancelInAllNamespaces();
        return s.append(" ").append(Work.events.poll(5, TimeUnit.SECONDS)).append(" ")
                .append(plain.getPendingJobsInAllNamespaces().size()).toString();
    }

    /** Jobs that can't be. */
    private String badJobs() {
        JobScheduler jobs = getSystemService(JobScheduler.class);
        ComponentName work = new ComponentName(this, Work.class), other = new ComponentName(this, Other.class), plain = new ComponentName(this, Plain.class);
        StringBuilder s = new StringBuilder();
        for (JobInfo job : new JobInfo[] {new JobInfo.Builder(1, other).setOverrideDeadline(0).build(), new JobInfo.Builder(1, plain).setOverrideDeadline(0).build(),
                new JobInfo.Builder(1, work).setPersisted(true).build(),
                new JobInfo.Builder(1, work).setUserInitiated(true).setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build()}) {
            try {
                final int taken = jobs.schedule(job);
                s.append("taken ").append(taken).append("; ");
            } catch (RuntimeException e) {
                s.append(e.getMessage()).append("; ");
            }
        }
        return s.append(jobs.getAllPendingJobs().size()).toString();
    }

    public static class Plain extends android.app.Service {
        @Override public android.os.IBinder onBind(Intent intent) { return null; }
    }

    /** No certificate is there to choose. */
    private String keychain() throws Exception {
        BlockingQueue<String> chosen = new LinkedBlockingQueue<>();
        KeyChain.choosePrivateKeyAlias(this, alias -> chosen.add("" + alias), null, null, "example.com", 443, null);
        return chosen.poll(5, TimeUnit.SECONDS) + " " + KeyChain.getPrivateKey(this, "x") + " " + KeyChain.getCertificateChain(this, "x")
                + " " + KeyChain.isKeyAlgorithmSupported("RSA");
    }

    private static String failure(Step s) {
        try {
            return s.run();
        } catch (Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (c instanceof ErrnoException) return OsConstants.errnoName(((ErrnoException) c).errno);
            }
            return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : " " + t.getMessage());
        }
    }

    private static String read(InputStream in, int n) throws IOException {
        byte[] b = new byte[n];
        int got = 0;
        for (int r; got < n && (r = in.read(b, got, n - got)) > 0; ) got += r;
        return new String(b, 0, got, "UTF-8");
    }

    /** Names that are no files (Linux's "abstract" ones), as Stetho or a single-instance lock uses them. */
    private String sockets() throws Exception {
        String name = "a name that no Darwin socket could have, since it is longer than a path may be: xxxxxxxxxxxxxxxxxxxx";
        LocalServerSocket server = new LocalServerSocket(name);
        String second = failure(() -> new LocalServerSocket(name).toString());
        BlockingQueue<String> heard = new LinkedBlockingQueue<>();
        Thread t = new Thread(() -> {
            try (LocalSocket s = server.accept()) {
                Credentials who = s.getPeerCredentials();
                heard.add(read(s.getInputStream(), 5) + " " + (who.getUid() == Process.myUid()) + (who.getPid() == Process.myPid()));
                s.getOutputStream().write("world!".getBytes());
            } catch (IOException e) {
                heard.add(e.toString());
            }
        });
        t.start();
        String out;
        try (LocalSocket s = new LocalSocket()) {
            s.connect(new LocalSocketAddress(name));
            s.setSoTimeout(5000);
            s.getOutputStream().write("hello".getBytes());
            out = heard.poll(5, TimeUnit.SECONDS) + " " + read(s.getInputStream(), 6) + " end " + s.getInputStream().read() + " "
                    + s.isConnected() + " " + s.getSoTimeout();
        }
        t.join();
        String quiet;
        try (LocalSocket s = new LocalSocket(); LocalSocket none = new LocalSocket()) {
            s.connect(new LocalSocketAddress(name));
            s.setSoTimeout(100);
            quiet = failure(() -> "" + s.getInputStream().read()) + " " + failure(() -> {
                none.connect(new LocalSocketAddress("nobody"));
                return "connected";
            });
        }
        boolean same = server.getLocalSocketAddress().getName().equals(name);
        server.close();
        String closed = failure(() -> {
            try (LocalSocket s = new LocalSocket()) { s.connect(new LocalSocketAddress(name)); }
            return "connected";
        });
        LocalServerSocket again = new LocalServerSocket(name);
        again.close();
        return "second " + second + ", " + out + ", quiet " + quiet + ", " + same + " closed " + closed + ", again";
    }

    private String fileSockets() throws Exception {
        File dir = new File(getFilesDir(), "a directory with a long name so that the whole path does not fit in sun_path of Linux or Darwin");
        dir.mkdirs();
        File shortOne = new File(getCacheDir(), "s");
        shortOne.delete();
        LocalSocket holder = new LocalSocket();
        holder.bind(new LocalSocketAddress(shortOne.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        LocalServerSocket server = new LocalServerSocket(holder.getFileDescriptor());
        boolean file = shortOne.exists();
        LocalSocket c = new LocalSocket();
        c.connect(new LocalSocketAddress(shortOne.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
        LocalSocket a = server.accept();
        c.getOutputStream().write('!');
        int got = a.getInputStream().read();
        c.close();
        a.close();
        holder.close();
        LocalSocket late = new LocalSocket();
        String refused = failure(() -> {
            late.connect(new LocalSocketAddress(shortOne.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            return "connected";
        });
        late.close();
        shortOne.delete();
        LocalSocket tooLong = new LocalSocket();
        String longName = failure(() -> {
            tooLong.bind(new LocalSocketAddress(new File(dir, "s").getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            return "bound";
        });
        tooLong.close();
        return file + " " + (char) got + " after close " + refused + ", too long: " + longName;
    }

    /** An open file handed through a socket (how the media server and others get them). */
    private String descriptors() throws Exception {
        File f = new File(getCacheDir(), "handed over");
        try (FileOutputStream out = new FileOutputStream(f)) { out.write("the file's text".getBytes()); }
        LocalServerSocket server = new LocalServerSocket("answers.fd");
        try (LocalSocket c = new LocalSocket(); FileInputStream in = new FileInputStream(f)) {
            c.connect(new LocalSocketAddress("answers.fd"));
            LocalSocket a = server.accept();
            c.setFileDescriptorsForSend(new FileDescriptor[] {in.getFD()});
            c.getOutputStream().write('f');
            c.setFileDescriptorsForSend(null);
            c.getOutputStream().write('g');
            String first = "" + (char) a.getInputStream().read();
            FileDescriptor[] got = a.getAncillaryFileDescriptors();
            String text;
            try (FileInputStream over = new FileInputStream(got[0])) { text = read(over, 100); }
            first += (char) a.getInputStream().read();
            FileDescriptor[] none = a.getAncillaryFileDescriptors();
            a.close();
            return first + " " + got.length + " " + text + " " + (none == null ? 0 : none.length);
        } finally {
            server.close();
            f.delete();
        }
    }

    private String egl() {
        EGLDisplay d = EGL15.eglGetPlatformDisplay(EGL15.EGL_PLATFORM_ANDROID_KHR, EGL14.EGL_DEFAULT_DISPLAY,
                new long[] {EGL14.EGL_NONE}, 0);
        int[] v = new int[2], n = new int[1];
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return "no display";
        EGLConfig[] c = new EGLConfig[1];
        EGL14.eglChooseConfig(d, new int[] {EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_RENDERABLE_TYPE,
                EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE}, 0, c, 0, 1, n, 0);
        EGLContext x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        EGLSurface s = EGL14.eglCreatePbufferSurface(d, c[0], new int[] {EGL14.EGL_WIDTH, 8, EGL14.EGL_HEIGHT, 8, EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(d, s, s, x);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        EGLSync sync = EGL15.eglCreateSync(d, EGL15.EGL_SYNC_FENCE, new long[] {EGL14.EGL_NONE}, 0);
        int waited = EGL15.eglClientWaitSync(d, sync, EGL15.EGL_SYNC_FLUSH_COMMANDS_BIT, 1_000_000_000L);
        long[] status = new long[1];
        boolean asked = EGL15.eglGetSyncAttrib(d, sync, EGL15.EGL_SYNC_STATUS, status, 0);
        String r = v[0] + " " + (sync != EGL15.EGL_NO_SYNC) + " waited " + Integer.toHexString(waited) + " status " + asked + " "
                + Long.toHexString(status[0]) + " destroyed " + EGL15.eglDestroySync(d, sync) + " error " + Integer.toHexString(EGL14.eglGetError());
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        EGL14.eglDestroySurface(d, s);
        EGL14.eglDestroyContext(d, x);
        return r;
    }

    /** Players ask before they choose a stream, or try and take the exception for an answer. */
    private String drm() {
        String made = failure(() -> new MediaDrm(WIDEVINE).toString());
        String crypto = failure(() -> new MediaCrypto(WIDEVINE, new byte[0]).toString());
        DrmManagerClient old = new DrmManagerClient(this);
        String r = MediaDrm.isCryptoSchemeSupported(WIDEVINE) + " " + MediaDrm.getSupportedCryptoSchemes() + " " + made.split(" ")[0] + " "
                + MediaCrypto.isCryptoSchemeSupported(WIDEVINE) + " " + crypto.split(" ")[0] + " old " + old.getAvailableDrmEngines().length + " "
                + old.canHandle("x.dcf", "application/vnd.oma.drm.content") + " [" + old.getOriginalMimeType("x.dcf") + "]";
        old.close();
        return r;
    }

    private byte[] asset(String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = getAssets().open(name)) {
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        }
        return out.toByteArray();
    }

    /** android.media.MediaParser over an MP3, and the same file's samples as MediaExtractor counts them. */
    private String parser() throws Exception {
        byte[] data = asset("tone.mp3.bin");
        int[] samples = new int[2];
        long[] last = new long[1];
        String[] format = new String[1];
        MediaParser p = MediaParser.create(new MediaParser.OutputConsumer() {
            private final byte[] sink = new byte[8192];
            @Override public void onSeekMapFound(MediaParser.SeekMap map) {}
            @Override public void onTrackCountFound(int n) { samples[1] = n; }
            @Override public void onTrackDataFound(int i, MediaParser.TrackData t) {
                format[0] = t.mediaFormat.getString(MediaFormat.KEY_MIME) + " " + t.mediaFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            }
            @Override public void onSampleDataFound(int i, MediaParser.InputReader in) throws IOException {
                in.read(sink, 0, (int) Math.min(sink.length, in.getLength()));
            }
            @Override public void onSampleCompleted(int i, long time, int flags, int size, int offset, MediaCodec.CryptoInfo c) {
                samples[0]++;
                last[0] = time;
            }
        });
        MediaParser.SeekableInputReader in = new MediaParser.SeekableInputReader() {
            private int at;
            @Override public int read(byte[] b, int offset, int n) {
                if (at >= data.length) return -1;
                n = Math.min(n, data.length - at);
                System.arraycopy(data, at, b, offset, n);
                at += n;
                return n;
            }
            @Override public long getPosition() { return at; }
            @Override public long getLength() { return data.length; }
            @Override public void seekToPosition(long position) { at = (int) position; }
        };
        while (p.advance(in)) {}
        String r = p.getParserName().replaceAll(".*\\.", "") + " tracks " + samples[1] + " " + format[0] + " samples " + samples[0]
                + " to " + last[0] / 1000 + " ms";
        p.release();
        File f = new File(getCacheDir(), "tone.mp3");
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
        MediaExtractor e = new MediaExtractor();
        e.setDataSource(f.getPath());
        e.selectTrack(0);
        int n = 0;
        long time = 0;
        for (; e.getSampleTime() >= 0; e.advance()) { n++; time = e.getSampleTime(); }
        List<AudioPresentation> versions = e.getAudioPresentations(0);
        e.release();
        f.delete();
        return r + "; extractor " + n + " to " + time / 1000 + " ms, presentations " + versions.size();
    }

    /** The system's sounds, as an alarm or a messenger offers them. */
    private String sounds() throws Exception {
        StringBuilder s = new StringBuilder();
        for (int type : new int[] {RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION, RingtoneManager.TYPE_ALARM}) {
            RingtoneManager m = new RingtoneManager(this);
            m.setType(type);
            Cursor c = m.getCursor();
            Uri chosen = RingtoneManager.getActualDefaultRingtoneUri(this, type), byDefault = RingtoneManager.getDefaultUri(type);
            s.append(type).append(": ").append(c.getCount()).append(" ").append(m.getRingtonePosition(chosen) >= 0).append(" ")
                    .append(RingtoneManager.getRingtone(this, byDefault).getTitle(this)).append(", ");
        }
        Ringtone r = RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION));
        r.setVolume(0.1f);
        r.play();
        long until = System.currentTimeMillis() + 3000;
        while (!r.isPlaying() && System.currentTimeMillis() < until) Thread.sleep(20);
        boolean playing = r.isPlaying();
        until = System.currentTimeMillis() + 5000;
        while (r.isPlaying() && System.currentTimeMillis() < until) Thread.sleep(20);
        boolean ended = !r.isPlaying();
        r.stop();
        try (InputStream in = getContentResolver().openInputStream(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))) {
            return s + "played " + playing + " ended " + ended + " bytes " + (in.available() > 1000);
        }
    }
}
