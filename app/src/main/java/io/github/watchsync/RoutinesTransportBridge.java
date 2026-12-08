package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

final class RoutinesTransportBridge {
    private static final String TAG = "WatchSync";
    static final String AUTHORITY = "com.samsung.android.app.routines.transport";
    static final Uri TRANSPORT_URI = Uri.parse("content://" + AUTHORITY);
    static final String ALLOW_MODES = "allow_hypermodes_modes";
    static final String ALLOW_SLEEP = "allow_hypermodes_sleep";
    static final String ALLOW_AUTOMATIONS = "allow_hypermodes_automations";
    static final String STATUS_KEY = "status_routines_transport";
    private static final String PATH_MIRROR_STATE = "/mode/settings/mirror-state";
    private static final String PATH_MODE_ALL = "/mode/state/all";
    private static final String PATH_MODE_CURRENT = "/mode/state/current";
    private static final String PATH_UPDATE_SETTINGS = "/updateAppSettings";
    private static final String PATH_UPDATE_ROUTINES = "/updateRoutines";
    private static final String PATH_ROUTINE_LIST = "/routine/routine-data-list";

    interface CommandSink {
        void enqueueModeCommand(String modeId, boolean active, long issuedAt);
        void enqueueAutomationCommand(String automationId, long routineUuid, String nodeId, long issuedAt);
    }

    private final Context context;
    private final SharedPreferences state;
    private final CommandSink sink;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean syncQueued = new AtomicBoolean();
    private final AtomicBoolean forcePending = new AtomicBoolean();
    private String lastModesFingerprint;
    private String lastRoutinesFingerprint;
    private String localNodeId;
    private String lastStatus;

    RoutinesTransportBridge(Context context, SharedPreferences state, CommandSink sink) {
        this.context = context.getApplicationContext();
        this.state = state;
        this.sink = sink;
    }

    void start() {
        ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange) {
                scheduleSync(false);
            }
        };
        try {
            var resolver = context.getContentResolver();
            resolver.registerContentObserver(Settings.Global.getUriFor(HyperModesSource.MODES_KEY), false, observer);
            resolver.registerContentObserver(Settings.Global.getUriFor(HyperModesSource.ROUTINES_KEY), false, observer);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to observe HyperModes settings", e);
        }
        scheduleSync(false);
    }

    void scheduleSync(boolean force) {
        if (force) forcePending.set(true);
        if (!syncQueued.compareAndSet(false, true)) return;
        worker.execute(() -> {
            syncQueued.set(false);
            boolean forced = forcePending.getAndSet(false);
            syncSafely(forced);
        });
    }

    void onInboundEvent(String eventType, Bundle payload) {
        if (eventType == null || payload == null) return;
        Bundle copy = new Bundle(payload);
        worker.execute(() -> {
            try {
                handleInbound(eventType, copy);
            } catch (Exception e) {
                Log.w(TAG, "Failed handling routines transport event " + eventType, e);
            }
        });
    }

    void sendExecutionStatus(String nodeId, long uuid, int status) {
        if (nodeId == null || nodeId.isEmpty()) return;
        worker.execute(() -> {
            try {
                Bundle extras = new Bundle();
                extras.putString("node_id", nodeId);
                extras.putByteArray("data", RoutinesTransportCodec.executionStatusPayload(uuid, status));
                callTransport("send_message", "executionStatus", extras);
            } catch (Exception e) {
                Log.w(TAG, "Failed sending routine executionStatus", e);
            }
        });
    }

    private void syncSafely(boolean force) {
        try {
            syncNow(force);
        } catch (Exception e) {
            Log.w(TAG, "Routines transport sync failed", e);
            setStatus("waiting_watch");
        }
    }

    private void syncNow(boolean force) throws Exception {
        boolean allowModes = state.getBoolean(ALLOW_MODES, false);
        boolean allowSleep = state.getBoolean(ALLOW_SLEEP, false);
        boolean allowCinema = state.getBoolean(SyncProvider.ALLOW_CINEMA, false);
        boolean allowAnyMode = allowModes || allowSleep || allowCinema;
        boolean allowRoutines = state.getBoolean(ALLOW_AUTOMATIONS, false);
        if (!allowAnyMode && !allowRoutines) {
            lastModesFingerprint = null;
            lastRoutinesFingerprint = null;
            setStatus(null);
            return;
        }
        if (Config.routinesHostStatusOf(context) != Config.RoutinesHostStatus.TRANSPORT_READY) {
            lastModesFingerprint = null;
            lastRoutinesFingerprint = null;
            setStatus("host_unavailable");
            return;
        }
        if (Config.info(context, HyperModesSource.PACKAGE) == null) {
            setStatus("waiting_source");
            return;
        }
        Bundle ping = callTransport("ping", null, null);
        if (ping == null || !ping.getBoolean("ok")) {
            setStatus("waiting_watch");
            return;
        }
        localNodeId = ping.getString("local_node_id", localNodeId);

        Bundle nodesResp = callTransport("get_nodes", null, null);
        ArrayList<String> nodes = nodesResp != null && nodesResp.getBoolean("ok")
            ? nodesResp.getStringArrayList("node_ids") : null;
        boolean watchConnected = nodes != null && !nodes.isEmpty();

        var resolver = context.getContentResolver();
        boolean pushedAny = false;
        boolean sourceMissing = false;

        if (allowAnyMode) {
            String rawModes = Settings.Global.getString(resolver, HyperModesSource.MODES_KEY);
            if (rawModes == null) {
                sourceMissing = true;
            } else {
                long now = System.currentTimeMillis();
                ModeNames.attach(context);
                RoutinesTransportCodec.ModeCatalog catalog = RoutinesTransportCodec.encodeModes(
                    rawModes, now, allowModes, allowSleep, allowCinema);
                if (force || !watchConnected || !Objects.equals(lastModesFingerprint, catalog.fingerprint())) {
                    if (putData(PATH_MIRROR_STATE, catalog.mirrorStateGz())
                            && putData(PATH_MODE_ALL, catalog.modesGz())
                            && (catalog.currentStateGz() == null || putData(PATH_MODE_CURRENT, catalog.currentStateGz()))) {
                        lastModesFingerprint = watchConnected ? catalog.fingerprint() : null;
                        pushedAny = true;
                    } else {
                        setStatus("waiting_watch");
                        return;
                    }
                }
            }
        } else {
            lastModesFingerprint = null;
        }

        if (allowRoutines) {
            String rawRoutines = Settings.Global.getString(resolver, HyperModesSource.ROUTINES_KEY);
            RoutinesTransportCodec.RoutineCatalog catalog = RoutinesTransportCodec.encodeRoutines(rawRoutines);
            if (force || !Objects.equals(lastRoutinesFingerprint, catalog.fingerprint())) {
                String stamp = Long.toString(System.currentTimeMillis());
                Bundle settings = new Bundle();
                settings.putBoolean("master_switch_enabled", true);
                settings.putString("timestamp", stamp);

                Bundle legacy = new Bundle();
                legacy.putStringArrayList("routines_data_string_array", catalog.legacyEntries());
                legacy.putString("timestamp", stamp);

                Bundle list = new Bundle();
                list.putStringArray("DATA_KEY_ROUTINE_DATA_LIST", catalog.dataListEntries());

                if (putDataMap(PATH_UPDATE_SETTINGS, settings)
                        && putDataMap(PATH_UPDATE_ROUTINES, legacy)
                        && putDataMap(PATH_ROUTINE_LIST, list)) {
                    lastRoutinesFingerprint = catalog.fingerprint();
                    pushedAny = true;
                } else {
                    setStatus("waiting_watch");
                    return;
                }
            }
        } else {
            lastRoutinesFingerprint = null;
        }

        if (sourceMissing && !pushedAny) {
            setStatus("waiting_source");
        } else if (watchConnected) {
            setStatus("ready");
        } else {
            setStatus("waiting_watch");
        }
    }

    private void handleInbound(String eventType, Bundle payload) {
        if (Config.routinesHostStatusOf(context) != Config.RoutinesHostStatus.TRANSPORT_READY) return;
        boolean allowModes = state.getBoolean(ALLOW_MODES, false);
        boolean allowSleep = state.getBoolean(ALLOW_SLEEP, false);
        boolean allowCinema = state.getBoolean(SyncProvider.ALLOW_CINEMA, false);
        boolean allowRoutines = state.getBoolean(ALLOW_AUTOMATIONS, false);
        if (!allowModes && !allowSleep && !allowCinema && !allowRoutines) return;

        String rawPath = payload.getString("path", "");
        String path = rawPath.startsWith("/") ? rawPath : "/" + rawPath;
        String nodeId = payload.getString("node_id", "");

        if ("capability".equals(eventType)) {
            ArrayList<String> nodes = payload.getStringArrayList("node_ids");
            if (nodes != null && !nodes.isEmpty()) {
                scheduleSync(true);
            }
            return;
        }

        if ("data_changed".equals(eventType)) {
            if ((!allowModes && !allowSleep && !allowCinema) || !PATH_MODE_CURRENT.equals(path)) return;
            if (localNodeId == null) {
                Bundle ping = callTransport("ping", null, null);
                if (ping != null && ping.getBoolean("ok")) localNodeId = ping.getString("local_node_id");
            }
            if (nodeId != null && !nodeId.isEmpty() && nodeId.equals(localNodeId)) return;
            String rawModes = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
            RoutinesTransportCodec.WatchModeCommand cmd = RoutinesTransportCodec.decodeWatchModeState(
                payload.getByteArray("data"), rawModes, System.currentTimeMillis());
            if (cmd != null && RoutinesTransportCodec.allowsWatchModeCommand(cmd.modeId(), allowModes, allowSleep, allowCinema)) {
                sink.enqueueModeCommand(cmd.modeId(), cmd.active(), cmd.issuedAt());
            }
            return;
        }

        if (!"message".equals(eventType)) return;

        switch (path) {
            case "/mode/request/refresh-state-all", "/mode/request/refresh-state-current", "/mode/request/current" -> {
                if (allowModes || allowSleep || allowCinema) scheduleSync(true);
            }
            case "/mode/request/set-on-phone" -> {
                if (!allowModes && !allowSleep && !allowCinema) return;
                String rawModes = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
                RoutinesTransportCodec.WatchModeCommand cmd = RoutinesTransportCodec.decodeWatchModeRequest(
                    payload.getByteArray("data"), rawModes, System.currentTimeMillis());
                if (cmd != null && RoutinesTransportCodec.allowsWatchModeCommand(cmd.modeId(), allowModes, allowSleep, allowCinema)) {
                    sink.enqueueModeCommand(cmd.modeId(), cmd.active(), cmd.issuedAt());
                }
            }
            case "/requestRoutine", "/requestMasterSwitchEnabled" -> {
                if (allowRoutines) scheduleSync(true);
            }
            case "/routineStart" -> {
                if (!allowRoutines) return;
                String rawRoutines = Settings.Global.getString(context.getContentResolver(), HyperModesSource.ROUTINES_KEY);
                RoutinesTransportCodec.WatchRoutineCommand cmd = RoutinesTransportCodec.decodeRoutineStart(
                    payload.getByteArray("data"), rawRoutines);
                if (cmd == null) return;
                if (cmd.automationId() == null) {
                    sendExecutionStatus(nodeId, cmd.routineUuid(), -1);
                } else {
                    sink.enqueueAutomationCommand(cmd.automationId(), cmd.routineUuid(), nodeId, System.currentTimeMillis());
                }
            }
            default -> { }
        }
    }

    private boolean putData(String path, byte[] data) {
        Bundle extras = new Bundle();
        extras.putByteArray("data", data);
        extras.putBoolean("urgent", true);
        Bundle result = callTransport("put_data", path, extras);
        return result != null && result.getBoolean("ok");
    }

    private boolean putDataMap(String path, Bundle entries) {
        entries.putBoolean("_urgent", true);
        Bundle result = callTransport("put_data_map", path, entries);
        return result != null && result.getBoolean("ok");
    }

    private Bundle callTransport(String method, String arg, Bundle extras) {
        try {
            return context.getContentResolver().call(TRANSPORT_URI, method, arg, extras);
        } catch (RuntimeException e) {
            Log.d(TAG, "Routines transport call " + method + " unavailable: " + e.getMessage());
            return null;
        }
    }

    private void setStatus(String value) {
        if (Objects.equals(lastStatus, value)) return;
        lastStatus = value;
        var edit = state.edit();
        if (value == null) edit.remove(STATUS_KEY);
        else edit.putString(STATUS_KEY, value);
        edit.apply();
    }
}
