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
            case "sim_imsi", "callback_number", "correlation_tag" -> "";
            case "group_id", "hidden", "reserved", "bin_info", "using_mode", "app_id", "secret_mode" -> 0;
            default -> null;
        };
    }

    /** Rewrites Samsung-only SMS/MMS WHERE clauses so Xiaomi's telephony provider can run them. */
    static String sanitizeSmsSelection(String selection) {
        if (selection == null || selection.isEmpty()) return selection;
        String out = selection;
        out = out.replaceAll("(?i)\\(\\s*using_mode\\s*=\\s*0\\s+OR\\s+using_mode\\s+IS\\s+NULL\\s*\\)", "1=1");
        out = out.replaceAll("(?i)\\(\\s*\\(\\s*group_type\\s+is\\s+null\\s+and\\s+type\\s*=\\s*2\\s*\\)\\s+or\\s+group_type\\s*=\\s*2\\s*\\)", "(type = 2)");
        out = out.replaceAll("(?i)\\(\\s*group_id\\s+is\\s+null\\s+or\\s+group_id\\s*<=\\s*0\\s*\\)", "1=1");
        out = out.replaceAll("(?i)\\(\\s*app_id\\s*!=\\s*-?\\d+\\s+AND\\s+app_id\\s*!=\\s*-?\\d+\\s*\\)", "1=1");
        out = out.replaceAll("(?i)\\bapp_id\\s*!=\\s*-?\\d+", "1=1");
        out = out.replaceAll("(?i)\\bdelivery_date\\s+NOT\\s+NULL\\b", "0=1");
        out = out.replaceAll("(?i)\\bhidden\\s*=\\s*0\\b", "1=1");
        out = out.replaceAll("(?i)\\breserved\\s*=\\s*0\\b", "1=1");
        out = out.replaceAll("(?i)\\bbin_info\\s*!=\\s*1\\b", "1=1");
        out = out.replaceAll("(?i)\\bsecret_mode\\s*=\\s*0\\b", "1=1");
        out = out.replaceAll("(?i)\\busing_mode\\s*=\\s*0\\b", "1=1");
        out = out.replaceAll("(?i)\\busing_mode\\s+IS\\s+NULL\\b", "1=1");
        return out;
    }

    private static final String XIAOMI_SIM_SLOT = "sim_id";
    private static final java.util.Set<String> FILLED = java.util.Set.of(
        "sim_imsi", "callback_number", "correlation_tag",
        "group_id", "hidden", "reserved", "bin_info", "using_mode", "app_id", "secret_mode");
}
