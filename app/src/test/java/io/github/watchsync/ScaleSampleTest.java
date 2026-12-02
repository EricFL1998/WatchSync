package io.github.watchsync;

import static org.junit.Assert.*;
import org.junit.Test;

public class ScaleSampleTest {
    @Test public void receiptKeyIsStableAcrossCorrectionsAndDoesNotExposeSource() {
        String first = ScaleSample.receiptId("trusted-device-a", 1_800_000_000L);
        assertEquals(first, ScaleSample.receiptId("trusted-device-a", 1_800_000_000L));
        assertFalse(first.contains("trusted-device-a"));
        assertNotEquals(first, ScaleSample.receiptId("trusted-device-b", 1_800_000_000L));
        assertNotEquals(first, ScaleSample.receiptId("trusted-device-a", 1_800_000_001L));
    }

    @Test public void validatesWeightAndDropsUnavailableOptionalFields() {
        assertNull(ScaleSample.create("scale-a", 1_800_000_000L, 28_800, Double.NaN, 20, 15, 30));
        assertNull(ScaleSample.create("scale-a", 1_800_000_000L, 64_800, 70, 20, 15, 30));
        var sample = ScaleSample.create("scale-a", 1_800_000_000L, 28_800, 72.55, -1, Double.POSITIVE_INFINITY, -1);
        assertNotNull(sample);
        assertEquals(72.55, sample.weight(), 0.00001);
        assertNull(sample.bodyFat());
        assertNull(sample.fatMass());
    }

    @Test public void retainsActualCompositionValuesOnlyWhenSelected() {
        var sample = ScaleSample.create("scale-a", 1_800_000_000L, 28_800, 72.55, 22.3, 16.18, 27.13);
        assertEquals(22.3, sample.bodyFat(), 0.00001);
        assertEquals(16.18, sample.fatMass(), 0.00001);
        assertEquals(27.13, sample.skeletalMuscle(), 0.00001);
        assertNull(sample.weightOnly().bodyFat());
        assertNull(sample.weightOnly().fatMass());
        assertNull(sample.weightOnly().skeletalMuscle());
        assertEquals(sample.id(), sample.weightOnly().id());
    }

    @Test public void doesNotExportBridgeWritesOrValuesOutsideTheNativeTracker() {
        long time = 1_800_000_000L;
        assertNull(ScaleSample.create(HealthSamples.XIAOMI_SOURCE, time, 0, 72, 20, 16, 30));
        assertNull(ScaleSample.validate("untrusted-provenance", time, 0, 72, 20, 16, 30));
        var sample = ScaleSample.create("scale-a", time, 0, 72, 61, 1, 73);
        assertNotNull(sample);
        assertNull(sample.bodyFat());
        assertNull(sample.fatMass());
        assertNull(sample.skeletalMuscle());
    }
}
