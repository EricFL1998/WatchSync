package io.github.watchsync;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.util.AtomicFile;
import android.util.Log;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Persists only the metadata of recordings awaiting import. */
final class RecordingQueue {
    private static final int MAX_ENTRIES = 128;
    private static final long RETENTION_MS = 7 * 86_400_000L;
    private static final Pattern MEDIA_ITEM = Pattern.compile("content://media/external(?:_primary)?/audio/media/[1-9][0-9]*");
    private final AtomicFile file;

    RecordingQueue(Context context) {
        file = new AtomicFile(new File(context.getFilesDir(), "watch-recordings.json"));
    }

    synchronized boolean enqueue(String name, Bundle extras) {
        Pending pending = fromBundle(name, extras);
        if (pending == null) return false;
        try {
            long now = System.currentTimeMillis();
            var entries = load(now);
            String key = pending.entry.sha256();
            if (!entries.containsKey(key) && entries.size() >= MAX_ENTRIES) {
                Log.w("WatchSync", "Xiaomi Recorder import queue is full");
                return false;
            }
            Queued current = entries.get(key);
            if (current == null || !pending.equals(current.pending())) {
                entries.put(key, new Queued(pending, current == null ? now : current.queuedAt()));
                save(entries);
            }
            return true;
        } catch (IOException | JSONException e) {
            Log.w("WatchSync", "Cannot save pending Watch recording");
            return false;
        }
    }

    synchronized Bundle pending() {
        try {
            ArrayList<Bundle> entries = new ArrayList<>();
            for (Queued queued : load(System.currentTimeMillis()).values()) entries.add(queued.pending().toBundle());
            Bundle result = new Bundle();
            result.putParcelableArrayList("entries", entries);
            return result;
        } catch (IOException | JSONException e) {
            Log.w("WatchSync", "Cannot read pending Watch recordings");
            return Bundle.EMPTY;
        }
    }

    synchronized void acknowledge(String name, Bundle extras) {
        Pending pending = fromBundle(name, extras);
        if (pending == null) return;
        try {
            var entries = load(System.currentTimeMillis());
            String key = pending.entry.sha256();
            Queued current = entries.get(key);
            if (current != null && pending.equals(current.pending())) {
                entries.remove(key);
                save(entries);
            }
        } catch (IOException | JSONException e) {
            Log.w("WatchSync", "Cannot acknowledge imported Watch recording");
        }
    }

    static Pending fromBundle(String name, Bundle extras) {
        if (extras == null) return null;
        var entry = RecordingTransfer.entry(name, extras.getLong("size"), extras.getLong("modified"),
            extras.getString("sha256"));
        return entry == null ? null : new Pending(entry, validMediaUri(extras.getString("media")));
    }

    static Uri validMediaUri(String value) {
        return value != null && value.length() < 96 && MEDIA_ITEM.matcher(value).matches() ? Uri.parse(value) : null;
    }

    record Pending(RecordingTransfer.Entry entry, Uri media) {
        Bundle toBundle() {
            Bundle bundle = new Bundle();
            bundle.putString("name", entry.name());
            bundle.putLong("size", entry.size());
            bundle.putLong("modified", entry.modified());
            bundle.putString("sha256", entry.sha256());
            if (media != null) bundle.putString("media", media.toString());
            return bundle;
        }
    }

    private record Queued(Pending pending, long queuedAt) { }

    private Map<String, Queued> load(long now) throws IOException, JSONException {
        Map<String, Queued> entries = new LinkedHashMap<>();
        JSONArray saved;
        try {
            saved = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
        } catch (FileNotFoundException e) {
            if (file.getBaseFile().exists()) throw e;
            return entries;
        }
        boolean changed = false;
        for (int index = 0; index < saved.length(); index++) {
            JSONObject item = saved.getJSONObject(index);
            var entry = RecordingTransfer.entry(item.optString("name"), item.optLong("size"),
                item.optLong("modified"), item.optString("sha256"));
            long queuedAt = item.optLong("queued_at", now);
            if (entry == null || queuedAt <= 0 || now - queuedAt >= RETENTION_MS) {
                changed = true;
                continue;
            }
            if (!item.has("queued_at") || queuedAt > now) {
                queuedAt = now;
                changed = true;
            }
            entries.put(entry.sha256(), new Queued(new Pending(entry, validMediaUri(item.optString("media"))), queuedAt));
        }
        if (changed) save(entries);
        return entries;
    }

    private void save(Map<String, Queued> entries) throws IOException, JSONException {
        JSONArray serialized = new JSONArray();
        for (Queued queued : entries.values()) {
            Pending pending = queued.pending();
            var entry = pending.entry;
            JSONObject row = new JSONObject();
            row.put("name", entry.name());
            row.put("size", entry.size());
            row.put("modified", entry.modified());
            row.put("sha256", entry.sha256());
            row.put("queued_at", queued.queuedAt());
            if (pending.media != null) row.put("media", pending.media.toString());
            serialized.put(row);
        }
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(serialized.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (IOException e) {
            file.failWrite(stream);
            throw e;
        }
    }
}
