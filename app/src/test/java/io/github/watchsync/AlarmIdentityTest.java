package io.github.watchsync;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class AlarmIdentityTest {
    @Test public void replacementRowCanNeverReuseTheOldWatchId() {
        var storage = preferences();
        var original = new AlarmIdentity(storage);
        int id = original.getOrCreate(17, "first");
        assertEquals(id, new AlarmIdentity(storage).getOrCreate(17, "first"));
        original.inserted(17);
        int replacement = original.getOrCreate(17, "first");
        assertNotEquals(id, replacement);
        assertEquals(-1, new AlarmIdentity(storage).phoneId(id));
        assertEquals(17, new AlarmIdentity(storage).phoneId(replacement));
        assertEquals(-1, original.phoneId(AlarmMapping.watchId(17)));
    }

    @Test public void phoneEditRetiresPreviouslyPublishedIdEvenWhenAnEditIsReverted() {
        var storage = preferences();
        var alarms = new AlarmIdentity(storage);
        int first = alarms.getOrCreate(17, "06:30");
        assertFalse(alarms.matches(first, "07:30"));
        int edited = alarms.getOrCreate(17, "07:30");
        assertTrue(alarms.matches(edited, "07:30"));
        int reverted = new AlarmIdentity(storage).getOrCreate(17, "06:30");
        assertNotEquals(first, reverted);
        assertFalse(alarms.matches(first, "06:30"));
        assertFalse(alarms.matches(edited, "07:30"));
        assertEquals(17, alarms.phoneId(reverted));
    }

    private static SharedPreferences preferences() {
        Map<String, Object> stored = new HashMap<>();
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getInt", "getString" -> stored.getOrDefault((String) args[0], args[1]);
                case "edit" -> Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
                    new Class<?>[]{SharedPreferences.Editor.class}, (editor, edit, values) -> switch (edit.getName()) {
                        case "putInt", "putString" -> { stored.put((String) values[0], values[1]); yield editor; }
                        case "remove" -> { stored.remove((String) values[0]); yield editor; }
                        case "commit" -> true;
                        default -> throw new UnsupportedOperationException(edit.getName());
                    });
                default -> throw new UnsupportedOperationException(method.getName());
            });
    }
}
