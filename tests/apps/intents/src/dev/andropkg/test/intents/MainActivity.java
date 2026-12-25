package dev.andropkg.test.intents;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Intents for system apps: links, sign-in in a browser, sharing, viewing and choosing files.
 * By itself (tests) the steps run one after another, each once the last one's result is in;
 * with ANDROPKG_TEST_BUTTONS each has a button (on a device, with iOS's real screens).
 * ANDROPKG_TEST_DISMISS_MS: iOS's screens close by themselves; what leaves the app is left out.
 */
public class MainActivity extends Activity {
    private static final String AUTHORITY = "content://dev.andropkg.test.intents.files/";
    private final List<String> names = new ArrayList<>();
    private final List<Intent> steps = new ArrayList<>();
    private int next, resumed;
    private boolean buttons, waiting;

    static void log(String s) { Log.i("IntentsTest", "[intents] " + s); }

    private void step(String name, Intent intent) {
        names.add(name);
        steps.add(intent);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        buttons = System.getenv("ANDROPKG_TEST_BUTTONS") != null;
        try {
            FilesProvider.file = new File(getFilesDir(), "report.txt");
            write(new FileOutputStream(FilesProvider.file), "a report");
            persisted();
            if (!buttons) queries();
        } catch (Exception e) {
            Log.e("IntentsTest", "[intents] FAILED", e);
        }
        Uri page = Uri.parse("https://example.com/page?a=1");
        step("link", new Intent(Intent.ACTION_VIEW, page));
        Bundle session = new Bundle();
        session.putBinder("android.support.customtabs.extra.SESSION", null);
        step("tab", new Intent(Intent.ACTION_VIEW, page).putExtras(session));
        step("signin", new Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/auth?client_id=x&redirect_uri="
                + Uri.encode("dev.andropkg.test.intents:/callback") + "&state=1")));
        step("weblink", new Intent(Intent.ACTION_VIEW, Uri.parse(LoginPages.start() + "/authorize?client_id=x&redirect_uri="
                + Uri.encode("https://app.example.com/signin/done") + "&state=1")));
        step("unknown", new Intent(Intent.ACTION_VIEW, Uri.parse("https://login.example.org/shared?url="
                + Uri.encode("https://app.example.com/signin/done"))));
        step("text", Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Тема").putExtra(Intent.EXTRA_TEXT, "Hello, мир 👋"), "Share"));
        ArrayList<Uri> files = new ArrayList<>(Arrays.asList(Uri.parse(AUTHORITY + "1"), Uri.parse(AUTHORITY + "2")));
        step("files", Intent.createChooser(new Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, files)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null));
        step("view", new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(AUTHORITY + "3"), "text/plain")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        step("mail", new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
                .putExtra(Intent.EXTRA_EMAIL, new String[] {"a@example.com"})
                .putExtra(Intent.EXTRA_SUBJECT, "Hi & bye").putExtra(Intent.EXTRA_TEXT, "100%"));
        step("map", new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=Red+Square")));
        step("open", new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/*"));
        step("create", new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("text/plain").putExtra(Intent.EXTRA_TITLE, "notes"));
        step("tree", new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE));
        for (int i = steps.size() - 1; i >= 0 && System.getenv("ANDROPKG_TEST_SIGNIN") != null; i--) {
            if (!names.get(i).equals("weblink")) {
                names.remove(i);
                steps.remove(i);
            }
        }
        for (int i = steps.size() - 1; i >= 0 && System.getenv("ANDROPKG_TEST_DISMISS_MS") != null; i--) {
            if (names.get(i).equals("mail") || names.get(i).equals("map")) {
                names.remove(i);
                steps.remove(i);
            }
        }
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(40, 160, 40, 40);
        for (int i = 0; buttons && i < steps.size(); i++) {
            final int n = i;
            Button b = new Button(this);
            b.setText(names.get(i));
            b.setOnClickListener(v -> start(n));
            l.addView(b);
        }
        setContentView(l);
    }

    @Override protected void onResume() {
        super.onResume();
        if (waiting) log("WRONG: resumed under iOS's screen");
        if (resumed++ == 0 && !buttons) getWindow().getDecorView().post(this::advance);
    }

    private void advance() {
        if (next < steps.size()) {
            start(next++);
        } else {
            log("done");
        }
    }

    private void start(int i) {
        log("start " + names.get(i));
        waiting = true;
        startActivityForResult(steps.get(i), i);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        waiting = false;
        log(names.get(request) + " result=" + result + (data != null && buttons ? " " + data.getData() : ""));
        try {
            if (data != null) {
                if (names.get(request).equals("open")) opened(data);
                if (names.get(request).equals("create")) created(data);
                if (names.get(request).equals("tree")) tree(data);
            }
        } catch (Exception e) {
            Log.e("IntentsTest", "[intents] FAILED " + names.get(request), e);
        }
        if (!buttons) getWindow().getDecorView().post(this::advance);
    }

    /** What apps ask before they start such an intent. */
    private void queries() {
        PackageManager pm = getPackageManager();
        // AppAuth's BrowserSelector
        Intent browse = new Intent(Intent.ACTION_VIEW, Uri.parse("http://www.example.com")).addCategory(Intent.CATEGORY_BROWSABLE);
        for (ResolveInfo r : pm.queryIntentActivities(browse, PackageManager.GET_RESOLVED_FILTER)) {
            boolean full = r.filter.hasAction(Intent.ACTION_VIEW) && r.filter.hasCategory(Intent.CATEGORY_BROWSABLE)
                    && r.filter.authoritiesIterator() == null && r.filter.hasDataScheme("http") && r.filter.hasDataScheme("https");
            try {
                log("browser full=" + full + " signatures="
                        + pm.getPackageInfo(r.activityInfo.packageName, PackageManager.GET_SIGNATURES).signatures.length
                        + " label=" + r.loadLabel(pm) + " icon=" + (r.loadIcon(pm) != null));
            } catch (PackageManager.NameNotFoundException e) {
                log("browser package missing");
            }
        }
        log("resolves mail=" + has(new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:a@example.com")))
                + " dial=" + has(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")))
                + " share=" + has(new Intent(Intent.ACTION_SEND).setType("image/png"))
                + " document=" + has(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"))
                + " tg=" + has(new Intent(Intent.ACTION_VIEW, Uri.parse("tg://resolve?domain=x")))
                + " market=" + has(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=x")))
                + " whatsapp=" + has(new Intent(Intent.ACTION_SEND).setType("text/plain").setPackage("com.whatsapp")));
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=x")));
            log("WRONG: a store opened");
        } catch (ActivityNotFoundException e) {
            log("no store: ActivityNotFoundException");
        }
        // How apps send themselves to the background (iOS lets none).
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ResolveInfo launcher = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        startActivity(home);
        log("home=" + launcher.activityInfo.packageName + " settings="
                + has(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())))
                + has(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)));
    }

    private boolean has(Intent i) { return i.resolveActivity(getPackageManager()) != null; }

    /** The document kept by an earlier run (takePersistableUriPermission). */
    private void persisted() throws Exception {
        List<UriPermission> l = getContentResolver().getPersistedUriPermissions();
        log("persisted " + l.size());
        for (UriPermission p : l) {
            if (!DocumentsContract.isDocumentUri(this, p.getUri()) || DocumentsContract.isTreeUri(p.getUri())) continue;
            log("persisted document read=" + p.isReadPermission() + " write=" + p.isWritePermission() + " \""
                    + read(p.getUri()) + "\"");
        }
    }

    private void opened(Intent data) throws Exception {
        Uri uri = data.getData();
        getContentResolver().takePersistableUriPermission(uri, data.getFlags()
                & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        log("opened " + describe(uri) + " document=" + DocumentsContract.isDocumentUri(this, uri) + " \"" + read(uri) + "\"");
    }

    private void created(Intent data) throws Exception {
        Uri uri = data.getData();
        write(getContentResolver().openOutputStream(uri, "wt"), "written");
        log("created " + describe(uri) + " \"" + read(uri) + "\"");
    }

    private void tree(Intent data) throws Exception {
        Uri tree = data.getData();
        Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        log("tree is=" + DocumentsContract.isTreeUri(tree) + " children=" + children(tree));
        if (buttons) return;  // (a folder of the user's: only looked at)
        Uri folder = DocumentsContract.createDocument(getContentResolver(), root, Document.MIME_TYPE_DIR, "sub");
        Uri file = DocumentsContract.createDocument(getContentResolver(), folder, "text/plain", "one");
        write(getContentResolver().openOutputStream(file), "in the tree");
        file = DocumentsContract.renameDocument(getContentResolver(), file, "two.txt");
        log("tree file " + describe(file) + " \"" + read(file) + "\" children=" + children(tree));
        log("tree delete=" + DocumentsContract.deleteDocument(getContentResolver(), folder) + " children=" + children(tree));
    }

    private String children(Uri tree) {
        List<String> names = new ArrayList<>();
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor c = getContentResolver().query(uri, new String[] {Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE},
                null, null, null)) {
            while (c.moveToNext()) names.add(c.getString(0) + (Document.MIME_TYPE_DIR.equals(c.getString(1)) ? "/" : ""));
        }
        return names.toString();
    }

    private String describe(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[] {"_display_name", "_size"}, null, null, null)) {
            c.moveToFirst();
            return c.getString(0) + " " + c.getLong(1) + " " + getContentResolver().getType(uri);
        }
    }

    private String read(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            byte[] b = new byte[200];
            int n = in.read(b);
            return new String(b, 0, Math.max(n, 0), "UTF-8").trim();
        }
    }

    private static void write(OutputStream out, String s) throws Exception {
        try (OutputStream o = out) {
            o.write(s.getBytes("UTF-8"));
        }
    }
}
