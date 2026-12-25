package dev.andropkg.system;

import android.media.AudioManager;
import android.media.MediaRoute2Info;
import android.media.RoutingSessionInfo;
import android.os.IBinder;
import android.os.IInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * android.media.IMediaRouterService: the output in use (AudioDevices) as the one system route, in the one system
 * session, which MediaRouter2 requires to exist. No remote routes (Cast).
 */
final class MediaRouterImpl {
    static final MediaRouterImpl INSTANCE = new MediaRouterImpl();
    private static final String PROVIDER = "com.android.server.media/.SystemMediaRoute2Provider";
    private static final String ROUTE = "DEFAULT_ROUTE";
    private static final int MAX_VOLUME = 15;

    private final List<Object> routers = new ArrayList<>();  // IMediaRouter2
    private MediaRoute2Info route;
    private RoutingSessionInfo session;

    private MediaRouterImpl() {}

    private static int type(AudioDevices.Device d) {
        switch (d.type) {
            case AudioDevices.WIRED_HEADSET: return MediaRoute2Info.TYPE_WIRED_HEADSET;
            case AudioDevices.WIRED_HEADPHONE: case AudioDevices.LINE: return MediaRoute2Info.TYPE_WIRED_HEADPHONES;
            case AudioDevices.A2DP: case AudioDevices.SCO_HEADSET: return MediaRoute2Info.TYPE_BLUETOOTH_A2DP;
            case AudioDevices.BLE_HEADSET: return MediaRoute2Info.TYPE_BLE_HEADSET;
            case AudioDevices.HDMI: return MediaRoute2Info.TYPE_HDMI;
            case AudioDevices.USB_DEVICE: return MediaRoute2Info.TYPE_USB_DEVICE;
            case AudioDevices.USB_HEADSET: return MediaRoute2Info.TYPE_USB_HEADSET;
            default: return MediaRoute2Info.TYPE_BUILTIN_SPEAKER;
        }
    }

    private void build() {
        AudioDevices.Device d = AudioDevices.output();
        int type = type(d), volume = AudioServiceImpl.INSTANCE.getStreamVolume(AudioManager.STREAM_MUSIC);
        String name = type == MediaRoute2Info.TYPE_BUILTIN_SPEAKER ? "Phone" : !d.name.isEmpty() ? d.name
                : type == MediaRoute2Info.TYPE_HDMI ? "HDMI" : "Headphones";
        MediaRoute2Info.Builder b = new MediaRoute2Info.Builder(ROUTE, name)
                .addFeature(MediaRoute2Info.FEATURE_LIVE_AUDIO)
                .addFeature(MediaRoute2Info.FEATURE_LIVE_VIDEO)
                .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
                .setVolumeMax(MAX_VOLUME)
                .setVolume(volume)
                .setConnectionState(MediaRoute2Info.CONNECTION_STATE_CONNECTED);
        Hidden.call(b, "setType", type);
        Hidden.call(b, "setSystemRoute", true);
        Hidden.call(b, "setProviderId", PROVIDER);
        route = b.build();
        RoutingSessionInfo.Builder s = new RoutingSessionInfo.Builder("SYSTEM_SESSION", "")
                .addSelectedRoute(ROUTE)
                .setVolumeHandling(MediaRoute2Info.PLAYBACK_VOLUME_VARIABLE)
                .setVolumeMax(MAX_VOLUME)
                .setVolume(volume);
        Hidden.call(s, "setProviderId", PROVIDER);
        Hidden.call(s, "setSystemSession", true);
        session = s.build();
    }

    /** The output or its volume is another one. */
    synchronized void changed() {
        if (route == null) return;  // (nobody has asked)
        MediaRoute2Info before = route;
        build();
        if (route.equals(before)) return;
        for (Object r : routers) {
            Hidden.call(r, "notifyRoutesUpdated", getSystemRoutes());
            Hidden.call(r, "notifySessionInfoChanged", session);
        }
    }

    public synchronized List<MediaRoute2Info> getSystemRoutes() {
        if (route == null) build();
        return Collections.singletonList(route);
    }

    public synchronized RoutingSessionInfo getSystemSessionInfo() {
        if (route == null) build();
        return session;
    }

    public RoutingSessionInfo getSystemSessionInfoForPackage(Object manager, String pkg) { return getSystemSessionInfo(); }
    public List<RoutingSessionInfo> getRemoteSessions(Object manager) { return Collections.emptyList(); }

    public synchronized void registerRouter2(Object router, String pkg) {
        routers.add(router);
        Hidden.call(router, "notifyRouterRegistered", getSystemRoutes(), getSystemSessionInfo());
    }

    public synchronized void unregisterRouter2(Object router) {
        IBinder b = ((IInterface) router).asBinder();
        routers.removeIf(r -> ((IInterface) r).asBinder() == b);
    }

    public void setRouteVolumeWithRouter2(Object router, MediaRoute2Info of, int volume) { setVolume(volume); }
    public void setSessionVolumeWithRouter2(Object router, String id, int volume) { setVolume(volume); }

    private static void setVolume(int volume) {
        AudioServiceImpl.INSTANCE.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0, null);
    }
}
