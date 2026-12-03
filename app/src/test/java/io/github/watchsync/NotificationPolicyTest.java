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
    private static final NotificationPolicy.RuntimeState DEFAULT_STATE =
        new NotificationPolicy.RuntimeState(false, false, false);

    @Test public void deduplicatesXiaomiAlarmRingingWhenNativeAlarmAlertsEnabled() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true
        ));

        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, null,
            false, Notification.FLAG_INSISTENT, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, "future_alarm_channel", Notification.CATEGORY_ALARM,
            true, 0, DEFAULT_STATE, prefs));

        // Upcoming alarm, snooze, and timer alerts (when timer sync is off) stay allowed.
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, null,
            false, 0, DEFAULT_STATE, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, "channel_id_deskclock_snooze", null,
            false, 0, DEFAULT_STATE, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            true, 0, DEFAULT_STATE, prefs));
    }

    @Test public void deduplicatesXiaomiTimerAlertWhenNativeTimerAlertsEnabled() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.TIMERS, true
        ));

        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            false, Notification.FLAG_INSISTENT, DEFAULT_STATE, prefs));

        // Ongoing timer countdown and alarm ringing (when alarm alerts are off) stay allowed.
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, null,
            false, 0, DEFAULT_STATE, prefs));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, DEFAULT_STATE, prefs));
    }

    @Test public void deduplicatesXiaomiMessagesWhenNativeSmsIsActive() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.MESSAGES.key, true,
            Config.SMS, true,
            Config.MSG, true
        ));
        var smsReady = new NotificationPolicy.RuntimeState(false, true, false);

        assertFalse(NotificationPolicy.allows("com.android.mms", null, null, false, 0, smsReady, prefs));
        // Google Messages is not bridged by MessagesBridge and stays governed by MSG.
        assertTrue(NotificationPolicy.allows("com.google.android.apps.messaging", null, null, false, 0, smsReady, prefs));
        // If SMS permissions or default app are not ready, do not suppress mirrored SMS.
        assertTrue(NotificationPolicy.allows("com.android.mms", null, null, false, 0, DEFAULT_STATE, prefs));
    }

    @Test public void deduplicatesCalendarAppsWhenNativeEventsAreActive() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.CALENDAR.key, true,
            Config.EVENTS, true,
            Config.CALENDAR, true
        ));
        var calendarReady = new NotificationPolicy.RuntimeState(false, false, true);

        assertFalse(NotificationPolicy.allows("com.android.calendar", "calendar_channel_normal", null, false, 0, calendarReady, prefs));
        assertFalse(NotificationPolicy.allows("com.xiaomi.calendar", null, null, false, 0, calendarReady, prefs));
        assertFalse(NotificationPolicy.allows("com.google.android.calendar", null, null, false, 0, calendarReady, prefs));

        // Without calendar read permission or when EVENTS is disabled, mirrored alerts remain allowed.
        assertTrue(NotificationPolicy.allows("com.android.calendar", "calendar_channel_normal", null, false, 0, DEFAULT_STATE, prefs));
        SharedPreferences eventsOff = fakePrefs(Map.of(
            Config.SyncCategory.CALENDAR.key, true,
            Config.EVENTS, false,
            Config.CALENDAR, true
        ));
        assertTrue(NotificationPolicy.allows("com.android.calendar", "calendar_channel_normal", null, false, 0, calendarReady, eventsOff));
    }

    @Test public void deduplicatesOnlyTodoRemindersFromXiaomiNotesWhenTodosEnabled() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.NOTES, true,
            Config.TODOS, true
        ));

        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, "todo_reminder", null, false, 0, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, "todo_reminder_fullscreen", null, true, 0, DEFAULT_STATE, prefs));

        // Rich note reminders are not synced to the watch Reminder app and remain allowed.
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, "note_reminder", null, false, 0, DEFAULT_STATE, prefs));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, "note_reminder_fullscreen", null, true, 0, DEFAULT_STATE, prefs));

        SharedPreferences todosOff = fakePrefs(Map.of(
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.NOTES, true,
            Config.TODOS, false
        ));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, "todo_reminder", null, false, 0, DEFAULT_STATE, todosOff));
    }

    @Test public void skipsAutoDedupWhenSamsungClockIsInstalledOrCategoriesArePaused() {
        SharedPreferences allOn = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, true,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true
        ));
        var samsungClock = new NotificationPolicy.RuntimeState(true, true, true);
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, samsungClock, allOn));
        assertTrue(NotificationPolicy.allows(
            Config.CLOCK, NotificationPolicy.XIAOMI_TIMER_CHANNEL, Notification.CATEGORY_ALARM,
            true, 0, samsungClock, allOn));

        SharedPreferences allPaused = fakePrefs(Map.of(
            Config.SyncCategory.CLOCK.key, false,
            Config.ALARMS, true,
            Config.RING, true,
            Config.TIMERS, true,
            Config.SyncCategory.MESSAGES.key, false,
            Config.SMS, true,
            Config.SyncCategory.CALENDAR.key, false,
            Config.EVENTS, true,
            Config.SyncCategory.NOTIFICATIONS.key, false,
            Config.TODOS, true
        ));
        assertTrue(NotificationPolicy.allows(Config.CLOCK, NotificationPolicy.XIAOMI_ALARM_CHANNEL, Notification.CATEGORY_ALARM, true, 0, samsungClock, allPaused));
        assertTrue(NotificationPolicy.allows("com.android.mms", null, null, false, 0, samsungClock, allPaused));
        assertTrue(NotificationPolicy.allows("com.android.calendar", null, null, false, 0, samsungClock, allPaused));
        assertTrue(NotificationPolicy.allows(Config.NOTES_APP, "todo_reminder", null, false, 0, samsungClock, allPaused));
    }

    @Test public void stillRespectsExplicitMirrorSwitchesWhenNativeSyncIsInactive() {
        SharedPreferences prefs = fakePrefs(Map.of(
            Config.SyncCategory.MESSAGES.key, true,
            Config.MSG, false,
            Config.SyncCategory.CALENDAR.key, true,
            Config.CALENDAR, false,
            Config.SyncCategory.NOTIFICATIONS.key, true,
            Config.NOTES, false
        ));
        assertFalse(NotificationPolicy.allows("com.android.mms", null, null, false, 0, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows("com.android.calendar", null, null, false, 0, DEFAULT_STATE, prefs));
        assertFalse(NotificationPolicy.allows(Config.NOTES_APP, "note_reminder", null, false, 0, DEFAULT_STATE, prefs));
        assertTrue(NotificationPolicy.allows("com.example.other", null, null, false, 0, DEFAULT_STATE, prefs));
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
