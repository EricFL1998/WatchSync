package io.github.watchsync;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;
import android.util.SparseBooleanArray;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

final class ExtendUnlockHook {
    private static final String TAG = "WatchSync";
    static final String ACTION_WAKE_TRUST_AGENT = BuildConfig.APPLICATION_ID + ".WAKE_TRUST_AGENT";
    static final String PERMISSION_WAKE = BuildConfig.APPLICATION_ID + ".permission.BRIDGE";
    private static final String GOOGLE_PLAY_SERVICES = "com.google.android.gms";
    private static final String GOOGLE_ENTRY = "com.google.android.gms.trustagent.TrustAgentSearchEntryPointActivity";

    private ExtendUnlockHook() { }

    static void install(WatchModule module, ClassLoader loader, String processName) {
        WatchModule.safely("SystemUI KeyguardUpdateMonitor trust hook", () -> hookTrustState(module, loader));
        if (Config.SYSTEM_UI.equals(processName)) {
            WatchModule.safely("SystemUI Extend Unlock proxy receiver", () -> registerWakeProxy(module));
        }
    }

    private static void hookTrustState(WatchModule module, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> monitor = Reflect.type(loader, "com.android.keyguard.KeyguardUpdateMonitor");
        Method getUserHasTrust = Reflect.method(monitor, "getUserHasTrust", int.class);
        Method isSimPinSecure = Reflect.method(monitor, "isSimPinSecure");
        Method isBiometricAllowed = Reflect.method(monitor, "isUnlockingWithBiometricAllowed", boolean.class);
        Method isDeviceSecure = Reflect.method(KeyguardManager.class, "isDeviceSecure", int.class);
        Method isDeviceLocked = Reflect.method(KeyguardManager.class, "isDeviceLocked", int.class);

        module.hook(getUserHasTrust).intercept(chain -> {
            try {
                int userId = (Integer) chain.getArg(0);
                Object updateMonitor = chain.getThisObject();
                if (updateMonitor == null) return chain.proceed();
                Context context = (Context) Reflect.get(updateMonitor, "mContext");
                if (context == null) return chain.proceed();
                KeyguardManager keyguard = (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
                if (keyguard == null) return chain.proceed();

                boolean simSecure = Boolean.TRUE.equals(isSimPinSecure.invoke(updateMonitor));
                boolean biometricAllowed = Boolean.TRUE.equals(isBiometricAllowed.invoke(updateMonitor, true));
                boolean secure = Boolean.TRUE.equals(isDeviceSecure.invoke(keyguard, userId));
                boolean locked = Boolean.TRUE.equals(isDeviceLocked.invoke(keyguard, userId));
                boolean derivedTrust = secure && !locked;

                Object trustArray = Reflect.get(updateMonitor, "mUserHasTrust");
                if (trustArray instanceof SparseBooleanArray array) {
                    array.put(userId, derivedTrust);
                }
                return !simSecure && derivedTrust && biometricAllowed;
            } catch (Throwable failed) {
                Log.w(TAG, "Extend Unlock trust hook fallback", failed);
                return chain.proceed();
            }
        });
    }

    private static void registerWakeProxy(WatchModule module) throws ReflectiveOperationException {
        AtomicBoolean registered = new AtomicBoolean();
        Method create = Instrumentation.class.getMethod("callApplicationOnCreate", Application.class);
        module.hook(create).intercept(chain -> {
            Object result = chain.proceed();
            Object arg = chain.getArg(0);
            if (arg instanceof Application app && Config.SYSTEM_UI.equals(app.getPackageName())
                    && registered.compareAndSet(false, true)) {
                WatchModule.safely("register SystemUI Extend Unlock receiver", () -> registerReceiver(app));
            }
            return result;
        });
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private static void registerReceiver(Application app) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                try {
                    Intent target = new Intent()
                        .setComponent(new ComponentName(GOOGLE_PLAY_SERVICES, GOOGLE_ENTRY))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(target);
                } catch (Throwable failed) {
                    Log.w(TAG, "SystemUI failed to launch Extend Unlock", failed);
                }
            }
        };
        app.registerReceiver(
            receiver,
            new IntentFilter(ACTION_WAKE_TRUST_AGENT),
            PERMISSION_WAKE,
            null,
            Context.RECEIVER_EXPORTED
        );
    }
}
