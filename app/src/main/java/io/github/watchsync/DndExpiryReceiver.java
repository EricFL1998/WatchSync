package io.github.watchsync;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Clears only the module's timed rule, using the saved deadline to ignore an old alarm. */
public final class DndExpiryReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        try {
            PhoneDnd.restoreDeadline(context);
        } catch (RuntimeException unavailable) {
            Log.w("WatchSync", "Timed watch Do Not Disturb rule unavailable", unavailable);
        }
    }
}
