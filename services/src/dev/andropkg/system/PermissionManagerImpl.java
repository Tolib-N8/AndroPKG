package dev.andropkg.system;

import android.content.pm.PermissionGroupInfo;
import android.content.pm.PermissionInfo;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** IPermissionManager: which permissions there are, Android's and the app's own (HostPermissions: which it has). */
final class PermissionManagerImpl {
    public PermissionInfo getPermissionInfo(String name, String pkg, int flags) {
        for (PermissionInfo p : ParsedPackages.permissions()) if (p.name.equals(name)) return new PermissionInfo(p);
        return null;
    }

    /** `group` null: those of no group. */
    public Object queryPermissionsByGroup(String group, int flags) {
        if (group != null && getPermissionGroupInfo(group, 0) == null) return null;
        List<PermissionInfo> l = new ArrayList<>();
        for (PermissionInfo p : ParsedPackages.permissions()) if (Objects.equals(p.group, group)) l.add(new PermissionInfo(p));
        return slice(l);
    }

    public PermissionGroupInfo getPermissionGroupInfo(String name, int flags) {
        for (PermissionGroupInfo g : ParsedPackages.permissionGroups()) if (g.name.equals(name)) return new PermissionGroupInfo(g);
        return null;
    }

    public Object getAllPermissionGroups(int flags) {
        List<PermissionGroupInfo> l = new ArrayList<>();
        for (PermissionGroupInfo g : ParsedPackages.permissionGroups()) l.add(new PermissionGroupInfo(g));
        return slice(l);
    }

    private static Object slice(List<?> l) { return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), l); }

    /** Permissions that come with others to apps made for an older Android (platform.xml); PackageParser adds them. */
    public List<Object> getSplitPermissions() {
        String[] nearby = {"BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE"};
        return new ArrayList<>(Arrays.asList(
                split("ACCESS_FINE_LOCATION", 10001, "ACCESS_COARSE_LOCATION"),
                split("WRITE_EXTERNAL_STORAGE", 10001, "READ_EXTERNAL_STORAGE"),
                split("READ_CONTACTS", 16, "READ_CALL_LOG"),
                split("WRITE_CONTACTS", 16, "WRITE_CALL_LOG"),
                split("ACCESS_FINE_LOCATION", 29, "ACCESS_BACKGROUND_LOCATION"),
                split("ACCESS_COARSE_LOCATION", 29, "ACCESS_BACKGROUND_LOCATION"),
                split("READ_EXTERNAL_STORAGE", 29, "ACCESS_MEDIA_LOCATION"),
                split("READ_EXTERNAL_STORAGE", 33, "READ_MEDIA_AUDIO", "READ_MEDIA_VIDEO", "READ_MEDIA_IMAGES"),
                split("BLUETOOTH", 31, nearby), split("BLUETOOTH_ADMIN", 31, nearby),
                split("BODY_SENSORS", 33, "BODY_SENSORS_BACKGROUND"),
                split("READ_MEDIA_IMAGES", 10001, "READ_MEDIA_VISUAL_USER_SELECTED"),
                split("READ_MEDIA_VIDEO", 10001, "READ_MEDIA_VISUAL_USER_SELECTED")));
    }

    /** ... to apps for an Android before `target` (10001: to all). */
    private static Object split(String name, int target, String... added) {
        List<String> names = new ArrayList<>();
        for (String a : added) names.add("android.permission." + a);
        return Hidden.newInstance(Hidden.cls("android.content.pm.permission.SplitPermissionInfoParcelable"), "android.permission." + name, names, target);
    }

    /** iOS takes no permission back because an app has not been used. */
    public boolean isAutoRevokeExempted(String pkg, int userId) { return true; }
}
