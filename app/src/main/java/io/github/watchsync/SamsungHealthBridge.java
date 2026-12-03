package io.github.watchsync;

import android.content.SharedPreferences;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Health SDK partner policy and consent hooks adapted from SH Bridge (MIT). */
final class SamsungHealthBridge {
    private static final String TAG = "WatchSync";
    private static final int LOG_BUDGET = 24;
    private static final String POLICY_MANAGER =
        "com.samsung.android.service.health.sdkpolicy.SdkPolicyManager";
    private static final String PHD_POLICY_MANAGER =
        "com.samsung.android.service.health.data.phd.sdkpolicy.PhdSdkPolicyManager";
    private static final String PERMISSION_MANAGER =
        "com.samsung.android.service.health.permission.AbstractUserPermissionManager";
    // Do NOT include isPreGrantedApp: AbstractUserPermissionManager skips inserting
    // first-requested permissions and filters saved DB entries when isPreGrantedApp
    // returns true, causing the Samsung Health permission dialog to never persist toggles.
    static final List<String> POLICY_BOOLEAN_METHODS = List.of(
        "isPermitted",
        "isPermittedForDevMode",
        "hasPermission"
    );

    private static final AtomicInteger logCount = new AtomicInteger();

    private SamsungHealthBridge() { }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        hookPolicyManager(module, loader, POLICY_MANAGER, prefs);
        hookPolicyManager(module, loader, PHD_POLICY_MANAGER, prefs);
        hookPermissionManager(module, loader, prefs);
    }

    static boolean isEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_BRIDGE, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void hookPolicyManager(WatchModule module, ClassLoader loader, String className,
                                          SharedPreferences prefs) {
        Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, className);
        if (cls == null) {
            logAlways(className + " not found");
            return;
        }

        hookVoidOrRef(module, cls, "validateCallerSignature", prefs, true);
        for (String name : POLICY_BOOLEAN_METHODS) {
            hookBoolean(module, cls, name, prefs, "isPermitted".equals(name) ? "allow isPermitted" : null);
        }
    }

    private static void hookPermissionManager(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, PERMISSION_MANAGER);
        if (cls == null) {
            logAlways("AbstractUserPermissionManager not found");
            return;
        }

        hookBoolean(module, cls, "isPermitted", prefs, "allow consent isPermitted");
        hookBoolean(module, cls, "isPermissionRegistered", prefs, null);
    }

    private static void hookVoidOrRef(WatchModule module, Class<?> cls, String name,
                                      SharedPreferences prefs, boolean audit) {
        List<Method> targets = findOverloads(cls, name, false);
        int hooked = 0;
        for (Method target : targets) {
            Class<?> ret = target.getReturnType();
            if (ret.isPrimitive() && ret != void.class) continue;
            try {
                module.hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!isEnabled(prefs)) return chain.proceed();
                        if (audit) log("allow " + name + "(" + argStr(chain, 0) + ")");
                        return null;
                    });
                hooked++;
            } catch (Throwable t) {
                logAlways("hook " + cls.getSimpleName() + "." + name + " failed: " + t);
            }
        }
        logHookSummary(cls, name, hooked, targets.size());
    }

    private static void hookBoolean(WatchModule module, Class<?> cls, String name,
                                    SharedPreferences prefs, String auditPrefix) {
        List<Method> targets = findOverloads(cls, name, true);
        int hooked = 0;
        for (Method target : targets) {
            try {
                module.hook(target)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!isEnabled(prefs)) return chain.proceed();
                        if (auditPrefix != null) log(auditPrefix + "(" + argStr(chain, 0) + ")");
                        return Boolean.TRUE;
                    });
                hooked++;
            } catch (Throwable t) {
                logAlways("hook " + cls.getSimpleName() + "." + name + " failed: " + t);
            }
        }
        logHookSummary(cls, name, hooked, targets.size());
    }

    static List<Method> findOverloads(Class<?> type, String name, boolean booleanOnly) {
        List<Method> matches = new ArrayList<>();
        if (type == null || name == null) return matches;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name)) continue;
            if (booleanOnly) {
                Class<?> ret = method.getReturnType();
                if (ret != boolean.class && ret != Boolean.class) continue;
            }
            method.setAccessible(true);
            matches.add(method);
        }
        return matches;
    }

    private static String argStr(XposedInterface.Chain chain, int index) {
        try {
            List<Object> args = chain.getArgs();
            if (args == null || index >= args.size() || args.get(index) == null) return "null";
            return String.valueOf(args.get(index));
        } catch (Throwable ignored) {
            return "null";
        }
    }

    private static void logHookSummary(Class<?> cls, String name, int hooked, int found) {
        if (found == 0) {
            logAlways("method not found: " + cls.getSimpleName() + "." + name);
        } else {
            logAlways("hooked " + cls.getSimpleName() + "." + name + " " + hooked + "/" + found);
        }
    }

    private static void log(String msg) {
        if (logCount.getAndIncrement() >= LOG_BUDGET) return;
        logAlways(msg);
    }

    private static void logAlways(String msg) {
        try {
            Log.i(TAG, "[SHBridge] " + msg);
        } catch (Throwable ignored) {
        }
    }
}
