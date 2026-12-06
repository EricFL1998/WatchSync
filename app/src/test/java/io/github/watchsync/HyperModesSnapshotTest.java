package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.json.JSONObject;

public class HyperModesSnapshotTest {
    private static final String MODES = """
        {"version":1,"revision":8,"activeModeChangedAt":100000,"activeModeId":"work","lastModeId":"work",
          "modes":[{"id":"bedtime","type":"BEDTIME"},{"id":"work","type":"SCHEDULED"}],
          "dismissedModes":{"work":80000}}
        """;

    @Test public void mapsWatchBedtimeOnAndOffToHyperModesState() throws Exception {
        var enabled = HyperModesSource.bedtimeUpdate(MODES, true, 101_000, 101_000);
        assertEquals("bedtime", enabled.getString("activeModeId"));
        assertEquals("bedtime", enabled.getString("lastModeId"));
        assertEquals(101_000L, enabled.getLong("activeModeChangedAt"));
        assertEquals(8, enabled.getLong("revision"));
        assertEquals(80_000, enabled.getJSONObject("dismissedModes").getLong("work"));

        var disabled = HyperModesSource.bedtimeUpdate(enabled.toString(), false, 102_000, 102_000);
        assertTrue(disabled.isNull("activeModeId"));
        assertEquals("bedtime", disabled.getString("lastModeId"));
        assertEquals(102_000L, disabled.getLong("activeModeChangedAt"));
    }

    @Test public void ignoresOldCommandsAndDoesNotDeactivateAnotherMode() throws Exception {
        assertNull(HyperModesSource.bedtimeUpdate(MODES, false, 101_000, 101_000));
        assertNull(HyperModesSource.bedtimeUpdate(MODES, true, 99_000, 101_000));
        assertNull(HyperModesSource.bedtimeUpdate(MODES, true, 101_000, 160_000));
        assertNull(HyperModesSource.bedtimeUpdate(MODES, true, 110_000, 101_000));

        var noBedtime = new JSONObject(MODES);
        noBedtime.getJSONArray("modes").remove(0);
        assertNull(HyperModesSource.bedtimeUpdate(noBedtime.toString(), true, 101_000, 101_000));
    }

    @Test public void readsRunningBedtimeAndAutomationCount() {
        var snapshot = HyperModesSource.parse("""
            {"activeModeId":"bedtime","modes":[{"id":"bedtime","type":"BEDTIME"},
              {"id":"drive","type":"DYNAMIC_TRIGGER"}]}
            """, """
            {"version":2,"automations":[{"id":"manual","enabled":true,"blocks":[{"typeId":"send_intent"}]},
              {"id":"disabled","enabled":false}]}
            """);
        assertTrue(snapshot.bedtimeActive());
        assertEquals(2, snapshot.modeCount());
        assertEquals(1, snapshot.enabledRoutines());
    }

    @Test public void ignoresTheActiveStateOfOtherModes() {
        var snapshot = HyperModesSource.parse("""
            {"activeModeId":"drive","modes":[{"id":"bedtime","type":"BEDTIME"},
              {"id":"drive","type":"DYNAMIC_TRIGGER"},{"id":"cinema","type":"CUSTOM"}]}
            """, null);
        assertFalse(snapshot.bedtimeActive());
        assertFalse(snapshot.cinemaActive());
        assertEquals(0, snapshot.enabledRoutines());
    }

    @Test public void readsRunningCinemaModeIndependentlyOfBedtime() {
        var snapshot = HyperModesSource.parse("""
            {"activeModeId":"cinema","modes":[{"id":"bedtime","type":"BEDTIME"},
              {"id":"cinema","type":"CUSTOM"}]}
            """, null);
        assertFalse(snapshot.bedtimeActive());
        assertTrue(snapshot.cinemaActive());
    }

    @Test public void invalidOrMissingModesAreUnavailableRatherThanInactive() {
        assertNull(HyperModesSource.parse("{}", null));
        assertNull(HyperModesSource.parse(null, null));
        assertNull(HyperModesSource.parse("""
            {"activeModeId":"missing","modes":[{"id":"bedtime","type":"BEDTIME"}]}
            """, null));
    }

    @Test public void readsModeTransitionTimeFromVersionedConfig() {
        var snapshot = HyperModesSource.parse("""
            {"version":1,"revision":8,"activeModeChangedAt":1902345000,
              "activeModeId":null,"modes":[{"id":"bedtime","type":"BEDTIME"}]}
            """, null);
        assertFalse(snapshot.bedtimeActive());
        assertEquals(8, snapshot.revision());
        assertEquals(1902345000L, snapshot.changedAt());
        assertEquals(0L, HyperModesSource.parse("{\"modes\":[]}", null).changedAt());
        assertNull(HyperModesSource.parse("{\"version\":2,\"modes\":[]}", null));
    }

    @Test public void unsupportedRoutineSchemaDoesNotInvalidateModes() {
        var snapshot = HyperModesSource.parse("""
            {"activeModeId":null,"modes":[]}
            """, """
            {"version":3,"automations":[{"id":"future","enabled":true}]}
            """);
        assertFalse(snapshot.bedtimeActive());
        assertEquals(-1, snapshot.enabledRoutines());
    }
}
