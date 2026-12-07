package io.github.watchsync;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SyncCategoryTest {
    private final Map<String, Boolean> values = new HashMap<>();
    private final SharedPreferences options = (SharedPreferences) Proxy.newProxyInstance(
        SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
        (proxy, method, args) -> {
            if (!method.getName().equals("getBoolean")) throw new UnsupportedOperationException(method.getName());
            return values.getOrDefault((String) args[0], (Boolean) args[1]);
        });

    @Test public void unsetMastersStartOffEvenWhenSubOptionsWereSaved() {
        values.put(Config.ALARMS, true);
        for (Config.SyncCategory category : Config.SyncCategory.values()) {
            assertFalse(category.enabled(options));
        }
        assertFalse(Config.enabled(options, Config.ALARMS, false));
        assertFalse(Config.enabled(options, Config.EVENTS, true));
        assertFalse(Config.enabled(options, Config.MSG, true));
    }

    @Test public void explicitlyEnabledCategoriesKeepTheirChoices() {
        values.put(Config.SyncCategory.CLOCK.key, true);
        values.put(Config.SyncCategory.CALENDAR.key, true);
        values.put(Config.ALARMS, true);
        assertTrue(Config.enabled(options, Config.ALARMS, false));
        assertFalse(Config.enabled(options, Config.TIMERS, false));
        assertTrue(Config.enabled(options, Config.EVENTS, true));
        assertFalse(Config.enabled(options, Config.MSG, true));
    }

    @Test public void pauseIsScopedAndResumeRestoresSavedChoices() {
        values.put(Config.SMS, true);
        values.put(Config.MSG, false);
        values.put(Config.SyncCategory.MESSAGES.key, false);
        values.put(Config.SyncCategory.CALENDAR.key, true);
        assertFalse(Config.enabled(options, Config.SMS, false));
        assertFalse(Config.enabled(options, Config.MSG, true));
        assertTrue(Config.enabled(options, Config.CALENDAR, true));
        values.put(Config.SyncCategory.MESSAGES.key, true);
        assertTrue(Config.enabled(options, Config.SMS, false));
        assertFalse(Config.enabled(options, Config.MSG, true));
    }

    @Test public void pauseAlsoStopsDefaultOnCalendarRoutes() {
        values.put(Config.SyncCategory.CALENDAR.key, false);
        values.put(Config.SyncCategory.NOTIFICATIONS.key, true);
        values.put(Config.SyncCategory.SYSTEM_APPS.key, true);
        values.put(Config.XIAOMI_BUDS, true);
        assertFalse(Config.enabled(options, Config.EVENTS, true));
        assertFalse(Config.enabled(options, Config.EVENT_WRITES, true));
        assertFalse(Config.enabled(options, Config.CALENDAR, true));
        assertTrue(Config.enabled(options, Config.NOTES, true));
        assertTrue(Config.enabled(options, Config.XIAOMI_BUDS, false));
        values.put(Config.SyncCategory.SYSTEM_APPS.key, false);
        assertFalse(Config.enabled(options, Config.XIAOMI_BUDS, false));
    }
}
