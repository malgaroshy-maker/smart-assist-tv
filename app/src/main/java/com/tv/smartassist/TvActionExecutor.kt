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

/**
 * Executes structured TV actions (launching/closing apps, SmartTube/YouTube video search,
 * volume/media controls, HDMI input switching, and system settings).
 */
object TvActionExecutor {

    data class ExecutionResult(
        val success: Boolean,
        val statusLabel: String,
        val speakError: String? = null
    )

    private const val PKG_SMARTTUBE = "org.smarttube.stable"
    private const val PKG_YOUTUBE = "com.google.android.youtube.tv"
    private const val PKG_PROJECTIVY = "com.spocky.projengmenu"

    private val LAUNCHER_PACKAGES = setOf(
        "com.spocky.projengmenu",
        "com.google.android.tvlauncher",
        "com.realtek.leanbacklauncher.partnercustomizer",
        "com.android.systemui",
        "com.tv.smartassist"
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
            else -> ExecutionResult(true, decision.reply.ifEmpty { "Done" })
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
                statusLabel = "App not found: $pkgOrName",
                speakError = "I couldn't find that app on your TV."
            )
        }
        val intent = AppCatalog.buildLaunchIntent(context, resolved.packageName)
            ?: return ExecutionResult(
                success = false,
                statusLabel = "Cannot launch ${resolved.label}",
                speakError = "Unable to launch ${resolved.label}."
            )
        return try {
            context.startActivity(intent)
            ExecutionResult(true, "Opening ${resolved.label}")
        } catch (_: Exception) {
            ExecutionResult(false, "Failed to open ${resolved.label}", "Failed to open ${resolved.label}.")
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
        val foregroundPkg = getRecentForegroundPackage(appCtx)

        if (param.equals("all", ignoreCase = true)) {
            goHome(appCtx)
            val targets = installedApps
                .map { it.packageName }
                .filter { it !in LAUNCHER_PACKAGES }
            scheduleKills(am, targets)
            return ExecutionResult(true, "Closing background apps")
        }

        val targetPkg: String?
        val targetLabel: String

        if (pkgOrName.isBlank() || pkgOrName.equals("current", ignoreCase = true)) {
            targetPkg = foregroundPkg
            targetLabel = installedApps.firstOrNull { it.packageName == targetPkg }?.label
                ?: targetPkg
                ?: "current app"
        } else {
            val resolved = AppCatalog.resolveApp(installedApps, pkgOrName)
            targetPkg = resolved?.packageName
            targetLabel = resolved?.label ?: pkgOrName
        }

        if (targetPkg.isNullOrBlank()) {
            goHome(appCtx)
            return ExecutionResult(true, "Returning Home")
        }

        if (targetPkg == foregroundPkg || pkgOrName.equals("current", ignoreCase = true)) {
            goHome(appCtx)
        }

        scheduleKills(am, listOf(targetPkg))
        return ExecutionResult(true, "Closing $targetLabel")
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
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                    event.packageName !in LAUNCHER_PACKAGES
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
                "No YouTube/SmartTube app found",
                "Neither SmartTube nor YouTube is installed."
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
                    return ExecutionResult(true, "Searching $label: $query")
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
                ExecutionResult(true, "Volume up")
            }
            p == "down" || p == "lower" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, flags)
                ExecutionResult(true, "Volume down")
            }
            p == "mute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, flags)
                ExecutionResult(true, "Muted")
            }
            p == "unmute" -> {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, flags)
                ExecutionResult(true, "Unmuted")
            }
            p.startsWith("set:") -> {
                val pct = p.removePrefix("set:").toIntOrNull()?.coerceIn(0, 100) ?: 30
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = ((pct / 100.0) * max).toInt().coerceIn(0, max)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, flags)
                ExecutionResult(true, "Volume set to $pct%")
            }
            else -> ExecutionResult(false, "Unknown volume command")
        }
    }

    private fun mediaControl(context: Context, param: String): ExecutionResult {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val keyCode = when (param.lowercase().trim()) {
            "play_pause", "play", "pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return ExecutionResult(false, "Unknown media command")
        }
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return ExecutionResult(true, "Media: $param")
    }

    private fun switchInput(context: Context, param: String): ExecutionResult {
        val p = param.lowercase().trim()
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
                return ExecutionResult(true, "Switching to ${p.uppercase()}")
            } catch (_: Exception) {
            }
        }

        val liveTvIntent = AppCatalog.buildLaunchIntent(context, "com.apps.livetv")
        if (liveTvIntent != null) {
            context.startActivity(liveTvIntent)
            return ExecutionResult(true, "Opening Live TV")
        }

        return ExecutionResult(false, "Input switch unavailable", "Could not switch to $param.")
    }

    private fun navigateTv(context: Context, param: String): ExecutionResult {
        if (param.lowercase().trim() == "home") {
            goHome(context)
            return ExecutionResult(true, "Going Home")
        }
        return ExecutionResult(true, "Done")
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
            ExecutionResult(true, "Opening ${param.ifEmpty { "Settings" }}")
        } catch (_: Exception) {
            val fallback = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
            ExecutionResult(true, "Opening Settings")
        }
    }
}
