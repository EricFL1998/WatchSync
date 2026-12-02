package io.github.watchsync;

import java.util.Collections;
import java.util.Set;

final class WatchLink {
    private WatchLink() {}

    static String freshState(String value, long stamp, long now) {
        if (stamp <= 0 || now < stamp || now - stamp > 100_000L) return "unavailable";
        return "connected".equals(value) || "disconnected".equals(value) || "unverified".equals(value)
            ? value : "unavailable";
    }

    static String transportState(Set<String> connected, Set<String> clockPeers) {
        if (connected.isEmpty()) return "disconnected";
        return Collections.disjoint(connected, clockPeers) ? "unverified" : "connected";
    }
}
