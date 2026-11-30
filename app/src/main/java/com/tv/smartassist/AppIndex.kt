package com.tv.smartassist

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One indexed title / channel / match: strings only, so 3,000 of them stay small. */
data class IndexEntry(
    val title: String,
    /** live | match | vod (films and series are not told apart in the apps' lists). */
    val kind: String,
    val pkg: String,
    val section: String = "",
    /** Kick-off text as shown by the app ("2:30 م"), matches only. */
    val time: String = "",
    val live: Boolean = false,
    val finished: Boolean = false,
    val addedMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("t", title)
        put("k", kind)
        put("a", pkg)
        if (section.isNotEmpty()) put("s", section)
        if (time.isNotEmpty()) put("tm", time)
        if (live) put("lv", 1)
        if (finished) put("fn", 1)
        put("ts", addedMs)
    }

    companion object {
        fun fromJson(o: JSONObject) = IndexEntry(
            o.optString("t"), o.optString("k"), o.optString("a"), o.optString("s"), o.optString("tm"),
            o.optInt("lv") == 1, o.optInt("fn") == 1, o.optLong("ts")
        )
    }
}

/** Reads match cards (two teams, a time, a score, a status) out of a flat list of tree entries. */
object MatchCards {
    data class Card(val title: String, val time: String, val live: Boolean, val finished: Boolean, val league: String)

    private val TIME = Regex("""^\s*\d{1,2}\s*:\s*\d{2}\s*([صمAaPp][Mm]?)?\s*$""")
    private val SCORE = Regex("""^\s*(\d{1,2}\s*[-:–]\s*\d{1,2}|\d{1,2})\s*$""")
    private val DASH = Regex("""^\s*[-–—vVsS.]+\s*$""")
    private val FINISHED = Regex("""(?i)انتهت|انتهى|إنتهت|finished|\bft\b|full ?time|ended""")
    private val LIVE = Regex("""(?i)مباشر|\blive\b|جارية|جاري|الآن|الان|\bht\b|الشوط|\d+\s*'""")
    private val UPCOMING = Regex("""(?i)لم تبدأ|لم تبدا|قريبا|قريباً|upcoming|not started|لم تنتهي""")
    private val LEAGUE = Regex("""(?i)كأس|كاس|دوري|league|cup|championship|بطولة|تصفيات|friendl|ودية|qualif|trophy""")

    private fun label(e: PilotTree.Entry) = e.text.ifBlank { e.desc }

    /** Cards = the smallest clickable boxes that hold at least 3 texts; falls back to time-token chunking. */
    fun parse(entries: List<PilotTree.Entry>): List<Card> {
        val texts = entries.filter { label(it).isNotBlank() }
        if (texts.size < 3) return emptyList()
        val containers = entries.filter { c ->
            (c.clickable || c.focusable) && texts.count { t -> t !== c && inside(t, c) } in 3..12
        }
        val innermost = containers.filter { c ->
            containers.none { o -> o !== c && o.width * o.height < c.width * c.height && inside(o, c) }
        }
        val groups: List<List<PilotTree.Entry>> =
            if (innermost.isNotEmpty()) innermost.sortedWith(compareBy({ it.top }, { it.left })).map { c ->
                texts.filter { t -> t !== c && inside(t, c) }.sortedWith(compareBy({ it.top }, { it.left }))
            } else chunkByTime(texts)
        return groups.mapNotNull { fromTexts(it.map { e -> label(e) }) }.distinctBy { it.title }
    }

    private fun inside(t: PilotTree.Entry, c: PilotTree.Entry) =
        t.centerX >= c.left && t.centerX <= c.right && t.centerY >= c.top && t.centerY <= c.bottom

    private fun chunkByTime(texts: List<PilotTree.Entry>): List<List<PilotTree.Entry>> {
        val out = ArrayList<MutableList<PilotTree.Entry>>()
        var cur = ArrayList<PilotTree.Entry>()
        var seenTime = false
        for (t in texts) {
            val l = label(t)
            val trailing = TIME.matches(l) || SCORE.matches(l) || DASH.matches(l) ||
                FINISHED.containsMatchIn(l) || LIVE.containsMatchIn(l) || UPCOMING.containsMatchIn(l)
            if (seenTime && !trailing) {
                out.add(cur)
                cur = ArrayList()
                seenTime = false
            }
            cur.add(t)
            if (TIME.matches(l)) seenTime = true
        }
        if (cur.isNotEmpty()) out.add(cur)
        return out
    }

    /** Builds a card from the card's texts in reading order; null when there are not two team names. */
    /** Play buttons and highlight/goals cards are not team names. */
    private val NOT_TEAM = Regex("""(?i)تشغيل|أهداف|اهداف|ملخص|highlights|goals|replay|🎬|⚽""")

    fun fromTexts(texts: List<String>): Card? {
        var time = ""
        var finished = false
        var liveStatus = false
        var scoreNonZero = false
        val words = ArrayList<String>()
        for (raw in texts) {
            val t = raw.trim()
            when {
                t.isEmpty() || DASH.matches(t) -> {}
                TIME.matches(t) -> if (time.isEmpty()) time = t
                SCORE.matches(t) -> if (t.any { it in '1'..'9' }) scoreNonZero = true
                FINISHED.containsMatchIn(t) -> finished = true
                UPCOMING.containsMatchIn(t) -> {}
                LIVE.containsMatchIn(t) && t.length <= 14 -> liveStatus = true
                NOT_TEAM.containsMatchIn(t) -> {}
                t.any { it.isLetter() } -> words.add(t)
            }
        }
        if (words.size < 2 || (time.isEmpty() && !liveStatus && !finished)) return null
        val leagueIdx = words.indexOfFirst { LEAGUE.containsMatchIn(it) }.takeIf { it >= 0 && words.size >= 3 }
            ?: if (words.size >= 3) 0 else -1
        val rest = words.filterIndexed { i, _ -> i != leagueIdx }
        if (rest.size < 2) return null
        val league = if (leagueIdx >= 0) words[leagueIdx] else ""
        val title = rest[0] + " - " + rest[1]
        val live = liveStatus || (scoreNonZero && !finished)
        return Card(title, time, live && !finished, finished, league)
    }
}

/** Plain titles (channels, films) from a list screen, minus navigation and unsafe labels. */
object TitleCollector {
    private val NAV = Regex(
        """(?i)^(back|search|home|menu|more|all|next|previous|retry|refresh|settings|login|رجوع|بحث|الرئيسية|الرئيسيه|القائمة|المزيد|الكل|""" +
            """التالي|السابق|اعادة المحاولة|إعادة المحاولة|تحديث|قنوات|افلام ومسلسلات|أفلام ومسلسلات|المفضلة|مباريات|اشتراك)$"""
    )
    private val NUMERIC = Regex("""^[\d\s:.,%\-–/+]+$""")

    fun titles(entries: List<PilotTree.Entry>, exclude: Set<String> = emptySet(), minLen: Int = 2, maxLen: Int = 60): List<String> {
        val seen = HashSet<String>()
        val out = ArrayList<String>()
        for (e in entries) {
            if (e.editable) continue
            val t = e.text.trim()
            if (t.length < minLen || t.length > maxLen) continue
            if (NUMERIC.matches(t) || NAV.matches(t) || PilotSafety.isUnsafeLabel(t)) continue
            if (t.none { it.isLetter() }) continue
            val key = TextNorm.normalize(t, expandAliases = false).ifEmpty { t.lowercase() }
            if (key in exclude || !seen.add(key)) continue
            out.add(t)
        }
        return out
    }
}

/** app_index.json: loaded lazily, searched, and dropped again on memory pressure. */
object AppIndex {
    const val FILE = "app_index.json"
    const val MAX_ENTRIES = 3000
    const val MAX_PER_APP = 1100
    /** A match entry older than this is a different day's list. */
    const val MATCH_MAX_AGE_MS = 10L * 60L * 60_000L
    private const val PREFS = "smart_assist_index"
    private const val TAG = "SmartAssistIndex"
    private val lock = Any()

    @Volatile
    private var cache: List<IndexEntry>? = null

    fun trim() {
        cache = null
    }

    fun hasData(ctx: Context): Boolean = File(ctx.filesDir, FILE).let { it.exists() && it.length() > 20 }

    fun parse(json: String): List<IndexEntry> {
        val arr = JSONObject(json).optJSONArray("e") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> IndexEntry.fromJson(o) } }
            .filter { it.title.isNotBlank() && it.pkg.isNotBlank() }
    }

    fun serialize(entries: List<IndexEntry>): String =
        JSONObject().put("v", 1).put("e", JSONArray().also { a -> entries.forEach { a.put(it.toJson()) } }).toString()

    fun load(ctx: Context): List<IndexEntry> {
        cache?.let { return it }
        synchronized(lock) {
            cache?.let { return it }
            val list = try {
                val f = File(ctx.filesDir, FILE)
                if (f.exists()) parse(f.readText()) else emptyList()
            } catch (e: Exception) {
                Log.w(TAG, "index unreadable: ${e.message}")
                emptyList()
            }
            cache = list
            return list
        }
    }

    /** Applies the caps: at most [MAX_PER_APP] per app and [MAX_ENTRIES] in total (oldest dropped first). */
    fun capped(entries: List<IndexEntry>): List<IndexEntry> {
        val perApp = entries.groupBy { it.pkg }.values.flatMap { g -> g.sortedByDescending { it.addedMs }.take(MAX_PER_APP) }
        return if (perApp.size <= MAX_ENTRIES) perApp else perApp.sortedByDescending { it.addedMs }.take(MAX_ENTRIES)
    }

    /** Replaces the entries of [pkg] (only of [kinds] when given) with [fresh]. */
    fun replace(ctx: Context, pkg: String, kinds: Set<String>?, fresh: List<IndexEntry>): Int {
        synchronized(lock) {
            val keep = load(ctx).filter { !(it.pkg == pkg && (kinds == null || it.kind in kinds)) }
            val merged = capped(keep + fresh)
            try {
                File(ctx.filesDir, FILE).writeText(serialize(merged))
            } catch (e: Exception) {
                Log.w(TAG, "index not saved: ${e.message}")
            }
            cache = merged
            return merged.count { it.pkg == pkg }
        }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun lastFullMs(ctx: Context) = prefs(ctx).getLong("last_full", 0L)
    fun lastMatchMs(ctx: Context) = prefs(ctx).getLong("last_match", 0L)
    fun markFull(ctx: Context, now: Long) = prefs(ctx).edit().putLong("last_full", now).putLong("last_match", now).apply()
    fun markMatches(ctx: Context, now: Long) = prefs(ctx).edit().putLong("last_match", now).apply()

    /** Index kinds searched for a request kind (movie / series both live in the "vod" lists). */
    fun kindsFor(requestKind: String): Set<String> = when (requestKind) {
        "live" -> setOf("live")
        "match" -> setOf("match")
        else -> setOf("vod")
    }

    data class Hit(val entry: IndexEntry, val score: Double)

    /** Best entry per app for [query]; finished and stale matches are skipped. Pure (the clock is a parameter). */
    fun search(entries: List<IndexEntry>, requestKind: String, query: String, now: Long, minScore: Double = 3.5): List<Hit> {
        if (query.isBlank()) return emptyList()
        val kinds = kindsFor(requestKind)
        val q = TextNorm.prepare(query)
        if (q.norm.isEmpty()) return emptyList()
        val best = HashMap<String, Hit>()
        for (e in entries) {
            if (e.kind !in kinds) continue
            if (e.kind == "match" && (e.finished || now - e.addedMs > MATCH_MAX_AGE_MS)) continue
            val s = TextNorm.scorePrepared(q, TextNorm.prepare(e.title, stripCandidateYear = true))
            if (s < minScore) continue
            val cur = best[e.pkg]
            if (cur == null || s + (if (e.live) 1.0 else 0.0) > cur.score + (if (cur.entry.live) 1.0 else 0.0)) best[e.pkg] = Hit(e, s)
        }
        return best.values.sortedByDescending { it.score }
    }

    fun search(ctx: Context, requestKind: String, query: String, now: Long = System.currentTimeMillis()): List<Hit> =
        if (!hasData(ctx)) emptyList() else search(load(ctx), requestKind, query, now)

    /** Matches stored for [pkg] that are neither finished nor stale, live ones first. */
    fun matchesOf(ctx: Context, pkg: String, now: Long = System.currentTimeMillis()): List<IndexEntry> =
        load(ctx).filter { it.pkg == pkg && it.kind == "match" && !it.finished && now - it.addedMs <= MATCH_MAX_AGE_MS }
            .sortedByDescending { it.live }
}
