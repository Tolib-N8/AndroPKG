package dev.andropkg.system;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * andropkg's "system_server": a handful of in-process services and the launch sequence that
 * ActivityManagerService normally drives. Entry point: main(apkPath, dataDir[, activity]).
 *
 * Flow (same messages as on Android):
 *   ActivityThread.main() -> IActivityManager.attachApplication(appThread)
 *     -> appThread.bindApplication(...)            (Application + LoadedApk)
 *     -> appThread.scheduleTransaction(Launch + Resume)
 *   Activity.finish() -> IActivityClientController.finishActivity -> Destroy transaction
 */
public final class AndroPkgSystem {
    static final String TAG = "andropkg";

    static String apkPath;
    static PendingIntents senders;
    static String dataDir;
    static String hostDataDir;  // the app's data directory on the host (dataDir is its Android path)
    static volatile Throwable lastFatal;
    static String launchActivity;
    static Object parsedPackage;     // android.content.pm.PackageParser.Package
    static ApplicationInfo appInfo;
    static PackageInfo packageInfo;
    static Object appThread;         // android.app.IApplicationThread
    static IInterface activityClientController;
    static final ActivityStack stack = new ActivityStack();
    static final ActiveServices appServices = new ActiveServices();
    static final MediaSessionImpl mediaSessions = new MediaSessionImpl();
    static final ClipboardImpl clipboard = new ClipboardImpl();
    private static Broadcasts broadcasts;

    static Broadcasts broadcasts() { return broadcasts; }

    /**
     * The APK's signing certificates (v3/v2 signature block, else v1 JAR signature), as the
     * package manager reports them: apps and SDKs check their own signature (Yandex Passport,
     * Google APIs keyed by certificate hash). Read without verifying digests (the installer's job).
     */
    static void setSigningInfo(PackageInfo info, String apk) {
        try {
            Object input = Hidden.callStatic(Hidden.cls("android.content.pm.parsing.result.ParseTypeImpl"),
                    "forDefaultParsing");
            Object res = Hidden.callStatic(Hidden.cls("android.util.apk.ApkSignatureVerifier"),
                    "unsafeGetCertsWithoutVerification", input, apk, 1 /* SignatureSchemeVersion.JAR */);
            if ((boolean) Hidden.call(res, "isError")) {
                Log.w(TAG, "no signing certificates in " + apk + ": " + Hidden.call(res, "getErrorMessage"));
                return;
            }
            Object details = Hidden.call(res, "getResult");
            info.signatures = (android.content.pm.Signature[]) Hidden.call(details, "getSignatures");
            Class<?> sd = Hidden.cls("android.content.pm.SigningDetails");
            java.lang.reflect.Constructor<android.content.pm.SigningInfo> c =
                    android.content.pm.SigningInfo.class.getDeclaredConstructor(sd);
            c.setAccessible(true);
            info.signingInfo = c.newInstance(details);
        } catch (Throwable t) {
            Log.w(TAG, "signing certificates unavailable for " + apk, t);
        }
    }

    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    public static void main(String[] args) throws Exception {
        apkPath = args[0];
        dataDir = args[1];
        launchActivity = args.length > 2 ? args[2] : null;
        startWatchdog(Thread.currentThread());
        HostSettings.init();
        // As RuntimeInit.commonInit: uncaught exceptions are logged before the app's own
        // handler (crash reporters often exit without saying why).
        Hidden.callStatic(Thread.class, "setUncaughtExceptionPreHandler",
                (Thread.UncaughtExceptionHandler) (t, e) -> {
                    lastFatal = e;
                    Log.e("AndroidRuntime", "FATAL EXCEPTION: " + t.getName() + "\nProcess: " + appInfoName(), e);
                });
        // As RuntimeInit's KillApplicationHandler: the default handler ends the process. Crash
        // reporters chain to the previous default handler and expect one (a null one throws an
        // NPE from inside their handler, hiding the original exception).
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            if (e != lastFatal) {  // (not already logged by the pre-handler)
                Log.e("AndroidRuntime", "FATAL EXCEPTION: " + t.getName() + "\nProcess: " + appInfoName(), e);
            }
            Process.killProcess(Process.myPid());
            System.exit(10);
        });
        installServices();
        // The window manager's natives (and the WKWebView bridge's) register when the first
        // SurfaceControl is made; apps create WebViews in onCreate, before their first window.
        try {
            new android.view.SurfaceControl.Builder().setName("andropkg:init").setBufferSize(1, 1).build().release();
        } catch (Throwable t) {
            Log.w(TAG, "SurfaceControl natives", t);
        }
        // As RuntimeInit.commonInit: the full MIME table (framework's mime.types), not libcore's
        // short built-in list (which lacks e.g. m4a, flac, webp).
        Class<?> factory = Hidden.cls("android.content.type.DefaultMimeMapFactory");
        Hidden.callStatic(Hidden.cls("libcore.content.type.MimeMap"), "setDefaultSupplier",
                (java.util.function.Supplier<Object>) () -> Hidden.callStatic(factory, "create"));
        // Likewise: java.util.logging goes to logcat, HttpURLConnection says who it is.
        java.util.logging.LogManager.getLogManager().reset();
        Hidden.newInstance(Hidden.cls("com.android.internal.logging.AndroidConfig"));
        System.setProperty("http.agent", (String) Hidden.callStatic(
                Hidden.cls("com.android.internal.os.RuntimeInit"), "getDefaultUserAgent"));
        // Views record what they draw into display lists (ThreadedRenderer), or, to compare, draw
        // it anew into each frame (Surface.lockCanvas), as for an app that asks for no acceleration.
        if (System.getenv("ANDROPKG_SOFTWARE_VIEWS") != null) {
            Hidden.setStaticField(Hidden.cls("android.view.ThreadedRenderer"), "sRendererEnabled", false);
        }
        parsePackage();
        // The app's APKs, for /proc/self/maps (ndk-libs linker.c): on Android they are mapped
        // (ART maps the dex files from them), and integrity checks find their APK there.
        try {
            StringBuilder apks = new StringBuilder(appInfo.sourceDir != null ? appInfo.sourceDir : apkPath);
            if (appInfo.splitSourceDirs != null) for (String sp : appInfo.splitSourceDirs) apks.append(':').append(sp);
            android.system.Os.setenv("ANDROPKG_APP_APKS", apks.toString(), true);
        } catch (Exception e) {
            Log.w(TAG, "ANDROPKG_APP_APKS", e);
        }
        String iconOut = System.getenv("ANDROPKG_RENDER_ICON");
        if (iconOut != null) {
            // (scripts/convert-ipa.sh: the links that the iOS app opens)
            for (String scheme : SystemIntents.ownSchemes()) Log.i(TAG, "link scheme " + scheme);
            if (!renderIcon(iconOut, 1024)) System.exit(1);
            System.exit(0);
        }
        writeLauncherMeta(System.getProperty("andropkg.metaDir"));
        if (System.getenv("ANDROPKG_PREVERIFY") != null) {
            // scripts/preverify.sh: the runtime verifies every class of the APK as its dex files
            // load, writes the vdex and exits. Only the class loader is needed: the app itself
            // would start running meanwhile (and may exit, missing its native libraries here).
            new dalvik.system.PathClassLoader(appInfo.sourceDir, ClassLoader.getSystemClassLoader().getParent());
            Log.i(TAG, "preverifying " + appInfo.sourceDir);
            while (true) {
                try {
                    Thread.sleep(60_000);
                } catch (InterruptedException e) {
                    // keep waiting for the runtime to exit
                }
            }
        }
        TouchDebug.installWhenReady();
        Log.i(TAG, "starting " + appInfo.packageName + " (" + apkPath + ")");
        // Never returns: the app's main looper takes over this thread.
        Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "main",
                (Object) new String[] {"seq=1"});
    }

    /** The iOS launcher's name and icon for this app (host-app Launcher.mm), once. */
    private static void writeLauncherMeta(String dir) {
        if (dir == null || new java.io.File(dir, "label").exists()) return;
        try {
            new java.io.File(dir).mkdirs();
            CharSequence label = appResources().getText(appInfo.labelRes, appInfo.nonLocalizedLabel);
            if (label == null || label.length() == 0) label = appInfo.packageName;
            renderIcon(dir + "/icon.png", 256);
            try (java.io.FileOutputStream f = new java.io.FileOutputStream(new java.io.File(dir, "label"))) {
                f.write(label.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "launcher name/icon", t);
        }
    }

    private static android.content.res.Resources appResources() throws Exception {
        android.content.res.AssetManager am = (android.content.res.AssetManager)
                android.content.res.AssetManager.class.getDeclaredConstructor().newInstance();
        Hidden.call(am, "addAssetPath", appInfo.sourceDir);
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        dm.setToDefaults();
        dm.densityDpi = android.util.DisplayMetrics.DENSITY_XXXHIGH;
        dm.density = dm.densityDpi / 160f;
        dm.scaledDensity = dm.density;
        android.content.res.Configuration config = new android.content.res.Configuration();
        config.densityDpi = dm.densityDpi;
        config.setLocale(java.util.Locale.getDefault());
        return new android.content.res.Resources(am, dm, config);
    }

    /**
     * The app's launcher icon as a PNG, drawn by the framework itself (adaptive and vector icons
     * included). An adaptive icon is drawn whole, background and foreground without a mask: iOS
     * applies its own.
     */
    private static boolean renderIcon(String out, final int size) {
        try {
            android.content.res.Resources res = appResources();
            int id = appInfo.icon != 0 ? appInfo.icon
                    : appInfo.logo != 0 ? appInfo.logo : android.R.drawable.sym_def_app_icon;
            android.graphics.drawable.Drawable d = res.getDrawableForDensity(id,
                    android.util.DisplayMetrics.DENSITY_XXXHIGH, null);
            android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(size, size,
                    android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            canvas.drawColor(0xFFFFFFFF);
            if (d instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                android.graphics.drawable.AdaptiveIconDrawable a = (android.graphics.drawable.AdaptiveIconDrawable) d;
                // Layers are 108dp of which the middle 72dp show: scale that part to the icon.
                int layer = size * 108 / 72, inset = (layer - size) / 2;
                for (android.graphics.drawable.Drawable part : new android.graphics.drawable.Drawable[] {
                        a.getBackground(), a.getForeground()}) {
                    if (part == null) continue;
                    part.setBounds(-inset, -inset, size + inset, size + inset);
                    part.draw(canvas);
                }
            } else {
                d.setBounds(0, 0, size, size);
                d.draw(canvas);
            }
            try (java.io.FileOutputStream f = new java.io.FileOutputStream(out)) {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, f);
            }
            Log.i(TAG, "icon -> " + out);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "rendering the icon failed", t);
            return false;
        }
    }

    private static String appInfoName() { return appInfo != null ? appInfo.packageName : "?"; }

    /** -Dandropkg.watchdog=<seconds>: then log where the main thread is (hang diagnosis). */
    private static void startWatchdog(Thread main) {
        String s = System.getProperty("andropkg.watchdog");
        if (s == null) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(Long.parseLong(s) * 1000);
            } catch (InterruptedException e) {
                return;
            }
            StringBuilder b = new StringBuilder("watchdog: main thread is at\n");
            for (StackTraceElement e : main.getStackTrace()) b.append("    at ").append(e).append('\n');
            Log.w(TAG, b.toString());
        }, "andropkg-watchdog");
        t.setDaemon(true);
        t.start();
    }

    // ---- package ----------------------------------------------------------------------

    private static void parsePackage() {
        Class<?> ppClass = Hidden.cls("android.content.pm.PackageParser");
        Object parser = Hidden.newInstance(ppClass);
        // A directory is a split package (base APK + config splits: ABI, density, languages),
        // as an app bundle installs: PackageParser parses the cluster.
        parsedPackage = Hidden.call(parser, "parsePackage", new File(apkPath), 0);
        appInfo = (ApplicationInfo) Hidden.getField(parsedPackage, "applicationInfo");
        if (new File(apkPath).isDirectory()) {
            String base = (String) Hidden.getField(parsedPackage, "baseCodePath");
            String[] splits = (String[]) Hidden.getField(parsedPackage, "splitCodePaths");
            String[] names = (String[]) Hidden.getField(parsedPackage, "splitNames");
            appInfo.sourceDir = appInfo.publicSourceDir = base;
            appInfo.splitSourceDirs = appInfo.splitPublicSourceDirs = splits;
            appInfo.splitNames = names;
            Log.i(TAG, "split package: " + new File(base).getName() + " + " + (splits == null ? 0 : splits.length)
                    + " splits " + java.util.Arrays.toString(names));
        } else {
            appInfo.sourceDir = appInfo.publicSourceDir = apkPath;
        }
        // As on a device, the app sees /data/user/0/<pkg> (credential-protected) and
        // /data/user_de/0/<pkg>; path translation maps them onto the host directory (dataDir),
        // whose iOS container path changes when the app is reinstalled. Apps store these paths.
        String hostData = dataDir;
        hostDataDir = hostData;
        try {
            android.system.Os.setenv("ANDROPKG_APP_DATA_HOST", hostData, true);
            android.system.Os.setenv("ANDROPKG_APP_DATA_PKG", appInfo.packageName, true);
            android.system.Os.setenv("ANDROPKG_TARGET_SDK", String.valueOf(appInfo.targetSdkVersion), true);
        } catch (android.system.ErrnoException e) {
            throw new RuntimeException(e);
        }
        new File(hostData).mkdirs();
        new File(hostData + "_de").mkdirs();
        dataDir = "/data/user/0/" + appInfo.packageName;
        appInfo.dataDir = dataDir;
        Hidden.setField(appInfo, "credentialProtectedDataDir", dataDir);
        Hidden.setField(appInfo, "deviceProtectedDataDir", "/data/user_de/0/" + appInfo.packageName);
        // Converted native libraries (scripts/prepare-native-libs.sh): <host data>/lib, or a
        // signed location inside the iOS app bundle (-Dandropkg.nativeLibraryDir). A host path:
        // the dynamic loader doesn't translate.
        appInfo.nativeLibraryDir = System.getProperty("andropkg.nativeLibraryDir", hostData + "/lib");
        Hidden.setField(appInfo, "primaryCpuAbi", "arm64-v8a");
        appInfo.uid = Process.myUid();
        if (appInfo.processName == null) appInfo.processName = appInfo.packageName;
        if (appInfo.metaData == null) appInfo.metaData = (android.os.Bundle) Hidden.getField(parsedPackage, "mAppMetaData");
        // keystore2's key blobs: next to the app's data, outside it (as /data/misc/keystore).
        // (debugging switch) start with an empty app-specific external storage (caches).
        if (System.getenv("ANDROPKG_TEST_CLEAR_EXTERNAL") != null) {
            deleteTree(new File("/storage/emulated/0/Android/data/" + appInfo.packageName));
            Log.i(TAG, "cleared external app storage");
        }
        if (System.getenv("ANDROPKG_TEST_NO_KEYSTORE") == null) {  // (debugging switch)
            AndroidKeyStore.install(new File(hostData + "_keystore"));
        }

        packageInfo = new PackageInfo();
        packageInfo.packageName = appInfo.packageName;
        packageInfo.applicationInfo = appInfo;
        packageInfo.versionName = (String) Hidden.getField(parsedPackage, "mVersionName");
        packageInfo.activities = activityInfos().toArray(new ActivityInfo[0]);
        packageInfo.receivers = AndroPkgSystem.<ActivityInfo>infos("receivers").toArray(new ActivityInfo[0]);
        packageInfo.providers = AndroPkgSystem.<android.content.pm.ProviderInfo>infos("providers")
                .toArray(new android.content.pm.ProviderInfo[0]);
        packageInfo.services = AndroPkgSystem.<android.content.pm.ServiceInfo>infos("services")
                .toArray(new android.content.pm.ServiceInfo[0]);
        packageInfo.versionCode = (int) Hidden.getField(parsedPackage, "mVersionCode");
        setSigningInfo(packageInfo, appInfo.sourceDir);

        if (launchActivity == null) launchActivity = findLauncherActivity();
    }

    /** PackageParser.Package components: "activities", "receivers", "providers", "services". */
    @SuppressWarnings("unchecked")
    static List<Object> components(String field) {
        return (List<Object>) Hidden.getField(parsedPackage, field);
    }

    /** The ComponentInfos of one kind, bound to the app's ApplicationInfo. */
    @SuppressWarnings("unchecked")
    static <T extends android.content.pm.ComponentInfo> List<T> infos(String field) {
        List<T> out = new java.util.ArrayList<>();
        for (Object c : components(field)) {
            T info = (T) Hidden.getField(c, "info");
            info.applicationInfo = appInfo;
            // As with PackageManager.GET_META_DATA (always on: the app's own components).
            if (info.metaData == null) info.metaData = (android.os.Bundle) Hidden.getField(c, "metaData");
            out.add(info);
        }
        return out;
    }

    static List<ActivityInfo> activityInfos() {
        return infos("activities");
    }

    @SuppressWarnings("unchecked")
    private static String findLauncherActivity() {
        List<Object> acts = (List<Object>) Hidden.getField(parsedPackage, "activities");
        for (Object a : acts) {
            for (Object filter : (List<Object>) Hidden.getField(a, "intents")) {
                android.content.IntentFilter f = (android.content.IntentFilter) filter;
                if (f.hasAction(Intent.ACTION_MAIN) && f.hasCategory(Intent.CATEGORY_LAUNCHER)) {
                    return ((ActivityInfo) Hidden.getField(a, "info")).name;
                }
            }
        }
        throw new IllegalStateException("no launcher activity in " + apkPath);
    }

    static ActivityInfo activityInfo(String className) {
        for (ActivityInfo ai : activityInfos()) {
            if (ai.name.equals(className)) return ai;
        }
        throw new IllegalArgumentException("unknown activity " + className);
    }

    // ---- services ---------------------------------------------------------------------

    static final Map<String, IBinder> services = new HashMap<>();

    private static void installServices() {
        services.put("activity", LocalService.create("android.app.IActivityManager", new ActivityManagerImpl()));
        services.put("activity_task", LocalService.create("android.app.IActivityTaskManager", new ActivityTaskManagerImpl()));
        services.put("package", LocalService.create("android.content.pm.IPackageManager", new PackageManagerImpl()));
        services.put("permissionmgr", LocalService.create("android.permission.IPermissionManager", new Object()));
        DisplayManagerImpl display = new DisplayManagerImpl();
        services.put("display", LocalService.create("android.hardware.display.IDisplayManager", display));
        services.put("window", LocalService.create("android.view.IWindowManager", new WindowManagerImpl(display)));
        services.put("input", LocalService.create("android.hardware.input.IInputManager", InputManagerImpl.INSTANCE));
        services.put("user", LocalService.create("android.os.IUserManager", new UserManagerImpl()));
        services.put("uimode", LocalService.create("android.app.IUiModeManager", new HostSettings.UiMode()));
        services.put("content", LocalService.create("android.content.IContentService", ContentServiceImpl.INSTANCE));
        services.put("locale", LocalService.create("android.app.ILocaleManager", new LocaleManagerImpl()));
        services.put("jobscheduler", LocalService.create("android.app.job.IJobScheduler", new JobSchedulerImpl()));
        services.put("notification", LocalService.create("android.app.INotificationManager", new NotificationManagerImpl()));
        services.put("mount", LocalService.create("android.os.storage.IStorageManager", new StorageManagerImpl()));
        services.put("connectivity", LocalService.create("android.net.IConnectivityManager", ConnectivityManagerImpl.INSTANCE));
        services.put("wifi", LocalService.create("android.net.wifi.IWifiManager", new ConnectivityManagerImpl.Wifi()));
        services.put("bluetooth_manager", LocalService.create("android.bluetooth.IBluetoothManager", new BluetoothImpl.Manager()));
        services.put("servicediscovery", LocalService.create("android.net.nsd.INsdManager", new NsdManagerImpl()));
        services.put("audio", LocalService.create("android.media.IAudioService", AudioServiceImpl.INSTANCE));
        services.put("speech_recognition", LocalService.create("android.speech.IRecognitionServiceManager", new Speech.Recognizers()));
        services.put("shortcut", LocalService.create("android.content.pm.IShortcutService", Shortcuts.INSTANCE));
        services.put("print", LocalService.create("android.print.IPrintManager", PrintManagerImpl.INSTANCE));
        services.put("texttospeech", LocalService.create("android.speech.tts.ITextToSpeechManager", new Speech.Voices()));
        services.put("uri_grants", LocalService.create("android.app.IUriGrantsManager", new DocumentsImpl.UriGrants()));
        services.put("media.camera", LocalService.create("android.hardware.ICameraService", CameraServiceImpl.INSTANCE));
        services.put("media_session", LocalService.create("android.media.session.ISessionManager", mediaSessions));
        services.put("media_router", LocalService.create("android.media.IMediaRouterService", MediaRouterImpl.INSTANCE));
        services.put("graphicsstats", LocalService.create("android.view.IGraphicsStats", new GraphicsStatsImpl()));
        services.put("media_metrics", LocalService.create("android.media.metrics.IMediaMetricsManager", new MediaMetricsImpl()));
        services.put("clipboard", LocalService.create("android.content.IClipboard", clipboard));
        services.put("alarm", LocalService.create("android.app.IAlarmManager", AlarmManagerImpl.INSTANCE));
        services.put("power", LocalService.create("android.os.IPowerManager", PowerImpl.INSTANCE));
        services.put("vibrator_manager", LocalService.create("android.os.IVibratorManagerService", VibratorImpl.INSTANCE));
        services.put("batteryproperties", LocalService.create("android.os.IBatteryPropertiesRegistrar", new PowerImpl.Properties()));
        services.put("batterystats", LocalService.create("com.android.internal.app.IBatteryStats", new PowerImpl.Stats()));
        services.put("deviceidle", LocalService.create("android.os.IDeviceIdleController", new PowerImpl.Idle()));
        services.put("thermalservice", LocalService.create("android.os.IThermalService", new PowerImpl.Thermal()));
        services.put("location", LocalService.create("android.location.ILocationManager", LocationManagerImpl.INSTANCE));
        services.put("auth", LocalService.create("android.hardware.biometrics.IAuthService", BiometricImpl.INSTANCE));
        services.put("fingerprint", LocalService.create("android.hardware.fingerprint.IFingerprintService",
                new BiometricImpl.Fingerprint()));
        services.put("trust", LocalService.create("android.app.trust.ITrustManager", new BiometricImpl.Trust()));
        services.put("account", LocalService.create("android.accounts.IAccountManager", new AccountManagerImpl()));
        services.put("input_method", LocalService.create("com.android.internal.view.IInputMethodManager",
                new InputMethodManagerImpl()));
        activityClientController =
                LocalService.create("android.app.IActivityClientController", new ActivityClientControllerImpl()).iface;
        // The service manager itself is in-process: no binder driver, no servicemanager daemon.
        Class<?> sm = Hidden.cls("android.os.ServiceManager");
        Object iServiceManager = LocalService.create("android.os.IServiceManager", new ServiceManagerImpl()).iface;
        Hidden.setStaticField(sm, "sServiceManager", iServiceManager);
        Hidden.callStatic(sm, "initServiceCache", services);
    }

    /** android.os.IServiceManager over the in-process registry. */
    static final class ServiceManagerImpl {
        private final java.util.Set<String> missing = new java.util.HashSet<>();

        public IBinder getService(String name) { return lookup(name); }
        public IBinder checkService(String name) { return lookup(name); }
        public boolean isDeclared(String name) { return services.containsKey(name); }
        public void addService(String name, IBinder service, boolean allowIsolated, int dumpPriority) {
            services.put(name, service);
        }

        private IBinder lookup(String name) {
            IBinder b = services.get(name);
            if (b == null && !missing.contains(name)) {
                b = DefaultServices.create(name);
                if (b != null) services.put(name, b);
                else if (missing.add(name)) Log.w(TAG, "service \"" + name + "\" not provided");
            }
            return b;
        }
    }

    /** IActivityManager: process attach + launch (what ActivityManagerService does). */
    static final class ActivityManagerImpl {
        private final SettingsProvider settings = new SettingsProvider();
        private Object settingsHolder;
        private final MediaStoreProvider mediaStore = new MediaStoreProvider();
        private Object mediaStoreHolder;

        public int checkPermission(String name, int pid, int uid) { return HostPermissions.check(name); }

        // getContentProvider(IApplicationThread, String callingPackage, String name, int userId,
        //                    boolean stable): only platform providers live outside the app.
        public synchronized Object getContentProvider(Object caller, String callingPackage, String name,
                int userId, boolean stable) {
            if (SettingsProvider.AUTHORITY.equals(name)) {
                if (settingsHolder == null) settingsHolder = settings.holder();
                return settingsHolder;
            }
            if (MediaStoreProvider.AUTHORITY.equals(name)) {
                if (mediaStoreHolder == null) mediaStoreHolder = mediaStore.holder();
                return mediaStoreHolder;
            }
            if (DocumentsImpl.AUTHORITY.equals(name)) return DocumentsImpl.holder();
            if (DownloadsProvider.AUTHORITY.equals(name)) return DownloadsProvider.holder();
            if (ContactsProvider.AUTHORITY.equals(name)) return ContactsProvider.holder();
            if (CalendarProvider.AUTHORITY.equals(name)) return CalendarProvider.holder();
            Log.w(TAG, "content provider \"" + name + "\" not provided");
            return null;
        }

        public void attachApplication(Object thread, long startSeq) {
            appThread = thread;
            HostSettings.load();
            Configuration config = WindowManagerImpl.displayConfiguration();
            Object compat = Hidden.getField(Hidden.cls("android.content.res.CompatibilityInfo"),
                    "DEFAULT_COMPATIBILITY_INFO");
            Hidden.call(thread, "bindApplication",
                    appInfo.processName, appInfo, null, null,
                    // The app's own content providers are installed in-process by bindApplication.
                    Hidden.callStatic(Hidden.cls("android.content.pm.ProviderInfoList"), "fromList",
                            infos("providers")) /* providers */, null /* testName */, null /* profiler */, null, null, null,
                    0 /* debugMode */, false, false, false, false /* persistent */,
                    config, compat, null /* services */, HostSettings.core(),
                    "unknown" /* buildSerial */, null, null, new long[0], null,
                    0L, 0L);
            // WebView without a WebView package: local content as styled text (WKWebView bridge
            // later). Installed once the application is bound: apps call
            // WebView.setDataDirectorySuffix() in attachBaseContext, before WebView may initialize.
            new android.os.Handler(android.os.Looper.getMainLooper())
                    .post(dev.andropkg.system.webview.WebViews::install);
            PowerImpl.INSTANCE.startBattery(broadcasts);
            ConnectivityManagerImpl.INSTANCE.start();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(AlarmManagerImpl.INSTANCE::start);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(DownloadsProvider::resume);
            new android.os.Handler(android.os.Looper.getMainLooper()).post(Shortcuts::start);
            if (HostApp.isShortcut()) {  // (the application is to be there first: its resources name them)
                new android.os.Handler(android.os.Looper.getMainLooper()).post(this::startFirst);
            } else {
                startFirst();
            }
        }

        private void startFirst() {
            Intent intent = HostApp.takeLink();  // (opened by a link of another iOS app)
            if (intent == null) {
                intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(new ComponentName(appInfo.packageName, launchActivity))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ActivityInfo info = activityInfo(intent.getComponent().getClassName());
            stack.start(info, intent, null, null, -1);
        }

        public void finishAttachApplication(long startSeq) {}

        // ---- services (ActiveServices) ----
        private final ActiveServices serviceManager = appServices;

        public ComponentName startService(Object caller, Intent service, String resolvedType, boolean requireForeground,
                String callingPackage, String callingFeatureId, int userId) {
            return serviceManager.start(service);
        }

        public int stopService(Object caller, Intent service, String resolvedType, int userId) {
            return serviceManager.stop(service);
        }

        public boolean stopServiceToken(ComponentName className, IBinder token, int startId) {
            return serviceManager.stopSelf(className, token, startId);
        }

        public int bindServiceInstance(Object caller, IBinder token, Intent service, String resolvedType,
                Object connection, long flags, String instanceName, String callingPackage, int userId) {
            return serviceManager.bind(service, connection, flags);
        }

        public boolean unbindService(Object connection) {
            return serviceManager.unbind(connection);
        }

        public void publishService(IBinder token, Intent intent, IBinder service) {
            serviceManager.publish(token, intent, service);
        }

        public IBinder peekService(Intent service, String resolvedType, String callingPackage) {
            return serviceManager.peek(service);
        }

        // ---- broadcasts and pending intents ----
        private final Broadcasts broadcasts = new Broadcasts();
        private final PendingIntents pendingIntents = new PendingIntents(broadcasts, serviceManager);
        {
            AndroPkgSystem.broadcasts = broadcasts;
            senders = pendingIntents;
            AlarmManagerImpl.INSTANCE.init(pendingIntents);
        }

        public Intent registerReceiverWithFeature(Object caller, String callerPackage, String featureId,
                String receiverId, Object receiver, android.content.IntentFilter filter, String permission, int userId,
                int flags) {
            return broadcasts.register(receiver, filter);
        }

        public void unregisterReceiver(Object receiver) {
            broadcasts.unregister(receiver);
        }

        public int broadcastIntentWithFeature(Object caller, String featureId, Intent intent, String resolvedType,
                Object resultTo, int resultCode, String resultData, Bundle map, String[] requiredPermissions,
                String[] excludedPermissions, String[] excludePackages, int appOp, Bundle options, boolean serialized,
                boolean sticky, int userId) {
            if (!serialized) return broadcasts.send(intent, sticky, resultTo);
            return broadcasts.sendOrdered(intent, resultTo, resultCode, resultData, map);
        }

        public void finishReceiver(IBinder who, int resultCode, String resultData, Bundle map, boolean abort, int flags) {
            broadcasts.finished(resultCode, resultData, map, abort);
        }

        public Object getIntentSenderWithFeature(int type, String packageName, String featureId, IBinder token,
                String resultWho, int requestCode, Intent[] intents, String[] resolvedTypes, int flags, Bundle options,
                int userId) {
            return pendingIntents.get(type, intents, requestCode, flags);
        }

        public int sendIntentSender(Object caller, Object target, IBinder whitelistToken, int code, Intent intent,
                String resolvedType, Object finishedReceiver, String requiredPermission, Bundle options) {
            return pendingIntents.send(target, code, intent, finishedReceiver);
        }

        public void cancelIntentSender(Object sender) { pendingIntents.cancel(sender); }
        public Intent getIntentForIntentSender(Object sender) { return pendingIntents.intentOf(sender); }
        public boolean isIntentSenderTargetedToPackage(Object sender) {
            Intent i = pendingIntents.intentOf(sender);
            return i != null && (i.getPackage() != null || i.getComponent() != null);
        }
        public Object getInfoForIntentSender(Object sender) { return pendingIntents.infoOf(sender); }
        public boolean registerIntentSenderCancelListenerEx(Object sender, Object receiver) { return true; }

        public void setServiceForeground(ComponentName className, IBinder token, int id,
                android.app.Notification notification, int flags, int foregroundServiceType) {
            Log.i(TAG, "service " + className.getShortClassName() + (id != 0 ? " in foreground" : " left foreground"));
            serviceManager.setForeground(token, id == 0 ? -1 : Math.max(foregroundServiceType, 0));
        }

        public int getForegroundServiceType(ComponentName className, IBinder token) {
            return serviceManager.foregroundType(token);
        }

        public Object getServices(int max, int flags) { return serviceManager.running(max); }

        // ---- the app's process and the phone's memory ----
        public Object getRunningAppProcesses() { return AppProcess.running(); }
        public void getMyMemoryState(ActivityManager.RunningAppProcessInfo out) { AppProcess.describe(out); }
        public void getMemoryInfo(ActivityManager.MemoryInfo out) { AppProcess.phoneMemory(out); }
        public Object getProcessMemoryInfo(int[] pids) { return AppProcess.memoryOf(pids); }

        public long[] getProcessPss(int[] pids) {
            long[] pss = new long[pids.length];
            for (int i = 0; i < pids.length; i++) {
                if (pids[i] == android.os.Process.myPid()) pss[i] = android.os.Debug.getPss();
            }
            return pss;
        }

        public int getCurrentUser$() { return 0; }
        public boolean isUserRunning(int userId, int flags) { return userId == 0; }
    }

    static void schedule(IBinder token, Object callback, Object lifecycle) {
        Object tx = Hidden.callStatic(Hidden.cls("android.app.servertransaction.ClientTransaction"),
                "obtain", appThread, token);
        if (callback != null) Hidden.call(tx, "addCallback", callback);
        if (lifecycle != null) Hidden.call(tx, "setLifecycleStateRequest", lifecycle);
        Hidden.call(appThread, "scheduleTransaction", tx);
    }

    /** Starts the app's activity for `intent`, or what stands for a system app's; an ActivityManager.START_* code. */
    static int startActivity(Intent intent, String type, IBinder resultTo, String resultWho, int requestCode) {
        boolean chooser = Intent.ACTION_CHOOSER.equals(intent.getAction());
        intent = SystemIntents.unwrapChooser(intent);
        if (chooser) type = intent.getType();  // (`type` was the chooser's own: none)
        ActivityInfo info = SystemIntents.isShare(intent) ? null : ActivityStack.resolve(intent);
        if (info != null) return stack.start(info, intent, resultTo, resultWho, requestCode);
        if (PhotoPicker.isPickIntent(intent)) {
            // Choose a photo/video from the gallery -> the iOS photo picker.
            return stack.startPicker(intent, resultTo, resultWho, requestCode) ? 0 : -92;
        }
        if (PhotoPicker.isCaptureIntent(intent)) {
            return stack.startCapture(intent, resultTo, resultWho, requestCode) ? 0 : -92;
        }
        if ("android.content.pm.action.REQUEST_PERMISSIONS".equals(intent.getAction())) {
            return stack.requestPermissions(intent, resultTo, resultWho, requestCode) ? 0 : -92;
        }
        // Links, sharing, documents -> Safari, the share sheet, Files.
        if (Speech.start(intent, resultTo, resultWho, requestCode, stack)) return 0;
        if (RingtonePicker.start(intent, resultTo, resultWho, requestCode, stack)) return 0;
        if (MinorServices.KeyChain.start(intent)) return 0;
        if (SystemIntents.start(intent, type, resultTo, resultWho, requestCode)) return 0;
        // Another installed app (an app store's "Open", getLaunchIntentForPackage): the
        // host switches to it.
        String pkg = intent.getPackage() != null ? intent.getPackage()
                : intent.getComponent() != null ? intent.getComponent().getPackageName() : null;
        java.io.File apk = pkg != null && !pkg.equals(appInfo.packageName) ? PackageInstallerImpl.apkOf(pkg) : null;
        if (apk != null) {
            java.io.File target = apk.getName().equals("base.apk") ? apk.getParentFile() : apk;
            Log.i(TAG, "open " + pkg + " (" + target + ")");
            if (HostBridge.openApp(target.getPath())) return 0;  // START_SUCCESS
        }
        String action = intent.getAction();
        if (android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action)
                || android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(action)) {
            stack.startOutside(SystemIntents.appSettings(), resultTo, resultWho, requestCode);
            return 0;
        }
        if (android.bluetooth.BluetoothAdapter.ACTION_REQUEST_ENABLE.equals(action)) {
            stack.startFlow(resultTo, resultWho, requestCode,
                    answer -> BluetoothImpl.requestEnable(on -> answer.done(on ? -1 : 0, null)));
            return 0;
        }
        // Another system settings screen (android.settings.*): Android always has the Settings
        // app, so apps open them without checking; there is none here. Started, as far as
        // the app can tell (an ActivityNotFoundException would end most of them).
        if (action != null && action.startsWith("android.settings.")) {
            Log.w(TAG, "no settings screen for " + intent + " (ignored)");
            return 0;  // START_SUCCESS
        }
        Log.w(TAG, "no activity for " + intent);
        // (A chooser with nothing to choose says so itself: it does not fail.)
        return chooser ? 0 : -92;  // ActivityManager.START_CLASS_NOT_FOUND -> ActivityNotFoundException
    }

    /** IAppTask: ActivityManager.AppTask. */
    private static final IBinder appTask = LocalService.create("android.app.IAppTask", new Object() {
        public Object getTaskInfo() { return stack.recent(); }
        public void finishAndRemoveTask() { stack.finishTask(); }
        public int startActivity(IBinder who, String callingPackage, String feature, Intent intent, String type,
                Bundle options) {
            return AndroPkgSystem.startActivity(intent, type, null, null, -1);
        }
    });

    /** IActivityTaskManager. */
    static final class ActivityTaskManagerImpl {
        /** ActivityManager.getDeviceConfigurationInfo (IActivityTaskManager on 14): a touch screen, GLES 3.0 (EAGL). */
        public android.content.pm.ConfigurationInfo getDeviceConfigurationInfo() {
            android.content.pm.ConfigurationInfo c = new android.content.pm.ConfigurationInfo();
            c.reqTouchScreen = android.content.res.Configuration.TOUCHSCREEN_FINGER;
            c.reqKeyboardType = WindowManagerImpl.displayConfiguration().keyboard;
            c.reqNavigation = android.content.res.Configuration.NAVIGATION_NONAV;
            c.reqGlEsVersion = 0x00030000;
            return c;
        }

        public Object getActivityClientController() { return activityClientController; }

        /** How large a picture of itself an app may give the overview: iOS makes its own. */
        public android.graphics.Point getAppTaskThumbnailSize() {
            int side = 192 * WindowManagerImpl.display.dpi / 160;
            return new android.graphics.Point(side, side);
        }

        // ---- the app's task ----
        public Object getTasks(int max, boolean onlyVisible, boolean keepExtras, int display) { return stack.running(max); }

        public Object getRecentTasks(int max, int flags, int userId) {
            ActivityManager.RecentTaskInfo t = max > 0 ? stack.recent() : null;
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"),
                    t == null ? new java.util.ArrayList<>() : java.util.Collections.singletonList(t));
        }

        public Object getAppTasks(String callingPackage) {
            return stack.recent() == null ? new java.util.ArrayList<IBinder>() : java.util.Collections.singletonList(appTask);
        }

        // startActivity(IApplicationThread caller, String callingPackage, String callingFeatureId,
        //     Intent intent, String resolvedType, IBinder resultTo, String resultWho, int requestCode,
        //     int flags, ProfilerInfo profilerInfo, Bundle options)
        public int startActivity(Object caller, String callingPackage, String callingFeatureId, Intent intent,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flags,
                Object profilerInfo, Bundle options) {
            return AndroPkgSystem.startActivity(intent, resolvedType, resultTo, resultWho, requestCode);
        }

        public int startActivityIntentSender(Object caller, Object target, IBinder whitelistToken, Intent fillIn,
                String resolvedType, IBinder resultTo, String resultWho, int requestCode, int flagsMask, int flagsValues,
                Bundle options) {
            return senders.start(target, fillIn, resultTo, resultWho, requestCode, flagsMask, flagsValues);
        }

        // startActivities(IApplicationThread caller, String callingPackage, String callingFeatureId,
        //     Intent[] intents, String[] resolvedTypes, IBinder resultTo, Bundle options, int userId):
        // e.g. TaskStackBuilder (parent stack + target). Started in order, bottom first.
        public int startActivities(Object caller, String callingPackage, String callingFeatureId, Intent[] intents,
                String[] resolvedTypes, IBinder resultTo, Bundle options, int userId) {
            for (Intent intent : intents) {
                int result = AndroPkgSystem.startActivity(intent, intent.getType(), resultTo, null, -1);
                if (result < 0) return result;
            }
            return 0;
        }
    }

    /** IActivityClientController: callbacks from the app's activities. */
    static final class ActivityClientControllerImpl {
        public boolean finishActivity(IBinder token, int resultCode, Intent data, int finishTask) {
            return stack.finish(token, resultCode, data);
        }

        // navigateUpTo(IBinder token, Intent destIntent, String resolvedType, int resultCode, Intent resultData)
        public boolean navigateUpTo(IBinder token, Intent dest, String resolvedType, int resultCode, Intent data) {
            return stack.navigateUpTo(token, dest, resultCode, data);
        }

        public boolean finishActivityAffinity(IBinder token) { return stack.finishAffinity(token); }
        public void finishSubActivity(IBinder token, String resultWho, int requestCode) {
            stack.finishStarted(token, resultWho, requestCode);
        }

        public ComponentName getCallingActivity(IBinder token) { return stack.caller(token); }
        public String getCallingPackage(IBinder token) {
            ComponentName c = stack.caller(token);
            return c == null ? null : c.getPackageName();
        }
        public int getLaunchedFromUid(IBinder token) {
            return stack.isRoot(token) ? -1 /* INVALID_UID */ : android.os.Process.myUid();
        }

        public boolean isTopOfTask(IBinder token) { return stack.isTop(token); }
        public boolean isActivityStartAllowedOnDisplay(int display, Intent intent, String type, int userId) { return display == 0; }
        public boolean willActivityBeVisible(IBinder token) { return stack.isShown(token); }

        // Activity.moveTaskToBack: iOS lets no app do that. It stays, as with BACK on its first
        // screen (below); told "no", apps end themselves instead.
        public boolean moveActivityTaskToBack(IBinder token, boolean nonRoot) { return nonRoot || stack.isRoot(token); }

        public int getTaskForActivity(IBinder token, boolean onlyRoot) {
            return !onlyRoot || stack.isRoot(token) ? ActivityStack.TASK : -1;
        }

        // onBackPressed(IBinder token, IRequestFinishCallback callback): Activity.onBackPressed
        // asks the system (Android 13+), for every activity. Above the root: finish it (via the
        // callback, i.e. finishAfterTransition). On the task's root, Android 12+ moves the task
        // back instead of finishing it; on iOS the app simply stays.
        // Tests: -Dandropkg.back.finishesRoot=1 finishes the root too (pre-12 behavior).
        public void onBackPressed(IBinder token, Object callback) {
            if (!stack.isRoot(token) || System.getProperty("andropkg.back.finishesRoot") != null) {
                Hidden.call(callback, "requestFinish");
            }
        }

        public void setRequestedOrientation(IBinder token, int orientation) { stack.setOrientation(token, orientation); }
        public int getRequestedOrientation(IBinder token) { return stack.getOrientation(token); }
        public void reportSizeConfigurations(IBinder token, Object buckets) { stack.setSizeBuckets(token, buckets); }

        public void activityDestroyed(IBinder token) {
            stack.destroyed(token);
            if (stack.isEmpty()) {
                Log.i(TAG, "last activity gone; app finished");
                System.exit(0);
            }
        }
    }

    /** IPackageManager: answers for the one installed package. */
    static final class PackageManagerImpl {
        // App stores install through PackageInstaller sessions (into the host's launcher).
        private final Object installer =
                LocalService.create("android.content.pm.IPackageInstaller", new PackageInstallerImpl()).iface;

        public Object getPackageInstaller() {
            return installer;
        }

        public boolean canRequestPackageInstalls(String pkg, int userId) {
            return true;
        }

        public PackageInfo getPackageInfo(String pkg, long flags, int userId) {
            if (appInfo.packageName.equals(pkg)) return packageInfo;
            if (dev.andropkg.system.webview.WebViews.PACKAGE.equals(pkg)) {
                return dev.andropkg.system.webview.WebViews.packageInfo();  // the WebView "package"
            }
            if (Speech.PACKAGE.equals(pkg)) return Speech.packageInfo();
            PackageInfo system = SystemIntents.packageInfo(pkg);  // (AppAuth looks at the browser's)
            if (system != null) return system;
            PackageInfo other = PackageInstallerImpl.packageInfo(pkg, flags);  // an app the launcher has
            if (System.getenv("ANDROPKG_LOG_PM") != null && other != null) {
                Log.i(TAG, "getPackageInfo(" + pkg + ", 0x" + Long.toHexString(flags) + "): signing="
                        + (other.signingInfo != null) + " sigs=" + (other.signatures != null));
            }
            return other;
        }

        public ApplicationInfo getApplicationInfo(String pkg, long flags, int userId) {
            if (appInfo.packageName.equals(pkg)) return appInfo;
            if (Speech.PACKAGE.equals(pkg)) return Speech.applicationInfo();
            PackageInfo pi = SystemIntents.packageInfo(pkg);
            if (pi == null) pi = PackageInstallerImpl.packageInfo(pkg, flags);
            return pi != null ? pi.applicationInfo : null;
        }

        /** This app and the ones the launcher has (an app store lists what is installed). */
        public Object getInstalledPackages(long flags, int userId) {
            java.util.List<PackageInfo> l = new java.util.ArrayList<>();
            l.add(packageInfo);
            for (PackageInfo pi : PackageInstallerImpl.installed(flags)) {
                if (!appInfo.packageName.equals(pi.packageName)) l.add(pi);
            }
            if (System.getenv("ANDROPKG_LOG_PM") != null) {
                for (PackageInfo pi : l) Log.i(TAG, "getInstalledPackages(0x" + Long.toHexString(flags) + "): " + pi.packageName
                        + " signing=" + (pi.signingInfo != null) + " sigs=" + (pi.signatures != null));
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), l);
        }

        public Object getInstalledApplications(long flags, int userId) {
            java.util.List<ApplicationInfo> l = new java.util.ArrayList<>();
            l.add(appInfo);
            for (PackageInfo pi : PackageInstallerImpl.installed(flags)) {
                if (!appInfo.packageName.equals(pi.packageName) && pi.applicationInfo != null) l.add(pi.applicationInfo);
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), l);
        }

        public ActivityInfo getActivityInfo(ComponentName c, long flags, int userId) {
            return appInfo.packageName.equals(c.getPackageName()) ? activityInfo(c.getClassName()) : null;
        }

        public android.content.pm.ProviderInfo getProviderInfo(ComponentName c, long flags, int userId) {
            return find(AndroPkgSystem.<android.content.pm.ProviderInfo>infos("providers"), c);
        }

        public android.content.pm.ServiceInfo getServiceInfo(ComponentName c, long flags, int userId) {
            return find(AndroPkgSystem.<android.content.pm.ServiceInfo>infos("services"), c);
        }

        public ActivityInfo getReceiverInfo(ComponentName c, long flags, int userId) {
            return find(AndroPkgSystem.<ActivityInfo>infos("receivers"), c);
        }

        public Object queryIntentServices(Intent intent, String type, long flags, int userId) {
            List<android.content.pm.ResolveInfo> list = query("services", intent, type);
            android.content.pm.ResolveInfo speech = Speech.resolve(intent);
            if (speech != null) list.add(speech);
            android.content.pm.ServiceInfo keys = MinorServices.KeyChain.service(intent);
            if (keys != null) {
                android.content.pm.ResolveInfo r = new android.content.pm.ResolveInfo();
                r.serviceInfo = keys;
                list.add(r);
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
        }

        public android.content.pm.ResolveInfo resolveService(Intent intent, String type, long flags, int userId) {
            List<android.content.pm.ResolveInfo> list = query("services", intent, type);
            return list.isEmpty() ? Speech.resolve(intent) : list.get(0);
        }

        public Object queryIntentReceivers(Intent intent, String type, long flags, int userId) {
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), query("receivers", intent, type));
        }

        /** The app's own services or receivers for the intent, the highest priority first. */
        @SuppressWarnings("unchecked")
        private static List<android.content.pm.ResolveInfo> query(String kind, Intent intent, String type) {
            List<android.content.pm.ResolveInfo> list = new java.util.ArrayList<>();
            Intent i = intent.getSelector() != null ? intent.getSelector() : intent;
            ComponentName c = i.getComponent();
            if (!appInfo.packageName.equals(c != null ? c.getPackageName() : i.getPackage() != null ? i.getPackage() : appInfo.packageName)) {
                return list;
            }
            for (Object component : components(kind)) {
                android.content.pm.ComponentInfo info = (android.content.pm.ComponentInfo) Hidden.getField(component, "info");
                android.content.IntentFilter filter = null;
                int match = 0;
                if (c != null) {
                    if (!info.name.equals(c.getClassName())) continue;
                } else {
                    for (Object f : (List<Object>) Hidden.getField(component, "intents")) {
                        match = ((android.content.IntentFilter) f).match(i.getAction(), type != null ? type : i.getType(),
                                i.getScheme(), i.getData(), i.getCategories(), TAG);
                        if (match < 0) continue;
                        filter = (android.content.IntentFilter) f;
                        break;
                    }
                    if (filter == null) continue;
                }
                info.applicationInfo = appInfo;
                android.content.pm.ResolveInfo r = new android.content.pm.ResolveInfo();
                if (info instanceof android.content.pm.ServiceInfo) r.serviceInfo = (android.content.pm.ServiceInfo) info;
                else r.activityInfo = (ActivityInfo) info;
                r.filter = filter;
                r.match = match;
                r.priority = filter != null ? filter.getPriority() : 0;
                r.isDefault = filter == null || filter.hasCategory(Intent.CATEGORY_DEFAULT);
                list.add(r);
            }
            list.sort((a, b) -> b.priority - a.priority);
            return list;
        }

        public android.content.pm.ProviderInfo resolveContentProvider(String authority, long flags, int userId) {
            for (android.content.pm.ProviderInfo p : AndroPkgSystem.<android.content.pm.ProviderInfo>infos("providers")) {
                if (p.authority != null && java.util.Arrays.asList(p.authority.split(";")).contains(authority)) return p;
            }
            if (DocumentsImpl.AUTHORITY.equals(authority)) return DocumentsImpl.info();
            return null;
        }

        public android.content.pm.ResolveInfo resolveIntent(Intent intent, String type, long flags, int userId) {
            ActivityInfo ai = SystemIntents.isShare(intent) ? null : ActivityStack.resolve(intent);
            if (ai == null) ai = otherAppLauncher(intent);
            if (ai == null) return SystemIntents.resolve(intent, type);
            android.content.pm.ResolveInfo ri = new android.content.pm.ResolveInfo();
            ri.activityInfo = ai;
            return ri;
        }

        /** The launcher activity of another installed app the intent names (getLaunchIntentForPackage). */
        private static ActivityInfo otherAppLauncher(Intent intent) {
            String pkg = intent.getPackage() != null ? intent.getPackage()
                    : intent.getComponent() != null ? intent.getComponent().getPackageName() : null;
            if (pkg == null || appInfo.packageName.equals(pkg) || !PackageInstallerImpl.isLauncherQuery(intent)) return null;
            return PackageInstallerImpl.launcherActivity(pkg);
        }

        public Object queryIntentActivities(Intent intent, String type, long flags, int userId) {
            List<android.content.pm.ResolveInfo> list = new java.util.ArrayList<>();
            android.content.pm.ResolveInfo ri = resolveIntent(intent, type, flags, userId);
            if (ri != null) list.add(ri);
            // (The app has links of its own on the web: a browser takes them too.)
            if (ri != null && ri.activityInfo.packageName.equals(appInfo.packageName) && SystemIntents.isBrowserLink(intent)) {
                list.add(SystemIntents.resolve(intent, type));
            }
            // All launchable apps (no package named): the ones the launcher has too.
            if (intent.getPackage() == null && intent.getComponent() == null && PackageInstallerImpl.isLauncherQuery(intent)) {
                for (PackageInfo pi : PackageInstallerImpl.installed(0)) {
                    if (appInfo.packageName.equals(pi.packageName)) continue;
                    ActivityInfo ai = PackageInstallerImpl.launcherActivity(pi.packageName);
                    if (ai == null) continue;
                    android.content.pm.ResolveInfo r = new android.content.pm.ResolveInfo();
                    r.activityInfo = ai;
                    list.add(r);
                }
            }
            if (System.getenv("ANDROPKG_LOG_PM") != null) Log.i(TAG, "queryIntentActivities(" + intent + "): " + list.size());
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
        }

        /** Only documents providers are looked for (DocumentsContract.isDocumentUri): Files' and the app's own. */
        public Object queryIntentContentProviders(Intent intent, String type, long flags, int userId) {
            List<android.content.pm.ResolveInfo> list = new java.util.ArrayList<>();
            if (android.provider.DocumentsContract.PROVIDER_INTERFACE.equals(intent.getAction())) {
                list.add(DocumentsImpl.resolveInfo());
                for (android.content.pm.ProviderInfo p : AndroPkgSystem.<android.content.pm.ProviderInfo>infos("providers")) {
                    if (!"android.permission.MANAGE_DOCUMENTS".equals(p.readPermission)) continue;
                    android.content.pm.ResolveInfo ri = new android.content.pm.ResolveInfo();
                    ri.providerInfo = p;
                    list.add(ri);
                }
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
        }

        public String getPermissionControllerPackageName() { return "com.android.permissioncontroller"; }

        /** (Of an app that cannot be started: one that fails when it is sent.) */
        public android.content.IntentSender getLaunchIntentSenderForPackage(String pkg, String caller, String feature, int userId) {
            android.content.Context app = SystemIntents.app();
            Intent i = app.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) {
                i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
                        .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            return android.app.PendingIntent.getActivity(app, 1, i,
                    android.app.PendingIntent.FLAG_ONE_SHOT | android.app.PendingIntent.FLAG_IMMUTABLE).getIntentSender();
        }

        public int getComponentEnabledSetting(ComponentName c, int userId) { return 0; }
        public int getApplicationEnabledSetting(String pkg, int userId) { return 0; }
        public String getInstallerPackageName(String pkg) {
            return appInfo.packageName.equals(pkg) ? null : PackageInstallerImpl.installerOf(pkg);
        }

        /** Who installed it: a store for the apps it installed; this app itself was sideloaded. */
        public Object getInstallSourceInfo(String pkg, int userId) {
            if (!appInfo.packageName.equals(pkg) && PackageInstallerImpl.apkOf(pkg) == null) return null;
            return PackageInstallerImpl.installSource(
                    appInfo.packageName.equals(pkg) ? null : PackageInstallerImpl.installerOf(pkg));
        }
        public int getPackageUid(String pkg, long flags, int userId) {
            return appInfo.packageName.equals(pkg) ? appInfo.uid : -1;
        }
        public String[] getPackagesForUid(int uid) { return new String[] {appInfo.packageName}; }
        public String getNameForUid(int uid) { return uid == appInfo.uid ? appInfo.packageName : null; }
        public String[] getNamesForUids(int[] uids) {
            String[] names = new String[uids.length];
            for (int i = 0; i < uids.length; i++) names[i] = getNameForUid(uids[i]);
            return names;
        }
        public int getTargetSdkVersion(String pkg) { return appInfo.packageName.equals(pkg) ? appInfo.targetSdkVersion : -1; }

        private static <T extends android.content.pm.ComponentInfo> T find(List<T> list, ComponentName c) {
            if (!appInfo.packageName.equals(c.getPackageName())) return null;
            for (T i : list) {
                if (i.name.equals(c.getClassName())) return i;
            }
            return null;
        }

        public int checkPermission(String name, String pkg, int userId) { return HostPermissions.check(name); }
        public int checkUidPermission(String name, int uid) { return HostPermissions.check(name); }

        public boolean hasSystemFeature(String name, int version) { return SystemFeatures.has(name); }
        public Object getSystemAvailableFeatures() { return SystemFeatures.list(); }

        public boolean isSafeMode() { return false; }
    }
}
