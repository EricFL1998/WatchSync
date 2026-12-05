package io.github.watchsync;

import java.util.List;
import java.util.Set;

final class PairingPolicy {
    static final String HOST = "com.samsung.android.app.watchmanager";
    static final String WEAR_CN = "com.google.android.wearable.app.cn";
    static final String WEAR_GLOBAL = "com.google.android.wearable.app";
    static final String SAMSUNG_HEALTH = Config.SAMSUNG_HEALTH;
    static final String POWERKEEPER = "com.miui.powerkeeper";
    static final String SECURITY = "com.miui.securitycenter";
    static final String GOOGLE_SIGNER = "f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83";
    static final String SETTINGS = "pairing_setup";
    static final String MANAGED = "managed";
    static final String NATIVE_POLICY = "native_powerkeeper";
    static final String WEARABLE_SIM_PATCH = "wearable_sim_patch";

    enum Role { WEAR_OS, WEARABLE, MANAGER, HEALTH, OTHER }
    enum Access { SMS, CALENDAR_READ, CALENDAR_WRITE, RECORDINGS, NOTIFICATION_LISTENER, DND }

    static Role role(String name) {
        if (WEAR_CN.equals(name) || WEAR_GLOBAL.equals(name)) return Role.WEAR_OS;
        if (HOST.equals(name)) return Role.WEARABLE;
        if (SAMSUNG_HEALTH.equals(name) || Config.SHM.equals(name)) return Role.HEALTH;
        if (Config.UNIFIED.equals(name) || "com.samsung.android.waterplugin".equals(name)
                || "com.samsung.android.heartplugin".equals(name)
                || name.matches("com\\.samsung\\.wearable\\.watch(?:[0-9]{1,2}|ultra)plugin")) {
            return Role.MANAGER;
        }
        return Role.OTHER;
    }

    static boolean signerAllowed(String name, String sha256) {
        return switch (role(name)) {
            case WEAR_OS -> GOOGLE_SIGNER.equals(sha256);
            case WEARABLE, MANAGER -> Config.SAMSUNG_SIGNER.equals(sha256);
            case HEALTH -> Config.SAMSUNG_HEALTH_SIGNER.equals(sha256) || Config.SAMSUNG_SIGNER.equals(sha256);
            case OTHER -> false;
        };
    }

    private static final List<String> PAIRING_PERMISSIONS = List.of(
        "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT",
        "android.permission.BLUETOOTH_ADVERTISE", "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.POST_NOTIFICATIONS", "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.ACCESS_FINE_LOCATION"
    );

    static boolean permissionAllowed(Role role, String permission, Set<Access> enabled) {
        if (role == Role.OTHER) return false;
        if (PAIRING_PERMISSIONS.contains(permission)) return true;
        if (role != Role.MANAGER) return false;
        return switch (permission) {
            case "android.permission.READ_SMS", "android.permission.SEND_SMS" ->
                enabled.contains(Access.SMS);
            case "android.permission.READ_CALENDAR" -> enabled.contains(Access.CALENDAR_READ);
            case "android.permission.WRITE_CALENDAR" ->
                enabled.contains(Access.CALENDAR_READ) && enabled.contains(Access.CALENDAR_WRITE);
            case "android.permission.READ_MEDIA_AUDIO" -> enabled.contains(Access.RECORDINGS);
            default -> false;
        };
    }

    static boolean mayApplyNativePolicy(long rowId, String mode) {
        return rowId < 0 && "miuiAuto".equals(mode);
    }

    static boolean shouldAutoEnableWearableSimPatch(Set<String> preparedPackages, boolean alreadyConfigured) {
        return !alreadyConfigured && preparedPackages != null && preparedPackages.contains(HOST);
    }

    static List<String> appLinkDomains(String pkg) {
        if (SAMSUNG_HEALTH.equals(pkg)) return List.of("shealth.samsung.com");
        if (Config.SHM.equals(pkg)) return List.of("shealthmonitor.samsung.com");
        return List.of();
    }

    static boolean needsBackgroundLaunchAccess(Role role) {
        return role != null && role != Role.OTHER;
    }
}
