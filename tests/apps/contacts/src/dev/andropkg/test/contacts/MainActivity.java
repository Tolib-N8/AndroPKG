package dev.andropkg.test.contacts;

import android.app.Activity;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Photo;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;
import android.provider.ContactsContract.Contacts;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.PhoneLookup;
import android.provider.ContactsContract.RawContacts;
import android.util.Log;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** ContactsContract as apps use it: lists, numbers, search, photos, changes, and picking a contact. */
public class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();
    private final CountDownLatch answered = new CountDownLatch(1);
    private Uri picked;
    private ContentResolver cr;

    private static void log(String s) { Log.i("ContactsTest", "[contacts] " + s); }

    private interface Step { Object run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("ContactsTest", "[contacts] " + name + ": " + t, t);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        cr = getContentResolver();
        TextView t = new TextView(this);
        t.setText("Contacts");
        setContentView(t);
        ui.postDelayed(() -> new Thread(this::steps, "steps").start(), 300);
    }

    /** The rows, their columns with "/" between. */
    private String rows(Uri uri, String[] columns, String where, String[] args, String order) {
        StringBuilder s = new StringBuilder();
        try (Cursor c = cr.query(uri, columns, where, args, order)) {
            if (c == null) return "null";
            while (c.moveToNext()) {
                s.append(s.length() > 0 ? " | " : "");
                for (int i = 0; i < c.getColumnCount(); i++) {
                    s.append(i > 0 ? "/" : "").append(c.getType(i) == Cursor.FIELD_TYPE_BLOB ? c.getBlob(i).length + " bytes" : c.getString(i));
                }
            }
        }
        return s.toString().replace('\n', '~');
    }
    private String rows(Uri uri, String... columns) { return rows(uri, columns, null, null, null); }

    private long id(String name) {
        try (Cursor c = cr.query(Contacts.CONTENT_URI, new String[] {Contacts._ID}, Contacts.DISPLAY_NAME + " = ?", new String[] {name}, null)) {
            return c.moveToFirst() ? c.getLong(0) : -1;
        }
    }

    private static String pixel(InputStream in) throws Exception {
        if (in == null) return "none";
        Bitmap b = BitmapFactory.decodeStream(in);
        return b.getWidth() + "x" + b.getHeight() + " " + Integer.toHexString(b.getPixel(0, 0));
    }

    private void steps() {
        String[] names = {Contacts.DISPLAY_NAME_PRIMARY};
        if (checkSelfPermission("android.permission.READ_CONTACTS") != 0) {
            step("denied", () -> { try { return rows(Contacts.CONTENT_URI, names); } catch (SecurityException e) { return "SecurityException"; } });
            step("picked without it", () -> { pick(new Intent(Intent.ACTION_PICK, Contacts.CONTENT_URI)); return rows(picked, names); });
            ui.post(() -> requestPermissions(new String[] {"android.permission.READ_CONTACTS", "android.permission.WRITE_CONTACTS"}, 7));
            step("answer", () -> answered.await(10, TimeUnit.SECONDS));
        }
        step("list", () -> rows(Contacts.CONTENT_URI, new String[] {Contacts.DISPLAY_NAME, Contacts.HAS_PHONE_NUMBER, Contacts.DISPLAY_NAME_ALTERNATIVE,
                Contacts.DISPLAY_NAME_SOURCE, "phonebook_label"}, null, null, Contacts.DISPLAY_NAME + " COLLATE LOCALIZED ASC"));
        step("numbers", () -> rows(Phone.CONTENT_URI, new String[] {Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.LABEL, Phone.NORMALIZED_NUMBER},
                null, null, Phone._ID));
        step("one's", () -> rows(Phone.CONTENT_URI, new String[] {Phone.NUMBER}, Phone.CONTACT_ID + " = ? AND data2 = " + Phone.TYPE_WORK,
                new String[] {"" + id("Ada Lovelace")}, null));
        step("name", () -> rows(Data.CONTENT_URI, new String[] {StructuredName.GIVEN_NAME, StructuredName.MIDDLE_NAME, StructuredName.FAMILY_NAME},
                Data.MIMETYPE + "=? AND " + Data.CONTACT_ID + "=?", new String[] {StructuredName.CONTENT_ITEM_TYPE, "" + id("Юрий Алексеевич Гагарин")}, null));
        step("birthdays", () -> rows(Data.CONTENT_URI, new String[] {Event.DISPLAY_NAME, Event.START_DATE},
                Data.MIMETYPE + "='" + Event.CONTENT_ITEM_TYPE + "' AND " + Event.TYPE + "=" + Event.TYPE_BIRTHDAY, null, null));
        step("address", () -> rows(StructuredPostal.CONTENT_URI, StructuredPostal.FORMATTED_ADDRESS, StructuredPostal.CITY, StructuredPostal.STREET));
        step("who calls", () -> {
            StringBuilder s = new StringBuilder();
            for (String n : new String[] {"+14155550101", "415-555-0102", "5550199", "+15550000000"}) {
                s.append(rows(Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(n)), PhoneLookup.DISPLAY_NAME, PhoneLookup.TYPE)).append("; ");
            }
            return s;
        });
        step("search", () -> {
            StringBuilder s = new StringBuilder();
            for (String n : new String[] {"love", "гаг", "ada@", "pizza", "0199", "nobody"}) {
                s.append(rows(Uri.withAppendedPath(Contacts.CONTENT_FILTER_URI, Uri.encode(n)), names)).append("; ");
            }
            return s + rows(Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, "ada"), Phone.NUMBER) + "; "
                    + rows(Uri.withAppendedPath(Email.CONTENT_FILTER_URI, "ada"), Email.ADDRESS) + "; "
                    + rows(Uri.withAppendedPath(Email.CONTENT_LOOKUP_URI, Uri.encode("ADA@example.com")), names);
        });
        step("photo", () -> {
            Uri u = ContentUris.withAppendedId(Contacts.CONTENT_URI, id("Ada Lovelace"));
            String thumb = rows(u, Contacts.PHOTO_THUMBNAIL_URI), full = rows(u, Contacts.PHOTO_URI);
            return pixel(Contacts.openContactPhotoInputStream(cr, u, false)) + ", " + pixel(Contacts.openContactPhotoInputStream(cr, u, true)) + ", "
                    + pixel(cr.openInputStream(Uri.parse(thumb))) + ", " + pixel(cr.openInputStream(Uri.parse(full))) + ", "
                    + rows(Uri.withAppendedPath(u, Contacts.Photo.CONTENT_DIRECTORY), Photo.PHOTO)
                    + ", none=" + Contacts.openContactPhotoInputStream(cr, ContentUris.withAppendedId(Contacts.CONTENT_URI, id("Pizza Place")));
        });
        step("card", () -> {
            Uri u = Contacts.getLookupUri(cr, ContentUris.withAppendedId(Contacts.CONTENT_URI, id("Ada Lovelace")));
            String key = u.getPathSegments().get(2);
            try (InputStream in = cr.openInputStream(Uri.withAppendedPath(Contacts.CONTENT_VCARD_URI, key))) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                for (int c; (c = in.read()) >= 0; ) b.write(c);
                String card = b.toString("UTF-8");
                return cr.getType(u) + " " + card.startsWith("BEGIN:VCARD") + " " + card.contains("Lovelace") + " " + card.contains("555-0101")
                        + " same=" + Contacts.lookupContact(cr, u).equals(ContentUris.withAppendedId(Contacts.CONTENT_URI, id("Ada Lovelace")));
            }
        });
        step("sections", () -> {
            Uri u = Contacts.CONTENT_URI.buildUpon().appendQueryParameter(Contacts.EXTRA_ADDRESS_BOOK_INDEX, "true").build();
            try (Cursor c = cr.query(u, null, null, null, Contacts.SORT_KEY_PRIMARY)) {
                return Arrays.toString(c.getExtras().getStringArray(Contacts.EXTRA_ADDRESS_BOOK_INDEX_TITLES))
                        + Arrays.toString(c.getExtras().getIntArray(Contacts.EXTRA_ADDRESS_BOOK_INDEX_COUNTS));
            }
        });
        step("limits", () -> rows(Contacts.CONTENT_URI.buildUpon().appendQueryParameter("limit", "2").build(), names)
                + "; groups " + rows(ContactsContract.Groups.CONTENT_URI, "title") + "; me " + rows(ContactsContract.Profile.CONTENT_URI, names)
                + "; directories " + rows(ContactsContract.Directory.CONTENT_URI, "_id"));

        LinkedBlockingQueue<String> told = new LinkedBlockingQueue<>();
        ContentObserver o = new ContentObserver(ui) {
            @Override public void onChange(boolean self) { told.add("change"); }
        };
        cr.registerContentObserver(Contacts.CONTENT_URI, true, o);
        long[] made = new long[2];
        step("new", () -> {
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            Bitmap b = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
            b.eraseColor(Color.GREEN);
            b.compress(Bitmap.CompressFormat.PNG, 100, png);
            ArrayList<ContentProviderOperation> ops = new ArrayList<>();
            ops.add(ContentProviderOperation.newInsert(RawContacts.CONTENT_URI).withValue(RawContacts.ACCOUNT_TYPE, null)
                    .withValue(RawContacts.ACCOUNT_NAME, null).build());
            ops.add(ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                    .withValue(Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, "Grace Brewster Hopper").build());
            ops.add(ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                    .withValue(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, "+1 212 555 0133").withValue(Phone.TYPE, Phone.TYPE_MOBILE).build());
            ops.add(ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                    .withValue(Data.MIMETYPE, Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, "grace@example.com").withValue(Email.TYPE, Email.TYPE_WORK).build());
            ops.add(ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0)
                    .withValue(Data.MIMETYPE, Photo.CONTENT_ITEM_TYPE).withValue(Photo.PHOTO, png.toByteArray()).build());
            ContentProviderResult[] r = cr.applyBatch(ContactsContract.AUTHORITY, ops);
            made[0] = ContentUris.parseId(r[0].uri);
            made[1] = ContentUris.parseId(r[2].uri);
            Uri contact = RawContacts.getContactLookupUri(cr, r[0].uri);
            return r.length + " " + rows(contact, names) + " " + pixel(Contacts.openContactPhotoInputStream(cr, contact)) + " "
                    + rows(Uri.withAppendedPath(contact, "entities"), new String[] {"data1"}, "data1 IS NOT NULL", null, "data_id");
        });
        step("told", () -> told.poll(3, TimeUnit.SECONDS));
        step("changed", () -> {
            ContentValues v = new ContentValues();
            v.put(Phone.NUMBER, "+1 212 555 0134");
            int n = cr.update(ContentUris.withAppendedId(Data.CONTENT_URI, made[1]), v, null, null);
            int gone = cr.delete(Data.CONTENT_URI, Data.RAW_CONTACT_ID + "=? AND " + Data.MIMETYPE + "=?", new String[] {"" + made[0], Email.CONTENT_ITEM_TYPE});
            v.clear();
            v.put(StructuredName.FAMILY_NAME, "Murray");
            int name = cr.update(Data.CONTENT_URI, v, "raw_contact_id=" + made[0] + " AND mimetype='" + StructuredName.CONTENT_ITEM_TYPE + "'", null);
            v.clear();
            v.put(Contacts.STARRED, 1);
            int star = cr.update(ContentUris.withAppendedId(Contacts.CONTENT_URI, made[0]), v, null, null);
            return n + " " + gone + " " + name + " " + star + " " + rows(ContentUris.withAppendedId(RawContacts.CONTENT_URI, made[0])
                    .buildUpon().appendPath("data").build(), new String[] {"data1"}, "data1 IS NOT NULL", null, "_id") + "; starred "
                    + rows(Contacts.CONTENT_URI, names, "starred=1", null, null);
        });
        step("gone", () -> {
            Uri contact = ContentUris.withAppendedId(Contacts.CONTENT_URI, made[0]);
            return cr.delete(contact, null, null) + " " + rows(contact, names) + " " + rows(Contacts.CONTENT_URI, new String[] {"count(*)"}, null, null, null);
        });
        cr.unregisterContentObserver(o);

        step("pick", () -> { pick(new Intent(Intent.ACTION_PICK, Contacts.CONTENT_URI)); return rows(picked, names); });
        step("pick a number", () -> {
            pick(new Intent(Intent.ACTION_PICK).setType(Phone.CONTENT_TYPE));
            return cr.getType(picked) + " " + rows(picked, Phone.NUMBER, Phone.DISPLAY_NAME);
        });
        step("add", () -> {
            pick(new Intent(Intent.ACTION_INSERT, Contacts.CONTENT_URI).putExtra(ContactsContract.Intents.Insert.NAME, "Alan Turing")
                    .putExtra(ContactsContract.Intents.Insert.PHONE, "+44 20 7946 0000")
                    .putExtra(ContactsContract.Intents.Insert.PHONE_TYPE, Phone.TYPE_WORK));
            return rows(picked, names);
        });
        step("app", () -> new Intent(Intent.ACTION_PICK, Contacts.CONTENT_URI).resolveActivity(getPackageManager()));
        log("done");
    }

    private void pick(Intent i) throws InterruptedException {
        ui.post(() -> startActivityForResult(i, 1));
        String r = results.poll(10, TimeUnit.SECONDS);
        if (!"-1".equals(r)) throw new IllegalStateException("result " + r);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        log("permissions " + Arrays.toString(grants));
        answered.countDown();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        picked = data == null ? null : data.getData();
        results.add("" + result);
    }
}
