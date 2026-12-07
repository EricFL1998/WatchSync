package io.github.watchsync;

import static org.junit.Assert.*;
import java.util.Set;
import org.junit.Test;

public class PairingPolicyTest {
    @Test public void recognizesFutureNumberedManagersWithoutTrustingClones() {
        assertEquals(PairingPolicy.Role.MANAGER, PairingPolicy.role("com.samsung.wearable.watch10plugin"));
        assertEquals(PairingPolicy.Role.MANAGER, PairingPolicy.role(Config.UNIFIED));
        assertTrue(PairingPolicy.signerAllowed("com.samsung.wearable.watch10plugin", Config.SAMSUNG_SIGNER));
        assertFalse(PairingPolicy.signerAllowed("com.samsung.wearable.watch10plugin", Config.CLOCK_SIGNER));
        assertFalse(PairingPolicy.signerAllowed("com.samsung.wearable.watch7plugin.fake", Config.SAMSUNG_SIGNER));
    }

    @Test public void keepsCompanionAccessWithinTheAllowlist() {
        var selection = Set.of(PairingPolicy.Access.SMS);
        assertTrue(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.READ_SMS", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.RECEIVE_SMS", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.HEALTH, "android.permission.READ_SMS", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.WRITE_SECURE_SETTINGS", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.health.READ_HEART_RATE", selection));
        assertTrue(PairingPolicy.signerAllowed(PairingPolicy.WEAR_CN, PairingPolicy.GOOGLE_SIGNER));
        assertFalse(PairingPolicy.signerAllowed(PairingPolicy.WEAR_CN, Config.SAMSUNG_SIGNER));
        assertTrue(PairingPolicy.signerAllowed(Config.SAMSUNG_HEALTH, Config.SAMSUNG_HEALTH_SIGNER));
        assertFalse(PairingPolicy.signerAllowed(Config.WATCH, Config.SAMSUNG_HEALTH_SIGNER));
    }

    @Test public void keepsOptionalPermissionsOffWithoutTheirSyncFeatures() {
        var manager = PairingPolicy.Role.MANAGER;
        assertTrue(PairingPolicy.permissionAllowed(manager, "android.permission.BLUETOOTH_CONNECT", Set.of()));
        assertFalse(PairingPolicy.permissionAllowed(manager, "android.permission.READ_SMS", Set.of()));
        assertFalse(PairingPolicy.permissionAllowed(manager, "android.permission.READ_MEDIA_AUDIO", Set.of()));
        assertFalse(PairingPolicy.permissionAllowed(manager, "android.permission.ACCESS_BACKGROUND_LOCATION", Set.of()));
        assertFalse(PairingPolicy.permissionAllowed(manager, "android.permission.READ_CONTACTS", Set.of()));
    }

    @Test public void limitsOptionalPermissionsToTheSelectedRoleAndDirection() {
        var selection = Set.of(PairingPolicy.Access.CALENDAR_READ, PairingPolicy.Access.RECORDINGS);
        assertTrue(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.READ_CALENDAR", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.WRITE_CALENDAR", selection));
        assertTrue(PairingPolicy.permissionAllowed(PairingPolicy.Role.MANAGER, "android.permission.READ_MEDIA_AUDIO", selection));
        assertFalse(PairingPolicy.permissionAllowed(PairingPolicy.Role.WEAR_OS, "android.permission.READ_MEDIA_AUDIO", selection));
    }

    @Test public void nativePolicyRespectsEveryExistingVendorChoice() {
        assertTrue(PairingPolicy.mayApplyNativePolicy(-1, "miuiAuto"));
        assertFalse(PairingPolicy.mayApplyNativePolicy(7, "miuiAuto"));
        assertFalse(PairingPolicy.mayApplyNativePolicy(7, "restrictBg"));
        assertFalse(PairingPolicy.mayApplyNativePolicy(-1, null));
    }

    @Test public void autoEnablesWearableSimPatchWhenHostPreparedAndUnconfigured() {
        assertTrue(PairingPolicy.shouldAutoEnableWearableSimPatch(Set.of(PairingPolicy.HOST), false));
        assertFalse(PairingPolicy.shouldAutoEnableWearableSimPatch(Set.of(PairingPolicy.HOST), true));
        assertFalse(PairingPolicy.shouldAutoEnableWearableSimPatch(Set.of(Config.WATCH), false));
        assertFalse(PairingPolicy.shouldAutoEnableWearableSimPatch(Set.of(), false));
    }

    @Test public void pairingRootHelperPreparesMainLooperOnlyWhenMissing() {
        int[] calls = {0};
        PairingRootMain.ensureMainLooper(() -> null, () -> calls[0]++);
        assertEquals(1, calls[0]);

        PairingRootMain.ensureMainLooper(Object::new, () -> calls[0]++);
        assertEquals(1, calls[0]);
    }

    @Test public void includesSamsungHealthMonitorAndRequestsBackgroundPermissions() {
        assertEquals(PairingPolicy.Role.HEALTH, PairingPolicy.role(Config.SHM));
        assertTrue(PairingPolicy.signerAllowed(Config.SHM, Config.SAMSUNG_HEALTH_SIGNER));
        assertTrue(PairingPolicy.signerAllowed(Config.SHM, Config.SAMSUNG_SIGNER));
        assertFalse(PairingPolicy.signerAllowed(Config.SHM, Config.CLOCK_SIGNER));
        assertTrue(PairingRootMain.miuiBackgroundPermissionFields().contains("PERM_ID_AUTOSTART"));
        assertTrue(PairingRootMain.miuiBackgroundPermissionFields().contains("PERM_ID_BACKGROUND_START_ACTIVITY"));
        assertTrue(PairingRootMain.miuiBackgroundPermissionFields().contains("PERM_ID_SHOW_WHEN_LOCKED"));
        assertTrue(PairingRootMain.miuiBackgroundPermissionFields().contains("PERM_ID_SYSTEMALERT"));
        assertTrue(PairingRootMain.miuiBackgroundLaunchAppOps().contains("10021"));
        assertTrue(PairingRootMain.miuiBackgroundLaunchAppOps().contains("10020"));
    }

    @Test public void exposesWatchToPhoneJumpDomainsAndBackgroundLaunchRoles() {
        assertEquals(java.util.List.of("shealth.samsung.com"), PairingPolicy.appLinkDomains(Config.SAMSUNG_HEALTH));
        assertEquals(java.util.List.of("shealthmonitor.samsung.com"), PairingPolicy.appLinkDomains(Config.SHM));
        assertTrue(PairingPolicy.appLinkDomains(Config.WATCH).isEmpty());
        assertTrue(PairingPolicy.appLinkDomains(null).isEmpty());

        assertTrue(PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.Role.MANAGER));
        assertTrue(PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.Role.WEAR_OS));
        assertTrue(PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.Role.WEARABLE));
        assertTrue(PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.Role.HEALTH));
        assertFalse(PairingPolicy.needsBackgroundLaunchAccess(PairingPolicy.Role.OTHER));

        assertEquals("READ_RESTRICTED_MESSAGES", PairingRootMain.RESTRICTED_MESSAGES_OP);
        assertTrue(PairingRootMain.shouldAllowRestrictedSmsOp(Set.of(PairingPolicy.Access.SMS), true));
        assertFalse(PairingRootMain.shouldAllowRestrictedSmsOp(Set.of(PairingPolicy.Access.SMS), false));
        assertFalse(PairingRootMain.shouldAllowRestrictedSmsOp(Set.of(PairingPolicy.Access.DND), true));
        assertFalse(PairingRootMain.shouldAllowRestrictedSmsOp(null, true));
    }
}
