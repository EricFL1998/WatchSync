package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Delivers authorized records through the supported Xiaomi app's own data model and writes. */
final class XiaomiHealthData {
    private static final String FITNESS = "com.xiaomi.fit.fitness.";
    private static final String ITEM = FITNESS + "export.data.item.";
    private static final String DB = FITNESS + "persist.db.";
    private static final Class<?>[] NO_ARGS = {};
    private final Context context;
    private final SharedPreferences options;
    private final NativeRecords nativeRecords;
    private final HealthSession.Xiaomi account;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Map<SampleKey, Row> written = new LinkedHashMap<>();
    private Object lastDatabase;
    private String lastOwner;
    private boolean observing;
    private final AtomicBoolean drainQueued = new AtomicBoolean();
    private record SampleKey(Metric metric, long time) { }

    private XiaomiHealthData(Context context, SharedPreferences options, NativeRecords nativeRecords, HealthSession.Xiaomi account) {
        this.context = context;
        this.options = options;
        this.nativeRecords = nativeRecords;
        this.account = account;
    }

    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences options) throws Exception {
        HealthSession.watchXiaomiAccount(module, context, loader);
        var adapter = new XiaomiHealthData(context, options, new NativeRecords(loader), new HealthSession.Xiaomi(loader));
        Class<?> activity = Reflect.type(loader, "com.xiaomi.fitness.main.MainActivity");
        module.hook(Reflect.method(activity, "onResume")).intercept(chain -> {
            Object value = chain.proceed();
            adapter.worker.execute(adapter::entered);
            return value;
        });
        adapter.worker.scheduleWithFixedDelay(() -> adapter.prepare(false), 5, 20, TimeUnit.SECONDS);
    }

    private boolean active() {
        return options.getBoolean(Config.XIAOMI_HEALTH_DATA, false);
    }

    private void entered() {
        prepare(true);
    }

    private void prepare(boolean opened) {
        if (active()) {
            try {
                if (!observing) {
                    context.getContentResolver().registerContentObserver(SyncProvider.HEALTH_TARGET_EVENT, false,
                        ClockBridge.observe(() -> scheduleDrain(0)));
                    observing = true;
                }
                if (opened) SyncProvider.call(context, "health_target_open", null, null);
            } catch (RuntimeException unavailable) {
                // URI grants can be restored after Xiaomi Health starts.
            }
        }
        scheduleDrain(0);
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
                if (source == null || !source.containsKey("generation")) return;
                var chunks = source.getParcelableArrayList("page", Bundle.class);
                if (chunks == null || chunks.isEmpty()) return;
                var receipt = new Bundle(session);
                receipt.putLong("generation", source.getLong("generation"));
                receipt.putInt("cursor", source.getInt("cursor"));
                receipt.putInt("attempt", source.getInt("attempt", -1));
                var valid = SyncProvider.call(context, "health_validate", null, receipt);
                if (!active() || valid == null || !valid.getBoolean("valid")) return;
                int changed = 0;
                try {
                    var batch = new EnumMap<Metric, List<Row>>(Metric.class);
                    for (Bundle packet : chunks) {
                        Row row = HealthExchange.decode(packet);
                        if (!row.equals(written.get(key(row)))) batch.computeIfAbsent(row.metric(), ignored -> new ArrayList<>()).add(row);
                    }
                    for (var entry : batch.entrySet()) {
                        if (!canWrite(owner, database, receipt)) return;
                        if (entry.getKey() == Metric.EXERCISE) {
                            for (Row row : entry.getValue()) {
                                if (!canWrite(owner, database, receipt)) return;
                                nativeRecords.writeExercise(row);
                                written.put(key(row), row);
                                changed++;
                            }
                        } else {
                            nativeRecords.write(entry.getKey(), entry.getValue());
                            for (Row row : entry.getValue()) written.put(key(row), row);
                            changed += entry.getValue().size();
                        }
                    }
                    if (written.size() > 32_000) written.keySet().removeIf(key -> key.time() < System.currentTimeMillis() / 1000 - 7 * 86_400L);
                    if (written.size() > 40_000) written.clear();
                    receipt.putBoolean("success", true);
                } catch (Exception | LinkageError e) {
                    DiagnosticLog.healthError("xiaomi_write", e);
                    Log.w("WatchSync", "Xiaomi health write pending (" + e.getClass().getSimpleName() + ")");
                }
                receipt.putInt("written", changed);
                SyncProvider.call(context, "health_ack", null, receipt);
                if (!receipt.getBoolean("success")) {
                    scheduleDrain(10_000);
                    return;
                }
            }
            if (active()) scheduleDrain(100);
        } catch (Exception | LinkageError e) {
            // The provider grant may not have been restored yet. The next poll retries it.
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
        private final Constructor<?> model, steps, heart, oxygen, calories, sleepStage, sleepBuilder, exercise;
        private final Class<?> daoUtils, updaterType, databaseType;
        private final Method storeDaily, storeExercise;

        NativeRecords(ClassLoader loader) throws Exception {
            this.loader = loader;
            daoUtils = type(DB + "utils.DailyRecordDaoUtils");
            databaseType = type(DB + "FitnessDatabase");
            updaterType = type(FITNESS + "remote.FitnessDBDataUpdater");
            var sportReport = type("com.xiaomi.fit.data.common.data.sport.SportBasicReport");
            model = type(FITNESS + "DailyRecordItemModel").getConstructor(long.class, int.class, type(ITEM + "DailyRecordItem"));
            steps = type(ITEM + "StepItem").getConstructor(long.class, int.class, int.class, float.class);
            heart = type(ITEM + "HrItem").getConstructor(long.class, int.class);
            oxygen = type(ITEM + "Spo2Item").getConstructor(long.class, int.class);
            calories = type(ITEM + "CaloriesItem").getConstructor(long.class, float.class);
            sleepStage = type("com.xiaomi.fit.data.common.data.daily.SleepStateItem").getConstructor(long.class, long.class, int.class);
            sleepBuilder = type(ITEM + "SleepSegmentReport$Builder").getConstructor();
            exercise = sportReport.getConstructor(type("com.xiaomi.fit.data.common.data.mi.FitnessDataId"));
            storeDaily = Reflect.method(daoUtils, "recordDailyRecordToDB", String.class, String.class, List.class, boolean.class);
            storeExercise = Reflect.method(updaterType, "recordSportReport", String.class, sportReport);
        }

        private Class<?> type(String name) throws ClassNotFoundException { return Reflect.type(loader, name); }

        Object database() throws Exception {
            Object companion = Reflect.field(databaseType, "Companion").get(null);
            return Reflect.invoke(companion, "getInstance", NO_ARGS);
        }

        void write(Metric metric, List<Row> rows) throws Exception {
            String key = switch (metric) {
                case STEPS -> "steps";
                case HEART_RATE -> "heart_rate";
                case SLEEP -> "sleep";
                case OXYGEN -> "spo2";
                case CALORIES -> "calories";
                case EXERCISE -> throw new IllegalArgumentException("Exercise needs its own model");
            };
            var records = new ArrayList<>();
            for (Row row : rows) {
                if (row.time() <= 0 || !HealthSamples.validOffset(row.offset())) throw new IllegalArgumentException("Invalid health sample");
                Object item = switch (metric) {
                    case STEPS -> steps.newInstance(row.time(), (int) row.value(), 0, 0f);
                    case HEART_RATE -> heart.newInstance(row.time(), (int) row.value());
                    case SLEEP -> sleep(row);
                    case OXYGEN -> oxygen.newInstance(row.time(), (int) Math.round(row.value()));
                    case CALORIES -> calories.newInstance(row.time(), (float) row.value());
                    case EXERCISE -> throw new IllegalArgumentException("Unexpected daily exercise");
                };
                Object record = model.newInstance(metric == Metric.SLEEP ? row.end() : row.time(), row.offset(), item);
                if (metric == Metric.SLEEP) set(record, "setCompleteSleep", Boolean.class, Boolean.TRUE);
                records.add(record);
            }
            Object dao = Reflect.field(daoUtils, "INSTANCE").get(null);
            if (!Boolean.TRUE.equals(storeDaily.invoke(dao, key, HealthSamples.XIAOMI_SOURCE, records, true))) {
                throw new IllegalStateException("Xiaomi daily record write rejected");
            }
        }

        private Object sleep(Row row) throws Exception {
            var data = HealthSamples.sleep(row.time(), row.end(), row.offset(), row.stages());
            if (data == null) throw new IllegalArgumentException("Invalid sleep ranges");
            Object builder = sleepBuilder.newInstance();
            set(builder, "setBedTime", long.class, row.time());
            set(builder, "setWakeupTime", long.class, row.end());
            set(builder, "setSleepDuration", int.class, data.asleep());
            set(builder, "setLightDuration", int.class, data.light());
            set(builder, "setDeepDuration", int.class, data.deep());
            set(builder, "setRemDuration", Integer.class, data.rem());
            set(builder, "setWakeDuration", Integer.class, data.awake());
            set(builder, "setWakeCount", Integer.class, data.wakeCount());
            set(builder, "setTzIn15Min", Integer.class, Math.round(row.offset() / 900f));
            var stages = new ArrayList<Object>();
            for (var stage : data.stages()) stages.add(sleepStage.newInstance(stage.start(), stage.end(), stage.type()));
            if (!stages.isEmpty()) set(builder, "setSleepStates", List.class, stages);
            return Reflect.invoke(builder, "build", NO_ARGS);
        }

        private void writeExercise(Row row) throws Exception {
            Object companion = Reflect.field(updaterType, "Companion").get(null);
            Object updater = Reflect.invoke(companion, "getInstance", NO_ARGS);
            Object report = exercise.newInstance((Object) null);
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

        private static void set(Object owner, String method, Class<?> parameter, Object value) throws ReflectiveOperationException {
            Reflect.invoke(owner, method, new Class<?>[]{parameter}, value);
        }
    }
}
