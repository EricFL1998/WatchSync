package io.github.watchsync;

import static org.junit.Assert.*;

import java.nio.ByteBuffer;
import java.util.Set;
import org.junit.Test;

public class CameraControllerFixTest {
    private static final String TIMER_CAPABILITY_FOR_TEST = "/w_timer/capability";
    private static final class NamedNodesCapability {
        private final Set<String> nodes;

        NamedNodesCapability(Set<String> nodes) { this.nodes = nodes; }

        public String getName() { return CameraProbe.WATCH_CAPABILITY; }

        public Set<String> j() { return nodes; }
    }

    private static final class RenamedMethodCapability {
        private final Set<String> value;

        RenamedMethodCapability(Set<String> value) { this.value = value; }

        public String getName() { return CameraProbe.WATCH_CAPABILITY; }

        public Set<String> z0() { return value; }
    }

    private static final class SetFieldCapability {
        public final Set<String> b;

        SetFieldCapability(Set<String> value) { this.b = value; }

        public String getName() { return CameraProbe.WATCH_CAPABILITY; }
    }

    @Test public void readsCapabilityNodesFromJAndGenericSetShapes() {
        Set<String> expected = Set.of("watch-node-1");
        assertSame(expected, WearBridge.readCapabilityNodeSet(new NamedNodesCapability(expected)));
        assertSame(expected, WearBridge.readCapabilityNodeSet(new RenamedMethodCapability(expected)));
        assertSame(expected, WearBridge.readCapabilityNodeSet(new SetFieldCapability(expected)));
        assertNull(WearBridge.readCapabilityNodeSet(null));
    }

    @Test public void cameraCapabilityFallsBackToConnectedWatchLikeClockCapabilities() {
        assertTrue(WearBridge.shouldFallbackCapabilityToConnected(CameraProbe.WATCH_CAPABILITY));
        assertTrue(WearBridge.shouldFallbackCapabilityToConnected(WearBridge.ALARM_CAPABILITY));
        assertTrue(WearBridge.shouldFallbackCapabilityToConnected(TIMER_CAPABILITY_FOR_TEST));
        assertFalse(WearBridge.shouldFallbackCapabilityToConnected("unknown_capability"));
    }

    @Test public void interceptsWifiDisplayReceiverAndResumesOnlyWithoutActiveSession() {
        assertTrue(StockWatchCamera.shouldInterceptDisplayReceiver(true));
        assertFalse(StockWatchCamera.shouldInterceptDisplayReceiver(false));

        assertTrue(StockWatchCamera.shouldResumeWithoutSession("notify-camera-controller-app-resumed", false));
        assertFalse(StockWatchCamera.shouldResumeWithoutSession("notify-camera-controller-app-resumed", true));
        assertFalse(StockWatchCamera.shouldResumeWithoutSession("request-camera-start", false));
    }

    @Test public void previewUses30Fps700KbpsTwoSecondKeyframesAndTwoFrameBackpressure() {
        assertEquals(640, CameraPreviewWire.SIZE);
        assertEquals(30, BluetoothCameraPreview.FPS);
        assertEquals(700_000, BluetoothCameraPreview.BIT_RATE);
        assertEquals(2, BluetoothCameraPreview.I_FRAME_INTERVAL_SECONDS);
        assertEquals(0, BluetoothCameraPreview.PRIORITY_REALTIME);
        assertEquals(1, BluetoothCameraPreview.LOW_LATENCY_ENABLED);
        assertEquals(2, BluetoothCameraPreview.WRITE_QUEUE_CAPACITY);

        var queue = new java.util.concurrent.ArrayBlockingQueue<byte[]>(BluetoothCameraPreview.WRITE_QUEUE_CAPACITY);
        byte[] first = new byte[]{1};
        byte[] second = new byte[]{2};
        byte[] third = new byte[]{3};
        assertTrue(queue.offer(first));
        assertTrue(queue.offer(second));
        assertFalse(queue.offer(third));
        assertEquals(2, queue.size());
    }

    @Test public void mergedFramePacketContainsSingleHeaderAndPayload() {
        byte[] h264 = {0, 0, 0, 1, 0x65, 0x33, 0x44};
        byte[] packet = CameraPreviewWire.framePacket(h264, true, 123_456L, 7);
        assertEquals(CameraPreviewWire.HEADER_SIZE + h264.length, packet.length);
        ByteBuffer header = ByteBuffer.wrap(packet, 0, CameraPreviewWire.HEADER_SIZE);
        assertEquals(0x56494444, header.getInt());
        assertEquals(h264.length, header.getInt());
        assertEquals(1, header.getInt());
        assertEquals(123_456L, header.getLong());
        assertEquals(7, header.getInt());
        byte[] tail = new byte[h264.length];
        System.arraycopy(packet, CameraPreviewWire.HEADER_SIZE, tail, 0, tail.length);
        assertArrayEquals(h264, tail);
        assertArrayEquals(CameraPreviewWire.frameHeader(h264, true, 123_456L, 7),
            java.util.Arrays.copyOf(packet, CameraPreviewWire.HEADER_SIZE));
    }

    @Test public void detectsDigitalBlackPreviewAndSortsCandidateAreas() {
        assertEquals(0, BluetoothCameraPreview.maxColorChannel(0xFF000000));
        assertEquals(0, BluetoothCameraPreview.maxColorChannel(0x00000000));
        assertEquals(40, BluetoothCameraPreview.maxColorChannel(0xFF281005));
        assertEquals(255, BluetoothCameraPreview.maxColorChannel(0x0AC800FF));

        assertFalse(BluetoothCameraPreview.isPreviewLumaUsable(0, 0, 576));
        assertFalse(BluetoothCameraPreview.isPreviewLumaUsable(4, 0, 576));
        assertFalse(BluetoothCameraPreview.isPreviewLumaUsable(18, 2, 576));
        assertTrue(BluetoothCameraPreview.isPreviewLumaUsable(40, 120, 576));
        assertTrue(BluetoothCameraPreview.isPreviewLumaUsable(18, 12, 576));
        assertFalse(BluetoothCameraPreview.isPreviewLumaUsable(30, 0, 0));

        assertEquals(640 * 480L, CameraShutterBridge.areaOf(640, 480));
        assertEquals(0L, CameraShutterBridge.areaOf(0, 100));
    }

    @Test public void notificationNagSuppressionRequiresBothNonSamsungAndGrantedAccess() {
        assertTrue(PluginNotificationGuard.shouldSuppressNag(true, true));
        assertFalse(PluginNotificationGuard.shouldSuppressNag(true, false));
        assertFalse(PluginNotificationGuard.shouldSuppressNag(false, true));
        assertFalse(PluginNotificationGuard.shouldSuppressNag(false, false));
        assertEquals(2102, PluginNotificationGuard.NAG_NOTIFICATION_ID);
    }

    @Test public void parsesEnabledNotificationListenerComponents() {
        String pkg = "com.samsung.wearable.watch7plugin";
        String listener = pkg + "/com.google.android.libraries.wear.companion.notification.service.CompanionNotificationListenerService";
        assertTrue(PluginNotificationGuard.hasListenerAccessInSettings(
            "com.other.app/com.other.app.Listener:" + listener, pkg));
        assertFalse(PluginNotificationGuard.hasListenerAccessInSettings(listener, "com.other.app"));
        assertFalse(PluginNotificationGuard.hasListenerAccessInSettings(
            pkg + "/com.example.OtherListener", pkg));
        assertFalse(PluginNotificationGuard.hasListenerAccessInSettings(null, pkg));
        assertFalse(PluginNotificationGuard.hasListenerAccessInSettings("", pkg));
    }
}
