package com.tv.smartassist

import android.content.Context
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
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
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        // HTTP/2 pings detect sockets that died while the TV was in standby / Wi-Fi was asleep.
        .pingInterval(4, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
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

    // Neural TTS must finish within 1500 ms, otherwise the call is cancelled and local TTS is used (A4)
    private val ttsClient: OkHttpClient = baseClient.newBuilder()
        .callTimeout(1500, TimeUnit.MILLISECONDS)
        .readTimeout(1500, TimeUnit.MILLISECONDS)
        .build()

    // Grounded (Google Search) calls are slower than plain ones
    private val groundedClient: OkHttpClient = baseClient.newBuilder()
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(11, TimeUnit.SECONDS)
        .build()

    private const val HEDGE_MS = 2500L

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
    ): Result<AssistantDecision> {
        val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val input = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", "Transcribe and return JSON."))
            put(JSONObject().put("type", "audio").put("data", base64Audio).put("mime_type", "audio/wav"))
        }
        return analyze(context, apiKey, input, appCatalogText)
    }

    /** Same decision pipeline as voice, but the user's words arrive as typed text (TEST_TEXT hook). */
    suspend fun analyzeText(
        context: Context,
        apiKey: String,
        text: String,
        lang: String?,
        appCatalogText: String
    ): Result<AssistantDecision> {
        val hint = if (lang.isNullOrBlank()) "" else " (language: $lang)"
        val input = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", "The user typed this command$hint. Use it verbatim as the transcript and return JSON.\n$text"))
        }
        return analyze(context, apiKey, input, appCatalogText)
    }

    /**
     * Plain dictation for keyboards and app search boxes (the system speech-to-text service): returns exactly what
     * was said, Arabic in Arabic script and English in Latin script, or "" when nothing intelligible was spoken.
     */
    suspend fun transcribe(context: Context, apiKey: String, wavBytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        val input = JSONArray().apply {
            put(JSONObject().put("type", "text").put("text",
                "Transcribe the speech in this audio exactly, for typing into a text field. " +
                    "Write Arabic in Arabic script and English in Latin script, keeping mixed-language words as spoken. " +
                    "Output only the transcript: no quotes, no labels, no translation, no trailing period unless spoken. " +
                    "If there is no intelligible speech, output nothing."))
            put(JSONObject().put("type", "audio").put("data", Base64.encodeToString(wavBytes, Base64.NO_WRAP)).put("mime_type", "audio/wav"))
        }
        val candidates = buildOrderedFastCandidates(context, ConfigStore.getFastModel(context))
        try {
            val (text, _) = hedged(
                candidates, HEDGE_MS,
                attempt = { model, calls ->
                    val payload = JSONObject().apply {
                        put("model", model)
                        put("store", false)
                        put("input", input)
                        put("generation_config", JSONObject().put("thinking_level", if (model.startsWith("gemini-4")) "low" else "minimal"))
                    }
                    val http = if (model == candidates.first() && candidates.size > 1) fastClient else baseClient
                    extractOutputText(executeInteraction(http, apiKey, payload, calls)).trim().trim('"', '“', '”').trimEnd('.', '。', '۔')
                },
                onError = { model, e -> Log.w(TAG, "transcribe failed on $model: ${Redact.text(e.message)}") }
            )
            Result.success(text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** Drops pooled sockets (stale after standby / Wi-Fi reconnect) and re-warms DNS + TLS. */
    fun resetConnections() {
        try { baseClient.connectionPool.evictAll() } catch (_: Exception) {}
        try { XtreamClient.sharedHttpClient.connectionPool.evictAll() } catch (_: Exception) {}
        warmUp()
    }

    private suspend fun analyze(
        context: Context,
        apiKey: String,
        userInput: JSONArray,
        appCatalogText: String
    ): Result<AssistantDecision> {
        val first = analyzeOnce(context, apiKey, userInput, appCatalogText)
        val err = first.exceptionOrNull() ?: return first
        if (err is ApiHttpException) return first
        // Network-level failure (timeout / reset): the pooled connection was probably dead. Fresh sockets, one retry.
        Log.w(TAG, "analyze network failure, resetting connections and retrying once: ${Redact.text(err.message)}")
        try { baseClient.connectionPool.evictAll() } catch (_: Exception) {}
        return analyzeOnce(context, apiKey, userInput, appCatalogText)
    }

    private suspend fun analyzeOnce(
        context: Context,
        apiKey: String,
        userInput: JSONArray,
        appCatalogText: String
    ): Result<AssistantDecision> = withContext(Dispatchers.IO) {
        val fastModel = ConfigStore.getFastModel(context)
        val systemPrompt = buildSystemPrompt(appCatalogText, ConversationState.promptBlock())
        val candidates = buildOrderedFastCandidates(context, fastModel)
        try {
            val (parsed, model) = hedged(
                candidates, HEDGE_MS,
                attempt = { model, calls ->
                    val thinkingLevel = if (model.startsWith("gemini-4")) "low" else "minimal"
                    val payload = JSONObject().apply {
                        put("model", model)
                        put("store", false)
                        put("system_instruction", systemPrompt)
                        put("input", userInput)
                        put("generation_config", JSONObject().put("thinking_level", thinkingLevel))
                        put("response_format", JSONObject().apply {
                            put("type", "text")
                            put("mime_type", "application/json")
                            put("schema", buildResponseSchema())
                        })
                    }
                    val http = if (model == candidates.first() && candidates.size > 1) fastClient else baseClient
                    JSONObject(extractOutputText(executeInteraction(http, apiKey, payload, calls)))
                },
                onError = { model, e ->
                    Log.w(TAG, "analyze failed on $model: ${Redact.text(e.message)}")
                    if (e is ApiHttpException) {
                        markCooldown(context, model, fastModel, e.statusCode)
                    } else {
                        try { baseClient.connectionPool.evictAll() } catch (_: Exception) {}
                    }
                    if (e !is ApiHttpException && model == fastModel) {
                        fastPrimaryCooldownUntilMs = System.currentTimeMillis() + FAST_COOLDOWN_MS
                    }
                }
            )
            Result.success(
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
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private class Outcome<T>(val model: String, val value: T?, val error: Exception?)

    /**
     * Hedged fallback (A4): the primary model starts immediately; if it has produced nothing after [hedgeMs]
     * (or fails sooner) the next candidate is fired in parallel and the first successful answer wins.
     * Losing in-flight HTTP calls are cancelled.
     */
    private suspend fun <T : Any> hedged(
        candidates: List<String>,
        hedgeMs: Long,
        attempt: (String, MutableList<Call>) -> T,
        onError: (String, Exception) -> Unit
    ): Pair<T, String> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val results = Channel<Outcome<T>>(Channel.UNLIMITED)
        val calls: MutableList<Call> = Collections.synchronizedList(ArrayList())
        var launched = 0
        var finished = 0
        var lastErr: Exception? = null

        fun launchNext() {
            val m = candidates[launched++]
            scope.launch {
                try {
                    results.trySend(Outcome(m, attempt(m, calls), null))
                } catch (e: Exception) {
                    results.trySend(Outcome<T>(m, null, e))
                }
            }
        }

        try {
            launchNext()
            while (true) {
                val o: Outcome<T>? = if (launched < candidates.size) {
                    withTimeoutOrNull(hedgeMs) { results.receive() }
                } else {
                    results.receive()
                }
                if (o == null) {
                    launchNext()
                    continue
                }
                finished++
                val v = o.value
                if (o.error == null && v != null) return v to o.model
                val err = o.error ?: IllegalStateException("empty result")
                lastErr = err
                onError(o.model, err)
                if (launched < candidates.size) {
                    launchNext()
                } else if (finished >= launched) {
                    throw lastErr
                }
            }
        } finally {
            scope.cancel()
            synchronized(calls) { calls.forEach { try { it.cancel() } catch (_: Exception) {} } }
        }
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

    /**
     * One structured JSON answer from the fast models (no hedging): used by the App Pilot to choose the next
     * UI action. Returns null when every candidate model failed.
     */
    suspend fun structuredStep(
        context: Context,
        apiKey: String,
        prompt: String,
        schema: JSONObject
    ): JSONObject? = withContext(Dispatchers.IO) {
        val fastModel = ConfigStore.getFastModel(context)
        val candidates = buildOrderedFastCandidates(context, fastModel)
        for ((idx, model) in candidates.withIndex()) {
            try {
                val payload = JSONObject().apply {
                    put("model", model)
                    put("store", false)
                    put("input", prompt)
                    put("generation_config", JSONObject().put("thinking_level", if (model.startsWith("gemini-4")) "low" else "minimal"))
                    put("response_format", JSONObject().apply {
                        put("type", "text")
                        put("mime_type", "application/json")
                        put("schema", schema)
                    })
                }
                val http = if (idx == 0 && candidates.size > 1) fastClient else baseClient
                return@withContext JSONObject(extractOutputText(executeInteraction(http, apiKey, payload)))
            } catch (e: ApiHttpException) {
                markCooldown(context, model, fastModel, e.statusCode)
                if (e.statusCode == 429 || e.statusCode >= 500) continue
                break
            } catch (e: Exception) {
                Log.w(TAG, "structuredStep failed on $model: ${Redact.text(e.message)}")
                continue
            }
        }
        null
    }

    private fun nowString(): String {
        val f = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US)
        f.timeZone = TimeZone.getTimeZone("Africa/Tripoli")
        return f.format(Date())
    }

    /**
     * web_search / deep_answer / series_info: Google Search grounded answer (`tools: [{type: google_search}]`,
     * no response schema). [facts] carries verified Wizzi data (e.g. season/episode counts) for the model.
     */
    suspend fun answerDeepOrSearch(
        context: Context,
        apiKey: String,
        query: String,
        language: String,
        facts: String = ""
    ): Pair<String, String>? = withContext(Dispatchers.IO) {
        val factsLine = if (facts.isBlank()) "" else "Verified facts from the user's IPTV provider: $facts\n"
        val prompt = "Current date/time: ${nowString()} (Tripoli, Libya). Answer concisely in 1-3 natural spoken sentences in " +
            "'$language' (plain text, no markdown, no URLs, TV TTS ready). If you used web results, name the source briefly " +
            "(for example \"according to Kooora\").\n$factsLine" + "Question: $query"
        val tools = JSONArray().put(JSONObject().put("type", "google_search"))

        fun payloadFor(model: String) = JSONObject().apply {
            put("model", model)
            put("store", false)
            put("input", prompt)
            put("tools", tools)
            put("generation_config", JSONObject().put("thinking_level", "low"))
        }

        val now = System.currentTimeMillis()
        if (ConfigStore.isHydrogenAllowedToday(context) && now >= hydrogenCooldownUntilMs) {
            try {
                val text = extractOutputText(executeInteraction(groundedClient, apiKey, payloadFor(ConfigStore.DEEP_MODEL))).trim()
                if (text.isNotEmpty()) return@withContext text to ConfigStore.DEEP_MODEL
            } catch (e: ApiHttpException) {
                Log.w(TAG, "Hydrogen fallback (${e.statusCode}): ${Redact.text(e.message)}")
                if (e.statusCode == 429) ConfigStore.disableHydrogenForToday(context)
                else hydrogenCooldownUntilMs = System.currentTimeMillis() + HYDROGEN_COOLDOWN_MS
            } catch (_: Exception) {
                hydrogenCooldownUntilMs = System.currentTimeMillis() + HYDROGEN_COOLDOWN_MS
            }
        }

        if (System.currentTimeMillis() >= groundingCooldownUntilMs) for (fallbackModel in listOf(ConfigStore.FAST_MODEL, ConfigStore.BACKUP_FAST_MODEL)) {
            try {
                val root = executeInteraction(groundedClient, apiKey, payloadFor(fallbackModel))
                val text = extractOutputText(root).trim()
                if (text.isNotEmpty()) return@withContext text to fallbackModel
                Log.w(TAG, "Grounded empty on $fallbackModel: " + Redact.text(root.toString().take(600)))
            } catch (e: Exception) {
                Log.w(TAG, "Grounded failed on $fallbackModel: " + Redact.text(e.message))
            }
        }
        // Search grounding quota exhausted (free tier): answer from model knowledge, flagged as not live.
        groundingCooldownUntilMs = System.currentTimeMillis() + GROUNDING_COOLDOWN_MS
        val offlinePrompt = prompt + "\nWeb search is unavailable right now. Answer from your own knowledge and start with " +
            (if (language.startsWith("ar")) "\"بدون بحث مباشر،\"" else "\"Without a live search,\"") +
            ". If the question needs today's information you cannot know, say so briefly."
        for (fallbackModel in listOf(ConfigStore.FAST_MODEL, ConfigStore.BACKUP_FAST_MODEL)) {
            try {
                val p = JSONObject().apply {
                    put("model", fallbackModel); put("store", false); put("input", offlinePrompt)
                    put("generation_config", JSONObject().put("thinking_level", "low"))
                }
                val text = extractOutputText(executeInteraction(baseClient, apiKey, p)).trim()
                if (text.isNotEmpty()) return@withContext text to "$fallbackModel (no search)"
            } catch (e: Exception) {
                Log.w(TAG, "Offline answer failed on $fallbackModel: " + Redact.text(e.message))
            }
        }
        return@withContext null
    }

    @Volatile
    private var groundingCooldownUntilMs = 0L
    private const val GROUNDING_COOLDOWN_MS = 15 * 60_000L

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

    private fun executeInteraction(
        http: OkHttpClient,
        apiKey: String,
        payload: JSONObject,
        calls: MutableList<Call>? = null
    ): JSONObject {
        val request = Request.Builder()
            .url(INTERACTIONS_URL)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = http.newCall(request)
        calls?.add(call)
        call.execute().use { response ->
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

    private fun buildSystemPrompt(appCatalogText: String, contextBlock: String): String {
        val ctx = if (contextBlock.isBlank()) "" else "\nConversation context (last 10 min; use it to resolve \"it\", \"this\", \"the second one\", \"next\"):\n$contextBlock\n"
        return """
Smart Assist for Android TV in Libya/Algeria (Arabic, Darija, French, English, mixed). Now: ${nowString()} (Tripoli).
Transcribe speech into "transcript", set "language" ("ar"|"fr"|"en"), pick one "action":
The user speaks LIBYAN Arabic (Tripoli dialect) by default, over a TV remote mic: audio may be quiet, clipped or have gaps. Expect Libyan words, do not force them into Standard or Egyptian Arabic, and prefer the most likely TV command. Glossary: نبي/نبّي/انبي = I want; شن/شنو/شني = what; توا = now; وين = where; وقتاش/امتى/متين = when; قداش = how much/many; كيفاش = how; هلبا = a lot; باهي = ok; غدوة = tomorrow; البارح = yesterday; الليلة = tonight; حطلي/شغللي/ولعلي/دير/ديرلي = play/put on for me; وريني/فرجني = show me; سكّر/قفّل = close; طفّي = turn off; علّي/زيد الصوت = volume up; وطّي/نقّص الصوت = volume down; اسكت/اكتم = mute; ماتش/طرح = match; حلقة = episode; الجاية/اللي بعدها = next; يا خوي/يا أخونا/عليك الله = filler, ignore it. Reply in simple Arabic that a Libyan understands.
- "launch_app": Open installed app -> exact "package_name" from Apps list, "reply" empty. ONLY when the spoken name is in the Apps list. Otherwise "افتح/شغل <name>" means a series, movie or live channel. Write Western titles in their original English spelling (e.g. "سايلو"/"سيلو" -> "Silo", "دارك" -> "Dark"); a year such as 2023 is not part of the title.
- "close_app": Close/kill app(s). Named app -> "package_name"; "close this app"/"exit" -> "package_name"="current"; "close all" -> "param"="all". "reply" empty. For a named app (سكر/قفل/اقفل <app>) and for "stop everything" prefer "stop_apps".
- "stop_apps": force-stop apps that keep playing sound after Home. "param"="all" ("سكر كل شي", "اقفل كل التطبيقات", "stop everything", "close all apps"); "param"="playing" ("وقف اللي يشتغل", "stop whatever is playing"); "param"="status" ("شنو اللي يشتغل؟", "what is playing", "من يشغل صوت"); a named app ("سكر دراما لايف", "close Drama Live", "اقفل آية") -> "package_name" = exact package from the Apps list, "param"="" ; auto-stop 30 s after Home: "وقف الإيقاف التلقائي" / "turn off auto stop" -> "param"="auto_off"; "شغل الإيقاف التلقائي" / "turn auto stop on" -> "param"="auto_on". "reply" empty.
- "play_live_channel": Watch a live TV channel on Wizzi IPTV (beIN Sports, MBC, Al Jazeera, Al Arabiya, Sky News, Libya, Spacetoon, OSN, etc.) -> clean channel name in "query" (prefer Latin e.g. "beIN Sports 1", "MBC 1", "Al Jazeera"). "param"="hd" ONLY if user asks for HD/normal (default 4K). Highlights/clips/songs or "on SmartTube/YouTube" -> "search_video".
- "channel_epg": ANY question about what is on a channel, or about a team / match / kickoff time / which channel shows a match ("when does Barcelona play", "متى مباراة برشلونة", "where is the Real Madrid game") -> team/channel/show in "query"; "param"="play" ONLY if user wants to open it now, else "". NEVER use deep_answer for match times.
- "remind_match": "remind me when <team> plays" -> team in "query" in ENGLISH (reminder 5 min before kickoff).
- "next_match": "when is <team>'s next match", "upcoming matches/fixtures of <team>", "متى مباراة برشلونة القادمة", "مواعيد مباريات الأهلي" -> team name in ENGLISH Latin letters in "query" (e.g. "Barcelona", "Al Ahly", "Real Madrid"). Use this (not channel_epg) whenever the user asks about a team's NEXT/upcoming/future match or fixtures.
- "sports_today": "what matches are on tonight/today" (digest of beIN / AD Sports games). If the user also wants to WATCH one now ("is there a match now, play it", "في ماتش توا؟ شغله") set "param"="play".
- "play_movie": Watch a movie on Wizzi -> title or "random" in "query".
- "recommend_movie": Suggest movies -> filters in "query"; "param"="play" ONLY if asked to play immediately, else "list".
- "play_series": Watch/resume a series on Wizzi -> title in "query" (empty = the series in context/last watched). "param": "next" (next episode), "latest" (newest episode of the last season), "s<S>e<E>" (e.g. "s2e3"), "e<E>", or "" (resume where I stopped).
- "series_info": questions about a series (how many seasons/episodes, what is it about, cast) -> series title in "query" (empty = series in context).
- "recommend_series": Suggest series (Arabic, Ramadan, Turkish, Foreign, Cartoons) -> filters in "query"; "param"="play" ONLY if asked to play now, else "list".
- "continue_watching": "continue watching", "what was I watching", "كمل المسلسل", "كمل الفيلم" -> list of the 5 most recent unfinished items.
- "favorites": "param"="add" (add current/named channel to favourites; channel in "query" or empty for current), "remove", or "list" ("my channels", "قنواتي").
- "pick_item": the user chooses from the list that was just shown ("the second one", "الثاني", "number 3") -> "param"=index "1".."6".
- "browse_wizzi": List Wizzi channels/categories/series/movies OR refresh -> "param"="live"|"series"|"movies"|"refresh", keywords in "query".
- "search_video": Play/search YouTube/SmartTube video, highlights, song, clip -> clean "query", "player"="smarttube" (or "youtube" if explicitly named).
- "control_volume": "param"="up"|"down"|"mute"|"unmute"|"set:<0-100>".
- "media_control": "param"="play_pause"|"next"|"previous"|"stop"|"seek:<+/-seconds>" (other apps such as SmartTube; if the built-in player is in the FOREGROUND use player_control). "next" = next video. Relative jumps: "skip 10 minutes"/"قدم 10 دقائق" -> "seek:+600", "ارجع دقيقة"/"back 30 seconds" -> "seek:-60"/"seek:-30", "skip the intro"/"فوت المقدمة" -> "seek:+90".
- "youtube_channel": open a YouTube CHANNEL in SmartTube ("open Al Jazeera's YouTube channel", "افتح قناة الجزيرة على يوتيوب", "قناة فلان على اليوتيوب") -> channel name in "query", your best-known official handle in "param" (e.g. "@aljazeera", "@AlArabiya", "@MrBeast"; empty if unsure). Not for live IPTV channels (those are play_live_channel).
- "smarttube_section": open a SmartTube/YouTube section -> "param"="subscriptions"|"history"|"playlists"|"channels"|"music"|"news"|"live"|"gaming"|"sports"|"shorts"|"home" ("my subscriptions"/"اشتراكاتي" -> subscriptions, "سجل المشاهدة"/"history" -> history).
- "switch_input": "param"="hdmi1"|"hdmi2"|"hdmi3"|"hdmi4"|"av"|"tv"; "the working/active HDMI" or "شغل الـ HDMI الشغال" -> "param"="auto".
- "sleep_timer": "turn off the TV in 30 minutes" -> "param"="<minutes>" (hours x60); seconds -> "param"="s<seconds>" (e.g. "after 5 seconds" -> "s5"); "turn off now" -> "param"="now"; "cancel the sleep timer" -> "param"="cancel".
- "prayer_times": prayer time questions (Tripoli) -> "param"="fajr"|"dhuhr"|"asr"|"maghrib"|"isha"|"sunrise"|"next"|"all"; "adhan banner on/off" -> "param"="banner_on"|"banner_off".
- "weather": "param"="today"|"tomorrow"|"rain" (add " tomorrow" for rain tomorrow, e.g. "rain tomorrow"); city name in ENGLISH Latin letters in "query" (e.g. "بنغازي" -> "Benghazi"; empty = Tripoli).
- "navigate_tv": "param"="home".
- "open_settings": "param"="settings"|"wifi"|"bluetooth"|"apps"|"display"|"sound".
- "web_search"|"deep_answer": needs real-time web facts (scores, results, news, prices) or complex reasoning -> clean question in "query".
- "answer": Direct simple Q&A -> 1-2 short plain-text sentences in "reply" in the user's language.
- "player_control": ONLY when the context says the built-in player is in the FOREGROUND and the user controls the video -> "param": "pause" | "play" | "seek:+30" / "seek:-30" (seconds, relative) | "seekto:20m" (jump to minute 20; also "seekto:1h5m") | "next_episode" | "prev_episode" | "subtitles:ar" / "subtitles:en" / "subtitles:off" | "audio:ar" / "audio:en" | "speed:1.25". "reply" empty. TV loudness is control_volume, not this.
- "my_teams": favourite teams for automatic match reminders -> "param"="add"|"remove"|"list"; team name in ENGLISH Latin letters in "query" (empty for list).
- "team_results": last results of a team ("how did Barcelona do", "نتائج برشلونة") -> team in ENGLISH in "query" (empty = the user's teams).
- "standings": league table ("La Liga table", "ترتيب الدوري الإنجليزي") -> "query" = ESPN league code: esp.1 (La Liga), eng.1 (Premier League), ita.1 (Serie A), ger.1 (Bundesliga), fra.1 (Ligue 1), uefa.champions, uefa.europa, ksa.1 (Saudi), ned.1, por.1, tur.1, usa.1.
- "app_pilot": the user NAMES an installed app to watch something in (AYA TV / آية, Drama Live / دراما لايف, Oscar / أوسكار / اوسكار = com.drama.mp4, Yacine...) -> "package_name" = exact package from the Apps list (or the spoken app name if it is not listed), "query" = the goal as "live match <teams>", "live channel <name>", "movie <title>" or "series <title> season 2 episode 1". Keep Arabic titles in Arabic and Western team/channel names in English. If no app is named, use play_live_channel / channel_epg / play_movie / play_series instead (Smart Assist then searches Wizzi and the apps together and asks the user which one).
- "app_status": "is AYA working?" / "هل آية شغالة؟" / "هل أوسكار يعمل" -> "package_name" = the app's package (empty = all three apps AYA, Drama Live, Oscar).
- "app_catalog": a QUESTION about what an app has, without asking to play ("what romantic comedy movies are on Oscar?", "شنو الأفلام الكوميدية في أوسكار؟", "what series does AYA have") -> "package_name" = the app's package, "query" = the kind/genre/criteria in English. Use app_pilot only when the user asks to PLAY/OPEN/WATCH something.
- "app_matches": "what matches are on Oscar today", "شنو المباريات على أوسكار اليوم", "مباريات اليوم في آية" -> "package_name" = the app's package; the answer is spoken from that app's match list.
- "popups_toggle": "وقف إغلاق الإعلانات" / "stop closing ads" -> "param"="off"; "شغل إغلاق الإعلانات" / "close ads automatically again" -> "param"="on".
If silence/unintelligible: "transcript"="", "action"="answer", short polite retry in "reply".

Examples (transcript -> action, query, param):
1. "متى مباراة برشلونة اليوم؟" -> channel_epg, "Barcelona", ""
2. "where is the Real Madrid game" -> channel_epg, "Real Madrid", ""
3. "play the Liverpool match" -> channel_epg, "Liverpool", "play"
4. "كم موسم في مسلسل Wednesday" -> series_info, "Wednesday", ""
5. "how many episodes does it have" (a series is in context) -> series_info, "", ""
6. "play the latest episode of Wednesday" -> play_series, "Wednesday", "latest"
7. "كمل المسلسل" -> continue_watching, "", ""
8. "remind me when Barcelona plays" -> remind_match, "Barcelona", ""
9. "turn off the TV in 30 minutes" -> sleep_timer, "", "30"
10. "when is Maghrib" -> prayer_times, "", "maghrib"
11. "switch to the working HDMI" -> switch_input, "", "auto"
12. "who won the Egypt match yesterday" -> web_search, "Egypt match result yesterday", ""
13. "افتح مسلسل سايلو" -> play_series, "Silo", ""
14. "افتح سيلو" (not in the Apps list) -> play_series, "Silo", ""
15. "نبي نتفرج على مسلسل دارك" -> play_series, "Dark", ""
16. "حطلي بي ان سبورت واحد" -> play_live_channel, "beIN Sports 1", ""
17. "وقتاش ماتش الأهلي طرابلس الجاي" -> next_match, "Al Ahly Tripoli", ""
18. "وطي الصوت شوية" -> control_volume, "", "down"
19. "طفي التلفزيون بعد نص ساعة" -> sleep_timer, "", "30"
20. "وقف" (player in foreground) -> player_control, "", "pause"
21. "كمل" (player in foreground) -> player_control, "", "play"
22. "رجع 30 ثانية" -> player_control, "", "seek:-30"
23. "روح للدقيقة 20" -> player_control, "", "seekto:20m"
24. "skip forward one minute" -> player_control, "", "seek:+60"
25. "الحلقة الجاية" (a series is playing in the player) -> player_control, "", "next_episode"
26. "ترجمة عربي" -> player_control, "", "subtitles:ar"
27. "turn the subtitles off" -> player_control, "", "subtitles:off"
28. "ضيف برشلونة لفرقي" -> my_teams, "Barcelona", "add"
29. "add Real Madrid to my teams" -> my_teams, "Real Madrid", "add"
30. "فرقي" -> my_teams, "", "list"
31. "ترتيب الدوري الإسباني" -> standings, "esp.1", ""
32. "how did Barcelona do lately" -> team_results, "Barcelona", ""
33. "شغل مباراة برشلونة على آية" -> app_pilot, package_name "com.live.ayatvpro", query "live match Barcelona"
34. "افتح فيلم Inception في دراما لايف" -> app_pilot, package_name "com.sneig.livedrama", query "movie Inception"
35. "watch the Real Madrid game on AYA" -> app_pilot, package_name "com.live.ayatvpro", query "live match Real Madrid"
36. "شغل ام بي سي 2 في دراما لايف" -> app_pilot, package_name "com.sneig.livedrama", query "live channel MBC 2"
37. "شغل bein sports 1 على أوسكار" -> app_pilot, package_name "com.drama.mp4", query "live channel beIN Sports 1"
38. "watch the movie Inception on Oscar" -> app_pilot, package_name "com.drama.mp4", query "movie Inception"
39. "شنو المباريات على أوسكار اليوم" -> app_matches, package_name "com.drama.mp4"
40. "هل آية شغالة؟" -> app_status, package_name "com.live.ayatvpro"
41. "is Drama Live working?" -> app_status, package_name "com.sneig.livedrama"
42. "وقف إغلاق الإعلانات" -> popups_toggle, param "off"
43. "turn the ad closing back on" -> popups_toggle, param "on"
44. "الأول" (a list of sources was just shown) -> pick_item, param "1"
45. "شنو اللي يشتغل؟" -> stop_apps, param "status"
46. "what is playing" -> stop_apps, param "status"
47. "سكر كل شي" -> stop_apps, param "all"
48. "stop everything" -> stop_apps, param "all"
49. "سكر دراما لايف" -> stop_apps, package_name "com.sneig.livedrama", param ""
50. "close Oscar" -> stop_apps, package_name "com.drama.mp4", param ""
51. "وقف الإيقاف التلقائي" -> stop_apps, param "auto_off"
52. "شغل الإيقاف التلقائي" -> stop_apps, param "auto_on"
$ctx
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
                    put("enum", JSONArray(ACTIONS))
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

    val ACTIONS = listOf(
        "launch_app", "close_app", "play_live_channel", "channel_epg", "remind_match", "next_match", "sports_today",
        "play_movie", "recommend_movie", "play_series", "series_info", "recommend_series",
        "continue_watching", "favorites", "pick_item", "browse_wizzi", "search_video", "control_volume",
        "media_control", "switch_input", "sleep_timer", "prayer_times", "weather", "navigate_tv",
        "open_settings", "web_search", "deep_answer", "answer",
        "player_control", "my_teams", "team_results", "standings", "app_pilot",
        "app_status", "app_matches", "app_catalog", "popups_toggle", "stop_apps", "youtube_channel", "smarttube_section"
    )
}
