package io.github.watchsync;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Method;

public final class WatchModule extends XposedModule {
    private static final String TAG = "WatchSync";
    private String processName;
    private volatile ClockBridge clock;
    private volatile WearBridge wear;
    private volatile SuperIslandBridge superIsland;
    private boolean xiaomiHealthHooked;
    private boolean cameraHooked;
    private boolean samsungHealthHooked;
    private boolean samsungHealthTweaksHooked;
    private boolean healthServiceHooked;
    private final java.util.List<SharedPreferences.OnSharedPreferenceChangeListener> listeners =
        new java.util.ArrayList<>();

    @Override public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        String pkg = param.getPackageName();
        ClassLoader loader = param.getClassLoader();
        if (Config.SYSTEM_UI.equals(pkg)) {
            ExtendUnlockHook.install(this, loader, processName);
            if (pkg.equals(processName)) {
                installFeature("Super Island dismiss sync", () -> installSuperIslandDismissHooks(loader));
            }
            return;
        }
        SharedPreferences prefs;
        try {
            prefs = getRemotePreferences(Config.PREFS);
        } catch (RuntimeException e) {
            Log.w(TAG, "LSPosed preferences unavailable", e);
            return;
        }
        if (Config.WEATHER_APP.equals(pkg)) {
            installFeature("Xiaomi Weather snapshot", () -> XiaomiWeather.install(this, loader, prefs));
            return;
        }
        if (Config.XIAOMI_BLUETOOTH.equals(pkg)) {
            installFeature("Xiaomi earbuds source", () -> XiaomiBudsSource.install(this, loader, prefs));
            return;
        }
        boolean watchPlugin = WatchPlugins.isManager(pkg);
        boolean stockNotificationProcess = watchPlugin && (pkg + ":persistent").equals(processName);
        boolean samsungHealth = Config.SAMSUNG_HEALTH.equals(pkg);
        boolean samsungHealthRemote = samsungHealth && (pkg + ":remote").equals(processName);
        boolean xiaomiHealthDevice = Config.XIAOMI_HEALTH.equals(pkg) && (pkg + ":device").equals(processName);
        boolean watchManager = PairingPolicy.HOST.equals(pkg);
        boolean main = pkg.equals(processName) && (Config.CLOCK.equals(pkg) || watchPlugin
            || Config.NOTES_APP.equals(pkg) || Config.XIAOMI_HEALTH.equals(pkg)
            || Config.CALENDAR_APP.equals(pkg) || Config.RECORDER_APP.equals(pkg)
            || samsungHealth || Config.HEALTH_SERVICE.equals(pkg) || Config.CAMERA.equals(pkg)
            || Config.SHM.equals(pkg) || Config.UNIFIED.equals(pkg) || PairingPolicy.POWERKEEPER.equals(pkg)
            || HyperModesSource.PACKAGE.equals(pkg) || watchManager);
        if (!main && !stockNotificationProcess && !samsungHealth && !xiaomiHealthDevice && !watchManager) return;
        if (samsungHealth) installSamsungHealthTweaksAtStartup(prefs);
        if (samsungHealthRemote) {
            safely("Samsung Health DB early hooks", () -> SamsungHealthDb.installEarly(this, loader));
        }
        try {
            Method create = Instrumentation.class.getMethod("callApplicationOnCreate", Application.class);
            hook(create).intercept(chain -> {
                Application app = (Application) chain.getArg(0);
                if (!pkg.equals(app.getPackageName())) return chain.proceed();
                if (Config.NOTES_APP.equals(pkg) || Config.CALENDAR_APP.equals(pkg) || Config.RECORDER_APP.equals(pkg)
                        || samsungHealthRemote || xiaomiHealthDevice) {
                    Object result = chain.proceed();
                    safely("start " + processName, () -> initialize(app, pkg, loader, prefs));
                    return result;
                }
                safely("start " + processName, () -> initialize(app, pkg, loader, prefs));
                return chain.proceed();
            });
        } catch (Exception e) {
            Log.w(TAG, "Cannot hook Android application startup", e);
        }
    }

    private void installSamsungHealthTweaksAtStartup(SharedPreferences prefs) {
        safely("Samsung Health tweaks startup hook", () -> {
            Method create = Instrumentation.class.getMethod("newApplication", ClassLoader.class,
                String.class, Context.class);
            hook(create).intercept(chain -> {
                safely("Samsung Health tweaks startup", () -> {
                    Context context = (Context) chain.getArg(2);
                    if (Config.SAMSUNG_HEALTH.equals(context.getPackageName())
                            && Config.trustedForSync(Config.info(context, Config.SAMSUNG_HEALTH), Config.SAMSUNG_HEALTH)) {
                        installSamsungHealthTweaks((ClassLoader) chain.getArg(0), context, prefs);
                    }
                });
                return chain.proceed();
            });
        });
    }

    private void installSamsungHealthTweaks(ClassLoader loader, Context context, SharedPreferences prefs) {
        DiagnosticLog.init(context);
        if (samsungHealthTweaksHooked) return;
        samsungHealthTweaksHooked = true;
        installFeature("Samsung Health developer mode", () -> SamsungHealthDevMode.install(this, loader, prefs));
        installFeature("Samsung Health region spoofing", () -> SamsungHealthRegion.install(this, loader, context, prefs));
        installFeature("Samsung Health China map & location lock", () -> SamsungHealthChinaMap.install(this, loader, prefs));
        installFeature("Samsung Health partner bridge", () -> SamsungHealthBridge.install(this, loader, prefs));
        installFeature("Samsung Health extra feature unlocks", () -> SamsungHealthFeatures.install(this, loader, context, prefs));
        installFeature("Samsung Health food scan photos", () -> installFoodScanPhoto(loader, context));
    }

    private void installFoodScanPhoto(ClassLoader loader, Context context) throws ReflectiveOperationException {
        Class<?> crop = Reflect.type(loader, "com.samsung.android.app.shealth.util.crop.CropImageActivity");
        java.lang.reflect.Field source = Reflect.field(crop, "j");
        hook(Reflect.method(crop, "onCreate", android.os.Bundle.class)).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("copy food scan photo", () -> {
                Object uri = source.get(chain.getThisObject());
                if (uri instanceof android.net.Uri sourceUri && !"file".equals(sourceUri.getScheme())) {
                    java.io.File copy = FoodScanPhoto.copy(context, sourceUri);
                    source.set(chain.getThisObject(), android.net.Uri.fromFile(copy));
                }
            });
            return result;
        });
        hook(Reflect.method(crop, "onDestroy")).intercept(chain -> {
            Object result = chain.proceed();
            WatchModule.safely("remove food scan photo", () -> {
                Object uri = source.get(chain.getThisObject());
                FoodScanPhoto.cleanup(context, uri instanceof android.net.Uri file ? file.getPath() : null);
            });
            return result;
        });
    }

    private void initialize(Context app, String pkg, ClassLoader loader, SharedPreferences prefs) {
        DiagnosticLog.init(app);
        var info = Config.info(app, pkg);
        if (HyperModesSource.PACKAGE.equals(pkg)) {
            if (Config.trustedForSync(info, HyperModesSource.PACKAGE)) {
                HyperModesHook.install(this, app, loader, prefs);
            }
            return;
        }
        if (Config.SHM.equals(pkg)) {
            if (Config.trustedForSync(info, Config.SHM) && prefs.getBoolean(Config.HEALTH, false)) {
                ShmCompat.installPhone(this, loader, app);
            }
            return;
        }
        if (Config.CALENDAR_APP.equals(pkg)) {
            if (Config.trustedForSync(info, Config.CALENDAR_APP)) {
                installFeature("Xiaomi shift calendar", () -> ShiftBridge.install(this, loader, app, prefs));
            }
            return;
        }
        if (Config.RECORDER_APP.equals(pkg)) {
            if (Config.trustedForSync(info, Config.RECORDER_APP)) {
                installFeature("Xiaomi Recorder import", () -> RecordingBridge.startRecorder(this, app, loader, prefs));
            }
            return;
        }
        if (Config.NOTES_APP.equals(pkg)) {
            if (Config.trustedForSync(info, Config.NOTES_APP)) {
                installFeature("Xiaomi Notes tasks", () -> new NotesTodos(app, prefs, loader).start(this));
            }
            return;
        }
        if ((pkg + ":persistent").equals(processName)) {
            if (WatchPlugins.isManager(pkg) && Config.trustedForSync(info, pkg)) {
                installFeature("Super Island live bridge", () -> {
                    SuperIslandBridge bridge = new SuperIslandBridge(app, loader, prefs);
                    bridge.install();
                    superIsland = bridge;
                });
                installNotificationHooks(app, loader, prefs);
                installFeature("plugin notification nag guard", () ->
                    PluginNotificationGuard.install(this, app, loader));
            }
            return;
        }
        if (Config.SAMSUNG_HEALTH.equals(pkg)) {
            if (!samsungHealthHooked) {
                samsungHealthHooked = true;
                if (Config.trustedForSync(info, Config.SAMSUNG_HEALTH)) {
                    installSamsungHealthTweaks(loader, app, prefs);
                    if (pkg.equals(processName)) {
                        installFeature("Samsung Health history", () -> SamsungHealthHistory.install((Application) app, loader, prefs));
                    } else if ((pkg + ":remote").equals(processName)) {
                        installFeature("Samsung Health wearable import", () -> SamsungHealthHistory.installLive(this, (Application) app, loader, prefs));
                        installFeature("Samsung Health scale import", () -> SamsungScaleSink.install(app, loader, prefs));
                    }
                }
            }
            return;
        }
        if (Config.HEALTH_SERVICE.equals(pkg)) {
            if (!healthServiceHooked && Config.trustedForSync(info, Config.HEALTH_SERVICE)) {
                healthServiceHooked = true;
                installFeature("Health Service compat", () -> HealthServiceCompat.install(this, app, loader, prefs));
            }
            return;
        }
        if (Config.CAMERA.equals(pkg) && !cameraHooked && Config.trustedForSync(info, Config.CAMERA)) {
            safely("Xiaomi Camera shutter", () -> {
                CameraShutterBridge.install(this, loader, app, prefs);
                cameraHooked = true;
            });
            return;
        }
        if (PairingPolicy.HOST.equals(pkg) && Config.signed(info, Config.SAMSUNG_SIGNER)) {
            installFeature("Galaxy Wearable plugin download compat", () ->
                WatchManagerCompat.install(this, loader, getRemotePreferences(PairingPolicy.SETTINGS)));
            return;
        }
        if (PairingPolicy.POWERKEEPER.equals(pkg) && Config.powerKeeperSupported(info)) {
            safely("PowerKeeper native policy", () ->
                PowerKeeperBridge.install(this, loader, getRemotePreferences(PairingPolicy.SETTINGS)));
            return;
        }
        if (Config.CLOCK.equals(pkg) && clock == null && Config.trustedForSync(info, Config.CLOCK)) {
            clock = new ClockBridge(app, loader, prefs);
            installClock(loader);
            clock.start();
        }
        if (Config.XIAOMI_HEALTH.equals(pkg) && !xiaomiHealthHooked && Config.trustedForSync(info, Config.XIAOMI_HEALTH)) {
            xiaomiHealthHooked = true;
            installFeature("Xiaomi Health scale export", () -> XiaomiScaleSource.install(this, app, loader, prefs, pkg.equals(processName)));
            installFeature("Xiaomi Health watch battery widget", () -> WatchBatteryBridge.installXiaomiHealth(this, app, loader));
            installFeature("Xiaomi Fusion Device Center", () -> WatchDeviceCenterBridge.install(
                this, app, loader, prefs, (pkg + ":device").equals(processName)));
            if (pkg.equals(processName)) {
                installFeature("Xiaomi Health open trigger", () -> XiaomiHealthData.installTrigger(this, app, loader));
                installFeature("Xiaomi Health device list", () -> XiaomiHealthDeviceList.install(this, app, loader));
                installFeature("Xiaomi Health connection indicator", () -> XiaomiHealthIndicator.install(this, loader, prefs));
            } else if ((pkg + ":device").equals(processName)) {
                installFeature("Xiaomi Health record bridge", () -> XiaomiHealthData.install(this, app, loader, prefs));
            }
            return;
        }
        if (WatchPlugins.isManager(pkg) && Config.trustedForSync(info, pkg)) {
            if (pkg.equals(processName)) {
                installFeature("watch mode settings bridge", () -> ModeSettingsHook.install(this, app, loader, prefs));
            }
            ShmCompat.installPlugin(this, loader, prefs);
            if (wear == null) {
                wear = new WearBridge(app, loader, prefs);
                installWatch(loader, prefs, app);
                wear.start();
            }
        }
    }

    private void installCameraWifiReceiverGuard(ClassLoader loader) throws ReflectiveOperationException {
        if (!StockWatchCamera.shouldInterceptDisplayReceiver(
                ShmCompat.isNonSamsungHost(android.os.Build.MANUFACTURER))) return;
        Class<?> receiver = Reflect.type(loader,
            "com.samsung.android.companionapps.cameracontroller.receiver.DisplayDeviceListReceiver");
        var logged = new java.util.concurrent.atomic.AtomicBoolean();
        hook(Reflect.method(receiver, "onReceive", Context.class, Intent.class)).intercept(chain -> {
            if (logged.compareAndSet(false, true)) {
                DiagnosticLog.camera("wifi_receiver_skip", "DisplayDeviceListReceiver.onReceive blocked on non-Samsung");
            }
            return null;
        });
    }

    private void installClock(ClassLoader loader) {
        safely("track Xiaomi Alarm row identity", () -> {
            Class<?> database = Reflect.type(loader, "com.android.deskclock.AlarmDatabaseHelper");
            hook(Reflect.method(database, "commonInsert", android.content.ContentValues.class))
                .intercept(chain -> {
                    synchronized (clock.alarmIdentity) {
                        Object result = chain.proceed();
                        if (result instanceof android.net.Uri row) safely("renew alarm row identity", () ->
                            clock.alarmIdentity.inserted(Integer.parseInt(row.getLastPathSegment())));
                        return result;
                    }
                });
            Class<?> provider = Reflect.type(loader, "com.android.deskclock.AlarmProvider");
            Method update = Reflect.method(provider, "update", android.net.Uri.class,
                android.content.ContentValues.class, String.class, String[].class);
            Method delete = Reflect.method(provider, "delete", android.net.Uri.class, String.class, String[].class);
            for (Method mutation : java.util.List.of(update, delete)) {
                hook(mutation).intercept(chain -> {
                    android.net.Uri row = (android.net.Uri) chain.getArg(0);
                    var parts = row.getPathSegments();
                    if (parts.isEmpty() || !"alarm".equals(parts.get(0))) return chain.proceed();
                    synchronized (clock.alarmIdentity) { return chain.proceed(); }
                });
            }
            clock.alarmInsertTracked();
        });
        safely("alarm ringing hook", () -> {
            Class<?> alarm = Reflect.type(loader, "com.android.deskclock.Alarm");
            Class<?> service = Reflect.type(loader, "com.android.deskclock.alarm.alert.AlarmService");
            hook(Reflect.method(service, "play", alarm)).intercept(chain -> {
                Object result = chain.proceed();
                clock.ring(chain.getArg(0));
                return result;
            });
            hook(Reflect.method(service, "onDestroy")).intercept(chain -> {
                Object result = chain.proceed();
                clock.ringEnded();
                return result;
            });
        });
        safely("clock ringing notification identity", () -> {
            Class<?> alarm = Reflect.type(loader, "com.android.deskclock.Alarm");
            Class<?> service = Reflect.type(loader, "com.android.deskclock.alarm.alert.AlarmService");
            hook(Reflect.method(service, "showForegroundNotification", alarm)).intercept(chain -> {
                long startedAt = System.currentTimeMillis();
                Object result = chain.proceed();
                clock.clockNotificationPosted(chain.getArg(0), startedAt);
                return result;
            });
        });
        safely("bedtime settings hook", () -> {
            Class<?> bedtime = Reflect.type(loader, "com.android.deskclock.alarm.bedtime.BedtimeUtil");
            for (Method method : bedtime.getDeclaredMethods()) {
                if (!java.util.Set.of("saveSleepAlarm", "setBedtimeOpenState", "setBedTimeCompleted")
                        .contains(method.getName())) continue;
                hook(method).intercept(chain -> {
                    Object result = chain.proceed();
                    clock.bedtimeChanged();
                    return result;
                });
            }
        });
    }

    private void installWatch(ClassLoader loader, SharedPreferences prefs, Context app) {
        safely("Xiaomi weather sync", wear.weather::start);
        installFeature("non-Samsung camera Wi-Fi display guard", () ->
            installCameraWifiReceiverGuard(loader));
        installFeature("plugin notification nag guard", () ->
            PluginNotificationGuard.install(this, app, loader));
        installFeature("watch weather requests", () -> wear.weather.installRequestHook(this, loader));
        installMessages(loader, "com.samsung.android.companionapps.alarm.sync.AlarmSyncService", false);
        installMessages(loader, "com.samsung.android.companionapps.timer.sync.TimerSyncService", true);
        safely("refresh stock watch connection", () -> {
            Class<?> receiver = Reflect.type(loader,
                "com.samsung.android.companionapps.calendar.connection.WatchConnectionReceiver");
            hook(Reflect.method(receiver, "onReceive", Context.class, Intent.class)).intercept(chain -> {
                Object result = chain.proceed();
                wear.onConnectionChanged();
                return result;
            });
        });
        safely("camera controller diagnostics", () -> {
            Class<?> service = Reflect.type(loader,
                "com.samsung.android.companionapps.cameracontroller.datalayer.WearConnection");
            Class<?> event = WearWire.of(loader).messageEvent();
            hook(Reflect.method(service, "onMessageReceived", event)).intercept(chain -> {
                try {
                    if (wear.stockCamera.intercept(chain.getArg(0))) return null;
                } catch (Exception e) { Log.w(TAG, "Stock camera message could not be read", e); }
                if (Config.enabled(prefs, Config.CAMERA_PROBE, false) || Config.enabled(prefs, Config.CAMERA_SHUTTER, false)
                        || Config.enabled(prefs, Config.CAMERA_OPEN, false)) {
                    safely("observe camera controller", () -> wear.observeCamera(chain.getArg(0)));
                }
                return chain.proceed();
            });
        });
        safely("camera support diagnostics", () -> {
            Class<?> sender = Reflect.type(loader,
                "com.samsung.android.companionapps.cameracontroller.interfaceconnection.CamCtrlEnableSender");
            Method validate = Reflect.method(sender, "validateDevice");
            hook(Reflect.method(sender, "sendMessage", Context.class)).intercept(chain -> {
                if (wear.stockCamera.wantsWatchAppEnabled()) {
                    wear.stockCamera.refreshAdvertisement();
                    return null;
                }
                // Never let the unsupported stock path send "app_disable" (which permanently disables
                // the entire watch Camera Controller package on CN watch firmware).
                boolean isSamsung = Boolean.TRUE.equals(validate.invoke(chain.getThisObject()));
                if (StockWatchCamera.shouldBlockStockDisable(isSamsung)) return null;
                return chain.proceed();
            });
            // Defense-in-depth: block the static callback and its synthetic bridge that broadcast "app_disable".
            for (Method m : sender.getDeclaredMethods()) {
                if ("sendMessage$lambda$3".equals(m.getName())
                        || ("e".equals(m.getName()) && m.getParameterCount() == 2
                            && m.getParameterTypes()[0] == Context.class)) {
                    hook(m).intercept(chain -> null);
                }
            }
            hook(validate).intercept(chain -> {
                if (wear.stockCamera.wantsWatchAppEnabled()) return Boolean.TRUE;
                Object result = chain.proceed();
                if (Boolean.FALSE.equals(result) && Config.enabled(prefs, Config.CAMERA_PROBE, false)) {
                    wear.observeCameraGate();
                }
                return result;
            });
            safely("camera SupportApi patch", () -> {
                Class<?> supportApi = Reflect.type(loader,
                    "com.samsung.android.companionapps.cameracontroller.event.SupportApi");
                Runnable patchSupportApi = () -> safely("apply SupportApi fields", () -> {
                    if (wear.stockCamera.wantsWatchAppEnabled()) {
                        Reflect.field(supportApi, "isSamsungDevice").setBoolean(null, true);
                        Reflect.field(supportApi, "support").setBoolean(null, true);
                        Reflect.field(supportApi, "CAMERA_SUPPORT_WATCH_CONTROL").setBoolean(null, true);
                        Reflect.field(supportApi, "oneUiVersion").setInt(null,
                            Integer.parseInt(CameraPreviewWire.BLUETOOTH_PHONE_VERSION));
                    }
                });
                hook(Reflect.method(supportApi, "initialize")).intercept(chain -> {
                    Object res = chain.proceed();
                    patchSupportApi.run();
                    return res;
                });
                patchSupportApi.run();
            });
            safely("watch app_enable response observer", () -> {
                Class<?> handler = Reflect.type(loader,
                    "com.samsung.android.companionservice.watchapps.handler.WatchAppsWearableMessageHandler");
                hook(Reflect.method(handler, "processAppEnableStatusUpdateResponse", String.class, String.class))
                    .intercept(chain -> {
                        Object res = chain.proceed();
                        if (chain.getArg(0) instanceof String json && chain.getArg(1) instanceof String nodeId) {
                            wear.stockCamera.onWatchAppEnableResponse(nodeId, json);
                        }
                        return res;
                    });
            });
        });
        installFeature("watch battery widget bridge", () -> WatchBatteryBridge.installPlugin(this, loader, app));
        installFeature("watch find bridge", () -> WatchFindBridge.install(this, app, loader, prefs));
        safely("native Xiaomi SMS", () -> MessagesBridge.install(this, loader, app, prefs, wear));
        safely("native calendar", () -> CalendarBridge.install(this, loader, app, prefs));
        installFeature("Android gallery albums", () -> GalleryAlbums.install(this, loader, app));
        installFeature("Xiaomi todos", () -> ReminderBridge.installPlugin(this, app, loader, prefs));
        installFeature("Watch recordings", () -> RecordingBridge.installPlugin(this, app, loader, prefs));
        installFeature("Xiaomi earbuds Buds Controller", () -> BudsControllerBridge.install(this, loader, app, prefs));
        safely("watch modes hook", () -> {
            Class<?> listener = Reflect.type(loader,
                "com.samsung.android.companionservice.settings.SettingsWearableListenerService");
            ThreadLocal<Boolean> liveSettingsDataChanged = ThreadLocal.withInitial(() -> Boolean.FALSE);
            hook(Reflect.method(listener, "onDataChanged", WearWire.of(loader).eventBuffer()))
                .intercept(chain -> {
                    Boolean previous = liveSettingsDataChanged.get();
                    liveSettingsDataChanged.set(Boolean.TRUE);
                    try {
                        return chain.proceed();
                    } finally {
                        liveSettingsDataChanged.set(previous);
                    }
                });
            hook(Reflect.method(listener, "processDataItem", WearWire.of(loader).dataItem()))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    boolean live = Boolean.TRUE.equals(liveSettingsDataChanged.get());
                    safely("read watch mode", () -> wear.onHyperModesWatchItem(chain.getArg(0), live));
                    return result;
                });
        });
        safely("watch routine action response hook", () -> {
            Class<?> listener = Reflect.type(loader,
                "com.samsung.android.companionservice.settings.SettingsWearableListenerService");
            Class<?> event = WearWire.of(loader).messageEvent();
            hook(Reflect.method(listener, "onMessageReceived", event)).intercept(chain -> {
                try {
                    if (wear.handleRoutineActionMessage(chain.getArg(0))) return null;
                } catch (Exception e) {
                    Log.w(TAG, "Watch routine action response could not be read", e);
                }
                return chain.proceed();
            });
        });
        safely("keep watch bedtime sync enabled", () -> {
            Class<?> companion = Reflect.type(loader,
                "com.samsung.android.companionservice.service.SettingsCompanion");
            hook(Reflect.method(companion, "putSyncBedtimeMode", String.class, boolean.class))
                .intercept(chain -> {
                    boolean requested = Boolean.TRUE.equals(chain.getArg(1));
                    if (WearBridge.shouldBlockBedtimeSyncDisable(wear.sleepSyncOn(), requested)) {
                        return null;
                    }
                    return chain.proceed();
                });
        });
        safely("alarm availability record", () -> {
            Class<?> info = Reflect.type(loader, "com.samsung.android.companionapps.alarm.model.ClockPackageInfo");
            hook(Reflect.method(info, "createDataItem")).intercept(chain -> {
                Object item = chain.proceed();
                if (wear.shouldAdvertise() && Config.info(app, Config.SAMSUNG_CLOCK) == null) {
                    safely("adjust alarm availability record", () -> wear.overrideAdvertisedItem(item));
                }
                return item;
            });
        });
        safely("watch DND hook", () -> {
            Class<?> manager = Reflect.type(loader,
                "com.samsung.android.companionservice.settings.dnd.DndTurnOnNowDataItemManager");
            hook(Reflect.method(manager, "onDataChanged", WearWire.of(loader).dataItem()))
                .intercept(chain -> {
                    Object result = chain.proceed();
                    Object item = chain.getArg(0);
                    // Read the DataItem before the listener releases its shared DataBuffer.
                    safely("read watch DND", () -> wear.onDndItem(item));
                    return result;
                });
        });
    }


    private void installSuperIslandDismissHooks(ClassLoader loader) throws Exception {
        final SharedPreferences prefs;
        try {
            prefs = getRemotePreferences(Config.PREFS);
        } catch (Throwable t) {
            Log.w(TAG, "Super Island dismiss sync prefs unavailable");
            return;
        }
        Class<?> controllerCls = Reflect.type(loader,
            "com.android.systemui.statusbar.notification.DynamicIslandPluginController");
        Method contentGetter = null;
        for (Method m : controllerCls.getDeclaredMethods()) {
            if (m.getParameterCount() == 0 && m.getReturnType().getSimpleName().equals("DynamicIslandContent")) {
                contentGetter = m;
                break;
            }
        }
        if (contentGetter == null) {
            Log.w(TAG, "Super Island content getter not found");
            return;
        }
        contentGetter.setAccessible(true);
        final Method getter = contentGetter;
        final java.util.concurrent.atomic.AtomicBoolean attached =
            new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<Object> lastController =
            new java.util.concurrent.atomic.AtomicReference<>();
        final Context appContext = appContextViaActivityThread();

        for (Method m : controllerCls.getDeclaredMethods()) {
            if (!m.getName().equals("start") && !m.getName().equals("onPluginLoaded")) continue;
            hook(m).intercept(chain -> {
                Object result = chain.proceed();
                lastController.set(chain.getThisObject());
                tryAttachIslandContent(getter, chain.getThisObject(), appContext, prefs, attached);
                return result;
            });
        }
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
            tryAttachIslandContent(getter, lastController.get(), appContext, prefs, attached), 4_000L);
    }

    private static Context appContextViaActivityThread() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            return app instanceof Context c ? c : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void tryAttachIslandContent(Method contentGetter, Object controllerInstance,
            Context context, SharedPreferences prefs,
            java.util.concurrent.atomic.AtomicBoolean attached) {
        if (controllerInstance == null || attached.get()) return;
        Object content;
        try {
            content = contentGetter.invoke(controllerInstance);
        } catch (Throwable t) {
            return;
        }
        if (content == null || !attached.compareAndSet(false, true)) return;
        Context ctx = context != null ? context : appContextViaActivityThread();
        java.util.Set<String> hooked = new java.util.HashSet<>();
        int[] count = new int[1];
        hookIslandRemoveMethods(content, ctx, prefs, hooked, count, true);
        // Also hook the real window controller behind the proxy so internal removals fire too.
        for (Class<?> c = content.getClass(); c != null; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (f.getType() == Object.class || java.lang.reflect.Modifier.isFinal(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(content);
                    if (v != null && v != content) hookIslandRemoveMethods(v, ctx, prefs, hooked, count, false);
                } catch (Throwable ignored) { }
            }
        }
        Log.i(TAG, "Super Island dismiss hooks attached methods=" + count[0]);
    }

    private void hookIslandRemoveMethods(Object target, Context ctx, SharedPreferences prefs,
            java.util.Set<String> hooked, int[] count, boolean includeHandle) {
        if (target == null) return;
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                String sig = m.getName() + java.util.Arrays.toString(m.getParameterTypes()) + "@" + c.getName();
                if (hooked.contains(sig)) continue;
                boolean isRemove = m.getName().equals("removeDynamicIslandView")
                    && m.getParameterCount() >= 1 && m.getParameterTypes()[0] == String.class;
                boolean isHandle = includeHandle && m.getName().equals("handleDynamicIsland")
                    && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == android.os.Bundle.class;
                if (!isRemove && !isHandle) continue;
                try {
                    m.setAccessible(true);
                    hooked.add(sig);
                    count[0]++;
                    if (isRemove) {
                        hook(m).intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                notifyIslandDismissed(ctx, prefs, (String) chain.getArg(0));
                            } catch (Throwable ignored) { }
                            return r;
                        });
                    } else {
                        hook(m).intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                android.os.Bundle b = (android.os.Bundle) chain.getArg(0);
                                if (b != null && "action_remove_island".equals(b.getString("action_key"))) {
                                    notifyIslandDismissed(ctx, prefs, b.getString("extra_island_deleted_key"));
                                }
                            } catch (Throwable ignored) { }
                            return r;
                        });
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Super Island content hook failed: " + m.getName(), t);
                }
            }
        }
    }

    private final java.util.Map<String, Long> islandDismissSentAt = new java.util.concurrent.ConcurrentHashMap<>();

    private void notifyIslandDismissed(Context ctx, SharedPreferences prefs, String key) {
        if (ctx == null || key == null || key.isEmpty()) return;
        if (!Config.enabled(prefs, Config.SUPER_ISLAND, false)) return;
        long now = System.currentTimeMillis();
        Long last = islandDismissSentAt.put(key, now);
        if (last != null && now - last < 800L) return;
        java.util.List<String> managers = WatchPlugins.installedManagers(ctx);
        for (String pkg : managers) {
            Intent intent = new Intent(SuperIslandBridge.ISLAND_DISMISS_ACTION)
                .setPackage(pkg)
                .putExtra("ws_internal", true)
                .putExtra("sbnKey", key)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            try {
                ctx.sendBroadcast(intent);
            } catch (Throwable ignored) { }
        }
    }

    private void installNotificationHooks(Context app, ClassLoader loader, SharedPreferences prefs) {
        installFeature("stock notification controls", () -> {
            Class<?> listener = Reflect.type(loader,
                "com.google.android.libraries.wear.companion.notification.service.CompanionNotificationListenerService");
            int postedHooked = 0;
            for (Method method : listener.getDeclaredMethods()) {
                if (!method.getName().equals("onNotificationPosted")) continue;
                Class<?>[] params = method.getParameterTypes();
                if (params.length == 0 || params[0] != StatusBarNotification.class) continue;
                hook(method).intercept(chain -> {
                    StatusBarNotification notification = (StatusBarNotification) chain.getArg(0);
                    if (superIsland != null) {
                        Object self = chain.getThisObject();
                        superIsland.onPosted(self instanceof NotificationListenerService nls ? nls : null, notification);
                    }
                    return allowsNotification(app, notification, prefs) ? chain.proceed() : null;
                });
                postedHooked++;
            }
            if (postedHooked == 0) {
                throw new NoSuchMethodException("CompanionNotificationListenerService.onNotificationPosted");
            }
            java.util.Set<Method> lifecycleMethods = new java.util.HashSet<>();
            java.util.Collections.addAll(lifecycleMethods, listener.getDeclaredMethods());
            java.util.Collections.addAll(lifecycleMethods, NotificationListenerService.class.getDeclaredMethods());
            for (Method method : lifecycleMethods) {
                if (method.getName().equals("onNotificationRemoved")) {
                    Class<?>[] params = method.getParameterTypes();
                    if (params.length == 0 || params[0] != StatusBarNotification.class) continue;
                    hook(method).intercept(chain -> {
                        try {
                            if (superIsland != null) {
                                superIsland.onRemoved((StatusBarNotification) chain.getArg(0));
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "Super Island removal hook failed", t);
                        }
                        return chain.proceed();
                    });
                } else if (method.getName().equals("onListenerConnected")) {
                    if (method.getParameterCount() != 0) continue;
                    hook(method).intercept(chain -> {
                        Object result = chain.proceed();
                        if (superIsland != null
                                && chain.getThisObject() instanceof NotificationListenerService service) {
                            superIsland.onListenerConnected(service);
                        }
                        PluginNotificationGuard.clearIfAuthorized(app);
                        return result;
                    });
                }
            }
            int activeHooked = hookActiveNotifications(listener, listener, app, prefs);
            if (activeHooked == 0) {
                hookActiveNotifications(NotificationListenerService.class, listener, app, prefs);
            }
        });
    }

    private int hookActiveNotifications(Class<?> owner, Class<?> listener, Context app, SharedPreferences prefs) {
        int hooked = 0;
        for (Method method : owner.getDeclaredMethods()) {
            if (!method.getName().equals("getActiveNotifications") ||
                    method.getReturnType() != StatusBarNotification[].class) continue;
            hook(method).intercept(chain -> {
                Object result = chain.proceed();
                if (Boolean.TRUE.equals(SuperIslandBridge.INTERNAL_QUERY.get())) return result;
                if (!listener.isInstance(chain.getThisObject())
                        || !(result instanceof StatusBarNotification[] current)) return result;
                return java.util.Arrays.stream(current)
                    .filter(item -> allowsNotification(app, item, prefs))
                    .toArray(StatusBarNotification[]::new);
            });
            hooked++;
        }
        return hooked;
    }

    private void installMessages(ClassLoader loader, String service, boolean timer) {
        safely("install watch commands for " + service, () -> {
            Class<?> type = Reflect.type(loader, service);
            Class<?> event = WearWire.of(loader).messageEvent();
            hook(Reflect.method(type, "onMessageReceived", event)).intercept(chain -> {
                try {
                    if (wear.handleMessage(chain.getArg(0), timer)) return null;
                } catch (Exception e) {
                    Log.w(TAG, "Watch command could not be read", e);
                }
                return chain.proceed();
            });
        });
    }

    private boolean allowsNotification(Context app, StatusBarNotification notification, SharedPreferences prefs) {
        if (superIsland != null && superIsland.suppressMirror(notification)) return false;
        return NotificationPolicy.allows(notification, prefs);
    }

    void keepPreferenceListener(SharedPreferences prefs, SharedPreferences.OnSharedPreferenceChangeListener listener) {
        listeners.add(listener);
        prefs.registerOnSharedPreferenceChangeListener(listener);
    }

    private void installFeature(String name, Checked action) {
        try {
            action.run();
            DiagnosticLog.module(processName, name, true, null);
            log(Log.INFO, TAG, processName + ": " + name + " installed");
        } catch (Exception | LinkageError e) {
            DiagnosticLog.module(processName, name, false, e);
            log(Log.WARN, TAG, processName + ": " + name + " unavailable (" + e.getClass().getSimpleName() + ")");
        }
    }

    static void safely(String name, Checked action) {
        try { action.run(); }
        catch (Exception | LinkageError e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null
                ? e.getCause() : e;
            if (name.contains("camera") || name.contains("Camera")) DiagnosticLog.cameraError(name, cause);
            else if (name.contains("Health") || name.contains("health")) DiagnosticLog.healthError(name, cause);
            Log.w(TAG, name, cause);
        }
    }

    interface Checked { void run() throws Exception; }
}
