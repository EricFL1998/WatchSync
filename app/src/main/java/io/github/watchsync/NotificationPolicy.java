package io.github.watchsync;

import android.app.Notification;
import android.content.SharedPreferences;
import android.service.notification.StatusBarNotification;

final class NotificationPolicy {
    static final String XIAOMI_ALARM_CHANNEL = "channel_id_deskclock_alarm";
    static final String XIAOMI_TIMER_CHANNEL = "channel_id_deskclock_timer";
    static final long CLOCK_ALERT_MAX_AGE_MS = 25_000L;
    private static final long CLOCK_MIRROR_RECEIPT_TTL_MS = 10 * 60_000L;

    enum ClockAlert {
        RING("ring", "ring"),
        WAKE("wake", "ring"),
        TIMER("timer", "timer");

        final String key;
        final String eventKey;

        ClockAlert(String key, String eventKey) {
            this.key = key;
            this.eventKey = eventKey;
        }

        static ClockAlert fromKey(String key) {
            if (RING.key.equals(key)) return RING;
            if (WAKE.key.equals(key)) return WAKE;
            if (TIMER.key.equals(key)) return TIMER;
            return null;
        }
    }

    record ClockReceipt(String notificationKey, long postTime, long receivedAt) {
        boolean matches(String key, long posted, long now) {
            return notificationKey != null && !notificationKey.isBlank() && notificationKey.equals(key)
                && postTime > 0 && posted == postTime
                && now >= receivedAt && now - receivedAt <= CLOCK_MIRROR_RECEIPT_TTL_MS;
        }
    }

    private NotificationPolicy() { }

    static ClockAlert clockAlert(StatusBarNotification notification) {
        if (notification == null || !Config.CLOCK.equals(notification.getPackageName())
                || notification.getTag() != null) return null;
        Notification content = notification.getNotification();
        if (content == null) return null;
        return clockAlert(notification.getId(), content.getChannelId(),
            content.fullScreenIntent != null, content.flags);
    }

    static ClockAlert clockAlert(int notificationId, String channel, boolean fullScreen, int flags) {
        if ((flags & Notification.FLAG_FOREGROUND_SERVICE) == 0
                || (!fullScreen && (flags & Notification.FLAG_INSISTENT) == 0)) return null;
        if (notificationId == -2 && XIAOMI_TIMER_CHANNEL.equals(channel)) return ClockAlert.TIMER;
        if (notificationId == Integer.MIN_VALUE && XIAOMI_ALARM_CHANNEL.equals(channel)) return ClockAlert.WAKE;
        if (notificationId >= 0 && XIAOMI_ALARM_CHANNEL.equals(channel)) return ClockAlert.RING;
        return null;
    }

    static boolean clockPostIsFresh(long startedAt, long postedAt, long now) {
        return startedAt > 0L && postedAt >= startedAt && now >= postedAt
            && now - postedAt <= CLOCK_ALERT_MAX_AGE_MS;
    }

    static boolean allows(StatusBarNotification notification, SharedPreferences prefs) {
        return notification == null || allows(notification.getPackageName(), clockAlert(notification), prefs);
    }

    static boolean allows(String pkg, ClockAlert clockAlert, SharedPreferences prefs) {
        if (pkg == null || prefs == null) return true;
        String key = notificationKey(pkg);
        if (key != null && Config.categoryOf(key).enabled(prefs) && !prefs.getBoolean(key, true)) return false;
        if (nativeReplaces(pkg, clockAlert, prefs)) return false;
        return true;
    }

    /** The Xiaomi notification never reaches the watch once its native sync is enabled. */
    private static boolean nativeReplaces(String pkg, ClockAlert clockAlert, SharedPreferences prefs) {
        if (Config.CLOCK.equals(pkg) && clockAlert != null) {
            return switch (clockAlert) {
                case RING -> Config.enabled(prefs, Config.ALARMS, false) && Config.enabled(prefs, Config.RING, false);
                case WAKE -> Config.enabled(prefs, Config.BEDTIME, false) && Config.enabled(prefs, Config.RING, false);
                case TIMER -> Config.enabled(prefs, Config.TIMERS, false);
            };
        }
        return switch (pkg) {
            case "com.android.mms", "com.google.android.apps.messaging" -> Config.enabled(prefs, Config.SMS, false);
            case "com.android.calendar", "com.xiaomi.calendar", "com.google.android.calendar" ->
                Config.enabled(prefs, Config.EVENTS, true);
            case Config.NOTES_APP -> Config.enabled(prefs, Config.TODOS, false);
            default -> false;
        };
    }

    private static String notificationKey(String pkg) {
        return switch (pkg) {
            case "com.android.mms", "com.google.android.apps.messaging" -> Config.MSG;
            case "com.android.calendar", "com.xiaomi.calendar", "com.google.android.calendar" -> Config.CALENDAR;
            case Config.NOTES_APP -> Config.NOTES;
            default -> null;
        };
    }
}
