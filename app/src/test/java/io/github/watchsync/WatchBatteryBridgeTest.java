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

    @Test public void mergesGalaxyWatchRowWithExistingXiaomiDevicesWithoutDuplicates() {
        String[] cols = {"device_name", "device_battery", "device_type", "device_icon"};
        var existing = java.util.List.<Object[]>of(
            new Object[]{"Xiaomi Band 9", 64, 1, "icon_band"}
        );
        var merged = WatchBatteryBridge.mergeDeviceStatusRows(cols, existing, "Galaxy Watch7", 88);
        assertEquals(2, merged.size());
        assertEquals("Xiaomi Band 9", merged.get(0)[0]);
        assertEquals("Galaxy Watch7", merged.get(1)[0]);
        assertEquals(88, merged.get(1)[1]);
        assertEquals(WatchBatteryBridge.WATCH_DEVICE_TYPE, merged.get(1)[2]);

        var deduped = WatchBatteryBridge.mergeDeviceStatusRows(cols, merged, "Galaxy Watch7", 88);
        assertEquals(2, deduped.size());
    }

    @Test public void resolvesXiaomiHealthDeviceListStateAndInsertPosition() {
        long now = 1_700_000_000_000L;
        var connected = XiaomiHealthDeviceList.resolveDeviceState(
            true, 76, "Galaxy Watch7", now - 5_000L, false, false, now, "已连接", "未连接");
        assertTrue(connected.visible());
        assertTrue(connected.connected());
        assertEquals("Galaxy Watch7", connected.name());
        assertEquals(76, connected.battery());
        assertEquals("已连接 · 76%", connected.statusText());

        var disconnected = XiaomiHealthDeviceList.resolveDeviceState(
            false, -1, "Galaxy Watch7", now - 10_000L, false, true, now, "已连接", "未连接");
        assertTrue(disconnected.visible());
        assertFalse(disconnected.connected());
        assertEquals(-1, disconnected.battery());
        assertEquals("未连接", disconnected.statusText());

        var hidden = XiaomiHealthDeviceList.resolveDeviceState(
            false, -1, "", 0L, false, false, now, "已连接", "未连接");
        assertFalse(hidden.visible());

        assertEquals(1, XiaomiHealthDeviceList.insertPositionBeforeAddCard(
            java.util.List.of("mi_did_1", "did-1")));
        assertEquals(0, XiaomiHealthDeviceList.insertPositionBeforeAddCard(
            java.util.List.of("did-1")));
        assertEquals(1, XiaomiHealthDeviceList.insertPositionBeforeAddCard(
            java.util.List.of("mi_did_1")));
    }
}
