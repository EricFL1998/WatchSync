package io.github.watchsync;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SyncAppTrustTest {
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
        assertFalse(Config.trustedForSync(Config.UNIFIED, Config.UNIFIED, Config.SAMSUNG_SIGNER));
    }
}
