package io.github.watchsync;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import io.github.watchsync.HealthSamples.Stage;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Delivers authorized records in Xiaomi Health's :device process through its native recorder. */
final class XiaomiHealthData {
    private static final String FITNESS = "com.xiaomi.fit.fitness.";
    private static final String ITEM = FITNESS + "export.data.item.";
    private static final String RECORDER = FITNESS + "impl.FitnessDataRecorderImpl";
    private static final Class<?>[] NO_ARGS = {};
    private static final String SUMMARY_BROADCAST = "recent_data_changed_broadcast";
    private final Context context;
    private final SharedPreferences options;
    private final ClassLoader loader;
    private final NativeRecords nativeRecords;
    private final HealthSession.Xiaomi account;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Map<SampleKey, Row> written = new LinkedHashMap<>();
    private Object lastDatabase;
    private String lastOwner;
    private boolean observing;
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private record SampleKey(Metric metric, long time) { }

    private XiaomiHealthData(Context context, SharedPreferences options, ClassLoader loader,
            NativeRecords nativeRecords, HealthSession.Xiaomi account) {
        this.context = context;
        this.options = options;
        this.loader = loader;
        this.nativeRecords = nativeRecords;
        this.account = account;
    }

    /** Main process: tell the health exchange to scan when Xiaomi Health is opened. */
    static void installTrigger(WatchModule module, Context context, ClassLoader loader) throws Exception {
        Class<?> activity = Reflect.type(loader, "com.xiaomi.fitness.main.MainActivity");
        module.hook(Reflect.method(activity, "onResume")).intercept(chain -> {
            Object value = chain.proceed();
            WatchModule.safely("notify Xiaomi health open", () ->
                SyncProvider.call(context, "health_target_open", null, null));
            return value;
        });
    }

    /** Device process: actual owner of FitnessDatabase and the native data recorder. */
    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences options) throws Exception {
        HealthSession.watchXiaomiAccount(module, context, loader);
        var adapter = new XiaomiHealthData(context, options, loader, new NativeRecords(loader),
            new HealthSession.Xiaomi(loader));
        adapter.worker.execute(adapter::prepare);
        adapter.worker.scheduleWithFixedDelay(adapter::refresh, 2, 5, TimeUnit.SECONDS);
    }

    private boolean active() {
        return options.getBoolean(Config.XIAOMI_HEALTH_DATA, false);
    }

    private void prepare() {
        if (active() && !observing) {
            try {
                context.getContentResolver().registerContentObserver(SyncProvider.HEALTH_TARGET_EVENT, false,
                    ClockBridge.observe(() -> scheduleDrain(0)));
                observing = true;
            } catch (RuntimeException unavailable) {
                // URI grants can be restored after Xiaomi Health starts.
            }
        }
    }

    private void scheduleDrain(long delayMillis) {
        if (!drainQueued.compareAndSet(false, true)) return;
        worker.schedule(() -> {
            drainQueued.set(false);
            refresh();
        }, delayMillis, TimeUnit.MILLISECONDS);
    }

    private void refresh() {
        if (!active()) {
            scopeWriteCache(null, null);
            return;
        }
        prepare();
        boolean changedAny = false;
        try {
            String owner = account.current();
            Object database = owner == null ? null : nativeRecords.database();
            if (!Objects.equals(owner, account.current())) {
                scopeWriteCache(null, null);
                SyncProvider.call(context, "health_target_session", null, HealthSession.identify(null));
                return;
            }
            scopeWriteCache(database == null ? null : owner, database);
            Bundle session = HealthSession.identify(database == null ? null : owner);
            SyncProvider.call(context, "health_target_session", null, session);
            if (database == null) return;
            for (int i = 0; i < 32 && active(); i++) {
                Bundle source = SyncProvider.call(context, "health_pending", null, session);
                if (source == null || !source.containsKey("generation")) break;
                var chunks = source.getParcelableArrayList("page", Bundle.class);
                if (chunks == null || chunks.isEmpty()) break;
                var receipt = new Bundle(session);
                receipt.putLong("generation", source.getLong("generation"));
                receipt.putInt("cursor", source.getInt("cursor"));
                receipt.putInt("attempt", source.getInt("attempt", -1));
                var valid = SyncProvider.call(context, "health_validate", null, receipt);
                if (!active() || valid == null || !valid.getBoolean("valid")) return;
                int changed = 0;
                boolean success = true;
                try {
                    var batch = new EnumMap<Metric, List<Row>>(Metric.class);
                    for (Bundle packet : chunks) {
                        Row row = HealthExchange.decode(packet);
                        if (!row.equals(written.get(key(row)))) {
                            batch.computeIfAbsent(row.metric(), ignored -> new ArrayList<>()).add(row);
                        }
                    }
                    for (var entry : batch.entrySet()) {
                        if (!canWrite(owner, database, receipt)) return;
                        try {
                            nativeRecords.withLockRetry(() -> {
                                nativeRecords.write(entry.getKey(), entry.getValue());
                                return null;
                            });
                            for (Row row : entry.getValue()) written.put(key(row), row);
                            changed += entry.getValue().size();
                        } catch (Exception | LinkageError e) {
                            success = false;
                            DiagnosticLog.healthError("xiaomi_write", e);
                            Log.w("WatchSync", "Xiaomi health write failed for " + entry.getKey(), e);
                        }
                    }
                    if (written.size() > 32_000) {
                        written.keySet().removeIf(key -> key.time() < System.currentTimeMillis() / 1000 - 7 * 86_400L);
                    }
                    if (written.size() > 40_000) written.clear();
                } catch (Exception | LinkageError e) {
                    success = false;
                    DiagnosticLog.healthError("xiaomi_write", e);
                    Log.w("WatchSync", "Xiaomi health write pending (" + e.getClass().getSimpleName() + ")");
                }
                receipt.putBoolean("success", success);
                receipt.putInt("written", changed);
                SyncProvider.call(context, "health_ack", null, receipt);
                if (changed > 0) {
                    changedAny = true;
                    SummaryPoke.poke(context, loader);
                }
                if (!success) {
                    scheduleDrain(10_000);
                    return;
                }
            }
            if (changedAny) SummaryPoke.scheduleSafetyPulse(context, loader);
        } catch (Exception | LinkageError e) {
            // The provider grant may not be restored yet. The next poll retries it.
        }
    }

    private void scopeWriteCache(String owner, Object database) {
        if (lastDatabase == database && Objects.equals(lastOwner, owner)) return;
        written.clear();
        lastDatabase = database;
        lastOwner = owner;
    }

    private boolean canWrite(String owner, Object database, Bundle receipt) throws Exception {
        var valid = SyncProvider.call(context, "health_validate", null, receipt);
        String current = account.current();
        if (!owner.equals(current) || nativeRecords.database() != database) {
            SyncProvider.call(context, "health_target_session", null, HealthSession.identify(null));
            return false;
        }
        return active() && valid != null && valid.getBoolean("valid");
    }

    private static SampleKey key(Row row) {
        return new SampleKey(row.metric(), row.metric() == Metric.SLEEP ? row.end() : row.time());
    }

    private static final class NativeRecords {
        private final ClassLoader loader;
        private final Object recorder;
        private final Class<?> stepItem, hrItem, spo2Item, caloriesItem, sleepStateItem, sleepReport;
        private final Constructor<?> stepCtor, hrCtor, spo2Ctor, caloriesCtor, sleepStateCtor, sleepBuilderCtor;
        private final Method recordStep, recordHr, recordSpo2, recordSleep, recordCalorie;
        private final Method storeExercise;
        private final Constructor<?> exerciseCtor;
        private final Class<?> updaterType;

        NativeRecords(ClassLoader loader) throws Exception {
            this.loader = loader;
            recorder = recorderInstance(loader);
            Class<?> step = resolve(ITEM + "StepItem");
            Class<?> hr = resolve(ITEM + "HrItem");
            Class<?> spo2 = resolve(ITEM + "Spo2Item");
            Class<?> calories = resolve(ITEM + "CaloriesItem");
            stepItem = step;
            hrItem = hr;
            spo2Item = spo2;
            caloriesItem = calories;
            sleepReport = resolve(ITEM + "SleepSegmentReport");
            Class<?> builder = resolve(ITEM + "SleepSegmentReport$Builder");
            sleepStateItem = resolve("com.xiaomi.fit.data.common.data.daily.SleepStateItem");
            stepCtor = step.getConstructor(long.class, int.class, int.class, float.class);
            hrCtor = hr.getConstructor(long.class, int.class);
            spo2Ctor = spo2.getConstructor(long.class, int.class);
            caloriesCtor = calories.getConstructor(long.class, float.class);
            sleepBuilderCtor = builder.getConstructor();
            sleepStateCtor = sleepStateItem.getConstructor(long.class, long.class, int.class);
            recordStep = recorderMethod(recorder, "recordStep", step);
            recordHr = recorderMethod(recorder, "recordDailyHr", hr);
            recordSpo2 = recorderMethod(recorder, "recordDailySpo2", spo2);
            recordSleep = recorderMethod(recorder, "recordSleepSegment", sleepReport);
            recordCalorie = recorderMethod(recorder, "recordCalorie", calories);
            updaterType = resolve(FITNESS + "remote.FitnessDBDataUpdater");
            Class<?> sportReport = resolve("com.xiaomi.fit.data.common.data.sport.SportBasicReport");
            exerciseCtor = sportReport.getConstructor(resolve("com.xiaomi.fit.data.common.data.mi.FitnessDataId"));
            storeExercise = Reflect.method(updaterType, "recordSportReport", String.class, sportReport);
        }

        private Class<?> resolve(String name) throws ClassNotFoundException {
            return Reflect.type(loader, name);
        }

        private static Object recorderInstance(ClassLoader loader) throws Exception {
            Class<?> cls = Reflect.type(loader, RECORDER);
            Object holder = null;
            for (String fieldName : new String[]{"Companion", "INSTANCE"}) {
                try {
                    Field field = Reflect.field(cls, fieldName);
                    holder = field.get(null);
                    if (holder != null) break;
                } catch (NoSuchFieldException ignored) { }
            }
            if (holder == null) throw new IllegalStateException("FitnessDataRecorderImpl companion missing");
            if (cls.isInstance(holder)) return holder;
            Method getInstance = null;
            for (Method method : holder.getClass().getDeclaredMethods()) {
                if (method.getName().equals("getInstance") && method.getParameterCount() == 0) {
                    getInstance = method;
                    break;
                }
            }
            if (getInstance == null) throw new NoSuchMethodException("FitnessDataRecorderImpl.getInstance");
            getInstance.setAccessible(true);
            Object instance = getInstance.invoke(holder);
            if (instance == null) throw new IllegalStateException("FitnessDataRecorderImpl instance null");
            return instance;
        }

        private static Method recorderMethod(Object recorder, String name, Class<?> itemClass) throws Exception {
            Class<?> array = Array.newInstance(itemClass, 0).getClass();
            Method method = recorder.getClass().getMethod(name, String.class, int.class, array);
            method.setAccessible(true);
            return method;
        }

        Object database() throws Exception {
            Class<?> databaseType = resolve(FITNESS + "persist.db.FitnessDatabase");
            Object companion = Reflect.field(databaseType, "Companion").get(null);
            return Reflect.invoke(companion, "getInstance", NO_ARGS);
        }

        <T> T withLockRetry(Callable<T> action) throws Exception {
            for (int attempt = 1; ; attempt++) {
                try {
                    return action.call();
                } catch (Throwable failure) {
                    if (!isDatabaseLocked(failure) || attempt >= 3) {
                        if (failure instanceof Exception e) throw e;
                        throw new IllegalStateException(failure);
                    }
                    try { Thread.sleep(200L << (attempt - 1)); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(failure);
                    }
                }
            }
        }

        interface Callable<T> { T call() throws Exception; }

        private static boolean isDatabaseLocked(Throwable failure) {
            Throwable current = failure;
            for (int depth = 0; current != null && depth < 8; depth++) {
                if (current.getClass().getSimpleName().contains("DatabaseLocked")) return true;
                if (current.getCause() == current) break;
                current = current.getCause();
            }
            return false;
        }

        void write(Metric metric, List<Row> rows) throws Exception {
            if (rows.isEmpty()) return;
            int tz = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000;
            switch (metric) {
                case STEPS -> {
                    Object array = Array.newInstance(stepItem, rows.size());
                    for (int i = 0; i < rows.size(); i++) {
                        Row row = rows.get(i);
                        check(row);
                        Array.set(array, i, stepCtor.newInstance(row.time(),
                            Math.max(0, Math.min(1_000_000, (int) Math.round(row.value()))), 0, 0f));
                    }
                    require(recordStep.invoke(recorder, HealthSamples.XIAOMI_SOURCE, tz, array), "recordStep");
                }
                case HEART_RATE -> {
                    Object array = Array.newInstance(hrItem, rows.size());
                    for (int i = 0; i < rows.size(); i++) {
                        Row row = rows.get(i);
                        check(row);
                        Array.set(array, i, hrCtor.newInstance(row.time(), (int) Math.round(row.value())));
                    }
                    require(recordHr.invoke(recorder, HealthSamples.XIAOMI_SOURCE, tz, array), "recordDailyHr");
                }
                case OXYGEN -> {
                    Object array = Array.newInstance(spo2Item, rows.size());
                    for (int i = 0; i < rows.size(); i++) {
                        Row row = rows.get(i);
                        check(row);
                        Array.set(array, i, spo2Ctor.newInstance(row.time(), (int) Math.round(row.value())));
                    }
                    require(recordSpo2.invoke(recorder, HealthSamples.XIAOMI_SOURCE, tz, array), "recordDailySpo2");
                }
                case SLEEP -> {
                    Object array = Array.newInstance(sleepReport, rows.size());
                    for (int i = 0; i < rows.size(); i++) {
                        Row row = rows.get(i);
                        check(row);
                        Array.set(array, i, sleep(row));
                    }
                    require(recordSleep.invoke(recorder, HealthSamples.XIAOMI_SOURCE, tz, array), "recordSleepSegment");
                }
                case CALORIES -> {
                    Object array = Array.newInstance(caloriesItem, rows.size());
                    for (int i = 0; i < rows.size(); i++) {
                        Row row = rows.get(i);
                        check(row);
                        Array.set(array, i, caloriesCtor.newInstance(row.time(), (float) row.value()));
                    }
                    require(recordCalorie.invoke(recorder, HealthSamples.XIAOMI_SOURCE, tz, array), "recordCalorie");
                }
                case EXERCISE -> {
                    for (Row row : rows) {
                        check(row);
                        writeExercise(row);
                    }
                }
            }
        }

        private static void check(Row row) {
            if (row.time() <= 0 || !HealthSamples.validOffset(row.offset())) {
                throw new IllegalArgumentException("Invalid health sample");
            }
        }

        private static void require(Object result, String name) {
            if (!Boolean.TRUE.equals(result)) throw new IllegalStateException(name + " returned false");
        }

        private Object sleep(Row row) throws Exception {
            var data = HealthSamples.sleep(row.time(), row.end(), row.offset(), row.stages());
            if (data == null) throw new IllegalArgumentException("Invalid sleep ranges");
            Object builder = sleepBuilderCtor.newInstance();
            call(builder, new String[]{"setTzIn15Min"}, Math.round(row.offset() / 900f));
            call(builder, new String[]{"bedTime", "setBedTime"}, row.time());
            call(builder, new String[]{"wakeupTime", "setWakeupTime"}, row.end());
            call(builder, new String[]{"deviceBedTime", "setDeviceBedTime"}, Long.valueOf(row.time()));
            call(builder, new String[]{"deviceWakeupTime", "setDeviceWakeupTime"}, Long.valueOf(row.end()));
            call(builder, new String[]{"sleepDuration", "setSleepDuration"}, minutes(data.asleep() + data.awake()));
            call(builder, new String[]{"deepSleepDuration", "setDeepDuration"}, minutes(data.deep()));
            call(builder, new String[]{"lightSleepDuration", "setLightDuration"}, minutes(data.light()));
            call(builder, new String[]{"remDuration", "setRemDuration"}, minutes(data.rem()));
            call(builder, new String[]{"wakeDuration", "setWakeDuration"}, minutes(data.awake()));
            call(builder, new String[]{"wakeCount", "setWakeCount"}, data.wakeCount());
            var stages = new ArrayList<Object>();
            for (Stage stage : data.stages()) {
                stages.add(sleepStateCtor.newInstance(stage.start(), stage.end(), stage.type()));
            }
            if (!stages.isEmpty()) call(builder, new String[]{"setSleepState", "setSleepStates"}, stages);
            Method build = null;
            for (Method method : builder.getClass().getMethods()) {
                if (method.getName().equals("build") && method.getParameterCount() == 0) {
                    build = method;
                    break;
                }
            }
            if (build == null) throw new NoSuchMethodException("SleepSegmentReport.Builder.build");
            build.setAccessible(true);
            Object report = build.invoke(builder);
            if (report == null) throw new IllegalStateException("Sleep report build returned null");
            return report;
        }

        private static int minutes(int seconds) {
            return Math.max(0, (int) Math.round(seconds / 60.0));
        }

        private static void call(Object target, String[] names, Object value) throws Exception {
            Method fallback = null;
            for (Method method : target.getClass().getMethods()) {
                if (method.getParameterCount() != 1) continue;
                boolean nameMatch = false;
                for (String name : names) if (method.getName().equals(name)) { nameMatch = true; break; }
                if (!nameMatch) continue;
                Class<?> parameter = method.getParameterTypes()[0];
                if (matches(parameter, value)) {
                    method.setAccessible(true);
                    method.invoke(target, value);
                    return;
                }
                if (fallback == null) fallback = method;
            }
            if (fallback != null) {
                Object converted = convert(fallback.getParameterTypes()[0], value);
                if (converted != null) {
                    fallback.setAccessible(true);
                    fallback.invoke(target, converted);
                    return;
                }
            }
        }

        private static boolean matches(Class<?> parameter, Object value) {
            if (value == null) return !parameter.isPrimitive();
            if (parameter.isInstance(value)) return true;
            if (!parameter.isPrimitive()) return boxed(parameter).isInstance(value);
            return boxed(parameter) == value.getClass() || (parameter == int.class && value instanceof Number)
                || (parameter == long.class && value instanceof Number)
                || (parameter == float.class && value instanceof Number)
                || (parameter == double.class && value instanceof Number);
        }

        private static Object convert(Class<?> parameter, Object value) {
            if (!(value instanceof Number number)) return null;
            if (parameter == int.class || parameter == Integer.class) return number.intValue();
            if (parameter == long.class || parameter == Long.class) return number.longValue();
            if (parameter == float.class || parameter == Float.class) return number.floatValue();
            if (parameter == double.class || parameter == Double.class) return number.doubleValue();
            return null;
        }

        private static Class<?> boxed(Class<?> type) {
            if (type == int.class) return Integer.class;
            if (type == long.class) return Long.class;
            if (type == float.class) return Float.class;
            if (type == double.class) return Double.class;
            if (type == boolean.class) return Boolean.class;
            return type;
        }

        private void writeExercise(Row row) throws Exception {
            Object companion = staticSingleton(updaterType);
            Object updater = Reflect.invoke(companion, "getInstance", NO_ARGS);
            Object report = exerciseCtor.newInstance((Object) null);
            set(report, "setStartTime", long.class, row.time());
            set(report, "setEndTime", long.class, row.end());
            set(report, "setDuration", int.class, Math.toIntExact(row.end() - row.time()));
            set(report, "setSportType", int.class, (int) row.value());
            set(report, "setTzIn15Min", int.class, Math.round(row.offset() / 900f));
            set(report, "setDataSourceName", String.class, "Galaxy Watch");
            if (!Boolean.TRUE.equals(storeExercise.invoke(updater, HealthSamples.XIAOMI_SOURCE, report))) {
                throw new IllegalStateException("Xiaomi exercise write rejected");
            }
        }

        private static Object staticSingleton(Class<?> type) throws Exception {
            Object holder = null;
            for (String fieldName : new String[]{"Companion", "INSTANCE"}) {
                try {
                    holder = Reflect.field(type, fieldName).get(null);
                    if (holder != null) break;
                } catch (NoSuchFieldException ignored) { }
            }
            if (holder == null) throw new IllegalStateException(type.getName() + " singleton missing");
            return holder;
        }

        private static void set(Object owner, String method, Class<?> parameter, Object value) throws ReflectiveOperationException {
            Reflect.invoke(owner, method, new Class<?>[]{parameter}, value);
        }
    }

    /** Triggers Mi Health's own aggregation/cloud sync after native writes, as WearBridge does. */
    private static final class SummaryPoke {
        private static final ScheduledExecutorService POKER = Executors.newSingleThreadScheduledExecutor();
        private static final AtomicBoolean PULSE = new AtomicBoolean();

        static void poke(Context context, ClassLoader loader) {
            trigger(context, loader);
            scheduleSafetyPulse(context, loader);
        }

        static void scheduleSafetyPulse(Context context, ClassLoader loader) {
            if (!PULSE.compareAndSet(false, true)) return;
            POKER.schedule(() -> {
                PULSE.set(false);
                trigger(context, loader);
            }, 3, TimeUnit.SECONDS);
        }

        static void trigger(Context context, ClassLoader loader) {
            WatchModule.safely("Xiaomi summary sync", () -> {
                Class<?> manager = Reflect.type(loader, "com.xiaomi.fitness.aggregation.summary.SummarySyncManager");
                Object instance = instance(manager);
                if (instance != null) {
                    Reflect.invoke(instance, "doSummarySync", new Class<?>[]{String.class, String.class},
                        SUMMARY_BROADCAST, "watch_import");
                }
            });
            WatchModule.safely("Xiaomi HealthKit aggregation", () -> {
                Class<?> controller = Reflect.type(loader,
                    "com.xiaomi.fit.fitness.persist.db.utils.HealthKitDataController");
                Object instance = null;
                for (String field : new String[]{"INSTANCE", "Companion"}) {
                    try {
                        instance = Reflect.field(controller, field).get(null);
                        if (instance != null) break;
                    } catch (NoSuchFieldException ignored) { }
                }
                if (instance != null && !controller.isInstance(instance)) {
                    Object maybe = Reflect.invoke(instance, "getInstance", NO_ARGS);
                    if (controller.isInstance(maybe)) instance = maybe;
                }
                if (instance != null) {
                    Reflect.invoke(instance, "triggerAggregation", new Class<?>[]{String.class, String.class},
                        SUMMARY_BROADCAST, "watch_import");
                }
            });
            WatchModule.safely("Xiaomi data changed broadcast", () ->
                context.sendBroadcast(new Intent(SUMMARY_BROADCAST)
                    .setPackage(Config.XIAOMI_HEALTH)
                    .putExtra("reason_data_changed", "watch_import")));
        }

        private static Object instance(Class<?> type) throws Exception {
            for (String fieldName : new String[]{"instance", "INSTANCE"}) {
                try {
                    Object value = Reflect.field(type, fieldName).get(null);
                    if (value != null) {
                        if (type.isInstance(value)) return value;
                        try {
                            Object maybe = Reflect.invoke(value, "getInstance", NO_ARGS);
                            if (type.isInstance(maybe)) return maybe;
                        } catch (ReflectiveOperationException ignored) { }
                    }
                } catch (NoSuchFieldException ignored) { }
            }
            try {
                Object companion = Reflect.field(type, "Companion").get(null);
                Object maybe = Reflect.invoke(companion, "getInstance", NO_ARGS);
                if (type.isInstance(maybe)) return maybe;
            } catch (ReflectiveOperationException ignored) { }
            return null;
        }
    }
}
