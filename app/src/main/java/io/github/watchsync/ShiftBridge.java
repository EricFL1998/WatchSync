package io.github.watchsync;

import android.Manifest;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Reminders;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Projects a configured Xiaomi shift cycle into a separate, locally owned Android calendar. */
final class ShiftBridge {
    private static final String ACCOUNT = "io.github.watchsync.shifts";
    private static final String NAME = "watch-sync-shifts";
    private static final String KEY = "watch-sync-shift:";
    private static final String OWNER = Calendars.ACCOUNT_NAME + "=? AND " + Calendars.ACCOUNT_TYPE
        + "=? AND " + Calendars.NAME + "=? AND " + Calendars.OWNER_ACCOUNT + "=?";
    private static final String[] OWNER_ARGS = {ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL, NAME, ACCOUNT};
    private static final Uri WRITABLE_EVENTS = adapterUri(Events.CONTENT_URI);
    private static final Uri WRITABLE_REMINDERS = adapterUri(Reminders.CONTENT_URI);

    private final Context calendar;
    private final SharedPreferences options;
    private final ContentResolver resolver;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Method subscribed;
    private final Method readCycle;
    private final Method label;
    private final Field interval;
    private final Field start;
    private final Field reminders;
    private final Field reminderSwitch;
    private final Field type;
    private final Field minutes;

    private record Existing(long id, long begin, long end, boolean allDay, String title, String timezone,
                            boolean hasReminder) {}

    static void install(WatchModule module, ClassLoader loader, Context app, SharedPreferences options) throws Exception {
        new ShiftBridge(loader, app, options).start(module, loader);
    }

    private ShiftBridge(ClassLoader loader, Context app, SharedPreferences options) throws Exception {
        calendar = app;
        this.options = options;
        resolver = app.getContentResolver();
        Class<?> utility = Reflect.type(loader, "x4.e");
        Class<?> schema = Reflect.type(loader, "com.miui.calendar.shift.ShiftSchema");
        Class<?> line = Reflect.type(loader, "com.miui.calendar.shift.ShiftReminderSchema");
        subscribed = Reflect.method(utility, "e", Context.class);
        readCycle = Reflect.method(utility, "c", Context.class);
        label = Reflect.method(Reflect.type(loader, line.getName() + "$a"), "a", Context.class, int.class);
        interval = Reflect.field(schema, "interval");
        start = Reflect.field(schema, "startTimeMillis");
        reminders = Reflect.field(schema, "reminders");
        reminderSwitch = Reflect.field(schema, "isRemind");
        type = Reflect.field(line, "type");
        minutes = Reflect.field(line, "reminderMinutes");
    }

    private void start(WatchModule owner, ClassLoader loader) throws Exception {
        Class<?> utility = Reflect.type(loader, "x4.e");
        Class<?> schema = Reflect.type(loader, "com.miui.calendar.shift.ShiftSchema");
        Method saved = Reflect.method(utility, "h", Context.class, schema);
        Method changed = Reflect.method(utility, "i", Context.class, boolean.class);
        for (Method method : List.of(saved, changed)) {
            owner.hook(method).intercept(chain -> {
                Object result = chain.proceed();
                refresh();
                return result;
            });
        }
        owner.keepPreferenceListener(options, (preferences, key) -> {
            if (Config.SHIFTS.equals(key) || Config.SHIFT_ALERTS.equals(key) || Config.EVENTS.equals(key)
                    || Config.SyncCategory.CALENDAR.key.equals(key)) refresh();
        });
        refresh();
        worker.scheduleWithFixedDelay(() -> {
            if (enabled()) refreshSafely();
        }, 4, 4, TimeUnit.HOURS);
    }

    private void refresh() {
        worker.execute(this::refreshSafely);
    }

    private void refreshSafely() {
        WatchModule.safely("refresh Xiaomi shift calendar", this::reconcile);
    }

    private boolean enabled() {
        return Config.enabled(options, Config.SHIFTS, false) && Config.enabled(options, Config.EVENTS, true);
    }

    private void reconcile() throws Exception {
        if (calendar.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED
                || calendar.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        boolean requested = enabled();
        boolean active = requested && (Boolean) subscribed.invoke(null, calendar);
        ZoneId zone = ZoneId.systemDefault();
        List<ShiftPlan.Entry> upcoming = active ? readPlan(zone) : List.of();
        if (upcoming == null) return;
        Map<String, ShiftPlan.Entry> plan = new LinkedHashMap<>();
        Map<Integer, String> titles = new LinkedHashMap<>();
        for (ShiftPlan.Entry row : upcoming) {
            if (!titles.containsKey(row.type())) {
                String name = (String) label.invoke(null, calendar, row.type());
                if (name == null || name.isBlank()) return;
                titles.put(row.type(), name);
            }
            plan.put(KEY + row.date(), row);
        }

        long id = findCalendar();
        if (id < 0 && plan.isEmpty()) return;
        if (requested != enabled()) return;
        if (id < 0) id = createCalendar(zone);
        ArrayList<ContentProviderOperation> changes = new ArrayList<>();
        Map<String, Existing> existing = existing(id);
        for (Map.Entry<String, ShiftPlan.Entry> entry : plan.entrySet()) {
            String key = entry.getKey();
            ShiftPlan.Entry row = entry.getValue();
            String title = titles.get(row.type());
            String timezone = row.allDay() ? "UTC" : zone.getId();
            Existing stored = existing.remove(key);
            if (stored != null && stored.begin() == row.begin() && stored.end() == row.end()
                    && stored.allDay() == row.allDay() && stored.hasReminder() == !row.allDay()
                    && title.equals(stored.title()) && timezone.equals(stored.timezone())) continue;
            ContentValues values = values(row, title, timezone);
            if (stored == null) {
                values.put(Events.CALENDAR_ID, id);
                values.put(Events._SYNC_ID, key);
                values.put(Events.SELF_ATTENDEE_STATUS, CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED);
                int ref = changes.size();
                changes.add(ContentProviderOperation.newInsert(WRITABLE_EVENTS).withValues(values).build());
                if (!row.allDay()) changes.add(ContentProviderOperation.newInsert(WRITABLE_REMINDERS)
                    .withValueBackReference(Reminders.EVENT_ID, ref).withValues(alert()).build());
            } else {
                changes.add(ContentProviderOperation.newUpdate(WRITABLE_EVENTS)
                    .withSelection(ownedRow(), rowArgs(id, stored.id(), key)).withValues(values)
                    .withExpectedCount(1).build());
                changes.add(ContentProviderOperation.newDelete(WRITABLE_REMINDERS)
                    .withSelection(Reminders.EVENT_ID + "=?", new String[]{Long.toString(stored.id())}).build());
                if (!row.allDay()) changes.add(ContentProviderOperation.newInsert(WRITABLE_REMINDERS)
                    .withValue(Reminders.EVENT_ID, stored.id()).withValues(alert()).build());
            }
        }
        for (Map.Entry<String, Existing> unused : existing.entrySet()) {
            changes.add(ContentProviderOperation.newDelete(WRITABLE_EVENTS)
                .withSelection(ownedRow(), rowArgs(id, unused.getValue().id(), unused.getKey()))
                .withExpectedCount(1).build());
        }
        if (!changes.isEmpty() && requested == enabled()
                && (!requested || active == (Boolean) subscribed.invoke(null, calendar))) {
            resolver.applyBatch(CalendarContract.AUTHORITY, changes);
        }
    }

    private List<ShiftPlan.Entry> readPlan(ZoneId zone) throws Exception {
        Object plan = readCycle.invoke(null, calendar);
        if (plan == null) return null;
        long anchor = start.getLong(plan);
        Object rows = reminders.get(plan);
        int count = interval.getInt(plan);
        if (anchor <= 0 || rows == null || count < 1 || count > 60 || Array.getLength(rows) != count) return null;
        int[] types = new int[count];
        int[] positions = new int[count];
        for (int i = 0; i < count; i++) {
            Object row = Array.get(rows, i);
            if (row == null) return null;
            types[i] = type.getInt(row);
            positions[i] = minutes.getInt(row);
        }
        LocalDate today = LocalDate.now(zone);
        return ShiftPlan.project(Instant.ofEpochMilli(anchor).atZone(zone).toLocalDate(), today, 90,
            types, positions, reminderSwitch.getBoolean(plan) && Config.enabled(options, Config.SHIFT_ALERTS, false), zone);
    }

    private long findCalendar() {
        try (Cursor cursor = resolver.query(Calendars.CONTENT_URI, new String[]{Calendars._ID}, OWNER,
                OWNER_ARGS, null)) {
            if (cursor == null) throw new IllegalStateException("No calendar cursor");
            if (!cursor.moveToFirst()) return -1L;
            long id = cursor.getLong(0);
            if (cursor.moveToNext()) throw new IllegalStateException("Duplicate Watch Sync calendar");
            return id;
        }
    }

    private long createCalendar(ZoneId zone) {
        ContentValues values = new ContentValues();
        values.put(Calendars.ACCOUNT_NAME, ACCOUNT);
        values.put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL);
        values.put(Calendars.OWNER_ACCOUNT, ACCOUNT);
        values.put(Calendars.NAME, NAME);
        values.put(Calendars.CALENDAR_DISPLAY_NAME, "Watch Sync · " + displayLabel());
        values.put(Calendars.CALENDAR_COLOR, 0xFF507BB3);
        values.put(Calendars.CALENDAR_TIME_ZONE, zone.getId());
        values.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_READ);
        values.put(Calendars.VISIBLE, 1);
        values.put(Calendars.SYNC_EVENTS, 1);
        Uri result = resolver.insert(adapterUri(Calendars.CONTENT_URI), values);
        if (result == null || result.getLastPathSegment() == null) throw new IllegalStateException("No shift calendar");
        return Long.parseLong(result.getLastPathSegment());
    }

    private String displayLabel() {
        return "zh".equals(calendar.getResources().getConfiguration().getLocales().get(0).getLanguage())
            ? "小米排班" : "Xiaomi shifts";
    }

    private Map<String, Existing> existing(long calendarId) {
        LinkedHashMap<String, Existing> result = new LinkedHashMap<>();
        String[] columns = {Events._ID, Events._SYNC_ID, Events.DTSTART, Events.DTEND, Events.ALL_DAY, Events.TITLE,
            Events.EVENT_TIMEZONE, Events.HAS_ALARM};
        try (Cursor cursor = resolver.query(Events.CONTENT_URI, columns, Events.CALENDAR_ID + "=? AND "
                + Events._SYNC_ID + " LIKE ?", new String[]{Long.toString(calendarId), KEY + "%"}, null)) {
            if (cursor == null) throw new IllegalStateException("No shifts cursor");
            while (cursor.moveToNext()) {
                String key = cursor.getString(1);
                Existing row = new Existing(cursor.getLong(0), cursor.getLong(2), cursor.getLong(3),
                    cursor.getInt(4) != 0, cursor.getString(5), cursor.getString(6), cursor.getInt(7) != 0);
                if (result.put(key, row) != null || result.size() > 180) {
                    throw new IllegalStateException("Invalid generated shift rows");
                }
            }
        }
        return result;
    }

    private static ContentValues values(ShiftPlan.Entry row, String title, String timezone) {
        ContentValues values = new ContentValues();
        values.put(Events.TITLE, title);
        values.put(Events.DTSTART, row.begin());
        values.put(Events.DTEND, row.end());
        values.put(Events.ALL_DAY, row.allDay() ? 1 : 0);
        values.put(Events.EVENT_TIMEZONE, timezone);
        values.put(Events.EVENT_END_TIMEZONE, timezone);
        values.put(Events.HAS_ALARM, row.allDay() ? 0 : 1);
        return values;
    }

    private static ContentValues alert() {
        ContentValues values = new ContentValues();
        values.put(Reminders.MINUTES, 0);
        values.put(Reminders.METHOD, Reminders.METHOD_ALERT);
        return values;
    }

    private static String ownedRow() {
        return Events.CALENDAR_ID + "=? AND " + Events._ID + "=? AND " + Events._SYNC_ID + "=?";
    }

    private static String[] rowArgs(long calendarId, long eventId, String key) {
        return new String[]{Long.toString(calendarId), Long.toString(eventId), key};
    }

    private static Uri adapterUri(Uri uri) {
        return uri.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, ACCOUNT)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build();
    }
}
