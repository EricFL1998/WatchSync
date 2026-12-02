package io.github.watchsync;

import static org.junit.Assert.*;
import org.junit.Test;

public class CameraShutterSlotTest {
    @Test public void missingCameraObserverDoesNotBlockTheNextFreshRequest() {
        var slot = new CameraShutterSlot();
        assertTrue(slot.offer(2_000_000_000L, 0, 2_000_000_000L));
        assertFalse(slot.offer(2_500_000_000L, 4, 2_500_000_000L));
        assertTrue(slot.offer(4_000_000_000L, 4, 4_010_000_000L));
        assertEquals(new CameraShutterSlot.Request(4_000_000_000L, 4), slot.take(4_020_000_000L));
        assertNull(slot.take(4_020_000_000L));
    }

    @Test public void expiryAndCancellationCannotConsumeAnUnrelatedRequest() {
        var slot = new CameraShutterSlot();
        assertTrue(slot.offer(2_000_000_000L, 5, 2_000_000_000L));
        slot.cancel(4);
        assertEquals(5, slot.take(2_100_000_000L).session());
        assertTrue(slot.offer(3_000_000_000L, 5, 3_000_000_000L));
        slot.cancel(5);
        assertNull(slot.take(3_100_000_000L));
        assertTrue(slot.offer(4_000_000_000L, 0, 4_000_000_000L));
        assertNull(slot.take(5_500_000_001L));
    }
}
