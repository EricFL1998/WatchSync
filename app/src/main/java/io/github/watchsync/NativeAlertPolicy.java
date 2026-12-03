package io.github.watchsync;

/** Limits the native SMS route to the stock message provider. */
final class NativeAlertPolicy {
    static final String[] STOCK_SMS_COLUMNS = {"_id", "date", "address", "body"};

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

    /** Columns the Xiaomi SMS provider can answer. Samsung-only names are filled in afterwards. */
    static String[] queryColumns(String[] asked) {
        if (asked == null) return new String[0];
        var columns = new java.util.ArrayList<String>();
        for (String name : asked) {
            if (name == null || FILLED.contains(name)) continue;
            if ("sim_slot".equals(name)) columns.add(XIAOMI_SIM_SLOT);
            else columns.add(name);
        }
        return columns.toArray(String[]::new);
    }

    static int slotIndex(long subscriptionId, java.util.function.IntUnaryOperator lookup) {
        if (subscriptionId < 0 || subscriptionId >= Integer.MAX_VALUE) return 0;
        try {
            return Math.max(0, lookup.applyAsInt((int) subscriptionId));
        } catch (RuntimeException unavailable) {
            return 0;
        }
    }

    static Object virtualValue(String name, int slot) {
        return switch (name) {
            case "sim_slot" -> slot;
            case "sim_imsi", "callback_number" -> "";
            case "group_id", "hidden" -> 0;
            default -> null;
        };
    }

    private static final String XIAOMI_SIM_SLOT = "sim_id";
    private static final java.util.Set<String> FILLED = java.util.Set.of(
        "sim_imsi", "callback_number", "group_id", "hidden");
}
