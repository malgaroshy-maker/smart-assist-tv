package com.tv.smartassist

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One search across Wizzi (the built-in player, via the existing catalogs) and the AYA / Drama Live / Oscar index.
 * Produces one picker row per source; [SourceRank] orders and decides whether to ask.
 */
object SourceSearch {
    private const val TAG = "SmartAssistSources"

    class Row(val cand: SourceRank.Candidate, val item: PickerItem)

    fun sourceName(ctx: Context, source: String): String = Lang.str(
        ctx,
        when (source) {
            SourceRank.WIZZI -> R.string.src_wizzi
            PilotSafety.AYA -> R.string.src_aya
            PilotSafety.DRAMA -> R.string.src_drama
            PilotSafety.OSCAR -> R.string.src_oscar
            else -> R.string.src_wizzi
        }
    )

    /** "AYA • 21:00 • LIVE" style subtitle. */
    fun subtitle(ctx: Context, source: String, extra: String, live: Boolean, down: Boolean): String {
        val parts = ArrayList<String>()
        parts.add(sourceName(ctx, source))
        if (extra.isNotBlank()) parts.add(extra)
        if (live) parts.add(Lang.str(ctx, R.string.src_live_tag))
        if (down) parts.add(Lang.str(ctx, R.string.src_down_tag))
        return parts.joinToString(" • ")
    }

    fun requestKind(intent: String?): String? = when (intent) {
        Goal.MATCH -> "match"
        Goal.LIVE -> "live"
        Goal.MOVIE -> "movie"
        Goal.SERIES -> "series"
        else -> null
    }

    private fun goalPrefix(kind: String) = when (kind) {
        "match" -> "live match"
        "live" -> "live channel"
        "series" -> "series"
        else -> "movie"
    }

    private fun pilotItem(
        ctx: Context, app: AppCatalog.TvApp, kind: String, hit: AppIndex.Hit, language: String, speak: Boolean, down: Boolean
    ): PickerItem {
        val e = hit.entry
        val extra = listOf(e.time, e.section.takeIf { kind != "match" && it.isNotBlank() && it != "lists" && it != "home" }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" • ")
        val goal = goalPrefix(kind) + " " + e.title
        return PickerItem(e.title, subtitle(ctx, e.pkg, extra, e.live, down)) {
            if (!PilotAccessibilityService.isConnected()) {
                val msg = Lang.strFor(ctx, language, R.string.pilot_not_enabled)
                TvActionExecutor.ExecutionResult(false, msg, msg)
            } else {
                AppPilot.start(ctx, app, goal, language, speak)
                TvActionExecutor.ExecutionResult(true, Lang.strFor(ctx, language, R.string.pilot_started, app.label))
            }
        }
    }

    /** The Wizzi row for [kind] / [query], or null when Wizzi has nothing. Uses only the existing catalogs. */
    suspend fun wizziRow(ctx: Context, kind: String, query: String): Row? = withContext(Dispatchers.IO) {
        try {
            when (kind) {
                "live" -> WizziCatalog.findLiveChannel(ctx, query)?.let { ch ->
                    Row(
                        SourceRank.Candidate(SourceRank.WIZZI, ch.name, maxOf(4.0, TextNorm.scoreMatch(query, ch.name))),
                        PickerItem(ch.name, subtitle(ctx, SourceRank.WIZZI, ch.categoryName, false, false), ch.icon) {
                            FavoritesStore.setZapFavorites(ctx, false)
                            XtreamClient.playLiveChannel(ctx, ch)
                        }
                    )
                }
                "movie" -> MovieCatalog.findBestMatch(ctx, query)?.let { m ->
                    Row(
                        SourceRank.Candidate(SourceRank.WIZZI, m.name, maxOf(4.0, TextNorm.scoreMatch(query, m.name, true))),
                        PickerItem(
                            TextNorm.stripYear(m.name),
                            subtitle(ctx, SourceRank.WIZZI, listOf(m.year, m.category).filter { it.isNotEmpty() }.joinToString(" • "), false, false),
                            m.poster, movie = m
                        ) { XtreamClient.resolveAndPlay(ctx, m) }
                    )
                }
                "series" -> WizziCatalog.findSeries(ctx, query)?.let { e ->
                    Row(
                        SourceRank.Candidate(SourceRank.WIZZI, e.name, maxOf(4.0, TextNorm.scoreMatch(query, e.name, true))),
                        PickerItem(
                            TextNorm.stripYear(e.name),
                            subtitle(ctx, SourceRank.WIZZI, listOf(e.year, e.categoryName).filter { it.isNotEmpty() }.joinToString(" • "), false, false),
                            e.cover
                        ) { XtreamClient.playSeriesEpisode(ctx, e, null, null, false) }
                    )
                }
                "match" -> EpgManager.searchSchedule(ctx, query).firstOrNull { it.channel != null }?.let { h ->
                    val ch = h.channel!!
                    val tag = if (h.isLiveNow) "" else EpgManager.formatLocalTime(h.programme.startMs)
                    Row(
                        SourceRank.Candidate(SourceRank.WIZZI, h.programme.title, maxOf(4.0, TextNorm.scoreMatch(query, h.programme.title)), live = h.isLiveNow),
                        PickerItem(h.programme.title, subtitle(ctx, SourceRank.WIZZI, listOf(h.displayChannelName, tag).filter { it.isNotBlank() }.joinToString(" • "), h.isLiveNow, false)) {
                            XtreamClient.playLiveChannel(ctx, ch)
                        }
                    )
                }
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "wizzi lookup failed: ${Redact.text(e.message)}")
            null
        }
    }

    /**
     * All rows (Wizzi + index apps) for the request, ranked. [exclude] drops sources (the one that just failed).
     * Returns an empty list when nothing matched anywhere.
     */
    suspend fun collectRows(
        ctx: Context, kind: String, query: String, language: String, speak: Boolean, exclude: Set<String> = emptySet()
    ): List<Row> {
        val rows = ArrayList<Row>()
        if (SourceRank.WIZZI !in exclude) wizziRow(ctx, kind, query)?.let { rows.add(it) }
        val hits = withContext(Dispatchers.IO) { AppIndex.search(ctx, kind, query) }
        if (hits.isNotEmpty()) {
            val apps = AppCatalog.getInstalledApps(ctx)
            for (h in hits) {
                if (h.entry.pkg in exclude) continue
                val app = apps.firstOrNull { it.packageName == h.entry.pkg } ?: continue
                val down = Health.isAppDown(h.entry.pkg) || Health.isChannelDown(h.entry.pkg, h.entry.title)
                rows.add(
                    Row(
                        SourceRank.Candidate(h.entry.pkg, h.entry.title, h.score, down, h.entry.live),
                        pilotItem(ctx, app, kind, h, language, speak, down)
                    )
                )
            }
        }
        val ranked = SourceRank.rank(rows.map { it.cand })
        return ranked.mapNotNull { c -> rows.firstOrNull { it.cand.source == c.source && it.cand.title == c.title } }
    }

    /**
     * Health fallback: [failedPkg] is down for [goal]. Says so, and when another source has the title, puts the
     * rows in the "last list" so "الأول / the first one" (pick_item) plays it. Runs without any UI.
     */
    suspend fun offerFallback(ctx: Context, goal: Goal, failedPkg: String, language: String, speak: Boolean) {
        val failedName = sourceName(ctx, failedPkg)
        val kind = requestKind(goal.intent)
        val rows = if (kind == null) emptyList() else collectRows(ctx, kind, goal.title, language, speak, exclude = setOf(failedPkg))
            .filter { !it.cand.down }
        val text = if (rows.isEmpty()) {
            Lang.strFor(ctx, language, R.string.source_down, failedName)
        } else {
            ConversationState.setList(rows.take(3).map { it.item })
            Lang.strFor(ctx, language, R.string.source_offer, failedName, sourceName(ctx, rows.first().cand.source))
        }
        PerfLog.append(ctx, "PILOT say: $text")
        if (speak) {
            withContext(Dispatchers.Main) {
                try { (ctx.applicationContext as SmartAssistApp).tts.speak(text, language) } catch (_: Exception) {}
            }
        }
    }
}
