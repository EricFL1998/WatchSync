package io.github.watchsync;

import java.io.File;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class DiagnosticLogTest {
    private final File root = new File("build/test-diagnostics");
    private final File log = new File(root, "diagnostics.jsonl");

    @After public void removeLog() {
        log.delete();
        root.delete();
    }

    @Test public void sanitizesDeviceIdentifiersAndOtherSecrets() {
        String text = DiagnosticLog.redact("peer 00:13:D6:8B:E5:F9 token abcdefghijk and watch-node-123");
        assertFalse(text.contains("00:13:D6:8B:E5:F9"));
        assertFalse(text.contains("watch-node-123"));
        assertTrue(text.contains("peer 00:…:F9"));
        assertTrue(text.contains("token ab…k"));
    }

    @Test public void appendsFiltersAndCapsEntries() throws Exception {
        for (int i = 0; i < DiagnosticLog.MAX_ENTRIES + 3; i++) {
            DiagnosticLog.append(log, i % 2 == 0 ? "camera" : "health", i % 2 == 0 ? "info" : "error", "event" + i, null);
        }
        List<JSONObject> entries = DiagnosticLog.read(log, null, 0);
        assertEquals(DiagnosticLog.MAX_ENTRIES, entries.size());
        assertEquals("event3", entries.get(0).getString("event"));
        assertEquals("event402", entries.get(entries.size() - 1).getString("event"));
        List<JSONObject> health = DiagnosticLog.read(log, "health", 0);
        assertEquals(DiagnosticLog.MAX_ENTRIES / 2, health.size());
        assertEquals("health", health.get(0).getString("category"));
    }

    @Test public void acceptsBridgedEntriesAndRejectsUnknownCategories() throws Exception {
        JSONObject entry = new JSONObject()
            .put("category", DiagnosticLog.CAMERA)
            .put("level", "info")
            .put("event", "camera_launch");
        DiagnosticLog.append(log, entry.toString());
        List<JSONObject> entries = DiagnosticLog.read(log, DiagnosticLog.CAMERA, 0);
        assertEquals(1, entries.size());
        assertEquals("camera_launch", entries.get(0).getString("event"));

        try {
            DiagnosticLog.append(log, new JSONObject().put("category", "other").toString());
            fail("Unknown categories must not reach the shared log");
        } catch (JSONException expected) {
        }
    }

    @Test public void clearRemovesPersistedEntries() throws Exception {
        DiagnosticLog.append(log, "health", "info", "unlock", null);
        assertEquals(1, DiagnosticLog.read(log, null, 0).size());
        DiagnosticLog.clear(log);
        assertTrue(DiagnosticLog.read(log, null, 0).isEmpty());
    }
}
