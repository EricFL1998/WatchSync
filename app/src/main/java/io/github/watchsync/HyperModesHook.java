package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;

final class HyperModesHook {
    private static final String PACKAGE_PREFIX = "com.banana.hypermodes.";
    private static final long AUTOMATION_TIMEOUT_MS = 30_000L;

    private HyperModesHook() { }

    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences preferences) {
        afterCommit(module, loader, "bridge.ModeControlBridge", "activateMode", String.class, context, preferences);
        afterCommit(module, loader, "bridge.ModeControlBridge", "deactivateMode", String.class, context, preferences);
        afterCommit(module, loader, "data.ModeStore", "save", List.class, context, preferences);
        afterCommit(module, loader, "automation.AutomationStore", "save", List.class, context, preferences);
        WatchModule.safely("HyperModes command observer", () -> observeCommands(context, loader, preferences));
    }

    private static boolean anyHyperModesEnabled(SharedPreferences preferences) {
        return Config.sleepSyncEnabled(preferences)
            || Config.enabled(preferences, Config.HYPERMODES_CINEMA, false)
            || Config.enabled(preferences, Config.HYPERMODES_MODES, false)
            || Config.enabled(preferences, Config.HYPERMODES_AUTOMATIONS, false);
    }

    private static void observeCommands(Context context, ClassLoader loader, SharedPreferences preferences)
            throws ReflectiveOperationException {
        Class<?> settings = Reflect.type(loader, PACKAGE_PREFIX + "data.ModeConfigSettings");
        Object store = Reflect.field(settings, "INSTANCE").get(null);
        var compareAndSet = Reflect.method(settings, "compareAndSet", Context.class, String.class, String.class);
        var resolver = context.getContentResolver();
        var worker = Executors.newSingleThreadExecutor();
        var automationWorker = Executors.newCachedThreadPool();
        Runnable refresh = () -> worker.execute(() -> {
            WatchModule.safely("apply watch bedtime in HyperModes", () -> {
                if (!Config.sleepSyncEnabled(preferences)) return;
                Bundle command = SyncProvider.call(context, "hypermodes_take_bedtime", null, null);
                if (command == null || !command.containsKey("active")) return;
                String current = Settings.Global.getString(resolver, HyperModesSource.MODES_KEY);
                if (current == null) return;
                var update = HyperModesSource.bedtimeUpdate(current, command.getBoolean("active"),
                    command.getLong("issued_at"), System.currentTimeMillis());
                if (update != null && Config.sleepSyncEnabled(preferences)) {
                    compareAndSet.invoke(store, context, current, update.toString());
                }
            });
            WatchModule.safely("apply watch mode or automation command in HyperModes", () -> {
                while (true) {
                    Bundle command = SyncProvider.call(context, "hypermodes_take_command", null, null);
                    if (command == null || !command.containsKey("action")) break;
                    String action = command.getString("action", "");
                    if ("mode".equals(action)) {
                        String modeId = command.getString("mode_id");
                        if (!HyperModesSource.freshWatchCommand(command.getLong("issued_at"), System.currentTimeMillis())
                                || !RoutinesTransportCodec.allowsWatchModeCommand(modeId,
                                Config.enabled(preferences, Config.HYPERMODES_MODES, false),
                                Config.sleepSyncEnabled(preferences),
                                Config.enabled(preferences, Config.HYPERMODES_CINEMA, false))) continue;
                        applyModeCommand(context, loader, modeId, command.getBoolean("active"));
                    } else if ("automation".equals(action)) {
                        if (!Config.enabled(preferences, Config.HYPERMODES_AUTOMATIONS, false)) continue;
                        String automationId = command.getString("automation_id");
                        long routineUuid = command.getLong("routine_uuid");
                        String nodeId = command.getString("node_id");
                        automationWorker.execute(() -> runAutomationCommand(context, loader, automationId, routineUuid, nodeId));
                    }
                }
            });
        });
        resolver.registerContentObserver(SyncProvider.HYPERMODES_COMMAND_EVENT, false, ClockBridge.observe(refresh));
        refresh.run();
    }

    private static void applyModeCommand(Context context, ClassLoader loader, String modeId, boolean active)
            throws ReflectiveOperationException {
        if (modeId == null || modeId.isBlank()) return;
        Class<?> bridgeClass = Reflect.type(loader, PACKAGE_PREFIX + "bridge.ModeControlBridge");
        Object bridge = Reflect.field(bridgeClass, "INSTANCE").get(null);
        Method method = Reflect.method(bridgeClass, active ? "activateMode" : "deactivateMode", Context.class, String.class);
        method.invoke(bridge, context, modeId);
    }

    private static void runAutomationCommand(Context context, ClassLoader loader, String automationId, long routineUuid, String nodeId) {
        try {
            Class<?> storeClass = Reflect.type(loader, PACKAGE_PREFIX + "automation.AutomationStore");
            Object store = Reflect.field(storeClass, "INSTANCE").get(null);
            List<?> automations = (List<?>) Reflect.method(storeClass, "load", Context.class).invoke(store, context);
            Object target = null;
            if (automations != null) {
                for (Object item : automations) {
                    if (item == null) continue;
                    Object id = Reflect.method(item.getClass(), "getId").invoke(item);
                    if (automationId.equals(id)) {
                        target = item;
                        break;
                    }
                }
            }
            if (target == null) {
                reportAutomationResult(context, nodeId, routineUuid, -1);
                return;
            }
            Object enabled = Reflect.method(target.getClass(), "getEnabled").invoke(target);
            if (!Boolean.TRUE.equals(enabled)) {
                reportAutomationResult(context, nodeId, routineUuid, -2);
                return;
            }
            List<?> blocks = (List<?>) Reflect.method(target.getClass(), "getBlocks").invoke(target);
            Class<?> opsClass = Reflect.type(loader, PACKAGE_PREFIX + "automation.AutomationSystemOps");
            Class<?> eventClass = Reflect.type(loader, PACKAGE_PREFIX + "automation.AutomationEvent");
            Class<?> executorClass = Reflect.type(loader, PACKAGE_PREFIX + "automation.AutomationExecutor");
            Class<?> continuationClass = Reflect.type(loader, "kotlin.coroutines.Continuation");
            Class<?> emptyContextClass = Reflect.type(loader, "kotlin.coroutines.EmptyCoroutineContext");
            Object emptyContext = Reflect.field(emptyContextClass, "INSTANCE").get(null);
            Class<?> intrinsicsClass = Reflect.type(loader, "kotlin.coroutines.intrinsics.IntrinsicsKt");
            Object suspended = Reflect.method(intrinsicsClass, "getCOROUTINE_SUSPENDED").invoke(null);

            Constructor<?> ctor = executorClass.getDeclaredConstructor(Context.class, opsClass);
            ctor.setAccessible(true);
            Object executor = ctor.newInstance(context, null);

            Object continuation = Proxy.newProxyInstance(loader, new Class<?>[]{continuationClass}, (proxy, method, args) -> {
                if ("getContext".equals(method.getName())) return emptyContext;
                if ("resumeWith".equals(method.getName())) {
                    Object res = args != null && args.length > 0 ? args[0] : null;
                    reportAutomationResult(context, nodeId, routineUuid, isExecutionFailure(res) ? -2 : 1);
                    return null;
                }
                return null;
            });

            Method execute = Reflect.method(executorClass, "execute", List.class, long.class, eventClass, continuationClass);
            Object immediate = execute.invoke(executor, blocks, AUTOMATION_TIMEOUT_MS, null, continuation);
            if (immediate != suspended) {
                reportAutomationResult(context, nodeId, routineUuid, isExecutionFailure(immediate) ? -2 : 1);
            }
        } catch (Throwable failed) {
            reportAutomationResult(context, nodeId, routineUuid, -2);
        }
    }

    private static boolean isExecutionFailure(Object result) {
        if (result == null) return true;
        if (result.getClass().getName().equals("kotlin.Result$Failure")) return true;
        try {
            Method getSuccess = result.getClass().getMethod("getSuccess");
            return Boolean.FALSE.equals(getSuccess.invoke(result));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void reportAutomationResult(Context context, String nodeId, long routineUuid, int status) {
        if (nodeId == null || nodeId.isEmpty()) return;
        WatchModule.safely("report automation executionStatus", () -> {
            Bundle extras = new Bundle();
            extras.putString("node_id", nodeId);
            extras.putLong("routine_uuid", routineUuid);
            extras.putInt("execution_status", status);
            SyncProvider.call(context, "hypermodes_automation_result", null, extras);
        });
    }

    private static void afterCommit(WatchModule module, ClassLoader loader, String owner, String method, Class<?> input,
                                    Context context, SharedPreferences preferences) {
        WatchModule.safely("HyperModes " + owner + "." + method, () -> {
            Class<?> type = Reflect.type(loader, PACKAGE_PREFIX + owner);
            module.hook(Reflect.method(type, method, Context.class, input)).intercept(chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(result)) {
                    WatchModule.safely("Schedule refresh after HyperModes changes", () -> {
                        if (!anyHyperModesEnabled(preferences)) return;
                        ForkJoinPool.commonPool().execute(() -> WatchModule.safely("Refresh after HyperModes changes",
                            () -> SyncProvider.call(context, "hypermodes_changed", null, null)));
                    });
                }
                return result;
            });
        });
    }
}
