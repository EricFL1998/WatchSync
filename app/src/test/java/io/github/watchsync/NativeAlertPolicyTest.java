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
        assertEquals(0, NativeAlertPolicy.virtualValue("reserved", slot));
        assertEquals("", NativeAlertPolicy.virtualValue("correlation_tag", slot));

        String[] idProj = {"_id", "read", "type", "address", "protocol", "date", "reserved"};
        assertEquals(java.util.List.of("_id", "read", "type", "address", "protocol", "date"),
            java.util.Arrays.asList(NativeAlertPolicy.queryColumns(idProj)));
    }

    @Test public void sanitizesSamsungOnlySmsAndMmsWhereClausesWithoutDroppingBindArgs() {
        String recvWhere = "(type = 1 AND address != 'CBmessages' AND thread_id NOT NULL AND app_id!=-1 "
            + "AND ((date>? AND protocol != 0) OR _id>?) AND hidden = 0 AND (using_mode = 0 OR using_mode IS NULL)) "
            + "AND bin_info != 1";
        String cleanRecv = NativeAlertPolicy.sanitizeSmsSelection(recvWhere);
        assertFalse(cleanRecv.contains("app_id"));
        assertFalse(cleanRecv.contains("hidden"));
        assertFalse(cleanRecv.contains("using_mode"));
        assertFalse(cleanRecv.contains("bin_info"));
        assertEquals(2, cleanRecv.chars().filter(c -> c == '?').count());

        String sentWhere = "(type = 2 AND ( group_id is null or group_id <= 0) AND thread_id NOT NULL "
            + "AND _id>? AND date>? AND hidden=0 AND (using_mode = 0 OR using_mode IS NULL)) "
            + "AND (app_id !=-1 AND app_id !=910208)";
        String cleanSent = NativeAlertPolicy.sanitizeSmsSelection(sentWhere);
        assertFalse(cleanSent.contains("group_id"));
        assertFalse(cleanSent.contains("app_id"));
        assertFalse(cleanSent.contains("hidden"));
        assertFalse(cleanSent.contains("using_mode"));
        assertEquals(2, cleanSent.chars().filter(c -> c == '?').count());

        String ddmWhere = "(type = 2 AND status=0 AND _id >? AND (using_mode = 0 OR using_mode IS NULL)) "
            + "AND delivery_date NOT NULL";
        String cleanDdm = NativeAlertPolicy.sanitizeSmsSelection(ddmWhere);
        assertFalse(cleanDdm.contains("delivery_date"));
        assertTrue(cleanDdm.contains("0=1"));
        assertEquals(1, cleanDdm.chars().filter(c -> c == '?').count());

        String reservedWhere = "reserved = 0 and ((group_type is null and type = 2) or group_type = 2) AND _id IN (1)";
        String cleanReserved = NativeAlertPolicy.sanitizeSmsSelection(reservedWhere);
        assertFalse(cleanReserved.contains("reserved"));
        assertFalse(cleanReserved.contains("group_type"));
        assertTrue(cleanReserved.contains("(type = 2)"));
    }

}
