package io.github.watchsync;

import static org.junit.Assert.*;
import java.util.Set;
import org.junit.Test;

public class TodoPolicyTest {
    @Test public void editedTaskIsNotDeleted() {
        assertFalse(TodoPolicy.deleted(2));
        assertTrue(TodoPolicy.deleted(3));
        assertTrue(TodoPolicy.deleted(4));
    }

    @Test public void phoneIdentityIsStableAndScopedToNotesInstall() {
        String key = TodoPolicy.phoneKey("notes-a", 3);
        assertTrue(TodoPolicy.validKey(key));
        assertEquals(key, TodoPolicy.phoneKey("notes-a", 3));
        assertNotEquals(key, TodoPolicy.phoneKey("notes-a", 4));
        assertNotEquals(key, TodoPolicy.phoneKey("notes-b", 3));
        assertFalse(TodoPolicy.validKey("xiaomi-todo-3"));
        assertFalse(TodoPolicy.validKey("../todo/3"));
    }

    @Test public void watchEditCannotOverwritePhoneEditAfterSnapshot() {
        assertFalse(TodoPolicy.applyChange(10, 11, 11, 12, 12));
        assertFalse(TodoPolicy.applyChange(10, 10, 9, 9, 12));
        assertTrue(TodoPolicy.applyChange(10, 10, 9, 10, 12));
        assertFalse(TodoPolicy.applyChange(10, 10, 9, 400_000, 12));
    }

    @Test public void nativeSyncItemCanBeReadWithoutKotlinGetters() throws Exception {
        var stamp = TodoPolicy.readSyncStamp(new NativeSyncItem());
        assertEquals("3f7f3079-9bde-424b-9d3a-cf0252f2428c", stamp.key());
        assertEquals(314L, stamp.modified());
        assertTrue(stamp.deleted());
        assertFalse(stamp.synced());
    }

    @Test public void disappearanceRequiresAnAuthoritativeSameDatabaseRead() {
        assertEquals(TodoPolicy.SourceState.MISSING, TodoPolicy.linkedSource(
            "notes-a", "notes-a", 7, Set.of(8L), Set.of(8L)));
        assertEquals(TodoPolicy.SourceState.SUPPORTED, TodoPolicy.linkedSource(
            "notes-a", "notes-a", 7, Set.of(7L, 8L), Set.of(7L)));
        assertEquals(TodoPolicy.SourceState.UNVERIFIED, TodoPolicy.linkedSource(
            "notes-a", "notes-b", 7, Set.of(8L), Set.of(8L)));
        assertEquals(TodoPolicy.SourceState.UNVERIFIED, TodoPolicy.linkedSource(
            "notes-a", "notes-a", 7, null, Set.of()));
        assertTrue(TodoPolicy.SourceState.MISSING.retract(true));
        assertFalse(TodoPolicy.SourceState.MISSING.retract(false));
    }

    @Test public void interruptedWatchWriteCanBeAcknowledgedWithoutOverwritingDivergentContents() {
        String key = "3f7f3079-9bde-424b-9d3a-cf0252f2428c";
        var stored = new TodoPolicy.Content("Collect glasses", 190L, true, 150L);
        var peer = new TodoPolicy.SyncStamp(key, 160L, false, false);

        assertTrue(TodoPolicy.acknowledgeWatchChange(160L, peer, stored, stored));
        assertFalse(TodoPolicy.acknowledgeWatchChange(159L, peer, stored, stored));
        assertFalse(TodoPolicy.acknowledgeWatchChange(160L, peer, stored,
            new TodoPolicy.Content("Collect glasses", 190L, false, 0L)));
        assertFalse(TodoPolicy.acknowledgeWatchChange(160L, new TodoPolicy.SyncStamp(key, 160L, true, false),
            stored, stored));
        assertFalse(TodoPolicy.acknowledgeWatchChange(160L, new TodoPolicy.SyncStamp(key, 160L, false, true),
            stored, stored));
    }

    @Test public void scopeExitRetractsOnlySyncedCopiesAndNeverDeletesPhoneOnReentry() {
        var state = TodoPolicy.linkedSource("notes-a", "notes-a", 7, Set.of(7L, 8L), Set.of(8L));
        assertEquals(TodoPolicy.SourceState.OUTSIDE_SCOPE, state);
        assertTrue(state.retract(true));
        assertFalse(state.retract(false));
        var tombstone = new TodoPolicy.SyncStamp("3f7f3079-9bde-424b-9d3a-cf0252f2428c", 314, true, false);
        assertTrue(TodoPolicy.restoreRetractedTask(true, tombstone));
        assertFalse(TodoPolicy.restoreRetractedTask(false, tombstone));
    }

    @Test public void createCarriesCompletionWithoutCreatingAPendingAlarm() {
        assertEquals(90, TodoPolicy.completionTime(true, 90));
        assertEquals(0, TodoPolicy.completionTime(false, 90));
        assertFalse(TodoPolicy.scheduleAlarm(false, true, 100, 90));
        assertTrue(TodoPolicy.scheduleAlarm(false, false, 100, 90));
    }

    @Test public void retriedCreateOnlyRecoversTheNamespaceOwnedMarker() {
        String key = "3f7f3079-9bde-424b-9d3a-cf0252f2428c";
        String unrelated = "61bfb556-0779-41e6-9790-da37f9839731";
        String marker = TodoPolicy.createMarker("notes-a", key);
        assertEquals(key, TodoPolicy.importKey("notes-a", marker));
        assertNull(TodoPolicy.importKey("notes-b", marker));
        assertNull(TodoPolicy.importKey("notes-a", marker + ":unexpected"));
        assertTrue(TodoPolicy.recoverableMapping("notes-a", 7, key, null, 0));
        assertTrue(TodoPolicy.recoverableMapping("notes-a", 7, key, TodoPolicy.phoneKey("notes-a", 7), 0));
        assertFalse(TodoPolicy.recoverableMapping("notes-a", 7, key, unrelated, 0));
        assertFalse(TodoPolicy.recoverableMapping("notes-a", 7, key, key, 8));
    }

    @Test public void onlyAnUnchangedLinkedPhoneAliasCanBeRemoved() {
        String original = "3f7f3079-9bde-424b-9d3a-cf0252f2428c";
        String alias = TodoPolicy.phoneKey("notes-a", 7);
        var verified = new TodoPolicy.SyncStamp(alias, 314, false, true);
        assertTrue(TodoPolicy.linkedAlias("notes-a", 7, 7, original, verified));
        assertFalse(TodoPolicy.linkedAlias("notes-a", 7, 8, original, verified));
        assertFalse(TodoPolicy.linkedAlias("notes-b", 7, 7, original, verified));
        assertFalse(TodoPolicy.linkedAlias("notes-a", 7, 7, alias, verified));
        assertFalse(TodoPolicy.linkedAlias("notes-a", 7, 7, original,
            new TodoPolicy.SyncStamp(alias, 314, false, false)));
        var initial = new TodoPolicy.Content("Collect glasses", 190, false, 0);
        assertTrue(TodoPolicy.duplicateContent(initial, initial,
            new TodoPolicy.Content("Collect glasses", 190, false, 0)));
        assertFalse(TodoPolicy.duplicateContent(initial, initial,
            new TodoPolicy.Content("Collect sunglasses", 190, false, 0)));
        assertFalse(TodoPolicy.duplicateContent(initial, null, initial));
    }

    @Test public void theNativeLocalListIsUnadornedWithoutIncludingUserGroupsOrFavorites() {
        assertTrue(TodoPolicy.unadornedReminder("LOCAL_SPACE", 0, 0));
        assertFalse(TodoPolicy.unadornedReminder("OTHER_SPACE", 0, 0));
        assertFalse(TodoPolicy.unadornedReminder("LOCAL_SPACE", 1, 0));
        assertFalse(TodoPolicy.unadornedReminder("LOCAL_SPACE", 0, 1));
    }

    private static final class NativeSyncItem {
        public String uuid = "3f7f3079-9bde-424b-9d3a-cf0252f2428c";
        public long modifiedTime = 314L;
        public boolean deleted = true;
        public boolean synced;
    }
}
