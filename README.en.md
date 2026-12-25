# Watch Sync

[简体中文](README.md) · **English**

An LSPosed API 102 module and Miuix Compose settings app for Xiaomi OEM apps and the stock Galaxy Watch companion stack. Current version is 0.10.5. The Android app supports API 33 and up. [Download the APK from the LSPosed repository](https://github.com/Xposed-Modules-Repo/io.github.ericfl1998.watchsync/releases)

## Setup

Starting with 0.19.7, Android installs Watch Sync as `io.github.ericfl1998.watchsync`. Android treats this as a new app. If you have `com.banana.watchsync` installed, disable the old module in LSPosed, then enable the new one and configure its scopes and sync switches.

1. Pair the watch through Galaxy Wearable.
2. Install the Watch Sync APK on the phone and enable it in an LSPosed build that supports API 102.
3. Select Xiaomi Clock and the Galaxy Watch plugin for your model: Watch4/FE uses `com.samsung.android.waterplugin`, Watch5 uses `com.samsung.android.heartplugin`, Watch6 uses `com.samsung.wearable.watch6plugin`, Watch7/Ultra uses `com.samsung.wearable.watch7plugin`, and Watch8 or later uses `com.samsung.wearable.watchuniteplugin`. Select Samsung Health Monitor if you want SHM compatibility.
4. Open Watch Sync and tap **Check setup**. Restart the scoped apps after changing scopes. Open Xiaomi Clock once to supply the first snapshot.
5. Open the floating **Sync** tab and expand a category to find its switches. For your first alarm check, create a disabled alarm in Xiaomi Clock and look for it in the stock watch Alarm app. Confirm its time, then test editing. Enable alarm alerts separately when you are ready to test ringing.

Sync no longer checks for specific APK versions. Use the original manufacturer-signed apps and enable the required LSPosed scopes. The adapters rely on private APIs, so each sync feature needs verification after an OEM app update. If Samsung Clock is installed, its native bridge takes precedence.

## Controls

The floating glass icons open **Status**, **Sync**, and **Health**. Swipe horizontally to move between them. The title and navigation bars use Miuix's backdrop blur on supported devices and use theme surfaces when the shader is unavailable. In **Sync**, tap a category title or chevron to show its options. A category starts off until you turn on its master switch. An upgrade keeps any previously saved master switch and sub-option choices. Turning a category off pauses its sub-options. Turning it back on restores the saved choices. The app follows Android’s language preference. Select **简体中文** in the app’s Android language settings to override the system language.

| Control | Behavior |
| --- | --- |
| Alarms | Publishes regular Xiaomi alarm rows to the stock Alarm app on Galaxy Watch. Translates time, enable, and delete commands for those rows back through Xiaomi Clock. Uses a fresh watch ID after a phone-side edit or a reused Xiaomi row ID. Standard weekly repeats are mapped. |
| Alarm alerts | Sends ringing and stopped events to the watch app. While alarm list and ringing sync are on, the Xiaomi Clock ringing notification is not mirrored. On the reference watch firmware, unidentified Snooze and Dismiss actions affect only the watch alert. Stops can retry for ten minutes within the same phone boot. |
| Timer alerts | Shows Xiaomi Clock timer completion with the timer name and duration. While enabled, the Xiaomi timer-finished notification is not mirrored. Phone-side dismiss and restart require an identifiable timer session. Running countdowns and watch-created timers are outside this adapter. |
| Bedtime wake-up alarm | Shows the configured Xiaomi wake-up alarm through the stock alarm list. Edit the schedule in Xiaomi Clock. |
| World clocks | Sends matched cities from Xiaomi Clock. The mapping covers 210 city IDs. Existing watch cities are preserved. |
| Do Not Disturb | Exchanges on and off state with the watch. When the watch supplies an end time, the module schedules expiry for its own phone DND rule. Grant DND access from the app. |
| Sleep mode | Enable Sleep mode under Sync → Modes. Officially signed HyperModes can sync live sleep-mode state through the Samsung plugin. Without a supported HyperModes installation, Watch Sync sends Xiaomi Clock’s weekly bedtime schedule. Edit the schedule on the phone. |
| Native SMS (experimental) | Syncs Xiaomi Messages with the watch Messages app when the Samsung plugin already has Android SMS permission. The mirrored message setting also applies while native SMS is enabled. RCS, MMS, and older message backfill require further validation. |
| Events & reminders | Uses the native Samsung Calendar transport with Android Calendar Provider and the plugin’s Calendar permission. Event records retain reminder offsets and recurrence information. |
| Xiaomi work shifts | Projects the next 90 days of scheduled work shifts into a separate read-only calendar that the Galaxy Watch plugin can read. The shift cycle is edited in Xiaomi Calendar. |
| Shift reminders | An independent switch that uses the time already set in Xiaomi Calendar when its own shift reminders are active. |
| Watch event edits | Controls whether compatible event changes arriving through the Samsung Calendar transport can write back to the phone calendar. Legacy recurring events stay read-only. |
| Mirrored event alerts | Controls forwarding of calendar notifications through Galaxy Wearable independently of native event sync. |
| Messages, Notes & tasks | Controls mirrored alerts through Samsung’s existing notification bridge. Enable the source apps in Galaxy Wearable’s notification settings. The mirror remains available while native SMS or to-do sync is enabled. |
| Super Island to Now Bar | Enable **Sync → Notifications → Super Island to Now Bar** together with the Notifications category master switch; scope Galaxy Watch Plugin in LSPosed; also scope System UI (`com.android.systemui`) so manually dismissing the phone island while keeping the underlying notification removes the watch card too (without it, island timeouts and `dismissIsland` still apply). Converts Xiaomi focus / Super Island notifications (reads title, progress and timer fields from `miui.focus.param` / `param.custom` `baseInfo`, `param_island` image-text and progress-text blocks, `highlightInfo`, short `hintInfo` text such as pickup codes (shown as sub-text), and honors the `cancel` signal) directly into bridged Live Updates on the watch, bypassing the Samsung plugin’s filter on `0x40000` notifications, and suppresses the normal mirrored copy to avoid duplicates. Excludes calls, media and group summaries. HyperOS’s Greeze freezer suspends background plugin processes and delays cards: as long as Watch Sync has Root access, enabling this switch automatically writes watch plugin packages to unrestricted battery and the Greeze no-freeze list on app open or toggle (no manual one-tap setup click required; running **Status → Prepare pairing apps** applies it immediately too). Requires One UI Watch 9 or newer with bridged Live Updates support. Cards enter the Now Bar out of the box with no manual live-update permission toggle needed on the watch; the default icon-only style shows the original app icon, and to show capsule text you can manually switch the Samsung Life Assistant entry to icon-with-text in the watch’s Now Bar style settings once (no PC/adb needed). To prevent the stock Now Bar app settings page from throwing `NameNotFoundException` (and crashing SystemUI) for phone package names that are not installed on the watch, bridged cards use the built-in Samsung Life Assistant package (`com.samsung.android.app.sreminder`) as their host package on the watch while keeping the original app icon and text, so they group under that single entry in Now Bar settings instead of creating one per phone app. |
| To-dos | Syncs simple Xiaomi Notes to-dos and their reminder times into the stock watch Reminder app. Experimental. |
| Allow watch to-dos to change Notes | Separate opt-in for creating, editing, completing and deleting linked simple to-dos. |
| Import watch recordings | Uses Xiaomi Recorder’s library after the Samsung plugin finishes a stock watch recording transfer. |
| SHM compatibility | Ports the app-scoped behavior of the supplied SHM Unlocker 1.1.0 to API 102. Use original Samsung-signed apps. Enable their scopes and restart them after changes. Use one SHM module at a time. |
| Diagnostics | Status → Diagnostics shows the latest 400 camera and Samsung Health events with category filters, copy, export and clear. Identifiers are redacted; photos, messages, accounts and health record contents are not logged. |

## Galaxy Watch coverage

| Feature | Route in this build |
| --- | --- |
| Xiaomi Clock | Alarm list, supported alarm edits, ringing, timer completion, wake-up alarm and matched world-clock cities |
| Modes | DND state and an experimental phone-to-watch weekly sleep schedule |
| Messages | Experimental native SMS plus independent controls for forwarded notifications |
| Calendar | Event records and reminder offsets through the Samsung plugin’s Android Calendar Provider bridge, with controls for watch edits and forwarded alerts |
| Contacts, calls and weather | Existing Galaxy Wearable connection after pairing and permissions |
| Photos, music and voice recordings | Existing Galaxy Wearable media transfer routes |
| Samsung Health Monitor | SHM Unlocker compatibility hooks |
| Xiaomi Notes and tasks | Notes notification forwarding and an experimental native Reminder bridge for simple text to-dos |
| Camera Controller | Opt-in stock launcher compatibility, Bluetooth Photo preview and shutter with the stock Galaxy Watch app. Paired playback and capture need device validation. |
| Advanced sync | A running timer, full Sleep Mode write-back, Samsung RCS and cross-device call handoff still require device-specific validation or adapters |

The Samsung plugin exposes distinct transports for Reminder records, Camera Controller, Gallery and Voice Recorder. The built-in categories link to Galaxy Wearable for the flows it already supports. These flows can vary by firmware, region and permissions.

Add the officially signed HyperModes app and the Galaxy Watch plugin to the Watch Sync scope in LSPosed. HyperModes 4.0.3 and later support mode control in the background. Enable **Theater mode** under **Sync → Modes** to control Cinema mode on the phone from the watch’s Theater mode. A settings observer picks up sleep-mode changes triggered on the phone in the background.

The updated HyperModes schema records a version, a revision, and the last active-mode change time. Watch Sync also reads legacy configurations. The current Xiaomi pairing path supports sleep state. The native custom-mode catalog, controls from the watch, and routine lists and run requests require a compatible Samsung Modes and Routines phone host for transport.

Sync modes and Sync automations appear under Modes and require a working native Samsung sync connection.

Add **Xiaomi Weather** and the **Galaxy Watch plugin** to the Watch Sync scope in LSPosed and restart both apps. Enable **Sync → Xiaomi system apps → Sync Xiaomi Weather · Beta** to read the current location, saved cities, and forecasts in the Xiaomi Weather process and send them to Samsung Weather on your watch. This setting defaults to off after upgrading. Samsung Weather can replace cities saved only on the watch, so manage cities in Xiaomi Weather while sync is enabled. Turning sync off restores standalone weather when the same watch reconnects. Previously replaced cities are not restored automatically.

### Calendar shifts and recording imports

For shifts, select **Xiaomi Calendar** and **Galaxy Watch Plugin** in LSPosed. Restart both apps, enable **Sync → Calendar → Events & reminders** and **Xiaomi work shifts**, and reopen Xiaomi Calendar with a subscribed shift cycle. Shift events are generated for the next 90 days, using the system time zone. Work days appear as all-day entries by default. If both shift reminder switches are on, the generated calendar also schedules an at-time reminder. This can appear on the phone alongside the shift card's own alert. A failed source read preserves the last generated entries. When Xiaomi Calendar is running, disabling shift sync clears only the events generated by Watch Sync.

For recordings, select **Xiaomi Recorder** and **Galaxy Watch Plugin** in LSPosed. Enable **Sync → Xiaomi system apps → Import watch recordings**, open Xiaomi Recorder, and use the stock Samsung transfer on the watch. Watch Sync handles a file after the plugin finishes the transfer and checks its contents before adding a copy to Xiaomi Recorder's library. Imports are one-way and deduplicated. The Samsung transfer remains available if the import cannot access the file. Unavailable import metadata expires after seven days. A verified file with no playable audio is cleared from the import queue. Access after a phone reboot needs paired-device validation.

Xiaomi Weather versions that use the native forecast provider, such as 18.0.1.4-R, are currently unsupported. Watch Sync displays this status in the Sync screen.

### Xiaomi earbuds in the Buds Controller

Select Xiaomi Bluetooth Extension (`com.xiaomi.bluetooth`) and the Galaxy Watch plugin for your watch in LSPosed, then restart the plugin and reconnect the earbuds. Open **Sync → Xiaomi system apps** and enable the experimental Buds Controller option. It is off by default and provides battery and wear status as well as noise cancellation, transparency, and off modes. Availability depends on the earbuds and system version.

### Xiaomi Notes to-dos

Select **Galaxy Watch Plugin** and **Xiaomi Notes** in LSPosed. Restart both apps, open Watch Sync, and enable **Sync → Notifications → To-dos**. Open Xiaomi Notes once to start its adapter. The ready status confirms a recent merge through the Xiaomi Notes adapter and Samsung plugin. Open the stock Reminder app on the watch to check delivery.

Start with a disposable plain-text to-do and leave **Allow watch to-dos to change Notes** off while checking delivery. Enable that separate switch to test creating, completing, and deleting the test to-do from the watch. Basic one-time reminders use the Notes scheduler. The adapter covers the legacy Notes provider's plain-text to-dos, with attachments, checklists, recurring items, all-day records and shared groups outside this path. If Notes stops running, reopen it to restore the connection.

The adapter uses a scoped Notes process and a caller-checked bridge. Failed reads stop the merge. Missing Notes rows do not erase unrelated Samsung records. Matching IDs and modification timestamps are checked before watch changes are applied. Imported watch IDs recover from the Notes row after an interrupted save. Cleanup of old duplicates requires proof of ownership and matching unchanged contents.

### Camera Controller

1. Select **Galaxy Watch Plugin** and **Xiaomi Camera** in LSPosed. The stock watch controller must support Bluetooth preview. The adapter supports the legacy `g2()` entry, the Camera 6.8 `ms().o` path, and the 15 Ultra module capture path (`Camera2Module.onCameraOpened`) used since Camera 6.7, and falls back to locating a valid preview Surface when preview fields change.
2. Grant **Nearby devices** to the Galaxy Watch plugin and Xiaomi Camera. On the phone, open **Sync → Camera Controller** and enable **Stock Camera Controller (Bluetooth beta)**. Once the bonded watch is reachable, the module sends the controller-specific Bluetooth compatibility value. You can open **Watch camera diagnostics** to check whether it was sent.
3. Unlock the phone and open **Camera Controller** on the watch. Exiting the watch controller closes the phone camera opened for that session. If HyperOS blocks background launch, repair the Galaxy Watch plugin’s background launch permission from the Sync screen, or open Xiaomi Camera yourself and leave it in **Photo** mode.
4. Look for the live image and take one test photo on the watch. Confirm it appears in Xiaomi Gallery. Lock the phone or leave Camera and verify the preview stops.

The beta reads the active Xiaomi preview surface and sends its centre crop as 640×640 H.264 at 30 FPS, 700 kbps CBR, 2-second keyframe intervals, realtime priority, and low-latency mode over the bonded watch’s Bluetooth media channel. PixelCopy sampling runs on a dedicated background thread, and encoded frames are written header-plus-payload in one write from a dedicated RFCOMM writer thread with a 2-frame backpressure cap. If sampled pixels stay digitally black, it retries a full-frame copy and probes for a SurfaceView in the window that actually produces live preview pixels. A separate control connection handles keepalive, pause, resume, keyframes and teardown. When no session is active, `notify-camera-controller-app-resumed` restarts viewfinder streaming. For watch7plugin 2.2.15 the module reads obfuscated `CapabilityInfo.j()` with generic Set scanning and a camera capability fallback, blocks `DisplayDeviceListReceiver.onReceive` on non-Samsung hosts to avoid `semGetWifiDisplayStatus()` crashes, and clears/suppresses the ID 2102 notification-access nag only while notification access is actually granted. It closes when the camera loses focus, the device locks, the watch exits, or the feature is turned off. Preview data travels directly over Bluetooth. The module uses Xiaomi Camera’s Photo shutter and reports success after its capture callback. Wi-Fi Display, watch zoom and focus controls, video recording controls, and thumbnail transfer remain outside this adapter.

**Open Xiaomi Camera from the watch** and **Xiaomi Camera shutter** process commands when the stock controller is already available. **Watch camera diagnostics** reports what the plugin sees. The Bluetooth beta coordinates launch and shutter through its own switch. Turning it off ends the module’s preview without disabling the watch app. A watch app already disabled by an earlier version may need separate recovery.

- [Samsung watch and phone compatibility](https://www.samsung.com/us/support/answer/ANS10004668/)
- [Samsung Galaxy Watch media syncing](https://www.samsung.com/us/support/troubleshoot/TSG10001576/)


## HyperModes third-party action SDK

Watch Sync 0.10.3 integrates the HyperModes 5.0 third-party action SDK. With HyperModes 5.0 installed, **Modes → More settings → App actions** and **Automations → Add action → Third-party apps** discover **Watch Sync** and expose these Galaxy Watch controls after authorization:

- Always-on display
- Raise to wake
- Wake on touch
- Wake on bezel
- Watch Do Not Disturb
- Power saving

Actions run through the SDK `WatchActionService`; the hooked Galaxy Watch plugin process sends `/routine/actionHandler/runAction` to the watch's native Routines action handlers. Keep the watch connected and enable the Galaxy Watch plugin scope in LSPosed. HyperModes requests authorization using the real package name and signing identity on first use.

## Build and validation

Install a JDK 17 or newer and Android SDK 37.2. The project includes the Gradle 9.6.1 wrapper. Use `./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug`. For repeated local installs, set `WATCHSYNC_DEBUG_KEYSTORE` to your own Android debug keystore.

Version 0.10.5 passed JVM tests, Lint, and APK metadata checks. The stock companion and OEM hooks need paired hardware to verify delivery and writes. The included SHM compatibility code uses the supplied module as a reference.

- [Miuix Android setup](https://compose-miuix-ui.github.io/miuix/zh_CN/guide/getting-started)
- [libxposed API 102](https://github.com/libxposed/api)

### Calendar reminders

An event record carries its schedule and its reminder offset. Those fields go through Calendar sync. If the watch schedules the synced reminder, its Calendar app owns the resulting watch notification. A Xiaomi Calendar notification firing on the phone can also be forwarded separately by Galaxy Wearable. **Mirrored event alerts** controls only that second route. Test an upcoming timed event with one reminder, then an all-day or repeating event, before changing the mirrored setting. Clock alarms and bedtime wake-up alarms use the separate Clock category.

## Xiaomi Health

The third tab controls a separate LSPosed hook for Xiaomi Health (`com.mi.health`). Add that app to the module scope, reopen Watch Sync to grant its bridge URI, enable **Watch status in Xiaomi Health**, and restart Xiaomi Health. The Devices tab shows a Galaxy Wearable badge. The badge checks the latest Galaxy Watch plugin result, expires a stale connection, and leaves Xiaomi Health’s pairing and device database alone.

### Fusion Device Center

Keep the Galaxy Watch plugin in the module scope, restart the related apps, and enable **Health → Xiaomi Health → Show watch in Fusion Device Center**. While the watch is connected, Xiaomi Fusion Device Center lists the Galaxy Watch as a health device. Tapping it shows the battery level and offers find-watch ringing. The module uses Xiaomi Health’s device-center and find-device interfaces and removes its entry when the watch disconnects or the switch is turned off. Find-watch ringing depends on the watch’s Samsung Find service and the enabled Galaxy Watch plugin scope.

### Automatic Galaxy Watch health data insertion

Add the signed **Samsung Health** and **Xiaomi Health** to the LSPosed scope, then restart both apps and sign in to both health apps. Turn on **Health → Xiaomi Health → Automatic health data insertion** and select the data types you want. Once both apps have initialized, the module reads new Galaxy Watch records after Samsung Health's write callback. Xiaomi Health's loaded adapter invokes its own record writer when records are ready. Opening either app can also trigger a catch-up read while Samsung Health's companion process is available.

The adapter looks back up to seven days. It supports steps, recorded heart rate and blood oxygen values, sleep with available stages, workout calories, and walking, running, cycling and hiking summaries. Existing Xiaomi records keep their own source identifier. The native Xiaomi record keys make rereading the same timestamps idempotent. The handoff is local and temporary. Xiaomi Health applies its usual account and cloud settings to the inserted records.

The direct path requires neither Health Connect nor a replacement app on the watch. Once enabled, it runs as the two original apps become available. If HyperOS stops both app processes, normal watch delivery or opening Samsung Health again can restart the source. The write side also needs Xiaomi Health’s process and account to be available. End-to-end behavior with paired hardware has not been verified.

Health bridges bind each direction to the verified Xiaomi and Samsung accounts. When upgrading from 0.19.2 or after changing accounts, turn the desired health direction off and back on to confirm the current accounts. The bridge pauses if either identity is unavailable.

### Xiaomi scale records in Samsung Health

Select **Xiaomi Health** and **Samsung Health** in LSPosed. Restart both apps after setting their scopes and sign in to both. Under **Health → Xiaomi Health**, enable **Write scale data to Samsung Health** and leave **Include body composition** on to import the optional measurements. The reverse switch starts off and works independently of Galaxy Watch imports.

The adapter recognizes supported Yunmai and Huami scales that Xiaomi identifies as owned devices in its Eco registry. History from plugin-only scales waits for a way to verify the measurement profile. It watches the native weight writer for successful saves and looks back up to 30 days (the latest 256 matching records). It sends weight, the original measurement time and time zone, and available body fat percentage, fat mass and skeletal muscle mass. Manual entries, measurements for secondary scale profiles, and other accessory types are outside this adapter.

Samsung Health saves the records through its own weight store with an import note. Existing same-time records are preserved, including edits made in Samsung Health. Body composition applies to newly imported records. Failed measurements retry independently without holding up later measurements. Existing records follow the destination app's usual account and cloud settings. The temporary local handoff uses the two original apps and does not use Health Connect. Both app processes need to be available. Storage and display on a physical phone still need validation.

## Extend Unlock

On the third tab, select **Phone security → Open Extend Unlock**. Watch Sync opens Google’s enrollment page when Android permits it and opens Android security settings when the direct entry is unavailable. On builds that expose Extend Unlock, confirm your screen lock and choose **Trusted devices**. [Android Extend Unlock](https://support.google.com/android/answer/9075927)

## Samsung Health tweaks

**Health → Samsung Health tweaks** (collapsed by default; tap to expand) contains **SHM Unlocker**, the full set of SHealth Tweak controls (**Developer mode**, **Region spoofing**), **Lock China map & location (AMap)**, **Health Service bridge (SH Bridge)**, and **Apply and restart Samsung Health**. Select Samsung Health (`com.sec.android.app.shealth`, original Samsung signature) in LSPosed, enable the tweaks you want, and restart Samsung Health:

- **Developer mode**: unlocks all `FeatureList` debug switches, bypasses `FeatureSettingOn` / `CscManagerOn` and developer-key verification, and exposes **SetFeatures** under Samsung Health → Settings → About.
- **Region spoofing**: overrides CSC, MCC, Samsung Account 2/3-letter country codes, `CountryLookup`, `AccountCountryLookup`, `Locale`, `TelephonyManager`, China consent/sync checks, and uses cross-version DEX discovery to override China-flavor `isChinaApk` feature gates and `SHEALTH#CSCUtils` so China Samsung Health builds also unlock global tabs, Fitness video programs, AI food scan, Mindfulness, Heart Health, BP Trend, PHR, and Sleep Coaching Plus when spoofed to another country. Selectively redirects only the unauthenticated Fitness/Program/related-content APIs (`api.samsunghealthcn.com` → `api.samsungknowledge.com`) and clears stale empty Discover ETag caches, and points Discover service cards (welcome and standard `#/intro` details) at Samsung's official global static page while trusting that host for its web bridge, so cards no longer open an XML `AccessDenied` after switching regions while leaving China Samsung Account and cloud sync endpoints untouched, and preserves domestic convenience features on China builds (WeRun/WeChat step-sync entry, Boohee Chinese food DB, China Wear OS companion fallback, and AMap workout-result UI compatibility). Writes `final_feature_list_pref` across all 12 supported regions.
- **Lock China map & location (AMap)**: for China Samsung Health builds that bundle AMap and AMap APS location SDKs (such as `7.1.4.004`). Keeps workout maps, Daily Activity maps, GCJ-02 coordinate conversion, and domestic/native location services locked to AMap even while spoofing another region, without affecting FCM push or Wear OS sync. Automatically skipped on global builds that lack the AMap SDK.
- **Health Service bridge (SH Bridge)**: releases both modern Health SDK (`SdkPolicyManager`), legacy HealthDataStore/PHD SDK (`PhdSdkPolicyManager`), and consent (`AbstractUserPermissionManager`) checks so China Health Service 3.x (`com.samsung.android.swsportplugin`, including WeChat Sports sync, Omron BLE devices, and meal scan writes) works reliably on both global and region-spoofed China Samsung Health 7.x. Note that when enabled, this applies to all partner apps using those Health SDK paths.
- **Unlock Watch8 trackers (Vascular Load & Antioxidant)**: patches watch capability checks (`vascular_load_feature`, `antioxidant`) in memory for Galaxy Watch devices (excluding Ring/Fit/Buds) without polluting persisted preferences, and enables `Common_watch8_trackers`. Actual watch-side sensor collection still depends on watch hardware and firmware.
- **Unlock 3-month recap**: enables `animated_report_show_entry_point` and wraps the `AnimatedReport` language whitelist via cross-version DEX discovery so the 3-month animated health recap card appears on Home in Chinese and any region.
- **Unlock phone-side hidden features**: unlocks phone-only features that do not require watch-side cooperation, including BP/glucose camera OCR input (`sensor_trackers_enable_ocr`), Health Records (PHR) and FHIR import across all regions (preserving native US/KR/IN PHR when Region spoofing already targets those countries), cycle skin-temperature prediction in all regions, Together on non-Samsung China builds, sleep delete menu for all dates, and 7-day / custom-range data export.
- **Health Service 3.0.01+ compat (AI Meal Scanner)**: add the original Samsung-signed China Health Service (`com.samsung.android.swsportplugin`) to the LSPosed module scope to enable. Uses cross-version DEX discovery before `Application.onCreate` to bypass the One UI `SemFloatingFeature` (`SEC_FLOATING_FEATURE_COMMON_CONFIG_AI_VERSION`) startup crash on non-Samsung phones, enable the Douguo AI Meal Scanner, and supply a local Samsung Account fallback when the system Samsung Account provider is absent (without touching native signature verification).

The adaptations use [SHealth Tweak 2.0.0](https://github.com/alt-0191/shealth-tweak/tree/db103d5808e4e2527803b4f42b75a74fb3b01123) and [SH Bridge 2.0.0](https://github.com/LJLlw/SH-Bridge/tree/e79fd4df1ac410d3ee842c7963a225b546a2623f) under the MIT license. The original licenses are bundled with the source and APK.

## Pairing health check

On **Status**, tap **Prepare pairing apps** and approve Watch Sync in your root manager. The helper discovers installed Wear OS China or Global, Galaxy Wearable, Samsung's model-specific or unified Watch Manager, Samsung Health, and Samsung Health Monitor. It checks the APK signatures before granting any permission. When several managers are installed, it selects the uniquely running manager. Open the paired device in Galaxy Wearable if the selection is ambiguous, then run the check again. Galaxy Wearable's pairing flow installs the manager for the device. The preparation feature supports more manager packages than the synchronization adapters.

The action grants nearby-device and other pairing essentials declared by supported apps. On the compatible sync plugin, it selects additional SMS, calendar, media, notification listener and DND access based on enabled features. Existing grants are preserved. On Xiaomi devices, preparation directly writes PowerKeeper `noRestrict`, locks prepared apps (and Watch Sync itself) in memory, requests autostart, background activity start, lock-screen display, and overlay (`SYSTEM_ALERT_WINDOW`) permissions, approves Samsung Health / SHM App Links for watch-to-phone jumps, sets the active standby bucket, and reports the results alongside background launch, background AppOps, and Doze status.

The connection badge checks that a reachable node also advertises the stock Watch Alarm or Timer capability. A reachable node without either capability shows **Watch sync unverified**. Rerunning preparation preserves the boot recovery setting you selected.

For **Native PowerKeeper policy**, enable `com.miui.powerkeeper` (Battery and Performance) in the module scope, then reboot. The signed Xiaomi **4.2.00** build, version code **40200**, is supported. The hook applies No restrictions to prepared, signed packages that have no saved Xiaomi battery policy. The optional startup job reapplies Android background settings and rebinds already-authorized notification listeners. The status page shows the latest result by package. Bridge URI grants for supported integrations are refreshed independently on boot.

**Fix Galaxy Wearable region mismatch** is automatically enabled when **Prepare pairing apps** prepares the original, Samsung-signed `com.samsung.android.app.watchmanager` (and can also be toggled in the Pairing health check card). Enable `com.samsung.android.app.watchmanager` in the LSPosed scope and reopen it; during watch plugin update/download requests on China SIMs (`460`), the hook supplies global Stub region parameters and Samsung's official global `stub_url` to avoid the "Your SIM card country/region doesn't match your Samsung account country/region" error.

The app now covers the setup and policy changes that let services run after their Recents task is removed. HyperOS Launcher, device memory pressure and individual companion implementations also affect survival. The actual swipe-and-reboot behavior still needs a paired Xiaomi and Watch test.

- [Samsung unified Watch Manager](https://galaxystore.samsung.com/detail/com.samsung.wearable.watchuniteplugin)
- [Xiaomi Background autostart](https://www.mi.com/uk/support/faq/details/KA-507608/)
