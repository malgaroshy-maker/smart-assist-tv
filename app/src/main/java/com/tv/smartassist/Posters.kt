package com.tv.smartassist

/** Compact storage of poster URLs (thousands of strings stay resident on a 2 GB TV). */
object Posters {
    private val prefixes = listOf(
        "https://image.tmdb.org/t/p/" to "\u0001",
        "http://image.tmdb.org/t/p/" to "\u0002",
        "https://" to "\u0003",
        "http://" to "\u0004"
    )

    fun pack(raw: String?): String {
        val u = raw?.trim().orEmpty()
        if (u.isEmpty() || u == "null" || !u.startsWith("http")) return ""
        for ((p, code) in prefixes) if (u.startsWith(p)) return code + u.substring(p.length)
        return u
    }

    fun unpack(packed: String): String {
        if (packed.isEmpty()) return ""
        for ((p, code) in prefixes) if (packed.startsWith(code)) return p + packed.substring(code.length)
        return packed
    }
}
