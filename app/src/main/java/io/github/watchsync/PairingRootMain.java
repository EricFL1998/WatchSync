package io.github.watchsync;

import android.content.ComponentName;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.app.AppOpsManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.json.JSONArray;
import org.json.JSONObject;

/** Small root entry point. Only recognized, release-signed companion packages are eligible. */
public final class PairingRootMain {
    static final String MARKER = "WATCHSYNC_PAIRING_RESULT ";
    private static final String BIND_NOTIFICATIONS = "android.permission.BIND_NOTIFICATION_LISTENER_SERVICE";
    private static final String POLICY_ACCESS = "android.permission.ACCESS_NOTIFICATION_POLICY";
    private static final String POWER_USER_TABLE = "content://com.miui.powerkeeper.configure/userTable";
    private static final List<String> MIUI_BG_PERMISSIONS = List.of(
        "PERM_ID_AUTOSTART",
        "PERM_ID_BACKGROUND_START_ACTIVITY",
        "PERM_ID_SHOW_WHEN_LOCKED",
        "PERM_ID_SYSTEMALERT"
    );
    private static final List<String> MIUI_BG_LAUNCH_APPOPS = List.of("10021", "10020");

    static List<String> miuiBackgroundPermissionFields() {
        return MIUI_BG_PERMISSIONS;
    }

    static List<String> miuiBackgroundLaunchAppOps() {
        return MIUI_BG_LAUNCH_APPOPS;
    }

    private final Context context;
    private final int user;
    private final String mode;
    private final boolean boot;
    private final Set<String> prior;
    private final Set<PairingPolicy.Access> access;
    private final PackageManager pm;
    private final android.content.ContentResolver systemResolver;
    private final boolean miui;

    private PairingRootMain(Context context, int user, String mode, Set<String> prior, Set<PairingPolicy.Access> access) {
        this.context = context;
        this.user = user;
        this.mode = mode;
        this.boot = "boot".equals(mode);
        this.prior = prior;
        this.access = access;
        pm = context.getPackageManager();
        systemResolver = systemResolver(context);
        miui = Config.signed(Config.info(context, PairingPolicy.SECURITY), Config.CLOCK_SIGNER);
    }


    private static android.content.ContentResolver systemResolver(Context fallback) {
        try {
            Class<?> thread = Class.forName("android.app.ActivityThread");
            Object current = Reflect.method(thread, "currentActivityThread").invoke(null);
            if (current == null) current = Reflect.method(thread, "systemMain").invoke(null);
            Context system = (Context) Reflect.method(thread, "getSystemContext").invoke(current);
            return system.getContentResolver();
        } catch (Exception e) {
            return fallback.getContentResolver();
        }
    }

    public static void main(String[] args) {
        try {
            if (Process.myUid() != 0 || args.length < 2) throw new SecurityException();
            int user = Integer.parseInt(args[1]);
            if (user < 0 || user > 9999) throw new IllegalArgumentException();
            String mode = args[0];
            boolean boot = "boot".equals(mode);
            if (!boot && !"prepare".equals(mode) && !"keepalive".equals(mode)) throw new IllegalArgumentException();
            Set<String> prior = new HashSet<>();
            var access = EnumSet.noneOf(PairingPolicy.Access.class);
            for (int index = 2; index < args.length; index++) {
                if (boot) {
                    if (PairingPolicy.role(args[index]) != PairingPolicy.Role.OTHER) prior.add(args[index]);
                } else if (!"keepalive".equals(mode)) {
                    access.add(PairingPolicy.Access.valueOf(args[index]));
                }
            }
            JSONObject result = new PairingRootMain(userContext(user), user, mode, prior, access).run();
            System.out.println(MARKER + result);
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.out.println(MARKER + "{\"problem\":\"system_unavailable\"}");
        }
        System.exit(0);
    }

    static void ensureMainLooper(Supplier<Object> currentLooper, Runnable prepareLooper) {
        if (currentLooper.get() == null) {
            prepareLooper.run();
        }
    }

    private static Context userContext(int user) throws Exception {
        ensureMainLooper(Looper::getMainLooper, Looper::prepareMainLooper);
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = Reflect.method(thread, "systemMain").invoke(null);
        Context system = (Context) Reflect.method(thread, "getSystemContext").invoke(main);
        UserHandle handle = UserHandle.getUserHandleForUid(Math.multiplyExact(user, 100_000));
        return (Context) Reflect.invoke(system, "createContextAsUser", new Class<?>[]{UserHandle.class, int.class}, handle, 0);
    }

    private JSONObject run() throws Exception {
        if ("keepalive".equals(mode)) return runKeepalive();
        List<PackageInfo> candidates = pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES
                | PackageManager.GET_PERMISSIONS | PackageManager.GET_SERVICES)
            .stream().filter(info -> PairingPolicy.role(info.packageName) != PairingPolicy.Role.OTHER)
            .sorted(Comparator.comparing(info -> info.packageName)).collect(Collectors.toList());
        List<PackageInfo> managers = candidates.stream().filter(info ->
            PairingPolicy.role(info.packageName) == PairingPolicy.Role.MANAGER && usable(info)).collect(Collectors.toList());
        String manager = boot ? null : selectManager(managers);
        JSONArray result = new JSONArray();
        Set<String> seen = new HashSet<>();
        for (PackageInfo info : candidates) {
            String pkg = info.packageName;
            if (boot && !prior.contains(pkg)) continue;
            seen.add(pkg);
            if (!usable(info)) {
                result.put(new JSONObject().put("package", pkg).put("state", "untrusted"));
                continue;
            }
            if (!boot && PairingPolicy.role(pkg) == PairingPolicy.Role.MANAGER && !pkg.equals(manager)) {
                result.put(new JSONObject().put("package", pkg).put("state", "inactive_manager"));
                continue;
            }
            try {
                result.put(prepare(info));
            } catch (RuntimeException e) {
                result.put(new JSONObject().put("package", pkg).put("state", "failed"));
            }
        }
        if (boot) {
            for (String pkg : prior.stream().sorted().collect(Collectors.toList())) {
                if (!seen.contains(pkg)) result.put(new JSONObject().put("package", pkg).put("state", "missing"));
            }
        }
        PackageInfo routines = null;
        try {
            routines = pm.getPackageInfo(PairingPolicy.ROUTINES,
                PackageManager.GET_PERMISSIONS | PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        if (routines != null && routines.applicationInfo != null && routines.applicationInfo.enabled
                && (!boot || prior.contains(PairingPolicy.ROUTINES))) {
            try {
                applyBackgroundKeepalive(PairingPolicy.ROUTINES);
                PowerManager power = context.getSystemService(PowerManager.class);
                boolean battery = power != null && power.isIgnoringBatteryOptimizations(PairingPolicy.ROUTINES);
                boolean nativeBattery = miui && hasNoRestrictions(PairingPolicy.ROUTINES);
                boolean autostart = miui && !boot && requestMiuiPermissions(PairingPolicy.ROUTINES);
                result.put(new JSONObject().put("package", PairingPolicy.ROUTINES).put("state", "prepared")
                    .put("background", true).put("battery", battery)
                    .put("nativeBattery", nativeBattery).put("autostart", autostart));
                seen.add(PairingPolicy.ROUTINES);
            } catch (RuntimeException e) {
                result.put(new JSONObject().put("package", PairingPolicy.ROUTINES).put("state", "failed"));
            }
        }
        boolean selfAutostart = false;
        boolean hasPrepared = false;
        for (int i = 0; i < result.length(); i++) {
            if ("prepared".equals(result.getJSONObject(i).optString("state"))) {
                hasPrepared = true;
                break;
            }
        }
        if (hasPrepared) {
            applyBackgroundKeepalive(BuildConfig.APPLICATION_ID);
            if (miui && !boot) {
                selfAutostart = requestMiuiPermissions(BuildConfig.APPLICATION_ID);
            }
        }
        return new JSONObject().put("rows", result).put("miui", miui)
            .put("selfAutostart", selfAutostart).put("manager", manager == null ? "" : manager)
            .put("checkedAt", System.currentTimeMillis());
    }

    private boolean usable(PackageInfo info) {
        return info.applicationInfo != null && info.applicationInfo.enabled
            && PairingPolicy.signerAllowed(info.packageName, Config.fingerprint(info));
    }

    private String selectManager(List<PackageInfo> managers) {
        if (managers.size() == 1) return managers.get(0).packageName;
        List<String> running = new ArrayList<>();
        for (PackageInfo manager : managers) {
            if (command("/system/bin/pidof", manager.packageName)) running.add(manager.packageName);
        }
        return running.size() == 1 ? running.get(0) : null;
    }

    private JSONObject prepare(PackageInfo info) throws Exception {
        String pkg = info.packageName;
        boolean stopped = (info.applicationInfo.flags & ApplicationInfo.FLAG_STOPPED) != 0;
        if (boot && stopped) return new JSONObject().put("package", pkg).put("state", "stopped");
        var declared = new ArrayList<String>();
        if (info.requestedPermissions != null) declared.addAll(Arrays.asList(info.requestedPermissions));
        String coarse = "android.permission.ACCESS_COARSE_LOCATION";
        if (declared.remove(coarse)) declared.add(0, coarse);
        int granted = 0;
        JSONArray denied = new JSONArray();
        int listenersRequested = 0;
        int listenersFailed = 0;
        if (!boot) {
            Set<PairingPolicy.Access> selected = PairingPolicy.role(pkg) == PairingPolicy.Role.MANAGER
                ? access : Set.of();
            for (String permission : declared) {
                if (!PairingPolicy.permissionAllowed(PairingPolicy.role(pkg), permission, selected)
                        || !isRuntimePermission(permission)) continue;
                if (pm.checkPermission(permission, pkg) != PackageManager.PERMISSION_GRANTED) {
                    command("/system/bin/pm", "grant", "--user", Integer.toString(user), pkg, permission);
                }
                if (pm.checkPermission(permission, pkg) == PackageManager.PERMISSION_GRANTED) granted++;
                else denied.put(permission);
            }
            prepareSpecialAccess(pkg, declared, selected, denied);
        }
        boolean locked = applyBackgroundKeepalive(pkg);
        if (PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.role(pkg))) {
            applyBackgroundLaunchAccess(pkg);
        }
        if (boot) {
            for (ComponentName listener : notificationServices(pkg)) {
                if (!listenerApproved(listener)) continue;
                try {
                    NotificationListenerService.requestRebind(listener);
                    listenersRequested++;
                } catch (RuntimeException e) {
                    listenersFailed++;
                }
            }
        }
        PowerManager power = context.getSystemService(PowerManager.class);
        boolean battery = power != null && power.isIgnoringBatteryOptimizations(pkg);
        boolean nativeBattery = miui && hasNoRestrictions(pkg);
        boolean autostart = miui && !boot && requestMiuiPermissions(pkg);
        return new JSONObject().put("package", pkg).put("state", "prepared").put("granted", granted)
            .put("denied", denied).put("background", backgroundAllowed(info))
            .put("backgroundLaunch", backgroundLaunchAllowed(info)).put("battery", battery)
            .put("nativeBattery", nativeBattery).put("locked", locked).put("autostart", autostart)
            .put("listenersRequested", listenersRequested).put("listenersFailed", listenersFailed).put("stopped", stopped);
    }

    private JSONObject runKeepalive() throws Exception {
        JSONArray rows = new JSONArray();
        for (PackageInfo info : pm.getInstalledPackages(PackageManager.GET_SIGNING_CERTIFICATES)) {
            String pkg = info.packageName;
            if (!WatchPlugins.isManager(pkg) || !usable(info)) continue;
            try {
                boolean stopped = (info.applicationInfo.flags & ApplicationInfo.FLAG_STOPPED) != 0;
                boolean locked = applyBackgroundKeepalive(pkg);
                int rebound = 0;
                for (ComponentName listener : notificationServices(pkg)) {
                    if (!listenerApproved(listener)) continue;
                    try {
                        NotificationListenerService.requestRebind(listener);
                        rebound++;
                    } catch (RuntimeException ignored) { }
                }
                boolean nativeBattery = miui && hasNoRestrictions(pkg);
                boolean milletListed = inMilletNoRestrict(pkg);
                rows.put(new JSONObject().put("package", pkg).put("state", "prepared")
                    .put("nativeBattery", nativeBattery).put("milletListed", milletListed)
                    .put("noFreeze", nativeBattery || milletListed)
                    .put("locked", locked).put("listenersRebound", rebound).put("stopped", stopped));
            } catch (Exception e) {
                e.printStackTrace(System.err);
                rows.put(new JSONObject().put("package", pkg).put("state", "failed")
                    .put("error", e.getClass().getSimpleName() + ": " + e.getMessage()));
            }
        }
        return new JSONObject().put("rows", rows).put("miui", miui).put("mode", mode)
            .put("checkedAt", System.currentTimeMillis());
    }

    private boolean inMilletNoRestrict(String pkg) {
        try {
            String current = commandOutput("/system/bin/settings", "get", "system", "MILLET_NO_RESTRICT_APP");
            if (current == null || "null".equals(current)) return false;
            for (String part : current.split(",")) {
                if (pkg.equals(part.trim())) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private boolean applyBackgroundKeepalive(String pkg) {
        String id = Integer.toString(user);
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg,
            "RUN_ANY_IN_BACKGROUND", "allow");
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg,
            "RUN_IN_BACKGROUND", "allow");
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg,
            "START_FOREGROUND", "allow");
        command("/system/bin/cmd", "usagestats", "set-standby-bucket", "--user", id, pkg, "active");
        if (user == 0) command("/system/bin/cmd", "deviceidle", "whitelist", "+" + pkg);
        if (!miui) return false;
        ensureNoRestrictions(pkg);
        return lockInMemory(pkg);
    }

    private void applyBackgroundLaunchAccess(String pkg) {
        String id = Integer.toString(user);
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg, "SYSTEM_ALERT_WINDOW", "allow");
        if (miui) {
            for (String op : MIUI_BG_LAUNCH_APPOPS) {
                command("/system/bin/cmd", "appops", "set", "--user", id, pkg, op, "allow");
            }
        }
        List<String> domains = PairingPolicy.appLinkDomains(pkg);
        if (!domains.isEmpty()) {
            command("/system/bin/pm", "set-app-links-allowed", "--user", id, "--package", pkg, "true");
            var approve = new ArrayList<String>();
            approve.add("/system/bin/pm");
            approve.add("set-app-links");
            approve.add("--package");
            approve.add(pkg);
            approve.add("1");
            approve.addAll(domains);
            command(approve.toArray(new String[0]));
            var select = new ArrayList<String>();
            select.add("/system/bin/pm");
            select.add("set-app-links-user-selection");
            select.add("--user");
            select.add(id);
            select.add("--package");
            select.add(pkg);
            select.add("true");
            select.addAll(domains);
            command(select.toArray(new String[0]));
        }
    }

    private boolean backgroundLaunchAllowed(PackageInfo info) {
        try {
            AppOpsManager ops = context.getSystemService(AppOpsManager.class);
            if (ops == null || ops.unsafeCheckOpNoThrow("android:system_alert_window", info.applicationInfo.uid,
                    info.packageName) != AppOpsManager.MODE_ALLOWED) {
                return false;
            }
            if (miui) {
                try {
                    var checkOp = AppOpsManager.class.getMethod("checkOpNoThrow", int.class, int.class, String.class);
                    for (String op : MIUI_BG_LAUNCH_APPOPS) {
                        Object mode = checkOp.invoke(ops, Integer.parseInt(op), info.applicationInfo.uid, info.packageName);
                        if (!(mode instanceof Integer) || (Integer) mode != AppOpsManager.MODE_ALLOWED) {
                            return false;
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException ignored) { }
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean backgroundAllowed(PackageInfo info) {
        try {
            AppOpsManager ops = context.getSystemService(AppOpsManager.class);
            return ops != null && ops.unsafeCheckOpNoThrow("android:run_any_in_background", info.applicationInfo.uid,
                info.packageName) == AppOpsManager.MODE_ALLOWED
                && ops.unsafeCheckOpNoThrow("android:run_in_background", info.applicationInfo.uid,
                    info.packageName) == AppOpsManager.MODE_ALLOWED;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean isRuntimePermission(String name) {
        try { return pm.getPermissionInfo(name, 0).getProtection() == PermissionInfo.PROTECTION_DANGEROUS; }
        catch (PackageManager.NameNotFoundException ignored) { return false; }
    }

    static final String RESTRICTED_MESSAGES_OP = "READ_RESTRICTED_MESSAGES";

    static boolean shouldAllowRestrictedSmsOp(Set<PairingPolicy.Access> selected, boolean miui) {
        return miui && selected != null && selected.contains(PairingPolicy.Access.SMS);
    }

    private void prepareSpecialAccess(String pkg, List<String> declared, Set<PairingPolicy.Access> selected,
            JSONArray denied) {
        String id = Integer.toString(user);
        if (shouldAllowRestrictedSmsOp(selected, miui)) {
            command("/system/bin/cmd", "appops", "set", "--user", id, pkg, RESTRICTED_MESSAGES_OP, "allow");
        }
        if (selected.contains(PairingPolicy.Access.NOTIFICATION_LISTENER)) {
            List<ComponentName> listeners = notificationServices(pkg);
            if (listeners.isEmpty()) denied.put(BIND_NOTIFICATIONS);
            for (ComponentName component : listeners) {
                if (!listenerApproved(component)) {
                    command("/system/bin/cmd", "notification", "allow_listener", component.flattenToString(), id);
                    if (!listenerApproved(component)) denied.put(BIND_NOTIFICATIONS);
                }
            }
        }
        if (selected.contains(PairingPolicy.Access.DND) && declared.contains(POLICY_ACCESS)
                && !command("/system/bin/cmd", "notification", "allow_dnd", pkg, id)) {
            denied.put(POLICY_ACCESS);
        }
    }

    private List<ComponentName> notificationServices(String pkg) {
        var intent = new Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(pkg);
        List<ComponentName> result = new ArrayList<>();
        for (var match : pm.queryIntentServices(intent, 0)) {
            ServiceInfo service = match.serviceInfo;
            if (service != null && BIND_NOTIFICATIONS.equals(service.permission)
                    && pkg.equals(service.packageName) && service.enabled) {
                result.add(new ComponentName(pkg, service.name));
            }
        }
        return result;
    }

    private boolean listenerApproved(ComponentName component) {
        String listeners = commandOutput("/system/bin/settings", "get", "secure", "enabled_notification_listeners");
        if (listeners == null || "null".equals(listeners)) return false;
        if (listeners == null) return false;
        var enabled = Arrays.asList(listeners.split(":"));
        return enabled.contains(component.flattenToString()) || enabled.contains(component.flattenToShortString());
    }

    private boolean hasSignedPowerKeeper() {
        return Config.signed(Config.info(context, PairingPolicy.POWERKEEPER), Config.CLOCK_SIGNER);
    }

    private void ensureNoRestrictions(String pkg) {
        if (!hasSignedPowerKeeper()) return;
        String now = Long.toString(System.currentTimeMillis());
        String where = "userId=" + user + " AND pkgName='" + pkg + "'";
        command("/system/bin/content", "update", "--uri", POWER_USER_TABLE,
            "--bind", "bgControl:s:noRestrict", "--bind", "lastConfigured:l:" + now, "--where", where);
        if (hasNoRestrictions(pkg)) return;
        command("/system/bin/content", "insert", "--uri", POWER_USER_TABLE,
            "--bind", "userId:i:" + user, "--bind", "pkgName:s:" + pkg,
            "--bind", "bgControl:s:noRestrict", "--bind", "lastConfigured:l:" + now);
        if (!hasNoRestrictions(pkg)) ensureMilletFallback(pkg);
    }

    private void ensureMilletFallback(String pkg) {
        try {
            String current = commandOutput("/system/bin/settings", "get", "system", "MILLET_NO_RESTRICT_APP");
            Set<String> entries = new java.util.LinkedHashSet<>();
            if (current != null && !"null".equals(current)) {
                for (String part : current.split(",")) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) entries.add(trimmed);
                }
            }
            if (entries.contains(pkg)) return;
            entries.add(pkg);
            command("/system/bin/settings", "put", "system", "MILLET_NO_RESTRICT_APP", String.join(", ", entries));
        } catch (Exception ignored) { }
    }

    private boolean hasNoRestrictions(String pkg) {
        if (!hasSignedPowerKeeper()) return false;
        String out = commandOutput("/system/bin/content", "query", "--uri", POWER_USER_TABLE,
            "--projection", "bgControl", "--where", "userId=" + user + " AND pkgName='" + pkg + "'");
        return out != null && out.contains("bgControl=noRestrict");
    }

    private static String commandOutput(String... args) {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder(args).redirectErrorStream(true).start();
            String text = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? text : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean lockInMemory(String pkg) {
        try {
            Class<?> manager = Class.forName("miui.process.ProcessManager");
            var method = manager.getMethod("updateApplicationLockedState", String.class, int.class, boolean.class);
            method.invoke(null, pkg, user, true);
            return true;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return false;
        }
    }

    private boolean requestMiuiPermissions(String pkg) {
        boolean autostartGranted = false;
        try {
            Context security = context.createPackageContext(PairingPolicy.SECURITY,
                Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            Class<?> type = Class.forName("com.miui.permission.PermissionManager", true, security.getClassLoader());
            Uri authority = Uri.parse("content://" + user + "@com.lbe.security.miui.permmgr");
            for (String fieldName : MIUI_BG_PERMISSIONS) {
                try {
                    long permission = type.getField(fieldName).getLong(null);
                    var request = new Bundle();
                    request.putLong("extra_permission", permission);
                    request.putInt("extra_action", 3);
                    request.putStringArray("extra_package", new String[]{pkg});
                    request.putInt("extra_flags", 0);
                    request.putInt("extra_user_id", user);
                    systemResolver.call(authority, "6", null, request);
                    if ("PERM_ID_AUTOSTART".equals(fieldName)) autostartGranted = true;
                } catch (ReflectiveOperationException | RuntimeException ignored) { }
            }
        } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException ignored) { }
        return autostartGranted;
    }

    private static boolean command(String... args) {
        try {
            java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true)
                .redirectOutput(new File("/dev/null")).start();
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (Exception ignored) { return false; }
    }
}
