package dev.andropkg.test.audio;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.media.PlaybackParams;
import android.media.VolumeAutomation;
import android.media.VolumeShaper;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * The app's sound among the phone's: audio focus, calls, headphones, the volume, the mode of a call, who plays
 * and records. The runtime's test commands (host()) are what the phone does. Everything plays at volume 0.
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private static final String TAG = "AudioTest";
    private static final int RATE = 48000;

    private AudioManager am;
    private Handler events;
    private final List<String> heard = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView view = new TextView(this);
        view.setText("Audio");
        setContentView(view);
        am = getSystemService(AudioManager.class);
        HandlerThread t = new HandlerThread("events");
        t.start();
        events = new Handler(t.getLooper());
        new Thread(() -> {
            step("focus", this::focus);
            step("interruptions", this::interruptions);
            step("players", this::players);
            step("devices", this::devices);
            step("communication", this::communication);
            step("volume", this::volume);
            step("speed", this::speed);
            step("shapers", this::shapers);
            step("lists", this::lists);
            step("microphone", this::microphone);
            step("keys", this::keys);
            Log.i(TAG, "[audio] done");
            runOnUiThread(this::finish);
        }, "audio-test").start();
    }

    private interface Step { void run() throws Exception; }

    private void step(String name, Step s) {
        try {
            s.run();
        } catch (Throwable t) {
            Log.e(TAG, "[audio] WRONG " + name + ": " + t, t);
        }
    }

    private static void check(String name, boolean ok, Object seen) {
        Log.i(TAG, "[audio] " + (ok ? "" : "WRONG ") + name + ": " + seen);
    }

    private void hear(String event) {
        synchronized (heard) {
            heard.add(event);
            heard.notifyAll();
        }
    }

    /** What came since the last time, in any order, has to be this. */
    private void expect(String name, String... wanted) throws InterruptedException {
        List<String> got;
        synchronized (heard) {
            long end = System.nanoTime() + 3000000000L;
            while (heard.size() < wanted.length && System.nanoTime() < end) heard.wait(50);
            heard.wait(150);  // (one too many?)
            got = new ArrayList<>(heard);
            heard.clear();
        }
        Collections.sort(got);
        Arrays.sort(wanted);
        boolean ok = got.equals(Arrays.asList(wanted));
        check(name, ok, got + (ok ? "" : " and not " + Arrays.toString(wanted)));
    }

    private static boolean await(BooleanSupplier what) throws InterruptedException {
        for (int i = 0; i < 300; i++, Thread.sleep(10)) if (what.getAsBoolean()) return true;
        return false;
    }

    /** What happens to the phone (runtime/media/audio_session.mm: andropkg_test_audio). */
    private static void host(String command) throws Exception {
        java.lang.reflect.Method m = Class.forName("dev.andropkg.system.AudioServiceImpl", true, ClassLoader.getSystemClassLoader())
                .getDeclaredMethod("nativeTest", String.class);
        m.setAccessible(true);
        m.invoke(null, command);
    }

    private static AudioAttributes attributes(int usage) { return new AudioAttributes.Builder().setUsage(usage).build(); }

    private AudioFocusRequest request(String name, int gain, boolean later) {
        return new AudioFocusRequest.Builder(gain).setAudioAttributes(attributes(AudioAttributes.USAGE_MEDIA))
                .setAcceptsDelayedFocusGain(later).setOnAudioFocusChangeListener(c -> hear(name + " " + c), events).build();
    }

    private void focus() throws Exception {
        AudioFocusRequest a = request("a", AudioManager.AUDIOFOCUS_GAIN, false);
        AudioFocusRequest b = request("b", AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, false);
        AudioFocusRequest c = request("c", AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, false);
        AudioFocusRequest d = request("d", AudioManager.AUDIOFOCUS_GAIN, false);
        check("a granted", am.requestAudioFocus(a) == 1, 1);
        check("a again", am.requestAudioFocus(a) == 1, 1);
        expect("alone");
        am.requestAudioFocus(b);
        expect("a ducks for b", "a -3");
        am.requestAudioFocus(c);
        expect("both pause for c", "a -2", "b -2");
        check("c gives it back", am.abandonAudioFocusRequest(c) == 1, 1);
        expect("b goes on", "b 1");
        am.abandonAudioFocusRequest(b);
        expect("a goes on", "a 1");
        am.requestAudioFocus(b);
        am.requestAudioFocus(d);
        expect("d takes it for good", "a -3", "a -1", "b -1");
        am.abandonAudioFocusRequest(d);
        expect("nobody is left");
        AudioManager.OnAudioFocusChangeListener old = change -> hear("old " + change);
        am.requestAudioFocus(old, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        am.requestAudioFocus(c);
        expect("the old way", "old -2");
        am.abandonAudioFocus(old);  // (from below)
        am.abandonAudioFocusRequest(c);
        expect("gone while paused");
    }

    private void interruptions() throws Exception {
        AudioFocusRequest a = request("a", AudioManager.AUDIOFOCUS_GAIN, false);
        AudioFocusRequest b = request("b", AudioManager.AUDIOFOCUS_GAIN, false);
        AudioFocusRequest c = request("c", AudioManager.AUDIOFOCUS_GAIN, true);
        am.requestAudioFocus(a);
        host("interrupt");
        expect("another app plays", "a -2");
        host("over");
        expect("and stops", "a 1");
        host("interrupt");
        host("stays");
        expect("another app plays on", "a -1", "a -2");
        am.requestAudioFocus(a);
        host("call");
        expect("a call", "a -2");
        check("no focus in a call", am.requestAudioFocus(b) == 0, 0);
        check("but later", am.requestAudioFocus(c) == 2, 2);
        expect("a loses it to the one that waits", "a -1");
        host("over");
        expect("after the call", "c 1");
        am.abandonAudioFocusRequest(c);
        host("call");
        check("later again", am.requestAudioFocus(c) == 2, 2);
        am.abandonAudioFocusRequest(c);
        host("over");
        expect("nobody waits");
        check("free", am.requestAudioFocus(b) == 1, 1);
        am.abandonAudioFocusRequest(b);
    }

    /** Silence, on and on; `sounds` says how to stop it. */
    private static final class Hum {
        final AudioTrack track;
        volatile boolean goes = true;
        final Thread writer;

        Hum() {
            track = new AudioTrack.Builder().setAudioAttributes(attributes(AudioAttributes.USAGE_GAME))
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(RATE / 5 * 4).build();
            track.setVolume(0);
            track.play();
            writer = new Thread(() -> {
                short[] pcm = new short[960];
                while (goes) track.write(pcm, 0, pcm.length);
            });
            writer.start();
        }

        /** The frames that are played in a second, about. */
        int pace() throws InterruptedException {
            long start = System.nanoTime();
            int from = track.getPlaybackHeadPosition();
            Thread.sleep(600);
            return (int) ((track.getPlaybackHeadPosition() - from) * 1000000000L / (System.nanoTime() - start));
        }

        void end() throws InterruptedException {
            goes = false;
            writer.join();
            track.release();
        }
    }

    private static boolean near(int pace, int wanted) { return Math.abs(pace - wanted) < wanted / 8; }

    /** What sounds without asking for the focus. */
    private void players() throws Exception {
        Hum hum = new Hum();
        await(() -> hum.track.getPlaybackHeadPosition() > 0);
        int pace = hum.pace();
        check("a track plays", near(pace, RATE), pace);
        MediaPlayer mp = MediaPlayer.create(this, R.raw.tone_opus);
        mp.setLooping(true);
        mp.setVolume(0, 0);
        mp.start();
        await(() -> mp.getCurrentPosition() > 0);
        check("music", am.isMusicActive(), am.isMusicActive());
        host("call");
        Thread.sleep(1200);  // (the first second waits for what may be over at once)
        int at = mp.getCurrentPosition();
        check("a call: no music", !am.isMusicActive(), am.isMusicActive());
        pace = hum.pace();
        check("a call: the track goes on unheard", near(pace, RATE), pace);
        check("a call: the player stands still", mp.isPlaying() && mp.getCurrentPosition() == at, at + " " + mp.getCurrentPosition());
        host("over");
        check("then it goes on", await(() -> mp.getCurrentPosition() != at), mp.getCurrentPosition() != at);
        pace = hum.pace();
        check("and so does the track", near(pace, RATE), pace);
        host("interrupt");  // (beside another app's sound iOS lets a game play: a second later)
        Thread.sleep(1300);
        int then = mp.getCurrentPosition();
        check("beside another app", await(() -> mp.getCurrentPosition() != then), mp.getCurrentPosition() != then);
        host("over");
        host("others on");
        mp.release();
        hum.end();
        check("another app's music", am.isMusicActive(), am.isMusicActive());
        host("others off");
        check("silence", !am.isMusicActive(), am.isMusicActive());
        expect("no focus, no loss");
    }

    private static String types(AudioDeviceInfo[] devices) {
        List<String> all = new ArrayList<>();
        for (AudioDeviceInfo d : devices) all.add(d.getType() + (d.isSink() ? "" : "i"));
        Collections.sort(all);
        return String.join(" ", all);
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent i) {
            String s = i.getAction().substring(i.getAction().lastIndexOf('.') + 1).replace("ACTION_SCO", "SCO");
            if (s.equals("HEADSET_PLUG")) s += " " + i.getIntExtra("state", -1) + " " + i.getStringExtra("name") + " " + i.getIntExtra("microphone", -1);
            if (s.equals("SCO_AUDIO_STATE_UPDATED")) s += " " + i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -9);
            if (s.equals("VOLUME_CHANGED_ACTION") || s.equals("STREAM_MUTE_CHANGED_ACTION")) {
                int stream = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1);
                if (stream > AudioManager.STREAM_NOTIFICATION) return;  // (and those that are the same as these)
                s += " " + stream + (s.startsWith("V") ? " " + i.getIntExtra("android.media.EXTRA_PREV_VOLUME_STREAM_VALUE", -1)
                        + ">" + i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                        : " " + i.getBooleanExtra("android.media.EXTRA_STREAM_VOLUME_MUTED", false));
            }
            hear(s);
        }
    };

    private void listen(String... actions) {
        IntentFilter f = new IntentFilter();
        for (String a : actions) f.addAction(a);
        registerReceiver(receiver, f, null, events);
    }

    private void devices() throws Exception {
        AudioDeviceCallback callback = new AudioDeviceCallback() {
            private boolean first = true;

            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                if (!first) hear("added " + types(added));
                first = false;  // (those there are)
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) { hear("removed " + types(removed)); }
        };
        am.registerAudioDeviceCallback(callback, events);
        listen(AudioManager.ACTION_AUDIO_BECOMING_NOISY, Intent.ACTION_HEADSET_PLUG);
        String all = types(am.getDevices(AudioManager.GET_DEVICES_ALL));
        check("a phone's devices", all.equals("1 15i 2"), all);
        Hum hum = new Hum();
        hum.track.addOnRoutingChangedListener((AudioTrack.OnRoutingChangedListener) t -> hear("to " + ((AudioTrack) t).getRoutedDevice().getType()), events);
        await(() -> hum.track.getPlaybackHeadPosition() > 0);
        AudioDeviceInfo now = hum.track.getRoutedDevice();
        check("the speaker", now.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, now.getType());
        expect("nothing yet");
        host("plug Headphones Blue ones");
        expect("headphones", "added 4", "HEADSET_PLUG 1 Blue ones 0", "to 4");
        check("wired", am.isWiredHeadsetOn() && hum.track.getRoutedDevice().getProductName().equals("Blue ones"), hum.track.getRoutedDevice().getProductName());
        host("unplug");
        int at = hum.track.getPlaybackHeadPosition();
        expect("pulled out", "AUDIO_BECOMING_NOISY", "HEADSET_PLUG 0 Blue ones 0", "removed 4", "to 2");
        check("the track goes on", await(() -> hum.track.getPlaybackHeadPosition() > at + RATE / 2), hum.track.getPlaybackHeadPosition() - at);
        host("plug BluetoothA2DPOutput Buds");
        expect("a Bluetooth headset", "added 7 7i 8", "to 8");
        check("music goes to it", am.isBluetoothA2dpOn() && !am.isWiredHeadsetOn(), am.isBluetoothA2dpOn());
        android.media.MediaRouter router = getSystemService(android.media.MediaRouter.class);
        CharSequence route = router.getSelectedRoute(android.media.MediaRouter.ROUTE_TYPE_LIVE_AUDIO).getName();
        check("the route", "Buds".contentEquals(route), route);
        host("unplug");
        expect("switched off", "AUDIO_BECOMING_NOISY", "removed 7 7i 8", "to 2");
        hum.end();
        am.unregisterAudioDeviceCallback(callback);
        unregisterReceiver(receiver);
    }

    private static String type(AudioDeviceInfo d) { return d == null ? "none" : "" + d.getType(); }

    private void communication() throws Exception {
        AudioManager.OnModeChangedListener modes = m -> hear("mode " + m);
        AudioManager.OnCommunicationDeviceChangedListener chosen = d -> hear("talks to " + type(d));
        am.addOnModeChangedListener(events::post, modes);
        am.addOnCommunicationDeviceChangedListener(events::post, chosen);
        listen(AudioManager.ACTION_SPEAKERPHONE_STATE_CHANGED, AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED,
                AudioManager.ACTION_MICROPHONE_MUTE_CHANGED);
        expect("no call");
        am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        expect("a call of the app's", "mode 3");
        check("the earpiece", type(am.getCommunicationDevice()).equals("1") && am.getMode() == 3, type(am.getCommunicationDevice()));
        am.setSpeakerphoneOn(true);
        expect("the speaker", "SPEAKERPHONE_STATE_CHANGED", "talks to 2");
        check("is on", am.isSpeakerphoneOn(), am.isSpeakerphoneOn());
        am.setSpeakerphoneOn(false);
        expect("and off", "SPEAKERPHONE_STATE_CHANGED", "talks to 1");
        am.startBluetoothSco();
        expect("no headset", "SCO_AUDIO_STATE_UPDATED 0");
        host("plug BluetoothHFP Buds");
        am.startBluetoothSco();
        expect("a headset", "SCO_AUDIO_STATE_UPDATED 1", "SCO_AUDIO_STATE_UPDATED 2", "talks to 7");
        check("sco", am.isBluetoothScoOn() && am.isBluetoothScoAvailableOffCall(), am.isBluetoothScoOn());
        am.stopBluetoothSco();
        expect("without it", "SCO_AUDIO_STATE_UPDATED 0", "talks to 1");
        List<String> can = new ArrayList<>();
        AudioDeviceInfo buds = null;
        for (AudioDeviceInfo d : am.getAvailableCommunicationDevices()) {
            can.add(type(d));
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) buds = d;
        }
        Collections.sort(can);
        check("one can talk to", can.toString().equals("[1, 2, 7]"), can);
        check("the new way", am.setCommunicationDevice(buds), type(buds));
        expect("the headset", "talks to 7");
        host("unplug");
        expect("is gone", "talks to 1");
        am.setMicrophoneMute(true);
        expect("muted", "MICROPHONE_MUTE_CHANGED");
        check("mute", am.isMicrophoneMute(), am.isMicrophoneMute());
        am.setMicrophoneMute(false);
        am.setMode(AudioManager.MODE_NORMAL);
        expect("the call is over", "MICROPHONE_MUTE_CHANGED", "mode 0");
        am.removeOnModeChangedListener(modes);
        am.removeOnCommunicationDeviceChangedListener(chosen);
        unregisterReceiver(receiver);
    }

    private void volume() throws Exception {
        final int music = AudioManager.STREAM_MUSIC, ring = AudioManager.STREAM_RING;
        listen("android.media.VOLUME_CHANGED_ACTION", "android.media.STREAM_MUTE_CHANGED_ACTION");
        ContentObserver observer = new ContentObserver(events) {
            @Override
            public void onChange(boolean self, Uri uri) { hear("" + uri.getLastPathSegment()); }
        };
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, observer);
        check("volume", am.getStreamVolume(music) == 11 && am.getStreamMaxVolume(music) == 15 && am.getStreamMinVolume(music) == 0,
                am.getStreamVolume(music));
        am.setStreamVolume(music, 5, 0);
        expect("set", "VOLUME_CHANGED_ACTION 3 11>5", "volume_music_speaker");
        host("volume 0.8");
        expect("the phone's button", "VOLUME_CHANGED_ACTION 3 5>12", "volume_music_speaker");
        am.adjustStreamVolume(music, AudioManager.ADJUST_RAISE, 0);
        expect("louder", "VOLUME_CHANGED_ACTION 3 12>13", "volume_music_speaker");
        am.adjustVolume(AudioManager.ADJUST_LOWER, 0);
        expect("quieter", "VOLUME_CHANGED_ACTION 3 13>12", "volume_music_speaker");
        am.adjustStreamVolume(music, AudioManager.ADJUST_MUTE, 0);
        expect("mute", "STREAM_MUTE_CHANGED_ACTION 3 true", "VOLUME_CHANGED_ACTION 3 12>0", "volume_music_speaker");
        check("is mute", am.isStreamMute(music) && am.getStreamVolume(music) == 0, am.getStreamVolume(music));
        am.adjustStreamVolume(music, AudioManager.ADJUST_UNMUTE, 0);
        expect("not mute", "STREAM_MUTE_CHANGED_ACTION 3 false", "VOLUME_CHANGED_ACTION 3 0>12", "volume_music_speaker");
        am.setStreamVolume(ring, 3, 0);  // (iOS has it for itself)
        expect("the bell", "VOLUME_CHANGED_ACTION 1 5>3", "VOLUME_CHANGED_ACTION 2 5>3", "VOLUME_CHANGED_ACTION 5 5>3", "volume_ring_speaker");
        check("music as before", am.getStreamVolume(music) == 12 && am.getStreamVolume(ring) == 3, am.getStreamVolume(music));
        am.setStreamVolume(music, 11, 0);
        expect("back", "VOLUME_CHANGED_ACTION 3 12>11", "volume_music_speaker");
        check("ringer", am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL, am.getRingerMode());
        getContentResolver().unregisterContentObserver(observer);
        unregisterReceiver(receiver);
    }

    private void speed() throws Exception {
        Hum hum = new Hum();
        await(() -> hum.track.getPlaybackHeadPosition() > 0);
        hum.track.setPlaybackParams(new PlaybackParams().setSpeed(1.5f));
        Thread.sleep(400);
        int pace = hum.pace();
        check("half as fast again", near(pace, RATE * 3 / 2) && hum.track.getPlaybackParams().getSpeed() == 1.5f, pace);
        hum.track.setPlaybackParams(new PlaybackParams().setSpeed(1).setPitch(1));
        hum.track.setPlaybackRate(RATE / 2);
        Thread.sleep(400);
        pace = hum.pace();
        check("an octave lower", near(pace, RATE / 2) && hum.track.getPlaybackRate() == RATE / 2, pace);
        hum.track.setPlaybackRate(RATE);
        hum.track.pause();
        Thread.sleep(100);
        int at = hum.track.getPlaybackHeadPosition();
        Thread.sleep(200);
        check("paused", hum.track.getPlaybackHeadPosition() == at, hum.track.getPlaybackHeadPosition() - at);
        hum.track.play();
        pace = hum.pace();
        check("goes on", near(pace, RATE), pace);
        for (int i = 0; i < 40; i++, Thread.sleep(i)) {  // (none of its buffers may get lost)
            hum.track.pause();
            Thread.sleep(i / 2);
            hum.track.play();
        }
        pace = hum.pace();
        check("again and again", near(pace, RATE), pace);
        hum.end();
    }

    private static boolean is(float seen, double wanted) { return Math.abs(seen - wanted) < 0.12; }

    /** Curves of the volume, of 400 ms each. */
    private void shape(String name, VolumeAutomation player, Runnable pause, Runnable start) throws Exception {
        VolumeShaper s = player.createVolumeShaper(new VolumeShaper.Configuration.Builder().setDuration(400)
                .setCurve(new float[] {0, 1}, new float[] {0, 1})
                .setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_LINEAR).build());
        float before = s.getVolume();
        s.apply(VolumeShaper.Operation.PLAY);
        Thread.sleep(200);
        float half = s.getVolume();
        pause.run();
        Thread.sleep(200);
        float paused = s.getVolume();
        start.run();
        Thread.sleep(400);
        float end = s.getVolume();
        check(name + " fades in", before == 0 && is(half, 0.5) && is(paused, half) && end == 1, before + " " + half + " " + paused + " " + end);
        s.apply(VolumeShaper.Operation.REVERSE);
        Thread.sleep(200);
        half = s.getVolume();
        // (Another curve takes over from where this one is.)
        s.replace(new VolumeShaper.Configuration.Builder().setDuration(200).setCurve(new float[] {0, 0.5f, 1}, new float[] {1, 0.5f, 0.25f})
                .setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_CUBIC).build(), VolumeShaper.Operation.PLAY, true);
        float joined = s.getVolume();
        Thread.sleep(300);
        end = s.getVolume();
        check(name + " fades out", is(half, 0.5) && is(joined, half) && end == 0.25f, half + " " + joined + " " + end);
        s.close();
        try {
            s.getVolume();
            check(name + " closed", false, "still there");
        } catch (IllegalStateException e) {
            check(name + " closed", true, e.getMessage());
        }
    }

    private void shapers() throws Exception {
        Hum hum = new Hum();
        shape("a track", hum.track, hum.track::pause, hum.track::play);
        hum.end();
        MediaPlayer mp = MediaPlayer.create(this, R.raw.tone_opus);
        mp.setLooping(true);
        mp.setVolume(0, 0);
        mp.start();
        shape("a player", mp, mp::pause, mp::start);
        mp.release();
        VolumeShaper.Configuration curve = VolumeShaper.Configuration.SCURVE_RAMP;
        check("a ready curve", curve.getTimes().length == 16 && curve.getInterpolatorType() == VolumeShaper.Configuration.INTERPOLATOR_TYPE_CUBIC,
                curve.getTimes().length);
    }

    private void lists() throws Exception {
        AudioManager.AudioPlaybackCallback callback = new AudioManager.AudioPlaybackCallback() {
            @Override
            public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> all) {
                String s = "plays";
                for (AudioPlaybackConfiguration c : all) s += " " + c.getAudioAttributes().getUsage();
                hear(s);
            }
        };
        am.registerAudioPlaybackCallback(callback, events);
        expect("nobody plays");
        Hum hum = new Hum();
        expect("a game", "plays 14");
        check("one player", am.getActivePlaybackConfigurations().size() == 1, am.getActivePlaybackConfigurations().size());
        hum.track.pause();
        expect("pauses", "plays");
        hum.track.play();
        expect("goes on", "plays 14");
        hum.end();
        expect("ends", "plays");
        am.unregisterAudioPlaybackCallback(callback);
    }

    private void microphone() throws Exception {
        AudioManager.AudioRecordingCallback callback = new AudioManager.AudioRecordingCallback() {
            @Override
            public void onRecordingConfigChanged(List<AudioRecordingConfiguration> all) {
                String s = "records";
                for (AudioRecordingConfiguration c : all) s += " " + c.getClientAudioSource() + " " + c.getClientFormat().getSampleRate();
                hear(s);
            }
        };
        am.registerAudioRecordingCallback(callback, events);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, 16000);
        r.startRecording();
        expect("starts", "records 6 16000");
        check("its microphone", r.getRoutedDevice().getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC, r.getRoutedDevice().getType());
        int loud = loudest(r);
        check("a tone", loud > 15000, loud);
        am.setMicrophoneMute(true);
        loud = loudest(r);
        check("muted", loud == 0, loud);
        am.setMicrophoneMute(false);
        loud = loudest(r);
        check("not muted", loud > 15000, loud);
        host("call");
        loud = loudest(r);
        check("a call has the microphone", loud == 0, loud);
        host("over");
        loud = loudest(r);
        check("after it", loud > 15000, loud);
        r.stop();
        r.release();
        expect("stops", "records");
        am.unregisterAudioRecordingCallback(callback);
    }

    /** ... of the next fifth of a second. */
    private static int loudest(AudioRecord r) {
        short[] pcm = new short[3200];
        while (r.read(pcm, 0, pcm.length, AudioRecord.READ_NON_BLOCKING) == pcm.length) { }
        r.read(pcm, 0, 1600);
        r.read(pcm, 0, pcm.length);
        int most = 0;
        for (short s : pcm) most = Math.max(most, Math.abs(s));
        return most;
    }

    private void keys() throws Exception {
        MediaSession s = new MediaSession(this, "keys");
        s.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() { hear("play"); }

            @Override
            public void onPause() { hear("pause"); }

            @Override
            public void onSkipToNext() { hear("next"); }
        }, events);
        s.setPlaybackState(new PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT).setState(PlaybackState.STATE_PLAYING, 0, 1).build());
        s.setActive(true);
        for (int code : new int[] {KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT}) {
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        }
        expect("media keys", "next", "pause");
        s.release();
    }
}
