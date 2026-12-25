package dev.andropkg.system;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteQueryBuilder;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "media" content provider (MediaStore): an index of shared storage (/storage/emulated/0,
 * the iOS app's Documents) in an in-memory SQLite database, built on first use and on
 * MediaStore scan requests. Audio tags come from MediaMetadataRetriever (AVFoundation),
 * image sizes from BitmapFactory. Apps query it with their own projections, selections and
 * sort orders, through views shaped like MediaStore's tables:
 *   content://media/<volume>/{file, audio/media, audio/albums, audio/artists, audio/genres,
 *                              audio/playlists, images/media, video/media, downloads}[/<id>]
 * The volume "internal" has Android's own sounds (tools/system_sounds.py), nothing else.
 * A playlist is a file (.m3u) next to the music, as on Android.
 */
final class MediaStoreProvider {
    static final String AUTHORITY = "media";
    private static volatile MediaStoreProvider instance;
    static MediaStoreProvider instance() { return instance; }

    MediaStoreProvider() { instance = this; }

    private static final String TAG = "andropkg";
    private static final String ROOT = StorageManagerImpl.PRIMARY, SYSTEM = "/system";
    private static final File SOUNDS = new File(SYSTEM, "media/audio");  // ringtones/, notifications/, alarms/, ui/
    private static final int TYPE_NONE = 0, TYPE_IMAGE = 1, TYPE_AUDIO = 2, TYPE_VIDEO = 3, TYPE_PLAYLIST = 4;

    private SQLiteDatabase db;
    private long generation;
    private long scannedAt;

    // ---- index ---------------------------------------------------------------------------------
    private synchronized SQLiteDatabase db() {
        if (db == null) {
            db = SQLiteDatabase.create(null);
            db.execSQL("CREATE TABLE files (_id INTEGER PRIMARY KEY, _data TEXT UNIQUE, _display_name TEXT,"
                    + " _size INTEGER, mime_type TEXT, media_type INTEGER, title TEXT, title_key TEXT, title_resource_uri TEXT,"
                    + " date_added INTEGER, date_modified INTEGER, datetaken INTEGER, relative_path TEXT, bucket_id INTEGER,"
                    + " bucket_display_name TEXT, volume_name TEXT DEFAULT 'external_primary', is_music INTEGER DEFAULT 0,"
                    + " is_alarm INTEGER DEFAULT 0, is_notification INTEGER DEFAULT 0, is_ringtone INTEGER DEFAULT 0,"
                    + " is_podcast INTEGER DEFAULT 0, is_audiobook INTEGER DEFAULT 0, is_recording INTEGER DEFAULT 0,"
                    + " is_pending INTEGER DEFAULT 0, is_trashed INTEGER DEFAULT 0, is_favorite INTEGER DEFAULT 0,"
                    + " is_download INTEGER DEFAULT 0, is_drm INTEGER DEFAULT 0, artist TEXT, artist_id INTEGER, artist_key TEXT,"
                    + " album TEXT, album_id INTEGER, album_key TEXT, album_artist TEXT, composer TEXT, author TEXT, writer TEXT,"
                    + " genre TEXT, genre_id INTEGER, genre_key TEXT, compilation TEXT, num_tracks INTEGER, track INTEGER,"
                    + " cd_track_number TEXT, disc_number TEXT, year INTEGER, duration INTEGER, bookmark INTEGER,"
                    + " bitrate INTEGER, samplerate INTEGER, bits_per_sample INTEGER, width INTEGER, height INTEGER,"
                    + " resolution TEXT, orientation INTEGER DEFAULT 0, capture_framerate REAL, color_standard INTEGER,"
                    + " color_transfer INTEGER, color_range INTEGER, description TEXT, exposure_time TEXT, f_number TEXT,"
                    + " iso INTEGER, scene_capture_type INTEGER, latitude REAL, longitude REAL, category TEXT, tags TEXT,"
                    + " language TEXT, isprivate INTEGER, mini_thumb_magic INTEGER, picasa_id TEXT, document_id TEXT,"
                    + " instance_id TEXT, original_document_id TEXT, xmp BLOB, download_uri TEXT, referer_uri TEXT,"
                    + " parent INTEGER, format INTEGER, storage_id INTEGER, _special_format INTEGER DEFAULT 0,"
                    + " owner_package_name TEXT, generation_added INTEGER, generation_modified INTEGER, date_expires INTEGER)");
            db.execSQL("CREATE VIEW audio_media AS SELECT *, _id AS audio_id FROM files WHERE media_type=2");
            db.execSQL("CREATE VIEW images_media AS SELECT * FROM files WHERE media_type=1");
            db.execSQL("CREATE VIEW video_media AS SELECT * FROM files WHERE media_type=3");
            db.execSQL("CREATE VIEW downloads AS SELECT * FROM files WHERE is_download=1");
            String songs = " FROM files WHERE media_type=2 AND is_trashed=0 AND is_pending=0 AND volume_name<>'internal'";
            db.execSQL("CREATE VIEW albums AS SELECT album_id AS _id, album_id, album, album_key,"
                    + " COALESCE(album_artist, artist) AS artist, artist_id, artist_key, COUNT(*) AS numsongs,"
                    + " COUNT(*) AS numsongs_by_artist, MIN(year) AS minyear, MAX(year) AS maxyear,"
                    + " MIN(year) AS first_year, MAX(year) AS last_year, NULL AS album_art" + songs + " GROUP BY album_id");
            db.execSQL("CREATE VIEW artists AS SELECT artist_id AS _id, artist, artist_key,"
                    + " COUNT(DISTINCT album_id) AS number_of_albums, COUNT(*) AS number_of_tracks" + songs + " GROUP BY artist_id");
            db.execSQL("CREATE VIEW genres AS SELECT genre_id AS _id, genre AS name" + songs
                    + " AND genre IS NOT NULL GROUP BY genre_id");
            db.execSQL("CREATE VIEW playlists AS SELECT *, title AS name FROM files WHERE media_type=4");
            db.execSQL("CREATE TABLE songs (_id INTEGER PRIMARY KEY AUTOINCREMENT, playlist_id INTEGER, path TEXT, play_order INTEGER)");
            db.execSQL("CREATE VIEW playlist_members AS SELECT s._id AS _id, f._id AS audio_id, s.playlist_id AS playlist_id,"
                    + " s.play_order AS play_order, f.* FROM songs s JOIN files f ON f._data=s.path"
                    + " WHERE f.is_trashed=0 AND f.is_pending=0");
            scan();
        }
        return db;
    }

    /** (Re)indexes shared storage; keeps ids of files already known. */
    private synchronized void scan() {
        long t0 = System.currentTimeMillis();
        List<File> found = new ArrayList<>();
        walk(new File(ROOT), found, 0);
        walk(SOUNDS, found, 1);
        found.removeIf(f -> expires(f) > 0 && expires(f) < System.currentTimeMillis() / 1000 && f.delete());
        generation++;
        db.beginTransaction();
        try {
            for (File f : found) index(f);
            List<String> gone = new ArrayList<>();
            try (Cursor c = db.rawQuery("SELECT _data FROM files", null)) {
                while (c.moveToNext()) if (!new File(c.getString(0)).exists()) gone.add(c.getString(0));
            }
            for (String p : gone) removed(new File(p));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        scannedAt = System.currentTimeMillis();
        Log.i(TAG, "media store: " + found.size() + " files indexed in " + (scannedAt - t0) + " ms");
    }

    private static void walk(File dir, List<File> out, int depth) {
        File[] list = dir.listFiles();
        if (list == null || depth > 12) return;
        for (File f : list) {
            String name = f.getName();
            if (name.startsWith(".") && !TRASHED.matcher(name).matches()) continue;
            if (f.isDirectory()) {
                if (depth == 0 && name.equals("Android")) continue;  // app-private trees
                if (new File(f, ".nomedia").exists()) continue;
                walk(f, out, depth + 1);
            } else if (mediaType(mime(name)) != TYPE_NONE || dir.getName().equals("Download") && depth == 1) {
                out.add(f);
            }
        }
    }

    // ---- the trash and favorites ----

    /** Android's names for what is in the trash, which is gone at that time (in seconds). */
    private static final Pattern TRASHED = Pattern.compile("[.]trashed-(\\d{1,12})-(.+)");
    private static final long TRASH_SECONDS = 30 * 24 * 3600;
    /** Paths in shared storage, one per line. (Android has them in its database, which is made anew here.) */
    private static final File FAVORITES = new File(ROOT, "Android/.favorites");

    private static long expires(File f) {
        Matcher m = TRASHED.matcher(f.getName());
        return m.matches() ? Long.parseLong(m.group(1)) : 0;
    }

    /** The name that the user knows. */
    private static String displayName(File f) {
        Matcher m = TRASHED.matcher(f.getName());
        return m.matches() ? m.group(2) : f.getName();
    }

    private Set<String> favorites;

    private synchronized Set<String> favorites() {
        if (favorites == null) {
            favorites = new LinkedHashSet<>();
            try {
                favorites.addAll(Files.readAllLines(FAVORITES.toPath(), StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {  // (none yet)
            }
        }
        return favorites;
    }

    private void favorite(File from, File to, boolean on) {
        if (from != null && from.equals(to) && isFavorite(from) == on) return;
        boolean changed = from != null && favorites().remove(from.getPath().substring(ROOT.length() + 1));
        if (on && to != null) changed |= favorites().add(to.getPath().substring(ROOT.length() + 1));
        if (!changed) return;
        try {
            FAVORITES.getParentFile().mkdirs();
            Files.write(FAVORITES.toPath(), favorites(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            Log.w(TAG, "media store: favorites not kept", e);
        }
    }

    private boolean isFavorite(File f) {
        return !isSystem(f) && favorites().contains(f.getPath().substring(ROOT.length() + 1));
    }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (ext.equals("m3u") || ext.equals("m3u8")) return PLAYLIST;
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (m == null && ext.equals("opus")) m = "audio/ogg";
        return m;
    }

    private static boolean isSystem(File f) { return f.getPath().startsWith(SYSTEM + "/"); }

    /** One of Android's own sounds: "ringtones", "notifications" or "alarms", the one that comes first. Null: none. */
    static Uri systemSound(String kind) {
        String[] names = new File(SOUNDS, kind).list();
        if (names == null || names.length == 0) return null;
        Arrays.sort(names);
        return android.content.ContentUris.withAppendedId(android.provider.MediaStore.Audio.Media.INTERNAL_CONTENT_URI,
                idOf(new File(SOUNDS, kind + "/" + names[0]).getPath()));
    }

    /** An id that the file has the next time too: apps keep them. (Two files' may be the same: see index.) */
    private static long idOf(String path) {
        long h = 0xcbf29ce484222325L;
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) h = (h ^ (b & 0xff)) * 0x100000001b3L;
        return 1 + ((h ^ h >>> 32) & 0x3fffffff);
    }

    private static int mediaType(String mime) {
        if (mime == null) return TYPE_NONE;
        if (mime.equals(PLAYLIST)) return TYPE_PLAYLIST;
        if (mime.startsWith("audio/")) return TYPE_AUDIO;
        if (mime.startsWith("image/")) return TYPE_IMAGE;
        if (mime.startsWith("video/")) return TYPE_VIDEO;
        return TYPE_NONE;
    }

    /**
     * Indexes a file just written into shared storage (the photo picker's result) and returns
     * its content:// URI, which the app opens as it would any gallery item.
     */
    synchronized android.net.Uri addPicked(File f) {
        if (!f.isFile()) return null;
        SQLiteDatabase d = db();
        generation++;
        index(f);
        try (Cursor c = d.rawQuery("SELECT _id, media_type FROM files WHERE _data=?", new String[] {f.getPath()})) {
            if (!c.moveToFirst()) return null;
            long id = c.getLong(0);
            int type = c.getInt(1);
            android.net.Uri base =
                    type == TYPE_VIDEO ? android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    : type == TYPE_AUDIO ? android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    : type == TYPE_IMAGE ? android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    : android.provider.MediaStore.Files.getContentUri("external");
            return android.content.ContentUris.withAppendedId(base, id);
        }
    }

    /** The file is gone. */
    synchronized void removed(File f) {
        if (db == null) return;
        db.execSQL("DELETE FROM songs WHERE playlist_id IN (SELECT _id FROM files WHERE media_type=4 AND _data=?)", new Object[] {f.getPath()});
        db.delete("files", "_data=?", new String[] {f.getPath()});
    }

    private void index(File f) {
        String path = f.getPath();
        long modified = f.lastModified() / 1000;
        long id = 0;
        try (Cursor c = db.rawQuery("SELECT _id, date_modified, _size FROM files WHERE _data=?", new String[] {path})) {
            if (c.moveToFirst()) {
                if (c.getLong(1) == modified && c.getLong(2) == f.length()) return;  // unchanged
                id = c.getLong(0);  // (apps hold on to it)
            }
        }
        String name = displayName(f);
        String mime = mime(name);
        int type = mediaType(mime);
        String parent = f.getParent(), root = isSystem(f) ? SYSTEM : ROOT;
        String rel = parent.length() > root.length() ? parent.substring(root.length() + 1) + "/" : "";
        ContentValues v = new ContentValues();
        v.put("_data", path);
        v.put("_display_name", name);
        v.put("_size", f.length());
        v.put("mime_type", mime);
        v.put("media_type", type);
        int dot = name.lastIndexOf('.');
        v.put("title", dot > 0 ? name.substring(0, dot) : name);
        v.put("volume_name", isSystem(f) ? "internal" : "external_primary");
        v.put("date_modified", modified);
        v.put("datetaken", f.lastModified());
        v.put("relative_path", rel);
        v.put("bucket_id", parent.toLowerCase(Locale.ROOT).hashCode());
        v.put("bucket_display_name", new File(parent).getName());
        v.put("is_download", rel.startsWith("Download/") ? 1 : 0);
        v.put("generation_modified", generation);
        flags(f, v);
        if (type == TYPE_AUDIO) audioTags(f, v);
        if (type == TYPE_VIDEO) videoTags(f, v);
        if (type == TYPE_IMAGE) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            if (o.outWidth > 0) {
                size(v, o.outWidth, o.outHeight);
                if ("image/jpeg".equals(mime)) photoTags(path, v);
            }
        }
        v.put("title_key", android.provider.MediaStore.Audio.keyFor(v.getAsString("title")));
        if (id != 0) {  // (what the app said about it stays: pending, for one)
            db.update("files", v, "_id=" + id, null);
            if (type == TYPE_PLAYLIST) fill(id, songs(f));
            return;
        }
        v.put("date_added", modified);
        v.put("generation_added", generation);
        for (id = idOf(path); ; id++) {
            try (Cursor c = db.rawQuery("SELECT 1 FROM files WHERE _id=" + id, null)) {
                if (!c.moveToFirst()) break;
            }
        }
        v.put("_id", id);
        db.insert("files", null, v);
        if (type == TYPE_PLAYLIST) fill(id, songs(f));
    }

    // ---- playlists: the paths of songs from where the file lies, one per line ----

    private static final String PLAYLIST = "audio/x-mpegurl";

    /** The songs of a playlist's file. (Whether they are there or not: each keeps its place.) */
    private static List<String> songs(File playlist) {
        List<String> songs = new ArrayList<>();
        try {
            String text = new String(Files.readAllBytes(playlist.toPath()), StandardCharsets.UTF_8);
            for (String line : text.replace("\ufeff", "").split("[\r\n]+")) {
                if (line.trim().isEmpty() || line.startsWith("#")) continue;
                songs.add(playlist.toPath().resolveSibling(line.trim().replace('\\', '/')).normalize().toString());
            }
        } catch (java.io.IOException | java.nio.file.InvalidPathException e) {
            Log.w(TAG, "media store: playlist " + playlist + ": " + e);
        }
        return songs;
    }

    private void fill(long playlist, List<String> songs) {
        db.delete("songs", "playlist_id=" + playlist, null);
        ContentValues v = new ContentValues();
        v.put("playlist_id", playlist);
        for (int i = 0; i < songs.size(); i++) {
            v.put("path", songs.get(i));
            v.put("play_order", i + 1);
            db.insert("songs", null, v);
        }
    }

    private void write(File playlist, List<String> songs) throws java.io.IOException {
        StringBuilder s = new StringBuilder("#EXTM3U\n");
        for (String song : songs) s.append(playlist.toPath().getParent().relativize(new File(song).toPath())).append('\n');
        Files.write(playlist.toPath(), s.toString().getBytes(StandardCharsets.UTF_8));
        generation++;
        index(playlist);
        fill(rowOf(playlist), songs);  // (the file may look the same to index: its size and time)
        changed(playlist, ContentResolver.NOTIFY_UPDATE);
    }

    private long rowOf(File f) {
        try (Cursor c = db.rawQuery("SELECT _id FROM files WHERE _data=?", new String[] {f.getPath()})) {
            return c.moveToFirst() ? c.getLong(0) : -1;
        }
    }

    /** The playlist whose members `uri` names. */
    private File playlistOf(Uri uri) {
        List<String> s = uri.getPathSegments();
        try (Cursor c = db().rawQuery("SELECT _data FROM files WHERE media_type=4 AND _id=" + Long.parseLong(s.get(3)), null)) {
            return c.moveToFirst() ? new File(c.getString(0)) : null;
        }
    }

    /** "play_order" says before which one, counted from 0 (in the lists it is counted from 1). */
    private synchronized Uri addSong(Uri uri, ContentValues values) {
        File playlist = playlistOf(uri);
        Long audio = values == null ? null : values.getAsLong("audio_id");
        String song = null;
        if (audio != null) {
            try (Cursor c = db().rawQuery("SELECT _data FROM files WHERE media_type=2 AND _id=" + audio, null)) {
                if (c.moveToFirst()) song = c.getString(0);
            }
        }
        if (playlist == null || song == null) return null;
        List<String> songs = songs(playlist);
        Integer before = values.getAsInteger("play_order");
        int place = before == null ? songs.size() : Math.max(0, Math.min(before, songs.size()));
        songs.add(place, song);
        try {
            write(playlist, songs);
        } catch (java.io.IOException e) {
            Log.w(TAG, "media store: " + playlist, e);
            return null;
        }
        try (Cursor c = db().rawQuery("SELECT _id FROM songs WHERE playlist_id=" + rowOf(playlist) + " AND play_order=" + (place + 1), null)) {
            c.moveToFirst();
            return android.content.ContentUris.withAppendedId(uri.buildUpon().clearQuery().build(), c.getLong(0));
        }
    }

    /** Takes the members that `uri` and `args` name out of the list, or (to >= 0) puts them to that place in it. */
    private synchronized int moveSongs(Uri uri, Bundle args, int to) {
        File playlist = playlistOf(uri);
        if (playlist == null) return 0;
        List<Integer> places = new ArrayList<>();
        if (uri.getBooleanQueryParameter("move", false)) {  // Playlists.Members.moveItem: by the place, from 0
            places.add(Integer.parseInt(uri.getLastPathSegment()));
        } else {
            to--;
            try (Cursor c = query(null, uri, new String[] {"play_order"}, args, null)) {
                while (c.moveToNext()) places.add(c.getInt(0) - 1);
            }
        }
        List<String> songs = songs(playlist), taken = new ArrayList<>();
        places.sort(java.util.Collections.reverseOrder());
        for (int p : places) if (p >= 0 && p < songs.size()) taken.add(0, songs.remove(p));
        if (taken.isEmpty()) return 0;
        if (to >= 0) songs.addAll(Math.min(to, songs.size()), taken);
        try {
            write(playlist, songs);
        } catch (java.io.IOException e) {
            Log.w(TAG, "media store: " + playlist, e);
            return 0;
        }
        return taken.size();
    }

    private static void size(ContentValues v, int width, int height) {
        v.put("width", width);
        v.put("height", height);
        v.put("resolution", width + "\u00d7" + height);
    }

    private void flags(File f, ContentValues v) {
        long expires = expires(f);
        v.put("is_trashed", expires > 0 ? 1 : 0);
        v.put("date_expires", expires > 0 ? expires : null);
        v.put("is_favorite", isFavorite(f) ? 1 : 0);
    }

    /** What the camera has written into a photo. (Not where it was taken: Android gives that to no one here.) */
    private static void photoTags(String path, ContentValues v) {
        android.media.ExifInterface exif;
        try {
            exif = new android.media.ExifInterface(path);
        } catch (java.io.IOException | RuntimeException e) {
            return;
        }
        switch (exif.getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 0)) {  // (clockwise degrees that turn it upright)
            case android.media.ExifInterface.ORIENTATION_ROTATE_90: v.put("orientation", 90); break;
            case android.media.ExifInterface.ORIENTATION_ROTATE_180: v.put("orientation", 180); break;
            case android.media.ExifInterface.ORIENTATION_ROTATE_270: v.put("orientation", 270); break;
            default: v.put("orientation", 0); break;
        }
        long taken = (long) Hidden.call(exif, "getDateTimeOriginal");
        if (taken > 0) v.put("datetaken", taken);
        for (String[] tag : new String[][] {{"description", android.media.ExifInterface.TAG_IMAGE_DESCRIPTION},
                {"exposure_time", android.media.ExifInterface.TAG_EXPOSURE_TIME}, {"f_number", android.media.ExifInterface.TAG_F_NUMBER},
                {"iso", android.media.ExifInterface.TAG_ISO_SPEED_RATINGS},
                {"scene_capture_type", android.media.ExifInterface.TAG_SCENE_CAPTURE_TYPE}}) {
            v.put(tag[0], exif.getAttribute(tag[1]));
        }
    }

    private static void videoTags(File f, ContentValues v) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getPath());
            String title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            if (title != null && !title.isEmpty()) v.put("title", title);
            int w = (int) parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)),
                    h = (int) parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            if (w > 0) size(v, w, h);
            v.put("orientation", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)));
            v.put("duration", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)));
            v.put("bitrate", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)));
            v.put("artist", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
            v.put("album", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM));
            String date = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE);  // "20261225T081500.000Z"
            if (date != null) {
                java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss.SSS'Z'", Locale.US);
                format.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                java.util.Date taken = format.parse(date, new java.text.ParsePosition(0));
                if (taken != null && taken.getTime() > 0) v.put("datetaken", taken.getTime());
            }
        } catch (RuntimeException e) {
            // A format that iOS does not know: the file's name only.
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private static void audioTags(File f, ContentValues v) {
        // What it is for, by the folder, as Android's scanner has it.
        String in = f.getParent().toLowerCase(Locale.ROOT) + "/";
        String kind = in.contains("/ringtones/") ? "is_ringtone" : in.contains("/notifications/") ? "is_notification"
                : in.contains("/alarms/") ? "is_alarm" : in.contains("/podcasts/") ? "is_podcast"
                : in.contains("/audiobooks/") ? "is_audiobook" : in.contains("/recordings/") ? "is_recording"
                : in.contains("/media/audio/ui/") ? null : "is_music";
        if (kind != null) v.put(kind, 1);
        String artist = null, album = null, genre = null;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getPath());
            String title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            if (title != null && !title.isEmpty()) v.put("title", title);
            artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
            album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM);
            genre = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE);
            v.put("album_artist", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST));
            v.put("composer", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER));
            v.put("author", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR));
            v.put("writer", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_WRITER));
            v.put("compilation", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPILATION));
            v.put("num_tracks", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_NUM_TRACKS)));
            v.put("samplerate", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)));
            v.put("bits_per_sample", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)));
            v.put("duration", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)));
            v.put("bitrate", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)));
            String track = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER);
            String disc = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER);
            v.put("cd_track_number", track);
            v.put("disc_number", disc);
            // MediaStore's "track" is disc * 1000 + track.
            v.put("track", parseLong(disc) * 1000 + parseLong(track));
            v.put("year", parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)));
        } catch (RuntimeException e) {
            // Unsupported format (Ogg, ...): file name only.
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
        if (artist == null || artist.isEmpty()) artist = "<unknown>";
        if (album == null || album.isEmpty()) album = new File(f.getParent()).getName();
        v.put("artist", artist);
        v.put("album", album);
        v.put("genre", genre);
        v.put("artist_key", android.provider.MediaStore.Audio.keyFor(artist));
        v.put("album_key", android.provider.MediaStore.Audio.keyFor(album));
        v.put("genre_key", android.provider.MediaStore.Audio.keyFor(genre));
        v.put("artist_id", artist.toLowerCase(Locale.ROOT).hashCode() & 0x7fffffffL);
        v.put("album_id", (album + "\u0000" + f.getParent()).toLowerCase(Locale.ROOT).hashCode() & 0x7fffffffL);
        if (genre != null) v.put("genre_id", genre.toLowerCase(Locale.ROOT).hashCode() & 0x7fffffffL);
    }

    private static long parseLong(String s) {
        if (s == null) return 0;
        int slash = s.indexOf('/');
        try {
            return Long.parseLong((slash >= 0 ? s.substring(0, slash) : s).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---- URIs ----------------------------------------------------------------------------------
    /** Table/view + extra selection for a media URI; null if unknown. */
    private static String[] route(Uri uri) {
        List<String> s = uri.getPathSegments();
        if (s.isEmpty()) return null;
        boolean internal = s.get(0).equals("internal");
        String where = null, table = null, id = null;
        String kind = s.size() > 1 ? s.get(1) : "";
        String sub = s.size() > 2 ? s.get(2) : "";
        switch (kind) {
            case "file": table = "files"; id = sub; break;
            case "downloads": table = "downloads"; id = sub; break;
            case "images": table = "images_media"; id = s.size() > 3 ? s.get(3) : null; break;
            case "video": table = "video_media"; id = s.size() > 3 ? s.get(3) : null; break;
            case "audio":
                String third = s.size() > 3 ? s.get(3) : null;
                switch (sub) {
                    case "media":
                        if (s.size() > 4 && s.get(4).equals("genres")) {  // Genres.getContentUriForAudioId
                            table = "genres";
                            where = "_id IN (SELECT genre_id FROM files WHERE _id=" + Long.parseLong(third) + ")";
                        } else {
                            table = "audio_media";
                            id = third;
                        }
                        break;
                    case "albums": table = "albums"; id = third; break;
                    case "artists":
                        if (s.size() > 4 && s.get(4).equals("albums")) {
                            table = "albums";
                            where = and(where, "artist_id=" + Long.parseLong(third));
                        } else {
                            table = "artists";
                            id = third;
                        }
                        break;
                    case "genres":
                        if (s.size() > 4 && s.get(4).equals("members")) {
                            table = "audio_media";
                            where = and(where, third.equals("all") ? "genre_id IS NOT NULL" : "genre_id=" + Long.parseLong(third));
                        } else {
                            table = "genres";
                            id = third;
                        }
                        break;
                    case "playlists":
                        if (s.size() > 4 && s.get(4).equals("members")) {
                            table = "playlist_members";
                            where = "playlist_id=" + Long.parseLong(third);
                            id = s.size() > 5 ? s.get(5) : null;
                        } else {
                            table = "playlists";
                            id = third;
                        }
                        break;
                    default: return null;
                }
                break;
            default: return null;
        }
        if (ITEMS.contains(table)) where = and(where, internal ? "volume_name='internal'" : "volume_name<>'internal'");
        else if (internal) where = "0";
        if (id != null && !id.isEmpty()) where = and(where, "_id=" + Long.parseLong(id));
        return new String[] {table, where};
    }

    private static String and(String a, String b) {
        return a == null ? b : "(" + a + ") AND (" + b + ")";
    }

    // ---- IContentProvider ----------------------------------------------------------------------
    public Cursor query(Object attribution, Uri uri, String[] projection, Bundle args, Object cancel) {
        String[] r = route(uri);
        if (uri.getPath().contains("/thumbnails")) {  // (made when asked for: loadThumbnail)
            return new MatrixCursor(projection != null ? projection : new String[] {"_id", "_data", "kind", "width", "height"});
        }
        if (r == null) {
            Log.w(TAG, "media store: unsupported query " + uri);
            return new MatrixCursor(projection != null ? projection : new String[] {"_id"});
        }
        String selection = args != null ? args.getString("android:query-arg-sql-selection") : null;
        String[] selArgs = args != null ? args.getStringArray("android:query-arg-sql-selection-args") : null;
        String sort = args != null ? args.getString("android:query-arg-sql-sort-order") : null;
        String limit = args != null && args.containsKey("android:query-arg-limit")
                ? String.valueOf(args.getInt("android:query-arg-limit")) : null;
        if (limit != null && args.containsKey("android:query-arg-offset")) {
            limit = args.getInt("android:query-arg-offset") + "," + limit;
        }
        SQLiteQueryBuilder qb = new SQLiteQueryBuilder();
        qb.setTables(r[0]);
        String where = r[1];
        if (ITEMS.contains(r[0])) {
            boolean one = isItem(r), pending = "1".equals(uri.getQueryParameter("includePending"));
            where = matching(where, "is_trashed", args, "android:query-arg-match-trashed", one ? 1 : 2);
            where = matching(where, "is_pending", args, "android:query-arg-match-pending", one || pending ? 1 : 2);
            where = matching(where, "is_favorite", args, "android:query-arg-match-favorite", 1);
        }
        if (where != null) qb.appendWhere(where);
        synchronized (this) {
            try {
                db();
                for (File f : written) if (f.isFile()) index(f);
                return qb.query(db(), projection, selection, selArgs, null, null, sort, limit);
            } catch (RuntimeException e) {
                Log.w(TAG, "media store: query " + uri + " failed: " + e);
                throw e;
            }
        }
    }

    /** The tables whose rows are files. */
    private static final Set<String> ITEMS =
            new HashSet<>(Arrays.asList("files", "audio_media", "images_media", "video_media", "downloads", "playlists"));

    private static boolean isItem(String[] route) {
        return route != null && ITEMS.contains(route[0]) && route[1] != null && route[1].contains("_id=")
                && !route[1].contains("genre_id=");
    }

    /** MediaStore.MATCH_INCLUDE (1), MATCH_EXCLUDE (2) or MATCH_ONLY (3) of what has the flag. */
    private static String matching(String where, String flag, Bundle args, String key, int usual) {
        int match = args == null ? 0 : args.getInt(key, 0);
        if (match == 0) match = usual;
        return match == 2 ? and(where, flag + "=0") : match == 3 ? and(where, flag + "=1") : where;
    }

    /** The files that an update or delete is for. */
    private List<File> filesFor(Uri uri, Bundle args) {
        String[] r = route(uri);
        List<File> files = new ArrayList<>();
        if (r == null || !ITEMS.contains(r[0]) || uri.getPathSegments().get(0).equals("internal")) return files;
        // "All of them" are the app's own: Android spares other apps' files, and what the user put there.
        if (!isItem(r) && (args == null || args.getString("android:query-arg-sql-selection") == null)) {
            args = args == null ? new Bundle() : new Bundle(args);
            args.putString("android:query-arg-sql-selection", "owner_package_name IS NOT NULL");
        }
        try (Cursor c = query(null, uri, new String[] {"_data"}, args, null)) {
            while (c.moveToNext()) files.add(new File(c.getString(0)));
        }
        return files;
    }

    /** Tells those who watch the collection, by all its names. */
    private synchronized void changed(File f, int flags) {
        long id;
        int type;
        try (Cursor c = db().rawQuery("SELECT _id, media_type FROM files WHERE _data=?", new String[] {f.getPath()})) {
            if (!c.moveToFirst()) return;
            id = c.getLong(0);
            type = c.getInt(1);
        }
        List<Uri> uris = new ArrayList<>();
        for (String volume : new String[] {"external", "external_primary"}) {
            Uri.Builder b = new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(volume);
            if (type != TYPE_NONE) {
                String kind = type == TYPE_IMAGE ? "images" : type == TYPE_VIDEO ? "video" : "audio";
                uris.add(b.build().buildUpon().appendPath(kind).appendPath(type == TYPE_PLAYLIST ? "playlists" : "media")
                        .appendPath(Long.toString(id)).build());
            }
            uris.add(b.build().buildUpon().appendPath("file").appendPath(Long.toString(id)).build());
        }
        ContentServiceImpl.INSTANCE.notifyChange(uris.toArray(new Uri[0]), null, false, flags, 0, 0, null);
    }

    // (ContentResolver asks these ways and waits for the callback.)
    public void getTypeAsync(Object attribution, Uri uri, Object callback) {
        Bundle b = new Bundle();
        b.putString("result", getType(attribution, uri));  // ContentResolver.REMOTE_CALLBACK_RESULT
        Hidden.call(callback, "sendResult", b);
    }
    public void canonicalizeAsync(Object attribution, Uri uri, Object callback) {
        Bundle b = new Bundle();
        b.putParcelable("result", uri);
        Hidden.call(callback, "sendResult", b);
    }
    public void uncanonicalizeAsync(Object attribution, Uri uri, Object callback) { canonicalizeAsync(attribution, uri, callback); }
    public String[] getStreamTypes(Object attribution, Uri uri, String filter) { return null; }  // only its own

    public String getType(Object attribution, Uri uri) {
        String[] r = route(uri);
        if (r == null) return null;
        if (r[0].equals("playlists")) return isItem(r) ? "vnd.android.cursor.item/playlist" : "vnd.android.cursor.dir/playlist";
        if (isItem(r)) {
            try (Cursor c = query(attribution, uri, new String[] {"mime_type"}, null, null)) {
                if (c.moveToFirst()) return c.getString(0);
            }
        }
        switch (r[0]) {
            case "audio_media": case "playlist_members": return "vnd.android.cursor.dir/audio";
            case "genres": return r[1] != null ? "vnd.android.cursor.item/genre" : "vnd.android.cursor.dir/genre";
            case "images_media": return "vnd.android.cursor.dir/image";
            case "video_media": return "vnd.android.cursor.dir/video";
            case "albums": return "vnd.android.cursor.dir/albums";
            case "artists": return "vnd.android.cursor.dir/artists";
            default: return "vnd.android.cursor.dir/file";
        }
    }

    private File fileFor(Uri uri) throws FileNotFoundException {
        String[] r = route(uri);
        if (isItem(r)) {
            try (Cursor c = query(null, uri, new String[] {"_data"}, null, null)) {
                if (c.moveToFirst()) return new File(c.getString(0));
            } catch (RuntimeException ignored) {
            }
        }
        throw new FileNotFoundException("No media for " + uri);
    }

    public ParcelFileDescriptor openFile(Object attribution, Uri uri, String mode, Object cancel)
            throws FileNotFoundException {
        List<String> path = uri.getPathSegments();
        int cover = path.indexOf("albumart");  // audio/albumart/<album>, audio/media/<song>/albumart
        if (cover == 2 && path.size() == 4 || cover == 4) return cover(path.get(3), cover == 2 ? "album_id" : "_id");
        File f = fileFor(uri);
        if (!mode.equals("r")) {
            if (isSystem(f)) throw new FileNotFoundException(uri + " is read-only");
            synchronized (this) {
                written.add(f);
            }
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode));
    }

    // ---- new items (a camera app saving its photo) -----------------------------------------------
    // The app inserts a row, writes the file through its URI and, if it marked the row pending,
    // updates it. A file opened for writing is indexed again (size, dimensions) before each query.
    private final java.util.Set<File> written = new java.util.LinkedHashSet<>();  // guarded by this

    private static final java.util.Set<String> CALLER_COLUMNS = new java.util.HashSet<>(java.util.Arrays.asList(
            "title", "datetaken", "date_added", "date_modified", "is_pending", "width",
            "height", "orientation", "duration", "artist", "album", "composer", "genre", "year", "track", "is_music",
            "is_alarm", "is_notification", "is_ringtone", "is_podcast", "is_audiobook", "is_recording", "bookmark",
            "description", "category", "tags", "language", "isprivate", "download_uri", "referer_uri"));

    public Uri insert(Object attribution, Uri uri, ContentValues values, Bundle extras) {
        String[] r = route(uri);
        String table = r == null ? "" : r[0], dir, mime = values == null ? null : values.getAsString("mime_type");
        if (table.equals("playlist_members")) return addSong(uri, values);
        String name = values == null ? null : values.getAsString("_display_name");
        String path = values == null ? null : values.getAsString("_data");
        if (mime == null && (name != null || path != null)) mime = mime(name != null ? name : path);
        switch (table) {
            case "images_media": dir = "Pictures"; if (mime == null) mime = "image/jpeg"; break;
            case "video_media": dir = "Movies"; if (mime == null) mime = "video/mp4"; break;
            case "audio_media": dir = "Music"; if (mime == null) mime = "audio/mpeg"; break;
            case "downloads": dir = "Download"; break;
            case "files": dir = "Documents"; break;
            case "playlists":
                dir = "Music";
                mime = PLAYLIST;
                values = named(values);
                name = values.getAsString("_display_name");
                break;
            default:
                Log.w(TAG, "media store: unsupported insert " + uri);
                return null;
        }
        synchronized (this) {
            db();
            try {
                File f;
                if (path != null) {
                    f = inStorage(new File(path));
                } else {
                    String rel = values != null ? values.getAsString("relative_path") : null;
                    if (name == null) name = Long.toString(System.currentTimeMillis());
                    f = freeName(new File(ROOT, rel != null ? rel : dir), name, mime);
                }
                f.getParentFile().mkdirs();
                if (!f.isFile() && !f.createNewFile()) throw new java.io.IOException("cannot create " + f);
                generation++;
                if (values != null && Boolean.TRUE.equals(values.getAsBoolean("is_favorite"))) favorite(null, f, true);
                index(f);
                written.add(f);
                setColumns(f, values);
                changed(f, ContentResolver.NOTIFY_INSERT);
                try (Cursor c = db.rawQuery("SELECT _id FROM files WHERE _data=?", new String[] {f.getPath()})) {
                    c.moveToFirst();
                    return android.content.ContentUris.withAppendedId(
                            uri.buildUpon().clearQuery().build(), c.getLong(0));
                }
            } catch (java.io.IOException e) {
                Log.w(TAG, "media store: insert " + uri, e);
                return null;
            }
        }
    }

    /** A playlist's "name" is that of its file. */
    private static ContentValues named(ContentValues values) {
        ContentValues v = values == null ? new ContentValues() : new ContentValues(values);
        String name = v.getAsString("name");
        v.remove("name");
        if (name != null) v.put("_display_name", name.replace('/', '_') + ".m3u");
        return v;
    }

    public int update(Object attribution, Uri uri, ContentValues values, Bundle args) {
        String[] r = route(uri);
        if (r != null && r[0].equals("playlist_members")) {
            Integer to = values.getAsInteger("play_order");
            return to == null ? 0 : moveSongs(uri, args, Math.max(to, 0));
        }
        if (r != null && r[0].equals("playlists")) values = named(values);
        int n = 0;
        for (File f : filesFor(uri, args)) {
            try {
                update(f, values);
                n++;
            } catch (java.io.IOException e) {
                Log.w(TAG, "media store: update " + f, e);
            }
        }
        return n;
    }

    private synchronized void update(File f, ContentValues values) throws java.io.IOException {
        String name = values.getAsString("_display_name"), rel = values.getAsString("relative_path");
        if (name == null) name = displayName(f);
        File dir = rel != null ? new File(ROOT, rel) : f.getParentFile();
        Boolean favorite = values.getAsBoolean("is_favorite"), trash = values.getAsBoolean("is_trashed");
        boolean trashed = trash != null ? trash : expires(f) > 0;
        boolean renamed = !name.equals(displayName(f)) || !inStorage(new File(dir, name)).getParentFile().equals(f.getParentFile());
        File to = f;
        if (trashed != expires(f) > 0 || trashed && renamed) {
            to = trashed ? inStorage(new File(dir, ".trashed-" + (System.currentTimeMillis() / 1000 + TRASH_SECONDS) + "-" + name))
                    : freeName(dir, name, mime(name));
        } else if (renamed) {
            to = freeName(dir, name, mime(displayName(f)));
        }
        if (favorite == null) favorite = isFavorite(f);
        List<String> songs = mediaType(mime(displayName(f))) == TYPE_PLAYLIST && !to.getParentFile().equals(f.getParentFile()) ? songs(f) : null;
        if (!to.equals(f)) {
            to.getParentFile().mkdirs();
            if (!f.renameTo(to)) throw new java.io.IOException("cannot rename to " + to);
            ContentValues moved = new ContentValues();
            moved.put("_data", to.getPath());
            moved.put("date_modified", 0);  // (indexed again below, with the same id)
            db().update("files", moved, "_data=?", new String[] {f.getPath()});
            if (written.remove(f)) written.add(to);
        }
        favorite(f, to, favorite);
        generation++;
        index(to);
        if (songs != null) write(to, songs);
        setColumns(to, values);
        ContentValues v = new ContentValues();
        v.put("generation_modified", generation);
        flags(to, v);
        db().update("files", v, "_data=?", new String[] {to.getPath()});
        changed(to, ContentResolver.NOTIFY_UPDATE);
    }

    /** What the caller says about the item, on top of what its file does. */
    private void setColumns(File f, ContentValues values) {
        ContentValues v = new ContentValues();
        if (values != null) {
            for (String k : values.keySet()) if (CALLER_COLUMNS.contains(k)) v.put(k, values.getAsString(k));
        }
        v.remove("date_modified");  // (the file's: index() compares it)
        v.put("owner_package_name", AndroPkgSystem.appInfo.packageName);
        db.update("files", v, "_data=?", new String[] {f.getPath()});
    }

    /** `name` in `dir` with an extension for `mime`; "name (1).jpg" if it is taken. */
    private static File freeName(File dir, String name, String mime) throws java.io.IOException {
        int dot = name.lastIndexOf('.');
        String base = name, ext = "";
        if (dot > 0 && (mime == null || mime.equals(mime(name)) || mime(name) != null && mime.endsWith("/*"))) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        } else if (mime != null) {
            String e = mime.equals(PLAYLIST) ? "m3u" : MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
            if (e != null) ext = "." + e;
        }
        File f = inStorage(new File(dir, base + ext));
        for (int i = 1; f.exists(); i++) f = inStorage(new File(dir, base + " (" + i + ")" + ext));
        return f;
    }

    /** The file, which must be in shared storage (no "../" out of it). */
    private static File inStorage(File f) throws java.io.IOException {
        String path = f.toPath().normalize().toString();
        for (String alias : new String[] {"/sdcard/", "/storage/self/primary/"}) {
            if (path.startsWith(alias)) path = ROOT + "/" + path.substring(alias.length());
        }
        if (!path.startsWith(ROOT + "/")) throw new FileNotFoundException(f + " is not in shared storage");
        return new File(path);
    }

    public AssetFileDescriptor openAssetFile(Object attribution, Uri uri, String mode, Object cancel)
            throws FileNotFoundException {
        return new AssetFileDescriptor(openFile(attribution, uri, mode, cancel), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }

    public AssetFileDescriptor openTypedAssetFile(Object attribution, Uri uri, String mimeFilter, Bundle opts,
            Object cancel) throws FileNotFoundException {
        // ContentResolver.loadThumbnail, which decodes the picture as large as it wants it.
        if (opts != null && opts.containsKey("android.content.extra.SIZE") && mimeFilter != null && mimeFilter.startsWith("image/")) {
            String type = getType(attribution, uri);
            if (type != null && !type.startsWith("image/")) return new AssetFileDescriptor(
                    uri.getPath().contains("/albums/") ? cover(uri.getLastPathSegment(), "album_id") : thumbnail(fileFor(uri), type),
                    0, AssetFileDescriptor.UNKNOWN_LENGTH);
        }
        return openAssetFile(attribution, uri, "r", cancel);
    }

    /** The cover of an album, or the one with a song. */
    private ParcelFileDescriptor cover(String id, String column) throws FileNotFoundException {
        List<File> songs = new ArrayList<>();
        synchronized (this) {
            try (Cursor c = db().rawQuery("SELECT _data FROM files WHERE media_type=2 AND " + column + "=? LIMIT 3", new String[] {id})) {
                while (c.moveToNext()) songs.add(new File(c.getString(0)));
            }
        }
        for (File f : songs) {
            try {
                return thumbnail(f, "audio/*");
            } catch (FileNotFoundException e) {  // (none in this one)
            }
        }
        throw new FileNotFoundException("no cover for " + column + " " + id);
    }

    /** A video's picture, or a song's cover. */
    private static ParcelFileDescriptor thumbnail(File f, String type) throws FileNotFoundException {
        byte[] picture = null;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getPath());
            if (type.startsWith("video/")) {
                Bitmap frame = r.getFrameAtTime();
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                if (frame != null && frame.compress(Bitmap.CompressFormat.JPEG, 90, out)) picture = out.toByteArray();
            } else {
                picture = r.getEmbeddedPicture();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "media store: thumbnail of " + f + ": " + e);
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
        if (picture == null) throw new FileNotFoundException("no thumbnail for " + f);
        try {
            File t = File.createTempFile("thumbnail", null, SystemIntents.app().getCacheDir());
            Files.write(t.toPath(), picture);
            ParcelFileDescriptor fd = ParcelFileDescriptor.open(t, ParcelFileDescriptor.MODE_READ_ONLY);
            t.delete();
            return fd;
        } catch (java.io.IOException e) {
            throw new FileNotFoundException(e.toString());
        }
    }

    /** The items' kind and the number of them, for a question to the user; an exception if one is no item. */
    String kindOf(List<Uri> uris) {
        String kind = null;
        for (Uri u : uris) {
            if (!isItem(route(u))) throw new IllegalArgumentException("All requested items must be referenced by specific ID");
            String type = getType(null, u), k = type == null || type.indexOf('/') < 0 ? "file" : type.substring(0, type.indexOf('/'));
            kind = kind == null || kind.equals(k) ? k : "file";
        }
        return kind == null ? "file" : kind;
    }

    public int delete(Object attribution, Uri uri, Bundle args) {
        String[] r = route(uri);
        if (r != null && r[0].equals("playlist_members")) return moveSongs(uri, args, -1);
        int n = 0;
        for (File f : filesFor(uri, args)) {
            if (!f.delete() && f.exists()) continue;
            synchronized (this) {
                changed(f, ContentResolver.NOTIFY_DELETE);
                removed(f);
                written.remove(f);
                favorite(f, null, false);
            }
            n++;
        }
        return n;
    }

    public int bulkInsert(Object attribution, Uri uri, ContentValues[] all) {
        int n = 0;
        for (ContentValues v : all) if (insert(attribution, uri, v, null) != null) n++;
        return n;
    }

    public ContentProviderResult[] applyBatch(Object attribution, String authority, ArrayList<ContentProviderOperation> operations)
            throws OperationApplicationException {
        ContentProviderResult[] results = new ContentProviderResult[operations.size()];
        ContentProvider self = new Self(this);
        for (int i = 0; i < results.length; i++) results[i] = operations.get(i).apply(self, results, i);
        return results;
    }

    /** This provider as the operations of a batch want it. */
    private static final class Self extends ContentProvider {
        private final MediaStoreProvider to;
        Self(MediaStoreProvider to) { this.to = to; }

        private static Bundle selecting(String selection, String[] args) {
            Bundle b = new Bundle();
            b.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
            b.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args);
            return b;
        }
        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return to.getType(null, uri); }
        @Override public Cursor query(Uri uri, String[] columns, Bundle args, android.os.CancellationSignal cancel) {
            return to.query(null, uri, columns, args, null);
        }
        @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
            return to.query(null, uri, columns, selecting(selection, args), null);
        }
        @Override public Uri insert(Uri uri, ContentValues values, Bundle extras) { return to.insert(null, uri, values, extras); }
        @Override public Uri insert(Uri uri, ContentValues values) { return to.insert(null, uri, values, null); }
        @Override public int update(Uri uri, ContentValues values, Bundle args) { return to.update(null, uri, values, args); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            return to.update(null, uri, values, selecting(selection, args));
        }
        @Override public int delete(Uri uri, Bundle args) { return to.delete(null, uri, args); }
        @Override public int delete(Uri uri, String selection, String[] args) { return to.delete(null, uri, selecting(selection, args)); }
        @Override public Bundle call(String authority, String method, String arg, Bundle extras) {
            return to.call(null, authority, method, arg, extras);
        }
    }

    public Uri canonicalize(Object attribution, Uri uri) { return uri; }
    public Uri uncanonicalize(Object attribution, Uri uri) { return uri; }

    // call(): MediaStore.getVersion/getGeneration and scan requests.
    public Bundle call(Object attribution, String authority, String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        switch (method) {
            case "get_version":
                db();
                out.putString(Intent.EXTRA_TEXT, "andropkg:" + scannedAt);
                return out;
            case "get_generation":
                db();
                out.putLong(Intent.EXTRA_INDEX, generation);
                return out;
            case "scan_file": {
                File f = new File(arg);
                try {
                    f = inStorage(f);
                } catch (java.io.IOException e) {  // (an app's private files are not indexed)
                    Log.i(TAG, "media store: not scanned: " + e.getMessage());
                    return out;
                }
                if (f.isFile()) {
                    out.putParcelable(Intent.EXTRA_STREAM, addPicked(f));
                    changed(f, ContentResolver.NOTIFY_INSERT);
                    return out;
                }
            }  // (a directory, or a file that is gone)
            case "scan_volume":
                synchronized (this) {
                    if (db == null) db(); else scan();
                }
                return out;
            case MediaRequests.WRITE:
            case MediaRequests.TRASH:
            case MediaRequests.FAVORITE:
            case MediaRequests.DELETE:
                out.putParcelable("result", MediaRequests.create(method, extras));
                return out;
            default:
                Log.w(TAG, "media store: call " + method + " not supported");
                return out;
        }
    }

    /** android.app.ContentProviderHolder handed out by IActivityManager.getContentProvider. */
    Object holder() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.providers.media.MediaProvider";
        info.packageName = "com.android.providers.media.module";
        info.exported = true;
        info.applicationInfo = new android.content.pm.ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.SYSTEM_UID + 13;
        Object holder = Hidden.newInstance(Hidden.cls("android.app.ContentProviderHolder"), info);
        LocalService.LocalBinder binder = LocalService.create("android.content.IContentProvider", this);
        Hidden.setField(holder, "provider", binder.iface);
        Hidden.setField(holder, "connection", new Binder());
        Hidden.setField(holder, "noReleaseNeeded", true);
        return holder;
    }
}
