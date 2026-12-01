package com.tv.smartassist

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * "Close apps fully": finds the apps that are playing sound (`dumpsys audio` through the TV's own authorised adb,
 * uid -> package through PackageManager) and force-stops apps (`am force-stop`). Protected packages
 * ([StopRules.isProtected]) are never stopped, whatever asks.
 */
object AppStopper {
    private const val TAG = "SmartAssistStop"

    fun imePackage(ctx: Context): String? = try {
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')?.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    /** Unknown (not installed) packages count as system: there is nothing to stop. */
    fun isSystemApp(ctx: Context, pkg: String): Boolean = try {
        ctx.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
    } catch (_: Exception) {
        true
    }

    fun isProtected(ctx: Context, pkg: String): Boolean =
        StopRules.isProtected(pkg, ctx.packageName, isSystemApp(ctx, pkg), imePackage(ctx))

    fun canAutoStop(ctx: Context, pkg: String): Boolean =
        StopRules.canAutoStop(pkg, ctx.packageName, isSystemApp(ctx, pkg), imePackage(ctx))

    fun label(ctx: Context, pkg: String): String = try {
        ctx.packageManager.getApplicationInfo(pkg, 0).loadLabel(ctx.packageManager).toString().ifBlank { pkg }
    } catch (_: Exception) {
        pkg
    }

    /** Public API: tells only whether some player is active (no uids for normal apps). */
    fun anythingPlaying(ctx: Context): Boolean = try {
        (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).activePlaybackConfigurations.isNotEmpty()
    } catch (_: Exception) {
        false
    }

    /** Packages with a player in the "started" state; null when `dumpsys audio` could not be read. */
    suspend fun playingPackagesOrNull(ctx: Context): List<String>? {
        val text = LocalAdb.exec(ctx, "dumpsys audio", 15_000L) ?: return null
        val pm = ctx.packageManager
        val own = Process.myUid()
        val out = LinkedHashSet<String>()
        for (uid in DumpsysAudio.startedUids(text)) {
            if (uid < DumpsysAudio.FIRST_APP_UID || uid == own) continue
            val pkgs = try { pm.getPackagesForUid(uid) } catch (_: Exception) { null } ?: continue
            for (p in pkgs) if (!isProtected(ctx, p)) out.add(p)
        }
        return out.toList()
    }

    suspend fun playingPackages(ctx: Context): List<String> = playingPackagesOrNull(ctx).orEmpty()

    /** Force-stops [pkgs] (protected and malformed names are dropped); returns the packages that were sent. */
    suspend fun forceStop(ctx: Context, pkgs: Collection<String>): List<String> {
        val ok = pkgs.distinct().filter { StopRules.isValidPackage(it) && !isProtected(ctx, it) }
        if (ok.isEmpty()) return emptyList()
        val sent = LocalAdb.shell(ctx, ok.joinToString("; ") { "am force-stop $it" }, 30_000L)
        PerfLog.append(ctx, "STOP force-stop ${ok.joinToString(",")} sent=$sent")
        return if (sent) ok else emptyList()
    }

    /** Every installed non-system app except the protected ones (SmartTube and VLC included). */
    fun stoppableApps(ctx: Context): List<String> = try {
        ctx.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { it.packageName }
            .filter { !isProtected(ctx, it) }
    } catch (_: Exception) {
        emptyList()
    }

    suspend fun stopAll(ctx: Context): List<String> = forceStop(ctx, stoppableApps(ctx))

    suspend fun stopPlaying(ctx: Context): List<String> = forceStop(ctx, playingPackages(ctx))

    /** Long-press Back: the apps playing sound, else the foreground app. Returns the packages stopped. */
    suspend fun stopForLongPress(ctx: Context, foreground: String?): List<String> {
        val playing = playingPackages(ctx)
        if (playing.isNotEmpty()) return forceStop(ctx, playing)
        if (foreground != null) return forceStop(ctx, listOf(foreground))
        return emptyList()
    }
}

/**
 * The 30 s auto-stop: driven by the accessibility window events. A non-protected app that was in front when the
 * user went Home (launcher or screensaver in front) is force-stopped 30 s later when it still plays sound or is a known
 * streaming app. SmartTube is never stopped by it, VLC only when silent; it pauses while a pilot task or an index run is active.
 * Voice: "وقف الإيقاف التلقائي" / "شغل الإيقاف التلقائي".
 */
object AutoStop {
    private const val PREFS = "smart_assist_autostop"
    private const val KEY_ENABLED = "enabled"
    private const val TAG = "SmartAssistAutoStop"

    @Volatile
    var enabled = true
        private set

    private val tracker = AutoStopTracker()
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var appCtx: Context? = null

    fun loadSettings(ctx: Context) {
        appCtx = ctx.applicationContext
        enabled = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    }

    fun setEnabled(ctx: Context, on: Boolean) {
        enabled = on
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) {
            handler.removeCallbacks(check)
            tracker.cancelAll()
        }
    }

    private val check = Runnable { runCheck() }

    /** Called on the main thread for every window-state change of any package. */
    fun onWindow(ctx: Context, pkg: String, className: String?) {
        if (!enabled) return
        if (PilotAccessibilityService.active || PilotAccessibilityService.indexing) {
            // The pilot / indexer open and leave apps on purpose: never close them from under it.
            tracker.cancelAll()
            return
        }
        val now = SystemClock.uptimeMillis()
        if (StopRules.isHomeLike(pkg, className)) {
            tracker.onHome(now)
            reschedule(now)
        } else if (AppStopper.canAutoStop(ctx, pkg)) {
            tracker.onApp(pkg)
        }
    }

    private fun reschedule(now: Long) {
        handler.removeCallbacks(check)
        val next = tracker.nextDueAt() ?: return
        handler.postDelayed(check, (next - now).coerceAtLeast(500L) + 200L)
    }

    private fun runCheck() {
        val ctx = appCtx ?: return
        val now = SystemClock.uptimeMillis()
        if (!enabled) return
        if (PilotAccessibilityService.active || PilotAccessibilityService.indexing) {
            tracker.cancelAll()
            return
        }
        val due = tracker.due(now)
        reschedule(now)
        if (due.isEmpty()) return
        scope.launch {
            try {
                val playing = AppStopper.playingPackagesOrNull(ctx).orEmpty()
                val stop = due.filter { AppStopper.canAutoStop(ctx, it) && StopRules.shouldStopAtDue(it, it in playing) }
                if (stop.isNotEmpty()) {
                    val done = AppStopper.forceStop(ctx, stop)
                    Log.i(TAG, "auto-stopped $done")
                    PerfLog.append(ctx, "AUTOSTOP stopped ${done.joinToString(",")}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "auto-stop failed: ${Redact.text(e.message)}")
            }
        }
    }
}
