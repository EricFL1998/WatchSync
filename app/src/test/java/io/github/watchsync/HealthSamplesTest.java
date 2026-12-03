package io.github.watchsync;

import static org.junit.Assert.*;
import java.util.List;
import org.junit.Test;

public final class HealthSamplesTest {
    @Test public void confirmsSamsungModelOnIdsAlreadyClassifiedAsWatches() {
        assertTrue(HealthSamples.samsungWatch("Samsung", "SM-L310"));
        assertTrue(HealthSamples.samsungWatch(null, "Galaxy Watch7"));
        assertFalse(HealthSamples.samsungWatch(null, "SM-R510"));
        assertFalse(HealthSamples.samsungWatch(null, "SM-S942"));
        assertFalse(HealthSamples.samsungWatch("Other", "Galaxy Watch"));
    }

    @Test public void mapsSamsungStageAndExerciseCodesWithoutInventingTypes() {
        assertEquals(HealthSamples.STAGE_DEEP, HealthSamples.samsungSleepStage(40003));
        assertEquals(-1, HealthSamples.samsungSleepStage(0));
        assertEquals(2, HealthSamples.samsungExercise(1001));
        assertEquals(6, HealthSamples.samsungExercise(11007));
        assertEquals(0, HealthSamples.samsungExercise(18004));
    }

    @Test public void stepCountsRemainStablePerMinuteAndDoNotStackOverlappingCopies() {
        var totals = new HealthSamples.StepIntervals();
        totals.add(120, 240, 0, 71);
        totals.add(120, 240, 0, 71);
        assertEquals(2, totals.points().size());
        assertEquals(71, totals.points().stream().mapToInt(HealthSamples.Point::value).sum());
        totals.add(120, 180, 0, 80);
        assertEquals(116, totals.points().stream().mapToInt(HealthSamples.Point::value).sum());
    }

    @Test public void nonOverlappingIntervalsWithinTheSameMinuteBothContribute() {
        var totals = new HealthSamples.StepIntervals();
        totals.add(120, 150, 0, 10);
        totals.add(150, 180, 0, 20);
        assertEquals(List.of(new HealthSamples.Point(120, 0, 30)), totals.points());
    }

    @Test public void neverFillsUnclassifiedSleepAsLightOrDeep() {
        var sleep = HealthSamples.sleep(600, 1200, 28_800, List.of(
            new HealthSamples.Stage(550, 650, HealthSamples.STAGE_LIGHT),
            new HealthSamples.Stage(650, 800, HealthSamples.STAGE_UNSPECIFIED_ASLEEP),
            new HealthSamples.Stage(850, 1000, HealthSamples.STAGE_DEEP),
            new HealthSamples.Stage(1000, 1050, HealthSamples.STAGE_AWAKE)));
        assertNotNull(sleep);
        assertEquals(350, sleep.asleep());
        assertEquals(50, sleep.light());
        assertEquals(150, sleep.deep());
        assertEquals(50, sleep.awake());
        assertEquals(600, sleep.stages().get(0).start());
        assertEquals(3, sleep.stages().size());
    }

    @Test public void nativeSleepRequiresAsleepEvidenceAndRejectsOverlaps() {
        assertNull(HealthSamples.sleep(600, 1200, 0, List.of()));
        assertNull(HealthSamples.sleep(600, 1200, 0, List.of(new HealthSamples.Stage(600, 1200, HealthSamples.STAGE_AWAKE))));
        assertNull(HealthSamples.sleep(600, 1200, 0, List.of(
            new HealthSamples.Stage(600, 800, HealthSamples.STAGE_LIGHT),
            new HealthSamples.Stage(700, 1200, HealthSamples.STAGE_DEEP))));
    }

    @Test public void repeatedIdenticalStagesDoNotDiscardTheSleepSession() {
        var light = new HealthSamples.Stage(600, 900, HealthSamples.STAGE_LIGHT);
        var deep = new HealthSamples.Stage(900, 1200, HealthSamples.STAGE_DEEP);
        var sleep = HealthSamples.sleep(600, 1200, 0, List.of(light, light, deep));
        assertNotNull(sleep);
        assertEquals(600, sleep.asleep());
        assertEquals(List.of(light, deep), sleep.stages());
    }

    @Test public void rejectsUnknownSleepStagesInsteadOfTreatingThemAsGaps() {
        assertNull(HealthSamples.sleep(600, 1200, 0, List.of(
            new HealthSamples.Stage(600, 900, HealthSamples.STAGE_LIGHT),
            new HealthSamples.Stage(900, 1200, Integer.MIN_VALUE))));
    }
}
