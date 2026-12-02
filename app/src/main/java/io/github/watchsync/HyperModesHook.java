package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;

final class HyperModesHook {
    private static final String PACKAGE_PREFIX = "com.banana.hypermodes.";

    private HyperModesHook() { }

    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences preferences) {
        afterCommit(module, loader, "bridge.ModeControlBridge", "activateMode", String.class, context, preferences);
        afterCommit(module, loader, "bridge.ModeControlBridge", "deactivateMode", String.class, context, preferences);
        afterCommit(module, loader, "data.ModeStore", "save", List.class, context, preferences);
        afterCommit(module, loader, "automation.AutomationStore", "save", List.class, context, preferences);
        WatchModule.safely("HyperModes bedtime command observer", () -> observeBedtime(context, loader, preferences));
    }

    private static void observeBedtime(Context context, ClassLoader loader, SharedPreferences preferences)
            throws ReflectiveOperationException {
        Class<?> settings = Reflect.type(loader, PACKAGE_PREFIX + "data.ModeConfigSettings");
        Object store = Reflect.field(settings, "INSTANCE").get(null);
        var compareAndSet = Reflect.method(settings, "compareAndSet", Context.class, String.class, String.class);
        var resolver = context.getContentResolver();
        var worker = Executors.newSingleThreadExecutor();
        Runnable refresh = () -> worker.execute(() -> WatchModule.safely("apply watch bedtime in HyperModes", () -> {
            if (!Config.enabled(preferences, Config.HYPERMODES_SLEEP, false)) return;
            Bundle command = SyncProvider.call(context, "hypermodes_take_bedtime", null, null);
            if (command == null || !command.containsKey("active")) return;
            String current = Settings.Global.getString(resolver, HyperModesSource.MODES_KEY);
            if (current == null) return;
            var update = HyperModesSource.bedtimeUpdate(current, command.getBoolean("active"),
                command.getLong("issued_at"), System.currentTimeMillis());
            if (update != null && Config.enabled(preferences, Config.HYPERMODES_SLEEP, false)) {
                compareAndSet.invoke(store, context, current, update.toString());
            }
        }));
        resolver.registerContentObserver(SyncProvider.HYPERMODES_COMMAND_EVENT, false, ClockBridge.observe(refresh));
        refresh.run();
    }

    private static void afterCommit(WatchModule module, ClassLoader loader, String owner, String method, Class<?> input,
                                    Context context, SharedPreferences preferences) {
        WatchModule.safely("HyperModes " + owner + "." + method, () -> {
            Class<?> type = Reflect.type(loader, PACKAGE_PREFIX + owner);
            module.hook(Reflect.method(type, method, Context.class, input)).intercept(chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(result)) {
                    WatchModule.safely("Schedule refresh after HyperModes changes", () -> {
                        if (!Config.enabled(preferences, Config.HYPERMODES_SLEEP, false)) return;
                        ForkJoinPool.commonPool().execute(() -> WatchModule.safely("Refresh after HyperModes changes",
                            () -> SyncProvider.call(context, "hypermodes_changed", null, null)));
                    });
                }
                return result;
            });
        });
    }
}
