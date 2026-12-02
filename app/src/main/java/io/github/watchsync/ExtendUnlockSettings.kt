package io.github.watchsync

import android.app.Activity
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings

internal object ExtendUnlockSettings {
    private const val GOOGLE_PLAY_SERVICES = "com.google.android.gms"
    private const val GOOGLE_ENTRY = "com.google.android.gms.trustagent.TrustAgentSearchEntryPointActivity"
    private val googleCertificate = PairingPolicy.GOOGLE_SIGNER
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun screenLockSet(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    private fun hasGooglePlayServices(context: Context): Boolean {
        val info = Config.info(context, GOOGLE_PLAY_SERVICES)
        return info?.applicationInfo?.enabled == true && context.packageManager.hasSigningCertificate(
            GOOGLE_PLAY_SERVICES, googleCertificate, PackageManager.CERT_INPUT_SHA256,
        )
    }

    fun hasGoogleEntry(context: Context): Boolean {
        if (!hasGooglePlayServices(context)) return false
        val component = ComponentName(GOOGLE_PLAY_SERVICES, GOOGLE_ENTRY)
        val activity = try {
            context.packageManager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            return false
        } catch (_: SecurityException) {
            return false
        }
        return activity.enabled && activity.applicationInfo.enabled
    }

    fun canOpenViaSystemUi(context: Context, systemUiScoped: Boolean): Boolean =
        systemUiScoped && hasGoogleEntry(context)

    fun openViaSystemUi(context: Context): Boolean = try {
        val intent = Intent(ExtendUnlockHook.ACTION_WAKE_TRUST_AGENT).setPackage(Config.SYSTEM_UI)
        context.sendBroadcast(intent)
        true
    } catch (_: SecurityException) {
        false
    }

    fun canOpenDirectly(context: Context): Boolean = directIntent(context) != null

    private fun directIntent(context: Context): Intent? {
        val manager = context.packageManager
        if (!hasGooglePlayServices(context)) return null
        val component = ComponentName(GOOGLE_PLAY_SERVICES, GOOGLE_ENTRY)
        val activity = try {
            manager.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } catch (_: PackageManager.NameNotFoundException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        if (!activity.exported || !activity.enabled || !activity.applicationInfo.enabled) return null
        if (activity.permission != null && context.checkSelfPermission(activity.permission) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return Intent().setComponent(component)
    }

    fun openDirectly(activity: Activity): Boolean =
        directIntent(activity)?.let { launch(activity, it) } == true

    fun openScreenLockSettings(activity: Activity): Boolean =
        openSystemSettings(activity, DevicePolicyManager.ACTION_SET_NEW_PASSWORD) || openSecuritySettings(activity)

    fun openSecuritySettings(activity: Activity): Boolean = openSystemSettings(activity, Settings.ACTION_SECURITY_SETTINGS)

    private fun openSystemSettings(activity: Activity, action: String): Boolean {
        val intent = Intent(action)
        val resolver = activity.packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(
            (PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY).toLong(),
        ))?.activityInfo ?: return false
        return launch(activity, intent.setClassName(resolver.packageName, resolver.name))
    }

    private fun launch(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
