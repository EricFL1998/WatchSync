package io.github.watchsync;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.lang.reflect.Method;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Shows the Galaxy Watch in HyperOS Fusion Device Center using Xiaomi Health's watch contract. */
final class WatchDeviceCenterBridge {
    private static final String TAG = "WatchSync";
    static final String HEALTH_URI = "content://com.milink.service.device/category/health";
    static final String HEALTH_CATEGORY = "health";
    static final String DEVICE_TYPE_WATCH = "watch";
    static final int WATCH_ICON_RADIUS = 20;
    static final int WATCH_ICON_WIDTH = 40;
    static final int WATCH_ICON_HEIGHT = 40;
    private static final String WATCH_ICON_NAME = "ic_watch_outline";
    private static final String DEVICE_MODEL = "Galaxy Watch";
    private static final long PUBLISH_INTERVAL_MS = 5_000L;
    private static final long FIND_RESULT_TIMEOUT_MS = 4_500L;

    private static final Object PUBLISH_LOCK = new Object();
    private static final CopyOnWriteArrayList<Object> FIND_LISTENERS = new CopyOnWriteArrayList<>();
    private static final java.util.concurrent.ExecutorService FIND_EXECUTOR =
        Executors.newSingleThreadExecutor(r -> new Thread(r, "WatchDeviceCenterFind"));
    private static final AtomicBoolean INSTALLED = new AtomicBoolean();
    private static boolean initialized;
    private static String lastSignature = "";

    private WatchDeviceCenterBridge() { }

    static String encodedWatchId() {
        try {
            return URLEncoder.encode(XiaomiHealthDeviceList.WATCH_DID, StandardCharsets.UTF_8.name());
        } catch (java.io.UnsupportedEncodingException impossible) {
            return XiaomiHealthDeviceList.WATCH_DID.replace(":", "%3A");
        }
    }

    static boolean matchesWatchDid(String did) {
        if (did == null || did.isEmpty()) return false;
        if (XiaomiHealthDeviceList.WATCH_DID.equals(did)) return true;
        try {
            return XiaomiHealthDeviceList.WATCH_DID.equals(URLDecoder.decode(did, StandardCharsets.UTF_8.name()));
        } catch (Exception invalid) {
            return false;
        }
    }

    static String privateDataJson() {
        return "{\"isSupportStopFind\":true,\"radius\":" + WATCH_ICON_RADIUS
            + ",\"width\":" + WATCH_ICON_WIDTH + ",\"height\":" + WATCH_ICON_HEIGHT
            + ",\"model\":\"" + DEVICE_MODEL + "\"}";
    }

    static boolean shouldPublish(boolean enabled, XiaomiHealthDeviceList.WatchDeviceState state) {
        return enabled && state != null && state.connected();
    }

    private static XiaomiHealthDeviceList.WatchDeviceState queryState(Context app) {
        Bundle battery = null;
        Bundle link = null;
        try {
            battery = SyncProvider.call(app, "get_watch_battery", null, null);
        } catch (RuntimeException ignored) { }
        try {
            link = SyncProvider.call(app, "health_connection", null, null);
        } catch (RuntimeException ignored) { }
        boolean batteryConnected = battery != null && battery.getBoolean("connected", false);
        int batteryLevel = battery == null ? -1 : battery.getInt("level", -1);
        String rawName = battery == null ? null : battery.getString("name");
        long updatedAt = battery == null ? 0L : battery.getLong("updated_at", 0L);
        boolean linkConnected = link != null && link.getBoolean("connected", false);
        boolean linkKnown = link != null && link.getString("label") != null && !link.getString("label").isEmpty();
        boolean zh = Locale.getDefault().getLanguage().startsWith("zh");
        return XiaomiHealthDeviceList.resolveDeviceState(
            batteryConnected, batteryLevel, rawName, updatedAt,
            linkConnected, linkKnown, System.currentTimeMillis(),
            zh ? "已连接" : "Connected", zh ? "未连接" : "Disconnected");
    }

    private static boolean enabled(SharedPreferences prefs) {
        return prefs != null && prefs.getBoolean(Config.XIAOMI_DEVICE_CENTER, false);
    }

    private static String idOf(Object device) {
        if (device == null) return null;
        try {
            Object id = Reflect.invoke(device, "getId", new Class<?>[0]);
            return id instanceof String s ? s : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static List<Object> withoutOurs(ClassLoader loader, List<?> incoming) {
        String encodedId = encodedWatchId();
        ArrayList<Object> result = new ArrayList<>();
        if (incoming == null) return result;
        for (Object item : incoming) {
            if (item == null) continue;
            if (encodedId.equals(idOf(item))) continue;
            result.add(item);
        }
        return result;
    }

    private static Object buildIcon(Context app, ClassLoader loader) {
        try {
            var resources = app.getPackageManager().getResourcesForApplication(BuildConfig.APPLICATION_ID);
            int resId = resources.getIdentifier(WATCH_ICON_NAME, "drawable", BuildConfig.APPLICATION_ID);
            if (resId != 0) {
                Class<?> iconClass = Reflect.type(loader, "com.miui.circulate.device.api.Icon");
                Method fromPublicDrawable = iconClass.getMethod("fromPublicDrawable", String.class, int.class);
                return fromPublicDrawable.invoke(null, BuildConfig.APPLICATION_ID, resId);
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> iconClass = Reflect.type(loader, "com.miui.circulate.device.api.Icon");
            Method fromUri = iconClass.getMethod("fromUri", String.class);
            return fromUri.invoke(null, "");
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object buildDeviceInfo(Context app, ClassLoader loader,
                                          XiaomiHealthDeviceList.WatchDeviceState state) throws ReflectiveOperationException {
        Class<?> builderClass = Reflect.type(loader, "com.miui.circulate.device.api.DeviceInfo$Builder");
        Object builder = builderClass.getDeclaredConstructor().newInstance();
        Reflect.invoke(builder, "setId", new Class<?>[]{String.class}, encodedWatchId());
        Reflect.invoke(builder, "setCategory", new Class<?>[]{String.class}, HEALTH_CATEGORY);
        Reflect.invoke(builder, "setDeviceType", new Class<?>[]{String.class}, DEVICE_TYPE_WATCH);
        Reflect.invoke(builder, "setTitle", new Class<?>[]{String.class}, state.name());
        Reflect.invoke(builder, "setSubtitle", new Class<?>[]{String.class}, "");
        Reflect.invoke(builder, "setMac", new Class<?>[]{String.class}, "");
        Reflect.invoke(builder, "setState", new Class<?>[]{int.class}, state.connected() ? 1 : 0);
        Reflect.invoke(builder, "setPrivateData", new Class<?>[]{String.class}, privateDataJson());
        if (state.battery() >= 0 && state.battery() <= 100) {
            Class<?> batteryClass = Reflect.type(loader, "com.miui.circulate.device.api.BatteryInfo");
            Object battery = batteryClass.getConstructor(Double[].class)
                .newInstance((Object) new Double[]{state.battery() / 100.0});
            Reflect.invoke(builder, "setBattery", new Class<?>[]{batteryClass}, battery);
        }
        Object icon = buildIcon(app, loader);
        if (icon != null) {
            Class<?> iconClass = Reflect.type(loader, "com.miui.circulate.device.api.Icon");
            Reflect.invoke(builder, "setIcon", new Class<?>[]{iconClass}, icon);
        }
        return Reflect.invoke(builder, "build", new Class<?>[0]);
    }

    private static List<Object> mergeForInsert(Context app, ClassLoader loader, SharedPreferences prefs, List<?> incoming) throws ReflectiveOperationException {
        List<Object> cleaned = withoutOurs(loader, incoming);
        if (!enabled(prefs)) return cleaned;
        XiaomiHealthDeviceList.WatchDeviceState state = queryState(app);
        if (!shouldPublish(true, state)) return cleaned;
        cleaned.add(buildDeviceInfo(app, loader, state));
        return cleaned;
    }

    private static void installGlobalHook(WatchModule module, Context app, ClassLoader loader, SharedPreferences prefs) {
        WatchModule.safely("Fusion Device Center provider hook", () -> {
            Class<?> global = Reflect.type(loader, "com.miui.circulate.device.api.GlobalDeviceControl");
            Method insert = Reflect.method(global, "atomicInsertDeviceByCategory",
                ContentResolver.class, String.class, List.class);
            module.hook(insert).intercept(chain -> {
                Object category = chain.getArg(1);
                Object devices = chain.getArg(2);
                if (!HEALTH_CATEGORY.equals(category) || !(devices instanceof List<?> list)) {
                    return chain.proceed();
                }
                try {
                    List<Object> merged = mergeForInsert(app, loader, prefs, list);
                    return chain.proceed(new Object[]{chain.getArg(0), category, merged});
                } catch (Throwable failure) {
                    Log.d(TAG, "Unable to merge Galaxy Watch into device center", failure);
                    return chain.proceed();
                }
            });
        });
    }

    private static List<Object> queryHealthDevices(Context app, ClassLoader loader) {
        try {
            Uri uri = Uri.parse(HEALTH_URI);
            try (Cursor probe = app.getContentResolver().query(uri, null, null, null, null)) {
                // An empty category returns a null cursor; only a thrown exception means access failed.
                if (probe != null) probe.getCount();
            }
            Class<?> global = Reflect.type(loader, "com.miui.circulate.device.api.GlobalDeviceControl");
            Method getList = global.getMethod("getDeviceListByUri", ContentResolver.class, Uri.class);
            Object result = getList.invoke(null, app.getContentResolver(), uri);
            if (!(result instanceof List<?> list)) return new ArrayList<>();
            ArrayList<Object> copied = new ArrayList<>();
            for (Object item : list) if (item != null) copied.add(item);
            return copied;
        } catch (Throwable failure) {
            Log.d(TAG, "Unable to read Fusion Device Center health list", failure);
            return null;
        }
    }

    private static boolean insertHealthDevices(Context app, ClassLoader loader, List<Object> devices) {
        try {
            Class<?> global = Reflect.type(loader, "com.miui.circulate.device.api.GlobalDeviceControl");
            Method insert = global.getMethod("atomicInsertDeviceByCategory",
                ContentResolver.class, String.class, List.class);
            Object count = insert.invoke(null, app.getContentResolver(), HEALTH_CATEGORY, devices);
            return count instanceof Integer i && i >= 0;
        } catch (Throwable failure) {
            Log.d(TAG, "Unable to write Fusion Device Center health list", failure);
            return false;
        }
    }

    private static void publish(Context app, ClassLoader loader, SharedPreferences prefs) {
        synchronized (PUBLISH_LOCK) {
            boolean isEnabled = enabled(prefs);
            XiaomiHealthDeviceList.WatchDeviceState state = isEnabled ? queryState(app) : null;
            boolean visible = shouldPublish(isEnabled, state);
            String signature = (isEnabled ? "1" : "0") + "|" + (visible ? "1" : "0") + "|"
                + (state == null ? "" : state.name()) + "|" + (state == null ? -1 : state.battery()) + "|"
                + (visible && state.connected());
            if (initialized && signature.equals(lastSignature)) return;
            List<Object> existing = queryHealthDevices(app, loader);
            if (existing == null) return;
            String encodedId = encodedWatchId();
            boolean hadOurs = false;
            for (Object item : existing) {
                if (encodedId.equals(idOf(item))) {
                    hadOurs = true;
                    break;
                }
            }
            if (!visible && !hadOurs) {
                initialized = true;
                lastSignature = signature;
                return;
            }
            List<Object> merged = withoutOurs(loader, existing);
            if (visible) {
                try {
                    merged.add(buildDeviceInfo(app, loader, state));
                } catch (Throwable failure) {
                    Log.d(TAG, "Unable to build Fusion Device Center watch entry", failure);
                    return;
                }
            }
            if (insertHealthDevices(app, loader, merged)) {
                initialized = true;
                lastSignature = signature;
            }
        }
    }

    private static void startPublisher(Context app, ClassLoader loader, SharedPreferences prefs) {
        ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "WatchDeviceCenter");
            thread.setDaemon(true);
            return thread;
        });
        worker.execute(() -> WatchModule.safely("publish watch device center", () -> publish(app, loader, prefs)));
        worker.scheduleWithFixedDelay(
            () -> WatchModule.safely("publish watch device center", () -> publish(app, loader, prefs)),
            PUBLISH_INTERVAL_MS, PUBLISH_INTERVAL_MS, TimeUnit.MILLISECONDS);
        try {
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) {
                    worker.execute(() -> WatchModule.safely("refresh watch device center", () -> publish(app, loader, prefs)));
                }
            };
            app.getContentResolver().registerContentObserver(SyncProvider.WATCH_STATE_EVENT, false, observer);
        } catch (RuntimeException failure) {
            Log.d(TAG, "Unable to observe watch state for device center", failure);
        }
    }

    private static void invokeFindCallback(Object callback, int result) {
        if (callback == null) return;
        try {
            Reflect.invoke(callback, "onResult", new Class<?>[]{int.class}, result);
        } catch (Throwable failure) {
            Log.d(TAG, "Unable to report find result", failure);
        }
    }

    private static void notifyFindListeners(ClassLoader loader, int status) {
        String encodedId = encodedWatchId();
        for (Object listener : FIND_LISTENERS) {
            try {
                Reflect.invoke(listener, "P1", new Class<?>[]{String.class, int.class}, encodedId, status);
            } catch (Throwable failure) {
                FIND_LISTENERS.remove(listener);
            }
        }
    }

    private static void handleFind(Context app, ClassLoader loader, SharedPreferences prefs,
                                   Object callback, boolean start) {
        if (!enabled(prefs)) {
            invokeFindCallback(callback, 0);
            return;
        }
        FIND_EXECUTOR.execute(() -> {
            int result = 0;
            try {
                XiaomiHealthDeviceList.WatchDeviceState state = queryState(app);
                if (shouldPublish(true, state)) {
                    Bundle command = new Bundle();
                    command.putBoolean("start", start);
                    Bundle accepted = SyncProvider.call(app, "watch_find_command", null, command);
                    String id = accepted == null ? null : accepted.getString("id");
                    if (id != null) {
                        long deadline = SystemClock.elapsedRealtime() + FIND_RESULT_TIMEOUT_MS;
                        while (SystemClock.elapsedRealtime() < deadline) {
                            Bundle response = SyncProvider.call(app, "watch_find_poll", id, null);
                            if (response != null && response.containsKey("ok")) {
                                result = response.getBoolean("ok") ? 1 : 0;
                                break;
                            }
                            try {
                                Thread.sleep(100L);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable failure) {
                Log.d(TAG, "Unable to send watch find command", failure);
            }
            if (result == 1) notifyFindListeners(loader, start ? 0 : 1);
            invokeFindCallback(callback, result);
        });
    }

    private static void installXmsServiceHooks(WatchModule module, Context app, ClassLoader loader,
                                               SharedPreferences prefs) {
        WatchModule.safely("Fusion Device Center Xiaomi Health service hooks", () -> {
            Class<?> impl = Reflect.type(loader, "com.xiaomi.fitness.devicesettings.xms.DeviceSettingsXmsApiImpl");
            module.hook(Reflect.method(impl, "checkDeviceConnectStatus", String.class)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    if (!enabled(prefs)) return 0;
                    return shouldPublish(true, queryState(app)) ? 1 : 0;
                }
                return chain.proceed();
            });
            module.hook(Reflect.method(impl, "getDeviceBattery", String.class)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    if (!enabled(prefs)) return "0";
                    XiaomiHealthDeviceList.WatchDeviceState state = queryState(app);
                    if (shouldPublish(true, state) && state.battery() >= 0 && state.battery() <= 100) {
                        return String.valueOf(state.battery());
                    }
                    return "0";
                }
                return chain.proceed();
            });
            Class<?> callbackClass = Reflect.type(loader, "com.xiaomi.fitness.devicesettings.xms.b");
            module.hook(Reflect.method(impl, "startFindDevice", String.class, callbackClass)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    handleFind(app, loader, prefs, chain.getArg(1), true);
                    return null;
                }
                return chain.proceed();
            });
            module.hook(Reflect.method(impl, "stopFindDevice", String.class, callbackClass)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    handleFind(app, loader, prefs, chain.getArg(1), false);
                    return null;
                }
                return chain.proceed();
            });
            Class<?> listenerClass = Reflect.type(loader, "com.xiaomi.fitness.devicesettings.xms.c");
            module.hook(Reflect.method(impl, "subscribeFindDevice", String.class, listenerClass)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    Object listener = chain.getArg(1);
                    if (listener != null) FIND_LISTENERS.add(listener);
                    return null;
                }
                return chain.proceed();
            });
            module.hook(Reflect.method(impl, "unsubscribeFindDevice", String.class)).intercept(chain -> {
                if (matchesWatchDid(chain.getArg(0) instanceof String did ? did : null)) {
                    FIND_LISTENERS.clear();
                    return null;
                }
                return chain.proceed();
            });
        });
    }

    static void install(WatchModule module, Context app, ClassLoader loader, SharedPreferences prefs, boolean deviceProcess) {
        if (!INSTALLED.compareAndSet(false, true)) return;
        installGlobalHook(module, app, loader, prefs);
        if (!deviceProcess) return;
        installXmsServiceHooks(module, app, loader, prefs);
        startPublisher(app, loader, prefs);
    }
}
