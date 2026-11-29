package com.tv.smartassist

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.Executors

/**
 * Parses and caches the bundled `movies-working.csv` catalog (773 verified working VOD titles)
 * and merges newly added Wizzi VOD titles (prioritizing CSV-verified entries on match/pick).
 */
object MovieCatalog {

    private val YEAR_RE = Regex("\\((\\d{4})\\)")

    data class MovieEntry(
        val id: String,
        val name: String,
        val category: String,
        val verified: Boolean = true,
        val ext: String = "",
        val poster: String = "",
        val rating: String = ""
    ) {
        /** Year parsed from a trailing "(2019)" in the title, else "". */
        val year: String
            get() = YEAR_RE.find(name)?.groupValues?.get(1).orEmpty()
    }

    @Volatile
    private var cachedCsvMovies: List<MovieEntry>? = null

    @Volatile
    private var mergedMovies: List<MovieEntry>? = null

    private val bgExecutor = Executors.newSingleThreadExecutor()

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            getMovies(appCtx)
        }
    }

    fun invalidateExtraMerge() {
        mergedMovies = null
    }

    /** Drops in-memory lists (onTrimMemory); they are rebuilt from assets / disk cache on demand. */
    fun trim() {
        mergedMovies = null
        cachedCsvMovies = null
    }

    fun getMovies(context: Context): List<MovieEntry> {
        mergedMovies?.let { return it }
        val base = loadCsvMovies(context)
        val extras = WizziCatalog.getCachedVodExtras(context)
        if (extras.isEmpty()) return base

        val extById = HashMap<String, WizziCatalog.VodExtra>(extras.size * 2)
        for (ex in extras) extById[ex.id] = ex

        val seenIds = HashSet<String>(base.size * 2)
        val combined = ArrayList<MovieEntry>(base.size + extras.size)
        for (m in base) {
            seenIds.add(m.id)
            val live = extById[m.id]
            combined.add(
                if (live != null) m.copy(
                    ext = if (m.ext.isEmpty()) live.ext else m.ext,
                    poster = live.icon, rating = live.rating
                ) else m
            )
        }
        for (ex in extras) {
            if (seenIds.add(ex.id)) {
                combined.add(
                    MovieEntry(
                        id = ex.id,
                        name = ex.name,
                        category = ex.categoryName,
                        verified = false,
                        ext = ex.ext,
                        poster = ex.icon,
                        rating = ex.rating
                    )
                )
            }
        }
        mergedMovies = combined
        return combined
    }

    private fun loadCsvMovies(context: Context): List<MovieEntry> {
        cachedCsvMovies?.let { return it }
        val parsed = ArrayList<MovieEntry>(800)
        try {
            context.assets.open("movies-working.csv").use { stream ->
                BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                    reader.readLine() // skip header
                    while (true) {
                        val line = reader.readLine() ?: break
                        val cols = parseCsvLine(line)
                        if (cols.size >= 3) {
                            val cat = cols[0].trim()
                            val name = cols[1].trim()
                            val id = cols[2].trim()
                            if (id.isNotEmpty() && name.isNotEmpty()) {
                                parsed.add(MovieEntry(id = id, name = name, category = cat, verified = true))
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        cachedCsvMovies = parsed
        return parsed
    }

    fun findBestMatch(context: Context, query: String): MovieEntry? {
        val movies = getMovies(context)
        if (movies.isEmpty()) return null
        val qPrep = TextNorm.prepare(query)
        if (qPrep.norm.isEmpty()) return null

        var best: MovieEntry? = null
        var bestScore = 0.0

        for (m in movies) {
            var score = TextNorm.scorePrepared(
                qPrep,
                TextNorm.prepare(m.name, stripCandidateYear = true, expandAliases = false)
            )
            if (score <= 0.0) continue
            if (m.verified) score += 2.0
            if (score > bestScore) {
                bestScore = score
                best = m
            }
        }
        return if (bestScore >= 3.5) best else null
    }

    fun pickMoviesLocal(context: Context, criteria: String, count: Int): List<MovieEntry> {
        val movies = getMovies(context)
        if (movies.isEmpty()) return emptyList()
        val matched = filterByCriteria(movies, criteria)
        val verifiedFirst = matched.filter { it.verified }
        val pool = when {
            verifiedFirst.isNotEmpty() -> verifiedFirst
            matched.isNotEmpty() -> matched
            else -> movies.filter { it.verified }.ifEmpty { movies }
        }
        return pool.shuffled().take(count.coerceIn(1, 5))
    }

    fun buildCandidatePromptSlice(context: Context, criteria: String, maxItems: Int = 180): String {
        val movies = getMovies(context)
        if (movies.isEmpty()) return ""

        val matched = filterByCriteria(movies, criteria)
        val pool = if (matched.size >= 12) matched else movies
        val sampled = if (pool.size <= maxItems) {
            pool
        } else {
            pool.shuffled().take(maxItems)
        }

        return sampled.joinToString("\n") { "${it.id}|${it.name}|${it.category}" }
    }

    private fun filterByCriteria(movies: List<MovieEntry>, criteria: String): List<MovieEntry> {
        val lower = TextNorm.normalize(criteria)
        if (lower.isEmpty()) return emptyList()
        val matched = ArrayList<MovieEntry>()

        for (m in movies) {
            val catLow = TextNorm.normalize(m.category)
            val nameLow = TextNorm.normalize(m.name)
            val hit = when {
                lower.contains("arab") || lower.contains("عرب") -> catLow.contains("عرب")
                lower.contains("turk") || lower.contains("ترك") -> catLow.contains("ترك")
                lower.contains("eid") || lower.contains("عيد") -> catLow.contains("عيد")
                lower.contains("disney") || lower.contains("ديزن") || lower.contains("kids") ||
                    lower.contains("اطفال") || lower.contains("cartoon") || lower.contains("anim") ->
                    catLow.contains("ديزن") || nameLow.contains("spider") || nameLow.contains("minion") ||
                        nameLow.contains("dragon") || nameLow.contains("flow") || nameLow.contains("despicable") ||
                        nameLow.contains("inside") || nameLow.contains("toy story") || nameLow.contains("moana")
                lower.contains("english") || lower.contains("اجنب") || lower.contains("hollywood") || lower.contains("netflix") ->
                    catLow.contains("en movie") || catLow.contains("english") || catLow.contains("netflix")
                else -> false
            }
            if (hit) matched.add(m)
        }

        val yearMatch = TextNorm.extractYear(lower)
        if (yearMatch != null) {
            val yearFiltered = (if (matched.isNotEmpty()) matched else movies).filter {
                it.name.contains(yearMatch) || it.category.contains(yearMatch)
            }
            if (yearFiltered.isNotEmpty()) {
                return yearFiltered
            }
        }
        return matched
    }

    private fun parseCsvLine(line: String): List<String> {
        val result = ArrayList<String>(5)
        val cur = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    cur.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (c == ',' && !inQuotes) {
                result.add(cur.toString())
                cur.setLength(0)
            } else {
                cur.append(c)
            }
            i++
        }
        result.add(cur.toString())
        return result
    }
}
