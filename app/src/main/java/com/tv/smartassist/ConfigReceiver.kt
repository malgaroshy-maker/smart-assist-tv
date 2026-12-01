package com.tv.smartassist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Receives ADB broadcasts for configuration (`SET_CONFIG`), performance log inspection (`DUMP_PERF`),
 * and direct movie playback (`PLAY_MOVIE`).
 */
class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_SET_CONFIG -> {
                val apiKey = intent.getStringExtra("api_key")
                val model = intent.getStringExtra("model")
                val iptvServer = intent.getStringExtra("iptv_server")
                val iptvUser = intent.getStringExtra("iptv_user")
                val iptvPass = intent.getStringExtra("iptv_pass")
                ConfigStore.setConfig(context, apiKey, model, iptvServer, iptvUser, iptvPass)
                Log.i(
                    TAG,
                    "Updated config via broadcast (apiKey=${!apiKey.isNullOrBlank()}, iptv=${!iptvUser.isNullOrBlank()})"
                )
            }

            ACTION_DUMP_PERF -> {
                PerfLog.dumpToLogcat(context)
            }

            ACTION_TEST_DICTATE -> {
                // adb shell am broadcast -a com.tv.smartassist.TEST_DICTATE -n com.tv.smartassist/.ConfigReceiver
                //   --es url http://<pc-ip>:<port>/clip.wav   (a 16 kHz WAV served on the LAN)
                // Transcribes the clip like the keyboard mic does; the result goes to the perf log (DUMP_PERF).
                val app = context.applicationContext
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val url = intent.getStringExtra("url").orEmpty()
                        val bytes = java.net.URL(url).openStream().use { it.readBytes() }
                        val t0 = System.currentTimeMillis()
                        val r = GeminiClient.transcribe(app, ConfigStore.getApiKey(app), bytes)
                        PerfLog.append(app, "TEST_DICTATE ${System.currentTimeMillis() - t0}ms -> '${r.getOrNull() ?: "ERR " + Redact.text(r.exceptionOrNull()?.message)}'")
                    } catch (e: Exception) {
                        PerfLog.append(app, "TEST_DICTATE failed: ${Redact.text(e.message)}")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_PLAY_MOVIE -> {
                val movieId = intent.getStringExtra("movie_id")?.trim().orEmpty()
                val movieName = intent.getStringExtra("movie_name")?.trim().orEmpty()
                if (movieId.isEmpty() && movieName.isEmpty()) return

                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val entry = if (movieId.isNotEmpty()) {
                            MovieCatalog.getMovies(context).firstOrNull { it.id == movieId }
                                ?: MovieCatalog.MovieEntry(movieId, movieName.ifEmpty { "Movie $movieId" }, "")
                        } else {
                            MovieCatalog.findBestMatch(context, movieName)
                        }
                        if (entry != null) {
                            val res = XtreamClient.resolveAndPlay(context.applicationContext, entry)
                            Log.i(TAG, "PLAY_MOVIE result: ${res.success} - ${res.statusLabel}")
                        } else {
                            Log.w(TAG, "PLAY_MOVIE not found: id=$movieId name=$movieName")
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_PLAY_LIVE -> {
                val channelName = intent.getStringExtra("channel_name")?.trim().orEmpty()
                if (channelName.isEmpty()) return
                val prefer4k = !intent.getBooleanExtra("hd", false)
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ch = WizziCatalog.findLiveChannel(context.applicationContext, channelName, prefer4k)
                        if (ch != null) {
                            val res = XtreamClient.playLiveChannel(context.applicationContext, ch)
                            Log.i(TAG, "PLAY_LIVE '$channelName' -> '${ch.name}' (id=${ch.id}): ${res.success} - ${res.statusLabel}")
                        } else {
                            Log.w(TAG, "PLAY_LIVE not found: $channelName")
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_PLAY_SERIES -> {
                val seriesName = intent.getStringExtra("series_name")?.trim().orEmpty()
                val season = intent.getIntExtra("season", -1).takeIf { it > 0 }
                val episode = intent.getIntExtra("episode", -1).takeIf { it > 0 }
                val nextEp = intent.getBooleanExtra("next", false)
                val latestEp = intent.getBooleanExtra("latest", false)
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val appCtx = context.applicationContext
                        val entry = if (seriesName.isEmpty()) {
                            WizziCatalog.getLastWatchedSeries(appCtx)?.let { last ->
                                WizziCatalog.getSnapshot(appCtx).series.firstOrNull { it.id == last.seriesId }
                            }
                        } else {
                            WizziCatalog.findSeries(appCtx, seriesName)
                        }
                        if (entry != null) {
                            val res = XtreamClient.playSeriesEpisode(appCtx, entry, season, episode, nextEp, latestEp)
                            Log.i(TAG, "PLAY_SERIES '${entry.name}': ${res.success} - ${res.statusLabel}")
                        } else {
                            Log.w(TAG, "PLAY_SERIES not found: $seriesName")
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_GET_EPG -> {
                val channelName = intent.getStringExtra("channel_name")?.trim().orEmpty()
                if (channelName.isEmpty()) return
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val appCtx = context.applicationContext
                        val ch = WizziCatalog.findLiveChannel(appCtx, channelName, prefer4k = true, preferEpg = true)
                        if (ch != null) {
                            val epg = XtreamClient.fetchShortEpg(appCtx, ch)
                            Log.i(TAG, "GET_EPG '${ch.name}': ok=${epg.success} | ${epg.spokenText}")
                        } else {
                            Log.w(TAG, "GET_EPG channel not found: $channelName")
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_FIND_EPG -> {
                val query = intent.getStringExtra("query")?.trim().orEmpty()
                if (query.isEmpty()) return
                val playMatch = intent.getBooleanExtra("play", false)
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val appCtx = context.applicationContext
                        val hits = EpgManager.searchSchedule(appCtx, query)
                        if (hits.isNotEmpty()) {
                            val top = hits.first()
                            Log.i(TAG, "FIND_EPG '$query' (${hits.size} hits): top=[${top.displayChannelName}] live=${top.isLiveNow} | ${top.programme.title} (${EpgManager.formatLocalTime(top.programme.startMs)}-${EpgManager.formatLocalTime(top.programme.stopMs)})")
                            if (playMatch && top.channel != null) {
                                XtreamClient.playLiveChannel(appCtx, top.channel)
                            }
                        } else {
                            Log.w(TAG, "FIND_EPG '$query': 0 hits")
                        }
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_TEST_TEXT -> {
                // adb shell am broadcast -a com.tv.smartassist.TEST_TEXT -n com.tv.smartassist/.ConfigReceiver                 //   --es text "when is maghrib" [--es lang ar] [--ez ui true]
                val text = intent.getStringExtra("text")?.trim().orEmpty()
                if (text.isEmpty()) return
                val lang = intent.getStringExtra("lang")?.trim()?.ifEmpty { null }
                val ui = intent.getBooleanExtra("ui", false)
                val app = context.applicationContext
                if (ui) {
                    TestHook.pending = text to lang
                    app.startActivity(
                        Intent(app, AssistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else {
                    // Headless: same decision pipeline, actions execute, speech/UI are only logged.
                    val pendingResult = goAsync()
                    CoroutineScope(Dispatchers.Main).launch {
                        val controller = AssistantController(app, null) {}
                        try {
                            controller.runText(text, lang)
                        } catch (e: Exception) {
                            Log.e(AssistantController.TEST_TAG, "TEST_TEXT failed: ${Redact.text(e.message)}")
                        } finally {
                            controller.destroy()
                            pendingResult.finish()
                        }
                    }
                }
            }

            ACTION_TEST_FALLBACK -> {
                // adb shell am broadcast -a com.tv.smartassist.TEST_FALLBACK -n com.tv.smartassist/.ConfigReceiver
                //   --es goal "live match Barcelona" --es pkg com.sneig.livedrama [--es lang ar]
                // Pretends the pilot failed in <pkg> and runs the real fallback: other sources + the picker overlay.
                val goal = intent.getStringExtra("goal")?.trim().orEmpty()
                val pkg = intent.getStringExtra("pkg")?.trim().orEmpty().ifEmpty { PilotSafety.DRAMA }
                val lang = intent.getStringExtra("lang")?.trim().orEmpty().ifEmpty { "ar" }
                if (goal.isEmpty()) return
                val app = context.applicationContext
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val found = SourceSearch.fallbackAfterFailure(
                            app, Goal.parse(goal), pkg, lang, speak = true,
                            noneText = Lang.strFor(app, lang, R.string.pilot_failed, SourceSearch.sourceName(app, pkg)),
                            showOverlay = true
                        )
                        Log.i(TAG, "TEST_FALLBACK goal='$goal' failed=$pkg found=$found")
                    } catch (e: Exception) {
                        Log.w(TAG, "TEST_FALLBACK failed: ${Redact.text(e.message)}")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_RUN_INDEX -> {
                // adb shell am broadcast -a com.tv.smartassist.RUN_INDEX -n com.tv.smartassist/.ConfigReceiver
                //   [--es pkg aya|drama|oscar|<package>] [--ez matches true]
                // Ignores the idle rule and the stop-on-input rule; needs the accessibility service.
                val appCtx = context.applicationContext
                val onlyPkg = AppIndexer.shortToPkg(intent.getStringExtra("pkg"))
                val matchesOnly = intent.getBooleanExtra("matches", false)
                val started = AppIndexer.start(appCtx, force = true, onlyPkg = onlyPkg, matchesOnly = matchesOnly)
                Log.i(TAG, "RUN_INDEX pkg=${onlyPkg ?: "all"} matchesOnly=$matchesOnly started=${started != null}")
            }

            ACTION_CLEAR_RECIPES -> {
                RecipeStore.clearLearned(context.applicationContext, intent.getStringExtra("pkg"))
                Log.i(TAG, "CLEAR_RECIPES done")
            }

            ACTION_CLEAR_REMINDERS -> {
                val app = context.applicationContext
                for (r in Reminders.list(app)) Reminders.remove(app, r.id)
                Log.i(TAG, "CLEAR_REMINDERS: all match reminders removed")
            }

            ACTION_REFRESH_WIZZI -> {
                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val snap = WizziCatalog.refreshNow(context.applicationContext)
                        Log.i(TAG, "REFRESH_WIZZI: live=${snap.liveChannels.size}, series=${snap.series.size}, vod=${snap.vodExtras.size}")
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_SET_CONFIG = "com.tv.smartassist.SET_CONFIG"
        const val ACTION_DUMP_PERF = "com.tv.smartassist.DUMP_PERF"
        const val ACTION_PLAY_MOVIE = "com.tv.smartassist.PLAY_MOVIE"
        const val ACTION_PLAY_LIVE = "com.tv.smartassist.PLAY_LIVE"
        const val ACTION_PLAY_SERIES = "com.tv.smartassist.PLAY_SERIES"
        const val ACTION_GET_EPG = "com.tv.smartassist.GET_EPG"
        const val ACTION_FIND_EPG = "com.tv.smartassist.FIND_EPG"
        const val ACTION_REFRESH_WIZZI = "com.tv.smartassist.REFRESH_WIZZI"
        const val ACTION_CLEAR_REMINDERS = "com.tv.smartassist.CLEAR_REMINDERS"
        const val ACTION_CLEAR_RECIPES = "com.tv.smartassist.CLEAR_RECIPES"
        const val ACTION_RUN_INDEX = "com.tv.smartassist.RUN_INDEX"
        const val ACTION_TEST_TEXT = "com.tv.smartassist.TEST_TEXT"
        const val ACTION_TEST_FALLBACK = "com.tv.smartassist.TEST_FALLBACK"
        const val ACTION_TEST_DICTATE = "com.tv.smartassist.TEST_DICTATE"
        private const val TAG = "SmartAssistConfig"
    }
}

/** One-shot hand-over of a TEST_TEXT command to the overlay (ui=true); keeps AssistActivity free of text extras. */
object TestHook {
    @Volatile
    var pending: Pair<String, String?>? = null

    fun take(): Pair<String, String?>? {
        val p = pending
        pending = null
        return p
    }
}
