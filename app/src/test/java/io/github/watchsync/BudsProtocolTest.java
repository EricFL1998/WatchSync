package io.github.watchsync;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BudsProtocolTest {
    private static final String XIAOMI_MAC = "AA:BB:CC:11:22:33";
    private static final String SAMSUNG_MAC = "5C:CB:99:F2:80:14";

    @Test public void parsesXiaomiBatteryTripleWithChargingFlagsAndInvalidSentinel() {
        BudsProtocol.BatteryReading reading = BudsProtocol.parseBatteryTriple("208,95,255,+,,,,,,,,,,,,");
        assertNotNull(reading);
        assertEquals(80, reading.left());
        assertTrue(reading.chargingLeft());
        assertEquals(95, reading.right());
        assertFalse(reading.chargingRight());
        assertEquals(-1, reading.caseLevel());
        assertFalse(reading.chargingCase());

        assertNull(BudsProtocol.parseBatteryTriple("255,255,255"));
        assertNull(BudsProtocol.parseBatteryTriple(""));
    }

    @Test public void parsesXiaomiAncModesAndLevelMaps() {
        assertEquals(BudsProtocol.ANC_OFF, BudsProtocol.parseAncMode("0"));
        assertEquals(BudsProtocol.ANC_ON, BudsProtocol.parseAncMode("1"));
        assertEquals(BudsProtocol.ANC_AMBIENT, BudsProtocol.parseAncMode("2"));
        assertEquals(BudsProtocol.ANC_ON, BudsProtocol.parseAncMode("0104"));
        assertEquals(BudsProtocol.ANC_AMBIENT, BudsProtocol.parseAncMode("0201"));
        assertEquals(BudsProtocol.ANC_OFF, BudsProtocol.parseAncMode("0000"));
        assertEquals(BudsProtocol.ANC_UNKNOWN, BudsProtocol.parseAncMode("-1"));

        assertEquals(BudsProtocol.ANC_ON, BudsProtocol.parseAncLevelMap("0102;0000;0200"));
        assertEquals(BudsProtocol.ANC_AMBIENT, BudsProtocol.parseAncLevelMap("0200;0000;0100"));
    }

    @Test public void decodesXiaomiWearBitmaskToSamsungPlacementAndWearing() {
        // Left in ear (0x08), right in open case (0x01)
        BudsProtocol.DeviceState leftEarRightOpenCase = sampleDevice(90, 85, 70, 0x08 | 0x01);
        BudsProtocol.WearReading w1 = BudsProtocol.resolveWear(leftEarRightOpenCase);
        assertTrue(w1.wearingLeft());
        assertFalse(w1.wearingRight());
        assertEquals(BudsProtocol.PLACEMENT_IN_EAR, w1.placementLeft());
        assertEquals(BudsProtocol.PLACEMENT_IN_OPEN_CASE, w1.placementRight());

        // Both in closed case (0x01 | 0x02 | 0x10)
        BudsProtocol.DeviceState bothClosed = sampleDevice(100, 100, 90, 0x01 | 0x02 | 0x10);
        BudsProtocol.WearReading w2 = BudsProtocol.resolveWear(bothClosed);
        assertFalse(w2.wearingLeft());
        assertFalse(w2.wearingRight());
        assertEquals(BudsProtocol.PLACEMENT_IN_CLOSE_CASE, w2.placementLeft());
        assertEquals(BudsProtocol.PLACEMENT_IN_CLOSE_CASE, w2.placementRight());

        // Unknown wear mask (-1) with active non-charging earbuds falls back to in_ear
        BudsProtocol.DeviceState fallback = sampleDevice(80, 75, 60, -1);
        BudsProtocol.WearReading w3 = BudsProtocol.resolveWear(fallback);
        assertTrue(w3.wearingLeft());
        assertTrue(w3.wearingRight());
        assertEquals(BudsProtocol.PLACEMENT_IN_EAR, w3.placementLeft());
        assertEquals(BudsProtocol.PLACEMENT_IN_EAR, w3.placementRight());
    }

    @Test public void buildsWatch7DeviceObjectWithCoupledBatteryAndNoiseControls() {
        BudsProtocol.DeviceState coupled = sampleDevice(90, 84, 65, 0x08 | 0x04);
        JSONObject obj = BudsProtocol.buildDeviceObject(coupled);
        assertEquals(XIAOMI_MAC, obj.optString("address"));
        assertEquals(90, obj.optInt("battery_l"));
        assertEquals(84, obj.optInt("battery_r"));
        assertEquals(65, obj.optInt("battery_c"));
        assertEquals(84, obj.optInt("battery_i"));
        assertTrue(obj.optBoolean("coupled"));
        assertTrue(obj.optBoolean("wearing_l"));
        assertTrue(obj.optBoolean("wearing_r"));
        assertEquals("in_ear", obj.optString("placement_l"));
        assertEquals("in_ear", obj.optString("placement_r"));
        assertEquals(BudsProtocol.ANC_ON, obj.optInt("noise_controls"));
        assertFalse(obj.optBoolean("block_touch"));

        // Large L/R battery gap sets battery_i to -1 while remaining coupled
        BudsProtocol.DeviceState diverged = sampleDevice(95, 50, 65, 0x08 | 0x04);
        JSONObject divergedObj = BudsProtocol.buildDeviceObject(diverged);
        assertTrue(divergedObj.optBoolean("coupled"));
        assertEquals(-1, divergedObj.optInt("battery_i"));
    }

    @Test public void mergesXiaomiEarbudsIntoProviderObjectWithoutBreakingSamsungBuds() throws Exception {
        JSONObject stock = new JSONObject();
        stock.put("version", BudsProtocol.PROTOCOL_VERSION);
        stock.put("last_activated", SAMSUNG_MAC);
        JSONArray stockList = new JSONArray();
        JSONObject samsungBuds = new JSONObject();
        samsungBuds.put("address", SAMSUNG_MAC);
        samsungBuds.put("connected", false);
        samsungBuds.put("name", "Galaxy Buds Pro");
        samsungBuds.put("package_name", "com.samsung.accessory.atticmgr");
        stockList.put(samsungBuds);
        stock.put("connection_list", stockList);

        BudsProtocol.DeviceState xiaomi = sampleDevice(88, 86, 72, 0x08 | 0x04);
        JSONObject merged = BudsProtocol.mergeProviderObject(stock, List.of(xiaomi));
        assertEquals(BudsProtocol.PROTOCOL_VERSION, merged.optInt("version"));
        assertEquals(XIAOMI_MAC, merged.optString("last_activated"));
        JSONArray list = merged.getJSONArray("connection_list");
        assertEquals(2, list.length());
        assertEquals(SAMSUNG_MAC, list.getJSONObject(0).optString("address"));
        JSONObject xiaomiEntry = list.getJSONObject(1);
        assertEquals(XIAOMI_MAC, xiaomiEntry.optString("address"));
        assertTrue(xiaomiEntry.optBoolean("connected"));
        assertEquals(BudsProtocol.VIRTUAL_MODEL_NAME, xiaomiEntry.optString("name"));
        assertEquals("Xiaomi Buds 5", xiaomiEntry.optString("alias"));
        assertEquals(BudsProtocol.VIRTUAL_PACKAGE, xiaomiEntry.optString("package_name"));

        // When real Samsung Buds are connected, keep Samsung Buds as last_activated
        samsungBuds.put("connected", true);
        JSONObject mergedSamsungActive = BudsProtocol.mergeProviderObject(stock, List.of(xiaomi));
        assertEquals(SAMSUNG_MAC, mergedSamsungActive.optString("last_activated"));
    }

    @Test public void parsesSetDeviceCommandsForIntAndStringNoiseControls() throws Exception {
        JSONObject intCmd = new JSONObject()
            .put("msg_id", "set_device")
            .put("req_id", 42)
            .put("extra", new JSONObject()
                .put("address", XIAOMI_MAC.toLowerCase())
                .put("noise_controls", 2)
                .put("block_touch", true));
        BudsProtocol.SetCommand parsed = BudsProtocol.parseSetDeviceCommand(intCmd);
        assertNotNull(parsed);
        assertEquals(XIAOMI_MAC, parsed.address());
        assertEquals(Integer.valueOf(42), parsed.reqId());
        assertEquals(BudsProtocol.ANC_AMBIENT, parsed.ancMode());
        assertEquals(Boolean.TRUE, parsed.blockTouch());

        JSONObject strCmd = new JSONObject()
            .put("msg_id", "set_device")
            .put("extra", new JSONObject()
                .put("address", XIAOMI_MAC)
                .put("noise_controls", "off"));
        BudsProtocol.SetCommand parsedStr = BudsProtocol.parseSetDeviceCommand(strCmd);
        assertNotNull(parsedStr);
        assertEquals(BudsProtocol.ANC_OFF, parsedStr.ancMode());
        assertNull(parsedStr.blockTouch());
    }

    @Test public void roundTripsSerializedDeviceListAndFormatsStatus() {
        BudsProtocol.DeviceState original = sampleDevice(92, 90, 55, 0x08 | 0x04);
        String json = BudsProtocol.serializeDevices(List.of(original));
        List<BudsProtocol.DeviceState> restored = BudsProtocol.deserializeDevices(json);
        assertEquals(1, restored.size());
        assertEquals(original, restored.get(0));
        assertEquals("connected:Xiaomi Buds 5|92|90|55|anc", BudsProtocol.formatStatusSummary(restored));
        assertEquals("no_device", BudsProtocol.formatStatusSummary(List.of()));
    }

    private static BudsProtocol.DeviceState sampleDevice(int l, int r, int c, int wearMask) {
        return new BudsProtocol.DeviceState(
            XIAOMI_MAC, "Xiaomi Buds 5", "Xiaomi Buds 5", true,
            l, r, c, false, false, false,
            BudsProtocol.ANC_ON, wearMask, false, 123456L
        );
    }
}
