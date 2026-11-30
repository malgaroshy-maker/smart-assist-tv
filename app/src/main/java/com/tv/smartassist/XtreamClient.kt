package com.tv.smartassist

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Resolves Xtream Codes stream URLs on Wizzi (`wizzitv.ly`) for VOD Movies, Live TV HLS channels,
 * Series episodes, and live EPG listings, launching playback inside IPTV Smarters (`PlayerActivity`)
 * with VLC fallback.
 */
object XtreamClient {

    data class EpisodeItem(
        val id: String,
        val season: Int,
        val episodeNum: Int,
        val title: String,
        val ext: String
    )

    private const val TAG = "SmartAssistXtream"
    private const val EXO_VIEW_ACTION = "com.google.android.exoplayer.demo.action.VIEW"
    private const val PKG_SMARTERS = "com.nst.iptvsmarterstvbox"
    private const val SMARTERS_PLAYER_ACTIVITY = "com.nst.iptvsmarterstvbox.view.demo.PlayerActivity"
    private const val PKG_VLC = "org.videolan.vlc"

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            return if (v4.isNotEmpty()) v4 else all
        }
    }

    val sharedHttpClient: OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()

    /** Small lists (categories): 12 s. */
    val catalogClient: OkHttpClient = sharedHttpClient.newBuilder()
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()

    /** Big VOD / series / live lists: 20 s timeout (A3). */
    val bigCatalogClient: OkHttpClient = sharedHttpClient.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    val posterClient: OkHttpClient = sharedHttpClient.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private val probeClient: OkHttpClient = sharedHttpClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    suspend fun resolveAndPlay(
        context: Context,
        movie: MovieCatalog.MovieEntry,
        resumeMs: Long = 0L
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult(context)

        val ext = movie.ext.ifBlank {
            fetchVodExtension(creds.server, creds.username, creds.password, movie.id)
        }
        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        val streamUrl = "${creds.server.trimEnd('/')}/movie/$u/$p/${movie.id}.$ext"

        if (!movie.verified && !isStreamReachable(streamUrl)) {
            Log.w(TAG, "Unverified Wizzi movie failed HEAD check: ${movie.name} (${Redact.url(streamUrl)})")
            return@withContext TvActionExecutor.ExecutionResult(
                success = false,
                statusLabel = Lang.str(context, R.string.stream_offline_status, movie.name),
                speakError = Lang.str(context, R.string.stream_offline_speak, movie.name)
            )
        }

        Log.i(TAG, "Launching movie '${movie.name}' (id=${movie.id}, ext=$ext, verified=${movie.verified})")
        launchBuiltInWithFallback(
            context = context,
            streamUrl = streamUrl,
            title = movie.name,
            subtitle = movie.category,
            ext = ext,
            mode = TvPlayerActivity.MODE_MOVIE,
            itemId = movie.id,
            resumeMs = resumeMs,
            watchKey = WatchStore.movieKey(movie.id),
            watchTemplate = WatchStore.Entry(
                WatchStore.movieKey(movie.id), "movie", movie.id, movie.name, "", "", 0, 0, ext,
                movie.poster, 0L, 0L, System.currentTimeMillis(), false
            )
        )
    }

    suspend fun playLiveChannel(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult(context)
        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        val liveUrl = "${creds.server.trimEnd('/')}/live/$u/$p/${channel.id}.ts"

        Log.i(TAG, "Launching Live channel '${channel.name}' (id=${channel.id}, 4k=${channel.is4k}, fmt=ts)")
        launchBuiltInWithFallback(
            context = context,
            streamUrl = liveUrl,
            title = channel.name,
            subtitle = channel.categoryName,
            ext = "ts",
            mode = TvPlayerActivity.MODE_LIVE,
            channelId = channel.id
        )
    }

    suspend fun playSeriesEpisode(
        context: Context,
        series: WizziCatalog.SeriesEntry,
        requestedSeason: Int?,
        requestedEpisode: Int?,
        forceNextEpisode: Boolean,
        latest: Boolean = false
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult(context)
        val episodes = fetchSeriesEpisodes(creds.server, creds.username, creds.password, series.id)
        if (episodes.isEmpty()) {
            return@withContext TvActionExecutor.ExecutionResult(
                success = false,
                statusLabel = Lang.str(context, R.string.no_episodes_status),
                speakError = Lang.str(context, R.string.no_episodes_speak, series.name)
            )
        }

        val lastEntry = WatchStore.lastForSeries(context, series.id)
        val legacyId = if (lastEntry == null) WizziCatalog.getProgress(context, series.id)?.episodeId else null
        val lastId = lastEntry?.itemId ?: legacyId
        val pick = EpisodePicker.pick(
            episodes = episodes.map { EpisodePicker.Ep(it.id, it.season, it.episodeNum) },
            lastEpisodeId = lastId,
            requestedSeason = requestedSeason,
            requestedEpisode = requestedEpisode,
            next = forceNextEpisode,
            latest = latest,
            watch = { WatchStore.watchPos(context, it) }
        )
        val target = episodes.first { it.id == pick.ep.id }
        launchEpisode(context, creds, series, target, pick.resumeMs)
    }

    /** All episodes of a series (sorted by season / number); used by the player's episode browser. */
    suspend fun fetchEpisodes(context: Context, seriesId: String): List<EpisodeItem> = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext emptyList()
        fetchSeriesEpisodes(creds.server, creds.username, creds.password, seriesId)
    }

    /** Plays one specific episode (episode browser, next / previous). Resumes an unfinished position. */
    suspend fun playEpisode(
        context: Context,
        series: WizziCatalog.SeriesEntry,
        episodeId: String,
        resumeMs: Long? = null
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult(context)
        val target = fetchSeriesEpisodes(creds.server, creds.username, creds.password, series.id)
            .firstOrNull { it.id == episodeId }
            ?: return@withContext TvActionExecutor.ExecutionResult(
                success = false,
                statusLabel = Lang.str(context, R.string.no_episodes_status),
                speakError = Lang.str(context, R.string.no_episodes_speak, series.name)
            )
        val w = WatchStore.watchPos(context, target.id)
        val resume = resumeMs ?: if (w != null && !w.finished && w.positionMs >= EpisodePicker.MIN_RESUME_MS) w.positionMs else 0L
        launchEpisode(context, creds, series, target, resume)
    }

    private fun launchEpisode(
        context: Context,
        creds: ConfigStore.IptvCredentials,
        series: WizziCatalog.SeriesEntry,
        target: EpisodeItem,
        resumeMs: Long
    ): TvActionExecutor.ExecutionResult {
        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        val streamUrl = "${creds.server.trimEnd('/')}/series/$u/$p/${target.id}.${target.ext}"
        val cleanTitle = TextNorm.stripYear(series.name)
        val epTag = "S${target.season.toString().padStart(2, '0')}E${target.episodeNum.toString().padStart(2, '0')}"
        val displayTitle = "$cleanTitle $epTag"

        Log.i(TAG, "Launching Series '$displayTitle' (epId=${target.id}, ext=${target.ext}, resume=${resumeMs}ms)")
        return launchBuiltInWithFallback(
            context = context,
            streamUrl = streamUrl,
            title = displayTitle,
            subtitle = series.categoryName,
            ext = target.ext,
            mode = TvPlayerActivity.MODE_SERIES,
            seriesId = series.id,
            itemId = target.id,
            resumeMs = resumeMs,
            watchKey = WatchStore.episodeKey(target.id),
            seriesName = series.name,
            season = target.season,
            episode = target.episodeNum,
            watchTemplate = WatchStore.Entry(
                WatchStore.episodeKey(target.id), "episode", target.id, displayTitle, series.id, series.name,
                target.season, target.episodeNum, target.ext, series.cover, 0L, 0L, System.currentTimeMillis(), false
            )
        )
    }

    data class SeriesInfo(
        val name: String,
        val seasons: Int,
        val episodes: Int,
        val plot: String,
        val rating: String,
        val seasonCounts: Map<Int, Int>
    )

    suspend fun fetchSeriesInfo(context: Context, series: WizziCatalog.SeriesEntry): SeriesInfo? =
        withContext(Dispatchers.IO) {
            val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext null
            try {
                val u = URLEncoder.encode(creds.username, "UTF-8")
                val p = URLEncoder.encode(creds.password, "UTF-8")
                val url = "${creds.server.trimEnd('/')}/player_api.php?username=$u&password=$p&action=get_series_info&series_id=${series.id}"
                val req = Request.Builder().url(url).get().build()
                catalogClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val root = JSONObject(resp.body?.string().orEmpty())
                    val info = root.optJSONObject("info")
                    val epsObj = root.optJSONObject("episodes")
                    val counts = java.util.TreeMap<Int, Int>()
                    var total = 0
                    if (epsObj != null) {
                        val keys = epsObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val n = epsObj.optJSONArray(k)?.length() ?: 0
                            if (n > 0) {
                                counts[k.toIntOrNull() ?: (counts.size + 1)] = n
                                total += n
                            }
                        }
                    }
                    val plot = info?.optString("plot", "").orEmpty().let { if (it == "null") "" else it.trim() }
                    val rating = info?.optString("rating", "").orEmpty().let { if (it == "null" || it == "0") "" else it }
                    SeriesInfo(series.name, counts.size, total, plot, rating, counts)
                }
            } catch (e: Exception) {
                Log.w(TAG, "series info failed: ${Redact.text(e.message)}")
                null
            }
        }

    suspend fun fetchShortEpg(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): EpgManager.GuideSummary = EpgManager.getChannelGuide(context, channel)

    suspend fun fetchWizziShortEpg(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): EpgManager.GuideSummary = withContext(Dispatchers.IO) {
        fun fail(body: String, spoken: String) = EpgManager.GuideSummary(
            false, channel.name, null, null, channel.name, body, spoken, ""
        )
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext EpgManager.GuideSummary(
            false, channel.name, null, null, Lang.str(context, R.string.iptv_missing_status), "",
            Lang.str(context, R.string.iptv_missing_speak), ""
        )
        if (!channel.hasEpg) {
            return@withContext fail(
                Lang.str(context, R.string.epg_none_provided_body, channel.name),
                Lang.str(context, R.string.epg_none_provided_spoken, channel.name)
            )
        }

        return@withContext try {
            val u = URLEncoder.encode(creds.username, "UTF-8")
            val p = URLEncoder.encode(creds.password, "UTF-8")
            val url = "${creds.server.trimEnd('/')}/player_api.php?username=$u&password=$p&action=get_short_epg&stream_id=${channel.id}&limit=4"
            val req = Request.Builder().url(url).get().build()
            sharedHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@use fail(
                        Lang.str(context, R.string.epg_failed_body, resp.code),
                        Lang.str(context, R.string.epg_failed_spoken, channel.name)
                    )
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val list = root.optJSONArray("epg_listings") ?: JSONArray()
                if (list.length() == 0) {
                    return@use fail(
                        Lang.str(context, R.string.epg_no_upcoming_body),
                        Lang.str(context, R.string.epg_no_upcoming_spoken, channel.name)
                    )
                }

                val nowSec = System.currentTimeMillis() / 1000L
                val entries = ArrayList<Triple<String, String, Pair<Long, Long>>>()
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val title = decodeB64(item.optString("title", "")).trim()
                    if (title.isEmpty()) continue
                    val startStr = item.optString("start", "").let { if (it.length >= 16) it.substring(11, 16) else it }
                    val stopStr = item.optString("stop", "").let { if (it.length >= 16) it.substring(11, 16) else it }
                    val startTs = item.optLong("start_timestamp", 0L)
                    val stopTs = item.optLong("stop_timestamp", 0L)
                    entries.add(Triple(title, "$startStr\u2013$stopStr", startTs to stopTs))
                }
                if (entries.isEmpty()) {
                    return@use fail(
                        Lang.str(context, R.string.epg_empty_body),
                        Lang.str(context, R.string.epg_empty_spoken, channel.name)
                    )
                }

                val curIdx = entries.indexOfFirst { (_, _, ts) ->
                    ts.first > 0L && nowSec in ts.first until ts.second
                }.let { if (it >= 0) it else 0 }

                val current = entries[curIdx]
                val next = entries.getOrNull(curIdx + 1)

                val bodyLines = ArrayList<String>(2)
                bodyLines.add(Lang.str(context, R.string.guide_now_line, current.second, current.first))
                if (next != null) {
                    bodyLines.add(Lang.str(context, R.string.guide_next_line, next.second, next.first))
                }
                val spoken = if (next != null) {
                    Lang.str(
                        context, R.string.guide_spoken_now_next, channel.name, current.first,
                        next.second.substringBefore('\u2013'), next.first
                    )
                } else {
                    Lang.str(context, R.string.guide_spoken_now, channel.name, current.first)
                }
                EpgManager.GuideSummary(
                    success = true,
                    channelName = channel.name,
                    now = null,
                    next = null,
                    displayTitle = Lang.str(context, R.string.guide_title, channel.name),
                    displayBody = bodyLines.joinToString("\n"),
                    spokenText = spoken,
                    headerLine = "${current.first} (${current.second})"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "EPG error for ${channel.name}: ${Redact.text(e.message)}")
            fail(
                Lang.str(context, R.string.epg_error_body),
                Lang.str(context, R.string.epg_error_spoken, channel.name)
            )
        }
    }

    private fun fetchSeriesEpisodes(
        server: String,
        user: String,
        pass: String,
        seriesId: String
    ): List<EpisodeItem> {
        return try {
            val u = URLEncoder.encode(user, "UTF-8")
            val p = URLEncoder.encode(pass, "UTF-8")
            val url = "${server.trimEnd('/')}/player_api.php?username=$u&password=$p&action=get_series_info&series_id=$seriesId"
            val req = Request.Builder().url(url).get().build()
            sharedHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val root = JSONObject(resp.body?.string().orEmpty())
                val epsObj = root.optJSONObject("episodes") ?: return emptyList()
                val result = ArrayList<EpisodeItem>()
                val keys = epsObj.keys()
                while (keys.hasNext()) {
                    val seasonKey = keys.next()
                    val seasonFallback = seasonKey.toIntOrNull() ?: 1
                    val arr = epsObj.optJSONArray(seasonKey) ?: continue
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val id = item.optString("id", "").trim()
                        if (id.isEmpty()) continue
                        val season = item.optInt("season", seasonFallback)
                        val epNum = item.optInt("episode_num", i + 1)
                        val title = item.optString("title", "Episode $epNum").trim()
                        val ext = item.optString("container_extension", "mp4").trim().ifEmpty { "mp4" }
                        result.add(EpisodeItem(id, season, epNum, title, ext))
                    }
                }
                result.sortedWith(compareBy<EpisodeItem> { it.season }.thenBy { it.episodeNum })
            }
        } catch (e: Exception) {
            Log.w(TAG, "fetchSeriesEpisodes failed ($seriesId): ${Redact.text(e.message)}")
            emptyList()
        }
    }

    private fun fetchVodExtension(server: String, user: String, pass: String, vodId: String): String {
        return try {
            val u = URLEncoder.encode(user, "UTF-8")
            val p = URLEncoder.encode(pass, "UTF-8")
            val url = "${server.trimEnd('/')}/player_api.php?username=$u&password=$p&action=get_vod_info&vod_id=$vodId"
            val req = Request.Builder().url(url).get().build()
            sharedHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "mp4"
                val json = JSONObject(resp.body?.string().orEmpty())
                val ext = json.optJSONObject("movie_data")?.optString("container_extension", "")?.trim().orEmpty()
                if (ext.isNotEmpty()) ext else "mp4"
            }
        } catch (_: Exception) {
            "mp4"
        }
    }

    private fun isStreamReachable(streamUrl: String): Boolean {
        return try {
            val req = Request.Builder().url(streamUrl).head().build()
            probeClient.newCall(req).execute().use { it.code in 200..399 }
        } catch (_: Exception) {
            false
        }
    }

    private fun launchBuiltInWithFallback(
        context: Context,
        streamUrl: String,
        title: String,
        subtitle: String,
        ext: String,
        mode: String,
        channelId: String = "",
        seriesId: String = "",
        itemId: String = "",
        resumeMs: Long = 0L,
        watchKey: String = "",
        seriesName: String = "",
        season: Int = 0,
        episode: Int = 0,
        watchTemplate: WatchStore.Entry? = null
    ): TvActionExecutor.ExecutionResult {
        watchTemplate?.let { WatchStore.touch(context, it) }
        ConversationState.setNowPlaying(
            title = seriesName.ifEmpty { title }, type = mode, id = itemId.ifEmpty { channelId },
            seriesId = seriesId, season = season, episode = episode,
            channel = if (mode == TvPlayerActivity.MODE_LIVE) title else ""
        )
        if (launchInBuiltInPlayer(context, streamUrl, title, subtitle, ext, mode, channelId, seriesId, watchKey, resumeMs)) {
            return TvActionExecutor.ExecutionResult(true, Lang.str(context, R.string.playing_title, title))
        }
        if (launchInVlc(context, streamUrl, title)) {
            return TvActionExecutor.ExecutionResult(true, Lang.str(context, R.string.playing_vlc, title))
        }
        if (launchInSmartersPlayer(context, streamUrl, title, ext)) {
            return TvActionExecutor.ExecutionResult(true, Lang.str(context, R.string.playing_smarters, title))
        }
        return TvActionExecutor.ExecutionResult(
            success = false,
            statusLabel = Lang.str(context, R.string.player_failed_status),
            speakError = Lang.str(context, R.string.player_failed_speak, title)
        )
    }

    private fun launchInBuiltInPlayer(
        context: Context,
        streamUrl: String,
        title: String,
        subtitle: String,
        ext: String,
        mode: String,
        channelId: String,
        seriesId: String,
        watchKey: String,
        resumeMs: Long
    ): Boolean {
        return try {
            val intent = Intent(context, TvPlayerActivity::class.java).apply {
                putExtra(TvPlayerActivity.EXTRA_URL, streamUrl)
                putExtra(TvPlayerActivity.EXTRA_TITLE, title)
                putExtra(TvPlayerActivity.EXTRA_SUBTITLE, subtitle)
                putExtra(TvPlayerActivity.EXTRA_EXT, ext)
                putExtra(TvPlayerActivity.EXTRA_MODE, mode)
                putExtra(TvPlayerActivity.EXTRA_CHANNEL_ID, channelId)
                putExtra(TvPlayerActivity.EXTRA_SERIES_ID, seriesId)
                putExtra(TvPlayerActivity.EXTRA_WATCH_KEY, watchKey)
                putExtra(TvPlayerActivity.EXTRA_RESUME_MS, resumeMs)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Built-in TvPlayerActivity launch failed: ${Redact.text(e.message)}")
            false
        }
    }

    private fun launchInSmartersPlayer(
        context: Context,
        streamUrl: String,
        title: String,
        ext: String
    ): Boolean {
        return try {
            val intent = Intent(EXO_VIEW_ACTION, Uri.parse(streamUrl)).apply {
                component = ComponentName(PKG_SMARTERS, SMARTERS_PLAYER_ACTIVITY)
                putExtra("title", title)
                putExtra("extension", ext)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Smarters PlayerActivity launch failed: ${Redact.text(e.message)}")
            false
        }
    }

    private fun launchInVlc(context: Context, streamUrl: String, title: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(streamUrl), "video/*")
                setPackage(PKG_VLC)
                putExtra("title", title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun decodeB64(raw: String): String {
        if (raw.isBlank()) return ""
        return try {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            raw.trim()
        }
    }

    private fun missingCredsResult(context: Context) = TvActionExecutor.ExecutionResult(
        success = false,
        statusLabel = Lang.str(context, R.string.iptv_missing_status),
        speakError = Lang.str(context, R.string.iptv_missing_speak)
    )
}
