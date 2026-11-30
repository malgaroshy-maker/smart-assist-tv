package com.tv.smartassist

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Past results and league standings from ESPN's public JSON (no key).
 * The parsing functions are pure (string in, data out) so they are unit tested with sample JSON.
 */
object ResultsClient {

    data class MatchResult(
        val dateMs: Long,
        val home: String,
        val away: String,
        val homeScore: Int,
        val awayScore: Int,
        val competition: String,
        /** "W", "D", "L" from the asked team's point of view, "" when unknown. */
        val outcome: String
    ) {
        fun scoreLine(): String = "$home $homeScore-$awayScore $away"
    }

    data class StandingRow(
        val rank: Int,
        val team: String,
        val played: Int,
        val won: Int,
        val drawn: Int,
        val lost: Int,
        val goalDiff: Int,
        val points: Int
    )

    data class Standings(val name: String, val rows: List<StandingRow>)

    private const val TAG = "SmartAssistResults"

    /** ESPN timestamps: 2026-11-22T20:00Z (UTC). */
    fun parseEspnDate(s: String): Long? {
        for (fmt in listOf("yyyy-MM-dd'T'HH:mm'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
            try {
                val f = java.text.SimpleDateFormat(fmt, java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                return f.parse(s)?.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    // ---- league names -> ESPN slug ----

    private val LEAGUES: List<Pair<String, List<String>>> = listOf(
        "esp.1" to listOf("la liga", "laliga", "spanish", "spain", "الاسباني", "الليغا", "الاسبانيه", "اسبانيا"),
        "eng.1" to listOf("premier league", "english", "england", "epl", "الانجليزي", "البريميرليغ", "بريميرليج", "انجلترا"),
        "ita.1" to listOf("serie a", "italian", "italy", "الايطالي", "ايطاليا", "الكالتشيو"),
        "ger.1" to listOf("bundesliga", "german", "germany", "الالماني", "المانيا", "البوندسليغا"),
        "fra.1" to listOf("ligue 1", "ligue1", "french", "france", "الفرنسي", "فرنسا"),
        "uefa.champions" to listOf("champions", "ucl", "ابطال اوروبا", "دوري الابطال"),
        "uefa.europa" to listOf("europa", "الدوري الاوروبي"),
        "ksa.1" to listOf("saudi", "roshn", "السعودي", "السعوديه"),
        "ned.1" to listOf("eredivisie", "dutch", "الهولندي"),
        "por.1" to listOf("primeira", "portuguese", "portugal", "البرتغالي"),
        "tur.1" to listOf("super lig", "turkish", "turkey", "التركي"),
        "usa.1" to listOf("mls", "major league soccer", "الامريكي")
    )

    private val slugRegex = Regex("""^[a-z]{2,8}\.[a-z0-9]{1,10}$""")

    private fun fold(s: String): String =
        s.lowercase().replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ة', 'ه').replace('ى', 'ي').trim()

    /** "La Liga" -> esp.1, "esp.1" -> esp.1, "الدوري الإنجليزي" -> eng.1; null when unknown. */
    fun leagueSlug(query: String): String? {
        val q = fold(query)
        if (q.isEmpty()) return null
        if (slugRegex.matches(q)) return q
        for ((slug, words) in LEAGUES) {
            if (words.any { q.contains(fold(it)) }) return slug
        }
        return null
    }

    // ---- parsing ----

    private fun scoreOf(c: JSONObject): Int? {
        val s = c.opt("score") ?: return null
        return when (s) {
            is JSONObject -> s.optString("displayValue").toIntOrNull()
                ?: s.optDouble("value", Double.NaN).takeIf { !it.isNaN() }?.toInt()
            is Number -> s.toInt()
            is String -> s.toIntOrNull()
            else -> null
        }
    }

    /**
     * Team schedule JSON (without fixture=true) -> finished matches, newest first.
     * Scores are in events[].competitions[0].competitors[].score.
     */
    fun parseResults(json: String, teamId: String, teamName: String, nowMs: Long, max: Int = 5): List<MatchResult> {
        val root = try { JSONObject(json) } catch (_: Exception) { return emptyList() }
        val events = root.optJSONArray("events") ?: return emptyList()
        val out = ArrayList<MatchResult>()
        for (i in 0 until events.length()) {
            val e = events.optJSONObject(i) ?: continue
            val start = parseEspnDate(e.optString("date")) ?: continue
            if (start > nowMs) continue
            val comp = e.optJSONArray("competitions")?.optJSONObject(0) ?: continue
            val type = comp.optJSONObject("status")?.optJSONObject("type")
            val finished = type?.optBoolean("completed", false) == true || type?.optString("state") == "post"
            val competitors = comp.optJSONArray("competitors") ?: continue
            var home = ""
            var away = ""
            var hs: Int? = null
            var aw: Int? = null
            var meIsHome: Boolean? = null
            for (j in 0 until competitors.length()) {
                val c = competitors.optJSONObject(j) ?: continue
                val team = c.optJSONObject("team")
                val name = team?.optString("displayName").orEmpty()
                val id = team?.optString("id").orEmpty()
                val isHome = c.optString("homeAway") == "home"
                if (isHome) { home = name; hs = scoreOf(c) } else { away = name; aw = scoreOf(c) }
                if ((teamId.isNotEmpty() && id == teamId) ||
                    (teamName.isNotEmpty() && name.equals(teamName, ignoreCase = true))
                ) meIsHome = isHome
            }
            if (hs == null || aw == null) continue
            if (!finished && start > nowMs - 3 * 60 * 60_000L) continue
            val outcome = when {
                meIsHome == null -> ""
                hs == aw -> "D"
                (hs > aw) == meIsHome -> "W"
                else -> "L"
            }
            val league = e.optJSONObject("league")?.let { it.optString("shortName").ifEmpty { it.optString("name") } }
                ?: e.optJSONObject("season")?.optString("displayName").orEmpty()
            out.add(MatchResult(start, home, away, hs, aw, league.orEmpty(), outcome))
        }
        return out.sortedByDescending { it.dateMs }.take(max)
    }

    private fun statInt(stats: org.json.JSONArray?, vararg names: String): Int? {
        if (stats == null) return null
        for (i in 0 until stats.length()) {
            val s = stats.optJSONObject(i) ?: continue
            if (s.optString("name") in names || s.optString("type") in names) {
                val v = s.optDouble("value", Double.NaN)
                if (!v.isNaN()) return v.toInt()
                s.optString("displayValue").replace("+", "").toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    /** Standings JSON (apis/v2/.../standings) -> rows sorted by rank (first group / table). */
    fun parseStandings(json: String): Standings? {
        val root = try { JSONObject(json) } catch (_: Exception) { return null }
        val children = root.optJSONArray("children")
        val table = if (children != null && children.length() > 0) children.optJSONObject(0) else root
        val entries = table?.optJSONObject("standings")?.optJSONArray("entries") ?: return null
        val rows = ArrayList<StandingRow>()
        for (i in 0 until entries.length()) {
            val en = entries.optJSONObject(i) ?: continue
            val team = en.optJSONObject("team")?.let { t ->
                t.optString("displayName").ifEmpty { t.optString("name") }
            }.orEmpty()
            if (team.isEmpty()) continue
            val stats = en.optJSONArray("stats")
            rows.add(
                StandingRow(
                    rank = statInt(stats, "rank") ?: (i + 1),
                    team = team,
                    played = statInt(stats, "gamesPlayed") ?: 0,
                    won = statInt(stats, "wins") ?: 0,
                    drawn = statInt(stats, "ties", "draws") ?: 0,
                    lost = statInt(stats, "losses") ?: 0,
                    goalDiff = statInt(stats, "pointDifferential", "goalDifference") ?: 0,
                    points = statInt(stats, "points") ?: 0
                )
            )
        }
        if (rows.isEmpty()) return null
        val name = (if (children != null && children.length() > 0) table?.optString("name") else null)
            .orEmpty().ifEmpty { root.optString("name") }
        return Standings(name, rows.sortedBy { it.rank })
    }

    /** "Barcelona 2-1 Getafe" -> spoken-friendly one-liner for [teamName]'s result. */
    fun spokenResult(r: MatchResult, teamName: String): String {
        val verb = when (r.outcome) {
            "W" -> "won"
            "L" -> "lost"
            "D" -> "drew"
            else -> ""
        }
        return if (verb.isEmpty()) r.scoreLine() else "$teamName $verb: ${r.scoreLine()}"
    }

    // ---- network ----

    private val standingsCache = HashMap<String, Pair<Long, Standings>>()

    private val resultsCache = HashMap<String, Pair<Long, Pair<String, List<MatchResult>>>>()
    private const val CACHE_MS = 30 * 60_000L

    /** Cached for 30 minutes per team (the Home screen asks again on every visit). */
    suspend fun lastResults(teamQuery: String, max: Int = 5): Pair<String, List<MatchResult>>? = withContext(Dispatchers.IO) {
        val ck = teamQuery.trim().lowercase() + "|" + max
        synchronized(resultsCache) {
            resultsCache[ck]?.let { (at, v) -> if (System.currentTimeMillis() - at < CACHE_MS) return@withContext v }
        }
        try {
            val (teamId, teamName) = FixturesClient.findTeam(teamQuery) ?: return@withContext null
            val url = "https://site.api.espn.com/apis/site/v2/sports/soccer/all/teams/$teamId/schedule"
            val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (SmartAssistTV)").get().build()
            val body = XtreamClient.sharedHttpClient.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@withContext null
                    r.body?.string().orEmpty()
                }
            val res = teamName to parseResults(body, teamId, teamName, System.currentTimeMillis(), max)
            synchronized(resultsCache) { resultsCache[ck] = System.currentTimeMillis() to res }
            res
        } catch (e: Exception) {
            Log.w(TAG, "results failed for '$teamQuery': ${e.message}")
            null
        }
    }

    suspend fun standings(slug: String): Standings? = withContext(Dispatchers.IO) {
        synchronized(standingsCache) {
            standingsCache[slug]?.let { (at, v) -> if (System.currentTimeMillis() - at < CACHE_MS) return@withContext v }
        }
        try {
            val url = "https://site.api.espn.com/apis/v2/sports/soccer/$slug/standings"
            val req = okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (SmartAssistTV)").get().build()
            val body = XtreamClient.sharedHttpClient.newBuilder().callTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build().newCall(req).execute().use { r ->
                    if (!r.isSuccessful) return@withContext null
                    r.body?.string().orEmpty()
                }
            val s = parseStandings(body) ?: return@withContext null
            synchronized(standingsCache) { standingsCache[slug] = System.currentTimeMillis() to s }
            s
        } catch (e: Exception) {
            Log.w(TAG, "standings failed for '$slug': ${e.message}")
            null
        }
    }
}
