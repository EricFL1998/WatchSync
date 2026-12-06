package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class WatchBatteryBridgeTest {
    @Test public void acceptsValidFreshWatchBatteryAndRejectsStaleOrDisconnected() {
        long now = 1_700_000_000_000L;
        assertTrue(WatchBatteryBridge.isFreshBattery(true, 85, now - 60_000L, now));
        assertTrue(WatchBatteryBridge.isFreshBattery(true, 0, now, now));
        assertTrue(WatchBatteryBridge.isFreshBattery(true, 100, now - 1_799_999L, now));

        assertFalse(WatchBatteryBridge.isFreshBattery(false, 85, now, now));
        assertFalse(WatchBatteryBridge.isFreshBattery(true, -1, now, now));
        assertFalse(WatchBatteryBridge.isFreshBattery(true, 101, now, now));
        assertFalse(WatchBatteryBridge.isFreshBattery(true, 85, 0L, now));
        assertFalse(WatchBatteryBridge.isFreshBattery(true, 85, now - 1_800_001L, now));
        assertFalse(WatchBatteryBridge.isFreshBattery(true, 85, now + 60_001L, now));
    }

    @Test public void parsesNumericBatteryLevelAndDefaultsWatchDisplayName() {
        assertEquals(72, WatchBatteryBridge.parseBatteryLevel("72"));
        assertEquals(0, WatchBatteryBridge.parseBatteryLevel(" 0 "));
        assertEquals(100, WatchBatteryBridge.parseBatteryLevel("100"));
        assertEquals(-1, WatchBatteryBridge.parseBatteryLevel("-1"));
        assertEquals(-1, WatchBatteryBridge.parseBatteryLevel("101"));
        assertEquals(-1, WatchBatteryBridge.parseBatteryLevel(""));
        assertEquals(-1, WatchBatteryBridge.parseBatteryLevel(null));
        assertEquals(-1, WatchBatteryBridge.parseBatteryLevel("abc"));

        assertEquals("Galaxy Watch7", WatchBatteryBridge.displayName("Galaxy Watch7"));
        assertEquals("Galaxy Watch", WatchBatteryBridge.displayName(""));
        assertEquals("Galaxy Watch", WatchBatteryBridge.displayName(null));
    }
}
