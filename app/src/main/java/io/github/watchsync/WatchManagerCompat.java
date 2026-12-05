package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.TelephonyManager;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Avoids the China SIM vs Samsung Account region mismatch error (Stub API 2005/2006)
 * when Galaxy Wearable checks or downloads watch plugins on non-Samsung phones.
 */
final class WatchManagerCompat {
    private static final String TAG = "WatchSync";
    private static final String NETWORK_UTILS = "com.samsung.android.app.twatchmanager.util.PlatformNetworkUtils";
    private static final String GW_CONFIG = "com.samsung.android.app.watchmanager.setupwizard.scsp.model.GWConfiguration";
    private static final String UPDATE_PACKAGE_PREFIX = "com.samsung.android.app.twatchmanager.update.";
    private static final String STUB_URL_KEY = "stub_url";
    static final String GLOBAL_STUB_URL = "https://vas.samsungapps.com/stub/";
    private static final String CHINA_MCC = "460";
    private static final String FALLBACK_MCC = "310";
    private static final String FALLBACK_MNC = "260";

    private static final AtomicBoolean loggedRewrite = new AtomicBoolean();

    private WatchManagerCompat() {}

    static void install(WatchModule module, ClassLoader loader, SharedPreferences settings)
            throws ReflectiveOperationException {
        Class<?> networkUtils = Reflect.type(loader, NETWORK_UTILS);
        Method getMcc = Reflect.method(networkUtils, "getMCC", Context.class);
        Method getMnc = Reflect.method(networkUtils, "getMNC", Context.class);

        module.hook(getMcc)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof String mcc && isEnabled(settings)) {
                    String resolved = resolvePluginDownloadMcc(mcc, true, Thread.currentThread().getStackTrace());
                    if (!mcc.equals(resolved) && loggedRewrite.compareAndSet(false, true)) {
                        Log.i(TAG, "[WatchManager] using global Stub MCC/MNC for plugin download");
                    }
                    return resolved;
                }
                return result;
            });

        module.hook(getMnc)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof String mnc && isEnabled(settings)) {
                    StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                    if (isUpdateDownloadStack(stack)) {
                        Context context = chain.getArg(0) instanceof Context ctx ? ctx : null;
                        return resolvePluginDownloadMnc(mnc, rawSimMcc(context), true, stack);
                    }
                }
                return result;
            });

        WatchModule.safely("Galaxy Wearable global stub URL", () -> {
            Class<?> config = Reflect.type(loader, GW_CONFIG);
            Method get = Reflect.method(config, "get", Context.class, String.class);
            module.hook(get)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (isEnabled(settings) && STUB_URL_KEY.equals(chain.getArg(1))) {
                        StackTraceElement[] stack = Thread.currentThread().getStackTrace();
                        if (isUpdateDownloadStack(stack)) {
                            Context context = chain.getArg(0) instanceof Context ctx ? ctx : null;
                            String current = result instanceof String s ? s : null;
                            return resolveStubUrl(STUB_URL_KEY, current, rawSimMcc(context), true, stack);
                        }
                    }
                    return result;
                });
        });
    }

    private static boolean isEnabled(SharedPreferences settings) {
        try {
            return settings != null && settings.getBoolean(PairingPolicy.WEARABLE_SIM_PATCH, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static String rawSimMcc(Context context) {
        if (context == null) return "";
        try {
            Context app = context.getApplicationContext();
            TelephonyManager telephony = (app != null ? app : context).getSystemService(TelephonyManager.class);
            return telephony == null ? "" : parseMcc(telephony.getSimOperator());
        } catch (Throwable ignored) {
            return "";
        }
    }

    static String parseMcc(String simOperator) {
        if (simOperator == null || simOperator.length() < 3) return "";
        return simOperator.substring(0, 3);
    }

    static boolean isUpdateDownloadStack(StackTraceElement[] stack) {
        if (stack == null) return false;
        for (StackTraceElement frame : stack) {
            if (frame == null) continue;
            String cls = frame.getClassName();
            if (cls != null && cls.startsWith(UPDATE_PACKAGE_PREFIX)) {
                return true;
            }
        }
        return false;
    }

    static String resolvePluginDownloadMcc(String mcc, boolean enabled, StackTraceElement[] stack) {
        if (!enabled || !CHINA_MCC.equals(mcc) || !isUpdateDownloadStack(stack)) return mcc;
        return FALLBACK_MCC;
    }

    static String resolvePluginDownloadMnc(String mnc, String rawMcc, boolean enabled, StackTraceElement[] stack) {
        if (!enabled || !CHINA_MCC.equals(rawMcc) || !isUpdateDownloadStack(stack)) return mnc;
        return FALLBACK_MNC;
    }

    static String resolveStubUrl(String key, String currentUrl, String rawMcc,
                                 boolean enabled, StackTraceElement[] stack) {
        if (!enabled || !STUB_URL_KEY.equals(key) || !CHINA_MCC.equals(rawMcc) || !isUpdateDownloadStack(stack)) {
            return currentUrl;
        }
        return GLOBAL_STUB_URL;
    }
}
