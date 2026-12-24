package dev.andropkg.test.web;

import android.app.Activity;
import android.graphics.Bitmap;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.inspector.WindowInspector;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.HttpAuthHandler;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebStorage;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewDatabase;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;

/**
 * WebView: the app's own pages (inline, assets, intercepted requests, files), a website (headers,
 * redirects, errors, passwords, downloads, posts), JavaScript interfaces, dialogs, windows, the
 * history, scrolling, settings, cookies. Logs "[web] ..."; one step after the other.
 */
public class MainActivity extends Activity {
    static final String TAG = "WebTest";
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web;
    private LinearLayout root;
    private Site site;
    private Runnable finished;  // once, when the page has loaded
    private boolean says;       // the client logs what it is told
    private boolean accept;     // a certificate that nobody has signed

    static void log(String s) { Log.i(TAG, "[web] " + s); }

    /** Called by pages. */
    class Bridge {
        @JavascriptInterface public int add(int a, int b) { return a + b; }
        @JavascriptInterface public String echo(String s) { return "java:" + s; }
        @JavascriptInterface public String join(String[] all) { return String.join("+", all); }
        @JavascriptInterface public void fail() { throw new IllegalStateException("on purpose"); }
        @JavascriptInterface public boolean looper() { return Looper.myLooper() != null && Looper.myLooper() != Looper.getMainLooper(); }
        @JavascriptInterface public void report(String s) { log("report " + s); }
    }

    private class Client extends WebViewClient {
        private String name(String url) { return url.replace(site.base, "SITE"); }

        @Override public void onPageStarted(WebView v, String url, Bitmap icon) { if (says) log("started " + name(url)); }

        @Override
        public void onPageFinished(WebView v, String url) {
            if (says) log("finished " + name(url));
            Runnable r = finished;
            finished = null;
            if (r != null) ui.post(r);
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
            log("override " + name(r.getUrl().toString()) + " redirect=" + r.isRedirect() + " main=" + r.isForMainFrame());
            return r.getUrl().getScheme().equals("mailto");
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
            log("error " + e.getErrorCode() + " " + e.getDescription() + " main=" + r.isForMainFrame() + " " + r.getUrl().getScheme());
        }

        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse e) {
            log("http error " + e.getStatusCode() + " " + e.getReasonPhrase() + " main=" + r.isForMainFrame());
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler h, String host, String realm) {
            log("password for " + host + " \"" + realm + "\" first=" + h.useHttpAuthUsernamePassword());
            if (h.useHttpAuthUsernamePassword()) h.proceed("user", "pass word"); else h.cancel();
        }

        @Override
        public void onReceivedSslError(WebView v, SslErrorHandler h, SslError e) {
            log("certificate of " + e.getCertificate().getIssuedTo().getCName() + " untrusted=" + e.hasError(SslError.SSL_UNTRUSTED));
            if (accept) h.proceed(); else h.cancel();
        }

        @Override public void doUpdateVisitedHistory(WebView v, String url, boolean reload) { if (says) log("visited " + name(url)); }
    }

    private final class Chrome extends WebChromeClient {
        @Override public void onReceivedTitle(WebView v, String title) { if (says) log("title " + title); }

        @Override
        public boolean onConsoleMessage(ConsoleMessage m) {
            log("console " + m.messageLevel() + " " + m.message() + " line=" + m.lineNumber());
            return true;
        }

        @Override
        public boolean onJsAlert(WebView v, String url, String message, JsResult r) {
            log("alert " + message);
            r.confirm();
            return true;
        }

        @Override
        public boolean onJsPrompt(WebView v, String url, String message, String value, JsPromptResult r) {
            log("prompt " + message + " [" + value + "]");
            r.confirm("answer");
            return true;
        }

        @Override
        public boolean onCreateWindow(WebView v, boolean dialog, boolean gesture, Message result) {
            WebView child = make(false);
            child.setWebViewClient(new Client() {
                @Override
                public void onPageFinished(WebView c, String url) {
                    c.evaluateJavascript("document.title", r -> {
                        log("window " + r + " " + url.replace(site.base, "SITE"));
                        c.evaluateJavascript("window.close()", null);
                    });
                }
            });
            child.setWebChromeClient(new WebChromeClient() {
                @Override
                public void onCloseWindow(WebView w) {
                    log("window closed " + (w == child));
                    root.removeView(child);
                    child.destroy();
                    history();
                }
            });
            root.addView(child, new LinearLayout.LayoutParams(-1, 200));
            ((WebView.WebViewTransport) result.obj).setWebView(child);
            result.sendToTarget();
            return true;
        }
    }

    private WebView make(boolean plain) {
        WebView w = new WebView(this);
        w.getSettings().setJavaScriptEnabled(true);
        if (!plain) w.getSettings().setDomStorageEnabled(true);
        return w;
    }

    private void open(String url, Runnable then) {
        finished = then;
        web.loadUrl(url);
    }

    private interface Text { void is(String s); }

    private void js(String script, Text then) { web.evaluateJavascript(script, then::is); }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (System.getenv("ANDROPKG_TEST_LAYERS") != null) {
            startActivity(new android.content.Intent(this, LayersActivity.class));
            finish();
            return;
        }
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        web = make(false);
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        try {
            site = new Site(getAssets().open("site.p12"));
        } catch (java.io.IOException | java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
        log("package " + WebView.getCurrentWebViewPackage().packageName + " storage=" + (WebStorage.getInstance() != null)
                + " database=" + WebViewDatabase.getInstance(this).hasHttpAuthUsernamePassword()
                + " scripts default=" + new WebView(this).getSettings().getJavaScriptEnabled());
        inline();
    }

    private void inline() {
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebChromeClient(new Chrome());
        web.setWebViewClient(new Client());
        says = true;
        finished = () -> js("document.title + '|' + (1 + 2) + '|' + location.href", r -> {
            log("eval " + r);
            log("inline url=" + web.getUrl() + " title=" + web.getTitle() + " progress=" + web.getProgress());
            says = false;
            finished = () -> js("document.body.innerText", t -> {
                log("data " + t + " url=" + web.getUrl());
                assets();
            });
            web.loadData("<p>100%25 d&eacute;j%C3%A0", "text/html", null);
        });
        web.loadDataWithBaseURL("https://andropkg.test/", "<html><head><title>start</title></head><body>"
                + "<h1 id=h>andropkg WebView</h1><script>\n"
                + "var s = Android.add(2, 3), e = Android.echo('hi \u00e9\ud83d\ude00');\n"
                + "document.title = 'sum=' + s + ' echo=' + e;\n"
                + "Android.report('typeof=' + typeof s + ' ' + Android.join(['a','b']) + ' looper=' + Android.looper());\n"
                + "try { Android.fail(); } catch (x) { Android.report('caught ' + x.message); }\n"
                + "console.warn('careful', 7);\nnothing.here();"
                + "</script></body></html>", "text/html", "utf-8", "https://history.test/");
    }

    private void assets() {
        open("file:///android_asset/www/index.html", () -> js("[document.title, document.getElementById('text').innerText, "
                + "getComputedStyle(document.getElementById('text')).color, window.appJs, window.moduleJs, "
                + "document.getElementById('res').naturalWidth].join(',')", r -> {
            log("asset " + r + " url=" + web.getUrl());
            finished = () -> js("document.title + getComputedStyle(document.getElementById('text')).color", s -> {
                log("next asset " + s + " url=" + web.getUrl());
                finished = () -> js("document.title + window.appJs", t -> {
                    log("asset again " + t);
                    open(site.base + "/new", () -> {
                        finished = () -> js("document.title + window.appJs", u -> {
                            log("asset after a website " + u);
                            files();
                        });
                        web.goBack();
                    });
                });
                web.goBack();
            });
            js("location.href = 'second.html'", x -> {});
        }));
    }

    private void files() {
        File f = new File(getFilesDir(), "page.html");
        File other = new File(getCacheDir(), "private.txt");
        try (FileOutputStream out = new FileOutputStream(f); FileOutputStream o = new FileOutputStream(other)) {
            out.write(("<html><head><title>file</title></head><body><script>var x = new XMLHttpRequest();"
                    + "x.onloadend = function() { document.title = 'read ' + x.responseText.length; };"
                    + "x.open('GET', '" + Uri.fromFile(other) + "'); x.send();</script></body></html>").getBytes());
            o.write("private".getBytes());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        open(Uri.fromFile(f).toString(), () -> {  // Android 11 apps have to allow files
            log("file not allowed: " + web.getTitle());
            web.getSettings().setAllowFileAccess(true);
            open(Uri.fromFile(f).toString(), () -> ui.postDelayed(() -> {
                log("file " + web.getTitle());
                open("file:///android_asset/none.html", this::intercepted);
            }, 300));
        });
    }

    private void intercepted() {
        int[] loaded = {0};
        web.setWebViewClient(new Client() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                String path = r.getUrl().getPath();
                if (!"app.test".equals(r.getUrl().getHost())) return null;
                if (path.equals("/")) {
                    String page = "<html><head><title>own</title><script src=/app.js></script></head><body><script>"
                            + "fetch('/data?x=1', {method: 'POST', headers: {'X-A': 'b'}, body: 'q'}).then(r => r.text().then(t => {"
                            + "document.title = window.own + ' ' + r.status + ' ' + r.headers.get('X-Own') + ' ' + t + ' ' + document.cookie}))</script></body></html>";
                    return new WebResourceResponse("text/html", "utf-8", 200, "OK",
                            Collections.singletonMap("Set-Cookie", "own=yes; Path=/"), new ByteArrayInputStream(page.getBytes()));
                }
                if (path.equals("/app.js")) return new WebResourceResponse("text/javascript", "utf-8", new ByteArrayInputStream("window.own = 'intercepted'".getBytes()));
                if (path.equals("/data")) {
                    return new WebResourceResponse("text/plain", "utf-8", 201, "Created", Collections.singletonMap("X-Own", "1"),
                            new ByteArrayInputStream((r.getMethod() + " " + r.getRequestHeaders().get("X-A") + " main=" + r.isForMainFrame()).getBytes()));
                }
                return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", null, null);
            }

            @Override public void onLoadResource(WebView v, String url) { loaded[0]++; }
        });
        open("https://app.test/", () -> ui.postDelayed(() -> {
            log("own " + web.getTitle() + " resources=" + (loaded[0] >= 3));
            // The rest goes to the network, with redirects and cookies.
            open(site.base + "/old", () -> js("document.title + ' ' + document.body.innerText + ' ' + location.pathname", r -> {
                log("through the app " + r);
                CookieManager.getInstance().removeAllCookies(any -> {
                    log("cookies removed " + any + " left=" + CookieManager.getInstance().hasCookies());
                    website();
                });
            }));
        }, 500));
    }

    /** A new view, for which WebKit loads everything itself. */
    private void website() {
        root.removeView(web);
        web.destroy();
        web = make(false);
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        root.addView(web, 0, new LinearLayout.LayoutParams(-1, 0, 1));
        web.getSettings().setUserAgentString("Test/1.0");
        CookieManager.getInstance().setCookie(site.base, "app=1; Path=/");
        says = true;
        finished = () -> js("document.body.innerText", r -> {
            log("headers " + r);
            says = false;
            log("cookie " + CookieManager.getInstance().getCookie(site.base));
            open(site.base + "/old", () -> js("document.title", t -> {
                log("moved to " + t + " url=" + web.getUrl().replace(site.base, "SITE") + " from=" + web.getOriginalUrl().replace(site.base, "SITE"));
                finished = () -> js("document.body.innerText", p -> {
                    log("posted " + p);
                    missing();
                });
                web.postUrl(site.base + "/post", "a=1&b=%20".getBytes());
            }));
        });
        web.loadUrl(site.base + "/headers", Collections.singletonMap("X-App", "yes"));
    }

    private void missing() {
        open(site.base + "/nothing", () -> {
            log("missing " + web.getTitle());
            open(site.base + "/secret", () -> {
                log("secret " + web.getTitle());
                web.setDownloadListener((url, agent, disposition, mime, length) -> {
                    log("download " + Uri.parse(url).getPath() + " " + mime + " " + length + " " + disposition + " agent=" + agent);
                    dialogs();
                });
                web.loadUrl(site.base + "/file");
            });
        });
    }

    private void dialogs() {
        open(site.base + "/links", () -> {
            js("alert('hello'); String(prompt('name?', 'none')) + confirm('sure?')", r -> {
                log("dialogs " + r);
                certificate();
            });
            ui.postDelayed(this::confirm, 300);
        });
    }

    /** Android's own dialog for confirm(): presses its OK. */
    private void confirm() {
        for (View window : WindowInspector.getGlobalWindowViews()) {
            Button ok = window.findViewById(android.R.id.button1);
            TextView message = window.findViewById(android.R.id.message);
            if (ok == null) continue;
            log("dialog \"" + message.getText() + "\" " + ok.getText());
            ok.performClick();
            return;
        }
        ui.postDelayed(this::confirm, 200);
    }

    private void certificate() {
        accept = false;
        open(site.secure + "/new", () -> {
            log("not trusted " + web.getTitle());
            accept = true;
            open(site.secure + "/new", () -> {
                log("trusted " + web.getTitle());
                open(site.base + "/links", this::links);
            });
        });
    }

    private void links() {
        js("document.getElementById('mail').click()", x -> ui.postDelayed(() -> {
            finished = () -> {
                log("after odd link: " + web.getTitle());
                open(site.base + "/links", () -> {
                    finished = () -> {
                        log("followed to " + web.getTitle());
                        web.goBack();
                        finished = this::windows;
                    };
                    js("document.getElementById('own').click()", y -> {});
                });
            };
            js("document.getElementById('odd').click()", y -> {});
        }, 300));
    }

    private void windows() {
        log("back at " + web.getTitle());
        web.getSettings().setSupportMultipleWindows(true);
        web.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
        ui.postDelayed(() -> js("window.open('/new'); 1", r -> {}), 200);  // -> onCreateWindow -> history()
    }

    private void history() {
        WebBackForwardList l = web.copyBackForwardList();
        int at = l.getCurrentIndex();
        log("history size>3=" + (l.getSize() > 3) + " current=" + l.getCurrentItem().getTitle() + " next=" + l.getItemAtIndex(at + 1).getTitle()
                + " back=" + web.canGoBackOrForward(-2) + "," + web.canGoBackOrForward(-100) + " forward=" + web.canGoForward());
        Bundle state = new Bundle();
        log("saved " + (web.saveState(state) != null));
        WebView other = make(false);
        other.setWebViewClient(new WebViewClient() {
            private boolean once;
            @Override
            public void onPageFinished(WebView v, String url) {
                if (once) return;
                once = true;
                log("restored " + v.getTitle() + " size=" + (v.copyBackForwardList().getSize() == l.getSize()));
                root.removeView(v);
                v.destroy();
                web.clearHistory();
                ui.postDelayed(() -> {
                    log("cleared back=" + web.canGoBack());
                    scrolling();
                }, 200);
            }
        });
        root.addView(other, new LinearLayout.LayoutParams(-1, 200));
        other.restoreState(state);
    }

    private void scrolling() {
        web.setOnScrollChangeListener((v, x, y, ox, oy) -> log("scrolled y>500=" + (y > 500)));
        open(site.base + "/long", () -> ui.postDelayed(() -> {
            float density = getResources().getDisplayMetrics().density;
            log("long content=" + (web.getContentHeight() > 3000) + " up=" + web.canScrollVertically(-1) + " down=" + web.canScrollVertically(1));
            web.scrollTo(0, (int) (400 * density));
            ui.postDelayed(() -> js("Math.round(scrollY)", r -> {
                log("page at " + r + " view at " + Math.round(web.getScrollY() / density) + " up=" + web.canScrollVertically(-1));
                js("scrollTo(0, 700)", x -> ui.postDelayed(() -> {
                    log("view follows to " + Math.round(web.getScrollY() / density));
                    web.setOnScrollChangeListener(null);
                    web.setFindListener((active, count, done) -> {
                        log("found " + count + " done=" + done);
                        measured();
                    });
                    web.findAllAsync("NEEDLE");
                }, 400));
            }), 400);
        }, 300));
    }

    /** As high as the page, in a ScrollView. */
    private void measured() {
        ScrollView scroll = new ScrollView(this);
        WebView high = make(true);
        FrameLayout in = new FrameLayout(this);
        in.addView(high, new FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(in);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 600));
        high.setWebViewClient(new WebViewClient());
        high.loadUrl(site.base + "/short");
        ui.postDelayed(() -> {
            log("as high as the page: " + Math.round(high.getHeight() / getResources().getDisplayMetrics().density));
            root.removeView(scroll);
            high.destroy();
            settings();
        }, 1500);
    }

    private void settings() {
        web.getSettings().setJavaScriptEnabled(false);
        web.getSettings().setTextZoom(200);
        web.getSettings().setCacheMode(WebSettings.LOAD_NO_CACHE);
        finished = () -> js("document.title + ' ' + getComputedStyle(document.documentElement).webkitTextSizeAdjust", r -> {
            log("no scripts: " + r);
            web.getSettings().setJavaScriptEnabled(true);
            failures();
        });
        web.loadDataWithBaseURL(null, "<title>quiet</title><script>document.title='loud'</script>x", "text/html", null, null);
    }

    private void failures() {
        open("http://plain.example.com/", () -> {  // (blocked before anything is sent)
            log("failed title=" + web.getTitle() + " url=" + web.getUrl());
            open("http://127.0.0.1:" + site.closed + "/", () -> {
                log("refused title=" + web.getTitle());
                if (System.getenv("ANDROPKG_TEST_REMOTE") == null) {
                    done();
                    return;
                }
                open("https://example.com/", () -> js("document.title", r -> {
                    log("remote " + r);
                    done();
                }));
            });
        });
    }

    private void done() {
        CookieManager c = CookieManager.getInstance();
        c.setCookie("https://a.example/", "s=1");
        c.setCookie("https://a.example/", "k=2; Max-Age=1000");
        String both = c.getCookie("https://a.example/x");
        c.removeSessionCookies(any -> {
            log("session cookies: " + both + " -> " + c.getCookie("https://a.example/") + " " + any);
            log("done");
            if (System.getenv("ANDROPKG_TEST_STAY") == null) finish();
        });
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
