package io.github.watchsync;

import static org.junit.Assert.*;

import android.content.SharedPreferences;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import org.junit.Test;

public final class HealthSessionTest {
    private static final String SOURCE = "1".repeat(64);
    private static final String TARGET = "2".repeat(64);
    private static final String OTHER = "3".repeat(64);

    @Test public void existingFeatureSettingDoesNotAuthorizeUnverifiedAccountPair() {
        var session = new HealthSession(preferences(), "pair");
        session.record(true, SOURCE, 0);
        session.record(false, TARGET, 0);
        assertFalse(session.approves(0));
        assertEquals("account_changed", session.waiting(0));
    }

    @Test public void approvalSurvivesProcessRestartAndRejectsAnotherAccount() {
        SharedPreferences state = preferences();
        var session = new HealthSession(state, "pair");
        session.configureApproval(true);
        session.record(true, SOURCE, 0);
        session.record(false, TARGET, 0);
        assertTrue(session.approves(0));

        var restarted = new HealthSession(state, "pair");
        restarted.record(true, SOURCE, 0);
        restarted.record(false, OTHER, 0);
        assertFalse(restarted.approves(0));
        restarted.record(false, TARGET, 1);
        assertTrue(restarted.matches(false, TARGET, 1));
    }

    @Test public void aStoppedSourceCannotBeReplacedByAStillLiveDestination() {
        var session = new HealthSession(preferences(), "pair");
        session.configureApproval(true);
        session.record(true, SOURCE, 0);
        session.record(false, TARGET, 0);
        assertTrue(session.approves(0));
        assertTrue(session.record(false, TARGET, 70_000));
        assertFalse(session.approves(70_000));
        assertEquals("account_unavailable", session.waiting(70_000));
        assertTrue(session.record(true, SOURCE, 70_001));
        assertTrue(session.approves(70_001));
        session.record(true, null, 70_002);
        assertFalse(session.approves(70_002));
    }

    @Test public void regularHeartbeatsDoNotInvalidatePendingWork() {
        var session = new HealthSession(preferences(), "pair");
        assertTrue(session.record(true, SOURCE, 0));
        assertTrue(session.record(false, TARGET, 0));
        assertFalse(session.record(true, SOURCE, 60_000));
        assertFalse(session.record(false, TARGET, 60_000));
        assertFalse(session.record(true, SOURCE, 120_000));
        assertFalse(session.record(false, TARGET, 120_000));
    }

    private static SharedPreferences preferences() {
        var state = new HashMap<>();
        Object editor = Proxy.newProxyInstance(SharedPreferences.Editor.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.Editor.class}, (proxy, method, args) -> switch (method.getName()) {
                case "putString", "putBoolean" -> { state.put(args[0], args[1]); yield proxy; }
                case "remove" -> { state.remove(args[0]); yield proxy; }
                case "commit" -> true;
                default -> throw new AssertionError(method.getName());
            });
        return (SharedPreferences) Proxy.newProxyInstance(SharedPreferences.class.getClassLoader(),
            new Class<?>[]{SharedPreferences.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getString", "getBoolean" -> state.getOrDefault(args[0], args[1]);
                case "edit" -> editor;
                default -> throw new AssertionError(method.getName());
            });
    }
}
