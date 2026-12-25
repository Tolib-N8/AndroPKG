package dev.andropkg.test.player;

import android.app.Activity;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.MediaDataSource;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.TextureView;
import android.widget.FrameLayout;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/**
 * MediaPlayer and MediaMetadataRetriever beyond a song and a film from the resources. The clips are ffmpeg's. Their films
 * show for a second each: four quarters (red, green, blue, white), yellow, magenta; and begin each with a key frame.
 */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final String TAG = "PlayerTest";

    private interface Step { String run() throws Exception; }

    private final CountDownLatch ready = new CountDownLatch(1);
    private TextureView view;
    private Surface surface;

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = "FAILED " + t;
        }
        Log.i(TAG, "[player] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        view = new TextureView(this);
        view.setSurfaceTextureListener(this);
        FrameLayout frame = new FrameLayout(this);
        frame.addView(view, new FrameLayout.LayoutParams(320, 320));
        setContentView(frame);
        new Thread(this::run, "test").start();
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        surface = new Surface(texture);
        ready.countDown();
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {}
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) { return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) {}

    private void run() {
        try {
            ready.await();
        } catch (InterruptedException e) {
            return;
        }
        step("webm", () -> film(R.raw.film));
        step("mkv", () -> film(R.raw.film_two));
        step("turned", () -> film(R.raw.film_turned));
        step("tracks", this::tracks);
        step("seeks", this::seeks);
        step("two seeks", this::twoSeeks);
        step("next", this::next);
        step("loop", this::loop);
        step("speed", this::speed);
        step("app's source", this::appSource);
        step("app's broken source", this::brokenSource);
        step("network", this::network);
        step("runs dry", this::runsDry);
        step("not found", this::notFound);
        step("words", this::words);
        step("wrong times", this::wrongTimes);
        step("errors", this::errors);
        step("frames", this::frames);
        step("image", this::image);
        Log.i(TAG, "[player] done");
    }

    // ---- the clips, and what is seen of them

    private Player open(int clip) throws IOException {
        Player p = new Player();
        try (AssetFileDescriptor fd = getResources().openRawResourceFd(clip)) {
            p.setDataSource(fd);
        }
        return p;
    }

    private Player prepared(int clip) throws IOException {
        Player p = open(clip);
        p.setSurface(surface);
        p.prepare();
        return p;
    }

    private byte[] raw(int clip) throws IOException {
        try (InputStream in = getResources().openRawResource(clip)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return out.toByteArray();
        }
    }

    private File file(String name, byte[] data) throws IOException {
        File f = new File(getCacheDir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
        return f;
    }

    private static char color(int c) {
        final int r = Color.red(c) >> 6, g = Color.green(c) >> 6, b = Color.blue(c) >> 6;  // (0 to 3)
        final int i = Arrays.asList("300", "030", "003", "333", "330", "303", "000").indexOf("" + r + g + b);
        return i < 0 ? '?' : "RGBWYMK".charAt(i);
    }

    private static String quarters(Bitmap b) {
        if (b == null) return "none";
        final int w = b.getWidth(), h = b.getHeight();
        return "" + color(b.getPixel(w / 4, h / 4)) + color(b.getPixel(w * 3 / 4, h / 4)) + color(b.getPixel(w / 4, h * 3 / 4))
                + color(b.getPixel(w * 3 / 4, h * 3 / 4));
    }

    private <T> T onMain(Callable<T> c) throws Exception {
        FutureTask<T> t = new FutureTask<>(c);
        runOnUiThread(t);
        return t.get();
    }

    private String seen() throws Exception { return onMain(() -> quarters(view.getBitmap())); }

    /** It is seen within a second (it takes a frame or two after an event). */
    private String expect(String quarters) throws Exception {
        String now = "";
        for (int i = 0; i < 50; i++, Thread.sleep(20)) if ((now = seen()).equals(quarters)) return now;
        return "not " + quarters + " but " + now;
    }

    private static boolean near(long value, long wanted, long by) { return Math.abs(value - wanted) <= by; }
    private static String near(String what, long value, long wanted, long by) {
        return near(value, wanted, by) ? what : what + " " + value + " instead of " + wanted;
    }

    // ---- films

    private String film(int clip) throws Exception {
        Player p = open(clip);
        p.setSurface(surface);
        p.prepareAsync();
        p.await("prepared");
        StringBuilder s = new StringBuilder(p.getVideoWidth() + "x" + p.getVideoHeight() + " ");
        s.append(near("3 s", p.getDuration(), 3000, 60)).append(',');
        for (MediaPlayer.TrackInfo t : p.getTrackInfo()) s.append(' ').append(t.getTrackType()).append(' ').append(t.getLanguage());
        final long start = SystemClock.uptimeMillis();
        p.start();
        p.await("info 3");
        StringBuilder pictures = new StringBuilder();
        for (String last = ""; !p.had("complete"); Thread.sleep(30)) {
            String now = seen();
            if (!now.equals(last)) pictures.append(' ').append(now);
            last = now;
        }
        s.append(near("; played", p.await("complete") - start, 3000, 400)).append(pictures).append("; ");
        s.append(p.isPlaying()).append(near(" at its end", p.getCurrentPosition(), p.getDuration(), 60));
        p.start();  // again, from the beginning
        Thread.sleep(300);
        s.append(p.getCurrentPosition() < 1000 ? "; again " : "; not again ").append(expect("" + pictures.toString().trim().split(" ")[0]));
        p.release();
        return s + " " + p.events();
    }

    private String tracks() throws Exception {
        Player p = prepared(R.raw.film_two);
        String s = p.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO) + " " + p.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
        p.selectTrack(2);
        s += ", then " + p.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO);
        p.start();
        Thread.sleep(500);
        p.selectTrack(1);
        Thread.sleep(300);
        s += ", then " + p.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) + (p.getCurrentPosition() > 600 ? ", plays on" : ", stands still");
        p.await("complete");
        p.release();
        return s;
    }

    private String seeks() throws Exception {
        StringBuilder s = new StringBuilder();
        for (int clip : new int[] {R.raw.film, R.raw.film_two, R.raw.film_turned}) {
            Player p = prepared(clip);
            final int[][] places = {{1500, MediaPlayer.SEEK_PREVIOUS_SYNC, 1000}, {1500, MediaPlayer.SEEK_NEXT_SYNC, 2000},
                    {1400, MediaPlayer.SEEK_CLOSEST_SYNC, 1000}, {1600, MediaPlayer.SEEK_CLOSEST_SYNC, 2000}, {1520, MediaPlayer.SEEK_CLOSEST, 1520},
                    {200, MediaPlayer.SEEK_CLOSEST, 200}};
            for (int[] place : places) {  // (not started: a seek shows its frame all the same)
                p.seekTo(place[0], place[1]);
                p.await("sought");
                s.append(near(" ok", p.getCurrentPosition(), place[2], 50)).append(' ').append(expect(place[2] < 1000 ? (clip == R.raw.film_turned ? "BRWG" : "RGBW") : place[2] < 2000 ? "YYYY" : "MMMM"));
            }
            p.start();
            Thread.sleep(200);
            p.seekTo(2200, MediaPlayer.SEEK_CLOSEST);
            final long at = p.await("sought");
            s.append(near(" goes on", p.await("complete") - at, 800, 400)).append(p.isPlaying() ? " playing;" : ";");
            p.release();
        }
        return s.toString().trim();
    }

    /** What is asked for last counts; the position is that at once. */
    private String twoSeeks() throws Exception {
        Player p = prepared(R.raw.film_two);
        for (int ms : new int[] {500, 1500, 2500, 700, 2300}) p.seekTo(ms, MediaPlayer.SEEK_CLOSEST);
        String s = near("at once", p.getCurrentPosition(), 2300, 1);
        Thread.sleep(700);
        s += near(", later", p.getCurrentPosition(), 2300, 50) + " " + expect("MMMM") + " " + Collections.frequency(p.events(), "sought");
        p.release();
        return s;
    }

    // ---- one after another, loops, speed

    /** Two songs of a second each. */
    private String next() throws Exception {
        Player a = open(R.raw.tone_a), b = open(R.raw.tone_b);
        a.prepare();
        b.prepare();
        a.setNextMediaPlayer(b);
        final long start = SystemClock.uptimeMillis();
        a.start();
        final long change = a.await("complete");
        final long second = b.await("info " + MediaPlayer.MEDIA_INFO_STARTED_AS_NEXT);
        String s = near("changed", change - start, 1000, 250) + near(", at once", second - change, 0, 50) + " " + a.isPlaying() + b.isPlaying();
        s += near(", ended", b.await("complete") - change, 1000, 200);
        // One that isn't to follow any more doesn't.
        a.start();
        Thread.sleep(300);
        a.setNextMediaPlayer(b);
        Thread.sleep(200);
        a.setNextMediaPlayer(null);
        a.await("complete");
        Thread.sleep(300);
        s += b.isPlaying() ? ", played" : ", silent";
        a.release();
        try {
            b.setNextMediaPlayer(a);
        } catch (IllegalStateException e) {
            s += ", " + e.getMessage();
        }
        b.release();
        return s;
    }

    private String loop() throws Exception {
        Player p = open(R.raw.tone_a);
        p.prepare();
        p.setLooping(true);
        final long start = SystemClock.uptimeMillis();
        p.start();
        int rounds = 0, last = 0, most = 0;
        while (SystemClock.uptimeMillis() - start < 2500) {
            final int now = p.getCurrentPosition();
            if (now < last - 500) rounds++;
            most = Math.max(most, now);
            last = now;
            Thread.sleep(20);
        }
        String s = "rounds " + rounds + (most <= p.getDuration() ? "" : ", past its end " + most) + (p.had("complete") ? ", complete" : "");
        p.setLooping(false);
        s += near(", then ended", p.await("complete") - start, 3000, 300);
        p.release();
        // A film.
        p = prepared(R.raw.film_two);
        p.setLooping(true);
        p.seekTo(2500, MediaPlayer.SEEK_CLOSEST);
        p.await("sought");
        p.start();
        s += "; film " + expect("MMMM") + " " + expect("RGBW") + (p.getCurrentPosition() < 1200 ? "" : ", its place " + p.getCurrentPosition());
        p.release();
        return s;
    }

    private String speed() throws Exception {
        String s = "";
        for (int clip : new int[] {R.raw.film, R.raw.film_turned}) {
            Player p = prepared(clip);
            final long start = SystemClock.uptimeMillis();
            p.setPlaybackParams(new PlaybackParams().setSpeed(2f).setPitch(1f));  // (that starts it)
            s += p.isPlaying() + near(" half as long", p.await("complete") - start, 1500, 350);
            p.start();
            Thread.sleep(300);
            p.setPlaybackParams(new PlaybackParams().setSpeed(0f));
            final int at = p.getCurrentPosition();
            Thread.sleep(200);
            s += " " + p.isPlaying() + near(" stands", p.getCurrentPosition(), at, 60) + " " + p.getPlaybackParams().getSpeed() + "; ";
            p.release();
        }
        return s;
    }

    // ---- where it comes from

    private static class Source extends MediaDataSource {
        final byte[] data;
        final int fails;  // from there on
        volatile int closed;

        Source(byte[] data, int fails) {
            this.data = data;
            this.fails = fails;
        }
        @Override public int readAt(long position, byte[] buffer, int offset, int size) throws IOException {
            if (position + size > fails) throw new IOException("broken");
            if (position >= data.length) return -1;
            final int n = (int) Math.min(size, data.length - position);
            System.arraycopy(data, (int) position, buffer, offset, n);
            return n;
        }
        @Override public long getSize() { return data.length; }
        @Override public void close() { closed++; }
    }

    private String appSource() throws Exception {
        StringBuilder s = new StringBuilder();
        for (int clip : new int[] {R.raw.film, R.raw.film_two, R.raw.film_turned, R.raw.tone_a, R.raw.tone_b}) {
            Source source = new Source(raw(clip), Integer.MAX_VALUE);
            Player p = new Player();
            p.setDataSource(source);
            p.setSurface(surface);
            p.prepare();
            final int length = p.getDuration();
            p.start();
            final long start = SystemClock.uptimeMillis();
            s.append(near(p.getVideoWidth() + "x" + p.getVideoHeight(), p.await("complete") - start, length, 400));
            final int before = source.closed;
            p.release();
            Thread.sleep(50);
            s.append(" closed ").append(before).append(source.closed).append("; ");
        }
        return s.toString();
    }

    private String brokenSource() throws Exception {
        Source source = new Source(raw(R.raw.film_two), 100);
        Player p = new Player();
        p.setDataSource(source);
        String s;
        try {
            p.prepare();
            s = "prepared";
        } catch (IOException e) {
            s = e.getMessage();
        }
        p.release();
        return s;
    }

    private String network() throws Exception {
        StringBuilder s = new StringBuilder();
        final int[] clips = {R.raw.film, R.raw.film_two, R.raw.film_turned};
        final String[] names = {"film.webm", "film.mkv", "film.mp4"};
        for (int i = 0; i < clips.length; i++) {
            File f = file(names[i], raw(clips[i]));
            try (Server server = new Server(f, names[i], 0, 0)) {
                Player p = new Player();
                p.setSurface(surface);
                p.setDataSource(this, Uri.parse(server.url()), Collections.singletonMap("X-Test", "yes"));
                p.prepareAsync();
                p.await("prepared");
                final long start = SystemClock.uptimeMillis();
                p.start();
                s.append(server.header).append(' ').append(p.getVideoWidth()).append('x').append(p.getVideoHeight());
                s.append(near(" 3 s", p.getDuration(), 3000, 60));
                s.append(near(" played", p.await("complete") - start, 3000, 400)).append("; ");
                p.release();
            }
        }
        return s.toString();
    }

    /** Nothing more comes for a while, when most of the film is there. (Of films that have their index in front.) */
    private String runsDry() throws Exception {
        StringBuilder s = new StringBuilder();
        for (int clip : new int[] {R.raw.film_two, R.raw.film_turned}) {
            File f = file("film", raw(clip));
            try (Server server = new Server(f, "film.mkv", (int) f.length() * 3 / 4, 4000)) {
                Player p = new Player();
                p.setSurface(surface);
                p.setDataSource(server.url());
                p.prepareAsync();
                final long begin = SystemClock.uptimeMillis();
                s.append(near("ready", p.await("prepared") - begin, 200, 400));
                p.start();
                p.await("info " + MediaPlayer.MEDIA_INFO_BUFFERING_START);
                Thread.sleep(300);
                final int at = p.getCurrentPosition();
                Thread.sleep(300);
                s.append(near(" waits", p.getCurrentPosition(), at, 0)).append(near(" there", at, 2100, 400)).append(' ').append(p.isPlaying());
                final long end = p.await("info " + MediaPlayer.MEDIA_INFO_BUFFERING_END);
                s.append(near(", goes on", end - begin, 4000, 600)).append(near(" to its end", p.await("complete") - end, 3000 - at, 400)).append("; ");
                p.release();
            }
        }
        return s.toString();
    }

    private String notFound() throws Exception {
        StringBuilder s = new StringBuilder();
        for (String name : new String[] {"film.mkv", "film.mp4"}) {
            try (Server server = new Server(null, name, 0, 0)) {
                Player p = new Player();
                p.setDataSource(server.url());
                p.prepareAsync();
                p.await("error");
                Thread.sleep(50);
                s.append(p.events());
                p.release();
            }
        }
        return s.toString();
    }

    /** Subtitles of a file of their own. */
    private String words() throws Exception {
        Player p = prepared(R.raw.film_two);
        final int tracks = onMain(() -> {  // (they want a looper)
            p.addTimedTextSource(file("words.srt", raw(R.raw.words)).getPath(), MediaPlayer.MEDIA_MIMETYPE_TEXT_SUBRIP);
            final int n = p.getTrackInfo().length;
            p.selectTrack(n - 1);
            return n;
        });
        final long start = SystemClock.uptimeMillis();
        p.start();
        String s = tracks + " tracks, type " + p.getTrackInfo()[tracks - 1].getTrackType();
        s += near(", first", p.await("text first line") - start, 300, 250);
        s += near(", second", p.await("text second/line") - start, 1200, 250);
        p.await("complete");
        p.release();
        return s;
    }

    // ---- what goes wrong

    private interface Call { void on(Player p) throws Exception; }

    private static String thrown(Player p, Call c) {
        try {
            c.on(p);
            return "none";
        } catch (Exception e) {
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : " " + e.getMessage());
        }
    }

    private String wrongTimes() throws Exception {
        StringBuilder s = new StringBuilder();
        Player p = new Player();
        s.append(p.getCurrentPosition()).append(p.isPlaying()).append(p.getVideoWidth()).append(' ');
        p.await("error");
        s.append(thrown(p, MediaPlayer::prepare)).append(", ");
        p.reset();
        s.append(p.getDuration());
        p.await("error");
        p.reset();
        p.start();
        p.await("error");
        try (AssetFileDescriptor fd = getResources().openRawResourceFd(R.raw.tone_a)) {
            p.reset();
            p.setDataSource(fd);
            s.append(", twice ").append(thrown(p, q -> q.setDataSource(fd)));
        }
        s.append(", unprepared ").append(p.getCurrentPosition());
        p.prepare();
        s.append(", twice ").append(thrown(p, MediaPlayer::prepare));
        p.handles = false;  // the error is an end, too, then
        p.stop();
        p.start();
        p.await("error");
        p.await("complete");
        s.append(' ').append(p.events());
        p.release();
        s.append(", released ").append(thrown(p, MediaPlayer::start)).append(' ').append(thrown(p, MediaPlayer::getCurrentPosition))
                .append(' ').append(thrown(p, MediaPlayer::reset));
        return s.toString();
    }

    private String errors() throws Exception {
        File junk = file("junk.mp4", new byte[5000]), empty = file("empty.mp3", new byte[0]);
        File cut = file("cut.mkv", Arrays.copyOf(raw(R.raw.film_two), 300));
        StringBuilder s = new StringBuilder();
        for (File f : new File[] {junk, empty, cut}) {
            Player p = new Player();
            s.append(thrown(p, q -> {
                q.setDataSource(f.getPath());
                q.prepare();
            }));
            p.reset();
            if (f == junk) {
                p.setDataSource(f.getPath());
                p.prepareAsync();
                p.await("error");
                s.append(' ').append(p.events());
            }
            s.append("; ");
            p.release();
        }
        s.append(thrown(new Player(), q -> q.setDataSource("/no/such/file.mp3")));
        return s.toString();
    }

    // ---- MediaMetadataRetriever

    private String frames() throws Exception {
        StringBuilder s = new StringBuilder();
        for (int clip : new int[] {R.raw.film, R.raw.film_two, R.raw.film_turned}) {
            for (boolean app : new boolean[] {false, true}) {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                if (app) {
                    r.setDataSource(new Source(raw(clip), Integer.MAX_VALUE));
                } else {
                    try (FileInputStream in = new FileInputStream(file("film", raw(clip)))) {
                        r.setDataSource(in.getFD());
                    }
                }
                if (!app) {
                    for (int key : new int[] {MediaMetadataRetriever.METADATA_KEY_MIMETYPE, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH,
                            MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION,
                            MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO, MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT}) {
                        s.append(r.extractMetadata(key)).append(' ');
                    }
                    s.append(near("3 s", Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)), 3000, 60)).append(' ');
                }
                Bitmap b = r.getFrameAtTime(200000, MediaMetadataRetriever.OPTION_CLOSEST);
                s.append(b.getWidth()).append('x').append(b.getHeight()).append(' ').append(quarters(b)).append(' ');
                s.append(quarters(r.getFrameAtTime(1600000, MediaMetadataRetriever.OPTION_CLOSEST))).append(' ');
                s.append(quarters(r.getFrameAtTime(1600000, MediaMetadataRetriever.OPTION_NEXT_SYNC))).append(' ');
                b = r.getScaledFrameAtTime(2500000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 100, 100);
                s.append(b.getWidth()).append('x').append(b.getHeight()).append(' ').append(quarters(b));
                if (!app && clip == R.raw.film_turned) s.append(' ').append(quarters(r.getFrameAtIndex(30))).append(' ').append(r.getFramesAtIndex(20, 10).size());
                s.append("; ");
                r.release();
            }
        }
        return s.toString();
    }

    private String image() throws Exception {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        r.setDataSource(file("picture.heic", raw(R.raw.picture)).getPath());
        String s = "";
        for (int key : new int[] {MediaMetadataRetriever.METADATA_KEY_MIMETYPE, MediaMetadataRetriever.METADATA_KEY_HAS_IMAGE,
                MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO, MediaMetadataRetriever.METADATA_KEY_IMAGE_COUNT, MediaMetadataRetriever.METADATA_KEY_IMAGE_WIDTH,
                MediaMetadataRetriever.METADATA_KEY_IMAGE_HEIGHT}) {
            s += r.extractMetadata(key) + " ";
        }
        Bitmap b = r.getPrimaryImage();
        s += b.getWidth() + "x" + b.getHeight() + " " + quarters(b);
        r.release();
        return s;
    }
}
