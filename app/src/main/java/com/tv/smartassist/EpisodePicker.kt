package com.tv.smartassist

/**
 * Pure episode / resume selection rules (unit tested).
 * - nothing requested: resume the unfinished last-watched episode at its saved position,
 *   or move to the next episode when it was finished; no history -> first episode.
 */
object EpisodePicker {
    data class Ep(val id: String, val season: Int, val num: Int)
    data class WatchPos(val positionMs: Long, val finished: Boolean)
    data class Pick(val ep: Ep, val resumeMs: Long)

    const val MIN_RESUME_MS = 15_000L

    fun pick(
        episodes: List<Ep>,
        lastEpisodeId: String?,
        requestedSeason: Int?,
        requestedEpisode: Int?,
        next: Boolean,
        latest: Boolean,
        watch: (String) -> WatchPos?
    ): Pick {
        require(episodes.isNotEmpty())
        fun withResume(e: Ep): Pick {
            val w = watch(e.id)
            val r = if (w != null && !w.finished && w.positionMs >= MIN_RESUME_MS) w.positionMs else 0L
            return Pick(e, r)
        }
        if (latest) {
            val lastSeason = episodes.maxOf { it.season }
            val e = episodes.filter { it.season == lastSeason }.maxByOrNull { it.num } ?: episodes.last()
            return Pick(e, 0L)
        }
        if (requestedSeason != null && requestedEpisode != null) {
            episodes.firstOrNull { it.season == requestedSeason && it.num == requestedEpisode }?.let { return withResume(it) }
            episodes.firstOrNull { it.season == requestedSeason }?.let { return withResume(it) }
        }
        val lastIdx = if (lastEpisodeId == null) -1 else episodes.indexOfFirst { it.id == lastEpisodeId }
        if (requestedEpisode != null) {
            val targetSeason = requestedSeason ?: (if (lastIdx >= 0) episodes[lastIdx].season else episodes.first().season)
            episodes.firstOrNull { it.season == targetSeason && it.num == requestedEpisode }?.let { return withResume(it) }
            episodes.firstOrNull { it.num == requestedEpisode }?.let { return withResume(it) }
        }
        if (requestedSeason != null) {
            episodes.firstOrNull { it.season == requestedSeason }?.let { return withResume(it) }
        }
        if (lastIdx >= 0) {
            val cur = episodes[lastIdx]
            if (next) {
                return Pick(episodes.getOrElse(lastIdx + 1) { cur }, 0L)
            }
            val w = watch(cur.id)
            if (w != null && w.finished) {
                return Pick(episodes.getOrElse(lastIdx + 1) { cur }, 0L)
            }
            return withResume(cur)
        }
        return Pick(episodes.first(), 0L)
    }
}
