package dev.andropkg.system;

import android.app.Application;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.database.Cursor;
import android.net.Uri;
import android.os.IBinder;
import android.util.Log;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/**
 * Intents for Android's system apps, none of which are here: iOS has its own, which the host
 * shows (HostBridge.request; host-app SystemApps.mm):
 *
 *   ACTION_VIEW of a web page     Safari over the app; a sign-in page that returns to the app
 *                                 through its URL scheme, iOS's web sign-in; one that returns
 *                                 through a web link of the app's, AndroPkg's own browser
 *   ACTION_VIEW of a file         Quick Look
 *   ACTION_SEND, SEND_MULTIPLE    the share sheet
 *   OPEN_DOCUMENT, GET_CONTENT,   Files; the answers are DocumentsImpl's documents
 *   CREATE_DOCUMENT, ..._TREE
 *   tel:, mailto:, sms:, geo:     the iOS app for it
 *   a contact: PICK, INSERT, ...  iOS's contacts (ContactsProvider)
 *   an event: INSERT, VIEW, ...   iOS's calendar (CalendarProvider)
 *   PrintManager's print dialog   iOS's print screen (PrintManagerImpl)
 *   MediaStore.createDeleteRequest and the like  a question (MediaRequests)
 *   VIEW_DOWNLOADS                shared storage's Download folder, in Files
 *
 * Photos and the camera are PhotoPicker's, packages PackageInstallerScreen's, sounds RingtonePicker's. ActivityStack
 * pauses the activity that asks and resumes it with the answer, as if a system app's activity had been over it.
 */
final class SystemIntents {
    private static final String TAG = "andropkg";

    /** What an intent asks for: null fields where it does not apply. */
    static final class Request {
        final String kind;                               // the host's name for it
        final List<String> args = new ArrayList<>();     // "key=value"
        final List<Uri> files = new ArrayList<>();       // copied out for the host first ("file=<path>")
        String fileType;                                 // their MIME type, if the intent tells
        BooleanSupplier before;                          // runs first, on a thread of its own; false: nothing to show
        Answer answer = a -> null;

        Request(String kind) { this.kind = kind; }

        Request arg(String key, String value) {
            if (value != null && !value.isEmpty()) args.add(key + "=" + value);
            return this;
        }
    }

    /** The activity result for the host's answer (null or empty: cancelled); null is RESULT_CANCELED. */
    interface Answer { Intent result(String[] answer); }

    private SystemIntents() {}

    // ---- classification ----

    /** The app that answers on Android: {package, activity, label}. */
    private static final String[] BROWSER = {"com.android.browser", "com.android.browser.BrowserActivity", "Safari"},
            SHARE = {"com.android.intentresolver", "com.android.intentresolver.ChooserActivity", "Share"},
            VIEWER = {"com.android.gallery3d", "com.android.gallery3d.app.GalleryActivity", "Quick Look"},
            FILES = {"com.android.documentsui", "com.android.documentsui.picker.PickActivity", "Files"},
            DIALER = {"com.android.dialer", "com.android.dialer.DialtactsActivity", "Phone"},
            EMAIL = {"com.android.email", "com.android.email.activity.ComposeActivityEmail", "Mail"},
            MESSAGES = {"com.android.messaging", "com.android.messaging.ui.conversation.LaunchConversationActivity", "Messages"},
            MAPS = {"com.android.maps", "com.android.maps.MapsActivity", "Maps"},
            LINKS = {"com.android.links", "com.android.links.LinkActivity", "iOS"},
            CONTACTS = {"com.android.contacts", "com.android.contacts.activities.PeopleActivity", "Contacts"},
            CALENDAR = {"com.android.calendar", "com.android.calendar.AllInOneActivity", "Calendar"},
            PRINTER = {PrintManagerImpl.PACKAGE, PrintManagerImpl.PACKAGE + ".ui.PrintActivity", "iOS"},
            MEDIA = {MediaRequests.PACKAGE, "com.android.providers.media.PermissionActivity", "Media"},
            SPEECH = {Speech.PACKAGE, Speech.PACKAGE + ".SpeechActivity", "iOS"},
            SOUNDS = {RingtonePicker.PACKAGE, RingtonePicker.PACKAGE + ".RingtonePickerActivity", "Sounds"},
            INSTALLER = {"com.android.packageinstaller", "com.android.packageinstaller.InstallStart", "Package installer"},
            SETTINGS = {"com.android.settings", "com.android.settings.Settings", "Settings"};
    static final String[] HOME = {"com.android.launcher3", "com.android.launcher3.uioverrides.QuickstepLauncher", "Launcher"};
    private static final List<String[]> APPS =
            Arrays.asList(BROWSER, SHARE, VIEWER, FILES, DIALER, EMAIL, MESSAGES, MAPS, LINKS, CONTACTS, CALENDAR, PRINTER, MEDIA, SPEECH, SOUNDS, INSTALLER, SETTINGS, HOME);

    private static String[] appFor(Intent intent, String type) {
        String a = intent.getAction();
        if (a == null) return null;
        String[] app = null;
        String scheme = scheme(intent.getData());
        switch (a) {
            case Intent.ACTION_SEND:
            case Intent.ACTION_SEND_MULTIPLE:
                app = SHARE;
                break;
            case Intent.ACTION_OPEN_DOCUMENT:
            case Intent.ACTION_CREATE_DOCUMENT:
            case Intent.ACTION_OPEN_DOCUMENT_TREE:
            case android.app.DownloadManager.ACTION_VIEW_DOWNLOADS:
                app = FILES;
                break;
            case Intent.ACTION_GET_CONTENT:
                String t = type != null ? type : intent.getType();
                // (vnd.android.cursor.*: rows of a provider, as contacts; not files)
                app = t != null && t.startsWith("vnd.android.cursor.") ? null : FILES;
                break;
            case Intent.ACTION_WEB_SEARCH:
                app = BROWSER;
                break;
            case PrintManagerImpl.ACTION:
                app = PRINTER;
                break;
            case Intent.ACTION_DIAL:
            case Intent.ACTION_CALL:
                app = scheme.equals("tel") || scheme.isEmpty() ? DIALER : null;
                break;
            case Intent.ACTION_VIEW:
            case Intent.ACTION_SENDTO:
                app = appForLink(scheme, intent, type);
                break;
            case Intent.ACTION_MAIN:
                app = intent.hasCategory(Intent.CATEGORY_HOME) ? HOME : null;
                break;
            default:
                if (a.startsWith("android.settings.")) app = SETTINGS;
                break;
        }
        if (PackageInstallerScreen.takes(intent, type)) app = INSTALLER;
        if (Speech.takes(intent)) app = SPEECH;
        if (RingtonePicker.takes(intent)) app = SOUNDS;
        if (MediaRequests.takes(a)) app = MEDIA;
        if (ContactsProvider.takes(intent, type)) app = CONTACTS;
        if (CalendarProvider.takes(intent, type)) app = CALENDAR;
        // An app may name the activity it found before (queryIntentActivities); another package
        // is an app that is not installed.
        String named = namedPackage(intent);
        return app != null && (named == null || named.equals(app[0])) ? app : null;
    }

    private static String[] appForLink(String scheme, Intent intent, String type) {
        switch (scheme) {
            case "http":
            case "https":
                return BROWSER;
            case "content":
            case "file":
                if (type == null) type = intent.getType();
                return VIEWER;
            case "tel":
                return DIALER;
            case "mailto":
                return EMAIL;
            case "sms":
            case "smsto":
            case "mms":
            case "mmsto":
                return MESSAGES;
            case "geo":
            case "google.navigation":
                return MAPS;
            case "":
                return null;
            default:  // another app's scheme: one of iOS may have it (and not the Play Store's)
                return !scheme.equals("market") && HostBridge.canOpen(intent.getDataString()) ? LINKS : null;
        }
    }

    private static String scheme(Uri uri) {
        return uri == null || uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    }

    private static String namedPackage(Intent intent) {
        return intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
    }

    /** Sharing, not to an app by name: the share sheet, even if the app itself takes shared things. */
    static boolean isShare(Intent intent) {
        return appFor(intent, null) == SHARE;
    }

    /**
     * The intent of a chooser (Intent.createChooser): iOS's screens let the user choose, where
     * there is a choice. Others unchanged.
     */
    static Intent unwrapChooser(Intent intent) {
        if (!Intent.ACTION_CHOOSER.equals(intent.getAction())) return intent;
        Object target = intent.getParcelableExtra(Intent.EXTRA_INTENT);
        if (!(target instanceof Intent)) return intent;
        Intent t = new Intent((Intent) target);
        // (Activity.startActivity moves what the chooser may read there)
        if (t.getClipData() == null && intent.getClipData() != null) t.setClipData(intent.getClipData());
        return t;
    }

    // ---- as the package manager sees them ----

    /** The system app that would handle the intent, for apps that look first; null if none. */
    static ResolveInfo resolve(Intent intent, String type) {
        String[] app = PhotoPicker.appFor(intent);
        if (app == null) app = appFor(intent, type);
        if (app == null) return null;
        ActivityInfo ai = new ActivityInfo();
        ai.packageName = app[0];
        ai.name = app[1];
        ai.nonLocalizedLabel = app[2];
        ai.exported = true;
        ai.applicationInfo = applicationInfo(app);
        ai.processName = app[0];
        ResolveInfo ri = new ResolveInfo();
        ri.activityInfo = ai;
        ri.isDefault = true;
        if (app == BROWSER) {  // (how AppAuth tells a browser from an app with links)
            ri.filter = new IntentFilter(Intent.ACTION_VIEW);
            ri.filter.addCategory(Intent.CATEGORY_DEFAULT);
            ri.filter.addCategory(Intent.CATEGORY_BROWSABLE);
            ri.filter.addDataScheme("http");
            ri.filter.addDataScheme("https");
            ri.match = IntentFilter.MATCH_CATEGORY_SCHEME;
        }
        return ri;
    }

    /** The home screen: what an app asks for that sends itself to the background. */
    static boolean isHome(Intent intent) { return appFor(intent, null) == HOME; }

    static boolean isBrowserLink(Intent intent) { return appFor(intent, null) == BROWSER; }

    private static ApplicationInfo applicationInfo(String[] app) {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = info.processName = app[0];
        info.nonLocalizedLabel = app[2];
        info.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
        info.enabled = true;
        info.targetSdkVersion = 34;
        return info;
    }

    /** PackageInfo of one of these apps, or null. */
    static PackageInfo packageInfo(String pkg) {
        for (String[] app : APPS) {
            if (!app[0].equals(pkg)) continue;
            PackageInfo pi = new PackageInfo();
            pi.packageName = pkg;
            pi.versionName = "14";
            pi.setLongVersionCode(34);
            pi.applicationInfo = applicationInfo(app);
            pi.signatures = new Signature[] {new Signature(new byte[] {'a', 'n', 'd', 'r', 'o', 'p', 'k', 'g'})};
            return pi;
        }
        return null;
    }

    // ---- requests ----

    /** What the host is to show for the intent; null if no system app would take it. */
    static Request request(Intent intent, String type) {
        String[] app = appFor(intent, type);
        if (app == null) return null;
        if (app == SHARE) return share(intent);
        if (app == FILES) return files(intent);
        if (app == CONTACTS) return ContactsProvider.request(intent, type);
        if (app == CALENDAR) return CalendarProvider.request(intent);
        if (app == MEDIA) return MediaRequests.request(intent);
        if (app == PRINTER) return PrintManagerImpl.INSTANCE.request(intent);
        if (app == VIEWER) {
            Request r = new Request("preview");
            r.files.add(intent.getData());
            r.fileType = type != null ? type : intent.getType();
            return r;
        }
        if (app == BROWSER) return browse(intent);
        return new Request("open").arg("url", iosLink(intent));
    }

    /** The app's page in iOS's Settings (its permissions). */
    static Request appSettings() { return new Request("open").arg("url", "app-settings:"); }

    private static final String CREDENTIAL = "credential";

    private static Request credential(Intent intent) {
        Request r = new Request(CREDENTIAL);
        for (String key : new String[] {"android.app.extra.TITLE", "android.app.extra.DESCRIPTION"}) {
            CharSequence t = intent.getCharSequenceExtra(key);
            if (t != null && t.length() > 0) r.args.add(t.toString());
        }
        r.answer = a -> a == null || a.length == 0 ? null : new Intent();
        return r;
    }

    private static Request share(Intent intent) {
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (text == null) {
            ArrayList<CharSequence> texts = intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT);
            if (texts != null) text = android.text.TextUtils.join("\n", texts);
        }
        String subject = intent.getStringExtra(Intent.EXTRA_SUBJECT);
        LinkedHashSet<Uri> streams = new LinkedHashSet<>();
        Object stream = extra(intent, Intent.EXTRA_STREAM);
        if (stream instanceof Uri) streams.add((Uri) stream);
        if (stream instanceof List) {
            for (Object o : (List<?>) stream) {
                if (o instanceof Uri) streams.add((Uri) o);
            }
        }
        ClipData clip = intent.getClipData();
        for (int i = 0; streams.isEmpty() && clip != null && i < clip.getItemCount(); i++) {
            Uri u = clip.getItemAt(i).getUri();
            if (u != null && (scheme(u).equals("content") || scheme(u).equals("file"))) streams.add(u);
        }
        // An e-mail to someone (the share sheet has no recipients).
        if (streams.isEmpty() && intent.getStringArrayExtra(Intent.EXTRA_EMAIL) != null) {
            return new Request("open").arg("url", mailto("", intent));
        }
        Request r = new Request("share").arg("text", text == null ? null : text.toString()).arg("subject", subject);
        r.files.addAll(streams);
        r.fileType = intent.getType();
        return r;
    }

    @SuppressWarnings("deprecation")
    private static Object extra(Intent intent, String key) {
        return intent.getExtras() == null ? null : intent.getExtras().get(key);
    }

    private static Request files(Intent intent) {
        String action = intent.getAction();
        if (android.app.DownloadManager.ACTION_VIEW_DOWNLOADS.equals(action)) {
            android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).mkdirs();
            return new Request("open").arg("url", "shareddocuments://"
                    + Uri.encode(System.getenv("ANDROPKG_STORAGE_DIR") + "/Download", "/"));
        }
        if (Intent.ACTION_OPEN_DOCUMENT_TREE.equals(action)) {
            Request r = new Request("open-tree");
            r.answer = DocumentsImpl::treeResult;
            return r;
        }
        if (Intent.ACTION_CREATE_DOCUMENT.equals(action)) {
            String name = intent.getStringExtra(Intent.EXTRA_TITLE);
            Request r = new Request("create-document").arg("name", fileName(name, intent.getType()));
            r.answer = a -> DocumentsImpl.documentsResult(a, false);
            return r;
        }
        boolean multiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
        Request r = new Request("open-documents").arg("multiple", multiple ? "1" : null);
        for (String t : mimeTypes(intent)) r.arg("type", t);
        r.answer = a -> DocumentsImpl.documentsResult(a, multiple);
        return r;
    }

    /** The types asked for: EXTRA_MIME_TYPES, else the intent's. */
    static List<String> mimeTypes(Intent intent) {
        String[] types = intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES);
        if (types != null && types.length > 0) return Arrays.asList(types);
        return intent.getType() == null ? Collections.<String>emptyList() : Collections.singletonList(intent.getType());
    }

    // ---- web pages ----

    private static Request browse(Intent intent) {
        if (Intent.ACTION_WEB_SEARCH.equals(intent.getAction())) {
            String q = intent.getStringExtra(android.app.SearchManager.QUERY);
            if (q == null || !q.matches("https?://.*")) {
                return new Request("open").arg("url", "x-web-search://?" + Uri.encode(q == null ? "" : q));
            }
            return new Request("browse").arg("url", q);
        }
        String url = intent.getDataString();
        Uri page = intent.getData();
        String scheme = redirectScheme(page), back = scheme != null ? null : webRedirect(page);
        boolean signIn = looksLikeSignIn(page);
        if (scheme == null && back == null && signIn && !ownSchemes().isEmpty()) scheme = likelyScheme();
        if (scheme != null) {
            Request r = new Request("auth").arg("scheme", scheme).arg("url", url);
            r.answer = SystemIntents::redirected;
            return r;
        }
        if (back != null || signIn && hasWebLinks()) {
            returnsTo = back;
            startHost = host(page);
            Request r = new Request("signin").arg("url", url);
            r.answer = SystemIntents::redirected;
            return r;
        }
        // Custom Tabs stay in the app; a link opened as such may belong to an iOS app.
        boolean customTab = intent.hasExtra("android.support.customtabs.extra.SESSION");
        return new Request("browse").arg("tab", customTab ? "1" : null).arg("url", url);
    }

    /** The sign-in page went to the app's own link, which a browser sends as an intent. */
    private static Intent redirected(String[] answer) {
        if (answer == null || answer.length == 0) return null;
        Intent link = asIntent(answer[0]);
        if (link == null) return null;
        ActivityInfo info = ActivityStack.resolve(link);
        if (info == null) Log.w(TAG, "no activity for the sign-in's redirect (scheme " + scheme(link.getData()) + ")");
        else AndroPkgSystem.stack.start(info, link, null, null, -1);
        return null;
    }

    /**
     * The app's URL scheme that a sign-in page returns to, or null for other pages. iOS has no
     * app registered for it, so it must be known when the page opens: OAuth's redirect_uri (or
     * whatever a site calls it) is a parameter of the page's address.
     */
    private static String redirectScheme(Uri page) {
        Set<String> schemes = ownSchemes();
        return schemes.isEmpty() || page == null ? null : schemeIn(page, schemes, 3);
    }

    private static boolean looksLikeSignIn(Uri page) {
        if (page == null || !page.isHierarchical()) return false;
        String path = page.getPath() == null ? "" : page.getPath().toLowerCase(Locale.ROOT);
        return page.getEncodedQuery() != null && page.getEncodedQuery().contains("client_id=")
                || path.contains("oauth") || path.contains("authorize");
    }

    /** For an address that only looks like a sign-in: the app's scheme, its package name rather than others. */
    private static String likelyScheme() {
        Set<String> schemes = ownSchemes();
        for (String s : schemes) {
            if (s.startsWith(AndroPkgSystem.appInfo.packageName.toLowerCase(Locale.ROOT))) return s;
        }
        return schemes.iterator().next();
    }

    /** A parameter (or one of a link in it) that is a link with one of `schemes`. */
    private static String schemeIn(Uri link, Set<String> schemes, int depth) {
        if (depth == 0 || !link.isHierarchical()) return null;
        for (String name : link.getQueryParameterNames()) {
            for (String value : link.getQueryParameters(name)) {
                int colon = value.indexOf(':');
                if (colon <= 0) continue;
                String s = value.substring(0, colon).toLowerCase(Locale.ROOT);
                if (schemes.contains(s)) return s;
                String nested = schemeIn(Uri.parse(value), schemes, depth - 1);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    // -- a sign-in page that returns through a web link of the app's (an App Link)
    //
    // iOS gives such links only to apps that the website names, which AndroPkg cannot be. The page
    // opens in a browser of AndroPkg's own (host-app SignInBrowser.mm) instead, which asks here
    // about each page that it is about to go to.

    private static volatile String returnsTo;  // the redirect, without its parameters; null: not known
    private static volatile String startHost;

    private static String host(Uri u) {
        return u == null || u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
    }
    private static boolean isWeb(Uri u) { return scheme(u).equals("https") || scheme(u).equals("http"); }

    /** Whether an activity of the app takes this web link: one with a filter for its site, not for any (as browsers have). */
    private static boolean takesWebLink(Uri link) {
        for (IntentFilter f : browsable()) {
            if (f.countDataAuthorities() > 0 && f.matchData(null, scheme(link), link) >= 0) return true;
        }
        return false;
    }
    private static boolean hasWebLinks() {
        for (IntentFilter f : browsable()) if (f.countDataAuthorities() > 0 && f.hasDataScheme("https")) return true;
        return false;
    }

    /** A web link of the app's that is where the page says it will return to; null for none. */
    private static String webRedirect(Uri page) {
        return page == null || !hasWebLinks() ? null : webRedirect(page, looksLikeSignIn(page), 3);
    }
    private static String webRedirect(Uri page, boolean signIn, int depth) {
        if (depth == 0 || !page.isHierarchical()) return null;
        for (String name : page.getQueryParameterNames()) {
            // (A page to share a link on has the app's link, too, but does not go there.)
            boolean named = signIn || name.toLowerCase(Locale.ROOT).matches(".*(redirect|return|callback|continue|success).*");
            for (String value : page.getQueryParameters(name)) {
                Uri link = Uri.parse(value);
                if (!isWeb(link)) continue;
                if (named && takesWebLink(link)) return bare(link);
                String nested = webRedirect(link, signIn || looksLikeSignIn(link), depth - 1);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    private static String bare(Uri link) {
        String path = link.getPath() == null ? "" : link.getPath();
        return scheme(link) + "://" + host(link) + (link.getPort() > 0 ? ":" + link.getPort() : "")
                + (path.endsWith("/") ? path.substring(0, path.length() - 1) : path);
    }

    /**
     * What the browser does with a link that a page goes to: null to go there, "app" if that is
     * the app's (the sign-in's end), "none" for nothing, or another page to go to.
     */
    static String signInGoesTo(String url) {
        Uri link = Uri.parse(url);
        if (isWeb(link)) {
            String back = returnsTo;
            // (The app may take all links of the site that the sign-in is on.)
            boolean own = back != null ? bare(link).equals(back) : !host(link).equals(startHost) && takesWebLink(link);
            return own ? "app" : null;
        }
        Intent i = asIntent(url);
        if (i != null && ActivityStack.resolve(i) != null) return "app";
        String other = i == null ? null : i.getStringExtra("browser_fallback_url");
        return other != null && isWeb(Uri.parse(other)) ? other : "none";
    }

    /** What a browser sends for a link: also "intent:" ones, which name no component of the app's. */
    private static Intent asIntent(String url) {
        Intent i;
        if (url.startsWith("intent:")) {
            try {
                i = Intent.parseUri(url, Intent.URI_INTENT_SCHEME);
            } catch (java.net.URISyntaxException e) {
                return null;
            }
            i.setComponent(null);
            i.setSelector(null);
            i.setFlags(0);
        } else {
            i = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        }
        return i.addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** The filters for links that browsers may open in the app. */
    private static List<IntentFilter> browsable() {
        List<IntentFilter> all = new ArrayList<>();
        for (Object a : AndroPkgSystem.components("activities")) {
            @SuppressWarnings("unchecked")
            List<Object> filters = (List<Object>) Hidden.getField(a, "intents");
            for (Object o : filters) {
                IntentFilter f = (IntentFilter) o;
                if (f.hasAction(Intent.ACTION_VIEW) && f.hasCategory(Intent.CATEGORY_BROWSABLE)) all.add(f);
            }
        }
        return all;
    }

    /** The schemes of links that browsers may open in the app (not the web's). */
    static Set<String> ownSchemes() {
        Set<String> schemes = new LinkedHashSet<>();
        for (IntentFilter f : browsable()) {
            for (Iterator<String> it = f.schemesIterator(); it != null && it.hasNext(); ) {
                String s = it.next().toLowerCase(Locale.ROOT);
                if (!s.equals("http") && !s.equals("https") && !s.equals("content") && !s.equals("file")) schemes.add(s);
            }
        }
        return schemes;
    }

    // ---- other apps' links ----

    /** The link as iOS's apps understand it. */
    private static String iosLink(Intent intent) {
        Uri data = intent.getData();
        if (data == null) return "tel:";
        String rest = data.getEncodedSchemeSpecificPart();
        switch (scheme(data)) {
            case "mailto":
                return mailto(rest, intent);
            case "sms":
            case "smsto":
            case "mms":
            case "mmsto": {
                int q = rest.indexOf('?');
                String to = (q < 0 ? rest : rest.substring(0, q)).replaceFirst("^//", "");
                String body = intent.getStringExtra("sms_body");
                if (body == null) body = parameter(rest, "body");
                return "sms:" + to + (body != null ? "&body=" + Uri.encode(body) : "");
            }
            case "geo": {
                int q = rest.indexOf('?');
                String at = q < 0 ? rest : rest.substring(0, q);
                int end = at.indexOf(';');
                if (end >= 0) at = at.substring(0, end);
                String query = parameter(rest, "q");
                String url = "https://maps.apple.com/?";
                if (!at.startsWith("0,0") && !at.isEmpty()) url += "ll=" + at + "&";
                return url + "q=" + Uri.encode(query != null ? query : at);
            }
            case "google.navigation": {
                String to = parameter("?" + rest, "q");
                return "https://maps.apple.com/?daddr=" + Uri.encode(to == null ? "" : to);
            }
            default:
                return data.toString();
        }
    }

    /** mailto: with what the intent's extras add to it. */
    private static String mailto(String rest, Intent intent) {
        StringBuilder s = new StringBuilder("mailto:");
        String[] to = intent.getStringArrayExtra(Intent.EXTRA_EMAIL);
        int q = rest.indexOf('?');
        s.append(q < 0 ? rest : rest.substring(0, q));
        if (to != null && (q == 0 || rest.isEmpty())) {
            for (int i = 0; i < to.length; i++) s.append(i > 0 ? "," : "").append(Uri.encode(to[i], "@"));
        }
        List<String> fields = new ArrayList<>();
        if (q >= 0 && q + 1 < rest.length()) fields.add(rest.substring(q + 1));
        addField(fields, rest, "subject", intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT));
        addField(fields, rest, "body", intent.getCharSequenceExtra(Intent.EXTRA_TEXT));
        String[] cc = intent.getStringArrayExtra(Intent.EXTRA_CC), bcc = intent.getStringArrayExtra(Intent.EXTRA_BCC);
        addField(fields, rest, "cc", cc == null ? null : android.text.TextUtils.join(",", cc));
        addField(fields, rest, "bcc", bcc == null ? null : android.text.TextUtils.join(",", bcc));
        if (!fields.isEmpty()) s.append('?').append(android.text.TextUtils.join("&", fields));
        return s.toString();
    }

    private static void addField(List<String> fields, String rest, String name, CharSequence value) {
        if (value != null && value.length() > 0 && parameter(rest, name) == null) {
            fields.add(name + "=" + Uri.encode(value.toString()));
        }
    }

    /** A parameter of an opaque link ("to?subject=x"), decoded; null if absent. */
    private static String parameter(String rest, String name) {
        int q = rest.indexOf('?');
        if (q < 0) return null;
        for (String p : rest.substring(q + 1).split("&")) {
            if (p.regionMatches(true, 0, name + "=", 0, name.length() + 1)) {
                return Uri.decode(p.substring(name.length() + 1).replace('+', ' '));
            }
        }
        return null;
    }

    // ---- showing them ----

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "system-intents");
        t.setDaemon(true);
        return t;
    });

    /** Has the host show it; `done` gets the answer on the main thread. */
    static void show(Request r, PhotoPicker.Callback done) {
        int id = PhotoPicker.register(done);
        if (r.kind.equals(CREDENTIAL)) {  // (KeyguardManager.createConfirmDeviceCredentialIntent)
            BiometricImpl.INSTANCE.ask(String.join("\n", r.args), null, null, true,
                    result -> PhotoPicker.deliver(id, result == Device.AUTH_OK ? new String[] {"ok"} : null));
            return;
        }
        if (r.before != null) {
            Thread t = new Thread(() -> {
                boolean go = false;
                try {
                    go = r.before.getAsBoolean();
                } catch (RuntimeException e) {
                    Log.e(TAG, r.kind, e);
                }
                if (go) send(id, r);
                else HostBridge.onMediaPicked(id, null);
            }, r.kind);
            t.setDaemon(true);
            t.start();
            return;
        }
        if (r.files.isEmpty()) {
            send(id, r);
            return;
        }
        // Read off the main thread, as another process would (the app's provider may need it).
        worker.execute(() -> {
            File dir = hostDir("andropkg-shared");
            delete(dir);  // the last ones: whoever got them has read them by now
            int copied = 0;
            for (Uri u : r.files) {
                File f = copyOut(u, r.fileType, new File(dir, Integer.toString(copied)));
                if (f == null) continue;
                r.arg("file", f.getPath());
                copied++;
            }
            if (r.args.isEmpty()) HostBridge.onMediaPicked(id, null);
            else send(id, r);
        });
    }

    private static void send(int id, Request r) {
        if (!HostBridge.request(id, r.kind, r.args.toArray(new String[0]))) {
            Log.w(TAG, r.kind + ": not supported by this host");
            HostBridge.onMediaPicked(id, null);  // as if closed
        }
    }

    /** For files that iOS reads: a path of its own. */
    static File hostDir(String name) {
        return new File(System.getenv("TMPDIR") != null ? System.getenv("TMPDIR") : "/tmp", name);
    }

    static Application app() {
        return (Application) Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentApplication");
    }

    /** A copy the host can read, under the name the user knows the file by; null if unreadable. */
    static File copyOut(Uri uri, String type, File dir) {
        ContentResolver resolver = app().getContentResolver();
        String name = uri.getLastPathSegment();
        if (scheme(uri).equals("content")) {
            String t = resolver.getType(uri);
            if (t != null) type = t;
            try (Cursor c = resolver.query(uri, new String[] {"_display_name"}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getColumnCount() > 0 && c.getString(0) != null) name = c.getString(0);
            } catch (RuntimeException e) {
                Log.w(TAG, "no name for " + uri + ": " + e);
            }
        }
        dir.mkdirs();
        File to = new File(dir, fileName(name, type));
        try (InputStream in = resolver.openInputStream(uri)) {
            java.nio.file.Files.copy(in, to.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return to;
        } catch (Exception e) {
            Log.w(TAG, "cannot read " + uri, e);
            return null;
        }
    }

    /** `name` as a file name, with an extension that tells its type. */
    static String fileName(String name, String type) {
        name = name == null ? "" : name.substring(name.lastIndexOf('/') + 1).trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) name = "file";
        String ext = type == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
        return ext == null || name.lastIndexOf('.') > 0 ? name : name + "." + ext;
    }

    static void delete(File f) {
        File[] children = f.listFiles();
        if (children != null) for (File c : children) delete(c);
        f.delete();
    }

    /** From startActivity: true if a system app's place is taken by the host. */
    static boolean start(Intent intent, String type, IBinder resultTo, String resultWho, int requestCode) {
        if (appFor(intent, type) == INSTALLER) {
            PackageInstallerScreen.start(intent, resultTo, resultWho, requestCode);
            return true;
        }
        Request r = "android.app.action.CONFIRM_DEVICE_CREDENTIAL".equals(intent.getAction())
                ? credential(intent) : request(intent, type);
        if (r == null) return false;
        AndroPkgSystem.stack.startOutside(r, resultTo, resultWho, requestCode);
        return true;
    }
}
