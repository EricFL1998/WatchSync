package io.github.watchsync;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import java.util.concurrent.ForkJoinPool;

/** Bridges Galaxy Watch battery percentage from Watch7Plugin to Xiaomi Health's DeviceProvider for the HyperOS battery widget. */
final class WatchBatteryBridge {
    static final long MAX_AGE_MS = 30 * 60_000L;
    static final long MAX_FUTURE_SKEW_MS = 60_000L;
    static final int WATCH_DEVICE_TYPE = 2;
    private static final String[] DEVICE_PROJECTION = {"device_name", "device_battery", "device_type", "device_icon"};
    private static final String PLUGIN_BATTERY_URI = "content://com.samsung.wearable.watch7plugin.BatteryInfoProvider";

    private static volatile int lastSentLevel = -1;
    private static volatile boolean lastSentConnected;
    private static volatile String lastSentName = "";
    private static volatile long lastSentAt;
    private static volatile long lastSyncRequestAt;

    private WatchBatteryBridge() { }

    static boolean isFreshBattery(boolean connected, int level, long updatedAt, long now) {
        if (!connected || level < 0 || level > 100 || updatedAt <= 0L) return false;
        long age = now - updatedAt;
        return age >= -MAX_FUTURE_SKEW_MS && age <= MAX_AGE_MS;
    }

    static int parseBatteryLevel(String raw) {
        if (raw == null) return -1;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return -1;
        try {
            int value = Integer.parseInt(trimmed);
            return value >= 0 && value <= 100 ? value : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static String displayName(String raw) {
        return raw == null || raw.isBlank() ? "Galaxy Watch" : raw.trim();
    }

    static void installPlugin(WatchModule module, ClassLoader loader, Context app) {
        for (String updaterName : new String[]{
                "com.samsung.android.companionservice.watchstatus.devicecare.battery.wiget.BatteryWidgetUpdater",
                "com.samsung.android.companionservice.watchstatus.devicecare.battery.wiget.BatteryWidgetUpdaterOneUI6_1_1"}) {
            WatchModule.safely("watch battery widget hook (" + updaterName + ")", () -> {
                Class<?> updater = Reflect.type(loader, updaterName);
                module.hook(Reflect.method(updater, "updateBatteryToWidget",
                        String.class, int.class, int.class, boolean.class))
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        WatchModule.safely("record watch battery from widget updater", () -> {
                            int level = (Integer) chain.getArg(2);
                            String name = null;
                            try {
                                name = (String) Reflect.invoke(chain.getThisObject(), "getMDisplayName", new Class<?>[0]);
                            } catch (Exception ignored) { }
                            publishBattery(app, true, level, name);
                        });
                        return result;
                    });
            });
        }
        WatchModule.safely("watch battery statistics hook", () -> {
            Class<?> moduleType = Reflect.type(loader,
                "com.samsung.android.companionservice.watchstatus.BatteryStatisticsModule");
            Class<?> statsType = Reflect.type(loader,
                "com.google.android.libraries.wear.companion.battery.BatteryStatistics");
            module.hook(Reflect.method(moduleType, "createBatteryLevelData", String.class, statsType))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    if (result != null) {
                        WatchModule.safely("record watch battery from statistics", () -> {
                            int level = (Integer) Reflect.invoke(result, "getBatteryLevel", new Class<?>[0]);
                            publishBattery(app, true, level, null);
                        });
                    }
                    return result;
                });
        });
        WatchModule.safely("watch battery util hook", () -> {
            Class<?> util = Reflect.type(loader,
                "com.samsung.android.companionapps.keyboard.util.WatchBatteryInfoUtil");
            Class<?> dataType = Reflect.type(loader,
                "com.samsung.android.companionservice.aidl.watchstatus.batterylevel.models.BatteryLevelData");
            module.hook(Reflect.method(util, "updateBatteryData", dataType))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object data = chain.getArg(0);
                    if (data != null) {
                        WatchModule.safely("record watch battery from util", () -> {
                            int level = (Integer) Reflect.invoke(data, "getBatteryLevel", new Class<?>[0]);
                            publishBattery(app, true, level, null);
                        });
                    }
                    return result;
                });
        });
    }

    static void pollStoredBattery(Context app, boolean connected) {
        if (!connected) {
            lastSyncRequestAt = 0L;
            publishBattery(app, false, -1, null);
            return;
        }
        long now = System.currentTimeMillis();
        Uri batteryUri = Uri.parse(PLUGIN_BATTERY_URI);
        if (now - lastSyncRequestAt >= 5 * 60_000L) {
            lastSyncRequestAt = now;
            try {
                Bundle args = new Bundle();
                args.putInt("sync_battery_data", 1);
                app.getContentResolver().call(batteryUri, "sync_request", null, args);
            } catch (RuntimeException ignored) { }
        }
        if (lastSentConnected && lastSentLevel >= 0 && now - lastSentAt < 60_000L) {
            return;
        }
        try (Cursor cursor = app.getContentResolver().query(batteryUri,
                new String[]{"Level"}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int levelIndex = cursor.getColumnIndex("Level");
                if (levelIndex >= 0) {
                    int level = parseBatteryLevel(cursor.getString(levelIndex));
                    if (level >= 0) publishBattery(app, true, level, null);
                }
            }
        } catch (RuntimeException ignored) { }
    }

    private static void publishBattery(Context app, boolean connected, int level, String name) {
        if (connected && (level < 0 || level > 100)) return;
        long now = System.currentTimeMillis();
        String resolvedName = name != null && !name.isBlank() ? name.trim() : lastSentName;
        if (connected == lastSentConnected && level == lastSentLevel
                && resolvedName.equals(lastSentName) && now - lastSentAt < 60_000L) {
            return;
        }
        lastSentConnected = connected;
        lastSentLevel = level;
        lastSentName = resolvedName;
        lastSentAt = now;
        ForkJoinPool.commonPool().execute(() -> {
            try {
                Bundle extras = new Bundle();
                extras.putBoolean("connected", connected);
                extras.putInt("level", level);
                if (!resolvedName.isEmpty()) extras.putString("name", resolvedName);
                extras.putLong("updated_at", now);
                SyncProvider.call(app, "watch_battery", null, extras);
            } catch (RuntimeException e) {
                Log.d("WatchSync", "Unable to publish watch battery", e);
            }
        });
    }

    static java.util.List<Object[]> mergeDeviceStatusRows(
            String[] columns, java.util.List<Object[]> existingRows, String watchName, int level) {
        java.util.List<Object[]> merged = new java.util.ArrayList<>();
        int nameCol = -1;
        int batteryCol = -1;
        int typeCol = -1;
        int iconCol = -1;
        for (int i = 0; i < columns.length; i++) {
            switch (columns[i]) {
                case "device_name" -> nameCol = i;
                case "device_battery" -> batteryCol = i;
                case "device_type" -> typeCol = i;
                case "device_icon" -> iconCol = i;
                default -> { }
            }
        }
        boolean alreadyPresent = false;
        if (existingRows != null) {
            for (Object[] row : existingRows) {
                merged.add(row);
                if (nameCol >= 0 && nameCol < row.length && watchName.equals(row[nameCol])) {
                    alreadyPresent = true;
                }
            }
        }
        if (!alreadyPresent) {
            Object[] watchRow = new Object[columns.length];
            if (nameCol >= 0) watchRow[nameCol] = watchName;
            if (batteryCol >= 0) watchRow[batteryCol] = level;
            if (typeCol >= 0) watchRow[typeCol] = WATCH_DEVICE_TYPE;
            if (iconCol >= 0) watchRow[iconCol] = "";
            merged.add(watchRow);
        }
        return merged;
    }

    static void installXiaomiHealth(WatchModule module, Context app, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> providerClass = Reflect.type(loader,
            "com.xiaomi.fitness.device.manager.provider.DeviceProvider");
        module.hook(Reflect.method(providerClass, "query",
                Uri.class, String[].class, String.class, String[].class, String.class))
            .intercept(chain -> {
                Cursor stock = (Cursor) chain.proceed();
                Uri uri = (Uri) chain.getArg(0);
                if (uri == null || !"/status".equals(uri.getPath())) return stock;
                try {
                    Bundle battery = SyncProvider.call(app, "get_watch_battery", null, null);
                    if (battery == null) return stock;
                    boolean connected = battery.getBoolean("connected", false);
                    int level = battery.getInt("level", -1);
                    long updatedAt = battery.getLong("updated_at", 0L);
                    if (!isFreshBattery(connected, level, updatedAt, System.currentTimeMillis())) return stock;
                    String watchName = displayName(battery.getString("name"));
                    String[] cols = stock != null && stock.getColumnCount() > 0
                        ? stock.getColumnNames() : DEVICE_PROJECTION;
                    java.util.List<Object[]> existing = new java.util.ArrayList<>();
                    if (stock != null) {
                        try {
                            while (stock.moveToNext()) {
                                Object[] row = new Object[cols.length];
                                for (int i = 0; i < cols.length; i++) {
                                    row[i] = switch (stock.getType(i)) {
                                        case Cursor.FIELD_TYPE_INTEGER -> stock.getInt(i);
                                        case Cursor.FIELD_TYPE_FLOAT -> stock.getFloat(i);
                                        case Cursor.FIELD_TYPE_BLOB -> stock.getBlob(i);
                                        case Cursor.FIELD_TYPE_NULL -> null;
                                        default -> stock.getString(i);
                                    };
                                }
                                existing.add(row);
                            }
                        } finally {
                            stock.close();
                        }
                    }
                    MatrixCursor cursor = new MatrixCursor(cols);
                    for (Object[] row : mergeDeviceStatusRows(cols, existing, watchName, level)) {
                        cursor.addRow(row);
                    }
                    return cursor;
                } catch (RuntimeException e) {
                    Log.d("WatchSync", "Watch battery lookup unavailable in Xiaomi Health", e);
                    return stock;
                }
            });
    }
}
