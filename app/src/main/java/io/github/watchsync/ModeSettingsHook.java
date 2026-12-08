package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Samsung answers watch mode requests by forwarding them to the routines app provider. The provider
 * is missing on phones without Samsung Routines, so answer the two calls that carry the mode list
 * and the watch-side mode switch from the HyperModes configuration instead.
 */
final class ModeSettingsHook {
    private static final String TAG = "WatchSync";
    private static final String COMPANION = "com.samsung.android.companionservice.service.SettingsCompanion";
    private static final String GET_MODE_LIST = "get_mode_list";
    private static final String SET_MODE = "set_mode";
    private static final String MODE_LIST = "mode_list";
    private static final String RESULT = "result";
    private static final int ICON_SLEEP = 24;
    private static final int ICON_THEATER = 226;
    private static final int ICON_CUSTOM = 229;

    private ModeSettingsHook() { }

    static void install(WatchModule module, Context context, ClassLoader loader, SharedPreferences prefs) {
        Class<?> companion;
        try {
            companion = Reflect.type(loader, COMPANION);
        } catch (ClassNotFoundException missing) {
            return;
        }
        for (Method method : companion.getDeclaredMethods()) {
            if (!"callBedtimeMethod".equals(method.getName()) || method.getParameterCount() != 4) continue;
            module.hook(method).intercept(chain -> {
                String name = (String) chain.getArg(1);
                String arg = (String) chain.getArg(2);
                Bundle request = (Bundle) chain.getArg(3);
                Log.i(TAG, "native mode setting request: " + name + " arg=" + arg + " keys=" + keys(request));
                Bundle reply = answer(context, prefs, name, arg, request);
                if (reply != null) {
                    Log.i(TAG, "native mode setting answered: " + name + " keys=" + keys(reply));
                    return reply;
                }
                Object result = chain.proceed();
                Log.i(TAG, "native mode setting forwarded: " + name + " -> "
                    + (result instanceof Bundle bundle ? keys(bundle) : "null"));
                return result;
            });
            Log.i(TAG, "native mode setting hook installed");
            return;
        }
    }

    private static Bundle answer(Context context, SharedPreferences prefs, String name, String arg, Bundle request) {
        if (GET_MODE_LIST.equals(name)) return modeList(context, prefs);
        if (SET_MODE.equals(name)) return setMode(context, prefs, request);
        return null;
    }

    private static Bundle modeList(Context context, SharedPreferences prefs) {
        boolean allowModes = prefs.getBoolean(RoutinesTransportBridge.ALLOW_MODES, false);
        boolean allowSleep = prefs.getBoolean(RoutinesTransportBridge.ALLOW_SLEEP, false);
        boolean allowCinema = prefs.getBoolean(SyncProvider.ALLOW_CINEMA, false);
        if (!allowModes && !allowSleep && !allowCinema) return null;
        String raw = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
        if (raw == null) return null;
        try {
            ModeNames.attach(context);
            JSONObject config = HyperModesSource.modeConfig(raw);
            JSONArray modes = config.getJSONArray("modes");
            String activeId = config.isNull("activeModeId") ? null : config.getString("activeModeId");
            JSONArray entries = new JSONArray();
            for (int i = 0; i < modes.length(); i++) {
                JSONObject mode = modes.getJSONObject(i);
                String sourceId = mode.getString("id");
                boolean sleep = "bedtime".equals(sourceId) && "BEDTIME".equals(mode.optString("type"));
                boolean theater = HyperModesSource.CINEMA_ID.equals(sourceId);
                if (!allowModes && !((sleep && allowSleep) || (theater && allowCinema))) continue;
                long id = sleep ? 100L : theater ? 105L : RoutinesTransportCodec.stableId("mode", sourceId);
                entries.put(new JSONObject()
                    .put("modeId", id)
                    .put("displayName", RoutinesTransportCodec.watchModeName(sourceId, mode.optString("name", sourceId)))
                    .put("displayNameResId", JSONObject.NULL)
                    .put("iconId", sleep ? ICON_SLEEP : theater ? ICON_THEATER : ICON_CUSTOM)
                    .put("iconLayoutColor", 0)
                    .put("isRunning", sourceId.equals(activeId))
                    .put("order", i));
            }
            Bundle bundle = new Bundle();
            bundle.putString(MODE_LIST, new JSONObject().put("modes", entries).toString());
            return bundle;
        } catch (Exception invalid) {
            Log.w(TAG, "Unable to build native mode list", invalid);
            return null;
        }
    }

    private static Bundle setMode(Context context, SharedPreferences prefs, Bundle request) {
        if (request == null) return null;
        long watchId = request.getLong("mode_id", -1L);
        if (watchId < 0L) return null;
        boolean active = request.getBoolean("mode_is_running", false);
        boolean allowModes = prefs.getBoolean(RoutinesTransportBridge.ALLOW_MODES, false);
        boolean allowSleep = prefs.getBoolean(RoutinesTransportBridge.ALLOW_SLEEP, false);
        boolean allowCinema = prefs.getBoolean(SyncProvider.ALLOW_CINEMA, false);
        if (!allowModes && !allowSleep && !allowCinema) return null;
        String raw = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
        try {
            String sourceId = RoutinesTransportCodec.resolveModeId(raw, Long.toString(watchId));
            if (sourceId == null || !RoutinesTransportCodec.allowsWatchModeCommand(
                    sourceId, allowModes, allowSleep, allowCinema)) return null;
            Bundle command = new Bundle();
            command.putString("mode_id", sourceId);
            command.putBoolean("active", active);
            command.putLong("issued_at", System.currentTimeMillis());
            SyncProvider.call(context, "hypermodes_watch_mode", null, command);
            Bundle reply = new Bundle();
            reply.putString(RESULT, "success");
            return reply;
        } catch (Exception invalid) {
            Log.w(TAG, "Unable to apply watch mode", invalid);
            return null;
        }
    }

    private static String keys(Bundle bundle) {
        if (bundle == null) return "null";
        StringBuilder out = new StringBuilder();
        for (String key : bundle.keySet()) {
            if (out.length() > 0) out.append(',');
            out.append(key).append('=').append(bundle.get(key));
        }
        return out.toString();
    }
}
