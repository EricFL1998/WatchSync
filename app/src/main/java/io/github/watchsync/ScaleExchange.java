package io.github.watchsync;

import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/** Bounded local handoff from Xiaomi's scale adapter to Samsung Health's tracker writer. */
final class ScaleExchange {
    static final int WEIGHT = 1;
    static final int COMPOSITION = 2;
    static final int PAGE_SIZE = 16;
    static final int MAX_RECORDS = 256;
    static final long HISTORY_SECONDS = 30 * 86_400L;
    private static final long TTL = 15 * 60_000L;
    private static final int MAX_ATTEMPTS = 5;
    private static final String MASK = "scale_export_mask";
    private final SharedPreferences preferences;
    private final HealthSession session;
    private final Runnable wakeSource, wakeTarget;
    private final Map<String, Entry> pending = new LinkedHashMap<>();
    private final LinkedHashMap<String, ScaleSample> settled = new LinkedHashMap<>();
    private String registry;
    private long generation = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE / 2);
    private long revision;
    private long lastSourceSignal = -1;
    private int added;
    private int conflicts;
    private int failed;
    private int enabledMask;
    private String status = "waiting";
    private record Entry(ScaleSample value, long revision, long expiry, int attempts, long retryAt) { }

    ScaleExchange(SharedPreferences preferences, Runnable wakeSource, Runnable wakeTarget) {
        this.preferences = preferences;
        this.session = new HealthSession(preferences, "scale_approved_pair");
        this.enabledMask = preferences.getInt(MASK, 0);
        this.wakeSource = wakeSource;
        this.wakeTarget = wakeTarget;
    }

    synchronized boolean configure(int selected, boolean authorize, boolean revoke) {
        int mask = (selected & WEIGHT) == 0 ? 0 : selected & (WEIGHT | COMPOSITION);
        if (mask == mask() && !authorize && !revoke) return true;
        var edit = preferences.edit().putInt(MASK, mask);
        if (authorize || revoke) session.editApproval(edit, authorize && !revoke);
        boolean saved = edit.commit();
        if (saved && (authorize || revoke)) session.configureApproval(authorize && !revoke);
        enabledMask = saved ? mask : 0;
        reset();
        if (enabled()) wakeSource.run();
        return saved;
    }

    synchronized void updateSession(boolean reading, String identity, String devices) {
        if (reading && (devices == null || !devices.matches("[0-9a-f]{64}"))) identity = null;
        boolean changed = session.record(reading, identity, SystemClock.elapsedRealtime());
        if (reading && !Objects.equals(registry, devices)) {
            registry = devices;
            changed = true;
        }
        if (changed) {
            reset();
            if (enabled()) wakeSource.run();
        }
    }

    private void reset() {
        generation++;
        pending.clear();
        settled.clear();
        added = 0;
        conflicts = 0;
        failed = 0;
        lastSourceSignal = -1;
        status = "waiting";
    }

    synchronized Bundle sourceOptions(String owner, String devices) {
        if (!session.matches(true, owner, SystemClock.elapsedRealtime()) || !Objects.equals(registry, devices)) {
            return Bundle.EMPTY;
        }
        var result = new Bundle();
        result.putInt("mask", mask());
        result.putLong("generation", generation);
        return result;
    }

    synchronized void offer(Bundle batch) {
        if (!enabled() || batch == null || batch.getLong("generation", -1) != generation) return;
        long elapsed = SystemClock.elapsedRealtime();
        if (!session.matches(true, batch.getString("session"), elapsed)
                || !Objects.equals(registry, batch.getString("registry"))) return;
        long wall = System.currentTimeMillis() / 1000;
        var received = priorInsertions();
        discardExpired(elapsed);
        var values = batch.getParcelableArrayList("page", Bundle.class);
        if (values == null || values.size() > PAGE_SIZE) return;
        boolean changed = false;
        for (Bundle value : values) {
            if (value == null) continue;
            var row = decode(value);
            if (row == null || row.time() < wall - HISTORY_SECONDS || row.time() > wall + 60) continue;
            if ((mask() & COMPOSITION) == 0) row = row.weightOnly();
            var previous = pending.get(row.id());
            if (received.contains(row.id() + ":" + row.time()) || row.equals(settled.get(row.id()))
                    || previous != null && row.equals(previous.value())) continue;
            if (pending.size() >= MAX_RECORDS && previous == null) continue;
            pending.put(row.id(), new Entry(row, ++revision, elapsed + TTL, 0, elapsed));
            changed = true;
        }
        if (changed) {
            status = "pending";
            wakeTarget.run();
        }
    }

    synchronized void sourceChanged() {
        if (enabled()) wakeSource.run();
    }

    synchronized void targetOpened() {
        if (!enabled()) return;
        long now = SystemClock.elapsedRealtime();
        discardExpired(now);
        if (pending.isEmpty() && (lastSourceSignal < 0 || now - lastSourceSignal >= 120_000L)) {
            lastSourceSignal = now;
            wakeSource.run();
        }
    }

    synchronized Bundle pending(String owner) {
        long now = SystemClock.elapsedRealtime();
        discardExpired(now);
        if (!enabled() || !session.matches(false, owner, now)) return Bundle.EMPTY;
        var next = pending.values().stream().filter(entry -> entry.retryAt() <= now).findFirst().orElse(null);
        if (next == null) return Bundle.EMPTY;
        Bundle packet = encode(next.value());
        packet.putLong("generation", generation);
        packet.putLong("revision", next.revision());
        return packet;
    }

    synchronized boolean valid(Bundle packet) {
        if (!enabled() || packet == null || packet.getLong("generation", -1) != generation) return false;
        long now = SystemClock.elapsedRealtime();
        if (!session.matches(false, packet.getString("session"), now)) return false;
        Entry row = pending.get(packet.getString("id"));
        return row != null && row.revision() == packet.getLong("revision", -1) && row.expiry() > now && row.retryAt() <= now;
    }

    synchronized void acknowledge(Bundle packet) {
        if (!valid(packet)) return;
        String disposition = packet.getString("result", "retry");
        String id = packet.getString("id");
        Entry entry = pending.get(id);
        if (!disposition.equals("inserted") && !disposition.equals("reconciled")
                && !disposition.equals("present") && !disposition.equals("conflict")) {
            status = "destination_error";
            int attempts = entry.attempts() + 1;
            if (attempts < MAX_ATTEMPTS) {
                long retryAt = SystemClock.elapsedRealtime() + (1_000L << attempts);
                pending.put(id, new Entry(entry.value(), ++revision, entry.expiry(), attempts, retryAt));
                return;
            }
            failed++;
        }
        ScaleSample done = pending.remove(id).value();
        if (settled.size() >= MAX_RECORDS && !settled.containsKey(id)) settled.remove(settled.keySet().iterator().next());
        settled.put(id, done);
        if (disposition.equals("inserted") || disposition.equals("reconciled")) rememberInsertion(done);
        if (disposition.equals("inserted")) added++;
        if (disposition.equals("conflict")) conflicts++;
        status = pending.isEmpty() ? (failed == 0 ? "written" : "destination_error") : "pending";
    }

    synchronized Bundle status() {
        discardExpired(SystemClock.elapsedRealtime());
        var result = new Bundle();
        long now = SystemClock.elapsedRealtime();
        result.putString("status", enabled() && !session.approves(now) ? session.waiting(now) : status);
        result.putInt("added", added);
        result.putInt("conflicts", conflicts);
        result.putInt("failed", failed);
        return result;
    }

    private void discardExpired(long now) {
        if (pending.values().removeIf(entry -> entry.expiry() <= now) && pending.isEmpty()) status = "waiting";
    }

    private String receiptKey() { return "scale_receipts_" + session.approvedPair(); }

    private java.util.Set<String> priorInsertions() { return preferences.getStringSet(receiptKey(), java.util.Set.of()); }

    private void rememberInsertion(ScaleSample value) {
        var receipts = new HashSet<>(priorInsertions());
        long oldest = System.currentTimeMillis() / 1000 - HISTORY_SECONDS;
        receipts.removeIf(receipt -> receiptTime(receipt) < oldest);
        receipts.add(value.id() + ":" + value.time());
        if (receipts.size() > MAX_RECORDS * 2) {
            String earliest = java.util.Collections.min(receipts, java.util.Comparator.comparingLong(ScaleExchange::receiptTime));
            receipts.remove(earliest);
        }
        preferences.edit().putStringSet(receiptKey(), receipts).apply();
    }

    private static long receiptTime(String receipt) {
        try { return Long.parseLong(receipt.substring(receipt.lastIndexOf(':') + 1)); }
        catch (NumberFormatException invalid) { return 0; }
    }

    synchronized int mask() { return enabledMask; }
    private boolean enabled() { return (mask() & WEIGHT) != 0; }

    static Bundle encode(ScaleSample row) {
        var value = new Bundle();
        value.putString("id", row.id());
        value.putLong("time", row.time());
        value.putInt("offset", row.offset());
        value.putDouble("weight", row.weight());
        if (row.bodyFat() != null) value.putDouble("fat", row.bodyFat());
        if (row.fatMass() != null) value.putDouble("fat_mass", row.fatMass());
        if (row.skeletalMuscle() != null) value.putDouble("muscle", row.skeletalMuscle());
        return value;
    }

    static ScaleSample decode(Bundle value) {
        return ScaleSample.validate(value.getString("id"), value.getLong("time"), value.getInt("offset"),
            value.getDouble("weight", Double.NaN), value.getDouble("fat", Double.NaN),
            value.getDouble("fat_mass", Double.NaN), value.getDouble("muscle", Double.NaN));
    }
}
