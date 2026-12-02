package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.telephony.TelephonyManager;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** Region spoofing hooks adapted from SHealth Tweak (MIT). */
final class SamsungHealthRegion {
    private static final String FEATURE_MANAGER = "com.samsung.android.app.shealth.config.FeatureManager";
    private static final String ACCOUNT_OPERATION = "com.samsung.android.sdk.healthdata.privileged.AccountOperation";
    private static final String ACCOUNT_UTIL = "com.samsung.android.sdk.healthdata.privileged.util.AccountUtil";
    private static final String CONTEXT_HOLDER = "com.samsung.android.app.shealth.app.helper.ContextHolder";
    private static final String FEATURE_LIST_PREF = "final_feature_list_pref";

    static final String KEY_CSC = "Common_csc";
    static final String KEY_MCC = "Common_mcc";
    static final String KEY_CSC_UPPER = "COMMON_CSC";
    static final String KEY_MCC_UPPER = "COMMON_MCC";
    static final String KEY_SA_COUNTRY = "samsung_account_country_code";
    static final String KEY_SA_COUNTRY3 = "samsung_account_three_digit_country_code";

    private static volatile boolean regionEnabled;
    private static volatile Country activeCountry = Country.KR;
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

        Class<?> regionGate = SamsungHealthDevMode.loadOrNull(loader, "kq3");
        Method gateMethod = regionGate == null ? null : SamsungHealthDevMode.findMethod(regionGate, "a", Context.class);
        if (gateMethod != null && gateMethod.getReturnType() == String.class) {
            module.hook(gateMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.iso2() : chain.proceed());
        }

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
        Method isChina = accountUtil == null ? null : SamsungHealthDevMode.findBooleanMethod(accountUtil, "isChina");
        if (isChina != null) {
            module.hook(isChina)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? activeCountry.isChina() : chain.proceed());
        }

        Class<?> accountOperation = SamsungHealthDevMode.loadOrNull(loader, ACCOUNT_OPERATION);
        Method chinaConsent = accountOperation == null ? null
            : SamsungHealthDevMode.findMethod(accountOperation, "isChinaConsentGranted", Context.class);
        if (chinaConsent != null) {
            module.hook(chinaConsent)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> regionEnabled ? true : chain.proceed());
        }

        if (regionEnabled) {
            writeFeaturePrefAsync(loader, context, activeCountry);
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
                writeFeaturePrefAsync(loader, context, activeCountry);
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
}
