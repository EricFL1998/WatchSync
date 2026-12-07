package io.github.watchsync;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Hooks com.xiaomi.bluetooth (BluetoothHeadsetService + FragmentHandler) to observe
 * Xiaomi TWS earbuds (battery, ANC/transparent/off mode, in-ear/case wear state) and
 * execute ANC mode changes requested by Galaxy Watch7's stock Buds Controller.
 */
final class XiaomiBudsSource {
    private static final String TAG = "WatchSync";
    private static final String SERVICE_CLASS = "com.android.bluetooth.ble.app.headset.BluetoothHeadsetService";
    private static final String FRAGMENT_HANDLER_CLASS = "com.android.bluetooth.ble.app.headset.FragmentHandler";
    private static final String CALLBACK_INTERFACE = "com.android.bluetooth.ble.app.IMiuiHeadsetCallback";
    private static final String ACTION_UPDATE_BATTERY = "com.xiaomi.bluetooth.action.UPDATE_NOTIFICATION_BATTERY";
    private static final String ACTION_LE_AUDIO_STATE = "android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED";
    private static final String ACTION_ALIAS_CHANGED = "android.bluetooth.device.action.ALIAS_CHANGED";
    private static final String PREFS_DEVICE_CACHE = "DeviceIdCached";
    private static final String PREFS_DEVICE_ID_ALT = "HEADSET_DEVICE_ID_INFO";
    private static final long CONFIG_REQUEST_COOLDOWN_MS = 15_000L;

    private static volatile XiaomiBudsSource activeInstance;

    private final ClassLoader loader;
    private final SharedPreferences prefs;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final Map<String, MutableState> liveStates = new ConcurrentHashMap<>();
    private final Map<String, Long> lastConfigRequestAt = new ConcurrentHashMap<>();
    private final Set<String> registeredDevices = ConcurrentHashMap.newKeySet();

    private volatile Context serviceContext;
    private volatile Object headsetBinder;
    private volatile Object callbackProxy;
    private volatile boolean globalCallbackRegistered;
    private volatile String lastPublishedJson = "";
    private volatile ScheduledFuture<?> pendingPublish;
    private BroadcastReceiver receiver;
    private ContentObserver commandObserver;
    private SharedPreferences.OnSharedPreferenceChangeListener prefListener;

    private static final class MutableState {
        volatile int batteryLeft = -1;
        volatile int batteryRight = -1;
        volatile int batteryCase = -1;
        volatile boolean chargingLeft;
        volatile boolean chargingRight;
        volatile boolean chargingCase;
        volatile int ancMode = BudsProtocol.ANC_UNKNOWN;
        volatile int wearMask = -1;
        volatile boolean blockTouch;
        volatile long updatedAt;
    }

    private XiaomiBudsSource(ClassLoader loader, SharedPreferences prefs) {
        this.loader = loader;
        this.prefs = prefs;
    }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs) throws ReflectiveOperationException {
        if (activeInstance != null) return;
        XiaomiBudsSource source = new XiaomiBudsSource(loader, prefs);
        activeInstance = source;

        Class<?> serviceClass = Reflect.type(loader, SERVICE_CLASS);
        module.hook(Reflect.method(serviceClass, "onCreate")).intercept(chain -> {
            Object result = chain.proceed();
            if (chain.getThisObject() instanceof Context context) {
                WatchModule.safely("start Xiaomi earbuds source", () -> source.attach(context));
            }
            return result;
        });
        module.hook(Reflect.method(serviceClass, "onBind", Intent.class)).intercept(chain -> {
            Object binder = chain.proceed();
            if (binder != null) {
                WatchModule.safely("capture Xiaomi headset binder", () -> source.onBinderCaptured(binder));
            }
            return binder;
        });
        module.hook(Reflect.method(serviceClass, "onDestroy")).intercept(chain -> {
            WatchModule.safely("stop Xiaomi earbuds source", source::detach);
            return chain.proceed();
        });
        WatchModule.safely("hook Xiaomi wear state", () ->
            module.hook(Reflect.method(serviceClass, "setDeviceInEarOrBoxStateInfo", BluetoothDevice.class, byte.class))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    WatchModule.safely("observe Xiaomi wear state", () -> {
                        if (chain.getArg(0) instanceof BluetoothDevice device && chain.getArg(1) instanceof Byte raw) {
                            source.onWearMaskUpdated(device.getAddress(), raw & 0xFF);
                        }
                    });
                    return result;
                })
        );
        WatchModule.safely("hook Xiaomi FragmentHandler cache writes", () -> {
            Class<?> handlerClass = Reflect.type(loader, FRAGMENT_HANDLER_CLASS);
            module.hook(Reflect.method(handlerClass, "saveLastBattery", String.class, BluetoothDevice.class, boolean.class))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    WatchModule.safely("observe Xiaomi cached battery", () -> {
                        boolean clear = Boolean.TRUE.equals(chain.getArg(2));
                        if (!clear && chain.getArg(0) instanceof String raw
                                && chain.getArg(1) instanceof BluetoothDevice device) {
                            source.onBatteryTextUpdated(device.getAddress(), raw);
                        }
                    });
                    return result;
                });
            module.hook(Reflect.method(handlerClass, "saveLastAnc", String.class, String.class, boolean.class))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    WatchModule.safely("observe Xiaomi cached ANC", () -> {
                        boolean clear = Boolean.TRUE.equals(chain.getArg(2));
                        if (!clear && chain.getArg(0) instanceof String raw
                                && chain.getArg(1) instanceof String addr) {
                            source.onAncTextUpdated(addr, raw);
                        }
                    });
                    return result;
                });
            module.hook(Reflect.method(handlerClass, "saveLastAncLevel", String.class, String.class))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    WatchModule.safely("observe Xiaomi cached ANC level", () -> {
                        if (chain.getArg(0) instanceof String raw && chain.getArg(1) instanceof String addr) {
                            source.onAncTextUpdated(addr, raw);
                        }
                    });
                    return result;
                });
        });

        // If BluetoothHeadsetService was already created before the hook ran, attach immediately.
        WatchModule.safely("attach existing BluetoothHeadsetService", () -> {
            Field staticField = Reflect.field(serviceClass, "mBluetoothHeadsetService");
            Object existing = staticField.get(null);
            if (existing instanceof Context context) {
                source.attach(context);
            }
        });
    }

    private void attach(Context context) {
        if (!Config.trustedForSync(Config.info(context, Config.XIAOMI_BLUETOOTH), Config.XIAOMI_BLUETOOTH)) {
            Log.w(TAG, "Xiaomi earbuds source rejected untrusted package");
            return;
        }
        if (serviceContext == context) return;
        detach();
        serviceContext = context;
        discoverHeadsetBinder(context);
        registerReceivers(context);
        registerCommandObserver(context);
        prefListener = (p, key) -> {
            if (Config.XIAOMI_BUDS.equals(key) || Config.SyncCategory.SYSTEM_APPS.key.equals(key)) {
                schedulePublish(true, 100L);
            }
        };
        try { prefs.registerOnSharedPreferenceChangeListener(prefListener); } catch (RuntimeException ignored) { }
        ensureGlobalCallbackRegistered();
        schedulePublish(true, 400L);
    }

    private void detach() {
        Context context = serviceContext;
        serviceContext = null;
        globalCallbackRegistered = false;
        registeredDevices.clear();
        if (context != null) {
            if (receiver != null) {
                try { context.unregisterReceiver(receiver); } catch (RuntimeException ignored) { }
                receiver = null;
            }
            if (commandObserver != null) {
                try { context.getContentResolver().unregisterContentObserver(commandObserver); } catch (RuntimeException ignored) { }
                commandObserver = null;
            }
        }
        if (prefListener != null) {
            try { prefs.unregisterOnSharedPreferenceChangeListener(prefListener); } catch (RuntimeException ignored) { }
            prefListener = null;
        }
    }

    private void onBinderCaptured(Object binder) {
        if (headsetBinder == binder) return;
        headsetBinder = binder;
        globalCallbackRegistered = false;
        registeredDevices.clear();
        ensureGlobalCallbackRegistered();
        schedulePublish(false, 250L);
    }

    private void discoverHeadsetBinder(Context service) {
        if (headsetBinder != null) return;
        for (Field field : service.getClass().getDeclaredFields()) {
            if (!IBinder.class.isAssignableFrom(field.getType())) continue;
            try {
                field.setAccessible(true);
                Object value = field.get(service);
                if (value != null && hasMethod(value.getClass(), "changeAncMode", int.class, BluetoothDevice.class)) {
                    headsetBinder = value;
                    return;
                }
            } catch (IllegalAccessException ignored) { }
        }
        try {
            Method onBind = service.getClass().getMethod("onBind", Intent.class);
            Object value = onBind.invoke(service, new Intent());
            if (value != null && hasMethod(value.getClass(), "changeAncMode", int.class, BluetoothDevice.class)) {
                headsetBinder = value;
            }
        } catch (ReflectiveOperationException ignored) { }
    }

    private void ensureGlobalCallbackRegistered() {
        Object binder = headsetBinder;
        if (binder == null || globalCallbackRegistered) return;
        try {
            Object proxy = getOrCreateCallbackProxy();
            if (proxy == null) return;
            Class<?> cbInterface = Reflect.type(loader, CALLBACK_INTERFACE);
            Method register = binder.getClass().getMethod("register", cbInterface);
            register.invoke(binder, proxy);
            globalCallbackRegistered = true;
        } catch (Exception e) {
            Log.w(TAG, "Unable to register Xiaomi headset callback", e);
        }
    }

    private void ensureDeviceCallbackRegistered(BluetoothDevice device) {
        Object binder = headsetBinder;
        if (binder == null || device == null) return;
        String addr = BudsProtocol.normalizeAddress(device.getAddress());
        if (addr.isEmpty() || !registeredDevices.add(addr)) return;
        try {
            Object proxy = getOrCreateCallbackProxy();
            if (proxy == null) return;
            Class<?> cbInterface = Reflect.type(loader, CALLBACK_INTERFACE);
            Method registerDevice = binder.getClass().getMethod("registerCallbackDevice", cbInterface, BluetoothDevice.class);
            registerDevice.invoke(binder, proxy, device);
        } catch (Exception ignored) {
            registeredDevices.remove(addr);
        }
        requestDeviceConfigIfDue(binder, device, addr);
    }

    private void requestDeviceConfigIfDue(Object binder, BluetoothDevice device, String addr) {
        long now = SystemClock.elapsedRealtime();
        Long last = lastConfigRequestAt.get(addr);
        if (last != null && now - last < CONFIG_REQUEST_COOLDOWN_MS) return;
        lastConfigRequestAt.put(addr, now);
        try {
            Method getConfig = binder.getClass().getMethod("getDeviceConfig", BluetoothDevice.class);
            getConfig.invoke(binder, device);
        } catch (Exception ignored) { }
    }

    private Object getOrCreateCallbackProxy() {
        if (callbackProxy != null) return callbackProxy;
        try {
            Class<?> cbInterface = Reflect.type(loader, CALLBACK_INTERFACE);
            Binder token = new Binder();
            callbackProxy = Proxy.newProxyInstance(loader, new Class<?>[]{cbInterface}, (proxy, method, args) -> {
                String name = method.getName();
                if ("asBinder".equals(name)) return token;
                if ("equals".equals(name)) return proxy == args[0];
                if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                if ("toString".equals(name)) return "WatchSyncMiuiHeadsetCallback";
                if ("refreshStatus".equals(name) && args != null && args.length >= 2) {
                    String key = args[0] instanceof String s ? s : "";
                    String data = args[1] instanceof String s ? s : "";
                    onRefreshStatus(key, data);
                }
                return null;
            });
            return callbackProxy;
        } catch (Exception e) {
            Log.w(TAG, "Unable to create IMiuiHeadsetCallback proxy", e);
            return null;
        }
    }

    private void registerReceivers(Context context) {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_UPDATE_BATTERY);
        filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTION_LE_AUDIO_STATE);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(ACTION_ALIAS_CHANGED);
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ctx, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (ACTION_UPDATE_BATTERY.equals(action)) {
                    BluetoothDevice device = getDeviceExtra(intent);
                    String batteryInfo = intent.getStringExtra("BatteryInfo");
                    if (device != null && batteryInfo != null) {
                        onBatteryTextUpdated(device.getAddress(), batteryInfo);
                    }
                    return;
                }
                if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    BluetoothDevice device = getDeviceExtra(intent);
                    if (device != null) {
                        String addr = BudsProtocol.normalizeAddress(device.getAddress());
                        if (!addr.isEmpty()) {
                            registeredDevices.remove(addr);
                            lastConfigRequestAt.remove(addr);
                        }
                    }
                }
                schedulePublish(false, 250L);
            }
        };
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
    }

    private void registerCommandObserver(Context context) {
        commandObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override public void onChange(boolean selfChange) {
                worker.execute(XiaomiBudsSource.this::drainCommands);
            }
        };
        try {
            context.getContentResolver().registerContentObserver(SyncProvider.BUDS_COMMAND_EVENT, false, commandObserver);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to observe Buds commands", e);
        }
    }

    private void onRefreshStatus(String rawKey, String data) {
        if (rawKey == null || data == null) return;
        if (rawKey.startsWith("FIRST_INFOS")) {
            String addr = BudsProtocol.normalizeAddress(rawKey.substring("FIRST_INFOS".length()));
            if (addr.isEmpty()) return;
            String[] parts = data.split("\\|", -1);
            if (parts.length >= 3) {
                int anc = BudsProtocol.parseAncMode(parts[0]);
                if (anc == BudsProtocol.ANC_UNKNOWN) anc = BudsProtocol.parseAncLevelMap(parts[1]);
                if (anc != BudsProtocol.ANC_UNKNOWN) updateAnc(addr, anc);
                BudsProtocol.BatteryReading battery = BudsProtocol.parseBatteryTriple(parts[2]);
                if (battery != null) updateBattery(addr, battery);
                schedulePublish(false, 80L);
            }
            return;
        }
        String addr = BudsProtocol.normalizeAddress(rawKey);
        if (addr.isEmpty()) return;
        String[] fields = data.split(",", -1);
        if (fields.length < 16) return;
        boolean changed = false;
        BudsProtocol.BatteryReading battery = BudsProtocol.parseBatteryTriple(data);
        if (battery != null) {
            updateBattery(addr, battery);
            changed = true;
        }
        int anc = BudsProtocol.parseAncMode(fields[7]);
        if (anc != BudsProtocol.ANC_UNKNOWN) {
            updateAnc(addr, anc);
            changed = true;
        }
        if (changed) schedulePublish(false, 80L);
    }

    private void onBatteryTextUpdated(String rawAddr, String rawBattery) {
        String addr = BudsProtocol.normalizeAddress(rawAddr);
        if (addr.isEmpty()) return;
        BudsProtocol.BatteryReading battery = BudsProtocol.parseBatteryTriple(rawBattery);
        if (battery == null) return;
        updateBattery(addr, battery);
        schedulePublish(false, 80L);
    }

    private void onAncTextUpdated(String rawAddr, String rawAnc) {
        String addr = BudsProtocol.normalizeAddress(rawAddr);
        if (addr.isEmpty()) return;
        int anc = BudsProtocol.parseAncMode(rawAnc);
        if (anc == BudsProtocol.ANC_UNKNOWN) return;
        updateAnc(addr, anc);
        schedulePublish(false, 80L);
    }

    private void onWearMaskUpdated(String rawAddr, int mask) {
        String addr = BudsProtocol.normalizeAddress(rawAddr);
        if (addr.isEmpty()) return;
        MutableState state = liveStates.computeIfAbsent(addr, k -> new MutableState());
        state.wearMask = mask;
        state.updatedAt = System.currentTimeMillis();
        schedulePublish(false, 80L);
    }

    private void updateBattery(String addr, BudsProtocol.BatteryReading battery) {
        MutableState state = liveStates.computeIfAbsent(addr, k -> new MutableState());
        state.batteryLeft = battery.left();
        state.batteryRight = battery.right();
        state.batteryCase = battery.caseLevel();
        state.chargingLeft = battery.chargingLeft();
        state.chargingRight = battery.chargingRight();
        state.chargingCase = battery.chargingCase();
        state.updatedAt = System.currentTimeMillis();
    }

    private void updateAnc(String addr, int ancMode) {
        MutableState state = liveStates.computeIfAbsent(addr, k -> new MutableState());
        state.ancMode = ancMode;
        state.updatedAt = System.currentTimeMillis();
    }

    private boolean isEnabled() {
        try {
            return Config.enabled(prefs, Config.XIAOMI_BUDS, false);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private void schedulePublish(boolean force, long delayMs) {
        ScheduledFuture<?> current = pendingPublish;
        if (current != null && !force) {
            current.cancel(false);
        }
        pendingPublish = worker.schedule(() -> publishSnapshot(force), delayMs, TimeUnit.MILLISECONDS);
    }

    private void publishSnapshot(boolean force) {
        Context context = serviceContext;
        if (context == null || !isEnabled()) return;
        if (headsetBinder == null) discoverHeadsetBinder(context);
        ensureGlobalCallbackRegistered();

        List<BudsProtocol.DeviceState> devices = collectDevices(context);
        String json = BudsProtocol.serializeDevices(devices);
        if (!force && json.equals(lastPublishedJson)) return;
        lastPublishedJson = json;
        try {
            Bundle extras = new Bundle();
            extras.putString("value", json);
            extras.putString("status", BudsProtocol.formatStatusSummary(devices));
            SyncProvider.call(context, "buds_state", null, extras);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to publish Xiaomi earbuds state", e);
        }
    }

    @SuppressLint("MissingPermission")
    private List<BudsProtocol.DeviceState> collectDevices(Context context) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return List.of();
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (SecurityException e) {
            return List.of();
        }
        if (bonded == null || bonded.isEmpty()) return List.of();

        SharedPreferences cache = context.getSharedPreferences(PREFS_DEVICE_CACHE, Context.MODE_PRIVATE);
        SharedPreferences altCache = context.getSharedPreferences(PREFS_DEVICE_ID_ALT, Context.MODE_PRIVATE);
        List<BudsProtocol.DeviceState> result = new ArrayList<>();
        long now = System.currentTimeMillis();

        for (BluetoothDevice device : bonded) {
            if (device == null) continue;
            String addr = BudsProtocol.normalizeAddress(device.getAddress());
            if (addr.isEmpty()) continue;
            if (!isXiaomiHeadset(addr, cache, altCache)) continue;

            boolean connected = isDeviceConnected(device);
            if (connected) {
                ensureDeviceCallbackRegistered(device);
            }
            MutableState live = liveStates.get(addr);

            int batteryL = live != null ? live.batteryLeft : -1;
            int batteryR = live != null ? live.batteryRight : -1;
            int batteryC = live != null ? live.batteryCase : -1;
            boolean chargingL = live != null && live.chargingLeft;
            boolean chargingR = live != null && live.chargingRight;
            boolean chargingC = live != null && live.chargingCase;
            if (batteryL < 0 && batteryR < 0 && batteryC < 0) {
                String cachedBattery = cache.getString("BATTERY_LEVEL_CACHED_CONFIG" + addr, "");
                BudsProtocol.BatteryReading reading = BudsProtocol.parseBatteryTriple(cachedBattery);
                if (reading != null) {
                    batteryL = reading.left();
                    batteryR = reading.right();
                    batteryC = reading.caseLevel();
                    chargingL = reading.chargingLeft();
                    chargingR = reading.chargingRight();
                    chargingC = reading.chargingCase();
                }
            }

            int ancMode = live != null ? live.ancMode : BudsProtocol.ANC_UNKNOWN;
            if (ancMode == BudsProtocol.ANC_UNKNOWN) {
                ancMode = BudsProtocol.parseAncMode(cache.getString("ANC_CACHED_CONFIG" + addr, ""));
                if (ancMode == BudsProtocol.ANC_UNKNOWN) {
                    ancMode = BudsProtocol.parseAncLevelMap(cache.getString("ANC_LEVEL_CACHED_CONFIG" + addr, ""));
                }
            }

            int wearMask = live != null ? live.wearMask : -1;
            if (wearMask < 0) {
                wearMask = readWearMask(context, cache, addr);
            }

            boolean blockTouch = live != null && live.blockTouch;
            long updatedAt = live != null && live.updatedAt > 0L ? live.updatedAt : now;
            String btName = safeDeviceName(device);
            String btAlias = safeDeviceAlias(device, btName);

            result.add(new BudsProtocol.DeviceState(
                addr, btName, btAlias, connected,
                batteryL, batteryR, batteryC,
                chargingL, chargingR, chargingC,
                ancMode, wearMask, blockTouch, updatedAt
            ));
        }
        result.sort(Comparator.comparing(BudsProtocol.DeviceState::connected).reversed()
            .thenComparing(BudsProtocol.DeviceState::updatedAt, Comparator.reverseOrder())
            .thenComparing(BudsProtocol.DeviceState::address));
        return result;
    }

    private boolean isXiaomiHeadset(String addr, SharedPreferences cache, SharedPreferences altCache) {
        if (liveStates.containsKey(addr)) return true;
        String savedId = cache.getString("saved" + addr, "");
        if (savedId != null && !savedId.isEmpty()) return true;
        String altSavedId = altCache.getString("saved" + addr, "");
        if (altSavedId != null && !altSavedId.isEmpty()) return true;
        Object binder = headsetBinder;
        if (binder != null) {
            try {
                Method isMiTws = binder.getClass().getMethod("isMiTWS", String.class);
                Object res = isMiTws.invoke(binder, addr);
                if (Boolean.TRUE.equals(res)) return true;
            } catch (Exception ignored) { }
        }
        return false;
    }

    private int readWearMask(Context context, SharedPreferences cache, String addr) {
        try {
            if (addr.length() > 9) {
                int sysVal = Settings.System.getInt(context.getContentResolver(),
                    "miui_headset_wear_state_" + addr.substring(9), -1);
                if (sysVal >= 0) return sysVal & 0xFF;
            }
        } catch (RuntimeException ignored) { }
        String cached = cache.getString("FIND_MY_EARBUD_STATE" + addr, "");
        if (cached != null && !cached.isEmpty()) {
            try {
                return Integer.parseInt(cached.trim()) & 0xFF;
            } catch (NumberFormatException ignored) { }
        }
        return -1;
    }

    private void drainCommands() {
        Context context = serviceContext;
        if (context == null || !isEnabled()) return;
        for (int i = 0; i < 16; i++) {
            Bundle command;
            try {
                command = SyncProvider.call(context, "buds_take_command", null, null);
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to read Buds command", e);
                return;
            }
            if (command == null || command.isEmpty()) return;
            String kind = command.getString("kind", "");
            if ("refresh".equals(kind)) {
                publishSnapshot(true);
                continue;
            }
            if ("set_device".equals(kind)) {
                executeSetDevice(context, command);
            }
        }
    }

    private void executeSetDevice(Context context, Bundle command) {
        String addr = BudsProtocol.normalizeAddress(command.getString("address", ""));
        if (addr.isEmpty()) return;
        if (headsetBinder == null) discoverHeadsetBinder(context);
        Object binder = headsetBinder;
        BluetoothDevice device = findBluetoothDevice(addr);

        int ancMode = command.getInt("anc_mode", BudsProtocol.ANC_UNKNOWN);
        if (ancMode >= BudsProtocol.ANC_OFF && ancMode <= BudsProtocol.ANC_AMBIENT) {
            if (binder != null && device != null) {
                try {
                    Method changeAnc = binder.getClass().getMethod("changeAncMode", int.class, BluetoothDevice.class);
                    changeAnc.invoke(binder, ancMode, device);
                    Log.i(TAG, "Xiaomi earbuds ANC mode set to " + ancMode + " for " + addr);
                    updateAnc(addr, ancMode);
                } catch (Exception e) {
                    Log.w(TAG, "Failed to change Xiaomi earbuds ANC mode", e);
                }
            }
        }
        if (command.containsKey("block_touch")) {
            MutableState state = liveStates.computeIfAbsent(addr, k -> new MutableState());
            state.blockTouch = command.getBoolean("block_touch");
            state.updatedAt = System.currentTimeMillis();
        }
        schedulePublish(true, 100L);
    }

    @SuppressLint("MissingPermission")
    private BluetoothDevice findBluetoothDevice(String addr) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return null;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice device : bonded) {
                    if (device != null && addr.equalsIgnoreCase(device.getAddress())) return device;
                }
            }
            return adapter.getRemoteDevice(addr);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isDeviceConnected(BluetoothDevice device) {
        try {
            Method m = BluetoothDevice.class.getMethod("isConnected");
            return Boolean.TRUE.equals(m.invoke(device));
        } catch (Exception ignored) {
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    private static String safeDeviceName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return name == null ? "" : name.trim();
        } catch (SecurityException ignored) {
            return "";
        }
    }

    @SuppressLint("MissingPermission")
    private static String safeDeviceAlias(BluetoothDevice device, String fallback) {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                String alias = device.getAlias();
                if (alias != null && !alias.isBlank()) return alias.trim();
            } catch (SecurityException ignored) { }
        }
        return fallback;
    }

    @SuppressWarnings("deprecation")
    private static BluetoothDevice getDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        }
        return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    }

    private static boolean hasMethod(Class<?> type, String name, Class<?>... params) {
        try {
            type.getMethod(name, params);
            return true;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }
}
