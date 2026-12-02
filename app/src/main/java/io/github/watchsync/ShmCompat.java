package io.github.watchsync;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.telephony.TelephonyManager;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** API 102 port of the package-scoped behavior in SHM Unlocker 1.1.0. */
final class ShmCompat {
    private static final String MODEL = "SM-S928B";
    private static final Map<String, String> PROPERTIES = Map.ofEntries(
        Map.entry("ro.csc.countryiso_code", "SG"), Map.entry("ro.csc.sales_code", "XSP"),
        Map.entry("ro.product.manufacturer", "samsung"), Map.entry("ro.product.system.manufacturer", "samsung"),
        Map.entry("ro.product.vendor.manufacturer", "samsung"), Map.entry("ro.product.brand", "samsung"),
        Map.entry("ro.product.system.brand", "samsung"), Map.entry("ro.product.vendor.brand", "samsung"),
        Map.entry("ro.product.model", MODEL), Map.entry("ro.product.system.model", MODEL),
        Map.entry("ro.build.tags", "release-keys"));
    private static final Set<String> ROOT_FILES = Set.of("su", "busybox", "daemonsu", "magisk",
        "magiskpolicy", "ksud", "apd", "supolicy", "Superuser.apk", ".installed_su_daemon");
    private static final Set<String> ROOT_PACKAGES = Set.of("me.weishu.kernelsu", "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk", "io.github.huskydg.magisk", "me.bmax.apatch", "com.sukisu.ultra",
        "org.lsposed.manager", "org.lsposed.lspatch", "de.robv.android.xposed.installer", "eu.chainfire.supersu",
        "com.noshufou.android.su", "com.koushikdutta.superuser", "com.thirdparty.superuser",
        "com.yellowes.su", "com.zachspong.temprootremovejb", "com.ramdroid.appquarantine",
        "com.devadvance.rootcloak", "com.devadvance.rootcloak2", "com.formyhm.hideroot",
        "com.alex.hidemyroot", "com.amphoras.hidemyrootPremium", "rikka.shizuku", "moe.shizuku.privileged.api");
    private static final Set<String> REFRESHED = ConcurrentHashMap.newKeySet();

    static void installPhone(WatchModule module, ClassLoader loader) {
        Map.of("BRAND", "samsung", "MANUFACTURER", "samsung", "MODEL", MODEL,
            "DEVICE", "e3q", "PRODUCT", "e3qxxx", "TAGS", "release-keys").forEach((field, value) ->
            WatchModule.safely("SHM Build." + field,
                () -> Reflect.field(Build.class, field).set(null, value)));
        WatchModule.safely("SHM regional properties", () -> {
            Class<?> props = Reflect.type(loader, "android.os.SystemProperties");
            for (Method method : props.getDeclaredMethods()) {
                if (!method.getName().equals("get") || method.getReturnType() != String.class
                        || method.getParameterCount() < 1 || method.getParameterTypes()[0] != String.class) continue;
                module.hook(method).intercept(chain -> {
                    String replacement = PROPERTIES.get((String) chain.getArg(0));
                    return replacement != null ? replacement : chain.proceed();
                });
            }
        });
        for (Method method : TelephonyManager.class.getDeclaredMethods()) {
            String name = method.getName();
            Object value = switch (name) {
                case "getNetworkCountryIso", "getSimCountryIso" -> "sg";
                case "getSimState" -> 5;
                case "getSimOperator" -> "52501";
                default -> null;
            };
            if (value != null && method.getParameterCount() <= 1) {
                WatchModule.safely("SHM " + name, () -> module.hook(method).intercept(chain -> value));
            }
        }
        WatchModule.safely("SHM app-local file checks", () ->
            module.hook(File.class.getMethod("exists")).intercept(chain ->
                ROOT_FILES.contains(((File) chain.getThisObject()).getName()) ? false : chain.proceed()));
        WatchModule.safely("SHM app-local command checks", () ->
            module.hook(Runtime.class.getMethod("exec", String[].class)).intercept(chain -> {
                String[] args = (String[]) chain.getArg(0);
                if (args != null && args.length >= 2 && args[0] != null
                        && args[0].endsWith("which") && "su".equals(args[1])) {
                    throw new IOException("Permission denied");
                }
                return chain.proceed();
            }));
        WatchModule.safely("SHM app-local package checks", () -> {
            Class<?> manager = Reflect.type(loader, "android.app.ApplicationPackageManager");
            for (Method method : manager.getDeclaredMethods()) {
                if (!method.getName().equals("getPackageInfo") || method.getParameterCount() != 2
                        || method.getParameterTypes()[0] != String.class) continue;
                module.hook(method).intercept(chain -> {
                    String pkg = (String) chain.getArg(0);
                    if (pkg != null && ROOT_PACKAGES.contains(pkg)) throw new PackageManager.NameNotFoundException(pkg);
                    return chain.proceed();
                });
            }
        });
    }

    @SuppressWarnings("unchecked")
    static void installPlugin(WatchModule module, ClassLoader loader) {
        WatchModule.safely("SHM watch capability vendor", () -> {
            Class<?> message = Reflect.type(loader,
                "com.samsung.android.companionservice.capability.CapabilityExchangeMessage");
            var constructor = message.getDeclaredConstructor(Context.class, String.class);
            module.hook(constructor).intercept(chain -> {
                Object result = chain.proceed();
                WatchModule.safely("SHM capability record", () -> {
                    Object data = Reflect.invoke(chain.getThisObject(), "getData", new Class<?>[0]);
                    if (data instanceof Map<?, ?> map) ((Map<Object, Object>) map).put("vender", "samsung");
                });
                return result;
            });
        });
        WatchModule.safely("SHM watch capability refresh", () -> {
            Class<?> companion = Reflect.type(loader, "com.samsung.android.companionservice.service.CapabilityCompanion");
            Class<?> watch = Reflect.type(loader, "com.google.android.libraries.wear.companion.watch.Watch");
            Class<?> state = Reflect.type(loader, "com.google.android.libraries.wear.companion.watch.ConnectionState");
            module.hook(Reflect.method(companion, "onConnectionStateChanged", watch, state)).intercept(chain -> {
                Object result = chain.proceed();
                WatchModule.safely("SHM refresh companion capability", () -> {
                    Object connection = chain.getArg(1);
                    if (connection == null || !Boolean.TRUE.equals(Reflect.invoke(connection,
                            "isConnected", new Class<?>[0]))) return;
                    Object instance = chain.getThisObject();
                    String address = (String) Reflect.get(instance, "mLastestConnectedBtAddr");
                    if (address != null && !address.isEmpty() && REFRESHED.add(address)) {
                        Reflect.invoke(instance, "requestCapabilityExchange", new Class<?>[]{String.class}, address);
                    }
                });
                return result;
            });
        });
    }
}
