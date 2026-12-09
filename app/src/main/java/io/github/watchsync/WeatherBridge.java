package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class WeatherBridge {
    static final String DATA_PATH = "/samsung_weather/data/weather_data";
    static final String ALLOW_SYNC = "allow_xiaomi_weather_watch_sync";
    private static final String MESSAGE_PATH = "/samsung_weather/message/weather_message";
    private static final String CURRENT_LOCATION = "weather_message_add_current_location";
    private static final String SAMSUNG_WEATHER = "com.sec.android.daemonapp";
    private static final String LEGACY_PUBLICATION = "weather_published";
    private static final String REMOTE_OWNER = "weather_remote_owner";
    private static final String QUEUED = "weather_queued";
    private final Context context;
    private final SharedPreferences options;
    private final SharedPreferences ledger;
    private final WearBridge transport;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private volatile boolean started;
    private String publishedForecast;

    WeatherBridge(Context context, SharedPreferences options, WearBridge transport) {
        this.context = context;
        this.options = options;
        this.transport = transport;
        ledger = context.getSharedPreferences("io.github.watchsync.ledger", Context.MODE_PRIVATE);
    }

    void installRequestHook(WatchModule module, ClassLoader loader) throws ReflectiveOperationException {
        if ("samsung".equalsIgnoreCase(Build.MANUFACTURER)) return;
        var viewModel = Reflect.type(loader, "com.samsung.android.companionapps.weather.WeatherDataViewModel");
        var dto = Reflect.type(loader, "com.samsung.android.companionapps.weather.wear.service.model.WearMessageDto");
        var continuation = Reflect.type(loader, "kotlin.coroutines.c");
        var dataType = Reflect.method(dto, "getDataType");
        var value = Reflect.method(dto, "getValue");
        Object unit = kotlinUnit(loader);
        module.hook(Reflect.method(viewModel, "handleWearRequestMessage", dto, String.class, continuation))
            .intercept(chain -> {
                String node = (String) chain.getArg(1);
                Object request = chain.getArg(0);
                if (node == null || node.isBlank() || request == null || hasSamsungWeather()) return chain.proceed();
                String type = (String) dataType.invoke(request);
                boolean current = needsLocationFallback(false, false, type, (String) value.invoke(request));
                boolean manualRefresh = "weather_message_refresh".equals(type);
                boolean refresh = manualRefresh || "weather_message_fetch".equals(type);
                if (!current && !(refresh && enabled())) return chain.proceed();
                worker.execute(() -> WatchModule.safely("reply to watch weather request", () -> {
                    if (!transport.nodes().equals(Set.of(node))) return;
                    if (!enabled() || !publish(node, current, current || manualRefresh)) send(node, "error");
                }));
                return unit;
            });
        var standalone = Reflect.type(loader, "com.samsung.android.companionapps.weather.usecase.SendStandalone");
        module.hook(Reflect.method(standalone, "invoke", continuation)).intercept(chain ->
            enabled() && !hasSamsungWeather() && ledger.contains(REMOTE_OWNER) ? unit : chain.proceed());
    }

    private static Object kotlinUnit(ClassLoader loader) throws ReflectiveOperationException {
        for (String name : new String[]{"kotlin.z", "kotlin.x"}) {
            Class<?> type;
            try {
                type = Reflect.type(loader, name);
            } catch (ClassNotFoundException missing) {
                continue;
            }
            for (java.lang.reflect.Field field : type.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
                if (field.getType() != type) continue;
                field.setAccessible(true);
                Object value = field.get(null);
                if (value != null) return value;
            }
        }
        throw new IllegalStateException("Kotlin Unit instance unavailable");
    }

    static boolean needsLocationFallback(boolean samsungPhone, boolean hasSamsungWeather, String type, String value) {
        return !samsungPhone && !hasSamsungWeather && CURRENT_LOCATION.equals(type) && "".equals(value);
    }

    static String weatherTarget(Set<String> nodes, String owner, String requester) {
        if (nodes.size() != 1) return null;
        String node = nodes.iterator().next();
        return (owner == null || owner.equals(node)) && (requester == null || requester.equals(node)) ? node : null;
    }

    static boolean reportUnchangedForecast(String fingerprint, String previous, boolean force,
                                           java.util.function.Consumer<String> report) {
        if (force || !fingerprint.equals(previous)) return false;
        report.accept(QUEUED);
        return true;
    }

    void start() {
        started = true;
        worker.scheduleWithFixedDelay(this::reconcile, 2, 40, TimeUnit.SECONDS);
    }

    void refresh() {
        if (started) worker.execute(this::reconcile);
    }

    void connectionChanged() {
        if (started) worker.execute(() -> {
            publishedForecast = null;
            reconcile();
        });
    }

    private boolean enabled() {
        return Config.enabled(options, Config.WEATHER, false);
    }

    private boolean hasSamsungWeather() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER) || Config.info(context, SAMSUNG_WEATHER) != null;
    }

    private void reconcile() {
        try {
            if (hasSamsungWeather()) {
                transport.status("weather", "weather_native_phone");
                return;
            }
            if (ledger.getBoolean(LEGACY_PUBLICATION, false)) {
                transport.retireLegacyWeather();
                ledger.edit().remove(LEGACY_PUBLICATION).apply();
            }
            if (!enabled()) {
                stop();
                return;
            }
            publish(null, false, false);
        } catch (Exception e) {
            Log.w("WatchSync", "Xiaomi weather sync unavailable: " + e.getClass().getSimpleName());
            transport.status("weather", "weather_error");
        }
    }

    private boolean publish(String requester, boolean current, boolean force) throws Exception {
        Set<String> nodes = transport.nodes();
        String owner = ledger.getString(REMOTE_OWNER, null);
        String node = weatherTarget(nodes, owner, requester);
        if (node == null) {
            if (owner != null) transport.retireLegacyWeather();
            publishedForecast = null;
            transport.status("weather", "weather_waiting_watch");
            return false;
        }
        Bundle forecast = SyncProvider.call(context, "get_weather", null, null);
        byte[] data = forecast == null ? null : forecast.getByteArray("weather_dto");
        String fingerprint = forecast == null ? null : forecast.getString("fingerprint");
        if (data == null || data.length == 0 || data.length > WeatherPayload.MAX_DATA_BYTES || fingerprint == null
                || (current && !forecast.getBoolean("current_location"))) {
            String source = forecast == null ? null : forecast.getString(XiaomiWeather.SOURCE_STATUS);
            String status = XiaomiWeather.WAITING_SOURCE.equals(source) || XiaomiWeather.READ_ERROR.equals(source)
                || XiaomiWeather.NATIVE_SOURCE_UNSUPPORTED.equals(source) ? source : "waiting_forecast";
            transport.status("weather", status);
            return false;
        }
        if (!enabled() || hasSamsungWeather()) return false;
        if (reportUnchangedForecast(fingerprint, publishedForecast, force, status -> transport.status("weather", status))) return true;
        if (!transport.nodes().equals(Set.of(node))) {
            transport.status("weather", "weather_waiting_watch");
            return false;
        }
        if (owner == null && !rememberOwner(node)) {
            transport.status("weather", "weather_error");
            return false;
        }
        boolean enteringRemote = publishedForecast == null;
        if (enteringRemote) send(node, "remote");
        transport.publishWeather(data);
        publishedForecast = fingerprint;
        if (enteringRemote) {
            worker.schedule(() -> WatchModule.safely("refresh after switching watch weather to remote", () -> {
                if (enabled() && fingerprint.equals(publishedForecast)) publish(node, false, true);
            }), 3, TimeUnit.SECONDS);
        }
        transport.status("weather", QUEUED);
        return true;
    }

    private void stop() throws Exception {
        String owner = ledger.getString(REMOTE_OWNER, null);
        publishedForecast = null;
        if (owner != null) {
            transport.retireLegacyWeather();
            if (!transport.nodes().contains(owner)) {
                transport.status("weather", "weather_restore_pending");
                return;
            }
            send(owner, "standalone");
            ledger.edit().remove(REMOTE_OWNER).apply();
        }
        transport.status("weather", "off");
    }

    @android.annotation.SuppressLint("ApplySharedPref")
    private boolean rememberOwner(String node) {
        return ledger.edit().putString(REMOTE_OWNER, node).commit();
    }

    private void send(String node, String type) throws Exception {
        transport.sendTo(node, MESSAGE_PATH, "{\"msgType\":\"REQUEST\",\"dataType\":\"weather_message_" + type + "\",\"value\":\"\"}");
    }
}
