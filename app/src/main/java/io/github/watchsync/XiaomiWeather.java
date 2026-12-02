package io.github.watchsync;

import android.content.Context;
import android.net.Uri;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

final class XiaomiWeather {
    private static final Uri CITIES = Uri.parse("content://weather/selected_city");
    private static final Uri FORECASTS = Uri.parse("content://weather/raw");
    private static final String[] CITY_COLUMNS = {"posID", "name", "position", "flag"};
    private static final String[] FORECAST_COLUMNS = {"city_id", "data1"};

    static WeatherPayload.Snapshot read(Context context) throws IOException {
        var cities = cities(context);
        if (cities.isEmpty()) return null;
        var ids = new HashSet<String>();
        for (var city : cities) ids.add(city.id());
        var forecasts = new HashMap<String, String>();
        try (var cursor = context.getContentResolver().query(FORECASTS, FORECAST_COLUMNS, null, null, null)) {
            if (cursor == null) return null;
            int idIndex = cursor.getColumnIndexOrThrow("city_id");
            int forecastIndex = cursor.getColumnIndexOrThrow("data1");
            while (cursor.moveToNext()) {
                String id = cursor.getString(idIndex);
                if (!ids.contains(id)) continue;
                String forecast = cursor.getString(forecastIndex);
                if (forecast == null || forecasts.putIfAbsent(id, forecast) != null) return null;
            }
        }
        // The two provider queries are independent. Wait for the next poll when edits overlap them.
        if (!cities.equals(cities(context))) return null;
        var locale = context.getResources().getConfiguration().getLocales().get(0);
        return WeatherPayload.snapshot(cities, forecasts, System.currentTimeMillis(), locale);
    }

    private static List<WeatherPayload.City> cities(Context context) {
        var result = new ArrayList<WeatherPayload.City>();
        try (var cursor = context.getContentResolver().query(CITIES, CITY_COLUMNS, null, null, null)) {
            if (cursor == null) return result;
            int id = cursor.getColumnIndexOrThrow("posID");
            int name = cursor.getColumnIndexOrThrow("name");
            int position = cursor.getColumnIndexOrThrow("position");
            int flag = cursor.getColumnIndexOrThrow("flag");
            while (cursor.moveToNext()) {
                if (cursor.isNull(position) || cursor.isNull(flag)) return List.of();
                int type = cursor.getInt(flag);
                if (type != 0 && type != 1) return List.of();
                result.add(new WeatherPayload.City(cursor.getString(id), cursor.getString(name), cursor.getInt(position),
                    type == 1));
            }
        }
        result.sort(Comparator.comparingInt(WeatherPayload.City::position));
        return result;
    }
}
