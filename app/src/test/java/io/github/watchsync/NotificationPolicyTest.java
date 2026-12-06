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
    @Test public void hidesXiaomiNotificationsAsSoonAsTheMatchingNativeSyncIsEnabled() {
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
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, prefs));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, prefs));
        assertFalse(NotificationPolicy.allows("com.android.mms", null, prefs));
        assertFalse(NotificationPolicy.allows("com.android.calendar", null, prefs));
        assertFalse(NotificationPolicy.allows("com.google.android.calendar", null, prefs));
        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, null, prefs));
        // A clock notification that is not the ringing alert still reaches the watch as a mirror.
        assertTrue(NotificationPolicy.allows(Config.CLOCK, null, prefs));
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
        assertEquals(NotificationPolicy.ClockAlert.WAKE, NotificationPolicy.clockAlert(Integer.MIN_VALUE,
            NotificationPolicy.XIAOMI_ALARM_CHANNEL, true, service));
        assertNull(NotificationPolicy.clockAlert(19, "new_or_snoozed_channel", true, service | insistent));
    }

    @Test public void wakeNotificationIsReplacedOnlyWhenBedtimeAndRingAreEnabled() {
        SharedPreferences bedtimeAndRing = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, false,
            Config.BEDTIME, true,
            Config.RING, true
        ));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.WAKE, bedtimeAndRing));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, bedtimeAndRing));

        SharedPreferences alarmsOnly = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.BEDTIME, false,
            Config.RING, true
        ));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.WAKE, alarmsOnly));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, alarmsOnly));
    }

    @Test public void clockDedupRequiresTheSameNotificationKeyAndPostTimeDuringTheReceiptWindow() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true
        ));
        var receipt = new NotificationPolicy.ClockReceipt("alarm#17", 100_000L, 200L);
        assertTrue(receipt.matches("alarm#17", 100_000L, 300L));
        assertFalse(receipt.matches("alarm#19", 100_000L, 300L));
        assertFalse(receipt.matches("alarm#17", 100_001L, 300L));
        assertTrue(receipt.matches("alarm#17", 100_000L, 25_201L));
        assertFalse(receipt.matches("alarm#17", 100_000L, 600_201L));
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
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.RING, options));
        assertFalse(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, options));

        SharedPreferences paused = fakePrefs(Map.of(Config.SyncCategory.CLOCK.key, false, Config.TIMERS, true));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.ClockAlert.TIMER, paused));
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
        assertFalse(NotificationPolicy.allows("com.android.mms", null, prefs));
        assertFalse(NotificationPolicy.allows("com.google.android.apps.messaging", null, prefs));
        assertFalse(NotificationPolicy.allows("com.android.calendar", null, prefs));
        assertFalse(NotificationPolicy.allows("com.google.android.calendar", null, prefs));
        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, null, prefs));
        assertTrue(NotificationPolicy.allows("com.example.other", null, prefs));

        SharedPreferences paused = fakePrefs(Map.of(Config.MSG, false, Config.CALENDAR, false, Config.NOTES, false));
        assertTrue(NotificationPolicy.allows("com.android.mms", null, paused));
        assertTrue(NotificationPolicy.allows("com.android.calendar", null, paused));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, null, paused));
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
