package io.github.watchsync;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.app.AppOpsManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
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
    private static final String POWER_USER_TABLE = "content://0@com.miui.powerkeeper.configure/userTable";

    private final Context context;
    private final int user;
    private final boolean boot;
    private final Set<String> prior;
    private final Set<PairingPolicy.Access> access;
    private final PackageManager pm;
    private final boolean miui;

    private PairingRootMain(Context context, int user, boolean boot, Set<String> prior, Set<PairingPolicy.Access> access) {
        this.context = context;
        this.user = user;
        this.boot = boot;
        this.prior = prior;
        this.access = access;
        pm = context.getPackageManager();
        miui = Config.signed(Config.info(context, PairingPolicy.SECURITY), Config.CLOCK_SIGNER);
    }

    public static void main(String[] args) {
        try {
            if (Process.myUid() != 0 || args.length < 2) throw new SecurityException();
            int user = Integer.parseInt(args[1]);
            if (user < 0 || user > 9999) throw new IllegalArgumentException();
            boolean boot = "boot".equals(args[0]);
            if (!boot && !"prepare".equals(args[0])) throw new IllegalArgumentException();
            Set<String> prior = new HashSet<>();
            var access = EnumSet.noneOf(PairingPolicy.Access.class);
            for (int index = 2; index < args.length; index++) {
                if (boot) {
                    if (PairingPolicy.role(args[index]) != PairingPolicy.Role.OTHER) prior.add(args[index]);
                } else {
                    access.add(PairingPolicy.Access.valueOf(args[index]));
                }
            }
            JSONObject result = new PairingRootMain(userContext(user), user, boot, prior, access).run();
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
        boolean selfAutostart = false;
        if (miui && !boot) {
            for (int i = 0; i < result.length(); i++) {
                if ("prepared".equals(result.getJSONObject(i).optString("state"))) {
                    selfAutostart = requestAutostart(BuildConfig.APPLICATION_ID);
                    break;
                }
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
            Set<PairingPolicy.Access> selected = Config.trustedForSync(info, Config.WATCH) ? access : Set.of();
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
        String id = Integer.toString(user);
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg,
            "RUN_ANY_IN_BACKGROUND", "allow");
        command("/system/bin/cmd", "appops", "set", "--user", id, pkg,
            "RUN_IN_BACKGROUND", "allow");
        if (user == 0) command("/system/bin/cmd", "deviceidle", "whitelist", "+" + pkg);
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
        boolean autostart = miui && !boot && requestAutostart(pkg);
        return new JSONObject().put("package", pkg).put("state", "prepared").put("granted", granted)
            .put("denied", denied).put("background", backgroundAllowed(info)).put("battery", battery)
            .put("nativeBattery", nativeBattery).put("autostart", autostart)
            .put("listenersRequested", listenersRequested).put("listenersFailed", listenersFailed).put("stopped", stopped);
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

    private void prepareSpecialAccess(String pkg, List<String> declared, Set<PairingPolicy.Access> selected,
            JSONArray denied) {
        String id = Integer.toString(user);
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
        String listeners = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        if (listeners == null) return false;
        var enabled = Arrays.asList(listeners.split(":"));
        return enabled.contains(component.flattenToString()) || enabled.contains(component.flattenToShortString());
    }

    private boolean hasNoRestrictions(String pkg) {
        if (!Config.powerKeeperSupported(Config.info(context, PairingPolicy.POWERKEEPER))) return false;
        try {
            Uri uri = Uri.parse(POWER_USER_TABLE);
            var resolver = context.getContentResolver();
            String selection = "userId = ? AND pkgName = ?";
            String[] args = {Integer.toString(user), pkg};
            try (var cursor = resolver.query(uri, new String[]{"bgControl"}, selection, args, null)) {
                return cursor != null && cursor.moveToFirst() && "noRestrict".equals(cursor.getString(0));
            }
        } catch (Exception ignored) { return false; }
    }

    private boolean requestAutostart(String pkg) {
        try {
            Context security = context.createPackageContext(PairingPolicy.SECURITY,
                Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            Class<?> type = Class.forName("com.miui.permission.PermissionManager", true, security.getClassLoader());
            long permission = type.getField("PERM_ID_AUTOSTART").getLong(null);
            var request = new android.os.Bundle();
            request.putLong("extra_permission", permission);
            request.putInt("extra_action", 3);
            request.putStringArray("extra_package", new String[]{pkg});
            request.putInt("extra_flags", 0);
            request.putInt("extra_user_id", user);
            Uri authority = Uri.parse("content://" + user + "@com.lbe.security.miui.permmgr");
            // SecurityCenter uses this exact request for its Background autostart switch.
            context.getContentResolver().call(authority, "6", null, request);
            return true;
        } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException ignored) { return false; }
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
