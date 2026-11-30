package com.tv.smartassist

import java.util.Locale

/** Pure player rules (no Android types) so they can be unit tested. */
object SeekLogic {
    const val BASE_STEP_MS = 10_000L

    /** Seek step for a key held [holdMs]: 10 s, then 30 s after ~1 s, 60 s after ~2 s, 5 min after ~4 s. */
    fun stepMs(holdMs: Long): Long = when {
        holdMs >= 4_000L -> 300_000L
        holdMs >= 2_000L -> 60_000L
        holdMs >= 1_000L -> 30_000L
        else -> BASE_STEP_MS
    }

    /** One accelerated step from [targetMs] in [direction] (-1 / +1), clamped to the media. */
    fun move(targetMs: Long, direction: Int, holdMs: Long, durationMs: Long): Long {
        val dir = if (direction < 0) -1 else 1
        val t = targetMs + dir * stepMs(holdMs)
        val max = if (durationMs > 0L) (durationMs - 1_000L).coerceAtLeast(0L) else Long.MAX_VALUE
        return t.coerceIn(0L, max)
    }

    /** Held keys repeat every ~30-100 ms; only step every [minGapMs]. The first press always steps. */
    fun shouldStep(repeatCount: Int, nowMs: Long, lastStepMs: Long, minGapMs: Long = 350L): Boolean =
        repeatCount == 0 || nowMs - lastStepMs >= minGapMs

    /** Number key 1..9 -> 10..90 % of the duration, 0 -> start. */
    fun percentTarget(digit: Int, durationMs: Long): Long {
        if (digit <= 0 || durationMs <= 0L) return 0L
        return (durationMs * digit.coerceAtMost(9) / 10L).coerceAtMost((durationMs - 1_000L).coerceAtLeast(0L))
    }

    fun formatTime(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    /** "+0:30" / "-1:00" */
    fun deltaLabel(deltaMs: Long): String {
        val sign = if (deltaMs < 0) "-" else "+"
        val a = kotlin.math.abs(deltaMs) / 1000L
        return sign + String.format(Locale.US, "%d:%02d", a / 60L, a % 60L)
    }
}

/** Entry buffer for number-key channel zapping: "1","2" within 1.5 s -> channel 12; "0","0" -> last channel. */
class DigitBuffer(private val timeoutMs: Long = 1_500L, private val maxDigits: Int = 3) {
    sealed class Event {
        data class Pending(val text: String) : Event()
        data class Commit(val number: Int) : Event()
        object LastChannel : Event()
    }

    private val sb = StringBuilder()
    private var lastAt = 0L

    val text: String get() = sb.toString()

    fun push(digit: Int, nowMs: Long): Event {
        if (sb.isNotEmpty() && nowMs - lastAt > timeoutMs) sb.setLength(0)
        sb.append(digit.coerceIn(0, 9))
        lastAt = nowMs
        val t = sb.toString()
        if (t == "00") {
            sb.setLength(0)
            return Event.LastChannel
        }
        if (t.length >= maxDigits) {
            sb.setLength(0)
            return Event.Commit(t.toInt())
        }
        return Event.Pending(t)
    }

    /** Called when the entry timeout fires; a lone 0 is ignored. */
    fun flush(): Event? {
        if (sb.isEmpty()) return null
        val n = sb.toString().toInt()
        sb.setLength(0)
        return if (n == 0) null else Event.Commit(n)
    }

    fun clear() = sb.setLength(0)
}

/** Auto-next-episode and skip-intro timing. */
object AutoNextLogic {
    const val WINDOW_MS = 30_000L
    const val COUNTDOWN_S = 10
    const val INTRO_START_MS = 5_000L
    const val INTRO_END_MS = 90_000L
    const val INTRO_SKIP_MS = 85_000L

    /** Inside the last 30 s of an episode (duration - position < 30 s). */
    fun inWindow(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 2 * WINDOW_MS && durationMs - positionMs in 0L until WINDOW_MS

    fun skipIntroVisible(positionMs: Long, used: Boolean): Boolean =
        !used && positionMs in INTRO_START_MS..INTRO_END_MS
}

/** Audio / subtitle language helpers. */
object LangCode {
    fun norm(code: String?): String {
        val c = code?.trim()?.lowercase(Locale.US).orEmpty().replace('_', '-')
        if (c.isEmpty() || c == "und" || c == "mis" || c == "zxx") return ""
        return when {
            c.startsWith("ara") || c == "ar" || c.startsWith("ar-") -> "ar"
            c.startsWith("eng") || c == "en" || c.startsWith("en-") -> "en"
            c.startsWith("fre") || c.startsWith("fra") || c == "fr" || c.startsWith("fr-") -> "fr"
            c.startsWith("tur") -> "tr"
            c.startsWith("spa") -> "es"
            else -> c.take(2)
        }
    }

    fun matches(trackLang: String?, wanted: String): Boolean {
        val w = norm(wanted)
        return w.isNotEmpty() && norm(trackLang) == w
    }

    /** Words the LLM / user may give -> 2-letter code or "off". */
    fun fromSpoken(raw: String): String {
        val r = raw.trim().lowercase(Locale.US)
        return when (r) {
            "off", "none", "no", "disable", "disabled", "false" -> "off"
            "arabic", "ara" -> "ar"
            "english", "eng" -> "en"
            "french", "fre", "fra" -> "fr"
            else -> norm(r).ifEmpty { r }
        }
    }
}
