package dev.andropkg.system.webview;

import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.ValueCallback;
import android.webkit.WebView;

/** android.webkit.CookieManager on WebKit's cookie store. */
final class Cookies extends CookieManager {
    private volatile boolean accept = true, others;

    private static void answer(ValueCallback<Boolean> callback, boolean value) {
        if (callback != null) new Handler(Looper.getMainLooper()).post(() -> callback.onReceiveValue(value));
    }

    @Override public boolean acceptCookie() { return accept; }

    @Override
    public void setAcceptCookie(boolean a) {
        accept = a;
        WkWebView.nativeCookiePolicy(accept, others);
    }

    @Override public boolean acceptThirdPartyCookies(WebView v) { return others; }

    @Override
    public void setAcceptThirdPartyCookies(WebView v, boolean a) {
        others = a;
        WkWebView.nativeCookiePolicy(accept, others);
    }

    @Override public void flush() {}
    @Override public void setCookie(String url, String value) { WkWebView.nativeSetCookie(url, value); }

    @Override
    public void setCookie(String url, String value, ValueCallback<Boolean> callback) {
        answer(callback, WkWebView.nativeSetCookie(url, value));
    }

    @Override public String getCookie(String url) { return WkWebView.nativeGetCookie(url); }
    @Override public boolean hasCookies() { return WkWebView.nativeHasCookies(); }
    @Override public void removeAllCookie() { WkWebView.nativeRemoveCookies(false); }
    @Override public void removeAllCookies(ValueCallback<Boolean> callback) { answer(callback, WkWebView.nativeRemoveCookies(false)); }
    @Override public void removeExpiredCookie() {}
    @Override public void removeSessionCookie() { WkWebView.nativeRemoveCookies(true); }
    @Override public void removeSessionCookies(ValueCallback<Boolean> callback) { answer(callback, WkWebView.nativeRemoveCookies(true)); }
}
