package dev.andropkg.test.codecs;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.SoundPool;
import android.media.audiofx.Visualizer;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * MediaCodec's decoders, but for those the "media" and "video" apps have. The clips are ffmpeg's and afconvert's: tones
 * (440 and 880 Hz; with six channels 300, 500, 700, 60, 1100 and 1300 Hz, in the order of Android's channel masks), and
 * a film of four colors with a white square that moves 8 pixels a frame.
 */
@SuppressWarnings("deprecation")
public class MainActivity extends Activity {
    private static final String TAG = "CodecsTest";

    private interface Step { String run() throws Exception; }

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = "FAILED " + t;
        }
        Log.i(TAG, "[codecs] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        new Thread(this::run, "test").start();
    }

    // ---- what goes in

    private byte[] raw(String name) throws Exception {
        try (InputStream in = getResources().openRawResource(id(name))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    private int id(String name) { return getResources().getIdentifier(name, "raw", getPackageName()); }

    /** Pieces of a file, each `unit` bytes. */
    private static List<byte[]> pieces(byte[] all, int unit) {
        List<byte[]> l = new ArrayList<>();
        for (int at = 0; at + unit <= all.length; at += unit) l.add(Arrays.copyOfRange(all, at, at + unit));
        return l;
    }

    /** The frames of a FLAC file: they begin with a sync code, and a checksum ends their header. */
    private static List<byte[]> flacFrames(byte[] f, int from) {
        List<Integer> starts = new ArrayList<>();
        for (int i = from; i + 16 < f.length; i++) {
            if ((f[i] & 0xff) != 0xff || (f[i + 1] & 0xfe) != 0xf8) continue;
            int number = f[i + 4] & 0xff, end = i + 5;
            if (number >= 0xc0) end += Integer.numberOfLeadingZeros(~(number << 24)) - 1;
            int block = f[i + 2] >> 4 & 15, rate = f[i + 2] & 15;
            end += (block == 6 ? 1 : block == 7 ? 2 : 0) + (rate == 12 ? 1 : rate == 13 || rate == 14 ? 2 : 0);
            int crc = 0;
            for (int k = i; k < end; k++) {
                crc ^= f[k] & 0xff;
                for (int b = 0; b < 8; b++) crc = (crc << 1 ^ ((crc & 0x80) != 0 ? 7 : 0)) & 0xff;
            }
            if (crc == (f[end] & 0xff)) starts.add(i);
        }
        List<byte[]> l = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            l.add(Arrays.copyOfRange(f, starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : f.length));
        }
        return l;
    }

    // ---- MediaCodec

    private static class Sound {
        byte[] pcm;
        int rate, channels, encoding, buffers;

        float at(int frame, int channel) {
            ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
            int i = frame * channels + channel;
            return encoding == AudioFormat.ENCODING_PCM_FLOAT ? b.getFloat(i * 4) : b.getShort(i * 2) / 32768f;
        }

        int frames() { return pcm.length / channels / (encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : 2); }

        /** The tone in each channel (counted in the middle: codecs begin and end softly). */
        String tones() {
            StringBuilder s = new StringBuilder();
            int from = frames() * 2 / 5, to = frames() * 7 / 10;
            for (int c = 0; c < channels; c++) {
                int first = 0, last = 0, n = 0;
                for (int i = from + 1; i < to; i++) {
                    if (!(at(i - 1, c) < 0 && at(i, c) >= 0)) continue;
                    if (n++ == 0) first = i;
                    last = i;
                }
                double hz = n > 1 ? (n - 1) * (double) rate / (last - first) : 0;
                s.append(c == 0 ? "" : "/").append(Math.round(hz / 20) * 20);
            }
            return s + " Hz";
        }

        @Override public String toString() { return frames() + " frames of " + rate + " Hz x" + channels; }
    }

    private static MediaFormat audio(String mime, int rate, int channels, byte[]... csd) {
        MediaFormat f = MediaFormat.createAudioFormat(mime, rate, channels);
        for (int i = 0; i < csd.length; i++) f.setByteBuffer("csd-" + i, ByteBuffer.wrap(csd[i]));
        return f;
    }

    private static Sound decode(MediaFormat format, List<byte[]> units) throws Exception {
        MediaCodec codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        try {
            codec.configure(format, null, null, 0);
            codec.start();
            Sound s = new Sound();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int at = 0; ; ) {
                int in = at <= units.size() ? codec.dequeueInputBuffer(0) : -1;
                if (in >= 0) {
                    byte[] unit = at < units.size() ? units.get(at) : new byte[0];
                    codec.getInputBuffer(in).put(unit);
                    codec.queueInputBuffer(in, 0, unit.length, at * 1000L, at < units.size() ? 0 : MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    at++;
                }
                int i = codec.dequeueOutputBuffer(info, 10000);
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    s.rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    s.channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    s.encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING);
                }
                if (i < 0) continue;
                byte[] b = new byte[info.size];
                codec.getOutputBuffer(i).get(b);
                out.write(b);
                s.buffers++;
                codec.releaseOutputBuffer(i, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            s.pcm = out.toByteArray();
            return s;
        } finally {
            codec.release();
        }
    }

    private String file(String name) throws Exception {
        File f = new File(getCacheDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(raw(name));
        }
        return f.getPath();
    }

    /** A file's first track through MediaExtractor and its codec. */
    private Sound extract(String name) throws Exception {
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(file(name));
        MediaFormat f = x.getTrackFormat(0);
        x.selectTrack(0);
        List<byte[]> units = new ArrayList<>();
        ByteBuffer b = ByteBuffer.allocateDirect(256 * 1024);
        for (int n; (n = x.readSampleData(b, 0)) >= 0; x.advance()) {
            byte[] unit = new byte[n];
            b.position(0);
            b.get(unit);
            b.clear();
            units.add(unit);
        }
        x.release();
        return decode(f, units);
    }

    /** The frames of an ADTS file, with their headers or without. */
    private List<byte[]> frames(String name, boolean bare) throws Exception {
        byte[] f = raw(name);
        List<byte[]> units = new ArrayList<>();
        for (int at = 0; at + 7 < f.length; ) {
            int n = (f[at + 3] & 3) << 11 | (f[at + 4] & 0xff) << 3 | (f[at + 5] & 0xff) >> 5;
            units.add(Arrays.copyOfRange(f, at + (bare ? 7 : 0), at + n));
            at += n;
        }
        return units;
    }

    private static MediaFormat adts(int rate, int channels, boolean headers) {
        MediaFormat f = audio("audio/mp4a-latm", rate, channels);
        if (headers) f.setInteger(MediaFormat.KEY_IS_ADTS, 1);
        return f;
    }

    private static String same(Sound s, int[] hz, double amplitude) {
        int wrong = 0;
        for (int i = 0; i < s.frames(); i++) {
            for (int c = 0; c < s.channels; c++) {
                int want = (int) (amplitude * Math.sin(2 * Math.PI * hz[c] * i / s.rate));
                if (s.at(i, c) * 32768 != want) wrong++;
            }
        }
        return s + (wrong == 0 ? ", the same" : ", WRONG " + wrong);
    }

    // ---- films

    private class Film {
        final String mime;
        final int width, height;
        final List<byte[]> units = new ArrayList<>();
        final List<Long> times = new ArrayList<>();

        Film(String name) throws Exception {
            ByteBuffer b = ByteBuffer.wrap(raw(name)).order(ByteOrder.LITTLE_ENDIAN);  // an IVF file
            mime = b.get(8) == 'A' ? MediaFormat.MIMETYPE_VIDEO_AV1 : MediaFormat.MIMETYPE_VIDEO_VP9;
            width = b.getShort(12);
            height = b.getShort(14);
            for (b.position(32); b.remaining() > 12; ) {
                byte[] unit = new byte[b.getInt()];
                times.add(b.getLong() * 1000);
                b.get(unit);
                units.add(unit);
            }
        }

        /** Shows the frames `from`.. to `see`, on a Surface or in memory. */
        int play(MediaCodec codec, int from, Seen see, Surface surface) throws Exception {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int shown = 0;
            for (int at = from; ; ) {
                int in = at <= units.size() ? codec.dequeueInputBuffer(0) : -1;
                if (in >= 0) {
                    boolean end = at == units.size();
                    if (!end) codec.getInputBuffer(in).put(units.get(at));
                    codec.queueInputBuffer(in, 0, end ? 0 : units.get(at).length, end ? 0 : times.get(at),
                            end ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    at++;
                }
                int i = codec.dequeueOutputBuffer(info, 10000);
                if (i < 0) continue;
                boolean frame = info.size > 0;
                if (frame && surface == null) see.frame(shown, info.presentationTimeUs, codec.getOutputBuffer(i), codec.getOutputFormat());
                codec.releaseOutputBuffer(i, surface != null && frame);
                if (frame && surface != null) see.frame(shown, info.presentationTimeUs, null, null);
                if (frame) shown++;
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return shown;
            }
        }
    }

    private interface Seen { void frame(int n, long us, ByteBuffer yuv, MediaFormat f) throws Exception; }

    private String film(String name) throws Exception {
        Film film = new Film(name);
        MediaCodec codec = MediaCodec.createDecoderByType(film.mime);
        MediaFormat format = MediaFormat.createVideoFormat(film.mime, film.width, film.height);
        codec.configure(format, null, null, 0);
        codec.start();
        int[] wrong = new int[1];
        StringBuilder first = new StringBuilder();
        long[] last = {-1};
        int n = film.play(codec, 0, (i, us, yuv, f) -> {
            int w = f.getInteger(MediaFormat.KEY_WIDTH), h = f.getInteger(MediaFormat.KEY_HEIGHT);
            int[][] at = {{30, 30}, {w - 20, 30}, {30, h - 20}, {w - 20, h - 20}};
            int[] want = {81, 145, 41, 126};  // red, green, blue, gray
            for (int k = 0; k < 4; k++) {
                int y = yuv.get(at[k][1] * w + at[k][0]) & 0xff;
                if (i == 0) first.append(first.length() == 0 ? "" : " ").append(y);
                if (Math.abs(y - want[k]) > 2) wrong[0]++;
            }
            int x = 0;
            while (x < w && (yuv.get(90 * w + x) & 0xff) < 200) x++;
            if (Math.abs(x - 8 * (i + 1)) > 1 && i > 0) wrong[0]++;
            if (us <= last[0]) wrong[0]++;
            last[0] = us;
        }, null);
        // From the middle again: its 13th frame is a key frame.
        codec.flush();
        int[] middle = {-1};
        int rest = film.play(codec, 12, (i, us, yuv, f) -> {
            if (i == 0) middle[0] = (int) (us / 1000);
        }, null);
        codec.release();
        // On a Surface.
        ImageReader reader = ImageReader.newInstance(film.width, film.height, PixelFormat.RGBA_8888, 3);
        codec = MediaCodec.createDecoderByType(film.mime);
        codec.configure(format, reader.getSurface(), null, 0);
        codec.start();
        StringBuilder pixels = new StringBuilder();
        film.play(codec, 0, (i, us, yuv, f) -> {
            Image image = null;
            for (int k = 0; k < 200 && (image = reader.acquireNextImage()) == null; k++) Thread.sleep(5);
            if (image == null) {
                wrong[0]++;
                return;
            }
            if (i == 5) {
                Image.Plane p = image.getPlanes()[0];
                int[][] at = {{30, 30}, {film.width - 20, 30}, {30, film.height - 20}, {film.width - 20, film.height - 20}};
                int[] want = {Color.RED, Color.GREEN, Color.BLUE, Color.GRAY};
                for (int k = 0; k < 4; k++) {
                    int o = at[k][1] * p.getRowStride() + at[k][0] * 4, off = 0;
                    int[] rgb = {Color.red(want[k]), Color.green(want[k]), Color.blue(want[k])};
                    if (want[k] == Color.GRAY) Arrays.fill(rgb, 128);
                    for (int c = 0; c < 3; c++) off = Math.max(off, Math.abs((p.getBuffer().get(o + c) & 0xff) - rgb[c]));
                    pixels.append(k == 0 ? "" : " ").append(off <= 12 ? "ok" : "off by " + off);
                }
            }
            image.close();
        }, reader.getSurface());
        codec.release();
        reader.close();
        return film.mime + " " + film.width + "x" + film.height + " " + n + " frames, " + first + ", from the middle " + rest + " at "
                + middle[0] + ", on a surface " + pixels + (wrong[0] == 0 ? "" : ", WRONG " + wrong[0]);
    }

    /** What of the six tones is in the output mix: "+" for the loudest ones. */
    private static String heard() throws Exception {
        Visualizer v = new Visualizer(0);
        v.setCaptureSize(1024);
        v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
        v.setEnabled(true);
        Thread.sleep(400);
        double[] sum = new double[512];
        byte[] fft = new byte[1024];
        for (int k = 0; k < 10; k++, Thread.sleep(30)) {
            v.getFft(fft);
            for (int i = 1; i < 512; i++) sum[i] += Math.hypot(fft[2 * i], fft[2 * i + 1]);
        }
        double hz = v.getSamplingRate() / 1000.0 / 1024;
        v.release();
        int[] tones = {300, 500, 700, 60, 1100, 1300};
        double[] level = new double[6];
        double most = 0;
        for (int t = 0; t < 6; t++) {
            int at = (int) Math.round(tones[t] / hz);
            level[t] = Math.max(sum[at], Math.max(sum[at - 1 < 1 ? 1 : at - 1], sum[at + 1]));
            most = Math.max(most, level[t]);
        }
        Log.i(TAG, "tones " + Arrays.toString(level));
        StringBuilder s = new StringBuilder();
        for (int t = 0; t < 6; t++) s.append(t == 0 ? "" : "/").append(level[t] < most / 8 ? "-" : tones[t] + (level[t] > most * 0.7 ? "+" : ""));
        return s.toString();
    }

    private static String name(String mime) {
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!i.isEncoder() && Arrays.asList(i.getSupportedTypes()).contains(mime)) {
                MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(mime);
                return i.getName().replace(".decoder", "") + (c.profileLevels.length > 0 ? "(" + c.profileLevels.length + ")" : "");
            }
        }
        return "none of " + mime;
    }

    private static byte[] tag(String... comments) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer n = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
        byte[] vendor = "andropkg".getBytes(StandardCharsets.UTF_8);
        out.write(n.putInt(0, vendor.length).array(), 0, 4);
        out.write(vendor, 0, vendor.length);
        out.write(n.putInt(0, comments.length).array(), 0, 4);
        for (String c : comments) {
            byte[] b = c.getBytes(StandardCharsets.UTF_8);
            out.write(n.putInt(0, b.length).array(), 0, 4);
            out.write(b, 0, b.length);
        }
        return out.toByteArray();
    }

    private static byte[] block(int kind, byte[] b) {
        return ByteBuffer.allocate(4 + b.length).putInt(kind << 24 | b.length).put(b).array();
    }

    private static String meta(MediaMetadataRetriever r, int... keys) {
        StringBuilder s = new StringBuilder();
        for (int k : keys) s.append(s.length() == 0 ? "" : "|").append(r.extractMetadata(k));
        return s.toString();
    }

    private void run() {
        step("list", () -> {
            StringBuilder s = new StringBuilder();
            for (String m : new String[] {"audio/flac", "audio/3gpp", "audio/amr-wb", "audio/g711-alaw", "audio/g711-mlaw", "audio/ac3",
                    "audio/eac3", "audio/alac", "audio/mp4a-latm", "video/x-vnd.on2.vp9", "video/av01"}) {
                s.append(s.length() == 0 ? "" : " ").append(name(m));
            }
            MediaFormat big = MediaFormat.createVideoFormat("video/av01", 3840, 2160);
            return s + ", 4K " + new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(big);
        });
        step("flac", () -> {
            byte[] f = raw("tone_flac");
            int at = 4;
            while ((f[at] & 0x80) == 0) at += 4 + ((f[at + 1] & 0xff) << 16 | (f[at + 2] & 0xff) << 8 | f[at + 3] & 0xff);
            at += 4 + ((f[at + 1] & 0xff) << 16 | (f[at + 2] & 0xff) << 8 | f[at + 3] & 0xff);
            byte[] csd = Arrays.copyOf(f, 42);
            csd[4] |= (byte) 0x80;
            MediaFormat format = audio("audio/flac", 44100, 2, csd);
            List<byte[]> frames = flacFrames(f, at);
            String shorts = same(decode(format, frames), new int[] {440, 880}, 12000);
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT);
            Sound s = decode(format, frames);
            return shorts + "; float " + same(s, new int[] {440, 880}, 12000) + "; its file "
                    + same(extract("tone_flac"), new int[] {440, 880}, 12000);
        });
        step("adts", () -> {
            Sound s = decode(adts(44100, 2, true), frames("tone_adts", false));
            return s.frames() / frames("tone_adts", false).size() + " a frame, " + s.rate + " Hz " + s.tones();
        });
        step("he-aac", () -> {
            // As a file says it, and as radio stations send it: announced as the AAC-LC that is its core.
            Sound file = extract("tone_he"), radio = decode(adts(22050, 2, true), frames("radio_he", false));
            Sound plain = decode(adts(22050, 2, false), frames("radio_he", true)), second = decode(adts(22050, 1, false), frames("radio_he2", true));
            return file.rate + " Hz " + file.tones() + ", " + radio.rate + " Hz " + radio.tones() + ", " + plain.rate + " Hz " + plain.tones()
                    + ", v2 " + second.rate + " Hz x" + second.channels + " " + second.tones();
        });
        step("six channels", () -> {
            Sound opus = extract("six_opus"), aac = extract("six_aac");
            Sound ac3 = decode(audio("audio/ac3", 48000, 6), pieces(raw("six_ac3"), 1024));
            Sound eac3 = decode(audio("audio/eac3", 48000, 6), pieces(raw("six_eac3"), 768));
            return "aac " + aac.tones() + ", ac3 " + ac3.tones() + ", eac3 " + eac3.tones() + ", opus " + opus.tones();
        });
        step("amr", () -> {
            Random r = new Random(5);
            List<byte[]> narrow = new ArrayList<>(), wide = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                byte[] n = new byte[32], w = new byte[61];
                r.nextBytes(n);
                r.nextBytes(w);
                n[0] = 0x3c;
                w[0] = 0x44;
                narrow.add(n);
                wide.add(w);
            }
            byte[] two = Arrays.copyOf(narrow.get(0), 33);  // a frame, then one without data
            two[32] = 0x7c;
            narrow.add(two);
            // (iOS may have no decoder: then none may be offered.)
            return (name("audio/3gpp").startsWith("none") ? "none" : decode(audio("audio/3gpp", 8000, 1), narrow)) + ", "
                    + (name("audio/amr-wb").startsWith("none") ? "none" : decode(audio("audio/amr-wb", 16000, 1), wide));
        });
        step("g711", () -> {
            StringBuilder s = new StringBuilder();
            byte[] some = {0, 0x2a, 0x55, 0x7f, (byte) 0x80, (byte) 0xaa, (byte) 0xd5, (byte) 0xff};
            for (String m : new String[] {"audio/g711-alaw", "audio/g711-mlaw"}) {
                Sound d = decode(audio(m, 8000, 1), Arrays.asList(some));
                s.append(s.length() == 0 ? "alaw" : ", mulaw");
                for (int i = 0; i < d.frames(); i++) s.append(' ').append((int) (d.at(i, 0) * 32768));
            }
            return s.toString();
        });
        step("raw", () -> {
            StringBuilder s = new StringBuilder();
            byte[] noise = new byte[6000];
            new Random(1).nextBytes(noise);
            for (int e : new int[] {AudioFormat.ENCODING_PCM_8BIT, AudioFormat.ENCODING_PCM_16BIT, AudioFormat.ENCODING_PCM_24BIT_PACKED,
                    AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT}) {
                MediaFormat f = audio("audio/raw", 48000, 2);
                f.setInteger(MediaFormat.KEY_PCM_ENCODING, e);
                Sound d = decode(f, pieces(noise, 1200));
                s.append(s.length() == 0 ? "" : " ").append(e).append(d.encoding == e && Arrays.equals(d.pcm, noise) ? " same" : " WRONG");
            }
            return s.toString();
        });
        step("held back", () -> {
            // An app that queues whatever it can, and takes nothing.
            MediaCodec codec = MediaCodec.createDecoderByType("audio/raw");
            codec.configure(audio("audio/raw", 48000, 2), null, null, 0);
            codec.start();
            int queued = 0;
            for (int i; queued < 1000 && (i = codec.dequeueInputBuffer(20000)) >= 0; queued++) {
                codec.queueInputBuffer(i, 0, codec.getInputBuffer(i).capacity() & ~3, queued * 1000L, 0);
            }
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int taken = 0;
            for (int i; (i = codec.dequeueOutputBuffer(info, 20000)) >= 0 || i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED; ) {
                if (i < 0) continue;
                taken += info.size;
                codec.releaseOutputBuffer(i, false);
            }
            boolean again = codec.dequeueInputBuffer(20000) >= 0;
            int size = codec.getInputBuffer(0) == null ? 0 : 128 * 1024;
            codec.release();
            return (queued > 8 && queued < 20 ? "after some" : "WRONG after " + queued) + ", all came " + (taken == queued * size) + ", on " + again;
        });
        for (String f : new String[] {"vp9", "vp9_deep", "av1", "av1_deep"}) step(f.replace('_', ' '), () -> film(f));
        step("tags", () -> {
            int[] keys = {MediaMetadataRetriever.METADATA_KEY_TITLE, MediaMetadataRetriever.METADATA_KEY_ARTIST,
                    MediaMetadataRetriever.METADATA_KEY_ALBUM, MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER,
                    MediaMetadataRetriever.METADATA_KEY_DATE, MediaMetadataRetriever.METADATA_KEY_YEAR,
                    MediaMetadataRetriever.METADATA_KEY_GENRE, MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST,
                    MediaMetadataRetriever.METADATA_KEY_MIMETYPE, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO};
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            r.setDataSource(file("tags_opus"));
            String opus = meta(r, keys);
            // The same tone as FLAC, with tags and a cover put in behind its first block.
            Bitmap cover = Bitmap.createBitmap(40, 30, Bitmap.Config.ARGB_8888);
            cover.eraseColor(Color.CYAN);
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            cover.compress(Bitmap.CompressFormat.PNG, 100, png);
            byte[] mime = "image/png".getBytes(StandardCharsets.US_ASCII), f = raw("tone_flac");
            ByteBuffer picture = ByteBuffer.allocate(32 + mime.length + png.size());
            picture.putInt(3).putInt(mime.length).put(mime).putInt(0).putInt(40).putInt(30).putInt(32).putInt(0).putInt(png.size()).put(png.toByteArray());
            File file = new File(getCacheDir(), "tags.flac");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(f, 0, 42);
                out.write(block(4, tag("title=Tone", "Artist=andropkg", "ALBUM=Codecs", "TRACKNUMBER=7", "DATE=2025", "GENRE=Test", "album artist=Various")));
                out.write(block(6, picture.array()));
                out.write(f, 42, f.length - 42);
            }
            r.setDataSource(file.getPath());
            byte[] art = r.getEmbeddedPicture();
            String flac = meta(r, keys) + "|" + meta(r, MediaMetadataRetriever.METADATA_KEY_DURATION) + " ms";
            r.release();
            return opus + "; " + flac + ", cover " + Arrays.equals(art, png.toByteArray());
        });
        step("center", () -> {
            // A film's voices are in the center channel: they must be heard from two speakers.
            Visualizer v = new Visualizer(0);
            v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
            v.setEnabled(true);
            int frames = 48000;
            float[] pcm = new float[frames * 6];
            for (int i = 0; i < frames; i++) pcm[i * 6 + 2] = 0.5f * (float) Math.sin(2 * Math.PI * 1000 * i / 48000);
            AudioTrack t = new AudioTrack.Builder().setAudioFormat(new AudioFormat.Builder().setSampleRate(48000)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.length * 4).build();
            t.write(pcm, 0, pcm.length, AudioTrack.WRITE_BLOCKING);
            t.play();
            Thread.sleep(500);
            Visualizer.MeasurementPeakRms m = new Visualizer.MeasurementPeakRms();
            v.getMeasurementPeakRms(m);
            t.stop();
            t.release();
            v.release();
            return "peak " + Math.round(m.mPeak / 100f) + " dB";
        });
        step("played", () -> {
            // Six channels from two speakers: loudest are those that come from both, the center and the low one.
            SoundPool pool = new SoundPool.Builder().build();
            BlockingQueue<Integer> loaded = new LinkedBlockingQueue<>();
            pool.setOnLoadCompleteListener((p, sample, status) -> loaded.add(status));
            int sample = pool.load(file("six_aac"), 1);
            Integer status = loaded.poll(5, TimeUnit.SECONDS);
            int stream = pool.play(sample, 1, 1, 0, -1, 1);
            String first = heard();
            pool.stop(stream);
            pool.release();
            MediaPlayer player = new MediaPlayer();
            player.setDataSource(file("six_opus"));
            player.setLooping(true);
            player.prepare();
            player.start();
            String second = heard();
            player.release();
            return "sound pool " + status + " " + first + ", player " + second;
        });
        Log.i(TAG, "[codecs] done");
    }
}
