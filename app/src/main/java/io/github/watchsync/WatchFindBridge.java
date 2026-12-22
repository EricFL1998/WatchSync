package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Routes Fusion Device Center's find-watch action to the Galaxy Watch find service. */
final class WatchFindBridge {
    private static final String TAG = "WatchSync";
    static final String WATCH_FIND_PATH = "/w_stf";
    static final String MSG_START = "stf_startalert_req";
    static final String MSG_STOP = "stf_stopalert_req";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "WatchFindBridge");
        thread.setDaemon(true);
        return thread;
    });

    private WatchFindBridge() { }

    static String watchFindMessage(boolean start, String uid) throws Exception {
        return new JSONObject()
            .put("msg_id", start ? MSG_START : MSG_STOP)
            .put("deviceId", uid == null ? "" : uid)
            .toString();
    }

    private static String watchUid(ClassLoader loader) {
        try {
            Class<?> prefType = Reflect.type(loader,
                "com.samsung.android.companionapps.stfinder.utils.STFPrefUtils");
            Object instance = prefType.getMethod("getInstance").invoke(null);
            Method connectingWith = prefType.getMethod("getConnectingWith");
            Object uid = connectingWith.invoke(instance);
            if (!(uid instanceof String text) || text.isEmpty()) {
                uid = prefType.getMethod("getLastConnectedDeviceID").invoke(instance);
            }
            return uid instanceof String text ? text : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static boolean sendFind(Context app, ClassLoader loader, WearWire wire, SharedPreferences prefs, boolean start) {
        if (prefs == null || !prefs.getBoolean(Config.XIAOMI_DEVICE_CENTER, false)) return false;
        try {
            wire.bind(app);
            String uid = watchUid(loader);
            byte[] payload = watchFindMessage(start, uid).getBytes(StandardCharsets.UTF_8);
            Object nodes = wire.connectedNodes();
            int count = 0;
            boolean sent = false;
            if (nodes instanceof Collection<?> collection) {
                for (Object node : collection) {
                    String nodeId = wire.nodeId(node);
                    if (nodeId == null) continue;
                    count++;
                    wire.send(nodeId, WATCH_FIND_PATH, payload);
                    sent = true;
                }
            }
            Log.i(TAG, "Fusion find start=" + start + " uidLength=" + uid.length()
                + " nodes=" + count + " sent=" + sent);
            return sent;
        } catch (Throwable failure) {
            Log.w(TAG, "Unable to send watch find request", failure);
            return false;
        }
    }

    private static void drain(Context app, ClassLoader loader, WearWire wire, SharedPreferences prefs) {
        WORKER.execute(() -> WatchModule.safely("process watch find command", () -> {
            while (true) {
                Bundle command;
                try {
                    command = SyncProvider.call(app, "watch_find_take", null, null);
                } catch (RuntimeException unavailable) {
                    return;
                }
                String id = command == null ? null : command.getString("id");
                if (id == null) return;
                boolean start = command.getBoolean("start", true);
                boolean ok = sendFind(app, loader, wire, prefs, start);
                Bundle result = new Bundle();
                result.putBoolean("ok", ok);
                try {
                    SyncProvider.call(app, "watch_find_result", id, result);
                } catch (RuntimeException ignored) { }
            }
        }));
    }

    static void install(WatchModule module, Context app, ClassLoader loader, SharedPreferences prefs) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        WearWire wire = WearWire.of(loader);
        try {
            wire.bind(app);
        } catch (Throwable ignored) { }
        try {
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) {
                    drain(app, loader, wire, prefs);
                }
            };
            app.getContentResolver().registerContentObserver(SyncProvider.WATCH_FIND_EVENT, false, observer);
        } catch (RuntimeException failure) {
            Log.d(TAG, "Unable to observe watch find commands", failure);
        }
        drain(app, loader, wire, prefs);
    }
}
