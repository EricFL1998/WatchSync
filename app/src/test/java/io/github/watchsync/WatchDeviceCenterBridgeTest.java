package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class WatchDeviceCenterBridgeTest {
    @Test public void matchesEncodedAndRawWatchDid() {
        assertEquals("watchsync%3Agalaxy_watch", WatchDeviceCenterBridge.encodedWatchId());
        assertTrue(WatchDeviceCenterBridge.matchesWatchDid("watchsync:galaxy_watch"));
        assertTrue(WatchDeviceCenterBridge.matchesWatchDid("watchsync%3Agalaxy_watch"));
        assertFalse(WatchDeviceCenterBridge.matchesWatchDid("watchsync%3Aother"));
        assertFalse(WatchDeviceCenterBridge.matchesWatchDid(null));
    }

    @Test public void privateDataDescribesRoundWatchWithStopFind() throws Exception {
        JSONObject data = new JSONObject(WatchDeviceCenterBridge.privateDataJson());
        assertTrue(data.getBoolean("isSupportStopFind"));
        assertEquals(WatchDeviceCenterBridge.WATCH_ICON_RADIUS, data.getInt("radius"));
        assertEquals(WatchDeviceCenterBridge.WATCH_ICON_WIDTH, data.getInt("width"));
        assertEquals(WatchDeviceCenterBridge.WATCH_ICON_HEIGHT, data.getInt("height"));
        assertEquals("Galaxy Watch", data.getString("model"));
        assertEquals(WatchDeviceCenterBridge.WATCH_ICON_RADIUS * 2, data.getInt("width"));
        assertEquals(WatchDeviceCenterBridge.WATCH_ICON_WIDTH, data.getInt("height"));
    }

    @Test public void publishesOnlyConnectedWatchWhenFeatureEnabled() {
        long now = 1_700_000_000_000L;
        var connected = XiaomiHealthDeviceList.resolveDeviceState(
            true, 80, "Galaxy Watch7", now, false, false, now, "已连接", "未连接");
        var disconnected = XiaomiHealthDeviceList.resolveDeviceState(
            false, -1, "Galaxy Watch7", now - 10_000L, false, true, now, "已连接", "未连接");
        assertTrue(WatchDeviceCenterBridge.shouldPublish(true, connected));
        assertFalse(WatchDeviceCenterBridge.shouldPublish(false, connected));
        assertFalse(WatchDeviceCenterBridge.shouldPublish(true, disconnected));
        assertFalse(WatchDeviceCenterBridge.shouldPublish(true, null));
    }

    @Test public void buildsStfFindMessages() throws Exception {
        JSONObject start = new JSONObject(WatchFindBridge.watchFindMessage(true, "watch-uid"));
        assertEquals("stf_startalert_req", start.getString("msg_id"));
        assertEquals("watch-uid", start.getString("deviceId"));
        JSONObject stop = new JSONObject(WatchFindBridge.watchFindMessage(false, ""));
        assertEquals("stf_stopalert_req", stop.getString("msg_id"));
        assertEquals("", stop.getString("deviceId"));
    }
}
