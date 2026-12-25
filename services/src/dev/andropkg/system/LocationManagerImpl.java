package dev.andropkg.system;

import android.app.PendingIntent;
import android.content.Intent;
import android.location.Address;
import android.location.Location;
import android.location.LocationManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * android.location.ILocationManager on Core Location: every provider gives what iOS knows. The
 * geocoder is iOS's, too.
 */
final class LocationManagerImpl {
    static final LocationManagerImpl INSTANCE = new LocationManagerImpl();

    private static final String TAG = "andropkg-location";
    private static final List<String> PROVIDERS = Arrays.asList("passive", "network", "fused", "gps");
    private static final long CURRENT_AGE = 30_000, CURRENT_WAIT = 30_000, PASSIVE_INTERVAL = Long.MAX_VALUE;

    private final class Request {
        Object listener;          // ILocationListener,
        PendingIntent operation;  // or this,
        Object callback;          // or ILocationCallback: one answer
        String provider;
        long minInterval, until = Long.MAX_VALUE;
        double minDistance;
        int left = Integer.MAX_VALUE;
        boolean precise, passive;
        Location last;
    }

    private final List<Request> requests = new ArrayList<>();
    private final Map<Integer, Object> geocoding = new HashMap<>();  // -> IGeocodeListener
    private final Map<Integer, Locale> geocodingLocales = new HashMap<>();
    private Handler handler;
    private Location last;
    private boolean on, onPrecise;
    private double onDistance;
    private int nextGeocoding = 1;

    private synchronized Handler handler() {
        if (handler == null) handler = new Handler(Looper.getMainLooper());
        return handler;
    }

    private static boolean allowed(boolean ask) {
        if (AndroPkgSystem.appInfo.targetSdkVersion < 23) {
            if (ask) HostPermissions.request(new String[] {HostPermissions.LOCATION}, INSTANCE::update);  // (it never does)
            return true;
        }
        return HostPermissions.check(HostPermissions.LOCATION) == 0;
    }
    private static void require() {
        if (!allowed(true)) throw new SecurityException("requires ACCESS_COARSE_LOCATION or ACCESS_FINE_LOCATION permission.");
    }

    // ---- providers

    public List<String> getAllProviders() { return PROVIDERS; }
    public List<String> getProviders(android.location.Criteria criteria, boolean enabledOnly) { return PROVIDERS; }
    public String getBestProvider(android.location.Criteria criteria, boolean enabledOnly) {
        return criteria != null && criteria.getAccuracy() == android.location.Criteria.ACCURACY_COARSE ? "network" : "gps";
    }
    /** (iOS gives places, nothing of the satellites.) */
    public Object getGnssCapabilities() { return Hidden.callStatic(Hidden.cls("android.location.GnssCapabilities"), "empty"); }

    public boolean hasProvider(String provider) { return PROVIDERS.contains(provider); }
    public boolean isProviderEnabledForUser(String provider, int userId) { return PROVIDERS.contains(provider); }
    public boolean isLocationEnabledForUser(int userId) { return true; }
    public List<String> getProviderPackages(String provider) { return Collections.emptyList(); }
    public Object getProviderProperties(String provider) {
        if (!PROVIDERS.contains(provider)) return null;
        boolean gps = provider.equals("gps"), passive = provider.equals("passive");
        Object b = Hidden.newInstance(Hidden.cls("android.location.provider.ProviderProperties$Builder"));
        Hidden.call(b, "setHasAltitudeSupport", !passive);
        Hidden.call(b, "setHasSpeedSupport", !passive);
        Hidden.call(b, "setHasBearingSupport", !passive);
        Hidden.call(b, "setHasSatelliteRequirement", gps);
        Hidden.call(b, "setPowerUsage", gps ? 3 : 1);
        Hidden.call(b, "setAccuracy", gps || provider.equals("fused") ? 1 : 2);
        return Hidden.call(b, "build");
    }

    // ---- requests

    private Request add(String provider, Object request, Object listener, PendingIntent operation) {
        Request r = new Request();
        r.listener = listener;
        r.operation = operation;
        r.provider = provider;
        long interval = (long) Hidden.call(request, "getIntervalMillis");
        r.passive = provider.equals("passive") || interval == PASSIVE_INTERVAL;
        long least = (long) Hidden.call(request, "getMinUpdateIntervalMillis");
        r.minInterval = r.passive ? least : Math.min(interval, Math.max(least, 0));
        r.minDistance = (float) Hidden.call(request, "getMinUpdateDistanceMeters");
        r.left = Math.max(1, (int) Hidden.call(request, "getMaxUpdates"));
        long duration = (long) Hidden.call(request, "getDurationMillis");
        if (duration < Long.MAX_VALUE / 2) r.until = SystemClock.elapsedRealtime() + duration;
        r.precise = (provider.equals("gps") || (int) Hidden.call(request, "getQuality") == 100)
                && HostPermissions.check(HostPermissions.PRECISE_LOCATION) == 0;
        synchronized (this) {
            requests.removeIf(o -> same(o, listener, operation));
            requests.add(r);
        }
        update();
        return r;
    }

    private static IBinder binder(Object o) { return o == null ? null : ((IInterface) o).asBinder(); }
    private static boolean same(Request r, Object listener, PendingIntent operation) {
        return listener != null ? r.listener != null && binder(r.listener) == binder(listener)
                : operation != null && operation.equals(r.operation);
    }

    public void registerLocationListener(String provider, Object request, Object listener, String pkg, String tag, String id) {
        require();
        add(provider, request, listener, null);
    }
    public synchronized void unregisterLocationListener(Object listener) {
        requests.removeIf(o -> same(o, listener, null));
        update();
    }
    public void registerLocationPendingIntent(String provider, Object request, PendingIntent operation, String pkg, String tag) {
        require();
        add(provider, request, null, operation);
    }
    public synchronized void unregisterLocationPendingIntent(PendingIntent operation) {
        requests.removeIf(o -> same(o, null, operation));
        update();
    }

    // getLastLocation(String provider, LastLocationRequest, String pkg, String tag)
    public Location getLastLocation(String provider, Object request, String pkg, String tag) {
        if (!allowed(false)) throw new SecurityException("requires ACCESS_COARSE_LOCATION or ACCESS_FINE_LOCATION permission.");
        Location l;
        synchronized (this) {
            l = last;
        }
        if (l == null && Device.present()) {
            double[] v = Device.lastLocation();
            if (v != null) l = location(v, (long) v[9]);
        }
        return l == null ? null : from(l, provider);
    }

    // getCurrentLocation(String provider, LocationRequest, ILocationCallback, String pkg, String tag, String id)
    public Object getCurrentLocation(String provider, Object request, Object callback, String pkg, String tag, String id) {
        require();
        Location known = getLastLocation(provider, null, pkg, tag);
        if (known != null && System.currentTimeMillis() - known.getTime() < CURRENT_AGE) {
            Hidden.call(callback, "onLocation", known);
            return null;
        }
        Request r = add(provider, request, null, null);
        r.callback = callback;
        r.left = 1;
        r.minInterval = 0;
        r.minDistance = 0;
        if (r.passive) {
            r.passive = false;
            update();
        }
        handler().postDelayed(() -> {
            synchronized (this) {
                if (!requests.remove(r)) return;
                update();
            }
            Hidden.call(callback, "onLocation", (Object) null);
        }, CURRENT_WAIT);
        return LocalService.create("android.os.ICancellationSignal", new Object() {
            public void cancel() {
                synchronized (LocationManagerImpl.this) {
                    requests.remove(r);
                    update();
                }
            }
        }).iface;
    }

    /** Has iOS look for the location as long and as well as someone wants it. */
    private synchronized void update() {
        if (!Device.present()) return;
        boolean want = false, precise = false;
        double distance = Double.MAX_VALUE;
        for (Request r : requests) {
            if (r.passive) continue;
            want = true;
            precise |= r.precise;
            distance = Math.min(distance, r.minDistance);
        }
        if (want == on && (!want || (precise == onPrecise && distance == onDistance))) return;
        on = want;
        onPrecise = precise;
        onDistance = distance;
        if (want) Device.startLocation(precise, distance);
        else Device.stopLocation();
    }

    private static Location location(double[] v, long time) {
        Location l = new Location("fused");
        l.setLatitude(v[0]);
        l.setLongitude(v[1]);
        l.setAccuracy((float) v[3]);
        if (v[4] > 0) {
            l.setAltitude(v[2]);
            l.setVerticalAccuracyMeters((float) v[4]);
        }
        if (v[5] >= 0) {
            l.setSpeed((float) v[5]);
            if (v[6] >= 0) l.setSpeedAccuracyMetersPerSecond((float) v[6]);
        }
        if (v[7] >= 0) {
            l.setBearing((float) v[7]);
            if (v[8] >= 0) l.setBearingAccuracyDegrees((float) v[8]);
        }
        l.setTime(time);
        long ago = Math.max(0, System.currentTimeMillis() - time);
        l.setElapsedRealtimeNanos(Math.max(1, SystemClock.elapsedRealtimeNanos() - ago * 1_000_000));
        return l;
    }
    private static Location from(Location l, String provider) {
        Location c = new Location(l);
        c.setProvider(provider);
        return c;
    }

    void onLocation(double[] v, long time) {
        if (v[3] < 0) return;  // (not valid)
        Location l = location(v, time);
        List<Runnable> tell = new ArrayList<>();
        synchronized (this) {
            last = l;
            boolean ended = false;
            for (Request r : new ArrayList<>(requests)) {
                if (SystemClock.elapsedRealtime() > r.until) {
                    requests.remove(r);
                    ended = true;
                    continue;
                }
                if (r.last != null && (time - r.last.getTime() < r.minInterval * 9 / 10 || r.last.distanceTo(l) < r.minDistance)) {
                    continue;
                }
                r.last = l;
                if (--r.left <= 0) {
                    requests.remove(r);
                    ended = true;
                }
                tell.add(() -> tell(r, from(l, r.provider)));
            }
            if (ended) update();
        }
        for (Runnable r : tell) r.run();
    }

    private static void tell(Request r, Location l) {
        try {
            if (r.callback != null) Hidden.call(r.callback, "onLocation", l);
            else if (r.listener != null) Hidden.call(r.listener, "onLocationChanged", Collections.singletonList(l), null);
            else if (r.operation != null) {
                r.operation.send(SystemIntents.app(), 0, new Intent().putExtra(LocationManager.KEY_LOCATION_CHANGED, l));
            }
        } catch (PendingIntent.CanceledException e) {
            INSTANCE.unregisterLocationPendingIntent(r.operation);
        } catch (RuntimeException e) {
            Log.w(TAG, "location listener", e);
        }
    }

    // ---- the geocoder

    public boolean geocoderIsPresent() { return Device.present(); }

    // getFromLocation(double, double, int max, GeocoderParams, IGeocodeListener)
    public void getFromLocation(double latitude, double longitude, int max, Object params, Object listener) {
        geocode(latitude, longitude, null, max, params, listener);
    }
    // getFromLocationName(String, lower left and upper right, int max, GeocoderParams, IGeocodeListener)
    public void getFromLocationName(String name, double lat1, double lon1, double lat2, double lon2, int max, Object params,
            Object listener) {
        geocode(0, 0, name, max, params, listener);
    }

    private void geocode(double latitude, double longitude, String name, int max, Object params, Object listener) {
        if (!Device.present()) {
            Hidden.call(listener, "onResults", "Service not Available", Collections.emptyList());
            return;
        }
        Locale locale = (Locale) Hidden.call(params, "getLocale");
        if (locale == null) locale = Locale.getDefault();
        int id;
        synchronized (geocoding) {
            id = nextGeocoding++;
            geocoding.put(id, listener);
            geocodingLocales.put(id, locale);
        }
        Device.geocode(id, latitude, longitude, name, locale.toLanguageTag());
    }

    void onGeocoded(int id, String[] places, double[] points) {
        Object listener;
        Locale locale;
        synchronized (geocoding) {
            listener = geocoding.remove(id);
            locale = geocodingLocales.remove(id);
        }
        if (listener == null) return;
        List<Address> found = new ArrayList<>();
        for (int i = 0; i < places.length; i++) {
            String[] p = places[i].split("\n", -1);
            for (int k = 0; k < p.length; k++) if (p[k].isEmpty()) p[k] = null;
            Address a = new Address(locale);
            a.setLatitude(points[2 * i]);
            a.setLongitude(points[2 * i + 1]);
            a.setFeatureName(p[2] != null ? p[2] : p[0]);
            a.setThoroughfare(p[1]);
            a.setSubThoroughfare(p[2]);
            a.setLocality(p[3]);
            a.setSubLocality(p[4]);
            a.setAdminArea(p[5]);
            a.setSubAdminArea(p[6]);
            a.setPostalCode(p[7]);
            a.setCountryName(p[8]);
            a.setCountryCode(p[9]);
            StringBuilder line = new StringBuilder();
            for (String part : new String[] {p[1] == null ? p[0] : p[2] == null ? p[1] : p[1] + " " + p[2], p[3],
                    p[7] == null ? p[5] : p[5] == null ? p[7] : p[5] + " " + p[7], p[8]}) {
                if (part != null) line.append(line.length() > 0 ? ", " : "").append(part);
            }
            a.setAddressLine(0, p[10] != null ? p[10] : line.toString());
            found.add(a);
        }
        Hidden.call(listener, "onResults", null, found);
    }
}
