package dev.andropkg.system;

import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Services of which little is wanted here: a few answers that may not be DefaultServices' (null, nothing
 * at all), or that say what Android says to an app without the permission.
 */
final class MinorServices {
    private MinorServices() {}

    /** The implementation of a service of DefaultServices', or null: defaults only. */
    static Object of(String name) {
        switch (name) {
            case "phone": return new Phone();
            case "isub": return new Subscriptions();
            case "device_identifiers": return new Identifiers();
            case "device_policy": return new DevicePolicy();
            case "domain_verification": return new Links();
            case "healthconnect": return new Health();
            case "netstats": return new Traffic();
            case "launcherapps": return new Launcher();
            case "usagestats": return new Usage();
            case "accessibility": return new Accessibility();
            default: return null;
        }
    }

    private static boolean older(int sdk) { return AndroPkgSystem.appInfo.targetSdkVersion < sdk; }

    /** ITelephony: no SIM and no cells that iOS tells of; the network that is used it does tell. */
    static final class Phone {
        private static final int NONE = -1;

        public int getSimStateForSlotIndex(int slot) { return 1; /* SIM_STATE_ABSENT */ }
        public int getSubscriptionCarrierId(int sub) { return NONE; }
        public int getSubscriptionSpecificCarrierId(int sub) { return NONE; }
        public int getCarrierIdFromMccMnc(int slot, String mccmnc, boolean allowsParent) { return NONE; }
        public int getCardIdForDefaultEuicc(int sub, String pkg) { return NONE; }
        public int getNetworkTypeForSubscriber(int sub, String pkg, String feature) {
            return ConnectivityManagerImpl.INSTANCE.mobileType();
        }
        public int getDataNetworkTypeForSubscriber(int sub, String pkg, String feature) {
            return ConnectivityManagerImpl.INSTANCE.mobileType();
        }
        public int getDataStateForSubId(int sub) { return ConnectivityManagerImpl.INSTANCE.cellular() ? 2 /* DATA_CONNECTED */ : 0; }
        public Object getCellLocation(String pkg, String feature) {
            return Hidden.newInstance(android.telephony.CellIdentityGsm.class);  // (an empty one: none)
        }
        public String getNetworkCountryIsoForPhone(int phone) { return ""; }
        public String getPrimaryImei(String pkg, String feature) { throw identifiers("getPrimaryImei"); }
    }

    private static SecurityException identifiers(String what) {
        return new SecurityException(what + ": The uid " + Process.myUid()
                + " does not meet the requirements to access device identifiers.");
    }

    /** ISub: the slot is empty. */
    static final class Subscriptions {
        private static final int NONE = -1;

        public int getDefaultSubId() { return NONE; }
        public int getDefaultDataSubId() { return NONE; }
        public int getDefaultVoiceSubId() { return NONE; }
        public int getDefaultSmsSubId() { return NONE; }
        public int getActiveDataSubscriptionId() { return NONE; }
        public int getPreferredDataSubscriptionId() { return NONE; }
        public int getSubId(int slot) { return NONE; }
        public int getSlotIndex(int sub) { return NONE; }
        public int getPhoneId(int sub) { return NONE; }
        public int[] getActiveSubIdList(boolean visibleOnly) { return new int[0]; }
        public int getActiveSubInfoCountMax() { return 1; }
        public String getPhoneNumber(int sub, int source, String pkg, String feature) { return ""; }
        public String getPhoneNumberFromFirstAvailableSource(int sub, String pkg, String feature) { return ""; }
    }

    /** IDeviceIdentifiersPolicyService. */
    static final class Identifiers {
        public String getSerial() { return Build.UNKNOWN; }
        public String getSerialForPackage(String pkg, String feature) {
            if (older(Build.VERSION_CODES.Q)) return Build.UNKNOWN;
            throw identifiers("getSerial");
        }
    }

    /** IDevicePolicyManager: nobody manages this phone. */
    static final class DevicePolicy {
        public Bundle getApplicationRestrictions(Object admin, String callerPackage, String pkg) { return new Bundle(); }
        public String getEnrollmentSpecificId(String callerPackage) { return ""; }
        public Object getManagedSubscriptionsPolicy() {
            return Hidden.newInstance(Hidden.cls("android.app.admin.ManagedSubscriptionsPolicy"), 0 /* all personal */);
        }
        public int getStorageEncryptionStatus(String callerPackage, int user) { return 5; /* ACTIVE_PER_USER: iOS's */ }
        public boolean isUsbDataSignalingEnabled(String callerPackage) { return true; }
        public Object getKeyPairGrants(String callerPackage, String alias) {
            throw new SecurityException("Caller is not a device admin");
        }
    }

    /** IDomainVerificationManager: the links that the app's manifest asks for are its own. */
    static final class Links {
        private final UUID id = UUID.nameUUIDFromBytes("andropkg".getBytes(StandardCharsets.US_ASCII));

        public Object getDomainVerificationUserState(String pkg, int user) {
            if (!AndroPkgSystem.appInfo.packageName.equals(pkg)) {
                throw (RuntimeException) Hidden.newInstance(Hidden.cls("android.os.ServiceSpecificException"), 1 /* no such name */, pkg);
            }
            Map<String, Integer> hosts = new HashMap<>();
            for (Object activity : AndroPkgSystem.components("activities")) {
                for (Object filter : (List<?>) Hidden.getField(activity, "intents")) {
                    if (!(boolean) Hidden.call(filter, "getAutoVerify")) continue;
                    for (String host : (String[]) Hidden.call(filter, "getHosts")) hosts.put(host, 2 /* DOMAIN_STATE_VERIFIED */);
                }
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.verify.domain.DomainVerificationUserState"), id, pkg,
                    Process.myUserHandle(), true, hosts);
        }
    }

    /**
     * IKeyChainService, which apps bind (android.security.KeyChain): the certificates that a user has installed
     * for all apps to choose from. There are none, and the question for one is answered at once.
     */
    static final class KeyChain {
        private static final String PACKAGE = "com.android.keychain", SERVICE = "android.security.IKeyChainService";
        private static IBinder binder;

        public byte[] getCertificate(String alias) { return null; }
        public byte[] getCaCertificates(String alias) { return null; }

        static ServiceInfo service(Intent intent) {
            ComponentName c = intent.getComponent();
            if (c != null ? !PACKAGE.equals(c.getPackageName()) : !SERVICE.equals(intent.getAction())) return null;
            ServiceInfo s = new ServiceInfo();
            s.packageName = s.processName = PACKAGE;
            s.name = PACKAGE + ".KeyChainService";
            s.exported = s.enabled = true;
            s.applicationInfo = new ApplicationInfo();
            s.applicationInfo.packageName = PACKAGE;
            s.applicationInfo.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
            return s;
        }

        static synchronized IBinder binder() {
            return binder != null ? binder : (binder = LocalService.create(SERVICE, new KeyChain()));
        }

        /** KeyChain.choosePrivateKeyAlias: nothing to choose from. */
        static boolean start(Intent intent) {
            if (!"com.android.keychain.CHOOSER".equals(intent.getAction())) return false;
            IBinder response = intent.getExtras() == null ? null : intent.getExtras().getBinder("response");
            if (response == null) return false;
            Hidden.call(Hidden.callStatic(Hidden.cls("android.security.IKeyChainAliasCallback$Stub"), "asInterface", response),
                    "alias", (Object) null);
            return true;
        }
    }

    /** ILauncherApps: this app is what there is to launch. */
    static final class Launcher {
        private static boolean own(String pkg) { return pkg == null || AndroPkgSystem.appInfo.packageName.equals(pkg); }

        private static ActivityInfo find(ComponentName c) {
            if (c == null || !own(c.getPackageName())) return null;
            for (ActivityInfo a : AndroPkgSystem.activityInfos()) if (a.name.equals(c.getClassName())) return a;
            return null;
        }

        private static Object launchable(ActivityInfo a, UserHandle user) {
            Object complete = Hidden.newInstance(Hidden.cls("android.content.pm.IncrementalStatesInfo"), false, 1f, 0L);
            return Hidden.newInstance(Hidden.cls("android.content.pm.LauncherActivityInfoInternal"), a, complete, user);
        }

        public Object getLauncherActivities(String caller, String pkg, UserHandle user) {
            List<Object> found = new ArrayList<>();
            if (own(pkg)) {
                Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(AndroPkgSystem.appInfo.packageName);
                for (ResolveInfo r : app().getPackageManager().queryIntentActivities(main, 0)) {
                    ActivityInfo a = find(new ComponentName(r.activityInfo.packageName, r.activityInfo.name));
                    if (a != null) found.add(launchable(a, user));
                }
            }
            return Hidden.newInstance(Hidden.cls("android.content.pm.ParceledListSlice"), found);
        }
        public Object resolveLauncherActivityInternal(String caller, ComponentName c, UserHandle user) {
            ActivityInfo a = find(c);
            return a == null ? null : launchable(a, user);
        }
        public boolean isPackageEnabled(String caller, String pkg, UserHandle user) { return own(pkg); }
        public boolean isActivityEnabled(String caller, ComponentName c, UserHandle user) { return find(c) != null; }
        public ApplicationInfo getApplicationInfo(String caller, String pkg, int flags, UserHandle user) {
            return own(pkg) ? AndroPkgSystem.appInfo : null;
        }
        public void startActivityAsUser(Object thread, String caller, String feature, ComponentName c, Rect from,
                Bundle options, UserHandle user) {
            start(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(c), options);
        }
        public void showAppDetailsAsUser(Object thread, String caller, String feature, ComponentName c, Rect from,
                Bundle options, UserHandle user) {
            start(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", c.getPackageName(), null)),
                    options);
        }

        private static void start(Intent i, Bundle options) {
            app().startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED), options);
        }
        private static Context app() {
            return (Context) Hidden.callStatic(Hidden.cls("android.app.ActivityThread"), "currentApplication");
        }
    }

    /** IUsageStatsManager: whoever asks is in use. (What was used before nobody has written down.) */
    static final class Usage {
        public int getAppStandbyBucket(String pkg, String caller, int user) { return UsageStatsManager.STANDBY_BUCKET_ACTIVE; }
        public int getAppMinStandbyBucket(String pkg, String caller, int user) { return UsageStatsManager.STANDBY_BUCKET_ACTIVE; }
        public boolean isAppStandbyEnabled() { return true; }
    }

    /** IAccessibilityManager: no service is on; how one would mark what has its focus. */
    static final class Accessibility {
        private static int resource(String type, String name) {
            return Resources.getSystem().getIdentifier(name, type, "android");
        }
        public int getFocusStrokeWidth() {
            return Resources.getSystem().getDimensionPixelSize(resource("dimen", "accessibility_focus_highlight_stroke_width"));
        }
        public int getFocusColor() {
            return Resources.getSystem().getColor(resource("color", "accessibility_focus_highlight_color"), null);
        }
    }

    /**
     * IHealthConnectService: refuses, as without its permissions. Nothing of the phone's health data gets here
     * (and whoever asks for it waits for a callback).
     */
    static final class Health {
        public void insertRecords(Object[] args) { refuse(args); }
        public void updateRecords(Object[] args) { refuse(args); }
        public void readRecords(Object[] args) { refuse(args); }
        public void aggregateRecords(Object[] args) { refuse(args); }
        public void getChangeLogToken(Object[] args) { refuse(args); }
        public void getChangeLogs(Object[] args) { refuse(args); }
        public void deleteUsingFilters(Object[] args) { refuse(args); }
        public void deleteUsingFiltersForSelf(Object[] args) { refuse(args); }
        public void getContributorApplicationsInfo(Object[] args) { refuse(args); }
        public void queryAllRecordTypesInfo(Object[] args) { refuse(args); }
        public void queryAccessLogs(Object[] args) { refuse(args); }
        public void getActivityDates(Object[] args) { refuse(args); }
        public void getCurrentPriority(Object[] args) { refuse(args); }
        public void updatePriority(Object[] args) { refuse(args); }
        public void setRecordRetentionPeriodInDays(Object[] args) { refuse(args); }

        private static void refuse(Object[] args) {
            Object callback = args[args.length - 1];
            Object e = Hidden.newInstance(Hidden.cls("android.health.connect.HealthConnectException"), 5 /* ERROR_SECURITY */,
                    "Caller does not have the permission");
            Hidden.call(callback, "onError", Hidden.newInstance(
                    Hidden.cls("android.health.connect.aidl.HealthConnectExceptionParcel"), e));
        }
    }

    /**
     * INetworkStatsService (TrafficStats, NetworkStatsManager): what iOS has counted on the phone's interfaces.
     * It does not say whose traffic that was: "the app's" is all since the app started. There is no history.
     */
    static final class Traffic {
        private static final String MOBILE = "rmnet0";

        /** `type`: TrafficStats' (bytes in, packets in, bytes out, packets out), `first`: 0 everything, 4 mobile. */
        private static long count(int first, int type, boolean sinceAppStarted) {
            return type < 0 || type > 3 || !Device.present() ? -1 /* UNSUPPORTED */ : Device.traffic(sinceAppStarted)[first + type];
        }

        public long getTotalStats(int type) { return count(0, type, false); }
        public long getUidStats(int uid, int type) { return uid == Process.myUid() ? count(0, type, true) : -1; }
        public String[] getMobileIfaces() { return new String[] {MOBILE}; }
        public long getIfaceStats(String name, int type) {
            if (MOBILE.equals(name)) return count(4, type, false);
            return "wlan0".equals(name) ? count(0, type, false) - count(4, type, false) : -1;
        }

        public Object openSession() { return openSessionForUsageStats(0, null); }
        public Object openSessionForUsageStats(int flags, String pkg) {
            return LocalService.create("android.net.INetworkStatsSession", new Session()).iface;
        }
    }

    /** INetworkStatsSession: only the app's own numbers are for it to see, and there are none. */
    static final class Session {
        private static Object history() { return Hidden.newInstance(Hidden.cls("android.net.NetworkStatsHistory"), 7200000L); }

        private static Object ofUid(int uid) {
            if (uid != Process.myUid()) {
                throw new SecurityException("Network stats history of uid " + uid + " is forbidden for caller " + Process.myUid());
            }
            return history();
        }

        public Object getDeviceSummaryForNetwork(Object template, long from, long to) { return ofUid(-1); }
        public Object getSummaryForNetwork(Object template, long from, long to) { return ofUid(-1); }
        public Object getHistoryForNetwork(Object template, int fields) { return ofUid(-1); }
        public Object getHistoryIntervalForNetwork(Object template, int fields, long from, long to) { return ofUid(-1); }
        public Object getSummaryForAllUid(Object template, long from, long to, boolean tags) {
            return Hidden.newInstance(Hidden.cls("android.net.NetworkStats"), 0L, 0);
        }
        public Object getTaggedSummaryForAllUid(Object template, long from, long to) {
            return Hidden.newInstance(Hidden.cls("android.net.NetworkStats"), 0L, 0);
        }
        public Object getHistoryForUid(Object template, int uid, int set, int tag, int fields) { return ofUid(uid); }
        public Object getHistoryIntervalForUid(Object template, int uid, int set, int tag, int fields, long from, long to) {
            return ofUid(uid);
        }
        public int[] getRelevantUids() { return new int[] {Process.myUid()}; }
    }
}
