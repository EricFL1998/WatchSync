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
    private static final String CHECKER =
        "com.samsung.android.companionapps.message.common.util.MessageDefaultChecker";
    private static final String PACKAGE_INFO =
        "com.samsung.android.companionapps.message.common.util.PackageInfo";
    private static final String DEFAULT_SMS_REQUEST =
        "com.samsung.android.companionapps.message.communication.datamodel.DefaultSmsApplicationRequest";
    private static final String XIAOMI_MESSAGES = "com.android.mms";
    private static volatile Runnable watchRefresh;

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
        Class<?> type = Reflect.type(loader, CHECKER);
        Method sendDefaults = Reflect.method(type, "sendDefaultSmsApplicationToAll");
        Method sendDefaultOne = Reflect.method(type, "sendDefaultSmsApplication", String.class, boolean.class);
        Method deleteCache = Reflect.method(type, "deleteJsonCache", String.class);
        Method instance = Reflect.method(type, "getInstance", Context.class);
        module.hook(Reflect.method(type, "isDefaultSmsApp")).intercept(chain -> {
            if (nativeReady(context, prefs)) return true;
            return chain.proceed();
        });
        // Tell the watch Samsung Messages is preloaded & enabled on the phone so the watch
        // keeps its preinstalled com.samsung.android.messaging visible in the app tray.
        WatchModule.safely("watch Samsung Messages package status", () -> {
            Class<?> pkgInfo = Reflect.type(loader, PACKAGE_INFO);
            module.hook(Reflect.method(pkgInfo, "isSamsungMessagePreloaded", Context.class))
                .intercept(chain -> nativeReady(context, prefs) ? Boolean.TRUE : chain.proceed());
            module.hook(Reflect.method(pkgInfo, "isSamsungMessageEnabled", Context.class))
                .intercept(chain -> nativeReady(context, prefs) ? Boolean.TRUE : chain.proceed());
        });
        WatchModule.safely("watch Samsung Messages default request", () -> {
            Class<?> req = Reflect.type(loader, DEFAULT_SMS_REQUEST);
            Constructor<?> ctor = req.getDeclaredConstructor(Context.class, boolean.class, String.class);
            ctor.setAccessible(true);
            module.hook(ctor).intercept(chain -> {
                Object result = chain.proceed();
                if (nativeReady(context, prefs)) {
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
                if (result instanceof JSONObject json && nativeReady(context, prefs)) {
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
        // Samsung asks for sim_slot and other columns Xiaomi's provider does not have.
        // Query the columns it does have, then hand back a cursor with the missing ones filled in.
        Class<?> wrapper = Reflect.type(loader,
            "com.samsung.android.companionapps.message.common.SqliteWrapper");
        module.hook(Reflect.method(wrapper, "query", android.content.Context.class, android.net.Uri.class,
            String[].class, String.class, String[].class, String.class)).intercept(chain -> {
            if (!nativeReady(context, prefs)) return chain.proceed();
            android.net.Uri uri = (android.net.Uri) chain.getArg(1);
            if (uri == null || !"sms".equals(uri.getAuthority())) return chain.proceed();
            String[] asked = (String[]) chain.getArg(2);
            if (asked == null || asked.length == 0) return chain.proceed();
            String[] translated = NativeAlertPolicy.queryColumns(asked);
            if (java.util.Arrays.equals(asked, translated)) return chain.proceed();
            Object[] args = chain.getArgs().toArray();
            args[2] = translated;
            Object cursor = chain.proceed(args);
            return cursor instanceof android.database.Cursor source ? new SmsColumnCursor(source, asked) : cursor;
        });
        var handler = new Handler(Looper.getMainLooper());
        var refresh = (Runnable) () -> WatchModule.safely("refresh watch SMS capability", () -> {
            Object checker = instance.invoke(null, context);
            if (nativeReady(context, prefs)) {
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
        if (Config.enabled(prefs, Config.SMS, false)) handler.postDelayed(refresh, 3500);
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

    private static boolean nativeReady(Context context, SharedPreferences prefs) {
        return Config.enabled(prefs, Config.SMS, false) && canUseStockSms(context);
    }

    static boolean canUseStockSms(Context context) {
        return XIAOMI_MESSAGES.equals(Telephony.Sms.getDefaultSmsPackage(context))
            && context.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
            && context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean pluginHasSmsPermissions(Context context) {
        var manager = context.getPackageManager();
        return manager.checkPermission(Manifest.permission.READ_SMS, Config.WATCH) == PackageManager.PERMISSION_GRANTED
            && manager.checkPermission(Manifest.permission.SEND_SMS, Config.WATCH) == PackageManager.PERMISSION_GRANTED;
    }
}
