package dev.andropkg.test.recorder;

import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Reads the recorded files back. */
final class Check {
    static String near(long value, long want, long tolerance) {
        return Math.abs(value - want) <= tolerance ? "ok" : "WRONG(" + value + ")";
    }

    /** The frequency (by zero crossings) and height of the middle of a sound. */
    static String tone(float[] pcm, int samples, int rate, int channels) {
        int from = samples / channels / 4, to = samples / channels * 3 / 4, crossings = 0;
        float peak = 0;
        for (int i = from; i < to; i++) {
            float a = pcm[i * channels], b = pcm[(i + 1) * channels];
            if (a < 0 && b >= 0) crossings++;
            peak = Math.max(peak, Math.abs(a));
        }
        int hz = to > from ? Math.round(crossings / ((to - from) / (float) rate) / 20) * 20 : 0;
        return "tone=" + hz + " peak=" + Math.round(peak * 10) / 10f;
    }

    static String meta(File f, int key) {
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(f.getPath());
            return m.extractMetadata(key);
        } finally {
            try {
                m.release();
            } catch (Exception e) { /* (its signature) */ }
        }
    }

    /** (With the silence an encoder puts around a sound, as on Android: AAC's is up to 3136 samples, 71 ms at 44100 Hz, 392 at 8000.) */
    static long durationMs(File f) {
        String d = meta(f, MediaMetadataRetriever.METADATA_KEY_DURATION);
        return d == null ? -1 : Long.parseLong(d);
    }

    /** The file's video track: format, size, rotation, whether it has a frame per 1/30 s or so. */
    static String video(File f) throws Exception {
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(f.getPath());
        String r = "no video";
        for (int i = 0; i < x.getTrackCount(); i++) {
            MediaFormat m = x.getTrackFormat(i);
            if (!m.getString(MediaFormat.KEY_MIME).startsWith("video/")) continue;
            x.selectTrack(i);
            int frames = 0;
            boolean first = (x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
            while (x.getSampleTime() >= 0) {
                frames++;
                x.advance();
            }
            r = m.getString(MediaFormat.KEY_MIME) + " " + m.getInteger(MediaFormat.KEY_WIDTH) + "x"
                    + m.getInteger(MediaFormat.KEY_HEIGHT) + " rotation=" + meta(f, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    + " location=" + meta(f, MediaMetadataRetriever.METADATA_KEY_LOCATION) + " key first=" + first + " frames="
                    + (frames >= 25 && frames <= 45 ? "ok" : "WRONG(" + frames + ")");
        }
        x.release();
        return r;
    }

    /** A frame's colour at a point of the picture as it is shown (0..1), to the nearest of R, G, B, W, K. */
    static String pixel(File f, long ms, float x, float y) {
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        m.setDataSource(f.getPath());
        Bitmap b = m.getFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST);
        if (b == null) return "none";
        return colour(b.getPixel((int) (b.getWidth() * x), (int) (b.getHeight() * y)));
    }

    static String colour(int p) {
        int[] v = {Color.red(p), Color.green(p), Color.blue(p)};
        StringBuilder s = new StringBuilder();
        for (int c : v) s.append(c > 200 ? '1' : c < 60 ? '0' : '?');
        switch (s.toString()) {
            case "100": return "R";
            case "010": return "G";
            case "001": return "B";
            case "111": return "W";
            case "000": return "K";
            default: return String.format("#%06x", p & 0xffffff);
        }
    }

    /** The file's sound, decoded. */
    static String sound(File f) throws Exception {
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(f.getPath());
        MediaFormat format = null;
        for (int i = 0; i < x.getTrackCount() && format == null; i++) {
            MediaFormat m = x.getTrackFormat(i);
            if (!m.getString(MediaFormat.KEY_MIME).startsWith("audio/")) continue;
            x.selectTrack(i);
            format = m;
        }
        if (format == null) return "no sound";
        int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        MediaCodec c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        c.configure(format, null, null, 0);
        c.start();
        float[] pcm = new float[rate * channels * 3];
        int got = 0;
        boolean fed = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        for (int idle = 0; idle < 200; ) {
            if (!fed) {
                int in = c.dequeueInputBuffer(1000);
                if (in >= 0) {
                    int n = x.readSampleData(c.getInputBuffer(in), 0);
                    fed = n < 0;
                    c.queueInputBuffer(in, 0, Math.max(n, 0), fed ? 0 : x.getSampleTime(), fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    x.advance();
                }
            }
            int out = c.dequeueOutputBuffer(info, 1000);
            if (out < 0) {
                idle++;
                continue;
            }
            ByteBuffer b = c.getOutputBuffer(out).order(ByteOrder.nativeOrder());
            for (int i = 0; i < info.size / 2 && got < pcm.length; i++) pcm[got++] = b.getShort(i * 2) / 32768f;
            c.releaseOutputBuffer(out, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
        c.release();
        x.release();
        return format.getString(MediaFormat.KEY_MIME) + " " + rate + "x" + channels + " " + tone(pcm, got, rate, channels);
    }
}
