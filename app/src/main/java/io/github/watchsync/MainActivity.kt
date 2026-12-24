package io.github.watchsync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.window.WindowDialog

class MainActivity : ComponentActivity() {
    private val local by lazy { getSharedPreferences("bridge_state", MODE_PRIVATE) }
    private var message by mutableStateOf<String?>(null)
    private var revision by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticLog.init(this)
        enableEdgeToEdge(
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        FrameworkConnection.connect()
        setContent {
            val theme = remember { ThemeController(ColorSchemeMode.System) }
            MiuixTheme(controller = theme) {
                Screen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        BridgeAccess.grant(this)
        PairingSetup.refresh(this)
        PairingSetup.ensureBackgroundKeepalive(this, FrameworkConnection.binding?.preferences)
        revision++
    }

    @Composable
    private fun Screen() {
        val statusScroll = MiuixScrollBehavior()
        val syncScroll = MiuixScrollBehavior()
        val healthScroll = MiuixScrollBehavior()
        val statusList = rememberLazyListState()
        val syncList = rememberLazyListState()
        val healthList = rememberLazyListState()
        val pagerState = rememberPagerState { 3 }
        val scope = rememberCoroutineScope()
        var expanded by rememberSaveable { mutableStateOf(arrayListOf<Int>()) }
        var activeGuide by rememberSaveable { mutableStateOf<String?>(null) }
        if (activeGuide == "sms") {
            WatchSmsGuideScreen(
                onBack = { activeGuide = null },
                onOpenPluginSettings = { openPluginSettings() },
            )
            return
        }
        if (activeGuide == "diagnostics") {
            DiagnosticLogScreen(onBack = { activeGuide = null })
            return
        }
        if (activeGuide == "camera") {
            WatchCameraGuideScreen(
                onBack = { activeGuide = null },
                onOpenPluginSettings = { openPluginSettings() },
                onOpenCameraSettings = { openPackageSettings(Config.CAMERA) },
                onOpenWearable = { openWearable() },
            )
            return
        }
        fun toggleCategory(id: Int) {
            expanded = ArrayList(if (id in expanded) expanded - id else expanded + id)
        }
        val binding = FrameworkConnection.binding
        val preferences = binding?.preferences
        LaunchedEffect(preferences, preferences?.getBoolean(Config.SUPER_ISLAND, false)) {
            PairingSetup.ensureBackgroundKeepalive(this@MainActivity, preferences)
        }
        val clock = remember(revision) { Config.info(this, Config.CLOCK) }
        val notes = remember(revision) { Config.info(this, Config.NOTES_APP) }
        val xiaomiCalendar = remember(revision) { Config.info(this, Config.CALENDAR_APP) }
        val xiaomiWeather = remember(revision) { Config.info(this, Config.WEATHER_APP) }
        val xiaomiRecorder = remember(revision) { Config.info(this, Config.RECORDER_APP) }
        val xiaomiBluetooth = remember(revision) { Config.info(this, Config.XIAOMI_BLUETOOTH) }
        val camera = remember(revision) { Config.info(this, Config.CAMERA) }
        val watchPackage = remember(binding, revision) {
            WatchPlugins.active(this@MainActivity, binding?.scope) ?: Config.WATCH
        }
        val plugin = remember(revision, watchPackage) { Config.info(this, watchPackage) }
        val unified = remember(revision) { Config.info(this, Config.UNIFIED) }
        val health = remember(revision) { Config.info(this, Config.SHM) }
        val xiaomiHealth = remember(revision) { Config.info(this, Config.XIAOMI_HEALTH) }
        val samsungHealth = remember(revision) { Config.info(this, Config.SAMSUNG_HEALTH) }
        val healthService = remember(revision) { Config.info(this, Config.HEALTH_SERVICE) }
        val hyperModesInstalled = remember(revision) { HyperModesSource.isSupported(this) }
        val hyperModesBackgroundControl = remember(revision) { HyperModesSource.hasBackgroundControl(this) }
        val routinesHostStatus = remember(revision) { Config.routinesHostStatusOf(this) }
        val routinesTransportReady = routinesHostStatus == Config.RoutinesHostStatus.TRANSPORT_READY
        val stockClock = remember(revision) { Config.info(this, Config.SAMSUNG_CLOCK) }
        val hasPolicy = remember(revision) { PhoneDnd.read(this).getBoolean("access") }
        val hasXiaomiSms = remember(revision) {
            android.provider.Telephony.Sms.getDefaultSmsPackage(this) == "com.android.mms"
        }
        val canUseSms = hasXiaomiSms && remember(revision) { MessagesBridge.pluginHasSmsPermissions(this) }
        val calendarRead = remember(revision) { pluginHasPermission(android.Manifest.permission.READ_CALENDAR) }
        val calendarWrite = remember(revision) { pluginHasPermission(android.Manifest.permission.WRITE_CALENDAR) }
        val eventsEnabled = preferences?.let { Config.enabled(it, Config.EVENTS, true) } == true
        val shiftAppReady = Config.trustedForSync(xiaomiCalendar, Config.CALENDAR_APP)
        val shiftsScoped = binding?.scope?.contains(Config.CALENDAR_APP) == true
        val shiftPermissions = remember(revision) {
            packageHasPermission(Config.CALENDAR_APP, android.Manifest.permission.READ_CALENDAR) &&
                packageHasPermission(Config.CALENDAR_APP, android.Manifest.permission.WRITE_CALENDAR)
        }
        val shiftsEnabled = preferences?.let { Config.enabled(it, Config.SHIFTS, false) } == true
        val supported = Config.trustedForSync(plugin, watchPackage)
        val clockSupported = Config.trustedForSync(clock, Config.CLOCK)
        val watchScoped = binding?.scope?.contains(watchPackage) == true
        val clockScoped = binding?.scope?.contains(Config.CLOCK) == true
        val cameraScoped = binding?.scope?.contains(Config.CAMERA) == true
        val cameraSupported = Config.trustedForSync(camera, Config.CAMERA)
        val cameraNearby = remember(revision) { packageHasPermission(Config.CAMERA, android.Manifest.permission.BLUETOOTH_CONNECT) }
        val pluginNearby = remember(revision) { pluginHasPermission(android.Manifest.permission.BLUETOOTH_CONNECT) }
        val clockAvailable = watchScoped && clockScoped && clockSupported && supported && stockClock == null
        val notificationsAvailable = watchScoped && supported
        val hasHealthScope = binding?.scope?.contains(Config.SHM) == true
        val hasXiaomiHealthScope = binding?.scope?.contains(Config.XIAOMI_HEALTH) == true
        val xiaomiHealthReady = hasXiaomiHealthScope && Config.trustedForSync(xiaomiHealth, Config.XIAOMI_HEALTH)
        val samsungHealthScoped = binding?.scope?.contains(Config.SAMSUNG_HEALTH) == true
        val samsungHealthDataSupported = Config.trustedForSync(samsungHealth, Config.SAMSUNG_HEALTH)
        val healthServiceScoped = binding?.scope?.contains(Config.HEALTH_SERVICE) == true
        val healthServiceSupported = Config.trustedForSync(healthService, Config.HEALTH_SERVICE)
        val readSettings = revision
        val alarmsEnabled = preferences?.let { Config.enabled(it, Config.ALARMS, false) } == true
        val sleepSyncEnabled = preferences?.let { Config.sleepSyncEnabled(it) } == true
        val hyperModesCinemaEnabled = preferences?.let { Config.enabled(it, Config.HYPERMODES_CINEMA, false) } == true
        val hyperModesModesEnabled = preferences?.let { Config.enabled(it, Config.HYPERMODES_MODES, false) } == true
        val hyperModesAutomationsEnabled = preferences?.let { Config.enabled(it, Config.HYPERMODES_AUTOMATIONS, false) } == true
        var runtime by remember { mutableStateOf(RuntimeStatus()) }

        LaunchedEffect(binding, readSettings) {
            if (preferences != null) {
                updateWatchDndPermission(preferences)
                updateWeatherPermission(preferences)
                updateRoutinesTransportPermissions(preferences, force = false)
                configureHealthData(preferences.getBoolean(Config.XIAOMI_HEALTH_DATA, false)
                    && xiaomiHealthReady && samsungHealthDataSupported && samsungHealthScoped)
                configureScaleExport(preferences, xiaomiHealthReady && samsungHealthDataSupported && samsungHealthScoped)
            }
            while (true) {
                val hyperModes = if ((sleepSyncEnabled || hyperModesCinemaEnabled
                        || hyperModesModesEnabled || hyperModesAutomationsEnabled)
                        && hyperModesInstalled) withContext(Dispatchers.IO) {
                    HyperModesSource.read(this@MainActivity, true)
                } else null
                runtime = RuntimeStatus(
                    local.getString("status_clock", null)?.let(::localizeStatus),
                    local.getString("status_watch", null)?.let(::localizeStatus),
                    local.getString("status_modes", null)?.let(::localizeStatus),
                    local.getString("status_sleep", null)?.let(::localizeStatus),
                    local.getString("status_connection", null),
                    local.getLong("status_time_connection", 0),
                    local.getString("status_camera", null),
                    local.getLong("status_time_camera", 0),
                    local.getString("status_camera_gate", null),
                    local.getString("status_camera_preview", null),
                    local.getString("status_weather", null)?.takeIf {
                        System.currentTimeMillis() - local.getLong("status_time_weather", 0) in 0..100_000
                    },
                    runCatching { SyncProvider.call(this@MainActivity, "todo_ready", null, null)
                        ?.getBoolean("ready") == true }.getOrDefault(false),
                    hyperModes,
                    local.getString("status_hypermodes", null),
                    local.getString(RoutinesTransportBridge.STATUS_KEY, null),
                    local.getString("status_buds", null),
                )
                delay(1500)
            }
        }

        val connection = watchConnection(binding != null, supported, watchScoped, runtime)
        val background = watchGlassBackground()
        val band = remember(background) { GlassTopAppBarDefaults.bandBrush(background) }
        val backdrop = if (LocalView.current.isHardwareAccelerated && isRuntimeShaderSupported()) {
            rememberLayerBackdrop(backgroundColor = background)
        } else null
        Scaffold(
            containerColor = background,
            topBar = {
                val page = pagerState.currentPage
                val scroll = when (page) {
                    0 -> statusScroll
                    1 -> syncScroll
                    else -> healthScroll
                }
                val title = when (page) {
                    0 -> R.string.app_name
                    1 -> R.string.tab_sync
                    else -> R.string.health
                }
                GlassTopAppBar(
                    title = getString(title),
                    scrollBehavior = scroll,
                    progressiveBlur = backdrop != null,
                    backdrop = backdrop,
                    bandBrush = band,
                )
            },
            bottomBar = {
                WatchGlassNavigation(backdrop, selected = pagerState.currentPage, onSelected = { target ->
                    scope.launch { pagerState.animateScrollToPage(target) }
                })
            },
        ) { insets ->
            val direction = LocalLayoutDirection.current
            HorizontalPager(
                state = pagerState,
                // These three tabs stay composed so a swipe does not have to build another page.
                beyondViewportPageCount = pagerState.pageCount - 1,
                modifier = Modifier.fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .watchGlassBackdrop(background)
                    .padding(
                        start = insets.calculateStartPadding(direction),
                        end = insets.calculateEndPadding(direction),
                    ),
            ) { page ->
            val pageScroll = when (page) {
                0 -> statusScroll
                1 -> syncScroll
                else -> healthScroll
            }
            val pageList = when (page) {
                0 -> statusList
                1 -> syncList
                else -> healthList
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize().nestedScroll(pageScroll.nestedScrollConnection),
                state = pageList,
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(
                    start = 18.dp,
                    top = insets.calculateTopPadding() + 4.dp,
                    end = 18.dp,
                    bottom = insets.calculateBottomPadding() + 20.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (page == 0) {
                    item("connection") {
                        ConnectionCard(connection, message) { checkSetup() }
                    }
                    item("pairing_health") {
                        ExpandableGroup(R.string.pairing_setup, getString(R.string.pairing_group_summary), expanded, ::toggleCategory) {
                            PairingHealth(binding, revision)
                        }
                    }
                    item("requirements") {
                        SettingsGroup(getString(R.string.section_module)) {
                            ArrowPreference(
                                title = if (binding == null) getString(R.string.lsposed_setup) else getString(R.string.lsposed_version, binding.api),
                                summary = if (binding == null) getString(R.string.enable_module)
                                else getString(R.string.module_connected),
                                onClick = { openManager() },
                            )
                            ArrowPreference(
                                title = getString(R.string.diagnostics),
                                summary = getString(R.string.diagnostics_summary),
                                onClick = { activeGuide = "diagnostics" },
                            )
                            ArrowPreference(
                                title = getString(R.string.watch_plugin),
                                summary = when {
                                    supported && watchScoped -> getString(R.string.version_scope, plugin?.versionName.orEmpty())
                                    supported -> getString(R.string.enable_watch_scope)
                                    plugin != null -> getString(R.string.original_app_required)
                                    unified != null -> getString(R.string.unified_detected)
                                    else -> getString(R.string.pair_to_install)
                                },
                                onClick = { openWatchApp() },
                            )
                            if (stockClock != null) {
                                BasicComponent(title = getString(R.string.samsung_clock_detected),
                                    summary = getString(R.string.samsung_clock_summary))
                            }
                        }
                    }
                    if (runtime.clock != null || runtime.watch != null || runtime.modes != null || runtime.sleep != null) {
                        item("recent") {
                            SettingsGroup(getString(R.string.section_recent)) {
                                runtime.clock?.let { BasicComponent(title = getString(R.string.xiaomi_clock), summary = it) }
                                runtime.watch?.let { BasicComponent(title = getString(R.string.alarm_bridge), summary = it) }
                                runtime.modes?.let { BasicComponent(title = getString(R.string.dnd), summary = it) }
                                runtime.sleep?.let { BasicComponent(title = getString(R.string.hypermodes_sleep), summary = it) }
                            }
                        }
                    }
                } else if (page == 1) {
                    item("clock") {
                        ExpandableGroup(R.string.clock, getString(R.string.clock_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.CLOCK, preferences) {
                            Feature(preferences, Config.ALARMS, getString(R.string.alarm_list),
                                getString(R.string.alarm_list_summary),
                                available = clockAvailable)
                            Feature(preferences, Config.RING, getString(R.string.alarm_alerts),
                                getString(R.string.alarm_alerts_summary),
                                available = clockAvailable && alarmsEnabled)
                            Feature(preferences, Config.TIMERS, getString(R.string.timer_alerts),
                                getString(R.string.timer_alerts_summary),
                                available = clockAvailable)
                            Feature(preferences, Config.BEDTIME, getString(R.string.bedtime_alarm),
                                getString(R.string.bedtime_alarm_summary),
                                available = clockAvailable)
                            Feature(preferences, Config.WORLD, getString(R.string.world_clocks),
                                getString(R.string.world_clocks_summary),
                                available = clockAvailable && WorldClockBridge.isReady())
                        }
                    }
                    item("messages") {
                        ExpandableGroup(R.string.messages, getString(R.string.messages_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.MESSAGES, preferences) {
                            Feature(preferences, Config.SMS, getString(R.string.native_sms),
                                if (canUseSms) getString(R.string.native_sms_summary)
                                else getString(R.string.native_sms_setup),
                                available = notificationsAvailable && hasXiaomiSms)
                            ArrowPreference(
                                title = getString(R.string.watch_sms_guide_entry),
                                summary = getString(R.string.watch_sms_guide_entry_summary),
                                onClick = { activeGuide = "sms" },
                            )
                            if (hasXiaomiSms && !canUseSms) {
                                ArrowPreference(
                                    title = getString(R.string.sms_permissions_open),
                                    onClick = { openPluginSettings() },
                                )
                            }
                            Feature(preferences, Config.MSG, getString(R.string.mirrored_messages),
                                getString(R.string.mirrored_messages_summary),
                                available = notificationsAvailable, stockDefault = true)
                        }
                    }
                    item("calendar") {
                        ExpandableGroup(R.string.calendar, getString(R.string.calendar_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.CALENDAR, preferences) {
                            Feature(preferences, Config.EVENTS, getString(R.string.events),
                                if (calendarRead) getString(R.string.events_summary)
                                else getString(R.string.events_setup),
                                available = notificationsAvailable, stockDefault = true)
                            Feature(preferences, Config.EVENT_WRITES, getString(R.string.watch_edits),
                                getString(R.string.watch_edits_summary),
                                available = notificationsAvailable && calendarWrite && eventsEnabled, stockDefault = true)
                            val shiftsAvailable = notificationsAvailable && calendarRead && eventsEnabled
                                && shiftAppReady && shiftsScoped && shiftPermissions
                            Feature(preferences, Config.SHIFTS, getString(R.string.xiaomi_shifts),
                                getString(when {
                                    !shiftAppReady -> R.string.xiaomi_shifts_build
                                    !shiftsScoped -> R.string.xiaomi_shifts_scope
                                    !shiftPermissions -> R.string.xiaomi_shifts_permissions
                                    !eventsEnabled -> R.string.xiaomi_shifts_events
                                    else -> R.string.xiaomi_shifts_summary
                                }),
                                available = shiftsAvailable)
                            Feature(preferences, Config.SHIFT_ALERTS, getString(R.string.xiaomi_shift_alerts),
                                getString(R.string.xiaomi_shift_alerts_summary),
                                available = shiftsAvailable && shiftsEnabled)
                            if (shiftAppReady && (shiftsEnabled || !shiftPermissions)) {
                                ArrowPreference(
                                    title = getString(if (shiftPermissions) R.string.xiaomi_shifts_open
                                        else R.string.xiaomi_shifts_permissions_action),
                                    onClick = {
                                        if (shiftPermissions) openApp(Config.CALENDAR_APP)
                                        else openPackageSettings(Config.CALENDAR_APP)
                                    },
                                )
                            }
                            Feature(preferences, Config.CALENDAR, getString(R.string.mirrored_events),
                                getString(R.string.mirrored_events_summary),
                                available = notificationsAvailable, stockDefault = true)
                            if (supported && !calendarRead) {
                                ArrowPreference(title = getString(R.string.calendar_permissions), onClick = { openPluginSettings() })
                            }
                        }
                    }
                    item("modes") {
                        ExpandableGroup(R.string.modes, getString(R.string.modes_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.MODES, preferences) {
                            val sleepFallbackAvailable = notificationsAvailable && clockScoped && clockSupported
                            val sleepAvailable = if (hyperModesInstalled) notificationsAvailable else sleepFallbackAvailable
                            val activity = this@MainActivity
                            BasicComponent(
                                title = getString(R.string.modes_setup_guide_title),
                                summary = getString(R.string.modes_setup_guide_body),
                            )
                            ArrowPreference(
                                title = getString(R.string.modes_setup_hypermodes_action),
                                summary = getString(R.string.modes_setup_hypermodes_body),
                                onClick = { activity.openRelease("https://github.com/EricFL1998/HyperModes/releases/latest") },
                            )
                            ArrowPreference(
                                title = getString(R.string.modes_setup_sroutine_action),
                                summary = getString(R.string.modes_setup_sroutine_body),
                                onClick = { activity.openRelease("https://github.com/EricFL1998/SroutineSpoofer/releases/latest") },
                            )
                            if (!hyperModesInstalled) {
                                ArrowPreference(
                                    title = getString(R.string.install_hypermodes),
                                    summary = getString(R.string.install_hypermodes_summary),
                                    onClick = { activity.openRelease("https://github.com/EricFL1998/HyperModes/releases/latest") },
                                )
                            } else if (!hyperModesBackgroundControl && (sleepSyncEnabled || hyperModesModesEnabled)) {
                                ArrowPreference(
                                    title = getString(R.string.hypermodes_background_update),
                                    summary = getString(R.string.hypermodes_background_update_summary),
                                    onClick = { activity.openRelease("https://github.com/EricFL1998/HyperModes/releases/latest") },
                                )
                            }
                            if (Config.info(activity, "com.samsung.android.app.routines") == null) {
                                ArrowPreference(
                                    title = getString(R.string.install_routines_shell),
                                    summary = getString(R.string.install_routines_shell_summary),
                                    onClick = { activity.openRelease("https://github.com/EricFL1998/SroutineSpoofer/releases/latest") },
                                )
                            }
                            Feature(preferences, Config.HYPERMODES_SLEEP, getString(R.string.hypermodes_sleep),
                                getString(when {
                                    hyperModesInstalled -> R.string.hypermodes_sleep_summary
                                    !clockSupported -> R.string.sleep_fallback_clock_build
                                    !clockScoped -> R.string.sleep_fallback_clock_scope
                                    else -> R.string.sleep_fallback_summary
                                }),
                                available = sleepAvailable)
                            if (sleepSyncEnabled) {
                                if (hyperModesInstalled) {
                                    val snapshot = runtime.hyperModes
                                    BasicComponent(
                                        title = getString(when {
                                            snapshot == null -> R.string.hypermodes_waiting_source
                                            runtime.hyperModesStatus == "ready" -> R.string.hypermodes_sent
                                            runtime.hyperModesStatus == "idle" -> R.string.hypermodes_idle
                                            else -> R.string.hypermodes_waiting_watch
                                        }),
                                        summary = snapshot?.let {
                                            val modes = resources.getQuantityString(
                                                R.plurals.hypermodes_mode_count, it.modeCount(), it.modeCount(),
                                            )
                                            if (it.enabledRoutines() < 0) modes else {
                                                val routines = resources.getQuantityString(
                                                    R.plurals.hypermodes_routine_count, it.enabledRoutines(), it.enabledRoutines(),
                                                )
                                                getString(R.string.hypermodes_source_counts, modes, routines)
                                            }
                                        },
                                    )
                                } else {
                                    BasicComponent(
                                        title = runtime.sleep ?: getString(R.string.sleep_fallback_waiting),
                                    )
                                }
                            }
                            Feature(
                                preferences, Config.HYPERMODES_CINEMA, getString(R.string.hypermodes_cinema),
                                getString(when {
                                    !hyperModesInstalled -> R.string.hypermodes_missing
                                    !hyperModesBackgroundControl -> R.string.hypermodes_background_update_summary
                                    else -> R.string.hypermodes_cinema_summary
                                }),
                                available = notificationsAvailable && hyperModesInstalled && hyperModesBackgroundControl,
                            )
                            Feature(
                                preferences,
                                Config.HYPERMODES_MODES,
                                getString(R.string.hypermodes_modes),
                                getString(when {
                                    !hyperModesInstalled -> R.string.hypermodes_missing
                                    routinesTransportReady -> R.string.hypermodes_modes_summary
                                    routinesHostStatus == Config.RoutinesHostStatus.ABSENT -> R.string.hypermodes_automations_host_missing
                                    routinesHostStatus == Config.RoutinesHostStatus.UNVERIFIED -> R.string.hypermodes_automations_host_unverified
                                    routinesHostStatus == Config.RoutinesHostStatus.SIGNATURE_MISMATCH -> R.string.hypermodes_automations_signature_mismatch
                                    else -> R.string.hypermodes_modes_unavailable
                                }),
                                available = hyperModesInstalled && routinesTransportReady,
                            )
                            Feature(
                                preferences,
                                Config.HYPERMODES_AUTOMATIONS,
                                getString(R.string.hypermodes_automations),
                                getString(when {
                                    !hyperModesInstalled -> R.string.hypermodes_missing
                                    routinesTransportReady -> R.string.hypermodes_automations_summary
                                    routinesHostStatus == Config.RoutinesHostStatus.ABSENT -> R.string.hypermodes_automations_host_missing
                                    routinesHostStatus == Config.RoutinesHostStatus.UNVERIFIED -> R.string.hypermodes_automations_host_unverified
                                    routinesHostStatus == Config.RoutinesHostStatus.SIGNATURE_MISMATCH -> R.string.hypermodes_automations_signature_mismatch
                                    else -> R.string.hypermodes_automations_transport_unavailable
                                }),
                                available = hyperModesInstalled && routinesTransportReady,
                            )
                            if (hyperModesModesEnabled || hyperModesAutomationsEnabled) {
                                val snapshot = runtime.hyperModes
                                BasicComponent(
                                    title = getString(when {
                                        !routinesTransportReady || runtime.routinesTransportStatus == "host_unavailable" ->
                                            R.string.hypermodes_transport_host_unavailable
                                        snapshot == null || runtime.routinesTransportStatus == "waiting_source" ->
                                            R.string.hypermodes_waiting_source
                                        runtime.routinesTransportStatus == "ready" ->
                                            R.string.hypermodes_transport_ready
                                        else -> R.string.hypermodes_transport_waiting_watch
                                    }),
                                    summary = snapshot?.let {
                                        val modes = resources.getQuantityString(
                                            R.plurals.hypermodes_mode_count, it.modeCount(), it.modeCount(),
                                        )
                                        if (it.enabledRoutines() < 0) modes else {
                                            val routines = resources.getQuantityString(
                                                R.plurals.hypermodes_routine_count, it.enabledRoutines(), it.enabledRoutines(),
                                            )
                                            getString(R.string.hypermodes_source_counts, modes, routines)
                                        }
                                    },
                                )
                            }
                            Feature(preferences, Config.DND, getString(R.string.dnd_sync),
                                getString(R.string.dnd_summary),
                                available = notificationsAvailable && hasPolicy)
                            ArrowPreference(
                                title = getString(R.string.dnd_access),
                                summary = if (hasPolicy) getString(R.string.permission_granted) else getString(R.string.permission_grant),
                                onClick = { openIntent(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) },
                            )
                        }
                    }
                    item("alerts") {
                        ExpandableGroup(R.string.notifications, getString(R.string.notifications_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.NOTIFICATIONS, preferences) {
                            Feature(preferences, Config.SUPER_ISLAND, getString(R.string.super_island_live),
                                getString(R.string.super_island_live_summary),
                                available = notificationsAvailable)
                            Feature(preferences, Config.NOTES, getString(R.string.notes),
                                getString(R.string.notes_summary),
                                available = notificationsAvailable, stockDefault = true)
                            val notesSupported = Config.trustedForSync(notes, Config.NOTES_APP)
                            val notesScoped = binding?.scope?.contains(Config.NOTES_APP) == true
                            val todosAvailable = notificationsAvailable && notesSupported && notesScoped
                            val todosEnabled = preferences?.let { Config.enabled(it, Config.TODOS, false) } == true
                            Feature(preferences, Config.TODOS, getString(R.string.todos),
                                getString(when {
                                    !notesSupported -> R.string.todos_unsupported
                                    !notesScoped -> R.string.todos_scope
                                    else -> R.string.todos_summary
                                }),
                                available = todosAvailable)
                            Feature(preferences, Config.TODO_WRITES, getString(R.string.todos_writes),
                                getString(R.string.todos_writes_summary),
                                available = todosAvailable && todosEnabled)
                            if (todosEnabled) {
                                ArrowPreference(
                                    title = getString(R.string.todos_open_notes),
                                    summary = getString(if (runtime.todosReady) R.string.todos_ready else R.string.todos_waiting),
                                    onClick = { openApp(Config.NOTES_APP) },
                                )
                            }
                        }
                    }
                    item("camera") {
                        ExpandableGroup(R.string.camera_controller, getString(R.string.camera_controller_summary),
                            expanded, ::toggleCategory, Config.SyncCategory.CAMERA, preferences) {
                            val previewEnabled = preferences?.let { Config.enabled(it, Config.CAMERA_PREVIEW, false) } == true
                            Feature(preferences, Config.CAMERA_PREVIEW, getString(R.string.camera_preview),
                                when {
                                    !cameraSupported -> getString(R.string.camera_shutter_camera_build)
                                    !cameraScoped -> getString(R.string.camera_shutter_scope)
                                    !cameraNearby || !pluginNearby -> getString(R.string.camera_preview_nearby)
                                    else -> getString(R.string.camera_preview_summary)
                                }, available = notificationsAvailable && cameraScoped && cameraSupported
                                    && cameraNearby && pluginNearby)
                            ArrowPreference(
                                title = getString(R.string.watch_camera_guide_entry),
                                summary = getString(R.string.watch_camera_guide_entry_summary),
                                onClick = { activeGuide = "camera" },
                            )
                            if (notificationsAvailable && cameraSupported && !cameraNearby) {
                                ArrowPreference(title = getString(R.string.camera_nearby_settings),
                                    onClick = { openPackageSettings(Config.CAMERA) })
                            }
                            if (notificationsAvailable && !pluginNearby) {
                                ArrowPreference(title = getString(R.string.camera_plugin_nearby_settings),
                                    onClick = { openPluginSettings() })
                            }
                            if (previewEnabled) {
                                BasicComponent(title = getString(R.string.camera_preview_status),
                                    summary = getString(when (runtime.cameraPreview) {
                                        "waiting" -> R.string.camera_preview_waiting_phone
                                        "streaming" -> R.string.camera_preview_streaming
                                        "failed" -> R.string.camera_preview_failed
                                        "pairing" -> R.string.camera_preview_pairing
                                        "bg_launch_denied" -> R.string.camera_preview_bg_denied
                                        else -> R.string.camera_preview_waiting_watch
                                    }))
                            }
                            if (notificationsAvailable && runtime.cameraPreview == "bg_launch_denied") {
                                ArrowPreference(
                                    title = getString(R.string.camera_fix_bg_launch),
                                    summary = getString(R.string.camera_fix_bg_launch_summary),
                                    onClick = { PairingSetup.prepare(this@MainActivity, preferences) { checkSetup() } },
                                )
                            }
                            Feature(preferences, Config.CAMERA_OPEN, getString(R.string.camera_open),
                                if (cameraSupported) getString(R.string.camera_open_summary)
                                else getString(R.string.camera_shutter_camera_build),
                                available = notificationsAvailable && cameraSupported)
                            Feature(preferences, Config.CAMERA_SHUTTER, getString(R.string.camera_shutter),
                                when {
                                    !cameraSupported -> getString(R.string.camera_shutter_camera_build)
                                    !cameraScoped -> getString(R.string.camera_shutter_scope)
                                    else -> getString(R.string.camera_shutter_summary)
                                }, available = notificationsAvailable && cameraScoped && cameraSupported)
                            Feature(preferences, Config.CAMERA_PROBE, getString(R.string.camera_probe),
                                getString(R.string.camera_probe_summary), available = notificationsAvailable)
                            val probeEnabled = preferences?.let { Config.enabled(it, Config.CAMERA_PROBE, false) } == true
                            if (notificationsAvailable && probeEnabled) {
                                BasicComponent(
                                    title = getString(R.string.camera_probe_status),
                                    summary = cameraStatus(runtime),
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                                if (runtime.cameraGate == "unsupported_phone") {
                                    BasicComponent(title = getString(R.string.camera_probe_phone_gate))
                                } else if (previewEnabled && runtime.cameraGate == "bt_enabled") {
                                    BasicComponent(title = getString(R.string.camera_preview_advertised))
                                }
                            }
                        }
                    }
                    item("system_apps") {
                        ExpandableGroup(R.string.system_apps, getString(R.string.system_apps_summary), expanded, ::toggleCategory,
                            Config.SyncCategory.SYSTEM_APPS, preferences) {
                            val weatherSupported = Config.trustedForSync(xiaomiWeather, Config.WEATHER_APP)
                            val weatherScoped = binding?.scope?.contains(Config.WEATHER_APP) == true
                            val weatherEnabled = preferences?.let { Config.enabled(it, Config.WEATHER, false) } == true
                            Feature(preferences, Config.WEATHER, getString(R.string.xiaomi_weather),
                                getString(when {
                                    !weatherSupported -> R.string.xiaomi_weather_build
                                    !supported || !watchScoped -> R.string.xiaomi_weather_scope
                                    !weatherScoped -> R.string.xiaomi_weather_source_scope
                                    else -> R.string.xiaomi_weather_summary
                                }),
                                available = weatherSupported && weatherScoped && supported && watchScoped)
                            if (weatherEnabled || runtime.weather == "weather_restore_pending") {
                                BasicComponent(title = getString(when (runtime.weather) {
                                    XiaomiWeather.WAITING_SOURCE -> R.string.weather_waiting_source
                                    XiaomiWeather.NATIVE_SOURCE_UNSUPPORTED -> R.string.weather_native_source_unsupported
                                    XiaomiWeather.READ_ERROR -> R.string.weather_read_error
                                    "waiting_forecast" -> R.string.weather_waiting_forecast
                                    "weather_queued" -> R.string.weather_queued
                                    "weather_waiting_watch" -> R.string.weather_waiting_watch
                                    "weather_restore_pending" -> R.string.weather_restore_pending
                                    "weather_native_phone" -> R.string.weather_native_phone
                                    "weather_error" -> R.string.weather_transport_error
                                    else -> R.string.weather_waiting_bridge
                                }))
                                if (runtime.weather == null && supported && watchScoped) {
                                    ArrowPreference(
                                        title = getString(R.string.open_wearable),
                                        onClick = { openWearable() },
                                    )
                                }
                            }
                            val recorderSupported = Config.trustedForSync(xiaomiRecorder, Config.RECORDER_APP)
                            val recorderScoped = binding?.scope?.contains(Config.RECORDER_APP) == true
                            Feature(preferences, Config.RECORDINGS, getString(R.string.xiaomi_recordings),
                                getString(when {
                                    !recorderSupported -> R.string.xiaomi_recordings_build
                                    !recorderScoped -> R.string.xiaomi_recordings_scope
                                    else -> R.string.xiaomi_recordings_summary
                                }),
                                available = notificationsAvailable && recorderSupported && recorderScoped)
                            if (recorderSupported && recorderScoped &&
                                preferences?.let { Config.enabled(it, Config.RECORDINGS, false) } == true) {
                                ArrowPreference(title = getString(R.string.xiaomi_recordings_open),
                                    onClick = { openApp(Config.RECORDER_APP) })
                            }
                            val budsSupported = Config.trustedForSync(xiaomiBluetooth, Config.XIAOMI_BLUETOOTH)
                            val budsScoped = binding?.scope?.contains(Config.XIAOMI_BLUETOOTH) == true
                            val budsEnabled = preferences?.let { Config.enabled(it, Config.XIAOMI_BUDS, false) } == true
                            Feature(preferences, Config.XIAOMI_BUDS, getString(R.string.xiaomi_buds),
                                getString(when {
                                    !budsSupported -> R.string.xiaomi_buds_build
                                    !supported || !watchScoped -> R.string.xiaomi_weather_scope
                                    !budsScoped -> R.string.xiaomi_buds_scope
                                    else -> R.string.xiaomi_buds_summary
                                }),
                                available = budsSupported && budsScoped && supported && watchScoped)
                            if (budsEnabled && budsSupported && budsScoped && supported && watchScoped) {
                                BasicComponent(
                                    title = getString(R.string.xiaomi_buds_status_title),
                                    summary = formatBudsStatus(runtime.buds),
                                )
                            }
                        }
                    }
                    item("stock_sync") {
                        ExpandableGroup(R.string.stock_sync, getString(R.string.stock_sync_summary), expanded, ::toggleCategory) {
                            BasicComponent(
                                title = getString(R.string.stock_phone),
                                summary = getString(R.string.stock_phone_summary),
                            )
                            BasicComponent(
                                title = getString(R.string.stock_media),
                                summary = getString(R.string.stock_media_summary),
                            )
                            ArrowPreference(
                                title = getString(R.string.open_wearable),
                                onClick = { openWearable() },
                            )
                        }
                    }
                } else {
                    item("xiaomi_health") {
                        ExpandableGroup(
                            R.string.xiaomi_health_app,
                            getString(R.string.xiaomi_health_group_summary),
                            expanded,
                            ::toggleCategory,
                        ) {
                            ArrowPreference(
                                title = getString(R.string.xiaomi_health_app),
                                summary = when {
                                    xiaomiHealth == null -> getString(R.string.package_missing)
                                    !Config.trustedForSync(xiaomiHealth, Config.XIAOMI_HEALTH) ->
                                        getString(R.string.original_app_required)
                                    !hasXiaomiHealthScope -> getString(R.string.xiaomi_health_scope)
                                    else -> getString(R.string.version_scope, xiaomiHealth.versionName.orEmpty())
                                },
                                onClick = { openApp(Config.XIAOMI_HEALTH) },
                            )
                            Feature(preferences, Config.XIAOMI_HEALTH_INDICATOR,
                                getString(R.string.xiaomi_health_indicator),
                                getString(R.string.xiaomi_health_indicator_summary), available = xiaomiHealthReady)
                            Feature(preferences, Config.XIAOMI_DEVICE_CENTER,
                                getString(R.string.xiaomi_device_center),
                                getString(R.string.xiaomi_device_center_summary), available = xiaomiHealthReady)
                            BasicComponent(title = connection.title, summary = connection.detail)
                            val healthVisible = pagerState.settledPage == page
                            val samsungHealthReady = samsungHealthDataSupported && samsungHealthScoped
                            HealthDataSettings(preferences, xiaomiHealthReady, samsungHealthReady, healthVisible)
                            ScaleExportSettings(preferences, xiaomiHealthReady, samsungHealthReady, healthVisible)
                        }
                    }
                    item("samsung_health_tweaks") {
                        ExpandableGroup(
                            R.string.samsung_health_tweaks,
                            getString(R.string.samsung_health_tweaks_summary),
                            expanded,
                            ::toggleCategory,
                        ) {
                            ArrowPreference(
                                title = getString(R.string.samsung_health_app),
                                summary = samsungHealth?.versionName ?: getString(R.string.package_missing),
                                onClick = { openApp(Config.SAMSUNG_HEALTH) },
                            )
                            val shmSupported = Config.trustedForSync(health, Config.SHM)
                            Feature(preferences, Config.HEALTH, getString(R.string.shm),
                                when {
                                    health == null -> getString(R.string.shm_setup)
                                    !shmSupported -> getString(R.string.shm_build)
                                    !hasHealthScope -> getString(R.string.shm_scope)
                                    else -> getString(R.string.shm_summary)
                                }, available = shmSupported && hasHealthScope)
                            val shealthReady = samsungHealthDataSupported && samsungHealthScoped
                            val shealthUnavailableSummary = when {
                                samsungHealth == null -> getString(R.string.package_missing)
                                !samsungHealthDataSupported -> getString(R.string.shealth_tweak_build)
                                else -> getString(R.string.shealth_region_scope)
                            }
                            Feature(preferences, Config.SHEALTH_DEV_MODE, getString(R.string.shealth_dev_mode),
                                if (shealthReady) getString(R.string.shealth_dev_mode_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            Feature(preferences, Config.SHEALTH_REGION, getString(R.string.shealth_region),
                                if (shealthReady) getString(R.string.shealth_region_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            val countries = SamsungHealthRegion.Country.entries
                            val selected = SamsungHealthRegion.Country.from(
                                preferences?.getString(Config.SHEALTH_COUNTRY, null),
                            )
                            val locale = resources.configuration.locales[0]
                            val regions = countries.map { country ->
                                java.util.Locale.Builder().setRegion(country.name).build().getDisplayCountry(locale)
                            }
                            OverlayDropdownPreference(
                                items = regions,
                                selectedIndex = selected.ordinal,
                                title = getString(R.string.shealth_region_country),
                                enabled = shealthReady && preferences?.getBoolean(Config.SHEALTH_REGION, false) == true,
                                onSelectedIndexChange = { index ->
                                    val saved = runCatching {
                                        preferences?.edit()?.putString(Config.SHEALTH_COUNTRY, countries[index].name)
                                            ?.commit() == true
                                    }.getOrDefault(false)
                                    message = if (saved) getString(R.string.shealth_region_saved)
                                    else getString(R.string.feature_save_failed, getString(R.string.shealth_region_country))
                                    if (saved) revision++
                                },
                            )
                            val chinaMapSupported = remember(
                                samsungHealth?.applicationInfo?.sourceDir,
                                samsungHealth?.lastUpdateTime,
                            ) {
                                SamsungHealthChinaMap.hasChinaMapBundle(samsungHealth)
                            }
                            Feature(preferences, Config.SHEALTH_CHINA_MAP, getString(R.string.shealth_china_map),
                                when {
                                    !shealthReady -> shealthUnavailableSummary
                                    !chinaMapSupported -> getString(R.string.shealth_china_map_build)
                                    else -> getString(R.string.shealth_china_map_summary)
                                }, available = shealthReady && chinaMapSupported)
                            Feature(preferences, Config.SHEALTH_BRIDGE, getString(R.string.shealth_bridge),
                                if (shealthReady) getString(R.string.shealth_bridge_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            Feature(preferences, Config.SHEALTH_WATCH_TRACKERS, getString(R.string.shealth_watch_trackers),
                                if (shealthReady) getString(R.string.shealth_watch_trackers_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            Feature(preferences, Config.SHEALTH_QUARTERLY_RECAP, getString(R.string.shealth_quarterly_recap),
                                if (shealthReady) getString(R.string.shealth_quarterly_recap_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            Feature(preferences, Config.SHEALTH_PHONE_UNLOCKS, getString(R.string.shealth_phone_unlocks),
                                if (shealthReady) getString(R.string.shealth_phone_unlocks_summary) else shealthUnavailableSummary,
                                available = shealthReady)
                            val healthServiceReady = healthServiceSupported && healthServiceScoped
                            val healthServiceSummary = when {
                                !healthServiceSupported -> getString(R.string.health_service_compat_build)
                                !healthServiceScoped -> getString(R.string.health_service_compat_scope)
                                else -> getString(R.string.health_service_compat_summary)
                            }
                            Feature(preferences, Config.HEALTH_SERVICE_COMPAT, getString(R.string.health_service_compat),
                                healthServiceSummary, available = healthServiceReady)
                            var restartingSHealth by remember { mutableStateOf(false) }
                            ArrowPreference(
                                title = getString(if (restartingSHealth) R.string.shealth_restarting else R.string.shealth_restart_apply),
                                summary = getString(R.string.shealth_restart_summary),
                                enabled = samsungHealth != null && !restartingSHealth,
                                onClick = {
                                    restartingSHealth = true
                                    restartSamsungHealth(scope) { restartingSHealth = false }
                                },
                            )
                        }
                    }
                    item("extend_unlock") {
                        ExtendUnlockGroup(binding)
                    }
                }
            }
            }
        }
    }

    @Composable
    private fun HealthDataSettings(
        preferences: SharedPreferences?,
        targetReady: Boolean,
        sourceReady: Boolean,
        visible: Boolean,
    ) {
        val enabled = preferences?.getBoolean(Config.XIAOMI_HEALTH_DATA, false) == true
        val label = getString(R.string.health_data_bridge)
        Feature(preferences, Config.XIAOMI_HEALTH_DATA, label,
            getString(when {
                !targetReady -> R.string.health_target_unavailable
                !sourceReady -> R.string.health_source_unavailable
                else -> R.string.health_data_summary
            }), available = targetReady && sourceReady)
        if (!enabled || !targetReady || !sourceReady) return

        val currentRevision = revision
        val selected = remember(currentRevision) { healthMetricMask() }
        for ((metric, title) in listOf(
            HealthSamples.Metric.STEPS to R.string.health_steps,
            HealthSamples.Metric.HEART_RATE to R.string.health_heart,
            HealthSamples.Metric.SLEEP to R.string.health_sleep,
            HealthSamples.Metric.OXYGEN to R.string.health_oxygen,
            HealthSamples.Metric.CALORIES to R.string.health_calories,
            HealthSamples.Metric.EXERCISE to R.string.health_exercise,
        )) {
            SwitchPreference(title = getString(title), checked = selected and metric.bit() != 0,
                onCheckedChange = { value ->
                    val previous = healthMetricMask()
                    val mask = if (value) previous or metric.bit() else previous and metric.bit().inv()
                    val accepted = setHealthMask("health_configure", mask)
                    if (accepted && local.edit().putInt("health_metrics", mask).commit()) {
                        revision++
                    } else {
                        if (accepted && mask and previous == previous) setHealthMask("health_configure", previous)
                        message = getString(R.string.feature_save_failed, getString(title))
                    }
                })
        }
        var state by remember { mutableStateOf<Bundle?>(null) }
        LaunchedEffect(visible) {
            if (!visible) return@LaunchedEffect
            while (true) {
                state = runCatching { SyncProvider.call(this@MainActivity, "health_status", null, null) }.getOrNull()
                delay(1200)
            }
        }
        val status = state
        val written = status?.getInt("written") ?: 0
        BasicComponent(title = when (status?.getString("status")) {
            "requested" -> getString(R.string.health_source_waiting)
            "reading" -> getString(R.string.health_reading)
            "pending" -> getString(R.string.health_open_target)
            "written" -> resources.getQuantityString(R.plurals.health_written, written, written)
            "written_partial" -> resources.getQuantityString(R.plurals.health_written_partial, written, written)
            "no_records" -> getString(R.string.health_no_records)
            "source_error" -> getString(R.string.health_read_error)
            "destination_error" -> getString(R.string.health_write_error)
            "account_unavailable" -> getString(R.string.health_waiting)
            "account_changed" -> getString(R.string.health_account_changed)
            else -> getString(R.string.health_waiting)
        })
    }

    @Composable
    private fun ScaleExportSettings(
        preferences: SharedPreferences?,
        xiaomiReady: Boolean,
        samsungReady: Boolean,
        visible: Boolean,
    ) {
        val available = xiaomiReady && samsungReady
        Feature(preferences, Config.SCALE_EXPORT, getString(R.string.scale_export), getString(when {
            !xiaomiReady -> R.string.health_target_unavailable
            !samsungReady -> R.string.health_source_unavailable
            else -> R.string.scale_export_summary
        }), available = available)
        if (!available || preferences?.getBoolean(Config.SCALE_EXPORT, false) != true) return

        Feature(preferences, Config.SCALE_COMPOSITION, getString(R.string.scale_composition),
            getString(R.string.scale_composition_summary), available = true, stockDefault = true)
        var result by remember { mutableStateOf<Bundle?>(null) }
        LaunchedEffect(visible) {
            if (!visible) return@LaunchedEffect
            while (true) {
                result = runCatching { SyncProvider.call(this@MainActivity, "scale_status", null, null) }.getOrNull()
                delay(1500)
            }
        }
        val state = result
        val inserted = state?.getInt("added") ?: 0
        val conflicts = state?.getInt("conflicts") ?: 0
        BasicComponent(title = when (state?.getString("status")) {
            "pending" -> getString(R.string.scale_pending)
            "destination_error" -> getString(R.string.scale_destination_error)
            "account_unavailable" -> getString(R.string.health_waiting)
            "account_changed" -> getString(R.string.health_account_changed)
            "written" -> if (conflicts > 0) getString(R.string.scale_conflicts)
                else if (inserted > 0) resources.getQuantityString(R.plurals.scale_written, inserted, inserted)
                else getString(R.string.scale_up_to_date)
            else -> getString(R.string.scale_waiting)
        })
    }

    private fun configureScaleExport(preferences: SharedPreferences, available: Boolean) {
        val mask = if (available) scaleMask(preferences) else 0
        setHealthMask("scale_configure", mask)
    }

    private fun scaleMask(
        preferences: SharedPreferences,
        enabled: Boolean = preferences.getBoolean(Config.SCALE_EXPORT, false),
        composition: Boolean = preferences.getBoolean(Config.SCALE_COMPOSITION, true),
    ): Int = when {
        !enabled -> 0
        composition -> ScaleExchange.WEIGHT or ScaleExchange.COMPOSITION
        else -> ScaleExchange.WEIGHT
    }

    private fun healthMetricMask(): Int = local.getInt("health_metrics", HealthExchange.ALL)

    private fun configureHealthData(enabled: Boolean) {
        setHealthMask("health_configure", if (enabled) healthMetricMask() else 0)
    }

    private fun setHealthMask(method: String, mask: Int, authorize: Boolean = false, revoke: Boolean = false): Boolean {
        val options = Bundle().apply {
            putInt("mask", mask)
            putBoolean("authorize", authorize)
            putBoolean("revoke", revoke)
        }
        val response = runCatching { SyncProvider.call(this, method, null, options) }.getOrNull()
        return response?.getBoolean("accepted") == true && response.getInt("mask") == mask
    }

    private fun saveHealthSwitch(preferences: SharedPreferences, key: String, value: Boolean): Boolean {
        val previous = preferences.getBoolean(key, key == Config.SCALE_COMPOSITION)
        val forward = key == Config.XIAOMI_HEALTH_DATA
        val method = if (forward) "health_configure" else "scale_configure"
        val oldMask = if (forward) if (previous) healthMetricMask() else 0 else scaleMask(preferences)
        val newMask = when (key) {
            Config.XIAOMI_HEALTH_DATA -> if (value) healthMetricMask() else 0
            Config.SCALE_EXPORT -> scaleMask(preferences, enabled = value)
            else -> scaleMask(preferences, composition = value)
        }
        val narrowing = oldMask and newMask != oldMask
        val revoke = !value && key != Config.SCALE_COMPOSITION
        if ((narrowing || revoke) && !setHealthMask(method, newMask, revoke = revoke)) return false
        if (!preferences.edit().putBoolean(key, value).commit()) return false
        val authorize = value && key != Config.SCALE_COMPOSITION
        if (narrowing || revoke || setHealthMask(method, newMask, authorize)) return true
        preferences.edit().putBoolean(key, previous).commit()
        return false
    }

    @Composable
    private fun ExtendUnlockGroup(binding: FrameworkConnection.Binding?) {
        val systemUiScoped = binding?.scope?.contains(Config.SYSTEM_UI) == true
        val viaSystemUi = remember(revision, systemUiScoped) {
            ExtendUnlockSettings.canOpenViaSystemUi(this, systemUiScoped)
        }
        val direct = remember(revision) { ExtendUnlockSettings.canOpenDirectly(this) }
        val hasEntry = remember(revision) { ExtendUnlockSettings.hasGoogleEntry(this) }
        val canOpen = viaSystemUi || direct
        val needsScreenLock = remember(revision, canOpen) { canOpen && !ExtendUnlockSettings.screenLockSet(this) }
        var showHelp by rememberSaveable { mutableStateOf(false) }
        var lockSettingsFailed by rememberSaveable { mutableStateOf(false) }
        val offerScreenLock = needsScreenLock && !lockSettingsFailed
        SettingsGroup(getString(R.string.phone_security)) {
            ArrowPreference(
                title = getString(R.string.extend_unlock_open),
                summary = getString(when {
                    needsScreenLock -> R.string.extend_unlock_set_lock_summary
                    canOpen -> R.string.extend_unlock_summary
                    hasEntry && !systemUiScoped -> R.string.extend_unlock_scope_required
                    else -> R.string.extend_unlock_unavailable
                }),
                onClick = {
                    val opened = if (needsScreenLock) false else {
                        (viaSystemUi && ExtendUnlockSettings.openViaSystemUi(this))
                            || ExtendUnlockSettings.openDirectly(this)
                            || ExtendUnlockSettings.openSecuritySettings(this)
                    }
                    if (!opened) {
                        lockSettingsFailed = false
                        showHelp = true
                    }
                },
            )
        }
        WindowDialog(
            show = showHelp,
            title = getString(R.string.extend_unlock),
            summary = getString(when {
                lockSettingsFailed -> R.string.screen_unavailable
                offerScreenLock -> R.string.extend_unlock_set_lock
                else -> R.string.extend_unlock_unavailable
            }),
            onDismissRequest = { showHelp = false },
        ) {
            TextButton(
                text = getString(if (offerScreenLock) R.string.extend_unlock_open_lock else android.R.string.ok),
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (!offerScreenLock || ExtendUnlockSettings.openScreenLockSettings(this)) {
                        showHelp = false
                    } else {
                        lockSettingsFailed = true
                    }
                },
            )
        }
    }

    @Composable
    private fun PairingHealth(binding: FrameworkConnection.Binding?, readSettings: Int) {
        val powerKeeper = remember(readSettings) { Config.info(this, PairingPolicy.POWERKEEPER) }
        val supported = Config.powerKeeperSupported(powerKeeper)
        val scoped = binding?.scope?.contains(PairingPolicy.POWERKEEPER) == true
        val wearable = remember(readSettings) { Config.info(this, PairingPolicy.HOST) }
        val wearableInstalled = wearable != null && Config.signed(wearable, Config.SAMSUNG_SIGNER)
        val wearableScoped = binding?.scope?.contains(PairingPolicy.HOST) == true
        val options = remember(binding) {
            runCatching { binding?.service?.getRemotePreferences(PairingPolicy.SETTINGS) }.getOrNull()
        }
        val hookEnabled = remember(options, readSettings) {
            options?.getBoolean(PairingPolicy.NATIVE_POLICY, false) == true
        }
        val wearableSimPatchEnabled = remember(options, readSettings) {
            options?.getBoolean(PairingPolicy.WEARABLE_SIM_PATCH, false) == true
        }
        val attempt = PairingSetup.attempt
        val report = attempt?.takeUnless { it.has("problem") } ?: PairingSetup.report
        val rows = report?.let { with(PairingSetup) { it.rows() } }.orEmpty()
        val managed = PairingSetup.managed

        ArrowPreference(
            title = getString(R.string.pairing_prepare),
            summary = if (PairingSetup.running) getString(R.string.pairing_in_progress)
                else getString(R.string.pairing_prepare_summary),
            enabled = !PairingSetup.running,
            onClick = {
                PairingSetup.prepare(this, binding?.preferences) { packages ->
                    if (packages.isNotEmpty() && options != null) {
                        runCatching {
                            val change = options.edit().putStringSet(PairingPolicy.MANAGED, packages)
                            if (supported && scoped && !options.contains(PairingPolicy.NATIVE_POLICY)) {
                                change.putBoolean(PairingPolicy.NATIVE_POLICY, true)
                            }
                            if (PairingPolicy.shouldAutoEnableWearableSimPatch(
                                    packages, options.contains(PairingPolicy.WEARABLE_SIM_PATCH))) {
                                change.putBoolean(PairingPolicy.WEARABLE_SIM_PATCH, true)
                            }
                            change.commit()
                        }
                    }
                    checkSetup(keepMessage = true)
                }
            },
        )
        if (attempt?.has("problem") == true) {
            BasicComponent(
                title = getString(R.string.pairing_problem),
                summary = pairingProblem(attempt.optString("problem")),
            )
        } else if (report != null && rows.isEmpty()) {
            BasicComponent(title = getString(R.string.pairing_no_apps), summary = getString(R.string.pairing_no_apps_summary))
        }
        for (row in rows) {
            val pkg = row.optString("package")
            BasicComponent(title = pairingAppName(pkg), summary = pairingAppSummary(row, report))
        }
        SwitchPreference(
            title = getString(R.string.pairing_boot),
            summary = getString(R.string.pairing_boot_summary),
            checked = PairingSetup.reapplyAtBoot,
            enabled = PairingSetup.reapplyAtBoot || managed.isNotEmpty(),
            onCheckedChange = { PairingSetup.setBoot(this, it) },
        )
        SwitchPreference(
            title = getString(R.string.pairing_powerkeeper),
            summary = when {
                !supported -> getString(R.string.pairing_powerkeeper_version)
                !scoped -> getString(R.string.pairing_powerkeeper_scope)
                else -> getString(R.string.pairing_powerkeeper_summary)
            },
            checked = hookEnabled,
            enabled = options != null && (hookEnabled || supported && scoped && managed.isNotEmpty()),
            onCheckedChange = { value ->
                runCatching {
                    val change = options?.edit()?.putBoolean(PairingPolicy.NATIVE_POLICY, value)
                    if (value) change?.putStringSet(PairingPolicy.MANAGED, managed)
                    change?.commit()
                }
                revision++
            },
        )
        SwitchPreference(
            title = getString(R.string.pairing_wearable_sim_patch),
            summary = when {
                !wearableInstalled -> getString(R.string.pairing_wearable_missing)
                !wearableScoped -> getString(R.string.pairing_wearable_scope)
                else -> getString(R.string.pairing_wearable_sim_patch_summary)
            },
            checked = wearableSimPatchEnabled,
            enabled = options != null && (wearableSimPatchEnabled || (wearableInstalled && wearableScoped)),
            onCheckedChange = { value ->
                runCatching {
                    options?.edit()?.putBoolean(PairingPolicy.WEARABLE_SIM_PATCH, value)?.commit()
                }
                revision++
            },
        )
        val boot = PairingSetup.bootReport
        if (boot != null) {
            val checkedAt = boot.optLong("checkedAt")
            val title = getString(R.string.pairing_boot_result)
            val heading = if (checkedAt > 0L) "$title · " + android.text.format.DateUtils.formatDateTime(
                this, checkedAt, android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME,
            ) else title
            BasicComponent(title = heading)
            val bootRows = with(PairingSetup) { boot.rows() }
            if (boot.has("problem")) {
                BasicComponent(title = getString(R.string.pairing_boot_failed),
                    summary = pairingProblem(boot.optString("problem")))
            } else {
                for (row in bootRows) {
                    BasicComponent(title = pairingAppName(row.optString("package")),
                        summary = pairingAppSummary(row, boot, bootRun = true))
                }
            }
        }
    }

    private fun pairingProblem(problem: String): String = getString(when (problem) {
        "root_required" -> R.string.pairing_root_required
        "timeout" -> R.string.pairing_timeout
        "schedule_failed" -> R.string.pairing_boot_schedule_failed
        else -> R.string.pairing_system_unavailable
    })

    private fun pairingAppName(pkg: String): String = when (pkg) {
        PairingPolicy.HOST -> getString(R.string.pairing_galaxy_wearable)
        PairingPolicy.WEAR_CN -> getString(R.string.pairing_wear_cn)
        PairingPolicy.WEAR_GLOBAL -> getString(R.string.pairing_wear_global)
        PairingPolicy.SAMSUNG_HEALTH -> getString(R.string.samsung_health_app)
        Config.SHM -> getString(R.string.pairing_shm)
        PairingPolicy.ROUTINES -> getString(R.string.pairing_routines)
        else -> pkg
    }

    private fun pairingAppSummary(row: JSONObject, report: JSONObject?, bootRun: Boolean = false): String {
        when (row.optString("state")) {
            "inactive_manager" -> return getString(R.string.pairing_manager_inactive)
            "stopped" -> return getString(R.string.pairing_boot_stopped)
            "missing" -> return getString(R.string.package_missing)
            "failed" -> return getString(R.string.pairing_system_unavailable)
            "prepared" -> Unit
            else -> return getString(R.string.pairing_untrusted)
        }
        val denied = row.optJSONArray("denied")?.length() ?: 0
        return buildList {
            if (!bootRun && row.has("granted")) {
                add(getString(R.string.pairing_permissions_result, row.optInt("granted"), denied))
            }
            add(getString(if (row.optBoolean("background")) R.string.pairing_background_allowed
                else R.string.pairing_background_partial))
            if (row.has("backgroundLaunch")) {
                add(getString(if (row.optBoolean("backgroundLaunch")) R.string.pairing_background_launch_allowed
                    else R.string.pairing_background_launch_unavailable))
            }
            add(getString(if (row.optBoolean("battery")) R.string.pairing_battery_exempt
                else R.string.pairing_battery_not_exempt))
            if (report?.optBoolean("miui") == true) {
                add(getString(if (row.optBoolean("nativeBattery")) R.string.pairing_no_restrictions
                    else R.string.pairing_no_restrictions_unavailable))
                if (row.has("locked")) {
                    add(getString(if (row.optBoolean("locked")) R.string.pairing_memory_locked
                        else R.string.pairing_memory_lock_unavailable))
                }
                if (!bootRun) add(getString(if (row.optBoolean("autostart")) R.string.pairing_autostart_requested
                    else R.string.pairing_autostart_unavailable))
            }
            if (bootRun && row.has("listenersRequested")) {
                val requested = row.optInt("listenersRequested")
                val failed = row.optInt("listenersFailed")
                if (requested > 0 || failed > 0) {
                    add(getString(R.string.pairing_boot_listener_result, requested, failed))
                }
            }
            if (row.optBoolean("stopped")) add(getString(R.string.pairing_open_once))
        }.joinToString(" · ")
    }

    @Composable
    private fun ExpandableGroup(
        @StringRes titleId: Int,
        summary: String,
        expanded: List<Int>,
        toggle: (Int) -> Unit,
        category: Config.SyncCategory? = null,
        preferences: SharedPreferences? = null,
        content: @Composable () -> Unit,
    ) {
        val title = getString(titleId)
        val open = titleId in expanded
        val active = remember(category, preferences, revision) {
            preferences?.let { category?.enabled(it) } ?: false
        }
        val rotation by animateFloatAsState(if (open) 180f else 0f, label = "chevron")
        val state = getString(if (open) R.string.expanded else R.string.collapsed)
        GlassSettingsCard(Modifier.widthIn(max = 600.dp).fillMaxWidth(), emphasized = open) {
            BasicComponent(
                title = title,
                summary = summary,
                onClick = { toggle(titleId) },
                modifier = Modifier.semantics { stateDescription = state },
                endActions = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_expand),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp).rotate(rotation),
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (category != null) {
                            val label = getString(R.string.category_master_switch, title)
                            Box(
                                modifier = Modifier.padding(start = 8.dp)
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .semantics { contentDescription = label }
                                    .toggleable(value = active, enabled = preferences != null, role = Role.Switch) {
                                        saveSwitch(preferences, category.key, title, it)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Switch(checked = active, onCheckedChange = null, enabled = preferences != null)
                            }
                        }
                    }
                },
            )
            AnimatedVisibility(visible = open) {
                Column { content() }
            }
        }
    }

    private fun localizeStatus(value: String): String? {
        val resource = when (value) {
            "snapshot_ready" -> R.string.clock_snapshot_ready
            "snapshot_failed" -> R.string.clock_snapshot_failed
            "command_failed" -> R.string.clock_command_failed
            "transport_failed" -> R.string.wear_transport_failed
            "dnd_queued" -> R.string.dnd_queued
            "sleep_queued" -> R.string.sleep_queued
            else -> {
                val count = value.removePrefix("alarm_queued:").toIntOrNull() ?: return null
                return getString(R.string.alarm_records_queued, count)
            }
        }
        return getString(resource)
    }

    private fun watchConnection(
        frameworkReady: Boolean,
        supported: Boolean,
        scoped: Boolean,
        runtime: RuntimeStatus,
    ): WatchConnection {
        val age = System.currentTimeMillis() - runtime.connectionTime
        return when {
            !frameworkReady -> WatchConnection(getString(R.string.setup_needed), getString(R.string.setup_needed_summary))
            !supported -> WatchConnection(getString(R.string.watch_unavailable), getString(R.string.watch_unavailable_summary))
            !scoped -> WatchConnection(getString(R.string.plugin_scope_needed), getString(R.string.plugin_scope_needed_summary))
            runtime.connectionTime == 0L || age !in 0..100_000 ->
                WatchConnection(getString(R.string.waiting_plugin), getString(R.string.waiting_plugin_summary))
            runtime.connection == "connected" ->
                WatchConnection(getString(R.string.watch_connected), getString(R.string.watch_connected_summary), connected = true)
            runtime.connection == "disconnected" ->
                WatchConnection(getString(R.string.watch_disconnected), getString(R.string.watch_disconnected_summary))
            runtime.connection == "unverified" ->
                WatchConnection(getString(R.string.watch_unverified), getString(R.string.watch_unverified_summary))
            else -> WatchConnection(getString(R.string.watch_check_failed), getString(R.string.watch_check_failed_summary))
        }
    }

    private fun cameraStatus(runtime: RuntimeStatus): String {
        val stage = when (runtime.camera) {
            "handshake" -> R.string.camera_stage_handshake
            "open" -> R.string.camera_stage_open
            "wifi" -> R.string.camera_stage_wifi
            "bluetooth" -> R.string.camera_stage_bluetooth
            "preview" -> R.string.camera_stage_preview
            "shutter" -> R.string.camera_stage_shutter
            else -> return getString(R.string.camera_probe_waiting)
        }
        if (runtime.cameraTime <= 0) return getString(R.string.camera_probe_waiting)
        val time = android.text.format.DateUtils.getRelativeTimeSpanString(
            runtime.cameraTime, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS,
        )
        return getString(R.string.camera_probe_last, getString(stage), time)
    }

    @Composable
    private fun DiagnosticLogScreen(onBack: () -> Unit) {
        BackHandler(onBack = onBack)
        var category by rememberSaveable { mutableStateOf<String?>(null) }
        var refresh by remember { mutableStateOf(0) }
        var entries by remember(category, refresh) {
            mutableStateOf(DiagnosticLog.recent(category, 400).asReversed())
        }
        LaunchedEffect(category, refresh) {
            while (true) {
                delay(1000)
                entries = withContext(Dispatchers.IO) { DiagnosticLog.recent(category, 400).asReversed() }
            }
        }
        val colors = MiuixTheme.colorScheme
        val background = watchGlassBackground()
        val band = remember(background) { GlassTopAppBarDefaults.bandBrush(background) }
        val scroll = MiuixScrollBehavior()
        val backdrop = if (LocalView.current.isHardwareAccelerated && isRuntimeShaderSupported()) {
            rememberLayerBackdrop(backgroundColor = background)
        } else null
        var notice by rememberSaveable { mutableStateOf<String?>(null) }
        val listState = rememberLazyListState()
        Scaffold(
            containerColor = background,
            topBar = {
                GlassTopAppBar(
                    title = getString(R.string.diagnostics),
                    scrollBehavior = scroll,
                    progressiveBlur = backdrop != null,
                    backdrop = backdrop,
                    bandBrush = band,
                    navigationIcon = {
                        Box(
                            modifier = Modifier.padding(start = 8.dp).size(40.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable(role = Role.Button, onClickLabel = getString(R.string.diagnostics_back), onClick = onBack),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_back),
                                contentDescription = getString(R.string.diagnostics_back),
                                modifier = Modifier.size(22.dp),
                                tint = colors.onSurface,
                            )
                        }
                    },
                )
            },
        ) { insets ->
            val direction = LocalLayoutDirection.current
            LazyColumn(
                modifier = Modifier.fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .watchGlassBackdrop(background)
                    .padding(start = insets.calculateStartPadding(direction), end = insets.calculateEndPadding(direction))
                    .nestedScroll(scroll.nestedScrollConnection),
                state = listState,
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(start = 18.dp, top = insets.calculateTopPadding() + 4.dp,
                    end = 18.dp, bottom = insets.calculateBottomPadding() + 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item("filters") {
                    SettingsGroup(getString(R.string.diagnostics_summary)) {
                        listOf(null to R.string.diagnostics_all,
                            DiagnosticLog.CAMERA to R.string.diagnostics_camera,
                            DiagnosticLog.HEALTH to R.string.diagnostics_health).forEach { (key, label) ->
                            ArrowPreference(
                                title = getString(label),
                                summary = if (category == key) getString(R.string.diagnostics_selected) else null,
                                onClick = { category = key },
                            )
                        }
                        ArrowPreference(title = getString(R.string.diagnostics_copy), onClick = {
                            copyToClipboard("watch_sync_diagnostics", DiagnosticLog.exportText(category))
                            notice = getString(R.string.diagnostics_copied)
                        })
                        ArrowPreference(title = getString(R.string.diagnostics_export), onClick = {
                            val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_SUBJECT, "Watch Sync diagnostics")
                                .putExtra(Intent.EXTRA_TEXT, DiagnosticLog.exportText(category))
                            openIntent(Intent.createChooser(intent, getString(R.string.diagnostics_export)))
                        })
                        ArrowPreference(title = getString(R.string.diagnostics_clear), onClick = {
                            DiagnosticLog.clear()
                            refresh++
                            notice = getString(R.string.diagnostics_cleared)
                        })
                    }
                }
                if (notice != null) {
                    item("notice") { BasicComponent(title = notice!!) }
                }
                if (entries.isEmpty()) {
                    item("empty") { BasicComponent(title = getString(R.string.diagnostics_empty)) }
                } else {
                    items(entries.size, key = { index -> entries[index].optLong("time").toString() + index }) { index ->
                        val entry = entries[index]
                        val detail = buildString {
                            append(entry.optString("event"))
                            if (entry.optString("detail").isNotEmpty()) append("\n").append(entry.optString("detail"))
                            if (entry.optString("error").isNotEmpty()) append("\n").append(entry.optString("error"))
                        }
                        SettingsGroup("${entry.optString("category")} · ${entry.optString("level")}") {
                            BasicComponent(title = detail)
                        }
                    }
                }
                item("privacy") { BasicComponent(title = getString(R.string.diagnostics_privacy)) }
            }
        }
    }

    @Composable
    private fun WatchSmsGuideScreen(
        onBack: () -> Unit,
        onOpenPluginSettings: () -> Unit,
    ) {
        BackHandler(onBack = onBack)
        val guideScroll = MiuixScrollBehavior()
        val listState = rememberLazyListState()
        val background = watchGlassBackground()
        val band = remember(background) { GlassTopAppBarDefaults.bandBrush(background) }
        val backdrop = if (LocalView.current.isHardwareAccelerated && isRuntimeShaderSupported()) {
            rememberLayerBackdrop(backgroundColor = background)
        } else null
        val colors = MiuixTheme.colorScheme
        val dark = colors.background.luminance() < 0.5f
        val accent = if (dark) Color(0xFFB2D5FF) else Color(0xFF235E99)
        var copiedNotice by rememberSaveable { mutableStateOf<String?>(null) }

        val watchActivateCommand =
            "adb shell am broadcast -a com.samsung.android.wear.retailmode.ACTIVATE_SAMSUNG_MESSAGE " +
                "-n com.samsung.android.messaging/com.samsung.android.messaging.service.receiver.RetailModeReceiver"
        val watchPackage = remember { activeWatchPackage() }
        val hyperOsSmsCommand =
            "adb shell appops set $watchPackage ${PairingRootMain.RESTRICTED_MESSAGES_OP} allow"

        Scaffold(
            containerColor = background,
            topBar = {
                GlassTopAppBar(
                    title = getString(R.string.watch_sms_guide_title),
                    scrollBehavior = guideScroll,
                    progressiveBlur = backdrop != null,
                    backdrop = backdrop,
                    bandBrush = band,
                    navigationIcon = {
                        Box(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .size(40.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = getString(R.string.watch_sms_guide_back),
                                    onClick = onBack,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_back),
                                contentDescription = getString(R.string.watch_sms_guide_back),
                                modifier = Modifier.size(22.dp),
                                tint = colors.onSurface,
                            )
                        }
                    },
                )
            },
        ) { insets ->
            val direction = LocalLayoutDirection.current
            LazyColumn(
                modifier = Modifier.fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .watchGlassBackdrop(background)
                    .padding(
                        start = insets.calculateStartPadding(direction),
                        end = insets.calculateEndPadding(direction),
                    )
                    .nestedScroll(guideScroll.nestedScrollConnection),
                state = listState,
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(
                    start = 18.dp,
                    top = insets.calculateTopPadding() + 4.dp,
                    end = 18.dp,
                    bottom = insets.calculateBottomPadding() + 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item("new_watch") {
                    GlassSettingsCard(
                        modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                        emphasized = true,
                        padding = PaddingValues(20.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = getString(R.string.watch_sms_guide_new_watch_title),
                                color = colors.onSurface,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                                lineHeight = 24.sp,
                            )
                            Text(
                                text = getString(R.string.watch_sms_guide_new_watch_body),
                                color = colors.onSurfaceVariantSummary,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                            )
                            if (copiedNotice != null) {
                                Text(
                                    text = copiedNotice!!,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    color = accent,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
                item("restore_watch") {
                    SettingsGroup(getString(R.string.watch_sms_guide_restore_section)) {
                        BasicComponent(
                            title = getString(R.string.watch_sms_guide_step1_title),
                            summary = getString(R.string.watch_sms_guide_step1_body),
                        )
                        BasicComponent(
                            title = getString(R.string.watch_sms_guide_step2_title),
                            summary = getString(R.string.watch_sms_guide_step2_body),
                        )
                        CommandSnippetCard(
                            command = watchActivateCommand,
                            buttonText = getString(R.string.watch_sms_guide_copy_watch_cmd),
                            accent = accent,
                            dark = dark,
                            onCopy = {
                                copyToClipboard("watch_sms_activate", watchActivateCommand)
                                copiedNotice = getString(R.string.watch_sms_guide_copied)
                            },
                        )
                        BasicComponent(
                            title = getString(R.string.watch_sms_guide_step3_title),
                            summary = getString(R.string.watch_sms_guide_step3_body),
                        )
                    }
                }
                item("hyperos_sms") {
                    SettingsGroup(getString(R.string.watch_sms_guide_sync_section)) {
                        ArrowPreference(
                            title = getString(R.string.watch_sms_guide_perm_title),
                            summary = getString(R.string.watch_sms_guide_perm_body),
                            onClick = onOpenPluginSettings,
                        )
                        BasicComponent(
                            title = getString(R.string.watch_sms_guide_hyperos_title),
                            summary = getString(R.string.watch_sms_guide_hyperos_body),
                        )
                        CommandSnippetCard(
                            command = hyperOsSmsCommand,
                            buttonText = getString(R.string.watch_sms_guide_copy_phone_cmd),
                            accent = accent,
                            dark = dark,
                            onCopy = {
                                copyToClipboard("hyperos_restricted_sms", hyperOsSmsCommand)
                                copiedNotice = getString(R.string.watch_sms_guide_copied)
                            },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun CommandSnippetCard(
        command: String,
        buttonText: String,
        accent: Color,
        dark: Boolean,
        onCopy: () -> Unit,
    ) {
        val colors = MiuixTheme.colorScheme
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (dark) Color(0x660E1622) else Color(0x88E5EEF8))
                    .border(
                        1.dp,
                        if (dark) Color(0x28E1F0FF) else Color(0x334987B5),
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Text(
                    text = command,
                    color = colors.onSurface,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                )
            }
            TextButton(
                text = buttonText,
                onClick = onCopy,
                modifier = Modifier.fillMaxWidth(),
                minHeight = 44.dp,
                colors = ButtonDefaults.textButtonColors(
                    color = accent.copy(alpha = if (dark) 0.16f else 0.11f),
                    textColor = accent,
                ),
            )
        }
    }

    @Composable
    private fun WatchCameraGuideScreen(
        onBack: () -> Unit,
        onOpenPluginSettings: () -> Unit,
        onOpenCameraSettings: () -> Unit,
        onOpenWearable: () -> Unit,
    ) {
        BackHandler(onBack = onBack)
        val guideScroll = MiuixScrollBehavior()
        val listState = rememberLazyListState()
        val background = watchGlassBackground()
        val band = remember(background) { GlassTopAppBarDefaults.bandBrush(background) }
        val backdrop = if (LocalView.current.isHardwareAccelerated && isRuntimeShaderSupported()) {
            rememberLayerBackdrop(backgroundColor = background)
        } else null
        val colors = MiuixTheme.colorScheme

        Scaffold(
            containerColor = background,
            topBar = {
                GlassTopAppBar(
                    title = getString(R.string.watch_camera_guide_title),
                    scrollBehavior = guideScroll,
                    progressiveBlur = backdrop != null,
                    backdrop = backdrop,
                    bandBrush = band,
                    navigationIcon = {
                        Box(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .size(40.dp)
                                .clip(RoundedCornerShape(20.dp))
                                .clickable(
                                    role = Role.Button,
                                    onClickLabel = getString(R.string.watch_sms_guide_back),
                                    onClick = onBack,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = ImageVector.vectorResource(R.drawable.ic_back),
                                contentDescription = getString(R.string.watch_sms_guide_back),
                                modifier = Modifier.size(22.dp),
                                tint = colors.onSurface,
                            )
                        }
                    },
                )
            },
        ) { insets ->
            val direction = LocalLayoutDirection.current
            LazyColumn(
                modifier = Modifier.fillMaxSize()
                    .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier)
                    .watchGlassBackdrop(background)
                    .padding(
                        start = insets.calculateStartPadding(direction),
                        end = insets.calculateEndPadding(direction),
                    )
                    .nestedScroll(guideScroll.nestedScrollConnection),
                state = listState,
                horizontalAlignment = Alignment.CenterHorizontally,
                contentPadding = PaddingValues(
                    start = 18.dp,
                    top = insets.calculateTopPadding() + 4.dp,
                    end = 18.dp,
                    bottom = insets.calculateBottomPadding() + 28.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item("camera_why") {
                    GlassSettingsCard(
                        modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                        emphasized = true,
                        padding = PaddingValues(20.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = getString(R.string.watch_camera_guide_why_title),
                                color = colors.onSurface,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 18.sp,
                                lineHeight = 24.sp,
                            )
                            Text(
                                text = getString(R.string.watch_camera_guide_why_body),
                                color = colors.onSurfaceVariantSummary,
                                fontSize = 14.sp,
                                lineHeight = 21.sp,
                            )
                        }
                    }
                }
                item("camera_steps") {
                    SettingsGroup(getString(R.string.watch_camera_guide_steps_section)) {
                        BasicComponent(
                            title = getString(R.string.watch_camera_guide_step1_title),
                            summary = getString(R.string.watch_camera_guide_step1_body),
                        )
                        BasicComponent(
                            title = getString(R.string.watch_camera_guide_step2_title),
                            summary = getString(R.string.watch_camera_guide_step2_body),
                        )
                        BasicComponent(
                            title = getString(R.string.watch_camera_guide_step3_title),
                            summary = getString(R.string.watch_camera_guide_step3_body),
                        )
                        ArrowPreference(
                            title = getString(R.string.watch_camera_guide_open_wearable),
                            summary = getString(R.string.watch_camera_guide_open_wearable_summary),
                            onClick = onOpenWearable,
                        )
                    }
                }
                item("camera_permissions") {
                    SettingsGroup(getString(R.string.watch_camera_guide_perm_section)) {
                        ArrowPreference(
                            title = getString(R.string.camera_nearby_settings),
                            summary = getString(R.string.watch_camera_guide_camera_perm_body),
                            onClick = onOpenCameraSettings,
                        )
                        ArrowPreference(
                            title = getString(R.string.camera_plugin_nearby_settings),
                            summary = getString(R.string.watch_camera_guide_plugin_perm_body),
                            onClick = onOpenPluginSettings,
                        )
                    }
                }
            }
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val manager = getSystemService(ClipboardManager::class.java) ?: return
        manager.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    @Composable
    private fun SettingsGroup(title: String, content: @Composable () -> Unit) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth()) {
            SmallTitle(
                text = title,
                modifier = Modifier.semantics { heading() },
                textColor = MiuixTheme.colorScheme.onBackground,
            )
            GlassSettingsCard(Modifier.fillMaxWidth()) { content() }
        }
    }

    @Composable
    private fun Feature(
        preferences: SharedPreferences?,
        key: String,
        title: String,
        summary: String,
        available: Boolean,
        stockDefault: Boolean = false,
    ) {
        val readSettings = revision
        val selected = remember(preferences, key, readSettings) {
            if (key == Config.HYPERMODES_SLEEP) Config.sleepSyncSelected(preferences)
            else preferences?.getBoolean(key, stockDefault) ?: stockDefault
        }
        val categoryActive = remember(preferences, key, readSettings) {
            val category = Config.categoryOf(key)
            category == null || preferences?.let { category.enabled(it) } == true
        }
        SwitchPreference(
            title = title,
            summary = summary,
            checked = categoryActive && selected,
            enabled = preferences != null && categoryActive && (available || selected),
            onCheckedChange = { saveSwitch(preferences, key, title, it) },
        )
    }

    private fun saveSwitch(preferences: SharedPreferences?, key: String, title: String, value: Boolean) {
        val saved = preferences != null && runCatching {
            when (key) {
                Config.XIAOMI_HEALTH_DATA, Config.SCALE_EXPORT, Config.SCALE_COMPOSITION ->
                    saveHealthSwitch(preferences, key, value)
                Config.HYPERMODES_SLEEP ->
                    preferences.edit().putBoolean(Config.HYPERMODES_SLEEP, value)
                        .putBoolean(Config.SLEEP_SCHEDULE, false).commit()
                else -> preferences.edit().putBoolean(key, value).commit()
            }
        }.getOrDefault(false)
        if (!saved) {
            message = getString(R.string.feature_save_failed, title)
            return
        }
        if ((key == Config.HYPERMODES_SLEEP || key == Config.SyncCategory.MODES.key) && !value) {
            local.edit().remove("status_sleep").remove("status_hypermodes").apply()
        }
        if (key == Config.DND || key == Config.SyncCategory.MODES.key) {
            updateWatchDndPermission(preferences)
        }
        if (key == Config.HYPERMODES_SLEEP || key == Config.HYPERMODES_MODES || key == Config.HYPERMODES_CINEMA
            || key == Config.HYPERMODES_AUTOMATIONS || key == Config.SyncCategory.MODES.key) {
            updateRoutinesTransportPermissions(preferences, force = value)
        }
        if (key == Config.WEATHER || key == Config.SyncCategory.SYSTEM_APPS.key) {
            local.edit().remove("status_weather").remove("status_time_weather").apply()
            updateWeatherPermission(preferences)
        }
        if (key == Config.XIAOMI_BUDS || key == Config.SyncCategory.SYSTEM_APPS.key) {
            if (!Config.enabled(preferences, Config.XIAOMI_BUDS, false)) {
                local.edit().remove("status_buds").remove("status_time_buds").apply()
            } else {
                runCatching { SyncProvider.call(this, "buds_refresh", null, null) }
            }
        }
        val cameraPaused = key == Config.SyncCategory.CAMERA.key && !value
        if ((key == Config.CAMERA_PROBE && !value) || cameraPaused) {
            local.edit().remove("status_camera").remove("status_time_camera")
                .remove("status_camera_gate").remove("status_time_camera_gate").apply()
        }
        if (key == Config.CAMERA_PREVIEW || cameraPaused) {
            local.edit().remove("status_camera_preview").apply()
        }
        message = getString(if (value) R.string.feature_enabled else R.string.feature_disabled, title)
        checkSetup(keepMessage = true)
    }

    private fun updateWeatherPermission(preferences: SharedPreferences) {
        val allowed = Config.enabled(preferences, Config.WEATHER, false)
        if (local.getBoolean(WeatherBridge.ALLOW_SYNC, false) != allowed) {
            local.edit().putBoolean(WeatherBridge.ALLOW_SYNC, allowed).apply()
        }
    }

    private fun updateRoutinesTransportPermissions(preferences: SharedPreferences, force: Boolean) {
        val allowModes = Config.enabled(preferences, Config.HYPERMODES_MODES, false)
        val allowSleep = Config.sleepSyncEnabled(preferences)
        val allowCinema = Config.enabled(preferences, Config.HYPERMODES_CINEMA, false)
        val allowAutomations = Config.enabled(preferences, Config.HYPERMODES_AUTOMATIONS, false)
        val cinemaChanged = local.getBoolean(SyncProvider.ALLOW_CINEMA, false) != allowCinema
        if (cinemaChanged) {
            local.edit().putBoolean(SyncProvider.ALLOW_CINEMA, allowCinema).apply()
        }
        val changed = cinemaChanged
            || local.getBoolean(RoutinesTransportBridge.ALLOW_MODES, false) != allowModes
            || local.getBoolean(RoutinesTransportBridge.ALLOW_SLEEP, false) != allowSleep
            || local.getBoolean(RoutinesTransportBridge.ALLOW_AUTOMATIONS, false) != allowAutomations
        if (changed) {
            local.edit()
                .putBoolean(RoutinesTransportBridge.ALLOW_MODES, allowModes)
                .putBoolean(RoutinesTransportBridge.ALLOW_SLEEP, allowSleep)
                .putBoolean(RoutinesTransportBridge.ALLOW_AUTOMATIONS, allowAutomations)
                .apply()
        }
        if (changed || force) {
            val extras = android.os.Bundle().apply { putBoolean("force", force) }
            runCatching { SyncProvider.call(this, "routines_sync", null, extras) }
        }
    }

    private fun updateWatchDndPermission(preferences: SharedPreferences) {
        val allowed = Config.enabled(preferences, Config.DND, false)
        if (local.getBoolean("allow_watch_dnd", false) == allowed) return
        local.edit().putBoolean("allow_watch_dnd", allowed).apply()
        if (!allowed) runCatching { PhoneDnd.apply(this, false) }
    }

    private fun checkSetup(keepMessage: Boolean = false) {
        BridgeAccess.grant(this)
        FrameworkConnection.refreshScope()
        revision++
        runCatching { SyncProvider.call(this, "refresh", null, null) }
        if (!keepMessage) message = getString(R.string.setup_refreshed)
    }

    private fun packageHasPermission(pkg: String, permission: String): Boolean =
        packageManager.checkPermission(permission, pkg) == PackageManager.PERMISSION_GRANTED

    private fun activeWatchPackage(): String =
        WatchPlugins.active(this, FrameworkConnection.binding?.scope) ?: Config.WATCH

    private fun pluginHasPermission(permission: String): Boolean =
        packageHasPermission(activeWatchPackage(), permission)

    private fun openPluginSettings() = openPackageSettings(activeWatchPackage())

    private fun openWearable() = openApp(PairingPolicy.HOST, activeWatchPackage())

    private fun openWatchApp() = openApp(activeWatchPackage(), PairingPolicy.HOST)

    private fun openRelease(url: String) = openIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    private fun openPackageSettings(pkg: String) {
        openIntent(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", pkg, null)))
    }

    private fun openManager() {
        try {
            startActivity(Intent("org.lsposed.manager.LAUNCH_MANAGER").setPackage("com.android.shell"))
        } catch (_: RuntimeException) {
            message = getString(R.string.open_manager_error)
        }
    }

    private fun openApp(vararg packages: String) {
        val intent = packages.firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
        if (intent == null) message = getString(R.string.no_launchable_app) else openIntent(intent)
    }

    private fun restartSamsungHealth(scope: kotlinx.coroutines.CoroutineScope, onDone: () -> Unit) {
        scope.launch {
            val forced = withContext(Dispatchers.IO) {
                runCatching {
                    val userId = android.os.Process.myUid() / 100_000
                    val process = ProcessBuilder("su", "-c", "am force-stop --user $userId ${Config.SAMSUNG_HEALTH}")
                        .redirectErrorStream(true)
                        .start()
                    val finished = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                    if (!finished) {
                        process.destroyForcibly()
                        false
                    } else {
                        process.exitValue() == 0
                    }
                }.getOrDefault(false)
            }
            if (forced) {
                delay(400)
                message = getString(R.string.shealth_restarted)
                openApp(Config.SAMSUNG_HEALTH)
            } else {
                message = getString(R.string.shealth_restart_manual)
                openPackageSettings(Config.SAMSUNG_HEALTH)
            }
            onDone()
        }
    }

    private fun openIntent(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { message = getString(R.string.screen_unavailable) }
    }

    private fun formatBudsStatus(raw: String?): String {
        if (raw.isNullOrBlank()) return getString(R.string.xiaomi_buds_waiting)
        if (raw == "no_device") return getString(R.string.xiaomi_buds_no_device)
        if (raw.startsWith("disconnected:")) {
            return getString(R.string.xiaomi_buds_disconnected, raw.removePrefix("disconnected:"))
        }
        if (raw.startsWith("connected:")) {
            val parts = raw.removePrefix("connected:").split('|')
            if (parts.size >= 5) {
                fun pct(v: String) = v.toIntOrNull()?.takeIf { it in 0..100 }?.let { "$it%" } ?: "-"
                val anc = when (parts[4]) {
                    "off" -> getString(R.string.xiaomi_buds_anc_off)
                    "anc" -> getString(R.string.xiaomi_buds_anc_on)
                    "ambient" -> getString(R.string.xiaomi_buds_anc_ambient)
                    else -> getString(R.string.xiaomi_buds_anc_unknown)
                }
                return getString(R.string.xiaomi_buds_connected, parts[0], pct(parts[1]), pct(parts[2]), pct(parts[3]), anc)
            }
        }
        return raw
    }

    private data class RuntimeStatus(
        val clock: String? = null,
        val watch: String? = null,
        val modes: String? = null,
        val sleep: String? = null,
        val connection: String? = null,
        val connectionTime: Long = 0,
        val camera: String? = null,
        val cameraTime: Long = 0,
        val cameraGate: String? = null,
        val cameraPreview: String? = null,
        val weather: String? = null,
        val todosReady: Boolean = false,
        val hyperModes: HyperModesSource.Snapshot? = null,
        val hyperModesStatus: String? = null,
        val routinesTransportStatus: String? = null,
        val buds: String? = null,
    )
}

private object FrameworkConnection : XposedServiceHelper.OnServiceListener {
    private var registered = false
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    var binding by mutableStateOf<Binding?>(null)
        private set

    fun connect() {
        if (!registered) {
            registered = true
            XposedServiceHelper.registerListener(this)
        }
    }

    fun refreshScope() {
        val old = binding ?: return
        runCatching { binding = old.copy(scope = old.service.scope.toSet()) }
    }

    override fun onServiceBind(service: XposedService) {
        val connected = runCatching {
            val api = service.apiVersion
            if (api < 102) return
            Binding(service, api, service.scope.toSet(), service.getRemotePreferences(Config.PREFS))
        }.getOrNull() ?: return
        main.post { binding = connected }
    }

    override fun onServiceDied(service: XposedService) {
        main.post { if (binding?.service == service) binding = null }
    }

    data class Binding(
        val service: XposedService,
        val api: Int,
        val scope: Set<String>,
        val preferences: SharedPreferences,
    )
}
