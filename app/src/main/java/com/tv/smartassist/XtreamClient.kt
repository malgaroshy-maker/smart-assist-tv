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

    private val probeClient: OkHttpClient = sharedHttpClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2500, TimeUnit.MILLISECONDS)
        .build()

    suspend fun resolveAndPlay(
        context: Context,
        movie: MovieCatalog.MovieEntry
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult()

        val ext = movie.ext.ifBlank {
            fetchVodExtension(creds.server, creds.username, creds.password, movie.id)
        }
        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        val streamUrl = "${creds.server.trimEnd('/')}/movie/$u/$p/${movie.id}.$ext"

        if (!movie.verified && !isStreamReachable(streamUrl)) {
            Log.w(TAG, "Unverified Wizzi movie failed HEAD check: ${movie.name} ($streamUrl)")
            return@withContext TvActionExecutor.ExecutionResult(
                success = false,
                statusLabel = "Stream offline: ${movie.name}",
                speakError = "${movie.name} is currently unavailable on Wizzi. Try another movie."
            )
        }

        Log.i(TAG, "Launching movie '${movie.name}' (id=${movie.id}, ext=$ext, verified=${movie.verified})")
        launchBuiltInWithFallback(
            context = context,
            streamUrl = streamUrl,
            title = movie.name,
            subtitle = movie.category,
            ext = ext,
            mode = TvPlayerActivity.MODE_MOVIE
        )
    }

    suspend fun playLiveChannel(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult()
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
        forceNextEpisode: Boolean
    ): TvActionExecutor.ExecutionResult = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext missingCredsResult()
        val episodes = fetchSeriesEpisodes(creds.server, creds.username, creds.password, series.id)
        if (episodes.isEmpty()) {
            return@withContext TvActionExecutor.ExecutionResult(
                success = false,
                statusLabel = "No episodes found",
                speakError = "Could not load episodes for ${series.name}."
            )
        }

        val saved = WizziCatalog.getProgress(context, series.id)
        val target: EpisodeItem = pickTargetEpisode(
            episodes = episodes,
            saved = saved,
            requestedSeason = requestedSeason,
            requestedEpisode = requestedEpisode,
            forceNextEpisode = forceNextEpisode
        )

        WizziCatalog.saveProgress(
            context = context,
            seriesId = series.id,
            seriesName = series.name,
            season = target.season,
            episodeNum = target.episodeNum,
            episodeId = target.id,
            ext = target.ext
        )

        val u = URLEncoder.encode(creds.username, "UTF-8")
        val p = URLEncoder.encode(creds.password, "UTF-8")
        val streamUrl = "${creds.server.trimEnd('/')}/series/$u/$p/${target.id}.${target.ext}"
        val cleanTitle = TextNorm.stripYear(series.name)
        val epTag = "S${target.season.toString().padStart(2, '0')}E${target.episodeNum.toString().padStart(2, '0')}"
        val displayTitle = "$cleanTitle $epTag"

        Log.i(TAG, "Launching Series '$displayTitle' (epId=${target.id}, ext=${target.ext})")
        launchBuiltInWithFallback(
            context = context,
            streamUrl = streamUrl,
            title = displayTitle,
            subtitle = series.categoryName,
            ext = target.ext,
            mode = TvPlayerActivity.MODE_SERIES,
            seriesId = series.id
        )
    }

    suspend fun fetchShortEpg(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): EpgManager.GuideSummary = EpgManager.getChannelGuide(context, channel)

    suspend fun fetchWizziShortEpg(
        context: Context,
        channel: WizziCatalog.LiveChannel
    ): EpgManager.GuideSummary = withContext(Dispatchers.IO) {
        val creds = ConfigStore.getIptvCredentials(context) ?: return@withContext EpgManager.GuideSummary(
            false, channel.name, null, null, "IPTV credentials missing", "", "IPTV credentials are not configured.", ""
        )
        if (!channel.hasEpg) {
            return@withContext EpgManager.GuideSummary(
                false,
                channel.name,
                null,
                null,
                channel.name,
                "No EPG guide provided by Wizzi for ${channel.name}.",
                "Wizzi does not provide a program schedule for ${channel.name}.",
                ""
            )
        }

        return@withContext try {
            val u = URLEncoder.encode(creds.username, "UTF-8")
            val p = URLEncoder.encode(creds.password, "UTF-8")
            val url = "${creds.server.trimEnd('/')}/player_api.php?username=$u&password=$p&action=get_short_epg&stream_id=${channel.id}&limit=4"
            val req = Request.Builder().url(url).get().build()
            sharedHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@use EpgManager.GuideSummary(
                        false, channel.name, null, null, channel.name,
                        "EPG request failed (${resp.code}).", "Couldn't load guide for ${channel.name}.", ""
                    )
                }
                val root = JSONObject(resp.body?.string().orEmpty())
                val list = root.optJSONArray("epg_listings") ?: JSONArray()
                if (list.length() == 0) {
                    return@use EpgManager.GuideSummary(
                        false, channel.name, null, null, channel.name,
                        "No upcoming programs listed.", "No schedule found for ${channel.name} right now.", ""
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
                    entries.add(Triple(title, "$startStr–$stopStr", startTs to stopTs))
                }
                if (entries.isEmpty()) {
                    return@use EpgManager.GuideSummary(
                        false, channel.name, null, null, channel.name,
                        "Guide currently empty.", "The guide for ${channel.name} is empty.", ""
                    )
                }

                val curIdx = entries.indexOfFirst { (_, _, ts) ->
                    ts.first > 0L && nowSec in ts.first until ts.second
                }.let { if (it >= 0) it else 0 }

                val current = entries[curIdx]
                val next = entries.getOrNull(curIdx + 1)

                val bodyLines = ArrayList<String>(2)
                bodyLines.add("Now (${current.second}): ${current.first}")
                if (next != null) {
                    bodyLines.add("Next (${next.second}): ${next.first}")
                }
                val spoken = if (next != null) {
                    "On ${channel.name} now: ${current.first}. Next at ${next.second.substringBefore('–')}: ${next.first}."
                } else {
                    "On ${channel.name} now: ${current.first}."
                }
                EpgManager.GuideSummary(
                    success = true,
                    channelName = channel.name,
                    now = null,
                    next = null,
                    displayTitle = "${channel.name} Guide",
                    displayBody = bodyLines.joinToString("\n"),
                    spokenText = spoken,
                    headerLine = "${current.first} (${current.second})"
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "EPG error for ${channel.name}: ${e.message}")
            EpgManager.GuideSummary(
                false, channel.name, null, null, channel.name,
                "EPG lookup error.", "Couldn't load program guide for ${channel.name}.", ""
            )
        }
    }

    private fun pickTargetEpisode(
        episodes: List<EpisodeItem>,
        saved: WizziCatalog.SeriesProgress?,
        requestedSeason: Int?,
        requestedEpisode: Int?,
        forceNextEpisode: Boolean
    ): EpisodeItem {
        if (requestedSeason != null && requestedEpisode != null) {
            episodes.firstOrNull { it.season == requestedSeason && it.episodeNum == requestedEpisode }
                ?.let { return it }
            episodes.firstOrNull { it.season == requestedSeason }?.let { return it }
        }
        if (requestedEpisode != null) {
            val targetSeason = requestedSeason ?: saved?.season ?: episodes.first().season
            episodes.firstOrNull { it.season == targetSeason && it.episodeNum == requestedEpisode }
                ?.let { return it }
            episodes.firstOrNull { it.episodeNum == requestedEpisode }?.let { return it }
        }
        if (requestedSeason != null) {
            episodes.firstOrNull { it.season == requestedSeason }?.let { return it }
        }
        if (saved != null && (forceNextEpisode || requestedSeason == null && requestedEpisode == null)) {
            val idx = episodes.indexOfFirst {
                it.id == saved.episodeId || (it.season == saved.season && it.episodeNum == saved.episodeNum)
            }
            if (idx >= 0) {
                return if (idx + 1 < episodes.size) episodes[idx + 1] else episodes[idx]
            }
        }
        return episodes.first()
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
            Log.w(TAG, "fetchSeriesEpisodes failed ($seriesId): ${e.message}")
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
        seriesId: String = ""
    ): TvActionExecutor.ExecutionResult {
        if (launchInBuiltInPlayer(context, streamUrl, title, subtitle, ext, mode, channelId, seriesId)) {
            return TvActionExecutor.ExecutionResult(true, "Playing: $title")
        }
        if (launchInVlc(context, streamUrl, title)) {
            return TvActionExecutor.ExecutionResult(true, "Playing in VLC: $title")
        }
        if (launchInSmartersPlayer(context, streamUrl, title, ext)) {
            return TvActionExecutor.ExecutionResult(true, "Playing in IPTV Smarters: $title")
        }
        return TvActionExecutor.ExecutionResult(
            success = false,
            statusLabel = "Could not start player",
            speakError = "Failed to open player for $title."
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
        seriesId: String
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
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Built-in TvPlayerActivity launch failed: ${e.message}")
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
            Log.w(TAG, "Smarters PlayerActivity launch failed: ${e.message}")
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

    private fun missingCredsResult() = TvActionExecutor.ExecutionResult(
        success = false,
        statusLabel = "IPTV credentials missing",
        speakError = "IPTV username and password are not set yet. Push them via ADB."
    )
}
