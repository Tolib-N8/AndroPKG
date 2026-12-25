package dev.andropkg.system.webview;

import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Picture;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Message;
import android.os.ParcelFileDescriptor;
import android.print.PageRange;
import android.print.PrintAttributes;
import android.print.PrintDocumentAdapter;
import android.print.PrintDocumentInfo;
import android.security.NetworkSecurityPolicy;
import android.util.Base64;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.textclassifier.TextClassifier;
import android.webkit.ConsoleMessage;
import android.webkit.DownloadListener;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.andropkg.system.Hidden;
import java.io.ByteArrayInputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * android.webkit.WebView on WKWebView (natives in runtime/webview/). The web content is a real
 * WKWebView in this view's rectangle: WebKit draws it and takes its touches and keyboard. This
 * WebViewProvider keeps that rectangle in step with the view (layout, scrolling, visibility),
 * forwards the API, and turns WebKit's events into WebViewClient / WebChromeClient calls.
 *
 * WebKit loads pages itself, unless the app has something to say about what they load: files of
 * the APK, or a client that overrides shouldInterceptRequest. Then every request comes here first
 * ({@link WebContent}). That can't change in a WKWebView, so it is made with the first page (and
 * again, with an empty history, if a later one needs it).
 */
public final class WkWebView implements InvocationHandler {
    private static final String TAG = "andropkg-webview";

    private native long nativeCreate(boolean own, boolean mediaNeedsGesture);
    private native void nativeAdopt(long h);
    private static native void nativeDestroy(long h);
    private static native void nativePlace(long h, int place, int[] at, float alpha, long window, int[] covers);
    private static native boolean nativeTouched(long h);
    private static native void nativeUntouch(long h);
    private static native int[] nativePicture(long h, int w, int hgt);
    private static native byte[] nativePdf(long h, float width, float height, float left, float top, float right, float bottom);
    private static native void nativeLoad(long h, String url, String method, String[] headers, byte[] body, int cacheMode);
    private static native void nativeLoadData(long h, byte[] data, String mime, String encoding, String base, boolean errorPage);
    private static native void nativeEvaluate(long h, String script, int callback);
    private static native void nativeEvaluateIn(long handle, String frame, String script);
    private static native void nativeSetScripts(long h, String[] scripts);
    private static native void nativeCommand(long h, int command, int n);
    private static native long nativeSteps(long h);
    private static native String[] nativeHistory(long h);
    private static native byte[] nativeState(long h, byte[] state);
    private static native void nativeSettings(long h, int flags, int smallestFont, int textZoom, String userAgent);
    private static native void nativeSetBackground(long h, int argb);
    private static native void nativeScrollTo(long h, int x, int y);
    private static native float nativeZoom(long h, float factor);
    private static native void nativeFind(long h, String text, boolean forward);
    private static native void nativeAnswer(long h, long question, int code, String a, String b);
    // web_content.mm
    static native boolean nativeRespond(long task, int status, String mime, String encoding, long length, String[] headers);
    static native boolean nativeData(long task, byte[] data, int n);
    static native void nativeFinish(long task, int error);
    static native void nativeNetwork(long task);
    static native boolean nativeSetCookie(String url, String value);
    static native String nativeGetCookie(String url);
    static native boolean nativeHasCookies();
    static native boolean nativeRemoveCookies(boolean session);
    static native void nativeCookiePolicy(boolean accept, boolean thirdParty);
    static native void nativeClear(int what);

    // nativeCommand
    private static final int GO = 0, RELOAD = 1, STOP = 2, FOCUS = 3, FORGET = 4, SUSPEND = 5;
    // onEvent (the same numbers in webview_internal.h)
    private static final int STARTED = 1, COMMITTED = 2, FINISHED = 3, PROGRESS = 4, TITLE = 5, URL = 6, ERROR = 7,
            HTTP_ERROR = 8, DOWNLOAD = 9, SAME_DOCUMENT = 10, WINDOW = 11, CLOSE = 12, CRASHED = 13, SCROLL = 14,
            PAGE = 15, EVALUATED = 16, FOUND = 17, NAVIGATE = 18, JS_CALL = 19, ALERT = 20, CONFIRM = 21, PROMPT = 22,
            UNLOAD = 23, AUTH = 24, SSL = 25, PERMISSION = 26, LOCATION = 27;

    private final WebView view;
    private final Object access;  // WebView.PrivateAccess
    final Object provider;
    private final Object viewDelegate;
    private final Object scrollDelegate;
    final Settings settings;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private static Handler bridge;  // objects of addJavascriptInterface are called on one thread, with a Looper

    private volatile long handle;  // 0: none yet
    private boolean own;           // requests come here first
    private boolean destroyed;
    private volatile WebViewClient client;  // null: the app has none
    private WebChromeClient chrome;
    private DownloadListener downloads;
    private WebView.FindListener finds;
    private TextClassifier classifier;
    @SuppressWarnings("deprecation") private WebView.PictureListener pictures;
    private volatile String url, original, title;
    private volatile int progress = 100;
    private String dataUrl, dataBase;      // of the page given with loadData...: what it is called, and what the client is told
    private String started;                // the page that is loading, as told to the client
    private int loads;                     // counted: is the app loading something else since?
    private int background = 0xffffffff;
    private int webX, webY;                // where the page is scrolled to, in pixels
    private int pageWidth, pageHeight;     // of the page, in its own pixels
    private boolean fixedHeight = true;    // by the layout, not as high as the page
    private String finding;
    private final Map<String, Object> interfaces = new LinkedHashMap<>();
    private final Map<Integer, ValueCallback<String>> evaluations = new HashMap<>();
    private int lastEvaluation;
    private final Placement placement;
    private boolean hole;                  // the view was asked to draw one
    private final PageTouches touches;
    final Messages messages = new Messages(this);
    private final Map<Object, String> documentScripts = new LinkedHashMap<>();  // androidx.webkit's
    private boolean focusing;
    private final ViewTreeObserver.OnPreDrawListener preDraw = () -> {
        updateFrame();
        return true;
    };
    private final ViewTreeObserver.OnScrollChangedListener scrolled = this::updateFrame;
    private final Runnable applySettings = this::applySettings;

    WkWebView(WebView view, Object access) {
        this.view = view;
        this.access = access;
        placement = new Placement(view);
        touches = new PageTouches(this, view);
        settings = new Settings(view.getContext().getApplicationInfo().targetSdkVersion, this::settingsChanged);
        ClassLoader loader = WebView.class.getClassLoader();
        provider = proxy(loader, "android.webkit.WebViewProvider");
        viewDelegate = proxy(loader, "android.webkit.WebViewProvider$ViewDelegate");
        scrollDelegate = proxy(loader, "android.webkit.WebViewProvider$ScrollDelegate");
    }

    private void settingsChanged() {
        ui.removeCallbacks(applySettings);
        ui.post(applySettings);
    }

    private Object proxy(ClassLoader loader, String iface) {
        return Proxy.newProxyInstance(loader, new Class<?>[] {Hidden.cls(iface)}, this);
    }

    Context context() { return view.getContext(); }

    static WkWebView of(WebView view) {
        return (WkWebView) Proxy.getInvocationHandler(Hidden.call(view, "getWebViewProvider"));
    }

    @Override
    @SuppressWarnings({"unchecked", "deprecation"})
    public Object invoke(Object proxy, Method m, Object[] a) {
        switch (m.getName()) {
            // WebViewProvider
            case "init":
                view.setWillNotDraw(false);
                view.setFocusable(true);
                view.setFocusableInTouchMode(true);
                return null;
            case "getViewDelegate": return viewDelegate;
            case "getScrollDelegate": return scrollDelegate;
            case "getSettings": return settings;
            case "setWebViewClient": client = (WebViewClient) a[0]; return null;
            case "getWebViewClient": return client();
            case "setWebChromeClient": chrome = (WebChromeClient) a[0]; settingsChanged(); return null;
            case "getWebChromeClient": return chrome;
            case "setDownloadListener": downloads = (DownloadListener) a[0]; settingsChanged(); return null;
            case "setTextClassifier": classifier = (TextClassifier) a[0]; return null;
            case "getTextClassifier": return classifier != null ? classifier : TextClassifier.NO_OP;
            case "setFindListener": finds = (WebView.FindListener) a[0]; return null;
            case "setPictureListener": pictures = (WebView.PictureListener) a[0]; return null;
            case "loadUrl": load((String) a[0], "GET", a.length > 1 ? (Map<String, String>) a[1] : null, null); return null;
            case "postUrl":
                load((String) a[0], "POST", Collections.singletonMap("Content-Type", "application/x-www-form-urlencoded"), (byte[]) a[1]);
                return null;
            case "loadData": loadData((String) a[0], (String) a[1], (String) a[2]); return null;
            case "loadDataWithBaseURL": loadData((String) a[0], (String) a[1], (String) a[2], (String) a[3], (String) a[4]); return null;
            case "evaluateJavaScript": case "evaluateJavascript": evaluate((String) a[0], (ValueCallback<String>) a[1]); return null;
            case "addJavascriptInterface":
                if (a[0] == null || a[1] == null) return null;
                synchronized (interfaces) { interfaces.put((String) a[1], a[0]); }
                setScripts();
                return null;
            case "removeJavascriptInterface":
                synchronized (interfaces) { interfaces.remove((String) a[0]); }
                setScripts();
                return null;
            case "reload": command(RELOAD, 0); return null;
            case "stopLoading": command(STOP, 0); return null;
            case "goBack": command(GO, -1); return null;
            case "goForward": command(GO, 1); return null;
            case "goBackOrForward": command(GO, (int) a[0]); return null;
            case "canGoBack": return canGo(-1);
            case "canGoForward": return canGo(1);
            case "canGoBackOrForward": return canGo((int) a[0]);
            case "clearHistory": command(FORGET, 0); return null;
            case "copyBackForwardList": return new History(handle == 0 ? new String[0] : nativeHistory(handle), back());
            case "saveState": return saveState((Bundle) a[0]);
            case "restoreState": return restoreState((Bundle) a[0]);
            case "getUrl": return url;
            case "getOriginalUrl": return original != null ? original : url;
            case "getTitle": return title;
            case "getProgress": return progress;
            case "getContentHeight": return pageHeight > 0 ? pageHeight : Math.round(view.getHeight() / density());
            case "getContentWidth": return pageWidth > 0 ? pageWidth : Math.round(view.getWidth() / density());
            case "getScale": return density() * zoom(1);
            case "zoomIn": return zoom(1) != zoom(1.25f);
            case "zoomOut": return zoom(1) != zoom(0.8f);
            case "zoomBy": zoom((float) a[0]); return null;
            case "canZoomIn": case "canZoomOut": return settings.supportZoom();
            case "pageUp": return page((boolean) a[0], -1);
            case "pageDown": return page((boolean) a[0], 1);
            case "flingScroll": view.scrollBy((int) a[0] / 4, (int) a[1] / 4); return null;
            case "findAll": case "findAllAsync": find((String) a[0], true); return m.getReturnType() == int.class ? (Object) 0 : null;
            case "findNext": if (finding != null) find(finding, (boolean) a[0]); return null;
            case "clearMatches": finding = null; evaluate("getSelection().removeAllRanges()", null); return null;
            case "clearCache": nativeClear(1); return null;
            case "onPause": command(SUSPEND, 1); return null;
            case "onResume": command(SUSPEND, 0); return null;
            case "getHitTestResult": return touches.result();
            case "requestFocusNodeHref": touches.tell((Message) a[0], false); return null;
            case "requestImageRef": touches.tell((Message) a[0], true); return null;
            case "capturePicture": return picture();
            case "getHttpAuthUsernamePassword": return WebViews.Passwords.get((String) a[0], (String) a[1]);
            case "setHttpAuthUsernamePassword": WebViews.Passwords.set((String) a[0], (String) a[1], (String) a[2], (String) a[3]); return null;
            case "insertVisualStateCallback":
                evaluate("1", r -> ((WebView.VisualStateCallback) a[1]).onComplete((long) a[0]));
                return null;
            case "createPrintDocumentAdapter": return new Printed((String) a[0]);
            case "documentHasImages":
                evaluate("document.images.length>0", r -> {
                    ((Message) a[0]).arg1 = "true".equals(r) ? 1 : 0;
                    ((Message) a[0]).sendToTarget();
                });
                return null;
            case "postMessageToMainFrame":
                messages.post(((android.webkit.WebMessage) a[0]).getData(), ((android.webkit.WebMessage) a[0]).getPorts(), (Uri) a[1]);
                return null;
            case "createWebMessageChannel": return Messages.channel();
            case "destroy": destroy(); return null;
            case "requestFocus":
                if (!focusing) command(FOCUS, 0);
                return superOrDefault(m, a);
            // ViewDelegate
            case "onMeasure": measure((int) a[0], (int) a[1]); return null;
            case "onAttachedToWindow":
                view.getViewTreeObserver().addOnPreDrawListener(preDraw);
                view.getViewTreeObserver().addOnScrollChangedListener(scrolled);
                updateFrame();
                return superOrDefault(m, a);
            case "onDetachedFromWindow":
                view.getViewTreeObserver().removeOnPreDrawListener(preDraw);
                view.getViewTreeObserver().removeOnScrollChangedListener(scrolled);
                hide();
                return superOrDefault(m, a);
            case "onScrollChanged":  // by the app (or by the page: then it is there already)
                if ((int) a[0] != webX || (int) a[1] != webY) {
                    webX = (int) a[0];
                    webY = (int) a[1];
                    if (handle != 0) nativeScrollTo(handle, webX, webY);
                }
                updateFrame();
                return superOrDefault(m, a);
            case "onConfigurationChanged": applySettings(); return superOrDefault(m, a);
            case "onVisibilityChanged": case "onWindowVisibilityChanged": case "onSizeChanged":
                updateFrame();
                return superOrDefault(m, a);
            case "onDraw": draw((Canvas) a[0]); return null;
            case "onTouchEvent": {
                MotionEvent e = (MotionEvent) a[0];
                return touches.event(e, e.getActionMasked() != MotionEvent.ACTION_CANCEL && handle != 0 && nativeTouched(handle));
            }
            case "setLayerType":  // (often asked for: the page has no use for a layer, and none lets it be seen)
                Hidden.setField(view, "mLayerType", View.LAYER_TYPE_NONE);
                return null;
            case "setBackgroundColor":
                background = (int) a[0];
                updateFrame();
                view.invalidate();
                return null;
            // ScrollDelegate
            case "computeVerticalScrollRange": return Math.max(Math.round(pageHeight * density()), view.getHeight());
            case "computeVerticalScrollOffset": return webY;
            case "computeVerticalScrollExtent": return view.getHeight();
            case "computeHorizontalScrollRange": return Math.max(Math.round(pageWidth * density()), view.getWidth());
            case "computeHorizontalScrollOffset": return webX;
            case "toString": return "andropkg WkWebView";
            case "hashCode": return System.identityHashCode(proxy);
            case "equals": return proxy == a[0];
            default: return superOrDefault(m, a);
        }
    }

    /** The page for the print manager. (The number of pages is not known before it is written; nor in Chromium.) */
    private final class Printed extends PrintDocumentAdapter {
        private final String name;
        private PrintAttributes attributes;

        Printed(String name) { this.name = name; }

        private float points(int mils) { return mils / 1000f * 72; }

        @Override public void onLayout(PrintAttributes before, PrintAttributes now, CancellationSignal cancel,
                LayoutResultCallback callback, Bundle extras) {
            attributes = now;
            callback.onLayoutFinished(new PrintDocumentInfo.Builder(name).build(), !now.equals(before));
        }

        @Override public void onWrite(PageRange[] pages, ParcelFileDescriptor to, CancellationSignal cancel,
                WriteResultCallback callback) {
            final long h = handle;
            PrintAttributes.MediaSize paper = attributes.getMediaSize();
            PrintAttributes.Margins m = attributes.getMinMargins();
            new Thread(() -> {
                byte[] pdf = h == 0 || destroyed ? null : nativePdf(h, points(paper.getWidthMils()), points(paper.getHeightMils()),
                        points(m.getLeftMils()), points(m.getTopMils()), points(m.getRightMils()), points(m.getBottomMils()));
                try {
                    if (pdf == null) throw new java.io.IOException("no PDF of the page");
                    // (The caller closes the file.)
                    new java.io.FileOutputStream(to.getFileDescriptor()).write(pdf);
                    callback.onWriteFinished(new PageRange[] {PageRange.ALL_PAGES});
                } catch (java.io.IOException e) {
                    Log.w(TAG, "print", e);
                    callback.onWriteFailed(null);
                }
            }, "webview-print").start();
        }
    }

    /** What Chromium does for the View methods it doesn't change: WebView.PrivateAccess.super_X. */
    private Object superOrDefault(Method m, Object[] a) {
        try {
            Method sup = access.getClass().getMethod("super_" + m.getName(), m.getParameterTypes());
            return sup.invoke(access, a);
        } catch (NoSuchMethodException e) {
            return WebViews.defaultFor(m);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    WebView view() { return view; }
    WebChromeClient chrome() { return chrome; }

    WebViewClient client() {
        WebViewClient c = client;
        return c != null ? c : new WebViewClient();
    }

    private float density() { return view.getResources().getDisplayMetrics().density; }

    static String brief(String u) { return u == null ? null : u.length() > 160 ? u.substring(0, 160) + "..." : u; }

    /** Whether the app's class has a method of its own instead of `base`'s. */
    private static boolean overrides(Object o, Class<?> base, String name, Class<?>... types) {
        try {
            return o != null && o.getClass().getMethod(name, types).getDeclaringClass() != base;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    // ---- the WKWebView ------------------------------------------------------------------

    /** There is one, for pages that need `own` (see above). False: destroyed. */
    private boolean prepare(boolean needsOwn) {
        if (destroyed) return false;
        if (handle == 0 || (needsOwn && !own)) {
            if (handle != 0) nativeDestroy(handle);
            own = needsOwn;
            handle = nativeCreate(own, settings.getMediaPlaybackRequiresUserGesture());
            made();
        }
        applySettings();
        return true;
    }

    private void made() {
        setScripts();
        placement.place = -1;
        updateFrame();
        view.invalidate();
    }

    private void applySettings() {
        if (handle == 0) return;
        int flags = (settings.getJavaScriptEnabled() ? 1 : 0)
                | (settings.getJavaScriptCanOpenWindowsAutomatically() ? 2 : 0)
                | (settings.supportMultipleWindows() ? 4 : 0)
                | (settings.getLoadsImagesAutomatically() && !settings.getBlockNetworkImage() ? 8 : 0)
                | (zoomable() ? 16 : 0)
                | (dark() ? 32 : 0)
                | (settings.getAllowFileAccessFromFileURLs() ? 64 : 0)
                | (overrides(chrome, WebChromeClient.class, "onShowCustomView", View.class, WebChromeClient.CustomViewCallback.class) ? 128 : 0)
                | (downloads != null ? 256 : 0);
        nativeSettings(handle, flags, settings.getMinimumFontSize(), settings.getTextZoom(), settings.getUserAgentString());
        setScripts();
    }

    private boolean zoomable() { return settings.supportZoom() && settings.getBuiltInZoomControls(); }

    /** prefers-color-scheme: dark in a dark app (one whose theme isn't light), when the system is. */
    private boolean dark() {
        int night = view.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        if (night != Configuration.UI_MODE_NIGHT_YES) return false;
        TypedArray t = view.getContext().getTheme().obtainStyledAttributes(new int[] {android.R.attr.isLightTheme});
        try {
            return !t.getBoolean(0, true);
        } finally {
            t.recycle();
        }
    }

    private String[] lastScripts;
    private long lastScriptsHandle;

    /** Runs in every document from these origins (all: "*") before its own scripts. */
    Object addDocumentScript(String script, List<String> rules) {
        Object key = new Object();
        documentScripts.put(key, rules.contains("*") ? script
                : "if(window.__andropkg&&__andropkg.match(" + new org.json.JSONArray(rules) + ")){" + script + "\n}");
        setScripts();
        return key;
    }

    void removeDocumentScript(Object key) {
        if (documentScripts.remove(key) != null) setScripts();
    }

    void setScripts() {
        if (handle == 0) return;
        List<String> all = new ArrayList<>();
        all.add(PageScripts.MESSAGES);
        all.add(PageScripts.PAGE);
        all.add(PageScripts.viewport(settings.getUseWideViewPort(), zoomable(), settings.getTextZoom()));
        synchronized (interfaces) {
            for (Map.Entry<String, Object> e : interfaces.entrySet()) all.add(PageScripts.forInterface(e.getKey(), e.getValue()));
        }
        messages.addScripts(all);
        all.addAll(documentScripts.values());
        String[] scripts = all.toArray(new String[0]);
        if (handle == lastScriptsHandle && Arrays.equals(scripts, lastScripts)) return;
        lastScriptsHandle = handle;
        lastScripts = scripts;
        nativeSetScripts(handle, scripts);
    }

    private void destroy() {
        destroyed = true;
        if (handle == 0) return;
        long h = handle;
        handle = 0;
        nativeDestroy(h);
    }

    private void updateFrame() {
        if (handle == 0 || !placement.update(background)) return;
        boolean below = placement.place == Placement.BELOW;
        if (below != hole) {  // what the window keeps of the view has the hole, or has none
            hole = below;
            view.invalidate();
        }
        nativeSetBackground(handle, placement.background);
        nativePlace(handle, placement.place, placement.at, placement.alpha, placement.window, placement.covers);
    }

    private void hide() {
        touches.end();
        if (handle == 0) return;
        placement.place = Placement.HIDDEN;
        nativePlace(handle, Placement.HIDDEN, placement.at, 1, 0, placement.covers);
    }

    /** The window's picture gets a hole, which the page is seen through; others (the app's own) get the page's picture. */
    private void draw(Canvas canvas) {
        updateFrame();
        if (handle == 0) return;
        int x = view.getScrollX(), y = view.getScrollY();
        if (canvas.isHardwareAccelerated()) {  // the window's display list
            if (placement.place != Placement.BELOW) return;
            Hidden.call(canvas, "punchHole", (float) x, (float) y, (float) (x + view.getWidth()),
                    (float) (y + view.getHeight()), 0f, 0f, 1f);
            return;
        }
        if (canvas.getClass().getName().startsWith("android.view.Surface")) {
            if (placement.place != Placement.BELOW) return;
            Paint clear = new Paint();
            clear.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            canvas.drawRect(x, y, x + view.getWidth(), y + view.getHeight(), clear);
            return;
        }
        Object root = Hidden.call(view, "getViewRootImpl");
        if (root != null && (boolean) Hidden.getField(root, "mIsDrawing")) return;  // a layer in the window
        int w = view.getWidth(), h = view.getHeight();
        int[] pixels = w > 0 && h > 0 ? nativePicture(handle, w, h) : null;
        if (pixels != null) canvas.drawBitmap(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888), x, y, null);
    }

    private Picture picture() {
        Picture p = new Picture();
        Canvas c = p.beginRecording(view.getWidth(), view.getHeight());
        c.translate(-view.getScrollX(), -view.getScrollY());
        draw(c);
        p.endRecording();
        return p;
    }

    /** A script about a point of the view. */
    void script(String code, float x, float y, ValueCallback<String> callback) {
        if (handle == 0 || view.getWidth() <= 0 || view.getHeight() <= 0) return;
        evaluate(String.format(java.util.Locale.ROOT, code, x / view.getWidth(), y / view.getHeight()), callback);
    }

    void untouch() {
        if (handle != 0) nativeUntouch(handle);
    }

    /** Touched, the view gets the focus; the page decides itself what in it does. */
    void focus() {
        if (view.isFocused() || !view.isFocusable()) return;
        focusing = true;
        view.requestFocus();
        focusing = false;
    }

    /** As high as the page, unless the layout says how high (Chromium's AwLayoutSizer). */
    private void measure(int widthSpec, int heightSpec) {
        int width = View.MeasureSpec.getSize(widthSpec), height = View.MeasureSpec.getSize(heightSpec);
        int mode = View.MeasureSpec.getMode(heightSpec);
        int page = Math.round(pageHeight * density());
        fixedHeight = mode == View.MeasureSpec.EXACTLY || (mode == View.MeasureSpec.AT_MOST && page > height);
        if (!fixedHeight) height = page;
        if (View.MeasureSpec.getMode(widthSpec) == View.MeasureSpec.UNSPECIFIED) width = Math.round(pageWidth * density());
        Hidden.call(access, "setMeasuredDimension", width, height);
    }

    private void command(int command, int n) {
        if (command == RELOAD) loads++;
        if (handle != 0) nativeCommand(handle, command, n);
    }

    private float zoom(float factor) { return handle == 0 ? 1 : nativeZoom(handle, factor); }

    private boolean page(boolean toEnd, int direction) {
        int most = Math.max(0, Math.round(pageHeight * density()) - view.getHeight());
        int to = toEnd ? (direction < 0 ? 0 : most) : Math.max(0, Math.min(most, webY + direction * Math.max(1, view.getHeight() - 24)));
        if (to == webY) return false;
        view.scrollTo(view.getScrollX(), to);
        return true;
    }

    private void find(String text, boolean forward) {
        if (handle == 0 || text == null) return;
        finding = text;
        nativeFind(handle, text, forward);
    }

    // ---- loading ------------------------------------------------------------------------

    /** Whether the client has something to say about what pages load. */
    private boolean intercepts() {
        WebViewClient c = client;
        return overrides(c, WebViewClient.class, "shouldInterceptRequest", WebView.class, WebResourceRequest.class)
                || overrides(c, WebViewClient.class, "shouldInterceptRequest", WebView.class, String.class);
    }

    private void load(String target, String method, Map<String, String> headers, byte[] body) {
        if (target == null || destroyed) return;
        Log.i(TAG, "load " + brief(target));
        target = target.trim();
        if (target.regionMatches(true, 0, "javascript:", 0, 11)) {
            evaluate(Uri.decode(target.substring(11)), null);
            return;
        }
        if (Uri.parse(target).getScheme() == null && target.matches("[\\w-]+(\\.[\\w-]+)+([/?#:].*)?")) target = "http://" + target;
        if (!prepare(target.regionMatches(true, 0, "file:", 0, 5) || intercepts())) return;
        List<String> h = new ArrayList<>();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                h.add(e.getKey());
                h.add(e.getValue());
            }
        }
        loading(target, null, null);
        nativeLoad(handle, target, method, h.toArray(new String[0]), body, settings.getCacheMode());
    }

    private void loading(String address, String data, String base) {
        loads++;
        url = original = address;
        dataUrl = data;
        dataBase = base;
        progress = 10;
    }

    /** loadData: the text is part of a data: URL, so encoded as one. */
    private void loadData(String data, String mime, String encoding) {
        String text = data != null ? data : "";
        boolean base64 = "base64".equalsIgnoreCase(encoding);
        byte[] bytes = base64 ? Base64.decode(text, Base64.DEFAULT) : Uri.decode(text).getBytes(StandardCharsets.UTF_8);
        String type = mime != null && !mime.isEmpty() ? mime : "text/html";
        String address = "data:" + type + (base64 ? ";base64," : ",") + text;
        loadBytes(bytes, type, null, address, address);
    }

    private void loadData(String base, String data, String mime, String encoding, String history) {
        if (base != null && base.regionMatches(true, 0, "data:", 0, 5)) {
            loadData(data, mime, encoding);
            return;
        }
        byte[] bytes = "base64".equalsIgnoreCase(encoding) ? Base64.decode(data, Base64.DEFAULT)
                : (data != null ? data : "").getBytes(StandardCharsets.UTF_8);
        String from = base != null && !base.isEmpty() ? base : "about:blank";
        loadBytes(bytes, mime, from, history != null && !history.isEmpty() ? history : "about:blank", from);
    }

    private void loadBytes(byte[] bytes, String mime, String base, String address, String told) {
        if (!prepare(intercepts() || (base != null && base.regionMatches(true, 0, "file:", 0, 5)))) return;
        String type = mime != null && !mime.isEmpty() ? mime : "text/html";
        Charset charset = StandardCharsets.UTF_8;
        int at = type.toLowerCase().indexOf("charset=");
        int semicolon = type.indexOf(';');
        if (semicolon > 0) type = type.substring(0, semicolon).trim();
        if (at > 0 && base == null) {
            try {
                charset = Charset.forName(mime.substring(at + 8).split("[;\"' ]")[0]);
            } catch (IllegalArgumentException e) {
                // utf-8, then
            }
        }
        loading(address, address, told);
        nativeLoadData(handle, bytes, type, charset.name(), base, false);
    }

    /** In a frame that has sent a message ("": the page itself), if it is still there. */
    void evaluateIn(String frame, String script) {
        if (handle != 0) nativeEvaluateIn(handle, frame, script);
    }

    void evaluate(String script, ValueCallback<String> callback) {
        if (!prepare(false)) return;
        int id = 0;
        if (callback != null) {
            id = ++lastEvaluation;
            evaluations.put(id, callback);
        }
        nativeEvaluate(handle, script, id);
    }

    // ---- the history --------------------------------------------------------------------

    private int back() { return handle == 0 ? 0 : (int) (nativeSteps(handle) >> 32); }

    private boolean canGo(int steps) {
        if (handle == 0) return false;
        long s = nativeSteps(handle);
        return steps < 0 ? (s >> 32) >= -steps : (int) s >= steps;
    }

    private static final String STATE = "andropkg_webview", STATE_OWN = "andropkg_webview_own";

    private WebBackForwardList saveState(Bundle to) {
        if (handle == 0 || to == null) return null;
        byte[] state = nativeState(handle, null);
        if (state == null) return null;
        to.putByteArray(STATE, state);
        to.putBoolean(STATE_OWN, own);
        return new History(nativeHistory(handle), back());
    }

    private WebBackForwardList restoreState(Bundle from) {
        byte[] state = from != null ? from.getByteArray(STATE) : null;
        if (state == null || !prepare(from.getBoolean(STATE_OWN) || intercepts())) return null;
        loading(null, null, null);
        nativeState(handle, state);
        History history = new History(nativeHistory(handle), back());
        WebHistoryItem now = history.getCurrentItem();
        if (now != null) url = original = now.getUrl();
        return history;
    }

    private static final class History extends WebBackForwardList {
        private final List<Item> items = new ArrayList<>();
        private final int current;

        History(String[] pages, int current) {
            for (int i = 0; i + 2 < pages.length; i += 3) items.add(new Item(i / 3, pages[i], pages[i + 1], pages[i + 2]));
            this.current = items.isEmpty() ? -1 : Math.min(current, items.size() - 1);
        }

        @Override public WebHistoryItem getCurrentItem() { return getItemAtIndex(current); }
        @Override public int getCurrentIndex() { return current; }
        @Override public WebHistoryItem getItemAtIndex(int i) { return i >= 0 && i < items.size() ? items.get(i) : null; }
        @Override public int getSize() { return items.size(); }
        @Override protected WebBackForwardList clone() { return this; }  // (doesn't change)
    }

    private static final class Item extends WebHistoryItem {
        private final int id;
        private final String url, title, original;

        Item(int id, String url, String title, String original) {
            this.id = id;
            this.url = url;
            this.title = title;
            this.original = original;
        }

        @SuppressWarnings("unused") public int getId() { return id; }  // (hidden in the SDK)
        @Override public String getUrl() { return url; }
        @Override public String getOriginalUrl() { return original; }
        @Override public String getTitle() { return title; }
        @Override public android.graphics.Bitmap getFavicon() { return null; }
        @Override protected WebHistoryItem clone() { return this; }
    }

    // ---- requests (WebContent's threads) --------------------------------------------------

    private static final class Request implements WebResourceRequest {
        private final Uri url;
        private final String method;
        private final Map<String, String> headers;
        private final boolean main, redirect, gesture;

        Request(String url, String method, Map<String, String> headers, boolean main, boolean redirect, boolean gesture) {
            this.url = Uri.parse(url);
            this.method = method;
            this.headers = headers;
            this.main = main;
            this.redirect = redirect;
            this.gesture = gesture;
        }

        @Override public Uri getUrl() { return url; }
        @Override public boolean isForMainFrame() { return main; }
        @Override public boolean isRedirect() { return redirect; }
        @Override public boolean hasGesture() { return gesture; }
        @Override public String getMethod() { return method; }
        @Override public Map<String, String> getRequestHeaders() { return headers; }
    }

    /** Whose cookies and storage these are, where several apps share an iOS app (web_content.mm). */
    @SuppressWarnings("unused")
    static String storeName() {
        return (String) Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentPackageName");
    }

    /** From WebKit's thread: a page wants `target`. */
    @SuppressWarnings("unused")
    void onRequest(long task, String target, String method, String[] headers, String page, boolean main) {
        WebContent.serve(this, new WebContent.Request(task, target, method, headers, page, main));
    }

    WebResourceResponse intercept(WebContent.Request r) {
        WebViewClient c = client;
        return c == null ? null : c.shouldInterceptRequest(view, new Request(r.url, r.method, r.headers, r.main, false, false));
    }

    void resource(String target) {
        ui.post(() -> {
            if (!destroyed) client().onLoadResource(view, target);
        });
    }

    void resourceFailed(WebContent.Request r, int error) {
        ui.post(() -> {
            if (!destroyed) failed(new Request(r.url, r.method, r.headers, r.main, false, false), error, null);
        });
    }

    /** Android's rule for http (the network security config): not unless the app allows it. */
    static boolean mayLoad(Uri uri) {
        String host = uri.getHost();
        if (!"http".equalsIgnoreCase(uri.getScheme()) || host == null || host.equals("localhost") || host.startsWith("127.")) return true;
        return NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host);
    }

    // ---- errors -------------------------------------------------------------------------

    /** NSURLError codes, WebViewClient.ERROR_*, Chromium's names. */
    private static final Object[][] ERRORS = {
            {-1001, WebViewClient.ERROR_TIMEOUT, "net::ERR_CONNECTION_TIMED_OUT"},
            {-1000, WebViewClient.ERROR_BAD_URL, "net::ERR_INVALID_URL"},
            {-1002, WebViewClient.ERROR_UNSUPPORTED_SCHEME, "net::ERR_UNKNOWN_URL_SCHEME"},
            {-1003, WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED"},
            {-1006, WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_NAME_NOT_RESOLVED"},
            {-1004, WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_REFUSED"},
            {-1005, WebViewClient.ERROR_CONNECT, "net::ERR_CONNECTION_RESET"},
            {-1007, WebViewClient.ERROR_REDIRECT_LOOP, "net::ERR_TOO_MANY_REDIRECTS"},
            {-1009, WebViewClient.ERROR_HOST_LOOKUP, "net::ERR_INTERNET_DISCONNECTED"},
            {-1011, WebViewClient.ERROR_UNKNOWN, "net::ERR_EMPTY_RESPONSE"},
            {-1017, WebViewClient.ERROR_UNKNOWN, "net::ERR_INVALID_RESPONSE"},
            {-1022, WebViewClient.ERROR_UNKNOWN, "net::ERR_CLEARTEXT_NOT_PERMITTED"},
            {-1100, WebViewClient.ERROR_UNKNOWN, "net::ERR_FILE_NOT_FOUND"},
            {-1102, WebViewClient.ERROR_UNKNOWN, "net::ERR_ACCESS_DENIED"},
            {-1200, WebViewClient.ERROR_FAILED_SSL_HANDSHAKE, "net::ERR_SSL_PROTOCOL_ERROR"},
            {-2000, WebViewClient.ERROR_UNKNOWN, "net::ERR_CACHE_MISS"},
            {103, WebViewClient.ERROR_UNKNOWN, "net::ERR_UNSAFE_PORT"},  // (WebKit's own)
    };
    private static final int UNKNOWN_SCHEME = -1002;

    private void failed(Request r, int error, String detail) {
        int code = WebViewClient.ERROR_UNKNOWN;
        String name = "net::ERR_FAILED";
        for (Object[] e : ERRORS) {
            if ((int) e[0] != error) continue;
            code = (int) e[1];
            name = (String) e[2];
        }
        String target = r.getUrl().toString(), description = name;
        int number = code;
        Log.w(TAG, "error " + code + " " + name + (detail != null ? " (" + error + " " + detail + ")" : "") + " " + brief(target));
        int load = loads;
        if (r.isForMainFrame()) {
            url = target;
            if (started == null) client().onPageStarted(view, target, null);
            started = null;
        }
        client().onReceivedError(view, r, new WebResourceError() {
            @Override public int getErrorCode() { return number; }
            @Override public CharSequence getDescription() { return description; }
        });
        if (!r.isForMainFrame() || destroyed) return;
        progress = 100;
        if (load == loads) {  // (the app may show a page of its own)
            title = "Webpage not available";
            String html = "<html><head><title>" + title + "</title><meta name=viewport content='width=device-width'>"
                    + "<style>body{font-family:sans-serif;margin:24px;color:#444}h2{font-weight:500}</style></head><body><h2>" + title
                    + "</h2><p>The webpage at <b>" + android.text.Html.escapeHtml(target) + "</b> could not be loaded because:</p><p>"
                    + name + "</p></body></html>";
            nativeLoadData(handle, html.getBytes(StandardCharsets.UTF_8), "text/html", "utf-8", target, true);
        }
        client().onPageFinished(view, target);
    }

    // ---- what happens in WebKit -----------------------------------------------------------

    /** From WebKit's thread, in order. Questions (NAVIGATE and after) get an answer with their number n. */
    @SuppressWarnings("unused")
    void onEvent(int event, long n, String[] a) {
        long h = handle;
        if (event == JS_CALL) {
            bridge().post(() -> nativeAnswerTo(h, n, call(a[0])));
        } else if (event == PAGE && a.length == 5 && a[0].equals("console")) {
            ui.post(() -> console(a));
        } else {
            ui.post(() -> {
                if (!destroyed && handle != 0) happened(event, n, a);
            });
        }
    }

    private void nativeAnswerTo(long h, long question, String a) {
        ui.post(() -> {
            if (handle == h && h != 0) nativeAnswer(h, question, 1, a, null);  // (else answered when it went)
        });
    }

    private static synchronized Handler bridge() {
        if (bridge == null) {
            HandlerThread t = new HandlerThread("JavaBridge");
            t.start();
            bridge = new Handler(t.getLooper());
        }
        return bridge;
    }

    private String call(String json) {
        try {
            JSONObject call = new JSONObject(json);
            Object obj;
            synchronized (interfaces) {
                obj = interfaces.get(call.getString("o"));
            }
            return obj != null ? PageScripts.call(call, obj) : null;
        } catch (JSONException | RuntimeException e) {
            Log.w(TAG, "javascript interface call " + brief(json), e);
            return null;
        }
    }

    private WebQuestions.Answer answer(long question) {
        long h = handle;
        return new WebQuestions.Answer((code, a, b) -> {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                ui.post(() -> { if (handle == h) nativeAnswer(h, question, code, a, b); });
            } else if (handle == h && h != 0) {
                nativeAnswer(h, question, code, a, b);
            }
        });
    }

    /** The page's address as the app knows it (a page given with loadData... has none in WebKit). */
    private boolean isData(String u) {
        return dataUrl != null && (u == null || u.equals("about:blank") || u.equals(dataBase) || u.equals(dataBase + "/"));
    }

    private static Map<String, String> headers(String[] a, int from) {
        Map<String, String> h = new HashMap<>();
        for (int i = from; i + 1 < a.length; i += 2) h.put(a[i], a[i + 1]);
        return h;
    }

    @SuppressWarnings("deprecation")
    private void happened(int event, long n, String[] a) {
        switch (event) {
            case STARTED:
                started = isData(a[0]) ? dataBase : a[0];
                if (!isData(a[0])) url = a[0];
                Log.i(TAG, "started " + brief(started));
                client().onPageStarted(view, started, null);
                break;
            case COMMITTED:
                messages.newPage();
                title = isData(a[0]) ? dataUrl : String.valueOf(a[0]).replaceFirst("^https?://", "");  // (until it has one)
                client().doUpdateVisitedHistory(view, isData(a[0]) ? dataUrl : a[0], false);
                client().onPageCommitVisible(view, isData(a[0]) ? dataBase : a[0]);
                break;
            case FINISHED:
                started = null;
                Log.i(TAG, "finished " + brief(isData(a[0]) ? dataBase : a[0]));
                client().onPageFinished(view, isData(a[0]) ? dataBase : a[0]);
                if (pictures != null) pictures.onNewPicture(view, null);
                break;
            case PROGRESS:
                progress = (int) n;
                if (chrome != null) chrome.onProgressChanged(view, progress);
                break;
            case TITLE:
                title = a[0];
                if (chrome != null) chrome.onReceivedTitle(view, title);
                break;
            case URL:
                if (!isData(a[0])) url = a[0];
                break;
            case SAME_DOCUMENT:
                if (!isData(a[0])) url = a[0];
                client().doUpdateVisitedHistory(view, url, false);
                if (n == 0) client().onPageFinished(view, url);
                break;
            case ERROR:
                failed(new Request(a[0] != null ? a[0] : String.valueOf(url), "GET", new HashMap<>(), a[2].equals("1"), false, false), (int) n, a[1]);
                break;
            case HTTP_ERROR: {
                Request r = new Request(a[0], "GET", new HashMap<>(), a[1].equals("1"), false, false);
                String reason = n == 404 ? "Not Found" : n == 403 ? "Forbidden" : n == 401 ? "Unauthorized"
                        : n == 500 ? "Internal Server Error" : "HTTP " + n;
                client().onReceivedHttpError(view, r, new WebResourceResponse(a[2], a[3], (int) n, reason, headers(a, 4),
                        new ByteArrayInputStream(new byte[0])));
                break;
            }
            case DOWNLOAD:
                Log.i(TAG, "download " + brief(a[0]) + " " + a[2]);
                started = null;
                if (downloads != null) downloads.onDownloadStart(a[0], settings.getUserAgentString(), a[1], a[2], n);
                break;
            case WINDOW: window(n, a[0], a[1].equals("1")); break;
            case CLOSE: if (chrome != null) chrome.onCloseWindow(view); break;
            case CRASHED: {
                Log.w(TAG, "the page's process has died");
                boolean handled = client().onRenderProcessGone(view, new RenderProcessGoneDetail() {
                    @Override public boolean didCrash() { return true; }
                    @Override public int rendererPriorityAtExit() { return WebView.RENDERER_PRIORITY_IMPORTANT; }
                });
                if (!handled && !destroyed) command(RELOAD, 0);  // (Android would end the app)
                break;
            }
            case SCROLL: {
                int x = (int) (n >> 32), y = (int) n, wasX = view.getScrollX(), wasY = view.getScrollY();
                webX = x;
                webY = y;
                if (x == wasX && y == wasY) break;
                touches.scrolled();
                Hidden.call(access, "setScrollXRaw", x);
                Hidden.call(access, "setScrollYRaw", y);
                Hidden.call(access, "onScrollChanged", x, y, wasX, wasY);
                break;
            }
            case PAGE:
                if (a.length == 8 && (a[0].equals("port") || a[0].equals("message"))) {
                    messages.fromPage(a, n != 0);
                    break;
                }
                if (n == 0 || a.length != 3 || !a[0].equals("size")) break;
                pageWidth = (int) Double.parseDouble(a[1]);
                pageHeight = (int) Double.parseDouble(a[2]);
                if (!fixedHeight && Math.round(pageHeight * density()) != view.getHeight()) view.requestLayout();
                break;
            case EVALUATED: {
                ValueCallback<String> callback = evaluations.remove((int) n);
                if (callback != null) callback.onReceiveValue(a[0]);
                break;
            }
            case FOUND: found(n != 0); break;
            case NAVIGATE: {
                int flags = Integer.parseInt(a[2]);
                Request r = new Request(a[0], a[1], headers(a, 3), (flags & 1) != 0, (flags & 4) != 0, (flags & 2) != 0);
                answer(n).give(navigate(r, (flags & 8) != 0), null, null);
                break;
            }
            case ALERT: case CONFIRM: case PROMPT: case UNLOAD:
                WebQuestions.dialog(event - ALERT + 1, view, chrome, a[0] != null ? a[0] : url, a[1], a.length > 2 ? a[2] : null, answer(n));
                break;
            case AUTH: WebQuestions.password(view, client(), a[0], a[1], a[2].equals("1"), answer(n)); break;
            case SSL: WebQuestions.certificate(view, client(), a[0], a[1], Integer.parseInt(a[2]), answer(n)); break;
            case PERMISSION: WebQuestions.capture(view, chrome, a[0], a[1].equals("1"), a[2].equals("1"), answer(n)); break;
            case LOCATION: WebQuestions.location(view, chrome, a[0], settings.is("GeolocationEnabled", true), answer(n)); break;
            default: break;
        }
    }

    private void console(String[] a) {
        if (destroyed) return;
        ConsoleMessage.MessageLevel level = a[1].equals("error") ? ConsoleMessage.MessageLevel.ERROR
                : a[1].equals("warn") ? ConsoleMessage.MessageLevel.WARNING
                : a[1].equals("debug") ? ConsoleMessage.MessageLevel.DEBUG : ConsoleMessage.MessageLevel.LOG;
        int line = 0;
        try {
            line = Integer.parseInt(a[4]);
        } catch (NumberFormatException e) {
            // unknown
        }
        ConsoleMessage message = new ConsoleMessage(a[2], a[3], line, level);
        if (chrome != null && chrome.onConsoleMessage(message)) return;
        Log.i("chromium", "[CONSOLE(" + line + ")] \"" + a[2] + "\", source: " + brief(a[3]) + " (" + line + ")");
    }

    /** Where a page goes, and the app's own loads: may it? */
    private boolean navigate(Request r, boolean byApp) {
        String target = r.getUrl().toString();
        String scheme = r.getUrl().getScheme() == null ? "" : r.getUrl().getScheme().toLowerCase();
        if ((!byApp || r.isRedirect()) && r.getMethod().equals("GET")) {
            Log.i(TAG, "navigation " + brief(target) + (r.isForMainFrame() ? "" : " (subframe)"));
            if (client != null ? client.shouldOverrideUrlLoading(view, r) : browse(r)) {
                started = null;
                return false;
            }
            if (destroyed) return false;
        }
        if (r.isForMainFrame() && !byApp) dataUrl = dataBase = null;
        if (!Arrays.asList("http", "https", "about", "data", "file", "blob", "content").contains(scheme)) {
            failed(r, UNKNOWN_SCHEME, null);
            return false;
        }
        if (!mayLoad(r.getUrl())) {
            failed(r, WebContent.CLEARTEXT, null);
            return false;
        }
        return true;
    }

    /** Without a WebViewClient, Android has links opened by the browser (or whoever takes them). */
    private boolean browse(Request r) {
        String target = r.getUrl().toString();
        if (target.startsWith("about:")) return false;
        if (!r.hasGesture() && !r.isRedirect()) return !r.getUrl().getScheme().startsWith("http");
        try {
            Intent intent = Intent.parseUri(target, Intent.URI_INTENT_SCHEME);
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setComponent(null);
            if (intent.getSelector() != null) intent.getSelector().setComponent(null);
            view.getContext().startActivity(intent);
            return true;
        } catch (java.net.URISyntaxException | android.content.ActivityNotFoundException e) {
            Log.w(TAG, "nobody opens " + brief(target));
            return false;
        }
    }

    /** window.open: the app gives it a WebView of its own (WebChromeClient.onCreateWindow). */
    private void window(long opened, String target, boolean gesture) {
        Handler taken = new Handler(Looper.getMainLooper(), m -> {
            WebView other = ((WebView.WebViewTransport) m.obj).getWebView();
            if (other == null || other == view) nativeDestroy(opened);
            else of(other).adopt(opened, own);
            return true;
        });
        Message m = taken.obtainMessage(0, view.new WebViewTransport());
        Log.i(TAG, "window " + brief(target));
        if (chrome == null || !chrome.onCreateWindow(view, false, gesture, m)) nativeDestroy(opened);
    }

    private void adopt(long opened, boolean asOwn) {
        if (destroyed) {
            nativeDestroy(opened);
            return;
        }
        if (handle != 0) nativeDestroy(handle);
        handle = opened;
        own = asOwn;
        dataUrl = dataBase = null;
        made();
        applySettings();
        nativeAdopt(opened);
    }

    private void found(boolean any) {
        if (finds == null || finding == null) return;
        WebView.FindListener listener = finds;
        if (!any) {
            listener.onFindResultReceived(0, 0, true);
            return;
        }
        evaluate("(document.body.innerText.toLowerCase().split(" + JSONObject.quote(finding.toLowerCase()) + ").length-1)", r -> {
            int count = 1;
            try {
                count = Math.max(1, Integer.parseInt(r));
            } catch (NumberFormatException e) {
                // one, at least
            }
            listener.onFindResultReceived(0, count, true);
        });
    }
}
