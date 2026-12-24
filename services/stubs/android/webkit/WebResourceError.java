package android.webkit;

/** Compile-time only: the framework's class, whose constructor the public SDK hides. */
public abstract class WebResourceError {
    public WebResourceError() {}
    public abstract int getErrorCode();
    public abstract CharSequence getDescription();
}
