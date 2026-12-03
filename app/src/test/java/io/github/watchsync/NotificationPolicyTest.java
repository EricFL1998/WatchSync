package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.Map;
import org.junit.Test;

public class NotificationPolicyTest {
    @Test public void keepsMirrorsWhenNativeSyncIsEnabledWithoutProofOfTheSameAlert() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true,
            Config.SyncCategory.MESSAGES.key, true,
            Config.SMS, true,
            Config.SyncCategory.CALENDAR.key, true,
            Config.EVENTS, true,
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.TODOS, true
        ));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows("com.android.mms", null, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows("com.android.calendar", null, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows("com.google.android.calendar", null, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, null, prefs, alert -> false));
    }

    @Test public void recognizesOnlyXiaomiClockForegroundRingingNotifications() {
        int service = Notification.FLAG_FOREGROUND_SERVICE;
        int insistent = Notification.FLAG_INSISTENT;
        assertEquals(NotificationPolicy.ClockAlert.RING,
            NotificationPolicy.clockAlert(17, NotificationPolicy.XIAOMI_ALARM_CHANNEL, true, service));
        assertEquals(NotificationPolicy.ClockAlert.TIMER,
            NotificationPolicy.clockAlert(-2, NotificationPolicy.XIAOMI_TIMER_CHANNEL, false, service | insistent));
        assertNull(NotificationPolicy.clockAlert(17, NotificationPolicy.XIAOMI_ALARM_CHANNEL, false, service));
        assertNull(NotificationPolicy.clockAlert(17, NotificationPolicy.XIAOMI_ALARM_CHANNEL, true, 0));
        assertNull(NotificationPolicy.clockAlert(17, NotificationPolicy.XIAOMI_TIMER_CHANNEL, true, service));
        assertNull(NotificationPolicy.clockAlert(Integer.MIN_VALUE,
            NotificationPolicy.XIAOMI_ALARM_CHANNEL, true, service));
        assertNull(NotificationPolicy.clockAlert(19, "new_or_snoozed_channel", true, service | insistent));
    }

    @Test public void clockDedupRequiresTheSameNotificationKeyAndPostTimeDuringTheReceiptWindow() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true
        ));
        var receipt = new NotificationPolicy.ClockReceipt("alarm#17", 100_000L, 200L);
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs,
            alert -> receipt.matches("alarm#17", 100_000L, 300L)));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs,
            alert -> receipt.matches("alarm#19", 100_000L, 300L)));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs,
            alert -> receipt.matches("alarm#17", 100_001L, 300L)));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs,
            alert -> receipt.matches("alarm#17", 100_000L, 25_201L)));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs,
            alert -> receipt.matches("alarm#17", 100_000L, 600_201L)));
    }

    @Test public void clockIgnoresARecentNotificationPostedBeforeThisAlertStarted() {
        assertFalse(NotificationPolicy.clockPostIsFresh(100_000L, 99_999L, 100_010L));
        assertFalse(NotificationPolicy.clockPostIsFresh(0L, 100_000L, 100_010L));
        assertFalse(NotificationPolicy.clockPostIsFresh(100_000L, 100_011L, 100_010L));
        assertTrue(NotificationPolicy.clockPostIsFresh(100_000L, 100_001L, 100_010L));
    }

    @Test public void clockDedupOnlyAppliesWhileItsNativeFeatureIsEnabled() {
        SharedPreferences options = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, false,
            Config.TIMERS, true
        ));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, options, alert -> true));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, options, alert -> true));

        SharedPreferences paused = fakePrefs(Map.of(Config.SyncCategory.CLOCK.key, false, Config.TIMERS, true));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, paused, alert -> true));
    }

    @Test public void respectsExplicitMirrorSwitchesAndTheirCategoryMasters() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.MESSAGES.key, true,
            Config.MSG, false,
            Config.SyncCategory.CALENDAR.key, true,
            Config.CALENDAR, false,
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.NOTES, false
        ));
        assertFalse(NotificationPolicy.allows("com.android.mms", null, prefs, alert -> false));
        assertFalse(NotificationPolicy.allows("com.google.android.apps.messaging", null, prefs, alert -> false));
        assertFalse(NotificationPolicy.allows("com.android.calendar", null, prefs, alert -> false));
        assertFalse(NotificationPolicy.allows("com.google.android.calendar", null, prefs, alert -> false));
        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, null, prefs, alert -> false));
        assertTrue(NotificationPolicy.allows("com.example.other", null, prefs, alert -> false));

        SharedPreferences paused = fakePrefs(Map.of(Config.MSG, false, Config.CALENDAR, false, Config.NOTES, false));
        assertTrue(NotificationPolicy.allows("com.android.mms", null, paused, alert -> false));
        assertTrue(NotificationPolicy.allows("com.android.calendar", null, paused, alert -> false));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, null, paused, alert -> false));
    }

    private static SharedPreferences fakePrefs(Map<String, Boolean> values) {
        return (SharedPreferences) Proxy.newProxyInstance(
            SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class},
            (proxy, method, args) -> {
                if ("getBoolean".equals(method.getName())) {
                    return values.getOrDefault(args[0], (Boolean) args[1]);
                }
                throw new UnsupportedOperationException(method.getName());
            }
        );
    }
}
