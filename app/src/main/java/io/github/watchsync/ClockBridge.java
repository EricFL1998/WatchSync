package io.github.watchsync;

import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

final class ClockBridge {
    private static final Uri ALARMS = Uri.parse("content://com.android.deskclock/alarm");
    private static final Uri WAKE_ALARMS = Uri.parse("content://com.android.deskclock/sleep_alarms");
    private static final String[] PROJECTION = {"_id", "hour", "minutes", "daysofweek",
        "alarmtime", "enabled", "vibrate", "message", "alert", "type", "deleteAfterUse", "skiptime", "external_id"};
    private static final String CLOCK_ROOT = "com.android.deskclock.";
    private final Context context;
    private final ClassLoader loader;
    private final SharedPreferences prefs;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ScheduledFuture<?> pending;
    private final SharedPreferences.OnSharedPreferenceChangeListener preferenceListener = (p, key) -> refresh();
    final AlarmIdentity alarmIdentity;
    private volatile boolean alarmInsertTracked;
    private int ringingId = -1;
    private int ringingWatchId = -1;
    private long ringingSession;
    private Object ringingAlarm;
    private Object ringingTimer;
    private long finishedDuration;
    private long finishedAt;
    private long timerSession;
    private String finishedLabel;
    private volatile TimerCommand pendingTimerCommand;
    private JSONObject pendingRingEvent;
    private JSONObject pendingTimerEvent;
    private ClockNotificationPost lastClockNotificationPost;

    private record TimerCommand(Bundle entry, boolean restart, long duration, String label) { }
    private record ClockNotificationPost(Object alarm, long startedAt) { }

    ClockBridge(Context context, ClassLoader loader, SharedPreferences prefs) {
        this.context = context;
        this.loader = loader;
        this.prefs = prefs;
        alarmIdentity = new AlarmIdentity(context.getSharedPreferences("watchsync_alarm_identity", Context.MODE_PRIVATE));
    }

    void start() {
        ContentResolver resolver = context.getContentResolver();
        resolver.registerContentObserver(ALARMS, true, observe(this::refresh));
        resolver.registerContentObserver(WAKE_ALARMS, true, observe(this::refresh));
        resolver.registerContentObserver(WorldClockBridge.CITIES, true, observe(this::refresh));
        try {
            resolver.registerContentObserver(SyncProvider.COMMAND_EVENT, false, observe(() ->
                worker.execute(() -> {
                    processCommands();
                    refresh();
                })));
        } catch (RuntimeException e) {
            Log.w("WatchSync", "Unable to observe module state from Clock", e);
        }
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener);
        worker.scheduleWithFixedDelay(() -> {
            flushEvents();
            if (Config.enabled(prefs, Config.ALARMS, false) || Config.enabled(prefs, Config.BEDTIME, false)
                    || Config.enabled(prefs, Config.TIMERS, false)) {
                processCommands();
            }
        }, 5, 5, TimeUnit.SECONDS);
        refresh();
    }

    private synchronized void refresh() {
        if (pending != null) pending.cancel(false);
        pending = worker.schedule(this::sendSnapshot, 250, TimeUnit.MILLISECONDS);
    }

    static ContentObserver observe(Runnable change) {
        return new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) { change.run(); }
        };
    }

    private void sendSnapshot() {
        Bundle output = new Bundle();
        if (Config.enabled(prefs, Config.ALARMS, false)) {
            readSnapshot(output, "a", this::alarmSnapshot);
            if (output.containsKey("a")) output.putBoolean("alarm_identity", true);
        }
        if (Config.enabled(prefs, Config.BEDTIME, false)) readSnapshot(output, "b", this::wakeSnapshot);
        if (Config.sleepSyncEnabled(prefs)) readSnapshot(output, "sleep", this::sleepSchedule);
        if (Config.enabled(prefs, Config.WORLD, false)) {
            readSnapshot(output, "w", () -> WorldClockBridge.snapshot(context.getContentResolver()));
        }
        if (output.isEmpty()) return;
        try {
            SyncProvider.call(context, "clock", null, output);
            status("clock", "snapshot_ready");
        } catch (RuntimeException e) {
            Log.w("WatchSync", "Clock snapshot could not be posted", e);
            status("clock", "snapshot_failed");
        }
    }

    private void readSnapshot(Bundle output, String key, SnapshotReader reader) {
        try {
            Object snapshot = reader.read();
            if (snapshot != null) output.putString(key, snapshot.toString());
        } catch (Exception e) {
            Log.w("WatchSync", "Clock snapshot unavailable for " + key, e);
            status("clock", "snapshot_failed");
        }
    }

    private interface SnapshotReader {
        Object read() throws Exception;
    }

    private JSONObject sleepSchedule() throws Exception {
        Class<?> bedtime = Reflect.type(loader, CLOCK_ROOT + "alarm.bedtime.BedtimeUtil");
        boolean enabled = Boolean.TRUE.equals(readBedtime(bedtime, "isBedtimeOpen"))
            && Boolean.TRUE.equals(readBedtime(bedtime, "bedTimeAlarmCompleted"));
        JSONObject result = new JSONObject().put("enabled", enabled);
        if (!enabled) return result;
        int repeats = (Integer) readBedtime(bedtime, "getRepeatType");
        if (repeats < 1 || repeats > 127) return null;
        int bed = BedtimeSchedule.minuteOfDay((Integer) readBedtime(bedtime, "getSleepAlarmHour"),
            (Integer) readBedtime(bedtime, "getSleepAlarmMin"));
        int wake = BedtimeSchedule.minuteOfDay((Integer) readBedtime(bedtime, "getWakeAlarmHour"),
            (Integer) readBedtime(bedtime, "getWakeAlarmMin"));
        if (bed == wake) return null;
        return result.put("days", BedtimeSchedule.samsungDays(repeats)).put("start", bed).put("end", wake);
    }

    private Object readBedtime(Class<?> type, String method) throws Exception {
        return Reflect.method(type, method, Context.class).invoke(null, context);
    }

    void alarmInsertTracked() { alarmInsertTracked = true; }

    private JSONArray alarmSnapshot() throws Exception {
        if (!alarmInsertTracked) return null;
        synchronized (alarmIdentity) { return readAlarms(); }
    }

    private JSONArray readAlarms() throws Exception {
        JSONArray result = new JSONArray();
        Class<?> alarmClass = Reflect.type(loader, CLOCK_ROOT + "Alarm");
        var constructor = alarmClass.getConstructor(Cursor.class);
        var next = Reflect.method(Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper"),
            "calculateAlarmTime", Context.class, alarmClass);
        try (Cursor cursor = context.getContentResolver().query(ALARMS, PROJECTION, "type=0",
                null, "_id ASC")) {
            if (cursor == null) throw new IllegalStateException("No Clock cursor");
            while (cursor.moveToNext()) {
                int phoneId = cursor.getInt(0);
                if (phoneId < 0 || cursor.getInt(3) > 127 || cursor.getInt(3) < 0 || cursor.getLong(11) != 0) continue;
                int watchId = alarmIdentity.getOrCreate(phoneId, alarmVersion(cursor));
                if (watchId < 0) throw new IllegalStateException("Alarm identity unavailable");
                Object alarm = constructor.newInstance(cursor);
                Long alert = (Long) next.invoke(null, context, alarm);
                result.put(alarmRow(watchId, cursor.getInt(1), cursor.getInt(2), cursor.getInt(3),
                    cursor.getInt(5) == 1, cursor.getString(7), alert, readSnoozeMinutes()));
            }
        }
        return result;
    }

    private static String alarmVersion(Cursor cursor) throws Exception {
        JSONArray values = new JSONArray();
        for (int col = 1; col < PROJECTION.length; col++) values.put(cursor.getString(col));
        byte[] contents = values.toString().getBytes(StandardCharsets.UTF_8);
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(contents));
    }

    private int readSnoozeMinutes() {
        try {
            Class<?> util = Reflect.type(loader, CLOCK_ROOT + "util.Util");
            int minutes = (Integer) Reflect.method(util, "getSnoozeMinutes", Context.class).invoke(null, context);
            if (minutes >= 1 && minutes <= 60) return minutes;
        } catch (Exception ignored) { }
        return 10;
    }

    private static JSONObject alarmRow(int id, int hour, int minute, int days, boolean enabled, String label,
                                       long alert, int snoozeMinutes) throws Exception {
        return new JSONObject().put("id", id).put("hour", hour).put("minute", minute).put("days", days)
            .put("enabled", enabled).put("label", truncate(label)).put("alert", alert)
            .put("snooze_minutes", snoozeMinutes);
    }

    private JSONArray wakeSnapshot() throws Exception {
        JSONArray result = new JSONArray();
        Class<?> bedtime = Reflect.type(loader, CLOCK_ROOT + "alarm.bedtime.BedtimeUtil");
        if (!Boolean.TRUE.equals(Reflect.method(bedtime, "isBedtimeOpen", Context.class).invoke(null, context))) {
            return result;
        }
        Object wake = Reflect.method(bedtime, "getWakeAlarm", Context.class).invoke(null, context);
        if (wake == null) return result;
        Object days = Reflect.get(wake, "daysOfWeek");
        int repeat = (Integer) Reflect.invoke(days, "get", new Class<?>[0]);
        if (repeat < 0 || repeat > 127) return result;
        long next = (Long) Reflect.method(Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper"),
            "calculateAlarmTime", Context.class, wake.getClass()).invoke(null, context, wake);
        result.put(alarmRow(WearBridge.WAKE_ID, (Integer) Reflect.get(wake, "hour"),
            (Integer) Reflect.get(wake, "minutes"), repeat, Boolean.TRUE.equals(Reflect.get(wake, "enabled")),
            wakeLabel((String) Reflect.get(wake, "label")), next, readSnoozeMinutes()));
        return result;
    }

    void bedtimeChanged() { refresh(); }

    synchronized void clockNotificationPosted(Object alarm, long startedAt) {
        lastClockNotificationPost = new ClockNotificationPost(alarm, startedAt);
    }

    private synchronized long takeNotificationPostTime(Object alarm) {
        if (lastClockNotificationPost == null || lastClockNotificationPost.alarm() != alarm) return 0L;
        long startedAt = lastClockNotificationPost.startedAt();
        lastClockNotificationPost = null;
        return startedAt;
    }

    void ring(Object alarm) {
        long notificationStartedAt = takeNotificationPostTime(alarm);
        worker.execute(() -> {
            try {
                int id = (Integer) Reflect.get(alarm, "id");
                if (id == -2) {
                    endAlarm();
                    beginTimer(alarm, notificationStartedAt);
                    return;
                }
                endTimer();
                boolean wake = id == Integer.MIN_VALUE;
                if (!Config.enabled(prefs, Config.RING, false)
                        || (Integer) Reflect.get(alarm, "type") != 0) return;
                int watchId;
                if (wake) {
                    if (!Config.enabled(prefs, Config.BEDTIME, false)) return;
                    watchId = WearBridge.WAKE_ID;
                } else {
                    if (!Config.enabled(prefs, Config.ALARMS, false) || id < 0) return;
                    watchId = alarmIdentity.currentId(id);
                    if (watchId < 0) return;
                }
                Object daysOfWeek = Reflect.get(alarm, "daysOfWeek");
                int days = (Integer) Reflect.invoke(daysOfWeek, "get", new Class<?>[0]);
                if (days < 0 || days > 127 || (!wake && (Long) Reflect.get(alarm, "skipTime") != 0L)) return;
                endAlarm();
                ringingId = id;
                ringingWatchId = watchId;
                ringingAlarm = alarm;
                ringingSession = SystemClock.elapsedRealtimeNanos();
                String rawLabel = (String) Reflect.get(alarm, "label");
                String label = wake ? wakeLabel(rawLabel) : truncate(rawLabel);
                JSONObject event = new JSONObject().put("kind", "start").put("id", watchId)
                    .put("session", ringingSession).put("row", alarmRow(watchId,
                        (Integer) Reflect.get(alarm, "hour"), (Integer) Reflect.get(alarm, "minutes"), days,
                        true, label, (Long) Reflect.get(alarm, "time"), readSnoozeMinutes()));
                attachMirrorIdentity(event, id,
                    wake ? NotificationPolicy.ClockAlert.WAKE : NotificationPolicy.ClockAlert.RING,
                    notificationStartedAt);
                sendEvent("ring", event);
            } catch (Exception e) { Log.w("WatchSync", "Alarm ring event unavailable", e); }
        });
    }

    void ringEnded() {
        worker.execute(() -> {
            try {
                endAlarm();
                endTimer();
                if (pendingTimerCommand != null) finishTimerCommand(pendingTimerCommand);
            } catch (Exception e) { Log.w("WatchSync", "Clock alert stop unavailable", e); }
        });
    }

    private void endAlarm() throws Exception {
        if (ringingWatchId < 0) return;
        int watchId = ringingWatchId;
        ringingId = -1;
        ringingWatchId = -1;
        ringingAlarm = null;
        long session = ringingSession;
        ringingSession = 0;
        sendEvent("ring", new JSONObject().put("kind", "stop").put("id", watchId).put("session", session));
    }

    private void sendEvent(String kind, JSONObject value) throws Exception {
        value.put("issued", System.currentTimeMillis());
        if ("ring".equals(kind)) pendingRingEvent = value;
        else pendingTimerEvent = value;
        flushEvents();
    }

    private void flushEvents() {
        pendingRingEvent = flushEvent("ring", pendingRingEvent);
        pendingTimerEvent = flushEvent("timer", pendingTimerEvent);
    }

    private JSONObject flushEvent(String kind, JSONObject value) {
        if (value == null) return null;
        try {
            SyncProvider.call(context, kind, null, SyncProvider.value(value.toString()));
            return null;
        } catch (RuntimeException unavailable) {
            return value;
        }
    }

    private void beginTimer(Object alarm, long notificationStartedAt) throws Exception {
        if (!Config.enabled(prefs, Config.TIMERS, false) || ringingTimer == alarm) return;
        Class<?> dao = Reflect.type(loader, CLOCK_ROOT + "timer.TimerDao");
        finishedDuration = (Long) Reflect.method(dao, "getTimerDuration").invoke(null);
        finishedLabel = truncate((String) Reflect.get(alarm, "label"));
        finishedAt = SystemClock.elapsedRealtime();
        timerSession = SystemClock.elapsedRealtimeNanos();
        ringingTimer = alarm;
        JSONObject event = new JSONObject().put("kind", "start").put("duration", finishedDuration)
            .put("label", finishedLabel).put("session", timerSession);
        attachMirrorIdentity(event, -2, NotificationPolicy.ClockAlert.TIMER, notificationStartedAt);
        sendEvent("timer", event);
    }

    private void attachMirrorIdentity(JSONObject event, int id, NotificationPolicy.ClockAlert expected, long startedAt) {
        if (startedAt <= 0L) return;
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            var current = manager.getActiveNotifications();
            long now = System.currentTimeMillis();
            for (var notification : current) {
                long postTime = notification.getPostTime();
                if (notification.getId() == id && NotificationPolicy.clockAlert(notification) == expected
                        && NotificationPolicy.clockPostIsFresh(startedAt, postTime, now)) {
                    event.put("mirror_key", notification.getKey()).put("mirror_post", postTime)
                        .put("mirror_start", startedAt);
                    return;
                }
            }
        } catch (Exception unavailable) {
            // The native alert still goes out; the mirror needs positive evidence before suppression.
        }
    }

    private void endTimer() throws Exception {
        if (ringingTimer == null) return;
        ringingTimer = null;
        finishedAt = 0;
        sendEvent("timer", new JSONObject().put("kind", "stop").put("session", timerSession));
    }

    private boolean applyTimer(String op, long session, Bundle entry) {
        if (pendingTimerCommand != null) return pendingTimerCommand.entry().getLong("id") != entry.getLong("id");
        if (!Config.enabled(prefs, Config.TIMERS, false) || finishedAt == 0
                || session != timerSession || SystemClock.elapsedRealtime() - finishedAt > 60_000) return true;
        boolean restart = "timer_restart".equals(op);
        if (restart && (finishedDuration < 1_000 || finishedDuration > 86_400_000L)) return true;
        Object timer = ringingTimer;
        TimerCommand command = new TimerCommand(entry, restart, finishedDuration, finishedLabel);
        pendingTimerCommand = command;
        long deadline = SystemClock.elapsedRealtime() + 4_000;
        main.post(() -> {
            try {
                if (pendingTimerCommand != command || SystemClock.elapsedRealtime() >= deadline
                        || !Config.enabled(prefs, Config.TIMERS, false)) return;
                Class<?> service = Reflect.type(loader, CLOCK_ROOT + "alarm.alert.AlarmService");
                if (Reflect.method(service, "getCurrentAlarm").invoke(null) != timer
                        || !Boolean.TRUE.equals(Reflect.method(service, "getTimerAlarming").invoke(null))) {
                    worker.execute(() -> clearTimerCommand(command, false));
                    return;
                }
                Class<?> helper = Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper");
                Reflect.method(helper, "dismissTimer", Context.class).invoke(null, context);
                Reflect.method(helper, "notifyToFinishAlertUI", Context.class).invoke(null, context);
            } catch (Exception e) {
                Log.w("WatchSync", "Native timer dismissal failed", e);
                worker.execute(() -> clearTimerCommand(command, true));
            }
        });
        worker.schedule(() -> clearTimerCommand(command, true), 4, TimeUnit.SECONDS);
        return false;
    }

    private void finishTimerCommand(TimerCommand command) {
        boolean failed = false;
        try {
            if (command.restart() && Config.enabled(prefs, Config.TIMERS, false)) {
                Class<?> dao = Reflect.type(loader, CLOCK_ROOT + "timer.TimerDao");
                Object current = Reflect.method(dao, "getTimer", Context.class).invoke(null, context);
                if ((Integer) Reflect.invoke(current, "getState", new Class<?>[0]) == 0) {
                    Intent restart = new Intent().setClassName(context, CLOCK_ROOT + "timer.TimerService")
                        .putExtra("timer.intent.extra", command.duration());
                    Class<?> helper = Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper");
                    String labelKey = (String) Reflect.field(helper, "ACTION_TIMER_NAME").get(null);
                    if (!command.label().isEmpty()) restart.putExtra(labelKey, command.label());
                    failed = context.startForegroundService(restart) == null;
                }
            }
        } catch (Exception e) {
            Log.w("WatchSync", "Native timer restart failed", e);
            failed = true;
        }
        clearTimerCommand(command, failed);
    }

    private void clearTimerCommand(TimerCommand command, boolean failed) {
        if (pendingTimerCommand != command) return;
        pendingTimerCommand = null;
        if (failed) status("clock", "command_failed");
        try { SyncProvider.call(context, "ack", null, command.entry()); }
        catch (RuntimeException e) { Log.w("WatchSync", "Timer command acknowledgement unavailable", e); }
    }

    private void processCommands() {
        try {
            Bundle response = SyncProvider.call(context, "commands", null, null);
            if (response == null) return;
            var entries = response.getParcelableArrayList("entries", Bundle.class);
            if (entries == null) return;
            for (Bundle entry : entries) {
                boolean acknowledge = true;
                try {
                    if (SystemClock.elapsedRealtime() - entry.getLong("time") < 45_000) {
                        acknowledge = apply(new JSONObject(entry.getString("value")), entry);
                    }
                } catch (Exception e) {
                    Log.w("WatchSync", "Watch command failed", e);
                    status("clock", "command_failed");
                } finally {
                    if (acknowledge) SyncProvider.call(context, "ack", null, entry);
                }
            }
        } catch (Exception e) { Log.w("WatchSync", "Watch commands unavailable", e); }
    }

    private boolean apply(JSONObject command, Bundle entry) throws Exception {
        String operation = command.getString("op");
        if ("timer_dismiss".equals(operation) || "timer_restart".equals(operation)) {
            return applyTimer(operation, command.getLong("session"), entry);
        }
        if ("alarm_snooze".equals(operation) || "alarm_dismiss".equals(operation)) {
            applyAlarmAlertAction(operation, command.getLong("session"), command.getInt("id"));
            return true;
        }
        if (alarmInsertTracked && Config.enabled(prefs, Config.ALARMS, false)
                && ("update".equals(operation) || "delete".equals(operation))) {
            synchronized (alarmIdentity) { applyRecord(command, operation); }
        }
        return true;
    }

    private void applyAlarmAlertAction(String operation, long session, int watchId) {
        if (!Config.enabled(prefs, Config.RING, false)) return;
        boolean wake = watchId == WearBridge.WAKE_ID;
        if (wake ? !Config.enabled(prefs, Config.BEDTIME, false) : !Config.enabled(prefs, Config.ALARMS, false)) return;
        Object alarm = ringingAlarm;
        if (alarm == null || session != ringingSession || watchId != ringingWatchId) return;
        boolean snooze = "alarm_snooze".equals(operation);
        main.post(() -> {
            try {
                Class<?> alarmType = Reflect.type(loader, CLOCK_ROOT + "Alarm");
                Class<?> helper = Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper");
                if (snooze) {
                    Reflect.method(helper, "snoozeAlarm", Context.class, alarmType).invoke(null, context, alarm);
                } else {
                    Reflect.method(helper, "dismissAlarm", Context.class, alarmType).invoke(null, context, alarm);
                    WatchModule.safely("reset snooze reminder count", () ->
                        Reflect.method(Reflect.type(loader, CLOCK_ROOT + "settings.AlarmSettingsActivity"),
                            "resetSnoozeRepeatCountRemind").invoke(null));
                }
                Reflect.method(helper, "notifyToFinishAlertUI", Context.class).invoke(null, context);
            } catch (Exception e) {
                Log.w("WatchSync", "Watch alarm action failed: " + operation, e);
                status("clock", "command_failed");
            }
        });
    }

    private void applyRecord(JSONObject command, String operation) throws Exception {
        int watchId = command.getInt("id");
        int id = alarmIdentity.phoneId(watchId);
        if (id < 0) return;
        Class<?> alarmType = Reflect.type(loader, CLOCK_ROOT + "Alarm");
        Object alarm;
        try (Cursor cursor = context.getContentResolver().query(ContentUris.withAppendedId(ALARMS, id),
                PROJECTION, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.getInt(9) != 0 || cursor.getLong(11) != 0
                    || !alarmIdentity.matches(watchId, alarmVersion(cursor))) return;
            alarm = alarmType.getConstructor(Cursor.class).newInstance(cursor);
        }
        Class<?> helper = Reflect.type(loader, CLOCK_ROOT + "util.AlarmHelper");
        if ("delete".equals(operation)) {
            Reflect.method(helper, "deleteAlarm", Context.class, Integer[].class)
                .invoke(null, context, new Integer[]{id});
        } else if ("update".equals(operation)) {
            int time = command.getInt("time");
            int hour = time / 100;
            int minute = time % 100;
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) return;
            boolean enabled = command.getInt("active") == 1;
            Reflect.field(alarmType, "hour").setInt(alarm, hour);
            Reflect.field(alarmType, "minutes").setInt(alarm, minute);
            Reflect.field(alarmType, "enabled").setBoolean(alarm, enabled);
            Reflect.method(helper, "setAlarm", Context.class, alarmType).invoke(null, context, alarm);
        }
    }

    private void status(String key, String message) {
        try { SyncProvider.call(context, "status", key, SyncProvider.value(message)); }
        catch (RuntimeException ignored) { }
    }

    private String wakeLabel(String label) {
        if (label != null && !label.isBlank()) return truncate(label);
        try {
            return context.createPackageContext(BuildConfig.APPLICATION_ID, 0)
                .getString(R.string.wake_up_default);
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
            return "";
        }
    }

    private static String truncate(String label) {
        if (label == null) return "";
        return label.length() <= 120 ? label : label.substring(0, 120);
    }
}
