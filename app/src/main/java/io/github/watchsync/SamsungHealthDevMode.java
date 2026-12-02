package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.widget.RadioGroup;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;

/** Developer mode and developer-key bypass hooks adapted from SHealth Tweak (MIT). */
final class SamsungHealthDevMode {
    private static final String FEATURE_MANAGER = "com.samsung.android.app.shealth.config.FeatureManager";
    private static final String SDK_DEV_POLICY = "com.samsung.android.sdk.health.sdkpolicy.SdkDevPolicyControl$Companion";
    private static final String FEATURE_LIST_ACTIVITY = "com.samsung.android.app.shealth.config.FeatureListActivity";
    private static final String VERIFICATION_UTILS = "com.samsung.android.app.shealth.config.FeatureVerificationUtils";

    private SamsungHealthDevMode() { }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> featureManager = loadOrNull(loader, FEATURE_MANAGER);
        if (featureManager != null) {
            hookBooleanWhenEnabled(module, findBooleanMethod(featureManager, "isEnabled"), prefs, true);
            hookBooleanWhenEnabled(module, findBooleanMethod(featureManager, "isCscFeatureEnabled"), prefs, true);
        }

        Class<?> sdkDevPolicy = loadOrNull(loader, SDK_DEV_POLICY);
        if (sdkDevPolicy != null) {
            hookBooleanWhenEnabled(module, findMethod(sdkDevPolicy, "isDeveloperModeOn", Context.class), prefs, true);
        }

        Class<?> verificationUtils = loadOrNull(loader, VERIFICATION_UTILS);
        if (verificationUtils != null) {
            hookBooleanWhenEnabled(module, findBooleanMethod(verificationUtils, "isVerified"), prefs, true);
        }

        if (featureManager != null) {
            Class<?> featureListActivity = loadOrNull(loader, FEATURE_LIST_ACTIVITY);
            Method handleDevMode = featureListActivity == null ? null
                : findMethod(featureListActivity, "handleDeveloperModeEnable", String.class, RadioGroup.class);
            if (handleDevMode != null) {
                module.hook(handleDevMode)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!isEnabled(prefs)) return chain.proceed();
                        Object arg = chain.getArg(0);
                        if (arg instanceof String key) {
                            WatchModule.safely("enable Samsung Health feature " + key, () -> {
                                Method getInstance = findMethod(featureManager, "getInstance");
                                Method setStringValue = findMethod(featureManager, "setStringValue", String.class, String.class);
                                if (getInstance != null && setStringValue != null) {
                                    Object instance = getInstance.invoke(null);
                                    setStringValue.invoke(instance, key, "on");
                                }
                            });
                        }
                        return null;
                    });
            }
        }
    }

    static boolean isEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_DEV_MODE, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static void hookBooleanWhenEnabled(WatchModule module, Method origin, SharedPreferences prefs, boolean value) {
        if (origin == null) return;
        module.hook(origin)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> isEnabled(prefs) ? value : chain.proceed());
    }

    static Class<?> loadOrNull(ClassLoader loader, String name) {
        try {
            return loader.loadClass(name);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Method findMethod(Class<?> type, String name, Class<?>... params) {
        try {
            if (params.length == 0) {
                for (Method method : type.getDeclaredMethods()) {
                    if (method.getName().equals(name) && method.getParameterCount() == 0) {
                        method.setAccessible(true);
                        return method;
                    }
                }
                for (Method method : type.getDeclaredMethods()) {
                    if (method.getName().equals(name)) {
                        method.setAccessible(true);
                        return method;
                    }
                }
                return null;
            }
            Method method = type.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static Method findBooleanMethod(Class<?> type, String name) {
        Method method = findMethod(type, name);
        if (method == null) return null;
        Class<?> ret = method.getReturnType();
        return (ret == boolean.class || ret == Boolean.class) ? method : null;
    }
}
