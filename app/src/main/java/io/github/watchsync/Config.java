package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.security.MessageDigest;

final class Config {
    static final String CLOCK = "com.android.deskclock";
    static final String CAMERA = "com.android.camera";
    static final String CALENDAR_APP = "com.android.calendar";
    static final String WEATHER_APP = "com.miui.weather2";
    static final String RECORDER_APP = "com.android.soundrecorder";
    static final String WATCH = WatchPlugins.WATCH7;
    static final String UNIFIED = WatchPlugins.UNIFIED;
    static final String SHM = "com.samsung.android.shealthmonitor";
    static final String SAMSUNG_HEALTH = "com.sec.android.app.shealth";
    static final String HEALTH_SERVICE = "com.samsung.android.swsportplugin";
    static final String SAMSUNG_ROUTINES = "com.samsung.android.app.routines";
    static final String SYSTEM_UI = "com.android.systemui";
    static final String XIAOMI_HEALTH = "com.mi.health";
    static final String XIAOMI_HEALTH_KIT = "com.xiaomi.healthkit";
    static final String XIAOMI_BLUETOOTH = "com.xiaomi.bluetooth";
    static final String SCALE_EXPORT = "xiaomi_scale_export";
    static final String SCALE_COMPOSITION = "xiaomi_scale_composition";
    static final String XIAOMI_HEALTH_DATA = "xiaomi_health_data";
    static final String XIAOMI_HEALTH_INDICATOR = "xiaomi_health_indicator";
    static final String XIAOMI_DEVICE_CENTER = "xiaomi_device_center";
    static final String SAMSUNG_CLOCK = "com.sec.android.app.clockpackage";
    static final String PREFS = "watch_sync";
    static final String ALARMS = "alarms";
    static final String RING = "alarm_controls";
    static final String TIMERS = "timers";
    static final String WORLD = "world_clock";
    static final String DND = "dnd";
    static final String BEDTIME = "bedtime";
    static final String SLEEP_SCHEDULE = "sleep_schedule";
    static final String HYPERMODES_SLEEP = "hypermodes_bedtime"; // Preserve the existing sleep bridge setting.
    static final String HYPERMODES_CINEMA = "hypermodes_cinema";
    static final String HYPERMODES_MODES = "hypermodes_modes";
    static final String HYPERMODES_AUTOMATIONS = "hypermodes_automations";
    static final String MSG = "messages";
    static final String SMS = "native_sms";
    static final String CALENDAR = "calendar";
    static final String EVENTS = "calendar_events";
    static final String EVENT_WRITES = "calendar_event_writes";
    static final String SHIFTS = "xiaomi_shifts";
    static final String SHIFT_ALERTS = "xiaomi_shift_alerts";
    static final String WEATHER = "xiaomi_weather_watch_sync";
    static final String RECORDINGS = "xiaomi_recordings";
    static final String XIAOMI_BUDS = "xiaomi_buds_controller";
    static final String NOTES = "notes";
    static final String SUPER_ISLAND = "super_island_to_live";
    static final String TODOS = "todos";
    static final String TODO_WRITES = "todo_writes";
    static final String NOTES_APP = "com.miui.notes";
    static final String CAMERA_PROBE = "camera_probe";
    static final String CAMERA_SHUTTER = "camera_shutter";
    static final String HEALTH = "shm";
    static final String SHEALTH_DEV_MODE = "shealth_dev_mode";
    static final String SHEALTH_REGION = "shealth_region";
    static final String SHEALTH_COUNTRY = "shealth_country";
    static final String SHEALTH_CHINA_MAP = "shealth_china_map";
    static final String SHEALTH_BRIDGE = "shealth_bridge";
    static final String SHEALTH_WATCH_TRACKERS = "shealth_watch_trackers";
    static final String SHEALTH_QUARTERLY_RECAP = "shealth_quarterly_recap";
    static final String SHEALTH_PHONE_UNLOCKS = "shealth_phone_unlocks";
    static final String HEALTH_SERVICE_COMPAT = "health_service_compat";
    static final String CAMERA_OPEN = "camera_open";
    static final String CAMERA_PREVIEW = "camera_preview";
    static final String EXTEND_UNLOCK = "extend_unlock";
    static final String SAMSUNG_SIGNER = "34df0e7a9f1cf1892e45c056b4973cd81ccf148a4050d11aea4ac5a65f900a42";
    static final String SAMSUNG_HEALTH_SIGNER = "b9a42dd5fc4e054889ae4127a6274cec64e75c41733d42f5991e7019f9ea5caf";
    static final String HEALTH_SERVICE_SIGNER = "4a6fccda080b3057dc3f98641d00f4f7e268f2f2d95cd77d9a034276aa3d192a";
    static final String CLOCK_SIGNER = "c9009d01ebf9f5d0302bc71b2fe9aa9a47a432bba17308a3111b75d7b2149025";
    private static final String XIAOMI_APPS_SIGNER = "d45f076fe23a1a5b7f486e3ff41547a2023dbfe1fe73353b1e48ebdfed72cc6f";
    private static final String XIAOMI_BLUETOOTH_SIGNER = "9ce631cbfb2d59a596cbe7597f7260f7ffba6cd11ae7a3b7481a254631dcb63c";
    private static final String HYPERMODES_SIGNER = "f6c1718c6a9ecc4a28b7cdad2b54969848d93271fc03a78d5c5721d29cad8791";

    enum SyncCategory {
        CLOCK("category_clock"),
        MESSAGES("category_messages"),
        CALENDAR("category_calendar"),
        MODES("category_modes"),
        NOTIFICATIONS("category_notifications"),
        CAMERA("category_camera"),
        SYSTEM_APPS("category_system_apps");

        final String key;

        SyncCategory(String key) {
            this.key = key;
        }

        boolean enabled(SharedPreferences options) {
            return options.getBoolean(key, false);
        }
    }

    static SyncCategory categoryOf(String feature) {
        return switch (feature) {
            case ALARMS, RING, TIMERS, BEDTIME, WORLD -> SyncCategory.CLOCK;
            case SMS, MSG -> SyncCategory.MESSAGES;
            case EVENTS, EVENT_WRITES, CALENDAR, SHIFTS, SHIFT_ALERTS -> SyncCategory.CALENDAR;
            case SLEEP_SCHEDULE, DND, HYPERMODES_SLEEP, HYPERMODES_CINEMA, HYPERMODES_MODES, HYPERMODES_AUTOMATIONS -> SyncCategory.MODES;
            case NOTES, SUPER_ISLAND, TODOS, TODO_WRITES -> SyncCategory.NOTIFICATIONS;
            case CAMERA_PREVIEW, CAMERA_OPEN, CAMERA_SHUTTER, CAMERA_PROBE -> SyncCategory.CAMERA;
            case RECORDINGS, WEATHER, XIAOMI_BUDS -> SyncCategory.SYSTEM_APPS;
            default -> null;
        };
    }

    enum RoutinesHostStatus {
        ABSENT, UNVERIFIED, SIGNATURE_MISMATCH, SAMSUNG_SIGNED, TRANSPORT_READY
    }

    static RoutinesHostStatus routinesHostStatus(String signer) {
        return routinesHostStatus(signer, null, false);
    }

    static RoutinesHostStatus routinesHostStatus(String signer, String ownSigner, boolean hasTransportProvider) {
        if (signer == null) return RoutinesHostStatus.ABSENT;
        if (signer.isEmpty()) return RoutinesHostStatus.UNVERIFIED;
        if (hasTransportProvider && ownSigner != null && !ownSigner.isEmpty() && ownSigner.equals(signer)) {
            return RoutinesHostStatus.TRANSPORT_READY;
        }
        return SAMSUNG_SIGNER.equals(signer) ? RoutinesHostStatus.SAMSUNG_SIGNED : RoutinesHostStatus.SIGNATURE_MISMATCH;
    }

    static RoutinesHostStatus routinesHostStatusOf(Context context) {
        PackageInfo routines = info(context, SAMSUNG_ROUTINES);
        if (routines == null) return RoutinesHostStatus.ABSENT;
        String signer = fingerprint(routines);
        String ownSigner = fingerprint(info(context, context.getPackageName()));
        var provider = context.getPackageManager().resolveContentProvider(RoutinesTransportBridge.AUTHORITY, 0);
        boolean hasTransport = provider != null && SAMSUNG_ROUTINES.equals(provider.packageName);
        return routinesHostStatus(signer, ownSigner, hasTransport);
    }

    enum SleepSyncBackend {
        DISABLED, HYPERMODES, CLOCK_SCHEDULE
    }

    static boolean sleepSyncSelected(SharedPreferences options) {
        return options != null && (options.getBoolean(HYPERMODES_SLEEP, false)
            || options.getBoolean(SLEEP_SCHEDULE, false));
    }

    static boolean sleepSyncEnabled(SharedPreferences options) {
        return sleepSyncSelected(options) && SyncCategory.MODES.enabled(options);
    }

    static SleepSyncBackend sleepSyncBackend(boolean enabled, boolean hyperModesInstalled) {
        if (!enabled) return SleepSyncBackend.DISABLED;
        return hyperModesInstalled ? SleepSyncBackend.HYPERMODES : SleepSyncBackend.CLOCK_SCHEDULE;
    }

    static SleepSyncBackend sleepSyncBackend(SharedPreferences options, boolean hyperModesInstalled) {
        return sleepSyncBackend(sleepSyncEnabled(options), hyperModesInstalled);
    }

    static boolean enabled(SharedPreferences options, String feature, boolean defaultValue) {
        SyncCategory category = categoryOf(feature);
        return (category == null || category.enabled(options)) && options.getBoolean(feature, defaultValue);
    }

    static PackageInfo info(Context context, String name) {
        try {
            return context.getPackageManager().getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException | SecurityException ignored) {
            return null;
        }
    }

    static boolean signed(PackageInfo info, String fingerprint) {
        return fingerprint.equals(fingerprint(info));
    }

    static String fingerprint(PackageInfo info) {
        if (info == null || info.signingInfo == null) return "";
        Signature[] signers = info.signingInfo.getApkContentsSigners();
        if (signers == null || signers.length != 1) return "";
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray());
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) {
                hex.append(Character.forDigit((value >>> 4) & 15, 16));
                hex.append(Character.forDigit(value & 15, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static boolean powerKeeperSupported(PackageInfo info) {
        return signed(info, CLOCK_SIGNER) && info.getLongVersionCode() == 40_200L;
    }

    static boolean trustedForSync(PackageInfo info, String expectedPackage) {
        return info != null && trustedForSync(expectedPackage, info.packageName, fingerprint(info));
    }

    static boolean trustedForSync(String expectedPackage, String actualPackage, String signer) {
        if (expectedPackage == null || !expectedPackage.equals(actualPackage)) return false;
        if (SHM.equals(expectedPackage)) {
            return SAMSUNG_HEALTH_SIGNER.equals(signer) || SAMSUNG_SIGNER.equals(signer);
        }
        if (XIAOMI_BLUETOOTH.equals(expectedPackage)) {
            return XIAOMI_BLUETOOTH_SIGNER.equals(signer) || CLOCK_SIGNER.equals(signer)
                || XIAOMI_APPS_SIGNER.equals(signer);
        }
        if (WatchPlugins.isManager(expectedPackage)) return SAMSUNG_SIGNER.equals(signer);
        String expectedSigner = switch (expectedPackage) {
            case BuildConfig.APPLICATION_ID -> "b84531f8dc2246335329e64946d7ce996201fc02bce482b4ef3c32f0951d4b1c";
            case CLOCK, CAMERA, NOTES_APP, RECORDER_APP, XIAOMI_HEALTH -> CLOCK_SIGNER;
            case CALENDAR_APP, WEATHER_APP -> XIAOMI_APPS_SIGNER;
            case WATCH -> SAMSUNG_SIGNER;
            case SAMSUNG_HEALTH -> SAMSUNG_HEALTH_SIGNER;
            case HEALTH_SERVICE -> HEALTH_SERVICE_SIGNER;
            case HyperModesSource.PACKAGE -> HYPERMODES_SIGNER;
            default -> null;
        };
        return expectedSigner != null && expectedSigner.equals(signer);
    }
}
