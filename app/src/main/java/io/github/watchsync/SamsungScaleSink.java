package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Writes through the stock Samsung Health weight tracker in its service process. */
final class SamsungScaleSink {
    private static final String API = "com.samsung.android.sdk.healthdata.";
    private static final String RESOLVER = API + "HealthDataResolver$";
    private static final String WEIGHT = "com.samsung.health.weight";
    private static final String ORIGIN = "Imported from Xiaomi Health via Watch Sync";
    private static final Class<?>[] NONE = {};
    private static final Class<?>[] TEXT = {String.class};
    private final Context app;
    private final SharedPreferences options;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean requested = new AtomicBoolean();
    private final Constructor<?> weightData, readBuilder, insertBuilder;
    private final Class<?> filterType;
    private final Method read, insert, status, count, storeReady, getNumber, getText;
    private final Method filterLower, filterUpper, filterAnd;
    private final boolean readNeedsStatus;
    private boolean observing;

    private SamsungScaleSink(Context app, ClassLoader loader, SharedPreferences options) throws Exception {
        this.app = app;
        this.options = options;
        Class<?> result = Reflect.type(loader, API + "HealthResultHolder$BaseResult");
        Class<?> readRequest = Reflect.type(loader, RESOLVER + "ReadRequest");
        Class<?> insertRequest = Reflect.type(loader, RESOLVER + "InsertRequest");
        weightData = Reflect.type(loader, "com.samsung.android.app.shealth.tracker.weight.data.WeightData").getConstructor();
        readBuilder = Reflect.type(loader, RESOLVER + "ReadRequest$Builder").getConstructor();
        insertBuilder = Reflect.type(loader, RESOLVER + "InsertRequest$Builder").getConstructor();
        read = SamsungHealthClient.read(loader, readRequest);
        readNeedsStatus = SamsungHealthClient.needsStatus(read);
        insert = SamsungHealthClient.insert(loader, insertRequest);
        status = Reflect.method(result, "getStatus");
        count = Reflect.method(result, "getCount");
        storeReady = Reflect.method(Reflect.type(loader, "com.samsung.android.app.shealth.data.f"), "e");
        getNumber = Reflect.method(Reflect.type(loader, API + "HealthData"), "get", String.class);
        getText = Reflect.method(Reflect.type(loader, API + "HealthData"), "getString", String.class);
        filterType = Reflect.type(loader, RESOLVER + "Filter");
        filterLower = Reflect.method(filterType, "greaterThanEquals", String.class, Comparable.class);
        filterUpper = Reflect.method(filterType, "lessThan", String.class, Comparable.class);
        filterAnd = Reflect.method(filterType, "and", filterType, Array.newInstance(filterType, 0).getClass());
    }

    static void install(Context app, ClassLoader loader, SharedPreferences options) throws Exception {
        var sink = new SamsungScaleSink(app, loader, options);
        sink.worker.scheduleWithFixedDelay(sink::drain, 3, 30, TimeUnit.SECONDS);
    }

    private boolean enabled() {
        return options.getBoolean(Config.SCALE_EXPORT, false);
    }

    private void wake() {
        if (!requested.compareAndSet(false, true)) return;
        worker.execute(() -> {
            requested.set(false);
            drain();
        });
    }

    private void drain() {
        try {
            if (!observing) {
                app.getContentResolver().registerContentObserver(SyncProvider.SCALE_TARGET_EVENT, false,
                    ClockBridge.observe(this::wake));
                observing = true;
            }
            if (!enabled()) return;
            String owner = HealthSession.samsung(app);
            if (!Boolean.TRUE.equals(storeReady.invoke(null))) owner = null;
            Bundle identity = HealthSession.identify(owner);
            SyncProvider.call(app, "scale_target_session", null, identity);
            if (owner == null) return;
            SyncProvider.call(app, "scale_target_open", null, null);
            for (int iteration = 0; iteration < 16 && enabled(); iteration++) {
                Bundle packet = SyncProvider.call(app, "scale_pending", null, identity);
                if (packet == null || !packet.containsKey("id")) return;
                if (!owner.equals(HealthSession.samsung(app))) {
                    SyncProvider.call(app, "scale_target_session", null, HealthSession.identify(null));
                    return;
                }
                write(packet, owner);
            }
            if (enabled()) worker.schedule(this::wake, 2, TimeUnit.SECONDS);
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Samsung Health scale writer unavailable (" + unavailable.getClass().getSimpleName() + ")");
        }
    }

    private void write(Bundle packet, String owner) {
        ScaleSample row = ScaleExchange.decode(packet);
        var receipt = HealthSession.identify(owner);
        receipt.putString("id", packet.getString("id"));
        receipt.putLong("generation", packet.getLong("generation"));
        receipt.putLong("revision", packet.getLong("revision"));
        String disposition = "retry";
        try {
            if (row == null) return;
            disposition = existing(row);
            if (disposition == null) {
                disposition = "retry";
                Object request = request(row);
                Bundle validation = SyncProvider.call(app, "scale_validate", null, receipt);
                if (validation == null || !validation.getBoolean("valid") || !owner.equals(HealthSession.samsung(app))
                        || !enabled() || row.hasComposition() && !options.getBoolean(Config.SCALE_COMPOSITION, true)) return;
                Object result = insert.invoke(null, request);
                if (result != null && Integer.valueOf(1).equals(status.invoke(result))
                        && Integer.valueOf(1).equals(count.invoke(result))) disposition = "inserted";
            }
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Samsung Health scale write pending (" + unavailable.getClass().getSimpleName() + ")");
        } finally {
            receipt.putString("result", disposition);
            SyncProvider.call(app, "scale_ack", null, receipt);
        }
    }

    private String existing(ScaleSample sample) throws Exception {
        long timestamp = sample.time() * 1000L;
        Object lower = filterLower.invoke(null, "start_time", timestamp);
        Object rest = Array.newInstance(filterType, 1);
        Array.set(rest, 0, filterUpper.invoke(null, "start_time", timestamp + 1000L));
        Object query = readBuilder.newInstance();
        Reflect.invoke(query, "setDataType", TEXT, WEIGHT);
        Reflect.invoke(query, "setProperties", new Class<?>[]{String[].class},
            (Object) new String[]{"start_time", "weight", "body_fat", "body_fat_mass", "skeletal_muscle_mass", "client_data_id"});
        Reflect.invoke(query, "setFilter", new Class<?>[]{filterType}, filterAnd.invoke(null, lower, rest));
        Reflect.invoke(query, "setResultCount", new Class<?>[]{int.class, int.class}, 0, 16);
        Object result = read.invoke(null, Reflect.invoke(query, "build", NONE), "WatchSync");
        if (!(result instanceof AutoCloseable closeable)) throw new IllegalStateException("Weight history unavailable");
        try (closeable) {
            if (readNeedsStatus && !Integer.valueOf(1).equals(status.invoke(result))
                    || !(result instanceof Iterable<?> rows)) {
                throw new IllegalStateException("Weight history cannot be verified");
            }
            boolean found = false;
            for (Object row : rows) {
                Object value = getNumber.invoke(row, "start_time");
                if (!(value instanceof Number time) || time.longValue() < timestamp || time.longValue() >= timestamp + 1000L) {
                    throw new IllegalStateException("Unexpected weight history");
                }
                found = true;
                if (sample.id().equals(getText.invoke(row, "client_data_id"))) return "reconciled";
                if (matches(row, "weight", sample.weight()) && matches(row, "body_fat", sample.bodyFat())
                        && matches(row, "body_fat_mass", sample.fatMass())
                        && matches(row, "skeletal_muscle_mass", sample.skeletalMuscle())) return "present";
            }
            return found ? "conflict" : null;
        }
    }

    private boolean matches(Object row, String property, Double expected) throws Exception {
        if (expected == null) return true;
        Object value = getNumber.invoke(row, property);
        return value instanceof Number number && Math.abs(number.doubleValue() - expected) < 0.005;
    }

    private Object request(ScaleSample row) throws Exception {
        Object weight = weightData.newInstance();
        Class<?> type = weight.getClass();
        Reflect.field(type, "a").setFloat(weight, (float) row.weight());
        setIfMeasured(weight, "c", row.bodyFat());
        setIfMeasured(weight, "d", row.skeletalMuscle());
        setIfMeasured(weight, "f", row.fatMass());
        Reflect.field(type, "i").setLong(weight, row.time() * 1000L);
        Reflect.field(type, "j").setLong(weight, row.offset() * 1000L);
        Reflect.field(type, "k").set(weight, ORIGIN);
        Object data = Reflect.invoke(weight, "l", NONE);
        if (data == null || !(Reflect.invoke(data, "getSourceDevice", NONE) instanceof String device) || device.isBlank()) {
            throw new IllegalStateException("Samsung Health device has not initialized");
        }
        Reflect.invoke(data, "putString", new Class<?>[]{String.class, String.class}, "client_data_id", row.id());
        Object builder = insertBuilder.newInstance();
        Reflect.invoke(builder, "setDataType", TEXT, WEIGHT);
        Object request = Reflect.invoke(builder, "build", NONE);
        Reflect.invoke(request, "addHealthData", new Class<?>[]{data.getClass()}, data);
        return request;
    }

    private static void setIfMeasured(Object weight, String field, Double value) throws Exception {
        if (value != null) Reflect.field(weight.getClass(), field).setFloat(weight, value.floatValue());
    }
}
