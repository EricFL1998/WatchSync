package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class WeatherBridge {
    static final String DATA_PATH = "/samsung_weather/data/weather_data";
    private static final String LEGACY_PUBLICATION = "weather_published";
    private final Context context;
    private final SharedPreferences options;
    private final SharedPreferences ledger;
    private final WearBridge transport;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean started;

    WeatherBridge(Context context, SharedPreferences options, WearBridge transport) {
        this.context = context;
        this.options = options;
        this.transport = transport;
        ledger = context.getSharedPreferences("io.github.watchsync.ledger", Context.MODE_PRIVATE);
    }

    void start() {
        started = true;
        worker.scheduleWithFixedDelay(this::reconcile, 2, 40, TimeUnit.SECONDS);
    }

    void refresh() {
        if (started) worker.execute(this::reconcile);
    }

    private void reconcile() {
        boolean legacyCleared = retireLegacyData();
        if (!Config.enabled(options, Config.WEATHER, false)) {
            transport.status("weather", legacyCleared ? "off" : "weather_legacy_pending");
            return;
        }
        try {
            var result = SyncProvider.call(context, "get_weather", null, null);
            boolean ready = result != null && result.getBoolean("ready");
            transport.status("weather", ready ? "weather_preview_ready" : "waiting_forecast");
        } catch (RuntimeException e) {
            Log.w("WatchSync", "Xiaomi weather preview unavailable: " + e.getClass().getSimpleName());
            transport.status("weather", "weather_error");
        }
    }

    private boolean retireLegacyData() {
        if (!ledger.getBoolean(LEGACY_PUBLICATION, false)) return true;
        // A native Samsung Weather sender can also own the local path.
        if (Config.info(context, "com.sec.android.daemonapp") != null) return false;
        try {
            transport.retireLegacyWeather();
            ledger.edit().remove(LEGACY_PUBLICATION).apply();
            return true;
        } catch (Exception e) {
            Log.w("WatchSync", "Legacy Xiaomi weather cleanup pending: " + e.getClass().getSimpleName());
            return false;
        }
    }
}
