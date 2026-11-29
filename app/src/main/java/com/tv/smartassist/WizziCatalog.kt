package com.tv.smartassist

import android.content.Context
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Dynamic catalog manager for Wizzi IPTV (`wizzitv.ly`).
 * - Live TV, Series and VOD extras are each fetched, parsed (streaming) and cached on their own
 *   (`wizzi_live.json`, `wizzi_series.json`, `wizzi_vod.json`), so one timeout never throws the rest away.
 * - Kept compact in memory (no plots, interned ids, packed poster URLs) and dropped on onTrimMemory;
 *   it reloads from the disk cache when needed.
 */
object WizziCatalog {

    data class LiveChannel(
        val id: String,
        val name: String,
        val categoryId: String,
        val categoryName: String,
        val hasEpg: Boolean,
        val is4k: Boolean,
        val icon: String = ""
    )

    data class SeriesEntry(
        val id: String,
        val name: String,
        val categoryId: String,
        val categoryName: String,
        val year: String,
        val plot: String,
        val rating: String,
        val cover: String = ""
    )

    data class VodExtra(
        val id: String,
        val name: String,
        val categoryName: String,
        val ext: String,
        val icon: String = "",
        val rating: String = ""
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
    private const val FILE_LIVE = "wizzi_live.json"
    private const val FILE_SERIES = "wizzi_series.json"
    private const val FILE_VOD = "wizzi_vod.json"
    private const val LEGACY_CACHE_FILE = "wizzi_cache.json"
    private const val PREFS_PROGRESS = "smart_assist_series_progress"
    private const val KEY_LAST_SERIES_ID = "__last_series_id__"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val syncMutex = Mutex()
    private val stateLock = Any()

    @Volatile
    private var snapshot: CatalogSnapshot? = null

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            loadDiskCache(appCtx)
            for (section in listOf(FILE_LIVE, FILE_SERIES, FILE_VOD)) {
                val f = File(appCtx.filesDir, section)
                val stale = !f.exists() || (System.currentTimeMillis() - f.lastModified()) > CACHE_TTL_MS
                if (stale) syncSection(appCtx, section)
            }
        }
    }

    /** Drops the in-memory catalog (onTrimMemory); the disk cache reloads it on next use. */
    fun trim() {
        synchronized(stateLock) { snapshot = null }
    }

    suspend fun getSnapshot(context: Context): CatalogSnapshot = withContext(Dispatchers.IO) {
        snapshot?.let { return@withContext it }
        loadDiskCache(context)?.let { return@withContext it }
        syncMutex.withLock {
            snapshot?.let { return@withLock it }
            syncAllBlocking(context)
            snapshot ?: emptySnapshot()
        }
    }

    suspend fun refreshNow(context: Context): CatalogSnapshot = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            syncAllBlocking(context)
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
        return pool.shuffled().take(count.coerceIn(1, 6))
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
        return sampled.joinToString("\n") { s -> "${s.id}|${s.name}|${s.categoryName}" }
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
                    val catSummary = data.seriesCategories.map { (_, cname) ->
                        val cnt = data.series.count { it.categoryName == cname }
                        "• $cname ($cnt)"
                    }
                    Lang.str(context, R.string.browse_series_cats, data.series.size) to catSummary
                } else {
                    val sample = filtered.take(8).map { "• ${it.name} [${it.categoryName}]" }
                    Lang.str(context, R.string.browse_series_matches, filtered.size) to sample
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
                Lang.str(context, R.string.browse_movies_title, movies.size) to sample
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
                    Lang.str(context, R.string.browse_live_cats, data.liveChannels.size) to catLines
                } else {
                    val sample = matchedChannels.take(10).map { ch ->
                        val epgMark = if (ch.hasEpg) " [EPG]" else ""
                        "• ${ch.name}$epgMark"
                    }
                    Lang.str(context, R.string.browse_live_matches, matchedChannels.size) to sample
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
            val blob = TextNorm.normalize("${s.name} ${s.categoryName}")
            qTokens.any { blob.contains(it) }
        }
    }

    // ---- last watched (backed by WatchStore, with legacy SharedPreferences fallback) ----

    fun getProgress(context: Context, seriesId: String): SeriesProgress? {
        WatchStore.lastForSeries(context, seriesId)?.let { return it.toProgress() }
        val raw = context.getSharedPreferences(PREFS_PROGRESS, Context.MODE_PRIVATE)
            .getString("s_$seriesId", null) ?: return null
        return parseLegacyProgress(raw)
    }

    fun getLastWatchedSeries(context: Context): SeriesProgress? {
        WatchStore.lastEpisode(context)?.let { return it.toProgress() }
        val prefs = context.getSharedPreferences(PREFS_PROGRESS, Context.MODE_PRIVATE)
        val lastId = prefs.getString(KEY_LAST_SERIES_ID, null) ?: return null
        val raw = prefs.getString("s_$lastId", null) ?: return null
        return parseLegacyProgress(raw)
    }

    private fun WatchStore.Entry.toProgress() = SeriesProgress(seriesId, seriesName, season, episode, itemId, ext)

    private fun parseLegacyProgress(raw: String): SeriesProgress? {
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

    // ---- sync (per section) ----

    private fun syncAllBlocking(context: Context) {
        for (section in listOf(FILE_LIVE, FILE_SERIES, FILE_VOD)) syncSection(context, section)
    }

    private fun apiBase(context: Context): String? {
        val creds = ConfigStore.getIptvCredentials(context) ?: return null
        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        return "${creds.server.trimEnd('/')}/player_api.php?username=$u&password=$p"
    }

    private fun syncSection(context: Context, section: String): Boolean {
        val base = apiBase(context) ?: return false
        return try {
            when (section) {
                FILE_LIVE -> syncLive(context, base)
                FILE_SERIES -> syncSeries(context, base)
                else -> syncVod(context, base)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Wizzi $section sync failed: ${Redact.text(e.message)}")
            false
        }
    }

    private fun fetchCategories(base: String, action: String): Pair<List<Pair<String, String>>, Map<String, String>>? {
        val cats = ArrayList<Pair<String, String>>()
        val map = HashMap<String, String>()
        val ok = streamArray(XtreamClient.catalogClient, "$base&action=$action", setOf("category_id", "category_name")) { o ->
            val id = o["category_id"].orEmpty().trim().intern()
            val name = o["category_name"].orEmpty().trim()
            if (id.isNotEmpty() && name.isNotEmpty()) {
                cats.add(id to name)
                map[id] = name
            }
        }
        return if (ok) cats to map else null
    }

    private fun syncLive(context: Context, base: String): Boolean {
        val (cats, catMap) = fetchCategories(base, "get_live_categories") ?: return false
        val list = ArrayList<LiveChannel>(4096)
        val ok = streamArray(
            XtreamClient.bigCatalogClient, "$base&action=get_live_streams",
            setOf("stream_id", "name", "category_id", "epg_channel_id", "stream_icon")
        ) { o ->
            val id = o["stream_id"].orEmpty().trim()
            val name = o["name"].orEmpty().trim()
            if (id.isEmpty() || name.isEmpty()) return@streamArray
            val catId = o["category_id"].orEmpty().trim().intern()
            val epgId = o["epg_channel_id"].orEmpty().trim()
            val catName = catMap[catId].orEmpty()
            list.add(
                LiveChannel(
                    id = id, name = name, categoryId = catId, categoryName = catName,
                    hasEpg = epgId.isNotEmpty() && epgId != "null",
                    is4k = name.contains("4K", ignoreCase = true) || catName.contains("4K", ignoreCase = true),
                    icon = Posters.pack(o["stream_icon"])
                )
            )
        }
        if (!ok) return false
        writeSection(context, FILE_LIVE, cats) { w ->
            list.forEach { ch ->
                w.beginObject()
                w.name("id").value(ch.id); w.name("n").value(ch.name)
                w.name("cid").value(ch.categoryId); w.name("epg").value(ch.hasEpg)
                w.name("k4").value(ch.is4k)
                if (ch.icon.isNotEmpty()) w.name("i").value(ch.icon)
                w.endObject()
            }
        }
        synchronized(stateLock) {
            val cur = snapshot ?: emptySnapshot()
            snapshot = cur.copy(liveChannels = list, liveCategories = cats)
        }
        Log.i(TAG, "Synced live: ${list.size} channels")
        return true
    }

    private fun syncSeries(context: Context, base: String): Boolean {
        val (cats, catMap) = fetchCategories(base, "get_series_categories") ?: return false
        val list = ArrayList<SeriesEntry>(4096)
        val ok = streamArray(
            XtreamClient.bigCatalogClient, "$base&action=get_series",
            setOf("series_id", "name", "category_id", "year", "releaseDate", "rating", "cover")
        ) { o ->
            val id = o["series_id"].orEmpty().trim()
            val name = o["name"].orEmpty().trim()
            if (id.isEmpty() || name.isEmpty()) return@streamArray
            val catId = o["category_id"].orEmpty().trim().intern()
            val year = (o["year"]?.takeIf { it.isNotBlank() && it != "null" } ?: o["releaseDate"].orEmpty()).take(4)
            list.add(
                SeriesEntry(
                    id = id, name = name, categoryId = catId, categoryName = catMap[catId].orEmpty(),
                    year = year.takeIf { it != "null" }.orEmpty(), plot = "",
                    rating = cleanRating(o["rating"]), cover = Posters.pack(o["cover"])
                )
            )
        }
        if (!ok) return false
        writeSection(context, FILE_SERIES, cats) { w ->
            list.forEach { s ->
                w.beginObject()
                w.name("id").value(s.id); w.name("n").value(s.name); w.name("cid").value(s.categoryId)
                w.name("y").value(s.year); w.name("r").value(s.rating)
                if (s.cover.isNotEmpty()) w.name("i").value(s.cover)
                w.endObject()
            }
        }
        synchronized(stateLock) {
            val cur = snapshot ?: emptySnapshot()
            snapshot = cur.copy(series = list, seriesCategories = cats)
        }
        Log.i(TAG, "Synced series: ${list.size}")
        return true
    }

    private fun syncVod(context: Context, base: String): Boolean {
        val (cats, catMap) = fetchCategories(base, "get_vod_categories") ?: return false
        val list = ArrayList<VodExtra>(8192)
        val ok = streamArray(
            XtreamClient.bigCatalogClient, "$base&action=get_vod_streams",
            setOf("stream_id", "name", "category_id", "container_extension", "stream_icon", "rating")
        ) { o ->
            val id = o["stream_id"].orEmpty().trim()
            val name = o["name"].orEmpty().trim()
            if (id.isEmpty() || name.isEmpty()) return@streamArray
            val catId = o["category_id"].orEmpty().trim()
            val ext = (o["container_extension"] ?: "mp4").trim().ifEmpty { "mp4" }.intern()
            list.add(VodExtra(id, name, catMap[catId].orEmpty(), ext, Posters.pack(o["stream_icon"]), cleanRating(o["rating"])))
        }
        if (!ok) return false
        writeSection(context, FILE_VOD, cats) { w ->
            list.forEach { v ->
                w.beginObject()
                w.name("id").value(v.id); w.name("n").value(v.name); w.name("cn").value(v.categoryName)
                w.name("x").value(v.ext); w.name("r").value(v.rating)
                if (v.icon.isNotEmpty()) w.name("i").value(v.icon)
                w.endObject()
            }
        }
        synchronized(stateLock) {
            val cur = snapshot ?: emptySnapshot()
            snapshot = cur.copy(vodExtras = list)
        }
        MovieCatalog.invalidateExtraMerge()
        Log.i(TAG, "Synced vod: ${list.size}")
        return true
    }

    private fun cleanRating(raw: String?): String {
        val r = raw?.trim().orEmpty()
        return if (r.isEmpty() || r == "null" || r == "0" || r == "0.0" || r == "0.00") "" else r.take(4)
    }

    /**
     * Streams a JSON array of flat objects, keeping only [wanted] keys as strings. Returns false on any
     * HTTP / format error (nothing is partially applied by callers in that case).
     */
    private fun streamArray(
        client: OkHttpClient,
        url: String,
        wanted: Set<String>,
        onItem: (Map<String, String>) -> Unit
    ): Boolean {
        val req = Request.Builder().url(url).get().build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "HTTP ${resp.code} for ${Redact.url(url)}")
                return@use false
            }
            val body = resp.body ?: return@use false
            JsonReader(body.charStream().buffered(64 * 1024)).use { r ->
                if (r.peek() != JsonToken.BEGIN_ARRAY) return@use false
                r.beginArray()
                while (r.hasNext()) {
                    if (r.peek() != JsonToken.BEGIN_OBJECT) {
                        r.skipValue()
                        continue
                    }
                    val m = HashMap<String, String>(8)
                    r.beginObject()
                    while (r.hasNext()) {
                        val key = r.nextName()
                        if (key in wanted) {
                            when (r.peek()) {
                                JsonToken.STRING, JsonToken.NUMBER -> m[key] = r.nextString()
                                JsonToken.BOOLEAN -> m[key] = r.nextBoolean().toString()
                                JsonToken.NULL -> r.nextNull()
                                else -> r.skipValue()
                            }
                        } else {
                            r.skipValue()
                        }
                    }
                    r.endObject()
                    onItem(m)
                }
                r.endArray()
                true
            }
        }
    }

    private fun writeSection(
        context: Context,
        fileName: String,
        cats: List<Pair<String, String>>,
        items: (JsonWriter) -> Unit
    ) {
        try {
            val tmp = File(context.filesDir, "$fileName.tmp")
            JsonWriter(tmp.bufferedWriter(Charsets.UTF_8)).use { w ->
                w.beginObject()
                w.name("cats").beginArray()
                cats.forEach { (id, n) -> w.beginObject().name("id").value(id).name("n").value(n).endObject() }
                w.endArray()
                w.name("items").beginArray()
                items(w)
                w.endArray()
                w.endObject()
            }
            val dest = File(context.filesDir, fileName)
            if (!tmp.renameTo(dest)) {
                dest.delete()
                tmp.renameTo(dest)
            }
            File(context.filesDir, LEGACY_CACHE_FILE).delete()
        } catch (e: Exception) {
            Log.w(TAG, "Cache save failed ($fileName): ${Redact.text(e.message)}")
        }
    }

    // ---- disk cache ----

    private fun loadDiskCache(context: Context): CatalogSnapshot? {
        synchronized(stateLock) {
            snapshot?.let { return it }
            val liveFile = File(context.filesDir, FILE_LIVE)
            val seriesFile = File(context.filesDir, FILE_SERIES)
            val vodFile = File(context.filesDir, FILE_VOD)
            if (!liveFile.exists() && !seriesFile.exists() && !vodFile.exists()) return null

            var liveCats: List<Pair<String, String>> = emptyList()
            val catNames = HashMap<String, String>()
            val live = ArrayList<LiveChannel>()
            readSection(liveFile, { id, n -> liveCats = liveCats + (id to n); catNames[id] = n }) { o ->
                val cid = o["cid"].orEmpty().intern()
                val name = o["n"].orEmpty()
                live.add(
                    LiveChannel(
                        o["id"].orEmpty(), name, cid, catNames[cid].orEmpty(),
                        o["epg"] == "true", o["k4"] == "true", o["i"].orEmpty()
                    )
                )
            }

            val serCats = ArrayList<Pair<String, String>>()
            val serNames = HashMap<String, String>()
            val series = ArrayList<SeriesEntry>()
            readSection(seriesFile, { id, n -> serCats.add(id to n); serNames[id] = n }) { o ->
                val cid = o["cid"].orEmpty().intern()
                series.add(
                    SeriesEntry(
                        o["id"].orEmpty(), o["n"].orEmpty(), cid, serNames[cid].orEmpty(),
                        o["y"].orEmpty(), "", o["r"].orEmpty(), o["i"].orEmpty()
                    )
                )
            }

            val vod = ArrayList<VodExtra>()
            readSection(vodFile, { _, _ -> }) { o ->
                vod.add(VodExtra(o["id"].orEmpty(), o["n"].orEmpty(), o["cn"].orEmpty(), (o["x"] ?: "mp4").intern(), o["i"].orEmpty(), o["r"].orEmpty()))
            }

            val snap = CatalogSnapshot(live, liveCats, series, serCats, vod)
            snapshot = snap
            return snap
        }
    }

    private fun readSection(file: File, onCat: (String, String) -> Unit, onItem: (Map<String, String>) -> Unit) {
        if (!file.exists()) return
        try {
            JsonReader(file.bufferedReader(Charsets.UTF_8)).use { r ->
                r.beginObject()
                while (r.hasNext()) {
                    when (r.nextName()) {
                        "cats" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                var id = ""
                                var n = ""
                                r.beginObject()
                                while (r.hasNext()) {
                                    when (r.nextName()) {
                                        "id" -> id = r.nextString().intern()
                                        "n" -> n = r.nextString()
                                        else -> r.skipValue()
                                    }
                                }
                                r.endObject()
                                onCat(id, n)
                            }
                            r.endArray()
                        }
                        "items" -> {
                            r.beginArray()
                            while (r.hasNext()) {
                                val m = HashMap<String, String>(8)
                                r.beginObject()
                                while (r.hasNext()) {
                                    val k = r.nextName()
                                    when (r.peek()) {
                                        JsonToken.STRING, JsonToken.NUMBER -> m[k] = r.nextString()
                                        JsonToken.BOOLEAN -> m[k] = r.nextBoolean().toString()
                                        else -> r.skipValue()
                                    }
                                }
                                r.endObject()
                                onItem(m)
                            }
                            r.endArray()
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Cache read failed (${file.name}): ${e.message}")
        }
    }

    private fun emptySnapshot() = CatalogSnapshot(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
}
