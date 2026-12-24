package dev.andropkg.system;

import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;

/**
 * MediaStore.createWriteRequest, createTrashRequest, createFavoriteRequest and createDeleteRequest:
 * the PendingIntent that an app starts for a result, and the question the host asks the user then
 * (Android's PermissionActivity). What they allow is done here, before the app hears of it; for
 * writing there is nothing to do, since apps may write to all of shared storage.
 */
final class MediaRequests {
    static final String WRITE = "create_write_request", TRASH = "create_trash_request",
            FAVORITE = "create_favorite_request", DELETE = "create_delete_request";
    static final String PACKAGE = "com.android.providers.media.module";
    private static final String ITEMS = "clip_data", VALUES = "content_values";

    private MediaRequests() {}

    static boolean takes(String action) {
        return WRITE.equals(action) || TRASH.equals(action) || FAVORITE.equals(action) || DELETE.equals(action);
    }

    static PendingIntent create(String method, Bundle extras) {
        MediaStoreProvider.instance().kindOf(items(extras));  // (throws)
        Intent intent = new Intent(method).setPackage(PACKAGE).putExtras(extras);
        return PendingIntent.getActivity(SystemIntents.app(), 42, intent,
                PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static List<Uri> items(Bundle extras) {
        List<Uri> items = new ArrayList<>();
        ClipData clip = extras == null ? null : extras.getParcelable(ITEMS);
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) items.add(clip.getItemAt(i).getUri());
        return items;
    }

    static SystemIntents.Request request(Intent intent) {
        List<Uri> items = items(intent.getExtras());
        ContentValues values = intent.getParcelableExtra(VALUES);
        String action = intent.getAction(), what;
        switch (action) {
            case TRASH: what = Boolean.TRUE.equals(values.getAsBoolean("is_trashed")) ? "trash" : "restore"; break;
            case FAVORITE: what = Boolean.TRUE.equals(values.getAsBoolean("is_favorite")) ? "favorite" : "not-favorite"; break;
            case DELETE: what = "delete"; break;
            default: what = "write"; break;
        }
        MediaStoreProvider media = MediaStoreProvider.instance();
        SystemIntents.Request r = new SystemIntents.Request("media").arg("what", what)
                .arg("kind", media.kindOf(items)).arg("count", Integer.toString(items.size()))
                .arg("app", SystemIntents.app().getApplicationInfo().loadLabel(SystemIntents.app().getPackageManager()).toString());
        r.answer = a -> {
            if (a == null || a.length == 0) return null;
            int done = 0;
            for (Uri u : items) {
                done += action.equals(DELETE) ? media.delete(null, u, null) : values != null ? media.update(null, u, values, null) : 1;
            }
            Log.i("andropkg", "media store: " + what + " " + done + " of " + items.size());
            return new Intent();
        };
        return r;
    }
}
