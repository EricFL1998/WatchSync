package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exports committed measurements whose source matches a currently bound native scale. */
final class XiaomiScaleSource {
    private static final String FITNESS = "com.xiaomi.fit.fitness.";
    private static final String ECO = "com.xiaomi.fitness.eco.device.manager.";
    private static final Class<?>[] NONE = {};
    private final Context app;
    private final boolean main;
    private final SharedPreferences options;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean signalMain = new AtomicBoolean();
    private final HealthSession.Xiaomi account;
    private final Class<?> ecoManager, fitnessDatabase;
    private final Method ecoInstance, dbInstance, isScale, query, convertItem;
    private final Constructor<?> sqlQuery;
    private final Class<?> itemEntityUtil;
    private boolean observing;
    private String lastOwner, lastRegistry;

    private XiaomiScaleSource(Context app, ClassLoader loader, SharedPreferences options, boolean main) throws Exception {
        this.app = app;
        this.main = main;
        this.options = options;
        account = new HealthSession.Xiaomi(loader);
        String managerClass = ECO + (main ? "export.EcoDeviceManager" : "remote.EcoDeviceManagerRemoteImpl");
        String factoryClass = ECO + (main ? "export.EcoDeviceManagerExtKt" : "extensions.EcoInstanceExtKt");
        ecoManager = Reflect.type(loader, managerClass);
        ecoInstance = Reflect.method(Reflect.type(loader, factoryClass),
            "getInstance", Reflect.type(loader, managerClass + "$Companion"));
        isScale = Reflect.method(Reflect.type(loader, ECO + "export.bean.EcoProductModelExtKt"), "isScale", String.class);
        fitnessDatabase = Reflect.type(loader, FITNESS + "persist.db.FitnessDatabase");
        dbInstance = Reflect.method(Reflect.type(loader, FITNESS + "persist.db.FitnessDatabase$Companion"), "getInstance");
        Class<?> dao = Reflect.type(loader, FITNESS + "persist.db.internal.DailyRecordBaseDao");
        Class<?> supportQuery = Reflect.type(loader, "androidx.sqlite.db.SupportSQLiteQuery");
        query = Reflect.method(dao, "getDailyRecord", supportQuery);
        itemEntityUtil = Reflect.type(loader, FITNESS + "persist.db.utils.ItemEntityUtil");
        convertItem = Reflect.method(itemEntityUtil, "convertEntityToItem",
            Reflect.type(loader, FITNESS + "persist.db.internal.DailyRecordBaseEntity"), Integer.class);
        sqlQuery = Reflect.type(loader, "androidx.sqlite.db.SimpleSQLiteQuery")
            .getConstructor(String.class, Object[].class);
    }

    static void install(WatchModule module, Context app, ClassLoader loader, SharedPreferences options, boolean main)
            throws Exception {
        var source = new XiaomiScaleSource(app, loader, options, main);
        Class<?> writes = Reflect.type(loader, FITNESS + "persist.db.utils.DailyRecordDaoUtils");
        module.hook(Reflect.method(writes, "recordDailyRecordToDB", String.class, String.class, List.class, boolean.class))
            .intercept(chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(result) && "weight".equals(chain.getArg(0))) {
                    source.schedule(2, !main);
                }
                return result;
            });
        module.hook(Reflect.method(writes, "recordServerDailyDataToDB", List.class)).intercept(chain -> {
            Object result = chain.proceed();
            source.schedule(2, !main);
            return result;
        });
        if (main) source.worker.scheduleWithFixedDelay(() -> source.refresh(false, false), 3, 20, TimeUnit.SECONDS);
        else WatchModule.safely("Xiaomi scale registry lifecycle", () -> {
            for (Method method : new Method[]{Reflect.method(source.ecoManager, "clear"),
                    Reflect.method(source.ecoManager, "removeDevice", String.class)}) {
                module.hook(method).intercept(chain -> {
                    Object result = chain.proceed();
                    HealthSession.invalidate(app, "scale_source_session");
                    source.schedule(2, true);
                    return result;
                });
            }
        });
    }

    private void schedule(int seconds, boolean notifyMain) {
        if (notifyMain) signalMain.set(true);
        if (!queued.compareAndSet(false, true)) return;
        worker.schedule(() -> {
            queued.set(false);
            refresh(true, signalMain.getAndSet(false));
        }, seconds, TimeUnit.SECONDS);
    }

    private void refresh(boolean scan, boolean signal) {
        try {
            if (!options.getBoolean(Config.SCALE_EXPORT, false)) return;
            if (!main) {
                if (signal) SyncProvider.call(app, "scale_source_changed", null, null);
                return;
            }
            if (!observing) {
                app.getContentResolver().registerContentObserver(SyncProvider.SCALE_SOURCE_EVENT, false,
                    ClockBridge.observe(() -> schedule(0, false)));
                observing = true;
            }
            String owner = account.current();
            Set<String> devices = owner == null ? Set.of() : scaleIds();
            String registry = registry(devices);
            Bundle identity = identity(owner, registry);
            SyncProvider.call(app, "scale_source_session", null, identity);
            boolean changed = !java.util.Objects.equals(lastOwner, owner) || !java.util.Objects.equals(lastRegistry, registry);
            lastOwner = owner;
            lastRegistry = registry;
            if (owner != null && registry != null && (scan || changed)) offerMeasurements(identity, owner, devices);
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Xiaomi scale history unavailable (" + unavailable.getClass().getSimpleName() + ")");
        }
    }

    private static String registry(Set<String> devices) {
        return devices.isEmpty() ? null : HealthSession.fingerprint("xiaomi-eco-scales", devices.stream().sorted().toArray(String[]::new));
    }

    private static Bundle identity(String owner, String registry) {
        Bundle identity = HealthSession.identify(owner);
        identity.putString("registry", registry);
        return identity;
    }

    private void offerMeasurements(Bundle identity, String owner, Set<String> devices) throws Exception {
        Bundle choice = SyncProvider.call(app, "scale_source_options", null, identity);
        if (choice == null || (choice.getInt("mask") & ScaleExchange.WEIGHT) == 0) return;
        Object companion = Reflect.field(fitnessDatabase, "Companion").get(null);
        Object database = dbInstance.invoke(companion);
        if (database == null) return;
        List<?> records = measurements(database, devices);
        boolean includeComposition = (choice.getInt("mask") & ScaleExchange.COMPOSITION) != 0
            && options.getBoolean(Config.SCALE_COMPOSITION, true);
        var page = new ArrayList<Bundle>();
        for (int index = records.size() - 1; index >= 0; index--) {
            Object entity = records.get(index);
            ScaleSample row;
            try {
                if (entity == null) continue;
                String sid = (String) Reflect.invoke(entity, "getSid", NONE);
                if (sid == null || !devices.contains(sid)) continue;
                row = sample(entity, owner, sid, includeComposition);
            }
            catch (ReflectiveOperationException | RuntimeException invalid) { continue; }
            if (row == null) continue;
            page.add(ScaleExchange.encode(row));
            if (page.size() == ScaleExchange.PAGE_SIZE) {
                if (!offer(choice, identity, page, owner, devices, companion, database)) return;
                page.clear();
            }
        }
        if (!page.isEmpty()) offer(choice, identity, page, owner, devices, companion, database);
    }

    private boolean offer(Bundle choice, Bundle identity, ArrayList<Bundle> page, String owner, Set<String> devices,
            Object companion, Object database) throws Exception {
        if (!options.getBoolean(Config.SCALE_EXPORT, false)) return false;
        if (!owner.equals(account.current()) || database != dbInstance.invoke(companion) || !devices.equals(scaleIds())) {
            SyncProvider.call(app, "scale_source_session", null, identity(null, null));
            return false;
        }
        var batch = new Bundle(identity);
        batch.putLong("generation", choice.getLong("generation"));
        batch.putParcelableArrayList("page", page);
        return SyncProvider.call(app, "scale_offer", null, batch) != null;
    }

    private Set<String> scaleIds() throws Exception {
        var allowed = new LinkedHashSet<String>();
        Object eco = ecoInstance.invoke(null, Reflect.field(ecoManager, "Companion").get(null));
        String getter = main ? "getDeviceList" : "getDeviceInfoList";
        if (eco != null && Reflect.invoke(eco, getter, NONE) instanceof List<?> devices) {
            for (Object entry : devices) {
                if (entry == null) continue;
                Object device = main ? entry : Reflect.get(entry, "device");
                if (device != null && Integer.valueOf(1).equals(Reflect.invoke(device, "getStatus", NONE))
                        && Boolean.TRUE.equals(Reflect.invoke(device, "isOwner", NONE))) {
                    addScale(allowed, (String) Reflect.invoke(device, "getModel", NONE),
                        (String) Reflect.invoke(device, "getDid", NONE));
                }
            }
        }
        return allowed;
    }

    private void addScale(Set<String> allowed, String model, String sid) throws Exception {
        if (allowed.size() < 32 && sid != null && !sid.isBlank() && sid.length() <= 128
                && !sid.equals(HealthSamples.XIAOMI_SOURCE) && !sid.equals("xiaomiwear_app_manually")
                && model != null && Boolean.TRUE.equals(isScale.invoke(null, model))) allowed.add(sid);
    }

    private List<?> measurements(Object database, Set<String> devices) throws Exception {
        Object dao = Reflect.invoke(database, "weightRecordDao", NONE);
        long now = System.currentTimeMillis() / 1000;
        var arguments = new ArrayList<Object>(devices);
        arguments.add(now - ScaleExchange.HISTORY_SECONDS);
        arguments.add(now + 60);
        String placeholders = String.join(",", Collections.nCopies(devices.size(), "?"));
        String sql = "SELECT * FROM weight_item_record WHERE key='weight' AND isDeleted=0 AND sid IN ("
            + placeholders + ") AND time BETWEEN ? AND ? ORDER BY time DESC,sid DESC LIMIT " + ScaleExchange.MAX_RECORDS;
        Object rows = query.invoke(dao, sqlQuery.newInstance(sql, arguments.toArray()));
        return rows instanceof List<?> list ? list : List.of();
    }

    private ScaleSample sample(Object entity, String user, String sid, boolean includeComposition) throws Exception {
        Object item = convertItem.invoke(Reflect.field(itemEntityUtil, "INSTANCE").get(null), entity, null);
        if (item == null) return null;
        long time = ((Number) Reflect.invoke(entity, "getTime", NONE)).longValue();
        int offset = ((Number) Reflect.invoke(entity, "getZoneOffsetInSec", NONE)).intValue();
        return ScaleSample.create(user + "\n" + sid, time, offset, number(item, "getWeight"),
            includeComposition ? number(item, "getBodyFatRate") : Double.NaN,
            includeComposition ? number(item, "getFatMass") : Double.NaN,
            includeComposition ? number(item, "getSkeletalMuscleMass") : Double.NaN);
    }

    private static double number(Object item, String property) throws Exception {
        Object value = Reflect.invoke(item, property, NONE);
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }
}
