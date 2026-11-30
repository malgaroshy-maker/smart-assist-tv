package com.tv.smartassist

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Data of the 1.4 Home rows that needs more than one source: a favourite team's fixtures + results + table (network,
 * cached 30 min in memory by the clients and on disk here so the row paints at once), and today's matches merged from
 * the Wizzi guide and the AYA / Oscar index.
 */
object HomeData {
    private const val TAG = "SmartAssistHomeData"
    private const val FILE = "home_teams.json"
    const val NET_CACHE_MS = 30L * 60_000L
    private val diskLock = Any()

    data class TeamInfo(
        val team: String,
        val name: String,
        val league: String,
        val fixtures: List<FixturesClient.Fixture>,
        val results: List<ResultsClient.MatchResult>,
        /** Top 5 of the league table plus the team's own row. */
        val table: List<ResultsClient.StandingRow>,
        val updatedMs: Long
    ) {
        fun position(): ResultsClient.StandingRow? = table.firstOrNull { MatchMerge.sameTeam(it.team, name) || MatchMerge.sameTeam(it.team, team) }
        fun top(n: Int = 5): List<ResultsClient.StandingRow> = table.sortedBy { it.rank }.take(n)
        fun next(): FixturesClient.Fixture? = fixtures.firstOrNull()
        fun last(): ResultsClient.MatchResult? = results.firstOrNull()
        fun isFresh(now: Long = System.currentTimeMillis()) = now - updatedMs < NET_CACHE_MS

        /** The opponent of [f] from this team's point of view. */
        fun opponent(f: FixturesClient.Fixture): String =
            if (MatchMerge.sameTeam(f.home, name) || MatchMerge.sameTeam(f.home, team)) f.away else f.home
    }

    // ---- disk cache (cached data first) ----

    private fun toJson(t: TeamInfo) = JSONObject().apply {
        put("ts", t.updatedMs); put("name", t.name); put("league", t.league)
        put("fx", JSONArray().also { a ->
            t.fixtures.forEach { f ->
                a.put(JSONObject().put("s", f.startMs).put("n", f.name).put("h", f.home).put("a", f.away).put("c", f.competition).put("v", f.venue))
            }
        })
        put("rs", JSONArray().also { a ->
            t.results.forEach { r ->
                a.put(JSONObject().put("d", r.dateMs).put("h", r.home).put("a", r.away).put("hs", r.homeScore).put("as", r.awayScore).put("c", r.competition).put("o", r.outcome))
            }
        })
        put("tb", JSONArray().also { a ->
            t.table.forEach { r ->
                a.put(JSONObject().put("r", r.rank).put("t", r.team).put("p", r.played).put("w", r.won).put("d", r.drawn).put("l", r.lost).put("gd", r.goalDiff).put("pts", r.points))
            }
        })
    }

    private fun fromJson(team: String, o: JSONObject): TeamInfo {
        fun <T> arr(key: String, f: (JSONObject) -> T): List<T> {
            val a = o.optJSONArray(key) ?: return emptyList()
            return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(f) }
        }
        return TeamInfo(
            team, o.optString("name", team), o.optString("league"),
            arr("fx") { FixturesClient.Fixture(it.optLong("s"), it.optString("n"), it.optString("h"), it.optString("a"), it.optString("c"), it.optString("v")) },
            arr("rs") { ResultsClient.MatchResult(it.optLong("d"), it.optString("h"), it.optString("a"), it.optInt("hs"), it.optInt("as"), it.optString("c"), it.optString("o")) },
            arr("tb") { ResultsClient.StandingRow(it.optInt("r"), it.optString("t"), it.optInt("p"), it.optInt("w"), it.optInt("d"), it.optInt("l"), it.optInt("gd"), it.optInt("pts")) },
            o.optLong("ts")
        )
    }

    /** What the disk holds (possibly stale), keyed by the team name as stored in FavoritesStore. */
    suspend fun cachedTeams(ctx: Context, teams: List<String>): Map<String, TeamInfo> = withContext(Dispatchers.IO) {
        synchronized(diskLock) {
            try {
                val f = File(ctx.filesDir, FILE)
                if (!f.exists()) return@withContext emptyMap()
                val root = JSONObject(f.readText())
                val now = System.currentTimeMillis()
                teams.mapNotNull { t ->
                    root.optJSONObject(t)?.let { fromJson(t, it) }
                        // fixtures that already started more than 2 h ago are no longer "next"
                        ?.let { info -> info.copy(fixtures = info.fixtures.filter { it.startMs > now - 2 * 3_600_000L }) }
                        ?.let { t to it }
                }.toMap()
            } catch (e: Exception) {
                Log.w(TAG, "team cache unreadable: ${e.message}")
                emptyMap()
            }
        }
    }

    private fun saveTeam(ctx: Context, info: TeamInfo) {
        synchronized(diskLock) {
            try {
                val f = File(ctx.filesDir, FILE)
                val root = if (f.exists()) JSONObject(f.readText()) else JSONObject()
                root.put(info.team, toJson(info))
                f.writeText(root.toString())
            } catch (e: Exception) {
                Log.w(TAG, "team cache not saved: ${e.message}")
            }
        }
    }

    /** Fixtures + results + league table for [team]; each network call is cached 30 min by its client. */
    suspend fun loadTeam(ctx: Context, team: String): TeamInfo? = withContext(Dispatchers.IO) {
        try {
            val fx = FixturesClient.upcoming(team, 3)
            val res = ResultsClient.lastResults(team, 3)
            if (fx == null && res == null) return@withContext null
            val name = fx?.teamName ?: res?.first ?: team
            val comp = fx?.fixtures?.firstOrNull()?.competition?.takeIf { it.isNotBlank() }
                ?: res?.second?.firstOrNull()?.competition.orEmpty()
            val slug = ResultsClient.leagueSlug(comp)
            val st = slug?.let { ResultsClient.standings(it) }
            val mine = st?.rows?.firstOrNull { MatchMerge.sameTeam(it.team, name) || MatchMerge.sameTeam(it.team, team) }
            val table = if (st == null) emptyList() else (st.rows.sortedBy { it.rank }.take(5) + listOfNotNull(mine)).distinctBy { it.rank to it.team }
            TeamInfo(team, name, st?.name?.takeIf { it.isNotBlank() } ?: comp, fx?.fixtures.orEmpty(), res?.second.orEmpty(), table, System.currentTimeMillis())
                .also { saveTeam(ctx, it) }
        } catch (e: Exception) {
            Log.w(TAG, "team load failed for '$team': ${Redact.text(e.message)}")
            null
        }
    }

    // ---- today's matches ----

    /** Wizzi guide (sports channels) + the AYA / Oscar match lists, merged: same two teams within 3 h = one card. */
    suspend fun todayMatches(ctx: Context): List<MergedMatch> = withContext(Dispatchers.IO) {
        val raws = ArrayList<RawMatch>()
        try {
            for (h in EpgManager.sportsTonight(ctx, 40)) {
                val ch = h.channel ?: continue
                val sp = MatchTitle.split(h.programme.title) ?: continue
                raws.add(RawMatch(SourceRank.WIZZI, sp.home, sp.away, sp.league, h.programme.startMs, h.isLiveNow, ch.id, ch.name))
            }
        } catch (e: Exception) {
            Log.w(TAG, "epg matches failed: ${Redact.text(e.message)}")
        }
        val now = System.currentTimeMillis()
        try {
            if (AppIndex.hasData(ctx)) {
                for (pkg in listOf(PilotSafety.AYA, PilotSafety.OSCAR)) {
                    for (e in AppIndex.matchesOf(ctx, pkg, now)) {
                        val sp = MatchTitle.split(e.title) ?: continue
                        raws.add(RawMatch(pkg, sp.home, sp.away, "", MatchTime.parse(e.time, now), e.live))
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "index matches failed: ${Redact.text(e.message)}")
        }
        MatchMerge.merge(raws)
    }
}
