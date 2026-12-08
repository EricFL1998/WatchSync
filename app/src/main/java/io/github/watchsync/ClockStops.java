package io.github.watchsync;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Journals alert deliveries and their outstanding stops on the plugin's Clock worker. */
final class ClockStops {
    private static final long STOP_TTL_MS = 600_000;

    record Delivery(long session, long stamp, int alarmId, Set<String> recipients) {
        boolean acceptsTimerAction(String peer, long echoedTime, long now) {
            return stamp > 0 && echoedTime == stamp && now >= stamp && now - stamp < 60_000
                && recipients.contains(peer);
        }

        boolean acceptsAlarmAction(String peer, long now) {
            return stamp > 0 && now >= stamp && now - stamp < STOP_TTL_MS
                && recipients.contains(peer);
        }
    }
    private record Stop(String peer, String path, String payload, long expires, long session, int alarmId) { }
    interface Sender { void send(String peer, String path, String payload) throws Exception; }

    private final Map<String, Delivery> active = new HashMap<>();
    private final Set<Stop> queued = new LinkedHashSet<>();
    private final Predicate<String> persist;

    ClockStops(String saved, Predicate<String> persist) {
        this.persist = persist;
        if (saved.isEmpty()) return;
        try {
            JSONObject state = new JSONObject(saved);
            JSONArray deliveries = state.getJSONArray("active");
            for (int i = 0; i < deliveries.length(); i++) {
                JSONObject item = deliveries.getJSONObject(i);
                JSONArray recipients = item.getJSONArray("recipients");
                Set<String> peers = new LinkedHashSet<>();
                for (int peer = 0; peer < recipients.length(); peer++) peers.add(recipients.getString(peer));
                active.put(item.getString("path"), new Delivery(item.getLong("session"), item.getLong("stamp"),
                    item.getInt("id"), Set.copyOf(peers)));
            }
            JSONArray stops = state.getJSONArray("queued");
            for (int i = 0; i < stops.length(); i++) {
                JSONObject item = stops.getJSONObject(i);
                queued.add(new Stop(item.getString("peer"), item.getString("path"), item.getString("payload"),
                    item.getLong("expires"), item.optLong("session", 0L), item.optInt("id", -1)));
            }
        } catch (JSONException invalid) {
            active.clear();
            queued.clear();
        }
    }

    Delivery delivery(String path) { return active.get(path); }

    boolean recordRecipient(String path, long session, long stamp, int alarmId, String peer) {
        if (blocks(peer, path, session, alarmId)) return false;
        Delivery previous = active.get(path);
        if (previous != null && previous.session() != session) return false;
        Set<String> recipients = new LinkedHashSet<>();
        if (previous != null) recipients.addAll(previous.recipients());
        if (!recipients.add(peer)) return false;
        active.put(path, new Delivery(session, stamp, alarmId, Set.copyOf(recipients)));
        if (save()) return true;
        if (previous == null) active.remove(path);
        else active.put(path, previous);
        return false;
    }

    boolean stop(String path, String payload, long now) {
        Delivery previous = active.remove(path);
        if (previous == null) return true;
        Set<Stop> added = new LinkedHashSet<>();
        for (String peer : previous.recipients()) {
            Stop stop = new Stop(peer, path, payload, now + STOP_TTL_MS,
                previous.session(), previous.alarmId());
            if (queued.add(stop)) added.add(stop);
        }
        if (save()) return true;
        queued.removeAll(added);
        active.put(path, previous);
        return false;
    }

    boolean pending(String peer, String path) {
        return queued.stream().anyMatch(item -> item.peer().equals(peer) && item.path().equals(path));
    }

    boolean blocks(String peer, String path, long session, int alarmId) {
        return queued.stream().anyMatch(item -> item.peer().equals(peer) && item.path().equals(path)
            && item.session() == session && item.alarmId() == alarmId);
    }

    boolean isEmpty() { return queued.isEmpty(); }

    void flush(Set<String> connected, long now, Sender sender) {
        for (Stop item : Set.copyOf(queued)) {
            if (item.expires() > now) {
                if (!connected.contains(item.peer())) continue;
                try {
                    sender.send(item.peer(), item.path(), item.payload());
                } catch (Exception unavailable) {
                    continue;
                }
            }
            queued.remove(item);
            if (!save()) queued.add(item);
        }
    }

    private boolean save() {
        try {
            JSONArray deliveries = new JSONArray();
            for (var entry : active.entrySet()) {
                Delivery item = entry.getValue();
                deliveries.put(new JSONObject().put("path", entry.getKey()).put("session", item.session())
                    .put("stamp", item.stamp()).put("id", item.alarmId()).put("recipients", new JSONArray(item.recipients())));
            }
            JSONArray stops = new JSONArray();
            for (Stop item : queued) {
                stops.put(new JSONObject().put("peer", item.peer()).put("path", item.path())
                    .put("payload", item.payload()).put("expires", item.expires())
                    .put("session", item.session()).put("id", item.alarmId()));
            }
            return persist.test(new JSONObject().put("active", deliveries).put("queued", stops).toString());
        } catch (JSONException invalid) {
            return false;
        }
    }
}
