package io.github.watchsync;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Scoped Notes adapter. The Notes provider's caller checks remain in place. */
final class NotesTodos {
    static final String DESCRIPTOR = "io.github.watchsync.todos";
    static final int READ = IBinder.FIRST_CALL_TRANSACTION;
    static final int WRITE = READ + 1;
    static final int VERIFY = WRITE + 1;
    static final int MAX_TEXT = 1800;
    static final int PAGE_SIZE = 96;
    private static final Uri ROWS = Uri.parse("content://com.miui.todo.provider/todo/private");
    // Reserved text field retained by the legacy provider. The marker identifies an interrupted insert.
    private static final String IMPORT_MARKER = "pre_text8";
    private static final String SIMPLE = "hide_type = 0 AND list_type = 0 AND input_type = 0 "
        + "AND remind_repeat_type = 0 AND remind_type IN (0, 2)";
    private static final String[] COLUMNS = {
        "id", "plain_text", "content", "remind_time", "create_time", "last_modified_time",
        "is_finish", "mark_finish_time", "local_status", "sync_id"
    };
    private static final String[] PAGE_COLUMNS = {
        "id", boundedText("plain_text"), boundedText("content"), "remind_time", "create_time", "last_modified_time",
        "is_finish", "mark_finish_time", "local_status", "CASE WHEN " + SIMPLE
            + " AND (plain_text IS NULL OR length(plain_text) <= " + MAX_TEXT + ") THEN 1 ELSE 0 END",
        "CASE WHEN length(" + IMPORT_MARKER + ") <= " + TodoPolicy.MAX_MARKER_LENGTH
            + " THEN " + IMPORT_MARKER + " END"
    };
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Context app;
    private final SharedPreferences settings;
    private final SharedPreferences ids;
    private final ContentResolver resolver;
    private final Method cancelAlarm;
    private final Method scheduleAlarm;
    private final Method nextSortId;
    private final String namespace;
    private volatile int watchUid = -1;

    NotesTodos(Context app, SharedPreferences settings, ClassLoader loader) throws Exception {
        this.app = app;
        this.settings = settings;
        resolver = app.getContentResolver();
        Class<?> scheduler = Reflect.type(loader, "com.miui.todo.feature.remind.TodoAlarmScheduler");
        cancelAlarm = Reflect.method(scheduler, "cancel", Context.class, long.class);
        scheduleAlarm = Reflect.method(scheduler, "schedule", Context.class, long.class, long.class);
        nextSortId = Reflect.method(Reflect.type(loader, "m7.v7"), "b");
        ids = app.getSharedPreferences("io.github.watchsync.todo-ids", Context.MODE_PRIVATE);
        String stored = ids.getString("namespace", null);
        namespace = stored == null ? UUID.randomUUID().toString() : stored;
        if (stored == null && !ids.edit().putString("namespace", namespace).commit()) {
            throw new IllegalStateException("Notes task identity could not be saved");
        }
    }

    private final Binder endpoint = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
                throws android.os.RemoteException {
            if (code != READ && code != WRITE && code != VERIFY) return super.onTransact(code, data, reply, flags);
            if (watchUid < 0 || Binder.getCallingUid() != watchUid) {
                throw new SecurityException("Unapproved task client");
            }
            data.enforceInterface(DESCRIPTOR);
            long cursor = code == WRITE ? 0L : data.readLong();
            Bundle request = code == WRITE ? data.readBundle(Bundle.class.getClassLoader()) : null;
            data.enforceNoDataAvail();
            var pending = worker.submit(() -> {
                if (!Config.enabled(settings, Config.TODOS, false)) return null;
                if (code == READ) return cursor < 0 ? null : page(cursor);
                if (code == VERIFY) return cursor <= 0 ? null : verifySource(cursor);
                if (!Config.enabled(settings, Config.TODO_WRITES, false) || request == null) return null;
                return write(request);
            });
            Bundle result;
            try {
                result = pending.get(4, TimeUnit.SECONDS);
            } catch (Exception failed) {
                pending.cancel(false);
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
                result = null;
            }
            reply.writeNoException();
            reply.writeBundle(result);
            return true;
        }
    };

    void start(WatchModule module) {
        resolver.registerContentObserver(ROWS, true, ClockBridge.observe(() ->
            worker.execute(() -> {
                if (Config.enabled(settings, Config.TODOS, false)) {
                    call("todo_changed", null);
                }
            })));
        module.keepPreferenceListener(settings, (options, key) -> {
            if (Config.TODOS.equals(key) || Config.SyncCategory.NOTIFICATIONS.key.equals(key)) {
                worker.execute(this::publish);
            }
        });
        worker.scheduleWithFixedDelay(this::publish, 0, 45, TimeUnit.SECONDS);
    }

    private void publish() {
        Bundle registration = new Bundle();
        registration.putBinder("notes", Config.enabled(settings, Config.TODOS, false) ? endpoint : null);
        Bundle response = call("todo_register", registration);
        watchUid = response == null ? -1 : response.getInt("uid", -1);
    }

    private Bundle call(String method, Bundle value) {
        try {
            return SyncProvider.call(app, method, null, value);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private static String boundedText(String column) {
        return "CASE WHEN " + SIMPLE + " AND length(" + column + ") <= " + MAX_TEXT
            + " THEN " + column + " END";
    }

    private Bundle page(long after) {
        ArrayList<Bundle> rows = new ArrayList<>();
        long[] present = new long[PAGE_SIZE];
        long[] imports = new long[PAGE_SIZE];
        int count = 0;
        int imported = 0;
        try (Cursor cursor = resolver.query(ROWS, PAGE_COLUMNS, "id > ?", new String[]{Long.toString(after)}, "id ASC")) {
            if (cursor == null) return null;
            while (count < present.length && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                present[count++] = id;
                String marker = cursor.getString(10);
                String key = TodoPolicy.importKey(namespace, marker);
                if (key != null) {
                    if (!recoverImport(id, marker, key)) return null;
                    if (!key.equals(TodoPolicy.phoneKey(namespace, id))) imports[imported++] = id;
                }
                String text = pageText(cursor);
                if (text == null) continue;
                boolean deleted = TodoPolicy.deleted(cursor.getInt(8));
                Bundle task = row(id, text, cursor.getLong(3), cursor.getLong(4), cursor.getLong(5),
                    cursor.getInt(6) == 1, cursor.getLong(7), deleted);
                task.putBoolean("marked_import", key != null);
                rows.add(task);
            }
        }
        Bundle result = new Bundle();
        result.putParcelableArrayList("rows", rows);
        result.putLongArray("present", java.util.Arrays.copyOf(present, count));
        result.putLongArray("imports", java.util.Arrays.copyOf(imports, imported));
        result.putString("namespace", namespace);
        return result;
    }

    private static String pageText(Cursor cursor) {
        if (TodoPolicy.deleted(cursor.getInt(8))) return "";
        if (cursor.getInt(9) != 1) return null;
        String text = cursor.getString(1);
        if (text == null || text.isBlank()) text = cursor.getString(2);
        return validText(text) ? text : null;
    }

    private Bundle verifySource(long id) {
        try (Cursor cursor = resolver.query(ROWS, PAGE_COLUMNS, "id = ?", new String[]{Long.toString(id)}, null)) {
            if (cursor == null) return null;
            var state = !cursor.moveToFirst() ? TodoPolicy.SourceState.MISSING
                : pageText(cursor) == null ? TodoPolicy.SourceState.OUTSIDE_SCOPE : TodoPolicy.SourceState.SUPPORTED;
            Bundle result = new Bundle();
            result.putString("namespace", namespace);
            result.putString("state", state.name());
            return result;
        }
    }

    private boolean recoverImport(long id, String marker, String key) {
        String mappedKey = ids.getString("row:" + id, null);
        long mappedId = ids.getLong("key:" + key, 0L);
        if (key.equals(mappedKey) && mappedId == id) return true;
        if (!TodoPolicy.recoverableMapping(namespace, id, key, mappedKey, mappedId)
                || findImportedRow(marker) != id) return false;
        updateAlarm(read(id));
        return ids.edit().putString("row:" + id, key).putLong("key:" + key, id).remove("pending:" + key)
            .remove("version:" + id).remove("watch:" + id).commit();
    }

    private Bundle row(long id, String text, long due, long created, long version, boolean complete,
                       long completed, boolean deleted) {
        Bundle row = new Bundle();
        row.putString("key", ids.getString("row:" + id, TodoPolicy.phoneKey(namespace, id)));
        row.putLong("id", id);
        row.putString("text", text);
        row.putLong("due", due);
        row.putLong("created", created);
        row.putLong("version", version);
        long syncedVersion = ids.getLong("version:" + id, 0L) == version
            ? ids.getLong("watch:" + id, version) : version;
        row.putLong("modified", syncedVersion);
        row.putBoolean("complete", complete);
        row.putLong("completed", completed);
        row.putBoolean("deleted", deleted);
        return row;
    }

    private Bundle write(Bundle request) throws ReflectiveOperationException {
        String key = request.getString("key");
        String op = request.getString("op", "");
        long remoteTime = request.getLong("modified");
        long now = System.currentTimeMillis();
        if (!TodoPolicy.validKey(key) || remoteTime <= 0 || remoteTime > now + 300_000) return null;
        if ("create".equals(op)) return create(request, key, remoteTime);
        if (!"update".equals(op) && !"delete".equals(op)) return null;

        long id = request.getLong("id");
        Bundle current = read(id);
        if (current == null || !key.equals(current.getString("key"))) return null;
        if (current.getBoolean("deleted")) return "delete".equals(op) ? current : null;
        if (!TodoPolicy.applyChange(request.getLong("version"), current.getLong("version"),
                current.getLong("modified"), remoteTime, now)) {
            return null;
        }
        ContentValues values = new ContentValues();
        if ("delete".equals(op)) {
            values.put("local_status", 3);
        } else {
            String text = request.getString("text");
            long due = request.getLong("due");
            if (!validText(text) || due < 0) return null;
            if (!text.equals(current.getString("text"))) {
                if (!current.getBoolean("plain_native")) return null;
                putText(values, text);
            }
            if (due != current.getLong("due")) putDue(values, due);
            if (current.getLong("sync_id") != 0) values.put("local_status", 2);
            if (current.getBoolean("complete") && !request.getBoolean("complete")) {
                values.put("custom_sort_id", (Long) nextSortId.invoke(null));
            }
            if (current.getBoolean("complete") != request.getBoolean("complete")) {
                putCompletion(values, request, remoteTime);
            }
        }
        values.put("last_modified_time", now);
        if (resolver.update(ROWS, values, SIMPLE + " AND id = ? AND last_modified_time = ? AND sync_id = ?"
                + " AND local_status NOT IN (3, 4)", new String[]{Long.toString(id),
                    Long.toString(current.getLong("version")), Long.toString(current.getLong("sync_id"))}) != 1) return null;
        Bundle saved = recordVersion(read(id), remoteTime, now);
        updateAlarm(saved);
        return saved;
    }

    private Bundle create(Bundle request, String key, long remoteTime) throws ReflectiveOperationException {
        long existing = ids.getLong("key:" + key, 0);
        if (existing > 0) {
            Bundle saved = read(existing);
            if (saved == null || !key.equals(saved.getString("key"))) return null;
            updateAlarm(saved);
            return saved;
        }
        String text = request.getString("text");
        long due = request.getLong("due");
        if (!validText(text) || due < 0) return null;
        String marker = TodoPolicy.createMarker(namespace, key);
        long id = findImportedRow(marker);
        if (id < 0) return null;
        if (id == 0) {
            // Older builds did not tag inserted rows, so an ambiguous legacy insert stays untouched.
            if (ids.getBoolean("pending:" + key, false)) return null;
            ContentValues values = new ContentValues();
            values.put(IMPORT_MARKER, marker);
            values.put("custom_sort_id", (Long) nextSortId.invoke(null));
            values.put("create_time", System.currentTimeMillis());
            putTask(values, request, remoteTime);
            Uri inserted = resolver.insert(ROWS, values);
            if (inserted == null || inserted.getLastPathSegment() == null) return null;
            id = Long.parseLong(inserted.getLastPathSegment());
            if (id <= 0) return null;
        }
        Bundle current = read(id);
        if (current == null) return null;
        var mapping = ids.edit().putLong("key:" + key, id).putString("row:" + id, key).remove("pending:" + key);
        if (!current.getBoolean("deleted") && text.equals(current.getString("text"))
                && due == current.getLong("due") && request.getBoolean("complete") == current.getBoolean("complete")) {
            mapping.putLong("version:" + id, current.getLong("version")).putLong("watch:" + id, remoteTime);
        }
        if (!mapping.commit()) return null;
        Bundle saved = read(id);
        updateAlarm(saved);
        return saved;
    }

    private long findImportedRow(String marker) {
        try (Cursor cursor = resolver.query(ROWS, new String[]{"id"}, IMPORT_MARKER + " = ?", new String[]{marker}, null)) {
            if (cursor == null) return -1L;
            if (!cursor.moveToFirst()) return 0L;
            long id = cursor.getLong(0);
            return id > 0 && !cursor.moveToNext() ? id : -1L;
        }
    }

    private static void putTask(ContentValues values, Bundle request, long remoteTime) {
        putText(values, request.getString("text"));
        putDue(values, request.getLong("due"));
        putCompletion(values, request, remoteTime);
    }

    private static void putText(ContentValues values, String text) {
        values.put("content", text);
        values.put("plain_text", text);
    }

    private static void putDue(ContentValues values, long due) {
        values.put("remind_type", due > 0 ? 2 : 0);
        values.put("remind_time", due);
        values.put("first_remind_time", due);
        values.put("expire_time", due);
    }

    private static void putCompletion(ContentValues values, Bundle request, long remoteTime) {
        boolean complete = request.getBoolean("complete");
        values.put("is_finish", complete ? 1 : 0);
        long completed = request.getLong("completed", remoteTime);
        values.put("mark_finish_time", TodoPolicy.completionTime(complete, completed > 0 ? completed : remoteTime));
    }

    private Bundle recordVersion(Bundle current, long remoteTime, long expected) {
        if (current == null || current.getLong("version") != expected) return null;
        long id = current.getLong("id");
        if (!ids.edit().putLong("version:" + id, expected).putLong("watch:" + id, remoteTime).commit()) return null;
        return read(id);
    }

    private void updateAlarm(Bundle saved) {
        if (saved == null) return;
        WatchModule.safely("reschedule changed Notes task", () -> {
            long id = saved.getLong("id");
            long due = saved.getLong("due");
            cancelAlarm.invoke(null, app, id);
            if (TodoPolicy.scheduleAlarm(saved.getBoolean("deleted"), saved.getBoolean("complete"),
                    due, System.currentTimeMillis())) {
                scheduleAlarm.invoke(null, app, id, due);
                announceDue(saved);
            }
        });
    }

    private void announceDue(Bundle saved) {
        // Notes already owns the exact alarm. The plug-in only needs to hear it when that alarm fires,
        // which is the same moment the Notes provider row is touched and this observer runs.
        var decision = NativeAlertPolicy.todoAlert(saved.getString("key"), saved.getString("text"),
            saved.getLong("due"), saved.getBoolean("complete"), saved.getBoolean("deleted"),
            true, System.currentTimeMillis());
        if (decision == null) return;
        app.sendBroadcast(new android.content.Intent(decision.action())
            .setPackage(decision.targetPackage())
            .putExtra("subject", decision.subject())
            .putExtra("_id", 0)
            .putExtra("uuid", decision.uuid())
            .putExtra("event_status", decision.eventStatus())
            .putExtra("repeat_type", 0)
            .putExtra("event_type", 0)
            .putExtra("alert_type", -1)
            .putExtra("title", decision.title())
            .putExtra("notification_body", decision.title())
            .putExtra("notification_time", decision.notificationTime())
            .putExtra("snooze_time", 0L));
    }

    private Bundle read(long id) {
        if (id <= 0) return null;
        try (Cursor cursor = resolver.query(ROWS, COLUMNS, SIMPLE + " AND id = ?",
                new String[]{Long.toString(id)}, null)) {
            if (cursor == null || !cursor.moveToFirst()) return null;
            boolean deleted = TodoPolicy.deleted(cursor.getInt(8));
            String text = deleted ? "" : cursor.getString(1);
            String raw = cursor.getString(2);
            if (!deleted && (text == null || text.isBlank())) text = raw;
            if (!deleted && !validText(text)) return null;
            Bundle found = row(id, text, cursor.getLong(3), cursor.getLong(4), cursor.getLong(5),
                cursor.getInt(6) == 1, cursor.getLong(7), deleted);
            found.putLong("sync_id", cursor.getLong(9));
            found.putBoolean("plain_native", raw == null || raw.equals(text));
            return found;
        }
    }

    private static boolean validText(String text) {
        return text != null && !text.isBlank() && text.length() <= MAX_TEXT;
    }
}
