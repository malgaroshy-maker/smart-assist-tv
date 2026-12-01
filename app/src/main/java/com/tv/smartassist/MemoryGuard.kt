package com.tv.smartassist

import android.content.Context
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure logic of [MemoryGuard]: counts the graphics-allocator failures in a `logcat -v epoch` dump and decides when
 * to act. On this TV the graphics pool (ION/CMA) runs out when several video apps stay in the background; gralloc
 * then retries forever, the screen freezes and the allocator eats a CPU core. Unit tested.
 */
object MemoryGuardLogic {
    const val THRESHOLD = 20
    const val COOLDOWN_MS = 10L * 60_000L

    private val LINE = Regex("""^\s*(\d+)\.\d+\s.*ion_alloc failed""")

    /** Failures logged after [sinceEpochSec] (lines are `<epoch>.<ms> pid tid E gralloc4: ...`). */
    fun countFailures(logcat: String, sinceEpochSec: Long): Int =
        logcat.lineSequence().count { line ->
            val m = LINE.find(line) ?: return@count false
            (m.groupValues[1].toLongOrNull() ?: 0L) > sinceEpochSec
        }

    fun shouldAct(failures: Int, lastActMs: Long, nowMs: Long): Boolean =
        failures >= THRESHOLD && (lastActMs <= 0L || nowMs - lastActMs >= COOLDOWN_MS)
}

/**
 * Every 3 minutes while the screen is on, reads the gralloc errors through the TV's own adb. When the graphics pool
 * is exhausted it force-stops every stoppable background app (not the one in front, not one playing sound), and
 * restarts the launcher when the launcher is the app in front.
 */
object MemoryGuard {
    private const val TAG = "SmartAssistMemGuard"
    private const val PERIOD_MS = 3L * 60_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var started = false
    private var lastCheckSec = System.currentTimeMillis() / 1000L
    private var lastActMs = 0L

    fun start(ctx: Context) {
        if (started) return
        started = true
        val app = ctx.applicationContext
        scope.launch {
            delay(PERIOD_MS)
            while (true) {
                try {
                    check(app)
                } catch (e: Exception) {
                    Log.w(TAG, "check failed: ${e.message}")
                }
                delay(PERIOD_MS)
            }
        }
    }

    private suspend fun check(ctx: Context) {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val since = lastCheckSec
        lastCheckSec = System.currentTimeMillis() / 1000L
        if (!pm.isInteractive) return
        val text = LocalAdb.exec(ctx, "logcat -d -b main -v epoch -s gralloc4:E", 15_000L, 400_000) ?: return
        val failures = MemoryGuardLogic.countFailures(text, since)
        val now = System.currentTimeMillis()
        if (!MemoryGuardLogic.shouldAct(failures, lastActMs, now)) return
        lastActMs = now
        val front = PilotAccessibilityService.instance?.foregroundPackage()
        val playing = AppStopper.playingPackages(ctx).toSet()
        val stop = AppStopper.stoppableApps(ctx).filter { it != front && it !in playing }
        val done = AppStopper.forceStop(ctx, stop)
        // With a photo wallpaper the launcher itself can get stuck retrying its buffers (seen after leaving its
        // settings); a restart clears it at once. Only when the launcher is in front, so nothing the user watches stops.
        val relaunch = front == StopRules.LAUNCHER
        if (relaunch) LocalAdb.shell(ctx, "am force-stop ${StopRules.LAUNCHER}; input keyevent KEYCODE_HOME", 15_000L)
        PerfLog.append(ctx, "MEMGUARD gralloc failures=$failures -> stopped ${done.joinToString(",")} launcherRestart=$relaunch")
        Log.i(TAG, "graphics pool exhausted ($failures failures); stopped $done, launcher restart=$relaunch")
    }
}
