package io.github.watchsync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class NotificationPolicyTest {
    @Test public void deduplicatesXiaomiAlarmRingingWhenNativeAlarmAlertsEnabled() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true
        ));

        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, false, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, null,
            false, Notification.FLAG_INSISTENT, false, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, "future_alarm_channel", Notification.CATEGORY_ALARM,
            true, 0, false, prefs));

        // Upcoming alarm, snooze, and timer alerts (when timer sync is off) stay allowed.
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, null,
            false, 0, false, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, "channel_id_deskclock_snooze", null,
            false, 0, false, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            true, 0, false, prefs));
    }

    @Test public void deduplicatesXiaomiTimerAlertWhenNativeTimerAlertsEnabled() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.TIMERS, true
        ));

        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, false, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            false, Notification.FLAG_INSISTENT, false, prefs));

        // Ongoing timer countdown and alarm ringing (when alarm alerts are off) stay allowed.
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            false, 0, false, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, false, prefs));
    }

    @Test public void skipsAutoDedupWhenSamsungClockIsInstalledOrClockCategoryOff() {
        SharedPreferences clockOn = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true
        ));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, true, clockOn));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, true, clockOn));

        SharedPreferences clockPaused = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, false,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true
        ));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, false, clockPaused));
    }

    @Test public void stillRespectsOtherAppMirrorSwitches() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.MESSAGES.key, true,
            Config.MSG, false,
            Config.SyncCategory.CALENDAR.key, true,
            Config.CALENDAR, false,
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.NOTES, false
        ));
        assertFalse(NotificationPolicy.allows("com.android.mms", null, null, false, 0, false, prefs));
        assertFalse(NotificationPolicy.allows("com.android.calendar", null, null, false, 0, false, prefs));
        assertFalse(NotificationPolicy.allows("com.miui.notes", null, null, false, 0, false, prefs));
        assertTrue(NotificationPolicy.allows("com.example.other", null, null, false, 0, false, prefs));
    }

    private static SharedPreferences fakePrefs(Map<String, Boolean> values) {
        Map<String, Boolean> copy = new HashMap<>(values);
        return (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class},
            (proxy, method, args) -> {
                if ("getBoolean".equals(method.getName())) {
                    Boolean stored = copy.get(args[0]);
                    return stored != null ? stored : (Boolean) args[1];
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
    }
}
