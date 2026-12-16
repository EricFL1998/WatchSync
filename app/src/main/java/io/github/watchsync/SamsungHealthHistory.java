package io.github.watchsync;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.SystemClock;
import android.content.SharedPreferences;
import android.util.Log;
import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import io.github.watchsync.HealthSamples.Stage;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Reads through the signed Samsung Health app's existing in-process read client. */
final class SamsungHealthHistory implements Application.ActivityLifecycleCallbacks {
    private static final String HOME = "com.samsung.android.app.shealth.home.HomeMainActivity";
    private static final String API = "com.samsung.android.sdk.healthdata.";
    private static final String DATA = "com.samsung.health.";
    private static final Class<?>[] NO_ARGS = {};
    private static final int MAX_ROWS = 25_000;
    private static final int DEVICE_PAGE = 200;
    private static final int MEASURE_PAGE = 750;
    private static final int MAX_READ_PAGES = 28;
    private final Application app;
    private final SharedPreferences options;
    private final NativeReads reads;
    private final ClassLoader loader;
    private final boolean live;
    private final AtomicBoolean queued = new AtomicBoolean();
    private boolean observing;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile Activity active;
    private ScheduledFuture<?> poll;

    private SamsungHealthHistory(Application app, SharedPreferences options, NativeReads reads, ClassLoader loader,
            boolean live) {
        this.app = app;
        this.options = options;
        this.reads = reads;
        this.loader = loader;
        this.live = live;
    }

    static void install(Application app, ClassLoader loader, SharedPreferences options) throws Exception {
        Reflect.type(loader, HOME);
        app.registerActivityLifecycleCallbacks(new SamsungHealthHistory(app, options, new NativeReads(loader), loader, false));
    }

    static void installLive(WatchModule module, Application app, ClassLoader loader, SharedPreferences options) throws Exception {
        HealthSession.watchSamsungAccount(module, app, loader);
        Class<?> handler = Reflect.type(loader, "com.samsung.android.app.shealth.wearable.data.aggregator.WearableDataBaseSetter");
        Class<?> device = Reflect.type(loader, "com.samsung.android.app.shealth.wearable.device.WearableDevice");
        Class<?> sync = Reflect.type(loader, "com.samsung.android.app.shealth.wearable.base.WearableInternalConstants$SyncType");
        var adapter = new SamsungHealthHistory(app, options, new NativeReads(loader), loader, true);
        module.hook(Reflect.method(handler, "setDataCountInfo", String.class, device, sync, int.class, List.class)).intercept(chain -> {
            Object result = chain.proceed();
            if (adapter.active() && (Integer) chain.getArg(3) > 0 && isMetric((String) chain.getArg(0))) {
                WatchModule.safely("observe native watch health data", () -> {
                    Object peer = chain.getArg(1);
                    Object connectivity = peer == null ? null : Reflect.invoke(peer, "getConnectivityType", NO_ARGS);
                    if (connectivity instanceof Enum<?> method && "WITH_GOOGLE_WEARABLE_API".equals(method.name())) {
                        adapter.onNativeWrite();
                    }
                });
            }
            return result;
        });
        SamsungHealthDb.setListener(adapter::onNativeWrite);
        installChangeHooks(module, loader, adapter);
        adapter.worker.execute(() -> {
            adapter.observeRequests();
            adapter.refresh(2);
        });
        adapter.worker.scheduleWithFixedDelay(() -> adapter.refresh(0), 15, 20, TimeUnit.SECONDS);
    }

    private static void installChangeHooks(WatchModule module, ClassLoader loader, SamsungHealthHistory adapter) {
        WatchModule.safely("Samsung Health database change hooks", () -> {
            Class<?> manager = Reflect.type(loader,
                "com.samsung.android.service.health.data.GenericDatabaseManager");
            for (Method method : manager.getDeclaredMethods()) {
                if (method.getName().equals("notifyDataInserted") && method.getParameterCount() == 2
                        || method.getName().equals("notifyDataChanged") && method.getParameterCount() == 2) {
                    method.setAccessible(true);
                    module.hook(method).intercept(chain -> {
                        Object result = chain.proceed();
                        adapter.onNativeWrite();
                        return result;
                    });
                }
            }
        });
        WatchModule.safely("Samsung Health broadcast change hooks", () -> {
            Class<?> manager = Reflect.type(loader,
                "com.samsung.android.service.health.data.DataChangeBroadcastManager");
            for (Method method : manager.getDeclaredMethods()) {
                String name = method.getName();
                if (name.equals("broadcastInsertEvent") && method.getParameterCount() == 2
                        || name.equals("broadcastUpdateEvent") && method.getParameterCount() == 1) {
                    method.setAccessible(true);
                    module.hook(method).intercept(chain -> {
                        Object result = chain.proceed();
                        adapter.onNativeWrite();
                        return result;
                    });
                }
            }
        });
    }

    private static boolean isMetric(String type) {
        return type != null && switch (type) {
            case "com.samsung.shealth.tracker.pedometer_step_count", "com.samsung.health.step_count",
                 "com.samsung.shealth.tracker.heart_rate", "com.samsung.health.heart_rate",
                 "com.samsung.shealth.tracker.oxygen_saturation", "com.samsung.health.oxygen_saturation",
                 "com.samsung.shealth.sleep", "com.samsung.health.sleep", "com.samsung.health.sleep_stage",
                 "com.samsung.shealth.exercise", "com.samsung.health.exercise" -> true;
            default -> false;
        };
    }

    private void onNativeWrite() {
        if (!queued.compareAndSet(false, true)) return;
        worker.schedule(() -> {
            queued.set(false);
            observeRequests();
            try {
                SyncProvider.call(app, "health_source_changed", null, null);
            } catch (RuntimeException unavailable) {
                return;
            }
            refresh(2);
        }, 2, TimeUnit.SECONDS);
    }

    private void observeRequests() {
        if (observing) return;
        try {
            app.getContentResolver().registerContentObserver(SyncProvider.HEALTH_SOURCE_EVENT, false,
                ClockBridge.observe(() -> worker.execute(() -> refresh(2))));
            observing = true;
        } catch (RuntimeException unavailable) {
            // The regular watch callback retries observer registration after a reboot.
        }
    }

    @Override public void onActivityResumed(Activity activity) {
        if (!HOME.equals(activity.getClass().getName())) return;
        active = activity;
        worker.execute(() -> {
            if (!active()) return;
            try { SyncProvider.call(app, "health_source_open", null, null); }
            catch (RuntimeException unavailable) { }
        });
        if (poll == null) poll = worker.scheduleWithFixedDelay(() -> refresh(0), 1, 4, TimeUnit.SECONDS);
    }

    @Override public void onActivityPaused(Activity activity) {
        if (active != activity) return;
        active = null;
        if (poll != null) poll.cancel(false);
        poll = null;
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) { }
    @Override public void onActivityStarted(Activity activity) { }
    @Override public void onActivityStopped(Activity activity) { }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
    @Override public void onActivityDestroyed(Activity activity) { }

    private boolean active() { return (live || active != null) && options.getBoolean(Config.XIAOMI_HEALTH_DATA, false); }

    private void refresh(int connectionRetries) {
        if (!active()) return;
        Bundle scan;
        String owner;
        try {
            owner = HealthSession.samsung(app);
            Bundle identity = HealthSession.identify(owner);
            SyncProvider.call(app, "health_source_session", null, identity);
            if (owner == null) return;
            scan = SyncProvider.call(app, "health_source_request", null, identity);
        } catch (Exception | LinkageError unavailable) {
            return;
        }
        if (scan == null || !scan.containsKey("generation")) return;
        long id = scan.getLong("generation");
        var receipt = HealthSession.identify(owner);
        receipt.putLong("generation", id);
        try {
            int mask = scan.getInt("mask");
            long now = scan.getLong("now");
            Snapshot snapshot = null;
            try {
                if (reads.ready()) snapshot = snapshot(mask, now, owner);
            } catch (Exception | LinkageError resolverUnavailable) {
                Log.w("WatchSync", "Samsung Health resolver unavailable (" + resolverUnavailable.getClass().getSimpleName() + ")");
            }
            if (snapshot == null || snapshot.rows().isEmpty()) {
                long directStart = Math.floorDiv(now - 6 * 86_400L, 86_400L) * 86_400L;
                var direct = SamsungHealthDb.read(app, loader, mask, directStart, now);
                if (direct.rows().size() > (snapshot == null ? 0 : snapshot.rows().size())) {
                    snapshot = new Snapshot(direct.rows(), direct.partial());
                }
            }
            if (snapshot == null) throw new IllegalStateException("Samsung Health reader unavailable");
            int cursor = 0;
            while (cursor < snapshot.rows().size()) {
                if (!active()) throw new IllegalStateException("Samsung Health is no longer active");
                var chunk = new ArrayList<Bundle>();
                int end = Math.min(cursor + HealthCapture.PAGE_SIZE, snapshot.rows().size());
                for (Row row : snapshot.rows().subList(cursor, end)) chunk.add(HealthExchange.encode(row));
                var batch = HealthSession.identify(owner);
                batch.putLong("generation", id);
                batch.putInt("cursor", cursor);
                batch.putParcelableArrayList("page", chunk);
                Bundle response = SyncProvider.call(app, "health_source_chunk", null, batch);
                if (response == null || !response.getBoolean("accepted")) throw new IllegalStateException("Samsung records rejected");
                cursor = end;
            }
            receipt.putInt("count", cursor);
            receipt.putBoolean("partial", snapshot.partial());
            receipt.putBoolean("success", renewSession(owner));
        } catch (Exception | LinkageError e) {
            Log.w("WatchSync", "Samsung Health records unavailable (" + e.getClass().getSimpleName() + ")");
        }
        try {
            SyncProvider.call(app, "health_source_finished", null, receipt);
        } catch (RuntimeException ignored) { }
    }

    private boolean renewSession(String previous) {
        if (!active()) return false;
        String current = HealthSession.samsung(app);
        SyncProvider.call(app, "health_source_session", null, HealthSession.identify(current));
        return previous.equals(current);
    }

    private record Snapshot(List<Row> rows, boolean partial) { }
    private record SleepKey(String device, String session) { }

    private Snapshot snapshot(int mask, long now, String owner) throws Exception {
        long start = Math.floorDiv(now - 6 * 86_400L, 86_400L) * 86_400L;
        reads.beginScan(() -> renewSession(owner));
        Set<String> devices = reads.watches();
        if (devices.isEmpty()) return new Snapshot(List.of(), false);
        var output = new ArrayList<Row>();
        boolean partial = false;
        for (Metric metric : Metric.values()) {
            if ((mask & metric.bit()) == 0) continue;
            if (!active()) throw new IllegalStateException("Samsung Health is no longer active");
            try {
                List<Row> rows = switch (metric) {
                    case STEPS -> steps(devices, start, now);
                    case HEART_RATE -> points(Metric.HEART_RATE, "com.samsung.shealth.tracker.heart_rate", DATA + "heart_rate", "heart_rate", 300, devices, start, now);
                    case OXYGEN -> points(Metric.OXYGEN, "com.samsung.shealth.tracker.oxygen_saturation", DATA + "oxygen_saturation", "spo2", 100, devices, start, now);
                    case SLEEP -> sleep(devices, start, now);
                    case EXERCISE, CALORIES -> exercises(metric, devices, start, now);
                };
                int accepted = Math.min(rows.size(), MAX_ROWS - output.size());
                output.addAll(rows.subList(0, accepted));
                partial |= accepted != rows.size();
            } catch (Exception unavailable) {
                partial = true;
            }
        }
        return new Snapshot(output, partial || reads.partial);
    }

    private List<Row> steps(Set<String> devices, long start, long end) throws Exception {
        var summed = new HealthSamples.StepIntervals();
        reads.measurements("com.samsung.shealth.tracker.pedometer_step_count", DATA + "step_count", devices, start, end, List.of("count"), (record, window) -> {
            summed.add(window.start, window.end, window.offset, record.number("count").longValue());
        });
        var output = new ArrayList<Row>();
        for (var point : summed.points()) {
            output.add(new Row(Metric.STEPS, point.time(), point.time(), point.offset(), point.value(), List.of()));
        }
        return output;
    }

    private List<Row> points(Metric metric, String type, String schema, String property, int maximum, Set<String> devices,
            long start, long end) throws Exception {
        var output = new LinkedHashMap<Long, Row>();
        reads.measurements(type, schema, devices, start, end, List.of(property), (record, window) -> {
            double raw = record.number(property).doubleValue();
            if (!Double.isFinite(raw) || raw < 1 || raw > maximum) return;
            double value = metric == Metric.HEART_RATE ? Math.round(raw) : raw;
            output.put(window.start, new Row(metric, window.start, window.start, window.offset, value, List.of()));
        });
        return List.copyOf(output.values());
    }

    private List<Row> sleep(Set<String> devices, long start, long end) throws Exception {
        var stages = new HashMap<SleepKey, Set<Stage>>();
        reads.measurements(DATA + "sleep_stage", null, devices, start, end, List.of("sleep_id", "stage"), (record, window) -> {
            String id = record.text("sleep_id");
            if (id == null) return;
            int stage = HealthSamples.samsungSleepStage(record.number("stage").intValue());
            if (stage < 0) return;
            var stageList = stages.computeIfAbsent(new SleepKey(window.device, id), ignored -> new LinkedHashSet<>());
            if (stageList.size() <= 256) stageList.add(new Stage(window.start, window.end, stage));
        });
        var output = new LinkedHashMap<Long, Row>();
        reads.measurements("com.samsung.shealth.sleep", DATA + "sleep", devices, start, end, List.of("datauuid"), (record, window) -> {
            var collected = stages.get(new SleepKey(window.device, record.text("datauuid")));
            var contained = collected == null ? List.<Stage>of() : List.copyOf(collected);
            if (HealthSamples.sleep(window.start, window.end, window.offset, contained) != null) {
                output.put(window.end, new Row(Metric.SLEEP, window.start, window.end, window.offset, 0, contained));
            }
        });
        return List.copyOf(output.values());
    }

    private List<Row> exercises(Metric metric, Set<String> devices, long start, long end) throws Exception {
        var output = new LinkedHashMap<Long, Row>();
        String property = metric == Metric.CALORIES ? "calorie" : "exercise_type";
        reads.measurements("com.samsung.shealth.exercise", DATA + "exercise", devices, start, end, List.of(property), (record, window) -> {
            if (window.start >= window.end) return;
            double value = metric == Metric.CALORIES ? record.number(property).doubleValue()
                : HealthSamples.samsungExercise(record.number(property).intValue());
            if (value > 0 && value <= 20_000 && Double.isFinite(value)) {
                output.put(window.start, new Row(metric, window.start, window.end, window.offset, value, List.of()));
            }
        });
        return List.copyOf(output.values());
    }

    private record Window(String device, long start, long end, int offset) { }
    private interface Measurement { void row(NativeReads.Record record, Window window) throws Exception; }
    private interface RecordReader { void row(NativeReads.Record record) throws Exception; }

    private static final class NativeReads {
        private final Constructor<?> builder;
        private final Class<?> filter, sort;
        private final Object ascending;
        private final Method invokeRead, resultStatus, text, number, storeReady, watchManager, watchIds;
        private final boolean readNeedsStatus;
        private long scanDeadline;
        private boolean partial;
        private java.util.function.BooleanSupplier account;

        NativeReads(ClassLoader loader) throws Exception {
            Class<?> request = Reflect.type(loader, API + "HealthDataResolver$ReadRequest");
            builder = Reflect.type(loader, API + "HealthDataResolver$ReadRequest$Builder").getConstructor();
            filter = Reflect.type(loader, API + "HealthDataResolver$Filter");
            sort = Reflect.type(loader, API + "HealthDataResolver$SortOrder");
            ascending = Reflect.field(sort, "ASC").get(null);
            storeReady = Reflect.method(Reflect.type(loader, "com.samsung.android.app.shealth.data.f"), "e");
            Class<?> watchProfile = Reflect.type(loader, "com.samsung.android.app.shealth.wearable.device.e");
            watchManager = Reflect.method(watchProfile, "h");
            watchIds = Reflect.method(watchProfile, "g", Integer.class);
            invokeRead = SamsungHealthClient.read(loader, request);
            readNeedsStatus = SamsungHealthClient.needsStatus(invokeRead);
            resultStatus = readNeedsStatus
                ? Reflect.method(Reflect.type(loader, API + "HealthResultHolder$BaseResult"), "getStatus") : null;
            Class<?> item = Reflect.type(loader, API + "HealthData");
            text = Reflect.method(item, "getString", String.class);
            number = Reflect.method(item, "get", String.class);
        }

        void beginScan(java.util.function.BooleanSupplier account) {
            this.account = account;
            scanDeadline = SystemClock.elapsedRealtime() + 120_000L;
            partial = false;
        }

        boolean ready() throws ReflectiveOperationException { return Boolean.TRUE.equals(storeReady.invoke(null)); }

        Set<String> watches() throws Exception {
            Set<String> ids = new HashSet<>();
            try {
                Object result = watchIds.invoke(watchManager.invoke(null), 40001);
                if (result instanceof List<?> list) {
                    for (Object item : list) if (item instanceof String id && !id.isBlank()) ids.add(id);
                }
            } catch (Exception | LinkageError ignored) {
                // Fall back to matching Samsung watch device profiles directly.
            }
            var watches = new HashSet<String>();
            int count = readPage(DATA + "device_profile", null, List.of("deviceuuid", "model", "manufacturer"),
                0, DEVICE_PAGE, null, null, "create_time", record -> {
                    String id = record.text("deviceuuid");
                    if (id != null && (ids.isEmpty() || ids.contains(id))
                            && HealthSamples.samsungWatch(record.text("manufacturer"), record.text("model"))) {
                        watches.add(id);
                    }
                });
            if (count == DEVICE_PAGE) throw new IllegalStateException("Too many Samsung devices");
            return watches;
        }

        void measurements(String name, String schema, Set<String> devices, long start, long end, List<String> properties, Measurement consumer)
                throws Exception {
            var columns = new ArrayList<>(List.of("datauuid", "deviceuuid", "start_time", "end_time", "time_offset"));
            for (String property : properties) if (!columns.contains(property)) columns.add(property);
            Method atLeast = Reflect.method(filter, "greaterThanEquals", String.class, Comparable.class);
            Method before = Reflect.method(filter, "lessThan", String.class, Comparable.class);
            Method after = Reflect.method(filter, "greaterThan", String.class, Comparable.class);
            String timeField = field(schema, "start_time");
            String idField = field(schema, "datauuid");
            var cursor = new String[1];
            int pages = 0;
            for (long until = end + 1; until > start;) {
                long from = Math.max(start, Math.floorDiv(until - 1, 86_400L) * 86_400L);
                Object lower = atLeast.invoke(null, timeField, from * 1000);
                Object upper = before.invoke(null, timeField, until * 1000);
                cursor[0] = null;
                while (true) {
                    if (pages++ >= MAX_READ_PAGES || SystemClock.elapsedRealtime() >= scanDeadline) {
                        partial = true;
                        return;
                    }
                    Object range = cursor[0] == null ? and(lower, upper)
                        : and(lower, upper, after.invoke(null, idField, cursor[0]));
                    int count = readPage(name, schema, columns, 0, MEASURE_PAGE, range, List.copyOf(devices), "datauuid", record -> {
                        String uuid = record.text("datauuid");
                        if (uuid == null || uuid.isBlank() || cursor[0] != null && uuid.compareTo(cursor[0]) <= 0) {
                            throw new IllegalStateException("Samsung Health order is inconsistent");
                        }
                        cursor[0] = uuid;
                        String id = record.text("deviceuuid");
                        if (id == null || !devices.contains(id)) return;
                        long begin = record.number("start_time").longValue() / 1000;
                        long finish = record.number("end_time").longValue() / 1000;
                        long offset = record.number("time_offset").longValue() / 1000;
                        if (begin < start || begin > end || finish < begin || finish > end || finish - begin > 86_400
                                || offset < -64_800 || offset > 64_800) return;
                        consumer.row(record, new Window(id, begin, finish, (int) offset));
                    });
                    if (count < MEASURE_PAGE) break;
                }
                until = from;
            }
        }

        private Object and(Object first, Object... rest) throws ReflectiveOperationException {
            Object filters = java.lang.reflect.Array.newInstance(filter, rest.length);
            for (int i = 0; i < rest.length; i++) java.lang.reflect.Array.set(filters, i, rest[i]);
            return Reflect.method(filter, "and", filter, filters.getClass()).invoke(null, first, filters);
        }

        private static String field(String schema, String name) { return schema == null ? name : schema + "." + name; }

        private int readPage(String type, String schema, List<String> properties, int offset, int limit, Object range,
                List<String> devices, String order, RecordReader consumer) throws Exception {
            if (SystemClock.elapsedRealtime() >= scanDeadline) throw new IllegalStateException("Samsung Health read timed out");
            if (!account.getAsBoolean()) throw new IllegalStateException("Samsung Health account changed");
            Object query = builder.newInstance();
            Reflect.invoke(query, "setDataType", new Class<?>[]{String.class}, type);
            Reflect.invoke(query, "setProperties", new Class<?>[]{String[].class}, (Object) properties.stream().map(name -> field(schema, name)).toArray(String[]::new));
            Reflect.invoke(query, "setResultCount", new Class<?>[]{int.class, int.class}, offset, limit);
            Reflect.invoke(query, "setSort", new Class<?>[]{String.class, sort}, field(schema, order), ascending);
            if (range != null) Reflect.invoke(query, "setFilter", new Class<?>[]{filter}, range);
            if (devices != null) Reflect.invoke(query, "setSourceDevices", new Class<?>[]{List.class}, devices);
            Object result = invokeRead.invoke(null, Reflect.invoke(query, "build", NO_ARGS), "WatchSync");
            if (!(result instanceof AutoCloseable closeable)) throw new IllegalStateException("Samsung Health read unavailable");
            int count = 0;
            try (closeable) {
                if (readNeedsStatus && !Integer.valueOf(1).equals(resultStatus.invoke(result))
                        || !(result instanceof Iterable<?> rows)) {
                    throw new IllegalStateException("Samsung Health read not available");
                }
                for (Object row : rows) {
                    if (count++ == limit) throw new IllegalStateException("Samsung Health exceeded the requested page size");
                    consumer.row(new Record(row, schema));
                }
            }
            return count;
        }

        private final class Record {
            final Object value;
            final String schema;
            Record(Object value, String schema) { this.value = value; this.schema = schema; }
            String text(String name) throws Exception {
                String found = (String) text.invoke(value, field(schema, name));
                return found != null || schema == null ? found : (String) text.invoke(value, name);
            }
            Number number(String name) throws Exception {
                Object found = number.invoke(value, field(schema, name));
                if (found == null && schema != null) found = number.invoke(value, name);
                return found instanceof Number numeric ? numeric : 0;
            }
        }
    }
}
