package io.github.watchsync;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.Test;

import static org.junit.Assert.*;

public class ShiftPlanTest {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    @Test public void calendarContainsOnlyScheduledDaysFromTheAnchor() {
        var rows = ShiftPlan.project(LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 2), 8,
            new int[]{1, 0, 3}, new int[]{450, 0, 600}, false, SHANGHAI);
        assertEquals(4, rows.size());
        assertEquals(LocalDate.of(2026, 12, 4), rows.get(0).date());
        assertEquals(LocalDate.of(2026, 12, 6), rows.get(1).date());
        assertEquals(LocalDate.of(2026, 12, 9), rows.get(3).date());
        assertEquals(3, rows.get(1).type());
        assertEquals(Instant.parse("2026-12-04T00:00:00Z").toEpochMilli(), rows.get(0).begin());
        assertTrue(rows.get(0).allDay());
    }

    @Test public void timedAlertFollowsTheLocalDateAcrossDst() {
        var rows = ShiftPlan.project(LocalDate.of(2026, 3, 7), LocalDate.of(2026, 3, 7), 3,
            new int[]{2}, new int[]{450}, true, ZoneId.of("America/New_York"));
        assertFalse(rows.get(0).allDay());
        assertEquals(Instant.parse("2026-03-07T12:30:00Z").toEpochMilli(), rows.get(0).begin());
        assertEquals(Instant.parse("2026-03-08T11:30:00Z").toEpochMilli(), rows.get(1).begin());
        assertEquals(60_000L, rows.get(1).end() - rows.get(1).begin());
    }

    @Test public void absentOrInvalidSourceCannotBeInterpretedAsAnEmptyCalendar() {
        LocalDate today = LocalDate.of(2026, 12, 2);
        assertThrows(IllegalArgumentException.class, () -> ShiftPlan.project(today, today, 2,
            new int[]{1, 2}, new int[]{450}, false, SHANGHAI));
        assertThrows(IllegalArgumentException.class, () -> ShiftPlan.project(today, today, 2,
            new int[]{9}, new int[]{0}, false, SHANGHAI));
        assertTrue(ShiftPlan.project(today, today, 2, new int[]{0}, new int[]{0}, false, SHANGHAI).isEmpty());
    }
}
