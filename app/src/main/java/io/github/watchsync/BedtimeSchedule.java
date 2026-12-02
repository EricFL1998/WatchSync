package io.github.watchsync;

final class BedtimeSchedule {
    private BedtimeSchedule() {}

    static int minuteOfDay(int hour, int minute) {
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            throw new IllegalArgumentException("Invalid local time");
        }
        return hour * 60 + minute;
    }

    static String samsungDays(int xiaomiDays) {
        if (xiaomiDays < 1 || xiaomiDays > 127) {
            throw new IllegalArgumentException("Expected a weekly repeat mask");
        }
        var result = new StringBuilder();
        if ((xiaomiDays & 64) != 0) result.append("7,");
        for (int day = 0; day < 6; day++) {
            if ((xiaomiDays & (1 << day)) != 0) result.append(day + 1).append(',');
        }
        return result.toString();
    }
}
