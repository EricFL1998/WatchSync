package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class RoutinesTransportCodecTest {
    private static final String MODES = """
        {"version":1,"revision":9,"activeModeChangedAt":100000,"activeModeId":"work","lastModeId":"work",
          "modes":[
            {"id":"bedtime","name":"睡眠","type":"BEDTIME"},
            {"id":"work","name":"工作模式","type":"SCHEDULED"}
          ]}
        """;

    private static final String ROUTINES = """
        {"version":2,"automations":[
          {"id":"open_map","name":"打开地图","enabled":true,"blocks":[{"typeId":"open_app"}]},
          {"id":"wifi_auto","name":"连 Wi-Fi 静音","enabled":true,"blocks":[{"typeId":"trigger_wifi"},{"typeId":"silent"}]},
          {"id":"disabled_manual","name":"已停用","enabled":false,"blocks":[{"typeId":"open_app"}]}
        ]}
        """;

    @Test public void encodesModesAndRoundTripsWatchModeToggleBackToHyperModesId() throws Exception {
        var catalog = RoutinesTransportCodec.encodeModes(MODES, 123_456L);
        JSONObject mirror = new JSONObject(RoutinesTransportCodec.gunzip(catalog.mirrorStateGz()));
        assertTrue(mirror.getBoolean("value_boolean"));

        JSONObject list = new JSONObject(RoutinesTransportCodec.gunzip(catalog.modesGz()));
        JSONArray modes = list.getJSONArray("modes");
        assertEquals(2, modes.length());
        assertEquals("100", modes.getJSONObject(0).getString("id"));
        assertEquals(24, modes.getJSONObject(0).getInt("icon_id"));

        JSONObject workMode = modes.getJSONObject(1);
        assertEquals("工作模式", workMode.getString("display_name"));
        assertEquals(229, workMode.getInt("icon_id"));
        String workWatchId = workMode.getString("id");

        JSONObject current = new JSONObject(RoutinesTransportCodec.gunzip(catalog.currentStateGz()));
        assertEquals(workWatchId, current.getString("id"));
        assertTrue(current.getBoolean("is_running"));

        byte[] watchOff = RoutinesTransportCodec.gzip(new JSONObject()
            .put("id", workWatchId).put("is_running", false).put("timestamp", 200_000L));
        var cmd = RoutinesTransportCodec.decodeWatchModeState(watchOff, MODES, 200_000L);
        assertNotNull(cmd);
        assertEquals("work", cmd.modeId());
        assertFalse(cmd.active());
        assertEquals(200_000L, cmd.issuedAt());

        byte[] watchSetOn = RoutinesTransportCodec.gzip(new JSONObject()
            .put("mode_id", "100").put("request_time", 201_000L));
        var setCmd = RoutinesTransportCodec.decodeWatchModeRequest(watchSetOn, MODES, 201_000L);
        assertNotNull(setCmd);
        assertEquals("bedtime", setCmd.modeId());
        assertTrue(setCmd.active());
    }

    @Test public void encodesOnlyEnabledManualRoutinesAndMapsWatchRoutineStartBack() throws Exception {
        var catalog = RoutinesTransportCodec.encodeRoutines(ROUTINES);
        assertEquals(1, catalog.legacyEntries().size());
        assertEquals(1, catalog.dataListEntries().length);

        JSONObject legacy = new JSONObject(catalog.legacyEntries().get(0));
        assertEquals("打开地图", legacy.getString("name"));
        long uuid = legacy.getLong("uuid");

        JSONObject tm = new JSONObject(catalog.dataListEntries()[0]);
        assertEquals(uuid, tm.getJSONObject("routine_info").getLong("uuid"));

        var startCmd = RoutinesTransportCodec.decodeRoutineStart(
            Long.toString(uuid).getBytes(StandardCharsets.UTF_8), ROUTINES);
        assertNotNull(startCmd);
        assertEquals("open_map", startCmd.automationId());
        assertEquals(uuid, startCmd.routineUuid());

        var unknownCmd = RoutinesTransportCodec.decodeRoutineStart(
            "999999999".getBytes(StandardCharsets.UTF_8), ROUTINES);
        assertNotNull(unknownCmd);
        assertNull(unknownCmd.automationId());
        assertEquals(999999999L, unknownCmd.routineUuid());

        JSONObject status = new JSONObject(new String(
            RoutinesTransportCodec.executionStatusPayload(uuid, 1), StandardCharsets.UTF_8));
        assertEquals(uuid, status.getLong("uuid"));
        assertEquals(1, status.getInt("execution_status"));
    }

    @Test public void prefersNewerToggleTimeAndAllowsSleepModeWhenOnlySleepSyncIsEnabled() throws Exception {
        byte[] watchSleepOn = RoutinesTransportCodec.gzip(new JSONObject()
            .put("id", "100")
            .put("is_running", true)
            .put("timestamp", 150_000L)
            .put("toggle_time", 205_000L));
        var cmd = RoutinesTransportCodec.decodeWatchModeState(watchSleepOn, MODES, 206_000L);
        assertNotNull(cmd);
        assertEquals("bedtime", cmd.modeId());
        assertTrue(cmd.active());
        assertEquals(205_000L, cmd.issuedAt());

        assertTrue(RoutinesTransportCodec.allowsWatchModeCommand("bedtime", false, true));
        assertFalse(RoutinesTransportCodec.allowsWatchModeCommand("work", false, true));
        assertTrue(RoutinesTransportCodec.allowsWatchModeCommand("work", true, false));
        assertFalse(RoutinesTransportCodec.allowsWatchModeCommand("bedtime", false, false));
    }
}
