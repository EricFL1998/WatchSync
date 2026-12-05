package io.github.watchsync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
}
