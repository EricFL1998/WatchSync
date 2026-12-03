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
import java.lang.reflect.Method;

/** Keep the stock Samsung SMS transport, using Xiaomi's standard Android SMS provider. */
final class MessagesBridge {
    private static final String CHECKER =
        "com.samsung.android.companionapps.message.common.util.MessageDefaultChecker";
    private static final String XIAOMI_MESSAGES = "com.android.mms";

    static void install(WatchModule module, ClassLoader loader, Context context, SharedPreferences prefs)
            throws Exception {
        Class<?> type = Reflect.type(loader, CHECKER);
        Method sendDefaults = Reflect.method(type, "sendDefaultSmsApplicationToAll");
        Method instance = Reflect.method(type, "getInstance", Context.class);
        module.hook(Reflect.method(type, "isDefaultSmsApp")).intercept(chain -> {
            if (nativeReady(context, prefs)) return true;
            return chain.proceed();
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
        Class<?> sms = Reflect.type(loader,
            "com.samsung.android.companionapps.message.dbutil.telephony.TelephonyDbSms");
        module.hook(Reflect.method(sms, "getSmsProjection")).intercept(chain ->
            nativeReady(context, prefs) ? NativeAlertPolicy.smsColumns() : chain.proceed());
        var handler = new Handler(Looper.getMainLooper());
        var refresh = (Runnable) () -> WatchModule.safely("refresh watch SMS capability",
            () -> sendDefaults.invoke(instance.invoke(null, context)));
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
