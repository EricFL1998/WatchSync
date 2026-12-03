package io.github.watchsync;

import io.github.watchsync.HealthSamples.Metric;
import io.github.watchsync.HealthSamples.Row;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class HealthCapture {
    static final int PAGE_SIZE = 24;
    private static final long DAY = 86_400;
    private static final int MAX_ROWS = 25_000;
    private final int selected;
    private final long now;
    private final List<Row> rows = new ArrayList<>();
    private final Set<Key> known = new HashSet<>();
    private record Key(Metric metric, long time) { }

    HealthCapture(int selected, long now) {
        this.selected = selected;
        this.now = now;
    }

    boolean append(int cursor, List<Row> page) {
        if (cursor != rows.size() || page.isEmpty() || page.size() > PAGE_SIZE || rows.size() + page.size() > MAX_ROWS) return false;
        Set<Key> next = new HashSet<>();
        for (Row row : page) {
            if (!valid(row)) return false;
            Key key = new Key(row.metric(), row.metric() == Metric.SLEEP ? row.end() : row.time());
            if (known.contains(key) || !next.add(key)) return false;
        }
        known.addAll(next);
        rows.addAll(page);
        return true;
    }

    List<Row> complete(int count) { return count == rows.size() ? List.copyOf(rows) : null; }

    private boolean valid(Row row) {
        if ((selected & row.metric().bit()) == 0 || row.time() < now - 7 * DAY || row.time() <= 0
                || row.end() < row.time() || row.end() > now || row.end() - row.time() > DAY
                || !HealthSamples.validOffset(row.offset()) || !Double.isFinite(row.value())) return false;
        if (row.metric() != Metric.SLEEP && !row.stages().isEmpty()) return false;
        double value = row.value();
        boolean point = row.time() == row.end();
        return switch (row.metric()) {
            case STEPS -> point && row.time() % 60 == 0 && whole(value) && value > 0 && value <= 1_000_000;
            case HEART_RATE -> point && whole(value) && value > 0 && value <= 300;
            case OXYGEN -> point && value >= 1 && value <= 100;
            case SLEEP -> value == 0 && HealthSamples.sleep(row.time(), row.end(), row.offset(), row.stages()) != null;
            case CALORIES -> !point && value > 0 && value <= 20_000;
            case EXERCISE -> !point && whole(value) && switch ((int) value) {
                case 1, 2, 6, 15 -> true;
                default -> false;
            };
        };
    }

    private static boolean whole(double value) { return value == (int) value; }

    static final class Delivery {
        private static final int MAX_SINGLE_RECORD_ATTEMPTS = 3;
        private int cursor;
        private int pageSize = PAGE_SIZE;
        private int attemptsForRecord;
        private int attempt;
        private int written;
        private int failed;

        int cursor() { return cursor; }
        int end(int total) { return Math.min(cursor + pageSize, total); }
        int attempt() { return attempt; }
        int written() { return written; }
        int failed() { return failed; }

        void acknowledge(int total, boolean success, int changed) {
            int end = end(total);
            int length = end - cursor;
            written += Math.max(0, Math.min(length, changed));
            attempt++;
            if (!success && length > 1) {
                pageSize = (length + 1) / 2;
                return;
            }
            if (!success && ++attemptsForRecord < MAX_SINGLE_RECORD_ATTEMPTS) return;
            if (!success) failed++;
            cursor = end;
            pageSize = PAGE_SIZE;
            attemptsForRecord = 0;
        }
    }
}
