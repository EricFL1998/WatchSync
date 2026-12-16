package io.github.watchsync;

import android.content.Context;
import android.database.Cursor;
import android.util.Base64;
import android.util.Log;
import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import io.github.watchsync.HealthSamples.Stage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** Reads Samsung Health's encrypted health database in the :remote process, as WearBridge does. */
final class SamsungHealthDb {
    private static final String TAG = "WatchSync";
    private static final String SECURE_DB = "SecureHealthData.db";
    private static final String SQLITE = "com.samsung.android.database.sqlite.SQLiteDatabase";
    private static final String KEY_MANAGER = "com.samsung.android.service.health.security.KeyManager";
    private static final int OPEN_FLAGS = 16;
    private static final String T_SLEEP = "com_samsung_health_sleep";
    private static final String T_STAGE = "com_samsung_health_sleep__stage";
    private static final String T_HR = "com_samsung_health_heart__rate";
    private static final String T_SPO2 = "com_samsung_health_oxygen__saturation";
    private static final String T_STEPS = "com_samsung_health_step__count";

    private static final ThreadLocal<Boolean> OPENING = ThreadLocal.withInitial(() -> false);
    private static volatile String securePath;
    private static volatile byte[] secureKey;
    private static volatile Runnable listener;
    private static final AtomicBoolean earlyHooked = new AtomicBoolean();
    private static ClassLoader holderLoader;

    private SamsungHealthDb() { }

    static void installEarly(WatchModule module, ClassLoader loader) {
        holderLoader = loader;
        if (!earlyHooked.compareAndSet(false, true)) return;
        WatchModule.safely("Samsung Health DB open hooks", () -> {
            Class<?> sqlite = Reflect.type(loader, SQLITE);
            for (Method method : sqlite.getDeclaredMethods()) {
                String name = method.getName();
                if (!name.equals("openSecureDatabase") && !name.equals("openDatabase")
                        && !name.equals("openOrCreateDatabase")) continue;
                method.setAccessible(true);
                module.hook(method).intercept(chain -> {
                    List<Object> values = chain.getArgs() == null ? List.of() : chain.getArgs();
                    String path = extractPath(values);
                    byte[] key = extractKey(values);
                    if (OPENING.get() == false && path != null && path.endsWith(SECURE_DB) && key != null && key.length > 0) {
                        securePath = path;
                        secureKey = key.clone();
                    }
                    Object result = chain.proceed();
                    if (OPENING.get() == false && path != null && path.endsWith(SECURE_DB)) {
                        Runnable notify = listener;
                        if (notify != null) WatchModule.safely("Samsung Health DB changed", () -> notify.run());
                    }
                    return result;
                });
            }
        });
    }

    static void setListener(Runnable changed) {
        listener = changed;
    }

    private static String extractPath(List<Object> args) {
        if (args.isEmpty()) return null;
        Object first = args.get(0);
        if (first instanceof String path) return path;
        if (first instanceof File file) return file.getPath();
        return null;
    }

    private static byte[] extractKey(List<Object> args) {
        for (Object arg : args) if (arg instanceof byte[] bytes && bytes.length > 0) return bytes;
        return null;
    }

    static boolean available(Context context, ClassLoader loader) {
        return ensureKey(context, loader) != null;
    }

    private static byte[] ensureKey(Context context, ClassLoader loader) {
        byte[] cached = secureKey;
        if (cached != null && cached.length > 0) return cached;
        try {
            Class<?> keyClass = Reflect.type(loader == null ? holderLoader : loader, KEY_MANAGER);
            Object manager = null;
            for (Method candidate : keyClass.getDeclaredMethods()) {
                if (candidate.getParameterCount() == 0 && candidate.getName().equals("getInstance")) {
                    candidate.setAccessible(true);
                    manager = candidate.invoke(null);
                    break;
                }
            }
            if (manager == null && context != null) {
                Constructor<?> ctor = keyClass.getDeclaredConstructor(Context.class);
                ctor.setAccessible(true);
                manager = ctor.newInstance(context);
            }
            if (manager == null) return null;
            if (Boolean.TRUE.equals(noArg(manager, "isUserPasswordNeeded"))) return null;
            if (!Boolean.TRUE.equals(noArg(manager, "isKeyAvailable"))) {
                for (int i = 0; i < 3; i++) {
                    try { noArg(manager, "initialize"); } catch (Throwable ignored) { }
                    if (Boolean.TRUE.equals(noArg(manager, "isKeyAvailable"))) break;
                    if (i < 2) try { Thread.sleep(300); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            Object key = noArg(manager, "getDbKey");
            if (key instanceof byte[] bytes && bytes.length > 0) {
                secureKey = bytes.clone();
                if (context != null) {
                    File file = context.getDatabasePath(SECURE_DB);
                    if (file != null) securePath = file.getPath();
                }
                return secureKey;
            }
        } catch (Throwable unavailable) {
            Log.w(TAG, "Samsung Health secure key unavailable", unavailable);
        }
        return null;
    }

    private static Object noArg(Object target, String name) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == 0) {
                    method.setAccessible(true);
                    return method.invoke(target);
                }
            }
        }
        return null;
    }

    private static Object open(Context context, ClassLoader loader) throws Exception {
        byte[] key = ensureKey(context, loader);
        if (key == null) return null;
        String path = securePath;
        if (path == null && context != null) {
            File file = context.getDatabasePath(SECURE_DB);
            if (file != null) path = file.getPath();
        }
        if (path == null) return null;
        Class<?> sqlite = Reflect.type(loader == null ? holderLoader : loader, SQLITE);
        Method open = null;
        for (Method method : sqlite.getDeclaredMethods()) {
            if (method.getName().equals("openSecureDatabase") && method.getParameterCount() == 5) {
                open = method;
                break;
            }
        }
        if (open == null) return null;
        open.setAccessible(true);
        OPENING.set(true);
        try {
            return open.invoke(null, path, null, OPEN_FLAGS, null, key);
        } finally {
            OPENING.set(false);
        }
    }

    static Snapshot read(Context context, ClassLoader loader, int mask, long startSec, long nowSec) {
        Object db = null;
        try {
            db = open(context, loader);
            if (db == null) return new Snapshot(List.of(), true);
            var rows = new LinkedHashMap<String, Row>();
            long startMs = startSec * 1000L;
            long endMs = nowSec * 1000L;
            int tz = TimeZone.getDefault().getOffset(nowSec * 1000L) / 1000;
            if ((mask & Metric.STEPS.bit()) != 0) {
                for (Row row : steps(db, startMs, endMs, tz)) rows.put("s:" + row.time(), row);
            }
            if ((mask & Metric.HEART_RATE.bit()) != 0) {
                for (Row row : samples(db, T_HR, T_HR + "_heart__rate", T_HR + "_binning__data",
                        "heart_rate", Metric.HEART_RATE, 20, 250, startMs, endMs))
                    rows.put("hr:" + row.time(), row);
            }
            if ((mask & Metric.OXYGEN.bit()) != 0) {
                for (Row row : samples(db, T_SPO2, T_SPO2 + "_spo2", T_SPO2 + "_binning",
                        "spo2", Metric.OXYGEN, 50, 100, startMs, endMs))
                    rows.put("o:" + row.time(), row);
            }
            if ((mask & Metric.SLEEP.bit()) != 0) {
                for (Row row : sleep(db, startMs, endMs, tz)) rows.put("sl:" + row.end(), row);
            }
            return new Snapshot(new ArrayList<>(rows.values()), true);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Samsung Health direct read unavailable", unavailable);
            return new Snapshot(List.of(), true);
        } finally {
            if (db != null) {
                try {
                    for (Method method : db.getClass().getDeclaredMethods()) {
                        if (method.getName().equals("close") && method.getParameterCount() == 0) {
                            method.setAccessible(true);
                            method.invoke(db);
                            break;
                        }
                    }
                } catch (Throwable ignored) { }
            }
        }
    }

    private static Cursor query(Object db, String sql) throws Exception {
        Method raw = null;
        for (Class<?> type = db.getClass(); type != null && raw == null; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (method.getName().equals("rawQuery") && method.getParameterCount() == 2
                        && method.getParameterTypes()[0] == String.class) {
                    raw = method;
                    break;
                }
            }
        }
        if (raw == null) throw new NoSuchMethodException("rawQuery");
        raw.setAccessible(true);
        Object result = raw.invoke(db, sql, new String[0]);
        return result instanceof Cursor cursor ? cursor : null;
    }

    private static List<Row> steps(Object db, long startMs, long endMs, int offset) throws Exception {
        var intervals = new HealthSamples.StepIntervals();
        String sql = "SELECT " + T_STEPS + "_start__time, " + T_STEPS + "_end__time, " + T_STEPS + "_count "
            + "FROM " + T_STEPS + " WHERE " + T_STEPS + "_start__time >= " + startMs
            + " AND " + T_STEPS + "_start__time <= " + endMs + " ORDER BY " + T_STEPS + "_start__time";
        try (Cursor cursor = query(db, sql)) {
            if (cursor == null) return List.of();
            while (cursor.moveToNext()) {
                long start = cursor.getLong(0) / 1000L;
                long end = cursor.isNull(1) ? start + 60 : cursor.getLong(1) / 1000L;
                int count = cursor.isNull(2) ? 0 : cursor.getInt(2);
                if (count > 0) intervals.add(start, end, offset, count);
            }
        }
        var rows = new ArrayList<Row>();
        for (var point : intervals.points()) {
            if (point.time() > 0 && point.value() > 0) {
                rows.add(new Row(Metric.STEPS, point.time(), point.time(), point.offset(), point.value(), List.of()));
            }
        }
        return rows;
    }

    private static List<Row> samples(Object db, String table, String valueColumn, String binningColumn,
            String valueKey, Metric metric, double min, double max, long startMs, long endMs) throws Exception {
        var rows = new LinkedHashMap<Long, Row>();
        String sql = "SELECT " + table + "_start__time, " + valueColumn + ", " + binningColumn
            + " FROM " + table + " WHERE " + table + "_start__time >= " + startMs
            + " AND " + table + "_start__time <= " + endMs + " ORDER BY " + table + "_start__time";
        try (Cursor cursor = query(db, sql)) {
            if (cursor == null) return List.of();
            int offset = TimeZone.getDefault().getOffset(startMs) / 1000;
            while (cursor.moveToNext()) {
                long start = cursor.getLong(0);
                List<double[]> decoded = decodeBinning(cursor, 2, valueKey, start);
                if (decoded.isEmpty()) {
                    if (!cursor.isNull(1)) {
                        double value = cursor.getDouble(1);
                        if (value >= min && value <= max) put(rows, metric, start / 1000L, offset, value);
                    }
                } else {
                    for (double[] sample : decoded) {
                        if (sample[1] >= min && sample[1] <= max) {
                            put(rows, metric, (long) sample[0] / 1000L, offset, sample[1]);
                        }
                    }
                }
            }
        }
        return new ArrayList<>(rows.values());
    }

    private static void put(Map<Long, Row> rows, Metric metric, long time, int offset, double value) {
        if (time <= 0 || rows.containsKey(time)) return;
        rows.put(time, new Row(metric, time, time, offset, value, List.of()));
    }

    private static List<double[]> decodeBinning(Cursor cursor, int index, String valueKey, long fallbackStartMs) {
        if (cursor.isNull(index)) return List.of();
        try {
            String json;
            int type = cursor.getType(index);
            if (type == Cursor.FIELD_TYPE_BLOB) {
                json = gunzip(cursor.getBlob(index));
            } else if (type == Cursor.FIELD_TYPE_STRING) {
                byte[] bytes = Base64.decode(cursor.getString(index), Base64.DEFAULT);
                json = gunzip(bytes);
            } else {
                return List.of();
            }
            if (json == null || json.isBlank()) return List.of();
            JSONArray array = new JSONArray(json);
            var out = new ArrayList<double[]>(array.length());
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null || !item.has(valueKey)) continue;
                double value = item.optDouble(valueKey, Double.NaN);
                if (Double.isNaN(value) || Double.isInfinite(value)) continue;
                long start = item.optLong("start_time", fallbackStartMs);
                out.add(new double[]{start, value});
            }
            return out;
        } catch (Throwable invalid) {
            return List.of();
        }
    }

    private static String gunzip(byte[] blob) throws Exception {
        if (blob == null || blob.length == 0) return null;
        try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(blob));
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return output.toString(StandardCharsets.UTF_8.name());
        }
    }

    private static List<Row> sleep(Object db, long startMs, long endMs, int defaultOffset) throws Exception {
        record Session(long start, long end, int offset, List<Stage> stages) { }
        var opened = new LinkedHashMap<String, Session>();
        var stageMap = new HashMap<String, List<Stage>>();
        String join = "SELECT s." + T_SLEEP + "_datauuid, s." + T_SLEEP + "_start__time, s." + T_SLEEP
            + "_end__time, s." + T_SLEEP + "_time__offset, g." + T_STAGE + "_start__time, g." + T_STAGE
            + "_end__time, g." + T_STAGE + "_stage FROM " + T_SLEEP + " s LEFT JOIN " + T_STAGE
            + " g ON g." + T_STAGE + "_sleep__id = s." + T_SLEEP + "_datauuid WHERE s." + T_SLEEP
            + "_start__time >= " + startMs + " AND s." + T_SLEEP + "_start__time <= " + endMs
            + " ORDER BY s." + T_SLEEP + "_start__time, g." + T_STAGE + "_start__time";
        try (Cursor cursor = query(db, join)) {
            if (cursor == null) return List.of();
            while (cursor.moveToNext()) {
                String id = cursor.getString(0);
                if (id == null) continue;
                if (!opened.containsKey(id)) {
                    long offsetRaw = cursor.isNull(3) ? 0 : cursor.getLong(3);
                    int offset = offsetRaw == 0 ? defaultOffset : (int) (offsetRaw / 1000L);
                    opened.put(id, new Session(cursor.getLong(1) / 1000L, cursor.getLong(2) / 1000L, offset,
                        new ArrayList<>()));
                }
                if (cursor.isNull(4) || cursor.isNull(5) || cursor.isNull(6)) continue;
                long from = cursor.getLong(4) / 1000L;
                long until = cursor.getLong(5) / 1000L;
                int type = HealthSamples.samsungSleepStage(cursor.getInt(6));
                if (until > from && type >= 0) {
                    stageMap.computeIfAbsent(id, ignored -> new ArrayList<>()).add(new Stage(from, until, type));
                }
            }
        }
        var rows = new ArrayList<Row>();
        for (var entry : opened.entrySet()) {
            Session session = entry.getValue();
            List<Stage> stages = stageMap.getOrDefault(entry.getKey(), List.of());
            if (HealthSamples.sleep(session.start(), session.end(), session.offset(), stages) != null) {
                rows.add(new Row(Metric.SLEEP, session.start(), session.end(), session.offset(), 0, stages));
            }
        }
        return rows;
    }

    record Snapshot(List<Row> rows, boolean partial) { }
}
