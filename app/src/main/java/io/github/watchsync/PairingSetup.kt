package io.github.watchsync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

internal object PairingSetup {
    private const val JOB_ID = 0x517
    private const val BOOT_ENABLED = "boot_enabled"
    private const val REPORT = "last_report"
    private const val ATTEMPT = "last_prepare_attempt"
    private const val BOOT_REPORT = "boot_report"
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    var running by mutableStateOf(false)
        private set
    var report by mutableStateOf<JSONObject?>(null)
        private set
    var attempt by mutableStateOf<JSONObject?>(null)
        private set
    var managed by mutableStateOf<Set<String>>(emptySet())
        private set
    var bootReport by mutableStateOf<JSONObject?>(null)
        private set
    var reapplyAtBoot by mutableStateOf(false)
        private set

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PairingPolicy.SETTINGS, Context.MODE_PRIVATE)

    fun refresh(context: Context) {
        val store = prefs(context)
        val previous = store.getString(REPORT, null)?.let(::decode)
        report = previous?.takeUnless { it.has("problem") }
        attempt = store.getString(ATTEMPT, null)?.let(::decode) ?: previous
        managed = store.getStringSet(PairingPolicy.MANAGED, emptySet()).orEmpty().toSet()
        bootReport = store.getString(BOOT_REPORT, null)?.let(::decode)
        reapplyAtBoot = store.getBoolean(BOOT_ENABLED, false)
    }

    fun prepare(context: Context, options: SharedPreferences?, done: (Set<String>) -> Unit) {
        if (running) return
        val app = context.applicationContext
        val selected = selectedAccess(options)
        running = true
        executor.execute {
            val result = runAsRoot(app, boot = false, targets = selected.map { it.name })
            val prepared = result.rows().asSequence()
                .filter { it.optString("state") == "prepared" }
                .map { it.getString("package") }.toSet()
            main.post {
                val store = prefs(app)
                val change = store.edit().putString(ATTEMPT, result.toString())
                var targets = prepared
                if (prepared.isNotEmpty()) {
                    if (targets.none { PairingPolicy.role(it) == PairingPolicy.Role.MANAGER }) {
                        val unresolved = result.rows().filter { it.optString("state") == "inactive_manager" }
                            .map { it.optString("package") }.toSet()
                        targets = targets + store.getStringSet(PairingPolicy.MANAGED, emptySet()).orEmpty()
                            .intersect(unresolved)
                    }
                    change.putString(REPORT, result.toString())
                    change.putStringSet(PairingPolicy.MANAGED, targets)
                    if (!store.contains(BOOT_ENABLED)) change.putBoolean(BOOT_ENABLED, true)
                }
                change.apply()
                running = false
                refresh(app)
                done(targets)
            }
        }
    }

    private fun selectedAccess(options: SharedPreferences?): Set<PairingPolicy.Access> = buildSet {
        if (options == null) return@buildSet
        fun enabled(key: String, default: Boolean = false) = Config.enabled(options, key, default)
        if (enabled(Config.SMS)) add(PairingPolicy.Access.SMS)
        if (enabled(Config.EVENTS, true)) {
            add(PairingPolicy.Access.CALENDAR_READ)
            if (enabled(Config.EVENT_WRITES, true)) add(PairingPolicy.Access.CALENDAR_WRITE)
        }
        if (enabled(Config.RECORDINGS)) add(PairingPolicy.Access.RECORDINGS)
        if (enabled(Config.DND)) add(PairingPolicy.Access.DND)
        val clockAlerts = enabled(Config.TIMERS) || (enabled(Config.ALARMS) && enabled(Config.RING))
        if (clockAlerts || enabled(Config.MSG, true) || enabled(Config.CALENDAR, true) ||
            enabled(Config.NOTES, true)) add(PairingPolicy.Access.NOTIFICATION_LISTENER)
    }

    fun setBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(BOOT_ENABLED, enabled).apply()
        if (!enabled) context.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        refresh(context)
    }

    fun scheduleBoot(context: Context) {
        if (!prefs(context).getBoolean(BOOT_ENABLED, false)) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, PairingBootJob::class.java))
            .setMinimumLatency(12_000)
            .setOverrideDeadline(90_000)
            .build()
        if (context.getSystemService(JobScheduler::class.java).schedule(job) != JobScheduler.RESULT_SUCCESS) {
            prefs(context).edit().putString(BOOT_REPORT, problem("schedule_failed").toString()).apply()
        }
    }

    fun executeBoot(context: Context, done: () -> Unit): Future<*> {
        val app = context.applicationContext
        return executor.submit {
            val store = prefs(app)
            val managed = store.getStringSet(PairingPolicy.MANAGED, emptySet()).orEmpty()
            if (store.getBoolean(BOOT_ENABLED, false) && managed.isNotEmpty()) {
                val result = runAsRoot(app, boot = true,
                    targets = managed.filter { PairingPolicy.role(it) != PairingPolicy.Role.OTHER })
                if (!Thread.currentThread().isInterrupted) {
                    store.edit().putString(BOOT_REPORT, result.toString()).apply()
                }
            }
            main.post {
                refresh(app)
                done()
            }
        }
    }

    private fun runAsRoot(context: Context, boot: Boolean, targets: List<String>): JSONObject {
        var output: File? = null
        var process: java.lang.Process? = null
        return try {
            val log = File.createTempFile("pairing-", ".log", context.cacheDir)
            output = log
            val args = listOf(
                "/system/bin/app_process", "/system/bin", PairingRootMain::class.java.name,
                if (boot) "boot" else "prepare", (Process.myUid() / 100_000).toString(),
            ) + targets
            val shell = "CLASSPATH=" + quote(context.applicationInfo.sourceDir) + " exec " +
                args.joinToString(" ") { quote(it) }
            process = ProcessBuilder("su", "-c", shell)
                .redirectErrorStream(true).redirectOutput(log).start()
            if (!process.waitFor(100, TimeUnit.SECONDS)) return problem("timeout")
            val result = log.useLines { lines -> lines.firstOrNull { it.startsWith(PairingRootMain.MARKER) } }
            val parsed = result?.removePrefix(PairingRootMain.MARKER)?.let(::decode)
            parsed ?: problem(if (process.exitValue() == 0) "system_unavailable" else "root_required")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            problem("interrupted")
        } catch (_: java.io.IOException) {
            problem("root_required")
        } finally {
            process?.destroyForcibly()
            output?.delete()
        }
    }

    private fun quote(arg: String) = "'" + arg.replace("'", "'\"'\"'") + "'"
    private fun problem(cause: String) = JSONObject().put("problem", cause).put("checkedAt", System.currentTimeMillis())
    private fun decode(value: String): JSONObject? = runCatching { JSONObject(value) }.getOrNull()

    fun JSONObject.rows(): List<JSONObject> {
        val records = optJSONArray("rows") ?: JSONArray()
        return (0 until records.length()).mapNotNull { records.optJSONObject(it) }
    }
}

class PairingBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Intent.ACTION_BOOT_COMPLETED != intent.action) return
        runCatching { BridgeAccess.grant(context) }
        runCatching { PhoneDnd.restoreDeadline(context) }
        runCatching {
            val extras = android.os.Bundle().apply { putBoolean("force", true) }
            SyncProvider.call(context, "routines_sync", null, extras)
        }
        PairingSetup.scheduleBoot(context)
    }
}

class PairingBootJob : JobService() {
    private var task: Future<*>? = null
    private var active: JobParameters? = null

    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        task = PairingSetup.executeBoot(this) {
            if (active == params) {
                active = null
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active = null
        task?.cancel(true)
        task = null
        return false
    }
}
