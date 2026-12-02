package io.github.watchsync;

import static org.junit.Assert.*;
import org.junit.Test;

public class BedtimeScheduleTest {
    @Test public void packsTheNativeSundayFirstWireFormat() {
        assertEquals("7,1,6,", BedtimeSchedule.samsungDays(97));
        assertEquals("1,2,3,4,5,", BedtimeSchedule.samsungDays(31));
        assertEquals("7,1,2,3,4,5,6,", BedtimeSchedule.samsungDays(127));
        assertThrows(IllegalArgumentException.class, () -> BedtimeSchedule.samsungDays(512));
    }

    @Test public void keepsBothTimesLocalForOvernightSchedules() {
        assertEquals(1350, BedtimeSchedule.minuteOfDay(22, 30));
        assertEquals(405, BedtimeSchedule.minuteOfDay(6, 45));
        assertThrows(IllegalArgumentException.class, () -> BedtimeSchedule.minuteOfDay(24, 0));
    }
}
