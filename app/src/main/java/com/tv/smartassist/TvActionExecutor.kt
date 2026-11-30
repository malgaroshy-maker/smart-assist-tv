package com.tv.smartassist

import android.app.ActivityManager
import android.app.SearchManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import kotlinx.coroutines.launch

/**
 * Executes structured TV actions (launching/closing apps, SmartTube/YouTube video search,
 * volume/media controls, HDMI input switching, and system settings).
 */
object TvActionExecutor {

    data class ExecutionResult(
        val success: Boolean,
        val statusLabel: String,
        val speakError: String? = null,
        /** When set the overlay shows these rows (e.g. several HDMI inputs) instead of dismissing. */
        val picker: List<PickerItem>? = null,
        val pickerTitle: String = ""
    )

    private const val PKG_SMARTTUBE = "org.smarttube.stable"
    private const val PKG_YOUTUBE = "com.google.android.youtube.tv"
    private const val PKG_PROJECTIVY = "com.spocky.projengmenu"

    private val LAUNCHER_PACKAGES = setOf(
        "com.spocky.projengmenu",
        "com.google.android.tvlauncher",
        "com.realtek.leanbacklauncher.partnercustomizer",
        "com.android.systemui"
    )

    private val mainHandler = Handler(Looper.getMainLooper())

    fun execute(
        context: Context,
        decision: GeminiClient.AssistantDecision,
        installedApps: List<AppCatalog.TvApp>
    ): ExecutionResult {
        return when (decision.action) {
            "launch_app" -> launchApp(context, decision.packageName, installedApps)
            "close_app" -> closeApp(context, decision.packageName, decision.param, installedApps)
            "search_video" -> searchVideo(context, decision.query, decision.player, installedApps)
            "control_volume" -> controlVolume(context, decision.param)
            "media_control" -> mediaControl(context, decision.param)
            "switch_input" -> switchInput(context, decision.param)
            "navigate_tv" -> navigateTv(context, decision.param)
            "open_settings" -> openSettings(context, decision.param)
            else -> ExecutionResult(true, decision.reply.ifEmpty { Lang.str(context, R.string.done) })
        }
    }

    private fun launchApp(
        context: Context,
        pkgOrName: String,
        installedApps: List<AppCatalog.TvApp>
    ): ExecutionResult {
        val resolved = AppCatalog.resolveApp(installedApps, pkgOrName)
        if (resolved == null) {
            return ExecutionResult(
                success = false,
                statusLabel = Lang.str(context, R.string.app_not_found_status, pkgOrName),
                speakError = Lang.str(context, R.string.app_not_found_speak)
            )
        }
        val intent = AppCatalog.buildLaunchIntent(context, resolved.packageName)
            ?: return ExecutionResult(
                success = false,
                statusLabel = Lang.str(context, R.string.cannot_launch_status, resolved.label),
                speakError = Lang.str(context, R.string.cannot_launch_speak, resolved.label)
            )
        return try {
            context.startActivity(intent)
            ExecutionResult(true, Lang.str(context, R.string.opening_app, resolved.label))
        } catch (_: Exception) {
            ExecutionResult(false, Lang.str(context, R.string.open_failed, resolved.label), Lang.str(context, R.string.open_failed, resolved.label))
        }
    }

    private fun closeApp(
        context: Context,
        pkgOrName: String,
        param: String,
        installedApps: List<AppCatalog.TvApp>
    ): ExecutionResult {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val own = appCtx.packageName
        val closeCurrent = pkgOrName.isBlank() || pkgOrName.equals("current", ignoreCase = true)

        // "Close this app" while the built-in player is on screen closes the player itself (A3)
        if (closeCurrent && TvPlayerActivity.isVisible) {
            TvPlayerActivity.finishCurrent()
            return ExecutionResult(true, Lang.str(context, R.string.closing_player))
        }
        val foregroundPkg = getRecentForegroundPackage(appCtx)

        if (param.equals("all", ignoreCase = true)) {
            TvPlayerActivity.finishCurrent()
            goHome(appCtx)
            val targets = installedApps
                .map { it.packageName }
                .filter { it !in LAUNCHER_PACKAGES && it != own }
            scheduleKills(am, targets)
            return ExecutionResult(true, Lang.str(context, R.string.closing_bg))
        }

        val targetPkg: String?
        val targetLabel: String

        if (pkgOrName.isBlank() || pkgOrName.equals("current", ignoreCase = true)) {
            targetPkg = foregroundPkg
            targetLabel = installedApps.firstOrNull { it.packageName == targetPkg }?.label
                ?: targetPkg
                ?: Lang.str(context, R.string.current_app_label)
        } else {
            val resolved = AppCatalog.resolveApp(installedApps, pkgOrName)
            targetPkg = resolved?.packageName
            targetLabel = resolved?.label ?: pkgOrName
        }

        if (targetPkg.isNullOrBlank()) {
            goHome(appCtx)
            return ExecutionResult(true, Lang.str(context, R.string.returning_home))
        }
        if (targetPkg == own) {
            TvPlayerActivity.finishCurrent()
            return ExecutionResult(true, Lang.str(context, R.string.closing_player))
        }

        if (targetPkg == foregroundPkg || pkgOrName.equals("current", ignoreCase = true)) {
            goHome(appCtx)
        }

        scheduleKills(am, listOf(targetPkg))
        // killBackgroundProcesses is weak (streaming apps keep playing): also force-stop through the local adb.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch { AppStopper.forceStop(appCtx, listOf(targetPkg)) }
        return ExecutionResult(true, Lang.str(context, R.string.closing_app, targetLabel))
    }

    private fun scheduleKills(am: ActivityManager, packages: List<String>) {
        val killAll = {
            for (pkg in packages) {
                try {
                    am.killBackgroundProcesses(pkg)
                } catch (_: Exception) {
                }
            }
        }
        // Pass 1 shortly after leaving foreground, Pass 2/3 once Android lowers process OOM score
        mainHandler.postDelayed({ killAll() }, 250L)
        mainHandler.postDelayed({ killAll() }, 1000L)
        mainHandler.postDelayed({ killAll() }, 2200L)
    }

    private fun getRecentForegroundPackage(context: Context): String? {
        return try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val end = System.currentTimeMillis()
            val start = end - 30 * 60 * 1000L
            val events = usm.queryEvents(start, end) ?: return null
            val event = UsageEvents.Event()
            var lastPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val isOverlay = event.packageName == context.packageName &&
                    event.className?.endsWith(".AssistActivity") == true
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                    event.packageName !in LAUNCHER_PACKAGES && !isOverlay
                ) {
                    lastPkg = event.packageName
                }
            }
            lastPkg
        } catch (_: Exception) {
            null
        }
    }

    private fun goHome(context: Context) {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(homeIntent)
    }

    private fun searchVideo(
        context: Context,
        query: String,
        preferredPlayer: String,
        installedApps: List<AppCatalog.TvApp>
    ): ExecutionResult {
        if (query.isBlank()) {
            val fallbackPkg = if (preferredPlayer == "youtube") PKG_YOUTUBE else PKG_SMARTTUBE
            return launchApp(context, fallbackPkg, installedApps)
        }

        val hasSmartTube = installedApps.any { it.packageName == PKG_SMARTTUBE }
        val hasYouTube = installedApps.any { it.packageName == PKG_YOUTUBE }

        val targetPkg = when {
            preferredPlayer == "youtube" && hasYouTube -> PKG_YOUTUBE
            hasSmartTube -> PKG_SMARTTUBE
            hasYouTube -> PKG_YOUTUBE
            else -> return ExecutionResult(
                false,
                Lang.str(context, R.string.no_ytb_status),
                Lang.str(context, R.string.no_ytb_speak)
            )
        }

        val encoded = Uri.encode(query)
        val intents = if (targetPkg == PKG_SMARTTUBE) {
            // SmartTube parses youtube://search?q=... cleanly via SplashActivity -> SearchTagsActivity
            listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("youtube://search?q=$encoded")).apply {
                    setPackage(PKG_SMARTTUBE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } else {
            listOf(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                    setPackage(PKG_YOUTUBE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                Intent("android.media.action.MEDIA_PLAY_FROM_SEARCH").apply {
                    setPackage(PKG_YOUTUBE)
                    putExtra(SearchManager.QUERY, query)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        }

        for (intent in intents) {
            try {
                if (intent.resolveActivity(context.packageManager) != null) {
                    context.startActivity(intent)
                    val label = if (targetPkg == PKG_SMARTTUBE) "SmartTube" else "YouTube"
                    return ExecutionResult(true, Lang.str(context, R.string.searching_app, label, query))
                }
            } catch (_: Exception) {
            }
        }

        return launchApp(context, targetPkg, installedApps)
    }

    private fun controlVolume(context: Context, param: String): ExecutionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val p = param.lowercase().trim()
        val flags = AudioManager.FLAG_SHOW_UI

        return when {
            p == "up" || p == "raise" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, flags)
                ExecutionResult(true, Lang.str(context, R.string.vol_up))
            }
            p == "down" || p == "lower" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, flags)
                ExecutionResult(true, Lang.str(context, R.string.vol_down))
            }
            p == "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, flags)
                ExecutionResult(true, Lang.str(context, R.string.vol_muted))
            }
            p == "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, flags)
                ExecutionResult(true, Lang.str(context, R.string.vol_unmuted))
            }
            p.startsWith("set:") -> {
                val pct = p.removePrefix("set:").toIntOrNull()?.coerceIn(0, 100) ?: 30
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = ((pct / 100.0) * max).toInt().coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, flags)
                ExecutionResult(true, Lang.str(context, R.string.vol_set, pct))
            }
            else -> ExecutionResult(false, Lang.str(context, R.string.vol_unknown))
        }
    }

    private fun mediaControl(context: Context, param: String): ExecutionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val keyCode = when (param.lowercase().trim()) {
            "play_pause", "play", "pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return ExecutionResult(false, Lang.str(context, R.string.media_unknown))
        }
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return ExecutionResult(true, Lang.str(context, R.string.media_label, param))
    }

    private fun switchInput(context: Context, param: String): ExecutionResult {
        val p = param.lowercase().trim()
        if (p == "auto" || p == "working" || p == "active") return switchToWorkingHdmi(context)
        val projActivity = when (p) {
            "hdmi1", "hdmi 1" -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourceHDMI1Activity"
            "hdmi2", "hdmi 2" -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourceHDMI2Activity"
            "hdmi3", "hdmi 3" -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourceHDMI3Activity"
            "hdmi4", "hdmi 4" -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourceHDMI4Activity"
            "av" -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourceAVActivity"
            "tv", "livetv" -> null
            else -> "com.spocky.projengmenu.ui.guidedActions.activities.input.SourcePopupActivity"
        }

        if (projActivity != null) {
            try {
                val intent = Intent().apply {
                    component = ComponentName(PKG_PROJECTIVY, projActivity)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                return ExecutionResult(true, Lang.str(context, R.string.switching_to, p.uppercase()))
            } catch (_: Exception) {
            }
        }

        val liveTvIntent = AppCatalog.buildLaunchIntent(context, "com.apps.livetv")
        if (liveTvIntent != null) {
            context.startActivity(liveTvIntent)
            return ExecutionResult(true, Lang.str(context, R.string.opening_livetv))
        }

        return ExecutionResult(false, Lang.str(context, R.string.input_unavail_status), Lang.str(context, R.string.input_unavail_speak, param))
    }

    /** B6: switch to the HDMI input that has a signal; several -> let the user pick from a list. */
    private fun switchToWorkingHdmi(context: Context): ExecutionResult {
        val inputs = HdmiDetector.connectedInputs(context)
        fun launch(i: HdmiDetector.Input): ExecutionResult =
            if (HdmiDetector.launch(context, i.id)) ExecutionResult(true, Lang.str(context, R.string.switching_to, i.label))
            else ExecutionResult(false, Lang.str(context, R.string.input_unavail_status), Lang.str(context, R.string.input_unavail_speak, i.label))
        return when (inputs.size) {
            0 -> ExecutionResult(false, Lang.str(context, R.string.hdmi_none_status), Lang.str(context, R.string.hdmi_none_speak))
            1 -> launch(inputs[0])
            else -> ExecutionResult(
                success = true,
                statusLabel = Lang.str(context, R.string.hdmi_pick_title),
                picker = inputs.map { i -> PickerItem(title = i.label, subtitle = i.id) { launch(i) } },
                pickerTitle = Lang.str(context, R.string.hdmi_pick_title)
            )
        }
    }

    private fun navigateTv(context: Context, param: String): ExecutionResult {
        if (param.lowercase().trim() == "home") {
            goHome(context)
            return ExecutionResult(true, Lang.str(context, R.string.going_home))
        }
        return ExecutionResult(true, Lang.str(context, R.string.done))
    }

    private fun openSettings(context: Context, param: String): ExecutionResult {
        val action = when (param.lowercase().trim()) {
            "wifi", "network" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            ExecutionResult(true, Lang.str(context, R.string.opening_app, param.ifEmpty { "Settings" }))
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
            ExecutionResult(true, Lang.str(context, R.string.opening_app, "Settings"))
        }
    }
}
