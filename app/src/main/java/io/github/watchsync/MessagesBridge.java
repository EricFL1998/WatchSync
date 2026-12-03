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
