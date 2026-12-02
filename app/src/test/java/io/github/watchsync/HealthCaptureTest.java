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
}
