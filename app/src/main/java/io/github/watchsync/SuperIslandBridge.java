package io.github.watchsync;

import android.app.Notification;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

final class SuperIslandBridge {
    static final ThreadLocal<Boolean> INTERNAL_QUERY = new ThreadLocal<>();
    private static final String TAG = "WatchSync";
    private static final int FLAGS = 0x40000 | Notification.FLAG_ONGOING_EVENT | Notification.FLAG_ONLY_ALERT_ONCE;
    static final String ISLAND_DISMISS_ACTION = "io.github.ericfl1998.watchsync.ISLAND_DISMISSED";

    private static final class Work {
        final String key;
        final String pkg;
        final String labelPkg;
        final String iconPkg;
        final int id;
        final String category;
        final SuperIslandModel.Content content;
        final long islandTimeoutMs;
        final long postTimeMs;
        int retries;

        Work(String key, String pkg, String labelPkg, String iconPkg, int id, String category,
                SuperIslandModel.Content content, long islandTimeoutMs, long postTimeMs) {
            this.key = key;
            this.pkg = pkg;
            this.labelPkg = labelPkg;
            this.iconPkg = iconPkg;
            this.id = id;
            this.category = category;
            this.content = content;
            this.islandTimeoutMs = islandTimeoutMs;
            this.postTimeMs = postTimeMs;
        }
    }

    private final Context app;
    private final ClassLoader loader;
    private final SharedPreferences prefs;
    private final SharedPreferences ledger;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
    private final java.util.Set<String> suppressedIslandKeys = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Map<String, Integer> deleteRetries = new java.util.concurrent.ConcurrentHashMap<>();
    private android.content.BroadcastReceiver islandDismissReceiver;
    private final WearWire wire;
    private final Map<String, String> fingerprints = new HashMap<>();
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener;

    private volatile NotificationListenerService listener;
    private volatile boolean wireBound;
    private Method putAssetMethod;
    private Method createAssetMethod;
    private boolean assetResolved;

    SuperIslandBridge(Context app, ClassLoader loader, SharedPreferences prefs) {
        this.app = app;
        this.loader = loader;
        this.prefs = prefs;
        this.ledger = app.getSharedPreferences("super_island_live", Context.MODE_PRIVATE);
        this.wire = WearWire.of(loader);
        this.prefListener = (sharedPreferences, key) -> {
            if (key == null || key.equals(Config.SUPER_ISLAND)
                    || key.equals(Config.SyncCategory.NOTIFICATIONS.key)) {
                onPreferenceChanged();
            }
        };
    }

    void install() {
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        try {
            islandDismissReceiver = new android.content.BroadcastReceiver() {
                @Override public void onReceive(Context context, android.content.Intent intent) {
                    handleIslandDismissBroadcast(intent);
                }
            };
            app.registerReceiver(islandDismissReceiver, new android.content.IntentFilter(ISLAND_DISMISS_ACTION),
                Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            Log.w(TAG, "Super Island dismiss receiver failed", t);
        }
        if (enabled()) schedule(() -> {
            syncActive();
            NotificationListenerService current = listener;
            if (current == null) retryInitialSync(0);
        }, 3_000L);
        else schedule(this::clearAll, 1_000L);
        executor.scheduleWithFixedDelay(() -> {
            try {
                if (enabled()) syncActive();
                else clearAll();
            } catch (Throwable t) {
                Log.w(TAG, "Super Island periodic sync failed", t);
            }
        }, 15_000L, 30_000L, TimeUnit.MILLISECONDS);
    }

    private void retryInitialSync(int attempt) {
        if (!enabled() || listener != null || attempt >= 5) {
            if (listener != null && enabled()) syncActive();
            return;
        }
        executor.schedule(() -> {
            NotificationListenerService current = listener;
            if (current != null) syncActive();
            else retryInitialSync(attempt + 1);
        }, 5L, TimeUnit.SECONDS);
    }

    boolean suppressMirror(StatusBarNotification sbn) {
        if (sbn == null || !enabled() || !wire.ready()) return false;
        return isBridgeable(sbn);
    }

    void onPosted(StatusBarNotification sbn) {
        onPosted(null, sbn);
    }

    void onPosted(NotificationListenerService source, StatusBarNotification sbn) {
        if (sbn == null) return;
        suppressedIslandKeys.remove(sbn.getKey());
        if (source != null && listener != source) listener = source;
        Work work = eligibleWork(sbn);
        String token = tokenFor(sbn.getKey(), sbn.getPackageName());
        if (work != null) {
            schedule(() -> publishNow(work), 0L);
        } else if (ledger.contains("path:" + token) || fingerprints.containsKey(token)) {
            schedule(() -> removeNow(sbn.getKey(), sbn.getPackageName()), 0L);
        }
    }

    void onRemoved(StatusBarNotification sbn) {
        if (sbn == null) return;
        String key = sbn.getKey();
        String pkg = sbn.getPackageName();
        schedule(() -> removeNow(key, pkg), 0L);
    }

    void onListenerConnected(NotificationListenerService listener) {
        this.listener = listener;
        schedule(() -> {
            try {
                Thread.sleep(1_200L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            syncActive();
        }, 300L);
    }

    private void onPreferenceChanged() {
        schedule(() -> {
            if (enabled()) syncActive();
            else clearAll();
        }, 0L);
    }

    private boolean enabled() {
        return Config.enabled(prefs, Config.SUPER_ISLAND, false);
    }

    private void handleIslandDismissBroadcast(android.content.Intent intent) {
        if (intent == null || !ISLAND_DISMISS_ACTION.equals(intent.getAction())) return;
        if (!intent.getBooleanExtra("ws_internal", false)) return;
        String key = intent.getStringExtra("sbnKey");
        if (key == null || key.isEmpty()) return;
        schedule(() -> {
            try {
                suppressedIslandKeys.add(key);
                String pkg = null;
                NotificationListenerService current = listener;
                if (current != null) {
                    INTERNAL_QUERY.set(Boolean.TRUE);
                    try {
                        StatusBarNotification[] active = current.getActiveNotifications();
                        if (active != null) {
                            for (StatusBarNotification item : active) {
                                if (item != null && key.equals(item.getKey())) {
                                    pkg = item.getPackageName();
                                    break;
                                }
                            }
                        }
                    } finally {
                        INTERNAL_QUERY.remove();
                    }
                }
                if (pkg == null) {
                    String[] parts = key.split("\\|");
                    if (parts.length > 1 && !parts[1].isEmpty()) pkg = parts[1];
                }
                if (pkg != null) {
                    removeNow(key, pkg);
                    Log.i(TAG, "Super Island island-only dismiss removed: " + pkg);
                }
                syncActive();
            } catch (Throwable t) {
                Log.w(TAG, "Super Island dismiss handle failed", t);
            }
        }, 0L);
    }

    private boolean isBridgeable(StatusBarNotification sbn) {
        Notification notification = sbn.getNotification();
        if (notification == null) return false;
        android.os.Bundle extras = notification.extras;
        if (extras == null) return false;
        String param = focusParam(extras);
        boolean isFocus = extras.getBoolean("miui.focus.isFocus", false);
        boolean hasRv = false;
        try {
            hasRv = extras.getParcelable("miui.focus.rv", android.widget.RemoteViews.class) != null;
        } catch (Throwable ignored) {
            hasRv = extras.get("miui.focus.rv") != null;
        }
        boolean groupSummary = (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        return SuperIslandModel.shouldBridge(true, isFocus, hasRv, param,
            notification.category, groupSummary, sbn.getPackageName())
            && !SuperIslandModel.isCancelled(param)
            && !SuperIslandModel.isIslandDismissed(param)
            && !SuperIslandModel.isIslandTimedOut(param, sbn.getPostTime(), System.currentTimeMillis())
            && !suppressedIslandKeys.contains(sbn.getKey())
            && !app.getPackageName().equals(sbn.getPackageName());
    }

    private static String focusParam(android.os.Bundle extras) {
        String param = extras.getString("miui.focus.param");
        if (param == null || param.trim().isEmpty()) param = extras.getString("miui.focus.param.custom");
        return param;
    }

    private Work eligibleWork(StatusBarNotification sbn) {
        if (!enabled() || !isBridgeable(sbn)) return null;
        Notification notification = sbn.getNotification();
        android.os.Bundle extras = notification.extras;
        String param = focusParam(extras);
        String ticker = extras.getString("miui.focus.ticker");
        if (ticker == null && notification.tickerText != null) ticker = notification.tickerText.toString();
        String title = charText(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = charText(extras.getCharSequence(Notification.EXTRA_TEXT));
        String subText = charText(extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        long when = notification.when;
        boolean showWhen = extras.getBoolean("android.showWhen", false) || ticker != null;
        boolean chronometer = extras.getBoolean("android.showChronometer", false);
        boolean countDown = extras.getBoolean("android.chronometerCountDown", false);
        SuperIslandModel.Content content = SuperIslandModel.parse(param, ticker, title, text, subText,
            when, showWhen, chronometer, countDown, System.currentTimeMillis(),
            extras.getString("android.shortCriticalText"));

        String labelPkg = extras.getString("hyperisland_source_pkg", sbn.getPackageName());
        if (labelPkg == null || labelPkg.isEmpty()) labelPkg = sbn.getPackageName();
        String category = notification.category;
        if (category == null || category.isEmpty()) category = "status";
        return new Work(sbn.getKey(), sbn.getPackageName(), labelPkg, labelPkg,
            sbn.getId(), category, content, SuperIslandModel.islandTimeoutMs(param), sbn.getPostTime());
    }

    private static String charText(CharSequence value) {
        return value == null ? null : value.toString();
    }

    private void syncActive() {
        NotificationListenerService current = listener;
        if (current == null) return;
        try {
            StatusBarNotification[] active;
            INTERNAL_QUERY.set(Boolean.TRUE);
            try {
                active = current.getActiveNotifications();
            } finally {
                INTERNAL_QUERY.remove();
            }
            Set<String> keepTokens = new HashSet<>();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    if (sbn == null) continue;
                    Work work = eligibleWork(sbn);
                    String token = tokenFor(sbn.getKey(), sbn.getPackageName());
                    if (work != null) {
                        keepTokens.add(token);
                        publishNow(work);
                    } else {
                        removeNow(sbn.getKey(), sbn.getPackageName());
                    }
                }
            }
            List<String> staleTokens = new ArrayList<>();
            for (String key : ledger.getAll().keySet()) {
                if (key.startsWith("path:")) {
                    String token = key.substring(5);
                    if (!keepTokens.contains(token)) staleTokens.add(token);
                }
            }
            for (String token : staleTokens) {
                String path = ledger.getString("path:" + token, null);
                if (path != null && !deletePath(path)) continue;
                clearLedger(token);
                fingerprints.remove(token);
                deleteRetries.remove(token);
            }
            reapOrphanPaths();
        } catch (Throwable t) {
            Log.w(TAG, "Super Island active notification sync failed", t);
        }
    }

    private void publishNow(Work work) {
        if (!enabled()) return;
        if (!wire.ready()) {
            Log.w(TAG, "Super Island bridge Wire protocol is not ready");
            return;
        }
        try {
            bindWire();
            String nodeId = localNodeId();
            if (nodeId == null) {
                retry(work, 2_000L, "local node unavailable");
                return;
            }
            String token = tokenFor(work.key, work.pkg);
            String path = SuperIslandModel.path(nodeId, SuperIslandModel.HOST_PACKAGE, work.id, token);
            String previousPath = ledger.getString("path:" + token, null);
            String previousFp = ledger.getString("fp:" + token, null);
            String fp = fingerprint(work);

            long now = System.currentTimeMillis();
            long revision = ledger.getLong("rev:" + token, 0L) + 1L;
            long postTime = Math.max(now, ledger.getLong("time:" + token, 0L) + 1L);
            Map<String, Object> values = SuperIslandModel.dataMap(work.content,
                appLabel(work.labelPkg), work.category, FLAGS, revision, postTime, now);
            values.put("group", "ws_island_" + token);
            values.put("group_key", "ws_island_" + token);

            if (fp.equals(previousFp) && path.equals(previousPath)) return;
            if (previousPath != null && !previousPath.equals(path)) deletePath(previousPath);

            Object putMap = wire.item(path);
            Object dataMap = Reflect.get(putMap, "b");
            writeMap(dataMap, values);
            writeIcon(dataMap, work.iconPkg);

            Object result = wire.put(wire.asPutDataRequest(putMap));
            if (result == null) {
                retry(work, 2_000L, "DataClient put returned no result");
                return;
            }
            ledger.edit()
                .putString("path:" + token, path)
                .putString("fp:" + token, fp)
                .putLong("rev:" + token, revision)
                .putLong("time:" + token, postTime)
                .apply();
            fingerprints.put(token, fp);
            Log.i(TAG, "Super Island live update sent: " + work.pkg + " path=" + path);
            if (work.islandTimeoutMs > 0) {
                long delay = Math.max(500L, work.postTimeMs + work.islandTimeoutMs - System.currentTimeMillis() + 300L);
                executor.schedule(() -> {
                    try {
                        if (enabled()) syncActive();
                    } catch (Throwable t) {
                        Log.w(TAG, "Super Island timeout sync failed", t);
                    }
                }, delay, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            retry(work, 3_000L, "put failed: " + t);
        }
    }

    private void retry(Work work, long delayMs, String reason) {
        if (work.retries >= 3 || !enabled()) {
            Log.w(TAG, "Super Island live update dropped (" + reason + "): " + work.pkg);
            return;
        }
        work.retries++;
        schedule(() -> publishNow(work), delayMs);
    }

    private void removeNow(String key, String pkg) {
        removeNow(key, pkg, 0);
    }

    private void removeNow(String key, String pkg, int attempt) {
        String token = tokenFor(key, pkg);
        String path = ledger.getString("path:" + token, null);
        if (path == null) {
            deleteRetries.remove(token);
            return;
        }
        if (deletePath(path)) {
            clearLedger(token);
            fingerprints.remove(token);
            deleteRetries.remove(token);
            Log.i(TAG, "Super Island live update removed: " + pkg);
        } else if (attempt < 8) {
            int next = attempt + 1;
            deleteRetries.put(token, next);
            executor.schedule(() -> removeNow(key, pkg, next), 3_000L, TimeUnit.MILLISECONDS);
        }
    }

    private void clearAll() {
        for (Map.Entry<String, ?> entry : ledger.getAll().entrySet()) {
            String k = entry.getKey();
            if (k.startsWith("path:") && entry.getValue() instanceof String path) {
                String token = k.substring(5);
                if (deletePath(path)) {
                    clearLedger(token);
                    fingerprints.remove(token);
                }
            }
        }
        if (ledger.getAll().isEmpty()) ledger.edit().clear().apply();
    }

    private void reapOrphanPaths() throws Exception {
        if (!wire.ready()) return;
        bindWire();
        String nodeId = localNodeId();
        if (nodeId == null) return;
        java.util.Set<String> keepPaths = new HashSet<>();
        for (Map.Entry<String, ?> entry : ledger.getAll().entrySet()) {
            if (entry.getKey().startsWith("path:") && entry.getValue() instanceof String p) keepPaths.add(p);
        }
        Uri prefix = new Uri.Builder().scheme("wear").authority(nodeId).path("/live_update/stream_item").build();
        List<String> remotePaths = wire.listPaths(prefix);
        if (remotePaths == null) return;
        int reaped = 0;
        for (String remote : remotePaths) {
            if (remote != null && remote.contains(":ws:") && !keepPaths.contains(remote)) {
                if (deletePath(remote)) reaped++;
            }
        }
        if (reaped > 0) Log.i(TAG, "Super Island reaped orphan live updates: " + reaped);
    }

    private boolean deletePath(String path) {
        try {
            String[] parts = path.split(":", 6);
            String authority = parts.length >= 2 ? parts[1] : null;
            if (authority == null || authority.isEmpty()) return false;
            bindWire();
            Uri uri = new Uri.Builder().scheme("wear").authority(authority).path(path).build();
            return wire.deleteChecked(uri);
        } catch (Throwable t) {
            Log.w(TAG, "Super Island live update delete failed: " + path, t);
            return false;
        }
    }

    private void clearLedger(String token) {
        ledger.edit()
            .remove("path:" + token)
            .remove("fp:" + token)
            .remove("rev:" + token)
            .remove("time:" + token)
            .apply();
    }

    private void bindWire() {
        wire.bind(app);
        wireBound = wire.bound();
    }

    private String localNodeId() {
        try {
            String id = wire.nodeId(wire.localNode());
            if (id != null && !id.isEmpty()) return id;
            Object connected = wire.connectedNodes();
            if (connected instanceof List<?> list && !list.isEmpty()) {
                id = wire.nodeId(list.get(0));
                if (id != null && !id.isEmpty()) return id;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private String appLabel(String pkg) {
        try {
            android.content.pm.ApplicationInfo info = app.getPackageManager().getApplicationInfo(pkg, 0);
            CharSequence label = info.loadLabel(app.getPackageManager());
            if (label != null && label.length() > 0) return label.toString();
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    private static String tokenFor(String key, String pkg) {
        String raw = (key == null ? "" : key) + "#" + (pkg == null ? "" : pkg);
        return String.format(java.util.Locale.ROOT, "%08x%08x",
            raw.hashCode(), (raw.length() * 31 + 17) ^ raw.hashCode());
    }

    private String fingerprint(Work work) {
        SuperIslandModel.Content c = work.content;
        return String.join("|", String.valueOf(c.title), String.valueOf(c.body),
            String.valueOf(c.subText), String.valueOf(c.capsule), String.valueOf(c.progress), String.valueOf(c.progressMax),
            String.valueOf(c.indeterminate), String.valueOf(c.timerWhen),
            String.valueOf(c.chronometer), String.valueOf(c.countDown),
            String.valueOf(c.showWhen), work.category, appLabel(work.labelPkg));
    }

    @SuppressWarnings("unchecked")
    private void writeMap(Object dataMap, Map<String, Object> values) throws Exception {
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            Object value = entry.getValue();
            if (value instanceof Integer i) {
                putInt(dataMap, entry.getKey(), i);
            } else if (value instanceof Long l) {
                putLong(dataMap, entry.getKey(), l);
            } else if (value instanceof Boolean b) {
                putBoolean(dataMap, entry.getKey(), b);
            } else if (value instanceof String s) {
                putString(dataMap, entry.getKey(), s);
            } else if (value instanceof List<?> list) {
                ArrayList<Object> dataMaps = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Map<?, ?> itemMap) {
                        Object child = dataMap.getClass().getDeclaredConstructor().newInstance();
                        writeMap(child, (Map<String, Object>) itemMap);
                        dataMaps.add(child);
                    }
                }
                Reflect.invoke(dataMap, "t", new Class<?>[]{String.class, ArrayList.class},
                    entry.getKey(), dataMaps);
            }
        }
    }

    private static void putString(Object map, String key, String value) throws Exception {
        Reflect.invoke(map, "w", new Class<?>[]{String.class, String.class}, key, value);
    }

    private static void putBoolean(Object map, String key, boolean value) throws Exception {
        Reflect.invoke(map, "q", new Class<?>[]{String.class, boolean.class}, key, value);
    }

    private static void putInt(Object map, String key, int value) throws Exception {
        Reflect.invoke(map, "u", new Class<?>[]{String.class, int.class}, key, value);
    }

    private static void putLong(Object map, String key, long value) throws Exception {
        Reflect.invoke(map, "v", new Class<?>[]{String.class, long.class}, key, value);
    }

    private void writeIcon(Object dataMap, String iconPkg) {
        try {
            byte[] png = iconBytes(iconPkg);
            if (png == null) return;
            resolveAssetMethods(dataMap);
            if (createAssetMethod == null || putAssetMethod == null) return;
            Object asset = createAssetMethod.invoke(null, png);
            putAssetMethod.invoke(dataMap, "icon", asset);
            putAssetMethod.invoke(dataMap, "app_icon", asset);
        } catch (Throwable t) {
            Log.d(TAG, "Super Island icon skipped: " + t);
        }
    }

    private byte[] iconBytes(String iconPkg) {
        try {
            Drawable drawable = app.getPackageManager().getApplicationIcon(iconPkg);
            int size = 96;
            Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, size, size);
            drawable.draw(canvas);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            bitmap.recycle();
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void resolveAssetMethods(Object dataMap) {
        if (assetResolved) return;
        assetResolved = true;
        for (Method method : dataMap.getClass().getMethods()) {
            Class<?>[] params = method.getParameterTypes();
            if (params.length == 2 && params[0] == String.class && params[1].getSimpleName().equals("Asset")
                    && !Modifier.isStatic(method.getModifiers())) {
                putAssetMethod = method;
            }
        }
        Class<?> assetClass = putAssetMethod == null ? null : putAssetMethod.getParameterTypes()[1];
        if (assetClass != null) {
            for (Method method : assetClass.getMethods()) {
                if (Modifier.isStatic(method.getModifiers()) && method.getReturnType() == assetClass) {
                    Class<?>[] params = method.getParameterTypes();
                    if (params.length == 1 && params[0] == byte[].class) {
                        createAssetMethod = method;
                        break;
                    }
                }
            }
        }
    }

    private void schedule(Runnable action, long delayMs) {
        try {
            if (delayMs <= 0L) executor.execute(action);
            else executor.schedule(action, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }
    }
}
