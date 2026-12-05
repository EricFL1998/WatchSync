package io.github.watchsync;

import android.content.ContentProvider;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

final class XiaomiWeather {
    static final String SOURCE_STATUS = "source_status";
    static final String WAITING_SOURCE = "weather_waiting_source";
    static final String READ_ERROR = "weather_read_error";
    private static final String AUTHORITY = "weather";
    private static final String PROVIDER = "com.miui.weather2.providers.WeatherProvider";
    private static final String READ_SNAPSHOT = BuildConfig.APPLICATION_ID + ".read_xiaomi_weather";
    private static final Uri CITIES = Uri.parse("content://weather/selected_city");
    private static final Uri FORECASTS = Uri.parse("content://weather/raw");
    private static final String[] CITY_COLUMNS = {"posID", "name", "position", "flag"};
    private static final String[] FORECAST_COLUMNS = {"city_id", "data1"};

    static void install(WatchModule module, ClassLoader loader, SharedPreferences options) throws ReflectiveOperationException {
        Class<?> providerClass = Reflect.type(loader, PROVIDER);
        module.hook(Reflect.method(providerClass, "call", String.class, String.class, String.class, Bundle.class))
            .intercept(chain -> {
                if (!providerClass.isInstance(chain.getThisObject()) || !AUTHORITY.equals(chain.getArg(0))
                        || !READ_SNAPSHOT.equals(chain.getArg(1))) return chain.proceed();
                ContentProvider provider = (ContentProvider) chain.getThisObject();
                Context context = provider.getContext();
                String caller = provider.getCallingPackage();
                if (context == null || !BuildConfig.APPLICATION_ID.equals(caller)) {
                    throw new SecurityException("Invalid weather snapshot caller");
                }
                var callerInfo = Config.info(context, caller);
                if (!Config.trustedForSync(callerInfo, BuildConfig.APPLICATION_ID)
                        || callerInfo.applicationInfo == null || callerInfo.applicationInfo.uid != Binder.getCallingUid()) {
                    throw new SecurityException("Untrusted weather snapshot caller");
                }
                var identity = provider.clearCallingIdentity();
                try {
                    if (!Config.trustedForSync(Config.info(context, Config.WEATHER_APP), Config.WEATHER_APP)) {
                        return status(WAITING_SOURCE);
                    }
                    if (!Config.enabled(options, Config.WEATHER, false)) return Bundle.EMPTY;
                    return snapshot(provider);
                } finally {
                    provider.restoreCallingIdentity(identity);
                }
            });
    }

    static Bundle request(Context context) {
        var owner = context.getPackageManager().resolveContentProvider(AUTHORITY, 0);
        if (owner == null || !Config.WEATHER_APP.equals(owner.packageName) || !PROVIDER.equals(owner.name)) {
            return status(WAITING_SOURCE);
        }
        try {
            Bundle response = context.getContentResolver().call(AUTHORITY, READ_SNAPSHOT, null, null);
            return response == null || response.isEmpty() ? status(WAITING_SOURCE) : response;
        } catch (RuntimeException unavailable) {
            return status(READ_ERROR);
        }
    }

    private static Bundle snapshot(ContentProvider provider) {
        try {
            var snapshot = read(provider);
            if (snapshot == null) return status("waiting_forecast");
            Bundle result = new Bundle();
            result.putByteArray("weather_dto", snapshot.data());
            result.putString("fingerprint", snapshot.fingerprint());
            result.putBoolean("current_location", snapshot.hasCurrentLocation());
            return result;
        } catch (IOException | RuntimeException unavailable) {
            return status(READ_ERROR);
        }
    }

    private static Bundle status(String value) {
        Bundle result = new Bundle();
        result.putString(SOURCE_STATUS, value);
        return result;
    }

    private static WeatherPayload.Snapshot read(ContentProvider provider) throws IOException {
        var cities = cities(provider);
        if (cities.isEmpty()) return null;
        var ids = new HashSet<String>();
        for (var city : cities) ids.add(city.id());
        var forecasts = new HashMap<String, String>();
        try (var cursor = provider.query(FORECASTS, FORECAST_COLUMNS, null, null)) {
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
        if (!cities.equals(cities(provider))) return null;
        var locale = provider.getContext().getResources().getConfiguration().getLocales().get(0);
        return WeatherPayload.snapshot(cities, forecasts, System.currentTimeMillis(), locale);
    }

    private static List<WeatherPayload.City> cities(ContentProvider provider) {
        var result = new ArrayList<WeatherPayload.City>();
        try (var cursor = provider.query(CITIES, CITY_COLUMNS, null, null)) {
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
