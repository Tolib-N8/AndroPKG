package dev.andropkg.system;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Event;
import android.provider.ContactsContract.CommonDataKinds.Im;
import android.provider.ContactsContract.CommonDataKinds.Nickname;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.Photo;
import android.provider.ContactsContract.CommonDataKinds.Relation;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import android.provider.ContactsContract.CommonDataKinds.StructuredPostal;
import android.provider.ContactsContract.CommonDataKinds.Website;
import android.telephony.PhoneNumberUtils;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The "com.android.contacts" content provider (com.android.providers.contacts) on iOS's contacts
 * (natives: runtime/media/contacts.mm). They are read into a database of ContactsContract's tables,
 * again whenever iOS says that they have changed; what an app writes goes to iOS when its batch is
 * over. Every contact has one raw contact, with the same id. An app without the permission still
 * reads the contacts that the user picks for it (ACTION_PICK), as on Android.
 */
public final class ContactsProvider extends ContentProvider {
    static final String AUTHORITY = ContactsContract.AUTHORITY;
    private static final String TAG = "andropkg-contacts";
    private static final String READ = "android.permission.READ_CONTACTS", WRITE = "android.permission.WRITE_CONTACTS";
    /** Data rows are numbered within their contact, so that they keep their ids. */
    private static final int ROWS = 1000;

    private static ContactsProvider instance;
    private static Object holder;

    /** ContactsContract's tables, in memory. */
    private SQLiteDatabase db;
    /** What must outlive the process: the ids, and what iOS has no place for. */
    private SQLiteDatabase ids;
    private volatile boolean stale = true;
    private boolean allowed, asked;
    /** Those the user picked, by id. */
    private final Map<Long, String> picked = new LinkedHashMap<>();

    // ---- the provider ----

    static ProviderInfo info() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.providers.contacts.ContactsProvider2";
        info.packageName = "com.android.providers.contacts";
        info.exported = info.grantUriPermissions = info.enabled = true;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.myUid();
        return info;
    }

    static synchronized ContactsProvider instance() {
        if (instance == null) {
            instance = new ContactsProvider();
            instance.attachInfo(SystemIntents.app(), info());
        }
        return instance;
    }

    /** ContentProviderHolder of the provider. */
    static synchronized Object holder() {
        if (holder == null) {
            holder = Hidden.newInstance(Hidden.cls("android.app.ContentProviderHolder"), info());
            Hidden.setField(holder, "provider", Hidden.call(instance(), "getIContentProvider"));
            Hidden.setField(holder, "connection", new Binder());
            Hidden.setField(holder, "noReleaseNeeded", true);
        }
        return holder;
    }

    // ---- the tables ----

    private static final String CONTACT = "lookup TEXT, display_name TEXT, display_name_alt TEXT, display_name_source INTEGER,"
            + " phonetic_name TEXT, phonetic_name_style INTEGER DEFAULT 0, sort_key TEXT, sort_key_alt TEXT, phonebook_label TEXT,"
            + " phonebook_label_alt TEXT, phonebook_bucket INTEGER, phonebook_bucket_alt INTEGER, photo_id INTEGER, photo_file_id INTEGER,"
            + " photo_uri TEXT, photo_thumb_uri TEXT, in_default_directory INTEGER DEFAULT 1, in_visible_group INTEGER DEFAULT 1,"
            + " is_user_profile INTEGER DEFAULT 0, has_phone_number INTEGER DEFAULT 0, name_raw_contact_id INTEGER,"
            + " contact_last_updated_timestamp INTEGER, times_contacted INTEGER DEFAULT 0, last_time_contacted INTEGER DEFAULT 0,"
            + " starred INTEGER DEFAULT 0, pinned INTEGER DEFAULT 0, custom_ringtone TEXT, send_to_voicemail INTEGER DEFAULT 0,"
            + " contact_presence INTEGER, contact_chat_capability INTEGER, contact_status TEXT, contact_status_ts INTEGER,"
            + " contact_status_res_package TEXT, contact_status_label INTEGER, contact_status_icon INTEGER";
    private static final String RAW = "account_name TEXT, account_type TEXT, data_set TEXT, account_type_and_data_set TEXT, sourceid TEXT,"
            + " backup_id TEXT, version INTEGER DEFAULT 1, dirty INTEGER DEFAULT 0, deleted INTEGER DEFAULT 0, aggregation_mode INTEGER DEFAULT 0,"
            + " raw_contact_is_read_only INTEGER DEFAULT 0, raw_contact_is_user_profile INTEGER DEFAULT 0,"
            + " sync1 TEXT, sync2 TEXT, sync3 TEXT, sync4 TEXT";
    private static final String DATA = "mimetype TEXT, is_primary INTEGER DEFAULT 0, is_super_primary INTEGER DEFAULT 0,"
            + " is_read_only INTEGER DEFAULT 0, data_version INTEGER DEFAULT 1, data1 TEXT, data2 TEXT, data3 TEXT, data4 TEXT, data5 TEXT,"
            + " data6 TEXT, data7 TEXT, data8 TEXT, data9 TEXT, data10 TEXT, data11 TEXT, data12 TEXT, data13 TEXT, data14 TEXT, data15 TEXT,"
            + " data_sync1 TEXT, data_sync2 TEXT, data_sync3 TEXT, data_sync4 TEXT, res_package TEXT, group_sourceid TEXT, hash_id TEXT,"
            + " carrier_presence INTEGER DEFAULT 0, preferred_phone_account_component_name TEXT, preferred_phone_account_id TEXT,"
            + " times_used INTEGER DEFAULT 0, last_time_used INTEGER DEFAULT 0, mode INTEGER, chat_capability INTEGER,"
            + " status TEXT, status_ts INTEGER, status_res_package TEXT, status_label INTEGER, status_icon INTEGER";
    private static final Set<String> CONTACT_COLUMNS = names(CONTACT), DATA_COLUMNS = names(DATA);

    private static Set<String> names(String columns) {
        Set<String> names = new LinkedHashSet<>();
        for (String c : columns.split(",")) names.add(c.trim().split(" ")[0]);
        return names;
    }

    private void open() {
        if (db != null) return;
        ids = SQLiteDatabase.openOrCreateDatabase(new File(AndroPkgSystem.dataDir, "andropkg_contacts.db"), null);
        ids.execSQL("CREATE TABLE IF NOT EXISTS ids (_id INTEGER PRIMARY KEY AUTOINCREMENT, ident TEXT UNIQUE, starred INTEGER DEFAULT 0,"
                + " pinned INTEGER DEFAULT 0, custom_ringtone TEXT, send_to_voicemail INTEGER DEFAULT 0)");
        db = SQLiteDatabase.create(null);
        db.execSQL("CREATE TABLE c (_id INTEGER PRIMARY KEY, " + CONTACT + ", " + RAW + ")");
        db.execSQL("CREATE TABLE d (_id INTEGER PRIMARY KEY, raw_contact_id INTEGER, " + DATA + ")");
        db.execSQL("CREATE INDEX d_raw ON d (raw_contact_id)");
        db.execSQL("CREATE INDEX d_type ON d (mimetype, data1)");
        String contact = list("c.", CONTACT_COLUMNS), raw = list("c.", names(RAW)), data = list("d.", DATA_COLUMNS);
        db.execSQL("CREATE VIEW contacts AS SELECT c._id AS _id, " + contact + " FROM c WHERE deleted = 0");
        db.execSQL("CREATE VIEW raw_contacts AS SELECT c._id AS _id, c._id AS contact_id, " + contact + ", " + raw + " FROM c");
        db.execSQL("CREATE VIEW data AS SELECT d._id AS _id, d.raw_contact_id AS raw_contact_id, d.raw_contact_id AS contact_id, "
                + data + ", " + contact + ", " + raw + " FROM d JOIN c ON c._id = d.raw_contact_id WHERE deleted = 0");
        db.execSQL("CREATE VIEW entities AS SELECT c._id AS _id, c._id AS contact_id, c._id AS raw_contact_id, d._id AS data_id, "
                + data + ", " + contact + ", " + raw + " FROM c LEFT JOIN d ON c._id = d.raw_contact_id WHERE deleted = 0");
        db.execSQL("CREATE VIEW phone_lookup AS SELECT c._id AS _id, c._id AS contact_id, d._id AS data_id, d.data1 AS number, d.data2 AS type,"
                + " d.data3 AS label, d.data4 AS normalized_number, " + contact + " FROM d JOIN c ON c._id = d.raw_contact_id");
        // What there is none of here.
        db.execSQL("CREATE TABLE groups (_id INTEGER PRIMARY KEY, title TEXT, notes TEXT, system_id TEXT, deleted INTEGER, group_visible INTEGER,"
                + " should_sync INTEGER, auto_add INTEGER, favorites INTEGER, group_is_read_only INTEGER, summ_count INTEGER, summ_phones INTEGER,"
                + " res_package TEXT, title_res INTEGER, " + RAW.replace(" deleted INTEGER DEFAULT 0,", "") + ")");
        db.execSQL("CREATE TABLE settings (account_name TEXT, account_type TEXT, data_set TEXT, should_sync INTEGER, ungrouped_visible INTEGER,"
                + " any_unsynced INTEGER, summ_count INTEGER, summ_phones INTEGER)");
        db.execSQL("CREATE TABLE deleted_contacts (contact_id INTEGER, contact_deleted_timestamp INTEGER)");
        db.execSQL("CREATE TABLE agg_exceptions (_id INTEGER PRIMARY KEY, type INTEGER, raw_contact_id1 INTEGER, raw_contact_id2 INTEGER)");
        db.execSQL("CREATE TABLE status (status INTEGER)");
        db.execSQL("INSERT INTO status VALUES (0)");
        db.execSQL("CREATE TABLE directories (_id INTEGER PRIMARY KEY, packageName TEXT, typeResourceId INTEGER, displayName TEXT, authority TEXT,"
                + " accountType TEXT, accountName TEXT, exportSupport INTEGER, shortcutSupport INTEGER, photoSupport INTEGER)");
        db.execSQL("INSERT INTO directories VALUES (0, 'com.android.providers.contacts', 0, NULL, '" + AUTHORITY + "', NULL, NULL, 0, 2, 3)");
    }

    private static String list(String table, Set<String> columns) {
        StringBuilder s = new StringBuilder();
        for (String c : columns) s.append(s.length() > 0 ? ", " : "").append(table).append(c).append(" AS ").append(c);
        return s.toString();
    }

    // ---- iOS's contacts, read ----

    /** Without the permission, the app sees only what the user picked for it. */
    private void refresh() {
        open();
        boolean may = HostPermissions.contactsAllowed();
        if (!stale && may == allowed) return;
        stale = false;
        allowed = may;
        String json = all();
        if (json == null && !asked && HostPermissions.check(READ) == 0) {
            // (An app from before permissions: iOS asks now, and the app hears of the change.)
            asked = true;
            HostPermissions.request(new String[] {READ}, ContactsProvider::onChanged);
        }
        db.beginTransaction();
        try {
            db.delete("c", null, null);
            db.delete("d", null, null);
            JSONArray people = json == null ? new JSONArray() : new JSONArray(json);
            Set<Long> there = new HashSet<>();
            ids.beginTransaction();
            try {
                for (int i = 0; i < people.length(); i++) there.add(fill(people.getJSONObject(i)));
                ids.setTransactionSuccessful();
            } finally {
                ids.endTransaction();
            }
            for (Map.Entry<Long, String> p : picked.entrySet()) {
                String one = there.contains(p.getKey()) ? null : picked(p.getValue());
                if (one != null) fill(new JSONObject(one));
            }
            db.setTransactionSuccessful();
        } catch (JSONException e) {
            Log.e(TAG, "contacts", e);
        } finally {
            db.endTransaction();
        }
    }

    private long idOf(String ident, ContentValues c) {
        String[] args = {ident};
        for (int i = 0; i < 2; i++) {
            try (Cursor q = ids.rawQuery("SELECT _id, starred, pinned, custom_ringtone, send_to_voicemail FROM ids WHERE ident = ?", args)) {
                if (q.moveToFirst()) {
                    DatabaseUtils.cursorRowToContentValues(q, c);
                    return q.getLong(0);
                }
            }
            ContentValues v = new ContentValues();
            v.put("ident", ident);
            ids.insert("ids", null, v);
        }
        throw new IllegalStateException("contact ids");
    }

    private String identOf(long id) {
        try (Cursor q = ids.rawQuery("SELECT ident FROM ids WHERE _id = " + id, null)) {
            return q.moveToFirst() ? q.getString(0) : null;
        }
    }

    /** A contact's rows. */
    private long fill(JSONObject o) throws JSONException {
        String ident = o.getString("id");
        ContentValues c = new ContentValues();
        long id = idOf(ident, c);
        c.put("lookup", ident.replaceAll("[^A-Za-z0-9-]", "."));
        List<ContentValues> rows = rows(o);
        for (int i = 0; i < rows.size() && i < ROWS; i++) {
            ContentValues v = rows.get(i);
            v.put("_id", id * ROWS + i);
            v.put("raw_contact_id", id);
            db.insertOrThrow("d", null, v);
        }
        db.insertOrThrow("c", null, c);
        describe(id, o.optString("display", ""));
        return id;
    }

    private static final String[] NAME = {StructuredName.GIVEN_NAME, "given", StructuredName.FAMILY_NAME, "family",
            StructuredName.PREFIX, "prefix", StructuredName.MIDDLE_NAME, "middle", StructuredName.SUFFIX, "suffix",
            StructuredName.PHONETIC_GIVEN_NAME, "phoneticGiven", StructuredName.PHONETIC_MIDDLE_NAME, "phoneticMiddle",
            StructuredName.PHONETIC_FAMILY_NAME, "phoneticFamily"};
    private static final String[] POSTAL = {StructuredPostal.STREET, "street", StructuredPostal.CITY, "city",
            StructuredPostal.REGION, "region", StructuredPostal.POSTCODE, "postcode", StructuredPostal.COUNTRY, "country"};
    /** The kinds with a value (data1), a type (data2) and a label (data3): their names in the JSON. */
    private static final String[] KINDS = {Phone.CONTENT_ITEM_TYPE, "phones", Email.CONTENT_ITEM_TYPE, "emails",
            StructuredPostal.CONTENT_ITEM_TYPE, "addresses", Website.CONTENT_ITEM_TYPE, "urls", Relation.CONTENT_ITEM_TYPE, "relations",
            Event.CONTENT_ITEM_TYPE, "dates", Im.CONTENT_ITEM_TYPE, "ims"};

    private static ContentValues row(List<ContentValues> rows, String type) {
        ContentValues v = new ContentValues();
        v.put("mimetype", type);
        rows.add(v);
        return v;
    }

    private static void copy(JSONObject from, String key, ContentValues to, String column) {
        String s = from.optString(key, "");
        if (!s.isEmpty()) to.put(column, s);
    }

    private static List<ContentValues> rows(JSONObject o) throws JSONException {
        List<ContentValues> rows = new ArrayList<>();
        JSONObject name = o.optJSONObject("name");
        if (name != null) {
            ContentValues v = row(rows, StructuredName.CONTENT_ITEM_TYPE);
            copy(o, "display", v, StructuredName.DISPLAY_NAME);
            for (int i = 0; i < NAME.length; i += 2) copy(name, NAME[i + 1], v, NAME[i]);
        }
        if (o.has("nickname")) {
            ContentValues v = row(rows, Nickname.CONTENT_ITEM_TYPE);
            v.put(Nickname.NAME, o.getString("nickname"));
            v.put(Nickname.TYPE, Nickname.TYPE_DEFAULT);
        }
        if (o.has("company") || o.has("title") || o.has("department")) {
            ContentValues v = row(rows, Organization.CONTENT_ITEM_TYPE);
            copy(o, "company", v, Organization.COMPANY);
            copy(o, "title", v, Organization.TITLE);
            copy(o, "department", v, Organization.DEPARTMENT);
            v.put(Organization.TYPE, Organization.TYPE_WORK);
        }
        for (int k = 0; k < KINDS.length; k += 2) {
            JSONArray list = o.optJSONArray(KINDS[k + 1]);
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject item = list.getJSONObject(i);
                ContentValues v = row(rows, KINDS[k]);
                copy(item, "v", v, "data1");
                v.put("data2", item.optInt("t"));
                copy(item, "l", v, "data3");
                if (KINDS[k].equals(Phone.CONTENT_ITEM_TYPE)) normalize(v);
                if (KINDS[k].equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
                    for (int p = 0; p < POSTAL.length; p += 2) copy(item, POSTAL[p + 1], v, POSTAL[p]);
                }
                if (KINDS[k].equals(Im.CONTENT_ITEM_TYPE)) {
                    v.put(Im.PROTOCOL, Im.PROTOCOL_CUSTOM);
                    copy(item, "service", v, Im.CUSTOM_PROTOCOL);
                }
            }
        }
        if (o.optBoolean("photo")) row(rows, Photo.CONTENT_ITEM_TYPE);  // (the picture itself: photos())
        return rows;
    }

    private static void normalize(ContentValues v) {
        String number = v.getAsString(Phone.NUMBER);
        if (number == null) return;
        String e164 = PhoneNumberUtils.formatNumberToE164(number, Locale.getDefault().getCountry());
        if (e164 != null) v.put(Phone.NORMALIZED_NUMBER, e164);
        else v.remove(Phone.NORMALIZED_NUMBER);
    }

    /** What the contact's own row says of its data: names, keys to sort by, whether it has numbers or a photo. */
    private void describe(long id, String display) {
        String given = "", family = "", nick = "", company = "", phone = "", email = "", phonetic = "";
        long photo = -1;
        boolean named = false;
        try (Cursor q = db.rawQuery("SELECT * FROM d WHERE raw_contact_id = " + id + " ORDER BY _id DESC", null)) {
            int type = q.getColumnIndex("mimetype"), one = q.getColumnIndex("data1");
            while (q.moveToNext()) {
                String value = text(q, one);
                switch (q.getString(type)) {
                    case StructuredName.CONTENT_ITEM_TYPE:
                        given = text(q, q.getColumnIndex(StructuredName.GIVEN_NAME));
                        family = text(q, q.getColumnIndex(StructuredName.FAMILY_NAME));
                        phonetic = join(text(q, q.getColumnIndex(StructuredName.PHONETIC_FAMILY_NAME)),
                                text(q, q.getColumnIndex(StructuredName.PHONETIC_MIDDLE_NAME)), text(q, q.getColumnIndex(StructuredName.PHONETIC_GIVEN_NAME)));
                        if (display.isEmpty()) display = value;
                        named = !display.isEmpty();
                        break;
                    case Nickname.CONTENT_ITEM_TYPE: nick = value; break;
                    case Organization.CONTENT_ITEM_TYPE: company = value.isEmpty() ? text(q, q.getColumnIndex(Organization.TITLE)) : value; break;
                    case Phone.CONTENT_ITEM_TYPE: phone = value; break;
                    case Email.CONTENT_ITEM_TYPE: email = value; break;
                    case Photo.CONTENT_ITEM_TYPE: photo = q.getLong(0); break;
                    default: break;
                }
            }
        }
        int source = ContactsContract.DisplayNameSources.STRUCTURED_NAME;
        if (!named) {
            source = !nick.isEmpty() ? ContactsContract.DisplayNameSources.NICKNAME
                    : !company.isEmpty() ? ContactsContract.DisplayNameSources.ORGANIZATION
                    : !phone.isEmpty() ? ContactsContract.DisplayNameSources.PHONE
                    : !email.isEmpty() ? ContactsContract.DisplayNameSources.EMAIL : ContactsContract.DisplayNameSources.UNDEFINED;
            display = !nick.isEmpty() ? nick : !company.isEmpty() ? company : !phone.isEmpty() ? phone : email;
        }
        String other = named && !given.isEmpty() && !family.isEmpty() ? family + ", " + given : display;
        ContentValues c = new ContentValues();
        c.put("display_name", display.isEmpty() ? null : display);
        c.put("display_name_alt", other.isEmpty() ? null : other);
        c.put("display_name_source", source);
        c.put("phonetic_name", phonetic.isEmpty() ? null : phonetic);
        c.put("sort_key", display);
        c.put("sort_key_alt", other);
        c.put("phonebook_label", label(display));
        c.put("phonebook_label_alt", label(other));
        c.put("has_phone_number", phone.isEmpty() ? 0 : 1);
        c.put("name_raw_contact_id", id);
        c.put("contact_last_updated_timestamp", System.currentTimeMillis());
        c.put("photo_id", photo < 0 ? null : photo);
        c.put("photo_file_id", photo < 0 ? null : id);
        c.put("photo_uri", photo < 0 ? null : "content://" + AUTHORITY + "/display_photo/" + id);
        c.put("photo_thumb_uri", photo < 0 ? null : "content://" + AUTHORITY + "/contacts/" + id + "/photo");
        db.update("c", c, "_id = " + id, null);
    }

    private static String text(Cursor q, int column) {
        String s = q.getType(column) == Cursor.FIELD_TYPE_BLOB ? null : q.getString(column);
        return s == null ? "" : s;
    }

    private static String join(String... parts) {
        StringBuilder s = new StringBuilder();
        for (String p : parts) if (p != null && !p.isEmpty()) s.append(s.length() > 0 ? " " : "").append(p);
        return s.toString();
    }

    private static String label(String name) {
        if (name.isEmpty()) return "…";
        int c = name.codePointAt(0);
        return Character.isLetter(c) ? new String(Character.toChars(c)).toUpperCase(Locale.getDefault()) : "#";
    }

    /** Called by contacts.mm: iOS's contacts have changed (or an app may see them now). */
    private static void onChanged() {
        ContactsProvider p = instance();
        p.stale = true;
        p.changed();
    }

    private void changed() { ContentServiceImpl.INSTANCE.changed(ContactsContract.AUTHORITY_URI); }

    /** The small pictures (data15), for a query that may want them. */
    private void photos(String where) {
        Map<Long, Long> missing = new HashMap<>();
        try (Cursor q = db.rawQuery("SELECT _id, raw_contact_id FROM d WHERE mimetype = '" + Photo.CONTENT_ITEM_TYPE + "' AND data15 IS NULL"
                + (where == null ? "" : " AND " + where), null)) {
            while (q.moveToNext()) missing.put(q.getLong(0), q.getLong(1));
        }
        for (Map.Entry<Long, Long> m : missing.entrySet()) {
            byte[] picture = photo(identOf(m.getValue()), false);
            if (picture == null) continue;
            ContentValues v = new ContentValues();
            v.put("data15", picture);
            v.put(Photo.PHOTO_FILE_ID, m.getValue());
            db.update("d", v, "_id = " + m.getKey(), null);
        }
    }

    // ---- queries ----

    /** Where a URI points: a table (or view) and which of its rows. */
    private static final class Place {
        String table, where, order;
        long contact;      // the only one it is about, or 0
        String type;       // its MIME type
        boolean photos;    // its rows may hold pictures

        Place(String table, String type) { this.table = table; this.type = type; }
        Place and(String clause) {
            where = where == null ? clause : where + " AND (" + clause + ")";
            return this;
        }
        Place of(long id, String column) {
            contact = id;
            return and(column + " = " + id);
        }
        Place by(String order) { this.order = order; return this; }
        Place pictures() { photos = true; return this; }
    }

    private static final String BY_NAME = "sort_key COLLATE LOCALIZED ASC";

    private static long number(List<String> path, int at) {
        try {
            return Long.parseLong(path.get(at));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Unknown URI: " + path);
        }
    }

    private long byLookup(String key) {
        try (Cursor q = db.rawQuery("SELECT _id FROM c WHERE lookup = ?", new String[] {key})) {
            return q.moveToFirst() ? q.getLong(0) : -1;
        }
    }

    private Place place(Uri uri) {
        List<String> p = uri.getPathSegments();
        String first = p.isEmpty() ? "" : p.get(0), second = p.size() > 1 ? p.get(1) : "";
        String last = p.size() > 2 ? uri.getLastPathSegment() : "";
        switch (first) {
            case "contacts": return contacts(p, second, last, uri);
            case "raw_contacts": {
                if (p.size() == 1) return new Place("raw_contacts", "vnd.android.cursor.dir/raw_contact");
                long id = number(p, 1);
                if (p.size() == 2) return new Place("raw_contacts", "vnd.android.cursor.item/raw_contact").of(id, "_id");
                if (last.equals("data")) return new Place("data", "vnd.android.cursor.dir/data").of(id, "raw_contact_id").pictures();
                if (last.equals("entity")) return new Place("entities", "vnd.android.cursor.dir/raw_contact_entity").of(id, "raw_contact_id").pictures();
                if (last.equals("display_photo")) return new Place("raw_contacts", "image/jpeg").of(id, "_id");
                break;
            }
            case "raw_contact_entities": return new Place("entities", "vnd.android.cursor.dir/raw_contact_entity").pictures();
            case "data": return data(p, second, last);
            case "phone_lookup":
            case "phone_lookup_enterprise": {
                if (p.size() < 2) break;
                boolean sip = uri.getBooleanQueryParameter("sip", false);
                return new Place("phone_lookup", "vnd.android.cursor.dir/phone_lookup")
                        .and(sip ? "0" : "data_id IN (" + sameNumber(second) + ")");
            }
            case "display_photo":
                if (p.size() == 2) return new Place("contacts", "image/jpeg").of(number(p, 1), "_id");
                break;
            case "profile":  // iOS does not tell which contact the user is
                if (last.equals("data") || second.equals("data")) return new Place("data", "vnd.android.cursor.dir/data").and("0");
                if (second.equals("raw_contacts")) return new Place("raw_contacts", "vnd.android.cursor.dir/raw_contact").and("0");
                return new Place("contacts", "vnd.android.cursor.item/contact").and("0");
            case "groups":
            case "groups_summary": return new Place("groups", "vnd.android.cursor.dir/group");
            case "settings": return new Place("settings", "vnd.android.cursor.dir/setting");
            case "deleted_contacts": return new Place("deleted_contacts", "vnd.android.cursor.dir/deleted_contact");
            case "aggregation_exceptions": return new Place("agg_exceptions", "vnd.android.cursor.dir/aggregation_exception");
            case "provider_status": return new Place("status", null);
            case "directories":
            case "directories_enterprise": {
                Place d = new Place("directories", "vnd.android.cursor.dir/contact_directories");
                return p.size() == 2 ? d.and("_id = " + number(p, 1)) : d;
            }
            default: break;
        }
        throw new IllegalArgumentException("Unknown URI: " + uri);
    }

    private Place contacts(List<String> p, String second, String last, Uri uri) {
        String dir = "vnd.android.cursor.dir/contact";
        switch (second) {
            case "": return new Place("contacts", dir).by(null);
            case "filter": return new Place("contacts", dir).and("_id IN (" + matching(p.size() > 2 ? last : "", true, true) + ")").by(BY_NAME);
            case "strequent":
                if (p.size() > 2 && !last.equals("filter")) {
                    return new Place("contacts", dir).and("starred = 1").and("_id IN (" + matching(last, true, true) + ")").by(BY_NAME);
                }
                return new Place("contacts", dir).and("starred = 1").by(BY_NAME);
            case "frequent": return new Place("contacts", dir).and("0");
            case "group": return new Place("contacts", dir).and("0");
            case "as_vcard":
            case "as_multi_vcard": {
                Set<Long> all = new LinkedHashSet<>();
                for (String key : last.split(":")) all.add(byLookup(Uri.decode(key)));
                Place v = new Place("contacts", "text/x-vcard").and("_id IN (" + TextUtils.join(",", all) + ")");
                if (all.size() == 1) v.contact = all.iterator().next();
                return v;
            }
            default: break;
        }
        long id;
        int next;
        if (second.equals("lookup") && p.size() > 2) {
            id = byLookup(p.get(2));
            next = 3;
            if (p.size() > 3 && !p.get(3).isEmpty() && Character.isDigit(p.get(3).charAt(0))) {
                if (id < 0) id = number(p, 3);  // (the key is another one now: the id may still be right)
                next = 4;
            }
        } else {
            id = number(p, 1);
            next = 2;
        }
        String part = p.size() > next ? p.get(next) : "";
        switch (part) {
            case "": return new Place("contacts", "vnd.android.cursor.item/contact").of(id, "_id");
            case "data": return new Place("data", "vnd.android.cursor.dir/data").of(id, "contact_id").pictures();
            case "entities": return new Place("entities", "vnd.android.cursor.dir/contact").of(id, "contact_id").pictures();
            case "photo": return new Place("data", "vnd.android.cursor.item/photo").of(id, "contact_id")
                    .and("mimetype = '" + Photo.CONTENT_ITEM_TYPE + "'").pictures();
            case "display_photo": return new Place("contacts", "image/jpeg").of(id, "_id");
            case "suggestions": return new Place("contacts", dir).and("0");
            default: throw new IllegalArgumentException("Unknown URI: " + uri);
        }
    }

    private Place data(List<String> p, String second, String last) {
        if (p.size() == 1) return new Place("data", "vnd.android.cursor.dir/data").pictures();
        String kind;
        switch (second) {
            case "phones": kind = Phone.CONTENT_ITEM_TYPE; break;
            case "callables": kind = Phone.CONTENT_ITEM_TYPE; break;
            case "emails": kind = Email.CONTENT_ITEM_TYPE; break;
            case "postals": kind = StructuredPostal.CONTENT_ITEM_TYPE; break;
            case "contactables": kind = null; break;
            default: {
                long id = number(p, 1);
                Place one = new Place("data", null).and("_id = " + id).pictures();
                one.contact = id / ROWS;
                try (Cursor q = db.rawQuery("SELECT mimetype FROM d WHERE _id = " + id, null)) {
                    if (q.moveToFirst()) one.type = q.getString(0);
                }
                return one;
            }
        }
        String is = kind == null ? "mimetype IN ('" + Phone.CONTENT_ITEM_TYPE + "', '" + Email.CONTENT_ITEM_TYPE + "')" : "mimetype = '" + kind + "'";
        Place all = new Place("data", kind == null ? "vnd.android.cursor.dir/contact" : kind.replace("cursor.item", "cursor.dir")).and(is);
        if (p.size() == 2) return all;
        String third = p.get(2), what = p.size() > 3 ? last : "";
        if (third.equals("filter") || third.equals("filter_enterprise")) {
            boolean phones = Phone.CONTENT_ITEM_TYPE.equals(kind) || kind == null, emails = !Phone.CONTENT_ITEM_TYPE.equals(kind);
            String named = "contact_id IN (" + matching(what, false, false) + ")";
            StringBuilder also = new StringBuilder(named);
            String digits = PhoneNumberUtils.normalizeNumber(what);
            if (phones && !digits.isEmpty()) also.append(" OR _id IN (").append(numbersWith(digits)).append(')');
            if (emails && !what.isEmpty()) {
                also.append(" OR (mimetype = '" + Email.CONTENT_ITEM_TYPE + "' AND data1 LIKE ")
                        .append(DatabaseUtils.sqlEscapeString(what.replaceAll("[%_]", "") + "%")).append(')');
            }
            return all.and(also.toString()).by(BY_NAME);
        }
        if (third.equals("lookup") || third.equals("lookup_enterprise")) {
            return all.and(what.isEmpty() ? "0" : "UPPER(data1) = UPPER(" + DatabaseUtils.sqlEscapeString(address(what)) + ")");
        }
        long id = number(p, 2);
        Place one = all.and("_id = " + id);
        one.type = kind;
        one.contact = id / ROWS;
        return one;
    }

    private static String address(String email) {
        int from = email.indexOf('<'), to = email.lastIndexOf('>');
        return (from >= 0 && to > from ? email.substring(from + 1, to) : email).trim();
    }

    /** The data ids of numbers that are the same phone's, written however. */
    private String sameNumber(String number) {
        List<Long> found = new ArrayList<>();
        try (Cursor q = db.rawQuery("SELECT _id, data1, data4 FROM d WHERE mimetype = '" + Phone.CONTENT_ITEM_TYPE + "'", null)) {
            String e164 = PhoneNumberUtils.formatNumberToE164(number, Locale.getDefault().getCountry());
            while (q.moveToNext()) {
                if (e164 != null && e164.equals(q.getString(2)) || PhoneNumberUtils.compare(number, text(q, 1))) found.add(q.getLong(0));
            }
        }
        return TextUtils.join(",", found);
    }

    private String numbersWith(String digits) {
        List<Long> found = new ArrayList<>();
        try (Cursor q = db.rawQuery("SELECT _id, data1, data4 FROM d WHERE mimetype = '" + Phone.CONTENT_ITEM_TYPE + "'", null)) {
            while (q.moveToNext()) {
                if (PhoneNumberUtils.normalizeNumber(text(q, 1)).contains(digits) || text(q, 2).contains(digits)) found.add(q.getLong(0));
            }
        }
        return TextUtils.join(",", found);
    }

    /** The ids of the contacts with these words: each begins one of a name's (of a number, or an address). */
    private String matching(String words, boolean phones, boolean emails) {
        Set<Long> found = new LinkedHashSet<>();
        String[] wanted = words.trim().toLowerCase(Locale.getDefault()).split("\\s+");
        if (words.trim().isEmpty()) return "";
        try (Cursor q = db.rawQuery("SELECT raw_contact_id, mimetype, data1, data4 FROM d WHERE mimetype IN ('" + StructuredName.CONTENT_ITEM_TYPE + "','"
                + Nickname.CONTENT_ITEM_TYPE + "','" + Organization.CONTENT_ITEM_TYPE + "'" + (emails ? ",'" + Email.CONTENT_ITEM_TYPE + "'" : "") + ")", null)) {
            while (q.moveToNext()) {
                String has = (text(q, 2) + " " + (Organization.CONTENT_ITEM_TYPE.equals(q.getString(1)) ? text(q, 3) : "")).toLowerCase(Locale.getDefault());
                String[] words2 = has.split("[\\s,.\"()-]+");
                boolean all = true;
                for (String w : wanted) {
                    boolean one = has.startsWith(w);
                    for (String h : words2) one |= h.startsWith(w);
                    all &= one;
                }
                if (all) found.add(q.getLong(0));
            }
        }
        String digits = PhoneNumberUtils.normalizeNumber(words);
        if (phones && digits.length() > 0 && !words.matches(".*\\p{L}.*")) {
            for (String id : numbersWith(digits).split(",")) if (!id.isEmpty()) found.add(Long.parseLong(id) / ROWS);
        }
        return TextUtils.join(",", found);
    }

    private void check(String permission, long contact) {
        if (HostPermissions.check(permission) == 0 || contact > 0 && picked.containsKey(contact)) return;
        throw new SecurityException("Permission Denial: " + (permission.equals(READ) ? "reading " : "writing ") + info().name
                + " uri content://" + AUTHORITY + " from pid=" + Process.myPid() + ", uid=" + Process.myUid() + " requires " + permission
                + ", or grantUriPermission()");
    }

    @Override public boolean onCreate() { return true; }

    @Override public synchronized Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        refresh();
        Place p = place(uri);
        check(READ, p.contact);
        String directory = uri.getQueryParameter(ContactsContract.DIRECTORY_PARAM_KEY);
        if (directory != null && !directory.isEmpty() && !directory.equals("0")) p.and("0");
        if (p.table.equals("raw_contacts") && (selection == null || !selection.contains("deleted"))) p.and("deleted = 0");
        if (uri.getBooleanQueryParameter("visible_contacts_only", false) && p.table.equals("contacts")) p.and("in_visible_group = 1");
        if (p.photos && (projection == null || Arrays.asList(projection).contains("data15"))) {
            photos(p.contact > 0 ? "raw_contact_id = " + p.contact : null);
        }
        String where = p.where;
        if (selection != null && !selection.isEmpty()) where = where == null ? selection : "(" + where + ") AND (" + selection + ")";
        String order = sort != null && !sort.isEmpty() ? sort : p.order;
        Cursor c = db.query(p.table, projection, where, args, null, null, order, uri.getQueryParameter(ContactsContract.LIMIT_PARAM_KEY));
        c.getCount();  // (whatever is wrong with the query, the app hears of it here)
        if (uri.getBooleanQueryParameter(ContactsContract.Contacts.EXTRA_ADDRESS_BOOK_INDEX, false)) index(c, p.table, where, args, order);
        c.setNotificationUri(getContext().getContentResolver(), ContactsContract.AUTHORITY_URI);
        return c;
    }

    /** The letters of a list with section headers, and how many contacts each has. */
    private void index(Cursor c, String table, String where, String[] args, String order) {
        String label = order != null && order.contains("_alt") ? "phonebook_label_alt" : "phonebook_label";
        List<String> titles = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        try (Cursor q = db.query(table, new String[] {label}, where, args, null, null, order)) {
            while (q.moveToNext()) {
                String t = q.getString(0);
                int last = titles.size() - 1;
                if (last >= 0 && titles.get(last).equals(t)) {
                    counts.set(last, counts.get(last) + 1);
                } else {
                    titles.add(t);
                    counts.add(1);
                }
            }
        }
        int[] n = new int[counts.size()];
        for (int i = 0; i < n.length; i++) n[i] = counts.get(i);
        Bundle extras = new Bundle();
        extras.putStringArray(ContactsContract.Contacts.EXTRA_ADDRESS_BOOK_INDEX_TITLES, titles.toArray(new String[0]));
        extras.putIntArray(ContactsContract.Contacts.EXTRA_ADDRESS_BOOK_INDEX_COUNTS, n);
        c.setExtras(extras);
    }

    @Override public synchronized String getType(Uri uri) {
        refresh();
        return place(uri).type;
    }

    // ---- photos and business cards ----

    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        byte[] bytes;
        synchronized (this) {
            refresh();
            Place p = place(uri);
            check(mode.contains("w") ? WRITE : READ, p.contact);
            if ("text/x-vcard".equals(p.type)) {
                bytes = cards(p);
            } else if (p.contact > 0 && ("image/jpeg".equals(p.type) || "vnd.android.cursor.item/photo".equals(p.type))) {
                if (mode.contains("w")) return newPhoto(p.contact);
                bytes = photo(identOf(p.contact), "image/jpeg".equals(p.type));
            } else {
                bytes = null;
            }
        }
        if (bytes == null) throw new FileNotFoundException("No file for " + uri);
        try {
            File f = File.createTempFile("contact", null, getContext().getCacheDir());
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(bytes);
            }
            ParcelFileDescriptor fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
            f.delete();
            return new AssetFileDescriptor(fd, 0, bytes.length);
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
    }

    private byte[] cards(Place p) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        try (Cursor q = db.query("contacts", new String[] {"_id"}, p.where, null, null, null, null)) {
            while (q.moveToNext()) {
                byte[] card = vcard(identOf(q.getLong(0)));
                if (card != null) all.write(card, 0, card.length);
            }
        }
        return all.size() == 0 ? null : all.toByteArray();
    }

    /** Where the app writes a contact's new picture. */
    private AssetFileDescriptor newPhoto(long contact) throws FileNotFoundException {
        try {
            File f = File.createTempFile("contact", null, getContext().getCacheDir());
            int mode = ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_TRUNCATE;
            android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
            return new AssetFileDescriptor(ParcelFileDescriptor.open(f, mode, main, e -> {
                byte[] picture = new byte[(int) f.length()];
                try (java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(f))) {
                    in.readFully(picture);
                } catch (IOException x) {
                    Log.w(TAG, "photo", x);
                }
                f.delete();
                if (e != null || picture.length == 0) return;
                ContentValues v = new ContentValues();
                v.put("mimetype", Photo.CONTENT_ITEM_TYPE);
                v.put("raw_contact_id", contact);
                v.put(Photo.PHOTO, picture);
                insert(ContactsContract.Data.CONTENT_URI, v);
            }), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
        } catch (IOException e) {
            throw new FileNotFoundException(e.toString());
        }
    }

    // ---- changes ----

    private boolean batch;
    /** What has changed since iOS was told: raw contacts, and the kinds of their data. */
    private final Map<Long, Set<String>> unsaved = new LinkedHashMap<>();
    /** Raw contacts that iOS has not heard of. */
    private final Set<Long> drafts = new HashSet<>();

    @Override public synchronized ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations) throws OperationApplicationException {
        refresh();
        batch = true;
        boolean done = false;
        try {
            ContentProviderResult[] results = super.applyBatch(operations);
            done = true;
            batch = false;
            if (!save()) throw new OperationApplicationException("iOS did not save the contact");
            return results;
        } finally {
            batch = false;
            if (!done) forget();
        }
    }

    @Override public synchronized int bulkInsert(Uri uri, ContentValues[] values) {
        refresh();
        boolean nested = batch;
        batch = true;
        try {
            for (ContentValues v : values) insert(uri, v);
        } finally {
            batch = nested;
        }
        if (!batch) save();
        return values.length;
    }

    /** As if nothing had been written since the last save(). */
    private void forget() {
        unsaved.clear();
        for (long id : drafts) ids.delete("ids", "_id = " + id, null);
        drafts.clear();
        stale = true;
    }

    private void touch(long raw, String type) {
        unsaved.computeIfAbsent(raw, k -> new HashSet<>()).add(type);
    }

    /** iOS gets what has changed. */
    private boolean save() {
        if (unsaved.isEmpty()) return true;
        boolean ok = true, any = false;
        for (Map.Entry<Long, Set<String>> u : new ArrayList<>(unsaved.entrySet())) {
            long raw = u.getKey();
            boolean isNew = drafts.contains(raw);
            List<ContentValues> rows = new ArrayList<>();
            try (Cursor q = db.rawQuery("SELECT * FROM d WHERE raw_contact_id = " + raw + " ORDER BY _id", null)) {
                while (q.moveToNext()) {
                    ContentValues v = new ContentValues();
                    DatabaseUtils.cursorRowToContentValues(q, v);
                    rows.add(v);
                }
            }
            String saved = null;
            try {
                JSONObject o = json(rows, u.getValue());
                if (!isNew) o.put("id", identOf(raw));
                saved = save(o.toString());
            } catch (JSONException e) {
                Log.e(TAG, "contact", e);
            }
            if (saved == null) {
                ok = false;
                continue;
            }
            any = true;
            if (isNew) {
                ContentValues v = new ContentValues();
                v.put("ident", saved);
                ids.update("ids", v, "_id = " + raw, null);
                drafts.remove(raw);
                v.clear();
                v.put("lookup", saved.replaceAll("[^A-Za-z0-9-]", "."));
                db.update("c", v, "_id = " + raw, null);
            }
            describe(raw, "");
            unsaved.remove(raw);
        }
        if (!ok) forget();
        if (any) changed();
        return ok;
    }

    /** Those kinds of the rows, as contacts.mm wants them. */
    private static JSONObject json(List<ContentValues> rows, Set<String> kinds) throws JSONException {
        JSONObject o = new JSONObject();
        // (A kind without a row has none any more.)
        if (kinds.contains(StructuredName.CONTENT_ITEM_TYPE)) o.put("name", new JSONObject());
        if (kinds.contains(Nickname.CONTENT_ITEM_TYPE)) o.put("nickname", "");
        if (kinds.contains(Organization.CONTENT_ITEM_TYPE)) o.put("company", "").put("title", "").put("department", "");
        if (kinds.contains(Photo.CONTENT_ITEM_TYPE)) o.put("image", "");
        for (int k = 0; k < KINDS.length; k += 2) if (kinds.contains(KINDS[k])) o.put(KINDS[k + 1], new JSONArray());
        for (ContentValues v : rows) {
            String type = v.getAsString("mimetype"), value = v.get("data1") instanceof byte[] ? null : v.getAsString("data1");
            if (!kinds.contains(type)) continue;
            switch (type) {
                case StructuredName.CONTENT_ITEM_TYPE:
                    for (int i = 0; i < NAME.length; i += 2) o.getJSONObject("name").put(NAME[i + 1], v.getAsString(NAME[i]));
                    break;
                case Nickname.CONTENT_ITEM_TYPE:
                    o.put("nickname", value == null ? "" : value);
                    break;
                case Organization.CONTENT_ITEM_TYPE:
                    o.put("company", value == null ? "" : value);
                    if (v.getAsString(Organization.TITLE) != null) o.put("title", v.getAsString(Organization.TITLE));
                    if (v.getAsString(Organization.DEPARTMENT) != null) o.put("department", v.getAsString(Organization.DEPARTMENT));
                    break;
                case Photo.CONTENT_ITEM_TYPE:
                    if (v.getAsByteArray(Photo.PHOTO) != null) o.put("image", Base64.encodeToString(v.getAsByteArray(Photo.PHOTO), Base64.NO_WRAP));
                    break;
                default:
                    for (int k = 0; k < KINDS.length; k += 2) {
                        if (!KINDS[k].equals(type)) continue;
                        JSONObject item = new JSONObject().put("v", value).put("t", type(v, type)).put("l", v.getAsString("data3"));
                        if (type.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
                            for (int i = 0; i < POSTAL.length; i += 2) item.put(POSTAL[i + 1], v.getAsString(POSTAL[i]));
                        }
                        if (type.equals(Im.CONTENT_ITEM_TYPE)) item.put("service", v.getAsString(Im.CUSTOM_PROTOCOL));
                        o.getJSONArray(KINDS[k + 1]).put(item);
                    }
                    break;
            }
        }
        return o;
    }

    private static int type(ContentValues v, String kind) {
        String t = v.getAsString("data2");
        try {
            if (t != null) return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            // (nonsense: none)
        }
        switch (kind) {
            case Phone.CONTENT_ITEM_TYPE: return Phone.TYPE_OTHER;
            case Website.CONTENT_ITEM_TYPE: return Website.TYPE_OTHER;
            case Relation.CONTENT_ITEM_TYPE: return Relation.TYPE_CUSTOM;
            case Event.CONTENT_ITEM_TYPE: return Event.TYPE_OTHER;
            default: return Email.TYPE_OTHER;
        }
    }

    /** What the provider works out from what the app gave: a name's parts or the whole, a number's other form. */
    private static void complete(ContentValues v, String type) {
        if (type.equals(Phone.CONTENT_ITEM_TYPE)) normalize(v);
        if (type.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
            boolean parts = false;
            for (int i = 0; i < POSTAL.length; i += 2) parts |= v.containsKey(POSTAL[i]);
            String all = v.getAsString(StructuredPostal.FORMATTED_ADDRESS);
            if (all != null && !parts) v.put(StructuredPostal.STREET, all);
            if (all == null && parts) {
                v.put(StructuredPostal.FORMATTED_ADDRESS, join(v.getAsString(StructuredPostal.STREET), v.getAsString(StructuredPostal.CITY),
                        v.getAsString(StructuredPostal.REGION), v.getAsString(StructuredPostal.POSTCODE), v.getAsString(StructuredPostal.COUNTRY)));
            }
        }
        if (!type.equals(StructuredName.CONTENT_ITEM_TYPE)) return;
        boolean parts = false;
        for (int i = 0; i < 10; i += 2) parts |= !TextUtils.isEmpty(v.getAsString(NAME[i]));
        String whole = v.getAsString(StructuredName.DISPLAY_NAME);
        if (parts) {
            if (TextUtils.isEmpty(whole)) {
                String suffix = v.getAsString(StructuredName.SUFFIX);
                v.put(StructuredName.DISPLAY_NAME, join(v.getAsString(StructuredName.PREFIX), v.getAsString(StructuredName.GIVEN_NAME),
                        v.getAsString(StructuredName.MIDDLE_NAME), v.getAsString(StructuredName.FAMILY_NAME)) + (TextUtils.isEmpty(suffix) ? "" : ", " + suffix));
            }
        } else if (!TextUtils.isEmpty(whole)) {
            // "Family, Given Middle", or "Given Middle Family"
            int comma = whole.indexOf(',');
            String[] w = (comma < 0 ? whole : whole.substring(comma + 1)).trim().split("\\s+");
            int n = comma < 0 && w.length > 1 ? w.length - 1 : w.length;
            v.put(StructuredName.GIVEN_NAME, w[0]);
            if (n > 1) v.put(StructuredName.MIDDLE_NAME, join(Arrays.copyOfRange(w, 1, n)));
            if (comma > 0) v.put(StructuredName.FAMILY_NAME, whole.substring(0, comma).trim());
            else if (n < w.length) v.put(StructuredName.FAMILY_NAME, w[n]);
        }
    }

    /** `values` with the columns that there are, ContactsContract's own ways to name them included. */
    private static ContentValues only(ContentValues values, Set<String> columns) {
        ContentValues v = new ContentValues();
        for (Map.Entry<String, Object> e : values.valueSet()) {
            if (columns.contains(e.getKey())) put(v, e.getKey(), e.getValue());
        }
        return v;
    }

    private static void put(ContentValues v, String key, Object value) {
        if (value == null) v.putNull(key);
        else if (value instanceof byte[]) v.put(key, (byte[]) value);
        else if (value instanceof Boolean) v.put(key, (Boolean) value ? 1 : 0);
        else v.put(key, value.toString());
    }

    @Override public synchronized Uri insert(Uri uri, ContentValues values) {
        refresh();
        check(WRITE, 0);
        List<String> p = uri.getPathSegments();
        String first = p.isEmpty() ? "" : p.get(0);
        ContentValues in = values == null ? new ContentValues() : new ContentValues(values);
        if (first.equals("raw_contacts") && p.size() == 1) {
            ContentValues none = new ContentValues();
            none.putNull("ident");
            long id = ids.insert("ids", null, none);
            ContentValues c = only(in, names(RAW));
            c.put("_id", id);
            db.insertOrThrow("c", null, c);
            drafts.add(id);  // (iOS hears of it with its first data)
            keep(id, in);
            return ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, id);
        }
        boolean ofRaw = first.equals("raw_contacts") && p.size() == 3 && p.get(2).equals("data");
        if (first.equals("data") && p.size() == 1 || ofRaw) {
            if (ofRaw) in.put("raw_contact_id", number(p, 1));
            Long raw = in.getAsLong("raw_contact_id");
            String type = in.getAsString("mimetype");
            if (raw == null) throw new IllegalArgumentException("raw_contact_id is required");
            if (TextUtils.isEmpty(type)) throw new IllegalArgumentException("mimetype is required");
            if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM c WHERE _id = " + raw, null) == 0) return null;
            ContentValues v = only(in, DATA_COLUMNS);
            complete(v, type);
            // (These there is one of.)
            boolean single = Arrays.asList(StructuredName.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, Organization.CONTENT_ITEM_TYPE,
                    Photo.CONTENT_ITEM_TYPE).contains(type);
            if (single) db.delete("d", "raw_contact_id = " + raw + " AND mimetype = '" + type + "'", null);
            long id = DatabaseUtils.longForQuery(db, "SELECT COALESCE(MAX(_id) + 1, " + raw * ROWS + ") FROM d WHERE raw_contact_id = " + raw, null);
            v.put("_id", id);
            v.put("raw_contact_id", raw);
            db.insertOrThrow("d", null, v);
            touch(raw, type);
            if (!batch && !save()) return null;
            return ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, id);
        }
        place(uri);
        return null;  // (no groups, accounts or statuses)
    }

    /** What iOS has no place for is kept here. */
    private void keep(long id, ContentValues values) {
        ContentValues own = only(values, new HashSet<>(Arrays.asList("starred", "pinned", "custom_ringtone", "send_to_voicemail")));
        if (own.size() == 0) return;
        ids.update("ids", own, "_id = " + id, null);
        db.update("c", own, "_id = " + id, null);
    }

    private List<long[]> rowsOf(Place p, String columns, String selection, String[] args) {
        String where = p.where;
        if (selection != null && !selection.isEmpty()) where = where == null ? selection : "(" + where + ") AND (" + selection + ")";
        List<long[]> rows = new ArrayList<>();
        try (Cursor q = db.query(p.table, columns.split(","), where, args, null, null, null)) {
            while (q.moveToNext()) rows.add(new long[] {q.getLong(0), q.getColumnCount() > 1 ? q.getLong(1) : q.getLong(0)});
        }
        return rows;
    }

    @Override public synchronized int update(Uri uri, ContentValues values, String selection, String[] args) {
        refresh();
        check(WRITE, 0);
        Place p = place(uri);
        if (p.table.equals("contacts") || p.table.equals("raw_contacts")) {
            List<long[]> rows = rowsOf(p, "_id", selection, args);
            for (long[] r : rows) keep(r[0], values);
            if (!rows.isEmpty()) changed();
            return rows.size();
        }
        if (!p.table.equals("data")) return 0;
        List<long[]> rows = rowsOf(p, "_id,raw_contact_id", selection, args);
        for (long[] r : rows) {
            ContentValues v = new ContentValues();
            try (Cursor q = db.rawQuery("SELECT * FROM d WHERE _id = " + r[0], null)) {
                if (q.moveToFirst()) DatabaseUtils.cursorRowToContentValues(q, v);
            }
            String type = v.getAsString("mimetype");
            ContentValues now = only(values, DATA_COLUMNS);
            now.remove("mimetype");
            if (type.equals(StructuredName.CONTENT_ITEM_TYPE)) {
                // The whole and its parts go together: the one that is given makes the other.
                boolean whole = now.containsKey(StructuredName.DISPLAY_NAME);
                for (int i = 0; i < 10 && whole; i += 2) v.remove(NAME[i]);
                if (!whole) v.remove(StructuredName.DISPLAY_NAME);
            }
            if (type.equals(StructuredPostal.CONTENT_ITEM_TYPE)) {
                boolean whole = now.containsKey(StructuredPostal.FORMATTED_ADDRESS);
                for (int i = 0; i < POSTAL.length && whole; i += 2) v.remove(POSTAL[i]);
                if (!whole) v.remove(StructuredPostal.FORMATTED_ADDRESS);
            }
            v.putAll(now);
            complete(v, type);
            db.delete("d", "_id = " + r[0], null);
            db.insertOrThrow("d", null, v);
            touch(r[1], type);
        }
        return batch || save() ? rows.size() : 0;
    }

    @Override public synchronized int delete(Uri uri, String selection, String[] args) {
        refresh();
        check(WRITE, 0);
        Place p = place(uri);
        if (p.table.equals("contacts") || p.table.equals("raw_contacts")) {
            int n = 0;
            for (long[] r : rowsOf(p, "_id", selection, args)) {
                boolean draft = drafts.remove(r[0]);
                if (!draft && !remove(identOf(r[0]))) continue;
                unsaved.remove(r[0]);
                picked.remove(r[0]);
                db.delete("c", "_id = " + r[0], null);
                db.delete("d", "raw_contact_id = " + r[0], null);
                ids.delete("ids", "_id = " + r[0], null);
                ContentValues v = new ContentValues();
                v.put("contact_id", r[0]);
                v.put("contact_deleted_timestamp", System.currentTimeMillis());
                db.insert("deleted_contacts", null, v);
                n++;
            }
            if (n > 0) changed();
            return n;
        }
        if (!p.table.equals("data")) return 0;
        List<long[]> rows = rowsOf(p, "_id,raw_contact_id", selection, args);
        for (long[] r : rows) {
            touch(r[1], DatabaseUtils.stringForQuery(db, "SELECT mimetype FROM d WHERE _id = " + r[0], null));
            db.delete("d", "_id = " + r[0], null);
        }
        return batch || save() ? rows.size() : 0;
    }

    // ---- iOS's screens (host-app/Sources/SystemApps.mm) ----

    private static final String SHOW_OR_CREATE = "com.android.contacts.action.SHOW_OR_CREATE_CONTACT";

    /** What the user is to pick: a row's MIME type; null if the intent is not about picking contacts. */
    private static String picks(Intent intent, String type) {
        boolean pick = Intent.ACTION_PICK.equals(intent.getAction());
        if (!pick && !Intent.ACTION_GET_CONTENT.equals(intent.getAction())) return null;
        Uri data = intent.getData();
        if (type == null) type = intent.getType();
        if (type == null && data != null && AUTHORITY.equals(data.getAuthority())) {
            List<String> p = data.getPathSegments();
            String last = p.isEmpty() ? "" : p.get(p.size() - 1);
            type = last.equals("phones") ? Phone.CONTENT_TYPE : last.equals("emails") ? Email.CONTENT_TYPE
                    : last.equals("postals") ? StructuredPostal.CONTENT_TYPE : ContactsContract.Contacts.CONTENT_TYPE;
        }
        // (before Android 2, a class of its own)
        if (type == null && data != null && "contacts".equals(data.getAuthority())) type = ContactsContract.Contacts.CONTENT_TYPE;
        if (type == null) return null;
        type = type.replace("cursor.dir", "cursor.item").replace("item/person", "item/contact");
        if (type.equals("vnd.android.cursor.item/phone")) type = Phone.CONTENT_ITEM_TYPE;
        return Arrays.asList(ContactsContract.Contacts.CONTENT_ITEM_TYPE, Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE,
                StructuredPostal.CONTENT_ITEM_TYPE).contains(type) ? type : null;
    }

    private static boolean isContact(Intent intent, String type) {
        Uri data = intent.getData();
        if (type == null) type = intent.getType();
        if (type != null && type.endsWith("contact") && type.startsWith("vnd.android.cursor.")) return true;
        return data != null && AUTHORITY.equals(data.getAuthority()) && !"text/x-vcard".equals(type);
    }

    static boolean takes(Intent intent, String type) {
        String a = intent.getAction();
        if (picks(intent, type) != null) return true;
        if (SHOW_OR_CREATE.equals(a)) return true;
        if (Intent.ACTION_INSERT.equals(a) || Intent.ACTION_INSERT_OR_EDIT.equals(a)) {
            return isContact(intent, type);
        }
        if (Intent.ACTION_VIEW.equals(a) || Intent.ACTION_EDIT.equals(a) || ContactsContract.QuickContact.ACTION_QUICK_CONTACT.equals(a)) {
            return intent.getData() != null && AUTHORITY.equals(intent.getData().getAuthority()) && isContact(intent, type)
                    && intent.getData().getPathSegments().size() > 1 && !intent.getData().toString().contains("vcard");
        }
        return false;
    }

    static SystemIntents.Request request(Intent intent, String type) {
        String pick = picks(intent, type);
        if (pick != null) {
            SystemIntents.Request r = new SystemIntents.Request("pick-contact");
            r.arg("what", pick.equals(Phone.CONTENT_ITEM_TYPE) ? "phones" : pick.equals(Email.CONTENT_ITEM_TYPE) ? "emails"
                    : pick.equals(StructuredPostal.CONTENT_ITEM_TYPE) ? "addresses" : null);
            r.answer = a -> instance().pickedResult(a, pick);
            return r;
        }
        String a = intent.getAction();
        if (Intent.ACTION_VIEW.equals(a) || Intent.ACTION_EDIT.equals(a) || ContactsContract.QuickContact.ACTION_QUICK_CONTACT.equals(a)) {
            String ident = instance().identOf(intent.getData());
            SystemIntents.Request r = new SystemIntents.Request("show-contact").arg("id", ident)
                    .arg("edit", Intent.ACTION_EDIT.equals(a) ? "1" : null);
            Uri uri = intent.getData();
            r.answer = x -> x == null || x.length == 0 ? null : new Intent().setData(uri);
            return r;
        }
        // A new contact; or these numbers and addresses for one that there is.
        SystemIntents.Request r = new SystemIntents.Request("new-contact").arg("json", given(intent))
                .arg("existing", Intent.ACTION_INSERT.equals(a) ? null : "1");
        r.answer = x -> instance().pickedResult(x, ContactsContract.Contacts.CONTENT_ITEM_TYPE);
        return r;
    }

    private synchronized String identOf(Uri uri) {
        try {
            refresh();
            return identOf(place(uri).contact);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The answer {contact, the value picked}: the contact's URI, or that of the value's row. */
    private Intent pickedResult(String[] a, String type) {
        if (a == null || a.length == 0) return null;
        long id;
        String lookup;
        long row = -1;
        synchronized (this) {
            open();
            id = idOf(a[0], new ContentValues());
            picked.put(id, a[0]);
            stale = true;
            refresh();
            try (Cursor q = db.rawQuery("SELECT lookup FROM c WHERE _id = " + id, null)) {
                if (!q.moveToFirst()) return null;
                lookup = q.getString(0);
            }
            if (!type.equals(ContactsContract.Contacts.CONTENT_ITEM_TYPE)) {
                try (Cursor q = db.rawQuery("SELECT _id, data1 FROM d WHERE raw_contact_id = " + id + " AND mimetype = '" + type + "' ORDER BY _id", null)) {
                    while (q.moveToNext()) {
                        if (row < 0 || a.length > 1 && a[1].equals(q.getString(1))) row = q.getLong(0);
                    }
                }
                if (row < 0) return null;
            }
        }
        Uri uri = row >= 0 ? ContentUris.withAppendedId(ContactsContract.Data.CONTENT_URI, row) : ContactsContract.Contacts.getLookupUri(id, lookup);
        return new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    /** ContactsContract.Intents.Insert's extras. */
    private static String given(Intent intent) {
        List<ContentValues> rows = new ArrayList<>();
        Bundle x = intent.getExtras();
        if (x == null) return null;
        String[] single = {ContactsContract.Intents.Insert.NAME, StructuredName.CONTENT_ITEM_TYPE,
                ContactsContract.Intents.Insert.COMPANY, Organization.CONTENT_ITEM_TYPE};
        for (int i = 0; i < single.length; i += 2) {
            CharSequence s = x.getCharSequence(single[i]);
            if (!TextUtils.isEmpty(s)) row(rows, single[i + 1]).put("data1", s.toString());
        }
        CharSequence title = x.getCharSequence(ContactsContract.Intents.Insert.JOB_TITLE);
        if (!TextUtils.isEmpty(title)) {
            ContentValues v = null;
            for (ContentValues r : rows) if (Organization.CONTENT_ITEM_TYPE.equals(r.getAsString("mimetype"))) v = r;
            (v == null ? row(rows, Organization.CONTENT_ITEM_TYPE) : v).put(Organization.TITLE, title.toString());
        }
        String[] many = {ContactsContract.Intents.Insert.PHONE, Phone.CONTENT_ITEM_TYPE, ContactsContract.Intents.Insert.SECONDARY_PHONE, Phone.CONTENT_ITEM_TYPE,
                ContactsContract.Intents.Insert.TERTIARY_PHONE, Phone.CONTENT_ITEM_TYPE, ContactsContract.Intents.Insert.EMAIL, Email.CONTENT_ITEM_TYPE,
                ContactsContract.Intents.Insert.SECONDARY_EMAIL, Email.CONTENT_ITEM_TYPE, ContactsContract.Intents.Insert.TERTIARY_EMAIL, Email.CONTENT_ITEM_TYPE,
                ContactsContract.Intents.Insert.POSTAL, StructuredPostal.CONTENT_ITEM_TYPE};
        for (int i = 0; i < many.length; i += 2) {
            CharSequence s = x.getCharSequence(many[i]);
            if (TextUtils.isEmpty(s)) continue;
            ContentValues v = row(rows, many[i + 1]);
            v.put("data1", s.toString());
            Object t = x.get(many[i] + "_type");
            if (t instanceof Integer) v.put("data2", (Integer) t);
            if (t instanceof CharSequence) {
                v.put("data2", 0);
                v.put("data3", t.toString());
            }
        }
        ArrayList<ContentValues> data = x.getParcelableArrayList(ContactsContract.Intents.Insert.DATA);
        if (data != null) rows.addAll(data);
        Uri to = intent.getData();  // (SHOW_OR_CREATE_CONTACT: tel: or mailto:)
        if (to != null && ("tel".equals(to.getScheme()) || "mailto".equals(to.getScheme()))) {
            row(rows, "tel".equals(to.getScheme()) ? Phone.CONTENT_ITEM_TYPE : Email.CONTENT_ITEM_TYPE).put("data1", to.getSchemeSpecificPart());
        }
        Set<String> kinds = new HashSet<>();
        for (ContentValues v : rows) {
            String type = v.getAsString("mimetype");
            if (type == null) continue;
            complete(v, type);
            kinds.add(type);
        }
        try {
            return rows.isEmpty() ? null : json(rows, kinds).toString();
        } catch (JSONException e) {
            return null;
        }
    }

    // ---- natives (contacts.mm) ----

    /** Every contact, as a JSON array; null without the permission. */
    private static native String all();
    /** One that the user picked. */
    private static native String picked(String ident);
    private static native byte[] photo(String ident, boolean full);
    private static native byte[] vcard(String ident);
    /** What there is of a new contact, or of the one with the "id"; its id, or null. */
    private static native String save(String json);
    private static native boolean remove(String ident);
}
