package android.webkit;

import android.os.Handler;

/** The framework's, whose constructor is hidden. */
public abstract class WebMessagePort {
    public WebMessagePort() {}

    public abstract void postMessage(WebMessage message);
    public abstract void close();
    public abstract void setWebMessageCallback(WebMessageCallback callback);
    public abstract void setWebMessageCallback(WebMessageCallback callback, Handler handler);

    public abstract static class WebMessageCallback {
        public WebMessageCallback() {}
        public void onMessage(WebMessagePort port, WebMessage message) {}
    }
}
