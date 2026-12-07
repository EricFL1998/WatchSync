package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CameraModuleAccessTest {
    private static final class LegacyCamera {
        public Object g2() {
            return "legacy-module";
        }
    }

    private static final class ModernState {
        public Object o = "modern-module";
    }

    private static final class ModernCamera {
        private final ModernState state = new ModernState();

        public ModernState ms() {
            return state;
        }
    }

    @Test public void readsLegacyG2Camera() throws Exception {
        CameraModuleAccess access = new CameraModuleAccess(LegacyCamera.class);
        assertTrue(access.usesLegacy());
        assertEquals("legacy-module", access.get(new LegacyCamera()));
    }

    @Test public void readsModernCameraStateField() throws Exception {
        CameraModuleAccess access = new CameraModuleAccess(ModernCamera.class);
        assertFalse(access.usesLegacy());
        assertEquals("modern-module", access.get(new ModernCamera()));
    }
}
