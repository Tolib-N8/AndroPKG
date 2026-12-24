package dev.andropkg.system.webview;

import android.net.Uri;
import android.os.Handler;
import android.util.Log;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.Callable;

/**
 * What apps reach through androidx.webkit (WebViewCompat): listeners for messages of pages, scripts
 * at the start of documents, messages of bytes. That library and the WebView package know each other
 * by the names of interfaces only (org.chromium.support_lib_boundary, which each has its own copy of),
 * so all objects between them are InvocationHandlers: the library makes proxies of ours, and ours are
 * to ask its handlers with methods of its interfaces.
 */
public final class Compat {
    private static final String TAG = "andropkg-webview";
    private static final String BYTES = "WEB_MESSAGE_ARRAY_BUFFER", PAYLOAD = "WEB_MESSAGE_GET_MESSAGE_PAYLOAD";
    private static final String[] FEATURES = {
        "WEB_MESSAGE_LISTENER", "DOCUMENT_START_SCRIPT", "DOCUMENT_START_SCRIPT:1",
        "CREATE_WEB_MESSAGE_CHANNEL", "POST_WEB_MESSAGE", "WEB_MESSAGE_PORT_POST_MESSAGE", "WEB_MESSAGE_PORT_CLOSE",
        "WEB_MESSAGE_PORT_SET_MESSAGE_CALLBACK", "WEB_MESSAGE_CALLBACK_ON_MESSAGE", BYTES, PAYLOAD,
        "VISUAL_STATE_CALLBACK",
    };

    private Compat() {}

    /** An object for the library: methods by name. */
    private abstract static class Ours implements InvocationHandler {
        @Override public final Object invoke(Object proxy, Method m, Object[] a) throws Throwable {
            switch (m.getName()) {
                case "hashCode": return System.identityHashCode(this);
                case "equals": return proxy == a[0];
                case "toString": return "andropkg " + getClass().getSimpleName();
                case "getSupportedFeatures": return FEATURES.clone();
                default: return call(m, a);
            }
        }

        abstract Object call(Method m, Object[] a) throws Throwable;

        static Object unknown(Method m) {
            Log.w(TAG, "androidx.webkit: " + m + " is not there");
            return WebViews.defaultFor(m);
        }
    }

    /** One of the library's (or the app's) objects does something. */
    private static Object ask(InvocationHandler theirs, String type, String method, Object... a) {
        try {
            Class<?> c = Class.forName("org.chromium.support_lib_boundary." + type, false, theirs.getClass().getClassLoader());
            for (Method m : c.getMethods()) {
                if (m.getName().equals(method) && m.getParameterCount() == a.length) return theirs.invoke(null, m, a);
            }
            throw new NoSuchMethodException(type + "." + method);
        } catch (RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IllegalStateException(e);
        }
    }

    /** SupportLibReflectionUtil.createWebViewProviderFactory. */
    public static InvocationHandler factory() {
        return new Ours() {
            @Override Object call(Method m, Object[] a) {
                switch (m.getName()) {
                    case "createWebView": return view(WkWebView.of((WebView) a[0]));
                    case "getWebkitToCompatConverter": return CONVERTER;
                    default: return unknown(m);
                }
            }
        };
    }

    private static final InvocationHandler CONVERTER = new Ours() {
        @Override Object call(Method m, Object[] a) {
            if (!m.getName().equals("convertWebMessagePort")) return unknown(m);
            return a[0] instanceof PortHandler ? ((PortHandler) a[0]).port : handler((Messages.Port) a[0]);
        }
    };

    private static InvocationHandler view(WkWebView web) {
        return new Ours() {
            @Override Object call(Method m, Object[] a) {
                switch (m.getName()) {
                    case "createWebMessageChannel": return handlers(Messages.channel());
                    case "postMessageToMainFrame": {
                        InvocationHandler message = (InvocationHandler) a[0];
                        web.messages.post(data(message), ports(message), (Uri) a[1]);
                        return null;
                    }
                    case "addWebMessageListener": {
                        InvocationHandler listener = (InvocationHandler) a[2];
                        web.messages.listen((String) a[0], (String[]) a[1], (message, origin, main, reply) ->
                                ask(listener, "WebMessageListenerBoundaryInterface", "onPostMessage", web.view(),
                                        message(message), origin, main, reply(reply)));
                        web.setScripts();
                        return null;
                    }
                    case "removeWebMessageListener":
                        web.messages.unlisten((String) a[0]);
                        web.setScripts();
                        return null;
                    case "addDocumentStartJavaScript": {
                        Object script = web.addDocumentScript((String) a[0], Messages.rules((String[]) a[1]));
                        return new Ours() {  // ScriptHandler
                            @Override Object call(Method m, Object[] a) {
                                if (!m.getName().equals("remove")) return unknown(m);
                                web.removeDocumentScript(script);
                                return null;
                            }
                        };
                    }
                    case "insertVisualStateCallback":
                        web.evaluate("1", r -> ask((InvocationHandler) a[1], "VisualStateCallbackBoundaryInterface", "onComplete", a[0]));
                        return null;
                    case "getWebViewClient": return web.client();
                    case "getWebChromeClient": return web.chrome();
                    default: return unknown(m);
                }
            }
        };
    }

    // ---- messages and ports ---------------------------------------------------------------

    private static final class PortHandler extends Ours {
        final Messages.Port port;

        PortHandler(Messages.Port port) { this.port = port; }

        @Override Object call(Method m, Object[] a) {
            switch (m.getName()) {
                case "postMessage": port.post(data((InvocationHandler) a[0]), ports((InvocationHandler) a[0])); return null;
                case "close": port.close(); return null;
                case "setWebMessageCallback": {
                    InvocationHandler callback = (InvocationHandler) a[0];
                    port.receive(callback == null ? null : message ->
                            ask(callback, "WebMessageCallbackBoundaryInterface", "onMessage", this, message(message)),
                            a.length > 1 ? (Handler) a[1] : null);
                    return null;
                }
                default: return unknown(m);
            }
        }
    }

    private static PortHandler handler(Messages.Port port) {
        if (port.compat == null) port.compat = new PortHandler(port);
        return (PortHandler) port.compat;
    }

    private static InvocationHandler[] handlers(Messages.Port[] ports) {
        InvocationHandler[] all = new InvocationHandler[ports.length];
        for (int i = 0; i < all.length; i++) all[i] = handler(ports[i]);
        return all;
    }

    /** A message for the app. */
    private static InvocationHandler message(Messages.Message message) {
        InvocationHandler[] ports = handlers(message.ports());
        return new Ours() {
            @Override Object call(Method m, Object[] a) {
                switch (m.getName()) {
                    case "getData": return message.data instanceof String ? message.data : null;
                    case "getMessagePayload": return payload(message.data);
                    case "getPorts": return ports;
                    default: return unknown(m);
                }
            }
        };
    }

    private static InvocationHandler payload(Object data) {
        return new Ours() {
            @Override Object call(Method m, Object[] a) {
                switch (m.getName()) {
                    case "getType": return data instanceof byte[] ? 1 : 0;
                    case "getAsString": return (String) data;
                    case "getAsArrayBuffer": return (byte[]) data;
                    default: return unknown(m);
                }
            }
        };
    }

    /** What the app's message holds: a string or bytes. */
    private static Object data(InvocationHandler message) {
        String[] can = (String[]) ask(message, "WebMessageBoundaryInterface", "getSupportedFeatures");
        if (can != null && (Arrays.asList(can).contains(BYTES) || Arrays.asList(can).contains(PAYLOAD))) {
            InvocationHandler payload = (InvocationHandler) ask(message, "WebMessageBoundaryInterface", "getMessagePayload");
            if (payload != null) return payloadOf(payload);
        }
        return ask(message, "WebMessageBoundaryInterface", "getData");
    }

    private static Object payloadOf(InvocationHandler payload) {
        String type = "WebMessagePayloadBoundaryInterface";
        return ask(payload, type, (int) ask(payload, type, "getType") == 1 ? "getAsArrayBuffer" : "getAsString");
    }

    private static WebMessagePort[] ports(InvocationHandler message) {
        InvocationHandler[] theirs = (InvocationHandler[]) ask(message, "WebMessageBoundaryInterface", "getPorts");
        WebMessagePort[] all = new WebMessagePort[theirs == null ? 0 : theirs.length];
        for (int i = 0; i < all.length; i++) all[i] = ((PortHandler) theirs[i]).port;
        return all;
    }

    @SuppressWarnings("unchecked")
    private static InvocationHandler reply(Messages.Reply reply) {
        return new Ours() {
            @Override Object call(Method m, Object[] a) throws Throwable {
                switch (m.getName()) {
                    case "postMessage": reply.post(a[0]); return null;
                    case "postMessageWithPayload": reply.post(payloadOf((InvocationHandler) a[0])); return null;
                    case "getOrCreatePeer":  // (the same object of the library's each time)
                        if (reply.peer == null) reply.peer = ((Callable<Object>) a[0]).call();
                        return reply.peer;
                    default: return unknown(m);
                }
            }
        };
    }
}
