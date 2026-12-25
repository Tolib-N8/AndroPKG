package dev.andropkg.test.platform;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionGroupInfo;
import android.content.pm.PermissionInfo;
import android.util.Log;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** What the package manager says: of this app as far as it is asked, of Android itself, of permissions and certificates. */
final class Packages {
    private static final String OWN = "dev.andropkg.test.platform";

    private static void say(String s) { Log.i("PlatformTest", "[platform] " + s); }

    static void run(Activity a) {
        try {
            PackageManager pm = a.getPackageManager();
            own(pm);
            archive(a, pm);
            android(pm);
            permissions(a, pm);
        } catch (Exception e) {
            Log.e("PlatformTest", "[platform] packages failed", e);
        }
    }

    private static void own(PackageManager pm) throws Exception {
        PackageInfo pi = pm.getPackageInfo(OWN, 0);
        long now = System.currentTimeMillis();
        say("package asked for nothing: " + pi.activities + " " + pi.signatures + " " + pi.signingInfo + " " + pi.requestedPermissions
                + ", times " + (pi.firstInstallTime > 1600000000000L && pi.firstInstallTime <= pi.lastUpdateTime && pi.lastUpdateTime <= now));
        pi = pm.getPackageInfo(OWN, PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES | PackageManager.GET_PERMISSIONS
                | PackageManager.GET_SIGNATURES | PackageManager.GET_CONFIGURATIONS);
        say("package " + pi.activities.length + " activities, services " + pi.services + ", " + pi.signatures.length + " signature, features "
                + pi.reqFeatures[0].name + " " + pi.reqFeatures[0].flags + ", defines " + pi.permissions[0].name + " " + pi.permissions[0].protectionLevel);
        List<String> l = new ArrayList<>();
        for (int i = 0; i < pi.requestedPermissions.length; i++) {
            String name = pi.requestedPermissions[i];
            l.add(name.substring(name.lastIndexOf('.') + 1) + "=" + ((pi.requestedPermissionsFlags[i] & PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0));
        }
        say("package permissions " + l);
        byte[] certificate = pi.signatures[0].toByteArray(), sha = MessageDigest.getInstance("SHA-256").digest(certificate);
        byte[] androids = pm.getPackageInfo("android", PackageManager.GET_SIGNATURES).signatures[0].toByteArray();
        say("signatures " + pm.checkSignatures(OWN, OWN) + " " + pm.checkSignatures(OWN, "android") + " " + pm.checkSignatures(OWN, "no.such.app")
                + " " + pm.checkSignatures(android.os.Process.myUid(), 1000) + ", certificate " + pm.hasSigningCertificate(OWN, certificate, PackageManager.CERT_INPUT_RAW_X509)
                + " " + pm.hasSigningCertificate(OWN, sha, PackageManager.CERT_INPUT_SHA256)
                + " " + pm.hasSigningCertificate(OWN, androids, PackageManager.CERT_INPUT_RAW_X509));
    }

    /** An APK among the app's files, as a store or an app that updates itself looks at it. */
    private static void archive(Activity a, PackageManager pm) throws Exception {
        java.io.File apk = new java.io.File(a.getFilesDir(), "copy.apk");
        java.nio.file.Files.copy(new java.io.File(a.getPackageCodePath()).toPath(), apk.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        PackageInfo pi = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_ACTIVITIES | PackageManager.GET_SIGNING_CERTIFICATES);
        if (pi == null) {
            say("archive unreadable");
            return;
        }
        pi.applicationInfo.sourceDir = pi.applicationInfo.publicSourceDir = apk.getPath();
        say("archive " + pi.packageName + " " + pi.activities.length + " \"" + pi.applicationInfo.loadLabel(pm) + "\" signed "
                + Arrays.equals(pi.signingInfo.getApkContentsSigners(), pm.getPackageInfo(OWN, PackageManager.GET_SIGNATURES).signatures)
                + ", assets of " + pm.getResourcesForApplication(pi.applicationInfo).getAssets().list("").length + ", in " + a.getFilesDir().getPath().startsWith("/data/"));
    }

    private static void android(PackageManager pm) throws Exception {
        PackageInfo pi = pm.getPackageInfo("android", PackageManager.GET_SIGNATURES | PackageManager.GET_PERMISSIONS);
        ApplicationInfo ai = pm.getApplicationInfo("android", 0);
        byte[] sha = MessageDigest.getInstance("SHA-256").digest(pi.signatures[0].toByteArray());
        say("android " + pi.versionName + " " + pi.getLongVersionCode() + " uid " + ai.uid + "=" + pm.getPackageUid("android", 0) + " system "
                + ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) + ", " + pi.permissions.length + " permissions, signed "
                + pi.signatures.length + String.format(" %02x%02x%02x", sha[0], sha[1], sha[2])
                + ", says " + pm.getResourcesForApplication("android").getString(android.R.string.ok) + ", of 1000: " + Arrays.toString(pm.getPackagesForUid(1000)));
    }

    private static void permissions(Activity a, PackageManager pm) throws Exception {
        PermissionInfo camera = pm.getPermissionInfo("android.permission.CAMERA", 0), own = pm.getPermissionInfo(OWN + ".OWN", 0);
        PermissionGroupInfo group = pm.getPermissionGroupInfo("android.permission-group.CAMERA", 0);
        String none;
        try {
            none = pm.getPermissionInfo("no.such.permission", 0).name;
        } catch (PackageManager.NameNotFoundException e) {
            none = "none";
        }
        say("permission camera " + camera.getProtection() + " \"" + camera.loadLabel(pm) + "\" in \"" + group.loadLabel(pm) + "\", own "
                + own.getProtection() + " of " + own.packageName + ", " + none + ", " + pm.getAllPermissionGroups(0).size() + " groups");
        String[] names = {"android.permission.ACCESS_NETWORK_STATE", "android.permission.READ_PHONE_STATE", "android.permission.WRITE_SECURE_SETTINGS",
                "android.permission.VIBRATE", OWN + ".OWN", "com.example.NOBODYS", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"};
        StringBuilder b = new StringBuilder("permissions");
        for (String n : names) b.append(' ').append(n.substring(n.lastIndexOf('.') + 1)).append(a.checkSelfPermission(n) == PackageManager.PERMISSION_GRANTED ? "+" : "-");
        say(b.toString());
        a.requestPermissions(new String[] {names[1], "android.permission.SEND_SMS"}, 77);
    }
}
