package io.github.watchsync;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

final class SuperIslandModel {
    static final String HOST_PACKAGE = "com.samsung.android.app.sreminder";
    private static final String LIVE_UPDATE_PREFIX = "/live_update/stream_item";
    private static final int STYLE_PROGRESS = 10;
    private static final long MIN_WATCH_CHRONOMETER_MS = 90_000L;
    private static final int MAX_TICKER_CAPSULE_LEN = 32;

    static final class Content {
        final String title;
        final String body;
        final String capsule;
        final Integer progress;
        final int progressMax;
        final boolean indeterminate;
        final Long timerWhen;
        final long when;
        final boolean showWhen;
        final boolean chronometer;
        final boolean countDown;
        final String subText;

        Content(String title, String body, String capsule, Integer progress, int progressMax,
                boolean indeterminate, Long timerWhen, long when, boolean showWhen,
                boolean chronometer, boolean countDown, String subText) {
            this.title = title;
            this.body = body;
            this.capsule = capsule;
            this.progress = progress;
            this.progressMax = progressMax;
            this.indeterminate = indeterminate;
            this.timerWhen = timerWhen;
            this.when = when;
            this.showWhen = showWhen;
            this.chronometer = chronometer;
            this.countDown = countDown;
            this.subText = subText;
        }
    }

    private SuperIslandModel() { }

    static boolean shouldBridge(boolean enabled, boolean isFocusFlag, boolean hasFocusRv,
            String focusParam, String category, boolean groupSummary, String pkg) {
        if (!enabled || groupSummary) return false;
        if ("call".equals(category) || "transport".equals(category)
                || "com.android.incallui".equals(pkg)
                || "com.google.android.dialer".equals(pkg) || "com.samsung.android.incallui".equals(pkg)) {
            return false;
        }
        return isFocusFlag || hasFocusRv || (focusParam != null && !focusParam.trim().isEmpty());
    }

    static boolean isCancelled(String paramJson) {
        JSONObject root = parseObject(paramJson);
        if (root == null) return false;
        if (root.optBoolean("cancel", false)) return true;
        JSONObject v2 = root.optJSONObject("param_v2");
        if (v2 != null && v2.optBoolean("cancel", false)) return true;
        JSONObject v3 = root.optJSONObject("param_v3");
        return v3 != null && v3.optBoolean("cancel", false);
    }

    static boolean isIslandDismissed(String paramJson) {
        JSONObject root = parseObject(paramJson);
        if (root == null) return false;
        JSONObject island = paramIslandOf(root);
        return island != null && island.optBoolean("dismissIsland", false);
    }

    static long islandTimeoutMs(String paramJson) {
        JSONObject root = parseObject(paramJson);
        if (root == null) return 0L;
        JSONObject island = paramIslandOf(root);
        if (island == null) return 0L;
        Double seconds = number(island.opt("islandTimeout"));
        if (seconds == null || seconds <= 0) return 0L;
        return Math.max(100L, Math.round(seconds * 1000.0d));
    }

    static boolean isIslandTimedOut(String paramJson, long postTimeMillis, long nowMillis) {
        long timeoutMs = islandTimeoutMs(paramJson);
        return timeoutMs > 0L && postTimeMillis > 0L
            && nowMillis - postTimeMillis >= timeoutMs;
    }

    private static JSONObject paramIslandOf(JSONObject root) {
        JSONObject v2 = root.optJSONObject("param_v2") != null ? root.optJSONObject("param_v2") : root;
        JSONObject primary = v2.optJSONObject("param_v3") != null ? v2.optJSONObject("param_v3") : v2;
        JSONObject island = primary != null ? primary.optJSONObject("param_island") : null;
        if (island == null) island = root.optJSONObject("param_island");
        return island;
    }

    static String path(String nodeId, String packageName, int id, String token) {
        if (nodeId == null || nodeId.isEmpty() || nodeId.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Invalid node id");
        }
        if (packageName == null || packageName.isEmpty() || packageName.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Invalid package name");
        }
        String safeToken = token == null || token.isEmpty() ? "ws_0" : token.replaceAll("[^A-Za-z0-9_]", "_");
        return LIVE_UPDATE_PREFIX + ":" + nodeId + ":" + packageName + ":" + id + ":ws:" + safeToken;
    }

    static Content parse(String paramJson, String tickerExtra, String titleExtra, String textExtra,
            String subTextExtra, long whenMillis, boolean showWhen, boolean showChronometer,
            boolean countDown, long nowMillis) {
        return parse(paramJson, tickerExtra, titleExtra, textExtra, subTextExtra, whenMillis,
            showWhen, showChronometer, countDown, nowMillis, null);
    }

    static Content parse(String paramJson, String tickerExtra, String titleExtra, String textExtra,
            String subTextExtra, long whenMillis, boolean showWhen, boolean showChronometer,
            boolean countDown, long nowMillis, String shortCriticalExtra) {
        JSONObject root = parseObject(paramJson);
        JSONObject v2 = root == null ? null
            : root.optJSONObject("param_v2") != null ? root.optJSONObject("param_v2") : root;
        JSONObject primary = v2 != null && v2.optJSONObject("param_v3") != null
            ? v2.optJSONObject("param_v3") : v2;
        JSONObject paramIsland = primary != null ? primary.optJSONObject("param_island") : null;
        if (paramIsland == null && root != null) paramIsland = root.optJSONObject("param_island");
        JSONObject bigIsland = paramIsland != null ? paramIsland.optJSONObject("bigIslandArea") : null;

        JSONObject baseInfo = primary != null ? primary.optJSONObject("baseInfo") : null;
        JSONObject highlightInfo = primary != null ? primary.optJSONObject("highlightInfo") : null;
        JSONObject highlightV3 = primary != null ? primary.optJSONObject("highlightInfoV3") : null;
        JSONObject iconTextInfo = primary != null ? primary.optJSONObject("iconTextInfo") : null;
        JSONObject hintInfo = primary != null ? primary.optJSONObject("hintInfo") : null;

        JSONObject leftArea = bigIsland != null ? bigIsland.optJSONObject("imageTextInfoLeft") : null;
        JSONObject leftText = leftArea != null ? leftArea.optJSONObject("textInfo") : null;
        JSONObject rightArea = bigIsland != null ? bigIsland.optJSONObject("imageTextInfoRight") : null;
        JSONObject rightText = rightArea != null ? rightArea.optJSONObject("textInfo") : null;
        JSONObject bigTextInfo = bigIsland != null ? bigIsland.optJSONObject("textInfo") : null;
        JSONObject progressTextInfo = bigIsland != null ? bigIsland.optJSONObject("progressTextInfo") : null;
        JSONObject ptText = progressTextInfo != null ? progressTextInfo.optJSONObject("textInfo") : null;
        JSONObject sameWidth = bigIsland != null ? bigIsland.optJSONObject("sameWidthDigitInfo") : null;
        JSONObject fixedWidth = bigIsland != null ? bigIsland.optJSONObject("fixedWidthDigitInfo") : null;

        String tickerParam = cleanTicker(primary != null ? primary.optString("ticker", null) : null);
        String title = firstText(
            str(baseInfo, "title"),
            str(highlightInfo, "title"),
            str(highlightV3, "title"),
            str(highlightV3, "primaryText"),
            str(highlightV3, "highLightText"),
            str(iconTextInfo, "title"),
            str(iconTextInfo, "content"),
            str(leftText, "title"),
            str(bigTextInfo, "title"),
            str(rightText, "title"),
            str(primary, "title"),
            str(primary, "content"),
            str(hintInfo, "title"),
            titleExtra,
            tickerParam,
            str(primary, "aodTitle"),
            tickerExtra
        );

        JSONObject timerInfo = findPreferredTimer(primary, highlightInfo, sameWidth, hintInfo);
        Long timerWhen = null;
        long when = whenMillis;
        boolean effectiveShowWhen = showWhen;
        boolean chronometer = showChronometer;
        boolean isCountDown = countDown;
        String pausedCapsule = null;

        if (timerInfo != null) {
            Double twNum = number(timerInfo.opt("timerWhen"));
            long tw = twNum.longValue();
            Integer typeNum = intValue(timerInfo.opt("timerType"));
            int timerType = typeNum != null ? typeNum : (tw > nowMillis ? -1 : 1);
            if (timerType != 0) {
                boolean running = timerType == 1 || timerType == -1 || timerType == 3 || timerType == -3;
                if (running) {
                    boolean timerIsCountDown = timerType < 0;
                    timerWhen = tw;
                    when = timerIsCountDown ? tw : whenMillis;
                    chronometer = true;
                    isCountDown = timerIsCountDown;
                    effectiveShowWhen = timerIsCountDown;
                } else {
                    when = whenMillis;
                    chronometer = false;
                    isCountDown = false;
                    effectiveShowWhen = false;
                    if (timerType < 0) {
                        Double tsc = number(timerInfo.opt("timerSystemCurrent"));
                        long ref = tsc != null && tsc > 0 ? tsc.longValue() : nowMillis;
                        long remainingMs = tw - ref;
                        if (remainingMs > 0) pausedCapsule = formatDuration(remainingMs);
                    }
                }
            }
        }

        String capsule;
        if (pausedCapsule != null && isEmpty(shortCriticalExtra)) {
            capsule = pausedCapsule;
        } else {
            capsule = firstText(
                shortCriticalExtra,
                tickerParam != null && tickerParam.length() <= MAX_TICKER_CAPSULE_LEN ? tickerParam : null,
                cleanTicker(tickerExtra),
                scalarText(sameWidth != null ? sameWidth.opt("digit") : null),
                scalarText(fixedWidth != null ? fixedWidth.opt("digit") : null),
                str(ptText, "title"),
                str(ptText, "frontTitle"),
                str(bigTextInfo, "title"),
                str(leftText, "title"),
                str(rightText, "title"),
                str(iconTextInfo, "title"),
                title
            );
        }

        String body = firstDistinct(title, capsule,
            joinDistinct(str(baseInfo, "subTitle"), str(baseInfo, "content")),
            str(baseInfo, "subContent"),
            textField(baseInfo != null ? baseInfo.optJSONObject("textInfo") : null),
            str(baseInfo, "extraTitle"),
            str(baseInfo, "specialTitle"),
            str(leftText, "frontTitle"),
            str(leftText, "content"),
            str(ptText, "frontTitle"),
            str(ptText, "content"),
            str(bigTextInfo, "content"),
            str(bigTextInfo, "subContent"),
            str(highlightInfo, "content"),
            str(highlightInfo, "subContent"),
            str(iconTextInfo, "content"),
            str(iconTextInfo, "subContent"),
            joinDistinct(str(primary, "desc1"), str(primary, "desc2")),
            textExtra,
            subTextExtra,
            str(primary, "subTitle"),
            str(hintInfo, "title"),
            str(hintInfo, "content")
        );

        String hintTitle = str(hintInfo, "title");
        if (hintTitle != null && hintTitle.length() > 20) hintTitle = null;
        String subText = subTextCandidate(body, title, capsule,
            str(baseInfo, "specialTitle"), hintTitle, str(baseInfo, "extraTitle"));

        Integer progress = null;
        int progressMax = 100;
        boolean indeterminate = primary != null && primary.optBoolean("isProgressIndeterminate", false);
        JSONObject progressInfo = findPreferredProgress(primary, progressTextInfo, leftArea);
        if (progressInfo != null) {
            Double numeric = number(progressInfo.opt("progress"));
            indeterminate = progressInfo.optBoolean("isIndeterminate",
                progressInfo.optBoolean("indeterminate", indeterminate));
            if (numeric != null) {
                double value = numeric;
                int max = progressMaxOf(progressInfo, value);
                if (value > 0 && value < 1 && !hasProgressMax(progressInfo)) {
                    value = Math.round(value * 100.0d);
                    max = 100;
                }
                progress = (int) Math.max(0L, Math.min((long) max, Math.round(value)));
                progressMax = max;
            }
        }
        return new Content(title, body, capsule, progress, progressMax, indeterminate,
            timerWhen, when, effectiveShowWhen, chronometer, isCountDown, subText);
    }

    static Map<String, Object> dataMap(Content content, String appName, String category,
            int flags, long revision, long postTimeMillis, long nowMillis) {
        Map<String, Object> map = new LinkedHashMap<>();
        long effectiveWhen = content.timerWhen != null && content.countDown
            ? content.timerWhen : content.when;
        boolean watchChronometer = content.chronometer && content.countDown
            && effectiveWhen - nowMillis >= MIN_WATCH_CHRONOMETER_MS;

        map.put("when", effectiveWhen > 0 ? effectiveWhen : nowMillis);
        map.put("post_time_millis", postTimeMillis);
        map.put("revision", revision);
        map.put("show_when", watchChronometer || (content.showWhen && content.when > 0));
        map.put("show_chronometer", watchChronometer);
        map.put("is_chronometer_count_down", watchChronometer && content.countDown);
        if (!watchChronometer) {
            String shortText = content.capsule != null && !content.capsule.isEmpty()
                ? content.capsule : content.title;
            if (shortText == null || shortText.isEmpty()) shortText = "活动";
            map.put("short_critical_text", shortText);
        }

        map.put("app_name", appName == null ? "" : appName);
        map.put("title_raw", content.title != null && !content.title.isEmpty()
            && (watchChronometer || !content.title.equals(content.capsule)) ? content.title : null);
        if (map.get("title_raw") == null) map.remove("title_raw");
        if (content.body != null && !content.body.isEmpty()) {
            map.put("text_raw", content.body);
        }
        if (content.subText != null && !content.subText.isEmpty()) {
            map.put("sub_text_raw", content.subText);
        }

        map.put("priority", 1);
        map.put("user_id", 0);
        map.put("is_work_profile", false);
        map.put("is_group_summary", false);
        map.put("group", "ws_island");
        map.put("group_key", "ws_island");
        map.put("only_alert_once", true);
        map.put("has_content_intent", false);
        map.put("content_action_index", -1);
        map.put("notification_flags", flags);
        map.put("category", category == null || category.isEmpty() ? "status" : category);

        if (content.progress != null || content.indeterminate) {
            int max = Math.max(1, content.progressMax);
            int value = content.progress == null ? 0 : Math.max(0, Math.min(max, content.progress));
            map.put("notification_style", STYLE_PROGRESS);
            map.put("progress_int", value);
            map.put("progress_max", max);
            map.put("is_progress_indeterminate", content.indeterminate);
            map.put("is_styled_by_progress", false);
            List<Map<String, Object>> segments = new ArrayList<>();
            Map<String, Object> segment = new LinkedHashMap<>();
            segment.put("length", max);
            segment.put("id", 0);
            segment.put("color", 0);
            segments.add(segment);
            map.put("progress_segments", segments);
        }
        return map;
    }

    private static JSONObject parseObject(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            return new JSONObject(json);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String str(JSONObject obj, String key) {
        if (obj == null) return null;
        String value = obj.optString(key, null);
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() || "null".equals(trimmed) ? null : trimmed;
    }

    private static String scalarText(Object value) {
        if (value instanceof Number || value instanceof String) {
            String s = String.valueOf(value).trim();
            return s.isEmpty() || "null".equals(s) ? null : s;
        }
        return null;
    }

    private static String cleanTicker(String value) {
        String s = value != null ? value.trim() : null;
        if (s == null || s.isEmpty() || "ticker".equalsIgnoreCase(s)) return null;
        return s;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static Integer intValue(Object value) {
        Double d = number(value);
        return d == null ? null : d.intValue();
    }

    private static String textField(JSONObject obj) {
        if (obj == null) return null;
        return firstText(str(obj, "text"), str(obj, "title"), str(obj, "content"));
    }

    private static String firstText(String... candidates) {
        if (candidates != null) {
            for (String value : candidates) {
                if (!isEmpty(value)) return value.trim();
            }
        }
        return "";
    }

    private static String firstDistinct(String excludeA, String excludeB, String... candidates) {
        for (String value : candidates) {
            if (isEmpty(value)) continue;
            String trimmed = value.trim();
            if (trimmed.equals(excludeA) || trimmed.equals(excludeB)) continue;
            return trimmed;
        }
        return "";
    }

    private static String joinDistinct(String a, String b) {
        boolean hasA = !isEmpty(a);
        boolean hasB = !isEmpty(b);
        if (hasA && hasB) {
            String ta = a.trim();
            String tb = b.trim();
            if (ta.equals(tb) || ta.contains(tb)) return ta;
            if (tb.contains(ta)) return tb;
            String joined = ta + " · " + tb;
            return joined.length() <= 80 ? joined : ta;
        }
        return hasA ? a.trim() : hasB ? b.trim() : null;
    }

    private static String subTextCandidate(String body, String title, String capsule, String... candidates) {
        for (String value : candidates) {
            if (isEmpty(value)) continue;
            String t = value.trim();
            if (t.equals(title) || t.equals(capsule)) continue;
            if (body != null && body.contains(t)) continue;
            return t;
        }
        return "";
    }

    private static String formatDuration(long ms) {
        long totalSec = ms / 1000L;
        if (totalSec <= 0) totalSec = 1;
        long hours = totalSec / 3600L;
        long minutes = (totalSec % 3600L) / 60L;
        long seconds = totalSec % 60L;
        if (hours > 0) return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }

    private static Double number(Object value) {
        if (value instanceof Number n) return n.doubleValue();
        if (value instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty()) return null;
            try {
                if (trimmed.endsWith("%")) {
                    return Double.parseDouble(trimmed.substring(0, trimmed.length() - 1)) / 100.0d;
                }
                return Double.parseDouble(trimmed);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean hasProgressMax(JSONObject obj) {
        return number(obj.opt("progressMax")) != null || number(obj.opt("maxProgress")) != null
            || number(obj.opt("max")) != null || number(obj.opt("total")) != null;
    }

    private static int progressMaxOf(JSONObject obj, double progress) {
        for (String key : new String[]{"progressMax", "maxProgress", "max", "total"}) {
            Double value = number(obj.opt(key));
            if (value != null && value > 0) return Math.max(1, (int) Math.round(value));
        }
        return progress > 100 ? Math.max(1, (int) Math.ceil(progress)) : 100;
    }

    private static JSONObject withTimer(JSONObject obj) {
        return obj != null && number(obj.opt("timerWhen")) != null ? obj : null;
    }

    private static JSONObject findPreferredTimer(JSONObject primary, JSONObject highlightInfo,
            JSONObject sameWidth, JSONObject hintInfo) {
        JSONObject found = withTimer(highlightInfo != null ? highlightInfo.optJSONObject("timerInfo") : null);
        if (found == null && sameWidth != null) {
            found = withTimer(sameWidth.optJSONObject("timerInfo"));
        }
        if (found == null && primary != null) {
            found = withTimer(primary.optJSONObject("timerInfo"));
        }
        if (found == null && hintInfo != null) {
            found = withTimer(hintInfo.optJSONObject("timerInfo"));
        }
        if (found == null && primary != null) {
            JSONObject anim = primary.optJSONObject("animTextInfo");
            found = withTimer(anim != null ? anim.optJSONObject("timerInfo") : null);
        }
        if (found == null) found = findTimerInfo(primary, 0);
        return found;
    }

    private static JSONObject withProgress(JSONObject obj) {
        return obj != null && number(obj.opt("progress")) != null ? obj : null;
    }

    private static JSONObject findPreferredProgress(JSONObject primary, JSONObject progressTextInfo,
            JSONObject leftArea) {
        JSONObject found = withProgress(primary != null ? primary.optJSONObject("progressInfo") : null);
        if (found == null && progressTextInfo != null) {
            found = withProgress(progressTextInfo.optJSONObject("progressInfo"));
        }
        if (found == null && leftArea != null) {
            found = withProgress(leftArea.optJSONObject("progressInfo"));
        }
        if (found == null && primary != null) {
            found = withProgress(primary.optJSONObject("multiProgressInfo"));
        }
        if (found == null && primary != null) {
            JSONObject rootPt = primary.optJSONObject("progressTextInfo");
            found = withProgress(rootPt != null ? rootPt.optJSONObject("progressInfo") : null);
        }
        if (found == null && primary != null) {
            found = withProgress(primary.optJSONObject("progressInfo"));
        }
        if (found == null) found = findProgressInfo(primary, 0);
        return found;
    }

    private static JSONObject findTimerInfo(Object node, int depth) {
        if (node == null || depth > 6) return null;
        if (node instanceof JSONObject obj) {
            if (number(obj.opt("timerWhen")) != null) return obj;
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                JSONObject found = findTimerInfo(obj.opt(keys.next()), depth + 1);
                if (found != null) return found;
            }
        } else if (node instanceof JSONArray array) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject found = findTimerInfo(array.opt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static JSONObject findProgressInfo(Object node, int depth) {
        if (node == null || depth > 6) return null;
        if (node instanceof JSONObject obj) {
            if (number(obj.opt("progress")) != null) return obj;
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                JSONObject found = findProgressInfo(obj.opt(keys.next()), depth + 1);
                if (found != null) return found;
            }
        } else if (node instanceof JSONArray array) {
            for (int i = 0; i < array.length(); i++) {
                JSONObject found = findProgressInfo(array.opt(i), depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }
}
