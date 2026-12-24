package dev.andropkg.test.webmessages;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebMessage;
import android.webkit.WebMessagePort;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import org.chromium.support_lib_boundary.Support;

/**
 * An app and its pages talk: postWebMessage and the ports of createWebMessageChannel (android.webkit),
 * and what apps do through androidx.webkit: WebMessageListener, scripts at the start of documents,
 * messages of bytes.
 */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private WebView web, second;
    private Runnable loaded;
    private final ArrayDeque<Runnable> steps = new ArrayDeque<>();

    private static void log(String s) { Log.i("WebMessages", "[webmsg] " + s); }

    private static final String PAGE = "<body><script>"
            + "var port;function say(s){port.postMessage(s)}"
            + "onmessage=function(e){"
            + "  if(e.source&&e.source!==window)return;"
            + "  if(!e.ports.length){(window.plain=window.plain||[]).push(e.data instanceof ArrayBuffer?'bytes'+e.data.byteLength:e.data);return}"
            + "  port=e.ports[0];say('hello '+e.data+' origin=['+e.origin+'] ports='+e.ports.length);"
            + "  port.onmessage=function(e){"
            + "    if(e.data instanceof ArrayBuffer){say(new TextEncoder().encode(new TextDecoder().decode(e.data)+' back').buffer);return}"
            + "    if(e.data==='port'){var c=new MessageChannel();c.port1.onmessage=function(m){say('through '+m.data)};"
            + "      port.postMessage('take this',[c.port2]);return}"
            + "    if(e.ports.length){e.ports[0].postMessage('yours: '+e.data);return}"
            + "    if(e.data==='odd')say({a:1});"
            + "    say('page: '+e.data+' '+e.data.length)}};"
            + "</script>";
    private static final String LISTENED = "<body><script>"
            + "document.title=[typeof appObject,typeof other,window.early,window.never].join();"
            + "if(window.appObject){appObject.onmessage=function(e){"
            + "    if(e.data instanceof ArrayBuffer)appObject.postMessage(e.data);else appObject.postMessage('heard '+e.data)};"
            + "  appObject.addEventListener('message',function(e){if(e.data==='one')appObject.postMessage('twice')});"
            + "  try{appObject.postMessage({})}catch(e){appObject.postMessage('threw '+e.name)}"
            + "  var c=new MessageChannel();c.port1.onmessage=function(e){appObject.postMessage('port heard '+e.data)};"
            + "  appObject.postMessage('from '+location.host,[c.port2])}"
            + "</script>";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        web = view();
        setContentView(web);
        steps.add(this::channels);
        steps.add(this::app);
        steps.add(this::bytes);
        steps.add(this::between);
        steps.add(this::listener);
        steps.add(this::removed);
        ui.postDelayed(this::next, 300);
    }

    private void next() {
        Runnable r = steps.poll();
        if (r == null) {
            log("done");
            return;
        }
        r.run();
    }
    private void later(long ms) { ui.postDelayed(this::next, ms); }

    private WebView view() {
        WebView v = new WebView(this);
        v.getSettings().setJavaScriptEnabled(true);
        v.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest r) {
                Uri u = r.getUrl();
                String page = u.getPath().equals("/listened") ? LISTENED
                        : u.getPath().equals("/frames") ? LISTENED + "<iframe src='https://in.example.com/listened'></iframe>"
                                + "<iframe src='https://else.test/listened'></iframe>"
                        : PAGE;
                return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream(page.getBytes(StandardCharsets.UTF_8)));
            }
            @Override public void onPageFinished(WebView view, String url) {
                Runnable r = loaded;
                loaded = null;
                if (r != null) r.run();
            }
        });
        v.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) {
                log("console " + m.message() + " line=" + m.lineNumber());
                return true;
            }
        });
        return v;
    }

    private interface Checked { void run() throws Exception; }
    private static String thrown(Checked r) {
        try {
            r.run();
            return "nothing";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + " " + e.getMessage();
        }
    }

    private WebMessagePort toPage;

    /** A port of a channel goes to the page; the page sends one of its own. */
    private void channels() {
        loaded = () -> {
            WebMessagePort[] c = web.createWebMessageChannel();
            c[0].postMessage(new WebMessage("before"));  // (waits for the page)
            c[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort port, WebMessage m) {
                    log("port: " + m.getData().replace('\u2028', '|') + " same=" + (port == c[0]) + " ports="
                            + (m.getPorts() == null ? "null" : m.getPorts().length) + " main=" + (Looper.myLooper() == Looper.getMainLooper()));
                    if (m.getPorts() == null) return;
                    m.getPorts()[0].postMessage(new WebMessage("your port"));
                }
            });
            web.postWebMessage(new WebMessage("nobody"), Uri.parse("https://else.test"));
            web.postWebMessage(new WebMessage("this origin"), Uri.parse("https://app.test:443/any"));
            web.postWebMessage(new WebMessage("anyone", new WebMessagePort[] {c[1]}), Uri.EMPTY);
            log("given: " + thrown(() -> c[1].postMessage(new WebMessage("x"))) + "; " + thrown(() -> c[1].close()) + "; "
                    + thrown(() -> web.postWebMessage(new WebMessage("x", new WebMessagePort[] {c[1]}), Uri.EMPTY)) + "; "
                    + thrown(() -> web.postWebMessage(new WebMessage("x", new WebMessagePort[] {c[0]}), Uri.EMPTY)) + "; "
                    + thrown(() -> c[0].postMessage(new WebMessage("x", new WebMessagePort[] {c[0]}))));
            c[0].postMessage(new WebMessage("Привет 👋 \"q\" \\ \u2028 end"));
            c[0].postMessage(new WebMessage("port"));
            c[0].postMessage(new WebMessage("odd"));
            WebMessagePort[] more = web.createWebMessageChannel();
            more[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort port, WebMessage m) { log("second port: " + m.getData()); }
            });
            c[0].postMessage(new WebMessage("for you", new WebMessagePort[] {more[1]}));
            toPage = c[0];
            ui.postDelayed(() -> web.evaluateJavascript("String(window.plain)+' '+Object.keys(window).indexOf('__andropkg')",
                    r -> log("without ports: " + r)), 500);
            later(900);
        };
        web.loadUrl("https://app.test/");
    }

    /** Both ports are the app's: on a thread of its own, kept until there is a callback, closed. */
    private void app() {
        toPage.close();
        log("closed: " + thrown(() -> toPage.postMessage(new WebMessage("x"))) + "; again: " + thrown(() -> toPage.close()));
        HandlerThread t = new HandlerThread("ports");
        t.start();
        WebMessagePort[] c = web.createWebMessageChannel(), d = web.createWebMessageChannel();
        c[0].postMessage(new WebMessage("early"));
        d[0].postMessage(new WebMessage("in the port"));  // (goes with it)
        c[1].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
            @Override public void onMessage(WebMessagePort port, WebMessage m) {
                log("app: " + m.getData() + " on " + Thread.currentThread().getName());
                if (m.getPorts() == null) return;
                m.getPorts()[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                    @Override public void onMessage(WebMessagePort p, WebMessage in) { log("app: from it: " + in.getData()); }
                });
            }
        }, new Handler(t.getLooper()));
        c[0].postMessage(new WebMessage("with a port", new WebMessagePort[] {d[1]}));
        ui.postDelayed(() -> {
            c[1].close();
            c[0].postMessage(new WebMessage("too late"));
        }, 200);
        later(400);
    }

    /** androidx.webkit's messages of bytes, and its ports, which are the framework's. */
    private void bytes() {
        log("features: " + Support.can("WEB_MESSAGE_LISTENER") + " " + Support.can("DOCUMENT_START_SCRIPT:1") + " "
                + Support.can("WEB_MESSAGE_ARRAY_BUFFER") + " " + Support.can("PROXY_OVERRIDE:3"));
        loaded = () -> {
            Support.Port[] c = Support.channel(web);
            c[0].receive((port, m) -> log("compat port: " + m + " ports=" + m.ports.length));
            Support.post(web, new Support.Message("compat", c[1]), Uri.parse("*"));
            Support.post(web, new Support.Message(new byte[5]), Uri.parse("*"));
            c[0].post(new Support.Message("é bytes".getBytes(StandardCharsets.UTF_8)));
            WebMessagePort[] f = web.createWebMessageChannel();
            Support.Port of = Support.Port.of(f[0]);
            log("converted: " + (of.framework() == f[0]));
            of.receive((port, m) -> log("compat of a port: " + m));
            f[1].postMessage(new WebMessage("from the framework's"));
            ui.postDelayed(() -> web.evaluateJavascript("String(window.plain)", r -> log("bytes in the page: " + r)), 300);
            later(500);
        };
        web.reload();
    }

    /** A page's port goes to a page of another web view: they talk through the app. */
    private void between() {
        second = view();
        second.loadUrl("https://second.test/");
        loaded = () -> {
            WebMessagePort[] a = web.createWebMessageChannel(), b = second.createWebMessageChannel();
            b[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort port, WebMessage m) { log("the second page: " + m.getData()); }
            });
            a[0].setWebMessageCallback(new WebMessagePort.WebMessageCallback() {
                @Override public void onMessage(WebMessagePort port, WebMessage m) {
                    log("the first page: " + m.getData());
                    if (m.getPorts() != null) b[0].postMessage(new WebMessage("a page's port", m.getPorts()));
                }
            });
            web.postWebMessage(new WebMessage("1", new WebMessagePort[] {a[1]}), Uri.EMPTY);
            second.postWebMessage(new WebMessage("2", new WebMessagePort[] {b[1]}), Uri.EMPTY);
            a[0].postMessage(new WebMessage("port"));
            later(600);
        };
    }

    private Support.Reply last;
    private Runnable early;

    /** Objects and scripts in the pages, and frames, of some origins only. */
    private void listener() {
        second.destroy();
        log("rules: " + thrown(() -> Support.listen(web, "bad", new String[] {"https://"}, null)) + "; "
                + thrown(() -> Support.listen(web, "bad", new String[] {"example.com"}, null)) + "; "
                + thrown(() -> Support.listen(web, "bad", new String[] {"https://*.example.com:99/x"}, null)));
        Support.listen(web, "appObject", new String[] {"https://*.example.com", "HTTPS://Main.test:443"}, (view, m, origin, main, reply) -> {
            log("listener: " + m + " origin=" + origin + " main=" + main + " ports=" + m.ports.length + " view=" + (view == web));
            if (m.ports.length == 1) {
                log("a reply for each frame: " + (last != reply));
                last = reply;
                m.ports[0].post(new Support.Message("a word"));
                reply.post("one");
                reply.post("bytes".getBytes(StandardCharsets.UTF_8));
            }
        });
        log("twice: " + thrown(() -> Support.listen(web, "appObject", new String[] {"*"}, null)));
        early = Support.script(web, "window.early='for all'+(document.body?1:0);", "*");
        Support.script(web, "var never='here';", "https://else.test");
        loaded = () -> {
            ui.postDelayed(() -> log("title: " + web.getTitle()), 500);
            later(900);
        };
        web.loadUrl("https://main.test/frames");
    }

    /** What is taken back is not in the next document. */
    private void removed() {
        Support.unlisten(web, "appObject");
        early.run();
        loaded = () -> {
            last.post("to a page that is gone");
            ui.postDelayed(() -> log("then: " + web.getTitle()), 200);
            later(400);
        };
        web.loadUrl("https://main.test/listened");
    }
}
