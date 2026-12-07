package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SyncAppTrustTest {
    @Test public void routinesHostStatusDistinguishesMissingUnreadableTransportAndReSignedPackages() {
        String watchSyncDebugSigner = "b84531f8dc2246335329e64946d7ce996201fc02bce482b4ef3c32f0951d4b1c";
        assertEquals(Config.RoutinesHostStatus.ABSENT, Config.routinesHostStatus(null));
        assertEquals(Config.RoutinesHostStatus.UNVERIFIED, Config.routinesHostStatus(""));
        assertEquals(Config.RoutinesHostStatus.SIGNATURE_MISMATCH, Config.routinesHostStatus(watchSyncDebugSigner));
        assertEquals(Config.RoutinesHostStatus.SAMSUNG_SIGNED, Config.routinesHostStatus(Config.SAMSUNG_SIGNER));
        assertEquals(Config.RoutinesHostStatus.TRANSPORT_READY,
            Config.routinesHostStatus(watchSyncDebugSigner, watchSyncDebugSigner, true));
        assertEquals(Config.RoutinesHostStatus.SIGNATURE_MISMATCH,
            Config.routinesHostStatus(watchSyncDebugSigner, watchSyncDebugSigner, false));
    }

    @Test public void acceptsOriginalSyncApps() {
        for (String app : new String[]{Config.CLOCK, Config.CAMERA, Config.NOTES_APP,
                Config.RECORDER_APP, Config.XIAOMI_HEALTH}) {
            assertTrue(Config.trustedForSync(app, app, Config.CLOCK_SIGNER));
        }
        assertTrue(Config.trustedForSync(Config.WATCH, Config.WATCH, Config.SAMSUNG_SIGNER));
        assertTrue(Config.trustedForSync(Config.SAMSUNG_HEALTH, Config.SAMSUNG_HEALTH, Config.SAMSUNG_HEALTH_SIGNER));
    }

    @Test public void rejectsWrongPackageEvenIfTheSignerMatches() {
        assertFalse(Config.trustedForSync(Config.NOTES_APP, Config.CLOCK, Config.CLOCK_SIGNER));
        assertFalse(Config.trustedForSync(Config.WATCH, Config.UNIFIED, Config.SAMSUNG_SIGNER));
    }

    @Test public void rejectsUntrustedSignersAndUnknownApps() {
        assertFalse(Config.trustedForSync(Config.SAMSUNG_HEALTH, Config.SAMSUNG_HEALTH, Config.SAMSUNG_SIGNER));
        assertFalse(Config.trustedForSync(Config.CAMERA, Config.CAMERA, ""));
        assertFalse(Config.trustedForSync(Config.WATCH, null, Config.SAMSUNG_SIGNER));
    }

    @Test public void acceptsEverySamsungWatchManagerWithTheSamsungSigner() {
        for (String manager : new String[]{WatchPlugins.WATCH4, WatchPlugins.WATCH5,
                WatchPlugins.WATCH6, WatchPlugins.WATCH7, WatchPlugins.UNIFIED}) {
            assertTrue(Config.trustedForSync(manager, manager, Config.SAMSUNG_SIGNER));
            assertFalse(Config.trustedForSync(manager, manager, Config.CLOCK_SIGNER));
        }
    }

    @Test public void acceptsHyperModesEventsOnlyFromTheOfficialSignedPackage() {
        String app = "io.github.ericfl1998.hypermodes";
        String release = "f6c1718c6a9ecc4a28b7cdad2b54969848d93271fc03a78d5c5721d29cad8791";
        assertTrue(Config.trustedForSync(app, app, release));
        assertFalse(Config.trustedForSync(app, app, Config.SAMSUNG_SIGNER));
        assertFalse(Config.trustedForSync(app, "com.banana.hypermodes", release));
    }

    @Test public void weatherCacheBridgeAcceptsOnlyThePublishedWatchSyncIdentity() {
        String app = "io.github.ericfl1998.watchsync";
        String release = "b84531f8dc2246335329e64946d7ce996201fc02bce482b4ef3c32f0951d4b1c";
        assertTrue(Config.trustedForSync(app, app, release));
        assertFalse(Config.trustedForSync(app, app, Config.SAMSUNG_SIGNER));
        assertFalse(Config.trustedForSync(app, Config.WATCH, release));
    }

    @Test public void acceptsSamsungSignedHealthMonitorAndRejectsResignedBuilds() {
        assertTrue(Config.trustedForSync(Config.SHM, Config.SHM, Config.SAMSUNG_HEALTH_SIGNER));
        assertTrue(Config.trustedForSync(Config.SHM, Config.SHM, Config.SAMSUNG_SIGNER));
        assertFalse(Config.trustedForSync(Config.SHM, Config.SHM, Config.CLOCK_SIGNER));
        assertFalse(Config.trustedForSync(Config.SHM, Config.SHM, ""));
        assertFalse(Config.trustedForSync(Config.SHM, Config.SAMSUNG_HEALTH, Config.SAMSUNG_HEALTH_SIGNER));
    }

    @Test public void acceptsOfficialXiaomiBluetoothSignaturesOnly() {
        assertTrue(Config.trustedForSync(Config.XIAOMI_BLUETOOTH, Config.XIAOMI_BLUETOOTH,
            "9ce631cbfb2d59a596cbe7597f7260f7ffba6cd11ae7a3b7481a254631dcb63c"));
        assertTrue(Config.trustedForSync(Config.XIAOMI_BLUETOOTH, Config.XIAOMI_BLUETOOTH, Config.CLOCK_SIGNER));
        assertTrue(Config.trustedForSync(Config.XIAOMI_BLUETOOTH, Config.XIAOMI_BLUETOOTH,
            "d45f076fe23a1a5b7f486e3ff41547a2023dbfe1fe73353b1e48ebdfed72cc6f"));
        assertFalse(Config.trustedForSync(Config.XIAOMI_BLUETOOTH, Config.XIAOMI_BLUETOOTH, Config.SAMSUNG_SIGNER));
        assertFalse(Config.trustedForSync(Config.XIAOMI_BLUETOOTH, Config.CLOCK, Config.CLOCK_SIGNER));
    }
}
