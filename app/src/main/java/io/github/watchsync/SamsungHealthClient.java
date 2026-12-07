package io.github.watchsync;

import java.lang.reflect.Method;

final class SamsungHealthClient {
    private static final String READ_RESULT =
        "com.samsung.android.sdk.healthdata.HealthDataResolver$ReadResult";
    private static final String[] CLIENTS = {"y56", "n46"};

    private SamsungHealthClient() { }

    static Method read(ClassLoader loader, Class<?> request) throws Exception {
        ReflectiveOperationException failure = null;
        for (String client : CLIENTS) {
            try {
                return Reflect.method(Reflect.type(loader, client), "f", request, String.class);
            } catch (ReflectiveOperationException unavailable) {
                failure = unavailable;
            }
        }
        throw new NoSuchMethodException("Samsung Health read client unavailable: " + failure);
    }

    static Method insert(ClassLoader loader, Class<?> request) throws Exception {
        ReflectiveOperationException failure = null;
        for (String client : CLIENTS) {
            try {
                return Reflect.method(Reflect.type(loader, client), "e", request);
            } catch (ReflectiveOperationException unavailable) {
                failure = unavailable;
            }
        }
        throw new NoSuchMethodException("Samsung Health insert client unavailable: " + failure);
    }

    static boolean needsStatus(Method read) {
        return !READ_RESULT.equals(read.getReturnType().getName());
    }
}
