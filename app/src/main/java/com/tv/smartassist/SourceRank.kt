package com.tv.smartassist

/**
 * Ranking of the places a title / channel / match can be played from (Wizzi plus the third-party apps).
 * Pure logic so the picker order is unit tested.
 */
object SourceRank {
    const val WIZZI = "wizzi"

    data class Candidate(
        /** [WIZZI] or the app package. */
        val source: String,
        val title: String,
        /** TextNorm match score (higher = better). */
        val score: Double,
        val down: Boolean = false,
        val live: Boolean = false
    )

    /** Wizzi first, then AYA, Drama Live, Oscar. */
    fun priority(source: String): Int = when (source) {
        WIZZI -> 0
        PilotSafety.AYA -> 1
        PilotSafety.DRAMA -> 2
        PilotSafety.OSCAR -> 3
        else -> 9
    }

    /** Best candidate per source only (one picker row per source). */
    fun onePerSource(list: List<Candidate>): List<Candidate> =
        list.groupBy { it.source }.values.map { g -> g.maxWithOrNull(compareBy<Candidate>({ it.live }, { it.score }))!! }

    /**
     * Working sources before sources marked down, live matches before others, then the better score (in steps of
     * 10 % so a tiny difference does not reorder), then the fixed source priority.
     */
    fun rank(list: List<Candidate>): List<Candidate> =
        onePerSource(list).sortedWith(
            compareBy<Candidate>({ it.down }, { !it.live }, { -(it.score / 5.0).toInt() }, { priority(it.source) }, { it.title })
        )

    sealed class Decision {
        /** Nothing to ask: the legacy path (Wizzi) or nothing at all. */
        object None : Decision()
        data class Single(val pick: Candidate) : Decision()
        data class Ask(val rows: List<Candidate>) : Decision()
    }

    /**
     * One working source -> play it directly; several -> ask. When every source is down the list is still shown
     * (the owner may retry). Sources marked down are dropped as soon as a working one exists.
     */
    fun decide(ranked: List<Candidate>): Decision {
        if (ranked.isEmpty()) return Decision.None
        val working = ranked.filter { !it.down }
        val use = working.ifEmpty { ranked }
        return if (use.size == 1) Decision.Single(use.first()) else Decision.Ask(use)
    }
}

/** Which sources are offered after the App Pilot failed in [failedSource]: working ones only, ranked, at most [max]. */
object FallbackPick {
    fun select(cands: List<SourceRank.Candidate>, failedSource: String, max: Int = 3): List<SourceRank.Candidate> =
        SourceRank.rank(cands.filter { it.source != failedSource && !it.down }).take(max)
}
