package io.github.watchsync;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Hooks com.samsung.wearable.watch7plugin's BudsControllerService to expose Xiaomi TWS
 * earbuds on Watch7's stock Buds Controller (/indicator_buds) and forward noise-control
 * commands back to XiaomiBudsSource via SyncProvider.
 */
final class BudsControllerBridge {
    private static final String TAG = "WatchSync";
    private static final String SERVICE_CLASS = "com.samsung.android.companionservice.budscontroller.BudsControllerService";
    private static final String DATALAYER_CLASS = "com.samsung.android.companionservice.budscontroller.util.DataLayerUtil";
    private static final String CALLBACK_CLASS = "com.samsung.android.companionservice.budscontroller.util.ResponseCallback";
    private static final String WATCH_CLASS = "com.google.android.libraries.wear.companion.watch.Watch";
    private static final String CONN_STATE_CLASS = "com.google.android.libraries.wear.companion.watch.ConnectionState";

    private static volatile BudsControllerBridge instance;

    private final Context context;
    private final ClassLoader loader;
    private final SharedPreferences prefs;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Set<String> consumerNodes = ConcurrentHashMap.newKeySet();
    private final Set<String> connectedNodes = ConcurrentHashMap.newKeySet();
    private final Map<String, BudsProtocol.DeviceState> cachedDevices = new ConcurrentHashMap<>();
    private final Map<String, String> lastSentDeviceJson = new ConcurrentHashMap<>();
    private final Map<String, Boolean> lastConnectedState = new ConcurrentHashMap<>();

    private volatile WeakReference<Object> serviceRef = new WeakReference<>(null);
    private volatile String lastSentProviderJson = "";
    private volatile boolean observerRegistered;
    private ContentObserver budsObserver;

    private BudsControllerBridge(Context context, ClassLoader loader, SharedPreferences prefs) {
        this.context = context;
        this.loader = loader;
        this.prefs = prefs;
    }

    static void install(WatchModule module, ClassLoader loader, Context app, SharedPreferences prefs)
            throws ReflectiveOperationException {
        if (instance != null) return;
        BudsControllerBridge bridge = new BudsControllerBridge(app, loader, prefs);
        instance = bridge;

        Class<?> serviceClass = Reflect.type(loader, SERVICE_CLASS);
        Class<?> msgEventClass = Reflect.type(loader, WearBridge.GMS + "B");
        Class<?> watchClass = Reflect.type(loader, WATCH_CLASS);
        Class<?> connStateClass = Reflect.type(loader, CONN_STATE_CLASS);

        module.hook(Reflect.method(serviceClass, "onCreate")).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("attach BudsControllerService", () -> bridge.onServiceCreated(chain.getThisObject()));
            return result;
        });

        module.hook(Reflect.method(serviceClass, "onDestroy")).intercept(chain -> {
            WatchModule.safely("detach BudsControllerService", () -> bridge.onServiceDestroyed(chain.getThisObject()));
            return chain.proceed();
        });

        module.hook(Reflect.method(serviceClass, "onDataLayerMsgReceived", msgEventClass)).intercept(chain -> {
            try {
                if (bridge.interceptMessage(chain.getThisObject(), chain.getArg(0))) {
                    return null;
                }
            } catch (Exception e) {
                Log.w(TAG, "BudsController message intercept failed", e);
            }
            return chain.proceed();
        });

        WatchModule.safely("hook BudsControllerService.sendMsgChangedProvider", () ->
            module.hook(Reflect.method(serviceClass, "sendMsgChangedProvider", JSONObject.class)).intercept(chain -> {
                if (bridge.isEnabled() && chain.getArg(0) instanceof JSONObject stockProvider) {
                    List<BudsProtocol.DeviceState> devices = bridge.currentDevices();
                    if (!devices.isEmpty()) {
                        JSONObject merged = BudsProtocol.mergeProviderObject(stockProvider, devices);
                        bridge.lastSentProviderJson = merged.toString();
                        return chain.proceed(new Object[]{merged});
                    }
                }
                return chain.proceed();
            })
        );

        WatchModule.safely("hook BudsControllerService.onConnectionStateChanged", () ->
            module.hook(Reflect.method(serviceClass, "onConnectionStateChanged", watchClass, connStateClass))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    WatchModule.safely("track BudsController watch node", () ->
                        bridge.onWatchConnectionChanged(chain.getArg(0), chain.getArg(1)));
                    return result;
                })
        );
    }

    static void refreshIfInstalled() {
        BudsControllerBridge bridge = instance;
        if (bridge != null) {
            bridge.refresh();
        }
    }

    void refresh() {
        worker.execute(() -> {
            if (!isEnabled()) {
                lastSentDeviceJson.clear();
                lastConnectedState.clear();
                lastSentProviderJson = "";
                Object service = serviceRef.get();
                if (service != null) {
                    JSONObject stock = readStockProvider(service);
                    if (stock != null) {
                        sendToConsumers(BudsProtocol.buildMessage("changed_provider", null, stock, null));
                    }
                }
                return;
            }
            requestSourceRefresh();
            syncFromProvider(true);
        });
    }

    private void onServiceCreated(Object service) {
        serviceRef = new WeakReference<>(service);
        registerObserver();
        if (isEnabled()) {
            worker.execute(() -> {
                requestSourceRefresh();
                syncFromProvider(true);
            });
        }
    }

    private void onServiceDestroyed(Object service) {
        if (serviceRef.get() == service) {
            serviceRef = new WeakReference<>(null);
        }
        consumerNodes.clear();
        connectedNodes.clear();
        if (observerRegistered && budsObserver != null) {
            try { context.getContentResolver().unregisterContentObserver(budsObserver); } catch (RuntimeException ignored) { }
            observerRegistered = false;
        }
    }

    private void registerObserver() {
        if (observerRegistered) return;
        budsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) {
                worker.execute(() -> syncFromProvider(false));
            }
        };
        try {
            context.getContentResolver().registerContentObserver(SyncProvider.BUDS_EVENT, false, budsObserver);
            observerRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to observe Xiaomi earbuds state", e);
        }
    }

    private void onWatchConnectionChanged(Object watch, Object state) {
        if (watch == null || state == null) return;
        String peerId;
        try {
            peerId = (String) Reflect.invoke(watch, "getPeerId", new Class<?>[0]);
        } catch (Exception ignored) {
            return;
        }
        if (peerId == null || peerId.isBlank()) return;
        String stateName = state.toString();
        if ("DISCONNECTED".equals(stateName)) {
            consumerNodes.remove(peerId);
            connectedNodes.remove(peerId);
        } else if ("BLUETOOTH".equals(stateName)) {
            connectedNodes.add(peerId);
            if (isEnabled()) {
                worker.execute(() -> {
                    requestSourceRefresh();
                    syncFromProvider(true);
                });
            }
        }
    }

    private boolean interceptMessage(Object service, Object event) throws Exception {
        if (!isEnabled() || event == null) return false;
        serviceRef = new WeakReference<>(service);
        String path = (String) Reflect.invoke(event, "getPath", new Class<?>[0]);
        if (!BudsProtocol.PATH.equals(path)) return false;

        String nodeId = (String) Reflect.invoke(event, "getSourceNodeId", new Class<?>[0]);
        byte[] rawData = (byte[]) Reflect.invoke(event, "getData", new Class<?>[0]);
        if (nodeId == null || nodeId.isBlank() || rawData == null || rawData.length == 0) return false;

        JSONObject msg = new JSONObject(new String(rawData, StandardCharsets.UTF_8));
        String msgId = msg.optString("msg_id", "");
        if (msgId.isEmpty()) return false;
        Integer reqId = msg.has("req_id") && !msg.isNull("req_id") ? msg.optInt("req_id") : null;

        if ("reject_message".equals(msgId)) {
            consumerNodes.remove(nodeId);
            return false;
        }

        releaseRejectedNode(nodeId);
        consumerNodes.add(nodeId);
        connectedNodes.add(nodeId);
        addStockConsumer(service, nodeId);

        switch (msgId) {
            case "get_provider" -> {
                loadFromProviderNow();
                requestSourceRefreshAsync();
                JSONObject stock = readStockProvider(service);
                JSONObject merged = BudsProtocol.mergeProviderObject(stock, currentDevices());
                lastSentProviderJson = merged.toString();
                sendDataLayerMessage(nodeId, BudsProtocol.buildMessage("get_provider_rsp", reqId, merged, null));
                return true;
            }
            case "get_device" -> {
                String address = BudsProtocol.normalizeAddress(msg.optString("extra", ""));
                loadFromProviderNow();
                BudsProtocol.DeviceState device = cachedDevices.get(address);
                if (device == null) return false;
                requestSourceRefreshAsync();
                JSONObject devObj = BudsProtocol.buildDeviceObject(device);
                lastSentDeviceJson.put(address, devObj.toString());
                sendDataLayerMessage(nodeId, BudsProtocol.buildMessage("get_device_rsp", reqId, devObj, null));
                return true;
            }
            case "set_device" -> {
                BudsProtocol.SetCommand cmd = BudsProtocol.parseSetDeviceCommand(msg);
                if (cmd == null) return false;
                loadFromProviderNow();
                BudsProtocol.DeviceState current = cachedDevices.get(cmd.address());
                if (current == null) return false;

                BudsProtocol.DeviceState updated = current;
                long now = System.currentTimeMillis();
                if (cmd.ancMode() >= BudsProtocol.ANC_OFF && cmd.ancMode() <= BudsProtocol.ANC_AMBIENT) {
                    updated = updated.withAncMode(cmd.ancMode(), now);
                }
                if (cmd.blockTouch() != null) {
                    updated = updated.withBlockTouch(cmd.blockTouch(), now);
                }
                cachedDevices.put(cmd.address(), updated);

                Bundle cmdBundle = new Bundle();
                cmdBundle.putString("kind", "set_device");
                cmdBundle.putString("address", cmd.address());
                cmdBundle.putInt("anc_mode", cmd.ancMode());
                if (cmd.blockTouch() != null) cmdBundle.putBoolean("block_touch", cmd.blockTouch());
                try {
                    SyncProvider.call(context, "buds_command", cmd.address(), cmdBundle);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Unable to forward Buds set_device command", e);
                }

                JSONObject devObj = BudsProtocol.buildDeviceObject(updated);
                lastSentDeviceJson.put(cmd.address(), devObj.toString());
                sendDataLayerMessage(nodeId, BudsProtocol.buildMessage("set_device_rsp", reqId, devObj, null));
                sendToConsumers(BudsProtocol.buildMessage("changed_device", null, devObj, null));
                return true;
            }
            case "launch_manager" -> {
                String address = extractTargetAddress(msg);
                loadFromProviderNow();
                if (!cachedDevices.containsKey(address)) return false;
                openXiaomiHeadsetSettings(address);
                sendDataLayerMessage(nodeId, BudsProtocol.buildMessage("launch_manager_rsp", reqId, null, null));
                return true;
            }
            default -> {
                String address = extractTargetAddress(msg);
                loadFromProviderNow();
                if (address.isEmpty() || !cachedDevices.containsKey(address)) return false;
                Log.i(TAG, "BudsController unsupported Xiaomi command msg_id=" + msgId);
                sendDataLayerMessage(nodeId,
                    BudsProtocol.buildMessage(msgId + "_rsp", reqId, null, "not_supported"));
                return true;
            }
        }
    }

    private void syncFromProvider(boolean force) {
        if (!isEnabled()) return;
        List<BudsProtocol.DeviceState> devices = loadFromProviderNow();
        Object service = serviceRef.get();
        JSONObject stock = service == null ? null : readStockProvider(service);
        JSONObject merged = BudsProtocol.mergeProviderObject(stock, devices);
        String providerJson = merged.toString();

        if (force || !providerJson.equals(lastSentProviderJson)) {
            lastSentProviderJson = providerJson;
            sendToConsumers(BudsProtocol.buildMessage("changed_provider", null, merged, null));
        }

        for (BudsProtocol.DeviceState device : devices) {
            String addr = device.address();
            Boolean prevConnected = lastConnectedState.put(addr, device.connected());
            if (prevConnected != null && prevConnected != device.connected()) {
                JSONObject connExtra = new JSONObject();
                try {
                    connExtra.put("address", addr);
                    connExtra.put("connected", device.connected());
                    connExtra.put("package_name", BudsProtocol.VIRTUAL_PACKAGE);
                } catch (JSONException ignored) { }
                sendForceToConnected(BudsProtocol.buildMessage("changed_connection_state", null, connExtra, null));
            }
            if (device.connected()) {
                JSONObject devObj = BudsProtocol.buildDeviceObject(device);
                String devJson = devObj.toString();
                if (force || !devJson.equals(lastSentDeviceJson.get(addr))) {
                    lastSentDeviceJson.put(addr, devJson);
                    sendToConsumers(BudsProtocol.buildMessage("changed_device", null, devObj, null));
                }
            }
        }
    }

    private List<BudsProtocol.DeviceState> loadFromProviderNow() {
        try {
            Bundle res = SyncProvider.call(context, "buds_get_state", null, null);
            String json = res == null ? null : res.getString("value");
            List<BudsProtocol.DeviceState> list = BudsProtocol.deserializeDevices(json);
            Map<String, BudsProtocol.DeviceState> next = new LinkedHashMap<>();
            for (BudsProtocol.DeviceState device : list) {
                next.put(device.address(), device);
            }
            cachedDevices.keySet().retainAll(next.keySet());
            cachedDevices.putAll(next);
            return list;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to load Xiaomi earbuds state from SyncProvider", e);
            return currentDevices();
        }
    }

    private List<BudsProtocol.DeviceState> currentDevices() {
        return List.copyOf(cachedDevices.values());
    }

    private void requestSourceRefresh() {
        try {
            SyncProvider.call(context, "buds_refresh", null, null);
        } catch (RuntimeException ignored) { }
    }

    private void requestSourceRefreshAsync() {
        worker.execute(this::requestSourceRefresh);
    }

    private boolean isEnabled() {
        try {
            return Config.enabled(prefs, Config.XIAOMI_BUDS, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void sendToConsumers(JSONObject payload) {
        Set<String> targets = new LinkedHashSet<>(consumerNodes);
        Object service = serviceRef.get();
        if (service != null) {
            targets.addAll(readStockConsumers(service));
        }
        for (String node : targets) {
            sendDataLayerMessage(node, payload);
        }
    }

    private void sendForceToConnected(JSONObject payload) {
        Set<String> targets = new LinkedHashSet<>(connectedNodes);
        targets.addAll(consumerNodes);
        Object service = serviceRef.get();
        if (service != null) {
            targets.addAll(readStockForceNodes(service));
        }
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        for (String node : targets) {
            try {
                Class<?> dl = Reflect.type(loader, DATALAYER_CLASS);
                Class<?> cb = Reflect.type(loader, CALLBACK_CLASS);
                Method forceSend = dl.getMethod("forceSendMessage", String.class, String.class, byte[].class, cb);
                forceSend.invoke(null, node, BudsProtocol.PATH, bytes, null);
            } catch (Exception e) {
                sendDataLayerMessage(node, payload);
            }
        }
    }

    private void sendDataLayerMessage(String node, JSONObject payload) {
        if (node == null || node.isBlank() || payload == null) return;
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        try {
            Class<?> dl = Reflect.type(loader, DATALAYER_CLASS);
            Class<?> cb = Reflect.type(loader, CALLBACK_CLASS);
            Method send = dl.getMethod("sendMessage", String.class, String.class, byte[].class, cb);
            send.invoke(null, node, BudsProtocol.PATH, bytes, null);
        } catch (Exception e) {
            Log.w(TAG, "Unable to send BudsController message to " + node, e);
        }
    }

    private void releaseRejectedNode(String node) {
        try {
            Class<?> dl = Reflect.type(loader, DATALAYER_CLASS);
            dl.getMethod("releaseRejectedNode", String.class).invoke(null, node);
        } catch (Exception ignored) { }
    }

    private JSONObject readStockProvider(Object service) {
        try {
            Field f = Reflect.field(service.getClass(), "mProviderObject");
            Object obj = f.get(service);
            return obj instanceof JSONObject json ? json : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private void addStockConsumer(Object service, String nodeId) {
        try {
            Field f = Reflect.field(service.getClass(), "mConsumerList");
            Object obj = f.get(service);
            if (obj instanceof Set<?> set) {
                ((Set<String>) set).add(nodeId);
            }
        } catch (Exception ignored) { }
    }

    @SuppressWarnings("unchecked")
    private Set<String> readStockConsumers(Object service) {
        try {
            Field f = Reflect.field(service.getClass(), "mConsumerList");
            Object obj = f.get(service);
            if (obj instanceof Set<?> set) return new LinkedHashSet<>((Set<String>) set);
        } catch (Exception ignored) { }
        return Set.of();
    }

    @SuppressWarnings("unchecked")
    private Set<String> readStockForceNodes(Object service) {
        try {
            Field f = Reflect.field(service.getClass(), "mForceSendList");
            Object obj = f.get(service);
            if (obj instanceof Set<?> set) return new LinkedHashSet<>((Set<String>) set);
        } catch (Exception ignored) { }
        return Set.of();
    }

    private static String extractTargetAddress(JSONObject msg) {
        String direct = BudsProtocol.normalizeAddress(msg.optString("extra", ""));
        if (!direct.isEmpty()) return direct;
        JSONObject extra = msg.optJSONObject("extra");
        return extra == null ? "" : BudsProtocol.normalizeAddress(extra.optString("address", ""));
    }

    private void openXiaomiHeadsetSettings(String address) {
        try {
            Intent miui = new Intent("miui.bluetooth.action.HEADSET_SETTINGS");
            miui.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                BluetoothDevice device = adapter.getRemoteDevice(address);
                miui.putExtra(BluetoothDevice.EXTRA_DEVICE, device);
            }
            context.startActivity(miui);
            return;
        } catch (RuntimeException ignored) { }
        try {
            Intent fallback = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        } catch (RuntimeException ignored) { }
    }
}
