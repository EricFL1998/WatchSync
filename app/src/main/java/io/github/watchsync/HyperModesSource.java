package io.github.watchsync;

import android.content.Context;
import android.provider.Settings;
import java.util.HashSet;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class HyperModesSource {
    static final String PACKAGE = "io.github.ericfl1998.hypermodes";
    static final String MODES_KEY = "pixel_routines_full_config";
    static final String ROUTINES_KEY = "hypermodes_automations_config";
    static final String WATCH_MODE_AUTHORITY = PACKAGE + ".provider.watch-modes";
    static final String SETTINGS_WATCH_SET_MODE_METHOD = PACKAGE + ".WATCH_SET_MODE";
    static final String SETTINGS_URI = "content://settings";
    static boolean hasBackgroundControl(Context context) {
        var provider = context.getPackageManager().resolveContentProvider(WATCH_MODE_AUTHORITY, 0);
        return provider != null && PACKAGE.equals(provider.packageName);
    }
    private static final int MAX_CONFIG_LENGTH = 512 * 1024;
    private static final long MAX_WATCH_COMMAND_AGE = 30_000L;
    private static final long WATCH_CLOCK_SKEW = 5_000L;
    private static final String BEDTIME_ID = "bedtime";
    static final String CINEMA_ID = "cinema";

    record Snapshot(int modeCount, boolean bedtimeActive, boolean cinemaActive,
                    int enabledRoutines, long revision, long changedAt) { }

    private HyperModesSource() { }

    static boolean isSupported(Context context) {
        return Config.trustedForSync(Config.info(context, PACKAGE), PACKAGE);
    }

    static Snapshot read(Context context, boolean includeRoutines) {
        if (!isSupported(context)) return null;
        try {
            var resolver = context.getContentResolver();
            String modes = Settings.Global.getString(resolver, MODES_KEY);
            String routines = includeRoutines ? Settings.Global.getString(resolver, ROUTINES_KEY) : null;
            return parse(modes, routines);
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static Snapshot parse(String rawModes, String rawRoutines) {
        try {
            JSONObject config = modeConfig(rawModes);
            String activeId = config.isNull("activeModeId") ? null : config.getString("activeModeId");
            var modes = config.getJSONArray("modes");
            boolean bedtimeActive = false;
            boolean cinemaActive = false;
            for (int i = 0; i < modes.length(); i++) {
                JSONObject mode = modes.getJSONObject(i);
                String id = mode.getString("id");
                if (id.equals(activeId)) {
                    bedtimeActive = BEDTIME_ID.equals(id) && "BEDTIME".equals(mode.getString("type"));
                    cinemaActive = CINEMA_ID.equals(id);
                }
            }
            long revision = config.optLong("revision", 0L);
            long changedAt = config.optLong("activeModeChangedAt", 0L);
            return new Snapshot(modes.length(), bedtimeActive, cinemaActive, enabledRoutines(rawRoutines), revision, changedAt);
        } catch (JSONException invalid) {
            return null;
        }
    }

    static boolean freshWatchCommand(long issuedAt, long now) {
        return issuedAt > 0 && issuedAt >= now - MAX_WATCH_COMMAND_AGE && issuedAt <= now + WATCH_CLOCK_SKEW;
    }

    static JSONObject bedtimeUpdate(String raw, boolean enabled, long issuedAt, long now) throws JSONException {
        if (!freshWatchCommand(issuedAt, now)) return null;
        var config = modeConfig(raw);
        if (issuedAt <= config.optLong("activeModeChangedAt", 0L)) return null;
        boolean alreadyActive = BEDTIME_ID.equals(config.optString("activeModeId"));
        if (alreadyActive == enabled) return null;
        var modes = config.getJSONArray("modes");
        for (int i = 0; i < modes.length(); i++) {
            var mode = modes.getJSONObject(i);
            if (!BEDTIME_ID.equals(mode.getString("id")) || !"BEDTIME".equals(mode.optString("type"))) continue;
            config.put("activeModeId", enabled ? BEDTIME_ID : JSONObject.NULL);
            config.put("activeModeChangedAt", issuedAt);
            if (enabled) config.put("lastModeId", BEDTIME_ID);
            return config;
        }
        return null;
    }

    static JSONObject modeConfig(String raw) throws JSONException {
        if (raw == null || raw.length() > MAX_CONFIG_LENGTH) throw new JSONException("Missing mode configuration");
        var config = new JSONObject(raw);
        if (config.has("version") && config.getInt("version") != 1) {
            throw new JSONException("Unsupported mode configuration version");
        }
        var modes = config.getJSONArray("modes");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < modes.length(); i++) {
            String id = modes.getJSONObject(i).getString("id");
            if (id.isBlank() || !ids.add(id)) throw new JSONException("Invalid mode ID");
        }
        if (!config.isNull("activeModeId") && !ids.contains(config.getString("activeModeId"))) {
            throw new JSONException("Unknown active mode");
        }
        return config;
    }

    static JSONArray routineList(String raw) throws JSONException {
        if (raw == null) return new JSONArray();
        if (raw.length() > MAX_CONFIG_LENGTH) throw new JSONException("Routine configuration is too large");
        var config = new JSONObject(raw);
        int version = config.has("version") ? config.getInt("version") : 2;
        if (version < 1 || version > 2) throw new JSONException("Unsupported routine configuration version");
        var routines = config.getJSONArray("automations");
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < routines.length(); i++) {
            var routine = routines.getJSONObject(i);
            String id = routine.getString("id");
            if (id.isBlank() || !ids.add(id)) throw new JSONException("Invalid routine ID");
            routine.getBoolean("enabled");
        }
        return routines;
    }

    private static int enabledRoutines(String raw) {
        try {
            var routines = routineList(raw);
            int enabled = 0;
            for (int i = 0; i < routines.length(); i++) {
                if (routines.getJSONObject(i).getBoolean("enabled")) enabled++;
            }
            return enabled;
        } catch (JSONException invalid) {
            return -1;
        }
    }
}
