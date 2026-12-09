package io.github.watchsync;

import android.Manifest;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import java.util.List;

/** Controls the Samsung plug-in's existing Android Calendar Provider sync. */
final class CalendarBridge {
    private static final String BASE = "com.samsung.android.companionapps.calendar.";

    private static java.lang.reflect.Method repeatAccessor(Class<?> event) {
        for (String name : new String[]{"getIsRepeat", "isRepeat"}) {
            try {
                return Reflect.method(event, name);
            } catch (NoSuchMethodException missing) {
                // 2.2.15 renamed the Kotlin property accessor.
            }
        }
        throw new IllegalStateException("Event repeat accessor unavailable");
    }

    static void install(WatchModule module, ClassLoader loader, Context context, SharedPreferences options)
            throws ReflectiveOperationException {
        Class<?> synchronizer = Reflect.type(loader, BASE + "EventSynchronizer");
        Class<?> packet = Reflect.type(loader, BASE + "common.message.EventMessage");
        Class<?> packageManager = Reflect.type(loader, BASE + "common.CalendarPackageManager");
        var request = Reflect.method(synchronizer, "sendRequestSync");
        var requestNode = Reflect.method(synchronizer, "sendRequestSync", String.class);
        var perform = Reflect.method(synchronizer, "performSync", packet, String.class, boolean.class);
        var update = Reflect.method(synchronizer, "updateEventsFromGear", packet, boolean.class);
        Class<?> event = Reflect.type(loader, BASE + "common.model.Event");
        var reminders = Reflect.method(event, "getReminder");
        var repeat = repeatAccessor(event);
        Class<?> operations = Reflect.type(loader, BASE + "common.CalendarOperationContainer");
        Class<?> currentHelper = Reflect.type(loader, BASE + "common.CalendarProviderOperationHelperV2");
        Class<?> legacyHelper = Reflect.type(loader, BASE + "common.CalendarProviderOperationHelper");
        var saveReminders = Reflect.method(currentHelper, "saveReminderOperations", operations, event);
        var saveLegacyReminders = Reflect.method(legacyHelper, "saveReminderOperations", operations, event);
        var insertLegacy = Reflect.method(legacyHelper, "insertEventOperation", operations, ContentValues.class, long.class, event);
        Object reminderWriter = currentHelper.getConstructor().newInstance();
        var companion = Reflect.field(synchronizer, "Companion").get(null);
        var getInstance = Reflect.method(companion.getClass(), "getInstance", Context.class);
        var newManager = packageManager.getConstructor(Context.class);
        var advertise = Reflect.method(packageManager, "sendCalendarPackageInfo");

        module.hook(saveReminders).intercept(chain ->
            reminders.invoke(chain.getArg(1)) == null ? null : chain.proceed());
        module.hook(saveLegacyReminders).intercept(chain -> {
            Object row = chain.getArg(1);
            // An explicit empty list clears existing reminders. An omitted field preserves them.
            return reminders.invoke(row) instanceof List<?> list && list.isEmpty()
                ? saveReminders.invoke(reminderWriter, chain.getArg(0), row) : chain.proceed();
        });
        // The legacy writer omits the recurrence rule and otherwise creates a one-off copy.
        module.hook(insertLegacy).intercept(chain ->
            Integer.valueOf(0).equals(repeat.invoke(chain.getArg(3))) ? chain.proceed() : null);
        module.hook(request).intercept(chain -> eventsEnabled(options) ? chain.proceed() : null);
        module.hook(requestNode).intercept(chain -> eventsEnabled(options) ? chain.proceed() : null);
        module.hook(perform).intercept(chain -> eventsEnabled(options) ? chain.proceed() : null);
        module.hook(update).intercept(chain -> eventsEnabled(options)
            && Config.enabled(options, Config.EVENT_WRITES, true)
            && context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
                ? chain.proceed() : false);
        var main = new Handler(Looper.getMainLooper());
        Runnable refresh = () -> {
            if (eventsEnabled(options)
                    && context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
                WatchModule.safely("start native calendar sync", () -> {
                    advertise.invoke(newManager.newInstance(context));
                    request.invoke(getInstance.invoke(companion, context));
                });
            }
        };
        module.keepPreferenceListener(options, (preferences, key) -> {
            if (Config.EVENTS.equals(key) || Config.SyncCategory.CALENDAR.key.equals(key)) main.post(refresh);
        });
        main.post(refresh);
    }

    private static boolean eventsEnabled(SharedPreferences options) {
        return Config.enabled(options, Config.EVENTS, true);
    }
}
