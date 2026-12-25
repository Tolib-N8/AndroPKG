package dev.andropkg.system;

import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageItemInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionGroupInfo;
import android.content.pm.PermissionInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.os.Build;
import android.os.Process;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.lang.ref.SoftReference;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/**
 * What the framework's PackageParser reads from an APK, as the package manager tells it: this app, and Android
 * itself, the package "android" (framework-res.apk: its permissions, and its maker's certificate, which media apps
 * compare that of their callers with).
 */
final class ParsedPackages {
    private static final String TAG = "andropkg";
    static final String ANDROID = "android";
    @SuppressWarnings("deprecation")
    static final long SIGNERS = PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES;
    private static final long COMPONENTS = PackageManager.GET_ACTIVITIES | PackageManager.GET_RECEIVERS
            | PackageManager.GET_SERVICES | PackageManager.GET_PROVIDERS;
    private static final long YEAR_2009 = 1230768000000L;  // (Android's own packages are from its first moment)

    private static Object ownSigners, androidSigners;  // SigningDetails
    private static long installed, updated;

    /** PackageParser.Package of an APK, or of the folder with the parts of one. */
    static Object parse(File apk) {
        return Hidden.call(Hidden.newInstance(Hidden.cls("android.content.pm.PackageParser")), "parsePackage", apk, 0);
    }

    private static PackageInfo info(Object parsed, long flags, int[] gids, long installed, long updated, Set<String> granted) {
        return (PackageInfo) Hidden.callStatic(Hidden.cls("android.content.pm.PackageParser"), "generatePackageInfo", parsed, gids,
                (int) flags, installed, updated, granted,
                Hidden.getField(Hidden.cls("android.content.pm.pkg.FrameworkPackageUserState"), "DEFAULT"));
    }

    // ---- this app ----

    /** PackageManager.getPackageInfo's answer to `flags`: a new one each time, as through a parcel. */
    @SuppressWarnings("deprecation")
    static synchronized PackageInfo own(long flags) {
        ApplicationInfo app = AndroPkgSystem.appInfo;
        dates(new File(app.sourceDir));
        Set<String> granted = new TreeSet<>();
        if ((flags & PackageManager.GET_PERMISSIONS) != 0) {
            for (String p : HostPermissions.declared()) if (HostPermissions.check(p) == 0) granted.add(p);
        }
        int[] gids = HostPermissions.check("android.permission.INTERNET") == 0 ? new int[] {3003 /* inet */} : new int[0];
        PackageInfo pi = info(AndroPkgSystem.parsedPackage, flags & ~COMPONENTS & ~SIGNERS, gids, installed, updated, granted);
        pi.applicationInfo = app;
        if ((flags & PackageManager.GET_ACTIVITIES) != 0) pi.activities = components("activities", flags, new ActivityInfo[0]);
        if ((flags & PackageManager.GET_RECEIVERS) != 0) pi.receivers = components("receivers", flags, new ActivityInfo[0]);
        if ((flags & PackageManager.GET_SERVICES) != 0) pi.services = components("services", flags, new ServiceInfo[0]);
        if ((flags & PackageManager.GET_PROVIDERS) != 0) pi.providers = components("providers", flags, new ProviderInfo[0]);
        if ((flags & SIGNERS) != 0) {
            if (ownSigners == null) ownSigners = signers(app.sourceDir);
            addSigners(pi, ownSigners, flags);
        }
        return pi;
    }

    /** Those that are on, or all that `flags` ask for; null if there are none. */
    private static <T extends ComponentInfo> T[] components(String kind, long flags, T[] none) {
        List<T> l = AndroPkgSystem.infos(kind, flags);
        return l.isEmpty() ? null : l.toArray(none);
    }

    /** When the app came (its APK's date when it first ran here), and when its APK did. */
    private static void dates(File apk) {
        if (installed != 0) return;
        long now = System.currentTimeMillis(), date = apk.lastModified();
        if (date < YEAR_2009 || date > now) date = now;
        File file = new File(AndroPkgSystem.hostDataDir + "_installed");
        try {
            if (!file.exists()) Files.write(file.toPath(), String.valueOf(date).getBytes(StandardCharsets.US_ASCII));
            installed = Long.parseLong(new String(Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII));
        } catch (IOException | NumberFormatException e) {
            Log.w(TAG, "the date of the installation is not kept", e);
            installed = date;
        }
        updated = Math.max(installed, date);
    }

    // ---- Android ----

    /** From the manifest of framework-res.apk (PackageParser knows less than there is in it). */
    private static final class Platform {
        private static final String NS = "http://schemas.android.com/apk/res/android";
        final PackageInfo info = new PackageInfo();
        final List<PermissionInfo> permissions = new ArrayList<>();
        final List<PermissionGroupInfo> groups = new ArrayList<>();

        Platform() {
            info.packageName = ANDROID;
            info.firstInstallTime = info.lastUpdateTime = YEAR_2009;
            ApplicationInfo ai = info.applicationInfo = new ApplicationInfo();
            ai.packageName = ANDROID;
            ai.processName = "system";
            ai.uid = Process.SYSTEM_UID;
            ai.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_PERSISTENT | ApplicationInfo.FLAG_INSTALLED;
            ai.targetSdkVersion = ai.minSdkVersion = Build.VERSION.SDK_INT;
            ai.sourceDir = ai.publicSourceDir = "/system/framework/framework-res.apk";
            ai.dataDir = "/data/system";
            try (XmlResourceParser x = Resources.getSystem().getAssets().openXmlResourceParser(1, "AndroidManifest.xml")) {
                for (int e = x.next(); e != XmlPullParser.END_DOCUMENT; e = x.next()) {
                    if (e == XmlPullParser.START_TAG) element(x);
                }
            } catch (IOException | XmlPullParserException e) {
                throw new IllegalStateException("framework-res.apk's manifest", e);
            }
        }

        private void element(XmlResourceParser x) {
            switch (x.getName()) {
                case "manifest":
                    info.setLongVersionCode(x.getAttributeIntValue(NS, "versionCode", 0));
                    info.versionName = x.getAttributeValue(NS, "versionName");
                    info.sharedUserId = x.getAttributeValue(NS, "sharedUserId");
                    break;
                case "application":
                    item(x, info.applicationInfo);
                    info.applicationInfo.theme = x.getAttributeResourceValue(NS, "theme", 0);
                    break;
                case "permission": {
                    PermissionInfo p = item(x, new PermissionInfo());
                    p.name = x.getAttributeValue(NS, "name");
                    p.group = x.getAttributeValue(NS, "permissionGroup");
                    p.descriptionRes = x.getAttributeResourceValue(NS, "description", 0);
                    p.protectionLevel = x.getAttributeIntValue(NS, "protectionLevel", 0);
                    p.flags = x.getAttributeIntValue(NS, "permissionFlags", 0) | PermissionInfo.FLAG_INSTALLED;
                    permissions.add(p);
                    break;
                }
                case "permission-group": {
                    PermissionGroupInfo g = item(x, new PermissionGroupInfo());
                    g.name = x.getAttributeValue(NS, "name");
                    g.descriptionRes = x.getAttributeResourceValue(NS, "description", 0);
                    g.priority = x.getAttributeIntValue(NS, "priority", 0);
                    groups.add(g);
                    break;
                }
            }
        }

        private static <T extends PackageItemInfo> T item(XmlResourceParser x, T i) {
            i.packageName = ANDROID;
            i.labelRes = x.getAttributeResourceValue(NS, "label", 0);
            i.icon = x.getAttributeResourceValue(NS, "icon", 0);
            return i;
        }
    }

    private static SoftReference<Platform> platform = new SoftReference<>(null);

    private static synchronized Platform platform() {
        Platform p = platform.get();
        if (p == null) platform = new SoftReference<>(p = new Platform());
        return p;
    }

    /** (Without its activities and services: nobody here has them.) */
    static synchronized PackageInfo android(long flags) {
        Platform p = platform();
        PackageInfo pi = new PackageInfo();
        pi.packageName = p.info.packageName;
        pi.versionName = p.info.versionName;
        pi.setLongVersionCode(p.info.getLongVersionCode());
        pi.sharedUserId = p.info.sharedUserId;
        pi.firstInstallTime = pi.lastUpdateTime = p.info.lastUpdateTime;
        pi.applicationInfo = new ApplicationInfo(p.info.applicationInfo);
        if ((flags & PackageManager.GET_PERMISSIONS) != 0) pi.permissions = p.permissions.toArray(new PermissionInfo[0]);
        if ((flags & SIGNERS) != 0) {
            if (androidSigners == null) androidSigners = signers(pi.applicationInfo.sourceDir);
            addSigners(pi, androidSigners, flags);
        }
        return pi;
    }

    /** Android's permissions and those that this app defines. */
    static List<PermissionInfo> permissions() {
        List<PermissionInfo> all = new ArrayList<>(platform().permissions);
        for (Object p : (List<?>) Hidden.getField(AndroPkgSystem.parsedPackage, "permissions")) all.add((PermissionInfo) Hidden.getField(p, "info"));
        return all;
    }

    static List<PermissionGroupInfo> permissionGroups() {
        List<PermissionGroupInfo> all = new ArrayList<>(platform().groups);
        for (Object g : (List<?>) Hidden.getField(AndroPkgSystem.parsedPackage, "permissionGroups")) {
            all.add((PermissionGroupInfo) Hidden.getField(g, "info"));
        }
        return all;
    }

    // ---- certificates ----

    /**
     * android.content.pm.SigningDetails of an APK (v3/v2 signature block, else v1 JAR signature): apps and SDKs
     * check their own signature (Yandex Passport, Google APIs keyed by certificate hash). Without verifying what is
     * signed, which is the installer's job and takes long. Null: it is not signed.
     */
    static Object signers(String apk) {
        try {
            Object input = Hidden.callStatic(Hidden.cls("android.content.pm.parsing.result.ParseTypeImpl"), "forDefaultParsing");
            Object result = Hidden.callStatic(Hidden.cls("android.util.apk.ApkSignatureVerifier"),
                    "unsafeGetCertsWithoutVerification", input, apk, 1 /* SignatureSchemeVersion.JAR */);
            if (!(boolean) Hidden.call(result, "isError")) return Hidden.call(result, "getResult");
            Log.w(TAG, "no signing certificates in " + apk + ": " + Hidden.call(result, "getErrorMessage"));
        } catch (Throwable t) {
            Log.w(TAG, "signing certificates unavailable for " + apk, t);
        }
        return null;
    }

    /** What `flags` ask for of them; `signatures` has the first certificate of one that was replaced, as apps know it. */
    @SuppressWarnings("deprecation")
    static void addSigners(PackageInfo info, Object signers, long flags) {
        if (signers == null) return;
        if ((flags & PackageManager.GET_SIGNATURES) != 0) {
            Signature[] past = (Signature[]) Hidden.call(signers, "getPastSigningCertificates");
            info.signatures = past != null && past.length > 0 ? new Signature[] {past[0]}
                    : (Signature[]) Hidden.call(signers, "getSignatures");
        }
        if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) == 0) return;
        try {
            Constructor<SigningInfo> c = SigningInfo.class.getDeclaredConstructor(Hidden.cls("android.content.pm.SigningDetails"));
            c.setAccessible(true);
            info.signingInfo = c.newInstance(signers);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** PackageManager.checkSignatures; null: there is no such package. */
    @SuppressWarnings("deprecation")
    static int compare(PackageInfo a, PackageInfo b) {
        if (a == null || b == null) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
        if (a.signatures == null) {
            return b.signatures == null ? PackageManager.SIGNATURE_NEITHER_SIGNED : PackageManager.SIGNATURE_FIRST_NOT_SIGNED;
        }
        if (b.signatures == null) return PackageManager.SIGNATURE_SECOND_NOT_SIGNED;
        return new java.util.HashSet<>(java.util.Arrays.asList(a.signatures)).equals(new java.util.HashSet<>(java.util.Arrays.asList(b.signatures)))
                ? PackageManager.SIGNATURE_MATCH : PackageManager.SIGNATURE_NO_MATCH;
    }

    /** PackageManager.hasSigningCertificate: the certificate itself, or its SHA-256; also one that has been replaced. */
    static boolean signedWith(PackageInfo pi, byte[] certificate, int type) {
        Object signers = pi == null || pi.signingInfo == null ? null : Hidden.getField(pi.signingInfo, "mSigningDetails");
        if (signers == null) return false;
        try {
            Class<?> c = signers.getClass();
            return (boolean) c.getMethod(type == PackageManager.CERT_INPUT_SHA256 ? "hasSha256Certificate" : "hasCertificate", byte[].class)
                    .invoke(signers, (Object) certificate);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private ParsedPackages() {}
}
