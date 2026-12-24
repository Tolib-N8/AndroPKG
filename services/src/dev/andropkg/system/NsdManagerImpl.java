package dev.andropkg.system;

import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;
import android.util.SparseArray;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * android.net.nsd.INsdManager: services in the local network (printers, speakers, other phones),
 * found and announced by iOS's Bonjour (runtime/media/service_discovery.cc).
 */
final class NsdManagerImpl {
    private static final String TAG = "andropkg";
    // (Renamed by the module's build: apps see android.net.nsd.NsdManager only.)
    private static final String CONNECTOR = "android.net.connectivity.android.net.nsd.INsdServiceConnector";

    private static final int FAILED = NsdManager.FAILURE_INTERNAL_ERROR, BAD_PARAMETERS = 6, NOT_RUNNING = 5;
    private static final int BROWSE = 0, RESOLVE = 1, FOLLOW = 2, REGISTER = 3;

    static native int browse(int id, String type);
    static native int resolve(int id, String name, String type, boolean follow);
    static native int register(int id, String name, String type, int port, byte[] txt);
    static native void stop(int id);

    /** Something that a NsdManager has asked for. */
    private static final class Request {
        Connector of;
        int id, key, kind;
        NsdServiceInfo info;
        String type;
    }

    private static final SparseArray<Request> requests = new SparseArray<>();  // guarded by itself
    private static int nextId = 1;

    public Object connect(Object callback, boolean javaBackend) {
        return LocalService.create(CONNECTOR, new Connector(callback)).queryLocalInterface(CONNECTOR);
    }

    private static final String LABEL = "_[a-zA-Z0-9_-]{1,62}";
    private static final Pattern TYPE = Pattern.compile("^(?:(" + LABEL + ")\\.(?:_sub\\.)?)?(" + LABEL + "\\._(?:tcp|udp))"
            + "(?:\\.local)?\\.?(?:,(" + LABEL + "))?$");

    /** "_http._tcp", with the dots that apps put around it, and a subtype before or after: as Bonjour has it. */
    static String bonjour(String type) {
        if (type == null) return null;
        while (type.startsWith(".")) type = type.substring(1);
        if (type.matches("_services\\._dns-sd\\._udp(\\.local)?\\.?")) return "_services._dns-sd._udp";
        Matcher m = TYPE.matcher(type);
        if (!m.matches()) return null;
        String sub = m.group(3) != null ? m.group(3) : m.group(1);
        return sub == null ? m.group(2) : m.group(2) + "," + sub;
    }

    /** One app's NsdManager: `key` is its number for a listener. */
    private static final class Connector {
        final Object callback;  // INsdManagerCallback

        Connector(Object callback) { this.callback = callback; }

        void tell(String what, Object... args) {
            try {
                Hidden.call(callback, what, args);
            } catch (RuntimeException e) {
                Log.w(TAG, "nsd: " + what, e);
            }
        }

        private Request add(int key, int kind, NsdServiceInfo info) {
            Request r = new Request();
            r.of = this;
            r.key = key;
            r.kind = kind;
            r.info = info;
            r.type = bonjour(info.getServiceType());
            synchronized (requests) {
                r.id = nextId++;
                requests.put(r.id, r);
            }
            return r;
        }

        private boolean end(int key, int kind) {
            synchronized (requests) {
                for (int i = 0; i < requests.size(); i++) {
                    Request r = requests.valueAt(i);
                    if (r.of != this || r.key != key || r.kind != kind) continue;
                    requests.removeAt(i);
                    stop(r.id);
                    return true;
                }
            }
            return false;
        }

        public void discoverServices(int key, NsdServiceInfo info) {
            Request r = add(key, BROWSE, info);
            if (r.type != null && browse(r.id, r.type) == 0) return;
            end(key, BROWSE);
            tell("onDiscoverServicesFailed", key, r.type == null ? BAD_PARAMETERS : FAILED);
        }

        public void stopDiscovery(int key) {
            if (end(key, BROWSE)) tell("onStopDiscoverySucceeded", key);
            else tell("onStopDiscoveryFailed", key, FAILED);
        }

        public void resolveService(int key, NsdServiceInfo info) {
            Request r = add(key, RESOLVE, info);
            if (r.type != null && resolve(r.id, info.getServiceName(), type(r.type), false) == 0) return;
            end(key, RESOLVE);
            tell("onResolveServiceFailed", key, r.type == null ? BAD_PARAMETERS : FAILED);
        }

        public void stopResolution(int key) {
            if (end(key, RESOLVE)) tell("onStopResolutionSucceeded", key);
            else tell("onStopResolutionFailed", key, NOT_RUNNING);
        }

        public void registerServiceInfoCallback(int key, NsdServiceInfo info) {
            Request r = add(key, FOLLOW, info);
            if (r.type != null && resolve(r.id, info.getServiceName(), type(r.type), true) == 0) return;
            end(key, FOLLOW);
            tell("onServiceInfoCallbackRegistrationFailed", key, r.type == null ? BAD_PARAMETERS : FAILED);
        }

        public void unregisterServiceInfoCallback(int key) {
            end(key, FOLLOW);
            tell("onServiceInfoCallbackUnregistered", key);
        }

        public void registerService(int key, NsdServiceInfo info) {
            Request r = add(key, REGISTER, info);
            if (r.type != null && register(r.id, info.getServiceName(), r.type, info.getPort(),
                    (byte[]) Hidden.call(info, "getTxtRecord")) == 0) return;
            end(key, REGISTER);
            tell("onRegisterServiceFailed", key, r.type == null ? BAD_PARAMETERS : FAILED);
        }

        public void unregisterService(int key) {
            if (end(key, REGISTER)) tell("onUnregisterServiceSucceeded", key);
            else tell("onUnregisterServiceFailed", key, FAILED);
        }

        public void startDaemon() {}
    }

    /** Without its subtype. */
    private static String type(String bonjour) {
        int comma = bonjour.indexOf(',');
        return comma < 0 ? bonjour : bonjour.substring(0, comma);
    }

    private static Request request(int id, boolean done) {
        synchronized (requests) {
            Request r = requests.get(id);
            if (r != null && done) {
                requests.remove(id);
                stop(id);
            }
            return r;
        }
    }

    // ---- what Bonjour has found (on its own thread)

    static void onStarted(int id) {
        Request r = request(id, false);
        if (r != null) r.of.tell("onDiscoverServicesStarted", r.key, r.info);
    }

    /** @param type as Bonjour tells it: "_http._tcp.", with the dot that Android's has, too */
    static void onService(int id, boolean there, String name, String type) {
        Request r = request(id, false);
        if (r == null) return;
        if (r.kind == FOLLOW) {
            if (!there) r.of.tell("onServiceUpdatedLost", r.key);
            return;
        }
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        info.setServiceType(type);
        info.setNetwork(ConnectivityManagerImpl.INSTANCE.network());
        r.of.tell(there ? "onServiceFound" : "onServiceLost", r.key, info);
    }

    static void onResolved(int id, int port, byte[] txt, byte[][] addresses, int[] scopes) {
        Request r = request(id, false);
        if (r == null) return;
        if (r.kind == RESOLVE) request(id, true);
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(r.info.getServiceName());
        // Android's own mDNS daemon left a dot before the type here, and apps have come to know it.
        info.setServiceType((r.kind == RESOLVE ? "." : "") + type(r.type));
        info.setPort(port);
        List<InetAddress> hosts = new ArrayList<>();
        for (int i = 0; i < addresses.length; i++) {
            try {
                hosts.add(addresses[i].length == 16 && scopes[i] != 0 ? Inet6Address.getByAddress(null, addresses[i], scopes[i])
                        : InetAddress.getByAddress(addresses[i]));
            } catch (java.net.UnknownHostException e) {
                Log.w(TAG, "nsd: " + e);
            }
        }
        info.setHostAddresses(hosts);
        if (txt.length > 0) Hidden.call(info, "setTxtRecords", (Object) txt);
        info.setNetwork(ConnectivityManagerImpl.INSTANCE.network());
        r.of.tell(r.kind == RESOLVE ? "onResolveServiceSucceeded" : "onServiceUpdated", r.key, info);
    }

    /** @param name as announced: another one ("Name (2)") if that was taken */
    static void onRegistered(int id, String name) {
        Request r = request(id, false);
        if (r == null) return;
        NsdServiceInfo info = new NsdServiceInfo();
        info.setServiceName(name);
        r.of.tell("onRegisterServiceSucceeded", r.key, info);
    }
}
