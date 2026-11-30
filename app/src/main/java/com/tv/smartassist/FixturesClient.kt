package com.tv.smartassist

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Upcoming football fixtures for any team from ESPN's public JSON feed (no key).
 * Used when the TV guide (about 2 days) doesn't list a team's next match yet.
 */
object FixturesClient {

    data class Fixture(
        val startMs: Long,
        val name: String,        // e.g. "Atlético Madrid at Barcelona"
        val home: String,
        val away: String,
        val competition: String, // e.g. "LaLiga"
        val venue: String
    )

    data class TeamFixtures(val teamName: String, val fixtures: List<Fixture>)

    private const val TAG = "SmartAssistFixtures"
    private val http: OkHttpClient = XtreamClient.sharedHttpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private val cache = HashMap<String, Pair<Long, TeamFixtures>>()
    private const val CACHE_MS = 30 * 60_000L

    suspend fun upcoming(teamQuery: String, max: Int = 5): TeamFixtures? = withContext(Dispatchers.IO) {
        val key = teamQuery.trim().lowercase()
        if (key.isEmpty()) return@withContext null
        synchronized(cache) {
            cache[key]?.let { (at, v) -> if (System.currentTimeMillis() - at < CACHE_MS) return@withContext v }
        }
        try {
            val (teamId, teamName) = findTeam(teamQuery) ?: return@withContext null
            val root = getJson(
                "https://site.api.espn.com/apis/site/v2/sports/soccer/all/teams/$teamId/schedule?fixture=true"
            ) ?: return@withContext null
            val events = root.optJSONArray("events") ?: return@withContext null
            val now = System.currentTimeMillis()
            val out = ArrayList<Fixture>()
            for (i in 0 until events.length()) {
                val e = events.optJSONObject(i) ?: continue
                val start = parseDate(e.optString("date")) ?: continue
                if (start < now - 2 * 60 * 60_000L) continue
                val comp = e.optJSONArray("competitions")?.optJSONObject(0)
                var home = ""
                var away = ""
                val competitors = comp?.optJSONArray("competitors")
                if (competitors != null) {
                    for (j in 0 until competitors.length()) {
                        val c = competitors.optJSONObject(j) ?: continue
                        val n = c.optJSONObject("team")?.optString("displayName").orEmpty()
                        if (c.optString("homeAway") == "home") home = n else away = n
                    }
                }
                val league = e.optJSONObject("league")?.let { it.optString("shortName").ifEmpty { it.optString("name") } }
                    ?: e.optJSONObject("season")?.optString("displayName").orEmpty()
                out.add(
                    Fixture(
                        startMs = start,
                        name = e.optString("name"),
                        home = home,
                        away = away,
                        competition = league.orEmpty(),
                        venue = comp?.optJSONObject("venue")?.optString("fullName").orEmpty()
                    )
                )
            }
            val result = TeamFixtures(teamName, out.sortedBy { it.startMs }.take(max))
            synchronized(cache) { cache[key] = System.currentTimeMillis() to result }
            result
        } catch (e: Exception) {
            Log.w(TAG, "fixtures failed for '$teamQuery': ${e.message}")
            null
        }
    }

    private val teamIdCache = HashMap<String, Pair<Long, Pair<String, String>>>()

    /** ESPN search: first football (sport 600) team result -> (id, display name). Cached for 30 minutes. */
    fun findTeam(query: String): Pair<String, String>? {
        val ck = query.trim().lowercase()
        synchronized(teamIdCache) {
            teamIdCache[ck]?.let { (at, v) -> if (System.currentTimeMillis() - at < CACHE_MS) return v }
        }
        val found = findTeamUncached(query)
        if (found != null) synchronized(teamIdCache) { teamIdCache[ck] = System.currentTimeMillis() to found }
        return found
    }

    private fun findTeamUncached(query: String): Pair<String, String>? {
        val root = getJson(
            "https://site.web.api.espn.com/apis/search/v2?limit=10&type=team&query=" + URLEncoder.encode(query, "UTF-8")
        ) ?: return null
        val results = root.optJSONArray("results") ?: return null
        for (i in 0 until results.length()) {
            val contents = results.optJSONObject(i)?.optJSONArray("contents") ?: continue
            for (j in 0 until contents.length()) {
                val c = contents.optJSONObject(j) ?: continue
                val uid = c.optString("uid")            // "s:600~t:83"
                if (!uid.startsWith("s:600~")) continue // football only
                val id = uid.substringAfter("t:", "").takeWhile { it.isDigit() }
                if (id.isNotEmpty()) return id to c.optString("displayName", query)
            }
        }
        return null
    }

    internal fun getJson(url: String): JSONObject? {
        val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (SmartAssistTV)").get().build()
        return http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty())
        }
    }

    internal fun parseDate(s: String): Long? {
        for (fmt in listOf("yyyy-MM-dd'T'HH:mm'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")) {
            try {
                val f = SimpleDateFormat(fmt, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                return f.parse(s)?.time
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** "Wed 2 Dec 22:30" / "الأربعاء 2 ديسمبر 22:30" in Tripoli time. */
    fun formatWhen(ms: Long, lang: String): String {
        val loc = if (lang.startsWith("ar")) Locale("ar") else Locale.ENGLISH
        val f = SimpleDateFormat(if (lang.startsWith("ar")) "EEEE d MMMM HH:mm" else "EEE d MMM HH:mm", loc)
        f.timeZone = TimeZone.getTimeZone(PrayerTimes.TRIPOLI_TZ)
        return f.format(ms).replace(Regex("[٠-٩]")) { m -> ('0' + (m.value[0] - '٠')).toString() }
    }
}
