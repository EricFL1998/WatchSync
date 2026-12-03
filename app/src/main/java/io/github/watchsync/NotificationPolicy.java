package io.github.watchsync;

import android.app.Notification;
import android.content.SharedPreferences;
import android.service.notification.StatusBarNotification;

final class NotificationPolicy {
    static final String XIAOMI_ALARM_CHANNEL = "channel_id_deskclock_alarm";
    static final String XIAOMI_TIMER_CHANNEL = "channel_id_deskclock_timer";

    private NotificationPolicy() { }

    static boolean allows(StatusBarNotification sbn, boolean samsungClockInstalled, SharedPreferences prefs) {
        if (sbn == null) return true;
        Notification notification = sbn.getNotification();
        String channelId = notification != null ? notification.getChannelId() : null;
        String category = notification != null ? notification.category : null;
        boolean hasFullScreenIntent = notification != null && notification.fullScreenIntent != null;
        int flags = notification != null ? notification.flags : 0;
        return allows(sbn.getPackageName(), channelId, category, hasFullScreenIntent, flags,
            samsungClockInstalled, prefs);
    }

    static boolean allows(String pkg, String channelId, String category, boolean hasFullScreenIntent,
                          int flags, boolean samsungClockInstalled, SharedPreferences prefs) {
        if (pkg == null || prefs == null) return true;
        String key = notificationKey(pkg);
        if (key != null && Config.categoryOf(key).enabled(prefs) && !prefs.getBoolean(key, true)) {
            return false;
        }
        if (Config.CLOCK.equals(pkg) && !samsungClockInstalled) {
            boolean ringingAlert = hasFullScreenIntent || (flags & Notification.FLAG_INSISTENT) != 0;
            if (ringingAlert) {
                boolean nativeAlarmAlerts = Config.enabled(prefs, Config.ALARMS, false)
                    && Config.enabled(prefs, Config.RING, false);
                boolean nativeTimerAlerts = Config.enabled(prefs, Config.TIMERS, false);
                if (nativeTimerAlerts && XIAOMI_TIMER_CHANNEL.equals(channelId)) {
                    return false;
                }
                if (nativeAlarmAlerts && (XIAOMI_ALARM_CHANNEL.equals(channelId)
                        || (Notification.CATEGORY_ALARM.equals(category)
                            && !XIAOMI_TIMER_CHANNEL.equals(channelId)))) {
                    return false;
                }
            }
        }
        return true;
    }

    static String notificationKey(String pkg) {
        if (pkg == null) return null;
        return switch (pkg) {
            case "com.android.mms", "com.google.android.apps.messaging" -> Config.MSG;
            case "com.android.calendar", "com.xiaomi.calendar", "com.google.android.calendar" -> Config.CALENDAR;
            case "com.miui.notes" -> Config.NOTES;
            default -> null;
        };
    }
}
