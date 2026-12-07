package io.github.watchsync;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** Adds a local status chip to Xiaomi Health's Devices screen. */
final class XiaomiHealthIndicator {
    private static final String HOST = "com.xiaomi.fitness.main.MainActivity";
    private static final String TAB = "com.xiaomi.fitness.main.export.MainTab";
    private final SharedPreferences preferences;
    private final java.util.concurrent.ScheduledExecutorService worker =
        Executors.newSingleThreadScheduledExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ScheduledFuture<?> refresh;
    private Activity owner;
    private TextView indicator;

    private XiaomiHealthIndicator(SharedPreferences preferences) {
        this.preferences = preferences;
    }

    static void install(WatchModule module, ClassLoader loader, SharedPreferences prefs)
            throws ReflectiveOperationException {
        Class<?> activity = Reflect.type(loader, HOST);
        Class<?> tabClass = Reflect.type(loader, TAB);
        int deviceIndex;
        try {
            Object companion = Reflect.field(tabClass, "INSTANCE").get(null);
            deviceIndex = (Integer) Reflect.invoke(companion, "getINDEX_DEVICE", new Class<?>[0]);
        } catch (NoSuchFieldException unavailable) {
            deviceIndex = (Integer) Reflect.method(tabClass, "getINDEX_DEVICE").invoke(null);
        }
        final int tabIndex = deviceIndex;
        var currentTab = Reflect.field(activity, "mCurrentTab");
        var instance = new XiaomiHealthIndicator(prefs);
        module.hook(Reflect.method(activity, "onResume")).intercept(chain -> {
            Object result = chain.proceed();
            Activity host = (Activity) chain.getThisObject();
            instance.resume(host, () -> currentTab.getInt(host) == tabIndex);
            return result;
        });
        module.hook(Reflect.method(activity, "onPause")).intercept(chain -> {
            instance.pause((Activity) chain.getThisObject());
            return chain.proceed();
        });
    }

    private void resume(Activity activity, TabCheck devicesTab) {
        if (owner != null) pause(owner);
        owner = activity;
        refresh = worker.scheduleWithFixedDelay(() -> {
            Bundle info = null;
            if (preferences.getBoolean(Config.XIAOMI_HEALTH_INDICATOR, false)) {
                try { info = SyncProvider.call(activity, "health_connection", null, null); }
                catch (RuntimeException ignored) { }
            }
            Bundle snapshot = info;
            main.post(() -> {
                if (owner != activity) return;
                WatchModule.safely("update Xiaomi Health indicator", () -> {
                    if (snapshot != null && devicesTab.isDevicesTab()) {
                        show(activity, snapshot.getString("label"), snapshot.getBoolean("connected"));
                    } else {
                        hide();
                    }
                });
            });
        }, 0, 4, TimeUnit.SECONDS);
    }

    private void pause(Activity activity) {
        if (owner != activity) return;
        if (refresh != null) refresh.cancel(false);
        refresh = null;
        owner = null;
        hide();
    }

    private void show(Activity activity, String text, boolean connected) {
        if (text == null || text.isEmpty()) {
            hide();
            return;
        }
        if (indicator == null) {
            View view = activity.findViewById(android.R.id.content);
            if (!(view instanceof FrameLayout root)) return;
            indicator = new TextView(activity);
            indicator.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            indicator.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            indicator.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
            indicator.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            indicator.setElevation(dp(activity, 3));
            var location = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            location.setMarginEnd(dp(activity, 12));
            var insets = root.getRootWindowInsets();
            int top = insets == null ? 0 : insets.getInsets(android.view.WindowInsets.Type.statusBars()).top;
            location.topMargin = dp(activity, 8) + top;
            root.addView(indicator, location);
        }
        boolean dark = (activity.getResources().getConfiguration().uiMode
            & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(activity, 32));
        background.setColor(dark ? 0xff272a31 : 0xfff1f3f7);
        indicator.setBackground(background);
        indicator.setTextColor(connected ? (dark ? 0xff8ed5a7 : 0xff14542b) : (dark ? 0xffe4e9ef : 0xff404752));
        if (!text.contentEquals(indicator.getText())) indicator.setText(text);
    }

    private void hide() {
        if (indicator != null && indicator.getParent() instanceof ViewGroup parent) parent.removeView(indicator);
        indicator = null;
    }

    private static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private interface TabCheck {
        boolean isDevicesTab() throws ReflectiveOperationException;
    }
}
