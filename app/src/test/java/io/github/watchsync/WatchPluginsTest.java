package io.github.watchsync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import org.junit.Test;

public class WatchPluginsTest {
    @Test public void recognizesEveryPublishedManagerAndFutureNumberedPlugins() {
        for (String manager : new String[]{WatchPlugins.WATCH4, WatchPlugins.WATCH5,
                WatchPlugins.WATCH6, WatchPlugins.WATCH7, WatchPlugins.UNIFIED,
                "com.samsung.wearable.watch8plugin", "com.samsung.wearable.watch10plugin",
                "com.samsung.wearable.watchultraplugin"}) {
            assertTrue(manager, WatchPlugins.isManager(manager));
        }
        assertFalse(WatchPlugins.isManager("com.samsung.wearable.watch7plugin.fake"));
        assertFalse(WatchPlugins.isManager(null));
    }

    @Test public void choosesTheNewestInstalledManagerButPrefersOneEnabledInScope() {
        Set<String> installed = Set.of(WatchPlugins.WATCH4, WatchPlugins.WATCH6,
            WatchPlugins.WATCH7, WatchPlugins.UNIFIED);
        assertEquals(WatchPlugins.WATCH7, WatchPlugins.choose(installed, null));
        assertEquals(WatchPlugins.WATCH6, WatchPlugins.choose(installed, Set.of(WatchPlugins.WATCH6)));
        assertEquals(WatchPlugins.UNIFIED, WatchPlugins.choose(installed, Set.of(WatchPlugins.UNIFIED)));
        assertEquals(WatchPlugins.WATCH4, WatchPlugins.choose(installed, Set.of(WatchPlugins.WATCH4)));
    }

    @Test public void prefersAConcreteManagerOverTheUnifiedFallback() {
        assertEquals(WatchPlugins.WATCH7,
            WatchPlugins.choose(Set.of(WatchPlugins.WATCH7, WatchPlugins.UNIFIED), null));
        assertEquals(WatchPlugins.UNIFIED,
            WatchPlugins.choose(Set.of(WatchPlugins.UNIFIED), null));
    }
}
