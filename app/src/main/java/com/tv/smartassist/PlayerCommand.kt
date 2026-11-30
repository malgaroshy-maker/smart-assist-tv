package com.tv.smartassist

import java.util.Locale

/** Commands the voice assistant can send to the built-in player (`player_control` param). */
sealed class PlayerCommand {
    object Pause : PlayerCommand()
    object Play : PlayerCommand()
    data class SeekRelative(val seconds: Int) : PlayerCommand()
    data class SeekTo(val ms: Long) : PlayerCommand()
    object NextEpisode : PlayerCommand()
    object PrevEpisode : PlayerCommand()
    data class Subtitles(val lang: String) : PlayerCommand() // 2-letter code or "off"
    data class Audio(val lang: String) : PlayerCommand()
    data class Speed(val rate: Float) : PlayerCommand()

    companion object {
        /**
         * Parses: pause, play, seek:+30, seek:-30, seekto:20m, next_episode, prev_episode,
         * subtitles:ar|en|off, audio:ar|en, speed:1.25. Returns null when it does not make sense.
         */
        fun parse(param: String): PlayerCommand? {
            val p = param.trim().lowercase(Locale.US)
            if (p.isEmpty()) return null
            val name = p.substringBefore(':').trim()
            val arg = if (p.contains(':')) p.substringAfter(':').trim() else ""
            return when (name) {
                "pause" -> Pause
                "play", "resume" -> Play
                "next_episode", "next", "nextep" -> NextEpisode
                "prev_episode", "previous_episode", "prev", "previous", "prevep" -> PrevEpisode
                "seek" -> parseRelative(arg)?.let { SeekRelative(it) }
                "seekto", "seek_to", "goto" -> parseAbsolute(arg)?.let { SeekTo(it) }
                "subtitles", "subtitle", "subs", "sub" -> if (arg.isEmpty()) null else Subtitles(LangCode.fromSpoken(arg))
                "audio" -> {
                    val l = LangCode.fromSpoken(arg)
                    if (arg.isEmpty() || l == "off") null else Audio(l)
                }
                "speed" -> arg.removeSuffix("x").toFloatOrNull()?.takeIf { it in 0.25f..3.0f }?.let { Speed(it) }
                else -> null
            }
        }

        /** "+30", "-30", "30" (seconds), "+1m", "-2m", "90s". */
        private fun parseRelative(arg: String): Int? {
            if (arg.isEmpty()) return null
            val neg = arg.startsWith("-")
            val body = arg.trimStart('+', '-').trim()
            val secs = parseDurationSeconds(body, plainIsMinutes = false) ?: return null
            return if (neg) -secs else secs
        }

        /** "20m" (minutes), "20" (minutes), "1h20m", "90s", "12:30" (mm:ss), "1:02:03". */
        private fun parseAbsolute(arg: String): Long? {
            if (arg.isEmpty()) return null
            val secs = parseDurationSeconds(arg.trimStart('+'), plainIsMinutes = true) ?: return null
            return secs * 1000L
        }

        private val hmsRegex = Regex("""^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?$""")

        fun parseDurationSeconds(s: String, plainIsMinutes: Boolean): Int? {
            if (s.isEmpty()) return null
            if (s.contains(':')) {
                val parts = s.split(':').map { it.toIntOrNull() ?: return null }
                return when (parts.size) {
                    2 -> parts[0] * 60 + parts[1]
                    3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                    else -> null
                }
            }
            s.toIntOrNull()?.let { return if (plainIsMinutes) it * 60 else it }
            val m = hmsRegex.matchEntire(s) ?: return null
            if (m.groupValues[1].isEmpty() && m.groupValues[2].isEmpty() && m.groupValues[3].isEmpty()) return null
            val h = m.groupValues[1].toIntOrNull() ?: 0
            val mi = m.groupValues[2].toIntOrNull() ?: 0
            val se = m.groupValues[3].toIntOrNull() ?: 0
            return h * 3600 + mi * 60 + se
        }
    }
}
