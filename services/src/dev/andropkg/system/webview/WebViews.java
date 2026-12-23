package dev.andropkg.system.webview;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.ServiceWorkerWebSettings;
import android.webkit.TracingConfig;
import android.webkit.TracingController;
import android.webkit.WebIconDatabase;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewDatabase;
import dev.andropkg.system.Hidden;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * andropkg's WebView "package": the WebViewFactoryProvider that gives apps a WebView on WKWebView
 * ({@link WkWebView}) and the objects that all of them share. WebViewFactoryProvider,
 * WebViewProvider and its delegates are hidden interfaces, so they are implemented with
 * java.lang.reflect.Proxy; anything not handled returns a default.
 */
public final class WebViews {
    private static final String TAG = "andropkg-webview";
    static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 14; andropkg) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Version/4.0 Chrome/142.0.0.0 Mobile Safari/537.36";

    /** The WebView package apps see (androidx.webkit's getCurrentWebViewPackage, PackageManager). */
    public static final String PACKAGE = "com.google.android.webview";
    private static PackageInfo packageInfo;

    private WebViews() {}

    /**
     * Android System WebView, as recent as the engine behind it (WKWebView): apps refuse to show
     * web content, or send the user to "update WebView", when there is no WebView package.
     */
    public static synchronized PackageInfo packageInfo() {
        if (packageInfo == null) {
            PackageInfo pi = new PackageInfo();
            pi.packageName = PACKAGE;
            pi.versionName = "142.0.7444.171";
            pi.setLongVersionCode(744417133L);
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = PACKAGE;
            ai.enabled = true;
            ai.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
            ai.targetSdkVersion = 35;
            ai.minSdkVersion = 29;
            pi.applicationInfo = ai;
            packageInfo = pi;
        }
        return packageInfo;
    }

    /** Makes WebViewFactory return andropkg's provider (no WebView package is needed). */
    public static void install() {
        try {
            ClassLoader loader = WebView.class.getClassLoader();
            Class<?> factoryIface = Class.forName("android.webkit.WebViewFactoryProvider", false, loader);
            Class<?> staticsIface = Class.forName("android.webkit.WebViewFactoryProvider$Statics", false, loader);
            Object statics = Proxy.newProxyInstance(loader, new Class<?>[] {staticsIface}, (p, m, a) -> {
                switch (m.getName()) {
                    case "getDefaultUserAgent": return USER_AGENT;
                    case "getSafeBrowsingPrivacyPolicyUrl": return Uri.parse("about:blank");
                    case "parseFileChooserResult": return chosen((int) a[0], (android.content.Intent) a[1]);
                    case "clearClientCertPreferences": if (a[0] != null) ((Runnable) a[0]).run(); return null;
                    default: return defaultFor(m);
                }
            });
            CookieManager cookies = new Cookies();
            Map<String, Object> shared = new HashMap<>();
            shared.put("getStatics", statics);
            shared.put("getCookieManager", cookies);
            shared.put("getWebViewClassLoader", WebViews.class.getClassLoader());
            shared.put("getWebStorage", new Storage());
            // (The base class does nothing: what a site may know is asked for each time.)
            shared.put("getGeolocationPermissions", Hidden.newInstance(Hidden.cls("android.webkit.GeolocationPermissions")));
            shared.put("getWebViewDatabase", new Passwords());
            shared.put("getServiceWorkerController", new ServiceWorkers());
            shared.put("getTracingController", new Tracing());
            shared.put("getWebIconDatabase", new Icons());
            Object factory = Proxy.newProxyInstance(loader, new Class<?>[] {factoryIface}, (p, m, a) -> {
                if (m.getName().equals("createWebView")) return new WkWebView((WebView) a[0], a[1]).provider;
                Object o = shared.get(m.getName());
                return o != null ? o : defaultFor(m);
            });
            Class<?> webViewFactory = Class.forName("android.webkit.WebViewFactory", true, loader);
            Hidden.setStaticField(webViewFactory, "sProviderInstance", factory);
            // WebView.getCurrentWebViewPackage() returns what WebViewFactory loaded.
            Hidden.setStaticField(webViewFactory, "sPackageInfo", packageInfo());
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "WebView provider not installed", e);
        }
    }

    /** WebChromeClient.FileChooserParams.parseResult. */
    private static Uri[] chosen(int resultCode, android.content.Intent data) {
        if (resultCode != android.app.Activity.RESULT_OK || data == null) return null;
        android.content.ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            Uri[] all = new Uri[clip.getItemCount()];
            for (int i = 0; i < all.length; i++) all[i] = clip.getItemAt(i).getUri();
            return all;
        }
        return data.getData() != null ? new Uri[] {data.getData()} : null;
    }

    static Object defaultFor(Method m) {
        Class<?> t = m.getReturnType();
        if (!t.isPrimitive() || t == void.class) return null;
        if (t == boolean.class) return false;
        if (t == int.class) return 0;
        if (t == long.class) return 0L;
        if (t == float.class) return 0f;
        if (t == double.class) return 0.0;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        return (char) 0;
    }

    /** What pages have stored, in WebKit's data store. */
    private static final class Storage extends WebStorage {
        @Override public void deleteAllData() { WkWebView.nativeClear(2); }
    }

    /** User names and passwords for HTTP authentication, in memory. */
    static final class Passwords extends WebViewDatabase {
        private static final Map<String, String[]> ALL = new HashMap<>();

        static void set(String host, String realm, String user, String password) {
            synchronized (ALL) { ALL.put(host + "\n" + realm, new String[] {user, password}); }
        }

        static String[] get(String host, String realm) {
            synchronized (ALL) { return ALL.get(host + "\n" + realm); }
        }

        @Override public boolean hasUsernamePassword() { return false; }
        @Override public void clearUsernamePassword() {}
        @Override public boolean hasHttpAuthUsernamePassword() { synchronized (ALL) { return !ALL.isEmpty(); } }
        @Override public void clearHttpAuthUsernamePassword() { synchronized (ALL) { ALL.clear(); } }
        @Override public void setHttpAuthUsernamePassword(String h, String r, String u, String p) { set(h, r, u, p); }
        @Override public String[] getHttpAuthUsernamePassword(String host, String realm) { return get(host, realm); }
        @Override public boolean hasFormData() { return false; }
        @Override public void clearFormData() {}
    }

    /** (Service workers run in WebKit; their requests aren't offered to the app.) */
    private static final class ServiceWorkers extends ServiceWorkerController {
        private final ServiceWorkerWebSettings settings = new ServiceWorkerWebSettings() {
            private int cacheMode = android.webkit.WebSettings.LOAD_DEFAULT;
            private boolean content = true, file, noNetwork;
            @Override public void setCacheMode(int mode) { cacheMode = mode; }
            @Override public int getCacheMode() { return cacheMode; }
            @Override public void setAllowContentAccess(boolean allow) { content = allow; }
            @Override public boolean getAllowContentAccess() { return content; }
            @Override public void setAllowFileAccess(boolean allow) { file = allow; }
            @Override public boolean getAllowFileAccess() { return file; }
            @Override public void setBlockNetworkLoads(boolean flag) { noNetwork = flag; }
            @Override public boolean getBlockNetworkLoads() { return noNetwork; }
        };

        @Override public ServiceWorkerWebSettings getServiceWorkerWebSettings() { return settings; }
        @Override public void setServiceWorkerClient(ServiceWorkerClient client) {}
    }

    private static final class Tracing extends TracingController {
        @Override public void start(TracingConfig config) {}
        @Override public boolean stop(OutputStream out, Executor executor) { return false; }
        @Override public boolean isTracing() { return false; }
    }

    private static final class Icons extends WebIconDatabase {
        @Override public void open(String path) {}
        @Override public void close() {}
        @Override public void removeAllIcons() {}
        @Override public void requestIconForPageUrl(String url, IconListener listener) {}
        @Override public void retainIconForPageUrl(String url) {}
        @Override public void releaseIconForPageUrl(String url) {}
    }
}
