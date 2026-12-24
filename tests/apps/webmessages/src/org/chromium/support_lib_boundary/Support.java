package org.chromium.support_lib_boundary;

import android.net.Uri;
import android.os.Handler;
import android.webkit.WebMessagePort;
import android.webkit.WebView;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.Callable;

// The interfaces by which androidx.webkit and the WebView package know each other, as far as used here.
interface WebViewProviderFactoryBoundaryInterface {
    InvocationHandler createWebView(WebView view);
    InvocationHandler getWebkitToCompatConverter();
    String[] getSupportedFeatures();
}
interface WebkitToCompatConverterBoundaryInterface {
    InvocationHandler convertWebMessagePort(WebMessagePort port);
    Object convertWebMessagePort(InvocationHandler port);
}
interface WebViewProviderBoundaryInterface {
    InvocationHandler[] createWebMessageChannel();
    void postMessageToMainFrame(InvocationHandler message, Uri targetOrigin);
    void addWebMessageListener(String jsObjectName, String[] allowedOriginRules, InvocationHandler listener);
    void removeWebMessageListener(String jsObjectName);
    InvocationHandler addDocumentStartJavaScript(String script, String[] allowedOriginRules);
}
interface FeatureFlagHolderBoundaryInterface { String[] getSupportedFeatures(); }
interface WebMessageListenerBoundaryInterface extends FeatureFlagHolderBoundaryInterface {
    void onPostMessage(WebView view, InvocationHandler message, Uri sourceOrigin, boolean isMainFrame, InvocationHandler replyProxy);
}
interface WebMessageCallbackBoundaryInterface extends FeatureFlagHolderBoundaryInterface {
    void onMessage(InvocationHandler port, InvocationHandler message);
}
interface WebMessageBoundaryInterface extends FeatureFlagHolderBoundaryInterface {
    String getData();
    InvocationHandler getMessagePayload();
    InvocationHandler[] getPorts();
}
interface WebMessagePayloadBoundaryInterface extends FeatureFlagHolderBoundaryInterface {
    int getType();
    String getAsString();
    byte[] getAsArrayBuffer();
}
interface WebMessagePortBoundaryInterface {
    void postMessage(InvocationHandler message);
    void close();
    void setWebMessageCallback(InvocationHandler callback);
    void setWebMessageCallback(InvocationHandler callback, Handler handler);
}
interface JsReplyProxyBoundaryInterface {
    Object getOrCreatePeer(Callable<Object> creationCallable);
    void postMessage(String message);
    void postMessageWithPayload(InvocationHandler payload);
}
interface ScriptHandlerBoundaryInterface { void remove(); }

/** What androidx.webkit does with them (WebViewCompat, WebMessagePortCompat, JavaScriptReplyProxy). */
public final class Support {
    private static final String BYTES = "WEB_MESSAGE_ARRAY_BUFFER";

    /** A string or bytes, and ports. */
    public static final class Message {
        public final Object data;
        public final Port[] ports;
        public Message(Object data, Port... ports) { this.data = data; this.ports = ports; }
        @Override public String toString() {
            return data instanceof byte[] ? "bytes:" + new String((byte[]) data, StandardCharsets.UTF_8) : String.valueOf(data);
        }
    }
    public interface Listener { void message(WebView view, Message m, Uri origin, boolean mainFrame, Reply reply); }
    public interface Receiver { void message(Port port, Message m); }

    private static <T> T cast(Class<T> c, InvocationHandler h) {
        return h == null ? null : c.cast(Proxy.newProxyInstance(Support.class.getClassLoader(), new Class<?>[] {c}, h));
    }

    /** An object of the library's, asked with the methods of the other side's interfaces. */
    private static InvocationHandler handler(Object delegate) {
        return (proxy, method, args) -> {
            Method own = Class.forName(method.getDeclaringClass().getName(), true, delegate.getClass().getClassLoader())
                    .getDeclaredMethod(method.getName(), method.getParameterTypes());
            try {
                return own.invoke(delegate, args);
            } catch (InvocationTargetException e) {
                throw e.getTargetException();
            }
        };
    }

    private static WebViewProviderFactoryBoundaryInterface factory;
    private static WebViewProviderFactoryBoundaryInterface factory() {
        if (factory == null) {
            try {
                Class<?> glue = Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, WebView.getWebViewClassLoader());
                factory = cast(WebViewProviderFactoryBoundaryInterface.class,
                        (InvocationHandler) glue.getDeclaredMethod("createWebViewProviderFactory").invoke(null));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return factory;
    }
    public static boolean can(String feature) { return Arrays.asList(factory().getSupportedFeatures()).contains(feature); }

    private static final class Payload implements WebMessagePayloadBoundaryInterface {
        private final Object data;
        Payload(Object data) { this.data = data; }
        @Override public int getType() { return data instanceof byte[] ? 1 : 0; }
        @Override public String getAsString() { return (String) data; }
        @Override public byte[] getAsArrayBuffer() { return (byte[]) data; }
        @Override public String[] getSupportedFeatures() { return new String[0]; }
    }
    private static InvocationHandler handler(Message m) {
        return handler((Object) new WebMessageBoundaryInterface() {
            @Override public String getData() { return (String) m.data; }
            @Override public InvocationHandler getMessagePayload() { return handler((Object) new Payload(m.data)); }
            @Override public InvocationHandler[] getPorts() {
                InvocationHandler[] all = new InvocationHandler[m.ports.length];
                for (int i = 0; i < all.length; i++) all[i] = Proxy.getInvocationHandler(m.ports[i].port);
                return all;
            }
            @Override public String[] getSupportedFeatures() { return new String[] {BYTES}; }
        });
    }
    private static Message message(InvocationHandler h) {
        WebMessageBoundaryInterface m = cast(WebMessageBoundaryInterface.class, h);
        InvocationHandler[] theirs = m.getPorts();
        Port[] ports = new Port[theirs.length];
        for (int i = 0; i < ports.length; i++) ports[i] = new Port(theirs[i]);
        WebMessagePayloadBoundaryInterface p = cast(WebMessagePayloadBoundaryInterface.class, m.getMessagePayload());
        return new Message(p.getType() == 1 ? p.getAsArrayBuffer() : p.getAsString(), ports);
    }

    public static final class Port {
        private final WebMessagePortBoundaryInterface port;
        Port(InvocationHandler h) { port = cast(WebMessagePortBoundaryInterface.class, h); }
        /** The library's of one of the framework's, and back. */
        public static Port of(WebMessagePort port) {
            return new Port(cast(WebkitToCompatConverterBoundaryInterface.class, factory().getWebkitToCompatConverter()).convertWebMessagePort(port));
        }
        public WebMessagePort framework() {
            return (WebMessagePort) cast(WebkitToCompatConverterBoundaryInterface.class, factory().getWebkitToCompatConverter())
                    .convertWebMessagePort(Proxy.getInvocationHandler(port));
        }
        public void post(Message m) { port.postMessage(handler(m)); }
        public void close() { port.close(); }
        public void receive(Receiver r) {
            port.setWebMessageCallback(handler((Object) new WebMessageCallbackBoundaryInterface() {
                @Override public void onMessage(InvocationHandler port, InvocationHandler m) { r.message(new Port(port), message(m)); }
                @Override public String[] getSupportedFeatures() { return new String[] {BYTES}; }
            }));
        }
    }

    public static final class Reply {
        private final JsReplyProxyBoundaryInterface proxy;
        private Reply(JsReplyProxyBoundaryInterface proxy) { this.proxy = proxy; }
        public void post(Object data) {
            if (data instanceof String) proxy.postMessage((String) data);
            else proxy.postMessageWithPayload(handler((Object) new Payload(data)));
        }
    }

    private static WebViewProviderBoundaryInterface of(WebView view) {
        return cast(WebViewProviderBoundaryInterface.class, factory().createWebView(view));
    }
    public static Port[] channel(WebView view) {
        InvocationHandler[] h = of(view).createWebMessageChannel();
        return new Port[] {new Port(h[0]), new Port(h[1])};
    }
    public static void post(WebView view, Message m, Uri target) { of(view).postMessageToMainFrame(handler(m), target); }
    public static void listen(WebView view, String object, String[] rules, Listener listener) {
        of(view).addWebMessageListener(object, rules, handler((Object) new WebMessageListenerBoundaryInterface() {
            @Override public void onPostMessage(WebView view, InvocationHandler m, Uri origin, boolean main, InvocationHandler reply) {
                JsReplyProxyBoundaryInterface proxy = cast(JsReplyProxyBoundaryInterface.class, reply);
                listener.message(view, message(m), origin, main, (Reply) proxy.getOrCreatePeer(() -> new Reply(proxy)));
            }
            @Override public String[] getSupportedFeatures() { return new String[] {"WEB_MESSAGE_LISTENER", BYTES}; }
        }));
    }
    public static void unlisten(WebView view, String object) { of(view).removeWebMessageListener(object); }
    /** Its handler removes it. */
    public static Runnable script(WebView view, String script, String... rules) {
        return cast(ScriptHandlerBoundaryInterface.class, of(view).addDocumentStartJavaScript(script, rules))::remove;
    }
}
