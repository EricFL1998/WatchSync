package io.github.watchsync;

import android.Manifest;
import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.service.notification.StatusBarNotification;
import java.util.Set;

final class NotificationPolicy {
    static final String XIAOMI_ALARM_CHANNEL = "channel_id_deskclock_alarm";
    static final String XIAOMI_TIMER_CHANNEL = "channel_id_deskclock_timer";
    static final Set<String> XIAOMI_TODO_CHANNELS = Set.of(
        "todo_reminder",
        "todo_reminder_fullscreen"
    );
    private static final String XIAOMI_MESSAGES = "com.android.mms";
    private static final Set<String> CALENDAR_PACKAGES = Set.of(
        "com.android.calendar",
        "com.xiaomi.calendar",
        "com.google.android.calendar"
    );

    record RuntimeState(boolean samsungClockInstalled, boolean nativeSmsReady, boolean nativeCalendarReady) {
        static RuntimeState of(Context context) {
            boolean samsungClock = Config.info(context, Config.SAMSUNG_CLOCK) != null;
            boolean nativeSms = MessagesBridge.canUseStockSms(context);
            boolean nativeCalendar = context.checkSelfPermission(Manifest.permission.READ_CALENDAR)
                == PackageManager.PERMISSION_GRANTED;
            return new RuntimeState(samsungClock, nativeSms, nativeCalendar);
        }
    }

    private NotificationPolicy() { }

    static boolean allows(StatusBarNotification sbn, RuntimeState state, SharedPreferences prefs) {
        if (sbn == null) return true;
        Notification notification = sbn.getNotification();
        String channelId = notification != null ? notification.getChannelId() : null;
        String category = notification != null ? notification.category : null;
        boolean hasFullScreenIntent = notification != null && notification.fullScreenIntent != null;
        int flags = notification != null ? notification.flags : 0;
        return allows(sbn.getPackageName(), channelId, category, hasFullScreenIntent, flags, state, prefs);
    }

    static boolean allows(String pkg, String channelId, String category, boolean hasFullScreenIntent,
                          int flags, RuntimeState state, SharedPreferences prefs) {
        if (pkg == null || prefs == null || state == null) return true;
        String key = notificationKey(pkg);
        if (key != null && Config.categoryOf(key).enabled(prefs) && !prefs.getBoolean(key, true)) {
            return false;
        }
        if (Config.CLOCK.equals(pkg) && !state.samsungClockInstalled()) {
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
        if (XIAOMI_MESSAGES.equals(pkg) && state.nativeSmsReady()
                && Config.enabled(prefs, Config.SMS, false)) {
            return false;
        }
        if (CALENDAR_PACKAGES.contains(pkg) && state.nativeCalendarReady()
                && Config.enabled(prefs, Config.EVENTS, true)) {
            return false;
        }
        if (Config.NOTES_APP.equals(pkg) && Config.enabled(prefs, Config.TODOS, false)
                && channelId != null && XIAOMI_TODO_CHANNELS.contains(channelId)) {
            return false;
        }
        return true;
    }

    static String notificationKey(String pkg) {
        if (pkg == null) return null;
        return switch (pkg) {
            case XIAOMI_MESSAGES, "com.google.android.apps.messaging" -> Config.MSG;
            case "com.android.calendar", "com.xiaomi.calendar", "com.google.android.calendar" -> Config.CALENDAR;
            case Config.NOTES_APP -> Config.NOTES;
            default -> null;
        };
    }
}
