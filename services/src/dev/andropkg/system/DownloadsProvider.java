package dev.andropkg.system;

import android.app.DownloadManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "downloads" content provider, DownloadManager's other half (com.android.providers.downloads):
 * enqueue() inserts a row, query() reads them, remove() deletes them. The files are fetched here,
 * three at a time, and as on Android a download outlives the app: one that is cut off (no network,
 * the app closed) goes on where it stopped, the next time the app runs at the latest.
 */
public final class DownloadsProvider extends ContentProvider {
    static final String AUTHORITY = "downloads";
    private static final String TAG = "andropkg-downloads";
    private static final Uri MINE = Uri.parse("content://downloads/my_downloads"),
            ALL = Uri.parse("content://downloads/all_downloads");

    // Downloads.Impl
    private static final int PENDING = 190, RUNNING = 192, PAUSED_BY_APP = 193, WAITING_TO_RETRY = 194,
            WAITING_FOR_NETWORK = 195, QUEUED_FOR_WIFI = 196, SUCCESS = 200, CANNOT_RESUME = 489, FILE_ERROR = 492,
            UNHANDLED_REDIRECT = 493, UNHANDLED_HTTP_CODE = 494, HTTP_DATA_ERROR = 495, TOO_MANY_REDIRECTS = 497,
            INSUFFICIENT_SPACE = 498;
    private static final int DESTINATION_FILE_URI = 4, NOT_DOWNLOADED_HERE = 6 /* addCompletedDownload */;
    private static final int NOTIFY_COMPLETED = 1, NOTIFY_ONLY_COMPLETION = 3;
    private static final int MAX_FAILURES = 5, MAX_REDIRECTS = 7;

    /** What the app may set. (Others it gives are ignored: there are ones for the provider's own use.) */
    private static final Set<String> COLUMNS = new HashSet<>(Arrays.asList("uri", "destination", "hint", "_data", "mimetype",
            "title", "description", "status", "control", "numfailed", "notificationpackage", "visibility", "total_bytes",
            "current_bytes", "scanned", "mediaprovider_uri", "mediastore_uri", "is_visible_in_downloads_ui", "allow_metered",
            "allow_roaming", "allowed_network_types", "is_public_api", "allow_write", "deleted", "flags"));

    private static DownloadsProvider instance;
    private static Object holder;

    private SQLiteDatabase db;
    private final ExecutorService workers = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "download");
        t.setDaemon(true);
        return t;
    });
    /** Decides what goes on when (kick()), whatever the workers are busy with. */
    private final ExecutorService clerk = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "downloads");
        t.setDaemon(true);
        return t;
    });
    private final Map<Long, Transfer> transfers = new HashMap<>();  // queued or running
    private final Handler main = new Handler(Looper.getMainLooper());

    // ---- the provider ----

    static ProviderInfo info() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.providers.downloads.DownloadProvider";
        info.packageName = "com.android.providers.downloads";
        info.exported = info.grantUriPermissions = info.enabled = true;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.myUid();
        return info;
    }

    static synchronized DownloadsProvider instance() {
        if (instance == null) {
            instance = new DownloadsProvider();
            instance.attachInfo(SystemIntents.app(), info());
        }
        return instance;
    }

    /** ContentProviderHolder of the provider. */
    static synchronized Object holder() {
        if (holder == null) {
            holder = Hidden.newInstance(Hidden.cls("android.app.ContentProviderHolder"), info());
            Hidden.setField(holder, "provider", Hidden.call(instance(), "getIContentProvider"));
            Hidden.setField(holder, "connection", new Binder());
            Hidden.setField(holder, "noReleaseNeeded", true);
        }
        return holder;
    }

    private static File store() { return new File(AndroPkgSystem.dataDir, "andropkg_downloads.db"); }

    /** The app runs (or is in front again): what was cut off goes on. */
    static void resume() {
        if (!store().exists()) return;
        DownloadsProvider p = instance();
        p.clerk.execute(() -> {
            ContentValues v = new ContentValues();
            v.put("numfailed", 0);
            v.put("status", PENDING);
            p.db.update("downloads", v, "status IN (" + WAITING_TO_RETRY + "," + RUNNING + ")" + p.notActive(), null);
            p.kick();
        });
    }

    private String notActive() {
        synchronized (transfers) {
            return transfers.isEmpty() ? "" : " AND _id NOT IN (" + android.text.TextUtils.join(",", transfers.keySet()) + ")";
        }
    }

    @Override
    public boolean onCreate() {
        db = SQLiteDatabase.openOrCreateDatabase(store(), null);
        if (db.getVersion() == 0) {
            db.execSQL("CREATE TABLE downloads (_id INTEGER PRIMARY KEY AUTOINCREMENT, uri TEXT, destination INTEGER, hint TEXT,"
                    + " _data TEXT, mimetype TEXT, title TEXT, description TEXT DEFAULT '', status INTEGER DEFAULT 190,"
                    + " control INTEGER DEFAULT 0, numfailed INTEGER DEFAULT 0, lastmod INTEGER, notificationpackage TEXT,"
                    + " visibility INTEGER DEFAULT 0, total_bytes INTEGER DEFAULT -1, current_bytes INTEGER DEFAULT 0,"
                    + " validator TEXT, scanned INTEGER DEFAULT 2, mediaprovider_uri TEXT, mediastore_uri TEXT,"
                    + " is_visible_in_downloads_ui INTEGER DEFAULT 1, allow_metered INTEGER DEFAULT 1,"
                    + " allow_roaming INTEGER DEFAULT 1, allowed_network_types INTEGER DEFAULT -1, is_public_api INTEGER DEFAULT 1,"
                    + " allow_write INTEGER DEFAULT 0, deleted INTEGER DEFAULT 0, flags INTEGER DEFAULT 0, headers TEXT,"
                    + " errorMsg TEXT)");
            // Under DownloadManager's own names too; it works out "local_uri" and "reason" itself.
            db.execSQL("CREATE VIEW rows AS SELECT *, _data AS local_filename, mimetype AS media_type, total_bytes AS total_size,"
                    + " lastmod AS last_modified_timestamp, current_bytes AS bytes_so_far, title AS _display_name,"
                    + " total_bytes AS _size, 'placeholder' AS local_uri, 'placeholder' AS reason FROM downloads");
            db.setVersion(1);
        }
        ConnectivityManagerImpl.INSTANCE.watch(() -> clerk.execute(this::kick));
        return true;
    }

    /** "/my_downloads/<id>": the id; -1 for all of them. */
    private static long idOf(Uri uri) {
        return uri.getPathSegments().size() < 2 ? -1 : Long.parseLong(uri.getPathSegments().get(1));
    }

    private static String where(Uri uri, String selection) {
        long id = idOf(uri);
        String s = selection == null || selection.isEmpty() ? "1" : "(" + selection + ")";
        return id < 0 ? s : s + " AND _id=" + id;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        Cursor c = db.query("rows", projection, where(uri, selection), args, null, null, order);
        c.setNotificationUri(getContext().getContentResolver(), uri);
        return c;
    }

    @Override
    public String getType(Uri uri) {
        long id = idOf(uri);
        if (id < 0) return "vnd.android.cursor.dir/download";
        try (Cursor c = row(id)) {
            return c.moveToFirst() ? c.getString(c.getColumnIndexOrThrow("mimetype")) : null;
        }
    }

    private Cursor row(long id) { return db.rawQuery("SELECT * FROM rows WHERE _id=" + id, null); }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        ContentValues v = known(values);
        // The request's headers: "http_header_<n>" = "name: value".
        StringBuilder headers = new StringBuilder();
        for (String k : values.keySet()) {
            if (k.startsWith("http_header_")) headers.append(values.getAsString(k)).append('\n');
        }
        v.put("headers", headers.toString());
        v.put("lastmod", System.currentTimeMillis());
        Integer destination = v.getAsInteger("destination");
        boolean ready = destination != null && destination == NOT_DOWNLOADED_HERE;
        if (!ready) v.put("status", PENDING);
        else v.put("current_bytes", v.getAsLong("total_bytes"));
        long id = db.insertOrThrow("downloads", null, v);
        Log.i(TAG, "download " + id + (ready ? " (there already)" : "") + ": " + address(v.getAsString("uri")));
        if (ready) scan(id);
        changed(id);
        clerk.execute(this::kick);
        return ContentUris.withAppendedId(MINE, id);
    }

    /** For the log: without what may be secret in it. */
    private static String address(String uri) {
        int q = uri == null ? -1 : uri.indexOf('?');
        return q < 0 ? uri : uri.substring(0, q) + "?...";
    }

    private static ContentValues known(ContentValues values) {
        ContentValues v = new ContentValues();
        for (Map.Entry<String, Object> e : values.valueSet()) {
            if (!COLUMNS.contains(e.getKey())) continue;
            Object o = e.getValue();
            if (o instanceof Boolean) v.put(e.getKey(), (Boolean) o ? 1 : 0);
            else v.put(e.getKey(), o == null ? null : o.toString());
        }
        return v;
    }

    private Set<Long> ids(Uri uri, String selection, String[] args) {
        Set<Long> ids = new HashSet<>();
        try (Cursor c = db.query("rows", new String[] {"_id"}, where(uri, selection), args, null, null, null)) {
            while (c.moveToNext()) ids.add(c.getLong(0));
        }
        return ids;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        ContentValues v = known(values);
        if (v.size() == 0) return 0;
        Set<Long> ids = ids(uri, selection, args);
        for (long id : ids) {
            db.update("downloads", v, "_id=" + id, null);
            if (v.containsKey("status") || v.containsKey("control")) cancel(id);  // (restartDownload, a pause)
            changed(id);
        }
        clerk.execute(this::kick);
        return ids.size();
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        Set<Long> ids = ids(uri, selection, args);
        for (long id : ids) {
            String path = null;
            try (Cursor c = row(id)) {
                if (c.moveToFirst()) path = c.getString(c.getColumnIndexOrThrow("_data"));
            }
            db.delete("downloads", "_id=" + id, null);
            cancel(id);
            HostNotifications.cancel(key(id), NotificationManagerImpl.instance.badgeNow());
            if (path != null && new File(path).delete()) MediaStoreProvider.instance().removed(new File(path));
            Log.i(TAG, "download " + id + " removed");
            changed(id);
        }
        return ids.size();
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        try (Cursor c = row(idOf(uri))) {
            String path = c.moveToFirst() ? c.getString(c.getColumnIndexOrThrow("_data")) : null;
            if (path == null) throw new FileNotFoundException("no file of " + uri);
            return ParcelFileDescriptor.open(new File(path), ParcelFileDescriptor.parseMode(mode));
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        // DownloadManager.Request.setDestinationInExternalPublicDir
        if (method.equals("create_external_public_dir")) {
            Environment.getExternalStoragePublicDirectory(extras.getString("dir_type")).mkdirs();
        }
        return null;
    }

    private void changed(long id) {
        ContentServiceImpl.INSTANCE.changed(ContentUris.withAppendedId(MINE, id));
        ContentServiceImpl.INSTANCE.changed(ContentUris.withAppendedId(ALL, id));
    }

    // ---- which to fetch ----

    /** Starts what can go on now; tells the others what they wait for. (On `clerk`.) */
    private void kick() {
        ConnectivityManagerImpl net = ConnectivityManagerImpl.INSTANCE;
        try (Cursor c = db.rawQuery("SELECT _id, status, control, allowed_network_types, allow_metered FROM downloads"
                + " WHERE status BETWEEN 100 AND 199 ORDER BY _id", null)) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                int status = c.getInt(1), networks = c.getInt(3);
                synchronized (transfers) {
                    if (transfers.containsKey(id)) continue;
                }
                boolean allowed = (networks & (net.cellular() ? DownloadManager.Request.NETWORK_MOBILE
                        : DownloadManager.Request.NETWORK_WIFI)) != 0 && (c.getInt(4) != 0 || !net.metered());
                int wait = c.getInt(2) != 0 ? PAUSED_BY_APP : !net.connected() ? WAITING_FOR_NETWORK
                        : !allowed ? QUEUED_FOR_WIFI : status == WAITING_TO_RETRY ? WAITING_TO_RETRY : 0;
                if (wait != 0) {
                    if (wait != status) set(id, "status", wait);
                    continue;
                }
                Transfer t = new Transfer(id);
                synchronized (transfers) {
                    transfers.put(id, t);
                }
                workers.execute(t);
            }
        }
        boolean busy;
        synchronized (transfers) {
            busy = !transfers.isEmpty();
        }
        HostBridge.keepRunning("downloads", busy);
    }

    private void cancel(long id) {
        synchronized (transfers) {
            Transfer t = transfers.get(id);
            if (t != null) t.cancelled = true;  // (it ends at the next bytes; then kick() sees to the row)
        }
    }

    private void set(long id, Object... namesAndValues) {
        ContentValues v = new ContentValues();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            Object o = namesAndValues[i + 1];
            v.put((String) namesAndValues[i], o == null ? null : o.toString());
        }
        v.put("lastmod", System.currentTimeMillis());
        db.update("downloads", v, "_id=" + id, null);
        changed(id);
    }

    // ---- fetching one ----

    private static final class Stop extends Exception {
        final int status;
        Stop(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private final class Transfer implements Runnable {
        final long id;
        volatile boolean cancelled;
        private String uri, hint, path, mime, title, validator, headers;
        private long current, total;
        private int destination, failures, retryAfter;
        private boolean progress;

        Transfer(long id) { this.id = id; }

        @Override
        public void run() {
            try {
                if (!cancelled) download();
            } finally {
                synchronized (transfers) {
                    transfers.remove(id);
                }
                clerk.execute(DownloadsProvider.this::kick);
            }
        }

        private void download() {
            int status;
            String error = null;
            try (Cursor c = row(id)) {
                if (!c.moveToFirst()) return;
                uri = c.getString(c.getColumnIndexOrThrow("uri"));
                hint = c.getString(c.getColumnIndexOrThrow("hint"));
                path = c.getString(c.getColumnIndexOrThrow("_data"));
                mime = c.getString(c.getColumnIndexOrThrow("mimetype"));
                title = c.getString(c.getColumnIndexOrThrow("title"));
                validator = c.getString(c.getColumnIndexOrThrow("validator"));
                headers = c.getString(c.getColumnIndexOrThrow("headers"));
                total = c.getLong(c.getColumnIndexOrThrow("total_bytes"));
                destination = c.getInt(c.getColumnIndexOrThrow("destination"));
                failures = c.getInt(c.getColumnIndexOrThrow("numfailed"));
            }
            try {
                set(id, "status", RUNNING);
                File have = path == null ? null : new File(path);
                // What the file has, as long as the server can tell whether it is still the same one.
                current = have != null && validator != null ? have.length() : 0;
                fetch(new URL(uri));
                status = SUCCESS;
            } catch (Stop e) {
                status = e.status;
                error = e.getMessage();
            } catch (IOException e) {
                status = HTTP_DATA_ERROR;
                error = e.toString();
            } catch (RuntimeException e) {  // (a malformed address or header)
                Log.w(TAG, "download " + id, e);
                status = UNHANDLED_HTTP_CODE;
                error = e.toString();
            }
            if (cancelled) return;  // removed, paused or started again: what that has set stays
            if (status == HTTP_DATA_ERROR || status == 500 || status == 503) {
                failures = progress ? 1 : failures + 1;
                if (failures < MAX_FAILURES) {
                    long delay = Math.max(retryAfter, 5 << (failures - 1)) * 1000L;
                    status = ConnectivityManagerImpl.INSTANCE.connected() ? WAITING_TO_RETRY : WAITING_FOR_NETWORK;
                    main.postDelayed(() -> clerk.execute(() -> {
                        db.execSQL("UPDATE downloads SET status=" + PENDING + " WHERE _id=" + id + " AND status=" + WAITING_TO_RETRY);
                        kick();
                    }), delay);
                }
            }
            Log.i(TAG, "download " + id + (status == SUCCESS ? " complete: " + path + " (" + current + " bytes, " + mime + ")"
                    : " stopped, status " + status + " at " + current + ": " + error));
            if (status == SUCCESS) {
                set(id, "status", status, "current_bytes", current, "total_bytes", current, "errorMsg", null);
                scan(id);
            } else {
                set(id, "status", status, "numfailed", failures, "errorMsg", error, "current_bytes", current);
                if (status >= 400 && path != null) new File(path).delete();
            }
            if (status >= SUCCESS) finished(id, status == SUCCESS, mime, title);
        }

        private void fetch(URL url) throws IOException, Stop {
            for (int redirects = 0; redirects < MAX_REDIRECTS; redirects++) {
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                try {
                    c.setInstanceFollowRedirects(false);
                    c.setConnectTimeout(20_000);
                    c.setReadTimeout(20_000);
                    boolean agent = false;
                    for (String h : headers == null ? new String[0] : headers.split("\n")) {
                        int colon = h.indexOf(':');
                        if (colon <= 0) continue;
                        agent |= h.regionMatches(true, 0, "User-Agent", 0, colon);
                        c.addRequestProperty(h.substring(0, colon).trim(), h.substring(colon + 1).trim());
                    }
                    if (!agent) {
                        c.setRequestProperty("User-Agent", "AndroidDownloadManager/" + Build.VERSION.RELEASE + " (Linux; U; Android "
                                + Build.VERSION.RELEASE + "; " + Build.MODEL + " Build/" + Build.ID + ")");
                    }
                    c.setRequestProperty("Accept-Encoding", "identity");  // (the size and the ranges are the file's)
                    if (current > 0) {
                        c.setRequestProperty("If-Range", validator);
                        c.setRequestProperty("Range", "bytes=" + current + "-");
                    }
                    int code = c.getResponseCode();
                    if (cancelled) throw new Stop(PAUSED_BY_APP, "cancelled");
                    switch (code) {
                        case 200:
                            current = 0;
                            describe(c, url);
                            receive(c, false);
                            return;
                        case 206:
                            if (current == 0) throw new Stop(CANNOT_RESUME, "a part of the file was not asked for");
                            receive(c, true);
                            return;
                        case 301: case 302: case 303: case 307: case 308:
                            url = new URL(url, c.getHeaderField("Location"));
                            continue;
                        case 416:
                            if (current > 0 && current == total) return;  // (all of it is there)
                            if (current == 0) throw new Stop(code, c.getResponseMessage());
                            current = 0;
                            continue;
                        case 503:
                            retryAfter = Math.min(24 * 60 * 60, Math.max(0, c.getHeaderFieldInt("Retry-After", 0)));
                            throw new Stop(code, c.getResponseMessage());
                        default:
                            throw new Stop(code >= 400 && code < 600 ? code : code >= 300 && code < 400 ? UNHANDLED_REDIRECT
                                    : UNHANDLED_HTTP_CODE, code + " " + c.getResponseMessage());
                    }
                } finally {
                    c.disconnect();
                }
            }
            throw new Stop(TOO_MANY_REDIRECTS, "too many redirects");
        }

        /** What the server says of the file, and where it goes. */
        private void describe(HttpURLConnection c, URL url) throws Stop {
            total = c.getContentLengthLong();
            validator = c.getHeaderField("ETag");
            if (validator != null && validator.startsWith("W/")) validator = null;
            if (validator == null) validator = c.getHeaderField("Last-Modified");
            if (!"bytes".equals(c.getHeaderField("Accept-Ranges")) && c.getHeaderField("ETag") == null) validator = null;
            String name = fileName(c.getHeaderField("Content-Disposition"), url);
            if (mime == null) {
                mime = c.getContentType();
                int semi = mime == null ? -1 : mime.indexOf(';');
                if (semi >= 0) mime = mime.substring(0, semi);
                if (mime != null) mime = mime.trim().toLowerCase(Locale.ROOT);
                String own = MediaStoreProvider.mime(destination == DESTINATION_FILE_URI ? Uri.parse(hint).getLastPathSegment() : name);
                if (own != null && (mime == null || mime.isEmpty() || mime.equals("application/octet-stream"))) mime = own;
            }
            if (path == null) path = place(name).getPath();
            if (title == null || title.isEmpty()) title = new File(path).getName();
            set(id, "total_bytes", total, "current_bytes", 0, "validator", validator, "mimetype", mime, "_data", path, "title", title);
        }

        private File place(String name) throws Stop {
            File to;
            if (destination == DESTINATION_FILE_URI) {
                to = new File(Uri.parse(hint).getPath());
            } else {
                String ext = name.lastIndexOf('.') > 0 || mime == null ? null
                        : MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                to = new File(new File(AndroPkgSystem.dataDir, "andropkg_downloads"), ext == null ? name : name + "." + ext);
            }
            name = to.getName();
            int dot = name.lastIndexOf('.');
            String base = dot < 0 ? name : name.substring(0, dot), suffix = dot < 0 ? "" : name.substring(dot);
            to.getParentFile().mkdirs();
            try {
                for (int i = 1; !to.createNewFile(); i++) to = new File(to.getParentFile(), base + "-" + i + suffix);
            } catch (IOException e) {
                throw new Stop(FILE_ERROR, to + ": " + e.getMessage());
            }
            return to;
        }

        private void receive(HttpURLConnection c, boolean append) throws IOException, Stop {
            File file = new File(path);
            if (total >= 0 && file.getParentFile().getUsableSpace() < total - current) {
                throw new Stop(INSUFFICIENT_SPACE, "no space for " + total + " bytes");
            }
            if (append) Log.i(TAG, "download " + id + " goes on at " + current + " of " + total);
            long told = SystemClock.uptimeMillis();
            try (InputStream in = c.getInputStream(); FileOutputStream out = open(file, append)) {
                byte[] b = new byte[1 << 16];
                for (int n; (n = in.read(b)) >= 0; ) {
                    if (cancelled) throw new Stop(PAUSED_BY_APP, "cancelled");
                    try {
                        out.write(b, 0, n);
                    } catch (IOException e) {
                        throw new Stop(FILE_ERROR, e.toString());
                    }
                    current += n;
                    progress = true;
                    if (SystemClock.uptimeMillis() - told >= 500) {
                        told = SystemClock.uptimeMillis();
                        set(id, "current_bytes", current);
                    }
                }
            }
            if (total >= 0 && current < total) throw new Stop(HTTP_DATA_ERROR, "the server closed the connection");
        }

        private FileOutputStream open(File file, boolean append) throws Stop {
            try {
                return new FileOutputStream(file, append);
            } catch (IOException e) {
                throw new Stop(FILE_ERROR, e.toString());
            }
        }
    }

    private static final Pattern DISPOSITION =
            Pattern.compile("filename(\\*)?\\s*=\\s*(\"((?:\\\\.|[^\"\\\\])*)\"|[^;]*)", Pattern.CASE_INSENSITIVE);

    /** The file's name by the server's word, else by its address. */
    private static String fileName(String disposition, URL url) {
        String name = null;
        Matcher m = DISPOSITION.matcher(disposition == null ? "" : disposition);
        while (m.find()) {
            String v = m.group(3) != null ? m.group(3).replaceAll("\\\\(.)", "$1") : m.group(2).trim();
            if (m.group(1) != null) {  // filename*=UTF-8''%e2%82%ac.txt
                int quote = v.lastIndexOf('\'');
                name = Uri.decode(v.substring(quote + 1));
                break;
            }
            name = v;
        }
        if (name == null || name.isEmpty()) name = Uri.decode(url.getPath());
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\x00-\\x1f\"*:<>?\\\\|\\x7f]", "_").trim();
        if (name.length() > 120) name = name.substring(name.length() - 120);
        return name.isEmpty() || name.equals(".") || name.equals("..") ? "downloadfile" : name;
    }

    // ---- when one is done ----

    /** Media in shared storage goes into the MediaStore. */
    private void scan(long id) {
        try (Cursor c = row(id)) {
            if (!c.moveToFirst()) return;
            String path = c.getString(c.getColumnIndexOrThrow("_data"));
            if (path == null || c.getInt(c.getColumnIndexOrThrow("scanned")) == 2
                    || !path.startsWith(StorageManagerImpl.PRIMARY + "/")) return;
            Uri u = MediaStoreProvider.instance().addPicked(new File(path));
            if (u != null) set(id, "mediaprovider_uri", u, "mediastore_uri", u, "scanned", 1);
        }
    }

    private static String key(long id) { return "downloads::" + id; }

    private void finished(long id, boolean ok, String mime, String title) {
        Context app = SystemIntents.app();
        app.sendBroadcast(new Intent(DownloadManager.ACTION_DOWNLOAD_COMPLETE).setPackage(app.getPackageName())
                .putExtra(DownloadManager.EXTRA_DOWNLOAD_ID, id));
        int visibility;
        long size;
        try (Cursor c = row(id)) {
            if (!c.moveToFirst()) return;
            visibility = c.getInt(c.getColumnIndexOrThrow("visibility"));
            size = c.getLong(c.getColumnIndexOrThrow("total_bytes"));
        }
        if (visibility != NOTIFY_COMPLETED && visibility != NOTIFY_ONLY_COMPLETION) return;
        if (!HostPermissions.hostAllows(HostPermissions.NOTIFICATIONS)) return;  // (it is Android's, not the app's)
        String text = ok ? android.text.format.Formatter.formatFileSize(app, size)
                : app.getString(app.getResources().getIdentifier("httpError", "string", "android"));  // (a network error)
        Intent view = new Intent(Intent.ACTION_VIEW).setDataAndType(ContentUris.withAppendedId(ALL, id), mime)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Notification n = new Notification.Builder(app, "downloads").setContentTitle(title).setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(app, (int) id, view,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT)).build();
        HostNotifications.post(key(id), n, null, false, NotificationManagerImpl.instance.badgeNow());
    }
}
