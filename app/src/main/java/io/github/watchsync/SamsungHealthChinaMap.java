package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Enumeration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Locks China Samsung Health builds onto bundled AMap, GCJ-02 conversion, and domestic/native location services. */
final class SamsungHealthChinaMap {
    private static final String TAG = "WatchSync";
    private static final int LOG_BUDGET = 24;
    static final int CONNECTION_RESULT_SERVICE_MISSING = 1;

    private static final String AMAP_MAPS_INITIALIZER = "com.amap.api.maps.MapsInitializer";
    private static final String AMAP_LOCATION_CLIENT = "com.amap.api.location.AMapLocationClient";
    private static final String GMS_AVAILABILITY = "com.google.android.gms.common.GoogleApiAvailability";
    private static final String AMAP_LIB_PREFIX = "libAMapSDK_MAP";

    private static final String[] EXCLUDED_GMS_CALLER_PREFIXES = {
        "com.samsung.android.sdk.smp.push.",
        "com.samsung.android.app.shealth.wearable.",
        "com.samsung.android.sdk.healthconnectivity.",
        "com.google.firebase.",
        "com.google.android.gms.wearable.",
        "com.google.android.gms.common.api.internal.",
        "com.google.android.gms.common.internal.",
        "com.google.android.gms.auth.",
        "com.google.android.gms.signin.",
        "com.google.android.gms.fido.",
        "com.google.android.gms.safetynet.",
    };

    private static final AtomicInteger logCount = new AtomicInteger();
    private static final ThreadLocal<Boolean> syncingPrivacy = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private SamsungHealthChinaMap() { }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> mapsInit = SamsungHealthDevMode.loadOrNull(loader, AMAP_MAPS_INITIALIZER);
        if (mapsInit == null) {
            logAlways("AMap SDK not present in this Samsung Health build; China map lock skipped");
            return;
        }

        Class<?> amapLocation = SamsungHealthDevMode.loadOrNull(loader, AMAP_LOCATION_CLIENT);
        hookGmsAvailability(module, loader, prefs);
        hookAmapPrivacyAndRegion(module, mapsInit, amapLocation, prefs);
    }

    static boolean isEnabled(SharedPreferences prefs) {
        try {
            return prefs != null && prefs.getBoolean(Config.SHEALTH_CHINA_MAP, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean shouldForceChinaMapAndLocation(StackTraceElement[] stack) {
        if (stack == null) return true;
        for (StackTraceElement frame : stack) {
            if (frame == null) continue;
            String className = frame.getClassName();
            if (className == null) continue;
            for (String excluded : EXCLUDED_GMS_CALLER_PREFIXES) {
                if (className.startsWith(excluded)) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean isAmapNativeEntry(String name) {
        if (name == null) return false;
        int slash = name.lastIndexOf('/');
        String fileName = slash >= 0 ? name.substring(slash + 1) : name;
        return fileName.startsWith(AMAP_LIB_PREFIX) && fileName.endsWith(".so");
    }

    /**
     * Returns false only when the installed Samsung Health APK is confirmed to lack bundled AMap native libraries.
     * Returns true when AMap is found or when APK inspection is unavailable.
     */
    static boolean hasChinaMapBundle(PackageInfo info) {
        if (info == null || info.applicationInfo == null) return false;
        ApplicationInfo app = info.applicationInfo;
        boolean inspectedNative = false;

        if (app.nativeLibraryDir != null) {
            File dir = new File(app.nativeLibraryDir);
            File[] files = dir.listFiles();
            if (files != null && files.length > 0) {
                inspectedNative = true;
                for (File file : files) {
                    if (isAmapNativeEntry(file.getName())) return true;
                }
            }
        }

        boolean sawAnySo = inspectedNative;
        if (app.sourceDir != null) {
            int result = scanApkForAmap(app.sourceDir);
            if (result > 0) return true;
            if (result == 0) sawAnySo = true;
        }
        if (app.splitSourceDirs != null) {
            for (String split : app.splitSourceDirs) {
                if (split == null) continue;
                int result = scanApkForAmap(split);
                if (result > 0) return true;
                if (result == 0) sawAnySo = true;
            }
        }
        return !sawAnySo;
    }

    /** Returns 1 if AMap .so found, 0 if other .so found (no AMap), -1 if unreadable or no .so entries. */
    static int scanApkForAmap(String apkPath) {
        try (ZipFile zip = new ZipFile(apkPath)) {
            boolean sawSo = false;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (!name.startsWith("lib/") || !name.endsWith(".so")) continue;
                sawSo = true;
                if (isAmapNativeEntry(name)) return 1;
            }
            return sawSo ? 0 : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void hookGmsAvailability(WatchModule module, ClassLoader loader, SharedPreferences prefs) {
        Class<?> gms = SamsungHealthDevMode.loadOrNull(loader, GMS_AVAILABILITY);
        if (gms == null) {
            logAlways("GoogleApiAvailability not found");
            return;
        }

        hookAvailabilityMethod(module, gms, prefs, Context.class);
        hookAvailabilityMethod(module, gms, prefs, Context.class, int.class);
    }

    private static void hookAvailabilityMethod(WatchModule module, Class<?> gms, SharedPreferences prefs,
                                               Class<?>... params) {
        Method method = SamsungHealthDevMode.findMethod(gms, "isGooglePlayServicesAvailable", params);
        if (method == null || method.getReturnType() != int.class) return;
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                if (isEnabled(prefs) && shouldForceChinaMapAndLocation(Thread.currentThread().getStackTrace())) {
                    log("locking map/location to AMap via GMS availability -> SERVICE_MISSING");
                    return CONNECTION_RESULT_SERVICE_MISSING;
                }
                return chain.proceed();
            });
    }

    private static void hookAmapPrivacyAndRegion(WatchModule module, Class<?> mapsInit,
                                                 Class<?> amapLocation, SharedPreferences prefs) {
        Method showMaps = SamsungHealthDevMode.findMethod(mapsInit, "updatePrivacyShow",
            Context.class, boolean.class, boolean.class);
        Method agreeMaps = SamsungHealthDevMode.findMethod(mapsInit, "updatePrivacyAgree",
            Context.class, boolean.class);
        Method isOverSea = SamsungHealthDevMode.findMethod(mapsInit, "isOverSea");

        Method showLoc = amapLocation == null ? null : SamsungHealthDevMode.findMethod(
            amapLocation, "updatePrivacyShow", Context.class, boolean.class, boolean.class);
        Method agreeLoc = amapLocation == null ? null : SamsungHealthDevMode.findMethod(
            amapLocation, "updatePrivacyAgree", Context.class, boolean.class);
        Method countryLoc = amapLocation == null ? null : SamsungHealthDevMode.findMethod(
            amapLocation, "updateCountryCode", String.class);

        if (showMaps != null) {
            module.hook(showMaps)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!isEnabled(prefs)) return chain.proceed();
                    Object ctx = chain.getArg(0);
                    Object result = chain.proceed(new Object[]{ctx, Boolean.TRUE, Boolean.TRUE});
                    syncPrivacy(showLoc, ctx, Boolean.TRUE, Boolean.TRUE);
                    return result;
                });
        }

        if (agreeMaps != null) {
            module.hook(agreeMaps)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!isEnabled(prefs)) return chain.proceed();
                    Object ctx = chain.getArg(0);
                    Object result = chain.proceed(new Object[]{ctx, Boolean.TRUE});
                    syncPrivacy(agreeLoc, ctx, Boolean.TRUE);
                    return result;
                });
        }

        if (isOverSea != null && isOverSea.getReturnType() == boolean.class) {
            module.hook(isOverSea)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> isEnabled(prefs) ? Boolean.FALSE : chain.proceed());
        }

        if (showLoc != null) {
            module.hook(showLoc)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!isEnabled(prefs) || Boolean.TRUE.equals(syncingPrivacy.get())) return chain.proceed();
                    return chain.proceed(new Object[]{chain.getArg(0), Boolean.TRUE, Boolean.TRUE});
                });
        }

        if (agreeLoc != null) {
            module.hook(agreeLoc)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!isEnabled(prefs) || Boolean.TRUE.equals(syncingPrivacy.get())) return chain.proceed();
                    return chain.proceed(new Object[]{chain.getArg(0), Boolean.TRUE});
                });
        }

        if (countryLoc != null) {
            module.hook(countryLoc)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!isEnabled(prefs)) return chain.proceed();
                    return chain.proceed(new Object[]{"CN"});
                });
        }
    }

    private static void syncPrivacy(Method method, Object... args) {
        if (method == null || args.length == 0 || args[0] == null) return;
        if (Boolean.TRUE.equals(syncingPrivacy.get())) return;
        syncingPrivacy.set(Boolean.TRUE);
        try {
            method.invoke(null, args);
        } catch (Throwable ignored) {
        } finally {
            syncingPrivacy.set(Boolean.FALSE);
        }
    }

    private static void log(String msg) {
        if (logCount.getAndIncrement() >= LOG_BUDGET) return;
        logAlways(msg);
    }

    private static void logAlways(String msg) {
        try {
            Log.i(TAG, "[ChinaMap] " + msg);
        } catch (Throwable ignored) {
        }
    }
}
