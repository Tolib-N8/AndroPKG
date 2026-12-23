package dev.andropkg.system.webview;

import android.content.Context;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.util.Base64;
import android.webkit.HttpAuthHandler;
import android.webkit.JsPromptResult;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import dev.andropkg.system.Hidden;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** What a page asks for that the app decides: its dialogs, permissions, passwords, certificates. */
final class WebQuestions {
    private WebQuestions() {}

    /** Where the answer goes: once. */
    static final class Answer {
        interface To { void answer(int code, String a, String b); }
        private To to;

        Answer(To to) { this.to = to; }

        void give(boolean yes, String a, String b) {
            To t;
            synchronized (this) {
                t = to;
                to = null;
            }
            if (t != null) t.answer(yes ? 1 : 0, a, b);
        }
    }

    static final int ALERT = 1, CONFIRM = 2, PROMPT = 3, UNLOAD = 4;  // (JsDialogHelper's)

    /** alert(), confirm(), prompt() and "leave this page?": the app's own dialog, or Android's. */
    static void dialog(int type, WebView view, WebChromeClient chrome, String url, String message, String value, Answer answer) {
        if (chrome == null) {
            answer.give(false, null, null);
            return;
        }
        Class<?> receiver = Hidden.cls("android.webkit.JsResult$ResultReceiver");
        Object done = Proxy.newProxyInstance(receiver.getClassLoader(), new Class<?>[] {receiver}, (p, m, a) -> {
            if (!m.getName().equals("onJsResultComplete")) return m.getName().equals("equals") ? (Object) (p == a[0]) : m.getName().equals("hashCode") ? (Object) 1 : null;
            answer.give((Boolean) Hidden.call(a[0], "getResult"), (String) Hidden.call(a[0], "getStringResult"), null);
            return null;
        });
        JsPromptResult result = (JsPromptResult) Hidden.newInstance(JsPromptResult.class, done);
        boolean taken = type == ALERT ? chrome.onJsAlert(view, url, message, result)
                : type == CONFIRM ? chrome.onJsConfirm(view, url, message, result)
                : type == PROMPT ? chrome.onJsPrompt(view, url, message, value, result)
                : chrome.onJsBeforeUnload(view, url, message, result);
        if (taken) return;
        Object helper = Hidden.newInstance(Hidden.cls("android.webkit.JsDialogHelper"), result, type, value, message, url);
        Hidden.call(helper, "showDialog", view.getContext());
    }

    static void password(WebView view, WebViewClient client, String host, String realm, boolean first, Answer answer) {
        client.onReceivedHttpAuthRequest(view, new HttpAuthHandler() {
            @Override public boolean useHttpAuthUsernamePassword() { return first; }
            @Override public void cancel() { answer.give(false, null, null); }
            @Override public void proceed(String user, String password) { answer.give(true, user, password); }
        }, host, realm);
    }

    static void certificate(WebView view, WebViewClient client, String url, String certificate, int kind, Answer answer) {
        SslError error = null;
        try {
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Base64.decode(certificate, Base64.DEFAULT)));
            error = new SslError(kind, new SslCertificate(c), url);
        } catch (CertificateException | RuntimeException e) {
            android.util.Log.w("andropkg-webview", "certificate of " + url, e);
        }
        if (error == null) {
            answer.give(false, null, null);
            return;
        }
        client.onReceivedSslError(view, new SslErrorHandler() {
            @Override public void cancel() { answer.give(false, null, null); }
            @Override public void proceed() { answer.give(true, null, null); }
        }, error);
    }

    /** The camera and the microphone: the app needs the permission itself, too. */
    static void capture(WebView view, WebChromeClient chrome, String origin, boolean camera, boolean microphone, Answer answer) {
        List<String> wanted = new ArrayList<>();
        if (camera) wanted.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE);
        if (microphone) wanted.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE);
        Context context = view.getContext();
        boolean held = (!camera || holds(context, android.Manifest.permission.CAMERA))
                && (!microphone || holds(context, android.Manifest.permission.RECORD_AUDIO));
        if (chrome == null) {
            answer.give(false, null, null);
            return;
        }
        chrome.onPermissionRequest(new PermissionRequest() {
            @Override public Uri getOrigin() { return Uri.parse(origin); }
            @Override public String[] getResources() { return wanted.toArray(new String[0]); }
            @Override public void grant(String[] resources) {
                answer.give(held && Arrays.asList(resources).containsAll(wanted), null, null);
            }
            @Override public void deny() { answer.give(false, null, null); }
        });
    }

    static void location(WebView view, WebChromeClient chrome, String origin, boolean enabled, Answer answer) {
        Context context = view.getContext();
        boolean held = holds(context, android.Manifest.permission.ACCESS_FINE_LOCATION)
                || holds(context, android.Manifest.permission.ACCESS_COARSE_LOCATION);
        if (chrome == null || !enabled || !held) {
            answer.give(false, null, null);
            return;
        }
        chrome.onGeolocationPermissionsShowPrompt(origin, (o, allow, retain) -> answer.give(allow, null, null));
    }

    private static boolean holds(Context context, String permission) {
        return context.checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }
}
