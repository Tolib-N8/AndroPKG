package dev.andropkg.test.extractor;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Bundle;
import android.os.Debug;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.zip.CRC32;

/**
 * MediaExtractor: every sample of all kinds of files, from wherever they come, and that no more is read of a large one than
 * it takes. The clips are ffmpeg's. Their films have 50 frames, and a key frame each second; their tones begin after exactly
 * a tenth of a second and end after one (or two, in films).
 */
public class MainActivity extends Activity {
    private static final String TAG = "ExtractorTest";

    private interface Step { String run() throws Exception; }

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = "FAILED " + t;
        }
        Log.i(TAG, "[extractor] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        new Thread(this::run, "test").start();
    }

    private void run() {
        for (String name : new String[] {"film", "film_frag", "film_h264", "film_vp9", "film_live", "hdr", "tone_mp3", "tone_aac",
                "tone_vorbis", "tone_opus", "pcm24_mov"}) {
            step(name, () -> samples(open(name)));
        }
        step("amr", this::amr);
        step("film's format", () -> format(open("film"), 0, "mime", "track-id", "width", "height", "rotation-degrees", "display-width",
                "display-height", "sar-width", "sar-height", "frame-rate", "durationUs", "bitrate", "profile", "level") + "; "
                + format(open("film"), 1, "mime", "track-id", "language", "sample-rate", "channel-count", "durationUs", "bitrate",
                        "aac-profile", "encoder-delay", "encoder-padding"));
        step("hdr's format", () -> {
            MediaExtractor x = open("hdr");
            ByteBuffer hdr = x.getTrackFormat(0).getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO);
            StringBuilder s = new StringBuilder();
            hdr.order(ByteOrder.LITTLE_ENDIAN).get();
            while (hdr.remaining() >= 2) s.append(' ').append(hdr.getShort() & 0xffff);
            return format(x, 0, "mime", "color-standard", "color-transfer", "color-range", "profile") + s;
        });
        for (String name : new String[] {"tone_mp3", "tone_aac", "tone_vorbis", "tone_opus", "film", "film_h264", "film_vp9"}) {
            step("sound of " + name, () -> sound(open(name)));
        }
        step("seeks", this::seeks);
        step("one track", this::oneTrack);
        step("sources", this::sources);
        step("app's source", this::appSource);
        step("network", this::network);
        step("large", this::large);
        step("cut off", this::cutOff);
        step("errors", this::errors);
        Log.i(TAG, "[extractor] done");
    }

    // ---- the clips

    private int id(String name) { return getResources().getIdentifier(name, "raw", getPackageName()); }

    private byte[] raw(String name) throws IOException {
        try (InputStream in = getResources().openRawResource(id(name))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    private File file(String name, byte[]... parts) throws IOException {
        File f = new File(getCacheDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            for (byte[] p : parts) out.write(p);
        }
        return f;
    }

    private MediaExtractor open(String name) throws IOException { return open(file(name, raw(name))); }

    private static MediaExtractor open(File f) throws IOException {
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(f.getPath());
        return x;
    }

    /** Of each track how many samples, how many bytes, their checksum, the last time and how many key frames. */
    private static String samples(MediaExtractor x) {
        int n = x.getTrackCount();
        int[] count = new int[n], bytes = new int[n], keys = new int[n];
        long[] last = new long[n];
        CRC32[] sums = new CRC32[n];
        for (int i = 0; i < n; i++) {
            x.selectTrack(i);
            sums[i] = new CRC32();
        }
        ByteBuffer b = ByteBuffer.allocateDirect(1 << 18);
        String wrong = "";
        for (int t; (t = x.getSampleTrackIndex()) >= 0; x.advance()) {
            long size = android.os.Build.VERSION.SDK_INT >= 28 ? x.getSampleSize() : -1;
            int got = x.readSampleData(b, 0);
            if (got != size || b.position() != 0 || b.limit() != got) wrong = " WRONG size " + got + "/" + size;
            byte[] data = new byte[got];
            b.get(data);
            b.clear();
            sums[t].update(data);
            count[t]++;
            bytes[t] += got;
            last[t] = Math.max(last[t], x.getSampleTime());
            if ((x.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) keys[t]++;
        }
        StringBuilder s = new StringBuilder(mime(x)).append(wrong);
        for (int i = 0; i < n; i++) {
            s.append("; ").append(x.getTrackFormat(i).getString("mime")).append(' ').append(count[i]).append('/').append(keys[i]).append(' ')
                    .append(bytes[i]).append(' ').append(Long.toHexString(sums[i].getValue())).append(' ').append(last[i]);
        }
        x.release();
        return s.toString();
    }

    private static String mime(MediaExtractor x) {
        return x.getMetrics().getString(MediaExtractor.MetricsConstants.MIME_TYPE) + " " + x.getMetrics().getInt(MediaExtractor.MetricsConstants.TRACKS);
    }

    private static String format(MediaExtractor x, int track, String... keys) {
        MediaFormat f = x.getTrackFormat(track);
        StringBuilder s = new StringBuilder();
        for (String k : keys) {
            Object v = null;
            if (f.containsKey(k)) {
                try {
                    v = f.getString(k);
                } catch (ClassCastException e) {
                    try {
                        v = f.getInteger(k);
                    } catch (ClassCastException e2) {
                        v = f.getLong(k);
                    }
                }
            }
            s.append(s.length() == 0 ? "" : " ").append(v);
        }
        return s.toString();
    }

    private String amr() throws Exception {
        // Of each kind of frame one: how many bytes it has is said by its head.
        int[] narrow = {12, 13, 15, 17, 19, 20, 26, 31, 5}, wide = {17, 23, 32, 36, 40, 46, 50, 58, 60, 5};
        StringBuilder s = new StringBuilder();
        for (int[] sizes : new int[][] {narrow, wide}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write((sizes == narrow ? "#!AMR\n" : "#!AMR-WB\n").getBytes());
            for (int i = 0; i < sizes.length; i++) {
                out.write(i << 3 | 4);
                out.write(new byte[sizes[i]]);
            }
            File f = file("speech", out.toByteArray());
            MediaExtractor x = open(f);
            s.append(s.length() == 0 ? "" : "; ").append(format(x, 0, "mime", "sample-rate", "channel-count", "durationUs"));
            x.selectTrack(0);
            for (int i = 0; i < sizes.length; i++, x.advance()) {
                if (x.getSampleSize() != sizes[i] + 1 || x.getSampleTime() != i * 20000) s.append(" WRONG ").append(i);
            }
            s.append(' ').append(x.getSampleTime());
            x.release();
        }
        return s.toString();
    }

    // ---- what comes out of a decoder: how many frames, and where the tone begins

    private static String sound(MediaExtractor x) throws Exception {
        int track = 0;
        while (!x.getTrackFormat(track).getString("mime").startsWith("audio/")) track++;
        MediaFormat f = x.getTrackFormat(track);
        x.selectTrack(track);
        MediaCodec codec = MediaCodec.createDecoderByType(f.getString("mime"));
        codec.configure(f, null, null, 0);
        codec.start();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int frames = 0, tone = -1, rate = 0, channels = 1;
        long first = Long.MIN_VALUE, late = 0;
        for (boolean fed = false; ; ) {
            int in = fed ? -1 : codec.dequeueInputBuffer(0);
            if (in >= 0) {
                int n = x.readSampleData(codec.getInputBuffer(in), 0);
                fed = n < 0;
                codec.queueInputBuffer(in, 0, Math.max(0, n), fed ? 0 : x.getSampleTime(), fed ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                x.advance();
            }
            int i = codec.dequeueOutputBuffer(info, 10000);
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                rate = codec.getOutputFormat().getInteger("sample-rate");
                channels = codec.getOutputFormat().getInteger("channel-count");
            }
            if (i < 0) continue;
            ByteBuffer pcm = codec.getOutputBuffer(i).order(ByteOrder.LITTLE_ENDIAN);
            if (info.size > 0) {
                if (first == Long.MIN_VALUE) first = info.presentationTimeUs;
                late = Math.max(late, Math.abs(info.presentationTimeUs - first - frames * 1000000L / rate));
            }
            for (int k = 0; k < info.size / 2 / channels; k++, frames++) {
                if (tone < 0 && Math.abs(pcm.getShort(k * 2 * channels)) > 6000) tone = frames;
            }
            codec.releaseOutputBuffer(i, false);
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
        }
        codec.release();
        x.release();
        return frames + " frames of " + rate + " Hz from " + first + ", tone at " + tone + (late > 26000 ? ", WRONG times by " + late : "");
    }

    // ---- moving about

    private String seeks() throws Exception {
        MediaExtractor x = open("film");
        x.selectTrack(0);
        x.selectTrack(1);
        StringBuilder s = new StringBuilder();
        long[] to = {0, 400000, 600000, 999999, 1000000, 1000001, 1700000, 5000000, Long.MAX_VALUE, -1};
        for (long us : to) {
            for (int mode = 0; mode < 3; mode++) {
                x.seekTo(us, mode);
                s.append(mode == 0 ? s.length() == 0 ? "" : " " : "/").append(x.getSampleTrackIndex()).append(':').append(x.getSampleTime());
            }
        }
        x.release();
        return s.toString();
    }

    /** One track after the other; and what is there behind the end. */
    private String oneTrack() throws Exception {
        MediaExtractor x = open("film");
        ByteBuffer b = ByteBuffer.allocate(1 << 16);  // (one of the heap)
        StringBuilder s = new StringBuilder("none " + x.getSampleTrackIndex() + " " + x.getSampleTime() + " " + x.readSampleData(b, 0));
        x.selectTrack(1);
        for (int i = 0; i < 3; i++) x.advance();
        s.append("; sound ").append(x.getSampleTrackIndex()).append(' ').append(x.getSampleTime());
        x.selectTrack(0);
        s.append("; with pictures ").append(x.getSampleTrackIndex()).append(' ').append(x.getSampleTime());
        x.unselectTrack(1);
        int n = 0;
        do {
            if (x.getSampleTrackIndex() == 0) n++;
        } while (x.advance());
        s.append("; pictures ").append(n).append("; end ").append(x.getSampleTrackIndex()).append(' ').append(x.getSampleTime()).append(' ')
                .append(x.getSampleSize()).append(' ').append(x.getSampleFlags()).append(' ').append(x.readSampleData(b, 0)).append(' ').append(x.advance());
        x.seekTo(1000000, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
        int got = x.readSampleData(b, 100);
        s.append("; back ").append(x.getSampleTime()).append(' ').append(b.position()).append(' ').append(b.limit() - 100 == got).append(' ')
                .append(b.get(100) == 0 && b.get(103) == 1);
        x.release();
        return s.toString();
    }

    // ---- where files come from

    private String sources() throws Exception {
        String want = samples(open("film"));
        byte[] film = raw("film"), other = new byte[1000];
        Arrays.fill(other, (byte) 0xff);
        StringBuilder s = new StringBuilder();
        MediaExtractor x = new MediaExtractor();
        try (FileInputStream in = new FileInputStream(file("inside", other, film, other))) {
            x.setDataSource(in.getFD(), 1000, film.length);
        }  // (closed: the extractor has its own)
        s.append("part of a file ").append(samples(x).equals(want));
        x = new MediaExtractor();
        try (FileInputStream in = new FileInputStream(file("alone", film))) {
            x.setDataSource(in.getFD());
        }
        s.append(", descriptor ").append(samples(x).equals(want));
        x = new MediaExtractor();
        try (AssetFileDescriptor a = getResources().openRawResourceFd(id("film"))) {
            x.setDataSource(a);
        }
        s.append(", in the apk ").append(samples(x).equals(want));
        x = new MediaExtractor();
        x.setDataSource(this, Uri.parse("android.resource://" + getPackageName() + "/" + id("film")), null);
        s.append(", resource ").append(samples(x).equals(want));
        x = new MediaExtractor();
        x.setDataSource(this, Uri.fromFile(file("alone", film)), null);
        return s.append(", file uri ").append(samples(x).equals(want)).toString();
    }

    private static class Memory extends MediaDataSource {
        final byte[] data;
        final boolean known;
        int reads, closed;
        long bytes;

        Memory(byte[] data, boolean known) {
            this.data = data;
            this.known = known;
        }

        @Override public synchronized int readAt(long at, byte[] to, int offset, int size) throws IOException {
            reads++;
            if (at >= data.length) return -1;
            int n = Math.min(Math.min(size, 10000), data.length - (int) at);  // (fewer than it was asked for)
            System.arraycopy(data, (int) at, to, offset, n);
            bytes += n;
            return n;
        }

        @Override public long getSize() { return known ? data.length : -1; }
        @Override public void close() { closed++; }
    }

    private String appSource() throws Exception {
        StringBuilder s = new StringBuilder();
        for (String name : new String[] {"film", "film_frag", "film_live", "tone_mp3", "tone_vorbis"}) {
            String want = samples(open(name));
            for (boolean known : new boolean[] {true, false}) {
                Memory m = new Memory(raw(name), known);
                MediaExtractor x = new MediaExtractor();
                x.setDataSource(m);
                s.append(s.length() == 0 ? "" : " ").append(samples(x).equals(want) && m.closed == 1);
            }
        }
        // Sound that has to be decoded on the way.
        MediaExtractor x = new MediaExtractor();
        x.setDataSource(new Memory(wav(), true));
        s.append("; wav ").append(samples(x));
        x = new MediaExtractor();
        try {
            x.setDataSource(new MediaDataSource() {
                @Override public int readAt(long at, byte[] to, int offset, int size) throws IOException { throw new IOException("no more"); }
                @Override public long getSize() { return 1000; }
                @Override public void close() {}
            });
            s.append("; opened");
        } catch (IOException e) {
            s.append("; ").append(e.getMessage());
        }
        return s.toString();
    }

    private static byte[] wav() {
        ByteBuffer b = ByteBuffer.allocate(44 + 20000).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + 20000).put("WAVEfmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(8000)
                .putInt(16000).putShort((short) 2).putShort((short) 16).put("data".getBytes()).putInt(20000);
        for (int i = 0; i < 10000; i++) b.putShort((short) (i * 3));
        return b.array();
    }

    private String network() throws Exception {
        String want = samples(open("film"));
        File film = file("film", raw("film"));
        StringBuilder s = new StringBuilder();
        for (boolean ranges : new boolean[] {true, false}) {
            try (Server server = new Server(film, ranges)) {
                MediaExtractor x = new MediaExtractor();
                x.setDataSource(server.url(), Collections.singletonMap("X-Test", "from the app"));
                String got = samples(x);
                s.append(got.equals(want)).append(" header ").append(server.header).append("; ");
            }
        }
        try (Server server = new Server(null, true)) {
            new MediaExtractor().setDataSource(server.url());
            s.append("opened");
        } catch (IOException e) {
            s.append("not found: IOException");
        }
        return s.toString();
    }

    // ---- a film of three gigabytes

    private static byte[] box(String type, Object... content) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer b = ByteBuffer.allocate(8);
        for (Object o : content) {
            b.clear();
            if (o instanceof Integer) b.putInt((Integer) o);
            else if (o instanceof Long) b.putLong((Long) o);
            else if (o instanceof Short) b.putShort((Short) o);
            else if (o instanceof String) b.put(((String) o).getBytes());
            else out.write((byte[]) o, 0, ((byte[]) o).length);
            out.write(b.array(), 0, b.position());
        }
        return ByteBuffer.allocate(8 + out.size()).putInt(8 + out.size()).put(type.getBytes()).put(out.toByteArray()).array();
    }

    private static byte[] track(int id, String handler, byte[] description, byte[] times, byte[] sizes, byte[] chunks, byte[] places, int scale, int length) {
        return box("trak", box("tkhd", 7, 0, 0, id, 0, length, 0, 0, 0, 0, 0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000, 0, 0),
                box("mdia", box("mdhd", 0, 0, 0, scale, length, 0), box("hdlr", 0, 0, handler, 0, 0, 0, (short) 0),
                        box("minf", box("stbl", box("stsd", 0, 1, description), times, sizes, chunks, places))));
    }

    /** 60 pictures of 1000 bytes, a second and 50 MB apart; and an hour of 16-bit sound that lies in one piece. */
    private File largeFile() throws IOException {
        final int pictures = 60, frames = 3600 * 8000;
        final long apart = 50L << 20, sound = apart * pictures, size = sound + frames * 2L;
        ByteBuffer places = ByteBuffer.allocate(pictures * 8);
        File f = new File(getCacheDir(), "large.mp4");
        f.delete();
        try (RandomAccessFile out = new RandomAccessFile(f, "rw")) {  // (with holes: it takes next to no space)
            out.write(box("ftyp", "isom", 0, "isom"));
            long mdat = out.getFilePointer();
            out.writeInt(1);
            out.writeBytes("mdat");
            out.writeLong(size + 16);
            for (int i = 0; i < pictures; i++) {
                places.putLong(mdat + 16 + i * apart);
                out.seek(mdat + 16 + i * apart);
                out.writeInt(996);  // (a NAL unit)
                out.writeByte(0x65);
                out.writeInt(i);
            }
            out.seek(mdat + 16 + sound);
            for (int i = 0; i < 100; i++) out.writeShort(i);
            out.seek(mdat + 16 + size);
            byte[] avcc = {1, 66, (byte) 0xc0, 30, (byte) 0xff, (byte) 0xe1, 0, 4, 0x67, 66, (byte) 0xc0, 30, 1, 0, 2, 0x68, (byte) 0xce};
            byte[] picture = box("avc1", 0, 1, new byte[16], (short) 1920, (short) 1080, new byte[50], box("avcC", avcc));
            byte[] voice = box("sowt", 0, 1, 0, 0, (short) 1, (short) 16, 0, 8000 << 16);
            out.write(box("moov", box("mvhd", 0, 0, 0, 1000, 3600000, new byte[80]),
                    track(1, "vide", picture, box("stts", 0, 1, pictures, 1000), box("stsz", 0, 1000, pictures), box("stsc", 0, 1, 1, 1, 1),
                            box("co64", 0, pictures, places.array()), 1000, pictures * 1000),
                    track(2, "soun", voice, box("stts", 0, 1, frames, 1), box("stsz", 0, 2, frames), box("stsc", 0, 1, 1, frames, 1),
                            box("co64", 0, 1, mdat + 16 + sound), 8000, frames)));
        }
        return f;
    }

    private static String last(MediaExtractor x) {
        ByteBuffer b = ByteBuffer.allocateDirect(1 << 16);
        x.selectTrack(0);
        x.seekTo(59500000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        int n = x.readSampleData(b, 0);
        String s = n + " at " + x.getSampleTime() + " #" + b.getInt(5);
        x.unselectTrack(0);
        x.selectTrack(1);
        n = x.readSampleData(b, 0);
        s += ", sound " + n + " " + (b.order(ByteOrder.LITTLE_ENDIAN).getShort(198) == 99 << 8) + " to " + x.getTrackFormat(1).getLong("durationUs");
        x.seekTo(3000000000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
        return s + " at " + x.getSampleTime();
    }

    private String large() throws Exception {
        File f = largeFile();
        long before = Debug.getPss(), t0 = System.nanoTime();
        MediaExtractor x = open(f);
        String s = f.length() / (1 << 20) + " MB: " + last(x);
        long ms = (System.nanoTime() - t0) / 1000000, more = (Debug.getPss() - before) / 1024;
        x.release();
        s += ms < 500 && more < 30 ? "; at once, in little memory" : "; WRONG " + ms + " ms, " + more + " MB";
        try (Server server = new Server(f, true)) {
            x = new MediaExtractor();
            x.setDataSource(server.url());
            String got = last(x);
            x.release();
            s += "; from the network " + (s.contains(got) ? "the same" : "WRONG " + got)
                    + (server.sent < 60 << 20 && server.requests < 20 ? ", little of it" : ", WRONG: " + (server.sent >> 20) + " MB, " + server.requests + " requests");
        }
        f.delete();
        return s;
    }

    // ---- what goes wrong

    private String cutOff() throws Exception {
        StringBuilder s = new StringBuilder();
        for (String name : new String[] {"film_frag", "film_h264", "film_vp9", "tone_mp3", "tone_vorbis"}) {
            byte[] all = raw(name);
            String got = samples(open(file("half", Arrays.copyOf(all, all.length / 2))));
            s.append(s.length() == 0 ? "" : "; ").append(got.replaceAll("^[^;]*; ", "").replaceAll(" [0-9a-f]+ (\\d+)(;|$)", " $1$2"));
        }
        return s.toString();
    }

    private String errors() throws Exception {
        StringBuilder s = new StringBuilder();
        byte[] noise = new byte[5000];
        new java.util.Random(1).nextBytes(noise);
        MediaExtractor film = open("film");
        film.selectTrack(0);
        MediaExtractor gone = open("film");
        gone.release();
        Object[][] steps = {
                {"noise", (Step) () -> samples(open(file("noise", noise)))},
                {"empty", (Step) () -> samples(open(file("empty")))},
                {"half a film", (Step) () -> samples(open(file("half", Arrays.copyOf(raw("film"), 9000))))},
                {"missing", (Step) () -> samples(open(new File(getCacheDir(), "no such file")))},
                {"track", (Step) () -> "" + film.getTrackFormat(2)},
                {"select", (Step) () -> { film.selectTrack(-1); return "selected"; }},
                {"small", (Step) () -> "" + film.readSampleData(ByteBuffer.allocateDirect(10), 0)},
                {"offset", (Step) () -> "" + film.readSampleData(ByteBuffer.allocateDirect(1 << 16), (1 << 16) - 10)},
                {"twice", (Step) () -> { film.selectTrack(0); film.selectTrack(0); film.unselectTrack(1); return "fine"; }},
                {"released", (Step) () -> "" + gone.getSampleTime()}};
        for (Object[] step : steps) {
            String got;
            try {
                got = ((Step) step[1]).run();
            } catch (Exception e) {
                got = e.getClass().getSimpleName();
            }
            s.append(s.length() == 0 ? "" : ", ").append(step[0]).append(' ').append(got);
        }
        film.release();
        return s.toString();
    }
}
