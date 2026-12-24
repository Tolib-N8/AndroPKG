package dev.andropkg.test.recorder;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.hardware.Camera;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.CamcorderProfile;
import android.media.MediaRecorder;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Recording: the microphone (AudioRecord), encoders and MediaMuxer (Encoding.java) and
 * MediaRecorder with sound, a Surface and the old Camera. Every file is read back (Check.java).
 * The test microphone gives a 1 kHz tone at half of the full scale; the test camera's picture has
 * red, green, blue and white quarters, clockwise from the sensor's top left.
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    static final String TAG = "RecorderTest";

    static void log(String s) { Log.i(TAG, "[rec] " + s); }

    interface Step { void run() throws Exception; }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        PackageManager pm = getPackageManager();
        log("features mic=" + pm.hasSystemFeature(PackageManager.FEATURE_MICROPHONE) + " touch="
                + pm.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) + " tv="
                + pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) + " listed="
                + (pm.getSystemAvailableFeatures().length > 10));
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, 44100, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, 8192);
            log("without permission: state=" + r.getState());
            r.release();
            try {
                new MediaRecorder().setAudioSource(MediaRecorder.AudioSource.MIC);
                log("WRONG: a source without the permission");
            } catch (RuntimeException e) {
                log("without permission: " + e.getMessage());
            }
        }
        requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}, 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        log("permissions " + Arrays.toString(results));
        new Thread(this::all, "recorder-test").start();
    }

    private void step(String name, Step s) {
        try {
            s.run();
        } catch (Throwable t) {
            log("WRONG: " + name + ": " + t);
            Log.w(TAG, name, t);
        }
    }

    private void all() {
        File dir = getFilesDir();
        step("audiorecord", () -> audioRecord(44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
        step("audiorecord float", () -> audioRecord(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT));
        step("audiorecord events", this::audioRecordEvents);
        Encoding e = new Encoding(dir);
        step("list", e::list);
        step("avc", e::buffers);
        step("hevc", e::canvasAsync);
        step("gl", e::gl);
        step("opus", e::opus);
        step("remux", e::remux);
        step("voice", () -> voice(new File(dir, "voice.m4a"), MediaRecorder.OutputFormat.MPEG_4, MediaRecorder.AudioEncoder.AAC));
        step("amr", () -> voice(new File(dir, "voice.3gp"), MediaRecorder.OutputFormat.THREE_GPP, MediaRecorder.AudioEncoder.AMR_NB));
        step("adts", () -> voice(new File(dir, "voice.aac"), MediaRecorder.OutputFormat.AAC_ADTS, MediaRecorder.AudioEncoder.AAC));
        step("ogg", () -> voice(new File(dir, "voice.ogg"), MediaRecorder.OutputFormat.OGG, MediaRecorder.AudioEncoder.OPUS));
        step("nothing", () -> nothing(new File(dir, "nothing.mp4")));
        step("limit", () -> limit(new File(dir, "limit.m4a")));
        step("screen", () -> screen(new File(dir, "screen.mp4")));
        step("camera", () -> camera(new File(dir, "camera.mp4")));
        log("done");
        runOnUiThread(this::finish);
    }

    // ---- AudioRecord

    private void audioRecord(int rate, int mask, int encoding) {
        int min = AudioRecord.getMinBufferSize(rate, mask, encoding);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, mask, encoding, min * 4);
        int channels = r.getChannelCount();
        r.startRecording();
        float[] pcm = new float[rate * channels / 2];
        long t0 = System.nanoTime();
        int got = 0;
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            while (got < pcm.length) {
                int n = r.read(pcm, got, Math.min(960, pcm.length - got), AudioRecord.READ_BLOCKING);
                if (n <= 0) break;
                got += n;
            }
        } else {
            ByteBuffer direct = ByteBuffer.allocateDirect(2048).order(ByteOrder.nativeOrder());
            while (got < pcm.length) {
                int n = r.read(direct, 2048);
                if (n <= 0) break;
                for (int i = 0; i < n / 2 && got < pcm.length; i++) pcm[got++] = direct.getShort(i * 2) / 32768f;
            }
        }
        long ms = (System.nanoTime() - t0) / 1000000;
        AudioTimestamp ts = new AudioTimestamp();
        int st = r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC);
        boolean now = Math.abs(System.nanoTime() - ts.nanoTime) < 300000000L && ts.framePosition >= got / channels;
        r.stop();
        log("audiorecord " + rate + "x" + channels + " state=" + r.getState() + " realtime=" + (ms > 400 && ms < 900) + " "
                + Check.tone(pcm, got, rate, channels) + " timestamp=" + (st == 0 && now));
        r.release();
    }

    private void audioRecordEvents() throws Exception {
        HandlerThread t = new HandlerThread("events");
        t.start();
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, 32000);
        AtomicInteger periods = new AtomicInteger(), markers = new AtomicInteger();
        r.setRecordPositionUpdateListener(new AudioRecord.OnRecordPositionUpdateListener() {
            @Override public void onMarkerReached(AudioRecord x) { markers.incrementAndGet(); }
            @Override public void onPeriodicNotification(AudioRecord x) { periods.incrementAndGet(); }
        }, new Handler(t.getLooper()));
        r.setNotificationMarkerPosition(1600);
        r.setPositionNotificationPeriod(1600);
        r.startRecording();
        Thread.sleep(550);
        short[] now = new short[16000];
        int n = r.read(now, 0, now.length, AudioRecord.READ_NON_BLOCKING);
        r.stop();
        r.release();
        t.quitSafely();
        log("audiorecord events marker=" + markers + " periods=" + (periods.get() >= 3 && periods.get() <= 6)
                + " without waiting=" + (n > 6000 && n < 12000));
    }

    // ---- MediaRecorder

    private void voice(File f, int format, int encoder) throws Exception {
        MediaRecorder r = new MediaRecorder(this);
        r.setAudioSource(MediaRecorder.AudioSource.MIC);
        r.setOutputFormat(format);
        r.setAudioEncoder(encoder);
        if (encoder == MediaRecorder.AudioEncoder.AAC) {
            r.setAudioSamplingRate(44100);
            r.setAudioChannels(1);
            r.setAudioEncodingBitRate(96000);
        }
        r.setOutputFile(f.getPath());
        r.prepare();
        r.start();
        r.getMaxAmplitude();
        Thread.sleep(700);
        int amplitude = r.getMaxAmplitude();
        r.pause();
        Thread.sleep(500);
        r.resume();
        Thread.sleep(500);
        r.stop();
        r.release();
        log("voice " + f.getName() + " amplitude=" + (amplitude > 15000 && amplitude < 17500) + " " + Check.sound(f)
                + " seconds=" + Check.near(Check.durationMs(f), 1200, 250));
    }

    private void nothing(File f) throws Exception {
        MediaRecorder r = new MediaRecorder(this);
        try {
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            log("WRONG: a format without a source");
        } catch (IllegalStateException e) { /* right */ }
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        r.setVideoSize(320, 240);
        r.setOutputFile(f);
        try {
            r.start();
            log("WRONG: start before prepare");
        } catch (IllegalStateException e) { /* right */ }
        r.prepare();
        r.start();
        try {
            r.stop();
            log("WRONG: a file of nothing");
        } catch (IllegalStateException e) {
            log("WRONG: " + e);
        } catch (RuntimeException e) {
            log("nothing recorded: " + e.getMessage());
        }
        r.release();
    }

    private void limit(File f) throws Exception {
        CountDownLatch reached = new CountDownLatch(1);
        MediaRecorder r = new MediaRecorder(this);
        runOnUiThread(() -> r.setOnInfoListener((x, what, extra) -> {
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) reached.countDown();
        }));
        r.setAudioSource(MediaRecorder.AudioSource.MIC);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setAudioEncoder(MediaRecorder.AudioEncoder.HE_AAC);
        r.setMaxDuration(600);
        r.setOutputFile(f.getPath());
        r.prepare();
        r.start();
        boolean told = reached.await(3, TimeUnit.SECONDS);
        r.stop();
        r.release();
        log("limit told=" + told + " seconds=" + Check.near(Check.durationMs(f), 600, 80));
    }

    /** Frames drawn on the recorder's surface, as screen recorders do. */
    private void screen(File f) throws Exception {
        MediaRecorder r = new MediaRecorder(this);
        r.setAudioSource(MediaRecorder.AudioSource.MIC);
        r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        r.setVideoSize(640, 360);
        r.setVideoFrameRate(30);
        r.setVideoEncodingBitRate(2000000);
        r.setLocation(41.3111f, -69.2797f);
        r.setOutputFile(f.getPath());
        r.prepare();
        r.start();
        android.view.Surface s = r.getSurface();
        for (int i = 0; i < 30; i++) {
            android.graphics.Canvas c = s.lockCanvas(null);
            c.drawColor(i < 15 ? 0xff00ff00 : 0xffff0000);
            s.unlockCanvasAndPost(c);
            Thread.sleep(33);
        }
        r.stop();
        r.release();
        log("screen " + Check.video(f) + " " + Check.sound(f) + " start=" + Check.pixel(f, 200, .5f, .5f) + " end="
                + Check.pixel(f, 900, .5f, .5f) + " seconds=" + Check.near(Check.durationMs(f), 1100, 300));
    }

    private void camera(File f) throws Exception {
        CamcorderProfile p = CamcorderProfile.get(0, CamcorderProfile.QUALITY_480P);
        log("profile " + p.videoFrameWidth + "x" + p.videoFrameHeight + " fps=" + p.videoFrameRate + " codec="
                + p.videoCodec + "," + p.audioCodec + " format=" + p.fileFormat);
        Camera cam = Camera.open(0);
        cam.setPreviewTexture(new android.graphics.SurfaceTexture(0));
        cam.startPreview();
        cam.unlock();
        MediaRecorder r = new MediaRecorder(this);
        r.setCamera(cam);
        r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        r.setVideoSource(MediaRecorder.VideoSource.CAMERA);
        r.setProfile(p);
        r.setOrientationHint(90);
        r.setOutputFile(f.getPath());
        r.prepare();
        r.start();
        Thread.sleep(1200);
        r.stop();
        r.release();
        cam.reconnect();
        cam.stopPreview();
        cam.release();
        // (Turned by the hint: the sensor's bottom left, white, is at the picture's top left.)
        log("camera " + Check.video(f) + " " + Check.sound(f) + " quarters=" + Check.pixel(f, 600, .25f, .25f) + ","
                + Check.pixel(f, 600, .75f, .25f) + "," + Check.pixel(f, 600, .75f, .75f) + "," + Check.pixel(f, 600, .25f, .75f)
                + " seconds=" + Check.near(Check.durationMs(f), 1200, 300));
    }
}
