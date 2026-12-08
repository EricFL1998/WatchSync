package io.github.watchsync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.*;

public class ClockStopsTest {
    @Test public void offlineAndFailedDeliveryRemainPendingUntilSent() throws Exception {
        String[] disk = {""};
        ClockStops stops = new ClockStops(disk[0], value -> { disk[0] = value; return true; });
        assertTrue(stops.recordRecipient("/timer", 7L, 10L, -1, "a"));
        assertTrue(stops.recordRecipient("/timer", 7L, 10L, -1, "b"));
        stops = new ClockStops(disk[0], value -> { disk[0] = value; return true; });
        assertEquals(Set.of("a", "b"), stops.delivery("/timer").recipients());
        assertTrue(stops.stop("/timer", "stopped", 100L));
        var actual = new ArrayList<String>();
        stops.flush(Set.of("a"), 110L, (peer, path, payload) -> actual.add(peer));
        assertFalse(stops.pending("a", "/timer"));
        assertTrue(stops.pending("b", "/timer"));
        stops = new ClockStops(disk[0], value -> { disk[0] = value; return true; });
        assertNull(stops.delivery("/timer"));
        stops.flush(Set.of("b"), 120L, (peer, path, payload) -> { throw new IOException("simulated"); });
        assertTrue(stops.pending("b", "/timer"));
        stops.flush(Set.of("b"), 130L, (peer, path, payload) -> actual.add(peer));
        assertFalse(stops.pending("b", "/timer"));
        assertEquals(java.util.List.of("a", "b"), actual);
    }

    @Test public void olderStopOnlyBlocksTheSameAlarmSession() {
        ClockStops stops = new ClockStops("", value -> true);
        assertTrue(stops.recordRecipient("/alarm", 10L, 20L, 100, "watch"));
        assertTrue(stops.stop("/alarm", "stopped", 100L));
        assertFalse(stops.recordRecipient("/alarm", 10L, 21L, 100, "watch"));
        assertTrue(stops.recordRecipient("/alarm", 11L, 21L, 101, "watch"));
        assertTrue(stops.pending("watch", "/alarm"));
        stops.flush(Set.of("watch"), Long.MAX_VALUE, (peer, path, payload) -> fail("expired stop sent"));
        assertFalse(stops.pending("watch", "/alarm"));
    }

    @Test public void timerActionRequiresTheRecipientsEchoOfThisAlert() {
        var delivery = new ClockStops.Delivery(11L, 200L, -1, Set.of("watch"));
        assertFalse(delivery.acceptsTimerAction("watch", 100L, 300L));
        assertFalse(delivery.acceptsTimerAction("another watch", 200L, 300L));
        assertFalse(delivery.acceptsTimerAction("watch", 200L, 190L));
        assertFalse(delivery.acceptsTimerAction("watch", 200L, 60_200L));
        assertTrue(delivery.acceptsTimerAction("watch", 200L, 300L));
    }

    @Test public void alarmActionRequiresTheActiveRecipientWithinAlertWindow() {
        var delivery = new ClockStops.Delivery(12L, 200L, WearBridge.WAKE_ID, Set.of("watch"));
        assertFalse(delivery.acceptsAlarmAction("another watch", 300L));
        assertFalse(delivery.acceptsAlarmAction("watch", 199L));
        assertFalse(delivery.acceptsAlarmAction("watch", 600_200L));
        assertTrue(delivery.acceptsAlarmAction("watch", 300L));
    }
}
