package com.tv.smartassist

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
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
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Shared coordinator for the assistant overlay UI, voice recording, fast-first Gemini Interactions API,
 * playback actions, the focusable result picker, follow-up chat and the headless TEST_TEXT path.
 *
 * With [rootView] == null the controller runs headless: actions are executed but nothing is drawn or spoken;
 * what would have been shown / spoken is logged to logcat tag SmartAssistTest and the perf log.
 */
class AssistantController(
    private val context: Context,
    rootView: View?,
    private val onDismiss: () -> Unit
) {
    private val root: View? = rootView
    private val headless = rootView == null
    private val tvStatus: TextView? = rootView?.findViewById(R.id.tv_status)
    private val tvHint: TextView? = rootView?.findViewById(R.id.tv_hint)
    private val tvTranscript: TextView? = rootView?.findViewById(R.id.tv_transcript)
    private val tvAnswer: TextView? = rootView?.findViewById(R.id.tv_answer)
    private val waveform: WaveformView? = rootView?.findViewById(R.id.waveform_view)
    private val pickerList: LinearLayout? = rootView?.findViewById(R.id.picker_list)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val recorder = VoiceRecorder(context)
    private val tts: TtsSpeaker = (context.applicationContext as SmartAssistApp).tts

    private var activeJob: Job? = null
    @Volatile
    private var isListening = false
    @Volatile
    private var isFinished = false
    private var testMode = false
    private var pickerShown = false
    private var followUp = false
    private var currentTranscript = ""

    private class PendingResume(val movie: MovieCatalog.MovieEntry, val positionMs: Long)

    private var pendingResume: PendingResume? = null
    private val dismissRunnable = Runnable { dismissOnce() }

    // ---- small helpers ----

    private fun s(id: Int, vararg a: Any): String = Lang.str(context, id, *a)

    private fun applyDirection() {
        root?.layoutDirection = when {
            Lang.isArabic() -> View.LAYOUT_DIRECTION_RTL
            Lang.current != null -> View.LAYOUT_DIRECTION_LTR
            else -> View.LAYOUT_DIRECTION_LOCALE
        }
    }

    private fun out(kind: String, text: String) {
        if (!testMode) return
        Log.i(TEST_TAG, "$kind: $text")
        PerfLog.append(context, "TEST $kind: ${text.replace('\n', ' ').take(200)}")
    }

    private fun setStatus(text: String) {
        tvStatus?.text = text
        out("STATUS", text)
    }

    private fun setHint(text: String) {
        tvHint?.text = text
    }

    private fun speakOut(text: String, language: String, onDone: (() -> Unit)? = null) {
        out("SPEAK[$language]", text)
        if (headless) {
            onDone?.invoke()
        } else {
            tts.speak(text, language, onDone)
        }
    }

    private fun scheduleDismiss(ms: Long) {
        mainHandler.removeCallbacks(dismissRunnable)
        mainHandler.postDelayed(dismissRunnable, ms)
    }

    private fun cancelPendingDismiss() {
        mainHandler.removeCallbacks(dismissRunnable)
    }

    private fun remember(assistantText: String) {
        ConversationState.addTurn(currentTranscript, assistantText)
    }

    // ---- entry points ----

    fun start() {
        if (isListening) return // a repeated mic press must not restart the recording
        activeJob?.cancel()
        cancelPendingDismiss()
        isFinished = false
        followUp = false
        pendingResume = null
        hidePicker()
        tts.stop()
        Lang.set(null)
        applyDirection()
        GeminiClient.warmUp() // open the TLS connection to Gemini while the mic is recording (A4)
        if (!headless) tts.warmUp() // bind the local voice now; it's released again after a minute of silence

        tvTranscript?.visibility = View.GONE
        tvAnswer?.visibility = View.GONE
        setHint(s(R.string.hint_controls))

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            showInstantError(s(R.string.missing_mic_perm))
            return
        }

        val apiKey = ConfigStore.getApiKey(context)
        if (apiKey.isEmpty()) {
            showInstantError(s(R.string.missing_key))
            return
        }

        activeJob = scope.launch {
            isListening = true
            setStatus(s(R.string.listening))
            waveform?.setListening(true)

            val recorded = try {
                recorder.recordUntilSilence { level ->
                    waveform?.updateLevel(level)
                }
            } finally {
                // Always clear, even when Back cancels the recording; otherwise start() would ignore every later mic press.
                isListening = false
                waveform?.setListening(false)
            }

            if (recorded == null) return@launch
            if (!recorded.hasAudibleAudio) {
                Log.w(TAG, "Mic captured digital silence (peakRms=${recorded.peakRms.toInt()})")
                PerfLog.append(context, "rec=${recorded.durationMs}ms SILENCE peak=${recorded.peakRms.toInt()}")
                showInstantError(s(R.string.no_speech))
                return@launch
            }

            setStatus(s(R.string.thinking))
            setHint("")

            val (apps, catalogText) = withContext(Dispatchers.IO) {
                AppCatalog.getInstalledApps(context) to AppCatalog.getPromptCatalog(context)
            }

            val t0 = System.currentTimeMillis()
            val result = GeminiClient.analyzeVoice(context, apiKey, recorded.wavBytes, catalogText)
            val geminiMs = System.currentTimeMillis() - t0

            val decision = result.getOrElse { err ->
                Log.e(TAG, "Gemini error after ${geminiMs}ms: ${Redact.text(err.message)}")
                PerfLog.append(context, "rec=${recorded.durationMs}ms ERR(${geminiMs}ms): ${Redact.text(err.message)}")
                showInstantError(s(R.string.error_prefix, Redact.text(err.message) .ifBlank { s(R.string.request_failed) }))
                return@launch
            }

            val perfLine = "rec=${recorded.durationMs}ms gem=${geminiMs}ms [${decision.modelUsed}] ${decision.action} '${decision.transcript}'"
            Log.i(TAG, perfLine)
            PerfLog.append(context, perfLine)

            handleDecision(decision, apps, apiKey)
        }
    }

    /** Shows [items] in the picker without listening: used by Home (several sources) and the pilot fallback. */
    fun showExternalPicker(title: String, items: List<PickerItem>, spoken: String, language: String) {
        activeJob?.cancel()
        cancelPendingDismiss()
        isFinished = false
        followUp = false
        hidePicker()
        Lang.set(language)
        applyDirection()
        tvTranscript?.visibility = View.GONE
        tvAnswer?.visibility = View.GONE
        showPicker(title, items, spoken, language)
    }

    /** Overlay variant of TEST_TEXT (ui=true): typed text goes through the same pipeline. */
    fun startText(text: String, lang: String?) {
        activeJob?.cancel()
        cancelPendingDismiss()
        isFinished = false
        followUp = false
        hidePicker()
        Lang.set(null)
        applyDirection()
        tvTranscript?.visibility = View.GONE
        tvAnswer?.visibility = View.GONE
        activeJob = scope.launch { runTextPipeline(text, lang) }
    }

    /** Headless TEST_TEXT: run to completion (suspend). */
    suspend fun runText(text: String, lang: String?) {
        isFinished = false
        runTextPipeline(text, lang)
    }

    private suspend fun runTextPipeline(text: String, lang: String?) {
        testMode = true
        Log.i(TEST_TAG, "TEST_TEXT in='$text' lang=${lang ?: "-"}")
        val apiKey = ConfigStore.getApiKey(context)
        if (apiKey.isEmpty()) {
            Log.w(TEST_TAG, "ERROR: Gemini API key not configured")
            showInstantError(s(R.string.missing_key))
            return
        }
        setStatus(s(R.string.thinking))
        val (apps, catalogText) = withContext(Dispatchers.IO) {
            AppCatalog.getInstalledApps(context) to AppCatalog.getPromptCatalog(context)
        }
        val t0 = System.currentTimeMillis()
        val result = GeminiClient.analyzeText(context, apiKey, text, lang, catalogText)
        val geminiMs = System.currentTimeMillis() - t0
        val decision = result.getOrElse { err ->
            Log.e(TEST_TAG, "ERROR after ${geminiMs}ms: ${Redact.text(err.message)}")
            PerfLog.append(context, "TEST ERR(${geminiMs}ms): ${Redact.text(err.message)}")
            showInstantError(s(R.string.error_prefix, Redact.text(err.message).ifBlank { s(R.string.request_failed) }))
            return
        }
        val line = "gem=${geminiMs}ms [${decision.modelUsed}] ${decision.action} '${decision.transcript}'"
        Log.i(TAG, line)
        PerfLog.append(context, line)
        handleDecision(decision, apps, apiKey)
    }

    // ---- decision dispatch ----

    private suspend fun handleDecision(
        decision: GeminiClient.AssistantDecision,
        apps: List<AppCatalog.TvApp>,
        apiKey: String
    ) {
        Lang.set(decision.language)
        applyDirection()
        currentTranscript = decision.transcript
        out(
            "DECISION",
            "action=${decision.action} query='${decision.query}' param='${decision.param}' pkg='${decision.packageName}' " +
                "lang=${decision.language} model=${decision.modelUsed} transcript='${decision.transcript}' reply='${decision.reply}'"
        )

        if (decision.transcript.isEmpty()) {
            val msg = decision.reply.ifEmpty { s(R.string.no_speech) }
            showInstantError(msg, decision.language)
            return
        }

        tvTranscript?.text = "“${decision.transcript}”"
        tvTranscript?.visibility = View.VISIBLE
        // Any new command other than another pilot task stops a running App Pilot.
        if (decision.action != "app_pilot" && decision.action != "app_status" && decision.action != "popups_toggle" &&
            decision.action != "pick_item" && AppPilot.isRunning()
        ) AppPilot.cancel()

        when (decision.action) {
            "play_live_channel" -> handleLiveChannelAction(decision)
            "channel_epg" -> handleEpgAction(decision)
            "remind_match" -> handleRemindMatch(decision)
            "next_match" -> handleNextMatch(decision)
            "sports_today" -> handleSportsToday(decision)
            "play_movie", "recommend_movie" -> handleMovieAction(decision, apiKey)
            "play_series" -> handlePlaySeriesAction(decision)
            "series_info" -> handleSeriesInfo(decision, apiKey)
            "recommend_series" -> handleRecommendSeriesAction(decision, apiKey)
            "continue_watching" -> handleContinueWatching(decision)
            "favorites" -> handleFavorites(decision)
            "pick_item" -> handlePickItem(decision)
            "browse_wizzi" -> handleBrowseWizziAction(decision)
            "sleep_timer" -> handleSleepTimer(decision)
            "prayer_times" -> handlePrayerTimes(decision)
            "weather" -> handleWeather(decision)
            "player_control" -> handlePlayerControl(decision)
            "my_teams" -> handleMyTeams(decision)
            "team_results" -> handleTeamResults(decision)
            "standings" -> handleStandings(decision)
            "app_pilot" -> handleAppPilot(decision, apps)
            "app_status" -> handleAppStatus(decision, apps)
            "app_matches" -> handleAppMatches(decision, apps)
            "app_catalog" -> handleAppCatalog(decision, apps)
            "popups_toggle" -> handlePopupsToggle(decision)
            "stop_apps" -> handleStopApps(decision, apps)

            "youtube_channel" -> executeAndDismiss(
                SmartTubeControl.openChannel(context, decision.query.ifBlank { decision.transcript }, decision.param, decision.language),
                decision.language, decision.modelUsed
            )

            "smarttube_section" -> executeAndDismiss(
                SmartTubeControl.openSection(context, decision.param, decision.language), decision.language, decision.modelUsed
            )

            "media_control" -> {
                val seekS = Regex("""^seek:([+-]?\d+)$""").find(decision.param.trim())?.groupValues?.get(1)?.toIntOrNull()
                val exec = if (seekS != null) SmartTubeControl.seek(context, seekS, decision.language)
                else TvActionExecutor.execute(context, decision, apps)
                executeAndDismiss(exec, decision.language, decision.modelUsed)
            }

            "web_search", "deep_answer" -> {
                val isWeb = decision.action == "web_search"
                setStatus(s(if (isWeb) R.string.searching else R.string.thinking))
                val query = decision.query.ifEmpty { decision.transcript }
                val tDeep = System.currentTimeMillis()
                val escalated = GeminiClient.answerDeepOrSearch(
                    context = context,
                    apiKey = apiKey,
                    query = query,
                    language = decision.language
                )
                val deepMs = System.currentTimeMillis() - tDeep
                val answerText = escalated?.first ?: decision.reply.ifEmpty { s(R.string.answer_failed) }
                val usedModel = escalated?.second ?: decision.modelUsed
                PerfLog.append(context, "escalated=${deepMs}ms [$usedModel] grounded")
                showAnswerAndSpeak(answerText, decision.language, usedModel, apiKey)
            }

            "answer" -> {
                val answerText = decision.reply.ifEmpty { s(R.string.done) }
                showAnswerAndSpeak(answerText, decision.language, decision.modelUsed, apiKey)
            }

            else -> {
                val exec = TvActionExecutor.execute(context, decision, apps)
                val rows = exec.picker
                if (rows != null) {
                    showPicker(exec.pickerTitle, rows, exec.pickerTitle, decision.language)
                } else {
                    executeAndDismiss(exec, decision.language, decision.modelUsed)
                }
            }
        }
    }

    // ---- live TV / EPG ----

    private suspend fun handleLiveChannelAction(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.ifBlank { decision.transcript }
        val prefer4k = !decision.param.equals("hd", ignoreCase = true)
        if (tryChooseSource(decision, "live", query)) return
        setStatus(s(R.string.tuning, query))
        var channel = WizziCatalog.findLiveChannel(context, query, prefer4k = prefer4k)
        if (channel == null) {
            val scheduleHit = EpgManager.searchSchedule(context, query).firstOrNull { it.channel != null }
            channel = scheduleHit?.channel
        }
        if (channel == null) {
            showInstantError(s(R.string.channel_not_found, query), decision.language)
            return
        }
        setStatus(s(R.string.opening_channel, channel.name))
        FavoritesStore.setZapFavorites(context, false)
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
            normTranscript.contains("تلعب") || normTranscript.contains("وقتاش") || normTranscript.contains("متي")

        setStatus(s(R.string.checking_guide, query))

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
            presentListAndSpeak(epg.displayTitle, epg.displayBody, epg.spokenText, decision.language)
            return
        }

        val hits = EpgManager.searchSchedule(context, query).distinctBy { it.programme.title.trim().lowercase() }
        if (shouldPlay && channel == null && tryChooseSource(decision, "match", query)) return
        if (hits.isEmpty() && shouldPlay && PilotAccessibilityService.isConnected()) {
            // Not on Wizzi: try the match inside AYA TV when it is installed.
            val aya = AppCatalog.getInstalledApps(context).firstOrNull { it.packageName == "com.live.ayatvpro" }
            if (aya != null) {
                setStatus(s(R.string.pilot_not_on_wizzi, query, aya.label))
                startPilot(aya, "live match $query", decision.language, decision.modelUsed)
                return
            }
        }
        if (hits.isEmpty()) {
            val fallbackChannel = WizziCatalog.findLiveChannel(context, query, prefer4k = true, preferEpg = true)
            if (fallbackChannel != null) {
                val epg = EpgManager.getChannelGuide(context, fallbackChannel)
                if (epg.success) {
                    presentListAndSpeak(epg.displayTitle, epg.displayBody, epg.spokenText, decision.language)
                    return
                }
            }
            showInstantError(s(R.string.no_match_found, query), decision.language)
            return
        }

        val top = hits.first()
        if (shouldPlay && top.channel != null) {
            setStatus(s(R.string.opening_channel, top.channel.name))
            executeAndDismiss(XtreamClient.playLiveChannel(context, top.channel), decision.language, decision.modelUsed)
            return
        }

        val body = hits.joinToString("\n") { h ->
            val tag = (if (h.isLiveNow) s(R.string.live_now_tag) else EpgManager.formatLocalTime(h.programme.startMs)) + (if (h.isReplay) " • " + s(R.string.replay_tag) else "")
            s(
                R.string.sched_line, h.displayChannelName, tag, h.programme.title,
                EpgManager.formatLocalTime(h.programme.startMs), EpgManager.formatLocalTime(h.programme.stopMs)
            )
        }
        val firstPlayed = top.firstAiringMs
        val spoken = if (top.isReplay && firstPlayed in 1 until System.currentTimeMillis()) {
            s(R.string.remind_already_played, EpgManager.formatLocalTime(firstPlayed),
                EpgManager.formatLocalTime(top.programme.startMs), top.displayChannelName) + " " + s(R.string.next_not_in_guide)
        } else if (top.isLiveNow) {
            s(R.string.spoken_live_now, top.programme.title, top.displayChannelName)
        } else {
            s(R.string.spoken_starts_at, top.programme.title, EpgManager.formatLocalTime(top.programme.startMs), top.displayChannelName)
        }
        presentListAndSpeak(s(R.string.schedule_title, query), body, spoken, decision.language)
    }

    private suspend fun handleRemindMatch(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.ifBlank { decision.transcript }
        setStatus(s(R.string.checking_guide, query))
        val now = System.currentTimeMillis()
        val hits = EpgManager.searchSchedule(context, query)
        // The fixtures feed is the source of truth for WHEN the team really plays; the guide only adds the channel.
        // (A guide listing whose original airing is outside the 2-day window would otherwise look "live".)
        val realNext = FixturesClient.upcoming(query, 3)?.fixtures?.firstOrNull { it.startMs > now - 2 * 60 * 60_000L }
        if (realNext != null) {
            val onTv = hits.filter { kotlin.math.abs(it.programme.startMs - realNext.startMs) <= 3 * 60 * 60_000L }
                .minByOrNull { kotlin.math.abs(it.programme.startMs - realNext.startMs) }
            if (onTv != null && nowLiveOrSoon(onTv, now)) {
                // Live right now: offer it instead of a reminder.
                showInstantError(s(R.string.remind_live, onTv.programme.title), decision.language)
                return
            }
            Reminders.add(
                context,
                Reminders.Reminder(
                    id = now, alarmAtMs = maxOf(realNext.startMs - 5 * 60_000L, now + 3_000L), kickoffMs = realNext.startMs,
                    title = realNext.name, channelId = onTv?.channel?.id.orEmpty(),
                    channelName = onTv?.displayChannelName ?: query, lang = decision.language
                )
            )
            val spoken = s(R.string.remind_set_fixture, FixturesClient.formatWhen(realNext.startMs, decision.language), realNext.name) +
                (if (onTv != null) " (" + onTv.displayChannelName + ")" else "")
            presentListAndSpeak(s(R.string.remind_title), spoken, spoken, decision.language)
            return
        }
        val future = hits.filter { it.programme.startMs > now + 60_000L }
        val upcoming = future.filter { !it.isReplay }.minByOrNull { it.programme.startMs }
        if (upcoming == null && future.isNotEmpty() && hits.none { it.isLiveNow && !it.isReplay }) {
            // Only replays left: the match itself was already played.
            val rep = future.minByOrNull { it.programme.startMs }!!
            val playedAt = if (rep.firstAiringMs > 0L && rep.firstAiringMs < rep.programme.startMs)
                EpgManager.formatLocalTime(rep.firstAiringMs) else "?"
            val msg = s(R.string.remind_already_played, playedAt,
                EpgManager.formatLocalTime(rep.programme.startMs), rep.displayChannelName) + " " + s(R.string.next_not_in_guide)
            presentListAndSpeak(s(R.string.remind_title), msg, msg, decision.language)
            return
        }
        if (upcoming == null && hits.none { it.isLiveNow && !it.isReplay }) {
            // Not in the 2-day guide: use the fixtures feed and resolve the channel when the alarm fires.
            val fx = FixturesClient.upcoming(query, 1)?.fixtures?.firstOrNull { it.startMs > now + 60_000L }
            if (fx != null) {
                Reminders.add(
                    context,
                    Reminders.Reminder(
                        id = now, alarmAtMs = maxOf(fx.startMs - 5 * 60_000L, now + 3_000L), kickoffMs = fx.startMs,
                        title = fx.name, channelId = "", channelName = query, lang = decision.language
                    )
                )
                val spoken = s(R.string.remind_set_fixture, FixturesClient.formatWhen(fx.startMs, decision.language), fx.name)
                presentListAndSpeak(s(R.string.remind_title), spoken, spoken, decision.language)
                return
            }
        }
        if (upcoming == null) {
            val live = hits.firstOrNull { it.isLiveNow }
            showInstantError(
                if (live != null) s(R.string.remind_live, live.programme.title) else s(R.string.remind_none),
                decision.language
            )
            return
        }
        val kickoff = upcoming.programme.startMs
        val alarmAt = maxOf(kickoff - 5 * 60_000L, now + 3_000L)
        Reminders.add(
            context,
            Reminders.Reminder(
                id = now, alarmAtMs = alarmAt, kickoffMs = kickoff, title = upcoming.programme.title,
                channelId = upcoming.channel?.id.orEmpty(), channelName = upcoming.displayChannelName,
                lang = decision.language
            )
        )
        val spoken = s(
            R.string.remind_set, EpgManager.formatLocalTime(kickoff), upcoming.programme.title, upcoming.displayChannelName
        )
        presentListAndSpeak(s(R.string.remind_title), spoken, spoken, decision.language)
    }

    private fun nowLiveOrSoon(h: EpgManager.MatchSearchHit, now: Long) =
        h.isLiveNow && !h.isReplay && h.programme.startMs <= now

    private suspend fun handleNextMatch(decision: GeminiClient.AssistantDecision) {
        val team = decision.query.ifBlank { decision.transcript }
        setStatus(s(R.string.checking_guide, team))
        val tf = FixturesClient.upcoming(team, 5)
        if (tf == null || tf.fixtures.isEmpty()) {
            showInstantError(s(R.string.fixtures_none, team), decision.language)
            return
        }
        val lang = decision.language
        val body = tf.fixtures.joinToString("\n") { f ->
            "• " + FixturesClient.formatWhen(f.startMs, lang) + " — " + f.name +
                (if (f.competition.isNotBlank()) " (" + f.competition + ")" else "")
        }
        val next = tf.fixtures.first()
        val comp = if (next.competition.isNotBlank()) " (" + next.competition + ")" else ""
        val spoken = s(R.string.fixtures_next, tf.teamName, next.name + comp, FixturesClient.formatWhen(next.startMs, lang))
        presentListAndSpeak(s(R.string.fixtures_title, tf.teamName), body, spoken, lang)
    }

    private suspend fun handleSportsToday(decision: GeminiClient.AssistantDecision) {
        setStatus(s(R.string.checking_guide, s(R.string.sports_title)))
        val hits = EpgManager.sportsTonight(context, 10)
        if (hits.isEmpty()) {
            showInstantError(s(R.string.sports_none), decision.language)
            return
        }
        // "Is there a match now? play it": play the first live one directly.
        val wantsPlay = decision.param.equals("play", true) ||
            Regex("""(?i)play|شغل|حط|ولع""").containsMatchIn(decision.transcript)
        if (wantsPlay) {
            val live = hits.firstOrNull { it.isLiveNow && it.channel != null }
            if (live != null) {
                setStatus(s(R.string.opening_channel, live.displayChannelName))
                executeAndDismiss(XtreamClient.playLiveChannel(context, live.channel!!), decision.language, decision.modelUsed)
                return
            }
        }
        val items = hits.map { h ->
            val tag = if (h.isLiveNow) s(R.string.live_now_tag) else EpgManager.formatLocalTime(h.programme.startMs)
            PickerItem(h.programme.title, s(R.string.sports_sub, tag, h.displayChannelName)) {
                val ch = h.channel
                if (ch != null) XtreamClient.playLiveChannel(context, ch)
                else TvActionExecutor.ExecutionResult(false, s(R.string.channel_not_found, h.displayChannelName), s(R.string.channel_not_found, h.displayChannelName))
            }
        }
        val spoken = hits.take(3).joinToString(". ") {
            s(R.string.spoken_starts_at, it.programme.title, EpgManager.formatLocalTime(it.programme.startMs), it.displayChannelName)
        }
        showPicker(s(R.string.sports_title), items, spoken, decision.language)
    }

    private suspend fun handleBrowseWizziAction(decision: GeminiClient.AssistantDecision) {
        val target = decision.param.ifBlank { "live" }.lowercase()
        if (target == "refresh") {
            setStatus(s(R.string.refreshing_catalog))
            val fresh = WizziCatalog.refreshNow(context)
            val movies = withContext(Dispatchers.IO) { MovieCatalog.getMovies(context) }
            val body = s(R.string.catalog_body, fresh.liveChannels.size, fresh.series.size, movies.size)
            val spoken = s(R.string.catalog_spoken, fresh.liveChannels.size, fresh.series.size, movies.size)
            presentListAndSpeak(s(R.string.catalog_updated_title), body, spoken, decision.language)
            return
        }
        setStatus(s(R.string.browsing))
        val (title, lines) = WizziCatalog.browseWizzi(context, target, decision.query)
        val body = lines.joinToString("\n")
        val conciseSpoken = lines.take(4).joinToString(", ") { it.removePrefix("• ").substringBefore(" [") }
        val spoken = if (conciseSpoken.isNotEmpty()) "$title: $conciseSpoken." else title
        presentListAndSpeak(title, body, spoken, decision.language)
    }

    // ---- series ----

    private suspend fun resolveSeries(query: String): WizziCatalog.SeriesEntry? {
        if (query.isNotEmpty() && !query.equals("_last_", ignoreCase = true)) {
            return WizziCatalog.findSeries(context, query)
        }
        val snap = WizziCatalog.getSnapshot(context)
        val np = ConversationState.nowPlaying
        if (np != null && np.seriesId.isNotEmpty()) {
            snap.series.firstOrNull { it.id == np.seriesId }?.let { return it }
        }
        val last = WizziCatalog.getLastWatchedSeries(context) ?: return null
        return snap.series.firstOrNull { it.id == last.seriesId }
            ?: WizziCatalog.SeriesEntry(last.seriesId, last.seriesName, "", "", "", "", "")
    }

    private suspend fun handlePlaySeriesAction(decision: GeminiClient.AssistantDecision) {
        val query = decision.query.trim()
        val paramLow = decision.param.lowercase()
        val normTranscript = TextNorm.normalize(decision.transcript)
        val latest = paramLow == "latest" || normTranscript.contains("latest") || normTranscript.contains("اخر حلقه") ||
            normTranscript.contains("احدث حلقه")
        val forceNext = !latest && (paramLow == "next" || decision.transcript.contains("next", ignoreCase = true) ||
            decision.transcript.contains("الجاية") || decision.transcript.contains("التالي"))

        val seasonMatch = (Regex("(?:s|season)\\s*(\\d+)").find(paramLow)
            ?: Regex("(?:s|season)\\s*(\\d+)").find(normTranscript))
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        val epMatch = (Regex("(?:e|episode)\\s*(\\d+)").find(paramLow)
            ?: Regex("(?:e|episode)\\s*(\\d+)").find(normTranscript))
            ?.groupValues?.getOrNull(1)?.toIntOrNull()

        val plainTitle = query.isNotEmpty() && !query.equals("_last_", ignoreCase = true) && seasonMatch == null &&
            epMatch == null && !latest && !forceNext && paramLow.isBlank()
        if (plainTitle && tryChooseSource(decision, "series", query)) return

        val seriesEntry = resolveSeries(query)
        if (seriesEntry == null && plainTitle) {
            // The model guessed "series" for a bare title; it may be a film (Wizzi or another app).
            if (tryChooseSource(decision, "movie", query)) return
            if (MovieCatalog.findBestMatch(context, query) != null) {
                handleMovieAction(decision.copy(action = "play_movie"), ConfigStore.getApiKey(context))
                return
            }
        }
        if (seriesEntry == null) {
            showInstantError(
                if (query.isEmpty()) s(R.string.no_recent_series) else s(R.string.series_not_found, query),
                decision.language
            )
            return
        }

        setStatus(s(R.string.loading_title, TextNorm.stripYear(seriesEntry.name)))
        val res = XtreamClient.playSeriesEpisode(
            context = context,
            series = seriesEntry,
            requestedSeason = seasonMatch,
            requestedEpisode = epMatch,
            forceNextEpisode = forceNext,
            latest = latest
        )
        FavoritesStore.setZapFavorites(context, false)
        executeAndDismiss(res, decision.language, decision.modelUsed)
    }

    private suspend fun handleSeriesInfo(decision: GeminiClient.AssistantDecision, apiKey: String) {
        val entry = resolveSeries(decision.query.trim())
        if (entry == null) {
            showInstantError(s(R.string.series_info_none), decision.language)
            return
        }
        setStatus(s(R.string.loading_title, TextNorm.stripYear(entry.name)))
        val info = XtreamClient.fetchSeriesInfo(context, entry)
        val name = TextNorm.stripYear(entry.name)
        val norm = TextNorm.normalize(decision.transcript)
        val countQ = Regex("how many|combien|\\bseasons?\\b|\\bepisodes?\\b|كم|عدد|مواسم|موسم|حلقات|حلقه").containsMatchIn(norm)
        val aboutQ = Regex("\\babout\\b|story|plot|قصه|عن ايش|عن ماذا|ماذا يحكي|de quoi").containsMatchIn(norm)
        val plotShort = info?.plot.orEmpty().let { p ->
            val first = p.split(Regex("(?<=[.!?؟])\\s")).firstOrNull().orEmpty()
            if (first.length in 20..260) first else p.take(220)
        }
        val counts = if (info != null && info.episodes > 0) s(R.string.series_info_counts, name, info.seasons, info.episodes) else ""

        if (countQ && counts.isNotEmpty() && !aboutQ) {
            showAnswerAndSpeak(counts, decision.language, decision.modelUsed, apiKey, showModel = false)
            return
        }
        if (aboutQ && plotShort.isNotEmpty()) {
            showAnswerAndSpeak(plotShort, decision.language, decision.modelUsed, apiKey, showModel = false)
            return
        }
        val facts = buildString {
            append("Series \"").append(name).append("\"")
            if (info != null) {
                append(": ").append(info.seasons).append(" seasons, ").append(info.episodes).append(" episodes")
                if (info.rating.isNotEmpty()) append(", rating ").append(info.rating)
                if (info.plot.isNotEmpty()) append("; plot: ").append(info.plot.take(300))
            }
        }
        setStatus(s(R.string.searching))
        val grounded = GeminiClient.answerDeepOrSearch(
            context, apiKey, decision.transcript.ifBlank { decision.query }, decision.language, facts
        )
        val text = grounded?.first ?: listOf(counts, plotShort).filter { it.isNotEmpty() }.joinToString(" ")
            .ifEmpty { s(R.string.answer_failed) }
        showAnswerAndSpeak(text, decision.language, grounded?.second ?: decision.modelUsed, apiKey, showModel = false)
    }

    private suspend fun handleRecommendSeriesAction(decision: GeminiClient.AssistantDecision, apiKey: String) {
        val shouldPlay = decision.param.equals("play", ignoreCase = true)
        val criteria = decision.query.ifBlank { decision.transcript }
        val snapshot = WizziCatalog.getSnapshot(context)
        if (snapshot.series.isEmpty()) {
            showInstantError(s(R.string.series_catalog_unavailable), decision.language)
            return
        }

        val want = if (shouldPlay) 1 else 5
        var usedModel = decision.modelUsed
        var summary = ""
        val pickedEntries: List<WizziCatalog.SeriesEntry> = if (TextNorm.needsSemanticPick(criteria)) {
            setStatus(s(R.string.picking_series, snapshot.series.size))
            val slice = WizziCatalog.buildSeriesPromptSlice(context, criteria)
            val picked = GeminiClient.pickFromCatalog(
                context = context, apiKey = apiKey, itemType = "series", criteria = criteria,
                language = decision.language, count = want, catalogSlice = slice
            )
            if (picked != null) {
                usedModel = picked.modelUsed
                summary = picked.summary
                picked.ids.mapNotNull { id -> snapshot.series.firstOrNull { it.id == id } }
            } else {
                WizziCatalog.pickSeriesLocal(context, criteria, want)
            }
        } else {
            WizziCatalog.pickSeriesLocal(context, criteria, want)
        }

        if (shouldPlay) {
            val target = pickedEntries.firstOrNull() ?: snapshot.series.random()
            setStatus(s(R.string.loading_title, TextNorm.stripYear(target.name)))
            val res = XtreamClient.playSeriesEpisode(context, target, null, null, false)
            executeAndDismiss(res, decision.language, usedModel)
        } else {
            val items = pickedEntries.ifEmpty { snapshot.series.shuffled().take(5) }.map { seriesItem(it) }
            val spoken = summary.ifBlank { items.joinToString(", ") { TextNorm.stripYear(it.title) } }
            showPicker(s(R.string.recommended_series_title, usedModel), items, spoken, decision.language)
        }
    }

    private fun seriesItem(entry: WizziCatalog.SeriesEntry): PickerItem {
        val sub = listOf(entry.year, entry.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty(), entry.categoryName)
            .filter { it.isNotEmpty() }.joinToString(" • ")
        return PickerItem(TextNorm.stripYear(entry.name), sub, entry.cover) {
            XtreamClient.playSeriesEpisode(context, entry, null, null, false)
        }
    }

    // ---- movies ----

    private suspend fun handleMovieAction(decision: GeminiClient.AssistantDecision, apiKey: String) {
        val shouldPlay = decision.action == "play_movie" ||
            decision.param.equals("play", ignoreCase = true)
        val criteria = decision.query.ifBlank { decision.transcript }
        val movies = withContext(Dispatchers.IO) { MovieCatalog.getMovies(context) }

        if (movies.isEmpty()) {
            showInstantError(s(R.string.movie_catalog_unavailable), decision.language)
            return
        }

        if (shouldPlay && !criteria.equals("random", ignoreCase = true)) {
            if (tryChooseSource(decision, "movie", criteria)) return
            val directMatch = withContext(Dispatchers.IO) { MovieCatalog.findBestMatch(context, criteria) }
            if (directMatch != null) {
                startMovie(directMatch, decision.language)
                return
            }
        }

        val want = if (shouldPlay) 1 else 5
        var usedModel = decision.modelUsed
        var summary = ""
        val matchedEntries: List<MovieCatalog.MovieEntry> = if (TextNorm.needsSemanticPick(criteria)) {
            setStatus(s(R.string.picking_movies, movies.size))
            val slice = withContext(Dispatchers.IO) { MovieCatalog.buildCandidatePromptSlice(context, criteria) }
            val picked = GeminiClient.pickFromCatalog(
                context = context, apiKey = apiKey, itemType = "movie", criteria = criteria,
                language = decision.language, count = want, catalogSlice = slice
            )
            if (picked != null) {
                usedModel = picked.modelUsed
                summary = picked.summary
                picked.ids.mapNotNull { id -> movies.firstOrNull { it.id == id } }
            } else {
                withContext(Dispatchers.IO) { MovieCatalog.pickMoviesLocal(context, criteria, want) }
            }
        } else {
            withContext(Dispatchers.IO) { MovieCatalog.pickMoviesLocal(context, criteria, want) }
        }

        if (shouldPlay) {
            val target = matchedEntries.firstOrNull() ?: movies.filter { it.verified }.ifEmpty { movies }.random()
            startMovie(target, decision.language)
        } else {
            val entries = matchedEntries.ifEmpty { movies.filter { it.verified }.ifEmpty { movies }.shuffled().take(5) }
            val items = entries.map { movieItem(it) }
            val spoken = summary.ifBlank { entries.joinToString(", ") { it.name } }
            showPicker(s(R.string.recommended_movies_title, usedModel), items, spoken, decision.language)
        }
    }

    private fun movieItem(m: MovieCatalog.MovieEntry): PickerItem {
        val sub = listOf(m.year, m.rating.takeIf { it.isNotEmpty() }?.let { "★ $it" }.orEmpty(), m.category)
            .filter { it.isNotEmpty() }.joinToString(" • ")
        return PickerItem(TextNorm.stripYear(m.name), sub, m.poster, movie = m) {
            XtreamClient.resolveAndPlay(context, m)
        }
    }

    /** Plays a movie, asking "Resume from 42:10?" first when an unfinished position exists. */
    private suspend fun startMovie(movie: MovieCatalog.MovieEntry, language: String = Lang.current ?: "en") {
        val w = WatchStore.get(context, WatchStore.movieKey(movie.id))
        if (w != null && !w.finished && w.positionMs >= RESUME_PROMPT_MIN_MS) {
            pendingResume = PendingResume(movie, w.positionMs)
            hidePicker()
            val at = formatClock(w.positionMs)
            setStatus(s(R.string.resume_prompt, at))
            tvAnswer?.text = TextNorm.stripYear(movie.name)
            tvAnswer?.visibility = View.VISIBLE
            setHint(s(R.string.resume_hint))
            speakOut(s(R.string.resume_prompt, at), language)
            return
        }
        playMovie(movie, 0L)
    }

    private suspend fun playMovie(movie: MovieCatalog.MovieEntry, resumeMs: Long) {
        setStatus(s(R.string.opening_channel, movie.name))
        val res = XtreamClient.resolveAndPlay(context, movie, resumeMs)
        executeAndDismiss(res, Lang.current ?: "en", null)
    }

    private fun formatClock(ms: Long): String {
        val total = ms / 1000L
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%02d:%02d", m, sec)
    }

    // ---- continue watching / favourites / picking ----

    private suspend fun handleContinueWatching(decision: GeminiClient.AssistantDecision) {
        val entries = withContext(Dispatchers.IO) { WatchStore.recentUnfinished(context, 5) }
        if (entries.isEmpty()) {
            showInstantError(s(R.string.continue_none), decision.language)
            return
        }
        val snap = WizziCatalog.getSnapshot(context)
        val items = entries.map { e ->
            if (e.kind == "movie") {
                val movie = MovieCatalog.MovieEntry(e.itemId, e.title, "", verified = true, ext = e.ext, poster = e.poster)
                PickerItem(
                    TextNorm.stripYear(e.title), s(R.string.continue_sub_movie, formatClock(e.positionMs)), e.poster, movie
                ) { XtreamClient.resolveAndPlay(context, movie, e.positionMs) }
            } else {
                val series = snap.series.firstOrNull { it.id == e.seriesId }
                    ?: WizziCatalog.SeriesEntry(e.seriesId, e.seriesName, "", "", "", "", "", e.poster)
                PickerItem(
                    TextNorm.stripYear(e.seriesName.ifEmpty { e.title }),
                    s(R.string.continue_sub_ep, e.season, e.episode, formatClock(e.positionMs)),
                    e.poster.ifEmpty { series.cover }
                ) { XtreamClient.playSeriesEpisode(context, series, null, null, false) }
            }
        }
        val spoken = items.take(3).joinToString(", ") { it.title }
        showPicker(s(R.string.continue_title), items, spoken, decision.language)
    }

    private suspend fun handleFavorites(decision: GeminiClient.AssistantDecision) {
        val param = decision.param.lowercase().trim()
        when (param) {
            "add", "remove" -> {
                val query = decision.query.trim()
                var ch: WizziCatalog.LiveChannel? = null
                if (query.isNotEmpty()) {
                    ch = WizziCatalog.findLiveChannel(context, query, prefer4k = true)
                } else {
                    val np = ConversationState.nowPlaying
                    if (np != null && np.type == TvPlayerActivity.MODE_LIVE) {
                        ch = WizziCatalog.getSnapshot(context).liveChannels.firstOrNull { it.id == np.id }
                    }
                }
                if (ch == null) {
                    showInstantError(s(R.string.fav_none_current), decision.language)
                    return
                }
                val msg = if (param == "add") {
                    FavoritesStore.add(context, ch.id)
                    s(R.string.fav_added, ch.name)
                } else {
                    FavoritesStore.remove(context, ch.id)
                    s(R.string.fav_removed, ch.name)
                }
                presentListAndSpeak(s(R.string.fav_title), msg, msg, decision.language)
            }
            else -> {
                val ids = FavoritesStore.ids(context)
                val snap = WizziCatalog.getSnapshot(context)
                val chans = ids.mapNotNull { id -> snap.liveChannels.firstOrNull { it.id == id } }
                if (chans.isEmpty()) {
                    showInstantError(s(R.string.fav_empty), decision.language)
                    return
                }
                val items = chans.take(6).map { ch ->
                    PickerItem(ch.name, ch.categoryName, ch.icon) {
                        FavoritesStore.setZapFavorites(context, true)
                        XtreamClient.playLiveChannel(context, ch)
                    }
                }
                showPicker(s(R.string.fav_title), items, items.take(3).joinToString(", ") { it.title }, decision.language)
            }
        }
    }

    private suspend fun handlePickItem(decision: GeminiClient.AssistantDecision) {
        val idx = decision.param.filter { it.isDigit() }.toIntOrNull()
            ?: ordinalFromText(TextNorm.normalize(decision.transcript))
            ?: 1
        val item = ConversationState.pickFromList(idx)
        if (item == null) {
            showInstantError(s(R.string.pick_none), decision.language)
            return
        }
        hidePicker()
        runPicked(item)
    }

    private fun ordinalFromText(norm: String): Int? = when {
        norm.contains("first") || norm.contains("الاول") -> 1
        norm.contains("second") || norm.contains("الثاني") || norm.contains("الثانيه") -> 2
        norm.contains("third") || norm.contains("الثالث") -> 3
        norm.contains("fourth") || norm.contains("الرابع") -> 4
        norm.contains("fifth") || norm.contains("الخامس") -> 5
        norm.contains("sixth") || norm.contains("السادس") -> 6
        else -> null
    }

    private suspend fun runPicked(item: PickerItem) {
        val movie = item.movie
        if (movie != null) {
            startMovie(movie)
            return
        }
        setStatus(s(R.string.opening_channel, item.title))
        val res = item.onPick()
        executeAndDismiss(res, Lang.current ?: "en", null)
    }

    // ---- sleep timer / prayer / weather ----

    private fun handleSleepTimer(decision: GeminiClient.AssistantDecision) {
        val p = decision.param.lowercase().trim()
        val msg: String
        if (p == "cancel" || p == "off" || p == "stop") {
            Reminders.cancelSleep(context)
            msg = s(R.string.sleep_cancelled)
        } else {
            val num = p.filter { it.isDigit() }.toIntOrNull()
            if (p == "now" || p.startsWith("s")) {
                // Seconds ("s5") or "now": no warning banner, straight to the sleep screen.
                val secs = if (p == "now") 3 else (num ?: 5).coerceIn(1, 3600)
                Reminders.scheduleSleepSeconds(context, secs)
                msg = s(R.string.sleep_set_seconds, secs)
            } else {
                val minutes = num?.coerceIn(1, 600) ?: 30
                Reminders.scheduleSleep(context, minutes)
                // Open the local ADB link now so a one-time "Allow USB debugging?" prompt shows while you're watching.
                scope.launch { LocalAdb.prime(context.applicationContext) }
                msg = s(R.string.sleep_set, minutes)
            }
        }
        presentListAndSpeak(s(R.string.sleep_title), msg, msg, decision.language)
    }

    private fun handlePrayerTimes(decision: GeminiClient.AssistantDecision) {
        val p = decision.param.lowercase().trim()
        val tz = TimeZone.getTimeZone(PrayerTimes.TRIPOLI_TZ)
        val today = Calendar.getInstance(tz)
        val t = PrayerTimes.forDate(today, tz)
        fun name(key: String) = ReminderReceiver.prayerName(context, key)
        fun time(key: String) = PrayerTimes.format(
            when (key) {
                "fajr" -> t.fajr
                "sunrise" -> t.sunrise
                "dhuhr" -> t.dhuhr
                "asr" -> t.asr
                "maghrib" -> t.maghrib
                else -> t.isha
            }
        )

        if (p == "banner_on" || p == "banner_off") {
            val on = p == "banner_on"
            FavoritesStore.setPrayerBannerEnabled(context, on)
            if (on) Reminders.schedulePrayerBanner(context) else Reminders.cancelPrayerBanner(context)
            val msg = s(if (on) R.string.prayer_banner_on else R.string.prayer_banner_off)
            presentListAndSpeak(s(R.string.prayer_title), msg, msg, decision.language)
            return
        }

        val keys = listOf("fajr", "sunrise", "dhuhr", "asr", "maghrib", "isha")
        if (p in keys) {
            val msg = s(R.string.prayer_at, name(p), time(p))
            presentListAndSpeak(s(R.string.prayer_title), msg, msg, decision.language)
            return
        }
        val (nextKey, nextAt) = PrayerTimes.next(System.currentTimeMillis(), tz)
        val nextTime = PrayerTimes.format(PrayerTimes.hourOf(nextAt, tz))
        val nextMsg = s(R.string.prayer_next, name(nextKey), nextTime)
        if (p == "all") {
            val body = keys.joinToString("\n") { s(R.string.prayer_row, name(it), time(it)) }
            presentListAndSpeak(s(R.string.prayer_title), body, nextMsg, decision.language)
        } else {
            presentListAndSpeak(s(R.string.prayer_title), nextMsg, nextMsg, decision.language)
        }
    }

    private suspend fun handleWeather(decision: GeminiClient.AssistantDecision) {
        setStatus(s(R.string.searching))
        val f = WeatherClient.fetch(context, decision.query)
        if (f == null) {
            showInstantError(s(R.string.weather_failed), decision.language)
            return
        }
        val param = decision.param.ifBlank {
            if (TextNorm.normalize(decision.transcript).contains("tomorrow") || decision.transcript.contains("بكرة") ||
                decision.transcript.contains("غدا")
            ) "tomorrow" else "today"
        }
        val (title, body) = WeatherClient.spoken(context, f, param)
        presentListAndSpeak(title, body, body, decision.language)
    }

    // ---- player control (voice while watching) ----

    private suspend fun handlePlayerControl(decision: GeminiClient.AssistantDecision) {
        val cmd = PlayerCommand.parse(decision.param)
        if (cmd == null) {
            showInstantError(s(R.string.pc_bad_command), decision.language)
            return
        }
        val res = PlayerBus.send(cmd)
        if (res == null) {
            // Our player is not open: the user means the app in front (SmartTube...). Seek / pause / play it instead.
            val p = decision.param.trim().lowercase()
            val seekS = Regex("""^seek:([+-]?\d+)$""").find(p)?.groupValues?.get(1)?.toIntOrNull()
            val exec = when {
                seekS != null -> SmartTubeControl.seek(context, seekS, decision.language)
                p in setOf("pause", "play", "play_pause", "next", "previous", "stop") ->
                    TvActionExecutor.execute(context, decision.copy(action = "media_control", param = if (p == "pause" || p == "play") "play_pause" else p), emptyList())
                else -> null
            }
            if (exec != null) executeAndDismiss(exec, decision.language, decision.modelUsed)
            else showInstantError(s(R.string.pc_no_player), decision.language)
            return
        }
        if (res.ok) {
            executeAndDismiss(
                TvActionExecutor.ExecutionResult(true, res.message.ifBlank { s(R.string.done) }),
                decision.language, decision.modelUsed
            )
        } else {
            showInstantError(res.message.ifBlank { s(R.string.request_failed) }, decision.language)
        }
    }

    // ---- my team mode / results / standings ----

    private suspend fun handleMyTeams(decision: GeminiClient.AssistantDecision) {
        val param = decision.param.lowercase().trim()
        val query = decision.query.trim()
        val lang = decision.language
        when (param) {
            "add" -> {
                if (query.isEmpty()) {
                    showInstantError(s(R.string.team_which), lang)
                    return
                }
                setStatus(s(R.string.checking_guide, query))
                val found = withContext(Dispatchers.IO) { FixturesClient.findTeam(query) }
                if (found == null) {
                    showInstantError(s(R.string.team_unknown, query), lang)
                    return
                }
                val name = found.second
                val added = FavoritesStore.addTeam(context, name)
                FavoritesStore.setTeamLang(context, lang)
                TeamSync.ensureScheduled(context, 6L * 60L * 60_000L)
                TeamSync.syncAsync(context)
                val msg = s(if (added) R.string.team_added else R.string.team_exists, name)
                presentListAndSpeak(s(R.string.team_title), msg, msg, lang)
            }
            "remove" -> {
                val removed = if (query.isEmpty()) null else FavoritesStore.removeTeam(context, query)
                if (removed == null) {
                    showInstantError(s(R.string.team_not_in_list, query), lang)
                    return
                }
                TeamSync.onTeamRemoved(context, removed)
                val msg = s(R.string.team_removed, removed)
                presentListAndSpeak(s(R.string.team_title), msg, msg, lang)
            }
            else -> {
                val teams = FavoritesStore.teams(context)
                if (teams.isEmpty()) {
                    showInstantError(s(R.string.team_none), lang)
                    return
                }
                val spoken = s(R.string.team_list_spoken, teams.joinToString(", "))
                presentListAndSpeak(s(R.string.team_title), teams.joinToString("\n") { "• $it" }, spoken, lang)
            }
        }
    }

    private fun shortDate(ms: Long, lang: String): String {
        val loc = if (lang.startsWith("ar")) Locale("ar") else Locale.ENGLISH
        val f = java.text.SimpleDateFormat("d MMM", loc)
        f.timeZone = TimeZone.getTimeZone(PrayerTimes.TRIPOLI_TZ)
        return f.format(ms).replace(Regex("[\u0660-\u0669]")) { m -> ('0' + (m.value[0] - '\u0660')).toString() }
    }

    private fun outcomeWord(o: String): String = when (o) {
        "W" -> s(R.string.res_won)
        "L" -> s(R.string.res_lost)
        "D" -> s(R.string.res_drew)
        else -> ""
    }

    private suspend fun handleTeamResults(decision: GeminiClient.AssistantDecision) {
        val lang = decision.language
        val q = decision.query.trim()
        val teams = if (q.isNotEmpty()) listOf(q) else FavoritesStore.teams(context).take(3)
        if (teams.isEmpty()) {
            showInstantError(s(R.string.team_which), lang)
            return
        }
        setStatus(s(R.string.checking_guide, teams.first()))
        val body = ArrayList<String>()
        val spoken = ArrayList<String>()
        for (t in teams) {
            val res = ResultsClient.lastResults(t, if (teams.size == 1) 5 else 2) ?: continue
            val (name, list) = res
            if (list.isEmpty()) continue
            if (teams.size > 1) body.add(name)
            for (r in list) {
                val tag = outcomeWord(r.outcome).let { if (it.isEmpty()) "" else " [$it]" }
                body.add(
                    "• " + shortDate(r.dateMs, lang) + "  " + r.scoreLine() +
                        (if (r.competition.isNotBlank()) " (" + r.competition + ")" else "") + tag
                )
            }
            spoken.add(
                s(R.string.results_spoken, name, list.take(3).joinToString(". ") {
                    (outcomeWord(it.outcome) + " " + it.scoreLine()).trim()
                })
            )
        }
        if (body.isEmpty()) {
            showInstantError(s(R.string.results_none, q.ifEmpty { teams.first() }), lang)
            return
        }
        presentListAndSpeak(s(R.string.results_title), body.joinToString("\n"), spoken.joinToString(" "), lang)
    }

    private suspend fun handleStandings(decision: GeminiClient.AssistantDecision) {
        val lang = decision.language
        val slug = ResultsClient.leagueSlug(decision.query) ?: ResultsClient.leagueSlug(decision.transcript)
        if (slug == null) {
            showInstantError(s(R.string.standings_which), lang)
            return
        }
        setStatus(s(R.string.searching))
        val st = ResultsClient.standings(slug)
        if (st == null) {
            showInstantError(s(R.string.standings_failed), lang)
            return
        }
        val mine = FavoritesStore.teams(context)
        fun isMine(r: ResultsClient.StandingRow) = mine.any { m -> TextNorm.normalize(m) == TextNorm.normalize(r.team) }
        fun line(r: ResultsClient.StandingRow) = s(R.string.standing_row, r.rank, r.team, r.points, r.played, r.goalDiff)
        val shown = LinkedHashSet<ResultsClient.StandingRow>(st.rows.take(8))
        for (r in st.rows) if (isMine(r)) shown.add(r)
        val body = shown.joinToString("\n") { line(it) }
        val spokenTop = st.rows.take(3).joinToString(", ") { s(R.string.standing_spoken, it.rank, it.team, it.points) }
        val myLine = st.rows.firstOrNull { isMine(it) }
            ?.let { " " + s(R.string.standing_mine, it.team, it.rank, it.points) }.orEmpty()
        presentListAndSpeak(st.name.ifBlank { s(R.string.standings_title) }, body, spokenTop + myLine, lang)
    }

    // ---- App Pilot (third-party apps without deep links) ----

    /** "What romantic comedies are on Oscar?": answer from the app's index as a list; picking one pilots the app. */
    private suspend fun handleAppCatalog(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>) {
        val app = AppCatalog.resolveApp(apps, decision.packageName.ifBlank { decision.player })
        if (app == null) {
            showInstantError(s(R.string.app_not_found_speak), decision.language)
            return
        }
        val entries = withContext(Dispatchers.IO) { AppIndex.load(context) }
            .filter { it.pkg == app.packageName && it.kind == "vod" }
            .distinctBy { it.title.trim().lowercase() }
        if (entries.isEmpty()) {
            showInstantError(s(R.string.app_catalog_empty, app.label), decision.language)
            return
        }
        val criteria = decision.query.ifBlank { decision.transcript }
        val slice = entries.take(220).mapIndexed { i, e -> "$i|${e.title}|${e.section}" }.joinToString("\n")
        val picked = GeminiClient.pickFromCatalog(
            context, ConfigStore.getApiKey(context), "title", criteria, decision.language, 6, slice
        )
        val chosen = picked?.ids?.mapNotNull { it.trim().toIntOrNull()?.let { i -> entries.getOrNull(i) } }.orEmpty()
        if (chosen.isEmpty()) {
            showInstantError(s(R.string.app_catalog_none, app.label), decision.language)
            return
        }
        val items = chosen.map { e ->
            PickerItem(e.title, e.section.ifBlank { app.label }) {
                AppPilot.start(context, app, "movie " + e.title, decision.language, speak = !headless)
                TvActionExecutor.ExecutionResult(true, s(R.string.pilot_started, app.label))
            }
        }
        val spoken = picked?.summary?.ifBlank { null } ?: chosen.take(3).joinToString(", ") { it.title }
        showPicker(s(R.string.app_catalog_title, app.label), items, spoken, decision.language)
    }

    private suspend fun handleAppPilot(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>) {
        val ident = decision.packageName.ifBlank { decision.player }
        val app = AppCatalog.resolveApp(apps, ident)
        if (app == null) {
            showInstantError(s(R.string.app_not_found_speak), decision.language)
            return
        }
        val goal = decision.query.ifBlank { decision.transcript }
        if (Health.isAppDown(app.packageName)) {
            // The owner named an app that was marked down: say so and offer the next source (Wizzi first when it has it).
            val g = Goal.parse(goal)
            val kind = SourceSearch.requestKind(g.intent)
            val rows = if (kind == null) emptyList() else
                SourceSearch.collectRows(context, kind, g.title, decision.language, !headless, setOf(app.packageName)).filter { !it.cand.down }
            if (rows.isNotEmpty()) {
                val name = SourceSearch.sourceName(context, app.packageName)
                showPicker(
                    s(R.string.source_down, name), rows.take(3).map { it.item },
                    s(R.string.source_offer, name, SourceSearch.sourceName(context, rows.first().cand.source)), decision.language
                )
                return
            }
        }
        startPilot(app, goal, decision.language, decision.modelUsed)
    }

    /** Wizzi + index search: one source plays directly, several (or one app source) go through the picker. */
    private suspend fun tryChooseSource(decision: GeminiClient.AssistantDecision, kind: String, query: String): Boolean {
        if (query.isBlank() || !AppIndex.hasData(context)) return false
        val rows = SourceSearch.collectRows(context, kind, query, decision.language, speak = !headless)
        return when (val d = SourceRank.decide(rows.map { it.cand })) {
            SourceRank.Decision.None -> false
            is SourceRank.Decision.Single -> {
                if (d.pick.source == SourceRank.WIZZI) {
                    false // Wizzi only: the normal path (resume prompts, episodes...) handles it
                } else {
                    val row = rows.first { it.cand.source == d.pick.source }
                    hidePicker()
                    runPicked(row.item)
                    true
                }
            }
            is SourceRank.Decision.Ask -> {
                val items = d.rows.mapNotNull { c -> rows.firstOrNull { it.cand.source == c.source }?.item }
                showPicker(s(R.string.source_pick_title, query), items, s(R.string.source_pick_spoken, query), decision.language)
                true
            }
        }
    }

    private fun resolveTargets(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>): List<String> {
        val ident = decision.packageName.ifBlank { decision.player.takeIf { it != "smarttube" }.orEmpty() }
        if (ident.isBlank()) return PilotSafety.THIRD_PARTY.filter { p -> apps.any { it.packageName == p } }
        val app = AppCatalog.resolveApp(apps, ident)
            ?: AppCatalog.resolveApp(apps, AppIndexer.shortToPkg(ident).orEmpty())
        return if (app == null) emptyList() else listOf(app.packageName)
    }

    private fun handleAppStatus(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>) {
        val pkgs = resolveTargets(decision, apps)
        if (pkgs.isEmpty()) {
            showInstantError(s(R.string.app_not_found_speak), decision.language)
            return
        }
        val now = System.currentTimeMillis()
        val lines = pkgs.map { pkg ->
            val name = if (pkg in PilotSafety.THIRD_PARTY) SourceSearch.sourceName(context, pkg)
            else apps.firstOrNull { it.packageName == pkg }?.label ?: pkg
            if (Health.isAppDown(pkg, now)) s(R.string.app_status_down, name, Health.minutesLeft(pkg, now)) else s(R.string.app_status_ok, name)
        }
        presentListAndSpeak(s(R.string.app_status_title), lines.joinToString("\n"), lines.joinToString(" "), decision.language)
    }

    private suspend fun handleAppMatches(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>) {
        val pkg = resolveTargets(decision, apps).firstOrNull { it in PilotSafety.THIRD_PARTY }
        if (pkg == null) {
            showInstantError(s(R.string.app_not_found_speak), decision.language)
            return
        }
        val name = SourceSearch.sourceName(context, pkg)
        var list = withContext(Dispatchers.IO) { AppIndex.matchesOf(context, pkg) }
        val fresh = list.maxOfOrNull { it.addedMs }?.let { System.currentTimeMillis() - it < IdlePolicy.MATCH_REFRESH_MS } == true
        if (!fresh && PilotAccessibilityService.isConnected()) {
            // Read the app's match page now (the owner asked), then speak it.
            setStatus(s(R.string.matches_indexing, name))
            AppPilot.cancel()
            val j = AppIndexer.start(context, force = true, onlyPkg = pkg, matchesOnly = true)
            withTimeoutOrNull(120_000L) { j?.join() }
            list = withContext(Dispatchers.IO) { AppIndex.matchesOf(context, pkg) }
        }
        if (list.isEmpty()) {
            showInstantError(s(R.string.matches_list_empty, name), decision.language)
            return
        }
        val live = s(R.string.src_live_tag)
        val body = list.take(12).joinToString("\n") { m ->
            val extra = listOf(m.time, if (m.live) live else "").filter { it.isNotBlank() }.joinToString(" • ")
            "• " + m.title + (if (extra.isEmpty()) "" else " [$extra]")
        }
        val spoken = s(R.string.matches_list_spoken, name, list.take(4).joinToString(", ") { m ->
            m.title + (if (m.live) " ($live)" else if (m.time.isNotBlank()) " " + m.time else "")
        })
        presentListAndSpeak(s(R.string.matches_list_title, name), body, spoken, decision.language)
    }

    private fun handlePopupsToggle(decision: GeminiClient.AssistantDecision) {
        val p = decision.param.lowercase().trim()
        val on = when {
            p == "on" || p == "enable" || p == "true" -> true
            p == "off" || p == "disable" || p == "false" -> false
            else -> !PopupWatcher.enabled
        }
        PopupWatcher.setEnabled(context, on)
        val msg = s(if (on) R.string.popups_on else R.string.popups_off)
        presentListAndSpeak(msg, msg, msg, decision.language)
    }

    // ---- close apps fully (force-stop) ----

    private suspend fun handleStopApps(decision: GeminiClient.AssistantDecision, apps: List<AppCatalog.TvApp>) {
        val lang = decision.language
        val p = decision.param.trim().lowercase()
        fun say(text: String) = presentListAndSpeak(text, text, text, lang)
        val ident = decision.packageName.trim().ifBlank { if (p in STOP_MODES || p.isEmpty()) "" else decision.param.trim() }
        when {
            p == "auto_off" || p == "auto_on" -> {
                AutoStop.setEnabled(context, p == "auto_on")
                say(s(if (p == "auto_on") R.string.autostop_on else R.string.autostop_off))
            }
            p == "status" -> {
                setStatus(s(R.string.thinking))
                val playing = AppStopper.playingPackagesOrNull(context)
                val names = playing.orEmpty().map { AppStopper.label(context, it) }.toMutableList()
                if (TvPlayerActivity.isVisible) names.add(0, s(R.string.own_player_label))
                say(
                    when {
                        names.isNotEmpty() -> s(R.string.stop_playing_now, names.joinToString(s(R.string.list_separator)) { BidiText.isolate(it) })
                        playing == null && AppStopper.anythingPlaying(context) -> s(R.string.stop_playing_unknown)
                        else -> s(R.string.stop_none_playing)
                    }
                )
            }
            p == "all" -> {
                setStatus(s(R.string.stop_working))
                TvPlayerActivity.finishCurrent()
                val done = AppStopper.stopAll(context)
                say(if (done.isEmpty()) s(R.string.stop_nothing) else s(R.string.stop_all_done, done.size))
            }
            p == "playing" -> {
                setStatus(s(R.string.stop_working))
                val done = AppStopper.stopPlaying(context)
                say(
                    if (done.isEmpty()) s(R.string.stop_none_playing)
                    else s(R.string.stop_done, done.joinToString(s(R.string.list_separator)) { BidiText.isolate(AppStopper.label(context, it)) })
                )
            }
            ident.isNotBlank() -> {
                val pkg = AppCatalog.resolveApp(apps, ident)?.packageName ?: ident.takeIf { StopRules.isValidPackage(it) }
                if (pkg == null) {
                    showInstantError(s(R.string.app_not_found_speak), lang)
                    return
                }
                val label = AppStopper.label(context, pkg)
                if (AppStopper.isProtected(context, pkg)) {
                    say(s(R.string.stop_protected, BidiText.isolate(label)))
                    return
                }
                val done = AppStopper.forceStop(context, listOf(pkg))
                say(if (done.isEmpty()) s(R.string.stop_failed) else s(R.string.stop_done, BidiText.isolate(label)))
            }
            else -> say(s(R.string.stop_none_playing))
        }
    }

    private suspend fun startPilot(app: AppCatalog.TvApp, goal: String, language: String, modelUsed: String?) {
        if (!PilotAccessibilityService.isConnected()) {
            Log.w(TAG, "App pilot needs the accessibility service. Enable it with: " + PilotAccessibilityService.enableCommands())
            out("PILOT", "accessibility service not connected; " + PilotAccessibilityService.enableCommands())
            showInstantError(s(R.string.pilot_not_enabled), language)
            return
        }
        out("PILOT", "start app=${app.label} (${app.packageName}) goal='$goal'")
        AppPilot.start(context, app, goal, language, speak = !headless)
        executeAndDismiss(TvActionExecutor.ExecutionResult(true, s(R.string.pilot_started, app.label)), language, modelUsed)
    }

    // ---- output helpers ----

    private suspend fun executeAndDismiss(
        res: TvActionExecutor.ExecutionResult,
        language: String,
        modelLabel: String?
    ) {
        if (res.success) {
            setStatus(res.statusLabel)
            if (!modelLabel.isNullOrBlank()) setHint(modelLabel)
            remember(res.statusLabel)
            delay(900L)
            dismissOnce()
        } else {
            showInstantError(res.speakError ?: res.statusLabel, language)
        }
    }

    /** Text result (schedule, guide, prayer times...): shown + spoken, then a 4 s follow-up window. */
    private fun presentListAndSpeak(title: String, body: String, spoken: String, language: String) {
        setStatus(title)
        tvAnswer?.text = body
        tvAnswer?.visibility = View.VISIBLE
        out("BODY", body)
        remember(spoken)
        speakOut(spoken, language) { beginFollowUp() }
    }

    /** B4: up to 6 focusable rows with posters; no auto-dismiss while shown. */
    private fun showPicker(title: String, allItems: List<PickerItem>, spoken: String, language: String) {
        val items = allItems.take(MAX_PICKER_ROWS)
        cancelPendingDismiss()
        followUp = false
        pickerShown = true
        ConversationState.setList(items)
        setStatus(title)
        tvAnswer?.visibility = View.GONE
        out("LIST", items.mapIndexed { i, it -> "${i + 1}. ${it.title} | ${it.subtitle}" }.joinToString(" ; "))
        remember(items.joinToString(", ") { it.title })

        val list = pickerList
        if (list != null) {
            list.removeAllViews()
            val inflater = LayoutInflater.from(context)
            for (item in items) {
                val row = inflater.inflate(R.layout.item_picker_row, list, false)
                row.findViewById<TextView>(R.id.row_title).text = item.title
                val sub = row.findViewById<TextView>(R.id.row_sub)
                sub.text = item.subtitle
                sub.visibility = if (item.subtitle.isEmpty()) View.GONE else View.VISIBLE
                PosterCache.load(item.poster, row.findViewById<ImageView>(R.id.row_poster))
                row.setOnClickListener {
                    activeJob?.cancel()
                    activeJob = scope.launch {
                        hidePicker()
                        runPicked(item)
                    }
                }
                list.addView(row)
            }
            list.visibility = View.VISIBLE
            list.getChildAt(0)?.requestFocus()
        }
        setHint(s(R.string.hint_picker))
        if (spoken.isNotBlank()) speakOut(spoken, language)
    }

    private fun hidePicker() {
        pickerShown = false
        pickerList?.let {
            it.visibility = View.GONE
            it.removeAllViews()
        }
    }

    private fun beginFollowUp() {
        if (isFinished) return
        followUp = true
        setHint(s(R.string.hint_followup))
        scheduleDismiss(FOLLOW_UP_MS)
    }

    private suspend fun showAnswerAndSpeak(
        text: String,
        language: String,
        modelUsed: String,
        apiKey: String,
        showModel: Boolean = true
    ) {
        setStatus(if (showModel) "${s(R.string.app_name)} • $modelUsed" else s(R.string.app_name))
        tvAnswer?.text = text
        tvAnswer?.visibility = View.VISIBLE
        setHint(s(R.string.hint_close))
        out("ANSWER", text)
        remember(text)

        // Local TTS first (A4). Neural only for answers > 100 chars, and only if ready within 1.5 s.
        if (!headless && text.length > 100) {
            val tTts = System.currentTimeMillis()
            val wav = GeminiClient.synthesizeSpeech(context, apiKey, text, language)
            if (wav != null && tts.playWavBytes(wav)) {
                PerfLog.append(context, "tts=neural(${System.currentTimeMillis() - tTts}ms)")
                beginFollowUp()
                return
            }
            PerfLog.append(context, "tts=local (neural not ready in ${System.currentTimeMillis() - tTts}ms)")
        }
        speakOut(text, language) { beginFollowUp() }
    }

    private fun showInstantError(message: String, language: String = Lang.current ?: "en") {
        setStatus(message)
        setHint(s(R.string.hint_close))
        remember(message)
        speakOut(message, language) {
            if (!isFinished) {
                followUp = true
                scheduleDismiss(1400L)
            }
        }
    }

    // ---- keys / lifecycle ----

    fun handleKeyEvent(keyCode: Int, event: KeyEvent?): Boolean {
        if (event?.action != KeyEvent.ACTION_DOWN) return false

        val resume = pendingResume
        if (resume != null) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    pendingResume = null
                    activeJob = scope.launch { playMovie(resume.movie, resume.positionMs) }
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    pendingResume = null
                    activeJob = scope.launch { playMovie(resume.movie, 0L) }
                    true
                }
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                    cancelAndDismiss()
                    true
                }
                else -> false
            }
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                cancelAndDismiss()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (pickerShown) {
                    false // the focused row handles OK
                } else if (isListening) {
                    recorder.stopEarly()
                    true
                } else if (followUp) {
                    start()
                    true
                } else {
                    cancelAndDismiss()
                    true
                }
            }
            KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST -> {
                if (isListening) {
                    recorder.stopEarly()
                } else if (followUp || pickerShown) {
                    start()
                } else {
                    cancelAndDismiss()
                }
                true
            }
            else -> false
        }
    }

    fun cancelAndDismiss() {
        recorder.cancel()
        activeJob?.cancel()
        tts.stop()
        cancelPendingDismiss()
        dismissOnce()
    }

    fun destroy() {
        recorder.cancel()
        activeJob?.cancel()
        if (!headless) tts.stop() // the TTS is shared: a headless run must not cut off real speech
        cancelPendingDismiss()
        scope.cancel()
    }

    private fun dismissOnce() {
        if (!isFinished) {
            isFinished = true
            followUp = false
            onDismiss()
        }
    }

    companion object {
        private const val TAG = "SmartAssistPerf"
        const val TEST_TAG = "SmartAssistTest"
        private const val MAX_PICKER_ROWS = 6
        private const val FOLLOW_UP_MS = 4000L
        private const val RESUME_PROMPT_MIN_MS = 60_000L
        private val STOP_MODES = setOf("all", "playing", "status", "auto_on", "auto_off")
    }
}
