package io.github.watchsync;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;

final class TodoPolicy {
    private static final String IMPORT_PREFIX = "watchsync:";
    static final int MAX_MARKER_LENGTH = IMPORT_PREFIX.length() + 36 + 1 + 36;

    private TodoPolicy() {}

    static boolean deleted(int localStatus) {
        return localStatus == 3 || localStatus == 4;
    }

    static boolean validKey(String key) {
        if (key == null || key.length() != 36) return false;
        try {
            return UUID.fromString(key).toString().equals(key);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    static String phoneKey(String namespace, long id) {
        return UUID.nameUUIDFromBytes((namespace + ":" + id).getBytes(StandardCharsets.UTF_8)).toString();
    }

    static boolean applyChange(long readVersion, long currentVersion, long effectiveVersion, long watchVersion, long now) {
        return readVersion > 0 && currentVersion == readVersion
            && watchVersion > effectiveVersion && watchVersion <= now + 300_000;
    }

    record SyncStamp(String key, long modified, boolean deleted, boolean synced) {}
    record Content(String text, long due, boolean complete, long completed) {}

    static boolean acknowledgeWatchChange(long modified, SyncStamp peer, Content phone, Content watch) {
        return !peer.deleted() && !peer.synced() && modified == peer.modified() && phone.equals(watch);
    }

    enum SourceState {
        UNVERIFIED, MISSING, OUTSIDE_SCOPE, SUPPORTED;

        boolean retract(boolean peerSynced) {
            return peerSynced && (this == MISSING || this == OUTSIDE_SCOPE);
        }
    }

    static SyncStamp readSyncStamp(Object item) throws ReflectiveOperationException {
        return new SyncStamp((String) Reflect.get(item, "uuid"), (Long) Reflect.get(item, "modifiedTime"),
            (Boolean) Reflect.get(item, "deleted"), (Boolean) Reflect.get(item, "synced"));
    }

    static SourceState linkedSource(String savedNamespace, String namespace, long id,
                                    Set<Long> present, Set<Long> supported) {
        if (id <= 0 || present == null || !namespace.equals(savedNamespace)) return SourceState.UNVERIFIED;
        if (!present.contains(id)) return SourceState.MISSING;
        return supported.contains(id) ? SourceState.SUPPORTED : SourceState.OUTSIDE_SCOPE;
    }

    static boolean restoreRetractedTask(boolean retired, SyncStamp peer) {
        return retired && (peer == null || peer.deleted());
    }

    static boolean linkedAlias(String namespace, long id, long knownId, String canonical, SyncStamp peer) {
        return id > 0 && id == knownId && validKey(canonical) && peer.synced() && !peer.deleted()
            && !canonical.equals(peer.key()) && phoneKey(namespace, id).equals(peer.key());
    }

    static boolean duplicateContent(Content phone, Content canonical, Content alias) {
        return phone.equals(canonical) && phone.equals(alias);
    }

    static boolean unadornedReminder(String space, int favorite, int color) {
        return (space == null || space.isBlank() || "LOCAL_SPACE".equals(space)) && favorite == 0 && color == 0;
    }

    static long completionTime(boolean complete, long finished) {
        return complete ? finished : 0L;
    }

    static boolean scheduleAlarm(boolean deleted, boolean complete, long due, long now) {
        return !deleted && !complete && due > now;
    }

    static String createMarker(String namespace, String key) {
        return IMPORT_PREFIX + namespace + ":" + key;
    }

    static String importKey(String namespace, String marker) {
        String prefix = IMPORT_PREFIX + namespace + ":";
        if (marker == null || !marker.startsWith(prefix)) return null;
        String key = marker.substring(prefix.length());
        return validKey(key) ? key : null;
    }

    static boolean recoverableMapping(String namespace, long id, String key, String mappedKey, long mappedId) {
        return id > 0 && (mappedId == 0 || mappedId == id)
            && (mappedKey == null || mappedKey.equals(key) || mappedKey.equals(phoneKey(namespace, id)));
    }
}
