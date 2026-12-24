package io.github.watchsync;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Adapter for the stock Watch7 Camera Controller's signed Data Layer protocol. */
final class StockWatchCamera {
    private static final String OOBE_PATH = "/camera_controller_oobe";
    static final String WATCH_CAMERA_PACKAGE = "com.samsung.android.watch.cameracontroller";
    static final String WATCH_APPS_PACKAGES_PATH = "/wcs_extension/internal/packages";
    private static final Set<String> COMMANDS = Set.of("notify-app-version",
        "notify-camera-controller-mirroring-type", "notify-camera-controller-app-launched", "request-camera-start",
        "request-current-states", CameraProbe.SHUTTER, "notify-camera-controller-app-terminated",
        "request-camera-terminate", "request-wfd-disconnect", "request-wfd-on",
        "notify-camera-controller-app-paused", "notify-camera-controller-app-resumed", "notify-success-mirroring");
    private final WearBridge wear;
    private final Context context;
    private final SharedPreferences options;
    private final ScheduledExecutorService executor;
    private final SharedPreferences advertisement;
    private String offeredBy;
    private long offeredAt;
    private boolean btRequested;
    private boolean openRequested;
    private final Set<String> btCapableNodes = new HashSet<>();
    static final long RECENT_TERMINATE_WINDOW_MS = 15_000L;
    private String node;
    private long session;
    private long startedAt;
    private String lastEndedNode;
    private long lastEndedSession;
    private long lastEndedAt;
    private String phase = "";
    private Boolean lastFront;
    private int lastCaptureSerial;
    private boolean paused;
    private boolean cameraStartedSent;
    private int mappingRetries;
    private volatile String lastAdvertisedNode;

    StockWatchCamera(WearBridge wear, Context context, SharedPreferences options, ScheduledExecutorService executor) {
        this.wear = wear;
        this.context = context;
        this.options = options;
        this.executor = executor;
        advertisement = context.getSharedPreferences("io.github.watchsync.camera_oobe", Context.MODE_PRIVATE);
    }

    boolean enabled() { return Config.enabled(options, Config.CAMERA_PREVIEW, false); }

    static boolean shouldEnableWatchController(boolean cameraCategoryOn) {
        return cameraCategoryOn;
    }

    static boolean shouldBlockStockDisable(boolean isSamsungDevice) {
        return !isSamsungDevice;
    }

    static String buildWatchAppEnablePayload(String packageName) {
        return buildWatchAppEnablePayload(packageName, "");
    }

    static String buildWatchAppEnablePayload(String packageName, String className) {
        try {
            return new JSONObject()
                .put("msgId", "app_enable")
                .put("msgType", 1)
                .put("data", new JSONObject()
                    .put("requestEnableStatus", true)
                    .put("packageName", packageName)
                    .put("className", className == null ? "" : className))
                .toString();
        } catch (org.json.JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String buildWatchAppsListRequestPayload() {
        try {
            return new JSONObject()
                .put("msgId", "wappslist")
                .put("msgType", 0)
                .put("data", "")
                .toString();
        } catch (org.json.JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String findWatchAppClassName(String watchAppsJson, String packageName) {
        if (watchAppsJson == null || watchAppsJson.isEmpty() || packageName == null || packageName.isEmpty()) {
            return null;
        }
        try {
            JSONArray array = new JSONArray(watchAppsJson);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                if (packageName.equals(item.optString("packageName"))) {
                    String cls = item.optString("className", "");
                    if (!cls.isEmpty()) return cls;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    static String discoverWatchAppClassName(Context context, String packageName) {
        if (context == null || packageName == null) return null;
        for (String dirName : new String[]{"Apps", "apps"}) {
            try {
                File appsDir = context.getDir(dirName, Context.MODE_PRIVATE);
                if (appsDir == null || !appsDir.isDirectory()) continue;
                File[] children = appsDir.listFiles();
                if (children == null) continue;
                for (File child : children) {
                    if (child.isDirectory()) {
                        for (String fileName : new String[]{"WatchApps_HiddenAppsList.txt", "WatchApps_AppsList.txt"}) {
                            File listFile = new File(child, fileName);
                            if (!listFile.isFile()) continue;
                            String json = new String(Files.readAllBytes(listFile.toPath()), StandardCharsets.UTF_8);
                            String found = findWatchAppClassName(json, packageName);
                            if (found != null) return found;
                        }
                    } else if ("WatchApps_HiddenAppsList.txt".equals(child.getName())
                            || "WatchApps_AppsList.txt".equals(child.getName())) {
                        String json = new String(Files.readAllBytes(child.toPath()), StandardCharsets.UTF_8);
                        String found = findWatchAppClassName(json, packageName);
                        if (found != null) return found;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    static List<String> enableClassNamesForPackage(String packageName, String discoveredClassName) {
        Set<String> names = new LinkedHashSet<>();
        if (discoveredClassName != null && !discoveredClassName.isEmpty()) {
            names.add(discoveredClassName);
        } else if (WATCH_CAMERA_PACKAGE.equals(packageName)) {
            names.add("com.samsung.android.watch.cameracontroller.PreviewActivity");
            names.add("com.samsung.android.watch.cameracontroller.ui.preview.PreviewActivity");
            names.add("com.samsung.android.watch.cameracontroller.CameraControllerActivity");
            names.add("com.samsung.android.watch.cameracontroller.MainActivity");
        } else if (ShmCompat.SAMSUNG_MESSAGES_PACKAGE.equals(packageName)) {
            names.add("com.samsung.android.messaging.ui.MainActivity");
        }
        if (names.isEmpty()) {
            names.add("");
        }
        return new ArrayList<>(names);
    }

    static boolean isWatchAppEnabledResponse(String json, String packageName) {
        if (json == null || packageName == null) return false;
        try {
            JSONObject root = new JSONObject(json);
            JSONObject data = root.optJSONObject("data");
            if (data == null) return false;
            return packageName.equals(data.optString("packageName")) && data.optBoolean("isEnabled", false);
        } catch (Exception ignored) {
            return false;
        }
    }

    void onWatchAppEnableResponse(String sourceNodeId, String json) {
        if (json == null) return;
        if (json.contains(WATCH_CAMERA_PACKAGE) || json.contains(ShmCompat.SAMSUNG_MESSAGES_PACKAGE)) {
            Log.i("WatchSync", "Watch app_enable response from " + sourceNodeId + ": " + json);
        }
        if (wantsWatchAppEnabled() && sourceNodeId != null && !sourceNodeId.isEmpty()
                && isWatchAppEnabledResponse(json, WATCH_CAMERA_PACKAGE)) {
            executor.execute(() -> WatchModule.safely("advertise camera after watch app_enable", () -> {
                sendVersion(sourceNodeId, "app_enable", 2);
                executor.schedule(() -> WatchModule.safely("re-advertise camera after watch app_enable", () ->
                    sendVersion(sourceNodeId, "app_enable-delayed", 1)), 1500, TimeUnit.MILLISECONDS);
            }));
        }
    }

    boolean wantsWatchAppEnabled() {
        return shouldEnableWatchController(Config.SyncCategory.CAMERA.enabled(options));
    }

    boolean protectsAdvertisedController() {
        return advertisement.contains("node");
    }

    static String selectAdvertiseTarget(Set<String> connected, Set<String> cameraCapable, Set<String> alarmCapable) {
        if (connected == null || connected.isEmpty()) return null;
        Set<String> eligible = new HashSet<>(cameraCapable);
        eligible.retainAll(connected);
        if (eligible.isEmpty()) {
            eligible.addAll(alarmCapable);
            eligible.retainAll(connected);
        }
        if (eligible.isEmpty()) {
            eligible.addAll(connected);
        }
        return eligible.size() == 1 ? eligible.iterator().next() : null;
    }

    void attach() {
        context.getContentResolver().registerContentObserver(SyncProvider.CAMERA_STATE_EVENT, false,
            ClockBridge.observe(() -> executor.execute(() -> publishStateWithRetry(session, 2))));
        refreshAdvertisement();
    }

    void refreshAdvertisement() {
        lastAdvertisedNode = null;
        executor.execute(() -> safe(this::beginAdvertisement));
    }

    void ensureAdvertised() {
        if (wantsWatchAppEnabled() && lastAdvertisedNode == null) {
            executor.execute(() -> safe(this::beginAdvertisement));
        }
    }

    void refreshAfterConnection() {
        lastAdvertisedNode = null;
        executor.schedule(() -> safe(this::beginAdvertisement), 2, TimeUnit.SECONDS);
    }

    private void beginAdvertisement() throws Exception {
        mappingRetries = 3;
        advertise();
    }

    private boolean phoneReady() {
        Bundle info = SyncProvider.call(context, "camera_supported", null, null);
        return info != null && info.getBoolean("available") && info.getBoolean("bluetooth");
    }

    private void advertise() throws Exception {
        if (!wantsWatchAppEnabled()) {
            if (session != 0) stop(true);
            return;
        }
        Set<String> connected = wear.nodes();
        String target = selectAdvertiseTarget(connected,
            wear.capabilityNodes(CameraProbe.WATCH_CAPABILITY),
            wear.capabilityNodes(WearBridge.ALARM_CAPABILITY));
        if (target == null) {
            DiagnosticLog.camera("advertise_wait", "no eligible connected watch");
            return;
        }
        DiagnosticLog.camera("advertise", "enable controller and send phone version");
        if (session != 0 && !target.equals(node)) stop(true);
        ShmCompat.refreshPluginCapability();
        String discoveredClass = discoverWatchAppClassName(context, WATCH_CAMERA_PACKAGE);
        if (discoveredClass == null) {
            WatchModule.safely("request watch apps list for camera className", () ->
                wear.sendTo(target, WATCH_APPS_PACKAGES_PATH, buildWatchAppsListRequestPayload()));
        }
        for (String cls : enableClassNamesForPackage(WATCH_CAMERA_PACKAGE, discoveredClass)) {
            WatchModule.safely("re-enable watch camera controller package", () ->
                wear.sendTo(target, WATCH_APPS_PACKAGES_PATH,
                    buildWatchAppEnablePayload(WATCH_CAMERA_PACKAGE, cls)));
        }
        sendVersion(target, "initial", 1);
        executor.schedule(() -> WatchModule.safely("re-advertise camera controller version", () ->
            sendVersion(target, "delayed", 1)), 1500, TimeUnit.MILLISECONDS);
        executor.schedule(() -> WatchModule.safely("re-advertise camera controller version post-enable", () ->
            sendVersion(target, "post-enable", 1)), 4500, TimeUnit.MILLISECONDS);
        lastAdvertisedNode = target;
        advertisement.edit().putString("node", target).apply();
        wear.status("camera_gate", "bt_enabled");
        if (enabled() && phoneReady() && !isBonded(wear.cameraWatchAddress(target))) {
            wear.status("camera_preview", "pairing");
            if (mappingRetries > 0) {
                mappingRetries--;
                executor.schedule(() -> safe(this::advertise), 1, TimeUnit.SECONDS);
            }
        }
    }

    boolean intercept(Object event) throws Exception {
        if (!enabled() || !CameraProbe.PATH.equals(Reflect.invoke(event, "getPath", new Class<?>[0]))) return false;
        byte[] data = (byte[]) Reflect.invoke(event, "getData", new Class<?>[0]);
        if (data == null || data.length == 0 || data.length > 4_096) {
            DiagnosticLog.camera("drop_packet", "invalid camera payload length="
                + (data == null ? -1 : data.length));
            return false;
        }
        JSONObject packet = new JSONObject(new String(data, StandardCharsets.UTF_8));
        String command = packet.optString("msgId");
        if (!COMMANDS.contains(command)) {
            DiagnosticLog.camera("packet_passthrough", "unhandled camera msgId=" + command);
            return false;
        }
        String source = (String) Reflect.invoke(event, "getSourceNodeId", new Class<?>[0]);
        if (source == null || source.isEmpty()) return false;
        long issued = SystemClock.elapsedRealtimeNanos();
        String value = packet.optString("value");
        executor.execute(() -> safe(() -> receive(source, command, value, issued)));
        DiagnosticLog.camera("command", command);
        return true;
    }

    static boolean shouldRestartStaleSession(String command, String phase, long elapsedMs) {
        if ("notify-app-version".equals(command)) {
            return elapsedMs > 3_000L;
        }
        if ("request-camera-start".equals(command) || "notify-camera-controller-app-launched".equals(command)) {
            return !"streaming".equals(phase) && elapsedMs > 2_500L;
        }
        return false;
    }

    static boolean shouldCloseRecentlyEndedSession(String source, String lastNode,
            long lastSession, long endedAtMs, long nowMs) {
        return source != null && source.equals(lastNode) && lastSession > 0L
            && nowMs >= endedAtMs && nowMs - endedAtMs <= RECENT_TERMINATE_WINDOW_MS;
    }

    static boolean shouldInterceptDisplayReceiver(boolean nonSamsungHost) {
        return nonSamsungHost;
    }

    static boolean shouldResumeWithoutSession(String command, boolean activeSession) {
        return !activeSession && "notify-camera-controller-app-resumed".equals(command);
    }

    private void receive(String source, String command, String value, long issued) throws Exception {
        if (!enabled()) {
            DiagnosticLog.camera("drop_command", command + " camera category disabled");
            return;
        }
        if (source.equals(node) && session != 0) {
            long elapsed = SystemClock.elapsedRealtime() - startedAt;
            switch (command) {
                case "notify-app-version" -> {
                    if (shouldRestartStaleSession(command, phase, elapsed)) {
                        stop(false);
                        offeredBy = null;
                    }
                }
                case "request-camera-start", "notify-camera-controller-app-launched" -> {
                    if (shouldRestartStaleSession(command, phase, elapsed)) {
                        stop(false);
                    } else {
                        if ("streaming".equals(phase)) publishCurrentState();
                        return;
                    }
                }
                case CameraProbe.SHUTTER -> {
                    if (!paused && "streaming".equals(phase)
                            && CameraProbe.freshShutter(issued, 0, SystemClock.elapsedRealtimeNanos())) {
                        DiagnosticLog.camera("shutter", "request");
                        Bundle request = new Bundle();
                        request.putLong("issued", issued);
                        request.putLong("session", session);
                        Bundle accepted = SyncProvider.call(context, "camera_shutter", null, request);
                        if (accepted == null || !accepted.getBoolean("accepted")) send(source, "on-cancel-capture", "");
                    } else send(source, "on-cancel-capture", "");
                    return;
                }
                case "request-current-states" -> { if ("streaming".equals(phase)) publishCurrentState(); return; }
                case "notify-camera-controller-app-paused" -> { paused = true; return; }
                case "notify-camera-controller-app-resumed" -> {
                    paused = false;
                    DiagnosticLog.camera("session_resumed", "active session phase=" + phase);
                    if ("streaming".equals(phase)) publishCurrentState();
                    return;
                }
                case "request-camera-terminate", "notify-camera-controller-app-terminated" -> {
                    stop(false, true);
                    return;
                }
                case "request-wfd-disconnect" -> {
                    stop(false);
                    return;
                }
                default -> { }
            }
        } else if (("request-camera-terminate".equals(command)
                || "notify-camera-controller-app-terminated".equals(command))
                && shouldCloseRecentlyEndedSession(source, lastEndedNode, lastEndedSession,
                    lastEndedAt, SystemClock.elapsedRealtime())) {
            long targetSession = lastEndedSession;
            lastEndedNode = null;
            lastEndedSession = 0L;
            lastEndedAt = 0L;
            requestCameraClose(targetSession);
            return;
        }
        boolean connected = wear.nodes().contains(source);
        boolean capable = connected && wear.capabilityNodes(CameraProbe.WATCH_CAPABILITY).contains(source);
        if (!connected || !capable) {
            DiagnosticLog.camera("drop_command", command + " source=" + source
                + " connected=" + connected + " capable=" + capable);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean resumeWithoutSession = shouldResumeWithoutSession(command, session != 0 && source.equals(node));
        if (resumeWithoutSession) {
            btRequested = true;
            openRequested = true;
            DiagnosticLog.camera("resume_without_session", "resuming preview with no active session");
        } else {
            if (!source.equals(offeredBy) || now - offeredAt > 12_000) {
                offeredBy = source;
                offeredAt = now;
                // Keep BT preference across "Reopen" clicks where the watch only sends request-camera-start.
                btRequested = btCapableNodes.contains(source) || source.equals(lastAdvertisedNode)
                    || source.equals(advertisement.getString("node", null));
                openRequested = false;
            }
            switch (command) {
                case "notify-camera-controller-mirroring-type" -> {
                    String mirroring = new JSONObject(value).optString("mirroringType");
                    btRequested = "bt".equals(mirroring);
                    if (btRequested) btCapableNodes.add(source);
                    DiagnosticLog.camera("mirroring_type", "type=" + mirroring + " openRequested=" + openRequested);
                }
                case "notify-camera-controller-app-launched", "request-camera-start" -> openRequested = true;
                case "request-wfd-on" -> { reportStartUnavailable(source, "failed"); return; }
                default -> { return; }
            }
        }
        if (btRequested && openRequested && (session == 0 || !source.equals(node))) {
            openRequested = false;
            start(source, issued);
        } else {
            DiagnosticLog.camera("start_deferred", command + " btRequested=" + btRequested
                + " openRequested=" + openRequested + " session=" + session);
        }
    }

    private void start(String source, long issued) throws Exception {
        if (!phoneReady()) {
            DiagnosticLog.camera("start_unavailable", "phone preview or permission not ready");
            reportStartUnavailable(source, "failed");
            return;
        }
        if (!CameraShutterBridge.canUseCameraNow(context)) {
            DiagnosticLog.camera("start_unavailable", "phone locked or display off");
            reportStartUnavailable(source, "failed");
            return;
        }
        String address = wear.cameraWatchAddress(source);
        if (!isBonded(address)) {
            DiagnosticLog.camera("start_unavailable", "watch not bonded or nearby permission missing");
            reportStartUnavailable(source, "pairing");
            return;
        }
        DiagnosticLog.camera("start", "session accepted");
        if (session != 0) stop(true);
        lastEndedNode = null;
        lastEndedSession = 0L;
        lastEndedAt = 0L;
        node = source;
        session = SystemClock.elapsedRealtimeNanos();
        startedAt = SystemClock.elapsedRealtime();
        phase = "";
        lastFront = null;
        paused = false;
        lastCaptureSerial = 0;
        cameraStartedSent = false;
        Bundle request = new Bundle();
        request.putLong("session", session);
        request.putString("address", address);
        long token = session;
        SyncProvider.call(context, "camera_preview_start", null, request);
        wear.status("camera_preview", "waiting");
        Runnable autoLaunchCamera = () -> safe(() -> {
            if (session != token || !phase.isEmpty()) {
                DiagnosticLog.camera("auto_launch_deferred", "token=" + token + " phase=" + phase);
                return;
            }
            Bundle state = SyncProvider.call(context, "camera_preview_state", null, null);
            if (state != null && state.getLong("session") == token && state.getString("phase", "").isEmpty()) {
                DiagnosticLog.camera("auto_launch", "opening Xiaomi Camera for session " + token);
                wear.openXiaomiCamera(issued, token);
            } else {
                DiagnosticLog.camera("auto_launch_deferred", "provider state not ready for " + token);
            }
        });
        executor.schedule(autoLaunchCamera, 200, TimeUnit.MILLISECONDS);
        executor.schedule(autoLaunchCamera, 1200, TimeUnit.MILLISECONDS);
        executor.schedule(() -> safe(() -> {
            if (session == token && !"streaming".equals(phase)) {
                DiagnosticLog.camera("start_timeout", "not streaming after 25s, last phase=" + phase);
                wear.status("camera_preview", "failed");
                stop(true);
            }
        }), 25, TimeUnit.SECONDS);
        executor.schedule(() -> pollState(token), 100, TimeUnit.MILLISECONDS);
    }

    private void reportStartUnavailable(String target, String status) throws Exception {
        wear.status("camera_preview", status);
        send(target, "on-camera-terminated", "{}");
    }

    private void publishStateWithRetry(long token, int retries) {
        if (token == 0 || session != token) return;
        try {
            publishState();
        } catch (Exception | LinkageError e) {
            Log.w("WatchSync", "Watch7 camera state could not be sent", e);
            if (retries > 0) executor.schedule(() -> publishStateWithRetry(token, retries - 1), 300, TimeUnit.MILLISECONDS);
        }
    }

    private void pollState(long token) {
        if (session != token) return;
        publishStateWithRetry(token, 0);
        // Android can defer ContentObserver callbacks while Galaxy Wearable is in the background.
        if (session == token) {
            int delay = "streaming".equals(phase) ? 500 : 100;
            executor.schedule(() -> pollState(token), delay, TimeUnit.MILLISECONDS);
        }
    }

    @SuppressLint("MissingPermission")
    private boolean isBonded(String address) {
        if (!BluetoothCameraPreview.bluetoothAllowed(context) || address == null
                || !BluetoothAdapter.checkBluetoothAddress(address)) return false;
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        return adapter != null && adapter.isEnabled()
            && adapter.getRemoteDevice(address).getBondState() == BluetoothDevice.BOND_BONDED;
    }

    private void publishState() throws Exception {
        if (session == 0) return;
        Bundle state = SyncProvider.call(context, "camera_preview_state", null, null);
        if (state == null || state.getLong("session") != session) {
            stop(true);
            return;
        }
        String next = state.getString("phase", "");
        if (!phase.equals(next)) {
            DiagnosticLog.camera("phase", phase + " -> " + next);
            if (!cameraStartedSent && ("ready".equals(next) || "streaming".equals(next))) {
                send(node, "on-camera-started", "");
                cameraStartedSent = true;
            }
            switch (next) {
                case "streaming" -> {
                    var settings = new JSONObject().put("supportZoom", false).put("isZoomAvailable", false)
                        .put("supportAngleChange", false).put("supportTouchFocus", false).put("zoomCategory", "NOT_SUPPORT");
                    send(node, "on-set-special-states", settings.toString());
                    publishCurrentState();
                    wear.status("camera_preview", "streaming");
                }
                case "closed", "failed" -> {
                    wear.status("camera_preview", next);
                    stop(true);
                    return;
                }
                default -> { }
            }
            phase = next;
        }
        boolean front = state.getBoolean("front");
        if ("streaming".equals(phase) && lastFront != null && lastFront != front) {
            publishCurrentState();
        }
        lastFront = front;
        int serial = state.getInt("capture_serial");
        if (serial > lastCaptureSerial) {
            DiagnosticLog.camera("shutter_result", state.getBoolean("capture") ? "captured" : "cancelled");
            send(node, state.getBoolean("capture") ? "on-picture-taken" : "on-cancel-capture", "");
            lastCaptureSerial = serial;
        }
    }

    private void publishCurrentState() throws Exception {
        Bundle state = SyncProvider.call(context, "camera_preview_state", null, null);
        if (state == null || state.getLong("session") != session) return;
        var current = new JSONObject().put("modeName", "Photo").put("isRecordingMode", false)
            .put("isSupported", 1).put("lensState", state.getBoolean("front") ? "front" : "back")
            .put("flashState", "off").put("timerState", "disabled").put("orientation", 0)
            .put("previewWidth", CameraPreviewWire.SIZE).put("previewHeight", CameraPreviewWire.SIZE)
            .put("supportNewTimerConcept", false).put("zoomLevel", 100).put("zoomMin", 100).put("zoomMax", 100);
        send(node, "on-set-current-states", current.toString());
    }

    private void stop(boolean tellWatch) throws Exception {
        stop(tellWatch, false);
    }

    private void stop(boolean tellWatch, boolean closeCamera) throws Exception {
        DiagnosticLog.camera("stop", closeCamera ? "watch requested camera close" : "session closed");
        String target = node;
        long ended = session;
        Bundle request = new Bundle();
        request.putLong("session", ended);
        request.putBoolean("close_camera", closeCamera);
        session = 0;
        node = null;
        phase = "";
        if (ended > 0L && target != null && !closeCamera) {
            lastEndedNode = target;
            lastEndedSession = ended;
            lastEndedAt = SystemClock.elapsedRealtime();
        } else {
            lastEndedNode = null;
            lastEndedSession = 0L;
            lastEndedAt = 0L;
        }
        SyncProvider.call(context, "camera_preview_end", null, request);
        if (!tellWatch) wear.status("camera_preview", "closed");
        if (tellWatch && target != null) send(target, "on-camera-terminated", "{}");
    }

    private void requestCameraClose(long endedSession) {
        Bundle request = new Bundle();
        request.putLong("session", endedSession);
        request.putBoolean("close_camera", true);
        SyncProvider.call(context, "camera_preview_end", null, request);
        wear.status("camera_preview", "closed");
    }

    private void sendVersion(String preferred, String reason, int retries) {
        if (!wantsWatchAppEnabled()) return;
        try {
            Set<String> connected = wear.nodes();
            String target = connected.contains(preferred) ? preferred : selectAdvertiseTarget(connected,
                wear.capabilityNodes(CameraProbe.WATCH_CAPABILITY),
                wear.capabilityNodes(WearBridge.ALARM_CAPABILITY));
            if (target == null) {
                DiagnosticLog.camera("advertise_wait", reason + ": no connected watch");
                return;
            }
            if (!target.equals(preferred)) {
                DiagnosticLog.camera("advertise_version", reason + ": follow current node");
            }
            wear.sendTo(target, OOBE_PATH, CameraPreviewWire.BLUETOOTH_PHONE_VERSION);
        } catch (Exception | LinkageError error) {
            DiagnosticLog.cameraError("advertise_version_" + reason, error);
            if (retries > 0) {
                executor.schedule(() -> safe(() -> sendVersion(null, reason, retries - 1)),
                    2, TimeUnit.SECONDS);
            }
        }
    }

    private void send(String source, String command, String value) throws Exception {
        String body = new JSONObject().put("msgId", command).put("value", value).toString();
        wear.sendTo(source, CameraProbe.PATH, body);
    }

    private static void safe(WatchModule.Checked action) {
        WatchModule.safely("stock Watch7 camera", action);
    }
}
