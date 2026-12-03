package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NativeAlertPolicyTest {
    @Test public void messageSyncPretendsToBeSamsungOnlyAtTheSyncGate() {
        assertTrue(NativeAlertPolicy.allowMessageSync(true, true));
        assertFalse(NativeAlertPolicy.allowMessageSync(false, true));
        assertFalse(NativeAlertPolicy.allowMessageSync(true, false));
        // A global manufacturer spoof would also change SMS projections and send paths.
        assertFalse(NativeAlertPolicy.spoofEntireDevice());
    }

    @Test public void samsungSmsColumnsAreFilledFromXiaomiRows() {
        String[] asked = {"thread_id", "date", "body", "address", "protocol",
            "callback_number", "group_id", "hidden", "sim_slot", "sim_imsi", "_id"};
        assertEquals(java.util.List.of("thread_id", "date", "body", "address", "protocol", "sim_id", "_id"),
            java.util.Arrays.asList(NativeAlertPolicy.queryColumns(asked)));

        int slot = NativeAlertPolicy.slotIndex(42L, id -> id == 42 ? 1 : -1);
        assertEquals(1, NativeAlertPolicy.virtualValue("sim_slot", slot));
        assertEquals(0, NativeAlertPolicy.slotIndex(73L, id -> -1));
        assertEquals(0, NativeAlertPolicy.slotIndex(-1L, id -> 1));
        assertEquals(0, NativeAlertPolicy.slotIndex(Long.MAX_VALUE, id -> 1));
        assertEquals("", NativeAlertPolicy.virtualValue("sim_imsi", slot));
        assertEquals("", NativeAlertPolicy.virtualValue("callback_number", slot));
        assertEquals(0, NativeAlertPolicy.virtualValue("group_id", slot));
        assertEquals(0, NativeAlertPolicy.virtualValue("hidden", slot));
    }

}
