package com.tv.smartassist

import android.content.Context
import android.util.Log
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/**
 * Accurate MENA XMLTV EPG manager that overrides Wizzi's mis-mapped French/US beIN EPG
 * with real MENA schedules from:
 * - `open-epg.com/files/qatar1.xml.gz` (~28 KB) for all beIN SPORTS MENA channels
 * - `epgshare01.online/epgshare01/epg_ripper_AE1.xml.gz` (streamed & filtered to ~19 TV channels)
 *   for MBC, News, AD Sports, Libya TV, and Spacetoon.
 */
object EpgManager {

    data class Programme(
        val xmltvId: String,
        val startMs: Long,
        val stopMs: Long,
        val title: String,
        val desc: String
    )

    data class GuideSummary(
        val success: Boolean,
        val channelName: String,
        val now: Programme?,
        val next: Programme?,
        val displayTitle: String,
        val displayBody: String,
        val spokenText: String,
        val headerLine: String
    )

    data class MatchSearchHit(
        val channel: WizziCatalog.LiveChannel?,
        val xmltvId: String,
        val displayChannelName: String,
        val programme: Programme,
        val isLiveNow: Boolean,
        /** True when an earlier airing of the same title exists in the guide, or the listing says replay. */
        val isReplay: Boolean = false,
        /** Start of the first airing of this title in the guide (0 if unknown). */
        val firstAiringMs: Long = 0L
    )

    private val replayWords = Regex("""(?i)\b(replay|repeat|rerun|highlights|delayed)\b|\(r\)|إعادة|اعادة|ملخص""")

    private const val TAG = "SmartAssistEpg"
    private const val URL_QATAR = "https://www.open-epg.com/files/qatar1.xml.gz"
    private const val URL_AE1 = "https://epgshare01.online/epgshare01/epg_ripper_AE1.xml.gz"
    private const val QA_CACHE_FILE = "epg_qa_cache.json"
    private const val AE_CACHE_FILE = "epg_ae_cache.json"
    private const val QA_TTL_MS = 2L * 60L * 60L * 1000L
    private const val AE_TTL_MS = 4L * 60L * 60L * 1000L

    private val aeWhitelist = setOf(
        "AD.Sports.1.HD.ae",
        "AD.Sports.2.HD.ae",
        "Al.Arabiya.HD.ae",
        "Al.Hadath.ae",
        "Al.Jazeera.HD.ae",
        "France.24.Arabic.ae",
        "Libya.Al.Ahrar.HD.ae",
        "Libya.Alhadath.HD.ae",
        "Libya.Alrasmia.Channel.ae",
        "Libya.Sport.2.HD.ae",
        "Libya.Sport.ae",
        "MBC.1.ae",
        "MBC.2.ae",
        "MBC.3.ae",
        "MBC.4.ae",
        "MBC.Drama.ae",
        "MBC.Masr.2.HD.ae",
        "Sky.News.Arabia.HD.ae",
        "TRT.Arabiya.ae",
        "en:.Spacetoon.ae"
    )

    private val qaMapMutex = Mutex()
    private val aeMapMutex = Mutex()
    private val bgExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var qaByChannel: Map<String, List<Programme>> = emptyMap()

    @Volatile
    private var aeByChannel: Map<String, List<Programme>> = emptyMap()

    private val xmltvChannelRegex = Regex("(?i)beIN\\s+(?:SPORTS?|SP)\\s*(\\d+)")
    private val beinMaxRegex = Regex("(?i)beIN\\s+SPORTS\\s+MAX\\s*(\\d+)")

    /** Drops the in-memory guides (onTrimMemory); every reader reloads an empty map from the disk cache. */
    fun trim() {
        qaByChannel = emptyMap()
        aeByChannel = emptyMap()
    }

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            ensureQaBlocking(appCtx)
            ensureAeBlocking(appCtx)
        }
    }

    /**
     * Maps a Wizzi channel to its authoritative MENA XMLTV ID (Qatar or AE1),
     * returning null if it should fall back to Wizzi native EPG (e.g. FR/IT/US/CNN).
     */
    fun mapWizziToXmltvId(ch: WizziCatalog.LiveChannel): Pair<String, Boolean>? {
        val raw = ch.name.trim()
        val low = raw.lowercase()
        if (low.startsWith("fr:") || low.startsWith("es:") || low.startsWith("it:") || low.startsWith("us:")) {
            return null
        }

        if (low == "bein 4k 3840p" || low.contains("3840p")) {
            return "beIN 4K.qa" to true
        }
        beinMaxRegex.find(raw)?.groupValues?.getOrNull(1)?.let { num ->
            return "beIN SPORTS MAX $num.qa" to true
        }
        xmltvChannelRegex.find(raw)?.groupValues?.getOrNull(1)?.let { num ->
            return "beIN SPORTS $num.qa" to true
        }
        if (low.contains("bein") && low.contains("news")) {
            return "beIN SPORTS NEWS.qa" to true
        }

        val aeId = when {
            low.startsWith("mbc 1") -> "MBC.1.ae"
            low.startsWith("mbc 2") -> "MBC.2.ae"
            low.startsWith("mbc 3") -> "MBC.3.ae"
            low.startsWith("mbc 4") -> "MBC.4.ae"
            low == "mbc drama" -> "MBC.Drama.ae"
            low.contains("mbc masr 2") -> "MBC.Masr.2.HD.ae"
            low.contains("al jazeera") -> "Al.Jazeera.HD.ae"
            low.contains("al arabiya") -> "Al.Arabiya.HD.ae"
            low.contains("al hadath") && !low.contains("libya") -> "Al.Hadath.ae"
            low.contains("sky news arabic") -> "Sky.News.Arabia.HD.ae"
            low.contains("france 24 arabic") -> "France.24.Arabic.ae"
            low.contains("trt news arabic") -> "TRT.Arabiya.ae"
            low.contains("ad sports premium 1") -> "AD.Sports.1.HD.ae"
            low.contains("ad sports premium 2") -> "AD.Sports.2.HD.ae"
            low.contains("libya sport channel") -> "Libya.Sport.ae"
            low.contains("libya sports  2") || low.contains("libya sports 2") -> "Libya.Sport.2.HD.ae"
            low.contains("libya al ahrar") -> "Libya.Al.Ahrar.HD.ae"
            low.contains("libya alhadath") -> "Libya.Alhadath.HD.ae"
            low.contains("libya alrasmia") -> "Libya.Alrasmia.Channel.ae"
            low.contains("spacetoon") -> "en:.Spacetoon.ae"
            else -> null
        }
        return if (aeId != null) aeId to false else null
    }

    /**
     * Fast non-blocking lookup from in-memory / disk cache, or fetches ~28 KB Qatar EPG quickly
     * if cold, so `TvPlayerActivity` shows live Now Playing immediately.
     */
    suspend fun getQuickGuideForPlayer(context: Context, ch: WizziCatalog.LiveChannel): String =
        withContext(Dispatchers.IO) {
            val mapping = mapWizziToXmltvId(ch) ?: return@withContext ""
            val (xmlId, isQa) = mapping
            if (isQa && qaByChannel.isEmpty()) {
                ensureQaLoaded(context)
            } else if (!isQa && aeByChannel.isEmpty()) {
                loadDiskCache(context, AE_CACHE_FILE)?.let { aeByChannel = it }
            }
            val map = if (isQa) qaByChannel else aeByChannel
            val (nowProg, nextProg) = findNowAndNext(map[xmlId].orEmpty())
            when {
                nowProg != null && nextProg != null ->
                    Lang.str(
                        context, R.string.guide_quick_now_next, nowProg.title, formatLocalTime(nowProg.startMs),
                        formatLocalTime(nowProg.stopMs), nextProg.title
                    )
                nowProg != null ->
                    Lang.str(
                        context, R.string.guide_quick_now, nowProg.title, formatLocalTime(nowProg.startMs),
                        formatLocalTime(nowProg.stopMs)
                    )
                else -> ""
            }
        }

    /** Now / next programme for many channels at once (memory / disk cache only after the first load). */
    suspend fun nowNextFor(
        context: Context,
        channels: List<WizziCatalog.LiveChannel>
    ): Map<String, Pair<Programme?, Programme?>> = withContext(Dispatchers.IO) {
        val out = HashMap<String, Pair<Programme?, Programme?>>()
        var needQa = false
        var needAe = false
        val mapped = channels.mapNotNull { ch ->
            val m = mapWizziToXmltvId(ch) ?: return@mapNotNull null
            if (m.second) needQa = true else needAe = true
            ch to m
        }
        if (mapped.isEmpty()) return@withContext out
        val qa = if (needQa) ensureQaLoaded(context) else qaByChannel
        val ae = if (needAe) {
            if (aeByChannel.isEmpty()) loadDiskCache(context, AE_CACHE_FILE)?.let { aeByChannel = it }
            aeByChannel
        } else aeByChannel
        for ((ch, m) in mapped) {
            val (xmlId, isQa) = m
            val pair = findNowAndNext((if (isQa) qa else ae)[xmlId].orEmpty())
            if (pair.first != null || pair.second != null) out[ch.id] = pair
        }
        out
    }

    suspend fun getChannelGuide(
        context: Context,
        ch: WizziCatalog.LiveChannel
    ): GuideSummary = withContext(Dispatchers.IO) {
        val mapping = mapWizziToXmltvId(ch)
        if (mapping != null) {
            val (xmlId, isQa) = mapping
            val map = if (isQa) ensureQaLoaded(context) else ensureAeLoaded(context)
            val progs = map[xmlId].orEmpty()
            val (nowProg, nextProg) = findNowAndNext(progs)
            if (nowProg != null || nextProg != null) {
                val lines = ArrayList<String>(2)
                if (nowProg != null) {
                    lines.add(
                        Lang.str(
                            context, R.string.guide_now_line,
                            "${formatLocalTime(nowProg.startMs)}\u2013${formatLocalTime(nowProg.stopMs)}", nowProg.title
                        )
                    )
                }
                if (nextProg != null) {
                    lines.add(
                        Lang.str(
                            context, R.string.guide_next_line,
                            "${formatLocalTime(nextProg.startMs)}\u2013${formatLocalTime(nextProg.stopMs)}", nextProg.title
                        )
                    )
                }
                val spoken = buildString {
                    if (nowProg != null) {
                        append(Lang.str(context, R.string.guide_spoken_until, ch.name, nowProg.title, formatLocalTime(nowProg.stopMs)))
                    }
                    if (nextProg != null) {
                        if (isNotEmpty()) append(' ')
                        append(Lang.str(context, R.string.guide_spoken_next_at, formatLocalTime(nextProg.startMs), nextProg.title))
                    }
                }
                val headerLine = nowProg?.let { "${it.title} (${formatLocalTime(it.startMs)}–${formatLocalTime(it.stopMs)})" } ?: ""
                return@withContext GuideSummary(
                    success = true,
                    channelName = ch.name,
                    now = nowProg,
                    next = nextProg,
                    displayTitle = Lang.str(context, R.string.guide_title, ch.name),
                    displayBody = lines.joinToString("\n"),
                    spokenText = spoken,
                    headerLine = headerLine
                )
            }
        }

        // Fall back to Wizzi native EPG only for non-beIN MENA channels (e.g. FR: beIN, CNN)
        val isBeinMena = ch.name.contains("beIN", ignoreCase = true) && !ch.name.startsWith("FR:", ignoreCase = true)
        if (!isBeinMena && ch.hasEpg) {
            return@withContext XtreamClient.fetchWizziShortEpg(context, ch)
        }

        GuideSummary(
            success = false,
            channelName = ch.name,
            now = null,
            next = null,
            displayTitle = ch.name,
            displayBody = Lang.str(context, R.string.guide_none_body, ch.name),
            spokenText = Lang.str(context, R.string.guide_none_spoken, ch.name),
            headerLine = ""
        )
    }

    suspend fun searchSchedule(
        context: Context,
        query: String,
        preferSports: Boolean = true
    ): List<MatchSearchHit> = withContext(Dispatchers.IO) {
        val qa = ensureQaLoaded(context)
        val ae = if (!preferSports || aeByChannel.isNotEmpty()) ensureAeLoaded(context) else loadDiskCache(context, AE_CACHE_FILE).orEmpty()
        val snap = WizziCatalog.getSnapshot(context)

        val xmlToWizzi = HashMap<String, WizziCatalog.LiveChannel>()
        for (ch in snap.liveChannels) {
            val (xmlId, _) = mapWizziToXmltvId(ch) ?: continue
            val existing = xmlToWizzi[xmlId]
            if (existing == null || (!existing.is4k && ch.is4k)) {
                xmlToWizzi[xmlId] = ch
            }
        }

        val qNorm = TextNorm.normalize(query)
        val stopWords = setOf(
            "match", "game", "playing", "play", "tonight", "today", "now", "when", "what", "which",
            "channel", "where", "is", "on", "the", "in", "at", "show", "مباراة", "ماتش", "وين",
            "يلعب", "تلعب", "توقيت", "قناة", "وقتاش", "اي", "القناة", "الان", "توا", "اليوم"
        )
        val qTokens = qNorm.split(' ').filter { it.length >= 2 && it !in stopWords }.distinct()
        if (qTokens.isEmpty()) return@withContext emptyList()

        val nowMs = System.currentTimeMillis()
        val horizonMs = nowMs + 72L * 60L * 60L * 1000L  // whole guide range (~2-3 days)
        val hits = ArrayList<Pair<Double, MatchSearchHit>>()

        val combined = ArrayList<Map<String, List<Programme>>>(2)
        combined.add(qa)
        if (ae.isNotEmpty()) combined.add(ae)

        // Earliest airing of every title (including past ones) so later airings can be flagged as replays.
        val firstAiring = HashMap<String, Long>()
        for (map in combined) for ((_, progs) in map) for (p in progs) {
            val k = p.title.trim().lowercase()
            val cur = firstAiring[k]
            if (cur == null || p.startMs < cur) firstAiring[k] = p.startMs
        }

        for (map in combined) {
            for ((xmlId, progs) in map) {
                for (p in progs) {
                    if (p.stopMs <= nowMs - 5 * 60_000L || p.startMs > horizonMs) continue
                    val titleNorm = TextNorm.normalize(p.title, expandAliases = false)
                    val matchedCount = qTokens.count { tok -> titleNorm.contains(tok) }
                    if (matchedCount == 0) continue

                    // Require all meaningful query tokens unless multi-word partial hit >= 50%
                    if (matchedCount < qTokens.size && matchedCount.toDouble() / qTokens.size < 0.6) continue

                    val isLive = nowMs in p.startMs until p.stopMs
                    val wizziCh = xmlToWizzi[xmlId]
                    val displayName = wizziCh?.name ?: xmlId.removeSuffix(".qa").removeSuffix(".ae")

                    val first = firstAiring[p.title.trim().lowercase()] ?: p.startMs
                    val text = p.title + " " + p.desc
                    // Note: beIN descriptions contain generic promo text ("the season is live…"), so "live"
                    // in the desc can't mark an airing as live; only the first airing of a title counts as live.
                    val isReplay = replayWords.containsMatchIn(p.title) || replayWords.containsMatchIn(text) ||
                        first < p.startMs - 30 * 60_000L

                    var score = matchedCount * 20.0
                    if (isLive) score += 50.0
                    if (isReplay) score -= 40.0
                    if (wizziCh != null) score += 15.0
                    if (xmlId.endsWith(".qa") && !xmlId.contains("AFC") && !xmlId.contains("FR") && !xmlId.contains("EN")) {
                        score += 5.0
                    }
                    // Prefer earlier upcoming start time when not live
                    val minsUntilStart = ((p.startMs - nowMs).coerceAtLeast(0L) / 60_000L).toDouble()
                    score -= (minsUntilStart / 60.0)

                    hits.add(score to MatchSearchHit(wizziCh, xmlId, displayName, p, isLive, isReplay, first))
                }
            }
        }

        hits.sortedByDescending { it.first }
            .distinctBy { "${it.second.xmltvId}|${it.second.programme.startMs}" }
            .take(5)
            .map { it.second }
    }

    private val matchTitleRegex = Regex("(?i)(\\sv\\s|\\svs\\.?\\s|\\sx\\s|\\s-\\s|\\u2013|\\sضد\\s)")

    /**
     * Daily sports digest: matches on beIN / AD Sports / Libya Sport from now until 06:00 tomorrow
     * (or the end of today when asked before 18:00), soonest first.
     */
    suspend fun sportsTonight(context: Context, limit: Int = 10): List<MatchSearchHit> = withContext(Dispatchers.IO) {
        val qa = ensureQaLoaded(context)
        val ae = ensureAeLoaded(context)
        val snap = WizziCatalog.getSnapshot(context)
        val xmlToWizzi = HashMap<String, WizziCatalog.LiveChannel>()
        for (ch in snap.liveChannels) {
            val (xmlId, _) = mapWizziToXmltvId(ch) ?: continue
            val existing = xmlToWizzi[xmlId]
            if (existing == null || (!existing.is4k && ch.is4k)) xmlToWizzi[xmlId] = ch
        }
        val cal = java.util.Calendar.getInstance()
        val nowMs = cal.timeInMillis
        cal.add(java.util.Calendar.DAY_OF_MONTH, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, 6)
        cal.set(java.util.Calendar.MINUTE, 0)
        val endMs = cal.timeInMillis
        val out = ArrayList<MatchSearchHit>()
        val seen = HashSet<String>()
        fun scan(map: Map<String, List<Programme>>) {
            for ((xmlId, progs) in map) {
                val sportsChannel = xmlId.contains("SPORT", ignoreCase = true) || xmlId.contains("AD.Sports") ||
                    xmlId.contains("Libya.Sport")
                if (!sportsChannel || xmlId.contains("NEWS", ignoreCase = true)) continue
                for (p in progs) {
                    if (p.stopMs <= nowMs || p.startMs > endMs) continue
                    if (!matchTitleRegex.containsMatchIn(p.title)) continue
                    if (!seen.add(TextNorm.normalize(p.title, expandAliases = false))) continue
                    val wizziCh = xmlToWizzi[xmlId]
                    out.add(
                        MatchSearchHit(
                            wizziCh, xmlId, wizziCh?.name ?: xmlId.removeSuffix(".qa").removeSuffix(".ae"), p,
                            nowMs in p.startMs until p.stopMs
                        )
                    )
                }
            }
        }
        scan(qa)
        scan(ae)
        out.sortedWith(compareBy({ it.programme.startMs }, { it.displayChannelName })).take(limit)
    }

    fun formatLocalTime(epochMs: Long): String {
        val fmt = SimpleDateFormat("HH:mm", Locale.US)
        return fmt.format(Date(epochMs))
    }

    private suspend fun ensureQaLoaded(context: Context): Map<String, List<Programme>> {
        if (qaByChannel.isNotEmpty()) {
            val f = File(context.filesDir, QA_CACHE_FILE)
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < QA_TTL_MS) {
                return qaByChannel
            }
        }
        return qaMapMutex.withLock {
            ensureQaBlocking(context)
            qaByChannel
        }
    }

    private suspend fun ensureAeLoaded(context: Context): Map<String, List<Programme>> {
        if (aeByChannel.isNotEmpty()) {
            val f = File(context.filesDir, AE_CACHE_FILE)
            if (f.exists() && System.currentTimeMillis() - f.lastModified() < AE_TTL_MS) {
                return aeByChannel
            }
        }
        return aeMapMutex.withLock {
            ensureAeBlocking(context)
            aeByChannel
        }
    }

    private fun ensureQaBlocking(context: Context) {
        val file = File(context.filesDir, QA_CACHE_FILE)
        if (qaByChannel.isEmpty() && file.exists()) {
            loadDiskCache(context, QA_CACHE_FILE)?.let { qaByChannel = it }
        }
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > QA_TTL_MS || qaByChannel.isEmpty()
        if (stale) {
            fetchAndCacheXmltv(context, URL_QATAR, QA_CACHE_FILE, whitelist = null)?.let {
                qaByChannel = it
                Log.i(TAG, "Synced Open-EPG Qatar: ${it.size} channels")
            }
        }
    }

    private fun ensureAeBlocking(context: Context) {
        val file = File(context.filesDir, AE_CACHE_FILE)
        if (aeByChannel.isEmpty() && file.exists()) {
            loadDiskCache(context, AE_CACHE_FILE)?.let { aeByChannel = it }
        }
        val stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > AE_TTL_MS || aeByChannel.isEmpty()
        if (stale) {
            fetchAndCacheXmltv(context, URL_AE1, AE_CACHE_FILE, whitelist = aeWhitelist)?.let {
                aeByChannel = it
                Log.i(TAG, "Synced epgshare01 AE1: ${it.size} channels")
            }
        }
    }

    private fun fetchAndCacheXmltv(
        context: Context,
        url: String,
        cacheFileName: String,
        whitelist: Set<String>?
    ): Map<String, List<Programme>>? {
        return try {
            val req = Request.Builder().url(url).get().build()
            XtreamClient.sharedHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "EPG fetch HTTP ${resp.code} for $url")
                    return null
                }
                val bodyStream = resp.body?.byteStream() ?: return null
                val parsed = GZIPInputStream(BufferedInputStream(bodyStream, 16 * 1024)).use { gz ->
                    parseXmltvStream(gz, whitelist)
                }
                if (parsed.isNotEmpty()) {
                    saveDiskCache(context, cacheFileName, parsed)
                }
                parsed
            }
        } catch (e: Exception) {
            Log.w(TAG, "EPG sync failed ($url): ${e.message}")
            null
        }
    }

    private fun parseXmltvStream(
        input: java.io.InputStream,
        whitelist: Set<String>?
    ): Map<String, List<Programme>> {
        val nowMs = System.currentTimeMillis()
        val windowStartMs = nowMs - 2L * 60L * 60L * 1000L
        val windowEndMs = nowMs + 36L * 60L * 60L * 1000L

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(input, "UTF-8")

        val dateTzFmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val dateUtcFmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

        val out = HashMap<String, MutableList<Programme>>(32)
        var inWantedProgramme = false
        var curChannel = ""
        var curStartMs = 0L
        var curStopMs = 0L
        var curTitle = ""
        var curDesc = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name
                    if (tag == "programme") {
                        val chId = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                        if (chId.isNotEmpty() && (whitelist == null || chId in whitelist)) {
                            val startRaw = parser.getAttributeValue(null, "start").orEmpty()
                            val stopRaw = parser.getAttributeValue(null, "stop").orEmpty()
                            val startMs = parseXmltvTime(startRaw, dateTzFmt, dateUtcFmt)
                            val stopMs = parseXmltvTime(stopRaw, dateTzFmt, dateUtcFmt)
                            if (startMs > 0L && stopMs > windowStartMs && startMs < windowEndMs) {
                                inWantedProgramme = true
                                curChannel = chId
                                curStartMs = startMs
                                curStopMs = stopMs
                                curTitle = ""
                                curDesc = ""
                            }
                        }
                    } else if (inWantedProgramme) {
                        if (tag == "title") {
                            curTitle = parser.nextText().trim()
                        } else if (tag == "desc") {
                            curDesc = parser.nextText().trim().take(140)
                        }
                    }
                }

                XmlPullParser.END_TAG -> {
                    if (parser.name == "programme" && inWantedProgramme) {
                        if (curTitle.isNotEmpty()) {
                            out.getOrPut(curChannel) { ArrayList(12) }
                                .add(Programme(curChannel, curStartMs, curStopMs, curTitle, curDesc))
                        }
                        inWantedProgramme = false
                    }
                }
            }
            event = parser.next()
        }

        out.values.forEach { list -> list.sortBy { it.startMs } }
        return out
    }

    private fun parseXmltvTime(raw: String, tzFmt: SimpleDateFormat, utcFmt: SimpleDateFormat): Long {
        val clean = raw.trim()
        if (clean.isEmpty()) return 0L
        return try {
            if (clean.length >= 19 && (clean.contains('+') || clean.contains('-'))) {
                tzFmt.parse(clean)?.time ?: 0L
            } else {
                utcFmt.parse(clean.take(14))?.time ?: 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun findNowAndNext(progs: List<Programme>): Pair<Programme?, Programme?> {
        if (progs.isEmpty()) return null to null
        val nowMs = System.currentTimeMillis()
        val nowIdx = progs.indexOfFirst { nowMs in it.startMs until it.stopMs }
        if (nowIdx >= 0) {
            return progs[nowIdx] to progs.getOrNull(nowIdx + 1)
        }
        val upcomingIdx = progs.indexOfFirst { it.startMs >= nowMs }
        return if (upcomingIdx >= 0) {
            null to progs[upcomingIdx]
        } else {
            null to null
        }
    }

    private fun saveDiskCache(context: Context, fileName: String, data: Map<String, List<Programme>>) {
        try {
            val root = JSONObject()
            for ((chId, progs) in data) {
                val arr = JSONArray()
                for (p in progs) {
                    arr.put(JSONObject().apply {
                        put("s", p.startMs)
                        put("e", p.stopMs)
                        put("t", p.title)
                        if (p.desc.isNotEmpty()) put("d", p.desc)
                    })
                }
                root.put(chId, arr)
            }
            File(context.filesDir, fileName).writeText(root.toString())
        } catch (e: Exception) {
            Log.w(TAG, "EPG disk save failed ($fileName): ${e.message}")
        }
    }

    private fun loadDiskCache(context: Context, fileName: String): Map<String, List<Programme>>? {
        return try {
            val file = File(context.filesDir, fileName)
            if (!file.exists()) return null
            val root = JSONObject(file.readText())
            val map = HashMap<String, List<Programme>>(root.length())
            val keys = root.keys()
            while (keys.hasNext()) {
                val chId = keys.next()
                val arr = root.optJSONArray(chId) ?: continue
                val list = ArrayList<Programme>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    list.add(
                        Programme(
                            xmltvId = chId,
                            startMs = o.optLong("s"),
                            stopMs = o.optLong("e"),
                            title = o.optString("t"),
                            desc = o.optString("d", "")
                        )
                    )
                }
                if (list.isNotEmpty()) map[chId] = list
            }
            map
        } catch (_: Exception) {
            null
        }
    }
}
