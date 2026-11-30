package com.tv.smartassist

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure (Android-free) logic of the 1.4 Home screen: bidi-safe subtitles, match title splitting, merging of match
 * cards from several sources, and the hero pick priority. Unit tested.
 */

object BidiText {
    const val FSI = '⁨'
    const val PDI = '⁩'

    /** Wraps [s] in first-strong isolates so mixed Arabic / Latin / digits keep their own order inside an RTL line. */
    fun isolate(s: String): String = if (s.isEmpty()) s else "$FSI$s$PDI"

    /** Arabic "م2 ح1 • 29:22" (season 2, episode 1), English "S2 E1 • 29:22"; every part is an isolate in Arabic. */
    fun episode(season: Int, episode: Int, time: String, arabic: Boolean): String =
        if (arabic) listOf("م$season", "ح$episode").joinToString(" ") { isolate(it) } + " • " + isolate(time)
        else "S$season E$episode • $time"

    /** "إكمال من 29:22" with the time isolated. */
    fun resume(label: String, time: String, arabic: Boolean): String = if (arabic) "$label ${isolate(time)}" else "$label $time"
}

/** Splits "Barcelona v Getafe", "La Liga: Barcelona vs Getafe", "برشلونة - خيتافي" into teams. */
object MatchTitle {
    data class Split(val home: String, val away: String, val league: String)

    private val STRONG = Regex("""\s+(?:v|vs\.?|x|×|ضد)\s+""", RegexOption.IGNORE_CASE)
    private val DASH = Regex("""\s+[-–—]\s+""")
    private val SEP = Regex("""\s+(?:v|vs\.?|x|×|-|–|—|ضد)\s+""", RegexOption.IGNORE_CASE)

    fun split(title: String): Split? {
        var t = title.trim()
        var league = ""
        val colon = t.indexOf(": ")
        if (colon > 0 && SEP.containsMatchIn(t.substring(colon + 2))) {
            league = t.substring(0, colon).trim()
            t = t.substring(colon + 2).trim()
        }
        // Prefer real "vs" separators; " - " usually separates the competition ("A vs B - NBA Season - 2026").
        val m = STRONG.find(t) ?: SEP.find(t) ?: return null
        val home = t.substring(0, m.range.first).trim()
        var away = t.substring(m.range.last + 1).trim()
        if (STRONG.containsMatchIn(m.value)) {
            val dash = DASH.find(away)
            if (dash != null && dash.range.first > 0) {
                if (league.isEmpty()) league = away.substring(dash.range.last + 1).trim()
                away = away.substring(0, dash.range.first).trim()
            }
        }
        if (home.isEmpty() || away.isEmpty()) return null
        return Split(home, away, league)
    }
}

/** Kick-off text of an app card ("21:00", "2:30 م", "9:15 PM") -> epoch ms of the next such time around [nowMs]. */
object MatchTime {
    private val CLOCK = Regex("""^\s*(\d{1,2})\s*:\s*(\d{2})\s*([صمAaPp])?[Mm]?\s*$""")
    const val TRIPOLI = "Africa/Tripoli"

    fun parse(text: String, nowMs: Long, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI)): Long {
        val m = CLOCK.find(text) ?: return 0L
        var h = m.groupValues[1].toIntOrNull() ?: return 0L
        val min = m.groupValues[2].toIntOrNull() ?: return 0L
        when (m.groupValues[3].lowercase()) {
            "م", "p" -> if (h < 12) h += 12
            "ص", "a" -> if (h == 12) h = 0
        }
        if (h > 23 || min > 59) return 0L
        val cal = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        cal.set(Calendar.HOUR_OF_DAY, h)
        cal.set(Calendar.MINUTE, min)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        var t = cal.timeInMillis
        if (t < nowMs - 10L * 3_600_000L) t += 24L * 3_600_000L
        return t
    }

    fun clock(ms: Long, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI)): String =
        SimpleDateFormat("HH:mm", Locale.US).apply { timeZone = tz }.format(ms)
}

/** One match as one source lists it. [source] is [SourceRank.WIZZI] or an app package. */
data class RawMatch(
    val source: String,
    val home: String,
    val away: String,
    val league: String = "",
    /** Kick-off in epoch ms, 0 = unknown. */
    val startMs: Long = 0L,
    val live: Boolean = false,
    /** Wizzi: channel id; apps: empty. */
    val channelId: String = "",
    val channelName: String = ""
)

data class MergedMatch(
    val home: String,
    val away: String,
    val league: String,
    val startMs: Long,
    val live: Boolean,
    /** One entry per distinct source, in source priority order. */
    val sources: List<RawMatch>
)

object MatchMerge {
    const val WINDOW_MS = 3L * 3_600_000L

    private fun key(name: String) = TextNorm.normalize(name)

    fun sameTeam(a: String, b: String): Boolean {
        val na = key(a)
        val nb = key(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        val short = if (na.length <= nb.length) na else nb
        val long = if (na.length <= nb.length) nb else na
        return short.length >= 4 && (long.contains(short))
    }

    fun sameTeams(a: RawMatch, b: RawMatch): Boolean =
        (sameTeam(a.home, b.home) && sameTeam(a.away, b.away)) || (sameTeam(a.home, b.away) && sameTeam(a.away, b.home))

    fun closeInTime(a: Long, b: Long, windowMs: Long = WINDOW_MS): Boolean =
        a <= 0L || b <= 0L || kotlin.math.abs(a - b) <= windowMs

    /**
     * Same two teams within [WINDOW_MS] -> one card with several sources (a source appears once per card).
     * Live matches first, then by kick-off; unknown times last.
     */
    fun merge(raws: List<RawMatch>): List<MergedMatch> {
        class Group(var first: RawMatch) {
            val members = ArrayList<RawMatch>()
        }
        val groups = ArrayList<Group>()
        for (r in raws.sortedBy { SourceRank.priority(it.source) }) {
            val g = groups.firstOrNull { sameTeams(it.first, r) && closeInTime(it.first.startMs, r.startMs) }
            if (g == null) {
                groups.add(Group(r).also { it.members.add(r) })
            } else if (g.members.none { it.source == r.source }) {
                g.members.add(r)
                if (g.first.startMs <= 0L && r.startMs > 0L) g.first = g.first.copy(startMs = r.startMs)
            } else if (r.live && g.members.any { it.source == r.source && !it.live }) {
                val i = g.members.indexOfFirst { it.source == r.source }
                g.members[i] = r
            }
        }
        return groups.map { g ->
            val a = g.members.first()
            val start = g.members.map { it.startMs }.firstOrNull { it > 0L } ?: 0L
            MergedMatch(
                home = a.home, away = a.away,
                league = g.members.map { it.league }.firstOrNull { it.isNotBlank() }.orEmpty(),
                startMs = start, live = g.members.any { it.live }, sources = g.members
            )
        }.sortedWith(compareBy({ !it.live }, { if (it.startMs <= 0L) Long.MAX_VALUE else it.startMs }, { it.home }))
    }

    fun involves(m: MergedMatch, team: String): Boolean = sameTeam(m.home, team) || sameTeam(m.away, team)

    fun involvesAny(m: MergedMatch, teams: List<String>): Boolean = teams.any { involves(m, it) }
}

enum class HeroKind { TEAM_LIVE, BIG_LIVE, UNFINISHED, NEW_FILM }

data class Hero<T>(val kind: HeroKind, val value: T)

object HeroPick {
    /** My team live > the next big live match > my last unfinished film / episode > a new film. */
    fun <T : Any> pick(teamLive: T?, bigLive: T?, unfinished: T?, newFilm: T?): Hero<T>? = when {
        teamLive != null -> Hero(HeroKind.TEAM_LIVE, teamLive)
        bigLive != null -> Hero(HeroKind.BIG_LIVE, bigLive)
        unfinished != null -> Hero(HeroKind.UNFINISHED, unfinished)
        newFilm != null -> Hero(HeroKind.NEW_FILM, newFilm)
        else -> null
    }

    /** The live match of one of my teams, else (beIN first) the next big live match. */
    fun liveMatches(matches: List<MergedMatch>, teams: List<String>): Pair<MergedMatch?, MergedMatch?> {
        val live = matches.filter { it.live }
        val mine = live.firstOrNull { MatchMerge.involvesAny(it, teams) }
        val big = live.firstOrNull { m -> m.sources.any { it.source == SourceRank.WIZZI && it.channelName.contains("bein", ignoreCase = true) } }
            ?: live.firstOrNull { m -> m.sources.any { it.source == SourceRank.WIZZI } }
        return mine to big
    }
}
