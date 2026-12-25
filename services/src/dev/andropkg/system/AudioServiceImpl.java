package dev.andropkg.system;

import android.content.Intent;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * android.media.IAudioService: what Android's AudioService and MediaFocusControl decide, for the one app here; the
 * sound itself is iOS's (runtime/media/audio_session.mm).
 *
 * Audio focus: a stack of those in the app that asked, as MediaFocusControl keeps it. What the app holds decides
 * what other apps on the phone hear of it; and when iOS takes the sound away (a call, an alarm, another app), that is
 * one more on top of the stack, as a call is on Android.
 *
 * Volume: STREAM_MUSIC (in a call, STREAM_VOICE_CALL) is the iPhone's volume; the others are only kept.
 */
final class AudioServiceImpl {
    static final AudioServiceImpl INSTANCE = new AudioServiceImpl();
    private static final String TAG = "andropkg";

    private AudioServiceImpl() {}

    // ---- the host --------------------------------------------------------------------------------------

    /** The app wants the sound. (Which turn it is) << 1 | (whether it has it). `waits`: else, hostInterrupted says when. */
    private static native int nativeFocus(int gain, boolean waits);
    /** It has given one back, and has this one left (0: none). */
    private static native void nativeLeaveFocus(int gain);
    private static native void nativeCommunication(int mode, int device);
    private static native String nativeDevices();
    private static native float nativeVolume();
    private static native void nativeSetVolume(float volume, boolean show);
    private static native boolean nativePlays();
    private static native void nativeMuteMicrophone(boolean on);
    /** What a test makes happen: an interruption, headphones, ... (tests/apps/audio). */
    private static native void nativeTest(String command);

    private static volatile boolean bound;

    /** Called by the runtime once these are bound: with the first window or sound. */
    private static void hostReady() {
        bound = true;
        INSTANCE.sync();
    }

    private synchronized void sync() {
        if (mode != 0 || device() != 0) nativeCommunication(mode, device());
        if (muted) nativeMuteMicrophone(true);
        int gain = strongest(null);
        if (gain != 0 && !hostFocus(gain, true)) interrupt();
    }

    static String devices(String unknown) { return bound ? nativeDevices() : unknown; }

    // ---- focus -----------------------------------------------------------------------------------------

    private static final int NONE = 0, GAIN = 1, GAIN_TRANSIENT = 2, MAY_DUCK = 3, LOSS = -1, LOSS_TRANSIENT = -2;
    private static final int FAILED = 0, GRANTED = 1, DELAYED = 2;
    private static final int FLAG_DELAY_OK = 1;

    private static final class Focus {
        final String client;
        final Object dispatcher;  // IAudioFocusDispatcher
        final int gain, flags;
        int lost = NONE;
        boolean waits;  // for the first time

        Focus(String client, Object dispatcher, int gain, int flags) {
            this.client = client;
            this.dispatcher = dispatcher;
            this.gain = gain;
            this.flags = flags;
        }

        private void tell(int change) {
            Log.i(TAG, "audio focus: " + client + " " + change);
            if (dispatcher != null) Hidden.call(dispatcher, "dispatchAudioFocusChange", change, client);
        }

        /** Another one has asked for `gain`. True: this one is out for good. */
        boolean lose(int gain) {
            int loss = gain == GAIN ? LOSS : gain == MAY_DUCK ? -3 /* AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK */ : LOSS_TRANSIENT;
            if (lost != NONE) loss = Math.max(lost, loss);  // (never a lesser one than before)
            if (loss != lost) tell(loss);
            lost = loss;
            return loss == LOSS;
        }

        void gain() {
            if (lost != NONE || waits) tell(GAIN);
            lost = NONE;
            waits = false;
        }
    }

    private final List<Focus> stack = new ArrayList<>();  // the last one has the focus
    private boolean interrupted;  // by iOS: none of them has
    private int turn;

    private Focus top() { return stack.isEmpty() ? null : stack.get(stack.size() - 1); }

    private boolean hostFocus(int gain, boolean waits) {
        if (!bound) return true;
        int r = nativeFocus(gain, waits);
        turn = r >> 1;
        return (r & 1) != 0;
    }

    /** What other apps are to know of: the strongest of all in the stack. */
    private int strongest(Focus asks) {
        int gain = asks == null ? NONE : asks.gain;
        for (Focus f : stack) {
            if (asks != null && f.client.equals(asks.client)) continue;
            gain = gain == NONE || f.gain == GAIN || gain == MAY_DUCK ? f.gain : gain;
        }
        return gain;
    }

    // requestAudioFocus(AudioAttributes, int durationHint, IBinder cb, IAudioFocusDispatcher fd, String clientId,
    //     String callingPackage, String attributionTag, int flags, IAudioPolicyCallback pcb, int sdk)
    public synchronized int requestAudioFocus(Object attributes, int gain, IBinder cb, Object dispatcher, String client,
            String pkg, String tag, int flags, Object policy, int sdk) {
        Focus top = top(), f = new Focus(client, dispatcher, gain, flags);
        if (!interrupted && top != null && top.client.equals(client) && top.gain == gain && top.flags == flags) return GRANTED;
        boolean waits = (flags & FLAG_DELAY_OK) != 0;
        boolean ok = hostFocus(strongest(f), waits);
        if (!ok) interrupt();
        else interrupted = false;
        if (!ok && !waits) return FAILED;
        stack.removeIf(old -> old.client.equals(client));
        stack.removeIf(other -> other.lose(gain));
        f.waits = !ok;
        stack.add(f);
        return ok ? GRANTED : DELAYED;
    }

    public synchronized int abandonAudioFocus(Object dispatcher, String client, Object attributes, String pkg) {
        Focus top = top();
        if (!stack.removeIf(f -> f.client.equals(client))) return GRANTED;
        if (bound) nativeLeaveFocus(strongest(null));
        if (!interrupted && top.client.equals(client) && top() != null) top().gain();
        return GRANTED;
    }

    public void unregisterAudioFocusClient(String client) {}

    public synchronized int getCurrentAudioFocus() {
        return interrupted ? GAIN_TRANSIENT : stack.isEmpty() ? NONE : top().gain;
    }

    public int getFocusRampTimeMs(int focusGain, Object attributes) { return 0; }

    private void interrupt() {
        if (interrupted) return;
        interrupted = true;
        for (Focus f : stack) f.lose(GAIN_TRANSIENT);
    }

    /** iOS has taken the sound, or given it back; `resume`: for the app to go on with what it did. */
    private static void hostInterrupted(int turn, boolean on, boolean resume) { INSTANCE.interrupted(turn, on, resume); }

    private synchronized void interrupted(int turn, boolean on, boolean resume) {
        if (turn <= this.turn) return;  // (a request has found out before)
        this.turn = turn;
        if (on) {
            interrupt();
            return;
        }
        interrupted = false;
        Focus top = top();
        if (top == null) return;
        if (resume || top.waits) top.gain();
        else stack.removeIf(f -> f.lose(GAIN));
    }

    // ---- mode, and the device of a call -----------------------------------------------------------------

    private static final int IN_CALL = 2, IN_COMMUNICATION = 3;

    private int mode;
    private int chosen;  // setCommunicationDevice's, setSpeakerphoneOn's: an id, or 0
    private boolean sco;  // startBluetoothSco
    private int toldDevice;
    private final List<Object> modeListeners = new ArrayList<>(), deviceListeners = new ArrayList<>();

    public synchronized int getMode() { return mode; }

    public synchronized void setMode(int newMode, IBinder cb, String pkg) {
        if (newMode < 0 || newMode == mode || !allowed()) return;
        mode = newMode;
        communication();
        for (Object l : modeListeners) Hidden.call(l, "dispatchAudioModeChanged", mode);
    }

    /** Without this one (which apps only have to declare) AudioService does nothing. */
    private static boolean allowed() {
        return HostPermissions.check("android.permission.MODIFY_AUDIO_SETTINGS") == 0;
    }

    public synchronized void registerModeDispatcher(Object l) { modeListeners.add(l); }
    public synchronized void unregisterModeDispatcher(Object l) { remove(modeListeners, l); }
    public synchronized void registerCommunicationDeviceDispatcher(Object l) { deviceListeners.add(l); }
    public synchronized void unregisterCommunicationDeviceDispatcher(Object l) { remove(deviceListeners, l); }

    private static void remove(List<Object> listeners, Object l) {
        IBinder b = ((IInterface) l).asBinder();
        listeners.removeIf(x -> ((IInterface) x).asBinder() == b);
    }

    /** audio_session.mm's: 1 the speaker, 2 the earpiece, 3 with a cable, 4 Bluetooth. */
    private int device() {
        AudioDevices.Device d = chosen == 0 ? null : AudioDevices.byId(chosen);
        if (d == null) return sco ? 4 : 0;
        return d.type == AudioDevices.SPEAKER ? 1 : d.type == AudioDevices.EARPIECE ? 2 : d.bluetooth() ? 4 : 3;
    }

    private static boolean forCalls(AudioDevices.Device d) {
        return d.output && AudioDevices.is(d.type, AudioDevices.EARPIECE, AudioDevices.SPEAKER, AudioDevices.WIRED_HEADSET,
                AudioDevices.WIRED_HEADPHONE, AudioDevices.USB_HEADSET, AudioDevices.SCO_HEADSET, AudioDevices.BLE_HEADSET);
    }

    public int[] getAvailableCommunicationDeviceIds() {
        List<AudioDevices.Device> all = AudioDevices.all();
        all.removeIf(d -> !forCalls(d));
        return AudioDevices.ids(all);
    }

    /** The one chosen; else a headset, else the earpiece. */
    public synchronized int getCommunicationDevice() {
        AudioDevices.Device best = null;
        for (AudioDevices.Device d : AudioDevices.all()) {
            if (!forCalls(d)) continue;
            if (d.id == chosen || chosen == 0 && sco && d.bluetooth()) return d.id;
            if (best == null || d.wired() || best.type == AudioDevices.SPEAKER) best = d;
        }
        return best == null ? 0 : best.id;
    }

    public synchronized boolean setCommunicationDevice(IBinder cb, int id) {
        AudioDevices.Device d = id == 0 ? null : AudioDevices.byId(id);
        if (id != 0 && (d == null || !forCalls(d))) {
            throw new IllegalArgumentException("invalid device ID " + id);
        }
        choose(id);
        return true;
    }

    private void choose(int id) {
        boolean speaker = isSpeakerphoneOn();
        chosen = id;
        communication();
        if (speaker != isSpeakerphoneOn()) send(new Intent(AudioManager.ACTION_SPEAKERPHONE_STATE_CHANGED), false);
    }

    private void communication() {
        if (bound) nativeCommunication(mode, device());
        int now = getCommunicationDevice();
        if (now == toldDevice) return;
        toldDevice = now;
        for (Object l : deviceListeners) Hidden.call(l, "dispatchCommunicationDeviceChanged", now);
    }

    public synchronized boolean isSpeakerphoneOn() {
        AudioDevices.Device d = chosen == 0 ? null : AudioDevices.byId(chosen);
        return d != null && d.type == AudioDevices.SPEAKER;
    }

    public synchronized void setSpeakerphoneOn(IBinder cb, boolean on) {
        if (on == isSpeakerphoneOn() || !allowed()) return;
        int speaker = 0;
        if (on) for (AudioDevices.Device d : AudioDevices.all()) if (d.type == AudioDevices.SPEAKER) speaker = d.id;
        choose(speaker);
    }

    public synchronized boolean isBluetoothScoOn() { return device() == 4; }
    public synchronized void setBluetoothScoOn(boolean on) { setSco(on); }
    public synchronized void startBluetoothSco(IBinder cb, int targetSdk) { startSco(); }
    public synchronized void startBluetoothScoVirtualCall(IBinder cb) { startSco(); }
    public synchronized void stopBluetoothSco(IBinder cb) {
        if (sco) scoState(AudioManager.SCO_AUDIO_STATE_CONNECTED, AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
        setSco(false);
    }

    private void setSco(boolean on) {
        if (sco == on) return;
        sco = on;
        communication();
    }

    private void startSco() {
        boolean headset = false;
        for (AudioDevices.Device d : AudioDevices.all()) headset |= d.output && AudioDevices.is(d.type, AudioDevices.SCO_HEADSET);
        if (!headset) {
            scoState(AudioManager.SCO_AUDIO_STATE_DISCONNECTED, AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
            return;
        }
        if (!sco) scoState(AudioManager.SCO_AUDIO_STATE_DISCONNECTED, AudioManager.SCO_AUDIO_STATE_CONNECTING);
        setSco(true);
        scoState(AudioManager.SCO_AUDIO_STATE_CONNECTING, AudioManager.SCO_AUDIO_STATE_CONNECTED);
    }

    private static void scoState(int before, int now) {
        send(new Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
                .putExtra(AudioManager.EXTRA_SCO_AUDIO_PREVIOUS_STATE, before)
                .putExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, now), true);
    }

    private static void send(Intent intent, boolean sticky) { AndroPkgSystem.broadcasts().send(intent, sticky, null); }

    // ---- the microphone ----------------------------------------------------------------------------------

    private boolean muted;

    public synchronized boolean isMicrophoneMuted() { return muted; }

    public synchronized void setMicrophoneMute(boolean on, String pkg, int user, String tag) {
        if (on == muted || !allowed()) return;
        muted = on;
        if (bound) nativeMuteMicrophone(on);
        send(new Intent(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED), false);
    }

    // ---- devices -----------------------------------------------------------------------------------------

    private final List<Object> routeObservers = new ArrayList<>();
    private AudioDevices.Device headset;  // with a cable

    /** Another device is in use, or there is one more or less; `unplugged`: the one that sounded is gone. */
    private static void hostDevices(boolean unplugged) { INSTANCE.devicesChanged(unplugged); }

    private void devicesChanged(boolean unplugged) {
        if (unplugged) send(new Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY), false);
        AudioDevices.changed();
        AudioDevices.Device wired = null;
        for (AudioDevices.Device d : AudioDevices.all()) if (d.output && d.wired()) wired = d;
        synchronized (this) {
            if ((wired == null) != (headset == null)) {
                AudioDevices.Device d = wired != null ? wired : headset;
                headset = wired;
                send(new Intent(Intent.ACTION_HEADSET_PLUG)
                        .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                        .putExtra("state", wired != null ? 1 : 0)
                        .putExtra("name", d.name)
                        .putExtra("portName", d.name)
                        .putExtra("address", d.address)
                        .putExtra("microphone", d.type == AudioDevices.WIRED_HEADPHONE ? 0 : 1), true);
            }
            if (chosen != 0 && AudioDevices.byId(chosen) == null) choose(0);
            else communication();
            Object routes = routes();
            for (Object o : routeObservers) Hidden.call(o, "dispatchAudioRoutesChanged", routes);
        }
        MediaRouterImpl.INSTANCE.changed();
    }

    /** What the old android.media.MediaRouter shows. */
    private static Object routes() {
        Object info = Hidden.newInstance(Hidden.cls("android.media.AudioRoutesInfo"));
        int main = 0;  // AudioRoutesInfo.MAIN_*
        for (AudioDevices.Device d : AudioDevices.all()) {
            if (!d.output) continue;
            if (AudioDevices.is(d.type, AudioDevices.WIRED_HEADSET, AudioDevices.USB_HEADSET)) main |= 1;
            else if (d.type == AudioDevices.WIRED_HEADPHONE) main |= 2;
            else if (d.type == AudioDevices.HDMI) main |= 8;
            else if (d.type == AudioDevices.USB_DEVICE) main |= 16;
            else if (AudioDevices.is(d.type, AudioDevices.A2DP, AudioDevices.BLE_HEADSET)) Hidden.setField(info, "bluetoothName", d.name);
        }
        Hidden.setField(info, "mainType", main);
        return info;
    }

    public synchronized Object startWatchingRoutes(Object observer) {
        routeObservers.add(observer);
        return routes();
    }

    public int getDeviceMaskForStream(int stream) { return AudioDevices.output().type; }
    public boolean isBluetoothA2dpOn() { return AudioDevices.output().type == AudioDevices.A2DP; }

    // ---- volume ------------------------------------------------------------------------------------------

    private static final int VOICE_CALL = 0, RING = 2, MUSIC = 3, STREAMS = 12;
    // AudioSystem's, for the streams 0..11.
    private static final int[] MAX = {5, 7, 7, 15, 7, 7, 15, 7, 15, 15, 15, 15};
    private static final int[] SAME_AS = {VOICE_CALL, RING, RING, MUSIC, 4, RING, 6, RING, RING, MUSIC, MUSIC, MUSIC};
    private final int[] volume = {4, 5, 5, 11, 6, 5, 7, 5, 11, 11, 11, 11};  // of those that others are the same as
    private final boolean[] mute = new boolean[STREAMS];
    private boolean hostKnown;  // whether the iPhone's volume is among them
    private int ringerMode = AudioManager.RINGER_MODE_NORMAL;

    private static boolean valid(int stream) { return stream >= 0 && stream < STREAMS; }

    private static int rescale(int index, int from, int to) {
        return from == to ? index : (index * MAX[to] + MAX[from] / 2) / MAX[from];
    }

    /** The stream that is the iPhone's volume. */
    private int hostStream() { return mode == IN_CALL || mode == IN_COMMUNICATION ? VOICE_CALL : MUSIC; }

    public int getStreamMaxVolume(int stream) { return valid(stream) ? MAX[stream] : 0; }
    public int getStreamMinVolume(int stream) { return stream == VOICE_CALL ? 1 : 0; }
    public int getStreamTypeAlias(int stream) { return valid(stream) ? SAME_AS[stream] : stream; }

    public synchronized int getStreamVolume(int stream) {
        return valid(stream) && !mute[SAME_AS[stream]] ? getLastAudibleStreamVolume(stream) : 0;
    }

    public synchronized int getLastAudibleStreamVolume(int stream) {
        if (bound && !hostKnown) volumeIs(nativeVolume());
        return valid(stream) ? rescale(volume[SAME_AS[stream]], SAME_AS[stream], stream) : 0;
    }

    public synchronized void setStreamVolume(int stream, int index, int flags, String pkg) {
        if (!valid(stream)) return;
        int s = SAME_AS[stream];
        change(s, rescale(Math.max(getStreamMinVolume(stream), Math.min(MAX[stream], index)), stream, s), false, flags);
    }

    public void setStreamVolumeWithAttribution(int stream, int index, int flags, String pkg, String tag) {
        setStreamVolume(stream, index, flags, pkg);
    }

    /** `stream`: AudioManager.USE_DEFAULT_STREAM_TYPE is what sounds. */
    public synchronized void adjustStreamVolume(int stream, int direction, int flags, String pkg) {
        if (!valid(stream)) stream = hostStream();
        int s = SAME_AS[stream], index = volume[s];
        switch (direction) {
            case AudioManager.ADJUST_MUTE: change(s, index, true, flags); break;
            case AudioManager.ADJUST_UNMUTE: change(s, index, false, flags); break;
            case AudioManager.ADJUST_TOGGLE_MUTE: change(s, index, !mute[s], flags); break;
            case AudioManager.ADJUST_RAISE: change(s, mute[s] ? index : Math.min(MAX[s], index + 1), false, flags); break;
            case AudioManager.ADJUST_LOWER: change(s, Math.max(getStreamMinVolume(s), index - 1), mute[s], flags); break;
            default: if (s == hostStream() && (flags & AudioManager.FLAG_SHOW_UI) != 0) change(s, index, mute[s], flags);
        }
    }

    public void adjustStreamVolumeWithAttribution(int stream, int direction, int flags, String pkg, String tag) {
        adjustStreamVolume(stream, direction, flags, pkg);
    }

    // adjustSuggestedStreamVolumeForUid(int stream, int direction, int flags, String pkg, int uid, int pid, UserHandle, int sdk)
    public void adjustSuggestedStreamVolumeForUid(int stream, int direction, int flags, String pkg, int uid, int pid, Object user, int sdk) {
        adjustStreamVolume(stream, direction, flags, pkg);
    }

    private void change(int s, int index, boolean silent, int flags) {
        int before = mute[s] ? 0 : volume[s], now = silent ? 0 : index;
        boolean wasMute = mute[s];
        volume[s] = index;
        mute[s] = silent;
        if (s == hostStream() && bound) nativeSetVolume((float) now / MAX[s], (flags & AudioManager.FLAG_SHOW_UI) != 0);
        if (wasMute != silent) {
            send(new Intent("android.media.STREAM_MUTE_CHANGED_ACTION")
                    .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", s)
                    .putExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", silent), false);
        }
        if (before != now) volumeChanged(s, before, now);
    }

    private static final String[] SETTINGS = {"volume_voice", "volume_system", "volume_ring", "volume_music", "volume_alarm",
            "volume_notification", "volume_bluetooth_sco", "volume_ring", "volume_dtmf", "volume_tts", "volume_a11y", "volume_assistant"};

    private void volumeChanged(int s, int before, int now) {
        for (int stream = 0; stream < STREAMS; stream++) {
            if (SAME_AS[stream] != s) continue;
            send(new Intent("android.media.VOLUME_CHANGED_ACTION")
                    .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", stream)
                    .putExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", rescale(now, s, stream))
                    .putExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", rescale(before, s, stream))
                    .putExtra("android.media.EXTRA_VOLUME_STREAM_TYPE_ALIAS", s), false);
        }
        // (Many apps watch the settings instead, where AudioService keeps it.)
        ContentServiceImpl.INSTANCE.changed(Settings.System.getUriFor(SETTINGS[s] + "_speaker"));
        if (s == hostStream()) MediaRouterImpl.INSTANCE.changed();
    }

    /** The iPhone's volume: its buttons, Control Center, or what the app has set. */
    private static void hostVolume(float volume) { INSTANCE.volumeIs(volume); }

    private synchronized void volumeIs(float host) {
        int s = hostStream(), before = mute[s] ? 0 : volume[s], now = Math.round(host * MAX[s]);
        boolean first = !hostKnown;
        hostKnown = true;
        if (now == before) return;
        mute[s] = false;
        volume[s] = now;
        if (!first) volumeChanged(s, before, now);
    }

    public synchronized boolean isStreamMute(int stream) { return valid(stream) && mute[SAME_AS[stream]]; }
    public boolean isMasterMute() { return false; }
    public boolean isVolumeFixed() { return false; }
    public boolean isStreamAffectedByRingerMode(int stream) { return valid(stream) && SAME_AS[stream] == RING; }
    public boolean isStreamAffectedByMute(int stream) { return valid(stream); }
    public int getUiSoundsStreamType() { return 1; /* STREAM_SYSTEM */ }
    public boolean shouldVibrate(int type) { return false; }
    public boolean isAudioServerRunning() { return true; }

    public boolean isValidRingerMode(int mode) { return mode >= 0 && mode <= 2; }
    public synchronized int getRingerModeExternal() { return ringerMode; }
    public synchronized int getRingerModeInternal() { return ringerMode; }
    public void setRingerModeInternal(int mode, String caller) { setRingerModeExternal(mode, caller); }
    public synchronized void setRingerModeExternal(int mode, String caller) {
        if (mode == ringerMode || !isValidRingerMode(mode)) return;
        ringerMode = mode;
        send(new Intent(AudioManager.RINGER_MODE_CHANGED_ACTION).putExtra(AudioManager.EXTRA_RINGER_MODE, mode), true);
    }

    // ---- who plays and records ------------------------------------------------------------------------------

    /** Anything on the phone. */
    public boolean isMusicActive(boolean remotely) { return bound && nativePlays(); }

    private final List<Object> players = new ArrayList<>();  // AudioPlaybackConfiguration
    private final List<Object> playerListeners = new ArrayList<>(), recorderListeners = new ArrayList<>();
    private int lastPlayer;

    private Object player(int id) {
        for (Object p : players) if ((int) Hidden.call(p, "getPlayerInterfaceId") == id) return p;
        return null;
    }

    private void playersChanged(boolean released) {
        if (playerListeners.isEmpty()) return;
        List<Object> active = getActivePlaybackConfigurations();
        for (Object l : playerListeners) Hidden.call(l, "dispatchPlaybackConfigChange", active, released);
    }

    public synchronized List<Object> getActivePlaybackConfigurations() {
        List<Object> active = new ArrayList<>();
        for (Object p : players) {
            if ((boolean) Hidden.call(p, "isActive")) active.add(Hidden.callStatic(p.getClass(), "anonymizedCopy", p));
        }
        return active;
    }

    // trackPlayer(PlayerBase.PlayerIdCard)
    public synchronized int trackPlayer(Object card) {
        int id = ++lastPlayer * 8 + 7;
        players.add(Hidden.newInstance(Hidden.cls("android.media.AudioPlaybackConfiguration"), card, id, Process.myUid(), Process.myPid()));
        return id;
    }

    public synchronized void playerAttributes(int id, Object attributes) {
        Object p = player(id);
        if (p != null && (boolean) Hidden.call(p, "handleAudioAttributesEvent", attributes)) playersChanged(false);
    }

    public synchronized void playerSessionId(int id, int session) {
        Object p = player(id);
        if (p != null && (boolean) Hidden.call(p, "handleSessionIdEvent", session)) playersChanged(false);
    }

    public synchronized void playerEvent(int id, int event, int device) {
        Object p = player(id);
        if (p != null && (boolean) Hidden.call(p, "handleStateEvent", event, device)) playersChanged(false);
    }

    public synchronized void releasePlayer(int id) {
        Object p = player(id);
        if (p == null) return;
        boolean active = (boolean) Hidden.call(p, "isActive");
        players.remove(p);
        if (active) playersChanged(true);
    }

    public synchronized void registerPlaybackCallback(Object l) { playerListeners.add(l); }
    public synchronized void unregisterPlaybackCallback(Object l) { remove(playerListeners, l); }

    private static final class Recorder {
        final int session;
        final Object configuration;  // AudioRecordingConfiguration

        Recorder(int session, Object configuration) {
            this.session = session;
            this.configuration = configuration;
        }
    }

    private final List<Recorder> recorders = new ArrayList<>();

    /** An AudioRecord has started, or stopped (runtime/media/audio_input.mm). */
    private static void hostRecords(boolean on, int session, int source, int rate, int channels, int encoding) {
        INSTANCE.records(on, session, source, rate, channels, encoding);
    }

    private synchronized void records(boolean on, int session, int source, int rate, int channels, int encoding) {
        boolean was = recorders.removeIf(r -> r.session == session);
        if (on) {
            AudioFormat format = new AudioFormat.Builder().setSampleRate(rate).setEncoding(encoding)
                    .setChannelMask(channels > 1 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO).build();
            recorders.add(new Recorder(session, Hidden.newInstance(Hidden.cls("android.media.AudioRecordingConfiguration"),
                    Process.myUid(), session, source, format, format, 0, AndroPkgSystem.appInfo.packageName)));
        } else if (!was) {
            return;
        }
        List<Object> all = getActiveRecordingConfigurations();
        for (Object l : recorderListeners) Hidden.call(l, "dispatchRecordingConfigChange", all);
    }

    public synchronized List<Object> getActiveRecordingConfigurations() {
        List<Object> all = new ArrayList<>();
        for (Recorder r : recorders) all.add(r.configuration);
        return all;
    }

    public synchronized void registerRecordingCallback(Object l) { recorderListeners.add(l); }
    public synchronized void unregisterRecordingCallback(Object l) { remove(recorderListeners, l); }
}
