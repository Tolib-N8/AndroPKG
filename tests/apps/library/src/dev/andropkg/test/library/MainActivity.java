package dev.andropkg.test.library;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The media library as gallery and music apps use it: pending items, the trash, favorites, the
 * requests that ask the user (MediaStore.createDeleteRequest ...), changes to many items, scans,
 * thumbnails and covers.
 */
public class MainActivity extends Activity {
    private static final String TAG = "LibraryTest", DIR = "Pictures/AndropkgLibraryTest/";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    private final BlockingQueue<String> results = new LinkedBlockingQueue<>();
    private ContentResolver resolver;

    private interface Step { String run() throws Exception; }

    private void step(String name, Step s) {
        String line;
        try {
            line = s.run();
        } catch (Throwable t) {
            Log.w(TAG, name, t);
            line = t.toString();
        }
        Log.i(TAG, "[library] " + name + ": " + line);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView v = new TextView(this);
        v.setText("media library");
        setContentView(v);
        resolver = getContentResolver();
        new Thread(this::run, "test").start();
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        results.add(result + " " + (data != null));
    }

    private Uri image(String name, int color, boolean publish) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/png");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, DIR);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri u = resolver.insert(IMAGES, v);
        Bitmap b = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888);
        b.eraseColor(color);
        try (OutputStream out = resolver.openOutputStream(u)) { b.compress(Bitmap.CompressFormat.PNG, 100, out); }
        if (publish) publish(u);
        return u;
    }

    private int publish(Uri u) {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        return resolver.update(u, v, null, null);
    }

    /** The test's images as a gallery lists them. */
    private String list(int trashed, int favorite) {
        Bundle q = new Bundle();
        q.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.MediaColumns.RELATIVE_PATH + "=?");
        q.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, new String[] {DIR});
        q.putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.MediaColumns.DISPLAY_NAME);
        if (trashed >= 0) q.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, trashed);
        if (favorite >= 0) q.putInt(MediaStore.QUERY_ARG_MATCH_FAVORITE, favorite);
        StringBuilder s = new StringBuilder("[");
        try (Cursor c = resolver.query(IMAGES, new String[] {MediaStore.MediaColumns.DISPLAY_NAME}, q, null)) {
            while (c.moveToNext()) s.append(s.length() > 1 ? " " : "").append(c.getString(0));
        }
        return s.append("]").toString();
    }

    private String list() { return list(-1, -1); }

    private String columns(Uri u, String... columns) {
        try (Cursor c = resolver.query(u, columns, null, null, null)) {
            if (!c.moveToFirst()) return "gone";
            StringBuilder s = new StringBuilder();
            for (int i = 0; i < columns.length; i++) s.append(i > 0 ? " " : "").append(c.getString(i));
            return s.toString();
        }
    }

    private String ask(PendingIntent request) throws Exception {
        runOnUiThread(() -> {
            try {
                startIntentSenderForResult(request.getIntentSender(), 1, null, 0, 0, 0);
            } catch (Exception e) {
                results.add(e.toString());
            }
        });
        return results.poll(10, TimeUnit.SECONDS);
    }

    private static String near(Bitmap b, int color) {
        int p = b.getPixel(b.getWidth() / 2, b.getHeight() / 2);
        boolean close = Math.abs(Color.red(p) - Color.red(color)) < 60 && Math.abs(Color.green(p) - Color.green(color)) < 60
                && Math.abs(Color.blue(p) - Color.blue(color)) < 60;
        return b.getWidth() + "x" + b.getHeight() + " " + (close ? "true" : Integer.toHexString(p));
    }

    private byte[] asset(String name) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = getAssets().open(name)) {
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        }
        return out.toByteArray();
    }

    private static void frame(ByteArrayOutputStream out, String id, byte[] data) {
        byte[] head = {(byte) id.charAt(0), (byte) id.charAt(1), (byte) id.charAt(2), (byte) id.charAt(3),
                (byte) (data.length >> 24), (byte) (data.length >> 16), (byte) (data.length >> 8), (byte) data.length, 0, 0};
        out.write(head, 0, 10);
        out.write(data, 0, data.length);
    }

    /** The tone with a title, an album and a cover (ID3v2.3). */
    private byte[] song() throws IOException {
        ByteArrayOutputStream frames = new ByteArrayOutputStream(), cover = new ByteArrayOutputStream();
        frame(frames, "TIT2", "\0Library tone".getBytes("ISO-8859-1"));
        frame(frames, "TALB", "\0Library album".getBytes("ISO-8859-1"));
        frame(frames, "TPE1", "\0Library artist".getBytes("ISO-8859-1"));
        cover.write("\0image/jpeg\0\3\0".getBytes("ISO-8859-1"));
        Bitmap b = Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.GREEN);
        b.compress(Bitmap.CompressFormat.JPEG, 95, cover);
        frame(frames, "APIC", cover.toByteArray());
        int n = frames.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {'I', 'D', '3', 3, 0, 0, (byte) (n >> 21 & 127), (byte) (n >> 14 & 127), (byte) (n >> 7 & 127), (byte) (n & 127)});
        frames.writeTo(out);
        out.write(asset("tone.mp3.bin"));
        return out.toByteArray();
    }

    private void run() {
        File root = Environment.getExternalStorageDirectory(), dir = new File(root, DIR);
        File song = new File(root, "Music/andropkg-library-test.mp3");
        resolver.delete(IMAGES, MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[] {DIR});  // (an earlier run's)
        Uri[] u = new Uri[3];
        BlockingQueue<Uri> seen = new LinkedBlockingQueue<>();
        HandlerThread watcher = new HandlerThread("watcher");
        watcher.start();
        ContentObserver observer = new ContentObserver(new Handler(watcher.getLooper())) {
            @Override public void onChange(boolean self, Uri uri) { seen.add(uri); }
        };
        resolver.registerContentObserver(IMAGES, true, observer);

        step("pending", () -> {
            u[0] = image("a.png", Color.RED, false);
            String before = list() + " " + columns(u[0], "is_pending", "_display_name");
            int n = publish(u[0]);
            return before + "; " + n + " " + list() + " " + columns(u[0], "is_pending", "width", "height");
        });
        step("observed", () -> {
            Uri first = seen.poll(5, TimeUnit.SECONDS);
            return first != null && ContentUris.parseId(first) == ContentUris.parseId(u[0]) ? "yes" : "no: " + first;
        });
        step("many", () -> {
            u[1] = image("b.png", Color.GREEN, true);
            u[2] = image("c.png", Color.BLUE, true);
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.TITLE, "renamed");
            int n = resolver.update(IMAGES, v, "_display_name IN (?,?) AND relative_path=?", new String[] {"b.png", "c.png", DIR});
            return list() + " " + n + " " + columns(u[0], "title") + " " + columns(u[2], "title");
        });
        step("renamed", () -> {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "d.png");
            int n = resolver.update(u[2], v, null, null);
            return n + " " + list() + " " + new File(dir, "d.png").isFile() + new File(dir, "c.png").isFile();
        });
        step("not an item", () -> {
            try {
                return "" + MediaStore.createDeleteRequest(resolver, Collections.singletonList(IMAGES));
            } catch (IllegalArgumentException e) {
                return "refused";
            }
        });
        Collection<Uri> two = Arrays.asList(u[0], u[1]);
        step("write", () -> ask(MediaStore.createWriteRequest(resolver, two)));
        step("trash", () -> {
            String answer = ask(MediaStore.createTrashRequest(resolver, two, true));
            String[] files = dir.list();
            Arrays.sort(files);
            long days = (Long.parseLong(columns(u[0], "date_expires")) - System.currentTimeMillis() / 1000 + 3600) / 86400;
            return answer + " " + list() + " " + list(MediaStore.MATCH_ONLY, -1) + " " + list(MediaStore.MATCH_INCLUDE, -1) + " "
                    + files[0].replaceAll("\\d+", "N") + " " + columns(u[0], "is_trashed", "mime_type", "width") + " " + days + " days";
        });
        step("restored", () -> ask(MediaStore.createTrashRequest(resolver, two, false)) + " " + list() + " "
                + list(MediaStore.MATCH_ONLY, -1) + " " + new File(dir, "a.png").isFile() + " " + columns(u[0], "is_trashed", "date_expires"));
        step("favorite", () -> {
            String answer = ask(MediaStore.createFavoriteRequest(resolver, Collections.singletonList(u[1]), true));
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "e.png");
            resolver.update(u[1], v, null, null);  // (stays one)
            String now = list(-1, MediaStore.MATCH_ONLY) + " " + columns(u[1], "is_favorite") + " " + columns(u[0], "is_favorite");
            return answer + " " + now + "; " + ask(MediaStore.createFavoriteRequest(resolver, Collections.singletonList(u[1]), false))
                    + " " + list(-1, MediaStore.MATCH_ONLY);
        });
        step("not deleted", () -> ask(MediaStore.createDeleteRequest(resolver, two)) + " " + list());
        step("deleted", () -> {
            seen.clear();
            String answer = ask(MediaStore.createDeleteRequest(resolver, two));
            return answer + " " + list() + " " + columns(u[0], "_id") + " " + Arrays.toString(dir.list()) + " " + (seen.poll(5, TimeUnit.SECONDS) != null);
        });
        step("scanned", () -> {
            File f = new File(dir, "f.png");
            Files.copy(new File(dir, "d.png").toPath(), f.toPath());
            Uri[] scanned = new Uri[1];
            CountDownLatch done = new CountDownLatch(1);
            MediaScannerConnection.scanFile(this, new String[] {f.getPath()}, null, (path, uri) -> {
                scanned[0] = uri;
                done.countDown();
            });
            done.await(5, TimeUnit.SECONDS);
            return columns(scanned[0], "_display_name") + " " + list();
        });
        step("picture", () -> near(resolver.loadThumbnail(u[2], new Size(32, 32), null), Color.BLUE));
        step("video", () -> {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, "andropkg-library-test.mp4");
            v.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
            Uri video = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            try (OutputStream out = resolver.openOutputStream(video)) { out.write(asset("magenta.mp4.bin")); }
            try {
                Bitmap b = resolver.loadThumbnail(video, new Size(96, 96), null);
                Bitmap old = MediaStore.Video.Thumbnails.getThumbnail(resolver, ContentUris.parseId(video), MediaStore.Video.Thumbnails.MINI_KIND, null);
                return near(b, Color.MAGENTA) + " " + near(old, Color.MAGENTA).endsWith("true");
            } finally {
                resolver.delete(video, null, null);
            }
        });
        step("cover", () -> {
            song.getParentFile().mkdirs();
            Files.write(song.toPath(), song());
            try {
                BlockingQueue<Uri> scanned = new LinkedBlockingQueue<>();
                MediaScannerConnection.scanFile(this, new String[] {song.getPath()}, null, (path, uri) -> scanned.add(uri));
                Uri item = scanned.poll(5, TimeUnit.SECONDS);
                long album = Long.parseLong(columns(item, "album_id"));
                Bitmap b = resolver.loadThumbnail(ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, album), new Size(64, 64), null);
                Bitmap art;
                try (InputStream in = resolver.openInputStream(ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), album))) {
                    art = android.graphics.BitmapFactory.decodeStream(in);
                }
                return columns(item, "title", "album", "artist") + " " + near(b, Color.GREEN) + " " + near(art, Color.GREEN) + " "
                        + near(resolver.loadThumbnail(item, new Size(64, 64), null), Color.GREEN);
            } finally {
                song.delete();
                MediaScannerConnection.scanFile(this, new String[] {song.getPath()}, null, null);
            }
        });
        step("cleaned", () -> {
            int n = resolver.delete(IMAGES, MediaStore.MediaColumns.RELATIVE_PATH + "=?", new String[] {DIR});
            return n + " " + list() + " " + dir.list().length + " " + dir.delete();
        });
        resolver.unregisterContentObserver(observer);
        watcher.quit();
        Log.i(TAG, "[library] done");
        runOnUiThread(this::finish);
    }
}
