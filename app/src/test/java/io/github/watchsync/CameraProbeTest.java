package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CameraProbeTest {
    @Test public void onlyClassifiesKnownControllerCommandsOnStockPath() {
        assertEquals("open", CameraProbe.stage("/camera_controller", "request-camera-start", null));
        assertEquals("shutter", CameraProbe.stage("/camera_controller", "request-take-picture", null));
        assertNull(CameraProbe.stage("/camera_controller/other", "request-take-picture", null));
        assertNull(CameraProbe.stage("/camera_controller", "request-start-recording", null));
        assertNull(CameraProbe.stage("/camera_controller", null, null));
    }

    @Test public void reportsAdvertisedPreviewTransportSeparatelyFromWatchSuccess() {
        String command = "notify-camera-controller-mirroring-type";
        assertEquals("bluetooth", CameraProbe.stage("/camera_controller", command, "bt"));
        assertEquals("wifi", CameraProbe.stage("/camera_controller", command, "wifi"));
        assertNull(CameraProbe.stage("/camera_controller", command, "unexpected"));
        assertNull(CameraProbe.stage("/camera_controller", command, null));
        assertEquals("preview", CameraProbe.stage("/camera_controller", "notify-success-mirroring", null));
    }

    @Test public void aShutterRequestCannotCarryIntoAnotherCameraFocusSession() {
        assertTrue(CameraProbe.freshShutter(2_100_000_000L, 2_000_000_000L, 2_200_000_000L));
        assertFalse(CameraProbe.freshShutter(1_999_999_999L, 2_000_000_000L, 2_200_000_000L));
        assertFalse(CameraProbe.freshShutter(2_100_000_000L, 2_000_000_000L, 3_600_000_001L));
        assertFalse(CameraProbe.freshShutter(2_200_000_001L, 2_000_000_000L, 2_200_000_000L));
        assertFalse(CameraProbe.freshShutter(0L, 0L, 1L));
    }
}
