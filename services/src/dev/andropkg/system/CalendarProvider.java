package dev.andropkg.system;

import android.content.ContentProvider;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.OperationApplicationException;
import android.content.pm.ApplicationInfo;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.ExtendedProperties;
import android.provider.CalendarContract.Instances;
import android.provider.CalendarContract.Reminders;
import android.text.TextUtils;
import android.util.Log;
import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The "com.android.calendar" content provider (com.android.providers.calendar) on iOS's calendars
 * (natives: runtime/media/calendar.mm). They are read into a database of CalendarContract's tables:
 * the years around now, and others when an app asks for them; again whenever iOS says that something
 * has changed. What an app writes goes to iOS when its batch is over. iOS reminds the user itself.
 * What iOS has no place for (an app's own columns and properties, guests, since iOS lets no app
 * invite any) is kept here, for the app that wrote it.
 */
public final class CalendarProvider extends ContentProvider {
    static final String AUTHORITY = CalendarContract.AUTHORITY;
    private static final String TAG = "andropkg-calendar";
    private static final String READ = HostPermissions.CALENDAR, WRITE = "android.permission.WRITE_CALENDAR";
    private static final long DAY = 86400000L, YEAR = 365 * DAY;
    /** Reminders and guests are numbered within their event, so that they keep their ids. */
    private static final int ROWS = 1000;

    private static CalendarProvider instance;
    private static Object holder;

    /** CalendarContract's tables, in memory. */
    private SQLiteDatabase db;
    /** What must outlive the process: the ids, and what iOS has no place for. */
    private SQLiteDatabase ids;
    private volatile boolean stale = true;
    private boolean allowed, asked;
    /** The time whose events are here. */
    private long from, to;

    // ---- the provider ----

    static ProviderInfo info() {
        ProviderInfo info = new ProviderInfo();
        info.authority = AUTHORITY;
        info.name = "com.android.providers.calendar.CalendarProvider2";
        info.packageName = "com.android.providers.calendar";
        info.exported = info.grantUriPermissions = info.enabled = true;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = info.packageName;
        info.applicationInfo.uid = Process.myUid();
        return info;
    }

    static synchronized CalendarProvider instance() {
        if (instance == null) {
            instance = new CalendarProvider();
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

    private static final String ACCOUNT = "account_name TEXT, account_type TEXT";
    /** A calendar's columns that its events have too. */
    private static final String CALENDAR = ACCOUNT + ", calendar_color INTEGER, calendar_color_index TEXT, calendar_displayName TEXT,"
            + " calendar_access_level INTEGER, visible INTEGER DEFAULT 1, calendar_timezone TEXT, ownerAccount TEXT,"
            + " canOrganizerRespond INTEGER DEFAULT 1, canModifyTimeZone INTEGER DEFAULT 1, canPartiallyUpdate INTEGER DEFAULT 0,"
            + " maxReminders INTEGER DEFAULT 5, allowedReminders TEXT DEFAULT '0,1', allowedAvailability TEXT DEFAULT '0,1',"
            + " allowedAttendeeTypes TEXT DEFAULT '0,1,2', cal_sync1 TEXT, cal_sync2 TEXT, cal_sync3 TEXT, cal_sync4 TEXT, cal_sync5 TEXT,"
            + " cal_sync6 TEXT, cal_sync7 TEXT, cal_sync8 TEXT, cal_sync9 TEXT, cal_sync10 TEXT";
    private static final String ONLY_CALENDAR = "_sync_id TEXT, dirty INTEGER DEFAULT 0, mutators TEXT, deleted INTEGER DEFAULT 0, name TEXT,"
            + " sync_events INTEGER DEFAULT 1, calendar_location TEXT, isPrimary INTEGER DEFAULT 0";
    private static final String EVENT = "_sync_id TEXT, dirty INTEGER DEFAULT 0, mutators TEXT, deleted INTEGER DEFAULT 0, lastSynced INTEGER DEFAULT 0,"
            + " calendar_id INTEGER, title TEXT, description TEXT, eventLocation TEXT, eventColor INTEGER, eventColor_index TEXT,"
            + " eventStatus INTEGER DEFAULT 1, selfAttendeeStatus INTEGER DEFAULT 0, dtstart INTEGER, dtend INTEGER, duration TEXT,"
            + " eventTimezone TEXT, eventEndTimezone TEXT, allDay INTEGER DEFAULT 0, accessLevel INTEGER DEFAULT 0, availability INTEGER DEFAULT 0,"
            + " hasAlarm INTEGER DEFAULT 0, hasExtendedProperties INTEGER DEFAULT 0, rrule TEXT, rdate TEXT, exrule TEXT, exdate TEXT,"
            + " original_id INTEGER, original_sync_id TEXT, originalInstanceTime INTEGER, originalAllDay INTEGER, lastDate INTEGER,"
            + " hasAttendeeData INTEGER DEFAULT 1, guestsCanModify INTEGER DEFAULT 0, guestsCanInviteOthers INTEGER DEFAULT 1,"
            + " guestsCanSeeGuests INTEGER DEFAULT 1, organizer TEXT, isOrganizer INTEGER DEFAULT 1, customAppPackage TEXT, customAppUri TEXT,"
            + " uid2445 TEXT, sync_data1 TEXT, sync_data2 TEXT, sync_data3 TEXT, sync_data4 TEXT, sync_data5 TEXT, sync_data6 TEXT, sync_data7 TEXT,"
            + " sync_data8 TEXT, sync_data9 TEXT, sync_data10 TEXT";
    private static final String ATTENDEE = "event_id INTEGER, attendeeName TEXT, attendeeEmail TEXT, attendeeRelationship INTEGER DEFAULT 1,"
            + " attendeeType INTEGER DEFAULT 1, attendeeStatus INTEGER DEFAULT 0, attendeeIdentity TEXT, attendeeIdNamespace TEXT";
    private static final Set<String> CALENDAR_COLUMNS = names(CALENDAR), ONLY_CALENDAR_COLUMNS = names(ONLY_CALENDAR), EVENT_COLUMNS = names(EVENT),
            ATTENDEE_COLUMNS = names(ATTENDEE);
    /** What iOS keeps of an event or a calendar; the rest is ours to keep. */
    private static final Set<String> IOS_HAS = new HashSet<>(Arrays.asList("calendar_id", "title", "description", "eventLocation", "dtstart", "dtend",
            "duration", "eventTimezone", "allDay", "rrule", "availability", "hasAlarm", "calendar_displayName", "calendar_color", "original_id",
            "originalInstanceTime", "deleted", "dirty", "mutators", "lastDate", "account_name", "account_type", "calendar_access_level"));

    private static Set<String> names(String columns) {
        Set<String> names = new LinkedHashSet<>();
        for (String c : columns.replace("'0,1'", "").replace("'0,1,2'", "").split(",")) names.add(c.trim().split(" ")[0]);
        return names;
    }

    private static String list(String table, Set<String> columns) {
        StringBuilder s = new StringBuilder();
        for (String c : columns) s.append(s.length() > 0 ? ", " : "").append(table).append(c).append(" AS ").append(c);
        return s.toString();
    }

    private void open() {
        if (db != null) return;
        ids = SQLiteDatabase.openOrCreateDatabase(new File(AndroPkgSystem.dataDir, "andropkg_calendar.db"), null);
        ids.execSQL("CREATE TABLE IF NOT EXISTS ids (_id INTEGER PRIMARY KEY AUTOINCREMENT, ident TEXT UNIQUE)");
        ids.execSQL("CREATE TABLE IF NOT EXISTS kept (row INTEGER, name TEXT, value TEXT, PRIMARY KEY (row, name))");
        ids.execSQL("CREATE TABLE IF NOT EXISTS guests (_id INTEGER PRIMARY KEY AUTOINCREMENT, " + ATTENDEE + ")");
        ids.execSQL("CREATE TABLE IF NOT EXISTS properties (_id INTEGER PRIMARY KEY AUTOINCREMENT, event_id INTEGER, name TEXT, value TEXT)");
        db = SQLiteDatabase.create(null);
        db.execSQL("CREATE TABLE c (_id INTEGER PRIMARY KEY, " + CALENDAR + ", " + ONLY_CALENDAR + ")");
        db.execSQL("CREATE TABLE e (_id INTEGER PRIMARY KEY, " + EVENT + ")");
        db.execSQL("CREATE TABLE i (_id INTEGER PRIMARY KEY, event_id INTEGER, begin INTEGER, end INTEGER, startDay INTEGER, endDay INTEGER,"
                + " startMinute INTEGER, endMinute INTEGER, UNIQUE (event_id, begin))");
        db.execSQL("CREATE TABLE r (_id INTEGER PRIMARY KEY, event_id INTEGER, minutes INTEGER, method INTEGER DEFAULT 1)");
        db.execSQL("CREATE TABLE a (_id INTEGER PRIMARY KEY, " + ATTENDEE + ")");
        db.execSQL("CREATE TABLE p (_id INTEGER PRIMARY KEY, event_id INTEGER, name TEXT, value TEXT)");
        String event = list("e.", EVENT_COLUMNS) + ", COALESCE(e.eventColor, c.calendar_color) AS displayColor, 0 AS canInviteOthers, "
                + list("c.", CALENDAR_COLUMNS);
        String of = " JOIN e ON e._id = t.event_id JOIN c ON c._id = e.calendar_id WHERE e.deleted = 0";
        db.execSQL("CREATE VIEW calendars AS SELECT * FROM c");
        db.execSQL("CREATE VIEW events AS SELECT e._id AS _id, " + event + " FROM e JOIN c ON c._id = e.calendar_id");
        db.execSQL("CREATE VIEW instances AS SELECT t._id AS _id, t.event_id AS event_id, t.begin AS begin, t.end AS end, t.startDay AS startDay,"
                + " t.endDay AS endDay, t.startMinute AS startMinute, t.endMinute AS endMinute, " + event + " FROM i t" + of);
        db.execSQL("CREATE VIEW reminders AS SELECT t._id AS _id, t.event_id AS event_id, t.minutes AS minutes, t.method AS method, " + event
                + " FROM r t" + of);
        db.execSQL("CREATE VIEW attendees AS SELECT t._id AS _id, " + list("t.", ATTENDEE_COLUMNS) + ", " + event + " FROM a t" + of);
        db.execSQL("CREATE VIEW extendedproperties AS SELECT * FROM p");
        // What there is none of here.
        db.execSQL("CREATE TABLE alerts (_id INTEGER PRIMARY KEY, event_id INTEGER, begin INTEGER, end INTEGER, alarmTime INTEGER, creationTime INTEGER,"
                + " receivedTime INTEGER, notifyTime INTEGER, state INTEGER, minutes INTEGER, title TEXT, eventLocation TEXT, allDay INTEGER)");
        db.execSQL("CREATE TABLE colors (_id INTEGER PRIMARY KEY, " + ACCOUNT + ", data TEXT, color_type INTEGER, color_index TEXT, color INTEGER)");
        db.execSQL("CREATE TABLE syncstate (_id INTEGER PRIMARY KEY, " + ACCOUNT + ", data TEXT)");
        db.execSQL("CREATE TABLE properties (key TEXT, value TEXT)");
        db.execSQL("INSERT INTO properties VALUES ('timezoneType', 'auto'), ('timezoneInstances', '" + TimeZone.getDefault().getID() + "')");
    }

    // ---- iOS's calendars, read ----

    /** Those of the years around now; again if something has changed. */
    private void refresh() {
        open();
        boolean may = HostPermissions.calendarAllowed();
        if (batch || !stale && may == allowed) return;
        stale = false;
        allowed = may;
        if (!may && !asked && HostPermissions.check(READ) == 0) {
            // (An app from before permissions: iOS asks now, and the app hears of the change.)
            asked = true;
            HostPermissions.request(new String[] {READ}, CalendarProvider::onChanged);
        }
        db.beginTransaction();
        try {
            for (String table : new String[] {"c", "e", "i", "r", "a", "p"}) db.delete(table, null, null);
            long now = System.currentTimeMillis();
            if (to == 0) {
                from = now - 4 * YEAR;
                to = now + 4 * YEAR;
            }
            String all = may ? calendars() : null;
            if (all != null) {
                ids.beginTransaction();
                try {
                    JSONArray list = new JSONArray(all);
                    for (int i = 0; i < list.length(); i++) putCalendar(list.getJSONObject(i));
                    read(from, to);
                    ids.setTransactionSuccessful();
                } finally {
                    ids.endTransaction();
                }
            }
            db.setTransactionSuccessful();
        } catch (JSONException e) {
            Log.e(TAG, "calendar", e);
        } finally {
            db.endTransaction();
        }
    }

    private void read(long begin, long end) throws JSONException {
        String json = events(begin, end);
        if (json == null) return;
        JSONObject o = new JSONObject(json);
        JSONArray events = o.getJSONArray("events"), times = o.getJSONArray("instances");
        Map<String, Long> known = new HashMap<>();
        Set<Long> whole = new HashSet<>();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            long id = putEvent(e);
            known.put(e.getString("id"), id);
            if (e.optBoolean("allDay")) whole.add(id);
        }
        for (int i = 0; i < times.length(); i += 3) {
            Long id = known.get(times.getString(i));
            if (id != null) putInstance(id, times.getLong(i + 1), times.getLong(i + 2), whole.contains(id));
        }
    }

    /** What an app asks for may lie further away than the years that are here. */
    private void reach(long begin, long end) {
        long now = System.currentTimeMillis();
        begin = Math.max(begin, now - 40 * YEAR);
        end = Math.min(end, now + 20 * YEAR);
        if (begin >= from && end <= to || !allowed || batch) return;
        db.beginTransaction();
        ids.beginTransaction();
        try {
            if (begin < from) {
                read(begin, from);
                from = begin;
            }
            if (end > to) {
                read(to, end);
                to = end;
            }
            ids.setTransactionSuccessful();
            db.setTransactionSuccessful();
        } catch (JSONException e) {
            Log.e(TAG, "calendar", e);
        } finally {
            ids.endTransaction();
            db.endTransaction();
        }
    }

    private long idOf(String ident) {
        for (int i = 0; i < 2; i++) {
            try (Cursor q = ids.rawQuery("SELECT _id FROM ids WHERE ident = ?", new String[] {ident})) {
                if (q.moveToFirst()) return q.getLong(0);
            }
            ContentValues v = new ContentValues();
            v.put("ident", ident);
            ids.insert("ids", null, v);
        }
        throw new IllegalStateException("calendar ids");
    }

    private String identOf(long id) {
        try (Cursor q = ids.rawQuery("SELECT ident FROM ids WHERE _id = " + id, null)) {
            return q.moveToFirst() ? q.getString(0) : null;
        }
    }

    private void addKept(long row, ContentValues to, Set<String> columns) {
        try (Cursor q = ids.rawQuery("SELECT name, value FROM kept WHERE row = " + row, null)) {
            while (q.moveToNext()) if (columns.contains(q.getString(0))) to.put(q.getString(0), q.getString(1));
        }
    }

    private void putCalendar(JSONObject o) throws JSONException {
        ContentValues c = new ContentValues();
        long id = idOf(o.getString("id"));
        String account = o.getString("account");
        c.put("_id", id);
        c.put("account_name", account);
        c.put("account_type", o.getString("type"));
        c.put("name", o.getString("title"));
        c.put("calendar_displayName", o.getString("title"));
        c.put("calendar_color", o.getInt("color"));
        c.put("calendar_access_level", o.getBoolean("writable") ? Calendars.CAL_ACCESS_OWNER : Calendars.CAL_ACCESS_READ);
        c.put("calendar_timezone", TimeZone.getDefault().getID());
        c.put("ownerAccount", account);
        c.put("isPrimary", o.optBoolean("default") ? 1 : 0);
        Set<String> all = new HashSet<>(CALENDAR_COLUMNS);
        all.addAll(ONLY_CALENDAR_COLUMNS);
        addKept(id, c, all);
        db.insertWithOnConflict("c", null, c, SQLiteDatabase.CONFLICT_REPLACE);
    }

    private long putEvent(JSONObject o) throws JSONException {
        ContentValues e = new ContentValues();
        long id = idOf(o.getString("id")), start = o.getLong("start"), end = o.getLong("end");
        boolean allDay = o.optBoolean("allDay");
        String rule = o.optString("rrule", "");
        e.put("_id", id);
        e.put("calendar_id", idOf(o.getString("calendar")));
        String[] texts = {"title", "title", "notes", "description", "location", "eventLocation", "url", "customAppUri", "organizer", "organizer"};
        for (int i = 0; i < texts.length; i += 2) if (o.has(texts[i])) e.put(texts[i + 1], o.getString(texts[i]));
        e.put("dtstart", start);
        if (rule.isEmpty()) {
            e.put("dtend", end);
            e.put("lastDate", end);
        } else {  // (one that repeats has a length instead)
            e.put("rrule", rule);
            e.put("duration", duration(end - start, allDay));
        }
        e.put("allDay", allDay ? 1 : 0);
        e.put("eventTimezone", o.optString("zone", TimeZone.getDefault().getID()));
        e.put("availability", o.optInt("availability"));
        e.put("eventStatus", o.optInt("status", Events.STATUS_CONFIRMED));
        e.put("isOrganizer", o.optBoolean("mine", true) ? 1 : 0);
        if (o.has("series")) {
            e.put("original_id", idOf(o.getString("series")));
            e.put("originalInstanceTime", o.getLong("original"));
            e.put("originalAllDay", allDay ? 1 : 0);
        }
        // Reminders and guests.
        db.delete("r", "event_id = " + id, null);
        db.delete("a", "event_id = " + id, null);
        db.delete("p", "event_id = " + id, null);
        JSONArray list = o.optJSONArray("reminders");
        e.put("hasAlarm", list != null && list.length() > 0 ? 1 : 0);
        for (int i = 0; list != null && i < list.length() && i < ROWS; i++) {
            ContentValues r = new ContentValues();
            r.put("_id", id * ROWS + i);
            r.put("event_id", id);
            r.put("minutes", list.getInt(i));
            db.insert("r", null, r);
        }
        list = o.optJSONArray("attendees");
        for (int i = 0; list != null && i < list.length() && i < ROWS; i++) {
            JSONObject g = list.getJSONObject(i);
            ContentValues a = new ContentValues();
            a.put("_id", id * ROWS + i);
            a.put("event_id", id);
            a.put("attendeeName", g.optString("name", null));
            a.put("attendeeEmail", g.optString("email", null));
            a.put("attendeeStatus", g.optInt("status"));
            a.put("attendeeType", g.optInt("type", 1));
            a.put("attendeeRelationship", g.optInt("relationship", 1));
            db.insert("a", null, a);
            if (g.optBoolean("me")) e.put("selfAttendeeStatus", g.optInt("status"));
        }
        addKept(id, e, EVENT_COLUMNS);
        copyOwn(id);
        e.put("hasExtendedProperties", DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM p WHERE event_id = " + id, null) > 0 ? 1 : 0);
        db.insertWithOnConflict("e", null, e, SQLiteDatabase.CONFLICT_REPLACE);
        return id;
    }

    /** The guests and properties that an app gave the event (ids below zero, those of iOS's own are above). */
    private void copyOwn(long event) {
        String[] tables = {"guests", "a", "properties", "p"};
        for (int i = 0; i < tables.length; i += 2) {
            try (Cursor q = ids.rawQuery("SELECT * FROM " + tables[i] + " WHERE event_id = " + event, null)) {
                while (q.moveToNext()) {
                    ContentValues v = new ContentValues();
                    DatabaseUtils.cursorRowToContentValues(q, v);
                    v.put("_id", ownId(q.getLong(q.getColumnIndexOrThrow("_id"))));
                    db.insertWithOnConflict(tables[i + 1], null, v, SQLiteDatabase.CONFLICT_REPLACE);
                }
            }
        }
    }

    /** Rows of our own are numbered apart from those of iOS's events. */
    private static final long OWN = 1L << 40;
    private static long ownId(long row) { return OWN + row; }

    static String duration(long ms, boolean allDay) {
        return allDay ? "P" + Math.max(1, ms / DAY) + "D" : "P" + ms / 1000 + "S";
    }

    private static final Pattern DURATION = Pattern.compile("([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?");

    /** RFC 5545's "PT1H30M", and "P3600S" as Android has it. */
    static long millis(String duration) {
        Matcher m = duration == null ? null : DURATION.matcher(duration.trim());
        if (m == null || !m.matches()) return -1;
        long[] units = {7 * DAY, DAY, 3600000, 60000, 1000};
        long ms = 0;
        for (int i = 0; i < units.length; i++) if (m.group(i + 2) != null) ms += Long.parseLong(m.group(i + 2)) * units[i];
        return "-".equals(m.group(1)) ? -ms : ms;
    }

    private void putInstance(long event, long begin, long end, boolean allDay) {
        ContentValues v = new ContentValues();
        v.put("event_id", event);
        v.put("begin", begin);
        v.put("end", end);
        // Julian days, and minutes into them, where the phone is.
        TimeZone zone = allDay ? TimeZone.getTimeZone("UTC") : TimeZone.getDefault();
        long b = begin + zone.getOffset(begin), e = end + zone.getOffset(end);
        long startDay = Math.floorDiv(b, DAY), endDay = Math.floorDiv(e, DAY), endMinute = Math.floorMod(e, DAY) / 60000;
        if (endMinute == 0 && endDay > startDay) {  // (midnight is the end of the day before)
            endMinute = 24 * 60;
            endDay--;
        }
        v.put("startDay", startDay + 2440588);
        v.put("endDay", endDay + 2440588);
        v.put("startMinute", Math.floorMod(b, DAY) / 60000);
        v.put("endMinute", endMinute);
        db.insertWithOnConflict("i", null, v, SQLiteDatabase.CONFLICT_IGNORE);
    }

    /** Called by calendar.mm: iOS's calendars have changed (or an app may see them now). */
    private static void onChanged() {
        CalendarProvider p = instance();
        p.stale = true;
        p.changed();
    }

    private void changed() {
        ContentServiceImpl.INSTANCE.changed(CalendarContract.CONTENT_URI);
        SystemIntents.app().sendBroadcast(new Intent(Intent.ACTION_PROVIDER_CHANGED, CalendarContract.CONTENT_URI)
                .setPackage(SystemIntents.app().getPackageName()));
    }

    // ---- queries ----

    /** Where a URI points: a table (or view) and which of its rows. */
    private static final class Place {
        String table, where, order, group, type;
        long id;  // the only row, or 0

        Place(String table, String type) { this.table = table; this.type = type; }
        Place and(String clause) {
            where = where == null ? clause : where + " AND (" + clause + ")";
            return this;
        }
        Place by(String order) { this.order = order; return this; }
    }

    private static long number(List<String> path, int at) {
        try {
            return Long.parseLong(path.get(at));
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            throw new IllegalArgumentException("Cannot parse " + path);
        }
    }

    private Place place(Uri uri) {
        List<String> p = uri.getPathSegments();
        String first = p.isEmpty() ? "" : p.get(0);
        switch (first) {
            case "calendars":
            case "calendar_entities": return rows("calendars", p, "calendar");
            case "events":
            case "event_entities": return rows("events", p, "event");
            case "attendees": return rows("attendees", p, "attendee");
            case "reminders": return rows("reminders", p, "reminder");
            case "extendedproperties": return rows("extendedproperties", p, "extendedproperty");
            case "calendar_alerts": return new Place("alerts", "vnd.android.cursor.dir/calendar-alert").and("0");
            case "colors": return new Place("colors", "vnd.android.cursor.dir/colors");
            case "syncstate": return new Place("syncstate", null);
            case "properties": return new Place("properties", null);
            case "instances": return instances(p);
            default: throw new IllegalArgumentException("Unknown URL " + uri);
        }
    }

    private static Place rows(String table, List<String> p, String type) {
        if (p.size() == 1) return new Place(table, "vnd.android.cursor.dir/" + type);
        Place one = new Place(table, "vnd.android.cursor.item/" + type);
        one.id = number(p, 1);
        return one.and("_id = " + one.id);
    }

    /** instances/{when,whenbyday,search,searchbyday,groupbyday}/<from>/<to>[/<words>] */
    private Place instances(List<String> p) {
        String how = p.size() > 1 ? p.get(1) : "";
        long begin = number(p, 2), end = number(p, 3);
        boolean days = how.endsWith("byday");
        long first = days ? (begin - 2440588) * DAY - DAY : begin, last = days ? (end - 2440588) * DAY + 2 * DAY : end;
        if (end >= begin) reach(first, last);
        Place i = new Place("instances", "vnd.android.cursor.dir/event").by("begin ASC")
                .and(days ? "startDay <= " + end + " AND endDay >= " + begin : "begin <= " + end + " AND end >= " + begin);
        if (how.equals("groupbyday")) i.group = "startDay";
        if (how.startsWith("search") && p.size() > 4) {
            for (String word : p.get(4).trim().split("\\s+")) {
                String like = " LIKE " + DatabaseUtils.sqlEscapeString("%" + word.replaceAll("[%_#]", "#$0").replace("\"", "") + "%") + " ESCAPE '#'";
                i.and("title" + like + " OR description" + like + " OR eventLocation" + like
                        + " OR event_id IN (SELECT event_id FROM a WHERE attendeeName" + like + " OR attendeeEmail" + like + ")");
            }
        }
        return i;
    }

    private void check(String permission) {
        if (HostPermissions.check(permission) == 0) return;
        throw new SecurityException("Permission Denial: " + (permission.equals(READ) ? "reading " : "writing ") + info().name + " uri content://"
                + AUTHORITY + " from pid=" + Process.myPid() + ", uid=" + Process.myUid() + " requires " + permission
                + ", or grantUriPermission()");
    }

    @Override public boolean onCreate() { return true; }

    @Override public synchronized Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        check(READ);
        refresh();
        Place p = place(uri);
        find(p);
        if (p.table.equals("events") && p.id == 0 && (selection == null || !selection.contains("deleted"))) p.and("deleted = 0");
        String where = p.where;
        if (selection != null && !selection.isEmpty()) where = where == null ? selection : "(" + where + ") AND (" + selection + ")";
        Cursor c = db.query(p.table, projection, where, args, p.group, null, sort != null && !sort.isEmpty() ? sort : p.order);
        c.getCount();  // (whatever is wrong with the query, the app hears of it here)
        c.setNotificationUri(getContext().getContentResolver(), CalendarContract.CONTENT_URI);
        return c;
    }

    /** An event from other years, asked for by its id. */
    private void find(Place p) {
        if (!p.table.equals("events") || p.id == 0 || !allowed || batch) return;
        if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM e WHERE _id = " + p.id, null) > 0) return;
        String ident = identOf(p.id), json = ident == null ? null : event(ident);
        try {
            if (json != null) putEvent(new JSONObject(json));
        } catch (JSONException e) {
            Log.e(TAG, "event", e);
        }
    }

    @Override public synchronized String getType(Uri uri) {
        open();
        List<String> p = uri.getPathSegments();
        if (p.isEmpty()) return null;  // (all of it: what onChanged() tells of)
        if (p.get(0).equals("time")) return "time/epoch";
        return place(uri).type;
    }

    // ---- changes ----

    private boolean batch;
    /** Events that iOS has not heard of, and those that have changed since it was told: what of them. */
    private final Set<Long> drafts = new LinkedHashSet<>();
    private final Map<Long, Set<String>> unsaved = new java.util.LinkedHashMap<>();

    @Override public synchronized ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations) throws OperationApplicationException {
        check(WRITE);
        refresh();
        batch = true;
        boolean done = false;
        try {
            ContentProviderResult[] results = super.applyBatch(operations);
            batch = false;
            done = true;
            if (!save()) throw new OperationApplicationException("iOS did not save the event");
            return results;
        } finally {
            batch = false;
            if (!done) forget();
        }
    }

    @Override public synchronized int bulkInsert(Uri uri, ContentValues[] values) {
        check(WRITE);
        refresh();
        boolean nested = batch;
        batch = true;
        int n = 0;
        try {
            for (ContentValues v : values) if (insert(uri, v) != null) n++;
        } finally {
            batch = nested;
        }
        return batch || save() ? n : 0;
    }

    /** As if nothing had been written since the last save(). */
    private void forget() {
        unsaved.clear();
        for (long id : drafts) forgetRow(id);
        drafts.clear();
        stale = true;
    }

    private void forgetRow(long id) {
        ids.delete("ids", "_id = " + id, null);
        ids.delete("kept", "row = " + id, null);
        ids.delete("guests", "event_id = " + id, null);
        ids.delete("properties", "event_id = " + id, null);
    }

    private void touch(long event, String... columns) {
        unsaved.computeIfAbsent(event, k -> new HashSet<>()).addAll(Arrays.asList(columns));
    }

    /** iOS gets what has changed. */
    private boolean save() {
        if (unsaved.isEmpty()) return true;
        boolean ok = true, any = false;
        for (Map.Entry<Long, Set<String>> u : new ArrayList<>(unsaved.entrySet())) {
            long id = u.getKey();
            boolean isNew = drafts.contains(id);
            String saved = null;
            try {
                JSONObject o = json(id, u.getValue());
                if (!isNew) o.put("id", identOf(id));
                saved = save(o.toString());
            } catch (JSONException e) {
                Log.e(TAG, "event", e);
            }
            if (saved == null) {
                ok = false;
                continue;
            }
            any = true;
            unsaved.remove(id);
            // (iOS may name an event anew when it moves to another calendar; its id stays.)
            ContentValues v = new ContentValues();
            v.put("ident", saved);
            ids.updateWithOnConflict("ids", v, "_id = " + id, null, SQLiteDatabase.CONFLICT_REPLACE);
            if (isNew) {
                drafts.remove(id);
                String exdate = text(id, "exdate");
                if (exdate != null) without(saved, exdate, text(id, "eventTimezone"));
            }
        }
        if (!ok) forget();
        if (any) {
            stale = true;
            changed();
        }
        return ok;
    }

    private String text(long event, String column) {
        try (Cursor q = db.rawQuery("SELECT " + column + " FROM e WHERE _id = " + event, null)) {
            return q.moveToFirst() ? q.getString(0) : null;
        }
    }

    /** "20261224T090000Z,20261225" ...: the occurrences of a series that are not to be. */
    private void without(String ident, String dates, String zone) {
        for (String d : dates.replace('\n', ',').split(",")) {
            int semicolon = d.indexOf(';');
            if (semicolon > 0) {  // ("Europe/Berlin;20261224T090000")
                zone = d.substring(0, semicolon);
                d = d.substring(semicolon + 1);
            }
            boolean utc = d.endsWith("Z") || d.length() == 8;
            SimpleDateFormat format = new SimpleDateFormat(d.length() == 8 ? "yyyyMMdd" : "yyyyMMdd'T'HHmmss", Locale.ROOT);
            format.setTimeZone(TimeZone.getTimeZone(utc || zone == null ? "UTC" : zone));
            try {
                remove(ident, format.parse(d).getTime());
            } catch (ParseException e) {
                Log.w(TAG, "not a date: " + d);
            }
        }
    }

    /** Those columns of an event, as calendar.mm wants them. */
    private JSONObject json(long id, Set<String> columns) throws JSONException {
        JSONObject o = new JSONObject();
        ContentValues e = new ContentValues();
        try (Cursor q = db.rawQuery("SELECT * FROM e WHERE _id = " + id, null)) {
            if (q.moveToFirst()) DatabaseUtils.cursorRowToContentValues(q, e);
        }
        if (columns.contains("calendar_id")) o.put("calendar", identOf(e.getAsLong("calendar_id")));
        String[] texts = {"title", "title", "description", "notes", "eventLocation", "location"};
        for (int i = 0; i < texts.length; i += 2) {
            if (columns.contains(texts[i])) o.put(texts[i + 1], e.getAsString(texts[i]) == null ? "" : e.getAsString(texts[i]));
        }
        String[] times = {"dtstart", "dtend", "duration", "allDay", "eventTimezone"};
        if (!java.util.Collections.disjoint(columns, Arrays.asList(times))) {
            boolean allDay = e.getAsInteger("allDay") == 1;
            o.put("start", e.getAsLong("dtstart")).put("end", end(e)).put("allDay", allDay);
            if (e.getAsString("eventTimezone") != null) o.put("zone", e.getAsString("eventTimezone"));
        }
        if (columns.contains("rrule")) o.put("rrule", e.getAsString("rrule") == null ? "" : e.getAsString("rrule"));
        if (columns.contains("availability")) o.put("availability", e.getAsInteger("availability"));
        if (columns.contains("reminders")) {
            JSONArray minutes = new JSONArray();
            try (Cursor q = db.rawQuery("SELECT minutes FROM r WHERE event_id = " + id + " ORDER BY _id", null)) {
                while (q.moveToNext()) minutes.put(q.getInt(0));
            }
            o.put("reminders", minutes);
        }
        return o;
    }

    private static long end(ContentValues e) {
        long start = e.getAsLong("dtstart"), length = millis(e.getAsString("duration"));
        Long end = e.getAsLong("dtend");
        return length >= 0 ? start + length : end != null ? end : start + (e.getAsInteger("allDay") == 1 ? DAY : 0);
    }

    private static ContentValues only(ContentValues values, Set<String> columns) {
        ContentValues v = new ContentValues();
        for (Map.Entry<String, Object> e : values.valueSet()) {
            if (!columns.contains(e.getKey())) continue;
            Object value = e.getValue();
            if (value == null) v.putNull(e.getKey());
            else if (value instanceof Boolean) v.put(e.getKey(), (Boolean) value ? 1 : 0);
            else v.put(e.getKey(), value.toString());
        }
        return v;
    }

    /** What iOS has no place for is kept here. */
    private void keep(long row, ContentValues values) {
        for (String name : values.keySet()) {
            if (IOS_HAS.contains(name)) continue;
            ContentValues v = new ContentValues();
            v.put("row", row);
            v.put("name", name);
            v.put("value", values.getAsString(name));
            ids.insertWithOnConflict("kept", null, v, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    @Override public synchronized Uri insert(Uri uri, ContentValues values) {
        check(WRITE);
        // (Many may come one by one: what is here is read again for the next query, not for each.)
        if (to == 0 || HostPermissions.calendarAllowed() != allowed) refresh();
        List<String> p = uri.getPathSegments();
        String first = p.isEmpty() ? "" : p.get(0);
        ContentValues in = values == null ? new ContentValues() : values;
        switch (first) {
            case "events": return newEvent(in);
            case "exception": return exception(number(p, 1), in);
            case "reminders": return newReminder(in);
            case "calendars": return newCalendar(uri, in);
            case "attendees": return newOwn("guests", "a", only(in, ATTENDEE_COLUMNS), Attendees.CONTENT_URI);
            case "extendedproperties":
                return newOwn("properties", "p", only(in, new HashSet<>(Arrays.asList("event_id", "name", "value"))), ExtendedProperties.CONTENT_URI);
            default:
                place(uri);
                return null;  // (no alerts, colors or states of synchronization)
        }
    }

    private long newId() {
        ContentValues none = new ContentValues();
        none.putNull("ident");
        return ids.insert("ids", null, none);
    }

    private Uri newEvent(ContentValues in) {
        ContentValues e = only(in, EVENT_COLUMNS);
        Long original = e.getAsLong("original_id");
        if (original != null && e.getAsLong("originalInstanceTime") != null) return exception(original, in);
        if (e.getAsLong("dtstart") == null) throw new IllegalArgumentException("DTSTART cannot be empty.");
        boolean repeats = !TextUtils.isEmpty(e.getAsString("rrule")) || !TextUtils.isEmpty(e.getAsString("rdate"));
        if (e.getAsLong("dtend") == null && e.getAsString("duration") == null) {
            throw new IllegalArgumentException("DTEND and DURATION cannot both be null for an event.");
        }
        if (repeats && e.getAsLong("dtend") != null && e.getAsString("duration") != null) {
            throw new IllegalArgumentException("Cannot have both DTEND and DURATION in an event");
        }
        if (TextUtils.isEmpty(e.getAsString("eventTimezone"))) throw new IllegalArgumentException("Event values must include an eventTimezone");
        Long calendar = e.getAsLong("calendar_id");
        if (calendar == null) throw new IllegalArgumentException("New events must specify a calendar id");
        if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM c WHERE _id = " + calendar, null) == 0) return null;
        long id = newId();
        e.put("_id", id);
        db.insertOrThrow("e", null, e);
        keep(id, only(in, EVENT_COLUMNS));
        drafts.add(id);
        touch(id, "calendar_id", "title", "description", "eventLocation", "dtstart", "rrule", "availability");
        if (!batch && !save()) return null;
        return ContentUris.withAppendedId(Events.CONTENT_URI, id);
    }

    /** One occurrence of a series that is other than the rest (or, with a rule, that and those after it), or is not. */
    private Uri exception(long series, ContentValues in) {
        Long time = in.getAsLong("originalInstanceTime");
        if (time == null) throw new IllegalArgumentException("Exceptions must specify originalInstanceTime");
        find(rows("events", Arrays.asList("events", Long.toString(series)), ""));
        String ident = identOf(series);
        if (ident == null) return null;
        Integer status = in.getAsInteger("eventStatus");
        if (status != null && status == Events.STATUS_CANCELED) {
            if (!remove(ident, time)) return null;
            stale = true;
            changed();
            return ContentUris.withAppendedId(Events.CONTENT_URI, series);
        }
        ContentValues e = new ContentValues();
        try (Cursor q = db.rawQuery("SELECT * FROM e WHERE _id = " + series, null)) {
            if (!q.moveToFirst()) return null;
            DatabaseUtils.cursorRowToContentValues(q, e);
        }
        long length = end(e) - e.getAsLong("dtstart");
        ContentValues given = only(in, EVENT_COLUMNS);
        long start = given.getAsLong("dtstart") != null ? given.getAsLong("dtstart") : time;
        Long end = given.getAsLong("dtend");
        long own = millis(given.getAsString("duration"));
        try {
            JSONObject o = new JSONObject().put("id", ident).put("occurrence", time);
            String[] texts = {"title", "title", "description", "notes", "eventLocation", "location"};
            for (int i = 0; i < texts.length; i += 2) if (given.getAsString(texts[i]) != null) o.put(texts[i + 1], given.getAsString(texts[i]));
            if (given.containsKey("dtstart") || given.containsKey("dtend") || given.containsKey("duration")) {
                o.put("start", start).put("end", own >= 0 ? start + own : end != null ? end : start + length);
            }
            if (given.containsKey("availability")) o.put("availability", given.getAsInteger("availability"));
            if (given.getAsString("rrule") != null) o.put("rrule", given.getAsString("rrule")).put("following", true);
            String saved = save(o.toString());
            if (saved == null) return null;
            stale = true;
            changed();
            return ContentUris.withAppendedId(Events.CONTENT_URI, idOf(saved));
        } catch (JSONException x) {
            return null;
        }
    }

    private Uri newReminder(ContentValues in) {
        Long event = in.getAsLong("event_id");
        if (event == null) throw new IllegalArgumentException("Reminders values must contain an event_id");
        find(rows("events", Arrays.asList("events", event.toString()), ""));
        if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM e WHERE _id = " + event, null) == 0) return null;
        long id = DatabaseUtils.longForQuery(db, "SELECT COALESCE(MAX(_id) + 1, " + event * ROWS + ") FROM r WHERE event_id = " + event, null);
        ContentValues r = only(in, new HashSet<>(Arrays.asList("event_id", "minutes", "method")));
        r.put("_id", id);
        db.insertOrThrow("r", null, r);
        touch(event, "reminders");
        if (!batch && !save()) return null;
        return ContentUris.withAppendedId(Reminders.CONTENT_URI, id);
    }

    private Uri newOwn(String table, String shown, ContentValues v, Uri base) {
        Long event = v.getAsLong("event_id");
        if (event == null) throw new IllegalArgumentException("values must contain an event_id");
        if (DatabaseUtils.longForQuery(db, "SELECT COUNT(*) FROM e WHERE _id = " + event, null) == 0) return null;
        long id = ownId(ids.insertOrThrow(table, null, v));
        v.put("_id", id);
        db.insertOrThrow(shown, null, v);
        if (!batch) changed();
        return ContentUris.withAppendedId(base, id);
    }

    private Uri newCalendar(Uri uri, ContentValues in) {
        if (!uri.getBooleanQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, false)) {
            throw new IllegalArgumentException("Only sync adapters may write to calendars");
        }
        try {
            String name = in.getAsString("calendar_displayName") != null ? in.getAsString("calendar_displayName") : in.getAsString("name");
            JSONObject o = new JSONObject().put("title", name == null ? "" : name);
            if (in.getAsInteger("calendar_color") != null) o.put("color", in.getAsInteger("calendar_color").intValue());
            String saved = saveCalendar(o.toString());
            if (saved == null) return null;
            long id = idOf(saved);
            // (The app looks for its calendar by the account it gave.)
            ContentValues own = calendarValues(in);
            for (String key : new String[] {"account_name", "account_type"}) {
                String given = in.getAsString(key) != null ? in.getAsString(key) : uri.getQueryParameter(key);
                if (given != null) own.put(key, given);
            }
            keepAll(id, own);
            stale = true;
            changed();
            return ContentUris.withAppendedId(Calendars.CONTENT_URI, id);
        } catch (JSONException e) {
            return null;
        }
    }

    private static ContentValues calendarValues(ContentValues in) {
        Set<String> all = new HashSet<>(CALENDAR_COLUMNS);
        all.addAll(ONLY_CALENDAR_COLUMNS);
        all.removeAll(Arrays.asList("calendar_displayName", "calendar_color", "deleted", "dirty", "mutators", "calendar_access_level"));
        return only(in, all);
    }

    private void keepAll(long row, ContentValues values) {
        for (String name : values.keySet()) {
            ContentValues v = new ContentValues();
            v.put("row", row);
            v.put("name", name);
            v.put("value", values.getAsString(name));
            ids.insertWithOnConflict("kept", null, v, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    private List<long[]> rowsOf(Place p, String columns, String selection, String[] args) {
        String where = p.where;
        if (selection != null && !selection.isEmpty()) where = where == null ? selection : "(" + where + ") AND (" + selection + ")";
        List<long[]> rows = new ArrayList<>();
        try (Cursor q = db.query(p.table, columns.split(","), where, args, null, null, null)) {
            while (q.moveToNext()) rows.add(new long[] {q.getLong(0), q.getColumnCount() > 1 ? q.getLong(1) : 0});
        }
        return rows;
    }

    @Override public synchronized int update(Uri uri, ContentValues values, String selection, String[] args) {
        check(WRITE);
        refresh();
        Place p = place(uri);
        find(p);
        int n = 0;
        switch (p.table) {
            case "events":
                for (long[] r : rowsOf(p, "_id", selection, args)) {
                    ContentValues now = only(values, EVENT_COLUMNS);
                    keep(r[0], now);
                    // The end and the length go together: the one that is given makes the other.
                    if (now.getAsString("duration") != null) now.putNull("dtend");
                    else if (now.getAsLong("dtend") != null) now.putNull("duration");
                    if (now.size() == 0) continue;
                    db.update("e", now, "_id = " + r[0], null);
                    n++;
                    Set<String> told = new HashSet<>(now.keySet());
                    told.retainAll(IOS_HAS);
                    told.removeAll(Arrays.asList("hasAlarm", "deleted", "dirty", "mutators", "lastDate"));
                    if (!told.isEmpty()) touch(r[0], told.toArray(new String[0]));
                    if (now.getAsString("exdate") != null) without(identOf(r[0]), now.getAsString("exdate"), text(r[0], "eventTimezone"));
                }
                break;
            case "reminders":
                for (long[] r : rowsOf(p, "_id,event_id", selection, args)) {
                    db.update("r", only(values, new HashSet<>(Arrays.asList("minutes", "method"))), "_id = " + r[0], null);
                    touch(r[1], "reminders");
                    n++;
                }
                break;
            case "calendars":
                for (long[] r : rowsOf(p, "_id", selection, args)) if (changeCalendar(r[0], values)) n++;
                if (n > 0) stale = true;
                break;
            case "attendees":
            case "extendedproperties": {
                boolean guests = p.table.equals("attendees");
                ContentValues now = only(values, guests ? ATTENDEE_COLUMNS : new HashSet<>(Arrays.asList("name", "value")));
                for (long[] r : rowsOf(p, "_id", selection, args)) {
                    if (r[0] < OWN) continue;  // (whether the user comes is theirs to say, in iOS's calendar)
                    ids.update(guests ? "guests" : "properties", now, "_id = " + (r[0] - OWN), null);
                    n += db.update(guests ? "a" : "p", now, "_id = " + r[0], null);
                }
                break;
            }
            default: return 0;
        }
        if (!batch && !save()) return 0;
        if (n > 0 && !batch) changed();
        return n;
    }

    private boolean changeCalendar(long id, ContentValues values) {
        try {
            JSONObject o = new JSONObject();
            if (values.getAsString("calendar_displayName") != null) o.put("title", values.getAsString("calendar_displayName"));
            if (values.getAsInteger("calendar_color") != null) o.put("color", values.getAsInteger("calendar_color").intValue());
            if (o.length() > 0 && saveCalendar(o.put("id", identOf(id)).toString()) == null) return false;
            keepAll(id, calendarValues(values));
            return true;
        } catch (JSONException e) {
            return false;
        }
    }

    @Override public synchronized int delete(Uri uri, String selection, String[] args) {
        check(WRITE);
        refresh();
        Place p = place(uri);
        find(p);
        int n = 0;
        switch (p.table) {
            case "events":
                for (long[] r : rowsOf(p, "_id", selection, args)) {
                    if (!drafts.remove(r[0]) && !remove(identOf(r[0]), -1)) continue;
                    unsaved.remove(r[0]);
                    forgetRow(r[0]);
                    db.delete("e", "_id = " + r[0] + " OR original_id = " + r[0], null);
                    n++;
                }
                break;
            case "reminders":
                for (long[] r : rowsOf(p, "_id,event_id", selection, args)) {
                    n += db.delete("r", "_id = " + r[0], null);
                    touch(r[1], "reminders");
                }
                break;
            case "calendars":
                for (long[] r : rowsOf(p, "_id", selection, args)) {
                    if (!removeCalendar(identOf(r[0]))) continue;
                    forgetRow(r[0]);
                    stale = true;
                    n++;
                }
                break;
            case "attendees":
            case "extendedproperties":
                for (long[] r : rowsOf(p, "_id", selection, args)) {
                    if (r[0] < OWN) continue;
                    ids.delete(p.table.equals("attendees") ? "guests" : "properties", "_id = " + (r[0] - OWN), null);
                    n += db.delete(p.table.equals("attendees") ? "a" : "p", "_id = " + r[0], null);
                }
                break;
            default: return 0;
        }
        if (!batch && !save()) return 0;
        if (n > 0 && !batch) changed();
        return n;
    }

    // ---- iOS's screens (host-app/Sources/SystemApps.mm) ----

    private static boolean isEvent(Intent intent, String type) {
        if (type == null) type = intent.getType();
        if (type != null && type.startsWith("vnd.android.cursor.") && type.endsWith("/event")) return true;
        Uri data = intent.getData();
        return data != null && AUTHORITY.equals(data.getAuthority()) && !data.getPathSegments().isEmpty()
                && data.getPathSegments().get(0).equals("events");
    }

    private static boolean isTime(Uri data) {
        return data != null && AUTHORITY.equals(data.getAuthority()) && !data.getPathSegments().isEmpty() && data.getPathSegments().get(0).equals("time");
    }

    static boolean takes(Intent intent, String type) {
        String a = intent.getAction();
        if (Intent.ACTION_MAIN.equals(a)) return intent.hasCategory(Intent.CATEGORY_APP_CALENDAR);
        if (Intent.ACTION_VIEW.equals(a) && isTime(intent.getData())) return true;
        return (Intent.ACTION_INSERT.equals(a) || Intent.ACTION_EDIT.equals(a) || Intent.ACTION_VIEW.equals(a)) && isEvent(intent, type);
    }

    static SystemIntents.Request request(Intent intent) {
        String a = intent.getAction();
        Uri data = intent.getData();
        long event = -1;
        try {
            if (data != null && isEvent(intent, null) && data.getPathSegments().size() > 1) event = ContentUris.parseId(data);
        } catch (NumberFormatException | UnsupportedOperationException e) {
            // (none of them)
        }
        long begin = time(intent, CalendarContract.EXTRA_EVENT_BEGIN_TIME, -1);
        if (event < 0 && (Intent.ACTION_INSERT.equals(a) || Intent.ACTION_EDIT.equals(a))) {
            SystemIntents.Request r = new SystemIntents.Request("new-event").arg("json", given(intent, begin));
            r.answer = x -> x == null || x.length == 0 ? null : instance().saved(x[0]);
            return r;
        }
        String ident = event < 0 ? null : instance().identOfEvent(event);
        if (ident != null) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", ident);
                if (begin >= 0) o.put("occurrence", begin);
            } catch (JSONException e) {
                Log.e(TAG, "event", e);
            }
            return new SystemIntents.Request("show-event").arg("json", o.toString()).arg("edit", Intent.ACTION_EDIT.equals(a) ? "1" : null);
        }
        if (isTime(data) && data.getPathSegments().size() > 1) {
            try {
                begin = ContentUris.parseId(data);
            } catch (NumberFormatException e) {
                begin = -1;
            }
        }
        // iOS's calendar, at that day (counted from 2001).
        return new SystemIntents.Request("open").arg("url", "calshow:" + ((begin < 0 ? System.currentTimeMillis() : begin) / 1000 - 978307200));
    }

    /** The event that the user has made. */
    private synchronized Intent saved(String ident) {
        open();
        Intent result = new Intent();
        if (!ident.isEmpty() && HostPermissions.calendarAllowed()) result.setData(ContentUris.withAppendedId(Events.CONTENT_URI, idOf(ident)));
        return result;
    }

    private synchronized String identOfEvent(long id) {
        open();
        return HostPermissions.calendarAllowed() ? identOf(id) : null;
    }

    /** (Apps give times as longs, and some as text.) */
    private static long time(Intent intent, String key, long otherwise) {
        Object v = intent.getExtras() == null ? null : intent.getExtras().get(key);
        try {
            return v instanceof Number ? ((Number) v).longValue() : v instanceof String ? Long.parseLong((String) v) : otherwise;
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    private static String given(Intent intent, long begin) {
        Bundle x = intent.getExtras() == null ? new Bundle() : intent.getExtras();
        try {
            JSONObject o = new JSONObject();
            String[] texts = {Events.TITLE, "title", Events.DESCRIPTION, "notes", Events.EVENT_LOCATION, "location", Events.RRULE, "rrule"};
            for (int i = 0; i < texts.length; i += 2) {
                CharSequence s = x.getCharSequence(texts[i]);
                if (!TextUtils.isEmpty(s)) o.put(texts[i + 1], s.toString());
            }
            boolean allDay = x.getBoolean(CalendarContract.EXTRA_EVENT_ALL_DAY, false);
            if (begin < 0) {  // the next full hour
                begin = (System.currentTimeMillis() / 3600000 + 1) * 3600000;
            }
            long end = time(intent, CalendarContract.EXTRA_EVENT_END_TIME, -1), length = millis(x.getString(Events.DURATION));
            if (end < begin) end = begin + (length >= 0 ? length : allDay ? DAY : 3600000);
            if (allDay) {  // (days, wherever the app has their midnight)
                begin = day(begin);
                end = Math.max(begin + DAY, day(end + DAY - 1));
            }
            o.put("start", begin).put("end", end).put("allDay", allDay);
            String zone = x.getString(Events.EVENT_TIMEZONE);
            if (zone != null) o.put("zone", zone);
            if (x.get(Events.AVAILABILITY) instanceof Integer) o.put("availability", x.getInt(Events.AVAILABILITY));
            return o.toString();
        } catch (JSONException e) {
            return null;
        }
    }

    /** Midnight UTC of the day that begins at `ms` in UTC, or where the phone is. */
    private static long day(long ms) {
        if (Math.floorMod(ms, DAY) == 0) return ms;
        long there = ms + TimeZone.getDefault().getOffset(ms);
        return Math.floorDiv(there, DAY) * DAY;
    }

    // ---- natives (calendar.mm) ----

    /** The calendars, as a JSON array; null without the permission. */
    private static native String calendars();
    /** {"events": [...], "instances": [id, begin, end, ...]} between two times. */
    private static native String events(long from, long to);
    private static native String event(String ident);
    /** What there is of a new event, or of the one with the "id"; its id, or null. */
    private static native String save(String json);
    /** All of an event, or the occurrence that begins then (>= 0). */
    private static native boolean remove(String ident, long begin);
    private static native String saveCalendar(String json);
    private static native boolean removeCalendar(String ident);
}
