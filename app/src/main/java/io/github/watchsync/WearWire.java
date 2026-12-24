package io.github.watchsync;

import android.content.Context;
import android.net.Uri;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The Galaxy Watch plugin ships its own, R8-renamed copy of the Wearable client library, and every
 * plugin release moves those names around. Resolve the pieces we need by shape instead of by name,
 * keeping the names of the previous two builds only as a starting point.
 */
final class WearWire {
    private static final String GMS = "com.google.android.gms.wearable.";
    private static final String TASKS = "com.google.android.gms.tasks.";
    private static final String[] DATA_ITEM = {"x", "r"};
    private static final String[] DATA_MAP_ITEM = {"b0", "v"};
    private static final String[] PUT_MAP_REQUEST = {"l0", "F"};
    private static final String[] MESSAGE_EVENT = {"g0", "B"};
    private static final String[] EVENT_BUFFER = {"w", "q"};
    private static final String[] WEARABLE = {"p0", "J"};
    private static final String[] AWAIT_HOLDERS = {TASKS + "l", "com.google.android.gms.common.wrappers.a"};

    private static volatile WearWire cached;

    private final ClassLoader loader;
    private final Class<?> dataItem;
    private final Class<?> dataMapItem;
    private final Class<?> putDataMapRequest;
    private final Class<?> messageEvent;
    private final Class<?> eventBuffer;
    private final Class<?> putDataRequest;
    private final Class<?> wearable;
    private final Method mapItemOf;
    private final Method requestFromPath;
    private final Method requestFromItem;
    private final Method asRequest;
    private final Method touch;
    private final Method createRaw;
    private final Field dataMapField;
    private final Field rawDataField;

    private volatile Object dataClient;
    private volatile Object nodeClient;
    private volatile Object capabilityClient;
    private volatile Object messageClient;
    private volatile Method putData;
    private volatile Method getData;
    private volatile Method deleteData;
    private volatile Method connected;
    private volatile Method local;
    private final List<Method> nodeMethods = new ArrayList<>();
    private volatile Method capability;
    private volatile Method message;
    private volatile Method await;
    private volatile boolean bound;

    static WearWire of(ClassLoader loader) {
        WearWire wire = cached;
        if (wire != null) return wire;
        synchronized (WearWire.class) {
            if (cached == null) cached = new WearWire(loader);
            return wire = cached;
        }
    }

    private WearWire(ClassLoader loader) {
        this.loader = loader;
        putDataRequest = find(GMS + "PutDataRequest");
        dataItem = pick(DATA_ITEM, t -> method(t, "getUri") != null && method(t, "getData") != null);
        dataMapItem = pick(DATA_MAP_ITEM, t -> dataItem != null && staticTaking(t, dataItem) != null);
        putDataMapRequest = pick(PUT_MAP_REQUEST,
            t -> staticReturning(t, String.class) != null && dataMapItem != null && staticTaking(t, dataMapItem) != null);
        messageEvent = pick(MESSAGE_EVENT, t -> method(t, "getPath") != null && method(t, "getData") != null);
        eventBuffer = pick(EVENT_BUFFER, WearWire::isEventBuffer);
        wearable = pick(WEARABLE, WearWire::isWearable);
        mapItemOf = dataMapItem == null ? null : staticTaking(dataMapItem, dataItem);
        requestFromPath = putDataMapRequest == null ? null : staticReturning(putDataMapRequest, String.class);
        requestFromItem = putDataMapRequest == null ? null : staticTaking(putDataMapRequest, dataMapItem);
        asRequest = putDataMapRequest == null ? null : firstReturning(putDataMapRequest, putDataRequest);
        touch = putDataMapRequest == null ? null : firstVoid(putDataMapRequest);
        dataMapField = dataMapItem == null ? null : mapField(dataMapItem);
        createRaw = putDataRequest == null ? null : staticReturning(putDataRequest, String.class);
        rawDataField = putDataRequest == null ? null : byteArrayField(putDataRequest);
    }

    boolean ready() {
        return dataItem != null && dataMapItem != null && putDataMapRequest != null
            && requestFromPath != null && requestFromItem != null && mapItemOf != null
            && createRaw != null && rawDataField != null;
    }

    String describe() {
        return "item=" + name(dataItem) + ",mapItem=" + name(dataMapItem) + ",request="
            + name(putDataMapRequest) + ",event=" + name(messageEvent) + ",buffer="
            + name(eventBuffer) + ",wearable=" + name(wearable);
    }

    Class<?> dataItem() {
        return dataItem;
    }

    Class<?> dataMapItem() {
        return dataMapItem;
    }

    Class<?> putDataMapRequest() {
        return putDataMapRequest;
    }

    Class<?> messageEvent() {
        return messageEvent;
    }

    Class<?> eventBuffer() {
        return eventBuffer;
    }

    Class<?> putDataRequest() {
        return putDataRequest;
    }

    Object item(String path) throws Exception {
        return requestFromPath.invoke(null, path);
    }

    Object wrap(Object item) throws Exception {
        return mapItemOf.invoke(null, item);
    }

    Object requestOf(Object mapItem) throws Exception {
        return requestFromItem.invoke(null, mapItem);
    }

    Object mapOf(Object mapItem) throws Exception {
        return dataMapField == null ? null : dataMapField.get(mapItem);
    }

    Object asPutDataRequest(Object wrapped) throws Exception {
        if (touch != null) touch.invoke(wrapped);
        return asRequest.invoke(wrapped);
    }

    Object rawRequest(String path, byte[] data) throws Exception {
        Object request = createRaw.invoke(null, path);
        rawDataField.set(request, data);
        for (Field field : putDataRequest.getDeclaredFields()) {
            if (field.getType() != long.class) continue;
            if (Modifier.isStatic(field.getModifiers())) continue;
            try {
                field.setAccessible(true);
                field.setLong(request, 0L);
            } catch (Throwable ignored) {
            }
        }
        return request;
    }

    void bind(Context context) {
        if (!ready()) return;
        if (bound && dataClient != null && deleteData != null && nodeClient != null) return;
        bound = true;
        classifyClients(context);
        if (dataClient != null) resolveDataClient(dataClient);
        if (nodeClient != null && nodeMethods.isEmpty()) resolveNodeClient(nodeClient);
        if (capabilityClient != null) {
            for (Method method : allMethods(capabilityClient.getClass())) {
                Class<?>[] p = method.getParameterTypes();
                if (p.length == 2 && p[0] == int.class && p[1] == String.class) {
                    capability = method;
                    break;
                }
            }
        }
        if (messageClient != null) {
            for (Method method : allMethods(messageClient.getClass())) {
                Class<?>[] p = method.getParameterTypes();
                if (p.length == 3 && p[0] == String.class && p[1] == String.class && p[2] == byte[].class) {
                    message = method;
                    break;
                }
            }
        }
    }

    boolean bound() {
        return bound;
    }

    private void classifyClients(Context context) {
        if (wearable == null) return;
        for (Method method : wearable.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (method.getParameterCount() != 1) continue;
            if (method.getParameterTypes()[0] != Context.class) continue;
            Object candidate;
            try {
                candidate = method.invoke(null, context);
            } catch (Throwable ignored) {
                continue;
            }
            if (candidate == null) continue;
            Class<?> type = candidate.getClass();
            boolean data = false;
            boolean node = false;
            boolean capabilityClient = false;
            boolean messages = false;
            int taskGetters = 0;
            for (Method member : allMethods(type)) {
                Class<?>[] p = member.getParameterTypes();
                if (putDataRequest != null && p.length == 1 && p[0] == putDataRequest) data = true;
                if (p.length == 2 && p[0] == int.class && p[1] == String.class) capabilityClient = true;
                if (p.length == 3 && p[0] == String.class && p[1] == String.class && p[2] == byte[].class) messages = true;
                if (p.length == 0 && member.getReturnType().getName().startsWith(TASKS)) taskGetters++;
            }
            node = taskGetters >= 2;
            if (data && dataClient == null) dataClient = candidate;
            else if (capabilityClient && this.capabilityClient == null) this.capabilityClient = candidate;
            else if (messages && messageClient == null) messageClient = candidate;
            else if (node && nodeClient == null) nodeClient = candidate;
        }
    }

    Object put(Object request) throws Exception {
        return putData == null || dataClient == null ? null
            : await(putData.invoke(dataClient, request));
    }

    Object get(Uri uri) throws Exception {
        return getData == null || dataClient == null ? null
            : await(getData.invoke(dataClient, uri));
    }

    Object delete(Uri uri) throws Exception {
        return deleteData == null || dataClient == null ? null
            : await(deleteData.invoke(dataClient, uri));
    }

    boolean deleteChecked(Uri uri) throws Exception {
        if (dataClient == null || deleteData == null) return false;
        await(deleteData.invoke(dataClient, uri));
        return true;
    }

    List<String> listPaths(Uri prefixUri) throws Exception {
        if (dataClient == null) return null;
        Method getItems = null;
        for (Method m : allMethods(dataClient.getClass())) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 2 && p[0] == Uri.class && p[1] == int.class
                    && m.getReturnType().getName().startsWith(TASKS)) {
                getItems = m;
                break;
            }
        }
        if (getItems == null) return null;
        Object buffer = await(getItems.invoke(dataClient, prefixUri, 1));
        List<String> paths = new ArrayList<>();
        if (buffer == null) return paths;
        try {
            Method iter = null;
            for (Class<?> c = buffer.getClass(); c != null && iter == null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals("iterator") && m.getParameterCount() == 0) {
                        m.setAccessible(true);
                        iter = m;
                        break;
                    }
                }
            }
            if (iter != null && iter.invoke(buffer) instanceof java.util.Iterator<?> it) {
                while (it.hasNext()) {
                    Object item = it.next();
                    if (item == null) continue;
                    Method getUri = method(item.getClass(), "getUri");
                    Object u = getUri != null ? getUri.invoke(item) : null;
                    if (u instanceof Uri uri && uri.getPath() != null) paths.add(uri.getPath());
                }
            }
        } finally {
            try {
                Method release = method(buffer.getClass(), "release");
                if (release != null) release.invoke(buffer);
            } catch (Throwable ignored) {
            }
        }
        return paths;
    }

    Object connectedNodes() throws Exception {
        if (nodeClient == null) return null;
        if (connected != null) {
            Object result = await(connected.invoke(nodeClient));
            if (result instanceof Collection) return result;
            connected = null;
        }
        for (Method method : new ArrayList<>(nodeMethods)) {
            Object result = await(method.invoke(nodeClient));
            if (result instanceof Collection) {
                connected = method;
                return result;
            }
        }
        return connected == null ? null : await(connected.invoke(nodeClient));
    }

    Object localNode() throws Exception {
        if (nodeClient == null) return null;
        if (local != null) {
            Object result = await(local.invoke(nodeClient));
            if (result != null && !(result instanceof Collection)) return result;
            local = null;
        }
        for (Method method : new ArrayList<>(nodeMethods)) {
            Object result = await(method.invoke(nodeClient));
            if (result != null && !(result instanceof Collection)) {
                local = method;
                return result;
            }
        }
        return null;
    }

    Object capability(int filter, String name) throws Exception {
        return capability == null || capabilityClient == null ? null
            : await(capability.invoke(capabilityClient, filter, name));
    }

    Object send(String node, String path, byte[] payload) throws Exception {
        return message == null || messageClient == null ? null
            : await(message.invoke(messageClient, node, path, payload));
    }

    Object await(Object task) throws Exception {
        if (task == null) return null;
        Method waiter = awaitMethod(task.getClass());
        return waiter == null ? null : waiter.invoke(null, task, 4L, TimeUnit.SECONDS);
    }

    String nodeId(Object node) {
        if (node == null) return null;
        try {
            Method id = method(node.getClass(), "getId");
            if (id != null) {
                Object value = id.invoke(node);
                if (value instanceof String text && !text.isBlank()) return text;
            }
        } catch (Throwable ignored) {
        }
        StringBuilder seen = new StringBuilder();
        for (Class<?> type = node.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (field.getType() != String.class) continue;
                try {
                    field.setAccessible(true);
                    Object value = field.get(node);
                    if (!(value instanceof String text)) continue;
                    seen.append(field.getName()).append('=').append(text).append(' ');
                    if (text.matches("[0-9a-fA-F]{6,16}")) return text;
                } catch (Throwable ignored) {
                }
            }
        }
        android.util.Log.i("WatchSync", "node id not found on " + node.getClass().getSimpleName()
            + ": " + seen);
        return null;
    }

    private Method awaitMethod(Class<?> taskType) {
        Method known = await;
        if (known != null) return known;
        for (String holder : AWAIT_HOLDERS) {
            Class<?> type = find(holder);
            if (type == null) continue;
            for (Method method : type.getDeclaredMethods()) {
                if (!Modifier.isStatic(method.getModifiers())) continue;
                Class<?>[] p = method.getParameterTypes();
                if (p.length != 3 || p[1] != long.class || p[2] != TimeUnit.class) continue;
                if (!p[0].isAssignableFrom(taskType)) continue;
                method.setAccessible(true);
                return await = method;
            }
        }
        return null;
    }

    private void resolveDataClient(Object data) {
        List<Method> uri = new ArrayList<>();
        for (Method method : allMethods(data.getClass())) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 1 && p[0] == putDataRequest) putData = method;
            if (p.length == 1 && p[0] == Uri.class) uri.add(method);
        }
        if (uri.isEmpty()) return;
        if (uri.size() == 1) {
            getData = uri.get(0);
            return;
        }
        // getDataItem yields a DataItem, deleteDataItems yields a count. Probe a path that cannot
        // exist so neither call changes real state.
        Uri probe = new Uri.Builder().scheme("wear").authority("watchsync").path("/probe").build();
        for (Method method : uri) {
            try {
                Object result = await(method.invoke(data, probe));
                if (result instanceof Number) deleteData = method;
                else getData = method;
            } catch (Throwable ignored) {
            }
        }
    }

    private void resolveNodeClient(Object node) {
        List<Method> candidates = new ArrayList<>();
        for (Method method : allMethods(node.getClass())) {
            if (method.getParameterCount() != 0) continue;
            if (!method.getReturnType().getName().startsWith(TASKS)) continue;
            candidates.add(method);
        }
        if (candidates.isEmpty()) return;
        nodeMethods.clear();
        nodeMethods.addAll(candidates);
        if (candidates.size() == 1) {
            connected = candidates.get(0);
            return;
        }
        for (Method method : candidates) {
            try {
                Object result = await(method.invoke(node));
                if (result instanceof Collection) connected = method;
                else if (result != null) local = method;
                android.util.Log.i("WatchSync", "node probe " + method.getName() + " -> "
                    + (result == null ? "null" : result.getClass().getSimpleName()));
            } catch (Throwable error) {
                android.util.Log.i("WatchSync", "node probe " + method.getName() + " failed: "
                    + (error.getCause() == null ? error : error.getCause()));
            }
        }
        if (connected == null && candidates.size() >= 2) {
            // The probe needs a live watch; when it is not up yet fall back to declaration order,
            // which matches every plugin build seen so far (connected first, local second).
            connected = candidates.get(0);
            local = candidates.get(1);
        }
        android.util.Log.i("WatchSync", "node client resolved connected="
            + (connected == null ? "none" : connected.getName()) + " local="
            + (local == null ? "none" : local.getName()));
    }

    Object client(String selector, Context context) {
        if (wearable == null) return null;
        try {
            return Reflect.method(wearable, selector, Context.class).invoke(null, context);
        } catch (Throwable missing) {
            return null;
        }
    }

    private Class<?> find(String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable missing) {
            return null;
        }
    }

    private Class<?> pick(String[] names, java.util.function.Predicate<Class<?>> test) {
        for (String name : names) {
            Class<?> type = find(GMS + name);
            if (type != null && test.test(type)) return type;
        }
        return null;
    }

    private static boolean isEventBuffer(Class<?> type) {
        if (method(type, "getStatus") == null) return false;
        for (Method method : type.getDeclaredMethods()) {
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 2 && p[0] == int.class && p[1] == int.class) return true;
        }
        return false;
    }

    private static boolean isWearable(Class<?> type) {
        int count = 0;
        for (Method method : type.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (method.getParameterCount() != 1) continue;
            if (method.getParameterTypes()[0] != Context.class) continue;
            count++;
        }
        return count >= 3;
    }

    private static Method staticTaking(Class<?> owner, Class<?> parameter) {
        if (owner == null || parameter == null) return null;
        for (Method method : owner.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 1 && p[0] == parameter && method.getReturnType() == owner) return method;
        }
        return null;
    }

    private static Method staticReturning(Class<?> owner, Class<?> parameter) {
        if (owner == null) return null;
        for (Method method : owner.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?>[] p = method.getParameterTypes();
            if (p.length == 1 && p[0] == parameter && method.getReturnType() == owner) return method;
        }
        return null;
    }

    private static Method firstReturning(Class<?> owner, Class<?> result) {
        if (owner == null || result == null) return null;
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == result) return method;
        }
        return null;
    }

    private static Method firstVoid(Class<?> owner) {
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == void.class) return method;
        }
        return null;
    }

    private static Field mapField(Class<?> owner) {
        for (Field field : owner.getDeclaredFields()) {
            if (field.getType().isPrimitive() || field.getType().isArray()) continue;
            if (method(field.getType(), "q") != null && method(field.getType(), "l") != null) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    private static Field byteArrayField(Class<?> owner) {
        for (Field field : owner.getDeclaredFields()) {
            if (field.getType() == byte[].class) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    private static Method method(Class<?> owner, String name) {
        for (Method method : allMethods(owner)) {
            if (method.getName().equals(name)) return method;
        }
        return null;
    }

    private static List<Method> allMethods(Class<?> type) {
        List<Method> out = new ArrayList<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                method.setAccessible(true);
                out.add(method);
            }
        }
        return out;
    }

    private static String name(Class<?> type) {
        return type == null ? "none" : type.getSimpleName();
    }
}
