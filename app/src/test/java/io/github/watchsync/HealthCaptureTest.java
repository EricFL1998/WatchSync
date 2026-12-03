package io.github.watchsync;

import static org.junit.Assert.*;
import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import java.util.List;
import org.junit.Test;

public class HealthCaptureTest {
    private static final long NOW = 1_800_000_000;
    private static final Row HEART = new Row(Metric.HEART_RATE, NOW - 30, NOW - 30, 0, 67, List.of());
    private static final Row OXYGEN = new Row(Metric.OXYGEN, NOW - 20, NOW - 20, 0, 98, List.of());

    @Test public void publishesACompletedInOrderSnapshotForSelectedMetrics() {
        var capture = new HealthCapture(Metric.HEART_RATE.bit(), NOW);
        assertTrue(capture.append(0, List.of(HEART)));
        assertFalse(capture.append(2, List.of(HEART)));
        assertNull(capture.complete(2));
        assertEquals(List.of(HEART), capture.complete(1));
    }

    @Test public void invalidChunkNeverPartiallyAdvancesTheCapture() {
        var capture = new HealthCapture(Metric.HEART_RATE.bit(), NOW);
        assertFalse(capture.append(0, List.of(HEART, OXYGEN)));
        assertEquals(List.of(), capture.complete(0));
        assertTrue(capture.append(0, List.of(HEART)));
        var repeat = new Row(Metric.HEART_RATE, HEART.time(), HEART.end(), 0, 91, List.of());
        assertFalse(capture.append(1, List.of(repeat)));
        assertEquals(List.of(HEART), capture.complete(1));
    }

    @Test public void rejectsInvalidMeasurementsAndTimes() {
        var capture = new HealthCapture(Metric.HEART_RATE.bit(), NOW);
        var invalid = new Row(Metric.HEART_RATE, NOW - 10, NOW - 10, 0, Double.NaN, List.of());
        var stale = new Row(Metric.HEART_RATE, NOW - 8 * 86_400, NOW - 8 * 86_400, 0, 67, List.of());
        assertFalse(capture.append(0, List.of(invalid)));
        assertFalse(capture.append(0, List.of(stale)));
        assertTrue(capture.append(0, List.of(HEART)));
    }

    @Test public void failedRecordsDoNotBlockLaterPages() {
        var delivery = new HealthCapture.Delivery();
        assertEquals(4, delivery.end(4));
        delivery.acknowledge(4, false, 0);
        assertEquals(2, delivery.end(4));
        delivery.acknowledge(4, false, 0);
        assertEquals(1, delivery.end(4));

        delivery.acknowledge(4, false, 0);
        delivery.acknowledge(4, false, 0);
        assertEquals(0, delivery.cursor());
        delivery.acknowledge(4, false, 0);
        assertEquals(1, delivery.cursor());
        assertEquals(1, delivery.failed());
        assertEquals(4, delivery.end(4));

        delivery.acknowledge(4, true, 3);
        assertEquals(4, delivery.cursor());
        assertEquals(3, delivery.written());
    }

    @Test public void countsSuccessfulWritesBeforeAPageFailure() {
        var delivery = new HealthCapture.Delivery();
        delivery.acknowledge(4, false, 1);
        delivery.acknowledge(4, true, 1);
        delivery.acknowledge(4, true, 2);
        assertEquals(4, delivery.cursor());
        assertEquals(4, delivery.written());
        assertEquals(0, delivery.failed());
    }
}
