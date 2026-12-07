package io.github.watchsync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Pure protocol mapper between Xiaomi TWS headset state (com.xiaomi.bluetooth)
 * and Samsung Watch7's stock Buds Controller Wear Data Layer protocol (/indicator_buds).
 */
final class BudsProtocol {
    static final String PATH = "/indicator_buds";
    static final int PROTOCOL_VERSION = 21112300;
    // Galaxy Buds2 supports L/R/Case battery, wearing/placement, ANC/Ambient/Off, and touch lock on Watch7.
    static final String VIRTUAL_PACKAGE = "com.samsung.accessory.berrymgr";
    static final String VIRTUAL_MODEL_NAME = "Galaxy Buds2";

    static final int ANC_UNKNOWN = -1;
    static final int ANC_OFF = 0;
    static final int ANC_ON = 1;
    static final int ANC_AMBIENT = 2;

    static final String PLACEMENT_IN_EAR = "in_ear";
    static final String PLACEMENT_OUTSIDE = "outside";
    static final String PLACEMENT_IN_OPEN_CASE = "in_open_case";
    static final String PLACEMENT_IN_CLOSE_CASE = "in_close_case";

    private static final int BATTERY_INVALID = 255;
    private static final int BATTERY_CHARGING_MASK = 0x80;
    private static final int BATTERY_VALUE_MASK = 0x7F;
    private static final int COUPLED_DIFF_THRESHOLD = 15;

    private BudsProtocol() { }

    record BatteryReading(int left, int right, int caseLevel,
                          boolean chargingLeft, boolean chargingRight, boolean chargingCase) {
        boolean hasAny() {
            return left >= 0 || right >= 0 || caseLevel >= 0;
        }
    }

    record WearReading(boolean wearingLeft, boolean wearingRight,
                       String placementLeft, String placementRight) { }

    record SetCommand(String address, Integer reqId, int ancMode, Boolean blockTouch) { }

    record DeviceState(
        String address,
        String name,
        String alias,
        boolean connected,
        int batteryLeft,
        int batteryRight,
        int batteryCase,
        boolean chargingLeft,
        boolean chargingRight,
        boolean chargingCase,
        int ancMode,
        int wearMask,
        boolean blockTouch,
        long updatedAt
    ) {
        DeviceState withAncMode(int newAncMode, long now) {
            return new DeviceState(address, name, alias, connected,
                batteryLeft, batteryRight, batteryCase,
                chargingLeft, chargingRight, chargingCase,
                newAncMode, wearMask, blockTouch, now);
        }

        DeviceState withBlockTouch(boolean newBlockTouch, long now) {
            return new DeviceState(address, name, alias, connected,
                batteryLeft, batteryRight, batteryCase,
                chargingLeft, chargingRight, chargingCase,
                ancMode, wearMask, newBlockTouch, now);
        }

        String displayName() {
            if (alias != null && !alias.isBlank()) return alias.trim();
            if (name != null && !name.isBlank()) return name.trim();
            return "Xiaomi Buds";
        }
    }

    static String normalizeAddress(String address) {
        if (address == null) return "";
        String trimmed = address.trim().toUpperCase(Locale.ROOT);
        if (trimmed.length() != 17) return "";
        for (int i = 0; i < 17; i++) {
            char c = trimmed.charAt(i);
            if (i % 3 == 2) {
                if (c != ':') return "";
            } else {
                boolean hex = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
                if (!hex) return "";
            }
        }
        return trimmed;
    }

    static int decodeBatteryByte(String token) {
        if (token == null) return -1;
        String trimmed = token.trim();
        if (trimmed.isEmpty()) return -1;
        try {
            int raw = Integer.parseInt(trimmed);
            if (raw < 0 || raw == BATTERY_INVALID) return -1;
            int level = raw & BATTERY_VALUE_MASK;
            return level <= 100 ? level : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static boolean decodeBatteryCharging(String token) {
        if (token == null) return false;
        String trimmed = token.trim();
        if (trimmed.isEmpty()) return false;
        try {
            int raw = Integer.parseInt(trimmed);
            return raw >= 0 && raw != BATTERY_INVALID && (raw & BATTERY_CHARGING_MASK) != 0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /**
     * Parses Xiaomi's "L,R,Box" battery string (or 16-field MMA callback CSV starting with L,R,Box).
     */
    static BatteryReading parseBatteryTriple(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String[] parts = raw.split(",", -1);
        if (parts.length < 3) return null;
        int left = decodeBatteryByte(parts[0]);
        int right = decodeBatteryByte(parts[1]);
        int box = decodeBatteryByte(parts[2]);
        boolean cLeft = decodeBatteryCharging(parts[0]);
        boolean cRight = decodeBatteryCharging(parts[1]);
        boolean cBox = decodeBatteryCharging(parts[2]);
        BatteryReading reading = new BatteryReading(left, right, box, cLeft, cRight, cBox);
        return reading.hasAny() ? reading : null;
    }

    /**
     * Parses Xiaomi ANC state from cached single-digit ("0"/"1"/"2"),
     * 4-char hex ANC level ("0000"/"0102"/"0200"/"0104"), or numeric token.
     */
    static int parseAncMode(String raw) {
        if (raw == null) return ANC_UNKNOWN;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty() || "-1".equals(s)) return ANC_UNKNOWN;
        if ("0".equals(s) || "off".equals(s) || s.startsWith("00")) return ANC_OFF;
        if ("1".equals(s) || "anc".equals(s) || "noise_canceling".equals(s) || s.startsWith("01")) return ANC_ON;
        if ("2".equals(s) || "ambient".equals(s) || "ambient_sound".equals(s)
                || "transparent".equals(s) || s.startsWith("02")) return ANC_AMBIENT;
        return ANC_UNKNOWN;
    }

    /**
     * Extracts ANC mode from Xiaomi's semicolon-separated ANC_LEVEL_CACHED_CONFIG
     * where the first 4-char entry is the most recently active level (e.g. "0102;0000;0200").
     */
    static int parseAncLevelMap(String raw) {
        if (raw == null || raw.isBlank()) return ANC_UNKNOWN;
        String[] parts = raw.split(";");
        for (String part : parts) {
            int parsed = parseAncMode(part);
            if (parsed != ANC_UNKNOWN) return parsed;
        }
        return ANC_UNKNOWN;
    }

    /**
     * Decodes Xiaomi's in-ear / in-case bitmask (from FIND_MY_EARBUD_STATE / miui_headset_wear_state_*).
     * Bit 0 (0x01): right in case, Bit 1 (0x02): left in case,
     * Bit 2 (0x04): right in ear,  Bit 3 (0x08): left in ear,
     * Bit 4 (0x10): case lid closed.
     */
    static WearReading resolveWear(DeviceState device) {
        int mask = device.wearMask();
        if (mask >= 0) {
            boolean rightInCase = (mask & 0x01) != 0;
            boolean leftInCase = (mask & 0x02) != 0;
            boolean rightInEar = (mask & 0x04) != 0 && !rightInCase;
            boolean leftInEar = (mask & 0x08) != 0 && !leftInCase;
            boolean lidClosed = (mask & 0x10) != 0;
            String casePlacement = lidClosed ? PLACEMENT_IN_CLOSE_CASE : PLACEMENT_IN_OPEN_CASE;
            String placeL = leftInEar ? PLACEMENT_IN_EAR : (leftInCase ? casePlacement : PLACEMENT_OUTSIDE);
            String placeR = rightInEar ? PLACEMENT_IN_EAR : (rightInCase ? casePlacement : PLACEMENT_OUTSIDE);
            return new WearReading(leftInEar, rightInEar, placeL, placeR);
        }
        // Fallback when wear sensor data is absent: infer from active battery / charging state so
        // Watch7's Buds Controller keeps noise control buttons interactive for connected earbuds.
        boolean leftOut = device.batteryLeft() >= 0 && !device.chargingLeft();
        boolean rightOut = device.batteryRight() >= 0 && !device.chargingRight();
        boolean assumeBothWorn = device.connected() && !leftOut && !rightOut
            && device.batteryLeft() < 0 && device.batteryRight() < 0;
        boolean wearL = leftOut || assumeBothWorn;
        boolean wearR = rightOut || assumeBothWorn;
        String placeL = wearL ? PLACEMENT_IN_EAR : (device.chargingLeft() ? PLACEMENT_IN_OPEN_CASE : PLACEMENT_OUTSIDE);
        String placeR = wearR ? PLACEMENT_IN_EAR : (device.chargingRight() ? PLACEMENT_IN_OPEN_CASE : PLACEMENT_OUTSIDE);
        return new WearReading(wearL, wearR, placeL, placeR);
    }

    static JSONObject mergeProviderObject(JSONObject stockProvider, List<DeviceState> xiaomiDevices) {
        JSONObject merged = new JSONObject();
        JSONArray connectionList = new JSONArray();
        Map<String, Boolean> stockAddresses = new LinkedHashMap<>();
        String stockLastActivated = null;
        boolean stockHasConnected = false;

        if (stockProvider != null) {
            stockLastActivated = stockProvider.optString("last_activated", "");
            if (stockLastActivated.isEmpty() || "null".equalsIgnoreCase(stockLastActivated)) {
                stockLastActivated = null;
            }
            JSONArray stockList = stockProvider.optJSONArray("connection_list");
            if (stockList != null) {
                for (int i = 0; i < stockList.length(); i++) {
                    JSONObject item = stockList.optJSONObject(i);
                    if (item == null) continue;
                    String addr = normalizeAddress(item.optString("address", ""));
                    if (addr.isEmpty()) continue;
                    boolean conn = item.optBoolean("connected", false);
                    stockAddresses.put(addr, conn);
                    if (conn) stockHasConnected = true;
                    try {
                        connectionList.put(new JSONObject(item.toString()));
                    } catch (JSONException ignored) { }
                }
            }
        }

        String connectedXiaomi = null;
        String firstXiaomi = null;
        if (xiaomiDevices != null) {
            for (DeviceState device : xiaomiDevices) {
                String addr = normalizeAddress(device.address());
                if (addr.isEmpty() || stockAddresses.containsKey(addr)) continue;
                if (firstXiaomi == null) firstXiaomi = addr;
                if (device.connected() && connectedXiaomi == null) connectedXiaomi = addr;
                try {
                    JSONObject entry = new JSONObject();
                    String display = device.displayName();
                    entry.put("address", addr);
                    entry.put("connected", device.connected());
                    entry.put("name", VIRTUAL_MODEL_NAME);
                    entry.put("alias", display);
                    entry.put("bt_name", device.name() == null || device.name().isBlank() ? display : device.name());
                    entry.put("bt_alias", display);
                    entry.put("package_name", VIRTUAL_PACKAGE);
                    connectionList.put(entry);
                } catch (JSONException ignored) { }
            }
        }

        String lastActivated;
        if (stockHasConnected && stockLastActivated != null) {
            lastActivated = stockLastActivated;
        } else if (connectedXiaomi != null) {
            lastActivated = connectedXiaomi;
        } else if (stockLastActivated != null) {
            lastActivated = stockLastActivated;
        } else {
            lastActivated = firstXiaomi;
        }

        try {
            int version = stockProvider == null ? PROTOCOL_VERSION : stockProvider.optInt("version", PROTOCOL_VERSION);
            merged.put("version", version > 0 ? version : PROTOCOL_VERSION);
            if (lastActivated != null) {
                merged.put("last_activated", lastActivated);
            }
            merged.put("connection_list", connectionList);
        } catch (JSONException ignored) { }
        return merged;
    }

    static JSONObject buildDeviceObject(DeviceState device) {
        JSONObject obj = new JSONObject();
        String addr = normalizeAddress(device.address());
        int left = clampBattery(device.batteryLeft());
        int right = clampBattery(device.batteryRight());
        int box = clampBattery(device.batteryCase());
        boolean coupled = left >= 0 && right >= 0;
        int integrated = coupled && Math.abs(left - right) < COUPLED_DIFF_THRESHOLD
            ? Math.min(left, right) : -1;
        WearReading wear = resolveWear(device);
        int noiseControls = device.ancMode() >= ANC_OFF && device.ancMode() <= ANC_AMBIENT
            ? device.ancMode() : ANC_OFF;
        try {
            obj.put("address", addr);
            obj.put("battery_l", left);
            obj.put("battery_r", right);
            obj.put("battery_c", box);
            obj.put("battery_i", integrated);
            obj.put("coupled", coupled);
            obj.put("wearing_l", wear.wearingLeft());
            obj.put("wearing_r", wear.wearingRight());
            obj.put("placement_l", wear.placementLeft());
            obj.put("placement_r", wear.placementRight());
            obj.put("noise_controls", noiseControls);
            obj.put("block_touch", device.blockTouch());
            obj.put("color", 0);
        } catch (JSONException ignored) { }
        return obj;
    }

    static SetCommand parseSetDeviceCommand(JSONObject msg) {
        if (msg == null) return null;
        JSONObject extra = msg.optJSONObject("extra");
        if (extra == null) return null;
        String address = normalizeAddress(extra.optString("address", ""));
        if (address.isEmpty()) return null;
        Integer reqId = msg.has("req_id") && !msg.isNull("req_id") ? msg.optInt("req_id") : null;
        int ancMode = ANC_UNKNOWN;
        if (extra.has("noise_controls") && !extra.isNull("noise_controls")) {
            Object raw = extra.opt("noise_controls");
            if (raw instanceof Number number) {
                int code = number.intValue();
                if (code == ANC_OFF) ancMode = ANC_OFF;
                else if (code == ANC_ON || code == 3) ancMode = ANC_ON;
                else if (code == ANC_AMBIENT) ancMode = ANC_AMBIENT;
            } else if (raw instanceof String text) {
                ancMode = parseAncMode(text);
                if (ancMode == ANC_UNKNOWN && "3".equals(text.trim())) ancMode = ANC_ON;
            }
        }
        Boolean blockTouch = null;
        if (extra.has("block_touch") && !extra.isNull("block_touch")) {
            Object raw = extra.opt("block_touch");
            if (raw instanceof Boolean bool) {
                blockTouch = bool;
            } else if (raw instanceof String text) {
                if ("true".equalsIgnoreCase(text.trim())) blockTouch = Boolean.TRUE;
                else if ("false".equalsIgnoreCase(text.trim())) blockTouch = Boolean.FALSE;
            }
        }
        return new SetCommand(address, reqId, ancMode, blockTouch);
    }

    static JSONObject buildMessage(String msgId, Integer reqId, Object extra, String error) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("msg_id", msgId);
            if (reqId != null) obj.put("req_id", reqId);
            if (extra != null) obj.put("extra", extra);
            if (error != null) obj.put("error", error);
        } catch (JSONException ignored) { }
        return obj;
    }

    static String serializeDevices(List<DeviceState> devices) {
        JSONArray array = new JSONArray();
        if (devices != null) {
            for (DeviceState device : devices) {
                String addr = normalizeAddress(device.address());
                if (addr.isEmpty()) continue;
                try {
                    JSONObject item = new JSONObject();
                    item.put("address", addr);
                    item.put("name", device.name() == null ? "" : device.name());
                    item.put("alias", device.alias() == null ? "" : device.alias());
                    item.put("connected", device.connected());
                    item.put("battery_l", clampBattery(device.batteryLeft()));
                    item.put("battery_r", clampBattery(device.batteryRight()));
                    item.put("battery_c", clampBattery(device.batteryCase()));
                    item.put("charging_l", device.chargingLeft());
                    item.put("charging_r", device.chargingRight());
                    item.put("charging_c", device.chargingCase());
                    item.put("anc_mode", device.ancMode());
                    item.put("wear_mask", device.wearMask());
                    item.put("block_touch", device.blockTouch());
                    item.put("updated_at", device.updatedAt());
                    array.put(item);
                } catch (JSONException ignored) { }
            }
        }
        return array.toString();
    }

    static List<DeviceState> deserializeDevices(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            JSONArray array = new JSONArray(json);
            List<DeviceState> devices = new ArrayList<>(array.length());
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String addr = normalizeAddress(item.optString("address", ""));
                if (addr.isEmpty()) continue;
                devices.add(new DeviceState(
                    addr,
                    item.optString("name", ""),
                    item.optString("alias", ""),
                    item.optBoolean("connected", false),
                    item.optInt("battery_l", -1),
                    item.optInt("battery_r", -1),
                    item.optInt("battery_c", -1),
                    item.optBoolean("charging_l", false),
                    item.optBoolean("charging_r", false),
                    item.optBoolean("charging_c", false),
                    item.optInt("anc_mode", ANC_UNKNOWN),
                    item.optInt("wear_mask", -1),
                    item.optBoolean("block_touch", false),
                    item.optLong("updated_at", 0L)
                ));
            }
            return devices;
        } catch (JSONException ignored) {
            return Collections.emptyList();
        }
    }

    static String formatStatusSummary(List<DeviceState> devices) {
        if (devices == null || devices.isEmpty()) return "no_device";
        DeviceState active = null;
        for (DeviceState device : devices) {
            if (device.connected()) {
                active = device;
                break;
            }
        }
        if (active == null) return "disconnected:" + devices.get(0).displayName();
        String anc = switch (active.ancMode()) {
            case ANC_OFF -> "off";
            case ANC_ON -> "anc";
            case ANC_AMBIENT -> "ambient";
            default -> "unknown";
        };
        return "connected:" + active.displayName()
            + "|" + active.batteryLeft()
            + "|" + active.batteryRight()
            + "|" + active.batteryCase()
            + "|" + anc;
    }

    private static int clampBattery(int value) {
        return value >= 0 && value <= 100 ? value : -1;
    }
}
