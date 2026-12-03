package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

public class SamsungHealthBridgeTest {
    @SuppressWarnings("unused")
    private static final class FakePolicyManager {
        void validateCallerSignature(String pkg) { }
        void validateCallerSignature(String pkg, String caller) { }
        boolean isPermitted(String pkg, String type, int op, boolean write) { return false; }
        Boolean isPermitted(String pkg, String type) { return Boolean.FALSE; }
        String isPermitted(int nonBooleanOverload) { return ""; }
        private boolean hasPermission(String pkg) { return false; }
        boolean isPreGrantedApp(String pkg) { return false; }
        boolean isPermittedForDevMode(String pkg, String type, boolean write) { return false; }
    }

    @SuppressWarnings("unused")
    private static final class FakePermissionManager {
        boolean isPermitted(String pkg) { return false; }
        boolean isPermissionRegistered(String pkg, String key) { return false; }
    }

    @Test public void discoversAllMatchingOverloadsAndFiltersBooleanTargets() {
        assertEquals(2, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "validateCallerSignature", false).size());
        assertEquals(2, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "isPermitted", true).size());
        assertEquals(3, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "isPermitted", false).size());
        assertEquals(1, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "hasPermission", true).size());
        assertEquals(1, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "isPreGrantedApp", true).size());
        assertEquals(1, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "isPermittedForDevMode", true).size());
        assertEquals(1, SamsungHealthBridge.findOverloads(FakePermissionManager.class, "isPermitted", true).size());
        assertEquals(1, SamsungHealthBridge.findOverloads(FakePermissionManager.class, "isPermissionRegistered", true).size());
        assertEquals(0, SamsungHealthBridge.findOverloads(FakePolicyManager.class, "missingMethod", true).size());
        assertEquals(0, SamsungHealthBridge.findOverloads(null, "isPermitted", true).size());
    }

    @Test public void defaultsDisabledWhenPreferencesUnavailable() {
        assertFalse(SamsungHealthBridge.isEnabled(null));
    }

    @Test public void doesNotHookIsPreGrantedAppSoPermissionTogglesPersist() {
        assertFalse(SamsungHealthBridge.POLICY_BOOLEAN_METHODS.contains("isPreGrantedApp"));
    }
}
