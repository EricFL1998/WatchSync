package io.github.watchsync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class WeatherPayloadTest {
    private static final long NOW = Instant.parse("2026-12-02T01:10:00Z").toEpochMilli();
    private static final WeatherPayload.City CURRENT = new WeatherPayload.City("loc", "Test location", 0, true);
    private static final WeatherPayload.City SAVED = new WeatherPayload.City("fav", "Test favorite", 1, false);
    private static final String FORECAST = """
        {"current":{"pubTime":"2026-12-02T09:00:00+08:00","temperature":{"value":"17","unit":"℃"},
                    "feelsLike":{"value":"16","unit":"℃"},"weather":"1"},
         "forecastHourly":{"temperature":{"value":[18,20],"unit":"℃"},"weather":{"value":[1,0]},
                           "wind":{"value":[{"datetime":"2026-12-02T10:00:00+08:00"},
                                               {"datetime":"2026-12-02T11:00:00+08:00"}]}},
         "forecastDaily":{"pubTime":"2026-12-02T08:00:00+08:00",
                          "temperature":{"value":[{"from":"24","to":"15"}],"unit":"℃"},
                          "weather":{"value":[{"from":"1","to":"7"}]},
                          "sunRiseSet":{"value":[{"from":"2026-12-02T06:30:00+08:00","to":"2026-12-02T17:30:00+08:00"}]}}}
        """;

    @Test public void sendsOrderedLocationAndForecastSnapshot() throws Exception {
        var snapshot = snapshot(List.of(SAVED, CURRENT), Map.of("loc", FORECAST, "fav", FORECAST), NOW);
        assertNotNull(snapshot);
        assertTrue(snapshot.hasCurrentLocation());
        assertFalse(snapshot(List.of(SAVED), Map.of("fav", FORECAST), NOW).hasCurrentLocation());
        JSONObject dto = decode(snapshot);
        var weathers = dto.getJSONArray("weathers");
        assertEquals(2, weathers.length());
        var current = weathers.getJSONObject(0);
        var location = current.getJSONObject("location");
        assertEquals("cityId:current", location.getString("key"));
        assertEquals("Test location", location.getString("cityName"));
        assertEquals("xiaomi:fav", weathers.getJSONObject(1).getJSONObject("location").getString("key"));
        assertEquals(17, current.getJSONObject("currentObservation").getJSONObject("condition").getInt("temp"));
        assertEquals(2, current.getJSONArray("hourlyObservations").length());
        var daily = current.getJSONArray("dailyObservations").getJSONObject(0);
        assertEquals(24, daily.getJSONObject("dayCondition").getInt("maxTemp"));
        assertEquals(15, daily.getJSONObject("nightCondition").getInt("minTemp"));
        assertEquals(NOW, dto.getLong("timeStamp"));
        assertEquals(snapshot.fingerprint(), snapshot(List.of(CURRENT, SAVED),
            Map.of("loc", FORECAST, "fav", FORECAST), NOW + 1000).fingerprint());
    }

    @Test public void neverReplacesTheWatchListWithAnIncompleteSnapshot() throws Exception {
        assertNull(snapshot(List.of(), Map.of(), NOW));
        assertNull(snapshot(List.of(CURRENT, SAVED), Map.of("loc", FORECAST), NOW));
        assertNull(snapshot(List.of(CURRENT), Map.of("loc", FORECAST), NOW + 86_400_000));
        assertNull(snapshot(List.of(CURRENT), Map.of("loc", "{}"), NOW));
        assertNull(snapshot(List.of(CURRENT, CURRENT), Map.of("loc", FORECAST), NOW));
    }

    @Test public void keepsWeatherConditionCodesDistinctAndOmitsCoordinates() throws Exception {
        String heavyRain = FORECAST.replace("\"weather\":\"1\"", "\"weather\":\"9\"");
        var weather = decode(snapshot(List.of(CURRENT), Map.of("loc", heavyRain), NOW))
            .getJSONArray("weathers").getJSONObject(0);
        var location = weather.getJSONObject("location");
        assertFalse(location.has("latitude"));
        assertFalse(location.has("longitude"));
        var current = weather.getJSONObject("currentObservation");
        var condition = current.getJSONObject("condition");
        // Samsung uses condition code 21 for heavy rain and icon 20 to display it.
        assertEquals(21, condition.getInt("internalCode"));
        assertEquals(20, condition.getInt("iconNum"));
        assertEquals("Heavy rain", condition.getString("weatherText"));
        assertEquals("GMT+08:00", current.getJSONObject("time").getString("timeZone"));
        assertEquals(24, condition.getInt("maxTemp"));
        assertEquals(15, condition.getInt("minTemp"));
        var localized = decode(WeatherPayload.snapshot(List.of(CURRENT), Map.of("loc", heavyRain), NOW, Locale.CHINA))
            .getJSONArray("weathers").getJSONObject(0).getJSONObject("currentObservation").getJSONObject("condition");
        assertEquals("强降雨", localized.getString("weatherText"));
    }

    @Test public void rejectsStaleObservationsEvenWhenSomeForecastsAreInTheFuture() throws Exception {
        String stale = FORECAST.replace("2026-12-02T09:00:00+08:00", "2026-11-30T09:00:00+08:00");
        assertNull(snapshot(List.of(CURRENT), Map.of("loc", stale), NOW));
        String yesterday = FORECAST.replace("2026-12-02T08:00:00+08:00", "2026-12-01T08:00:00+08:00");
        assertNull(snapshot(List.of(CURRENT), Map.of("loc", yesterday), NOW));
    }

    @Test public void rejectsMismatchedIntervalsAndAmbiguousCityOrder() throws Exception {
        String mismatched = FORECAST.replace("[18,20]", "[18]");
        assertNull(snapshot(List.of(CURRENT), Map.of("loc", mismatched), NOW));
        var duplicatePosition = new WeatherPayload.City("another", "Another city", 0, false);
        assertNull(snapshot(List.of(CURRENT, duplicatePosition),
            Map.of("loc", FORECAST, "another", FORECAST), NOW));
    }

    @Test public void recognizesOnlyTheModulesOwnLegacySnapshotForRemoval() throws Exception {
        var snapshot = snapshot(List.of(CURRENT, SAVED), Map.of("loc", FORECAST, "fav", FORECAST), NOW);
        assertTrue(WeatherPayload.isLegacySnapshot(snapshot.data()));
        JSONObject legacy = decode(snapshot);
        legacy.getJSONArray("weathers").getJSONObject(0).getJSONObject("location")
            .put("latitude", "30").put("longitude", "120");
        assertTrue(WeatherPayload.isLegacySnapshot(gzip(legacy)));
        legacy.getJSONArray("weathers").getJSONObject(1).put("providerName", "Samsung Weather");
        assertFalse(WeatherPayload.isLegacySnapshot(gzip(legacy)));
        assertFalse(WeatherPayload.isLegacySnapshot(new byte[]{1, 2, 3}));
        assertFalse(WeatherPayload.isLegacySnapshot(null));
    }

    private static WeatherPayload.Snapshot snapshot(List<WeatherPayload.City> cities, Map<String, String> forecasts, long now)
            throws Exception {
        return WeatherPayload.snapshot(cities, forecasts, now, Locale.US);
    }

    private static JSONObject decode(WeatherPayload.Snapshot snapshot) throws Exception {
        assertNotNull(snapshot);
        try (var input = new GZIPInputStream(new ByteArrayInputStream(snapshot.data()))) {
            return new JSONObject(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static byte[] gzip(JSONObject json) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            gzip.write(json.toString().getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }
}
