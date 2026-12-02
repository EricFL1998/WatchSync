package io.github.watchsync;

import android.app.AlarmManager;
import android.app.AutomaticZenRule;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.service.notification.Condition;

final class PhoneDnd {
    private static final Uri CONDITION = Uri.parse("condition://" + BuildConfig.APPLICATION_ID + "/watch-dnd");
    private static final String RULE_KEY = "watch_dnd_rule";
    private static final String END_KEY = "watch_dnd_end";
    private static final String DURATION_KEY = "watch_dnd_duration";
    private static final long MAX_END_DISTANCE_MS = 7 * 86_400_000L;

    static synchronized Bundle read(Context context) {
        var settings = settings(context);
        long end = settings.getLong(END_KEY, 0);
        if (end > 0 && end <= System.currentTimeMillis()) {
            apply(context, false);
            end = 0;
        }
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        Bundle result = new Bundle();
        result.putBoolean("access", notifications.isNotificationPolicyAccessGranted());
        result.putInt("filter", notifications.getCurrentInterruptionFilter());
        if (end > 0) {
            result.putLong("end_at_ms", end);
            result.putInt("duration_minutes", settings.getInt(DURATION_KEY, 0));
        }
        return result;
    }

    static void apply(Context context, boolean enabled) {
        apply(context, enabled, 0, 0);
    }

    static synchronized void apply(Context context, boolean enabled, long end, int duration) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        var settings = settings(context);
        long now = System.currentTimeMillis();
        if (enabled && (end < 0 || end > now + MAX_END_DISTANCE_MS || end == 0 && duration > 0)) return;
        if (enabled && end > 0 && end <= now) return;
        if (enabled && !settings.getBoolean("allow_watch_dnd", false)) return;
        if (!notifications.isNotificationPolicyAccessGranted()) {
            if (!enabled) schedule(context, 0);
            return;
        }
        String id = settings.getString(RULE_KEY, null);
        if (id != null && notifications.getAutomaticZenRule(id) == null) id = null;
        if (id == null && enabled) {
            AutomaticZenRule rule = new AutomaticZenRule(context.getString(R.string.watch_dnd_rule), null,
                new android.content.ComponentName(context, MainActivity.class), CONDITION, null,
                NotificationManager.INTERRUPTION_FILTER_PRIORITY, true);
            id = notifications.addAutomaticZenRule(rule);
            if (!settings.edit().putString(RULE_KEY, id).commit()) return;
        }
        long expiry = enabled ? end : 0;
        if (expiry > 0) {
            if (!settings.edit().putLong(END_KEY, expiry).putInt(DURATION_KEY, Math.max(0, duration)).commit()) return;
            schedule(context, expiry);
        }
        if (id != null) {
            notifications.setAutomaticZenRuleState(id, new Condition(CONDITION,
                context.getString(R.string.watch_dnd_rule), enabled ? Condition.STATE_TRUE : Condition.STATE_FALSE));
        }
        if (expiry == 0) {
            settings.edit().remove(END_KEY).remove(DURATION_KEY).apply();
            schedule(context, 0);
        }
    }

    static synchronized void restoreDeadline(Context context) {
        long end = settings(context).getLong(END_KEY, 0);
        if (end <= 0) return;
        long now = System.currentTimeMillis();
        if (end <= now || end > now + MAX_END_DISTANCE_MS) apply(context, false);
        else schedule(context, end);
    }

    private static SharedPreferences settings(Context context) {
        return context.getSharedPreferences("bridge_state", Context.MODE_PRIVATE);
    }

    private static void schedule(Context context, long end) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        PendingIntent expiry = PendingIntent.getBroadcast(context, 0,
            new Intent(context, DndExpiryReceiver.class), PendingIntent.FLAG_IMMUTABLE);
        if (end > 0) alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, end, expiry);
        else alarms.cancel(expiry);
    }
}
