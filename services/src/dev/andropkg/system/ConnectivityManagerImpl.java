package dev.andropkg.system;

import android.app.PendingIntent;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Parcelable;
import android.util.Log;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * android.net.IConnectivityManager and IWifiManager: the one network iOS uses at the moment,
 * Wi-Fi, cellular or wired, or none. The sockets are iOS's own and need nothing of this; it is
 * what apps look at before they fetch ("is there a network?", "only on Wi-Fi") and wait for.
 *
 * The host tells (host-app PhoneNetwork.mm) with the phone's other settings (HostSettings):
 *   net=wifi|cell|wired|none[,metered][,low][,if=en0][,ip=192.168.1.5/24]...[,gw=192.168.1.1]
 *       [,dns=192.168.1.1]...[,tech=lte|nr|3g|2g]
 * "metered" is iOS's "expensive" (cellular, a personal hotspot), "low" its Low Data Mode, which
 * is Android's Data Saver. Without a host (the Mac's dalvikvm) there is an unmetered Wi-Fi.
 */
final class ConnectivityManagerImpl {
    private static final String TAG = "andropkg";
    static final ConnectivityManagerImpl INSTANCE = new ConnectivityManagerImpl();

    // ConnectivityManager.CallbackHandler's messages.
    private static final int AVAILABLE = 2, LOST = 4, UNAVAILABLE = 5, CAPABILITIES = 6, LINK = 7;

    /** A network as iOS describes it. */
    private static final class State {
        final String text;
        int type = ConnectivityManager.TYPE_WIFI;  // -1: none
        boolean metered, low;
        String iface = "en0", tech = "lte";
        final List<String> addresses = new ArrayList<>(), dns = new ArrayList<>(), gateways = new ArrayList<>();
        Network network;
        NetworkCapabilities caps;
        LinkProperties link;

        State(String text) {
            this.text = text;
            for (String s : text.split(",")) {
                int eq = s.indexOf('=');
                String v = s.substring(eq + 1);
                switch (eq < 0 ? s : s.substring(0, eq)) {
                    case "none": type = -1; break;
                    case "wifi": type = ConnectivityManager.TYPE_WIFI; break;
                    case "cell": type = ConnectivityManager.TYPE_MOBILE; iface = "pdp_ip0"; metered = true; break;
                    case "wired": type = ConnectivityManager.TYPE_ETHERNET; break;
                    case "metered": metered = true; break;
                    case "low": low = true; break;
                    case "if": iface = v; break;
                    case "ip": addresses.add(v); break;
                    case "gw": gateways.add(v); break;
                    case "dns": dns.add(v); break;
                    case "tech": tech = v; break;
                    default: break;
                }
            }
        }

        boolean same(State o) { return type == o.type && type >= 0 && iface.equals(o.iface); }

        void describe(int netId) {
            network = (Network) Hidden.newInstance(Network.class, netId);
            caps = new NetworkCapabilities();
            boolean wifi = type == ConnectivityManager.TYPE_WIFI, cell = type == ConnectivityManager.TYPE_MOBILE;
            Hidden.call(caps, "addTransportType", wifi ? NetworkCapabilities.TRANSPORT_WIFI
                    : cell ? NetworkCapabilities.TRANSPORT_CELLULAR : NetworkCapabilities.TRANSPORT_ETHERNET);
            for (int c : new int[] {
                    NetworkCapabilities.NET_CAPABILITY_INTERNET, NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                    NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED, NetworkCapabilities.NET_CAPABILITY_TRUSTED,
                    NetworkCapabilities.NET_CAPABILITY_NOT_VPN, NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING,
                    NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED, NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED,
                    NetworkCapabilities.NET_CAPABILITY_FOREGROUND, 28 /* NOT_VCN_MANAGED */}) {
                Hidden.call(caps, "addCapability", c);
            }
            if (!metered && !low) Hidden.call(caps, "addCapability", NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            Hidden.call(caps, "setLinkDownstreamBandwidthKbps", cell ? 30_000 : 100_000);
            Hidden.call(caps, "setLinkUpstreamBandwidthKbps", cell ? 10_000 : 50_000);
            if (wifi) {
                Hidden.call(caps, "setTransportInfo", wifiInfo());
                Hidden.call(caps, "setSignalStrength", RSSI);
            }
            link = new LinkProperties();
            Hidden.call(link, "setInterfaceName", iface);
            for (String a : addresses) {
                try {
                    Hidden.call(link, "addLinkAddress", (LinkAddress) Hidden.newInstance(LinkAddress.class, a));
                } catch (RuntimeException e) {
                    Log.w(TAG, "network address " + a + ": " + e);
                }
            }
            for (String a : dns) {
                InetAddress server = parse(a);
                if (server != null) Hidden.call(link, "addDnsServer", server);
            }
            for (String a : gateways) {
                InetAddress gateway = parse(a);
                if (gateway == null) continue;
                IpPrefix any = new IpPrefix(parse(gateway instanceof Inet4Address ? "0.0.0.0" : "::"), 0);
                Hidden.call(link, "addRoute", Hidden.newInstance(Hidden.cls("android.net.RouteInfo"), any, gateway, iface, 1));
            }
        }

        private Inet4Address address4() {
            for (String a : addresses) {
                InetAddress i = parse(a.substring(0, a.indexOf('/')));
                if (i instanceof Inet4Address) return (Inet4Address) i;
            }
            return null;
        }

        /** What Android tells apps without the location permission, and iOS tells none: not the network's name. */
        WifiInfo wifiInfo() {
            if (type != ConnectivityManager.TYPE_WIFI) return new WifiInfo.Builder().build();
            WifiInfo w = new WifiInfo.Builder().setRssi(RSSI).setBssid("02:00:00:00:00:00").build();
            Hidden.setField(w, "mSupplicantState", SupplicantState.COMPLETED);
            Hidden.setField(w, "mLinkSpeed", 433);
            Hidden.setField(w, "mFrequency", 5180);
            Inet4Address ip = address4();
            if (ip != null) Hidden.setField(w, "mIpAddress", ip);
            return w;
        }

        DhcpInfo dhcp() {
            DhcpInfo d = new DhcpInfo();
            if (type != ConnectivityManager.TYPE_WIFI) return d;
            for (String a : addresses) {
                int slash = a.indexOf('/');
                if (d.ipAddress != 0 || !(parse(a.substring(0, slash)) instanceof Inet4Address)) continue;
                d.ipAddress = number(a.substring(0, slash));
                int bits = Integer.parseInt(a.substring(slash + 1));
                d.netmask = Integer.reverseBytes(bits == 0 ? 0 : -1 << (32 - bits));
            }
            for (String g : gateways) if (d.gateway == 0) d.gateway = number(g);
            d.serverAddress = d.gateway;
            for (String s : dns) {
                if (d.dns1 == 0) d.dns1 = number(s);
                else if (d.dns2 == 0) d.dns2 = number(s);
            }
            return d;
        }
    }

    private static final int RSSI = -55;

    private static LinkProperties copy(LinkProperties l) { return (LinkProperties) Hidden.newInstance(LinkProperties.class, l); }

    private static InetAddress parse(String numeric) {
        try {
            return (InetAddress) Hidden.callStatic(Hidden.cls("android.net.InetAddresses"), "parseNumericAddress", numeric);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** An IPv4 address as DhcpInfo and WifiInfo have it (the first byte lowest); 0 for others. */
    private static int number(String address) {
        InetAddress a = parse(address);
        if (!(a instanceof Inet4Address)) return 0;
        byte[] b = a.getAddress();
        return b[0] & 0xff | (b[1] & 0xff) << 8 | (b[2] & 0xff) << 16 | (b[3] & 0xff) << 24;
    }

    /** Someone who waits for a network. */
    private static final class Waiting {
        NetworkRequest request;
        NetworkCapabilities need;  // null: whatever is the default one
        boolean best;              // is told of the new network only, not that the one before is gone
        Messenger messenger;
        PendingIntent intent;
        Runnable timeout;
        boolean satisfied;
    }

    private final Map<NetworkRequest, Waiting> waiting = new LinkedHashMap<>();
    private final List<Runnable> watchers = new CopyOnWriteArrayList<>();
    private State now = new State("wifi");
    private int nextRequestId = 1, netId = 100;
    private boolean started;

    private ConnectivityManagerImpl() { now.describe(netId); }

    // ---- from the host ----

    /** The network is another one, or none. (`net` as above; on the main thread, or before it runs.) */
    void changed(String net) {
        State old, state = new State(net);
        List<Waiting> all;
        synchronized (this) {
            old = now;
            if (state.text.equals(old.text)) return;
            if (state.type >= 0) state.describe(state.same(old) || old.type < 0 && !started ? netId : ++netId);
            now = state;
            if (!started) return;
            all = new ArrayList<>(waiting.values());
        }
        Log.i(TAG, "network: " + net);
        for (Waiting w : all) tell(w, old, state);
        AndroPkgSystem.broadcasts().putSticky(broadcast(state, old));
        if (state.type != old.type) {
            if (old.type >= 0 && state.type >= 0) AndroPkgSystem.broadcasts().send(broadcast(null, old), false, null);
            AndroPkgSystem.broadcasts().send(broadcast(state, old), true, null);
        }
        if (state.low != old.low) {
            AndroPkgSystem.broadcasts().send(new Intent(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED), false, null);
        }
        for (Runnable r : watchers) r.run();
    }

    /** From when the app runs: it is told of changes. */
    void start() {
        State s;
        synchronized (this) {
            started = true;
            s = now;
        }
        AndroPkgSystem.broadcasts().putSticky(broadcast(s, s));
    }

    /** CONNECTIVITY_ACTION: of the network now, or (null) that `old` is gone. */
    private static Intent broadcast(State state, State old) {
        State of = state == null || state.type < 0 ? old : state;
        boolean connected = state != null && state.type >= 0;
        int type = of.type < 0 ? ConnectivityManager.TYPE_WIFI : of.type;
        Intent i = new Intent(ConnectivityManager.CONNECTIVITY_ACTION)
                .putExtra(ConnectivityManager.EXTRA_NETWORK_INFO, (Parcelable) info(of, type, connected))
                .putExtra(ConnectivityManager.EXTRA_NETWORK_TYPE, type)
                .putExtra("inetCondition", connected ? 100 : 0);
        if (state != null && !connected) i.putExtra(ConnectivityManager.EXTRA_NO_CONNECTIVITY, true);
        return i;
    }

    // ---- those who wait ----

    private static boolean satisfies(State s, NetworkCapabilities need) {
        return s.type >= 0 && (need == null || (Boolean) Hidden.call(need, "satisfiedByNetworkCapabilities", s.caps));
    }

    private void tell(Waiting w, State old, State state) {
        boolean was = w.satisfied, is = satisfies(state, w.need);
        w.satisfied = is;
        if (is && w.timeout != null) {
            main().removeCallbacks(w.timeout);
            w.timeout = null;
        }
        if (w.intent != null) {
            if (is && (!was || !state.same(old))) available(w, state);
            return;
        }
        if (is && !(was && state.same(old))) {
            available(w, state);
            if (was && !w.best) send(w, LOST, old);
        } else if (is) {
            if (!state.caps.equals(old.caps)) send(w, CAPABILITIES, state);
            if (!state.link.equals(old.link)) send(w, LINK, state);
        } else if (was) {
            send(w, LOST, old);
        }
    }

    private void available(Waiting w, State s) {
        if (w.intent == null) {
            send(w, AVAILABLE, s);
            return;
        }
        try {
            w.intent.send(SystemIntents.app(), 0, new Intent()
                    .putExtra(ConnectivityManager.EXTRA_NETWORK, s.network)
                    .putExtra(ConnectivityManager.EXTRA_NETWORK_REQUEST, w.request));
        } catch (PendingIntent.CanceledException e) {
            synchronized (this) {
                waiting.remove(w.request);
            }
        }
    }

    private static void send(Waiting w, int what, State s) {
        Bundle b = new Bundle();
        b.putParcelable("NetworkRequest", w.request);
        if (s != null) b.putParcelable("Network", s.network);
        if (what == AVAILABLE || what == CAPABILITIES) b.putParcelable("NetworkCapabilities", new NetworkCapabilities(s.caps));
        if (what == AVAILABLE || what == LINK) b.putParcelable("LinkProperties", copy(s.link));
        Message m = Message.obtain();
        m.what = what;
        m.setData(b);
        try {
            w.messenger.send(m);
        } catch (Exception e) {
            Log.w(TAG, "connectivity: callback delivery failed", e);
        }
    }

    private Handler main;
    private synchronized Handler main() {
        if (main == null) main = new Handler(Looper.getMainLooper());
        return main;
    }

    private NetworkRequest track(NetworkCapabilities need, String type, Messenger messenger, PendingIntent intent, int timeoutMs) {
        Waiting w = new Waiting();
        w.need = need;
        w.best = type.startsWith("TRACK") || type.equals("LISTEN_FOR_BEST");
        w.messenger = messenger;
        w.intent = intent;
        State s;
        synchronized (this) {
            w.request = request(need, type);
            waiting.put(w.request, w);
            s = now;
            w.satisfied = satisfies(s, need);
        }
        if (messenger == null && intent == null) return w.request;
        if (w.satisfied) {
            available(w, s);
        } else if (timeoutMs > 0) {
            w.timeout = () -> {
                synchronized (this) {
                    waiting.remove(w.request);
                }
                send(w, UNAVAILABLE, null);
            };
            main().postDelayed(w.timeout, timeoutMs);
        }
        return w.request;
    }

    private NetworkRequest request(NetworkCapabilities need, String type) {  // (locked)
        try {
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object t = Enum.valueOf((Class) Class.forName("android.net.NetworkRequest$Type"), type);
            return (NetworkRequest) Hidden.newInstance(NetworkRequest.class,
                    need != null ? need : new NetworkCapabilities(), -1, nextRequestId++, t);
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    // ---- for the other services ----

    /** Runs `r` on the main thread whenever the network has changed. */
    void watch(Runnable r) { watchers.add(r); }
    synchronized boolean connected() { return now.type >= 0; }
    synchronized boolean cellular() { return now.type == ConnectivityManager.TYPE_MOBILE; }
    /** TelephonyManager.NETWORK_TYPE_* of the cellular network in use (0: none is). */
    synchronized int mobileType() { return subtype(now); }
    synchronized boolean metered() { return now.type >= 0 && (now.metered || now.low); }
    /** Whether the network now does for a job (JobInfo.getRequiredNetwork). */
    synchronized boolean satisfies(NetworkRequest r) {
        return r == null || satisfies(now, (NetworkCapabilities) Hidden.getField(r, "networkCapabilities"));
    }
    synchronized Network network() { return now.network; }

    // ---- android.net.IConnectivityManager ----

    private static int subtype(State s) {  // TelephonyManager.NETWORK_TYPE_*
        if (s.type != ConnectivityManager.TYPE_MOBILE) return 0;
        return s.tech.equals("nr") ? 20 : s.tech.equals("3g") ? 10 /* HSPA */ : s.tech.equals("2g") ? 2 /* EDGE */ : 13 /* LTE */;
    }

    private static NetworkInfo info(State s, int type, boolean connected) {
        int subtype = type == s.type ? subtype(s) : 0;
        NetworkInfo ni = (NetworkInfo) Hidden.newInstance(NetworkInfo.class, type, subtype,
                type == ConnectivityManager.TYPE_WIFI ? "WIFI" : type == ConnectivityManager.TYPE_MOBILE ? "MOBILE" : "ETHERNET",
                subtype == 0 ? "" : subtype == 20 ? "NR" : subtype == 10 ? "HSPA" : subtype == 2 ? "EDGE" : "LTE");
        Hidden.call(ni, "setDetailedState",
                connected ? NetworkInfo.DetailedState.CONNECTED : NetworkInfo.DetailedState.DISCONNECTED, null, null);
        Hidden.call(ni, "setIsAvailable", connected);
        return ni;
    }

    private synchronized State state(Network n) {
        return now.type >= 0 && (n == null || n.equals(now.network)) ? now : null;
    }

    public synchronized Network getActiveNetwork() { return now.type >= 0 ? now.network : null; }
    public Network getActiveNetworkForUid(int uid, boolean ignoreBlocked) { return getActiveNetwork(); }
    public synchronized NetworkInfo getActiveNetworkInfo() { return now.type >= 0 ? info(now, now.type, true) : null; }
    public NetworkInfo getActiveNetworkInfoForUid(int uid, boolean ignoreBlocked) { return getActiveNetworkInfo(); }
    public synchronized NetworkInfo getNetworkInfo(int type) {
        boolean known = type == ConnectivityManager.TYPE_WIFI || type == ConnectivityManager.TYPE_MOBILE || type == now.type;
        return known ? info(now, type, type == now.type) : null;
    }
    public NetworkInfo getNetworkInfoForUid(Network n, int uid, boolean ignoreBlocked) {
        State s = n == null ? null : state(n);
        return s == null ? null : info(s, s.type, true);
    }
    public NetworkInfo[] getAllNetworkInfo() {
        return new NetworkInfo[] {getNetworkInfo(ConnectivityManager.TYPE_WIFI), getNetworkInfo(ConnectivityManager.TYPE_MOBILE)};
    }
    public Network getNetworkForType(int type) {
        synchronized (this) {
            return now.type == type && type >= 0 ? now.network : null;
        }
    }
    public synchronized Network[] getAllNetworks() { return now.type >= 0 ? new Network[] {now.network} : new Network[0]; }
    public NetworkCapabilities getNetworkCapabilities(Network n, String pkg, String tag) {
        State s = n == null ? null : state(n);
        return s == null ? null : new NetworkCapabilities(s.caps);
    }
    public LinkProperties getLinkProperties(Network n) {
        State s = n == null ? null : state(n);
        return s == null ? null : copy(s.link);
    }
    public synchronized boolean isDefaultNetworkActive() { return now.type >= 0; }
    public LinkProperties getActiveLinkProperties() { return getLinkProperties(getActiveNetwork()); }
    public LinkProperties getLinkPropertiesForType(int type) { return getLinkProperties(getNetworkForType(type)); }
    public boolean isActiveNetworkMetered() { return metered(); }
    public synchronized int getRestrictBackgroundStatusByCaller() {
        return now.low ? ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
                : ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED;
    }
    public boolean isNetworkSupported(int type) {
        return type == ConnectivityManager.TYPE_WIFI || type == ConnectivityManager.TYPE_MOBILE;
    }

    public NetworkRequest listenForNetwork(NetworkCapabilities need, Messenger messenger, IBinder binder,
            int callbackFlags, String pkg, String tag) {
        return track(need, "LISTEN", messenger, null, 0);
    }

    public NetworkRequest requestNetwork(int asUid, NetworkCapabilities need, int reqType, Messenger messenger,
            int timeoutMs, IBinder binder, int legacyType, int callbackFlags, String pkg, String tag) {
        // reqType: NetworkRequest.Type's ordinal; the TRACK_ ones are of registerDefaultNetworkCallback.
        String type = Hidden.cls("android.net.NetworkRequest$Type").getEnumConstants()[reqType].toString();
        return track(type.startsWith("TRACK") ? null : need, type, messenger, null, timeoutMs);
    }

    public void pendingListenForNetwork(NetworkCapabilities need, PendingIntent operation, String pkg, String tag) {
        track(need, "LISTEN", null, operation, 0);
    }
    public NetworkRequest pendingRequestForNetwork(NetworkCapabilities need, PendingIntent operation, String pkg, String tag) {
        return track(need, "REQUEST", null, operation, 0);
    }
    public synchronized void releasePendingNetworkRequest(PendingIntent operation) {
        waiting.values().removeIf(w -> operation.equals(w.intent));
    }

    public void releaseNetworkRequest(NetworkRequest req) {
        Waiting w;
        synchronized (this) {
            w = waiting.remove(req);
        }
        if (w != null && w.timeout != null) main().removeCallbacks(w.timeout);
    }

    // ---- android.net.wifi.IWifiManager ----

    /** The Wi-Fi of the same network. (iOS tells neither its name nor what else is around.) */
    static final class Wifi {
        public int getWifiEnabledState() { return 3; /* WIFI_STATE_ENABLED */ }
        public WifiInfo getConnectionInfo(String pkg, String featureId) {
            synchronized (INSTANCE) {
                return INSTANCE.now.wifiInfo();
            }
        }
        public DhcpInfo getDhcpInfo(String pkg) {
            synchronized (INSTANCE) {
                return INSTANCE.now.dhcp();
            }
        }
        public List<Object> getScanResults(String pkg, String featureId) { return new ArrayList<>(); }
        /** 0 (hardly any) to 4: Android's limits. */
        public int calculateSignalLevel(int rssi) {
            int level = 0;
            for (int least : new int[] {-88, -77, -66, -55}) if (rssi >= least) level++;
            return level;
        }
        public boolean is5GHzBandSupported() { return true; }
        public boolean is24GHzBandSupported() { return true; }
        public boolean isWifiStandardSupported(int standard) { return standard >= 1 && standard <= 6; }
        public boolean acquireWifiLock(IBinder lock, int mode, String tag, android.os.WorkSource ws) { return true; }
        public boolean releaseWifiLock(IBinder lock) { return true; }
    }
}
