package io.github.watchsync

import android.os.Bundle
import android.os.SystemClock
import io.github.ericfl1998.hypermodes.sdk.ActionHandler
import io.github.ericfl1998.hypermodes.sdk.ActionRegistry
import io.github.ericfl1998.hypermodes.sdk.ActionResult
import io.github.ericfl1998.hypermodes.sdk.HyperModesActionService
import io.github.ericfl1998.hypermodes.sdk.ReceiptStatus
import org.json.JSONObject

/**
 * Exposes Galaxy Watch controls to HyperModes through the third-party action SDK.
 * Commands are sent to the watch's own Routines action handlers
 * (`/routine/actionHandler/runAction`), the same controls used by Samsung modes and routines.
 */
class WatchActionService : HyperModesActionService() {

    private val actionTags = mapOf(
        "set_always_on_display" to "aod",
        "set_raise_to_wake" to "wake_on_wrist_up",
        "set_touch_wake" to "wake_on_touch_screen",
        "set_bezel_wake" to "wake_on_by_bezel",
        "set_watch_dnd" to "dnd",
        "set_power_saving" to "power_saving"
    )

    override fun registerActions(registry: ActionRegistry) {
        for ((actionId, tag) in actionTags) {
            registry.register(actionId, 1, ActionHandler { params, deadline ->
                val enabled = params.getBoolean("enabled")
                    ?: return@ActionHandler ActionResult(
                        ReceiptStatus.INVALID_ARGUMENT,
                        fieldId = "enabled",
                        message = "enabled is required"
                    )
                applyWatchAction(tag, enabled, deadline)
            })
        }
    }

    private fun applyWatchAction(
        tag: String,
        enabled: Boolean,
        deadlineElapsedRealtimeMs: Long
    ): ActionResult {
        val paramJson = JSONObject().apply {
            put("toggle_value", JSONObject().apply {
                put("TYPE", "BOOLEAN")
                put("VALUE", enabled.toString())
            })
        }.toString()
        val extras = Bundle().apply {
            putString("action_tag", tag)
            putString("param_json", paramJson)
        }
        val commandId = try {
            SyncProvider.call(this, "watch_setting_apply", null, extras).getString("id")
        } catch (_: RuntimeException) {
            null
        } ?: return ActionResult(
            ReceiptStatus.USER_ACTION_REQUIRED,
            message = getString(R.string.sdk_watch_unavailable)
        )

        val now = SystemClock.elapsedRealtime()
        val waitUntil = minOf(deadlineElapsedRealtimeMs - 500L, now + 8_500L)
        try {
            while (SystemClock.elapsedRealtime() < waitUntil) {
                val result = try {
                    SyncProvider.call(this, "watch_setting_poll", commandId, null)
                } catch (_: RuntimeException) {
                    Bundle.EMPTY
                }
                if (result.containsKey("ok")) {
                    if (result.getBoolean("ok", false)) {
                        return ActionResult(ReceiptStatus.SUCCESS)
                    }
                    return when (result.getString("error")) {
                        "watch_unavailable" -> ActionResult(
                            ReceiptStatus.USER_ACTION_REQUIRED,
                            message = getString(R.string.sdk_watch_connect_required)
                        )
                        "action_timeout" -> ActionResult(
                            ReceiptStatus.USER_ACTION_REQUIRED,
                            message = getString(R.string.sdk_watch_timeout)
                        )
                        else -> {
                            val custom = result.getInt("custom_error_code", 0)
                            val message = when (custom) {
                                1001 -> getString(R.string.sdk_watch_power_saving_blocked)
                                10001 -> getString(R.string.sdk_watch_sleep_mode_blocked)
                                else -> getString(R.string.sdk_watch_write_failed)
                            }
                            ActionResult(ReceiptStatus.FAILED, message = message)
                        }
                    }
                }
                try {
                    Thread.sleep(100L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        } finally {
            try {
                SyncProvider.call(this, "watch_setting_cancel", commandId, null)
            } catch (_: RuntimeException) {
            }
        }
        return ActionResult(
            ReceiptStatus.USER_ACTION_REQUIRED,
            message = getString(R.string.sdk_watch_timeout)
        )
    }
}
