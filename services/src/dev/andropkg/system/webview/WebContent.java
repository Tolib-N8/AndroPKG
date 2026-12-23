package dev.andropkg.system.webview;

import android.content.Context;
import android.content.res.Resources;
import android.net.Uri;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.webkit.WebResourceResponse;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * What a page loads through the app: what WebViewClient.shouldInterceptRequest answers, files of
 * the APK (file:///android_asset/, file:///android_res/), files and content: URIs. The rest goes
 * to the network (web_content.mm). Runs on threads of its own, as shouldInterceptRequest does on
 * Android.
 */
final class WebContent {
    private static final String TAG = "andropkg-webview";
    private static final ExecutorService THREADS = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "WebContent");
        t.setDaemon(true);
        return t;
    });

    // NSURLError codes (WkWebView.ERRORS has Chromium's names for them).
    static final int NOT_FOUND = -1100, DENIED = -1102, FAILED = -1, CLEARTEXT = -1022;

    private WebContent() {}

    static final class Request {
        final long task;
        final String url, method, page;
        final Map<String, String> headers = new HashMap<>();
        final boolean main;

        Request(long task, String url, String method, String[] headers, String page, boolean main) {
            this.task = task;
            this.url = url;
            this.method = method;
            this.page = page;
            this.main = main;
            for (int i = 0; i + 1 < headers.length; i += 2) this.headers.put(headers[i], headers[i + 1]);
        }
    }

    static void serve(WkWebView view, Request r) {
        THREADS.execute(() -> {
            int error;
            try {
                error = answer(view, r);
            } catch (FileNotFoundException | Resources.NotFoundException e) {
                error = NOT_FOUND;
            } catch (SecurityException e) {
                error = DENIED;
            } catch (Throwable t) {
                Log.w(TAG, "request for " + WkWebView.brief(r.url), t);
                error = FAILED;
            }
            if (error == 0) return;
            if (!r.main) view.resourceFailed(r, error);
            WkWebView.nativeFinish(r.task, error);
        });
    }

    /** 0: answered (or on its way); else an NSURLError code. */
    private static int answer(WkWebView view, Request r) throws IOException {
        view.resource(r.url);
        WebResourceResponse own = view.intercept(r);
        Uri uri = Uri.parse(r.url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (own != null) {
            List<String> headers = new ArrayList<>();
            Map<String, String> given = own.getResponseHeaders();
            for (Map.Entry<String, String> h : (given != null ? given : Collections.<String, String>emptyMap()).entrySet()) {
                headers.add(h.getKey());
                headers.add(h.getValue());
            }
            InputStream data = own.getData();
            int status = own.getStatusCode() > 0 ? own.getStatusCode() : data != null ? 200 : 404;
            String mime = own.getMimeType() != null ? own.getMimeType() : type(r.url);
            // (Apps give "text/html; charset=utf-8" as a type, too.)
            int semicolon = mime.indexOf(';');
            send(r, status, semicolon > 0 ? mime.substring(0, semicolon).trim() : mime, own.getEncoding(), data,
                    headers.toArray(new String[0]));
            return 0;
        }
        if (scheme.startsWith("http")) {
            if (view.settings.getBlockNetworkLoads()) return DENIED;
            if (!WkWebView.mayLoad(uri)) return CLEARTEXT;
            WkWebView.nativeNetwork(r.task);
            return 0;
        }
        Context context = view.context();
        String path = uri.getPath() != null ? uri.getPath() : "";
        InputStream in;
        String mime = type(path);
        if (scheme.equals("content")) {
            if (!view.settings.getAllowContentAccess()) return DENIED;
            in = context.getContentResolver().openInputStream(uri);
            String given = context.getContentResolver().getType(uri);
            if (given != null) mime = given;
        } else if (path.startsWith("/android_asset/")) {
            in = context.getAssets().open(path.substring("/android_asset/".length()));
        } else if (path.startsWith("/android_res/")) {
            List<String> parts = uri.getPathSegments();  // android_res, type, name.extension
            if (parts.size() < 3) return NOT_FOUND;
            String name = parts.get(2);
            int dot = name.indexOf('.');
            int id = context.getResources().getIdentifier(dot < 0 ? name : name.substring(0, dot), parts.get(1), context.getPackageName());
            in = context.getResources().openRawResource(id);
        } else {
            File file = new File(path);
            if (!view.settings.getAllowFileAccess() || !within(view, r, file, mime)) return DENIED;
            in = new FileInputStream(file);
        }
        in = new BufferedInputStream(in, 4096);
        send(r, 200, mime, encoding(in, mime, view.settings.getDefaultTextEncodingName()), in, new String[0]);
        return 0;
    }

    /**
     * WebKit doesn't say what a page wants a file for. On Android, scripts can't read files unless
     * the app allows it: pages from files get what is next to them, and elsewhere what is shown or run.
     */
    private static boolean within(WkWebView view, Request r, File file, String mime) throws IOException {
        if (r.main || view.settings.getAllowFileAccessFromFileURLs() || view.settings.getAllowUniversalAccessFromFileURLs()) return true;
        Uri page = r.page != null ? Uri.parse(r.page) : Uri.EMPTY;
        String from = "file".equals(page.getScheme()) && page.getPath() != null ? page.getPath() : "";
        if (from.startsWith("/android_asset/") || from.startsWith("/android_res/")) return true;  // the app's own page
        File folder = new File(from).getCanonicalFile().getParentFile();
        if (folder != null && folder.getParent() != null && file.getCanonicalPath().startsWith(folder.getPath() + "/")) return true;
        return mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/") || mime.startsWith("font/")
                || mime.equals("text/css") || mime.equals("text/javascript");
    }

    private static void send(Request r, int status, String mime, String encoding, InputStream data, String[] headers) throws IOException {
        try (InputStream in = data) {
            if (!WkWebView.nativeRespond(r.task, status, mime, encoding, -1, headers)) return;
            byte[] buffer = new byte[1 << 16];
            for (int n; in != null && (n = in.read(buffer)) >= 0; ) {
                if (n > 0 && !WkWebView.nativeData(r.task, buffer, n)) return;  // no longer wanted
            }
        }
        WkWebView.nativeFinish(r.task, 0);
    }

    /** A text without one of its own has the app's default encoding. */
    private static String encoding(InputStream in, String mime, String otherwise) throws IOException {
        if (!mime.startsWith("text/") && !mime.contains("json") && !mime.contains("xml")) return null;
        if (!mime.equals("text/html")) return otherwise;
        in.mark(2048);
        byte[] start = new byte[1024];
        int n = Math.max(0, in.read(start));
        in.reset();
        return new String(start, 0, n, "ISO-8859-1").toLowerCase().contains("charset=") ? null : otherwise;
    }

    static String type(String path) {
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        String extension = path.substring(path.lastIndexOf('.') + 1).toLowerCase();
        switch (extension) {
            case "html": case "htm": return "text/html";
            case "js": case "mjs": return "text/javascript";
            case "css": return "text/css";
            case "json": case "map": return "application/json";
            case "svg": return "image/svg+xml";
            case "wasm": return "application/wasm";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "xhtml": return "application/xhtml+xml";
            case "txt": case "md": return "text/plain";
            default:
                String known = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension);
                return known != null ? known : "application/octet-stream";
        }
    }
}
