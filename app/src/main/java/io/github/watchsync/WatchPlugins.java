package io.github.watchsync;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class WatchPlugins {
    static final String WATCH4 = "com.samsung.android.waterplugin";
    static final String WATCH5 = "com.samsung.android.heartplugin";
    static final String WATCH6 = "com.samsung.wearable.watch6plugin";
    static final String WATCH7 = "com.samsung.wearable.watch7plugin";
    static final String UNIFIED = "com.samsung.wearable.watchuniteplugin";
    private static final Pattern SERIES = Pattern.compile("com\\.samsung\\.wearable\\.watch(\\d{1,2}|ultra)plugin");

    private WatchPlugins() { }

    static boolean isManager(String pkg) {
        return pkg != null && (WATCH4.equals(pkg) || WATCH5.equals(pkg) || UNIFIED.equals(pkg)
            || SERIES.matcher(pkg).matches());
    }

    static String choose(Set<String> installed, Set<String> scope) {
        if (installed == null) return null;
        List<String> ordered = installed.stream().filter(WatchPlugins::isManager)
            .sorted(Comparator.comparingInt(WatchPlugins::generation).reversed()
                .thenComparing(Comparator.naturalOrder()))
            .collect(java.util.stream.Collectors.toList());
        if (scope != null) {
            for (String pkg : ordered) if (scope.contains(pkg)) return pkg;
        }
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    static String active(Context context, Set<String> scope) {
        return choose(new HashSet<>(installedManagers(context)), scope);
    }

    static List<String> installedManagers(Context context) {
        if (context == null) return List.of();
        PackageManager manager = context.getPackageManager();
        List<String> found = new ArrayList<>();
        for (PackageInfo info : manager.getInstalledPackages(0)) {
            String pkg = info.packageName;
            if (!isManager(pkg) || info.applicationInfo == null || !info.applicationInfo.enabled) continue;
            if (Config.trustedForSync(Config.info(context, pkg), pkg)) found.add(pkg);
        }
        found.sort(Comparator.comparingInt(WatchPlugins::generation).reversed()
            .thenComparing(Comparator.naturalOrder()));
        return List.copyOf(found);
    }

    private static int generation(String pkg) {
        if (WATCH4.equals(pkg)) return 4;
        if (WATCH5.equals(pkg)) return 5;
        if (UNIFIED.equals(pkg)) return 0;
        Matcher series = SERIES.matcher(pkg);
        if (!series.matches()) return -1;
        return "ultra".equals(series.group(1)) ? 7 : Integer.parseInt(series.group(1));
    }
}
