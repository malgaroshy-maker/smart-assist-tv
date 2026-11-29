package com.tv.smartassist

/**
 * Removes IPTV credentials from anything that may reach logcat / the perf log.
 * Xtream URLs carry them as path segments (/live/USER/PASS/ID.ts) or query values (username=..&password=..).
 */
object Redact {
    private val streamPath = Regex("(/(?:live|movie|series|timeshift|vod)/)[^/\\s?\"']+/[^/\\s?\"']+/")
    private val queryValue = Regex("(?i)((?:username|password|user|pass|api_key|key)=)[^&\\s\"']+")

    fun url(raw: String?): String {
        if (raw.isNullOrEmpty()) return raw.orEmpty()
        return raw
            .replace(streamPath) { it.groupValues[1] + "***/***/" }
            .replace(queryValue) { it.groupValues[1] + "***" }
    }

    /** Alias for free text such as exception messages (OkHttp includes the URL). */
    fun text(raw: String?): String = url(raw)
}
