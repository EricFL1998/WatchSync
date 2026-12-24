package io.github.watchsync;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

/** Suppresses the Galaxy Watch plugin's ID 2102 "allow notification" nag once notification access is granted. */
final class PluginNotificationGuard {
    static final int NAG_NOTIFICATION_ID = 2102;
    private static final String TAG = "WatchSync";
    private static final String SERVICE_HELPER = "com.samsung.android.companionservice.service.ServiceHelper";
    private static final String FOREGROUND_SERVICE = "com.samsung.android.companionservice.service.ForegroundService";
    private static final String NLS_CLASS =
        "com.google.android.libraries.wear.companion.notification.service.CompanionNotificationListenerService";

    private PluginNotificationGuard() { }

    static boolean shouldSuppressNag(boolean nonSamsungHost, boolean notificationAccessGranted) {
        return nonSamsungHost && notificationAccessGranted;
    }

    static boolean hasListenerAccessInSettings(String enabledListeners, String packageName) {
        if (enabledListeners == null || packageName == null || packageName.isEmpty()) return false;
        for (String entry : enabledListeners.split(":")) {
            int slash = entry.indexOf('/');
            if (slash <= 0) continue;
            if (!packageName.equals(entry.substring(0, slash))) continue;
            String cls = entry.substring(slash + 1);
            if (cls.startsWith(".")) cls = packageName + cls;
            if (NLS_CLASS.equals(cls)) return true;
        }
        return false;
    }

    static void install(WatchModule module, Context app, ClassLoader loader) throws ReflectiveOperationException {
        if (!ShmCompat.isNonSamsungHost(Build.MANUFACTURER)) return;
        Class<?> helper = Reflect.type(loader, SERVICE_HELPER);
        Set<Method> hooked = new HashSet<>();
        for (Method method : helper.getDeclaredMethods()) {
            if (method.getParameterCount() != 1 || method.getParameterTypes()[0] != Context.class) continue;
            if (!"showNotification".equals(method.getName()) && !"makeAllowNotification".equals(method.getName())) {
                continue;
            }
            method.setAccessible(true);
            hooked.add(method);
            module.hook(method).intercept(chain -> {
                Context context = chain.getArg(0) instanceof Context ctx ? ctx : app;
                if (shouldSuppressNag(true, hasNotificationAccess(context))) {
                    clearExistingNag(context);
                    DiagnosticLog.camera("notification_nag_suppressed", method.getName() + " skipped, access granted");
                    return null;
                }
                return chain.proceed();
            });
        }
        if (hooked.isEmpty()) Log.w(TAG, "ServiceHelper nag methods were not found");

        for (Method method : NotificationManager.class.getDeclaredMethods()) {
            if (!"notify".equals(method.getName()) || method.getParameterCount() != 2) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params[0] != int.class || params[1] != Notification.class) continue;
            module.hook(method).intercept(chain -> {
                if (chain.getArg(0) instanceof Integer id && id == NAG_NOTIFICATION_ID
                        && shouldSuppressNag(true, hasNotificationAccess(app))) {
                    clearExistingNag(app);
                    return null;
                }
                return chain.proceed();
            });
        }
        clearIfAuthorized(app);
    }

    static void clearIfAuthorized(Context context) {
        if (context == null || !ShmCompat.isNonSamsungHost(Build.MANUFACTURER)) return;
        if (shouldSuppressNag(true, hasNotificationAccess(context))) clearExistingNag(context);
    }

    private static boolean hasNotificationAccess(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null && manager.isNotificationListenerAccessGranted(
                    new ComponentName(context.getPackageName(), NLS_CLASS))) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
            return hasListenerAccessInSettings(enabled, context.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void clearExistingNag(Context context) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.cancel(NAG_NOTIFICATION_ID);
        } catch (Throwable t) {
            Log.w(TAG, "Unable to cancel plugin nag notification", t);
        }
        try {
            Class<?> serviceClass = Class.forName(FOREGROUND_SERVICE, false, context.getClassLoader());
            context.stopService(new Intent(context, serviceClass));
        } catch (Throwable t) {
            Log.w(TAG, "Unable to stop plugin nag foreground service", t);
        }
    }
}
