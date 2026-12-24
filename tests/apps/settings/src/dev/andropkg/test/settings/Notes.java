package dev.andropkg.test.settings;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import java.util.ArrayList;
import java.util.List;

/** A list that says when it changes. */
public final class Notes extends ContentProvider {
    static final Uri URI = Uri.parse("content://dev.andropkg.test.settings.notes/notes");
    private final List<String> notes = new ArrayList<>();

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return "vnd.android.cursor.dir/note"; }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(new String[] {"_id", "text"});
        for (int i = 0; i < notes.size(); i++) c.addRow(new Object[] {i, notes.get(i)});
        c.setNotificationUri(getContext().getContentResolver(), uri);
        return c;
    }

    @Override public Uri insert(Uri uri, ContentValues values) {
        notes.add(values.getAsString("text"));
        Uri one = ContentUris.withAppendedId(uri, notes.size() - 1);
        getContext().getContentResolver().notifyChange(one, null);
        return one;
    }

    @Override public int delete(Uri uri, String where, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
}
