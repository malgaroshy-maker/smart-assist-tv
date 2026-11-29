package com.tv.smartassist

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fast-first Gemini Interactions API client (`v1beta/interactions`):
 * - Uses IPv4-first DNS + HTTP/2 connection pooling + 4.5s fail-fast read timeout.
 * - Uses `gemini-3.5-flash-lite` (`thinking_level="minimal"`) with automatic 503/429
 *   fallback to `gemini-3.1-flash-lite` and `gemini-4-hydrogen`.
 * - Supports grounded Wizzi Movie/Series picking, Live TV, EPG, and SmartTube routing.
 * - Reserves `gemini-3.8-flash-lite-tts` (10 RPD) for long answers (> 100 chars).
 */
object GeminiClient {

    data class AssistantDecision(
        val transcript: String,
        val language: String,
        val action: String,
        val packageName: String,
        val query: String,
        val player: String,
        val param: String,
        val reply: String,
        val modelUsed: String
    )

    data class CatalogPickResult(
        val ids: List<String>,
        val summary: String,
        val modelUsed: String
    )

    private const val TAG = "SmartAssistGemini"
    private const val HOST = "generativelanguage.googleapis.com"
    private const val INTERACTIONS_URL = "https://$HOST/v1beta/interactions"
    private const val HYDROGEN_COOLDOWN_MS = 90_000L
    private const val FAST_COOLDOWN_MS = 30_000L
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var hydrogenCooldownUntilMs = 0L

    @Volatile
    private var fastPrimaryCooldownUntilMs = 0L

    private val warmExecutor = Executors.newSingleThreadExecutor()

    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            val v4 = all.filterIsInstance<Inet4Address>()
            return if (v4.isNotEmpty()) v4 else all
        }
    }

    private class TimingListener : EventListener() {
        private var startNs = 0L
        private var dnsStartNs = 0L
        private var connStartNs = 0L
        private var reqStartNs = 0L
        private var dnsMs = 0L
        private var connMs = 0L
        private var ttfbMs = 0L

        override fun callStart(call: Call) {
            startNs = System.nanoTime()
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsStartNs = System.nanoTime()
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsMs = (System.nanoTime() - dnsStartNs) / 1_000_000L
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connStartNs = System.nanoTime()
        }

        override fun connectEnd(
            call: Call,
            inetSocketAddress: InetSocketAddress,
            proxy: Proxy,
            protocol: Protocol?
        ) {
            connMs = (System.nanoTime() - connStartNs) / 1_000_000L
        }

        override fun requestBodyEnd(call: Call, byteCount: Long) {
            reqStartNs = System.nanoTime()
        }

        override fun responseHeadersStart(call: Call) {
            if (reqStartNs > 0L) {
                ttfbMs = (System.nanoTime() - reqStartNs) / 1_000_000L
            }
        }

        override fun callEnd(call: Call) {
            val totalMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.i(TAG, "HTTP timing: dns=${dnsMs}ms conn=${connMs}ms ttfb=${ttfbMs}ms total=${totalMs}ms")
        }
    }

    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .eventListenerFactory { TimingListener() }
        .connectionPool(ConnectionPool(4, 5, TimeUnit.MINUTES))
        .connectTimeout(4, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()

    // Fail-fast client for primary 3.5-flash-lite calls so stalls switch quickly to 3.1-flash-lite
    private val fastClient: OkHttpClient = baseClient.newBuilder()
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .callTimeout(5500, TimeUnit.MILLISECONDS)
        .build()

    private val ttsClient: OkHttpClient = baseClient.newBuilder()
        .callTimeout(5, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    fun warmUp() {
        warmExecutor.execute {
            try {
                ipv4FirstDns.lookup(HOST)
                val req = Request.Builder().url("https://$HOST/").head().build()
                baseClient.newCall(req).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun analyzeVoice(
        context: Context,
        apiKey: String,
        wavBytes: ByteArray,
        appCatalogText: String
    ): Result<AssistantDecision> = withContext(Dispatchers.IO) {
        val fastModel = ConfigStore.getFastModel(context)
        val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val systemPrompt = buildSystemPrompt(appCatalogText)

        val candidates = buildOrderedFastCandidates(context, fastModel)
        var lastError: Exception? = null

        for ((idx, model) in candidates.withIndex()) {
            try {
                val thinkingLevel = if (model.startsWith("gemini-4")) "low" else "minimal"
                val payload = JSONObject().apply {
                    put("model", model)
                    put("store", false)
                    put("system_instruction", systemPrompt)
                    put("input", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", "Transcribe and return JSON.")
                        })
                        put(JSONObject().apply {
                            put("type", "audio")
                            put("data", base64Audio)
                            put("mime_type", "audio/wav")
                        })
                    })
                    put("generation_config", JSONObject().apply {
                        put("thinking_level", thinkingLevel)
                    })
                    put("response_format", JSONObject().apply {
                        put("type", "text")
                        put("mime_type", "application/json")
                        put("schema", buildResponseSchema())
                    })
                }

                val http = if (idx == 0 && candidates.size > 1) fastClient else baseClient
                val root = executeInteraction(http, apiKey, payload)
                val rawText = extractOutputText(root)
                val parsed = JSONObject(rawText)
                return@withContext Result.success(
                    AssistantDecision(
                        transcript = parsed.optString("transcript", "").trim(),
                        language = parsed.optString("language", "en").trim().ifEmpty { "en" },
                        action = parsed.optString("action", "answer").trim(),
                        packageName = parsed.optString("package_name", "").trim(),
                        query = parsed.optString("query", "").trim(),
                        player = parsed.optString("player", "smarttube").trim().ifEmpty { "smarttube" },
                        param = parsed.optString("param", "").trim(),
                        reply = parsed.optString("reply", "").trim(),
                        modelUsed = model
                    )
                )
            } catch (e: ApiHttpException) {
                lastError = e
                Log.w(TAG, "analyzeVoice failed on $model (${e.statusCode}): ${e.message}")
                markCooldown(context, model, fastModel, e.statusCode)
                if (e.statusCode == 429 || e.statusCode >= 500) continue
                return@withContext Result.failure(e)
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "analyzeVoice timeout/error on $model: ${e.message}")
                if (model == fastModel) {
                    fastPrimaryCooldownUntilMs = System.currentTimeMillis() + FAST_COOLDOWN_MS
                }
                continue
            }
        }
        Result.failure(lastError ?: IllegalStateException("All models failed"))
    }

    suspend fun pickFromCatalog(
        context: Context,
        apiKey: String,
        itemType: String,
        criteria: String,
        language: String,
        count: Int,
        catalogSlice: String
    ): CatalogPickResult? = withContext(Dispatchers.IO) {
        val fastModel = ConfigStore.getFastModel(context)
        val candidates = buildOrderedFastCandidates(context, fastModel)
        val prompt = """
Pick exactly $count best $itemType(s) from the catalog list below matching: "${criteria.ifBlank { "popular recent" }}".
Return ONLY IDs present in the list, plus a brief natural spoken summary (plain text, no markdown) in language '$language'.

Catalog:
$catalogSlice
        """.trimIndent()

        val schema = JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("picked_ids", JSONObject().apply {
                    put("type", "array")
                    put("items", JSONObject().put("type", "string"))
                })
                put("summary", JSONObject().put("type", "string"))
            })
            put("required", JSONArray(listOf("picked_ids", "summary")))
        }

        for ((idx, model) in candidates.withIndex()) {
            try {
                val payload = JSONObject().apply {
                    put("model", model)
                    put("store", false)
                    put("input", prompt)
                    put("generation_config", JSONObject().apply {
                        put("thinking_level", if (model.startsWith("gemini-4")) "low" else "minimal")
                    })
                    put("response_format", JSONObject().apply {
                        put("type", "text")
                        put("mime_type", "application/json")
                        put("schema", schema)
                    })
                }
                val http = if (idx == 0 && candidates.size > 1) fastClient else baseClient
                val root = executeInteraction(http, apiKey, payload)
                val parsed = JSONObject(extractOutputText(root))
                val idsJson = parsed.optJSONArray("picked_ids") ?: JSONArray()
                val ids = ArrayList<String>(idsJson.length())
                for (i in 0 until idsJson.length()) {
                    val v = idsJson.optString(i, "").trim()
                    if (v.isNotEmpty()) ids.add(v)
                }
                val summary = parsed.optString("summary", "").trim()
                if (ids.isNotEmpty()) {
                    return@withContext CatalogPickResult(ids, summary, model)
                }
            } catch (e: ApiHttpException) {
                markCooldown(context, model, fastModel, e.statusCode)
                if (e.statusCode == 429 || e.statusCode >= 500) continue
                break
            } catch (_: Exception) {
                continue
            }
        }
        null
    }

    suspend fun answerDeepOrSearch(
        context: Context,
        apiKey: String,
        query: String,
        language: String
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        val prompt = "Answer concisely in 1-3 natural spoken sentences in '$language' (plain text, no markdown, TV TTS ready): $query"

        val now = System.currentTimeMillis()
        if (ConfigStore.isHydrogenAllowedToday(context) && now >= hydrogenCooldownUntilMs) {
            try {
                val hPayload = JSONObject().apply {
                    put("model", ConfigStore.DEEP_MODEL)
                    put("store", false)
                    put("input", prompt)
                    put("generation_config", JSONObject().apply {
                        put("thinking_level", "low")
                    })
                }
                val text = extractOutputText(executeInteraction(fastClient, apiKey, hPayload)).trim()
                if (text.isNotEmpty()) return@withContext text to ConfigStore.DEEP_MODEL
            } catch (e: ApiHttpException) {
                Log.w(TAG, "Hydrogen fallback (${e.statusCode}): ${e.message}")
                if (e.statusCode == 429) ConfigStore.disableHydrogenForToday(context)
                else hydrogenCooldownUntilMs = System.currentTimeMillis() + HYDROGEN_COOLDOWN_MS
            } catch (_: Exception) {
                hydrogenCooldownUntilMs = System.currentTimeMillis() + HYDROGEN_COOLDOWN_MS
            }
        }

        for (fallbackModel in listOf(ConfigStore.FAST_MODEL, ConfigStore.BACKUP_FAST_MODEL)) {
            try {
                val fallbackPayload = JSONObject().apply {
                    put("model", fallbackModel)
                    put("store", false)
                    put("input", prompt)
                    put("generation_config", JSONObject().apply {
                        put("thinking_level", "low")
                    })
                }
                val text = extractOutputText(executeInteraction(baseClient, apiKey, fallbackPayload)).trim()
                if (text.isNotEmpty()) return@withContext text to fallbackModel
            } catch (_: Exception) {
            }
        }
        return@withContext null
    }

    suspend fun synthesizeSpeech(
        context: Context,
        apiKey: String,
        text: String,
        language: String
    ): ByteArray? = withContext(Dispatchers.IO) {
        // Reserve 10 RPD neural TTS quota strictly for longer answers (> 100 chars)
        if (text.isBlank() || text.length <= 100 || !ConfigStore.isNeuralTtsAllowedToday(context)) {
            return@withContext null
        }
        return@withContext try {
            val style = when (language.lowercase().take(2)) {
                "ar" -> "clear, warm Arabic TV assistant"
                "fr" -> "clear, warm French TV assistant"
                else -> "clear, warm TV assistant"
            }
            val payload = JSONObject().apply {
                put("model", ConfigStore.TTS_MODEL)
                put("store", false)
                put("input", JSONArray().put(JSONObject().apply {
                    put("type", "user_input")
                    put("content", JSONArray().put(JSONObject().apply {
                        put("type", "text")
                        put("text", text)
                        put("annotations", JSONArray().put(JSONObject().apply {
                            put("type", "speech_metadata")
                            put("style", style)
                        }))
                    }))
                }))
                put("response_format", JSONObject().put("type", "audio"))
                put("generation_config", JSONObject().apply {
                    put("speech_config", JSONArray().put(JSONObject().put("voice", "Kore")))
                })
            }
            extractOutputAudio(executeInteraction(ttsClient, apiKey, payload))
        } catch (e: ApiHttpException) {
            if (e.statusCode == 429) {
                Log.w(TAG, "Neural TTS daily/RPM limit hit (429); switching to local TTS for today.")
                ConfigStore.disableNeuralTtsForToday(context)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun buildOrderedFastCandidates(context: Context, fastModel: String): List<String> {
        val now = System.currentTimeMillis()
        val list = LinkedHashSet<String>()
        if (now >= fastPrimaryCooldownUntilMs) {
            list.add(fastModel)
            list.add(ConfigStore.BACKUP_FAST_MODEL)
        } else {
            list.add(ConfigStore.BACKUP_FAST_MODEL)
            list.add(fastModel)
        }
        if (ConfigStore.isHydrogenAllowedToday(context) && now >= hydrogenCooldownUntilMs) {
            list.add(ConfigStore.DEEP_MODEL)
        }
        return list.toList()
    }

    private fun markCooldown(context: Context, model: String, fastModel: String, statusCode: Int) {
        if (model == fastModel && (statusCode == 429 || statusCode >= 500)) {
            fastPrimaryCooldownUntilMs = System.currentTimeMillis() + FAST_COOLDOWN_MS
        } else if (model == ConfigStore.DEEP_MODEL) {
            if (statusCode == 429) ConfigStore.disableHydrogenForToday(context)
            else hydrogenCooldownUntilMs = System.currentTimeMillis() + HYDROGEN_COOLDOWN_MS
        }
    }

    private class ApiHttpException(val statusCode: Int, message: String) : Exception(message)

    private fun executeInteraction(http: OkHttpClient, apiKey: String, payload: JSONObject): JSONObject {
        val request = Request.Builder()
            .url(INTERACTIONS_URL)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        http.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errMsg = try {
                    JSONObject(bodyStr).optJSONObject("error")?.optString("message") ?: bodyStr
                } catch (_: Exception) {
                    bodyStr
                }
                throw ApiHttpException(response.code, "Gemini HTTP ${response.code}: $errMsg")
            }
            return JSONObject(bodyStr)
        }
    }

    private fun extractOutputText(root: JSONObject): String {
        val steps = root.optJSONArray("steps")
            ?: throw IllegalStateException("Missing steps in interaction response")
        val sb = StringBuilder()
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optString("type") != "model_output") continue
            val content = step.optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val item = content.optJSONObject(j) ?: continue
                if (item.optString("type") == "text") {
                    sb.append(item.optString("text", ""))
                }
            }
        }
        return sb.toString()
    }

    private fun extractOutputAudio(root: JSONObject): ByteArray? {
        val steps = root.optJSONArray("steps") ?: return null
        for (i in steps.length() - 1 downTo 0) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optString("type") != "model_output") continue
            val content = step.optJSONArray("content") ?: continue
            for (j in content.length() - 1 downTo 0) {
                val item = content.optJSONObject(j) ?: continue
                if (item.optString("type") == "audio") {
                    val b64 = item.optString("data", "")
                    if (b64.isNotEmpty()) {
                        return Base64.decode(b64, Base64.DEFAULT)
                    }
                }
            }
        }
        return null
    }

    private fun buildSystemPrompt(appCatalogText: String): String {
        return """
Smart Assist for Android TV in Algeria/Libya (Arabic, Darija, French, English, mixed).
Transcribe speech into "transcript", set "language" ("ar"|"fr"|"en"), pick one "action":
- "launch_app": Open installed app -> exact "package_name" from Apps list, "reply" empty.
- "close_app": Close/kill app(s). Named app -> "package_name"; "close this app"/"exit" -> "package_name"="current"; "close all" -> "param"="all". "reply" empty.
- "play_live_channel": Watch a live TV channel on Wizzi IPTV (beIN Sports, MBC, Al Jazeera, Al Arabiya, Sky News, Libya, Spacetoon, OSN, etc.) -> clean channel name in "query" (prefer Latin e.g. "beIN Sports 1", "MBC 1", "Al Jazeera"). Set "param"="hd" ONLY if user asks for HD/normal (default 4K). Note: for match highlights/clips/songs OR if user says "on SmartTube"/"on YouTube", use "search_video" instead.
- "channel_epg": Ask what's on a live TV channel OR find what channel/time airs a team, match, or show (e.g. "what's on beIN Sports 2?", "where is Barcelona playing?", "play the Barcelona match"). Put channel or team/show name in "query"; set "param"="play" ONLY if user wants to play/open it now, else "".
- "play_movie": Watch/play a movie on Wizzi/IPTV -> movie title or "random" in "query".
- "recommend_movie": Suggest movies from Wizzi catalog -> filters (genre/year/language/mood) in "query"; "param"="play" ONLY if user asked to play immediately, else "list".
- "play_series": Watch or resume a TV series on Wizzi -> series title in "query" (empty if "next episode"/"continue"). Set "param": "next" for next episode, "s<S>e<E>" (e.g. "s2e3"), "e<E>" (e.g. "e5"), or "" for auto-resume/S01E01.
- "recommend_series": Suggest series from Wizzi (Arabic, Ramadan 2024-2026, Turkish, Foreign, Cartoons) -> filters in "query"; "param"="play" ONLY if asked to play right away, else "list".
- "browse_wizzi": List available Wizzi channels/categories/series/movies OR refresh catalog -> "param"="live"|"series"|"movies"|"refresh", category/keywords in "query".
- "search_video": Play/search YouTube/SmartTube video, highlights, song, clip -> clean "query", "player"="smarttube" (or "youtube" if explicitly named).
- "control_volume": "param"="up"|"down"|"mute"|"unmute"|"set:<0-100>".
- "media_control": "param"="play_pause"|"next"|"previous"|"stop".
- "switch_input": "param"="hdmi1"|"hdmi2"|"hdmi3"|"hdmi4"|"av"|"tv".
- "navigate_tv": "param"="home".
- "open_settings": "param"="settings"|"wifi"|"bluetooth"|"apps"|"display"|"sound".
- "web_search"|"deep_answer": Needs real-time web or complex reasoning -> clean question in "query".
- "answer": Direct simple Q&A -> 1-2 short plain-text sentences in "reply" in user's language.
If silence/unintelligible: "transcript"="", "action"="answer", short polite retry in "reply".

Apps (Label | pkg | aliases):
$appCatalogText
        """.trimIndent()
    }

    private fun buildResponseSchema(): JSONObject {
        return JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                put("transcript", JSONObject().put("type", "string"))
                put("language", JSONObject().put("type", "string"))
                put("action", JSONObject().apply {
                    put("type", "string")
                    put("enum", JSONArray(listOf(
                        "launch_app",
                        "close_app",
                        "play_live_channel",
                        "channel_epg",
                        "play_movie",
                        "recommend_movie",
                        "play_series",
                        "recommend_series",
                        "browse_wizzi",
                        "search_video",
                        "control_volume",
                        "media_control",
                        "switch_input",
                        "navigate_tv",
                        "open_settings",
                        "web_search",
                        "deep_answer",
                        "answer"
                    )))
                })
                put("package_name", JSONObject().put("type", "string"))
                put("query", JSONObject().put("type", "string"))
                put("player", JSONObject().put("type", "string"))
                put("param", JSONObject().put("type", "string"))
                put("reply", JSONObject().put("type", "string"))
            })
            put("required", JSONArray(listOf("transcript", "language", "action", "reply")))
        }
    }
}
