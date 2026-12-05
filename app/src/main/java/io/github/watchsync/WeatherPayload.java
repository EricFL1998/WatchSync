package io.github.watchsync;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class WeatherPayload {
    static final int MAX_DATA_BYTES = 90_000;
    private static final long CURRENT_MAX_AGE = 3 * 60 * 60 * 1000L;
    private static final long CLOCK_TOLERANCE = 5 * 60 * 1000L;
    private static final double UNKNOWN_TEMPERATURE = 999;
    private static final String PROVIDER = "Xiaomi Weather";
    private static final String CURRENT_LOCATION = "cityId:current";
    private static final String CITY_PREFIX = "xiaomi:";
    private static final int MAX_LEGACY_JSON = 2_000_000;
    record City(String id, String name, int position, boolean current) { }
    record Snapshot(byte[] data, String fingerprint, boolean hasCurrentLocation) { }
    private record Condition(int code, int dayIcon, int nightIcon, String english, String chinese) { }

    static Snapshot snapshot(List<City> cities, Map<String, String> forecasts, long now, Locale locale) throws IOException {
        if (cities.isEmpty()) return null;
        var weathers = new JSONArray();
        var keys = new HashSet<String>();
        var positions = new HashSet<Integer>();
        var ordered = new ArrayList<>(cities);
        ordered.sort(Comparator.comparingInt(City::position));
        boolean chinese = Locale.CHINESE.getLanguage().equals(locale.getLanguage());
        try {
            for (City city : ordered) {
                if (city.id() == null || city.id().isBlank() || city.name() == null || city.name().isBlank()
                        || city.position() < 0 || !positions.add(city.position())) return null;
                String key = city.current() ? CURRENT_LOCATION : CITY_PREFIX + city.id();
                String forecast = forecasts.get(city.id());
                if (!keys.add(key) || forecast == null) return null;
                JSONObject weather = weather(city, key, new JSONObject(forecast), now, chinese);
                if (weather == null) return null;
                weathers.put(weather);
            }
            var dto = new JSONObject().put("weathers", weathers).put("timeStamp", now);
            var bytes = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(bytes)) {
                gzip.write(dto.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (bytes.size() > MAX_DATA_BYTES) return null;
            String fingerprint = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256")
                .digest(weathers.toString().getBytes(StandardCharsets.UTF_8)));
            return new Snapshot(bytes.toByteArray(), fingerprint, keys.contains(CURRENT_LOCATION));
        } catch (JSONException | DateTimeParseException invalid) {
            return null;
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static boolean isLegacySnapshot(byte[] data) {
        if (data == null || data.length == 0 || data.length > MAX_DATA_BYTES) return false;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(data))) {
            byte[] json = gzip.readNBytes(MAX_LEGACY_JSON + 1);
            if (json.length > MAX_LEGACY_JSON) return false;
            var snapshot = new JSONObject(new String(json, StandardCharsets.UTF_8));
            if (snapshot.has("profile") || snapshot.has("settings") || snapshot.optLong("timeStamp") <= 0) return false;
            var weathers = snapshot.getJSONArray("weathers");
            if (weathers.length() == 0) return false;
            var keys = new HashSet<String>();
            for (int i = 0; i < weathers.length(); i++) {
                var weather = weathers.getJSONObject(i);
                var location = weather.getJSONObject("location");
                String key = location.getString("key");
                String id = location.getString("id");
                if (!PROVIDER.equals(weather.optString("providerName")) || id.isBlank() || !keys.add(key)
                        || (!CURRENT_LOCATION.equals(key) && !key.equals(CITY_PREFIX + id))) return false;
            }
            return true;
        } catch (IOException | JSONException invalid) {
            return false;
        }
    }

    private static JSONObject weather(City city, String key, JSONObject raw, long now, boolean chinese) throws JSONException {
        var current = raw.getJSONObject("current");
        var observed = OffsetDateTime.parse(current.getString("pubTime"));
        long observedAt = millis(observed);
        long update = raw.has("updateTime") ? raw.getLong("updateTime") : observedAt;
        if (!fresh(observedAt, now) || !fresh(update, now)) return null;
        var temperature = current.getJSONObject("temperature");
        double temp = temperature(temperature, temperature.getDouble("value"));
        var daily = raw.getJSONObject("forecastDaily");
        JSONArray sun = daily.optJSONObject("sunRiseSet") == null ? new JSONArray() : values(daily, "sunRiseSet");
        var today = Instant.ofEpochMilli(now).atOffset(observed.getOffset()).toLocalDate();
        var dayForecast = days(daily, sun, update, today, now, chinese);
        var hours = hours(raw.getJSONObject("forecastHourly"), sun, observed, update, now, chinese);
        if (hours.length() == 0 || dayForecast.length() == 0) return null;
        var feels = current.optJSONObject("feelsLike");
        double feelsLike = feels == null ? UNKNOWN_TEMPERATURE : temperature(feels, feels.optDouble("value", UNKNOWN_TEMPERATURE));
        JSONObject currentTime = time(observed, observed, sun, update);
        JSONObject currentDay = dayForecast.getJSONObject(0).getJSONObject("dayCondition");
        var location = new JSONObject().put("key", key).put("id", city.id()).put("cityName", city.name())
            .put("priority", city.position()).put("updateTime", update);
        return new JSONObject().put("location", location).put("providerName", PROVIDER)
            .put("currentObservation", new JSONObject().put("time", currentTime)
                .put("condition", condition(current.getInt("weather"), temp, currentDay.getDouble("maxTemp"),
                    currentDay.getDouble("minTemp"), currentTime.getInt("isDayOrNight") == 1, chinese)
                    .put("feelsLikeTemp", feelsLike)))
            .put("hourlyObservations", hours).put("dailyObservations", dayForecast);
    }

    private static boolean fresh(long timestamp, long now) {
        return timestamp >= now - CURRENT_MAX_AGE && timestamp <= now + CLOCK_TOLERANCE;
    }

    private static JSONArray hours(JSONObject hourly, JSONArray sun, OffsetDateTime observed, long update,
                                   long now, boolean chinese) throws JSONException {
        JSONObject temperature = hourly.getJSONObject("temperature");
        JSONArray temps = temperature.getJSONArray("value");
        JSONArray codes = values(hourly, "weather");
        JSONArray times = values(hourly, "wind");
        var result = new JSONArray();
        if (temps.length() != codes.length() || temps.length() != times.length()) {
            throw new JSONException("Mismatched hourly forecast arrays");
        }
        long previous = Long.MIN_VALUE;
        for (int i = 0; i < temps.length(); i++) {
            var forecast = OffsetDateTime.parse(times.getJSONObject(i).getString("datetime"));
            long at = millis(forecast);
            if (at <= previous) throw new JSONException("Hourly forecasts are not chronological");
            previous = at;
            if (at < now) continue;
            if (result.length() == 0 && at > now + 2 * 60 * 60 * 1000L) return result;
            JSONObject time = time(forecast, observed, sun, update);
            result.put(new JSONObject().put("time", time).put("condition", condition(codes.getInt(i),
                temperature(temperature, temps.getDouble(i)), UNKNOWN_TEMPERATURE, UNKNOWN_TEMPERATURE,
                time.getInt("isDayOrNight") == 1, chinese)));
        }
        return result;
    }

    private static JSONArray days(JSONObject daily, JSONArray sun, long update, LocalDate today,
                                  long now, boolean chinese) throws JSONException {
        var published = OffsetDateTime.parse(daily.getString("pubTime"));
        JSONObject temperature = daily.getJSONObject("temperature");
        JSONArray temps = temperature.getJSONArray("value");
        JSONArray codes = values(daily, "weather");
        var result = new JSONArray();
        if (temps.length() != codes.length()) throw new JSONException("Mismatched daily forecast arrays");
        if (millis(published) < now - 36 * 60 * 60 * 1000L || millis(published) > now + CLOCK_TOLERANCE) return result;
        for (int i = 0; i < temps.length(); i++) {
            var day = published.plusDays(i).withHour(12).withMinute(0).withSecond(0).withNano(0);
            if (day.toLocalDate().isBefore(today)) continue;
            if (result.length() == 0 && !day.toLocalDate().equals(today)) return result;
            JSONObject pair = temps.getJSONObject(i);
            double high = temperature(temperature, pair.getDouble("from"));
            double low = temperature(temperature, pair.getDouble("to"));
            if (low > high) throw new JSONException("Daily forecast minimum exceeds maximum");
            JSONObject weather = codes.getJSONObject(i);
            result.put(new JSONObject().put("time", time(day, published, sun, update))
                .put("dayCondition", condition(weather.getInt("from"), high, high, low, true, chinese))
                .put("nightCondition", condition(weather.getInt("to"), low, high, low, false, chinese)));
        }
        return result;
    }

    private static JSONArray values(JSONObject object, String key) throws JSONException {
        return object.getJSONObject(key).getJSONArray("value");
    }

    private static double temperature(JSONObject temperature, double value) throws JSONException {
        return switch (temperature.getString("unit")) {
            case "℃", "°C", "C" -> value;
            case "℉", "°F", "F" -> value == UNKNOWN_TEMPERATURE ? value : (value - 32) * 5 / 9;
            default -> throw new JSONException("Unsupported temperature unit");
        };
    }

    private static long millis(OffsetDateTime time) {
        return time.toInstant().toEpochMilli();
    }

    private static JSONObject time(OffsetDateTime at, OffsetDateTime published, JSONArray sun, long update)
            throws JSONException {
        String zone = ZoneId.ofOffset("GMT", at.getOffset()).getId();
        var result = new JSONObject().put("epochTime", millis(at)).put("publishTime", millis(published))
            .put("updateTime", update).put("timeZone", zone);
        boolean day = at.getHour() >= 6 && at.getHour() < 18;
        for (int i = 0; i < sun.length(); i++) {
            JSONObject pair = sun.optJSONObject(i);
            if (pair == null) continue;
            var rise = OffsetDateTime.parse(pair.getString("from"));
            if (!rise.toLocalDate().equals(at.toLocalDate())) continue;
            var set = OffsetDateTime.parse(pair.getString("to"));
            day = !at.isBefore(rise) && at.isBefore(set);
            result.put("sunRiseTime", millis(rise)).put("sunSetTime", millis(set));
            break;
        }
        return result.put("isDayOrNight", day ? 1 : 2);
    }

    private static JSONObject condition(int code, double temperature, double high, double low, boolean day, boolean chinese)
            throws JSONException {
        // Samsung's WeatherIconConverter uses its own condition-code table, separate from icon IDs.
        Condition value = switch (code) {
            case 0 -> new Condition(0, 0, 1, day ? "Sunny" : "Clear", "晴");
            case 1 -> new Condition(1, 2, 3, "Partly cloudy", "多云");
            case 2 -> new Condition(2, 4, 4, "Overcast", "阴");
            case 3 -> new Condition(3, 5, 5, "Fog", "雾");
            case 4, 5, 6, 9 -> new Condition(21, 20, 20, "Heavy rain", "强降雨");
            case 7 -> new Condition(8, 9, 9, "Thunderstorm", "雷阵雨");
            case 8 -> new Condition(5, 7, 7, "Showers", "阵雨");
            case 10, 11 -> new Condition(4, 6, 6, "Rain", "雨");
            case 12 -> new Condition(15, 14, 14, "Rain and snow", "雨夹雪");
            case 13, 15 -> new Condition(28, 27, 27, "Heavy snow", "大雪");
            case 14, 17 -> new Condition(11, 11, 11, "Light snow", "小雪");
            case 16 -> new Condition(13, 13, 13, "Snow", "雪");
            case 18, 19, 20, 21, 23 -> new Condition(22, 21, 21, "Dust", "沙尘");
            case 22, 25 -> new Condition(16, 15, 15, "Freezing rain", "冻雨");
            case 24 -> new Condition(3, 5, 5, "Haze", "霾");
            default -> throw new JSONException("Unsupported weather condition");
        };
        return new JSONObject().put("externalCode", code).put("internalCode", value.code())
            .put("iconNum", day ? value.dayIcon() : value.nightIcon())
            .put("weatherText", chinese ? value.chinese() : value.english())
            .put("temp", temperature).put("maxTemp", high).put("minTemp", low);
    }
}
