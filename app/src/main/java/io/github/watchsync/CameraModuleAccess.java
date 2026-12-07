package io.github.watchsync;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class CameraModuleAccess {
    private final Method legacy;
    private final Method state;
    private final Field active;

    CameraModuleAccess(Class<?> camera) throws NoSuchMethodException, NoSuchFieldException {
        Method legacyMethod = null;
        Method stateMethod = null;
        Field activeField = null;
        try {
            legacyMethod = Reflect.method(camera, "g2");
        } catch (NoSuchMethodException unavailable) {
            stateMethod = Reflect.method(camera, "ms");
            activeField = Reflect.field(stateMethod.getReturnType(), "o");
        }
        legacy = legacyMethod;
        state = stateMethod;
        active = activeField;
    }

    Object get(Object camera) throws ReflectiveOperationException {
        if (legacy != null) return legacy.invoke(camera);
        Object holder = state.invoke(camera);
        return holder == null ? null : active.get(holder);
    }

    boolean usesLegacy() {
        return legacy != null;
    }
}
