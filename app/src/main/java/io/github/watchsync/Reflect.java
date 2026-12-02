package io.github.watchsync;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class Reflect {
    static Class<?> type(ClassLoader loader, String name) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    static Method method(Class<?> type, String name, Class<?>... parameters) throws NoSuchMethodException {
        Class<?> search = type;
        while (search != null) {
            try {
                Method method = search.getDeclaredMethod(name, parameters);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                search = search.getSuperclass();
            }
        }
        return type.getMethod(name, parameters);
    }

    static Field field(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> search = type; search != null; search = search.getSuperclass()) {
            try {
                Field field = search.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // A GMS result may inherit its field from the public client.
            }
        }
        throw new NoSuchFieldException(name);
    }

    static Object get(Object owner, String name) throws ReflectiveOperationException {
        return field(owner.getClass(), name).get(owner);
    }

    static Object invoke(Object owner, String name, Class<?>[] types, Object... args)
            throws ReflectiveOperationException {
        return method(owner.getClass(), name, types).invoke(owner, args);
    }
}
