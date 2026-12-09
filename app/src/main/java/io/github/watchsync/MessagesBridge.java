package io.github.watchsync;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Telephony;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** Keep the stock Samsung SMS transport, using Xiaomi's standard Android SMS provider. */
final class MessagesBridge {
    private static java.lang.reflect.Method conditionCreate(Class<?> condition, Class<?> syncPref) {
        try {
            return Reflect.method(condition, "create", int.class, String.class, syncPref, boolean.class);
        } catch (NoSuchMethodException extended) {
            try {
                return Reflect.method(condition, "create", int.class, String.class, syncPref);
            } catch (NoSuchMethodException legacy) {
                throw new IllegalStateException("WatchSyncCondition.create unavailable");
            }
        }
    }

    private static final String CHECKER =
        "com.samsung.android.companionapps.message.common.util.MessageDefaultChecker";
    private static final String PACKAGE_INFO =
        "com.samsung.android.companionapps.message.common.util.PackageInfo";
    private static final String DEFAULT_SMS_REQUEST =
        "com.samsung.android.companionapps.message.communication.datamodel.DefaultSmsApplicationRequest";
    private static final String XIAOMI_MESSAGES = "com.android.mms";
    static final long INITIAL_SMS_BACKFILL_MS = 7L * 24 * 60 * 60 * 1000L;
    private static final String ACTION_ATTACHED = "com.samsung.wearos.message.ATTACHED";
    private static volatile Runnable watchRefresh;

    static boolean shouldProtectWatchMessagesApp(boolean nonSamsungHost, boolean smsEnabled) {
        return nonSamsungHost || smsEnabled;
    }

    static long resolveSmsQueryTime(long storedTime, long nowMs) {
        long cutoff = Math.max(0L, nowMs - INITIAL_SMS_BACKFILL_MS);
        return storedTime <= 0L ? cutoff : Math.min(storedTime, cutoff);
    }

    static void patchDefaultSmsRequestJson(JSONObject json, boolean ready) {
        if (!ready || json == null) return;
        try {
            json.put("status", true);
            json.put("preloaded", true);
            json.put("enable", true);
            json.put("packageName", ShmCompat.SAMSUNG_MESSAGES_PACKAGE);
            json.put("isNeedToChangeAppTray", true);
        } catch (JSONException ignored) {
        }
    }

    static void triggerRefresh() {
        Runnable action = watchRefresh;
        if (action != null) action.run();
    }

    static void install(WatchModule module, ClassLoader loader, Context context, SharedPreferences prefs,
                        WearBridge wear) throws Exception {
        // The 2.2.15 plugin registers an observer on the Samsung messaging provider during
        // MessageCompanion.init and crashes the whole process when that app is absent (Xiaomi).
        WatchModule.safely("skip missing Samsung message observer", () -> {
            Class<?> companion = Reflect.type(loader,
                "com.samsung.android.companionapps.message.MessageCompanion");
            module.hook(Reflect.method(companion, "registerSamsungMessageLocalDbPartsObserver",
                    Context.class))
                .intercept(chain -> samsungMessaging(context) ? chain.proceed() : null);
        });
        Class<?> type = Reflect.type(loader, CHECKER);
        Method sendDefaults = Reflect.method(type, "sendDefaultSmsApplicationToAll");
        Method sendDefaultOne = Reflect.method(type, "sendDefaultSmsApplication", String.class, boolean.class);
        Method deleteCache = Reflect.method(type, "deleteJsonCache", String.class);
        Method instance = Reflect.method(type, "getInstance", Context.class);
        module.hook(Reflect.method(type, "isDefaultSmsApp")).intercept(chain -> {
            if (protectWatchAppTray(prefs)) return true;
            return chain.proceed();
        });
        WatchModule.safely("watch Samsung Messages default check", () ->
            module.hook(Reflect.method(type, "isSamsungMessageDefault")).intercept(chain -> {
                if (protectWatchAppTray(prefs)) return true;
                return chain.proceed();
            }));
        // Tell the watch Samsung Messages is preloaded & enabled on the phone so freshly paired
        // Bluetooth watches never permanently hide com.samsung.android.messaging during OOBE,
        // even before SMS permissions or the native SMS toggle are turned on.
        WatchModule.safely("watch Samsung Messages package status", () -> {
            Class<?> pkgInfo = Reflect.type(loader, PACKAGE_INFO);
            module.hook(Reflect.method(pkgInfo, "isSamsungMessagePreloaded", Context.class))
                .intercept(chain -> protectWatchAppTray(prefs) ? Boolean.TRUE : chain.proceed());
            module.hook(Reflect.method(pkgInfo, "isSamsungMessageEnabled", Context.class))
                .intercept(chain -> protectWatchAppTray(prefs) ? Boolean.TRUE : chain.proceed());
        });
        WatchModule.safely("watch Samsung Messages default request", () -> {
            Class<?> req = Reflect.type(loader, DEFAULT_SMS_REQUEST);
            Constructor<?> ctor = req.getDeclaredConstructor(Context.class, boolean.class, String.class);
            ctor.setAccessible(true);
            module.hook(ctor).intercept(chain -> {
                Object result = chain.proceed();
                if (protectWatchAppTray(prefs)) {
                    WatchModule.safely("patch DefaultSmsApplicationRequest fields", () -> {
                        Object self = chain.getThisObject();
                        Reflect.field(req, "mIsDefaultSmsApplication").setBoolean(self, true);
                        Reflect.field(req, "mIsSamsungMessagePreload").setBoolean(self, true);
                        Reflect.field(req, "mEnable").setBoolean(self, true);
                        Reflect.field(req, "mDefaultSmsApplicationPackageName")
                            .set(self, ShmCompat.SAMSUNG_MESSAGES_PACKAGE);
                        Reflect.field(req, "mIsNeedToChangeAppTray").setBoolean(self, true);
                    });
                }
                return result;
            });
            module.hook(Reflect.method(req, "toJSON")).intercept(chain -> {
                Object result = chain.proceed();
                if (result instanceof JSONObject json && protectWatchAppTray(prefs)) {
                    patchDefaultSmsRequestJson(json, true);
                }
                return result;
            });
        });
        // The sync gate also asks isSecDevice, but that flag changes SMS columns and send paths.
        // Open only this call, and keep every SMS query on the stock four columns Xiaomi actually has.
        Class<?> sync = Reflect.type(loader,
            "com.samsung.android.companionapps.message.sync.TelephonySyncHandler");
        module.hook(Reflect.method(sync, "post", android.content.Intent.class)).intercept(chain -> {
            if (!nativeReady(context, prefs)) return chain.proceed();
            Class<?> device = Reflect.type(loader,
                "com.samsung.android.companionapps.message.common.util.PhoneDeviceConfig");
            var field = Reflect.field(device, "sIsSecDevice");
            boolean previous = field.getBoolean(null);
            field.setBoolean(null, true);
            try {
                return chain.proceed();
            } finally {
                field.setBoolean(null, previous);
            }
        });
        // Keep the watch sync batch enabled on Xiaomi even though com.samsung.android.messaging
        // is not installed on the phone and WatchApps_AppsList.txt may not have refreshed yet.
        WatchModule.safely("watch SMS sync readiness gates", () -> {
            Class<?> notifyWrapper = Reflect.type(loader,
                "com.samsung.android.companionapps.message.common.notification.NotificationSettingWrapper");
            module.hook(Reflect.method(notifyWrapper, "isWatchMessageInstalled", String.class))
                .intercept(chain -> protectWatchAppTray(prefs) ? Boolean.TRUE : chain.proceed());
            WatchModule.safely("watch SMS default indication gate", () ->
                module.hook(Reflect.method(notifyWrapper, "isNeedSendDefaultSmsInd", String.class))
                    .intercept(chain -> protectWatchAppTray(prefs) ? Boolean.TRUE : chain.proceed()));
            module.hook(Reflect.method(notifyWrapper, "getMessageAppEnable", String.class, boolean.class))
                .intercept(chain -> nativeReady(context, prefs) ? Boolean.TRUE : chain.proceed());
            Class<?> syncPref = Reflect.type(loader,
                "com.samsung.android.companionapps.message.sync.WatchSyncPreference");
            module.hook(Reflect.method(syncPref, "isMessageWatchInstalled"))
                .intercept(chain -> nativeReady(context, prefs) ? Boolean.TRUE : chain.proceed());
            module.hook(Reflect.method(syncPref, "isMessageAppEnabled"))
                .intercept(chain -> nativeReady(context, prefs) ? Boolean.TRUE : chain.proceed());
            WatchModule.safely("include recent messages in watch sync", () -> {
                var condition = Reflect.type(loader,
                    "com.samsung.android.companionapps.message.sync.WatchSyncCondition");
                var date = Reflect.field(condition, "mDate");
                module.hook(conditionCreate(condition, syncPref))
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        if (result != null && nativeReady(context, prefs)) {
                            date.setLong(result, resolveSmsQueryTime(date.getLong(result), System.currentTimeMillis()));
                        }
                        return result;
                    });
            });
        });
        // Samsung asks for sim_slot, reserved, and Samsung-only WHERE columns Xiaomi's provider does not have.
        // Rewrite the WHERE clause and query the columns Xiaomi has, then fill in missing columns in the cursor.
        Class<?> wrapper = Reflect.type(loader,
            "com.samsung.android.companionapps.message.common.SqliteWrapper");
        module.hook(Reflect.method(wrapper, "query", android.content.Context.class, android.net.Uri.class,
            String[].class, String.class, String[].class, String.class)).intercept(chain -> {
            if (!nativeReady(context, prefs)) return chain.proceed();
            android.net.Uri uri = (android.net.Uri) chain.getArg(1);
            String authority = uri == null ? null : uri.getAuthority();
            if (!"sms".equals(authority) && !"mms".equals(authority)) return chain.proceed();
            String[] asked = (String[]) chain.getArg(2);
            String selection = (String) chain.getArg(3);
            String cleanSelection = NativeAlertPolicy.sanitizeSmsSelection(selection);
            boolean selectionChanged = cleanSelection != null && !cleanSelection.equals(selection);
            boolean wrapCursor = false;
            String[] translated = asked;
            if (asked != null && asked.length > 0) {
                translated = NativeAlertPolicy.queryColumns(asked);
                wrapCursor = !java.util.Arrays.equals(asked, translated);
            }
            if (!selectionChanged && !wrapCursor) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            if (wrapCursor) args[2] = translated;
            if (selectionChanged) args[3] = cleanSelection;
            Object cursor = chain.proceed(args);
            return wrapCursor && cursor instanceof android.database.Cursor source
                ? new SmsColumnCursor(source, asked) : cursor;
        });
        WatchModule.safely("observe watch Messages transport", () -> {
            var client = Reflect.type(loader,
                "com.samsung.android.companionapps.message.communication.WearClientManager");
            module.hook(Reflect.method(client, "sendDataToOneDevice", long.class, String.class,
                String.class, String.class)).intercept(chain -> {
                    Object result = chain.proceed();
                    if (nativeReady(context, prefs) && "AlertMessageInd".equals(chain.getArg(1))) {
                        Log.i("WatchSync", "Watch Messages batch submitted");
                    }
                    return result;
                });
            var acknowledgement = Reflect.type(loader,
                "com.samsung.android.companionapps.message.communication.datamodel.AckStatus");
            module.hook(Reflect.method(acknowledgement, "getType")).intercept(chain -> {
                Object result = chain.proceed();
                if (nativeReady(context, prefs) && "AlertMessageInd".equals(result)) {
                    Log.i("WatchSync", "Watch Messages batch acknowledged");
                }
                return result;
            });
        });
        Method postSync = Reflect.method(sync, "post", android.content.Intent.class);
        var handler = new Handler(Looper.getMainLooper());
        var refresh = (Runnable) () -> WatchModule.safely("refresh watch SMS capability", () -> {
            Object checker = instance.invoke(null, context);
            boolean protect = protectWatchAppTray(prefs);
            boolean syncReady = nativeReady(context, prefs);
            if (protect) {
                ShmCompat.refreshPluginCapability();
                if (wear != null) {
                    wear.runBackground(() -> {
                        Set<String> nodes = wear.nodes();
                        String discoveredClass = StockWatchCamera.discoverWatchAppClassName(
                            context, ShmCompat.SAMSUNG_MESSAGES_PACKAGE);
                        for (String nodeId : nodes) {
                            WatchModule.safely("re-enable watch Samsung Messages package", () -> {
                                for (String cls : StockWatchCamera.enableClassNamesForPackage(
                                        ShmCompat.SAMSUNG_MESSAGES_PACKAGE, discoveredClass)) {
                                    wear.sendTo(nodeId, StockWatchCamera.WATCH_APPS_PACKAGES_PATH,
                                        StockWatchCamera.buildWatchAppEnablePayload(
                                            ShmCompat.SAMSUNG_MESSAGES_PACKAGE, cls));
                                }
                            });
                            WatchModule.safely("push watch SMS app tray update", () -> {
                                deleteCache.invoke(checker, nodeId);
                                sendDefaultOne.invoke(checker, nodeId, true);
                            });
                            if (syncReady) {
                                WatchModule.safely("trigger watch SMS sync", () -> {
                                    // ACTION_ATTACHED uses syncReason 2, which runs immediately even
                                    // while the phone screen is unlocked and whenPhoneNotInUse is true.
                                    Intent syncIntent = new Intent(ACTION_ATTACHED)
                                        .putExtra("deviceId", nodeId)
                                        .putExtra("noDelay", true);
                                    postSync.invoke(null, syncIntent);
                                });
                            }
                        }
                    });
                }
            }
            sendDefaults.invoke(checker);
        });
        watchRefresh = () -> handler.post(refresh);
        module.keepPreferenceListener(prefs, (changed, key) -> {
            if (Config.SMS.equals(key) || Config.SyncCategory.MESSAGES.key.equals(key)) handler.post(refresh);
        });
        if (protectWatchAppTray(prefs)) handler.postDelayed(refresh, 3500);
        WatchModule.safely("observe watch SMS permissions", () -> context.getContentResolver()
            .registerContentObserver(SyncProvider.PHONE_EVENT, false, ClockBridge.observe(() -> {
                if (Config.enabled(prefs, Config.SMS, false)) handler.post(refresh);
            })));
        try {
            Class<?> store = Reflect.type(loader,
                "com.samsung.android.companionapps.message.common.StoreMessageToPhone");
            module.hook(Reflect.method(store, "makePendingIntent", long.class)).intercept(chain -> {
                Object original = chain.proceed();
                if (!(original instanceof Intent intent)) return original;
                if (!Config.enabled(prefs, Config.SMS, false) || !canUseStockSms(context)) return original;
                var component = intent.getComponent();
                if (component != null && XIAOMI_MESSAGES.equals(component.getPackageName())) return original;
                long threadId = ((Number) chain.getArg(0)).longValue();
                PackageManager manager = context.getPackageManager();
                if (threadId <= 0) {
                    Intent inbox = manager.getLaunchIntentForPackage(XIAOMI_MESSAGES);
                    return inbox == null ? original : inbox.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                Intent view = new Intent(Intent.ACTION_VIEW)
                    .setClassName(XIAOMI_MESSAGES, "com.android.mms.ui.ConversationEntryActivity")
                    .setData(Uri.parse("content://mms-sms/conversations/" + threadId))
                    .putExtra("thread_id", threadId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                var target = manager.resolveActivity(view, 0);
                return target != null && target.activityInfo.exported ? view : original;
            });
        } catch (ReflectiveOperationException e) {
            Log.w("WatchSync", "Xiaomi message handoff unavailable", e);
        }
    }

    private static boolean protectWatchAppTray(SharedPreferences prefs) {
        return shouldProtectWatchMessagesApp(
            ShmCompat.isNonSamsungHost(android.os.Build.MANUFACTURER),
            Config.enabled(prefs, Config.SMS, false));
    }

    private static boolean samsungMessaging(Context context) {
        try {
            return context.getPackageManager().getPackageInfo("com.samsung.android.messaging", 0) != null;
        } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
            return false;
        }
    }

    private static boolean nativeReady(Context context, SharedPreferences prefs) {
        return Config.enabled(prefs, Config.SMS, false) && canUseStockSms(context);
    }

    static boolean canUseStockSms(Context context) {
        return XIAOMI_MESSAGES.equals(Telephony.Sms.getDefaultSmsPackage(context))
            && context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
            && context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean pluginHasSmsPermissions(Context context) {
        String pkg = WatchPlugins.active(context, null);
        if (pkg == null) return false;
        var manager = context.getPackageManager();
        return manager.checkPermission(Manifest.permission.READ_SMS, pkg) == PackageManager.PERMISSION_GRANTED
            && manager.checkPermission(Manifest.permission.SEND_SMS, pkg) == PackageManager.PERMISSION_GRANTED;
    }
}
