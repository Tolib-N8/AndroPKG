package dev.andropkg.test.intents;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import java.io.File;
import java.io.FileNotFoundException;

/** The app's files for other apps, as androidx's FileProvider: content://.../<id>. */
public class FilesProvider extends ContentProvider {
    static File file;

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "text/plain"; }
    @Override public Cursor query(Uri uri, String[] projection, String s, String[] a, String o) {
        MatrixCursor c = new MatrixCursor(new String[] {"_display_name"});
        c.addRow(new Object[] {"Отчёт " + uri.getLastPathSegment() + ".txt"});
        return c;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Log.i("IntentsTest", "[intents] provider read, on main=" + (Looper.myLooper() == Looper.getMainLooper()));
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
