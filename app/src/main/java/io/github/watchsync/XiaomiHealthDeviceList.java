package io.github.watchsync;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/** Injects the linked Galaxy Watch into Mi Fitness device lists with safe tap handling. */
final class XiaomiHealthDeviceList {
    private static final String TAG = "WatchSync";
    static final String WATCH_DID = "watchsync:galaxy_watch";
    static final String WATCH_MODEL = "samsung.galaxy.watch";
    private static volatile boolean pretendCurrent;
    private static final String ADD_NEW_DID = "did-1";
    private static final int CONNECT_STATUS_CONNECTED = 3;
    private static final int ECO_CONNECT_STATUS_CONNECTED = 2;
    private static final int CONNECT_STATUS_DISCONNECTED = 0;
    private static final int THIRD_PARTY_DEVICE_TYPE = 5;

    record WatchDeviceState(boolean visible, boolean connected, String name, int battery, String statusText) { }

    private XiaomiHealthDeviceList() { }

    static WatchDeviceState resolveDeviceState(
            boolean batteryConnected, int batteryLevel, String rawName, long batteryUpdatedAt,
            boolean linkConnected, boolean linkKnown, long now,
            String connectedLabel, String disconnectedLabel) {
        boolean freshBattery = WatchBatteryBridge.isFreshBattery(batteryConnected, batteryLevel, batteryUpdatedAt, now);
        boolean connected = freshBattery || linkConnected;
        boolean hasStoredWatch = rawName != null && !rawName.isBlank() && batteryUpdatedAt > 0L;
        boolean visible = connected || hasStoredWatch || linkKnown;
        String name = WatchBatteryBridge.displayName(rawName);
        int level = freshBattery ? batteryLevel : -1;
        String statusText;
        if (connected && level >= 0) {
            statusText = connectedLabel + " · " + level + "%";
        } else if (connected) {
            statusText = connectedLabel;
        } else {
            statusText = disconnectedLabel;
        }
        return new WatchDeviceState(visible, connected, name, level, statusText);
    }

    static int insertPositionBeforeAddCard(List<String> dids) {
        if (dids == null || dids.isEmpty()) return 0;
        for (int i = 0; i < dids.size(); i++) {
            if (ADD_NEW_DID.equals(dids.get(i))) return i;
        }
        return dids.size();
    }

    static void install(WatchModule module, Context app, ClassLoader loader) {
        WatchModule.safely("Xiaomi Health manager device list", () -> installManagerList(module, app, loader));
        WatchModule.safely("Xiaomi Health other devices tab", () -> installOtherDeviceTab(module, app, loader));
        WatchModule.safely("Xiaomi Health wearable device page", () -> installWearablePage(module, app, loader));
    }

    private static WatchDeviceState queryState(Context app) {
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
        String connectedLabel = zh ? "已连接" : "Connected";
        String disconnectedLabel = zh ? "未连接" : "Disconnected";
        return resolveDeviceState(
            batteryConnected, batteryLevel, rawName, updatedAt,
            linkConnected, linkKnown, System.currentTimeMillis(),
            connectedLabel, disconnectedLabel
        );
    }

    private static void installManagerList(WatchModule module, Context app, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> vmClass = Reflect.type(loader, "com.xiaomi.fitness.device.manager.ui.manager.ManagerViewModel");
        Class<?> detailClass = Reflect.type(loader, "com.xiaomi.fitness.device.manager.ui.DeviceDetail");
        Class<?> batteryClass = Reflect.type(loader, "com.xiaomi.fitness.device.manager.ui.Battery");
        Class<?> activityClass = Reflect.type(loader, "com.xiaomi.fitness.device.manager.ui.manager.ManagerActivity");

        module.hook(Reflect.method(vmClass, "updateDeviceItems")).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("inject watch into ManagerViewModel", () -> {
                WatchDeviceState state = queryState(app);
                Object itemsObj = Reflect.invoke(chain.getThisObject(), "getItems", new Class<?>[0]);
                if (!(itemsObj instanceof List<?> rawList)) return;
                @SuppressWarnings("unchecked")
                List<Object> items = (List<Object>) rawList;
                removeSynthetic(items);
                if (!state.visible()) return;
                Object detail = buildDeviceDetail(detailClass, batteryClass, state);
                int index = insertIndex(items);
                items.add(index, detail);
            });
            return result;
        });

        module.hook(Reflect.method(detailClass, "getDes")).intercept(chain -> {
            Object detail = chain.getThisObject();
            if (isSynthetic(detail)) {
                String battery = batteryStatusText(app, detail);
                if (battery != null) return battery;
            }
            return chain.proceed();
        });

        for (Method m : vmClass.getDeclaredMethods()) {
            if ("unbindDevice".equals(m.getName()) && m.getParameterCount() >= 1
                    && m.getParameterTypes()[0] == String.class) {
                module.hook(m).intercept(chain -> {
                    if (WATCH_DID.equals(chain.getArg(0))) return null;
                    return chain.proceed();
                });
            }
        }

        for (Method m : activityClass.getDeclaredMethods()) {
            Class<?>[] params = m.getParameterTypes();
            if (params.length != 4 || params[1] != detailClass) continue;
            if (m.getName().contains("lambda$6")) {
                final int switchButtonId = app.getResources().getIdentifier(
                    "device_tv_item_bound_device_switch", "id", Config.XIAOMI_HEALTH);
                module.hook(m).intercept(chain -> {
                    if (isSynthetic(chain.getArg(1))) {
                        Object clicked = chain.getArg(3);
                        if (clicked instanceof View view && (switchButtonId == 0 || view.getId() == switchButtonId)) {
                            pretendCurrent = true;
                            openWearablePage(chain.getArg(0), app);
                            if (chain.getArg(0) instanceof Activity activity) activity.finish();
                        } else {
                            openWatchCompanion(app);
                        }
                        return kotlinUnit(loader);
                    }
                    return chain.proceed();
                });
            } else if (m.getName().contains("lambda$7")) {
                module.hook(m).intercept(chain -> {
                    if (isSynthetic(chain.getArg(1))) {
                        return m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class
                            ? Boolean.TRUE : kotlinUnit(loader);
                    }
                    return chain.proceed();
                });
            }
        }
    }

    private static void installOtherDeviceTab(WatchModule module, Context app, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> fragmentClass = Reflect.type(loader,
            "com.xiaomi.fitness.eco.device.manager.ui.tab.OtherDeviceTabFragmentV4");
        Class<?> vmClass = Reflect.type(loader,
            "com.xiaomi.fitness.eco.device.manager.ui.tab.OtherDeviceTabV4ViewModel");
        Class<?> ecoDetailClass = Reflect.type(loader,
            "com.xiaomi.fitness.eco.device.manager.ui.EcoDeviceDetail");

        module.hook(Reflect.method(fragmentClass, "deviceCount")).intercept(chain -> {
            Object result = chain.proceed();
            int count = result instanceof Integer i ? i : 0;
            try {
                if (queryState(app).visible()) return count + 1;
            } catch (RuntimeException ignored) { }
            return count;
        });

        module.hook(Reflect.method(vmClass, "updateDeviceItemsOnMain")).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("inject watch into OtherDeviceTabV4ViewModel", () -> {
                WatchDeviceState state = queryState(app);
                Object itemsObj = Reflect.invoke(chain.getThisObject(), "getItems", new Class<?>[0]);
                if (!(itemsObj instanceof List<?> rawList)) return;
                @SuppressWarnings("unchecked")
                List<Object> items = (List<Object>) rawList;
                removeSynthetic(items);
                if (!state.visible()) return;
                items.add(buildEcoDeviceDetail(ecoDetailClass, state));
            });
            return result;
        });

        for (Method m : fragmentClass.getDeclaredMethods()) {
            Class<?>[] params = m.getParameterTypes();
            if (params.length != 4 || params[1] != ecoDetailClass) continue;
            if (m.getName().contains("lambda$4") || m.getName().contains("lambda$13")) {
                module.hook(m).intercept(chain -> {
                    if (isSynthetic(chain.getArg(1))) {
                        openWatchCompanion(app);
                        return kotlinUnit(loader);
                    }
                    return chain.proceed();
                });
            } else if (m.getName().contains("lambda$12")) {
                module.hook(m).intercept(chain -> {
                    if (isSynthetic(chain.getArg(1))) {
                        return m.getReturnType() == boolean.class || m.getReturnType() == Boolean.class
                            ? Boolean.TRUE : kotlinUnit(loader);
                    }
                    return chain.proceed();
                });
            }
        }
    }

    private static void openWearablePage(Object managerActivity, Context app) {
        Context context = managerActivity instanceof Context c ? c : app;
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("mihealth://intent?pageType=devicetab"));
            intent.setPackage(Config.XIAOMI_HEALTH);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(intent);
        } catch (RuntimeException e) {
            Log.d(TAG, "Unable to open Xiaomi Health wearable page", e);
        }
    }

    private static void installWearablePage(WatchModule module, Context app, ClassLoader loader)
            throws ReflectiveOperationException {
        Class<?> statusView = Reflect.type(loader,
            "com.xiaomi.fitness.device.manager.ui.tab.DeviceStatusView");
        module.hook(Reflect.method(statusView, "setName", String.class)).intercept(chain -> {
            if (pretendCurrent) {
                WatchDeviceState state = queryState(app);
                if (state.visible()) {
                    return chain.proceed(new Object[]{state.name()});
                }
            }
            return chain.proceed();
        });
        module.hook(Reflect.method(statusView, "setStatus", int.class)).intercept(chain -> {
            if (pretendCurrent) {
                WatchDeviceState state = queryState(app);
                if (state.visible()) {
                    applyFakeStatus(chain.getThisObject(), app, state);
                    return null;
                }
            }
            return chain.proceed();
        });
        module.hook(Reflect.method(statusView, "setIcon", String.class)).intercept(chain -> {
            if (pretendCurrent) {
                WatchDeviceState state = queryState(app);
                if (state.visible() && applyFakeIcon(chain.getThisObject(), app, loader)) {
                    return null;
                }
            }
            return chain.proceed();
        });
    }

    private static void applyFakeStatus(Object view, Context app, WatchDeviceState state) {
        try {
            var status = Reflect.get(view, "mTvStatus");
            var battery = Reflect.get(view, "mTvBatteryStatus");
            var button = Reflect.get(view, "mTvSynchronized");
            if (status instanceof TextView tv) {
                tv.setText(batteryStatusText(app, state.battery()));
            }
            if (battery instanceof TextView tv) tv.setText("");
            if (button instanceof View v) v.setVisibility(View.GONE);
        } catch (ReflectiveOperationException e) {
            Log.d(TAG, "Unable to update fake wearable status", e);
        }
    }

    private static boolean applyFakeIcon(Object view, Context app, ClassLoader loader) {
        try {
            Drawable icon = null;
            var resources = app.getPackageManager().getResourcesForApplication(BuildConfig.APPLICATION_ID);
            int resId = resources.getIdentifier("ic_watch_outline", "drawable", BuildConfig.APPLICATION_ID);
            if (resId != 0) icon = resources.getDrawable(resId, null);
            Object bandIcon = Reflect.get(view, "mBandIcon");
            if (bandIcon instanceof ImageView iv) {
                if (icon != null) iv.setImageDrawable(icon);
                else iv.setImageDrawable(null);
            }
            for (String field : new String[]{"mTopFaceIcon", "mBottomFaceIcon"}) {
                Object face = Reflect.get(view, field);
                if (face instanceof View v) v.setVisibility(View.GONE);
            }
            return true;
        } catch (Exception e) {
            Log.d(TAG, "Unable to update fake wearable icon", e);
            return false;
        }
    }

    private static String batteryStatusText(Context app, Object detail) {
        try {
            Object battery = Reflect.invoke(detail, "getBattery", new Class<?>[0]);
            if (battery == null) return null;
            Object value = Reflect.invoke(battery, "getBattery", new Class<?>[0]);
            if (!(value instanceof Integer level)) return null;
            return batteryStatusText(app, level);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static String batteryStatusText(Context app, int level) {
        if (level < 0 || level > 100) return "";
        try {
            int resId = app.getResources().getIdentifier(
                "eco_device_electric_value_percent", "string", Config.XIAOMI_HEALTH);
            if (resId != 0) return app.getResources().getString(resId, level);
        } catch (RuntimeException ignored) { }
        return level + "%";
    }

    private static Object buildDeviceDetail(Class<?> detailClass, Class<?> batteryClass, WatchDeviceState state)
            throws ReflectiveOperationException {
        Object detail = detailClass.getDeclaredConstructor().newInstance();
        Reflect.invoke(detail, "setDid", new Class<?>[]{String.class}, WATCH_DID);
        Reflect.invoke(detail, "setName", new Class<?>[]{String.class}, state.name());
        Reflect.invoke(detail, "setIcon", new Class<?>[]{String.class}, "");
        Reflect.invoke(detail, "setConnecting", new Class<?>[]{boolean.class}, false);
        Reflect.invoke(detail, "setConnectStatus", new Class<?>[]{int.class},
            state.connected() ? CONNECT_STATUS_CONNECTED : CONNECT_STATUS_DISCONNECTED);
        Reflect.invoke(detail, "setCurrent", new Class<?>[]{boolean.class}, false);
        Reflect.invoke(detail, "setAccessory", new Class<?>[]{boolean.class}, false);
        setBooleanField(detail, "isConnected", state.connected());
        if (state.battery() >= 0) {
            Object battery = batteryClass.getDeclaredConstructor().newInstance();
            Reflect.invoke(battery, "setBattery", new Class<?>[]{int.class}, state.battery());
            Reflect.invoke(detail, "setBattery", new Class<?>[]{batteryClass}, battery);
        }
        return detail;
    }

    private static Object buildEcoDeviceDetail(Class<?> ecoDetailClass, WatchDeviceState state)
            throws ReflectiveOperationException {
        Object detail = ecoDetailClass.getDeclaredConstructor().newInstance();
        Reflect.invoke(detail, "setDid", new Class<?>[]{String.class}, WATCH_DID);
        Reflect.invoke(detail, "setName", new Class<?>[]{String.class}, state.name());
        Reflect.invoke(detail, "setModel", new Class<?>[]{String.class}, WATCH_MODEL);
        Reflect.invoke(detail, "setIcon", new Class<?>[]{String.class}, "");
        Reflect.invoke(detail, "setConnecting", new Class<?>[]{boolean.class}, false);
        Reflect.invoke(detail, "setConnectStatus", new Class<?>[]{int.class},
            state.connected() ? ECO_CONNECT_STATUS_CONNECTED : CONNECT_STATUS_DISCONNECTED);
        Reflect.invoke(detail, "setCurrent", new Class<?>[]{boolean.class}, false);
        Reflect.invoke(detail, "setEco", new Class<?>[]{boolean.class}, false);
        Reflect.invoke(detail, "setDeviceType", new Class<?>[]{int.class}, THIRD_PARTY_DEVICE_TYPE);
        setBooleanField(detail, "isConnected", state.connected());
        setObjectField(detail, "statusText", state.statusText());
        return detail;
    }

    private static void removeSynthetic(List<Object> items) {
        for (int i = items.size() - 1; i >= 0; i--) {
            if (isSynthetic(items.get(i))) items.remove(i);
        }
    }

    private static int insertIndex(List<Object> items) {
        for (int i = 0; i < items.size(); i++) {
            if (ADD_NEW_DID.equals(readDid(items.get(i)))) return i;
        }
        return items.size();
    }

    private static boolean isSynthetic(Object item) {
        return WATCH_DID.equals(readDid(item));
    }

    private static String readDid(Object item) {
        if (item == null) return null;
        try {
            Object did = Reflect.invoke(item, "getDid", new Class<?>[0]);
            return did instanceof String s ? s : null;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static void setBooleanField(Object target, String name, boolean value) {
        try {
            Field f = Reflect.field(target.getClass(), name);
            f.setBoolean(target, value);
        } catch (ReflectiveOperationException ignored) { }
    }

    private static void setObjectField(Object target, String name, Object value) {
        try {
            Field f = Reflect.field(target.getClass(), name);
            f.set(target, value);
        } catch (ReflectiveOperationException ignored) { }
    }

    private static Object kotlinUnit(ClassLoader loader) {
        try {
            Class<?> unit = Reflect.type(loader, "kotlin.Unit");
            return Reflect.field(unit, "INSTANCE").get(null);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    private static void openWatchCompanion(Context app) {
        try {
            var pm = app.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(PairingPolicy.HOST);
            if (intent == null) intent = pm.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID);
            if (intent == null) return;
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(intent);
        } catch (RuntimeException e) {
            Log.d(TAG, "Unable to open Galaxy Wearable from Mi Fitness device list", e);
        }
    }
}
