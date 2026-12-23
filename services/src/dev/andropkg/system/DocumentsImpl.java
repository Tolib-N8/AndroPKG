package dev.andropkg.system;

import android.content.ClipData;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsProvider;
import android.util.AtomicFile;
import android.util.Log;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The documents of the Storage Access Framework: files and folders the user chose in iOS's
 * Files (SystemIntents), wherever they are (iCloud Drive, other apps' folders). A document's id
 * is "<grant>:<name>[/<path below>]", shaped as the external storage provider's. A grant is
 * what was chosen: its path, and iOS's security-scoped bookmark, by which the app gets to it
 * again after a relaunch (what takePersistableUriPermission is for).
 */
final class DocumentsImpl extends DocumentsProvider {
    static final String AUTHORITY = "com.android.externalstorage.documents";
    private static final String TAG = "andropkg";
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE};

    private static final class Grant {
        File file;
        String bookmark;  // base64; empty where the path is enough
        boolean open;     // iOS lets this process at it (chosen in this run, or its bookmark resolved)
    }

    private static final Map<String, Grant> grants = new LinkedHashMap<>();
    private static final Map<String, long[]> persisted = new LinkedHashMap<>();  // uri -> {mode flags, time}
    private static int nextId = 1;  // (never used again: an old URI must not lead to another file)
    private static boolean loaded;

    // ---- the grants, kept with the app's data ----

    private static AtomicFile store() {
        return new AtomicFile(new File(AndroPkgSystem.appInfo.dataDir, "andropkg-documents.json"));
    }

    private static void load() {  // (locked)
        if (loaded) return;
        loaded = true;
        AtomicFile store = store();
        if (!store.getBaseFile().exists()) return;
        try {
            JSONObject o = new JSONObject(new String(store.readFully(), "UTF-8"));
            JSONArray gs = o.getJSONArray("grants"), ps = o.getJSONArray("persisted");
            nextId = o.getInt("next");
            for (int i = 0; i < gs.length(); i++) {
                JSONObject g = gs.getJSONObject(i);
                Grant grant = new Grant();
                grant.file = new File(g.getString("path"));
                grant.bookmark = g.getString("bookmark");
                grants.put(g.getString("id"), grant);
            }
            for (int i = 0; i < ps.length(); i++) {
                JSONObject p = ps.getJSONObject(i);
                persisted.put(p.getString("uri"), new long[] {p.getLong("flags"), p.getLong("time")});
            }
            // What the app did not ask to keep was for the last run only.
            grants.keySet().removeIf(id -> {
                for (String uri : persisted.keySet()) {
                    if (uri.contains("/" + id + "%3A")) return false;
                }
                return true;
            });
        } catch (Exception e) {
            Log.w(TAG, "documents: cannot read the grants", e);
        }
    }

    private static void save() {  // (locked)
        AtomicFile store = store();
        FileOutputStream out = null;
        try {
            JSONArray gs = new JSONArray(), ps = new JSONArray();
            for (Map.Entry<String, Grant> e : grants.entrySet()) {
                gs.put(new JSONObject().put("id", e.getKey()).put("path", e.getValue().file.getPath())
                        .put("bookmark", e.getValue().bookmark));
            }
            for (Map.Entry<String, long[]> e : persisted.entrySet()) {
                ps.put(new JSONObject().put("uri", e.getKey()).put("flags", e.getValue()[0]).put("time", e.getValue()[1]));
            }
            out = store.startWrite();
            out.write(new JSONObject().put("next", nextId).put("grants", gs).put("persisted", ps).toString().getBytes("UTF-8"));
            store.finishWrite(out);
        } catch (Exception e) {
            if (out != null) store.failWrite(out);
            Log.w(TAG, "documents: cannot keep the grants", e);
        }
    }

    /** The document id of a file or folder the user just chose. */
    private static synchronized String grant(File file, String bookmark) {
        load();
        String id = null;
        for (Map.Entry<String, Grant> e : grants.entrySet()) {
            if (e.getValue().file.equals(file)) id = e.getKey();
        }
        Grant g = new Grant();
        g.file = file;
        g.bookmark = bookmark;
        g.open = true;
        if (id == null) id = "d" + nextId++;
        grants.put(id, g);
        save();
        return id + ":" + file.getName();
    }

    /** The file of a document; it must be what was chosen or below it. */
    private static synchronized File file(String documentId) throws FileNotFoundException {
        load();
        int colon = documentId.indexOf(':');
        Grant g = colon > 0 ? grants.get(documentId.substring(0, colon)) : null;
        if (g == null) throw new FileNotFoundException("no document " + documentId);
        if (!g.open) {
            String path = g.bookmark.isEmpty() ? g.file.getPath() : HostBridge.openBookmark(g.bookmark);
            if (path == null) throw new FileNotFoundException("no longer accessible: " + documentId);
            g.file = new File(path);  // (it may have been moved or renamed)
            g.open = true;
        }
        String rel = documentId.substring(colon + 1);
        int slash = rel.indexOf('/');
        if (slash < 0) return g.file;
        for (String part : rel.split("/")) {
            if (part.equals("..")) throw new FileNotFoundException("not a document: " + documentId);
        }
        return new File(g.file, rel.substring(slash + 1));
    }

    /** content:// for a file of andropkg's own (a pasted picture). */
    static Uri uriOf(File file) { return DocumentsContract.buildDocumentUri(AUTHORITY, grant(file, "")); }

    // ---- activity results ----

    /** {path, bookmark, path, bookmark, ...} -> the result of OPEN_DOCUMENT, GET_CONTENT, CREATE_DOCUMENT. */
    static Intent documentsResult(String[] answer, boolean multiple) {
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; answer != null && i + 1 < answer.length; i += 2) {
            uris.add(DocumentsContract.buildDocumentUri(AUTHORITY, grant(new File(answer[i]), answer[i + 1])));
        }
        if (uris.isEmpty()) return null;
        Intent data = new Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        if (uris.size() == 1) data.setData(uris.get(0));
        if (multiple) {
            ClipData clip = new ClipData(null, new String[] {"*/*"}, new ClipData.Item(uris.get(0)));
            for (int i = 1; i < uris.size(); i++) clip.addItem(new ClipData.Item(uris.get(i)));
            data.setClipData(clip);
        }
        return data;
    }

    /** {path, bookmark} of a folder -> the result of OPEN_DOCUMENT_TREE. */
    static Intent treeResult(String[] answer) {
        if (answer == null || answer.length < 2) return null;
        String id = grant(new File(answer[0]), answer[1]);
        return new Intent().setData(DocumentsContract.buildTreeDocumentUri(AUTHORITY, id))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
    }

    // ---- DocumentsProvider ----

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(projection != null ? projection : new String[] {DocumentsContract.Root.COLUMN_ROOT_ID});
    }

    @Override public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : COLUMNS);
        File f = file(documentId);
        if (!f.exists()) throw new FileNotFoundException("missing: " + documentId);
        addRow(c, documentId, f);
        return c;
    }

    @Override public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : COLUMNS);
        File[] children = file(parentId).listFiles();
        if (children != null) {
            java.util.Arrays.sort(children);
            for (File f : children) {
                if (!f.getName().startsWith(".")) addRow(c, parentId + "/" + f.getName(), f);
            }
        }
        return c;
    }

    private static void addRow(MatrixCursor c, String id, File f) {
        boolean dir = f.isDirectory();
        int flags = dir ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        if (id.indexOf('/') > 0) flags |= Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        else if (!dir) flags |= Document.FLAG_SUPPORTS_DELETE;
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, id).add(Document.COLUMN_MIME_TYPE, mimeType(f))
                .add(Document.COLUMN_DISPLAY_NAME, f.getName()).add(Document.COLUMN_LAST_MODIFIED, f.lastModified())
                .add(Document.COLUMN_FLAGS, flags).add(Document.COLUMN_SIZE, dir ? null : f.length());
    }

    private static String mimeType(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String name = f.getName();
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT));
        return type != null ? type : "application/octet-stream";
    }

    @Override public String getDocumentType(String documentId) throws FileNotFoundException {
        return mimeType(file(documentId));
    }

    @Override public boolean isChildDocument(String parentId, String documentId) {
        return documentId.startsWith(parentId + "/");
    }

    @Override public ParcelFileDescriptor openDocument(String documentId, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(documentId), ParcelFileDescriptor.parseMode(mode));
    }

    @Override public String createDocument(String parentId, String mimeType, String displayName)
            throws FileNotFoundException {
        File parent = file(parentId);
        boolean dir = Document.MIME_TYPE_DIR.equals(mimeType);
        String name = SystemIntents.fileName(displayName, dir ? null : mimeType);
        int dot = dir ? -1 : name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        try {
            File f = new File(parent, name);
            for (int i = 1; !(dir ? f.mkdir() : f.createNewFile()); i++) {
                if (!f.exists() || i > 100) throw new IOException("not created");
                f = new File(parent, base + " (" + i + ")" + ext);
            }
            return parentId + "/" + f.getName();
        } catch (IOException e) {
            throw (FileNotFoundException) new FileNotFoundException("cannot create " + name + " in " + parentId).initCause(e);
        }
    }

    @Override public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        File f = file(documentId);
        int slash = documentId.lastIndexOf('/');
        if (slash < 0) throw new FileNotFoundException("cannot rename " + documentId);
        File to = new File(f.getParentFile(), SystemIntents.fileName(displayName, null));
        if (to.exists() || !f.renameTo(to)) throw new FileNotFoundException("cannot rename " + documentId);
        return documentId.substring(0, slash + 1) + to.getName();
    }

    @Override public void deleteDocument(String documentId) throws FileNotFoundException {
        File f = file(documentId);
        if (f.isDirectory() && documentId.indexOf('/') < 0) throw new FileNotFoundException("cannot delete " + documentId);
        if (!delete(f)) throw new FileNotFoundException("cannot delete " + documentId);
    }

    private static boolean delete(File f) {
        // (a link is deleted, not what it leads to)
        File[] children = java.nio.file.Files.isSymbolicLink(f.toPath()) ? null : f.listFiles();
        if (children != null) for (File c : children) delete(c);
        return f.delete();
    }

    // ---- as a system provider ----

    static ProviderInfo info() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.externalstorage.ExternalStorageProvider";
        info.packageName = "com.android.externalstorage";
        info.exported = info.grantUriPermissions = info.enabled = true;
        info.readPermission = info.writePermission = "android.permission.MANAGE_DOCUMENTS";
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.myUid();
        return info;
    }

    private static Object holder;

    /** ContentProviderHolder of the provider. */
    static synchronized Object holder() {
        if (holder == null) {
            DocumentsImpl provider = new DocumentsImpl();
            provider.attachInfo(SystemIntents.app(), info());
            holder = Hidden.newInstance(Hidden.cls("android.app.ContentProviderHolder"), info());
            Hidden.setField(holder, "provider", Hidden.call(provider, "getIContentProvider"));
            Hidden.setField(holder, "connection", new Binder());
            Hidden.setField(holder, "noReleaseNeeded", true);
        }
        return holder;
    }

    /** queryIntentContentProviders(DocumentsContract.PROVIDER_INTERFACE): DocumentsContract.isDocumentUri asks. */
    static ResolveInfo resolveInfo() {
        ResolveInfo ri = new ResolveInfo();
        ri.providerInfo = info();
        return ri;
    }

    /** IUriGrantsManager: the persisted grants. (The app may open what it is given; nothing else is checked.) */
    static final class UriGrants {
        public void takePersistableUriPermission(Uri uri, int modeFlags, String toPackage, int userId) {
            synchronized (DocumentsImpl.class) {
                load();
                long[] had = persisted.get(uri.toString());
                persisted.put(uri.toString(),
                        new long[] {modeFlags & 3 | (had != null ? had[0] : 0), System.currentTimeMillis()});
                save();
            }
        }

        public void releasePersistableUriPermission(Uri uri, int modeFlags, String toPackage, int userId) {
            synchronized (DocumentsImpl.class) {
                load();
                long[] had = persisted.get(uri.toString());
                if (had == null) return;
                had[0] &= ~(modeFlags & 3);
                if (had[0] == 0) persisted.remove(uri.toString());
                save();
            }
        }

        public Object getUriPermissions(String packageName, boolean incoming, boolean persistedOnly) {
            List<Object> list = new ArrayList<>();
            synchronized (DocumentsImpl.class) {
                load();
                for (Map.Entry<String, long[]> e : persisted.entrySet()) {
                    if (incoming) {
                        list.add(Hidden.newInstance(UriPermission.class, Uri.parse(e.getKey()), (int) e.getValue()[0],
                                e.getValue()[1]));
                    }
                }
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), list);
        }
    }
}
