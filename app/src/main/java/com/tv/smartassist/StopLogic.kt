package com.tv.smartassist

/**
 * Pure (Android-free) logic of "close apps fully": the dumpsys-audio parser, the protected / exempt package
 * rules, the long-press timing of the Back key and the 30 s auto-stop timer. Unit tested.
 */

/** Parser of `dumpsys audio`: the AudioPlaybackConfiguration lines name the uid of every player and its state. */
object DumpsysAudio {
    data class Player(val uid: Int, val pid: Int, val state: String) {
        val started: Boolean get() = state.equals("started", ignoreCase = true)
    }

    private val PLAYER = Regex("""u/pid:(\d+)/(\d+)\s+state:(\w+)""")

    fun parse(text: String): List<Player> =
        text.lineSequence().mapNotNull { line ->
            PLAYER.find(line)?.let { m ->
                val uid = m.groupValues[1].toIntOrNull() ?: return@let null
                Player(uid, m.groupValues[2].toIntOrNull() ?: 0, m.groupValues[3])
            }
        }.toList()

    /** Distinct uids that have at least one player in the "started" state (paused / stopped / idle ones are ignored). */
    fun startedUids(text: String): List<Int> = parse(text).filter { it.started }.map { it.uid }.distinct()

    /** Android's first app uid; lower uids are the system (audioserver, system_server...). */
    const val FIRST_APP_UID = 10000
}

/** Which packages may be force-stopped, and which are left alone by the automatic stop. */
object StopRules {
    const val KEYMAPPER = "io.github.sds100.keymapper"
    const val MATVT = "net.mbc.shahidTV"
    const val LAUNCHER = "com.spocky.projengmenu"
    const val SMARTTUBE = "org.smarttube.stable"
    const val VLC = "org.videolan.vlc"
    const val SCREENSAVER = "com.google.android.backdrop"

    /** Never stopped by anything (the IME, FLAG_SYSTEM and Google packages are added by [isProtected]). */
    val ALWAYS_PROTECTED = setOf(KEYMAPPER, MATVT, LAUNCHER)

    /** Never stopped by the automatic timer (the voice "stop everything" still closes them). */
    val AUTO_EXEMPT = setOf(SMARTTUBE)

    /** Stopped by the timer only when they are NOT playing (VLC holds video memory, but may play music in the background). */
    val STOP_WHEN_IDLE = setOf(VLC)

    /** Apps that keep streaming after Home: stopped by the timer even when no sound is detected. */
    val KNOWN_STREAMING = setOf(
        PilotSafety.AYA, PilotSafety.DRAMA, PilotSafety.OSCAR, PilotSafety.TDM,
        "com.ytv.pronew", "com.wiz.videoplayer", "com.nst.iptvsmarterstvbox",
        "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro", "com.brouken.player"
    )

    private val PKG_NAME = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+$""")

    /** Only well-formed package names ever reach a shell command. */
    fun isValidPackage(pkg: String): Boolean = PKG_NAME.matches(pkg)

    fun isGoogleOrAndroid(pkg: String): Boolean =
        pkg == "android" || pkg.startsWith("com.google.") || pkg.startsWith("com.android.") || pkg.startsWith("android.")

    /** Protected: Key Mapper, the MATVT pointer, the launcher, Smart Assist itself, system / Google packages, the IME. */
    fun isProtected(pkg: String, ownPackage: String, isSystemApp: Boolean, imePackage: String?): Boolean =
        pkg == ownPackage || pkg in ALWAYS_PROTECTED || isSystemApp || isGoogleOrAndroid(pkg) ||
            (imePackage != null && pkg == imePackage)

    /** The 30 s timer may only close unprotected apps that are not exempt (SmartTube, VLC). */
    fun canAutoStop(pkg: String, ownPackage: String, isSystemApp: Boolean, imePackage: String?): Boolean =
        !isProtected(pkg, ownPackage, isSystemApp, imePackage) && pkg !in AUTO_EXEMPT

    /** When the timer fires: stop when sound still plays or the app is a known streaming app; idle-only apps when silent. */
    fun shouldStopAtDue(pkg: String, playingSound: Boolean): Boolean =
        if (pkg in STOP_WHEN_IDLE) !playingSound else playingSound || pkg in KNOWN_STREAMING

    /** True for the launcher or a screensaver / daydream window (the screen the user went "Home" to). */
    fun isHomeLike(pkg: String?, className: String?): Boolean =
        pkg == LAUNCHER || pkg == SCREENSAVER || (className?.contains("DreamActivity") == true)
}

/**
 * Long press on Back: fires once per press, at >= [thresholdMs] of holding, or when a (synthetic) long-press repeat
 * arrives at once (`adb shell input keyevent --longpress KEYCODE_BACK` sends DOWN + DOWN(repeat 1, FLAG_LONG_PRESS)).
 * Times are the key event's own uptime values. Never decides about consuming the key: the service returns false.
 */
class LongPressTracker(private val thresholdMs: Long = THRESHOLD_MS) {
    private var downAt = -1L
    private var fired = false

    /** Feed every ACTION_DOWN. Returns true exactly once per press, when the long press is recognised. */
    fun onDown(downTimeMs: Long, eventTimeMs: Long, repeatCount: Int, longPressFlag: Boolean): Boolean {
        if (repeatCount == 0 || downAt < 0L || downTimeMs != downAt) {
            downAt = downTimeMs
            fired = false
        }
        if (fired) return false
        val held = eventTimeMs - downAt
        if (shouldFire(held, repeatCount, longPressFlag)) {
            fired = true
            return true
        }
        return false
    }

    /** Timer path (a held key that sends no repeats): true once when [nowMs] is past the threshold. */
    fun onTimer(nowMs: Long): Boolean {
        if (downAt < 0L || fired) return false
        if (nowMs - downAt >= thresholdMs) {
            fired = true
            return true
        }
        return false
    }

    fun onUp() {
        downAt = -1L
        fired = false
    }

    val isDown: Boolean get() = downAt >= 0L

    companion object {
        const val THRESHOLD_MS = 800L

        /** A real hold counts from [THRESHOLD_MS]; an instant flagged repeat (injected long press) counts at once. */
        fun shouldFire(heldMs: Long, repeatCount: Int, longPressFlag: Boolean, thresholdMs: Long = THRESHOLD_MS): Boolean =
            heldMs >= thresholdMs || (longPressFlag && repeatCount >= 1 && heldMs <= 50L)
    }
}

/**
 * The auto-stop timer: every non-protected app seen in front since the last "Home" becomes pending 30 s after
 * the launcher / a screensaver comes to the front; coming back to the app cancels it. [due] hands out (and forgets)
 * the packages whose time is up; the caller then checks sound / the streaming list and force-stops.
 */
class AutoStopTracker(private val delayMs: Long = DELAY_MS) {
    private val seen = LinkedHashSet<String>()
    private val pending = LinkedHashMap<String, Long>()

    /** An eligible app is in front. */
    fun onApp(pkg: String) {
        seen.add(pkg)
        pending.remove(pkg)
    }

    /** The launcher or a screensaver came to the front at [now]. */
    fun onHome(now: Long) {
        for (p in seen) if (p !in pending) pending[p] = now + delayMs
        seen.clear()
    }

    /** Packages whose 30 s are over at [now]; they are removed from the pending list. */
    fun due(now: Long): List<String> {
        val out = pending.filterValues { it <= now }.keys.toList()
        out.forEach { pending.remove(it) }
        return out
    }

    fun nextDueAt(): Long? = pending.values.minOrNull()

    fun pendingPackages(): Set<String> = pending.keys.toSet()

    fun cancelAll() {
        seen.clear()
        pending.clear()
    }

    companion object {
        const val DELAY_MS = 30_000L
    }
}
