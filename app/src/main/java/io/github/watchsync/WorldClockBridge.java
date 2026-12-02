package io.github.watchsync;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONArray;

final class WorldClockBridge {
    static final Uri CITIES = Uri.parse("content://com.android.deskclock/worldclock");
    private static final Map<String, Integer> CITY_IDS = loadIds();

    static boolean isReady() { return !CITY_IDS.isEmpty(); }

    static JSONArray snapshot(ContentResolver resolver) {
        if (!isReady()) throw new IllegalStateException("Missing world clock city map");
        JSONArray ids = new JSONArray();
        try (Cursor cursor = resolver.query(CITIES, new String[]{"cityid_new"}, null, null, "_id ASC")) {
            if (cursor == null) throw new IllegalStateException("No world clock cursor");
            while (cursor.moveToNext()) {
                Integer id = CITY_IDS.get(cursor.getString(0));
                if (id != null) ids.put(id);
            }
        }
        return ids;
    }

    static String encode(String json, long now) throws Exception {
        JSONArray ids = new JSONArray(json);
        var encoded = new StringBuilder();
        for (int i = 0; i < ids.length(); i++) {
            encoded.append(ids.getInt(i)).append('#').append(now + i).append(',');
        }
        return encoded.toString();
    }

    private static Map<String, Integer> loadIds() {
        Map<String, Integer> ids = new HashMap<>();
        try (var stream = WorldClockBridge.class.getResourceAsStream("/watchsync/world-clock-ids.csv")) {
            if (stream == null) return Map.of();
            try (var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.US_ASCII))) {
                for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                    String[] entry = line.split(",", 2);
                    ids.put(entry[0], Integer.parseInt(entry[1]));
                }
            }
        } catch (Exception e) { return Map.of(); }
        return Map.copyOf(ids);
    }
}
