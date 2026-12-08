package io.github.watchsync;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Older Xiaomi camera builds expose the active module through an obfuscated getter. */
final class CameraModuleAccess {
    private final Method legacy;
    private final Method state;
    private final Field active;

    CameraModuleAccess(Class<?> camera) {
        legacy = optional(camera, "g2");
        Method holder = legacy == null ? optional(camera, "ms") : null;
        state = holder;
        active = holder == null ? null : optionalField(holder.getReturnType(), "o");
    }

    Object get(Object camera) throws ReflectiveOperationException {
        if (legacy != null) return legacy.invoke(camera);
        if (state == null || active == null) return null;
        Object holder = state.invoke(camera);
        return holder == null ? null : active.get(holder);
    }

    boolean usesLegacy() {
        return legacy != null;
    }

    boolean available() {
        return legacy != null || (state != null && active != null);
    }

    private static Method optional(Class<?> type, String name) {
        try {
            Method method = Reflect.method(type, name);
            return method.getParameterCount() == 0 ? method : null;
        } catch (NoSuchMethodException unavailable) {
            return null;
        }
    }

    private static Field optionalField(Class<?> type, String name) {
        try {
            return Reflect.field(type, name);
        } catch (NoSuchFieldException unavailable) {
            return null;
        }
    }
}
