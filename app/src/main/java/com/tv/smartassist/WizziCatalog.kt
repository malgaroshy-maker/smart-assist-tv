package com.tv.smartassist

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Dynamic catalog manager for Wizzi IPTV (`wizzitv.ly`):
 * - Syncs Live TV (categories & channels), Series (categories & shows), and extra VOD movies.
 * - Persists a compact cache in `filesDir/wizzi_cache.json` for zero-delay startup lookup.
 * - Tracks per-series episode watch progress in `SharedPreferences` for automatic resume / "next episode".
 */
object WizziCatalog {

    data class LiveChannel(
        val id: String,
        val name: String,
        val categoryId: String,
        val categoryName: String,
        val hasEpg: Boolean,
        val is4k: Boolean
    )

    data class SeriesEntry(
        val id: String,
        val name: String,
        val categoryId: String,
        val categoryName: String,
        val year: String,
        val plot: String,
        val rating: String
    )

    data class VodExtra(
        val id: String,
        val name: String,
        val categoryName: String,
        val ext: String
    )

    data class SeriesProgress(
        val seriesId: String,
        val seriesName: String,
        val season: Int,
        val episodeNum: Int,
        val episodeId: String,
        val ext: String
    )

    data class CatalogSnapshot(
        val liveChannels: List<LiveChannel>,
        val liveCategories: List<Pair<String, String>>,
        val series: List<SeriesEntry>,
        val seriesCategories: List<Pair<String, String>>,
        val vodExtras: List<VodExtra>
    )

    private const val TAG = "SmartAssistWizzi"
    private const val CACHE_FILE = "wizzi_cache.json"
    private const val PREFS_PROGRESS = "smart_assist_series_progress"
    private const val KEY_LAST_SERIES_ID = "__last_series_id__"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val syncMutex = Mutex()

    @Volatile
    private var snapshot: CatalogSnapshot? = null

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            val loaded = loadDiskCache(appCtx)
            val file = File(appCtx.filesDir, CACHE_FILE)
            val stale = !file.exists() || (System.currentTimeMillis() - file.lastModified()) > CACHE_TTL_MS
            if (loaded == null || stale) {
                syncFromServerBlocking(appCtx)
            }
        }
    }

    suspend fun getSnapshot(context: Context): CatalogSnapshot = withContext(Dispatchers.IO) {
        snapshot?.let { return@withContext it }
        loadDiskCache(context)?.let { return@withContext it }
        syncMutex.withLock {
            snapshot?.let { return@withLock it }
            syncFromServerBlocking(context)
            snapshot ?: emptySnapshot()
        }
    }

    suspend fun refreshNow(context: Context): CatalogSnapshot = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            syncFromServerBlocking(context)
            MovieCatalog.invalidateExtraMerge()
            snapshot ?: loadDiskCache(context) ?: emptySnapshot()
        }
    }

    fun getCachedVodExtras(context: Context): List<VodExtra> {
        snapshot?.let { return it.vodExtras }
        return loadDiskCache(context)?.vodExtras.orEmpty()
    }

    private val beinSpRegex = Regex("\\bbein sp\\b", RegexOption.IGNORE_CASE)
    private val chQualityRegex = Regex("\\b(4k|fhd|hd|sd)\\b", RegexOption.IGNORE_CASE)
    private val chNewsPrefixRegex = Regex("^news\\s*\\|\\s*(?:ar|en):\\s*", RegexOption.IGNORE_CASE)
    private val chTagPrefixRegex = Regex("^(?:kid|ar):\\s*", RegexOption.IGNORE_CASE)
    private val chSpaceRegex = Regex("\\s+")

    suspend fun findLiveChannel(
        context: Context,
        query: String,
        prefer4k: Boolean = true,
        preferEpg: Boolean = false
    ): LiveChannel? {
        val data = getSnapshot(context)
        if (data.liveChannels.isEmpty()) return null
        val qPrep = TextNorm.prepare(query)
        if (qPrep.norm.isEmpty()) return null
        val qNorm = qPrep.norm

        val wantsEuroPrefix = qNorm.contains("french") || qNorm.contains("fr ") || qNorm.contains("france") ||
            qNorm.contains("spanish") || qNorm.contains("espan") || qNorm.contains("la liga") ||
            qNorm.contains("italian") || qNorm.contains("dazn") || qNorm.contains("sky sport") ||
            qNorm.contains("usa") || qNorm.contains("fox")

        var best: LiveChannel? = null
        var bestScore = 0.0

        for (ch in data.liveChannels) {
            val cleanName = stripChannelTags(ch.name)
            val expandedName = if (cleanName.contains("bein sp ", ignoreCase = true)) {
                cleanName.replace(beinSpRegex, "bein sports")
            } else {
                cleanName
            }
            val s1 = TextNorm.scorePrepared(qPrep, TextNorm.prepare(ch.name, expandAliases = false))
            val s2 = if (expandedName != ch.name) {
                TextNorm.scorePrepared(qPrep, TextNorm.prepare(expandedName, expandAliases = false))
            } else 0.0
            val baseScore = maxOf(s1, s2)
            if (baseScore <= 0.0) continue

            var score = baseScore
            val lowName = ch.name.lowercase().trim()
            val isForeignPrefixed = lowName.startsWith("fr:") || lowName.startsWith("es:") ||
                lowName.startsWith("it:") || lowName.startsWith("us:")

            if (isForeignPrefixed && !wantsEuroPrefix) {
                score -= 60.0
            }
            if (preferEpg) {
                score += if (ch.hasEpg) 10.0 else -5.0
            }
            if (prefer4k) {
                score += if (ch.is4k) 15.0 else 0.0
                if (lowName.startsWith("bein sp ")) score -= 5.0
            } else {
                score += if (ch.is4k) -15.0 else 15.0
                if (lowName.startsWith("bein sp ")) score += 5.0
            }
            if (lowName.contains("backup")) score -= 4.0

            if (score > bestScore) {
                bestScore = score
                best = ch
            }
        }
        return best
    }

    private fun stripChannelTags(name: String): String {
        return name
            .replace(chQualityRegex, " ")
            .replace(chNewsPrefixRegex, "")
            .replace(chTagPrefixRegex, "")
            .replace(chSpaceRegex, " ")
            .trim()
    }

    suspend fun findSeries(context: Context, query: String): SeriesEntry? {
        val data = getSnapshot(context)
        if (data.series.isEmpty()) return null
        val qPrep = TextNorm.prepare(query)
        if (qPrep.norm.isEmpty()) return null
        var best: SeriesEntry? = null
        var bestScore = 0.0
        for (s in data.series) {
            val score = TextNorm.scorePrepared(
                qPrep,
                TextNorm.prepare(s.name, stripCandidateYear = true, expandAliases = false)
            )
            if (score > bestScore) {
                bestScore = score
                best = s
            }
        }
        return if (bestScore >= 3.5) best else null
    }

    suspend fun pickSeriesLocal(
        context: Context,
        criteria: String,
        count: Int
    ): List<SeriesEntry> {
        val data = getSnapshot(context)
        if (data.series.isEmpty()) return emptyList()
        val filtered = filterSeriesByCriteria(data.series, criteria)
        val pool = if (filtered.isNotEmpty()) filtered else data.series
        return pool.shuffled().take(count.coerceIn(1, 5))
    }

    suspend fun buildSeriesPromptSlice(
        context: Context,
        criteria: String,
        maxItems: Int = 140
    ): String {
        val data = getSnapshot(context)
        if (data.series.isEmpty()) return ""
        val filtered = filterSeriesByCriteria(data.series, criteria)
        val pool = if (filtered.size >= 8) filtered else data.series
        val sampled = if (pool.size <= maxItems) pool else pool.shuffled().take(maxItems)
        return sampled.joinToString("\n") { s ->
            val shortPlot = s.plot.replace('\n', ' ').trim().take(75)
            if (shortPlot.isNotEmpty()) "${s.id}|${s.name}|${s.categoryName}|$shortPlot"
            else "${s.id}|${s.name}|${s.categoryName}"
        }
    }

    suspend fun browseWizzi(
        context: Context,
        target: String,
        query: String
    ): Pair<String, List<String>> {
        val data = getSnapshot(context)
        val norm = TextNorm.normalize(query)

        return when (target.lowercase()) {
            "series" -> {
                val filtered = filterSeriesByCriteria(data.series, query)
                if (filtered.isEmpty() || norm.isEmpty()) {
                    val catSummary = data.seriesCategories.joinToString("\n") { (_, cname) ->
                        val cnt = data.series.count { it.categoryName == cname }
                        "• $cname ($cnt)"
                    }
                    "Series Categories (${data.series.size} total)" to catSummary.lines()
                } else {
                    val sample = filtered.take(8).map { "• ${it.name} [${it.categoryName}]" }
                    "Series (${filtered.size} matches)" to sample
                }
            }

            "movies" -> {
                val movies = MovieCatalog.getMovies(context)
                val year = TextNorm.extractYear(query)
                val filtered = if (year != null) {
                    movies.filter { it.name.contains(year) || it.category.contains(year) }
                } else if (norm.isNotEmpty()) {
                    movies.filter {
                        TextNorm.normalize(it.category).contains(norm) ||
                            TextNorm.normalize(it.name).contains(norm)
                    }
                } else emptyList()
                val sample = (if (filtered.isNotEmpty()) filtered else movies.shuffled()).take(8)
                    .map { "• ${it.name} [${it.category}]" }
                "Wizzi Movies (${movies.size} total)" to sample
            }

            else -> {
                val matchedChannels = if (norm.isEmpty()) {
                    emptyList()
                } else {
                    data.liveChannels.filter { ch ->
                        val cn = TextNorm.normalize(ch.categoryName)
                        val nm = TextNorm.normalize(ch.name)
                        norm.split(' ').any { tok -> tok.length >= 2 && (cn.contains(tok) || nm.contains(tok)) }
                    }
                }
                if (matchedChannels.isEmpty()) {
                    val catLines = data.liveCategories.map { (_, cname) ->
                        val cnt = data.liveChannels.count { it.categoryName == cname }
                        "• $cname ($cnt)"
                    }
                    "Live TV Categories (${data.liveChannels.size} channels)" to catLines
                } else {
                    val sample = matchedChannels.take(10).map { ch ->
                        val epgMark = if (ch.hasEpg) " [EPG]" else ""
                        "• ${ch.name}$epgMark"
                    }
                    "Live Channels (${matchedChannels.size} matches)" to sample
                }
            }
        }
    }

    private fun filterSeriesByCriteria(all: List<SeriesEntry>, criteria: String): List<SeriesEntry> {
        val norm = TextNorm.normalize(criteria)
        if (norm.isEmpty()) return emptyList()
        val year = TextNorm.extractYear(norm)

        val catHits = all.filter { s ->
            val catNorm = TextNorm.normalize(s.categoryName)
            when {
                norm.contains("ramadan") || norm.contains("رمضان") -> catNorm.contains("رمضان")
                norm.contains("turk") || norm.contains("ترك") -> catNorm.contains("ترك")
                norm.contains("cartoon") || norm.contains("anime") || norm.contains("kids") ||
                    norm.contains("رسوم") || norm.contains("انمي") || norm.contains("اطفال") -> catNorm.contains("رسوم")
                norm.contains("arab") || norm.contains("عرب") -> catNorm.contains("عرب") || catNorm.contains("رمضان")
                norm.contains("foreign") || norm.contains("english") || norm.contains("american") ||
                    norm.contains("اجنب") || norm.contains("امريك") -> catNorm.contains("اجنب")
                else -> false
            }
        }

        val pool = if (catHits.isNotEmpty()) catHits else all
        if (year != null) {
            val yearHits = pool.filter { it.year.contains(year) || it.name.contains(year) || it.categoryName.contains(year) }
            if (yearHits.isNotEmpty()) return yearHits
        }
        if (catHits.isNotEmpty()) return catHits

        val qTokens = norm.split(' ').filter { it.length >= 3 }
        if (qTokens.isEmpty()) return emptyList()
        return all.filter { s ->
            val blob = TextNorm.normalize("${s.name} ${s.categoryName} ${s.plot}")
            qTokens.any { blob.contains(it) }
        }
    }

    fun saveProgress(
        context: Context,
        seriesId: String,
        seriesName: String,
        season: Int,
        episodeNum: Int,
        episodeId: String,
        ext: String
    ) {
        val obj = JSONObject().apply {
            put("seriesId", seriesId)
            put("seriesName", seriesName)
            put("season", season)
            put("episodeNum", episodeNum)
            put("episodeId", episodeId)
            put("ext", ext)
        }
        context.getSharedPreferences(PREFS_PROGRESS, Context.MODE_PRIVATE)
            .edit()
            .putString("s_$seriesId", obj.toString())
            .putString(KEY_LAST_SERIES_ID, seriesId)
            .apply()
    }

    fun getProgress(context: Context, seriesId: String): SeriesProgress? {
        val raw = context.getSharedPreferences(PREFS_PROGRESS, Context.MODE_PRIVATE)
            .getString("s_$seriesId", null) ?: return null
        return parseProgress(raw)
    }

    fun getLastWatchedSeries(context: Context): SeriesProgress? {
        val prefs = context.getSharedPreferences(PREFS_PROGRESS, Context.MODE_PRIVATE)
        val lastId = prefs.getString(KEY_LAST_SERIES_ID, null) ?: return null
        val raw = prefs.getString("s_$lastId", null) ?: return null
        return parseProgress(raw)
    }

    private fun parseProgress(raw: String): SeriesProgress? {
        return try {
            val o = JSONObject(raw)
            SeriesProgress(
                seriesId = o.optString("seriesId", ""),
                seriesName = o.optString("seriesName", ""),
                season = o.optInt("season", 1),
                episodeNum = o.optInt("episodeNum", 1),
                episodeId = o.optString("episodeId", ""),
                ext = o.optString("ext", "mp4")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun syncFromServerBlocking(context: Context): Boolean {
        val creds = ConfigStore.getIptvCredentials(context) ?: return false
        return try {
            val u = URLEncoder.encode(creds.username, "UTF-8")
            val p = URLEncoder.encode(creds.password, "UTF-8")
            val base = "${creds.server.trimEnd('/')}/player_api.php?username=$u&password=$p"

            val liveCatsJson = fetchArray("$base&action=get_live_categories") ?: JSONArray()
            val liveStreamsJson = fetchArray("$base&action=get_live_streams") ?: JSONArray()
            val seriesCatsJson = fetchArray("$base&action=get_series_categories") ?: JSONArray()
            val seriesJson = fetchArray("$base&action=get_series") ?: JSONArray()
            val vodCatsJson = fetchArray("$base&action=get_vod_categories") ?: JSONArray()
            val vodStreamsJson = fetchArray("$base&action=get_vod_streams") ?: JSONArray()

            val liveCatMap = LinkedHashMap<String, String>()
            val liveCategories = ArrayList<Pair<String, String>>(liveCatsJson.length())
            for (i in 0 until liveCatsJson.length()) {
                val obj = liveCatsJson.optJSONObject(i) ?: continue
                val id = obj.optString("category_id", "").trim()
                val name = obj.optString("category_name", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    liveCatMap[id] = name
                    liveCategories.add(id to name)
                }
            }

            val liveChannels = ArrayList<LiveChannel>(liveStreamsJson.length())
            for (i in 0 until liveStreamsJson.length()) {
                val obj = liveStreamsJson.optJSONObject(i) ?: continue
                val id = obj.opt("stream_id")?.toString()?.trim().orEmpty()
                val name = obj.optString("name", "").trim()
                val catId = obj.optString("category_id", "").trim()
                val epgId = obj.optString("epg_channel_id", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    liveChannels.add(
                        LiveChannel(
                            id = id,
                            name = name,
                            categoryId = catId,
                            categoryName = liveCatMap[catId] ?: "",
                            hasEpg = epgId.isNotEmpty() && epgId != "null",
                            is4k = name.contains("4K", ignoreCase = true) ||
                                (liveCatMap[catId]?.contains("4K", ignoreCase = true) == true)
                        )
                    )
                }
            }

            val seriesCatMap = LinkedHashMap<String, String>()
            val seriesCategories = ArrayList<Pair<String, String>>(seriesCatsJson.length())
            for (i in 0 until seriesCatsJson.length()) {
                val obj = seriesCatsJson.optJSONObject(i) ?: continue
                val id = obj.optString("category_id", "").trim()
                val name = obj.optString("category_name", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    seriesCatMap[id] = name
                    seriesCategories.add(id to name)
                }
            }

            val seriesList = ArrayList<SeriesEntry>(seriesJson.length())
            for (i in 0 until seriesJson.length()) {
                val obj = seriesJson.optJSONObject(i) ?: continue
                val id = obj.opt("series_id")?.toString()?.trim().orEmpty()
                val name = obj.optString("name", "").trim()
                val catId = obj.optString("category_id", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    val plotRaw = obj.optString("plot", "")
                    val plot = if (plotRaw == "null") "" else plotRaw.take(120)
                    seriesList.add(
                        SeriesEntry(
                            id = id,
                            name = name,
                            categoryId = catId,
                            categoryName = seriesCatMap[catId] ?: "",
                            year = obj.optString("year", "").let { if (it == "null") "" else it },
                            plot = plot,
                            rating = obj.optString("rating", "0")
                        )
                    )
                }
            }

            val vodCatMap = HashMap<String, String>()
            for (i in 0 until vodCatsJson.length()) {
                val obj = vodCatsJson.optJSONObject(i) ?: continue
                vodCatMap[obj.optString("category_id", "")] = obj.optString("category_name", "")
            }

            val vodExtras = ArrayList<VodExtra>(vodStreamsJson.length())
            for (i in 0 until vodStreamsJson.length()) {
                val obj = vodStreamsJson.optJSONObject(i) ?: continue
                val id = obj.opt("stream_id")?.toString()?.trim().orEmpty()
                val name = obj.optString("name", "").trim()
                val catId = obj.optString("category_id", "").trim()
                val ext = obj.optString("container_extension", "mp4").trim().ifEmpty { "mp4" }
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    vodExtras.add(VodExtra(id, name, vodCatMap[catId] ?: "", ext))
                }
            }

            val fresh = CatalogSnapshot(liveChannels, liveCategories, seriesList, seriesCategories, vodExtras)
            snapshot = fresh
            saveDiskCache(context, fresh)
            Log.i(
                TAG,
                "Synced Wizzi catalog: live=${liveChannels.size}, series=${seriesList.size}, vod=${vodExtras.size}"
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "Wizzi sync failed: ${e.message}")
            false
        }
    }

    private fun fetchArray(url: String): JSONArray? {
        val req = Request.Builder().url(url).get().build()
        return XtreamClient.sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val body = resp.body?.string().orEmpty().trim()
            if (!body.startsWith("[")) null else JSONArray(body)
        }
    }

    private fun saveDiskCache(context: Context, data: CatalogSnapshot) {
        try {
            val root = JSONObject().apply {
                put("liveCats", JSONArray().apply {
                    data.liveCategories.forEach { (id, name) ->
                        put(JSONObject().put("id", id).put("n", name))
                    }
                })
                put("live", JSONArray().apply {
                    data.liveChannels.forEach { ch ->
                        put(JSONObject().apply {
                            put("id", ch.id)
                            put("n", ch.name)
                            put("cid", ch.categoryId)
                            put("cn", ch.categoryName)
                            put("epg", ch.hasEpg)
                            put("k4", ch.is4k)
                        })
                    }
                })
                put("seriesCats", JSONArray().apply {
                    data.seriesCategories.forEach { (id, name) ->
                        put(JSONObject().put("id", id).put("n", name))
                    }
                })
                put("series", JSONArray().apply {
                    data.series.forEach { s ->
                        put(JSONObject().apply {
                            put("id", s.id)
                            put("n", s.name)
                            put("cid", s.categoryId)
                            put("cn", s.categoryName)
                            put("y", s.year)
                            put("p", s.plot)
                            put("r", s.rating)
                        })
                    }
                })
                put("vod", JSONArray().apply {
                    data.vodExtras.forEach { v ->
                        put(JSONObject().apply {
                            put("id", v.id)
                            put("n", v.name)
                            put("cn", v.categoryName)
                            put("ext", v.ext)
                        })
                    }
                })
            }
            File(context.filesDir, CACHE_FILE).writeText(root.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Cache save failed: ${e.message}")
        }
    }

    private fun loadDiskCache(context: Context): CatalogSnapshot? {
        return try {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.exists()) return null
            val root = JSONObject(file.readText())

            val liveCats = ArrayList<Pair<String, String>>()
            val lcArr = root.optJSONArray("liveCats") ?: JSONArray()
            for (i in 0 until lcArr.length()) {
                val o = lcArr.optJSONObject(i) ?: continue
                liveCats.add(o.optString("id") to o.optString("n"))
            }

            val live = ArrayList<LiveChannel>()
            val lArr = root.optJSONArray("live") ?: JSONArray()
            for (i in 0 until lArr.length()) {
                val o = lArr.optJSONObject(i) ?: continue
                live.add(
                    LiveChannel(
                        id = o.optString("id"),
                        name = o.optString("n"),
                        categoryId = o.optString("cid"),
                        categoryName = o.optString("cn"),
                        hasEpg = o.optBoolean("epg", false),
                        is4k = o.optBoolean("k4", false)
                    )
                )
            }

            val serCats = ArrayList<Pair<String, String>>()
            val scArr = root.optJSONArray("seriesCats") ?: JSONArray()
            for (i in 0 until scArr.length()) {
                val o = scArr.optJSONObject(i) ?: continue
                serCats.add(o.optString("id") to o.optString("n"))
            }

            val series = ArrayList<SeriesEntry>()
            val sArr = root.optJSONArray("series") ?: JSONArray()
            for (i in 0 until sArr.length()) {
                val o = sArr.optJSONObject(i) ?: continue
                series.add(
                    SeriesEntry(
                        id = o.optString("id"),
                        name = o.optString("n"),
                        categoryId = o.optString("cid"),
                        categoryName = o.optString("cn"),
                        year = o.optString("y"),
                        plot = o.optString("p"),
                        rating = o.optString("r")
                    )
                )
            }

            val vod = ArrayList<VodExtra>()
            val vArr = root.optJSONArray("vod") ?: JSONArray()
            for (i in 0 until vArr.length()) {
                val o = vArr.optJSONObject(i) ?: continue
                vod.add(
                    VodExtra(
                        id = o.optString("id"),
                        name = o.optString("n"),
                        categoryName = o.optString("cn"),
                        ext = o.optString("ext", "mp4")
                    )
                )
            }

            CatalogSnapshot(live, liveCats, series, serCats, vod).also { snapshot = it }
        } catch (_: Exception) {
            null
        }
    }

    private fun emptySnapshot() = CatalogSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
}
