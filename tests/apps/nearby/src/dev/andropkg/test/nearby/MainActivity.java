package dev.andropkg.test.nearby;

import android.app.Activity;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Bundle;
import android.widget.TextView;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Services in the local network: announced, found, resolved, connected to, followed, gone. */
public class MainActivity extends Activity {
    private static final String TYPE = "_andropkgtest._tcp";
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();
    private NsdManager nsd;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("Nearby");
        setContentView(t);
        nsd = getSystemService(NsdManager.class);
        new Thread(() -> {
            try {
                services();
            } catch (Throwable e) {
                log("FAILED " + e);
                e.printStackTrace();
            }
            log("done");
        }).start();
    }

    private void services() throws Exception {
        ServerSocket server = new ServerSocket(0);
        new Thread(() -> {
            try (Socket s = server.accept()) {
                s.getOutputStream().write("hello from the service".getBytes(StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                log("server: " + e);
            }
        }).start();

        NsdServiceInfo mine = new NsdServiceInfo();
        mine.setServiceName("Тест 1 – кухня");
        mine.setServiceType(TYPE);
        mine.setPort(server.getLocalPort());
        mine.setAttribute("path", "/a b");
        mine.setAttribute("empty", "");
        mine.setAttribute("raw", new String(new char[] {1, 2, 'ф'}));
        Announcer announcer = new Announcer("mine");
        nsd.registerService(mine, NsdManager.PROTOCOL_DNS_SD, announcer);
        expect("mine announced Тест 1 – кухня type=null");

        Finder finder = new Finder("finder");
        nsd.discoverServices(TYPE + ".", NsdManager.PROTOCOL_DNS_SD, finder);
        expect("finder started " + TYPE);
        expect("finder found Тест 1 – кухня type=" + TYPE + ". network=true");
        NsdServiceInfo found = finder.last;

        nsd.resolveService(found, new Resolver("resolver"));
        expect("resolver resolved Тест 1 – кухня type=." + TYPE + " port=true attributes={empty=, path=/a b, raw=\1\2ф} host=true network=true",
                server.getLocalPort());
        InetAddress host = resolved.getHost();
        try (Socket s = new Socket(host, resolved.getPort())) {
            byte[] r = new byte[100];
            int n = s.getInputStream().read(r);
            log("connected: " + new String(r, 0, n, StandardCharsets.UTF_8));
        }

        // Android 14's way to follow one service.
        Follower follower = new Follower();
        nsd.registerServiceInfoCallback(found, Runnable::run, follower);
        expect("follower updated Тест 1 – кухня type=" + TYPE + " port=true attributes={empty=, path=/a b, raw=\1\2ф} host=true network=true",
                server.getLocalPort());

        // The same name again: Bonjour calls it otherwise.
        NsdServiceInfo second = new NsdServiceInfo();
        second.setServiceName("Тест 1 – кухня");
        second.setServiceType(TYPE);
        second.setPort(server.getLocalPort());
        Announcer announcer2 = new Announcer("second");
        nsd.registerService(second, NsdManager.PROTOCOL_DNS_SD, announcer2);
        both("second announced Тест 1 – кухня (2) type=null", "finder found Тест 1 – кухня (2) type=" + TYPE + ". network=true");
        nsd.unregisterService(announcer2);
        both("second gone Тест 1 – кухня", "finder lost Тест 1 – кухня (2) type=" + TYPE + ".");

        nsd.unregisterService(announcer);
        expect("mine gone Тест 1 – кухня");
        both("finder lost Тест 1 – кухня type=" + TYPE + ".", "follower lost");
        nsd.unregisterServiceInfoCallback(follower);
        expect("follower over");
        nsd.stopServiceDiscovery(finder);
        expect("finder stopped " + TYPE);

        // What Android refuses.
        nsd.discoverServices("http", NsdManager.PROTOCOL_DNS_SD, new Finder("bad"));
        expect("bad start failed http error=" + 6);
        try {
            nsd.stopServiceDiscovery(finder);
            log("WRONG stopped twice");
        } catch (IllegalArgumentException e) {
            log("stopped twice: " + e.getMessage());
        }
        // A service that nobody has: nothing comes, until the app gives up.
        NsdServiceInfo nobody = new NsdServiceInfo();
        nobody.setServiceName("nobody");
        nobody.setServiceType(TYPE);
        Resolver patient = new Resolver("patient");
        nsd.resolveService(nobody, Runnable::run, patient);
        Thread.sleep(300);
        nsd.stopServiceResolution(patient);
        expect("patient stopped");
        String more = events.poll(300, TimeUnit.MILLISECONDS);
        log(more == null ? "quiet" : "WRONG more: " + more);
        server.close();
    }

    private volatile NsdServiceInfo resolved;

    private void expect(String what) throws InterruptedException { expect(what, 0); }

    private void expect(String what, int port) throws InterruptedException {
        String e = events.poll(10, TimeUnit.SECONDS);
        if (e != null && port != 0) e = e.replace("port=" + port + " ", "port=true ");
        log(what.equals(e) ? e.replace('\1', '.').replace('\2', '.') : "WRONG " + e + ", not " + what);
    }

    /** Two that come in any order. */
    private void both(String one, String two) throws InterruptedException {
        String a = events.poll(10, TimeUnit.SECONDS), b = events.poll(10, TimeUnit.SECONDS);
        boolean are = (one.equals(a) && two.equals(b)) || (one.equals(b) && two.equals(a));
        log(are ? one + "; " + two : "WRONG " + a + "; " + b + ", not " + one + "; " + two);
    }

    private static String describe(NsdServiceInfo i) {
        Map<String, String> attributes = new TreeMap<>();
        for (Map.Entry<String, byte[]> e : i.getAttributes().entrySet()) {
            attributes.put(e.getKey(), e.getValue() == null ? "" : new String(e.getValue(), StandardCharsets.UTF_8));
        }
        log("addresses " + i.getHostAddresses());
        return i.getServiceName() + " type=" + i.getServiceType() + " port=" + i.getPort() + " attributes=" + attributes
                + " host=" + (i.getHost() != null) + " network=" + (i.getNetwork() != null);
    }

    private class Announcer implements NsdManager.RegistrationListener {
        final String who;
        Announcer(String who) { this.who = who; }
        @Override public void onServiceRegistered(NsdServiceInfo i) { events.add(who + " announced " + i.getServiceName() + " type=" + i.getServiceType()); }
        @Override public void onRegistrationFailed(NsdServiceInfo i, int e) { events.add(who + " failed " + e); }
        @Override public void onServiceUnregistered(NsdServiceInfo i) { events.add(who + " gone " + i.getServiceName()); }
        @Override public void onUnregistrationFailed(NsdServiceInfo i, int e) { events.add(who + " not gone " + e); }
    }

    private class Finder implements NsdManager.DiscoveryListener {
        final String who;
        volatile NsdServiceInfo last;
        Finder(String who) { this.who = who; }
        @Override public void onDiscoveryStarted(String type) { events.add(who + " started " + bare(type)); }
        @Override public void onStartDiscoveryFailed(String type, int e) { events.add(who + " start failed " + type + " error=" + e); }
        @Override public void onServiceFound(NsdServiceInfo i) {
            last = i;
            events.add(who + " found " + i.getServiceName() + " type=" + i.getServiceType() + " network=" + (i.getNetwork() != null));
        }
        @Override public void onServiceLost(NsdServiceInfo i) { events.add(who + " lost " + i.getServiceName() + " type=" + i.getServiceType()); }
        @Override public void onDiscoveryStopped(String type) { events.add(who + " stopped " + bare(type)); }
        @Override public void onStopDiscoveryFailed(String type, int e) { events.add(who + " stop failed " + e); }
        private String bare(String type) { return type.endsWith(".") ? type.substring(0, type.length() - 1) : type; }
    }

    private class Resolver implements NsdManager.ResolveListener {
        final String who;
        Resolver(String who) { this.who = who; }
        @Override public void onServiceResolved(NsdServiceInfo i) {
            resolved = i;
            events.add(who + " resolved " + describe(i));
        }
        @Override public void onResolveFailed(NsdServiceInfo i, int e) { events.add(who + " failed " + e); }
        @Override public void onResolutionStopped(NsdServiceInfo i) { events.add(who + " stopped"); }
        @Override public void onStopResolutionFailed(NsdServiceInfo i, int e) { events.add(who + " stop failed " + e); }
    }

    private class Follower implements NsdManager.ServiceInfoCallback {
        @Override public void onServiceInfoCallbackRegistrationFailed(int e) { events.add("follower failed " + e); }
        @Override public void onServiceUpdated(NsdServiceInfo i) { events.add("follower updated " + describe(i)); }
        @Override public void onServiceLost() { events.add("follower lost"); }
        @Override public void onServiceInfoCallbackUnregistered() { events.add("follower over"); }
    }

    private static void log(String s) { android.util.Log.i("nearby", "[nearby] " + s); }
}
