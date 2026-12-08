package io.github.watchsync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RoutinesTransportCodec {
    private static final long SLEEP_MODE_ID = 100L;
    private static final long THEATER_MODE_ID = 105L;
    private static final int BED_ICON = 23;
    private static final int DND_ICON = 25;
    private static final int DRIVING_ICON = 9;
    private static final int THEATER_ICON = 226;
    private static final int CUSTOM_MODE_ICON = 229;
    private static final int MAX_UNZIPPED_BYTES = 512 * 1024;

    record ModeCatalog(byte[] mirrorStateGz, byte[] modesGz, byte[] currentStateGz, String fingerprint) { }

    record RoutineCatalog(ArrayList<String> legacyEntries, String[] dataListEntries, String fingerprint) { }

    record WatchModeCommand(String modeId, boolean active, long issuedAt) { }

    record WatchRoutineCommand(String automationId, long routineUuid) { }

    private RoutinesTransportCodec() { }

    static ModeCatalog encodeModes(String rawModes, long now) throws JSONException, IOException {
        return encodeModes(rawModes, now, true, true, true);
    }

    static ModeCatalog encodeModes(String rawModes, long now, boolean includeAll, boolean includeSleep, boolean includeCinema)
            throws JSONException, IOException {
        JSONObject config = HyperModesSource.modeConfig(rawModes);
        JSONArray modes = config.getJSONArray("modes");
        String activeId = config.isNull("activeModeId") ? null : config.getString("activeModeId");
        String selectedId = activeId == null && !config.isNull("lastModeId")
            ? config.getString("lastModeId") : activeId;
        long changedAt = config.optLong("activeModeChangedAt", 0L);
        long toggleTime = changedAt > 0L ? changedAt : now;
        JSONArray entries = new JSONArray();
        Set<Long> ids = new HashSet<>();
        String firstWatchId = null;
        JSONObject current = null;
        for (int i = 0; i < modes.length(); i++) {
            JSONObject mode = modes.getJSONObject(i);
            String sourceId = mode.getString("id");
            String name = watchModeName(sourceId, mode.optString("name", sourceId));
            boolean sleep = "bedtime".equals(sourceId) && "BEDTIME".equals(mode.optString("type"));
            boolean theater = HyperModesSource.CINEMA_ID.equals(sourceId);
            if (!includeAll && !((sleep && includeSleep) || (theater && includeCinema))) continue;
            long id = sleep ? SLEEP_MODE_ID : theater ? THEATER_MODE_ID : stableId("mode", sourceId);
            if (!ids.add(id)) throw new JSONException("Duplicate watch mode ID");
            String watchId = Long.toString(id);
            if (firstWatchId == null) firstWatchId = watchId;
            entries.put(new JSONObject()
                .put("id", watchId)
                .put("display_name", name)
                .put("is_not_set", false)
                .put("icon_id", watchModeIcon(sourceId, sleep, theater))
                .put("icon_layout_color", 0)
                .put("watch_action_groups", new JSONArray())
                .put("watch_actions", new JSONArray())
                .put("phone_conditions", new JSONArray()));
            if (sourceId.equals(selectedId)) {
                current = new JSONObject()
                    .put("id", watchId)
                    .put("is_running", activeId != null)
                    .put("description", "")
                    .put("timestamp", now)
                    .put("toggle_time", toggleTime);
            }
        }
        if (current == null && firstWatchId != null) {
            current = new JSONObject()
                .put("id", firstWatchId)
                .put("is_running", false)
                .put("description", "")
                .put("timestamp", now)
                .put("toggle_time", changedAt > 0L ? changedAt : 0L);
        }
        JSONObject modeList = new JSONObject().put("modes", entries);
        JSONObject mirror = new JSONObject()
            .put("value_boolean", true)
            .put("hash_id", Long.toString(now));
        String fingerprint = modeList + "|" + activeId + "|" + selectedId + "|" + changedAt
            + "|" + includeAll + "|" + includeSleep + "|" + includeCinema;
        return new ModeCatalog(
            gzip(mirror),
            gzip(modeList),
            current != null ? gzip(current) : null,
            fingerprint
        );
    }

    static RoutineCatalog encodeRoutines(String rawRoutines) throws JSONException {
        JSONArray routines = HyperModesSource.routineList(rawRoutines);
        ArrayList<String> legacy = new ArrayList<>();
        List<String> dataList = new ArrayList<>();
        Set<Integer> localIds = new HashSet<>();
        Set<Long> uuids = new HashSet<>();
        for (int i = 0; i < routines.length(); i++) {
            JSONObject routine = routines.getJSONObject(i);
            if (!routine.getBoolean("enabled") || !isManual(routine.optJSONArray("blocks"))) continue;
            String sourceId = routine.getString("id");
            String name = routine.optString("name", sourceId);
            long uuid = stableId("routine", sourceId);
            int localId = (int) (uuid & Integer.MAX_VALUE);
            if (localId == 0 || !localIds.add(localId) || !uuids.add(uuid)) {
                throw new JSONException("Duplicate watch routine ID");
            }
            int hashCode = Objects.hash(name, 0, Boolean.FALSE);
            legacy.add(new JSONObject()
                .put("uuid", uuid)
                .put("name", name)
                .put("status", false)
                .put("icon_layout_color", 0)
                .put("hashcode", hashCode)
                .put("icon_hash_code", 0)
                .put("is_enabled", true)
                .put("routine_actions", "")
                .toString());
            JSONObject info = new JSONObject()
                .put("id", localId)
                .put("uuid", uuid)
                .put("name", name)
                .put("is_enabled", true)
                .put("tag", "")
                .put("image_hash_code", 0)
                .put("order", dataList.size())
                .put("toggle_time", 0L)
                .put("transmission_data_version", 0);
            dataList.add(new JSONObject()
                .put("routine_info", info)
                .put("conditions", new JSONArray())
                .put("actions", new JSONArray())
                .put("is_deleted", false)
                .put("transmission_data_version", 0)
                .toString());
        }
        String fingerprint = String.join("\n", legacy);
        return new RoutineCatalog(legacy, dataList.toArray(String[]::new), fingerprint);
    }

    static WatchModeCommand decodeWatchModeState(byte[] gzipped, String rawModes, long fallbackNow) {
        if (gzipped == null || gzipped.length == 0 || rawModes == null) return null;
        try {
            JSONObject json = new JSONObject(gunzip(gzipped));
            String watchId = json.optString("id", "");
            if (watchId.isEmpty() || !json.has("is_running")) return null;
            String sourceId = resolveModeId(rawModes, watchId);
            if (sourceId == null) return null;
            long ts = Math.max(json.optLong("timestamp", 0L), json.optLong("toggle_time", 0L));
            if (ts <= 0L) ts = fallbackNow;
            return new WatchModeCommand(sourceId, json.getBoolean("is_running"), ts);
        } catch (Exception invalid) {
            return null;
        }
    }

    static boolean allowsWatchModeCommand(String modeId, boolean allowModes, boolean allowSleep, boolean allowCinema) {
        if (modeId == null || modeId.isBlank()) return false;
        if (allowModes) return true;
        if (allowSleep && "bedtime".equals(modeId)) return true;
        return allowCinema && HyperModesSource.CINEMA_ID.equals(modeId);
    }

    static WatchModeCommand decodeWatchModeRequest(byte[] gzipped, String rawModes, long fallbackNow) {
        if (gzipped == null || gzipped.length == 0 || rawModes == null) return null;
        try {
            JSONObject json = new JSONObject(gunzip(gzipped));
            String watchId = json.optString("mode_id", json.optString("id", ""));
            if (watchId.isEmpty()) return null;
            String sourceId = resolveModeId(rawModes, watchId);
            if (sourceId == null) return null;
            long ts = json.optLong("request_time", json.optLong("timestamp", 0L));
            if (ts <= 0L) ts = fallbackNow;
            return new WatchModeCommand(sourceId, true, ts);
        } catch (Exception invalid) {
            return null;
        }
    }

    static WatchRoutineCommand decodeRoutineStart(byte[] utf8, String rawRoutines) {
        if (utf8 == null || utf8.length == 0) return null;
        try {
            String text = new String(utf8, StandardCharsets.UTF_8).trim();
            long uuid;
            if (text.startsWith("{")) {
                uuid = new JSONObject(text).getLong("uuid");
            } else {
                uuid = Long.parseLong(text);
            }
            String automationId = resolveRoutineId(rawRoutines, uuid);
            return new WatchRoutineCommand(automationId, uuid);
        } catch (Exception invalid) {
            return null;
        }
    }

    static String resolveModeId(String rawModes, String watchId) throws JSONException {
        JSONObject config = HyperModesSource.modeConfig(rawModes);
        JSONArray modes = config.getJSONArray("modes");
        for (int i = 0; i < modes.length(); i++) {
            JSONObject mode = modes.getJSONObject(i);
            String sourceId = mode.getString("id");
            boolean sleep = "bedtime".equals(sourceId) && "BEDTIME".equals(mode.optString("type"));
            boolean theater = HyperModesSource.CINEMA_ID.equals(sourceId);
            long id = sleep ? SLEEP_MODE_ID : theater ? THEATER_MODE_ID : stableId("mode", sourceId);
            if (watchId.equals(Long.toString(id))) return sourceId;
        }
        return null;
    }

    static String resolveRoutineId(String rawRoutines, long uuid) throws JSONException {
        if (rawRoutines == null) return null;
        JSONArray routines = HyperModesSource.routineList(rawRoutines);
        for (int i = 0; i < routines.length(); i++) {
            JSONObject routine = routines.getJSONObject(i);
            if (!routine.getBoolean("enabled") || !isManual(routine.optJSONArray("blocks"))) continue;
            String sourceId = routine.getString("id");
            if (stableId("routine", sourceId) == uuid) return sourceId;
        }
        return null;
    }

    static byte[] executionStatusPayload(long uuid, int status) {
        try {
            return new JSONObject()
                .put("uuid", uuid)
                .put("execution_status", status)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static boolean isManual(JSONArray blocks) throws JSONException {
        if (blocks == null || blocks.length() == 0) return false;
        for (int i = 0; i < blocks.length(); i++) {
            if (blocks.getJSONObject(i).getString("typeId").startsWith("trigger_")) return false;
        }
        return true;
    }

    private static int watchModeIcon(String sourceId, boolean sleep, boolean theater) {
        if (sleep) return BED_ICON;
        if (theater) return THEATER_ICON;
        return switch (sourceId) {
            case "dnd" -> DND_ICON;
            case "driving" -> DRIVING_ICON;
            default -> CUSTOM_MODE_ICON;
        };
    }

    static String watchModeName(String sourceId, String fallback) {
        return ModeNames.resolve(sourceId, fallback);
    }

    static long stableId(String namespace, String id) {
        long hash = UUID.nameUUIDFromBytes((namespace + ":" + id).getBytes(StandardCharsets.UTF_8))
            .getMostSignificantBits();
        return (hash & 0x3fff_ffff_ffff_ffffL) | 0x4000_0000_0000_0000L;
    }

    static byte[] gzip(JSONObject json) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
            gzip.write(json.toString().getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    static String gunzip(byte[] data) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = gzip.read(buf)) >= 0) {
                total += read;
                if (total > MAX_UNZIPPED_BYTES) throw new IOException("GZIP payload too large");
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
