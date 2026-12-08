package io.github.watchsync;

import android.content.Context;
import android.content.res.Resources;

/** Watch mode titles come from the HyperModes resources so they follow its translations. */
final class ModeNames {
    private static volatile Resources resources;

    private ModeNames() { }

    static void attach(Context context) {
        if (resources != null || context == null) return;
        try {
            resources = context.getPackageManager()
                .getResourcesForApplication(HyperModesSource.PACKAGE);
        } catch (Exception | LinkageError unavailable) {
            resources = null;
        }
    }

    static String resolve(String sourceId, String fallback) {
        Resources current = resources;
        if (current == null || sourceId == null || sourceId.isBlank()) return fallback;
        try {
            int id = current.getIdentifier("mode_" + sourceId, "string", HyperModesSource.PACKAGE);
            if (id == 0) return fallback;
            String name = current.getString(id);
            return name == null || name.isBlank() ? fallback : name;
        } catch (Exception | LinkageError unavailable) {
            return fallback;
        }
    }
}
