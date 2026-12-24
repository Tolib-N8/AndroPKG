package dev.andropkg.test.calendar;

import android.app.Activity;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Attendees;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.ExtendedProperties;
import android.provider.CalendarContract.Instances;
import android.provider.CalendarContract.Reminders;
import android.util.Log;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** CalendarContract as apps use it: calendars, events, series and their occurrences, reminders, changes, and iOS's screens. */
public class MainActivity extends Activity {
    private static final long HOUR = 3600000, DAY = 24 * HOUR;
    private final LinkedBlockingQueue<String> results = new LinkedBlockingQueue<>();
    private final CountDownLatch answered = new CountDownLatch(1);
    private ContentResolver cr;

    private static void log(String s) { Log.i("CalendarTest", "[calendar] " + s); }

    private interface Step { Object run() throws Exception; }
    private void step(String name, Step s) {
        try {
            log(name + ": " + s.run());
        } catch (Throwable t) {
            Log.e("CalendarTest", "[calendar] " + name + ": " + t, t);
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView v = new TextView(this);
        v.setText("Calendar");
        setContentView(v);
        cr = getContentResolver();
        new Thread(this::run, "test").start();
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        log("asked: " + names.length + " " + grants[0] + " " + grants[1]);
        answered.countDown();
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        results.add(result + " " + (data == null ? null : data.getData() == null ? "none" : cell(data.getData(), Events.TITLE)));
    }

    // ---- helpers ----

    /** "2026-03-02 09:00" in UTC. */
    private static long at(String time) throws Exception {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.parse(time).getTime();
    }

    private static String day(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }

    private String rows(Uri uri, String[] columns, String where, String[] args, String sort) {
        StringBuilder s = new StringBuilder();
        try (Cursor c = cr.query(uri, columns, where, args, sort)) {
            while (c.moveToNext()) {
                s.append(s.length() > 0 ? "; " : "");
                for (int i = 0; i < c.getColumnCount(); i++) s.append(i > 0 ? " " : "").append(c.getString(i));
            }
        }
        return "[" + s + "]";
    }

    private String cell(Uri uri, String... columns) {
        String s = rows(uri, columns, null, null, null);
        return s.substring(1, s.length() - 1);
    }

    private static Uri during(Uri base, long from, long to) {
        Uri.Builder b = base.buildUpon();
        ContentUris.appendId(b, from);
        ContentUris.appendId(b, to);
        return b.build();
    }

    /** The occurrences between two days, as an agenda shows them. */
    private String agenda(String from, String to, String where) throws Exception {
        StringBuilder s = new StringBuilder();
        try (Cursor c = cr.query(during(Instances.CONTENT_URI, at(from + " 00:00"), at(to + " 00:00")),
                new String[] {Instances.TITLE, Instances.BEGIN}, where, null, Instances.BEGIN + " ASC")) {
            while (c.moveToNext()) s.append(s.length() > 0 ? ", " : "").append(c.getString(0)).append(' ').append(day(c.getLong(1)));
        }
        return "[" + s + "]";
    }

    private long idOf(Uri table, String where) {
        try (Cursor c = cr.query(table, new String[] {"_id"}, where, null, null)) {
            return c.moveToFirst() ? c.getLong(0) : -1;
        }
    }

    private ContentValues event(long calendar, String title, long start, long end) {
        ContentValues v = new ContentValues();
        v.put(Events.CALENDAR_ID, calendar);
        v.put(Events.TITLE, title);
        v.put(Events.DTSTART, start);
        if (end > 0) v.put(Events.DTEND, end);
        v.put(Events.EVENT_TIMEZONE, "Europe/Berlin");
        return v;
    }

    private String show(Intent intent) throws Exception {
        String there = "" + (intent.resolveActivity(getPackageManager()) != null);
        results.clear();
        log("screen " + intent.getAction() + " " + intent.getData());
        runOnUiThread(() -> {
            try {
                startActivityForResult(intent, 1);
            } catch (Exception e) {
                results.add(e.toString());
            }
        });
        return there + " " + results.poll(90, TimeUnit.SECONDS);
    }

    // ---- the test ----

    private void run() {
        if (checkSelfPermission("android.permission.READ_CALENDAR") != 0) {
            step("refused", () -> {
                try {
                    return rows(Calendars.CONTENT_URI, null, null, null, null);
                } catch (SecurityException e) {
                    return "SecurityException";
                }
            });
            runOnUiThread(() -> requestPermissions(new String[] {"android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR"}, 1));
            try {
                answered.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return;
            }
        }
        step("calendars", () -> rows(Calendars.CONTENT_URI, new String[] {Calendars.CALENDAR_DISPLAY_NAME, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE,
                Calendars.CALENDAR_ACCESS_LEVEL, Calendars.VISIBLE, Calendars.IS_PRIMARY}, null, null, Calendars._ID));
        long home = idOf(Calendars.CONTENT_URI, "isPrimary = 1"), days = idOf(Calendars.CONTENT_URI, "calendar_displayName = 'Holidays'");
        if (idOf(Events.CONTENT_URI, "title = 'Dentist'") < 0) step("first events", () -> {  // (a calendar that is not the pretend one)
            ContentValues v = event(home, "Dentist", at("2026-03-02 09:00"), at("2026-03-02 10:00"));
            v.put(Events.DESCRIPTION, "Bring the card");
            v.put(Events.EVENT_LOCATION, "Main St 1");
            long id = ContentUris.parseId(cr.insert(Events.CONTENT_URI, v));
            for (int m : new int[] {30, 1440}) {
                v = new ContentValues();
                v.put(Reminders.EVENT_ID, id);
                v.put(Reminders.MINUTES, m);
                v.put(Reminders.METHOD, Reminders.METHOD_ALERT);
                cr.insert(Reminders.CONTENT_URI, v);
            }
            v = event(home, "Стендап", at("2026-03-02 10:00"), 0);
            v.put(Events.DURATION, "P900S");
            v.put(Events.RRULE, "FREQ=WEEKLY;COUNT=6;BYDAY=MO,WE");
            return id > 0 && cr.insert(Events.CONTENT_URI, v) != null;
        });
        long dentist = idOf(Events.CONTENT_URI, "title = 'Dentist'");
        Uri one = ContentUris.withAppendedId(Events.CONTENT_URI, dentist);
        step("event", () -> cell(one, Events.TITLE, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.EVENT_TIMEZONE, Events.ALL_DAY, Events.HAS_ALARM,
                Events.ORGANIZER, Events.IS_ORGANIZER, Events.SELF_ATTENDEE_STATUS, Events.CALENDAR_DISPLAY_NAME, Events.STATUS) + " "
                + day(Long.parseLong(cell(one, Events.DTSTART))) + " " + day(Long.parseLong(cell(one, Events.DTEND))) + " "
                + Integer.toHexString(Integer.parseInt(cell(one, Events.DISPLAY_COLOR))) + " " + cr.getType(one));
        step("reminders", () -> rows(Reminders.CONTENT_URI, new String[] {"minutes", "method"}, "event_id = " + dentist, null, "minutes"));
        step("guests", () -> rows(Attendees.CONTENT_URI, new String[] {"attendeeName", "attendeeEmail", "attendeeStatus", "attendeeRelationship", "title"},
                "event_id = ?", new String[] {"" + dentist}, "attendeeName"));
        step("series", () -> rows(Events.CONTENT_URI, new String[] {Events.RRULE, Events.DURATION, Events.DTEND}, "title = 'Стендап'", null, null));
        step("agenda", () -> agenda("2026-03-01", "2026-03-31", null));
        step("whole days", () -> {
            // (Days are Julian ones; 2461102 is 2026-03-02.)
            Uri u = during(Instances.CONTENT_BY_DAY_URI, 2461103, 2461103);
            return rows(u, new String[] {"title", "startDay", "endDay", "startMinute", "endMinute", "allDay"}, null, null, null);
        });
        step("minutes", () -> {
            String[] got = rows(during(Instances.CONTENT_URI, at("2026-03-02 09:10"), at("2026-03-02 09:20")),
                    new String[] {"startDay", "startMinute", "endMinute"}, "title = 'Dentist'", null, null).replaceAll("[\\[\\]]", "").split(" ");
            long local = at("2026-03-02 09:00") + TimeZone.getDefault().getOffset(at("2026-03-02 09:00"));
            return (Long.parseLong(got[0]) == local / DAY + 2440588) + " " + (Long.parseLong(got[1]) == local % DAY / 60000) + " "
                    + (Long.parseLong(got[2]) - Long.parseLong(got[1]));
        });
        step("search", () -> {
            Uri span = during(Instances.CONTENT_SEARCH_URI, at("2026-01-01 00:00"), at("2026-12-31 00:00"));
            return rows(Uri.withAppendedPath(span, "main dent"), new String[] {"title"}, null, null, null)
                    + rows(Uri.withAppendedPath(span, "bob"), new String[] {"title"}, null, null, null)
                    + rows(Uri.withAppendedPath(span, "100%"), new String[] {"title"}, null, null, null);
        });
        CountDownLatch told = new CountDownLatch(1);
        ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean self, Uri uri) { told.countDown(); }
        };
        cr.registerContentObserver(CalendarContract.CONTENT_URI, true, observer);
        long[] made = new long[4];
        step("made", () -> {
            ArrayList<ContentProviderOperation> ops = new ArrayList<>();
            ContentValues v = event(home, "Lunch", at("2026-03-05 11:00"), at("2026-03-05 12:00"));
            v.put(Events.EVENT_LOCATION, "Café");
            v.put(Events.CUSTOM_APP_PACKAGE, getPackageName());
            v.put(Events.AVAILABILITY, Events.AVAILABILITY_FREE);
            ops.add(ContentProviderOperation.newInsert(Events.CONTENT_URI).withValues(v).build());
            for (int m : new int[] {10, 60}) {
                ops.add(ContentProviderOperation.newInsert(Reminders.CONTENT_URI).withValueBackReference(Reminders.EVENT_ID, 0)
                        .withValue(Reminders.MINUTES, m).withValue(Reminders.METHOD, Reminders.METHOD_ALERT).build());
            }
            ContentProviderResult[] r = cr.applyBatch(CalendarContract.AUTHORITY, ops);
            made[0] = ContentUris.parseId(r[0].uri);
            return r.length + " " + cell(r[0].uri, "title", "eventLocation", "customAppPackage", "availability", "hasAlarm", "eventTimezone") + " "
                    + rows(Reminders.CONTENT_URI, new String[] {"minutes"}, "event_id = " + made[0], null, "minutes") + " " + agenda("2026-03-05", "2026-03-06", null);
        });
        step("told", () -> told.await(5, TimeUnit.SECONDS));
        step("changed", () -> {
            Uri u = ContentUris.withAppendedId(Events.CONTENT_URI, made[0]);
            ContentValues v = new ContentValues();
            v.put(Events.TITLE, "Long lunch");
            v.put(Events.DTEND, at("2026-03-05 13:30"));
            int n = cr.update(u, v, null, null);
            int fewer = cr.delete(Reminders.CONTENT_URI, "event_id = ? AND minutes = 60", new String[] {"" + made[0]});
            return n + " " + fewer + " " + cell(u, "title", "eventLocation") + " " + day(Long.parseLong(cell(u, "dtend"))) + " "
                    + rows(Reminders.CONTENT_URI, new String[] {"minutes"}, "event_id = " + made[0], null, null);
        });
        step("own things", () -> {
            ContentValues v = new ContentValues();
            v.put("event_id", made[0]);
            v.put("name", "color");
            v.put("value", "blue");
            cr.insert(ExtendedProperties.CONTENT_URI, v);
            v = new ContentValues();
            v.put(Attendees.EVENT_ID, made[0]);
            v.put(Attendees.ATTENDEE_NAME, "Eve");
            v.put(Attendees.ATTENDEE_EMAIL, "eve@example.com");
            Uri guest = cr.insert(Attendees.CONTENT_URI, v);
            v = new ContentValues();
            v.put(Attendees.ATTENDEE_STATUS, Attendees.ATTENDEE_STATUS_ACCEPTED);
            int n = cr.update(guest, v, null, null);
            return rows(ExtendedProperties.CONTENT_URI, new String[] {"name", "value"}, "event_id = " + made[0], null, null) + " " + n + " "
                    + rows(Attendees.CONTENT_URI, new String[] {"attendeeName", "attendeeStatus", "title"}, "event_id = " + made[0], null, null);
        });
        step("removed", () -> cr.delete(ContentUris.withAppendedId(Events.CONTENT_URI, made[0]), null, null) + " " + agenda("2026-03-05", "2026-03-06", null)
                + " " + rows(Attendees.CONTENT_URI, new String[] {"attendeeName"}, "event_id = " + made[0], null, null));
        step("new series", () -> {
            ContentValues v = event(home, "Gym", at("2026-04-01 16:00"), 0);
            v.put(Events.DURATION, "PT1H30M");
            v.put(Events.RRULE, "FREQ=DAILY;UNTIL=20260405T235959Z");
            v.put(Events.EXDATE, "20260402T160000Z");
            made[1] = ContentUris.parseId(cr.insert(Events.CONTENT_URI, v));
            return cell(ContentUris.withAppendedId(Events.CONTENT_URI, made[1]), "rrule", "duration", "dtend") + " " + agenda("2026-04-01", "2026-04-10", null);
        });
        step("one less", () -> {
            ContentValues v = new ContentValues();
            v.put(Events.ORIGINAL_INSTANCE_TIME, at("2026-04-03 16:00"));
            v.put(Events.STATUS, Events.STATUS_CANCELED);
            Uri u = cr.insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, made[1]), v);
            return (u != null) + " " + agenda("2026-04-01", "2026-04-10", null);
        });
        step("one other", () -> {
            ContentValues v = new ContentValues();
            v.put(Events.ORIGINAL_INSTANCE_TIME, at("2026-04-04 16:00"));
            v.put(Events.TITLE, "Pool");
            v.put(Events.DTSTART, at("2026-04-04 18:00"));
            Uri u = cr.insert(ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, made[1]), v);
            String[] is = cell(u, "title", "original_id", "originalInstanceTime", "dtstart", "dtend").split(" ");
            return is[0] + " " + (Long.parseLong(is[1]) == made[1]) + " " + day(Long.parseLong(is[2])) + " " + day(Long.parseLong(is[3])) + " "
                    + day(Long.parseLong(is[4])) + " " + agenda("2026-04-01", "2026-04-10", null);
        });
        step("series removed", () -> cr.delete(Events.CONTENT_URI, "_id = " + made[1], null) + " " + agenda("2026-04-01", "2026-04-10", null));
        step("whole day made", () -> {
            ContentValues v = event(home, "Trip", at("2026-05-01 00:00"), at("2026-05-03 00:00"));
            v.put(Events.ALL_DAY, 1);
            v.put(Events.EVENT_TIMEZONE, "UTC");
            Uri u = cr.insert(Events.CONTENT_URI, v);
            String s = rows(during(Instances.CONTENT_BY_DAY_URI, 2461163, 2461163), new String[] {"title", "startDay", "endDay"}, null, null, null);
            return s + " " + cr.delete(u, null, null);
        });
        step("long ago", () -> {
            Uri u = cr.insert(Events.CONTENT_URI, event(home, "Moon", at("1999-07-20 20:00"), at("1999-07-20 21:00")));
            return agenda("1999-01-01", "2000-01-01", null) + " " + cell(u, "title") + " " + cr.delete(u, null, null);
        });
        step("read only", () -> cr.insert(Events.CONTENT_URI, event(days, "Mine", at("2026-03-05 11:00"), at("2026-03-05 12:00"))) + " "
                + rows(Events.CONTENT_URI, new String[] {"title"}, "title = 'Mine'", null, null));
        step("wrong", () -> {
            ContentValues v = event(home, "No zone", at("2026-03-05 11:00"), at("2026-03-05 12:00"));
            v.remove(Events.EVENT_TIMEZONE);
            StringBuilder s = new StringBuilder();
            try {
                cr.insert(Events.CONTENT_URI, v);
            } catch (IllegalArgumentException e) {
                s.append(e.getMessage());
            }
            try {
                cr.insert(Calendars.CONTENT_URI, v);
            } catch (IllegalArgumentException e) {
                s.append("; ").append(e.getMessage());
            }
            return s;
        });
        step("new calendar", () -> {
            Uri as = Calendars.CONTENT_URI.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                    .appendQueryParameter(Calendars.ACCOUNT_NAME, "Tests").appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build();
            ContentValues v = new ContentValues();
            v.put(Calendars.ACCOUNT_NAME, "Tests");
            v.put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL);
            v.put(Calendars.NAME, "tests");
            v.put(Calendars.CALENDAR_DISPLAY_NAME, "Tests");
            v.put(Calendars.CALENDAR_COLOR, 0xff00ff00);
            v.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER);
            v.put(Calendars.OWNER_ACCOUNT, "Tests");
            Uri u = cr.insert(as, v);
            long id = ContentUris.parseId(u);
            ContentValues name = new ContentValues();
            name.put(Calendars.CALENDAR_DISPLAY_NAME, "Checks");
            int n = cr.update(ContentUris.withAppendedId(Calendars.CONTENT_URI, id), name, null, null);
            String is = rows(Calendars.CONTENT_URI, new String[] {"calendar_displayName", "account_name", "account_type", "name"}, "account_name = 'Tests'", null, null);
            Uri e = cr.insert(Events.CONTENT_URI, event(id, "Inside", at("2026-03-05 11:00"), at("2026-03-05 12:00")));
            is += " " + cell(e, "calendar_displayName") + " " + Integer.toHexString(Integer.parseInt(cell(e, "displayColor")));
            return n + " " + is + " " + cr.delete(ContentUris.withAppendedId(as, id), null, null) + " " + rows(Events.CONTENT_URI, new String[] {"title"}, "title = 'Inside'", null, null);
        });
        step("new event's screen", () -> show(new Intent(Intent.ACTION_INSERT).setData(Events.CONTENT_URI).putExtra(Events.TITLE, "Concert")
                .putExtra(Events.EVENT_LOCATION, "Hall").putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, at("2026-06-01 18:00"))
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, at("2026-06-01 20:00"))));
        step("closed", () -> show(new Intent(Intent.ACTION_EDIT).setType("vnd.android.cursor.item/event").putExtra("title", "Holiday")
                .putExtra("beginTime", at("2026-06-02 00:00")).putExtra("allDay", true)));
        step("event's screen", () -> show(new Intent(Intent.ACTION_VIEW, one)));
        step("day's screen", () -> show(new Intent(Intent.ACTION_VIEW, Uri.parse("content://com.android.calendar/time/" + at("2026-03-02 09:00")))));
        cr.unregisterContentObserver(observer);
        log("done");
        runOnUiThread(this::finish);
    }
}
