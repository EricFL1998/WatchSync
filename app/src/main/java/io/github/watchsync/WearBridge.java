package io.github.watchsync;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class WearBridge {
    static final int WAKE_ID = 1_600_000_001;
    static final String GMS = "com.google.android.gms.wearable.";
    static final String DND_PATH = "/w_module_sec_watch_setting/phone/dnd/dnd_turn_on_now";
    static final String ROUTINE_ACTION_PATH = "/routine/actionHandler/runAction";
    private static final String BEDTIME_STATE_PATH = "/w_module_sec_watch_setting/bedtime/turn_on_now";
    private static final String THEATER_STATE_PATH = "/w_module_sec_watch_setting/advanced/theater_mode/enabled";
    private static final String MODE_MIRROR_STATE_PATH = "/mode/settings/mirror-state";
    private static final String MODE_ALL_PATH = "/mode/state/all";
    private static final String MODE_CURRENT_PATH = "/mode/state/current";
    private static final String[] MODE_HOST_CAPABILITIES = {
        "capability_mode_mirroring_host_device",
        "capability_host_support_watch_routine_action",
        "capability_host_support_watch_tile"
    };
    private static final String BEDTIME_SYNC_PATH = "/w_module_sec_watch_setting/bedtime/sync_bedtime_mode";
    private static final String HYPERMODES_BEDTIME_OWNER = "hypermodes_bedtime_owner";
    private static final String HYPERMODES_CINEMA_OWNER = "hypermodes_cinema_owner";
    private static final String ALARM_ITEM = "/c_alarm/item/";
    private static final String CLOCK_INFO = "/c_alarm/clockpackage_info";
    static final String ALARM_CAPABILITY = "/w_alarm/capability";
    private static final String TIMER_CAPABILITY = "/w_timer/capability";
    // The stock watch requires this compatibility level for basic remote alarm operations.
    private static final int ALARM_PROTOCOL_VERSION = 1_211_504_000;
    private static final Class<?>[] NONE = {};
    private final Context context;
    private final ClassLoader loader;
    private final WearWire wire;
    private final SharedPreferences options;
    private final SharedPreferences ledger;
    private final java.util.concurrent.ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.ScheduledExecutorService cameraWorker = Executors.newSingleThreadScheduledExecutor();
    private final java.util.concurrent.ExecutorService hyperModesWorker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean hyperModesRefreshQueued = new AtomicBoolean();
    private final AtomicLong hyperModesConnectionVersion = new AtomicLong();
    final StockWatchCamera stockCamera;
    final WeatherBridge weather;
    private final Map<Integer, String> sentPayloads = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, String> sentRows = new HashMap<>();
    private final Set<Integer> published;
    private final SharedPreferences.OnSharedPreferenceChangeListener optionListener;
    private volatile boolean advertised;
    private static final String ALARM_STOP = "/c_alarm/stopped";
    private static final String TIMER_STOP = "/c_timer/stopped";
    private final ClockStops clockStops;
    private DndState lastDnd;
    private String lastCities;
    private String lastSleepSchedule;
    private HyperModesDelivery lastHyperModesDelivery;
    private HyperModesDelivery lastHyperModesCinemaDelivery;
    private String lastNativeModeFingerprint;
    private volatile String lastHyperModesStatus;
    private volatile boolean bridgeObserversRegistered;
    private volatile boolean hyperModesSettingsObserverRegistered;
    private volatile boolean hyperModesHookObserverRegistered;
    private volatile boolean cameraObserverRegistered;
    private volatile boolean watchSettingObserverRegistered;
    private final Object routineActionLock = new Object();
    private String pendingRoutineActionNode;
    private JSONObject pendingRoutineActionResult;
    private long lastCameraLaunch;

    private record DndState(int filter, int duration, long end) { }
    private record HyperModesDelivery(String node, boolean active, long changedAt, long connectionVersion) { }

    WearBridge(Context context, ClassLoader loader, SharedPreferences options) {
        this.wire = WearWire.of(loader);
        this.context = context;
        this.loader = loader;
        this.options = options;
        weather = new WeatherBridge(context, options, this);
        stockCamera = new StockWatchCamera(this, context, options, cameraWorker);
        optionListener = (p, key) -> {
            if (Config.SyncCategory.CAMERA.key.equals(key) || Config.categoryOf(key) == Config.SyncCategory.CAMERA) {
                stockCamera.refreshAdvertisement();
            }
            else if (Config.WEATHER.equals(key) || Config.SyncCategory.SYSTEM_APPS.key.equals(key)) {
                weather.refresh();
                BudsControllerBridge.refreshIfInstalled();
            }
            else if (Config.XIAOMI_BUDS.equals(key)) BudsControllerBridge.refreshIfInstalled();
            else refresh();
        };
        ledger = context.getSharedPreferences("io.github.watchsync.ledger", Context.MODE_PRIVATE);
        int boot = Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        String clockJournal = boot >= 0 && ledger.getInt("clock_boot", -1) == boot
            ? ledger.getString("clock_alerts", "") : "";
        clockStops = new ClockStops(clockJournal, value -> saveClockJournal(boot, value));
        published = new HashSet<>();
        for (String id : ledger.getStringSet("published", Set.of())) {
            try {
                int value = Integer.parseInt(id);
                if (AlarmMapping.owns(value) || AlarmIdentity.owns(value) || value == WAKE_ID) published.add(value);
            } catch (NumberFormatException ignored) { }
        }
        advertised = ledger.getBoolean("advertised", false);
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private boolean saveClockJournal(int boot, String value) {
        return ledger.edit().putInt("clock_boot", boot).putString("clock_alerts", value).commit();
    }

    void start() {
        ensureObserversRegistered();
        options.registerOnSharedPreferenceChangeListener(optionListener);
        refreshRoutinesModes(false);
        worker.execute(() -> {
            wire.bind(context);
            Log.i("WatchSync", "wear wire: " + wire.describe() + " ready=" + wire.ready());
            WatchModule.safely("initial watch reconcile", this::reconcileSafely);
            WatchModule.safely("watch setting commands", this::processWatchSettingCommands);
        });
        // New Watch connections may come while neither phone application UI is open.
        worker.scheduleWithFixedDelay(() -> WatchModule.safely("watch reconcile", this::reconcileSafely),
            40, 40, TimeUnit.SECONDS);
    }

    private void ensureObserversRegistered() {
        if (!bridgeObserversRegistered) {
            try {
                context.getContentResolver().registerContentObserver(SyncProvider.CLOCK_EVENT, false, ClockBridge.observe(this::refresh));
                context.getContentResolver().registerContentObserver(SyncProvider.PHONE_EVENT, false, ClockBridge.observe(() -> {
                    stockCamera.refreshAdvertisement();
                    weather.refresh();
                    refresh();
                }));
                bridgeObserversRegistered = true;
            } catch (RuntimeException e) {
                Log.w("WatchSync", "Module observer unavailable", e);
            }
        }
        if (!hyperModesSettingsObserverRegistered) {
            WatchModule.safely("HyperModes observer", () -> {
                context.getContentResolver().registerContentObserver(
                    Settings.Global.getUriFor(HyperModesSource.MODES_KEY), false, ClockBridge.observe(() -> {
                        refreshHyperModes();
                        refreshRoutinesModes(false);
                        refresh();
                    }));
                hyperModesSettingsObserverRegistered = true;
            });
        }
        if (!hyperModesHookObserverRegistered) {
            WatchModule.safely("HyperModes hook observer", () -> {
                context.getContentResolver().registerContentObserver(
                    SyncProvider.HYPERMODES_EVENT, false, ClockBridge.observe(() -> {
                        refreshHyperModes();
                        refreshRoutinesModes(false);
                    }));
                hyperModesHookObserverRegistered = true;
            });
        }
        if (!cameraObserverRegistered) {
            WatchModule.safely("stock Watch7 camera observer", () -> {
                stockCamera.attach();
                cameraObserverRegistered = true;
            });
        }
        if (!watchSettingObserverRegistered) {
            WatchModule.safely("watch setting command observer", () -> {
                context.getContentResolver().registerContentObserver(
                    SyncProvider.WATCH_SETTING_EVENT, false,
                    ClockBridge.observe(() -> worker.execute(this::processWatchSettingCommands)));
                watchSettingObserverRegistered = true;
            });
        }
    }

    private void processWatchSettingCommands() {
        while (true) {
            Bundle command;
            try {
                command = SyncProvider.call(context, "watch_setting_take", null, null);
            } catch (RuntimeException unavailable) {
                Log.w("WatchSync", "Unable to read watch setting command", unavailable);
                return;
            }
            if (command == null || !command.containsKey("id")) return;
            String id = command.getString("id", "");
            Bundle result = new Bundle();
            result.putBoolean("ok", false);
            try {
                String tag = command.getString("tag", "");
                String paramJson = command.getString("param_json", "");
                Set<String> connected = nodes();
                if (connected.isEmpty()) {
                    result.putString("error", "watch_unavailable");
                    Log.w("WatchSync", "Watch action " + tag + " unavailable: no connected watch");
                } else {
                    String node = connected.iterator().next();
                    JSONObject response = runWatchAction(node, tag, paramJson);
                    if (response == null) {
                        result.putString("error", "action_timeout");
                        Log.w("WatchSync", "Watch action " + tag + " timed out on " + node);
                    } else {
                        int resultCode = response.optInt("result_code", -999);
                        int customError = response.optInt("custom_error_code", 0);
                        if (resultCode == 1) {
                            result.putBoolean("ok", true);
                        } else {
                            result.putString("error", "action_failed");
                            result.putInt("result_code", resultCode);
                            result.putInt("custom_error_code", customError);
                        }
                        Log.i("WatchSync", "Watch action " + tag + " result=" + resultCode
                            + " custom=" + customError + " node=" + node);
                    }
                }
            } catch (Exception | LinkageError failed) {
                result.putString("error", "action_failed");
                Log.w("WatchSync", "Unable to run watch action", failed);
            }
            reportWatchSettingResult(id, result);
        }
    }

    private JSONObject runWatchAction(String node, String tag, String paramJson) throws Exception {
        long now = System.currentTimeMillis();
        JSONObject request = new JSONObject()
            .put("time_stamp", now)
            .put("parameter_values", paramJson)
            .put("tag", tag)
            .put("instance_id", now)
            .put("routine_id", 0)
            .put("transmission_data_version", 1L);
        synchronized (routineActionLock) {
            pendingRoutineActionNode = node;
            pendingRoutineActionResult = null;
        }
        try {
            sendTo(node, ROUTINE_ACTION_PATH, request.toString());
            long until = SystemClock.elapsedRealtime() + 4_500L;
            synchronized (routineActionLock) {
                while (pendingRoutineActionResult == null) {
                    long remaining = until - SystemClock.elapsedRealtime();
                    if (remaining <= 0) return null;
                    routineActionLock.wait(remaining);
                }
                return pendingRoutineActionResult;
            }
        } finally {
            synchronized (routineActionLock) {
                pendingRoutineActionNode = null;
                pendingRoutineActionResult = null;
            }
        }
    }

    boolean handleRoutineActionMessage(Object message) throws Exception {
        String path = (String) Reflect.invoke(message, "getPath", NONE);
        if (!ROUTINE_ACTION_PATH.equals(path)) return false;
        byte[] bytes = (byte[]) Reflect.invoke(message, "getData", NONE);
        if (bytes == null || bytes.length == 0 || bytes.length > 16_384) return false;
        String source = (String) Reflect.invoke(message, "getSourceNodeId", NONE);
        JSONObject json;
        try {
            json = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
        } catch (JSONException invalid) {
            return false;
        }
        synchronized (routineActionLock) {
            if (pendingRoutineActionNode == null) return false;
            if (source != null && !source.equals(pendingRoutineActionNode)) return false;
            pendingRoutineActionResult = json;
            routineActionLock.notifyAll();
            return true;
        }
    }

    private void reportWatchSettingResult(String id, Bundle result) {
        try {
            SyncProvider.call(context, "watch_setting_result", id, result);
        } catch (RuntimeException unavailable) {
            Log.d("WatchSync", "Watch setting result could not be posted: " + unavailable.getMessage());
        }
    }

    void refresh() {
        worker.execute(() -> WatchModule.safely("watch refresh", this::reconcileSafely));
    }

    void runBackground(WatchModule.Checked action) {
        worker.execute(() -> WatchModule.safely("watch background task", action));
    }

    void onConnectionChanged() {
        hyperModesConnectionVersion.incrementAndGet();
        lastNativeModeFingerprint = null;
        worker.schedule(() -> {
            ensureObserversRegistered();
            wire.bind(context);
            refreshRoutinesModes(true);
            WatchModule.safely("watch reconnect reconcile", this::reconcileSafely);
            MessagesBridge.triggerRefresh();
        }, 2, TimeUnit.SECONDS);
        stockCamera.refreshAfterConnection();
        weather.connectionChanged();
    }

    private boolean on(String key) { return Config.enabled(options, key, false); }

    boolean sleepSyncOn() { return Config.sleepSyncEnabled(options); }

    static boolean shouldForwardClockAlert(boolean pendingStop, boolean watchCapable) {
        return !pendingStop && watchCapable;
    }

    static boolean shouldBlockBedtimeSyncDisable(boolean sleepSyncOn, boolean requestedEnabled) {
        return sleepSyncOn && !requestedEnabled;
    }

    private void reconcileSafely() {
        ensureObserversRegistered();
        reportConnection();
        if (!clockStops.isEmpty()) WatchModule.safely("retry native Clock alerts", this::flushClockStops);
        WatchModule.safely("native DND sync", this::sendDnd);
        refreshHyperModes();
        refreshRoutinesModes(false);
        WatchModule.safely("native mode catalog", this::syncNativeModeCatalog);
        Bundle state;
        try {
            state = SyncProvider.call(context, "get_clock", null, null);
        } catch (Exception e) {
            Log.w("WatchSync", "Unable to read the latest Clock data", e);
            status("watch", "transport_failed");
            return;
        }
        if (state == null) return;
        WatchModule.safely("native sleep schedule", () -> pushSleepSchedule(state));
        if (Config.info(context, Config.SAMSUNG_CLOCK) != null) return;
        boolean alarmSync = on(Config.ALARMS);
        boolean wakeSync = on(Config.BEDTIME);
        try {
            reconcileAlarmRecords(state, alarmSync, wakeSync);
        } catch (Exception e) {
            Log.w("WatchSync", "Native alarm transport unavailable", e);
            status("watch", "transport_failed");
        }
        WatchModule.safely("native alarm alerts", () -> forwardRing(state, alarmSync, wakeSync));
        WatchModule.safely("native timer alerts", () -> forwardTimer(state));
        WatchModule.safely("native world clock", () -> pushWorldClock(state));
    }

    private void reportConnection() {
        try {
            Set<String> connected = nodes();
            if (connected.isEmpty()) {
                status("connection", "disconnected");
                WatchModule.safely("clear disconnected watch battery",
                    () -> WatchBatteryBridge.pollStoredBattery(context, false));
                return;
            }
            stockCamera.ensureAdvertised();
            WatchModule.safely("poll stored watch battery",
                () -> WatchBatteryBridge.pollStoredBattery(context, true));
            Set<String> clockPeers = capabilityNodes(ALARM_CAPABILITY);
            if (java.util.Collections.disjoint(connected, clockPeers)) {
                clockPeers = capabilityNodes(TIMER_CAPABILITY);
            }
            status("connection", WatchLink.transportState(connected, clockPeers));
        } catch (Exception e) {
            status("connection", "unavailable");
        }
    }

    private void reconcileAlarmRecords(Bundle state, boolean alarms, boolean wake) throws Exception {
        boolean freshAlarm = usable(state, "a") && state.getBoolean("alarm_identity");
        boolean freshWake = usable(state, "b");
        var wanted = new HashMap<Integer, JSONObject>();
        if (alarms && freshAlarm) collect(wanted, state.getString("a"), false);
        if (wake && freshWake) collect(wanted, state.getString("b"), true);
        boolean canAdvertise = (alarms && freshAlarm) || (wake && freshWake);
        if (canAdvertise && !advertised) {
            advertise(true);
        }
        if (canAdvertise || advertised) {
            for (int id : Set.copyOf(published)) {
                boolean isWake = id == WAKE_ID;
                boolean stale = isWake ? (!wake || freshWake) : (!alarms || freshAlarm);
                if (stale && !wanted.containsKey(id)) {
                    deleteOwnedItem(ALARM_ITEM + id);
                    sentPayloads.remove(id);
                    sentRows.remove(id);
                    published.remove(id);
                    saveLedger();
                }
            }
            for (var entry : wanted.entrySet()) {
                int id = entry.getKey();
                String row = entry.getValue().toString();
                if (!row.equals(sentRows.get(id))) {
                    String payload = alarmJson(entry.getValue(), false).toString();
                    var item = dataItem(ALARM_ITEM + id);
                    putString(item, "alarmItem", payload);
                    // Journal before sending. If put succeeds and the process dies, cleanup can retry.
                    if (published.add(id)) saveLedger();
                    put(item);
                    sentPayloads.put(id, payload);
                    sentRows.put(id, row);
                }
            }
        }
        if (!alarms && !wake && advertised) advertise(false);
        if (canAdvertise) {
            status("watch", "alarm_queued:" + wanted.size());
        }
    }

    private static boolean usable(Bundle state, String key) {
        return state.getString(key) != null && state.getLong(key + "_time") > 0;
    }

    private static void collect(Map<Integer, JSONObject> out, String text, boolean wake) throws Exception {
        JSONArray rows = new JSONArray(text);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.getJSONObject(i);
            int id = row.getInt("id");
            if (wake ? id == WAKE_ID : AlarmIdentity.owns(id)) out.put(id, row);
        }
    }

    static JSONObject alarmJson(JSONObject row, boolean ringing) throws Exception {
        int time = row.getInt("hour") * 100 + row.getInt("minute");
        long alert = row.getLong("alert");
        int snoozeMinutes = row.optInt("snooze_minutes", 10);
        if (snoozeMinutes < 1 || snoozeMinutes > 60) snoozeMinutes = 10;
        return new JSONObject().put("id", row.getInt("id")).put("alarmName", row.getString("label"))
            .put("alarmTime", time).put("bedAlarmTime", -1).put("active", row.getBoolean("enabled") ? 1 : 0)
            .put("snz", 1).put("alertTime", alert).put("snzDuration", 1000 + snoozeMinutes)
            .put("snzRepeat", 3).put("snzCount", ringing ? 1 : 0).put("alarmSoundType", 2)
            .put("dailyBr", 0).put("rep", AlarmMapping.samsungRepeat(row.getInt("days")))
            .put("order", 0).put("currentTime", System.currentTimeMillis()).put("group_id", 0);
    }

    static boolean ownsRingingAlarm(int id, boolean alarms, boolean wake) {
        return (wake && id == WAKE_ID) || (alarms && AlarmIdentity.owns(id));
    }

    boolean shouldAdvertise() {
        return advertised && (on(Config.ALARMS) || on(Config.BEDTIME));
    }

    void overrideAdvertisedItem(Object item) throws Exception {
        populateClockInfo(item, true);
    }

    private void populateClockInfo(Object item, boolean installed) throws Exception {
        int version = installed ? ALARM_PROTOCOL_VERSION : 0;
        putBoolean(item, "install", installed);
        putInt(item, "v", version);
        putLong(item, "long_v", version);
        putLong(item, "last_sync_t", System.currentTimeMillis());
        putLong(item, "water_p_cap", 2L);
    }

    private void advertise(boolean installed) throws Exception {
        var item = dataItem(CLOCK_INFO);
        populateClockInfo(item, installed);
        put(item);
        advertised = installed;
        saveLedger();
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private void saveLedger() {
        Set<String> ids = new HashSet<>();
        for (int id : published) ids.add(Integer.toString(id));
        ledger.edit().putStringSet("published", ids).putBoolean("advertised", advertised).commit();
    }

    private void forwardRing(Bundle state, boolean alarms, boolean wake) throws Exception {
        long stamp = state.getLong("ring_time");
        if ((!alarms && !wake) || !on(Config.RING)) {
            stopAlarmAlert();
            return;
        }
        if (stamp <= 0) return;
        JSONObject event = new JSONObject(state.getString("ring"));
        int id = event.getInt("id");
        long session = event.optLong("session");
        if (session <= 0) return;
        ClockStops.Delivery current = clockStops.delivery(ALARM_STOP);
        if (!"start".equals(event.getString("kind"))) {
            if (current != null && (session > current.session()
                    || (session == current.session() && current.alarmId() == id))) stopAlarmAlert();
            return;
        }
        if (current != null && session < current.session()) return;
        if (current != null && session > current.session()) stopAlarmAlert();
        long issued = event.optLong("issued", stamp);
        if (!recent(issued, NotificationPolicy.CLOCK_ALERT_MAX_AGE_MS)) return;
        if (!ownsRingingAlarm(id, alarms, wake)) return;
        JSONObject row = event.optJSONObject("row");
        JSONObject alarmPayload;
        if (row != null) {
            alarmPayload = alarmJson(row, true);
        } else {
            String saved = sentPayloads.get(id);
            if (saved == null) return;
            alarmPayload = new JSONObject(saved).put("snzCount", 1);
        }
        NotificationPolicy.ClockAlert alert = id == WAKE_ID
            ? NotificationPolicy.ClockAlert.WAKE : NotificationPolicy.ClockAlert.RING;
        flushClockStops();
        Set<String> connected = nodes();
        Set<String> capable = capabilityNodes(ALARM_CAPABILITY);
        for (String node : connected) {
            if (!capable.contains(node) || clockStops.blocks(node, ALARM_STOP, session, id)) continue;
            boolean wearing = watchWearingState("alarm.model.AlarmNotificationSettings", node);
            String payload = new JSONObject().put("alarmItem", alarmPayload)
                .put("wearingState", wearing).toString();
            if (clockStops.recordRecipient(ALARM_STOP, session, issued, id, node)) {
                WatchModule.safely("send native alarm alert", () -> {
                    sendTo(node, "/c_alarm/started", payload);
                    if (wearing && connected.size() == 1) {
                        markClockAlertSubmitted(alert, event, session);
                    }
                });
            }
        }
    }

    private void stopAlarmAlert() throws Exception {
        ClockStops.Delivery current = clockStops.delivery(ALARM_STOP);
        if (current == null) return;
        String payload = new JSONObject().put("msgId", "alarm-alert-ind").put("id", current.alarmId()).toString();
        if (clockStops.stop(ALARM_STOP, payload, SystemClock.elapsedRealtime())) flushClockStops();
    }

    private void forwardTimer(Bundle state) throws Exception {
        long stamp = state.getLong("timer_time");
        if (!on(Config.TIMERS)) {
            stopTimerAlert();
            return;
        }
        if (stamp <= 0) return;
        JSONObject event = new JSONObject(state.getString("timer"));
        long session = event.optLong("session");
        if (session <= 0) return;
        ClockStops.Delivery current = clockStops.delivery(TIMER_STOP);
        if (!"start".equals(event.getString("kind"))) {
            if (current != null && session >= current.session()) stopTimerAlert();
            return;
        }
        if (current != null && session < current.session()) return;
        if (current != null && session > current.session()) stopTimerAlert();
        long issued = event.optLong("issued", stamp);
        if (!recent(issued, NotificationPolicy.CLOCK_ALERT_MAX_AGE_MS)) return;
        flushClockStops();
        Set<String> connected = nodes();
        Set<String> capable = capabilityNodes(TIMER_CAPABILITY);
        for (String node : connected) {
            if (!shouldForwardClockAlert(clockStops.pending(node, TIMER_STOP), capable.contains(node))) continue;
            boolean wearing = watchWearingState("timer.model.TimerNotificationSettings", node);
            String payload = new JSONObject().put("inputTimerMillis", event.getLong("duration"))
                .put("onGoingTimerName", event.getString("label")).put("currentTime", issued)
                .put("completedTimers", 1).put("wearingState", wearing).toString();
            if (clockStops.recordRecipient(TIMER_STOP, session, issued, -1, node)) {
                WatchModule.safely("send native timer alert", () -> {
                    sendTo(node, "/c_timer/started", payload);
                    if (wearing && connected.size() == 1) {
                        markClockAlertSubmitted(NotificationPolicy.ClockAlert.TIMER, event, session);
                    }
                });
            }
        }
    }

    private void markClockAlertSubmitted(NotificationPolicy.ClockAlert alert, JSONObject event, long session) {
        if (!event.has("mirror_key")) return;
        Bundle submission = new Bundle();
        submission.putLong("session", session);
        SyncProvider.call(context, "clock_alert_delivered", alert.key, submission);
    }

    private void stopTimerAlert() throws Exception {
        if (clockStops.delivery(TIMER_STOP) != null
                && clockStops.stop(TIMER_STOP, "Timer Stopped case", SystemClock.elapsedRealtime())) flushClockStops();
    }

    private void flushClockStops() throws Exception {
        if (!clockStops.isEmpty()) clockStops.flush(nodes(), SystemClock.elapsedRealtime(), this::sendTo);
    }

    Object notificationSettings(String suffix) throws Exception {
        Class<?> policyType = type("com.samsung.android.companionapps." + suffix);
        Object holder;
        try {
            holder = Reflect.field(policyType, "INSTANCE").get(null);
        } catch (NoSuchFieldException unavailable) {
            holder = Reflect.field(policyType, "Companion").get(null);
        }
        try {
            return Reflect.invoke(holder, "getInstance", NONE);
        } catch (NoSuchMethodException unavailable) {
            if (policyType.isInstance(holder)) return holder;
            throw unavailable;
        }
    }

    String cameraWatchAddress(String node) throws Exception {
        Class<?> linker = type("com.samsung.android.companionservice.linker.ConnectionCompanionLinker");
        Object instance = Reflect.field(linker, "INSTANCE").get(null);
        String address = (String) Reflect.invoke(instance, "getBTAddressFromNodeId", new Class<?>[]{String.class}, node);
        if (address != null) return address;
        Object timer = notificationSettings("timer.model.TimerNotificationSettings");
        return (String) Reflect.invoke(timer, "getBTAddress", new Class<?>[]{String.class}, node);
    }


    private boolean watchWearingState(String settingsSuffix, String node) {
        try {
            Object policy = notificationSettings(settingsSuffix);
            return notificationFlag(policy, "getWatchWearingState", node);
        } catch (Exception unavailable) {
            return true;
        }
    }

    private boolean notificationFlag(Object policy, String method, String node) throws Exception {
        return (Boolean) Reflect.invoke(policy, method, new Class<?>[]{String.class, boolean.class}, node, true);
    }

    private void pushWorldClock(Bundle state) throws Exception {
        if (!on(Config.WORLD)) {
            lastCities = null;
            return;
        }
        String raw = state.getString("w");
        if (raw == null || raw.equals(lastCities)) return;
        if ("[]".equals(raw)) {
            lastCities = raw;
            return;
        }
        var item = dataItem("/c_worldclock");
        putString(item, "msg_id", "mobile_data_update");
        putString(item, "add_list", WorldClockBridge.encode(raw, System.currentTimeMillis()));
        putString(item, "city_list", "");
        put(item);
        lastCities = raw;
    }

    private void pushSleepSchedule(Bundle state) throws Exception {
        boolean hyperModesInstalled = state.getBoolean("hypermodes_installed", false);
        if (Config.sleepSyncBackend(sleepSyncOn(), hyperModesInstalled) != Config.SleepSyncBackend.CLOCK_SCHEDULE) {
            lastSleepSchedule = null;
            return;
        }
        String raw = state.getString("sleep");
        if (raw == null) return;
        boolean clockSync = on(Config.BEDTIME);
        String fingerprint = raw + ":" + clockSync;
        if (fingerprint.equals(lastSleepSchedule)) return;
        JSONObject source = new JSONObject(raw);
        boolean enabled = source.getBoolean("enabled");
        // Only retract a sleep schedule previously sent by this module.
        if (!enabled && !ledger.getBoolean("sleep_published", false)) return;
        var item = dataItem("/w_module_sec_watch_setting/bedtime/schedule_info");
        putString(item, "stringDays", source.optString("days", ""));
        putInt(item, "intStartTime", source.optInt("start", 0));
        putInt(item, "intEndTime", source.optInt("end", 0));
        putBoolean(item, "booleanClockSync", clockSync);
        putBoolean(item, "booleanIsDeleted", !enabled);
        putString(item, "from", "phone");
        putLong(item, "time", System.currentTimeMillis());
        put(item);
        ledger.edit().putBoolean("sleep_published", enabled).apply();
        lastSleepSchedule = fingerprint;
        status("sleep", "sleep_queued");
    }

    private void sendDnd() throws Exception {
        if (!on(Config.DND)) {
            lastDnd = null;
            return;
        }
        Bundle state = SyncProvider.call(context, "get_dnd", null, null);
        if (state == null || !state.getBoolean("access")) return;
        int filter = state.getInt("filter");
        if (filter < 1) return;
        long end = state.getLong("end_at_ms");
        boolean timed = filter != 1 && end > System.currentTimeMillis();
        DndState next = new DndState(filter, timed ? state.getInt("duration_minutes") : 0, timed ? end : 0L);
        if (next.equals(lastDnd)) return;
        var item = dataItem(DND_PATH);
        putString(item, "from", "phone");
        putBoolean(item, "booleanIsChecked", filter != 1);
        putInt(item, "intZenDuration", next.duration());
        putLong(item, "longZenDurationEndtime", next.end());
        put(item);
        lastDnd = next;
        status("modes", "dnd_queued");
    }

    private void refreshRoutinesModes(boolean force) {
        if (!on(Config.HYPERMODES_MODES) && !sleepSyncOn() && !on(Config.HYPERMODES_CINEMA)
                && !on(Config.HYPERMODES_AUTOMATIONS)) return;
        hyperModesWorker.execute(() -> WatchModule.safely("refresh native modes catalog", () -> {
            Bundle extras = null;
            if (force) {
                extras = new Bundle();
                extras.putBoolean("force", true);
            }
            SyncProvider.call(context, "routines_modes_changed", null, extras);
        }));
    }

    private void syncNativeModeCatalog() throws Exception {
        boolean allowModes = on(Config.HYPERMODES_MODES);
        boolean allowSleep = sleepSyncOn();
        boolean allowCinema = on(Config.HYPERMODES_CINEMA);
        Log.i("WatchSync", "native mode catalog check: modes=" + allowModes + " sleep=" + allowSleep
            + " cinema=" + allowCinema);
        if (!allowModes && !allowSleep && !allowCinema) {
            lastNativeModeFingerprint = null;
            return;
        }
        String raw = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
        if (raw == null) return;
        ModeNames.attach(context);
        RoutinesTransportCodec.ModeCatalog catalog = RoutinesTransportCodec.encodeModes(
            raw, System.currentTimeMillis(), allowModes, allowSleep, allowCinema);
        if (catalog.fingerprint().equals(lastNativeModeFingerprint)) return;
        publishModeHostCapabilities();
        putBytes(MODE_MIRROR_STATE_PATH, catalog.mirrorStateGz());
        putBytes(MODE_ALL_PATH, catalog.modesGz());
        if (catalog.currentStateGz() != null) putBytes(MODE_CURRENT_PATH, catalog.currentStateGz());
        lastNativeModeFingerprint = catalog.fingerprint();
        Log.i("WatchSync", "native mode catalog sent");
        verifyNativeModeItems(catalog);
    }

    private void verifyNativeModeItems(RoutinesTransportCodec.ModeCatalog catalog) {
        try {
            Object item = wire.get(ownedItemUri(MODE_ALL_PATH));
            if (item == null) {
                Log.w("WatchSync", "native mode catalog readback missing");
                return;
            }
            byte[] stored = (byte[]) Reflect.invoke(item, "getData", NONE);
            Log.i("WatchSync", "native mode catalog readback: " + (stored == null ? -1 : stored.length)
                + " expected " + catalog.modesGz().length);
        } catch (Exception e) {
            Log.w("WatchSync", "native mode catalog readback failed", e);
        }
    }

    private void publishModeHostCapabilities() {
        try {
            Object capabilityClient = wire.client("a", context);
            if (capabilityClient == null) {
                Log.w("WatchSync", "native mode host capability API missing");
                return;
            }
            for (Method method : capabilityClient.getClass().getMethods()) {
                if (method.getParameterCount() != 1) continue;
                if (!method.getParameterTypes()[0].equals(String.class)) continue;
                if (!method.getName().equals("addLocalCapability")) continue;
                for (String capability : MODE_HOST_CAPABILITIES) {
                    await(method.invoke(capabilityClient, capability));
                }
                Log.i("WatchSync", "native mode host capabilities published");
                return;
            }
            Log.w("WatchSync", "native mode host capability API missing");
        } catch (Exception e) {
            Log.w("WatchSync", "Unable to publish native mode host capabilities", e);
        }
    }

    private void putBytes(String path, byte[] data) throws Exception {
        wire.put(wire.rawRequest(path, data));
    }

    private String watchDeviceId() {
        String activated = companionDeviceId();
        if (activated != null) return activated;
        try {
            Object adapter = Reflect.method(type("android.bluetooth.BluetoothAdapter"),
                "getDefaultAdapter").invoke(null);
            if (adapter == null) return null;
            for (Object device : (Set<?>) Reflect.invoke(adapter, "getBondedDevices", NONE)) {
                Object profile = Reflect.invoke(device, "getBluetoothClass", NONE);
                if (profile == null) continue;
                int deviceClass = (Integer) Reflect.invoke(profile, "getDeviceClass", NONE);
                if (deviceClass != 0x0704) continue;
                return (String) Reflect.invoke(device, "getAddress", NONE);
            }
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Unable to resolve the watch Bluetooth address", unavailable);
        }
        return null;
    }

    private String companionDeviceId() {
        try {
            Class<?> wrapper = type("com.samsung.android.waterplugin.d");
            Object instance = null;
            for (java.lang.reflect.Field field : wrapper.getDeclaredFields()) {
                if (field.getType() != wrapper || !java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                instance = field.get(null);
                if (instance != null) break;
            }
            if (instance == null) return null;
            Object service = null;
            for (Class<?> type = instance.getClass(); type != null && service == null; type = type.getSuperclass()) {
                for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                    if (!field.getType().getName()
                            .equals("com.samsung.android.companionservice.aidl.ICompanionServiceInterface")) continue;
                    field.setAccessible(true);
                    service = field.get(instance);
                    break;
                }
            }
            if (service == null) return null;
            Object id = Reflect.invoke(service, "getActivatedDeviceId", NONE);
            return id instanceof String value && !value.isBlank() ? value : null;
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Unable to read the activated watch id", unavailable);
            return null;
        }
    }

    private boolean putWatchSetting(String deviceId, String setting, Object value) {
        return putWatchSetting(deviceId, "Advanced", setting, value);
    }

    private boolean putWatchSetting(String deviceId, String itemClass, String setting, Object value) {
        try {
            Class<?> manager = type("com.samsung.android.waterplugin.settings.manager.SettingsDataManager");
            Object instance = Reflect.field(manager, "INSTANCE").get(null);
            Class<?> itemType = type("com.samsung.android.companionservice.settings.dataitem." + itemClass);
            Object entry = Reflect.method(itemType, "valueOf", String.class).invoke(null, setting);
            Class<?> info = type("com.samsung.android.companionservice.settings.dataitem.data.DataItemInfo");
            Reflect.method(manager, "putDataItem", String.class, info, Object.class)
                .invoke(instance, deviceId, entry, value);
            return true;
        } catch (Exception | LinkageError unavailable) {
            Log.w("WatchSync", "Unable to write watch setting " + itemClass + "." + setting, unavailable);
            return false;
        }
    }

    private void refreshHyperModes() {
        if (sleepSyncOn() || on(Config.HYPERMODES_CINEMA) || lastHyperModesStatus != null
                || ledger.contains(HYPERMODES_BEDTIME_OWNER) || ledger.contains(HYPERMODES_CINEMA_OWNER)) {
            if (!hyperModesRefreshQueued.compareAndSet(false, true)) return;
            hyperModesWorker.execute(() -> {
                hyperModesRefreshQueued.set(false);
                syncHyperModesSafely();
            });
        }
    }

    private void syncHyperModesSafely() {
        try {
            syncHyperModesBedtime();
        } catch (Exception | LinkageError error) {
            setHyperModesStatus("waiting_watch");
            Log.d("WatchSync", "HyperModes bedtime transport unavailable", error);
        }
        try {
            syncHyperModesCinema();
        } catch (Exception | LinkageError error) {
            Log.d("WatchSync", "HyperModes cinema transport unavailable", error);
        }
    }

    private void clearHyperModesCinemaState() {
        lastHyperModesCinemaDelivery = null;
        if (ledger.contains(HYPERMODES_CINEMA_OWNER)) {
            ledger.edit().remove(HYPERMODES_CINEMA_OWNER).apply();
        }
    }

    private void syncHyperModesCinema() throws Exception {
        if (!on(Config.HYPERMODES_CINEMA)) {
            clearHyperModesCinemaState();
            return;
        }
        Bundle source = SyncProvider.call(context, "hypermodes_bedtime", null, null);
        if (source == null || !source.getBoolean("installed", false) || !source.containsKey("cinema_active")) {
            lastHyperModesCinemaDelivery = null;
            return;
        }
        Set<String> connected = nodes();
        if (connected.size() != 1) {
            lastHyperModesCinemaDelivery = null;
            return;
        }
        String node = connected.iterator().next();
        boolean active = source.getBoolean("cinema_active");
        long changedAt = source.getLong("changed_at", 0L);
        HyperModesDelivery next = new HyperModesDelivery(node, active, changedAt, hyperModesConnectionVersion.get());
        if (next.equals(lastHyperModesCinemaDelivery)) return;
        if (!active && !node.equals(ledger.getString(HYPERMODES_CINEMA_OWNER, null))) {
            lastHyperModesCinemaDelivery = next;
            return;
        }
        Uri uri = new Uri.Builder().scheme("wear").authority(node).path(THEATER_STATE_PATH).build();
        Object existing = wire.get(uri);
        boolean owned = existing != null && uri.equals(Reflect.invoke(existing, "getUri", NONE));
        Log.i("WatchSync", "native cinema apply: active=" + active + " owned=" + owned
            + " node=" + node + " changedAt=" + changedAt);
        String deviceId = watchDeviceId();
        if (deviceId != null && putWatchSetting(deviceId, "THEATER_MODE_IS_CHECKED", active)) {
            Log.i("WatchSync", "native cinema sent through watch settings: active=" + active
                + " device=" + deviceId);
            if (active) ledger.edit().putString(HYPERMODES_CINEMA_OWNER, node).apply();
            else ledger.edit().remove(HYPERMODES_CINEMA_OWNER).apply();
            lastHyperModesCinemaDelivery = next;
            return;
        }
        boolean unchanged = false;
        if (owned) {
            Class<?> wrappedType = wire.dataMapItem();
            Object wrapped = wire.wrap(existing);
            Object map = Reflect.get(wrapped, "b");
            unchanged = active == (Boolean) Reflect.invoke(map, "d",
                new Class<?>[]{String.class, boolean.class}, "booleanIsChecked", !active);
            if (!unchanged && on(Config.HYPERMODES_CINEMA)) {
                Object update = wire.requestOf(wrapped);
                putBoolean(update, "booleanIsChecked", active);
                putString(update, "from", "phone");
                putLong(update, "time", System.currentTimeMillis());
                put(update);
                if (active) ledger.edit().putString(HYPERMODES_CINEMA_OWNER, node).apply();
            }
        } else if (on(Config.HYPERMODES_CINEMA)) {
            // The watch only creates this item once theater mode has been touched on the device.
            // A phone-authored map item takes the same path so cinema can follow the phone first.
            Object update = dataItem(THEATER_STATE_PATH);
            putBoolean(update, "booleanIsChecked", active);
            putString(update, "from", "phone");
            putLong(update, "time", System.currentTimeMillis());
            put(update);
            if (active) ledger.edit().putString(HYPERMODES_CINEMA_OWNER, node).apply();
        }
        if (!active) ledger.edit().remove(HYPERMODES_CINEMA_OWNER).apply();
        lastHyperModesCinemaDelivery = next;
    }

    private void clearHyperModesBedtimeState() {
        lastHyperModesDelivery = null;
        if (ledger.contains(HYPERMODES_BEDTIME_OWNER)) {
            ledger.edit().remove(HYPERMODES_BEDTIME_OWNER).apply();
        }
        if (lastHyperModesStatus != null) setHyperModesStatus(null);
    }

    private void syncHyperModesBedtime() throws Exception {
        if (!sleepSyncOn()) {
            clearHyperModesBedtimeState();
            return;
        }
        Bundle source = SyncProvider.call(context, "hypermodes_bedtime", null, null);
        boolean hyperModesInstalled = source != null && source.getBoolean("installed", false);
        if (Config.sleepSyncBackend(true, hyperModesInstalled) != Config.SleepSyncBackend.HYPERMODES) {
            clearHyperModesBedtimeState();
            return;
        }
        if (!source.containsKey("active")) {
            lastHyperModesDelivery = null;
            setHyperModesStatus("waiting_source");
            return;
        }
        Set<String> connected = nodes();
        if (connected.size() != 1) {
            lastHyperModesDelivery = null;
            setHyperModesStatus("waiting_watch");
            return;
        }
        String node = connected.iterator().next();
        boolean active = source.getBoolean("active");
        long changedAt = source.getLong("changed_at", 0L);
        HyperModesDelivery next = new HyperModesDelivery(node, active, changedAt, hyperModesConnectionVersion.get());
        if (next.equals(lastHyperModesDelivery)) return;
        if (!active && !node.equals(ledger.getString(HYPERMODES_BEDTIME_OWNER, null))) {
            lastHyperModesDelivery = next;
            setHyperModesStatus("idle");
            return;
        }
        Uri uri = new Uri.Builder().scheme("wear").authority(node).path(BEDTIME_STATE_PATH).build();
        Object existing = wire.get(uri);
        if (existing == null || !uri.equals(Reflect.invoke(existing, "getUri", NONE))) {
            setHyperModesStatus("waiting_watch");
            return;
        }
        // Samsung updates the watch-owned item. Copy its map to retain any other settings.
        Class<?> wrappedType = wire.dataMapItem();
        Object wrapped = wire.wrap(existing);
        Object map = Reflect.get(wrapped, "b");
        boolean unchanged = active == (Boolean) Reflect.invoke(map, "d",
            new Class<?>[]{String.class, boolean.class}, "booleanIsChecked", !active);
        if (!unchanged && sleepSyncOn()) {
            WatchModule.safely("enable watch bedtime sync", () -> ensureWatchBedtimeSyncEnabled(node));
            Object update = wire.requestOf(wrapped);
            putBoolean(update, "booleanIsChecked", active);
            putString(update, "from", "phone");
            putLong(update, "time", System.currentTimeMillis());
            put(update);
            if (active) ledger.edit().putString(HYPERMODES_BEDTIME_OWNER, node).apply();
        }
        if (!active) ledger.edit().remove(HYPERMODES_BEDTIME_OWNER).apply();
        lastHyperModesDelivery = next;
        setHyperModesStatus("ready");
    }

    private void ensureWatchBedtimeSyncEnabled(String node) throws Exception {
        Uri uri = new Uri.Builder().scheme("wear").authority(node).path(BEDTIME_SYNC_PATH).build();
        Object existing = wire.get(uri);
        if (existing == null || !uri.equals(Reflect.invoke(existing, "getUri", NONE))) return;
        Class<?> wrappedType = wire.dataMapItem();
        Object wrapped = wire.wrap(existing);
        Object map = Reflect.get(wrapped, "b");
        boolean enabled = (Boolean) Reflect.invoke(map, "d",
            new Class<?>[]{String.class, boolean.class}, "booleanIsChecked", false);
        if (enabled) return;
        Object update = wire.requestOf(wrapped);
        putBoolean(update, "booleanIsChecked", true);
        putString(update, "from", "phone");
        putLong(update, "time", System.currentTimeMillis());
        put(update);
    }

    private void setHyperModesStatus(String value) {
        if (java.util.Objects.equals(lastHyperModesStatus, value)) return;
        if (status("hypermodes", value == null ? "" : value)) lastHyperModesStatus = value;
    }

    static long resolveWatchCommandTime(String source, long issuedAt, long now, boolean live) {
        if (issuedAt > 0L) return issuedAt;
        return live && "watch".equals(source) ? now : 0L;
    }

    static String watchModeId(String path, String source, long issuedAt, long now) {
        if (!"watch".equals(source) || !HyperModesSource.freshWatchCommand(issuedAt, now)) return null;
        if (BEDTIME_STATE_PATH.equals(path)) return "bedtime";
        if (THEATER_STATE_PATH.equals(path)) return "cinema";
        return null;
    }

    void onHyperModesWatchItem(Object item, boolean live) throws Exception {
        Uri uri = (Uri) Reflect.invoke(item, "getUri", NONE);
        if (uri == null || !"wear".equals(uri.getScheme()) || uri.getHost() == null) return;
        String path = uri.getPath();
        if (MODE_CURRENT_PATH.equals(path)) {
            Log.i("WatchSync", "native mode item from watch: " + path);
            receiveNativeModeCurrent(item, uri.getHost());
            return;
        }
        boolean theater = THEATER_STATE_PATH.equals(path);
        if (theater ? !on(Config.HYPERMODES_CINEMA) : !BEDTIME_STATE_PATH.equals(path) || !sleepSyncOn()) return;
        Object wrapped = wire.wrap(item);
        Object map = Reflect.get(wrapped, "b");
        String source = (String) Reflect.invoke(map, "l", new Class<?>[]{String.class}, "from");
        long now = System.currentTimeMillis();
        long issuedAt = resolveWatchCommandTime(source,
            (Long) Reflect.invoke(map, "k", new Class<?>[]{String.class, long.class}, "time", 0L), now, live);
        String mode = watchModeId(path, source, issuedAt, now);
        if (theater) Log.i("WatchSync", "native cinema item from watch: source=" + source
            + " issued=" + issuedAt + " mode=" + mode);
        if (mode == null) return;
        Class<?>[] booleanValue = {String.class, boolean.class};
        boolean active = (Boolean) Reflect.invoke(map, "d", booleanValue, "booleanIsChecked", false);
        if (active != (Boolean) Reflect.invoke(map, "d", booleanValue, "booleanIsChecked", true)) return;
        String node = uri.getHost();
        hyperModesWorker.execute(() -> WatchModule.safely("receive watch mode", () -> {
            if (!(theater ? on(Config.HYPERMODES_CINEMA) : sleepSyncOn()) || !nodes().equals(Set.of(node))) return;
            String ownerKey = theater ? HYPERMODES_CINEMA_OWNER : HYPERMODES_BEDTIME_OWNER;
            if (active) ledger.edit().putString(ownerKey, node).apply();
            else ledger.edit().remove(ownerKey).apply();
            Bundle request = new Bundle();
            request.putLong("issued_at", issuedAt);
            request.putBoolean("active", active);
            SyncProvider.call(context, "hypermodes_queue_" + mode, null, request);
        }));
    }

    private void receiveNativeModeCurrent(Object item, String node) throws Exception {
        boolean allowModes = on(Config.HYPERMODES_MODES);
        boolean allowSleep = sleepSyncOn();
        boolean allowCinema = on(Config.HYPERMODES_CINEMA);
        if (!allowModes && !allowSleep && !allowCinema) return;
        String rawModes = Settings.Global.getString(context.getContentResolver(), HyperModesSource.MODES_KEY);
        byte[] data = (byte[]) Reflect.invoke(item, "getData", NONE);
        RoutinesTransportCodec.WatchModeCommand command = RoutinesTransportCodec.decodeWatchModeState(
            data, rawModes, System.currentTimeMillis());
        if (command == null || !RoutinesTransportCodec.allowsWatchModeCommand(
                command.modeId(), allowModes, allowSleep, allowCinema)) return;
        Bundle request = new Bundle();
        request.putString("mode_id", command.modeId());
        request.putBoolean("active", command.active());
        request.putLong("issued_at", command.issuedAt());
        request.putString("node_id", node);
        SyncProvider.call(context, "hypermodes_watch_mode", null, request);
    }

    boolean handleMessage(Object message, boolean timer) throws Exception {
        String path = (String) Reflect.invoke(message, "getPath", NONE);
        if (ROUTINE_ACTION_PATH.equals(path) && handleRoutineActionMessage(message)) return true;
        boolean alarmAlertAction = !timer && ("/w_alarm/snooze".equals(path) || "/w_alarm/dismiss".equals(path));
        if (path == null || (timer ? !path.startsWith("/w_timer/") || !on(Config.TIMERS)
                : !path.startsWith("/w_alarm/")
                    || !(alarmAlertAction ? (on(Config.RING) && (on(Config.ALARMS) || on(Config.BEDTIME))) : on(Config.ALARMS)))) {
            return false;
        }
        if (Config.info(context, Config.SAMSUNG_CLOCK) != null) return false;
        String node = (String) Reflect.invoke(message, "getSourceNodeId", NONE);
        byte[] bytes = (byte[]) Reflect.invoke(message, "getData", NONE);
        if (bytes == null || bytes.length > 16_384) return false;
        String data = new String(bytes, StandardCharsets.UTF_8);
        JSONObject command = new JSONObject();
        switch (path) {
            case "/w_alarm/update" -> {
                JSONObject info = new JSONObject(data);
                int id = info.getInt("id");
                if (!AlarmIdentity.owns(id)) return AlarmMapping.owns(id);
                command.put("op", "update").put("id", id).put("time", info.getInt("alarmTime"))
                    .put("active", info.getInt("active"));
            }
            case "/w_alarm/delete" -> {
                int id = Integer.parseInt(data);
                if (!AlarmIdentity.owns(id)) return AlarmMapping.owns(id);
                command.put("op", "delete").put("id", id);
            }
            case "/w_alarm/snooze", "/w_alarm/dismiss" -> {
                if (!"Stop alarm".equals(data)) return false;
                command.put("op", path.endsWith("snooze") ? "alarm_snooze" : "alarm_dismiss");
            }
            case "/w_timer/dismiss", "/w_timer/restart" -> {
                long echoedTime;
                try { echoedTime = new JSONObject(data).optLong("currentTime"); }
                catch (JSONException invalid) { return true; }
                if (echoedTime <= 0) return true;
                command.put("op", path.endsWith("restart") ? "timer_restart" : "timer_dismiss")
                    .put("time", echoedTime);
            }
            default -> { return false; }
        }
        worker.execute(() -> {
            try {
                if (timer) {
                    if (!on(Config.TIMERS)) return;
                    ClockStops.Delivery delivery = clockStops.delivery(TIMER_STOP);
                    if (delivery == null || !delivery.acceptsTimerAction(node, command.getLong("time"),
                            System.currentTimeMillis())) return;
                    command.put("session", delivery.session());
                } else if (alarmAlertAction) {
                    if (!on(Config.RING)) return;
                    ClockStops.Delivery delivery = clockStops.delivery(ALARM_STOP);
                    if (delivery == null || !delivery.acceptsAlarmAction(node, System.currentTimeMillis())) return;
                    int id = delivery.alarmId();
                    if (!ownsRingingAlarm(id, on(Config.ALARMS), on(Config.BEDTIME))) return;
                    command.put("id", id).put("session", delivery.session());
                } else {
                    if (!on(Config.ALARMS)) return;
                    if (command.has("id") && !sentPayloads.containsKey(command.getInt("id"))) return;
                }
                if (!nodes().contains(node) || !capabilityNodes(timer ? TIMER_CAPABILITY : ALARM_CAPABILITY).contains(node)) return;
                if (SyncProvider.call(context, "queue", null,
                        SyncProvider.value(command.toString())) == null) {
                    status("watch", "transport_failed");
                }
            } catch (Exception e) { Log.w("WatchSync", "Unable to deliver Watch command", e); }
        });
        return true;
    }

    void observeCamera(Object message) throws Exception {
        long issued = SystemClock.elapsedRealtimeNanos();
        String path = (String) Reflect.invoke(message, "getPath", NONE);
        if (!CameraProbe.PATH.equals(path)) return;
        byte[] data = (byte[]) Reflect.invoke(message, "getData", NONE);
        if (data == null || data.length == 0 || data.length > 4096) return;
        String stage;
        try {
            JSONObject request = new JSONObject(new String(data, StandardCharsets.UTF_8));
            String command = request.optString("msgId");
            String mirroringType = null;
            if ("notify-camera-controller-mirroring-type".equals(command)) {
                JSONObject value = request.optJSONObject("value");
                if (value == null) value = new JSONObject(request.optString("value", "{}"));
                mirroringType = value.optString("mirroringType");
            }
            stage = CameraProbe.stage(path, command, mirroringType);
        } catch (JSONException ignored) {
            return;
        }
        if (stage == null) return;
        String source = (String) Reflect.invoke(message, "getSourceNodeId", NONE);
        if (source == null || source.isEmpty()) return;
        cameraWorker.execute(() -> WatchModule.safely("check camera controller peer", () -> {
            boolean diagnose = on(Config.CAMERA_PROBE);
            boolean fresh = CameraProbe.freshShutter(issued, 0, SystemClock.elapsedRealtimeNanos());
            boolean shutter = fresh && "shutter".equals(stage) && on(Config.CAMERA_SHUTTER);
            boolean open = fresh && "open".equals(stage) && on(Config.CAMERA_OPEN);
            if ((!diagnose && !shutter && !open) || !nodes().contains(source)) return;
            if (diagnose) status("camera", stage);
            if ((!shutter && !open) || !hasCameraCapability(source)) return;
            if (open) openXiaomiCamera(issued, 0L);
            if (shutter) {
                var request = new Bundle();
                request.putLong("issued", issued);
                SyncProvider.call(context, "camera_shutter", null, request);
            }
        }));
    }

    static boolean hasBackgroundLaunchAccess(Context context) {
        if (context == null) return false;
        if (!Settings.canDrawOverlays(context)) return false;
        try {
            android.app.AppOpsManager ops = context.getSystemService(android.app.AppOpsManager.class);
            if (ops != null) {
                var checkOp = android.app.AppOpsManager.class.getMethod(
                    "checkOpNoThrow", int.class, int.class, String.class);
                Object mode = checkOp.invoke(ops, 10021, android.os.Process.myUid(), context.getPackageName());
                if (mode instanceof Integer m && m != android.app.AppOpsManager.MODE_ALLOWED) {
                    return false;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) {
        }
        return true;
    }

    void openXiaomiCamera(long issued, long previewSession) {
        boolean preview = previewSession > 0L;
        Bundle support = SyncProvider.call(context, "camera_supported", null, null);
        long now = SystemClock.elapsedRealtimeNanos();
        boolean fresh = preview ? issued > 0 && now >= issued && now - issued <= 8_000_000_000L
            : CameraProbe.freshShutter(issued, 0, now);
        boolean allowed = preview ? (on(Config.CAMERA_PREVIEW) || on(Config.CAMERA_OPEN)) : on(Config.CAMERA_OPEN);
        if (!allowed || support == null || !support.getBoolean("available")
                || !fresh || now - lastCameraLaunch < 1_000_000_000L
                || !CameraShutterBridge.canUseCameraNow(context)) return;
        lastCameraLaunch = now;
        if (!hasBackgroundLaunchAccess(context)) {
            Log.w("WatchSync", "Galaxy Watch plugin lacks background camera launch permission");
            status("camera_preview", "bg_launch_denied");
        }
        Intent intent = new Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            .setClassName(Config.CAMERA, "com.android.camera.Camera")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        if (context.getPackageManager().resolveActivity(intent, 0) == null) {
            intent = new Intent(Intent.ACTION_MAIN)
                .setClassName(Config.CAMERA, "com.android.camera.Camera")
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        }
        if (preview) intent.putExtra(CameraShutterBridge.EXTRA_WATCH_SESSION, previewSession);
        try {
            context.startActivity(intent);
        } catch (RuntimeException e) {
            Log.w("WatchSync", "Unable to open Xiaomi Camera directly", e);
        }
    }

    private boolean hasCameraCapability(String source) throws Exception {
        return capabilityNodes(CameraProbe.WATCH_CAPABILITY).contains(source);
    }

    Set<String> capabilityNodes(String name) throws Exception {
        Object capability = wire.capability(1, name);
        if (capability == null) {
            Log.i("WatchSync", "capability " + name + " returned null");
            return capabilityFallback(name);
        }
        Set<?> set = readCapabilityNodeSet(capability);
        if (set == null) {
            Log.i("WatchSync", "capability " + name + " node set unreadable on " + capability.getClass().getName());
            return capabilityFallback(name);
        }
        Set<String> ids = new HashSet<>();
        for (Object peer : set) {
            String id = peer instanceof String text ? text : wire.nodeId(peer);
            if (id != null && !id.isEmpty()) ids.add(id);
        }
        return ids.isEmpty() ? capabilityFallback(name) : ids;
    }

    static Set<?> readCapabilityNodeSet(Object capability) {
        if (capability == null) return null;
        for (String accessor : new String[]{"j", "r", "getNodes"}) {
            try {
                java.lang.reflect.Method method = Reflect.method(capability.getClass(), accessor);
                Object value = method.invoke(capability);
                if (value instanceof Set<?> set) return set;
            } catch (Throwable ignored) {
            }
        }
        Set<?> fallbackSet = null;
        Set<java.lang.reflect.Method> seen = new HashSet<>();
        for (Class<?> type = capability.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (java.lang.reflect.Method method : type.getDeclaredMethods()) {
                if (!seen.add(method) || method.getParameterCount() != 0
                        || java.lang.reflect.Modifier.isStatic(method.getModifiers())
                        || !Set.class.isAssignableFrom(method.getReturnType())) continue;
                try {
                    method.setAccessible(true);
                    Object value = method.invoke(capability);
                    if (value instanceof Set<?> set) {
                        if (!set.isEmpty()) return set;
                        if (fallbackSet == null) fallbackSet = set;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        for (Class<?> type = capability.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
                        || !Set.class.isAssignableFrom(field.getType())) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(capability);
                    if (value instanceof Set<?> set) {
                        if (!set.isEmpty()) return set;
                        if (fallbackSet == null) fallbackSet = set;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return fallbackSet;
    }

    static boolean shouldFallbackCapabilityToConnected(String name) {
        return ALARM_CAPABILITY.equals(name) || TIMER_CAPABILITY.equals(name)
            || CameraProbe.WATCH_CAPABILITY.equals(name);
    }

    private Set<String> capabilityFallback(String name) throws Exception {
        if (!shouldFallbackCapabilityToConnected(name)) return Set.of();
        Set<String> connected = nodes();
        if (!connected.isEmpty()) Log.i("WatchSync", "capability " + name + " unavailable, assuming connected watch");
        return connected;
    }

    void observeCameraGate() {
        cameraWorker.execute(() -> {
            if (on(Config.CAMERA_PROBE)) status("camera_gate", "unsupported_phone");
        });
    }

    void onDndItem(Object item) throws Exception {
        if (!on(Config.DND)) return;
        Uri uri = (Uri) Reflect.invoke(item, "getUri", NONE);
        if (!DND_PATH.equals(uri.getPath()) || uri.getHost() == null) return;
        var wrapper = wire.wrap(item);
        Object map = Reflect.get(wrapper, "b");
        if (!"watch".equals(Reflect.invoke(map, "l", new Class<?>[]{String.class}, "from"))) return;
        boolean on = (Boolean) Reflect.invoke(map, "d", new Class<?>[]{String.class, boolean.class},
            "booleanIsChecked", false);
        int duration = (Integer) Reflect.invoke(map, "i", new Class<?>[]{String.class, int.class}, "intZenDuration", 0);
        long end = (Long) Reflect.invoke(map, "k", new Class<?>[]{String.class, long.class}, "longZenDurationEndtime", 0L);
        worker.execute(() -> {
            try {
                if (!on(Config.DND) || !nodes().contains(uri.getHost())) return;
                Bundle request = new Bundle();
                request.putBoolean("on", on);
                request.putInt("duration_minutes", duration);
                request.putLong("end_at_ms", end);
                SyncProvider.call(context, "dnd_request", null, request);
            } catch (Exception e) { Log.w("WatchSync", "Unable to apply watch DND", e); }
        });
    }

    Set<String> nodes() throws Exception {
        Object result = wire.connectedNodes();
        Set<String> ids = new HashSet<>();
        if (result instanceof List<?> list) {
            for (Object node : list) {
                String id = wire.nodeId(node);
                if (id != null) ids.add(id);
            }
        }
        return ids;
    }

    void sendTo(String node, String path, String payload) throws Exception {
        wire.send(node, path, payload.getBytes(StandardCharsets.UTF_8));
    }

    void publishWeather(byte[] payload) throws Exception {
        Object item = dataItem(WeatherBridge.DATA_PATH);
        Reflect.invoke(Reflect.get(item, "b"), "r", new Class<?>[]{String.class, byte[].class}, "weather_dto", payload);
        put(item);
    }

    void retireLegacyWeather() throws Exception {
        Uri uri = ownedItemUri(WeatherBridge.DATA_PATH);
        Object item = wire.get(uri);
        if (item == null || !uri.equals(Reflect.invoke(item, "getUri", NONE))) return;
        Object mapItem = wire.wrap(item);
        byte[] payload = (byte[]) Reflect.invoke(Reflect.get(mapItem, "b"), "e", new Class<?>[]{String.class}, "weather_dto");
        if (WeatherPayload.isLegacySnapshot(payload)) wire.delete(uri);
    }

    void deleteOwnedItem(String path) throws Exception {
        wire.delete(ownedItemUri(path));
    }

    private Uri ownedItemUri(String path) throws Exception {
        String origin = wire.nodeId(wire.localNode());
        if (origin == null || origin.isBlank()) throw new IllegalStateException("Wear node is unavailable");
        return new Uri.Builder().scheme("wear").authority(origin).path(path).build();
    }

    private Object dataItem(String path) throws Exception {
        return wire.item(path);
    }

    private void put(Object item) throws Exception {
        wire.put(wire.asPutDataRequest(item));
    }

    private void putString(Object item, String key, String value) throws Exception {
        Reflect.invoke(Reflect.get(item, "b"), "w", new Class<?>[]{String.class, String.class}, key, value);
    }
    private void putBoolean(Object item, String key, boolean value) throws Exception {
        Reflect.invoke(Reflect.get(item, "b"), "q", new Class<?>[]{String.class, boolean.class}, key, value);
    }
    private void putInt(Object item, String key, int value) throws Exception {
        Reflect.invoke(Reflect.get(item, "b"), "u", new Class<?>[]{String.class, int.class}, key, value);
    }
    private void putLong(Object item, String key, long value) throws Exception {
        Reflect.invoke(Reflect.get(item, "b"), "v", new Class<?>[]{String.class, long.class}, key, value);
    }

    private Class<?> type(String name) throws ClassNotFoundException { return Reflect.type(loader, name); }

    private Object client(String selector) throws Exception {
        return wire.client(selector, context);
    }

    private Object await(Object task) throws Exception {
        return wire.await(task);
    }

    boolean status(String key, String value) {
        try {
            SyncProvider.call(context, "status", key, SyncProvider.value(value));
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean recent(long stamp, long maxAge) {
        long age = System.currentTimeMillis() - stamp;
        return age >= 0 && age < maxAge;
    }
}
