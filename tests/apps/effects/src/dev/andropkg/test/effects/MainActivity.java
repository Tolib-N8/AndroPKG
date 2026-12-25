package dev.andropkg.test.effects;

import android.app.Activity;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.media.SoundPool;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.BassBoost;
import android.media.audiofx.DynamicsProcessing;
import android.media.audiofx.EnvironmentalReverb;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.audiofx.NoiseSuppressor;
import android.media.audiofx.PresetReverb;
import android.media.audiofx.Virtualizer;
import android.media.audiofx.Visualizer;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The effects of android.media.audiofx: two tones go through them, and a Visualizer of the output mix
 * measures what comes out. All players are at volume 0, which comes after the effects.
 */
public class MainActivity extends Activity {
    private static final String TAG = "EffectsTest";
    private static final int RATE = 48000, N = 1024;
    private static final int LOW = 2, HIGH = 107;  // the tones, in bins of the spectrum: 94 Hz, 5 kHz
    private static final float LEVEL = 0.05f;

    private Visualizer mix;
    private volatile TextView view;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new TextView(this);
        view.setText("Effects");
        setContentView(view);
        new Thread(() -> {
            try {
                all();
            } catch (Throwable t) {
                Log.e(TAG, "[fx] WRONG: " + t, t);
            }
            Log.i(TAG, "[fx] done");
            runOnUiThread(this::finish);
        }, "effects").start();
    }

    private static void check(String name, boolean ok, String seen) {
        Log.i(TAG, "[fx] " + (ok ? "" : "WRONG ") + name + ": " + seen);
    }

    private static AudioTrack tones(int session) {
        int frames = N * 16;
        float[] pcm = new float[frames * 2];
        for (int i = 0; i < frames; i++) {
            double v = Math.sin(2 * Math.PI * LOW * i / N) + Math.sin(2 * Math.PI * HIGH * i / N);
            pcm[2 * i] = pcm[2 * i + 1] = (float) (v * LEVEL);
        }
        AudioTrack t = track(session, frames, AudioTrack.MODE_STATIC);
        t.write(pcm, 0, pcm.length, AudioTrack.WRITE_BLOCKING);
        t.setLoopPoints(0, frames, -1);
        return t;
    }

    private static AudioTrack track(int session, int frames, int mode) {
        AudioTrack.Builder b = new AudioTrack.Builder()
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(frames * 8).setTransferMode(mode);
        if (session != 0) b.setSessionId(session);
        AudioTrack t = b.build();
        t.setVolume(0);
        return t;
    }

    /** The two tones as they come out, 1 being as they went in. */
    private float[] heard() throws InterruptedException {
        Thread.sleep(500);
        byte[] fft = new byte[N];
        float[] sum = new float[2];
        for (int round = 0; round < 4; round++) {
            mix.getFft(fft);
            sum[0] += Math.hypot(fft[2 * LOW], fft[2 * LOW + 1]) / 4 / (LEVEL * 512);
            sum[1] += Math.hypot(fft[2 * HIGH], fft[2 * HIGH + 1]) / 4 / (LEVEL * 512);
            Thread.sleep(30);
        }
        return sum;
    }

    private static boolean near(float[] v, double low, double high) {
        return Math.abs(v[0] - low) < 0.15 && Math.abs(v[1] - high) < 0.15;
    }

    private static String text(float[] v) {
        return String.format("%.2f %.2f", v[0], v[1]);
    }

    private void all() throws Exception {
        AudioEffect.Descriptor[] list = AudioEffect.queryEffects();
        StringBuilder names = new StringBuilder();
        for (AudioEffect.Descriptor d : list) names.append(d.name).append(" (").append(d.connectMode).append("), ");
        check("list", list.length == 13, list.length + ": " + names);
        check("voice", true, "aec=" + AcousticEchoCanceler.isAvailable() + " ns=" + NoiseSuppressor.isAvailable()
                + " agc=" + AutomaticGainControl.isAvailable());
        AudioManager audio = getSystemService(AudioManager.class);
        int a = audio.generateAudioSessionId(), b = audio.generateAudioSessionId();
        AudioTrack t = tones(0);
        MediaPlayer player = new MediaPlayer();
        int c = t.getAudioSessionId(), d = player.getAudioSessionId();
        player.release();
        check("sessions", a > 0 && b > a && c > b && d > c, "each its own");

        mix = new Visualizer(0);
        int[] range = Visualizer.getCaptureSizeRange();
        mix.setCaptureSize(range[1]);
        mix.setScalingMode(Visualizer.SCALING_MODE_AS_PLAYED);
        mix.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
        mix.setEnabled(true);
        byte[] wave = new byte[N];
        mix.getWaveForm(wave);
        boolean silent = true;
        for (byte v : wave) silent &= v == (byte) 128;
        check("silence", silent, "sizes " + Arrays.toString(range) + ", " + mix.getSamplingRate() + " mHz, " + peakRms());
        t.play();
        float[] dry = heard();
        check("dry", near(dry, 1, 1), text(dry) + ", " + peakRms());

        inserts(t);
        control(t);
        t.stop();
        t.release();
        reverbs();
        players();
        mix.setEnabled(false);
        mix.release();
    }

    private String peakRms() {
        Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();
        int r = mix.getMeasurementPeakRms(m);
        return r + ": peak " + m.mPeak + " rms " + m.mRms;
    }

    private int rms() {
        Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();
        mix.getMeasurementPeakRms(m);
        return m.mRms;
    }

    private void inserts(AudioTrack t) throws Exception {
        int session = t.getAudioSessionId();
        Equalizer eq = new Equalizer(0, session);
        StringBuilder s = new StringBuilder();
        for (short i = 0; i < eq.getNumberOfBands(); i++) {
            s.append(eq.getCenterFreq(i) / 1000).append(" Hz ").append(eq.getBandLevel(i)).append(", ");
        }
        s.append(Arrays.toString(eq.getBandLevelRange())).append(", band of 5 kHz ").append(eq.getBand(5000000)).append(", presets");
        for (short i = 0; i < eq.getNumberOfPresets(); i++) s.append(' ').append(eq.getPresetName(i));
        check("equalizer", eq.getNumberOfBands() == 5 && eq.getNumberOfPresets() == 10 && eq.getCurrentPreset() == -1, s.toString());
        for (short i = 0; i < 5; i++) eq.setBandLevel(i, (short) 0);
        eq.setBandLevel((short) 3, (short) -1500);
        float[] v = heard();
        check("equalizer off", near(v, 1, 1), text(v));
        eq.setEnabled(true);
        v = heard();
        check("equalizer on", Math.abs(v[0] - 1) < 0.15 && v[1] < 0.5 && v[1] > 0.1, text(v));
        eq.usePreset((short) 5);
        Equalizer.Settings p = eq.getProperties();
        check("preset", p.curPreset == 5 && p.bandLevels[2] == 900, p.toString());
        eq.release();
        v = heard();
        check("equalizer released", near(v, 1, 1), text(v));

        BassBoost bass = new BassBoost(0, session);
        bass.setStrength((short) 1000);
        bass.setEnabled(true);
        v = heard();
        check("bass boost", v[0] > 1.8 && Math.abs(v[1] - 1) < 0.15 && bass.getStrengthSupported(),
                text(v) + ", strength " + bass.getRoundedStrength());
        bass.release();

        LoudnessEnhancer loud = new LoudnessEnhancer(session);
        loud.setTargetGain(600);
        loud.setEnabled(true);
        v = heard();
        check("loudness", near(v, 2, 2), text(v) + ", " + loud.getTargetGain() + " mB");
        loud.setTargetGain(4000);  // (what does not fit is held back, not cut off)
        heard();
        Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();
        mix.getMeasurementPeakRms(m);
        check("limited", m.mPeak > -100 && m.mPeak <= 0, "peak " + m.mPeak);
        loud.release();

        Virtualizer wide = new Virtualizer(0, session);
        wide.setStrength((short) 1000);
        wide.setEnabled(true);
        v = heard();
        int[] angles = new int[6];
        boolean can = wide.canVirtualize(AudioFormat.CHANNEL_OUT_STEREO, Virtualizer.VIRTUALIZATION_MODE_BINAURAL);
        boolean got = wide.getSpeakerAngles(AudioFormat.CHANNEL_OUT_STEREO, Virtualizer.VIRTUALIZATION_MODE_BINAURAL, angles);
        check("virtualizer", v[0] > 0.5 && v[0] < 1 && can && got, text(v) + ", angles " + Arrays.toString(angles)
                + ", mode " + wide.getVirtualizationMode());
        wide.release();

        DynamicsProcessing dp = new DynamicsProcessing(0, session, new DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, 2, true, 1, true, 1, true)
                .setInputGainAllChannelsTo(6).build());
        DynamicsProcessing.EqBand high = new DynamicsProcessing.EqBand(true, 20000, -12);
        dp.setPreEqBandAllChannelsTo(0, new DynamicsProcessing.EqBand(true, 1000, 0));
        dp.setPreEqBandAllChannelsTo(1, high);
        dp.setEnabled(true);
        v = heard();
        check("dynamics", near(v, 2, 0.5) && dp.getInputGainByChannelIndex(1) == 6 && dp.getChannelCount() == 2
                && dp.getPreEqBandByChannelIndex(1, 1).getGain() == -12, text(v) + ", " + dp.getConfig().getPreferredFrameDuration() + " ms");
        dp.release();
        v = heard();
        check("dry again", near(v, 1, 1), text(v));
    }

    /** Two apps, or two parts of one: who may set the effect, and who hears of it. */
    private void control(AudioTrack t) throws Exception {
        int session = t.getAudioSessionId();
        StringBuffer said = new StringBuffer();
        Equalizer first = new Equalizer(0, session);
        first.setControlStatusListener((e, granted) -> said.append(granted ? "granted " : "lost "));
        first.setEnableStatusListener((e, on) -> said.append(on ? "on " : "off "));
        first.setParameterListener((e, status, param1, param2, value) -> said.append(param1 + "/" + param2 + "=" + value + " "));
        Equalizer second = new Equalizer(1, session);
        boolean lost = !first.hasControl() && second.hasControl();
        String refused = "";
        try {
            first.setBandLevel((short) 0, (short) 100);
        } catch (RuntimeException e) {
            refused = e.getClass().getSimpleName();
        }
        second.setBandLevel((short) 1, (short) -700);
        second.setEnabled(true);
        boolean seen = first.getEnabled() && first.getBandLevel((short) 1) == -700 && first.getId() == second.getId();
        second.release();
        Thread.sleep(300);
        check("control", lost && seen && first.hasControl() && said.toString().equals("lost 2/1=-700 on granted "),
                said + "refused: " + refused);
        first.release();
        Equalizer low = new Equalizer(1, session), late = new Equalizer(0, session);
        check("lower priority", !late.hasControl() && late.setEnabled(true) == AudioEffect.ERROR_INVALID_OPERATION, "no control");
        late.release();
        low.release();
    }

    /** A beep, then silence: with a reverb, there is something after the beep. */
    private int after(AudioTrack t) throws Exception {
        float[] pcm = new float[RATE / 2 * 2];
        for (int i = 0; i < pcm.length / 2; i++) pcm[2 * i] = pcm[2 * i + 1] = (float) (0.3 * Math.sin(2 * Math.PI * 440 * i / RATE));
        t.play();
        t.write(pcm, 0, pcm.length, AudioTrack.WRITE_BLOCKING);
        t.write(new float[RATE * 3 / 2 * 2], 0, RATE * 3, AudioTrack.WRITE_BLOCKING);
        Thread.sleep(200);
        return rms();
    }

    private void reverbs() throws Exception {
        AudioTrack t = track(0, RATE / 10, AudioTrack.MODE_STREAM);
        int none = after(t);
        PresetReverb hall = new PresetReverb(0, 0);  // (auxiliary: gets what is sent to it)
        hall.setPreset(PresetReverb.PRESET_LARGEHALL);
        hall.setEnabled(true);
        int unsent = after(t);
        int attached = t.attachAuxEffect(hall.getId()), level = t.setAuxEffectSendLevel(1);
        int sent = after(t);
        check("auxiliary reverb", none == -9600 && unsent == none && sent > -9000 && attached == 0 && level == 0
                && t.attachAuxEffect(123456) == AudioTrack.ERROR_BAD_VALUE, none + " " + unsent + " " + sent + ", " + hall.getPreset());
        t.attachAuxEffect(0);
        hall.release();
        EnvironmentalReverb room = new EnvironmentalReverb(0, t.getAudioSessionId());
        EnvironmentalReverb.Settings s = room.getProperties();
        s.roomLevel = -1000;
        s.decayTime = 2500;
        s.decayHFRatio = 1000;
        s.reverbLevel = 0;
        room.setProperties(s);
        room.setEnabled(true);
        int insert = after(t);
        check("insert reverb", insert > -7000 && room.getDecayTime() == 2500 && room.getRoomLevel() == -1000,
                insert + ", " + room.getProperties());
        room.release();
        t.release();
    }

    /** (AVPlayer starts a film over with a gap.) */
    private int loudest() throws InterruptedException {
        int most = -9600;
        for (int i = 0; i < 10; i++, Thread.sleep(50)) most = Math.max(most, rms());
        return most;
    }

    /** How fast the player gets on. */
    private static double speed(MediaPlayer mp) throws InterruptedException {
        long start = System.nanoTime();
        int duration = mp.getDuration(), last = mp.getCurrentPosition(), sum = 0;
        while (System.nanoTime() - start < 1000000000L) {
            Thread.sleep(40);
            int now = mp.getCurrentPosition();
            sum += now >= last ? now - last : now + duration - last;
            last = now;
        }
        return sum * 1e6 / (System.nanoTime() - start);
    }

    /** The same sound in what may be a movie, by its first bytes: another player's. */
    private MediaPlayer movie() throws Exception {
        java.io.File f = new java.io.File(getCacheDir(), "movie.mp4");
        try (java.io.InputStream in = getResources().openRawResource(R.raw.tone_aac);
             java.io.FileOutputStream out = new java.io.FileOutputStream(f)) {
            byte[] some = new byte[8192];
            for (int n, at = 0; (n = in.read(some)) > 0; at += n) {
                if (at == 0) System.arraycopy("mp42".getBytes(), 0, some, 8, 4);
                out.write(some, 0, n);
            }
        }
        MediaPlayer mp = new MediaPlayer();
        mp.setDataSource(f.getPath());
        mp.prepare();
        return mp;
    }

    private void players() throws Exception {
        for (String name : new String[] {"tone_aac", "tone_opus", "movie"}) {
            MediaPlayer mp = name.equals("movie") ? movie()
                    : MediaPlayer.create(this, getResources().getIdentifier(name, "raw", getPackageName()));
            mp.setLooping(true);
            mp.setVolume(0, 0);
            AtomicInteger waves = new AtomicInteger(), loud = new AtomicInteger(), ffts = new AtomicInteger();
            CountDownLatch some = new CountDownLatch(5);
            Visualizer own = new Visualizer(mp.getAudioSessionId());
            own.setCaptureSize(256);
            own.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                @Override
                public void onWaveFormDataCapture(Visualizer v, byte[] data, int rate) {
                    waves.incrementAndGet();
                    for (byte b : data) {
                        if (Math.abs((b & 0xff) - 128) < 100) continue;
                        loud.incrementAndGet();
                        some.countDown();
                        break;
                    }
                }

                @Override
                public void onFftDataCapture(Visualizer v, byte[] data, int rate) {
                    if (data.length == 256) ffts.incrementAndGet();
                }
            }, Visualizer.getMaxCaptureRate() / 2, true, true);
            own.setEnabled(true);
            mp.start();
            boolean came = some.await(5, TimeUnit.SECONDS);
            Thread.sleep(600);
            int before = loudest();
            Equalizer eq = new Equalizer(0, mp.getAudioSessionId());  // (made while it plays)
            for (short i = 0; i < 5; i++) eq.setBandLevel(i, (short) -1500);
            eq.setEnabled(true);
            Thread.sleep(1500);
            int quieter = loudest();
            check(name, came && ffts.get() > 0 && before > -4000 && quieter < before - 600 && quieter > -9000, "waves " + (waves.get() > 4)
                    + " ffts " + (ffts.get() > 4) + ", rms " + before + " then " + quieter);
            if (name.equals("movie")) {
                own.release();
                eq.release();
                mp.release();
                continue;
            }
            int least = 0, most = -9600;  // (a gap where it starts over would be heard)
            for (int i = 0; i < 20; i++, Thread.sleep(50)) {
                int now = rms();
                least = Math.min(least, now);
                most = Math.max(most, now);
            }
            double normal = speed(mp);
            mp.setPlaybackParams(new PlaybackParams().setSpeed(1.5f).setPitch(1.2f));
            Thread.sleep(300);
            double faster = speed(mp);
            boolean went = mp.isPlaying();
            mp.setPlaybackParams(new PlaybackParams().setSpeed(0));
            boolean paused = !mp.isPlaying() && mp.getPlaybackParams().getSpeed() == 1.5f;
            mp.setPlaybackParams(new PlaybackParams().setSpeed(1));
            check(name + " loops", most - least < 150 && Math.abs(normal - 1) < 0.1 && Math.abs(faster - 1.5) < 0.15 && went && paused
                    && mp.isPlaying(), String.format("without a gap (%d mB), at %.2f, then %.2f", most - least, normal, faster));
            own.setEnabled(false);
            own.release();
            eq.release();
            mp.release();
        }
        int silence = 0;  // (AVPlayer's tap was up to a second ahead)
        for (int i = 0; i < 20 && silence != -9600; i++, Thread.sleep(100)) silence = rms();
        SoundPool pool = new SoundPool.Builder().setMaxStreams(2).build();
        CountDownLatch loaded = new CountDownLatch(1);
        pool.setOnLoadCompleteListener((p, id, status) -> loaded.countDown());
        int id = pool.load(this, R.raw.tone_opus, 1);
        loaded.await(5, TimeUnit.SECONDS);
        pool.play(id, 0.01f, 0.01f, 1, 3, 1);
        Thread.sleep(700);
        int heard = rms();
        check("sound pool", silence == -9600 && heard > -9000 && heard < -3000, silence + " then " + heard);
        pool.release();
    }
}
