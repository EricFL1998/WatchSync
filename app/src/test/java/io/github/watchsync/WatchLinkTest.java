package io.github.watchsync;

import static org.junit.Assert.*;
import java.util.Set;
import org.junit.Test;

public class WatchLinkTest {
    @Test public void liveLinkReflectsOnlyKnownFreshPluginStates() {
        assertEquals("connected", WatchLink.freshState("connected", 2000, 4000));
        assertEquals("disconnected", WatchLink.freshState("disconnected", 2000, 4000));
        assertEquals("unavailable", WatchLink.freshState("connected", 2000, 102_001));
        assertEquals("unavailable", WatchLink.freshState("connected", 5000, 4000));
        assertEquals("unavailable", WatchLink.freshState("connected", 0, 4000));
        assertEquals("unverified", WatchLink.freshState("unverified", 2000, 4000));
    }

    @Test public void checksThatAReachableNodeAdvertisesAClockCapability() {
        assertEquals("connected", WatchLink.transportState(Set.of("watch", "other"), Set.of("watch")));
        assertEquals("unverified", WatchLink.transportState(Set.of("other"), Set.of("watch")));
        assertEquals("unverified", WatchLink.transportState(Set.of("other"), Set.of()));
        assertEquals("disconnected", WatchLink.transportState(Set.of(), Set.of("watch")));
    }
}
