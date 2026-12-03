package io.github.watchsync;

/** Decisions that let the watch's own apps alert after a Xiaomi mirror is dropped. */
final class NativeAlertPolicy {
    static final String CALENDAR_ALERT = "com.android.calendar.SEND_ALERTINFO_ACTION";
    static final String REMINDER_ALERT = "com.samsung.android.app.reminder.WEAR_DATA_RECEIVED";
    static final String REMINDER_SUBJECT = "notification";
    static final String[] STOCK_SMS_COLUMNS = {"_id", "date", "address", "body"};

    record CalendarAlert(String action, String targetPackage, long eventId, int notificationId, boolean eventAlert) {}
    record TodoAlert(String action, String targetPackage, String subject, String uuid, String title,
                     long notificationTime, int eventStatus) {}

    private NativeAlertPolicy() {}

    /** Only the telephony sync gate is opened. Device-wide spoofing changes SMS columns and send paths. */
    static boolean allowMessageSync(boolean enabled, boolean stockSmsReady) {
        return enabled && stockSmsReady;
    }

    static boolean spoofEntireDevice() {
        return false;
    }

    static String[] smsColumns() {
        return STOCK_SMS_COLUMNS.clone();
    }

    static CalendarAlert calendarAlert(String action, long eventId, int notificationId, boolean eventAlert,
                                       boolean eventsEnabled, boolean calendarReadable) {
        if (!eventsEnabled || !calendarReadable || !CALENDAR_ALERT.equals(action)) return null;
        return new CalendarAlert(action, Config.WATCH, eventId, notificationId, eventAlert);
    }

    static TodoAlert todoAlert(String key, String text, long due, boolean complete, boolean deleted,
                               boolean todosEnabled, long now) {
        if (!todosEnabled || !TodoPolicy.validKey(key)
                || !TodoPolicy.scheduleAlarm(deleted, complete, due, now)
                || Math.abs(due - now) > 90_000) return null;
        String title = text == null ? "" : text;
        return new TodoAlert(REMINDER_ALERT, Config.WATCH, REMINDER_SUBJECT, key, title, due, 1);
    }
}
