package io.github.watchsync;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

final class DiagnosticLog {
    static final int MAX_ENTRIES = 400;
    static final String CAMERA = "camera";
    static final String HEALTH = "health";
    private static File file;
    private static Context processContext;

    private DiagnosticLog() {}

    static void camera(String event, String detail) {
        write(CAMERA, "info", event, detail, null);
    }

    static void cameraError(String event, Throwable error) {
        write(CAMERA, "error", event, null, error);
    }

    static void health(String event, String detail) {
        write(HEALTH, "info", event, detail, null);
    }

    static void healthError(String event, Throwable error) {
        write(HEALTH, "error", event, null, error);
    }

    static void module(String process, String feature, boolean installed, Throwable error) {
        String category = feature.contains("Health") ? HEALTH : feature.contains("Camera") ? CAMERA : null;
        if (category != null) {
            write(category, installed ? "info" : "error", feature, process, error);
        }
    }

    private static void write(String category, String level, String event, String detail, Throwable error) {
        try {
            JSONObject entry = new JSONObject();
            entry.put("time", System.currentTimeMillis());
            entry.put("category", category);
            entry.put("level", level);
            entry.put("event", event);
            if (detail != null && !detail.isEmpty()) entry.put("detail", redact(detail));
            if (error != null) entry.put("error", redact(error.getClass().getSimpleName()
                + (error.getMessage() == null ? "" : ": " + error.getMessage())));
            if (processContext != null && !BuildConfig.APPLICATION_ID.equals(processContext.getPackageName())) {
                Bundle bridge = new Bundle();
                bridge.putString("entry", entry.toString());
                SyncProvider.call(processContext, "diagnostic_append", null, bridge);
            } else {
                append(file, category, level, event, entry.toString());
            }
        } catch (Exception | LinkageError e) {
            Log.w("WatchSync", "Cannot append diagnostic entry", e);
        }
    }

    static synchronized void init(Context context) {
        if (context == null) return;
        File directory = context.getExternalFilesDir(null);
        if (directory == null) directory = context.getFilesDir();
        file = new File(directory, "diagnostics.jsonl");
        processContext = context.getApplicationContext() == null ? context : context.getApplicationContext();
    }

    static void append(String rawJson) throws JSONException {
        append(file, rawJson);
    }

    static synchronized void append(File target, String rawJson) throws JSONException {
        JSONObject entry = new JSONObject(rawJson);
        String category = entry.optString("category");
        if (!CAMERA.equals(category) && !HEALTH.equals(category)) {
            throw new JSONException("Unknown diagnostic category");
        }
        append(target, category, entry.optString("level"), entry.optString("event"), rawJson);
    }

    static List<JSONObject> recent(String category, int limit) {
        return read(file, category, limit);
    }

    static String exportText(String category) {
        List<JSONObject> entries = recent(category, 0);
        StringBuilder text = new StringBuilder("Watch Sync diagnostics\n");
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);
        for (JSONObject entry : entries) {
            text.append(format.format(new Date(entry.optLong("time")))).append(' ')
                .append(entry.optString("category")).append('/')
                .append(entry.optString("level")).append(' ')
                .append(entry.optString("event"));
            String detail = entry.optString("detail");
            if (!detail.isEmpty()) text.append(" [").append(detail).append(']');
            String error = entry.optString("error");
            if (!error.isEmpty()) text.append(" [").append(error).append(']');
            text.append('\n');
        }
        return text.toString();
    }

    static void clear() {
        clear(file);
    }

    static String redact(String input) {
        if (input == null) return "";
        String result = input.replaceAll("(?i)\\b(?:[0-9A-F]{2}:){5}[0-9A-F]{2}\\b", "00:…:F9");
        result = result.replaceAll("(?i)\\b[0-9a-f]{6,}(?:[-_][0-9a-f]{3,})+\\b", "<node>");
        result = result.replaceAll("(?i)(?:node|watch|peer|device|token|session)[-_][A-Za-z0-9_-]{6,}", "<node>");
        result = result.replaceAll("(?i)((?:node|watch|peer|device|token|session)\\s+)([A-Za-z0-9_-]{2})[A-Za-z0-9_-]{3,}([A-Za-z0-9_-])", "$1$2…$3");
        return result.length() > 700 ? result.substring(0, 700) : result;
    }

    static synchronized void append(File target, String category, String level, String event, String rawJson) {
        if (target == null) return;
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
            List<String> lines = new ArrayList<>();
            if (target.isFile()) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        new FileInputStream(target), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) lines.add(line);
                }
            }
            if (rawJson == null) {
                rawJson = new JSONObject()
                    .put("category", category)
                    .put("level", level)
                    .put("event", event)
                    .toString();
            }
            lines.add(rawJson);
            if (lines.size() > MAX_ENTRIES) lines = new ArrayList<>(lines.subList(lines.size() - MAX_ENTRIES, lines.size()));
            try (BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(target, false), StandardCharsets.UTF_8))) {
                for (String line : lines) writer.write(line + "\n");
            }
        } catch (IOException | JSONException ignored) {
        }
    }

    static synchronized List<JSONObject> read(File target, String category, int limit) {
        ArrayDeque<JSONObject> entries = new ArrayDeque<>();
        if (target == null || !target.isFile()) return new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(target), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                try {
                    JSONObject entry = new JSONObject(line);
                    if (category == null || category.equals(entry.optString("category"))) entries.addLast(entry);
                    int cap = limit > 0 ? limit : MAX_ENTRIES;
                    while (entries.size() > cap) entries.removeFirst();
                } catch (Exception ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return new ArrayList<>(entries);
    }

    static void clear(File target) {
        if (target != null && target.isFile()) target.delete();
    }
}
