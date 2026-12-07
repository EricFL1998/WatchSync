package io.github.watchsync;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

final class BridgeAccess {
    private BridgeAccess() { }

    static void grant(Context context) {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
        java.util.List<String> packages = new java.util.ArrayList<>(WatchPlugins.installedManagers(context));
        packages.addAll(java.util.List.of(Config.CLOCK, Config.CAMERA, Config.XIAOMI_HEALTH,
            Config.XIAOMI_BLUETOOTH, Config.NOTES_APP, Config.RECORDER_APP, Config.SAMSUNG_HEALTH,
            HyperModesSource.PACKAGE));
        for (String pkg : packages) {
            if (Config.trustedForSync(Config.info(context, pkg), pkg)) {
                try {
                    context.grantUriPermission(pkg, SyncProvider.URI, flags);
                } catch (RuntimeException e) {
                    Log.w("WatchSync", "Unable to refresh bridge URI permission for " + pkg, e);
                }
            }
        }
    }
}
