package android.webkit;

/** Compile-time only: the framework's class, whose constructor the public SDK hides. */
public class HttpAuthHandler extends android.os.Handler {
    public HttpAuthHandler() {}
    public boolean useHttpAuthUsernamePassword() { return false; }
    public void cancel() {}
    public void proceed(String username, String password) {}
}
