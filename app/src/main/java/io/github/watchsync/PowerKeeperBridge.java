package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Extends the original No restrictions policy for managed companion packages. */
final class PowerKeeperBridge {
    static void install(WatchModule module, ClassLoader loader, SharedPreferences settings)
            throws ReflectiveOperationException {
        Class<?> helper = Reflect.type(loader, "com.miui.powerkeeper.provider.UserConfigureHelper");
        var perPackage = Reflect.method(helper, "getUserConfigureHelperByPkg",
            Context.class, int.class, String.class);
        var getId = Reflect.method(helper, "getId");
        var getPolicy = Reflect.method(helper, "getBgControl");
        var setPolicy = Reflect.method(helper, "setBgControl", String.class);
        module.hook(perPackage).intercept(chain -> {
            Object original = chain.proceed();
            if (original != null && ((Integer) chain.getArg(1)) == 0) {
                Context context = (Context) chain.getArg(0);
                String pkg = (String) chain.getArg(2);
                WatchModule.safely("PowerKeeper package policy", () -> {
                    if (managed(settings).contains(pkg) && usable(context, pkg)
                            && PairingPolicy.mayApplyNativePolicy((Long) getId.invoke(original),
                                (String) getPolicy.invoke(original))) {
                        setPolicy.invoke(original, "noRestrict");
                    }
                });
            }
            return original;
        });
        module.hook(Reflect.method(helper, "getNoRestrictApps", Context.class)).intercept(chain -> {
            Object original = chain.proceed();
            Set<String> packages = managed(settings);
            if (packages.isEmpty()) return original;
            Context context = (Context) chain.getArg(0);
            List<String> extended = new ArrayList<>();
            if (original instanceof List<?> list) {
                for (Object item : list) if (item instanceof String pkg) extended.add(pkg);
            }
            int previousSize = extended.size();
            for (String pkg : packages) WatchModule.safely("PowerKeeper allowlist policy", () -> {
                if (extended.contains(pkg) || !usable(context, pkg)) return;
                Object policy = perPackage.invoke(null, context, 0, pkg);
                // The per-package hook only supplies this setting for entries without a vendor choice.
                if (policy != null && "noRestrict".equals(getPolicy.invoke(policy))) extended.add(pkg);
            });
            return extended.size() == previousSize ? original : extended;
        });
    }

    private static Set<String> managed(SharedPreferences prefs) {
        return prefs.getBoolean(PairingPolicy.NATIVE_POLICY, false)
            ? prefs.getStringSet(PairingPolicy.MANAGED, Set.of()) : Set.of();
    }

    private static boolean usable(Context context, String pkg) {
        if (PairingPolicy.role(pkg) == PairingPolicy.Role.OTHER) return false;
        var info = Config.info(context, pkg);
        return info != null && info.applicationInfo != null && info.applicationInfo.enabled
            && (info.applicationInfo.flags & ApplicationInfo.FLAG_STOPPED) == 0
            && PairingPolicy.signerAllowed(pkg, Config.fingerprint(info));
    }
}
