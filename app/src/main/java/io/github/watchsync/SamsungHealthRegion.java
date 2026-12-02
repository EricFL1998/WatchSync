package io.github.watchsync;

import android.content.SharedPreferences;

/** Local feature-region read overrides adapted from SHealth Tweak (MIT). */
final class SamsungHealthRegion {
    enum Country {
        KR("450"), CN("460"), JP("440"), TW("466"), HK("454"), US("310"),
        GB("234"), DE("262"), FR("208"), IN("404"), SG("525"), AU("505");

        private final String mcc;

        Country(String mcc) { this.mcc = mcc; }

        static Country from(String code) {
            for (Country country : values()) {
                if (country.name().equals(code)) return country;
            }
            return KR;
        }

        String valueFor(String key) {
            if ("Common_csc".equals(key) || "COMMON_CSC".equals(key)) return name();
            if ("Common_mcc".equals(key) || "COMMON_MCC".equals(key)) return mcc;
            return null;
        }
    }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs) throws Exception {
        var manager = Reflect.type(loader, "com.samsung.android.app.shealth.config.FeatureManager");
        module.hook(Reflect.method(manager, "getStringValue", String.class)).intercept(chain -> {
            if (prefs.getBoolean(Config.SHEALTH_REGION, false)) {
                Country country = Country.from(prefs.getString(Config.SHEALTH_COUNTRY, "KR"));
                String value = country.valueFor((String) chain.getArg(0));
                if (value != null) return value;
            }
            return chain.proceed();
        });
    }
}
