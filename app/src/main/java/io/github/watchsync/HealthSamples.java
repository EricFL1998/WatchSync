package io.github.watchsync;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

final class HealthSamples {
    static final String XIAOMI_SOURCE = "watchsync.galaxywatch";
    static final int STAGE_LIGHT = 3, STAGE_DEEP = 2, STAGE_REM = 4, STAGE_AWAKE = 5;
    static final int STAGE_UNSPECIFIED_ASLEEP = 0;

    enum Metric {
        STEPS, HEART_RATE, SLEEP, OXYGEN, CALORIES, EXERCISE;
        int bit() { return 1 << ordinal(); }
    }

    record Point(long time, int offset, int value) { }
    record Stage(long start, long end, int type) { }
    record Sleep(int asleep, int light, int deep, int rem, int awake, int wakeCount, List<Stage> stages) { }
    record Row(Metric metric, long time, long end, int offset, double value, List<Stage> stages) { }

    private HealthSamples() { }

    static boolean samsungWatch(String manufacturer, String model) {
        if (manufacturer != null && !manufacturer.isBlank() && !"samsung".equalsIgnoreCase(manufacturer.strip())) return false;
        if (model != null) {
            String name = model.strip().toUpperCase(Locale.ROOT);
            if (name.startsWith("GALAXY WATCH") || name.matches("SM-(R[89][0-9]{2}|L[0-9]{3})[A-Z0-9]*")) return true;
        }
        return manufacturer != null && "samsung".equalsIgnoreCase(manufacturer.strip());
    }

    static int samsungSleepStage(int value) {
        return switch (value) {
            case 40001 -> STAGE_AWAKE;
            case 40002 -> STAGE_LIGHT;
            case 40003 -> STAGE_DEEP;
            case 40004 -> STAGE_REM;
            default -> -1;
        };
    }

    static int samsungExercise(int value) {
        return switch (value) {
            case 1001 -> 2;
            case 1002 -> 1;
            case 11007 -> 6;
            case 13001 -> 15;
            default -> 0;
        };
    }

    static final class StepIntervals {
        private final TreeMap<Long, StepMinute> minutes = new TreeMap<>();

        private record StepMinute(int offset, double[] rates) { }

        void add(long start, long end, int offset, long count) {
            long span = end - start;
            if (start < 0 || span <= 0 || span > 86_400 || count <= 0 || count > 1_000_000) return;
            double rate = (double) count / span;
            for (long minute = Math.floorDiv(start, 60) * 60; minute < end; minute += 60) {
                var bucket = minutes.computeIfAbsent(minute, ignored -> new StepMinute(offset, new double[60]));
                int from = (int) (Math.max(minute, start) - minute);
                int to = (int) (Math.min(minute + 60, end) - minute);
                for (int i = from; i < to; i++) bucket.rates()[i] = Math.max(bucket.rates()[i], rate);
            }
        }

        List<Point> points() {
            var result = new ArrayList<Point>();
            double remainder = 0;
            for (Map.Entry<Long, StepMinute> entry : minutes.entrySet()) {
                StepMinute bucket = entry.getValue();
                for (double rate : bucket.rates()) remainder += rate;
                int steps = (int) Math.floor(remainder + 0.5000001);
                remainder -= steps;
                if (steps > 0) result.add(new Point(entry.getKey(), bucket.offset(), Math.min(steps, 1_000_000)));
            }
            return result;
        }
    }

    static Sleep sleep(long start, long end, int offset, List<Stage> stages) {
        if (start <= 0 || end <= start || end - start > 86_400 || !validOffset(offset) || stages.size() > 256) return null;
        var ordered = new ArrayList<>(new LinkedHashSet<>(stages));
        ordered.sort(Comparator.comparingLong(Stage::start));
        var timeline = new ArrayList<Stage>();
        int asleep = 0, light = 0, deep = 0, rem = 0, awake = 0, wakeCount = 0;
        long previous = start;
        int last = -1;
        for (Stage stage : ordered) {
            if (!validStage(stage.type)) return null;
            long from = Math.max(stage.start, start);
            long until = Math.min(stage.end, end);
            if (until <= from) continue;
            if (from < previous) return null;
            int time = (int) (until - from);
            switch (stage.type) {
                case STAGE_UNSPECIFIED_ASLEEP -> asleep += time;
                case STAGE_LIGHT -> { light += time; asleep += time; }
                case STAGE_DEEP -> { deep += time; asleep += time; }
                case STAGE_REM -> { rem += time; asleep += time; }
                case STAGE_AWAKE -> {
                    awake += time;
                    if (last != STAGE_AWAKE || from != previous) wakeCount++;
                }
                default -> { }
            }
            if (stage.type >= STAGE_DEEP && stage.type <= STAGE_AWAKE) timeline.add(new Stage(from, until, stage.type));
            previous = until;
            last = stage.type;
        }
        return asleep == 0 ? null : new Sleep(asleep, light, deep, rem, awake, wakeCount, List.copyOf(timeline));
    }

    static boolean validStage(long type) {
        return type == STAGE_UNSPECIFIED_ASLEEP || type >= STAGE_DEEP && type <= STAGE_AWAKE;
    }

    static boolean validOffset(int seconds) { return Math.abs((long) seconds) <= 64800; }
}
