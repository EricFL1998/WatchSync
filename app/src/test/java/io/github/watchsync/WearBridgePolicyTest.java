package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class WearBridgePolicyTest {
    @Test public void forwardsClockAlertsWithoutDependingOnSamsungClockNotificationToggle() {
        assertTrue(WearBridge.shouldForwardClockAlert(false, true));
        assertFalse(WearBridge.shouldForwardClockAlert(true, true));
        assertFalse(WearBridge.shouldForwardClockAlert(false, false));
    }

    @Test public void blocksPluginFromDisablingWatchBedtimeSyncWhileSleepSyncIsOn() {
        assertTrue(WearBridge.shouldBlockBedtimeSyncDisable(true, false));
        assertFalse(WearBridge.shouldBlockBedtimeSyncDisable(true, true));
        assertFalse(WearBridge.shouldBlockBedtimeSyncDisable(false, false));
        assertFalse(WearBridge.shouldBlockBedtimeSyncDisable(false, true));
    }

    @Test public void alarmPayloadUsesRingingSnoozeCountAndCustomDurationFormat() throws Exception {
        JSONObject row = new JSONObject()
            .put("id", WearBridge.WAKE_ID)
            .put("hour", 7)
            .put("minute", 30)
            .put("days", 31)
            .put("enabled", true)
            .put("label", "Wake up")
            .put("alert", 1700000000000L)
            .put("snooze_minutes", 5);
        JSONObject idle = WearBridge.alarmJson(row, false);
        assertEquals(0, idle.getInt("snzCount"));
        assertEquals(1, idle.getInt("snz"));
        assertEquals(3, idle.getInt("snzRepeat"));
        assertEquals(1005, idle.getInt("snzDuration"));

        JSONObject ringing = WearBridge.alarmJson(row, true);
        assertEquals(1, ringing.getInt("snzCount"));
        assertEquals(1005, ringing.getInt("snzDuration"));

        JSONObject fallback = new JSONObject(row.toString()).put("snooze_minutes", 0);
        assertEquals(1010, WearBridge.alarmJson(fallback, true).getInt("snzDuration"));
    }

    @Test public void ownsRingingAlarmAcceptsWakeAlarmWhenBedtimeSyncIsEnabled() {
        assertTrue(WearBridge.ownsRingingAlarm(WearBridge.WAKE_ID, false, true));
        assertFalse(WearBridge.ownsRingingAlarm(WearBridge.WAKE_ID, true, false));
        assertTrue(WearBridge.ownsRingingAlarm(1_650_000_001, true, false));
        assertFalse(WearBridge.ownsRingingAlarm(1_650_000_001, false, true));
        assertFalse(WearBridge.ownsRingingAlarm(42, true, true));
    }
}
