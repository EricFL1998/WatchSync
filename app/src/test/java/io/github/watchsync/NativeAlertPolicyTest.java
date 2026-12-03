package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NativeAlertPolicyTest {
    @Test public void messageSyncPretendsToBeSamsungOnlyAtTheSyncGate() {
        assertTrue(NativeAlertPolicy.allowMessageSync(true, true));
        assertFalse(NativeAlertPolicy.allowMessageSync(false, true));
        assertFalse(NativeAlertPolicy.allowMessageSync(true, false));
        // A global manufacturer spoof would also change SMS projections and send paths.
        assertFalse(NativeAlertPolicy.spoofEntireDevice());
        assertEquals(4, NativeAlertPolicy.smsColumns().length);
        assertEquals("_id", NativeAlertPolicy.smsColumns()[0]);
        assertEquals("body", NativeAlertPolicy.smsColumns()[3]);
    }

    @Test public void xiaomiCalendarAlertBecomesTheWatchCalendarAlarm() {
        var forwarded = NativeAlertPolicy.calendarAlert(
            NativeAlertPolicy.CALENDAR_ALERT, 42L, 7, true, true, true);
        assertEquals(NativeAlertPolicy.CALENDAR_ALERT, forwarded.action());
        assertEquals(42L, forwarded.eventId());
        assertEquals(Config.WATCH, forwarded.targetPackage());

        assertNull(NativeAlertPolicy.calendarAlert(
            NativeAlertPolicy.CALENDAR_ALERT, 42L, 7, true, false, true));
        assertNull(NativeAlertPolicy.calendarAlert(
            "android.intent.action.PROVIDER_CHANGED", 42L, 7, true, true, true));
    }

    @Test public void dueNotesTodoBecomesAWatchReminderNotification() {
        String key = "3f7f3079-9bde-424b-9d3a-cf0252f2428c";
        var alert = NativeAlertPolicy.todoAlert(key, "Collect glasses", 1_700_000_030_000L,
            false, false, true, 1_700_000_000_000L);
        assertEquals(NativeAlertPolicy.REMINDER_ALERT, alert.action());
        assertEquals("notification", alert.subject());
        assertEquals(key, alert.uuid());
        assertEquals("Collect glasses", alert.title());
        assertEquals(1_700_000_030_000L, alert.notificationTime());
        assertEquals(Config.WATCH, alert.targetPackage());
        assertEquals(1, alert.eventStatus());

        assertNull(NativeAlertPolicy.todoAlert(key, "Collect glasses", 1_700_000_030_000L,
            false, false, false, 1_700_000_000_000L));
        assertNull(NativeAlertPolicy.todoAlert(key, "Collect glasses", 1_700_000_030_000L,
            true, false, true, 1_700_000_000_000L));
        assertNull(NativeAlertPolicy.todoAlert(key, "Collect glasses", 1_700_000_000_000L,
            false, false, true, 1_600_000_000_000L));
    }
}
