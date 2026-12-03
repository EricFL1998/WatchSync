package io.github.watchsync;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Connects signed Xiaomi Notes to Samsung's normal companion reminder transport. */
final class ReminderBridge {
    private static final String BASE = "com.samsung.android.companionapps.reminder.";
    private static final Class<?>[] NONE = new Class<?>[0];
    private static final Class<?>[] LIST = {List.class};
    private static final Class<?>[] STRING = {String.class};
    private static final Class<?>[] LONG = {long.class};
    private static final Class<?>[] INT = {int.class};
    private final Context app;
    private final SharedPreferences options;
    private final SharedPreferences linkedRows;
    private final Object repository;
    private final Constructor<?> reminder;
    private final Constructor<?> syncItem;
    private final Constructor<?> text;
    private final Constructor<?> setting;
    private final Object textType;
    private final ThreadLocal<Map<String, Bundle>> mergeRows = new ThreadLocal<>();
    private final AtomicBoolean watchRefreshPending = new AtomicBoolean();
    private record NotesSnapshot(Map<String, Bundle> rows, Set<Long> present, Set<String> aliases, String namespace) {}
    private record WatchTodo(Bundle row, Object reminder) {}

    static void installPlugin(WatchModule module, Context app, ClassLoader loader, SharedPreferences options)
            throws Exception {
        new ReminderBridge(app, loader, options).install(module, loader);
    }

    private ReminderBridge(Context app, ClassLoader loader, SharedPreferences options) throws Exception {
        this.app = app;
        this.options = options;
        linkedRows = app.getSharedPreferences("io.github.watchsync.linked-reminders", Context.MODE_PRIVATE);
        reminder = type(loader, "data.model.Reminder").getConstructor();
        syncItem = type(loader, "data.model.SyncItem").getConstructor(
            String.class, long.class, boolean.class, boolean.class, long.class);
        Class<?> contentType = type(loader, "data.model.Text$ContentsType");
        textType = Reflect.field(contentType, "TEXT").get(null);
        text = type(loader, "data.model.Text").getConstructor(
            String.class, contentType, int.class, String.class, boolean.class, String.class);
        setting = type(loader, "data.model.SettingInfo").getConstructor(int.class, int.class, int.class, List.class);
        Class<?> source = type(loader, "data.repository.remote.source.IDataSource");
        Object data = Proxy.newProxyInstance(loader, new Class<?>[]{source}, this::dataSource);
        repository = type(loader, "data.repository.ReminderRepository")
            .getConstructor(Context.class, source).newInstance(app, data);
    }

    private void install(WatchModule module, ClassLoader loader) throws Exception {
        Class<?> repositoryType = type(loader, "data.repository.ReminderRepository");
        Class<?> companionType = type(loader, "data.repository.CompanionRepository");
        Method requestSync = Reflect.method(type(loader, "sync.synchronizer.ReminderSynchronizer"),
            "requestSync", Context.class, repositoryType, companionType);
        Method validate = Reflect.method(type(loader, "sync.synchronizer.request.SyncValidationCheckRequestV2"),
            "processRequestedData", String.class, String.class);
        Method validateLegacy = Reflect.method(type(loader, "sync.synchronizer.request.SyncOperationRequest"),
            "execute", String.class, String.class);
        Constructor<?> result = type(loader, "sync.synchronizer.request.AbstractRequestV2$RequestedResult")
            .getConstructor(String.class, String.class, boolean.class, boolean.class);
        Constructor<?> oldResult = type(loader, "sync.synchronizer.request.AbstractRequest$RequestResult")
            .getConstructor(int.class, List.class, String.class, String.class, boolean.class);
        Class<?> syncClass = type(loader, "sync.synchronizer.Synchronizer");
        Object synchronizer = Reflect.invoke(Reflect.field(syncClass, "Companion").get(null), "getInstance", NONE);
        Method post = Reflect.method(syncClass, "post", Runnable.class);
        Method refreshPhone = Reflect.method(syncClass, "requestSyncWithPhoneApp", Context.class);
        Method requestWatchSync = Reflect.method(syncClass, "requestSyncWithWReminder", Context.class);
        Method factory = Reflect.method(type(loader, "data.injection.Injection"), "provideRemoteRepository", Context.class);

        // Install guards before making the alternate repository visible.
        module.hook(requestSync).intercept(chain -> {
            if (chain.getArg(1) != repository) return chain.proceed();
            Object companion = chain.getArg(2);
            WatchModule.safely("merge native reminders with Notes", () -> merge(companion));
            return null;
        });
        module.hook(validate).intercept(chain -> {
            Object response = chain.proceed();
            if (response == null || Reflect.invoke(chain.getThisObject(), "getReminderRepository", NONE) != repository) {
                return response;
            }
            String before = (String) Reflect.invoke(response, "getData", NONE);
            String after = removeReset(before, (String) chain.getArg(1));
            return java.util.Objects.equals(before, after) ? response : result.newInstance(
                Reflect.invoke(response, "getPath", NONE), after,
                Reflect.invoke(response, "getNeedPhoneSync", NONE), Reflect.invoke(response, "getHasRemainData", NONE));
        });
        module.hook(validateLegacy).intercept(chain -> {
            Object response = chain.proceed();
            if (!(response instanceof List<?> list)
                    || Reflect.invoke(chain.getThisObject(), "getReminderRepository", NONE) != repository) return response;
            ArrayList<Object> safe = new ArrayList<>(list.size());
            for (Object item : list) {
                String before = (String) Reflect.invoke(item, "getData", NONE);
                String after = removeReset(before, (String) chain.getArg(1));
                safe.add(java.util.Objects.equals(before, after) ? item : oldResult.newInstance(
                    Reflect.invoke(item, "getResultType", NONE), Reflect.invoke(item, "getIdList", NONE),
                    Reflect.invoke(item, "getName", NONE), after, Reflect.invoke(item, "getNeedPhoneSync", NONE)));
            }
            return safe;
        });
        module.hook(factory).intercept(chain -> {
            Object stock = chain.proceed();
            return stock == null && endpoint() != null ? repository : stock;
        });

        var main = new android.os.Handler(app.getMainLooper());
        Runnable refresh = () -> WatchModule.safely("refresh native reminders", () -> {
            if (factory.invoke(null, app) != repository) {
                reportReady(false);
                return;
            }
            post.invoke(synchronizer, (Runnable) () -> WatchModule.safely("request native reminder sync", () -> {
                if (factory.invoke(null, app) != repository) return;
                refreshPhone.invoke(synchronizer, app);
                watchRefreshPending.set(true);
                refreshWatch(requestWatchSync, synchronizer);
            }));
        });
        Runnable schedule = () -> {
            main.removeCallbacks(refresh);
            main.postDelayed(refresh, 450);
        };
        var observer = ClockBridge.observe(schedule);
        var registered = new AtomicBoolean();
        Runnable registerObserver = () -> {
            if (registered.get()) return;
            try {
                app.getContentResolver().registerContentObserver(SyncProvider.TODO_EVENT, false, observer);
                registered.set(true);
            } catch (SecurityException unavailable) {
                // The module can grant the plugin access after it has already started.
            }
        };
        main.post(registerObserver);
        module.keepPreferenceListener(options, (prefs, key) -> {
            if (Config.TODOS.equals(key) || Config.TODO_WRITES.equals(key)
                    || Config.SyncCategory.NOTIFICATIONS.key.equals(key)) schedule.run();
        });
        main.postDelayed(new Runnable() {
            @Override public void run() {
                registerObserver.run();
                WatchModule.safely("check Notes adapter readiness", () -> post.invoke(synchronizer, (Runnable) () ->
                    WatchModule.safely("retry pending Notes changes", () -> {
                        if (factory.invoke(null, app) != repository) {
                            reportReady(false);
                            return;
                        }
                        refreshPhone.invoke(synchronizer, app);
                        refreshWatch(requestWatchSync, synchronizer);
                    })));
                main.postDelayed(this, 45_000);
            }
        }, 45_000);
        schedule.run();
    }

    private void refreshWatch(Method request, Object synchronizer) throws ReflectiveOperationException {
        if (!watchRefreshPending.getAndSet(false)) return;
        try {
            request.invoke(synchronizer, app);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failed) {
            watchRefreshPending.set(true);
            throw failed;
        }
    }

    private synchronized void merge(Object companion) throws Exception {
        if (companion == null) return;
        NotesSnapshot snapshot = snapshot();
        if (snapshot == null) {
            reportReady(false);
            return;
        }
        Map<String, Bundle> phone = snapshot.rows();
        Map<Long, Bundle> phoneById = new LinkedHashMap<>();
        for (Bundle row : phone.values()) phoneById.put(row.getLong("id"), row);
        String savedNamespace = linkedRows.getString("namespace", "");
        boolean sameNotes = savedNamespace.equals(snapshot.namespace());
        SharedPreferences.Editor links = linkedRows.edit();
        if (!sameNotes) links.clear().putString("namespace", snapshot.namespace());
        mergeRows.set(phone);
        boolean succeeded = false;
        try {
            Map<String, TodoPolicy.SyncStamp> watch = new LinkedHashMap<>();
            Object records = Reflect.invoke(companion, "getSyncItem", NONE);
            if (!(records instanceof List<?> items)) return;
            for (Object item : items) {
                TodoPolicy.SyncStamp stamp = TodoPolicy.readSyncStamp(item);
                if (TodoPolicy.validKey(stamp.key())) watch.put(stamp.key(), stamp);
            }
            boolean writable = Config.enabled(options, Config.TODO_WRITES, false);
            long stopBy = SystemClock.elapsedRealtime() + 6_000;
            List<Object> publish = new ArrayList<>();
            List<String> delete = new ArrayList<>();
            Map<String, Long> scopeRetractions = new LinkedHashMap<>();
            for (Map.Entry<String, Bundle> entry : phone.entrySet()) {
                String key = entry.getKey();
                Bundle local = entry.getValue();
                TodoPolicy.SyncStamp peer = watch.remove(key);
                long remoteVersion = peer == null ? 0 : peer.modified();
                long id = local.getLong("id");
                boolean localDeleted = local.getBoolean("deleted");
                boolean peerDeleted = peer != null && peer.deleted();
                boolean retired = sameNotes && linkedRows.getLong(retiredKey(key), 0) == id;
                if (peer != null) links.putLong(key, id);
                if (!localDeleted && TodoPolicy.restoreRetractedTask(retired, peer)) {
                    publish.add(toReminder(local));
                    links.putLong(key, id);
                } else if (!localDeleted && remoteVersion > local.getLong("modified")) {
                    if (writable && SystemClock.elapsedRealtime() < stopBy) {
                        WatchTodo source = peerDeleted ? null : unchangedWatchCopy(companion, peer);
                        Bundle incoming = source != null ? source.row() : null;
                        if (peerDeleted && sameWatchRevision(peer, findWatchReminder(companion, key))) {
                            incoming = new Bundle();
                        }
                        if (incoming != null) {
                            incoming.putString("op", peerDeleted ? "delete" : "update");
                            incoming.putString("key", key);
                            incoming.putLong("id", local.getLong("id"));
                            incoming.putLong("version", local.getLong("version"));
                            incoming.putLong("modified", remoteVersion);
                            Bundle written = writeNotes(snapshot.namespace(), incoming);
                            if (written != null && !written.getBoolean("deleted")) {
                                publish.add(toReminder(written, source == null ? null : source.reminder()));
                            }
                        }
                    }
                } else if (localDeleted && peer != null && !peerDeleted && local.getLong("modified") > remoteVersion) {
                    if (unchangedWatchCopy(companion, peer) != null) delete.add(key);
                } else if (!localDeleted && (peer == null || local.getLong("modified") > remoteVersion)) {
                    WatchTodo source = peer == null || peerDeleted ? null : unchangedWatchCopy(companion, peer);
                    if (peer == null || peerDeleted || source != null) {
                        publish.add(toReminder(local, source == null ? null : source.reminder()));
                        links.putLong(key, local.getLong("id"));
                    }
                } else if (!localDeleted && peer != null && !peerDeleted && !peer.synced()
                        && SystemClock.elapsedRealtime() < stopBy) {
                    WatchTodo source = unchangedWatchCopy(companion, peer);
                    if (source != null && TodoPolicy.acknowledgeWatchChange(local.getLong("modified"),
                            peer, content(local), content(source.row()))) {
                        publish.add(toReminder(local, source.reminder()));
                    }
                }
                if (retired && peer != null && !peerDeleted) links.remove(retiredKey(key));
            }

            for (TodoPolicy.SyncStamp peer : watch.values()) {
                if (peer.deleted()) continue;
                String key = peer.key();
                long knownId = sameNotes ? linkedRows.getLong(key, 0L) : 0L;
                if (knownId > 0) {
                    var state = TodoPolicy.linkedSource(savedNamespace, snapshot.namespace(), knownId,
                        snapshot.present(), phoneById.keySet());
                    if (SystemClock.elapsedRealtime() < stopBy && state.retract(peer.synced())
                            && sourceStill(snapshot.namespace(), knownId, state)) {
                        WatchTodo current = unchangedWatchCopy(companion, peer);
                        if (current != null) {
                            if (state == TodoPolicy.SourceState.MISSING) delete.add(key);
                            else if (unadornedWatchCopy(current.reminder())) scopeRetractions.put(key, knownId);
                        }
                    } else if (SystemClock.elapsedRealtime() < stopBy
                            && duplicateAlias(companion, snapshot.namespace(), knownId, phoneById.get(knownId), peer)) {
                        delete.add(key);
                    }
                    continue;
                }
                if (!writable || peer.synced() || snapshot.aliases().contains(key)
                        || SystemClock.elapsedRealtime() >= stopBy) continue;
                WatchTodo source = unchangedWatchCopy(companion, peer);
                if (source == null) continue;
                Bundle incoming = source.row();
                incoming.putString("op", "create");
                incoming.putString("key", key);
                incoming.putLong("modified", peer.modified());
                Bundle written = writeNotes(snapshot.namespace(), incoming);
                if (written != null) {
                    links.putLong(key, written.getLong("id"));
                    if (!written.getBoolean("deleted")) publish.add(toReminder(written, source.reminder()));
                }
            }
            if (!Config.enabled(options, Config.TODOS, false)) return;
            if (!publish.isEmpty()) {
                Reflect.invoke(companion, "insertFromPReminder", LIST, publish);
                watchRefreshPending.set(true);
            }
            if (!scopeRetractions.isEmpty()) {
                // The Samsung tombstone carries a new modification time and looks like a watch delete on reentry.
                SharedPreferences.Editor retired = linkedRows.edit();
                scopeRetractions.forEach((key, id) -> retired.putLong(retiredKey(key), id));
                if (retired.commit()) delete.addAll(scopeRetractions.keySet());
            }
            if (!delete.isEmpty()) {
                Reflect.invoke(companion, "deleteFromPhoneReminder", LIST, delete);
                watchRefreshPending.set(true);
            }
            links.apply();
            succeeded = true;
        } finally {
            mergeRows.remove();
            reportReady(succeeded);
        }
    }

    private boolean sourceStill(String namespace, long id, TodoPolicy.SourceState expected) {
        Bundle request = new Bundle();
        request.putLong("id", id);
        Bundle result = exchange(NotesTodos.VERIFY, request);
        return result != null && namespace.equals(result.getString("namespace"))
            && expected.name().equals(result.getString("state"));
    }

    private Bundle writeNotes(String namespace, Bundle request) {
        request.putString("namespace", namespace);
        return exchange(NotesTodos.WRITE, request);
    }

    private static String retiredKey(String key) { return "retired:" + key; }

    private boolean duplicateAlias(Object companion, String namespace, long id,
                                   Bundle local, TodoPolicy.SyncStamp peer) throws Exception {
        if (local == null || local.getBoolean("deleted") || !local.getBoolean("marked_import")) return false;
        String canonicalKey = local.getString("key");
        if (!TodoPolicy.linkedAlias(namespace, local.getLong("id"), id, canonicalKey, peer)) return false;
        WatchTodo canonical = readWatch(companion, canonicalKey);
        if (canonical == null || (Integer) Reflect.invoke(canonical.reminder(), "getSynced", NONE) != 1) return false;
        WatchTodo alias = unchangedWatchCopy(companion, peer);
        if (alias == null || !plainAlias(alias.reminder()) || local.getLong("created") <= 0
                || local.getLong("created") != (Long) Reflect.invoke(alias.reminder(), "getCreatedTime", NONE)) return false;
        return TodoPolicy.duplicateContent(content(local), content(canonical.row()), content(alias.row()))
            && sourceStill(namespace, id, TodoPolicy.SourceState.SUPPORTED);
    }

    private WatchTodo unchangedWatchCopy(Object companion, TodoPolicy.SyncStamp peer) throws Exception {
        Object current = findWatchReminder(companion, peer.key());
        return sameWatchRevision(peer, current) ? watchTodo(current) : null;
    }

    private static boolean sameWatchRevision(TodoPolicy.SyncStamp peer, Object current) throws Exception {
        return current != null && peer.modified() == (Long) Reflect.invoke(current, "getModifiedTime", NONE)
            && peer.deleted() == ((Integer) Reflect.invoke(current, "getDeleted", NONE) != 0)
            && peer.synced() == ((Integer) Reflect.invoke(current, "getSynced", NONE) == 1);
    }

    private static boolean unadornedWatchCopy(Object reminder) throws Exception {
        return TodoPolicy.unadornedReminder((String) Reflect.invoke(reminder, "getSpaceId", NONE),
            (Integer) Reflect.invoke(reminder, "getFavorite", NONE),
            (Integer) Reflect.invoke(reminder, "getItemColor", NONE));
    }

    private boolean plainAlias(Object reminder) throws Exception {
        if (!unadornedWatchCopy(reminder) || (Integer) Reflect.invoke(reminder, "getListWeightDirty", NONE) != 0)
            return false;
        Object line = ((List<?>) Reflect.invoke(reminder, "getTextItemList", NONE)).get(0);
        return Reflect.get(line, "contentsType") == textType && !(Boolean) Reflect.get(line, "isChecked")
            && (Integer) Reflect.invoke(line, "getContentsTypeV2", NONE) == 0
            && Reflect.invoke(line, "getExtraInfo", NONE) == null;
    }

    private static TodoPolicy.Content content(Bundle row) {
        boolean complete = row.getBoolean("complete");
        return new TodoPolicy.Content(row.getString("text"), row.getLong("due"), complete,
            complete ? row.getLong("completed") : 0L);
    }

    private WatchTodo readWatch(Object companion, String key) throws Exception {
        Object item = findWatchReminder(companion, key);
        return item == null ? null : watchTodo(item);
    }

    private Object findWatchReminder(Object companion, String key) throws Exception {
        Object records = Reflect.invoke(companion, "getReminder", LIST, List.of(key));
        if (!(records instanceof List<?> list) || list.size() != 1) return null;
        Object item = list.get(0);
        return key.equals(Reflect.invoke(item, "getUuid", NONE)) ? item : null;
    }

    private WatchTodo watchTodo(Object item) throws Exception {
        int eventType = (Integer) Reflect.invoke(item, "getEventType", NONE);
        if ((Integer) Reflect.invoke(item, "getDeleted", NONE) != 0
                || (Integer) Reflect.invoke(item, "getGroupType", NONE) != 0
                || eventType < 0 || eventType > 1
                || (Integer) Reflect.invoke(item, "getRepeatType", NONE) != 0
                || (Integer) Reflect.invoke(item, "getAllDay", NONE) != 0) return null;
        String rule = (String) Reflect.invoke(item, "getRrule", NONE);
        if (rule != null && !rule.isBlank()) return null;
        if (Reflect.invoke(item, "getCardDataList", NONE) instanceof List<?> cards && !cards.isEmpty()) return null;
        if (Reflect.invoke(item, "getAttachedFileList", NONE) instanceof List<?> files && !files.isEmpty()) return null;
        Object contents = Reflect.invoke(item, "getTextItemList", NONE);
        if (!(contents instanceof List<?> lines) || lines.size() != 1) return null;
        Object line = lines.get(0);
        Object kind = Reflect.get(line, "contentsType");
        if (!(kind instanceof Enum<?> type) || !java.util.Set.of("TEXT", "TITLE", "UTTERANCE").contains(type.name())) {
            return null;
        }
        String body = (String) Reflect.get(line, "text");
        if (body == null || body.isBlank() || body.length() > NotesTodos.MAX_TEXT) return null;
        Bundle row = new Bundle();
        row.putString("text", body);
        row.putLong("due", Math.max(0L, (Long) Reflect.invoke(item, "getTimeAlarmRemindTime", NONE)));
        row.putBoolean("complete", (Integer) Reflect.invoke(item, "getItemStatus", NONE) == 2);
        row.putLong("completed", (Long) Reflect.invoke(item, "getCompletedTime", NONE));
        return new WatchTodo(row, item);
    }

    private Object toReminder(Bundle row) throws Exception {
        return toReminder(row, null);
    }

    private Object toReminder(Bundle row, Object current) throws Exception {
        String key = row.getString("key");
        Object result = current == null ? reminder.newInstance() : current;
        Reflect.invoke(result, "setUuid", STRING, key);
        if (current == null) Reflect.invoke(result, "setCreatedTime", LONG, row.getLong("created"));
        Reflect.invoke(result, "setModifiedTime", LONG, row.getLong("modified"));
        Reflect.invoke(result, "setUpdatedTime", LONG, System.currentTimeMillis());
        boolean complete = row.getBoolean("complete");
        int previous = (Integer) Reflect.invoke(result, "getItemStatus", NONE);
        Reflect.invoke(result, "setItemStatus", INT, complete ? 2 : previous == 1 ? 1 : 0);
        Reflect.invoke(result, "setCompletedTime", LONG, row.getLong("completed"));
        Reflect.invoke(result, "setDeleted", INT, row.getBoolean("deleted") ? 1 : 0);
        long due = row.getLong("due");
        if (current == null || due != (Long) Reflect.invoke(result, "getTimeAlarmRemindTime", NONE)
                || complete != (previous == 2)) {
            Reflect.invoke(result, "setEventType", INT, due > 0 ? 1 : 0);
            Reflect.invoke(result, "setEventStatus", INT,
                TodoPolicy.scheduleAlarm(row.getBoolean("deleted"), complete, due, System.currentTimeMillis()) ? 1 : 0);
            Reflect.invoke(result, "setNotificationTime", LONG, due);
            Reflect.invoke(result, "setTimeAlarmRemindTime", LONG, due);
            Reflect.invoke(result, "setTimeAlarmAlertTime", LONG, due);
        }
        if (current == null) {
            Object item = text.newInstance(key, textType, 0, row.getString("text", ""), false, null);
            Reflect.invoke(result, "setTextItemList", LIST, List.of(item));
        } else if (Reflect.invoke(result, "getTextItemList", NONE) instanceof List<?> contents && contents.size() == 1) {
            Object item = contents.get(0);
            Reflect.field(item.getClass(), "text").set(item, row.getString("text", ""));
        }
        return result;
    }

    private Object dataSource(Object proxy, Method method, Object[] args) throws Exception {
        return switch (method.getName()) {
            case "getCurrentVersion" -> 1;
            case "getSpecVersion" -> 0;
            case "getAllSpace", "getAllConditionPreset" -> List.of();
            case "getSettingInfo" -> setting.newInstance(4, 2, 0, List.of());
            case "getImageBase64" -> "";
            case "checkAndSetProviderObserver", "stopProviderObserver", "notifyChanged", "requestSync" -> null;
            case "insert", "update", "delete" -> false;
            case "toString" -> "Watch Sync Notes data source";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            case "getCompleteItemCount" -> (int) readable().values().stream()
                .filter(row -> row.getBoolean("complete") && !row.getBoolean("deleted")).count();
            case "getSyncItem" -> syncItems();
            case "get" -> getReminders(args[0]);
            default -> throw new UnsupportedOperationException(method.getName());
        };
    }

    private Map<String, Bundle> readable() {
        Map<String, Bundle> rows = mergeRows.get();
        if (rows == null) {
            NotesSnapshot data = snapshot();
            if (data != null) rows = data.rows();
        }
        if (rows == null) throw new IllegalStateException("Notes data source unavailable");
        return rows;
    }

    private List<Object> syncItems() throws Exception {
        List<Object> items = new ArrayList<>();
        for (Bundle row : readable().values()) {
            items.add(syncItem.newInstance(row.getString("key"), row.getLong("modified"),
                row.getBoolean("deleted"), true, row.getLong("modified")));
        }
        return items;
    }

    private Object getReminders(Object keys) throws Exception {
        Map<String, Bundle> rows = readable();
        if (keys instanceof List<?> list) {
            List<Object> reminders = new ArrayList<>();
            for (Object key : list) {
                Bundle row = rows.get(key);
                if (row != null) reminders.add(toReminder(row));
            }
            return reminders;
        }
        Bundle row = rows.get(keys);
        return row == null ? null : toReminder(row);
    }

    private NotesSnapshot snapshot() {
        Map<String, Bundle> result = new LinkedHashMap<>();
        Set<Long> present = new HashSet<>();
        Set<Long> represented = new HashSet<>();
        Set<String> aliases = new HashSet<>();
        String namespace = null;
        long after = 0;
        long stopBy = SystemClock.elapsedRealtime() + 12_000;
        while (SystemClock.elapsedRealtime() < stopBy) {
            Bundle request = new Bundle();
            request.putLong("after", after);
            Bundle response = exchange(NotesTodos.READ, request);
            if (response == null) return null;
            ArrayList<Bundle> rows = response.getParcelableArrayList("rows", Bundle.class);
            long[] ids = response.getLongArray("present");
            long[] imports = response.getLongArray("imports");
            String source = response.getString("namespace");
            if (rows == null || ids == null || imports == null || !TodoPolicy.validKey(source)
                    || namespace != null && !namespace.equals(source)) return null;
            namespace = source;
            for (long id : ids) {
                if (id <= after) return null;
                present.add(id);
                after = id;
            }
            for (long id : imports) {
                if (!present.contains(id)) return null;
                aliases.add(TodoPolicy.phoneKey(namespace, id));
            }
            for (Bundle row : rows) {
                String key = row.getString("key");
                long id = row.getLong("id");
                if (!present.contains(id) || !represented.add(id) || !TodoPolicy.validKey(key)
                        || result.put(key, row) != null) return null;
            }
            if (ids.length < NotesTodos.PAGE_SIZE) return new NotesSnapshot(result, present, aliases, namespace);
        }
        return null;
    }

    private void reportReady(boolean ready) {
        Bundle state = new Bundle();
        state.putBoolean("ready", ready);
        try {
            SyncProvider.call(app, "todo_plugin_ready", null, state);
        } catch (RuntimeException unavailable) {
            // The next refresh can report readiness after the module provider restarts.
        }
    }

    private IBinder endpoint() {
        if (!Config.enabled(options, Config.TODOS, false)) return null;
        try {
            Bundle response = SyncProvider.call(app, "todo_endpoint", null, null);
            return response == null ? null : response.getBinder("notes");
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    private Bundle exchange(int code, Bundle request) {
        IBinder peer = endpoint();
        if (peer == null) return null;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(NotesTodos.DESCRIPTOR);
            if (code == NotesTodos.WRITE) data.writeBundle(request);
            else data.writeLong(request.getLong(code == NotesTodos.VERIFY ? "id" : "after"));
            if (!peer.transact(code, data, reply, 0)) return null;
            reply.readException();
            return reply.readBundle(Bundle.class.getClassLoader());
        } catch (android.os.RemoteException | RuntimeException unavailable) {
            return null;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private static String removeReset(String response, String request) {
        if (response == null || !response.startsWith("{")) return response;
        try {
            JSONObject result = new JSONObject(response);
            if (!result.optBoolean("data_cleared") && !result.optBoolean("need_full_sync")) return response;
            return result.put("data_cleared", false).put("need_full_sync", false)
                .put("last_sync_time", Math.max(0L, new JSONObject(request).optLong("last_sync_time"))).toString();
        } catch (org.json.JSONException invalid) {
            return response;
        }
    }

    private static Class<?> type(ClassLoader loader, String suffix) throws ClassNotFoundException {
        return Reflect.type(loader, BASE + suffix);
    }
}
