package io.github.watchsync;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

final class ShiftPlan {
    record Entry(LocalDate date, int type, long begin, long end, boolean allDay) {}

    private ShiftPlan() {}

    static List<Entry> project(LocalDate anchor, LocalDate today, int horizon, int[] types,
                               int[] minutes, boolean alerts, ZoneId zone) {
        if (types.length < 1 || types.length > 60 || minutes.length != types.length
                || horizon < 1 || horizon > 90) throw new IllegalArgumentException("Invalid shift cycle");
        for (int i = 0; i < types.length; i++) {
            if (types[i] < 0 || types[i] > 3 || minutes[i] < 0 || minutes[i] >= 1_440) {
                throw new IllegalArgumentException("Invalid shift day");
            }
        }
        ArrayList<Entry> rows = new ArrayList<>();
        for (int i = 0; i < horizon; i++) {
            LocalDate day = today.plusDays(i);
            long days = ChronoUnit.DAYS.between(anchor, day);
            if (days < 0) continue;
            int slot = (int) (days % types.length);
            if (types[slot] == 0) continue;
            long begin;
            long end;
            if (alerts) {
                begin = day.atTime(minutes[slot] / 60, minutes[slot] % 60)
                    .atZone(zone).toInstant().toEpochMilli();
                end = begin + 60_000;
            } else {
                begin = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
                end = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
            }
            rows.add(new Entry(day, types[slot], begin, end, !alerts));
        }
        return rows;
    }
}
