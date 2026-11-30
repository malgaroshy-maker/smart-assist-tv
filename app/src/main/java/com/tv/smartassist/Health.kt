package com.tv.smartassist

import java.util.concurrent.ConcurrentHashMap

/**
 * Health memory for the third-party apps. A stuck spinner or an error text marks an app down for 30 minutes;
 * a black video screen for 20 s marks the channel down. Kept in memory only (it is a short-lived hint);
 * every method takes the clock so the timers are unit tested.
 */
object Health {
    const val APP_DOWN_MS = 30L * 60_000L
    const val CHANNEL_DOWN_MS = 30L * 60_000L
    const val SPINNER_MS = 20_000L
    const val BLACK_MS = 20_000L

    private val appDownUntil = ConcurrentHashMap<String, Long>()
    private val channelDownUntil = ConcurrentHashMap<String, Long>()

    fun markAppDown(pkg: String, now: Long = System.currentTimeMillis()) {
        appDownUntil[pkg] = now + APP_DOWN_MS
    }

    fun isAppDown(pkg: String, now: Long = System.currentTimeMillis()): Boolean {
        val until = appDownUntil[pkg] ?: return false
        if (now >= until) {
            appDownUntil.remove(pkg)
            return false
        }
        return true
    }

    fun minutesLeft(pkg: String, now: Long = System.currentTimeMillis()): Int {
        val until = appDownUntil[pkg] ?: return 0
        return if (now >= until) 0 else ((until - now + 59_999L) / 60_000L).toInt()
    }

    private fun chKey(pkg: String, title: String) = pkg + "|" + TextNorm.normalize(title, expandAliases = false)

    fun markChannelDown(pkg: String, title: String, now: Long = System.currentTimeMillis()) {
        channelDownUntil[chKey(pkg, title)] = now + CHANNEL_DOWN_MS
    }

    fun isChannelDown(pkg: String, title: String, now: Long = System.currentTimeMillis()): Boolean {
        val k = chKey(pkg, title)
        val until = channelDownUntil[k] ?: return false
        if (now >= until) {
            channelDownUntil.remove(k)
            return false
        }
        return true
    }

    fun clear() {
        appDownUntil.clear()
        channelDownUntil.clear()
    }

    /** Trips once the "bad" condition has held continuously for [limitMs]. */
    class StuckWatch(private val limitMs: Long) {
        private var since = -1L

        fun observe(bad: Boolean, now: Long): Boolean {
            if (!bad) {
                since = -1L
                return false
            }
            if (since < 0) since = now
            return now - since >= limitMs
        }

        fun reset() {
            since = -1L
        }
    }

    fun spinnerWatch() = StuckWatch(SPINNER_MS)
    fun blackScreenWatch() = StuckWatch(BLACK_MS)

    private val ERROR_TEXT = Regex(
        """(?i)^(error|errors|failed|network error|no internet|try again|retry|something went wrong|""" +
            """خطأ|حدث خطأ|فشل|فشل التحميل|حاول مرة أخرى|حاول مجددا|حاول مجدداً|لا يوجد اتصال|لا يوجد انترنت|خطأ في الاتصال)[\s.!]*$"""
    )

    /** Only meaningful on a small screen: a big list may legitimately contain a title called "Error". */
    fun looksLikeError(labels: List<String>): Boolean =
        labels.size <= 14 && labels.any { ERROR_TEXT.containsMatchIn(it.trim()) }

    /** "Spinner only": a progress bar and almost nothing else on screen (back button, search icon, a field...). */
    fun isSpinnerOnly(progress: Boolean, entryCount: Int): Boolean = progress && entryCount <= 10
}

/**
 * Oscar's companion TDM is a download manager. Its download / install screens are unsafe (go back, report) and
 * never count as playback; only a player screen counts as success.
 */
object TdmGuard {
    enum class Screen { DOWNLOAD, PLAYER, UNKNOWN }

    private val DOWNLOAD_TEXT = Regex(
        """(?i)download|downloading|downloads|install|installing|progress|apk|%|تحميل|تنزيل|تثبيت|جاري التحميل|\d+(\.\d+)?\s?(mb|kb|gb|ميجا|م\.ب)"""
    )
    private val PLAYER_HINT = Regex("""(?i)exo_|player|play|pause|seek|subtitle|تشغيل|ايقاف|إيقاف|ترجمة|متابعة""")

    fun classify(labels: List<String>, viewIds: List<String> = emptyList(), nodeCount: Int = labels.size): Screen {
        if (labels.any { DOWNLOAD_TEXT.containsMatchIn(it) }) return Screen.DOWNLOAD
        if (nodeCount <= 3) return Screen.PLAYER
        if (viewIds.any { PLAYER_HINT.containsMatchIn(it) } || labels.any { PLAYER_HINT.containsMatchIn(it) }) return Screen.PLAYER
        return Screen.UNKNOWN
    }

    fun classify(entries: List<PilotTree.Entry>): Screen =
        classify(entries.flatMap { listOf(it.text, it.desc) }.filter { it.isNotBlank() }, entries.map { it.viewId }, entries.size)

    /** True when [fgPkg] is a player that proves playback; TDM counts only on a [Screen.PLAYER] screen. */
    fun handoffCounts(fgPkg: String?, entries: List<PilotTree.Entry>): Boolean {
        if (fgPkg == null || fgPkg !in PilotSafety.PLAYER_HANDOFF) return false
        if (fgPkg != PilotSafety.TDM) return true
        return classify(entries) == Screen.PLAYER
    }
}
