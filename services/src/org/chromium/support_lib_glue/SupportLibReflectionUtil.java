package org.chromium.support_lib_glue;

import dev.andropkg.system.webview.Compat;
import java.lang.reflect.InvocationHandler;

/** What androidx.webkit looks for in the WebView package, by this name. */
public final class SupportLibReflectionUtil {
    private SupportLibReflectionUtil() {}

    public static InvocationHandler createWebViewProviderFactory() { return Compat.factory(); }
}
