package io.github.watchsync;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.telephony.TelephonyManager;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** Region spoofing, China-flavor unlock, fitness API redirect, and domestic feature retention hooks. */
final class SamsungHealthRegion {
    private static final String TAG = "WatchSync";
    private static final String FEATURE_MANAGER = "com.samsung.android.app.shealth.config.FeatureManager";
    private static final String ACCOUNT_OPERATION = "com.samsung.android.sdk.healthdata.privileged.AccountOperation";
    private static final String ACCOUNT_UTIL = "com.samsung.android.sdk.healthdata.privileged.util.AccountUtil";
    private static final String FLAVOR_UTIL = "com.samsung.android.sdk.healthdata.privileged.util.FlavorUtil";
    private static final String COUNTRY_LOOKUP = "com.samsung.android.sdk.healthdata.privileged.util.CountryLookup";
    private static final String ACCOUNT_COUNTRY_LOOKUP =
        "com.samsung.android.sdk.healthdata.privileged.util.AccountCountryLookup";
    private static final String RECOVERABLE_ACCOUNT_OP =
        "com.samsung.android.app.shealth.data.recoverable.RecoverableAccountOperationKt";
    private static final String COUNTRY_CODE_CONDITION =
        "com.samsung.android.app.shealth.home.settings.define.CountryCodeCondition";
    private static final String CONTEXT_HOLDER = "com.samsung.android.app.shealth.app.helper.ContextHolder";
    private static final String FEATURE_LIST_PREF = "final_feature_list_pref";
    private static final String TEMP_PREF_MAIN = "temporary_sharedpreferences_main";
    private static final String TEMP_PREF_REMOTE = "temporary_sharedpreferences_remote";
    private static final String KEY_DISCOVER_ETAG = "key_discover_e_tag";
    private static final String CHINA_WEARABLE_PKG = "com.google.android.wearable.app.cn";
    private static final String H_WEB_VIEW = "com.samsung.android.app.shealth.webkit.HWebView";
    private static final String GLOBAL_DISCOVER_HOST = "static-web.samsungknowledge.com";
    private static final String DISCOVER_WEB_ACTIVITY =
        "com.samsung.android.app.shealth.webservice.WebServiceWebActivity";
    private static final String DISCOVER_CONTENT_URL = "content.url";
    private static final String DISCOVER_CARD_PATH = "/service-card/index.html#";
    private static final String CHINA_DISCOVER_CARD = "https://static-web.samsunghealthcn.com" + DISCOVER_CARD_PATH;
    private static final String GLOBAL_DISCOVER_CARD = "https://" + GLOBAL_DISCOVER_HOST + DISCOVER_CARD_PATH;
    private static final Pattern DISCOVER_INTRO =
        Pattern.compile("/intro\\?providerId=[A-Za-z0-9._-]+&serviceId=[A-Za-z0-9._-]+");

    private static final String[] AMAP_RESULT_UI_CLASSES = {
        "com.samsung.android.app.shealth.tracker.sport.workout.result.main.ExerciseWorkoutResultMainActivity",
        "com.samsung.android.app.shealth.tracker.sport.workout.result.detail.ExerciseWorkoutResultDetailActivity",
    };

    static final String KEY_CSC = "Common_csc";
    static final String KEY_MCC = "Common_mcc";
    static final String KEY_CSC_UPPER = "COMMON_CSC";
    static final String KEY_MCC_UPPER = "COMMON_MCC";
    static final String KEY_SA_COUNTRY = "samsung_account_country_code";
    static final String KEY_SA_COUNTRY3 = "samsung_account_three_digit_country_code";

    private static volatile boolean regionEnabled;
    private static volatile Country activeCountry = Country.KR;
    private static volatile boolean chinaBuild;
    private static final AtomicBoolean systemHooksInstalled = new AtomicBoolean();
    private static SharedPreferences.OnSharedPreferenceChangeListener prefListener;

    enum Country {
        KR("KR", "450", "KR", "KOR", false),
        CN("CN", "460", "CN", "CHN", true),
        JP("JP", "440", "JP", "JPN", false),
        TW("TW", "466", "TW", "TWN", false),
        HK("HK", "454", "HK", "HKG", false),
        US("US", "310", "US", "USA", false),
        GB("GB", "234", "GB", "GBR", false),
        DE("DE", "262", "DE", "DEU", false),
        FR("FR", "208", "FR", "FRA", false),
        IN("IN", "404", "IN", "IND", false),
        SG("SG", "525", "SG", "SGP", false),
        AU("AU", "505", "AU", "AUS", false);

        private final String csc;
        private final String mcc;
        private final String iso2;
        private final String iso3;
        private final boolean china;

        Country(String csc, String mcc, String iso2, String iso3, boolean china) {
            this.csc = csc;
            this.mcc = mcc;
            this.iso2 = iso2;
            this.iso3 = iso3;
            this.china = china;
        }

        String csc() { return csc; }
        String mcc() { return mcc; }
        String iso2() { return iso2; }
        String iso3() { return iso3; }
        boolean isChina() { return china; }

        static Country from(String code) {
            for (Country country : values()) {
                if (country.name().equals(code)) return country;
            }
            return KR;
        }

        String valueFor(String key) {
            if (KEY_CSC.equals(key) || KEY_CSC_UPPER.equals(key)) return csc;
            if (KEY_MCC.equals(key) || KEY_MCC_UPPER.equals(key)) return mcc;
            if (KEY_SA_COUNTRY.equals(key)) return iso2;
            if (KEY_SA_COUNTRY3.equals(key)) return iso3;
            return null;
        }
    }

    private SamsungHealthRegion() { }

    static void install(WatchModule module, ClassLoader loader, Context context, SharedPreferences prefs) {
        refreshState(prefs);
        registerPreferenceListener(module, loader, context, prefs);

        if (regionEnabled) {
            installSystemHooks(module);
        }

        Set<String> hookedMethods = new HashSet<>();

        Class<?> flavorUtil = SamsungHealthDevMode.loadOrNull(loader, FLAVOR_UTIL);
        Method flavorChinaApk = flavorUtil == null ? null : SamsungHealthDevMode.findMethod(flavorUtil, "isChinaApk");
        chinaBuild = detectChinaBuild(flavorChinaApk);

        String sourceDir = context != null && context.getApplicationInfo() != null
            ? context.getApplicationInfo().sourceDir : null;
        SamsungHealthDexScanner.Targets discovered = SamsungHealthDexScanner.scanApk(sourceDir);
        if (!discovered.programBaseUrlGetters.isEmpty() || !discovered.discoverRetrofitOwners.isEmpty()) {
            chinaBuild = true;
        }

        hookChinaFlag(module, flavorChinaApk, prefs, hookedMethods);
        for (SamsungHealthDexScanner.MethodRef ref : discovered.chinaApkChecks) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            Method method = cls == null ? null : SamsungHealthDevMode.findMethod(cls, ref.methodName);
            hookChinaFlag(module, method, prefs, hookedMethods);
        }

        boolean hookedCscGetter = false;
        for (SamsungHealthDexScanner.MethodRef ref : discovered.cscCountryGetters) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            Method method = cls == null ? null : SamsungHealthDevMode.findMethod(cls, ref.methodName, Context.class);
            if (hookIso2Getter(module, method, hookedMethods)) {
                hookedCscGetter = true;
            }
        }
        if (!hookedCscGetter) {
            Class<?> legacyGate = SamsungHealthDevMode.loadOrNull(loader, "kq3");
            Method legacyMethod = legacyGate == null ? null
                : SamsungHealthDevMode.findMethod(legacyGate, "a", Context.class);
            hookIso2Getter(module, legacyMethod, hookedMethods);
        }

        hookCountryLookup(module, loader, hookedMethods);
        hookRecoverableAccountCountry(module, loader, hookedMethods);
        hookFitnessContentApis(module, loader, discovered, hookedMethods);
        WatchModule.safely("Samsung Health Discover service cards", () -> hookDiscoverServiceCards(module, loader));
        hookDomesticFeatureRetention(module, loader, context, discovered, hookedMethods);

        Class<?> featureManager = SamsungHealthDevMode.loadOrNull(loader, FEATURE_MANAGER);
        Method getStringValue = featureManager == null ? null
            : SamsungHealthDevMode.findMethod(featureManager, "getStringValue", String.class);
        if (getStringValue != null) {
            module.hook(getStringValue)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (regionEnabled) {
                        Object arg = chain.getArg(0);
                        String value = arg instanceof String key ? activeCountry.valueFor(key) : null;
                        if (value != null) return value;
                    }
                    return chain.proceed();
                });
        }

        Class<?> accountUtil = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_UTIL);
        if (accountUtil != null) {
            for (Method method : SamsungHealthBridge.findOverloads(accountUtil, "isChina", true)) {
                hookChinaFlag(module, method, prefs, hookedMethods);
            }
        }

        Class<?> accountOperation = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_OPERATION);
        Method chinaConsent = accountOperation == null ? null
            : SamsungHealthDevMode.findMethod(accountOperation, "isChinaConsentGranted", Context.class);
        if (chinaConsent != null) {
            module.hook(chinaConsent)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? true : chain.proceed());
        }
        Method validSync = accountOperation == null ? null
            : SamsungHealthDevMode.findMethod(accountOperation, "isValidSync", String.class);
        if (validSync != null && validSync.getReturnType() == boolean.class) {
            module.hook(validSync)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? Boolean.TRUE : chain.proceed());
        }

        if (regionEnabled) {
            clearCountryLookupCache(loader);
            writeFeaturePrefAsync(loader, context, activeCountry);
            if (!activeCountry.isChina()) {
                clearDiscoverEtagCache(context);
            }
        }

        logInfo("installed region hooks: chinaBuild=" + chinaBuild
            + " flavor=" + discovered.chinaApkChecks.size()
            + " csc=" + discovered.cscCountryGetters.size()
            + " programUrl=" + discovered.programBaseUrlGetters.size()
            + " discoverOwners=" + discovered.discoverRetrofitOwners.size()
            + " retrofitBaseUrl=" + discovered.retrofitBaseUrlMethods.size()
            + " gmsWearable=" + discovered.gmsWearableHelperChecks.size()
            + " total=" + hookedMethods.size());
    }

    private static boolean detectChinaBuild(Method flavorChinaApk) {
        if (flavorChinaApk == null) return false;
        try {
            Object result = flavorChinaApk.invoke(null);
            return Boolean.TRUE.equals(result);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void hookFitnessContentApis(WatchModule module, ClassLoader loader,
                                               SamsungHealthDexScanner.Targets discovered, Set<String> hooked) {
        for (SamsungHealthDexScanner.MethodRef ref : discovered.programBaseUrlGetters) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            Method method = cls == null ? null : SamsungHealthDevMode.findMethod(cls, ref.methodName);
            if (method == null || method.getReturnType() != String.class) continue;
            if (!hooked.add(methodKey(method))) continue;
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object res = chain.proceed();
                    if (regionEnabled && !activeCountry.isChina() && res instanceof String url) {
                        return rewriteChinaFitnessHost(url);
                    }
                    return res;
                });
        }

        Set<String> discoverOwners = discovered.discoverRetrofitOwners;
        if (discoverOwners.isEmpty()) return;
        for (SamsungHealthDexScanner.MethodRef ref : discovered.retrofitBaseUrlMethods) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            Method method = cls == null ? null : SamsungHealthDevMode.findMethod(cls, ref.methodName, String.class);
            if (method == null || Modifier.isStatic(method.getModifiers())) continue;
            if (!hooked.add(methodKey(method))) continue;
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (regionEnabled && !activeCountry.isChina()) {
                        Object arg = chain.getArg(0);
                        if (arg instanceof String url
                                && shouldRewriteFitnessBaseUrl(url, Thread.currentThread().getStackTrace(), discoverOwners)) {
                            return chain.proceed(new Object[] { rewriteChinaFitnessHost(url) });
                        }
                    }
                    return chain.proceed();
                });
        }
    }

    /**
     * The China build serves Discover cards from its own static host, which now answers the card
     * shell with an XML AccessDenied, and it only enables its JavaScript bridge for hosts on its
     * own allowlist. Point the two confirmed public card routes at the official global page, and
     * trust just that Samsung host so the page can request consents. Both stay behind overseas
     * compatibility.
     */
    private static void hookDiscoverServiceCards(WatchModule module, ClassLoader loader) {
        if (!chinaBuild) return;

        Class<?> webView = SamsungHealthDevMode.loadOrNull(loader, H_WEB_VIEW);
        Method hostTrusted = webView == null ? null
            : SamsungHealthDevMode.findMethod(webView, "h", String.class, ArrayList.class);
        if (hostTrusted != null && hostTrusted.getReturnType() == boolean.class) {
            module.hook(hostTrusted)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (regionEnabled && !activeCountry.isChina()
                            && GLOBAL_DISCOVER_HOST.equals(chain.getArg(0))) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                });
        }

        Class<?> activityClass = SamsungHealthDevMode.loadOrNull(loader, DISCOVER_WEB_ACTIVITY);
        Method onCreate = activityClass == null ? null
            : SamsungHealthDevMode.findMethod(activityClass, "onCreate", Bundle.class);
        if (onCreate == null) return;

        module.hook(onCreate)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                if (regionEnabled && !activeCountry.isChina()) {
                    Activity activity = (Activity) chain.getThisObject();
                    Intent intent = activity.getIntent();
                    if (intent != null) {
                        String url = intent.getStringExtra(DISCOVER_CONTENT_URL);
                        String resolved = resolveDiscoverServiceCardUrl(url, true);
                        if (url != null && !url.equals(resolved)) {
                            intent.putExtra(DISCOVER_CONTENT_URL, resolved);
                            logInfo("opening international Discover service card");
                        }
                    }
                }
                return chain.proceed();
            });
    }

    static String resolveDiscoverServiceCardUrl(String url, boolean useOverseasCompatibility) {        if (!useOverseasCompatibility || url == null || !url.startsWith(CHINA_DISCOVER_CARD)) return url;
        String route = url.substring(CHINA_DISCOVER_CARD.length());
        if ("/init".equals(route) || DISCOVER_INTRO.matcher(route).matches()) {
            return GLOBAL_DISCOVER_CARD + route;
        }
        return url;
    }

    private static void hookDomesticFeatureRetention(WatchModule module, ClassLoader loader, Context context,
                                                     SamsungHealthDexScanner.Targets discovered, Set<String> hooked) {
        // 1. Preserve WeRun (微信运动) settings entry on China APK even when spoofed to a non-China region.
        Class<?> conditionClass = SamsungHealthDevMode.loadOrNull(loader, COUNTRY_CODE_CONDITION);
        if (conditionClass != null) {
            for (Method method : conditionClass.getDeclaredMethods()) {
                if (Modifier.isStatic(method.getModifiers())) continue;
                if (method.getReturnType() != boolean.class) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 1 && params[0] == Context.class && hooked.add(methodKey(method))) {
                    module.hook(method)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (chinaBuild && regionEnabled && !activeCountry.isChina()) {
                                Object self = chain.getThisObject();
                                if (self instanceof Enum<?> e && isChinaWeRunCondition(e.name())) {
                                    return Boolean.TRUE;
                                }
                            }
                            return chain.proceed();
                        });
                }
            }
        }

        // 2. Preserve China Wear OS companion fallback (com.google.android.wearable.app.cn) when GMS is absent.
        for (SamsungHealthDexScanner.MethodRef ref : discovered.gmsWearableHelperChecks) {
            Class<?> cls = SamsungHealthDevMode.loadOrNull(loader, ref.className);
            Method method = cls == null ? null : SamsungHealthDevMode.findMethod(cls, ref.methodName);
            if (method == null || Modifier.isStatic(method.getModifiers())
                    || method.getReturnType() != boolean.class) {
                continue;
            }
            if (!hooked.add(methodKey(method))) continue;
            module.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object res = chain.proceed();
                    if (!(res instanceof Boolean unavailable)) return res;
                    if (!unavailable) return Boolean.FALSE;
                    boolean chinaWearable = chinaBuild && regionEnabled && !activeCountry.isChina()
                        && isChinaWearableCompanionEnabled(loader, context);
                    return resolveWearableUnavailable(
                        true, chinaBuild, regionEnabled, !activeCountry.isChina(), chinaWearable);
                });
        }
    }

    static boolean resolveWearableUnavailable(boolean originalUnavailable, boolean isChinaBuild,
                                              boolean isRegionEnabled, boolean nonChinaCountry,
                                              boolean chinaWearableEnabled) {
        if (!originalUnavailable) return false;
        return !(isChinaBuild && isRegionEnabled && nonChinaCountry && chinaWearableEnabled);
    }

    private static boolean isChinaWearableCompanionEnabled(ClassLoader loader, Context fallbackContext) {
        Context ctx = fallbackContext;
        if (ctx == null) {
            try {
                Class<?> holder = SamsungHealthDevMode.loadOrNull(loader, CONTEXT_HOLDER);
                Method getContext = holder == null ? null : SamsungHealthDevMode.findMethod(holder, "getContext");
                Object resolved = getContext == null ? null : getContext.invoke(null);
                if (resolved instanceof Context c) ctx = c;
            } catch (Throwable ignored) {
            }
        }
        if (ctx == null) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            ApplicationInfo info = pm.getApplicationInfo(CHINA_WEARABLE_PKG, 0);
            return info != null && info.enabled;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static String rewriteChinaFitnessHost(String url) {
        if (url == null) return null;
        String cnHost = SamsungHealthDexScanner.CN_FITNESS_HOST;
        String glHost = SamsungHealthDexScanner.GLOBAL_FITNESS_HOST;
        if (url.startsWith(cnHost + "/") || url.equals(cnHost)) {
            return glHost + url.substring(cnHost.length());
        }
        String httpsPrefix = "https://" + cnHost;
        if (url.startsWith(httpsPrefix)
                && (url.length() == httpsPrefix.length() || url.charAt(httpsPrefix.length()) == '/')) {
            return "https://" + glHost + url.substring(httpsPrefix.length());
        }
        String httpPrefix = "http://" + cnHost;
        if (url.startsWith(httpPrefix)
                && (url.length() == httpPrefix.length() || url.charAt(httpPrefix.length()) == '/')) {
            return "http://" + glHost + url.substring(httpPrefix.length());
        }
        return url;
    }

    static boolean shouldRewriteFitnessBaseUrl(String url, StackTraceElement[] stack, Set<String> discoverOwners) {
        if (url == null || discoverOwners == null || discoverOwners.isEmpty()) return false;
        if (url.equals(rewriteChinaFitnessHost(url))) return false;
        if (stack == null) return false;
        for (StackTraceElement frame : stack) {
            if (frame == null) continue;
            String cls = frame.getClassName();
            if (cls != null && discoverOwners.contains(cls)) {
                return true;
            }
        }
        return false;
    }

    static boolean isChinaWeRunCondition(String enumName) {
        return "CHINA_LEGAL_OR_NONE".equals(enumName) || "CHINA_APK".equals(enumName);
    }

    static boolean shouldPreserveChinaApkFlag(StackTraceElement[] stack, boolean chinaMapLocked) {
        if (!chinaMapLocked || stack == null) return false;
        for (StackTraceElement frame : stack) {
            if (frame == null) continue;
            String cls = frame.getClassName();
            if (cls == null) continue;
            for (String amapUi : AMAP_RESULT_UI_CLASSES) {
                if (cls.equals(amapUi)) return true;
            }
        }
        return false;
    }

    private static void clearDiscoverEtagCache(Context context) {
        if (context == null) return;
        try {
            context.getSharedPreferences(TEMP_PREF_MAIN, Context.MODE_PRIVATE)
                .edit().remove(KEY_DISCOVER_ETAG).apply();
            context.getSharedPreferences(TEMP_PREF_REMOTE, Context.MODE_PRIVATE)
                .edit().remove(KEY_DISCOVER_ETAG).apply();
        } catch (Throwable ignored) {
        }
    }

    private static void hookCountryLookup(WatchModule module, ClassLoader loader, Set<String> hooked) {
        Class<?> lookup = SamsungHealthDevMode.loadOrNull(loader, COUNTRY_LOOKUP);
        if (lookup != null) {
            hookIso2Getter(module, SamsungHealthDevMode.findMethod(lookup, "getAccountCountryCode", Context.class),
                hooked);
            hookIso2Getter(module, SamsungHealthDevMode.findMethod(lookup, "getCountryCode", Context.class), hooked);
            hookIso2Getter(module, SamsungHealthDevMode.findMethod(lookup, "getCountryIso"), hooked);
        }
        Class<?> accountLookup = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_COUNTRY_LOOKUP);
        if (accountLookup != null) {
            hookIso2Getter(module, SamsungHealthDevMode.findMethod(accountLookup, "getCountryCode", Context.class),
                hooked);
        }
    }

    private static void hookRecoverableAccountCountry(WatchModule module, ClassLoader loader, Set<String> hooked) {
        Class<?> recoverable = SamsungHealthDevMode.loadOrNull(loader, RECOVERABLE_ACCOUNT_OP);
        if (recoverable == null) return;
        for (Method method : recoverable.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (method.getReturnType() != String.class) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 1 && params[0] == Context.class) {
                hookIso2Getter(module, method, hooked);
            }
        }
    }

    private static boolean hookChinaFlag(WatchModule module, Method method, SharedPreferences prefs, Set<String> hooked) {
        if (method == null) return false;
        Class<?> ret = method.getReturnType();
        if (ret != boolean.class && ret != Boolean.class) return false;
        String key = methodKey(method);
        if (!hooked.add(key)) return false;
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> {
                if (!regionEnabled) return chain.proceed();
                if (activeCountry.isChina()) return Boolean.TRUE;
                if (chinaBuild && SamsungHealthChinaMap.isEnabled(prefs)
                        && shouldPreserveChinaApkFlag(Thread.currentThread().getStackTrace(), true)) {
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            });
        return true;
    }

    private static boolean hookIso2Getter(WatchModule module, Method method, Set<String> hooked) {
        if (method == null || method.getReturnType() != String.class) return false;
        String key = methodKey(method);
        if (!hooked.add(key)) return false;
        module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(chain -> regionEnabled ? activeCountry.iso2() : chain.proceed());
        return true;
    }

    private static String methodKey(Method method) {
        StringBuilder sb = new StringBuilder();
        sb.append(method.getDeclaringClass().getName()).append('#').append(method.getName()).append('(');
        for (Class<?> param : method.getParameterTypes()) {
            sb.append(param.getName()).append(',');
        }
        return sb.append(')').toString();
    }

    private static void clearCountryLookupCache(ClassLoader loader) {
        try {
            Class<?> lookup = SamsungHealthDevMode.loadOrNull(loader, COUNTRY_LOOKUP);
            if (lookup == null) return;
            Field field = lookup.getDeclaredField("sCountryCode");
            field.setAccessible(true);
            field.set(null, null);
        } catch (Throwable ignored) {
        }
    }

    private static void installSystemHooks(WatchModule module) {
        if (!systemHooksInstalled.compareAndSet(false, true)) return;
        WatchModule.safely("Samsung Health Locale region hooks", () -> {
            Method getCountry = Locale.class.getDeclaredMethod("getCountry");
            Method getIso3Country = Locale.class.getDeclaredMethod("getISO3Country");
            module.hook(getCountry)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.iso2() : chain.proceed());
            module.hook(getIso3Country)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.iso3() : chain.proceed());
        });
        WatchModule.safely("Samsung Health Telephony region hooks", () -> {
            Method simIso = TelephonyManager.class.getDeclaredMethod("getSimCountryIso");
            Method networkIso = TelephonyManager.class.getDeclaredMethod("getNetworkCountryIso");
            module.hook(simIso)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.iso2() : chain.proceed());
            module.hook(networkIso)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.iso2() : chain.proceed());
        });
    }

    private static void registerPreferenceListener(WatchModule module, ClassLoader loader, Context context,
                                                   SharedPreferences prefs) {
        if (prefs == null || prefListener != null) return;
        prefListener = (shared, key) -> {
            if (!Config.SHEALTH_REGION.equals(key) && !Config.SHEALTH_COUNTRY.equals(key)) return;
            refreshState(shared);
            if (regionEnabled) {
                installSystemHooks(module);
                clearCountryLookupCache(loader);
                writeFeaturePrefAsync(loader, context, activeCountry);
                if (!activeCountry.isChina()) {
                    clearDiscoverEtagCache(context);
                }
            }
        };
        try {
            prefs.registerOnSharedPreferenceChangeListener(prefListener);
        } catch (RuntimeException ignored) {
        }
    }

    private static void refreshState(SharedPreferences prefs) {
        try {
            regionEnabled = prefs != null && prefs.getBoolean(Config.SHEALTH_REGION, false);
            activeCountry = Country.from(prefs == null ? null : prefs.getString(Config.SHEALTH_COUNTRY, "KR"));
        } catch (RuntimeException ignored) {
            regionEnabled = false;
            activeCountry = Country.KR;
        }
    }

    static void applyFeaturePrefs(SharedPreferences pref, Country country) {
        pref.edit()
            .putString(KEY_CSC, country.csc())
            .putString(KEY_MCC, country.mcc())
            .putString(KEY_CSC_UPPER, country.csc())
            .putString(KEY_MCC_UPPER, country.mcc())
            .putString(KEY_SA_COUNTRY, country.iso2())
            .putString(KEY_SA_COUNTRY3, country.iso3())
            .apply();
    }

    private static void writeFeaturePrefAsync(ClassLoader loader, Context context, Country country) {
        if (context != null && tryWriteFeaturePref(context, country)) return;
        Thread worker = new Thread(() -> {
            for (int attempt = 0; attempt < 30; attempt++) {
                if (context != null && tryWriteFeaturePref(context, country)) return;
                try {
                    Class<?> holder = SamsungHealthDevMode.loadOrNull(loader, CONTEXT_HOLDER);
                    Method getContext = holder == null ? null : SamsungHealthDevMode.findMethod(holder, "getContext");
                    Object resolved = getContext == null ? null : getContext.invoke(null);
                    if (resolved instanceof Context ctx && tryWriteFeaturePref(ctx, country)) return;
                } catch (Throwable ignored) {
                }
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "WatchSync-SHealthRegionPref");
        worker.setDaemon(true);
        worker.start();
    }

    private static boolean tryWriteFeaturePref(Context context, Country country) {
        try {
            SharedPreferences pref = context.getSharedPreferences(FEATURE_LIST_PREF, Context.MODE_PRIVATE);
            applyFeaturePrefs(pref, country);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void logInfo(String msg) {
        try {
            Log.i(TAG, "[SHealthRegion] " + msg);
        } catch (Throwable ignored) {
        }
    }
}
