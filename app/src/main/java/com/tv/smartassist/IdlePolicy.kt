package com.tv.smartassist

/**
 * When may the background indexer run? Only when the TV is idle: the screen is off, or the launcher has been
 * in front for 10+ minutes, or it is the night window (02:00-06:00) and the launcher has been in front for 2+
 * minutes (so a late-night movie is never interrupted). Pure functions; [IdleProbe] feeds them on the device.
 */
object IdlePolicy {
    const val LAUNCHER_IDLE_MS = 10L * 60_000L
    const val NIGHT_LAUNCHER_IDLE_MS = 2L * 60_000L
    const val NIGHT_START_HOUR = 2
    const val NIGHT_END_HOUR = 6
    const val FULL_REFRESH_MS = 12L * 60L * 60_000L
    const val MATCH_REFRESH_MS = 2L * 60L * 60_000L

    data class Inputs(
        val screenOn: Boolean,
        /** Local hour 0-23. */
        val hour: Int,
        /** Uptime/epoch ms when the launcher came to the front, 0 when it is not in front. */
        val launcherSinceMs: Long,
        val nowMs: Long
    )

    fun inNightWindow(hour: Int) = hour in NIGHT_START_HOUR until NIGHT_END_HOUR

    fun isIdle(i: Inputs): Boolean {
        if (!i.screenOn) return true
        if (i.launcherSinceMs <= 0L) return false
        val front = i.nowMs - i.launcherSinceMs
        val need = if (inNightWindow(i.hour)) NIGHT_LAUNCHER_IDLE_MS else LAUNCHER_IDLE_MS
        return front >= need
    }

    fun fullDue(lastFullMs: Long, now: Long) = lastFullMs <= 0L || now - lastFullMs >= FULL_REFRESH_MS
    fun matchesDue(lastMatchMs: Long, now: Long) = lastMatchMs <= 0L || now - lastMatchMs >= MATCH_REFRESH_MS

    enum class Job { NONE, FULL, MATCHES }

    /** What to run on an alarm tick. A full run also refreshes the match lists. */
    fun nextJob(lastFullMs: Long, lastMatchMs: Long, now: Long): Job = when {
        fullDue(lastFullMs, now) -> Job.FULL
        matchesDue(lastMatchMs, now) -> Job.MATCHES
        else -> Job.NONE
    }
}
