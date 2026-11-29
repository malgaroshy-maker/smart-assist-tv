package com.tv.smartassist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared coordinator for the assistant overlay UI, 48kHz->16kHz voice recording,
 * fast-first Gemini Interactions API, movie recommendations/IPTV Smarters playback,
 * and hybrid instant/neural TTS.
 */
class AssistantController(
    private val context: Context,
    rootView: View,
    private val onDismiss: () -> Unit
) {
    private val tvStatus: TextView = rootView.findViewById(R.id.tv_status)
    private val tvHint: TextView = rootView.findViewById(R.id.tv_hint)
    private val tvTranscript: TextView = rootView.findViewById(R.id.tv_transcript)
    private val tvAnswer: TextView = rootView.findViewById(R.id.tv_answer)
    private val waveform: WaveformView = rootView.findViewById(R.id.waveform_view)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorder = VoiceRecorder(context)
    private val tts: TtsSpeaker = (context.applicationContext as SmartAssistApp).tts

    private var activeJob: Job? = null
    @Volatile
    private var isListening = false
    @Volatile
    private var isFinished = false

    fun start() {
        activeJob?.cancel()
        isFinished = false
        tts.stop()

        tvTranscript.visibility = View.GONE
        tvAnswer.visibility = View.GONE
        tvHint.text = context.getString(R.string.hint_controls)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            showInstantError(context.getString(R.string.missing_mic_perm))
            return
        }

        val apiKey = ConfigStore.getApiKey(context)
        if (apiKey.isEmpty()) {
            showInstantError(context.getString(R.string.missing_key))
            return
        }

        activeJob = scope.launch {
            isListening = true
            tvStatus.text = context.getString(R.string.listening)
            waveform.setListening(true)

            val recorded = recorder.recordUntilSilence { level ->
                waveform.updateLevel(level)
            }

            isListening = false
            waveform.setListening(false)

            if (recorded == null) return@launch
            if (!recorded.hasAudibleAudio) {
                Log.w(TAG, "Mic captured digital silence (peakRms=${recorded.peakRms.toInt()})")
                PerfLog.append(context, "rec=${recorded.durationMs}ms SILENCE peak=${recorded.peakRms.toInt()}")
                showInstantError(context.getString(R.string.no_speech))
                return@launch
            }

            tvStatus.text = context.getString(R.string.thinking)
            tvHint.text = ""

            val (apps, catalogText) = withContext(Dispatchers.IO) {
                AppCatalog.getInstalledApps(context) to AppCatalog.getPromptCatalog(context)
            }

            val t0 = System.currentTimeMillis()
            val result = GeminiClient.analyzeVoice(context, apiKey, recorded.wavBytes, catalogText)
            val geminiMs = System.currentTimeMillis() - t0

            val decision = result.getOrElse { err ->
                Log.e(TAG, "Gemini error after ${geminiMs}ms: ${err.message}")
                PerfLog.append(context, "rec=${recorded.durationMs}ms ERR(${geminiMs}ms): ${err.message}")
                showInstantError("Error: ${err.message ?: "Request failed"}")
                return@launch
            }

            val perfLine = "rec=${recorded.durationMs}ms gem=${geminiMs}ms [${decision.modelUsed}] ${decision.action} '${decision.transcript}'"
            Log.i(TAG, perfLine)
            PerfLog.append(context, perfLine)

            if (decision.transcript.isEmpty()) {
                val msg = decision.reply.ifEmpty { context.getString(R.string.no_speech) }
                showInstantError(msg, decision.language)
                return@launch
            }

            tvTranscript.text = "“${decision.transcript}”"
            tvTranscript.visibility = View.VISIBLE

            when (decision.action) {
                "play_live_channel" -> handleLiveChannelAction(decision)

                "channel_epg" -> handleEpgAction(decision)

                "play_movie", "recommend_movie" -> handleMovieAction(decision, apiKey)

                "play_series" -> handlePlaySeriesAction(decision)

                "recommend_series" -> handleRecommendSeriesAction(decision, apiKey)

                "browse_wizzi" -> handleBrowseWizziAction(decision)

                "web_search", "deep_answer" -> {
                    val isWeb = decision.action == "web_search"
                    tvStatus.text = context.getString(if (isWeb) R.string.searching else R.string.thinking)
                    val query = decision.query.ifEmpty { decision.transcript }
                    val tDeep = System.currentTimeMillis()
                    val escalated = GeminiClient.answerDeepOrSearch(
                        context = context,
                        apiKey = apiKey,
                        query = query,
                        language = decision.language
                    )
                    val deepMs = System.currentTimeMillis() - tDeep
                    val answerText = escalated?.first ?: decision.reply.ifEmpty { "Sorry, couldn't find an answer." }
                    val usedModel = escalated?.second ?: decision.modelUsed
                    PerfLog.append(context, "escalated=${deepMs}ms [$usedModel]")
                    showAnswerAndSpeak(answerText, decision.language, usedModel, apiKey)
                }

                "answer" -> {
                    val answerText = decision.reply.ifEmpty { "Done." }
                    showAnswerAndSpeak(answerText, decision.language, decision.modelUsed, apiKey)
                }

                else -> {
                    val exec = TvActionExecutor.execute(context, decision, apps)
                    executeAndDismiss(exec, decision.language, decision.modelUsed)
                }
            }
        }
    }

    private suspend fun handleLiveChannelAction(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.ifBlank { decision.transcript }
        val prefer4k = !decision.param.equals("hd", ignoreCase = true)
        tvStatus.text = "Tuning $query…"
        var channel = WizziCatalog.findLiveChannel(context, query, prefer4k = prefer4k)
        if (channel == null) {
            val scheduleHit = EpgManager.searchSchedule(context, query).firstOrNull { it.channel != null }
            channel = scheduleHit?.channel
        }
        if (channel == null) {
            showInstantError("Channel or live match \"$query\" not found on Wizzi.", decision.language)
            return
        }
        tvStatus.text = "Opening ${channel.name}…"
        val res = XtreamClient.playLiveChannel(context, channel)
        executeAndDismiss(res, decision.language, decision.modelUsed)
    }

    private suspend fun handleEpgAction(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.ifBlank { decision.transcript }
        val shouldPlay = decision.param.equals("play", ignoreCase = true)
        val normTranscript = TextNorm.normalize(decision.transcript)
        val looksLikeProgramQuery = normTranscript.contains("playing") || normTranscript.contains("match") ||
            normTranscript.contains("where is") || normTranscript.contains("which channel") ||
            normTranscript.contains("وين") || normTranscript.contains("مباراه") || normTranscript.contains("يلعب") ||
            normTranscript.contains("تلعب") || normTranscript.contains("وقتاش")

        tvStatus.text = "Checking guide for $query…"

        val channel = if (!looksLikeProgramQuery) {
            WizziCatalog.findLiveChannel(context, query, prefer4k = true, preferEpg = true)
        } else null

        if (channel != null) {
            val epg = EpgManager.getChannelGuide(context, channel)
            if (!epg.success) {
                showInstantError(epg.spokenText, decision.language)
                return
            }
            if (shouldPlay) {
                executeAndDismiss(XtreamClient.playLiveChannel(context, channel), decision.language, decision.modelUsed)
                return
            }
            presentListAndSpeak(epg.displayTitle, epg.displayBody, epg.spokenText, decision.language, 2400L)
            return
        }

        // Program / team schedule lookup (e.g. "where is Barcelona playing?" / "play Barcelona match")
        val hits = EpgManager.searchSchedule(context, query)
        if (hits.isEmpty()) {
            // Fall back to channel check if transcript didn't match a programme directly
            val fallbackChannel = WizziCatalog.findLiveChannel(context, query, prefer4k = true, preferEpg = true)
            if (fallbackChannel != null) {
                val epg = EpgManager.getChannelGuide(context, fallbackChannel)
                if (epg.success) {
                    presentListAndSpeak(epg.displayTitle, epg.displayBody, epg.spokenText, decision.language, 2400L)
                    return
                }
            }
            showInstantError("No match or show found for \"$query\" in today's guide.", decision.language)
            return
        }

        val top = hits.first()
        if (shouldPlay && top.channel != null) {
            tvStatus.text = "Opening ${top.channel.name}…"
            executeAndDismiss(XtreamClient.playLiveChannel(context, top.channel), decision.language, decision.modelUsed)
            return
        }

        val body = hits.joinToString("\n") { h ->
            val tag = if (h.isLiveNow) "LIVE NOW" else "${EpgManager.formatLocalTime(h.programme.startMs)}"
            "• [${h.displayChannelName}] $tag: ${h.programme.title} (${EpgManager.formatLocalTime(h.programme.startMs)}–${EpgManager.formatLocalTime(h.programme.stopMs)})"
        }
        val spoken = if (top.isLiveNow) {
            "${top.programme.title} is live now on ${top.displayChannelName}."
        } else {
            "${top.programme.title} starts at ${EpgManager.formatLocalTime(top.programme.startMs)} on ${top.displayChannelName}."
        }
        presentListAndSpeak("Schedule: $query", body, spoken, decision.language, 2600L)
    }

    private suspend fun handleBrowseWizziAction(decision: GeminiClient.AssistantDecision) {
        val target = decision.param.ifBlank { "live" }.lowercase()
        if (target == "refresh") {
            tvStatus.text = "Refreshing Wizzi catalog…"
            val fresh = WizziCatalog.refreshNow(context)
            val movies = withContext(Dispatchers.IO) { MovieCatalog.getMovies(context) }
            val body = "• Live TV: ${fresh.liveChannels.size} channels\n" +
                "• Series: ${fresh.series.size} shows\n" +
                "• Movies: ${movies.size} titles"
            val spoken = "Wizzi catalog updated: ${fresh.liveChannels.size} live channels, ${fresh.series.size} series, and ${movies.size} movies."
            presentListAndSpeak("Wizzi Catalog Updated", body, spoken, decision.language, 2200L)
            return
        }
        tvStatus.text = "Browsing Wizzi…"
        val (title, lines) = WizziCatalog.browseWizzi(context, target, decision.query)
        val body = lines.joinToString("\n")
        val conciseSpoken = lines.take(4).joinToString(", ") { it.removePrefix("• ").substringBefore(" [") }
        val spoken = if (conciseSpoken.isNotEmpty()) "$title: $conciseSpoken." else title
        presentListAndSpeak(title, body, spoken, decision.language, 2400L)
    }

    private suspend fun handlePlaySeriesAction(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.trim()
        val paramLow = decision.param.lowercase()
        val forceNext = paramLow == "next" ||
            decision.transcript.contains("next", ignoreCase = true) ||
            decision.transcript.contains("الجاية") ||
            decision.transcript.contains("التالي")

        val normTranscript = TextNorm.normalize(decision.transcript)
        val seasonMatch = (Regex("(?:s|season)\\s*(\\d+)").find(paramLow)
            ?: Regex("(?:s|season)\\s*(\\d+)").find(normTranscript))
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val epMatch = (Regex("(?:e|episode)\\s*(\\d+)").find(paramLow)
            ?: Regex("(?:e|episode)\\s*(\\d+)").find(normTranscript))
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val seriesEntry: WizziCatalog.SeriesEntry? = if (query.isEmpty() || query.equals("_last_", ignoreCase = true)) {
            val last = WizziCatalog.getLastWatchedSeries(context)
            if (last != null) {
                WizziCatalog.getSnapshot(context).series.firstOrNull { it.id == last.seriesId }
                    ?: WizziCatalog.SeriesEntry(last.seriesId, last.seriesName, "", "", "", "", "")
            } else null
        } else {
            WizziCatalog.findSeries(context, query)
        }

        if (seriesEntry == null) {
            showInstantError(
                if (query.isEmpty()) "No recently watched series to continue." else "Series \"$query\" not found on Wizzi.",
                decision.language
            )
            return
        }

        tvStatus.text = "Loading ${TextNorm.stripYear(seriesEntry.name)}…"
        val res = XtreamClient.playSeriesEpisode(
            context = context,
            series = seriesEntry,
            requestedSeason = seasonMatch,
            requestedEpisode = epMatch,
            forceNextEpisode = forceNext
        )
        executeAndDismiss(res, decision.language, decision.modelUsed)
    }

    private suspend fun handleRecommendSeriesAction(decision: GeminiClient.AssistantDecision, apiKey: String) {
        val shouldPlay = decision.param.equals("play", ignoreCase = true)
        val criteria = decision.query.ifBlank { decision.transcript }
        val snapshot = WizziCatalog.getSnapshot(context)
        if (snapshot.series.isEmpty()) {
            showInstantError("Series catalog not available.", decision.language)
            return
        }

        var usedModel = decision.modelUsed
        var summary = ""
        val pickedEntries: List<WizziCatalog.SeriesEntry> = if (TextNorm.needsSemanticPick(criteria)) {
            tvStatus.text = "Picking from ${snapshot.series.size} series…"
            val slice = WizziCatalog.buildSeriesPromptSlice(context, criteria)
            val picked = GeminiClient.pickFromCatalog(
                context = context,
                apiKey = apiKey,
                itemType = "series",
                criteria = criteria,
                language = decision.language,
                count = if (shouldPlay) 1 else 3,
                catalogSlice = slice
            )
            if (picked != null) {
                usedModel = picked.modelUsed
                summary = picked.summary
                picked.ids.mapNotNull { id -> snapshot.series.firstOrNull { it.id == id } }
            } else {
                WizziCatalog.pickSeriesLocal(context, criteria, if (shouldPlay) 1 else 3)
            }
        } else {
            WizziCatalog.pickSeriesLocal(context, criteria, if (shouldPlay) 1 else 3)
        }

        if (shouldPlay) {
            val target = pickedEntries.firstOrNull() ?: snapshot.series.random()
            tvStatus.text = "Loading ${TextNorm.stripYear(target.name)}…"
            val res = XtreamClient.playSeriesEpisode(context, target, null, null, false)
            executeAndDismiss(res, decision.language, usedModel)
        } else {
            val items = pickedEntries.ifEmpty { snapshot.series.shuffled().take(3) }
            val body = items.joinToString("\n") { "• ${it.name} [${it.categoryName}]" }
            val spoken = summary.ifBlank { items.joinToString(", ") { TextNorm.stripYear(it.name) } }
            presentListAndSpeak("Recommended Series ($usedModel)", body, spoken, decision.language, 2400L)
        }
    }

    private suspend fun handleMovieAction(decision: GeminiClient.AssistantDecision, apiKey: String) {
        val shouldPlay = decision.action == "play_movie" ||
            decision.param.equals("play", ignoreCase = true)
        val criteria = decision.query.ifBlank { decision.transcript }
        val movies = withContext(Dispatchers.IO) { MovieCatalog.getMovies(context) }

        if (movies.isEmpty()) {
            showInstantError("Movie catalog not available.", decision.language)
            return
        }

        // Fast local exact/fuzzy title match when user asked to play a specific movie
        if (shouldPlay && !criteria.equals("random", ignoreCase = true)) {
            val directMatch = withContext(Dispatchers.IO) { MovieCatalog.findBestMatch(context, criteria) }
            if (directMatch != null) {
                playMovieInSmarters(directMatch, decision.language)
                return
            }
        }

        var usedModel = decision.modelUsed
        var summary = ""
        val matchedEntries: List<MovieCatalog.MovieEntry> = if (TextNorm.needsSemanticPick(criteria)) {
            tvStatus.text = "Picking from ${movies.size} movies…"
            val slice = withContext(Dispatchers.IO) { MovieCatalog.buildCandidatePromptSlice(context, criteria) }
            val picked = GeminiClient.pickFromCatalog(
                context = context,
                apiKey = apiKey,
                itemType = "movie",
                criteria = criteria,
                language = decision.language,
                count = if (shouldPlay) 1 else 3,
                catalogSlice = slice
            )
            if (picked != null) {
                usedModel = picked.modelUsed
                summary = picked.summary
                picked.ids.mapNotNull { id -> movies.firstOrNull { it.id == id } }
            } else {
                withContext(Dispatchers.IO) { MovieCatalog.pickMoviesLocal(context, criteria, if (shouldPlay) 1 else 3) }
            }
        } else {
            withContext(Dispatchers.IO) { MovieCatalog.pickMoviesLocal(context, criteria, if (shouldPlay) 1 else 3) }
        }

        if (shouldPlay) {
            val target = matchedEntries.firstOrNull() ?: movies.filter { it.verified }.ifEmpty { movies }.random()
            playMovieInSmarters(target, decision.language)
        } else {
            val items = matchedEntries.ifEmpty { movies.filter { it.verified }.ifEmpty { movies }.shuffled().take(3) }
            val body = items.joinToString("\n") { "• ${it.name} [${it.category}]" }
            val spoken = summary.ifBlank { items.joinToString(", ") { it.name } }
            presentListAndSpeak("Recommended Movies ($usedModel)", body, spoken, decision.language, 2400L)
        }
    }

    private suspend fun playMovieInSmarters(movie: MovieCatalog.MovieEntry, language: String) {
        tvStatus.text = "Opening ${movie.name}…"
        val res = XtreamClient.resolveAndPlay(context, movie)
        executeAndDismiss(res, language, null)
    }

    private suspend fun executeAndDismiss(
        res: TvActionExecutor.ExecutionResult,
        language: String,
        modelLabel: String?
    ) {
        if (res.success) {
            tvStatus.text = res.statusLabel
            if (!modelLabel.isNullOrBlank()) tvHint.text = modelLabel
            delay(900L)
            dismissOnce()
        } else {
            showInstantError(res.speakError ?: res.statusLabel, language)
        }
    }

    private fun presentListAndSpeak(
        title: String,
        body: String,
        spoken: String,
        language: String,
        closeDelayMs: Long
    ) {
        tvStatus.text = title
        tvAnswer.text = body
        tvAnswer.visibility = View.VISIBLE
        tvHint.text = "Back/OK to close"
        tts.speak(spoken, language) {
            mainHandler.postDelayed({ dismissOnce() }, closeDelayMs)
        }
    }

    fun handleKeyEvent(keyCode: Int, event: KeyEvent?): Boolean {
        if (event?.action != KeyEvent.ACTION_DOWN) return false
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                cancelAndDismiss()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST -> {
                if (isListening) {
                    recorder.stopEarly()
                    true
                } else {
                    cancelAndDismiss()
                    true
                }
            }
            else -> false
        }
    }

    fun cancelAndDismiss() {
        recorder.cancel()
        activeJob?.cancel()
        tts.stop()
        dismissOnce()
    }

    fun destroy() {
        recorder.cancel()
        activeJob?.cancel()
        tts.stop()
        scope.cancel()
    }

    private suspend fun showAnswerAndSpeak(
        text: String,
        language: String,
        modelUsed: String,
        apiKey: String
    ) {
        tvStatus.text = "${context.getString(R.string.app_name)} • $modelUsed"
        tvAnswer.text = text
        tvAnswer.visibility = View.VISIBLE
        tvHint.text = "Back/OK to close"

        val tTts = System.currentTimeMillis()
        val wav = GeminiClient.synthesizeSpeech(context, apiKey, text, language)
        if (wav != null && tts.playWavBytes(wav)) {
            PerfLog.append(context, "tts=neural(${System.currentTimeMillis() - tTts}ms)")
            delay(1600L)
            dismissOnce()
        } else {
            tts.speak(text, language) {
                mainHandler.postDelayed({ dismissOnce() }, 1600L)
            }
        }
    }

    private fun showInstantError(message: String, language: String = "en") {
        tvStatus.text = message
        tvHint.text = "Back/OK to close"
        tts.speak(message, language) {
            mainHandler.postDelayed({ dismissOnce() }, 1400L)
        }
    }

    private fun dismissOnce() {
        if (!isFinished) {
            isFinished = true
            onDismiss()
        }
    }

    companion object {
        private const val TAG = "SmartAssistPerf"
    }
}
