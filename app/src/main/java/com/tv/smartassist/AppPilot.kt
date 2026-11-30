package com.tv.smartassist

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** One step chosen by the LLM. */
sealed class PilotAction {
    data class Click(val n: Int) : PilotAction()
    data class Type(val n: Int, val text: String) : PilotAction()
    data class Key(val key: String) : PilotAction()
    data class Scroll(val n: Int, val forward: Boolean) : PilotAction()
    object Wait : PilotAction()
    data class Done(val success: Boolean, val message: String) : PilotAction()
    data class Fail(val reason: String) : PilotAction()

    companion object {
        val KEYS = mapOf(
            "back" to "KEYCODE_BACK",
            "dpad_up" to "KEYCODE_DPAD_UP",
            "dpad_down" to "KEYCODE_DPAD_DOWN",
            "dpad_left" to "KEYCODE_DPAD_LEFT",
            "dpad_right" to "KEYCODE_DPAD_RIGHT",
            "dpad_center" to "KEYCODE_DPAD_CENTER",
            "enter" to "KEYCODE_ENTER"
        )

        fun parse(o: JSONObject): PilotAction? {
            return when (o.optString("action").trim().lowercase()) {
                "click" -> o.optInt("n", -1).takeIf { it > 0 }?.let { Click(it) }
                "type" -> {
                    val n = o.optInt("n", -1)
                    if (n > 0) Type(n, o.optString("text")) else null
                }
                "key" -> o.optString("key").trim().lowercase().takeIf { it in KEYS }?.let { Key(it) }
                "scroll" -> {
                    val n = o.optInt("n", -1)
                    if (n > 0) Scroll(n, !o.optString("dir").trim().lowercase().let { it == "up" || it == "backward" || it == "left" }) else null
                }
                "wait" -> Wait
                "done" -> Done(o.optBoolean("success", true), o.optString("message").trim())
                "fail" -> Fail(o.optString("reason").ifBlank { o.optString("message") }.trim())
                else -> null
            }
        }
    }
}

/**
 * Generic "screen pilot" for third-party apps without deep links: launch the app, replay a recipe when one is
 * known (3 s per step), otherwise (or after a failed step) ask Gemini for the next UI action, execute it, repeat
 * (max 22 steps, 130 s total). Verified successes are learned as recipes.
 */
object AppPilot {
    const val MAX_STEPS = 22
    const val APP_START_GRACE_MS = 10_000L
    const val TOTAL_TIMEOUT_MS = 130_000L
    const val SETTLE_QUIET_MS = 700L
    const val SETTLE_MAX_MS = 3_000L
    private const val TAG = "SmartAssistPilot"
    private const val MAX_TDM_WAITS = 8

    /** Optional per-app hints appended to the goal. */
    val HINTS: Map<String, String> = mapOf(
        PilotSafety.AYA to "AYA TV Pro: the home screen is today's match list (each card: league, two teams, score, time, status; \"انتهت\" = finished). " +
            "Bottom bar: قنوات, calendar (matches), افلام ومسلسلات, اشتراك (NEVER touch اشتراك). Films/series: open افلام ومسلسلات, use the search icon, type ONE keyword, open the result, press مشاهدة; " +
            "playback hands off to WIZ Video Player. A list that spins forever is the server's fault: answer fail.",
        PilotSafety.DRAMA to "Drama Live: top tab row (المفضلة، الأكثر مشاهدة، ليبيا، مباريات مباشر، الوان، شاهد، رياضة، ترفيه عربي، أخبار، أطفال) and a grid of channel tiles with names such as \"Bein S. 1\". " +
            "Close pop-ups with their ✕ only; never press موقعنا or تليجرام. Open the tile whose name matches; the video screen has no readable nodes.",
        PilotSafety.OSCAR to "Oscar TV: right-side vertical icon menu (home, series, movies, shows, live TV, football, film strip, favourites, search, profile). Home = featured carousel then match cards. " +
            "Playback goes through TDM (a download manager): if a download/install screen appears, press back and answer fail.",
        "com.ytv.pronew" to "Yacine TV: open the Matches / live category, pick the match, then a stream quality."
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var job: Job? = null

    @Volatile
    private var watchdog: Job? = null

    @Volatile
    private var fallbackJob: Job? = null

    /** The app of the previous pilot task: closed when a new task starts and it is not in front (test runs left streams playing). */
    @Volatile
    private var lastPilotedPkg: String? = null

    fun isRunning(): Boolean = job?.isActive == true

    fun cancel() {
        job?.cancel()
        job = null
        watchdog?.cancel()
        watchdog = null
        fallbackJob?.cancel()
        fallbackJob = null
        PilotAccessibilityService.active = false
    }

    /** Starts a pilot task. The caller must have checked [PilotAccessibilityService.isConnected]. */
    fun start(context: Context, app: AppCatalog.TvApp, goal: String, language: String, speak: Boolean = true) {
        cancel()
        AppIndexer.cancelIfRunning("pilot task")
        val appCtx = context.applicationContext
        job = scope.launch {
            try {
                PilotAccessibilityService.active = true
                closePreviousPilotApp(appCtx, app.packageName)
                lastPilotedPkg = app.packageName
                withTimeoutOrNull(TOTAL_TIMEOUT_MS) { runLoop(appCtx, app, goal, language, speak) }
                    ?: fail(appCtx, app, Goal.parse(goal), language, speak, Lang.strFor(appCtx, language, R.string.pilot_timeout, app.label))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "pilot crashed: ${Redact.text(e.message)}")
                PerfLog.append(appCtx, "PILOT crashed: ${e.javaClass.simpleName}: ${Redact.text(e.message).take(120)}")
                // A crash right when the stream is handed to an external player (its window differs) is still a success.
                val fg = try { PilotAccessibilityService.instance?.snapshot()?.first } catch (_: Exception) { null }
                val playing = fg != null && fg in PLAYER_HANDOFF && fg != PilotSafety.TDM
                val crashText = Lang.strFor(appCtx, language, if (playing) R.string.pilot_done else R.string.pilot_failed, app.label)
                if (playing) finish(appCtx, language, speak, crashText) else fail(appCtx, app, Goal.parse(goal), language, speak, crashText)
            } finally {
                PilotAccessibilityService.active = false
            }
        }
    }

    private fun say(ctx: Context, text: String, language: String, speak: Boolean) {
        Log.i(TAG, "SAY[$language]: $text")
        PerfLog.append(ctx, "PILOT say: $text")
        if (speak) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.Main).launch {
                try { (ctx as? SmartAssistApp ?: ctx.applicationContext as SmartAssistApp).tts.speak(text, language) } catch (_: Exception) {}
            }
        }
    }

    private fun finish(ctx: Context, language: String, speak: Boolean, text: String) = say(ctx, text, language, speak)

    /**
     * The task ended without playing (failure, timeout, health "down", not found): look for the same goal in the other
     * sources and put them in the picker overlay; when nothing is found, [text] is said as before.
     */
    private fun fail(ctx: Context, app: AppCatalog.TvApp, goal: Goal, language: String, speak: Boolean, text: String) {
        fallbackJob?.cancel()
        fallbackJob = scope.launch {
            try {
                SourceSearch.fallbackAfterFailure(ctx, goal, app.packageName, language, speak, text)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "fallback failed: ${Redact.text(e.message)}")
                say(ctx, text, language, speak)
            }
        }
    }

    /** A new pilot task starts: the app of the previous one is force-stopped unless it is in front (or is the same app). */
    private suspend fun closePreviousPilotApp(ctx: Context, newPkg: String) {
        val prev = lastPilotedPkg ?: return
        if (prev == newPkg || AppStopper.isProtected(ctx, prev)) return
        val fg = try { PilotAccessibilityService.instance?.foregroundPackage() } catch (_: Exception) { null }
        if (fg == prev) return
        val done = AppStopper.forceStop(ctx, listOf(prev))
        if (done.isNotEmpty()) PerfLog.append(ctx, "PILOT closed previous app $prev before the new task")
    }

    private suspend fun settle() = UiOps.settle()

    private fun schema(): JSONObject = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply {
            put("action", JSONObject().put("type", "string").put(
                "enum", JSONArray(listOf("click", "type", "key", "scroll", "wait", "done", "fail"))
            ))
            put("n", JSONObject().put("type", "integer"))
            put("text", JSONObject().put("type", "string"))
            put("key", JSONObject().put("type", "string").put("enum", JSONArray(PilotAction.KEYS.keys.toList())))
            put("dir", JSONObject().put("type", "string").put("enum", JSONArray(listOf("up", "down"))))
            put("success", JSONObject().put("type", "boolean"))
            put("message", JSONObject().put("type", "string"))
            put("reason", JSONObject().put("type", "string"))
        })
        put("required", JSONArray(listOf("action")))
    }

    fun buildPrompt(
        appLabel: String, pkg: String, goal: String, language: String, hint: String,
        step: Int, history: List<String>, foregroundPkg: String?, tree: List<String>, truncated: Boolean
    ): String = buildString {
        append("You operate an Android TV app with a D-pad remote by reading its accessibility tree.\n")
        append("App: ").append(appLabel).append(" (").append(pkg).append("). Goal: ").append(goal).append('\n')
        if (hint.isNotBlank()) append("Hint: ").append(hint).append('\n')
        append("Step ").append(step).append(" of ").append(AppPilot.MAX_STEPS).append(". Reply language for messages: ").append(language).append(".\n")
        if (foregroundPkg != null && foregroundPkg != pkg) {
            append("Note: the foreground package is ").append(foregroundPkg).append(" (not the target app yet).\n")
        }
        if (history.isNotEmpty()) {
            append("Steps so far:\n")
            history.takeLast(8).forEachIndexed { i, h -> append(i + 1).append(". ").append(h).append('\n') }
        }
        append("Visible UI, one node per line: n|class|text|flags|left,top,right,bottom  (flags: C clickable, F focusable, E editable, S scrollable):\n")
        tree.forEach { append(it).append('\n') }
        if (truncated) append("(list truncated)\n")
        append(
            "Choose exactly ONE next action: click {n} | type {n, text} (then usually key enter) | key {back|dpad_up|dpad_down|" +
                "dpad_left|dpad_right|dpad_center|enter} | scroll {n, dir up|down} | wait | done {success, message} | fail {reason}.\n" +
                "After a type action the app already pressed enter, so look for results next. If the screen has only a few nodes (a list is still loading), answer wait. If a search shows no results or an empty list, clear it and search ONE distinctive word of the title (e.g. the first word), or open the matching category (Arabic movies, Turkish series...) and look there; titles may include a year or the word فيلم/مسلسل. For a series goal with a season/episode: open that season first (a season tab, chip or list such as 'الموسم 2' / 'Season 2'), (a selected season tab is highlighted; clicking it again does nothing) and then press dpad_down / scroll down to reach the episode list below it, then click exactly that episode number ('الحلقة 1' / 'Episode 1'); when only a season is given start at episode 1 and never pick the newest episode unless asked. Never repeat the same action twice. Rules: click the node whose text best matches the goal; use the search field when the title is not visible; " +
                "use dpad keys only if clicking has no visible effect; if the requested live match, movie or episode is now " +
                "playing or its play page is open, answer done with a short message in the reply language; if it cannot be found " +
                "after trying, answer fail. Never buy, subscribe, log in or allow permissions. Never click ads, download buttons, \"external player\" prompts, Telegram or website buttons (موقعنا, تليجرام) or links to other apps. " +
                "If a download or install screen shows up, press back and answer fail."
        )
    }

    private suspend fun runLoop(ctx: Context, app: AppCatalog.TvApp, goalText: String, language: String, speak: Boolean) {
        val apiKey = ConfigStore.getApiKey(ctx)
        val svc = PilotAccessibilityService.instance
        if (apiKey.isEmpty() || svc == null) {
            finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_not_enabled))
            return
        }
        val launch = AppCatalog.buildLaunchIntent(ctx, app.packageName)
        if (launch == null) {
            finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.cannot_launch_speak, app.label))
            return
        }
        PilotAccessibilityService.markChange()
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK) // fresh start: no stale downloader/ad screens
        ctx.startActivity(launch)
        say(ctx, Lang.strFor(ctx, language, R.string.pilot_opened, app.label, goalText), language, speak)

        val launchedAt = System.currentTimeMillis()
        val goal = Goal.parse(goalText)
        val hint = HINTS[app.packageName].orEmpty()
        val history = ArrayList<String>()
        val recorded = ArrayList<RecipeStep>() // successful actions, learned as a recipe after a verified success
        val spinner = Health.spinnerWatch()
        var recipe: Recipe? = null
        var recipeClean = false
        var emptyWindows = 0
        var lastSig = ""
        var seasonPicks = 0
        var repeatCount = 0
        var leftApp = 0
        var tdmWaits = 0
        var errorSeen = 0
        // Wait (without using steps) until the target app is actually in front; acting earlier clicks the launcher.
        while (System.currentTimeMillis() - launchedAt < APP_START_GRACE_MS) {
            val fg = PilotAccessibilityService.instance?.snapshot()?.first
            if (fg == app.packageName) break
            delay(500)
        }
        settle()

        // Recipe first: known paths take a few seconds. A missing selector hands over to the AI from that step.
        recipe = RecipeStore.find(ctx, app.packageName, goal.intent)
        if (recipe != null) {
            val t0 = SystemClock.uptimeMillis()
            val out = RecipeRunner.replay(ctx, svc, app.packageName, recipe, goal, history, spinner)
            recorded.addAll(out.executed)
            recipeClean = out.completed
            PerfLog.append(ctx, "PILOT recipe ${goal.intent} ${if (recipe.seed) "seed" else "learned"} " +
                "${if (out.completed) "completed" else "stopped at step ${out.failedAt + 1}"} in ${SystemClock.uptimeMillis() - t0}ms" +
                if (out.interrupted) " (app left)" else "")
            if (out.stuck) {
                spinnerDown(ctx, app, goal, language, speak)
                return
            }
            if (!out.completed && !out.interrupted && !recipe.seed) RecipeStore.markResult(ctx, app.packageName, goal.intent!!, false)
        }

        for (step in 1..MAX_STEPS) {
            settle()
            val service = PilotAccessibilityService.instance ?: kotlin.run {
                finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_not_enabled))
                return
            }
            val snap = service.snapshot()
            if (snap == null) {
                history.add("no readable window yet")
                if (++emptyWindows >= 4) break
                delay(800)
                continue
            }
            val (fgPkg, tree) = snap
            val acted = step > 1 || history.isNotEmpty()
            // Safety: the pilot must stay inside the target app. Ads in these apps open downloaders/browsers with APKs.
            if (acted && fgPkg == PilotSafety.TDM) {
                // TDM is a download manager: only its player screen counts; download / install screens are unsafe.
                when (TdmGuard.classify(tree.entries)) {
                    TdmGuard.Screen.PLAYER -> {
                        PerfLog.append(ctx, "PILOT handed off to player $fgPkg")
                        onVerifiedSuccess(ctx, app, goal, recorded, recipe, recipeClean, fgPkg, language, speak)
                        finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_done, app.label))
                        return
                    }
                    TdmGuard.Screen.DOWNLOAD -> {
                        PerfLog.append(ctx, "PILOT TDM download/install screen -> back")
                        service.back()
                        delay(500)
                        service.back()
                        fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.pilot_unsafe_screen, app.label))
                        return
                    }
                    TdmGuard.Screen.UNKNOWN -> {
                        history.add("TDM screen is not a player yet; wait")
                        if (++tdmWaits >= MAX_TDM_WAITS) {
                            service.back()
                            fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.pilot_failed, app.label))
                            return
                        }
                        delay(1_200)
                        continue
                    }
                }
            }
            if (acted && fgPkg != null && fgPkg in PLAYER_HANDOFF && fgPkg != PilotSafety.TDM) {
                // The app passed the stream to its companion/external video player: playback has started.
                PerfLog.append(ctx, "PILOT handed off to player $fgPkg")
                onVerifiedSuccess(ctx, app, goal, recorded, recipe, recipeClean, fgPkg, language, speak)
                finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_done, app.label))
                return
            }
            if (fgPkg != null && fgPkg != app.packageName && fgPkg != ctx.packageName) {
                Log.w(TAG, "left target app -> $fgPkg")
                PerfLog.append(ctx, "PILOT left app -> $fgPkg")
                if (UNSAFE_PKG.containsMatchIn(fgPkg) || ++leftApp >= 2) {
                    LocalAdb.shell(ctx, "am force-stop $fgPkg")
                    LocalAdb.shell(ctx, "input keyevent KEYCODE_HOME")
                    fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.pilot_failed, app.label))
                    return
                }
                service.back()
                history.add("an ad/link opened another app ($fgPkg); pressed back. Do NOT click that element again")
                delay(800)
                continue
            }
            // A full-screen video player exposes (almost) no nodes. Right after we opened something, that means it plays.
            if (fgPkg == app.packageName && app.packageName in IN_APP_PLAYER && tree.entries.size <= 2 && history.any { it.startsWith("click") }) {
                PerfLog.append(ctx, "PILOT video screen detected (nodes=${tree.entries.size}) -> done")
                onVerifiedSuccess(ctx, app, goal, recorded, recipe, recipeClean, fgPkg, language, speak)
                finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_done, app.label))
                return
            }
            // Health: a list stuck on a spinner (20 s) or an error text marks the app down for 30 minutes.
            if (fgPkg == app.packageName) {
                if (spinner.observe(Health.isSpinnerOnly(tree.progress, tree.entries.size), System.currentTimeMillis())) {
                    spinnerDown(ctx, app, goal, language, speak)
                    return
                }
                errorSeen = if (Health.looksLikeError(tree.entries.map { it.label })) errorSeen + 1 else 0
                if (errorSeen >= 2) {
                    spinnerDown(ctx, app, goal, language, speak)
                    return
                }
            }
            // Series with a season: handle the season tabs / episode list deterministically
            // (season chips ignore clicks once selected and episodes sit below the visible screen).
            val se = SEASON_EP.find(goalText)
            if (se != null) {
                val season = se.groupValues[1]
                val ep = se.groupValues[2].ifBlank { "1" }
                val epNode = tree.entries.firstOrNull { EP_LABEL.matchEntire(it.label.trim())?.groupValues?.get(1) == ep }
                if (epNode != null) {
                    PerfLog.append(ctx, "PILOT season helper: click episode $ep")
                    UiOps.click(ctx, service, epNode)
                    history.add("click episode $ep \"${epNode.label}\"")
                    continue
                }
                val tab = tree.entries.firstOrNull { SEASON_LABEL.matchEntire(it.label.trim())?.groupValues?.get(1) == season }
                if (tab != null && seasonPicks < 3) {
                    seasonPicks++
                    if (seasonPicks == 1) {
                        PerfLog.append(ctx, "PILOT season helper: select season $season")
                        if (!(service.focus(tab) && LocalAdb.shell(ctx, "input keyevent KEYCODE_DPAD_CENTER")))
                            LocalAdb.shell(ctx, "input tap ${tab.centerX} ${tab.centerY}")
                    } else {
                        PerfLog.append(ctx, "PILOT season helper: dpad_down to the episode list")
                        LocalAdb.shell(ctx, "input keyevent KEYCODE_DPAD_DOWN")
                    }
                    history.add("season $season selected; moving down to its episodes")
                    continue
                }
            }
            val raw = GeminiClient.structuredStep(
                ctx, apiKey,
                buildPrompt(app.label, app.packageName, goalText, language, hint, step, history, fgPkg, tree.lines, tree.truncated),
                schema()
            )
            if (raw == null) {
                history.add("model unavailable")
                delay(600)
                continue
            }
            val action = PilotAction.parse(raw)
            if (action == null) {
                history.add("invalid action")
                continue
            }
            Log.i(TAG, "step $step: $action (nodes=${tree.entries.size})")
            val sig = action.toString()
            val repeated = sig == lastSig
            if (repeated) repeatCount++ else repeatCount = 0
            if (repeatCount >= 3) {
                // The same action 4 times in a row changes nothing: stop wasting steps.
                history.add("stuck repeating $sig")
                break
            }
            if (sig == lastSig && history.isNotEmpty()) {
                history[history.size - 1] = history.last() + " — SAME AS BEFORE, it changed nothing (it may already be selected). Do something different: the content you need is often BELOW the visible screen, so use key dpad_down or scroll down; otherwise a result, back, or fail"
            }
            lastSig = sig
            PerfLog.append(ctx, "PILOT step $step: $action | fg=$fgPkg nodes=${tree.entries.size} | " +
                tree.lines.take(4).joinToString(" / ").take(160))
            when (action) {
                is PilotAction.Done -> {
                    // Only believe "done" when a player is really up: a handoff app (TDM only on its player screen), or a near-empty (video) screen.
                    val playing = TdmGuard.handoffCounts(fgPkg, tree.entries) || (fgPkg != PilotSafety.TDM && fgPkg in IN_APP_PLAYER && tree.entries.size <= 2) ||
                        (fgPkg == PilotSafety.TDM && TdmGuard.classify(tree.entries) == TdmGuard.Screen.PLAYER)
                    if (action.success && !playing) {
                        history.add("done REJECTED: nothing is playing yet (screen still shows a list/loading). Keep going: wait for loading, then open the title")
                        continue
                    }
                    if (action.success) onVerifiedSuccess(ctx, app, goal, recorded, recipe, recipeClean, fgPkg, language, speak)
                    val msg = action.message.takeIf { sameScript(it, language) }.orEmpty().ifBlank {
                        Lang.strFor(ctx, language, if (action.success) R.string.pilot_done else R.string.pilot_failed, app.label)
                    }
                    if (action.success) finish(ctx, language, speak, msg) else fail(ctx, app, goal, language, speak, msg)
                    return
                }
                is PilotAction.Fail -> {
                    fail(ctx, app, goal, language, speak, action.reason.takeIf { sameScript(it, language) }.orEmpty().ifBlank { Lang.strFor(ctx, language, R.string.pilot_failed, app.label) })
                    return
                }
                PilotAction.Wait -> {
                    history.add("wait")
                    delay(1500)
                }
                is PilotAction.Key -> {
                    PilotAccessibilityService.markChange()
                    val ok = UiOps.pressKey(ctx, service, action.key)
                    history.add("key ${action.key}" + if (ok) "" else " (failed)")
                    if (ok && action.key != "back") recorded.add(RecipeStep("key", key = action.key))
                }
                is PilotAction.Click -> {
                    val e = tree.entries.firstOrNull { it.n == action.n }
                    if (e == null) {
                        history.add("click ${action.n} (no such node)")
                    } else if (UNSAFE_LABEL.containsMatchIn(e.label)) {
                        // Never download/install/buy/log in on the user's behalf.
                        history.add("click ${action.n} \"${e.label}\" BLOCKED (download/install/purchase/login not allowed); choose another element")
                    } else {
                        // A repeated click that changed nothing: this view ignores accessibility clicks
                        // (common for season chips). Select it and press OK, then fall back to a screen tap.
                        val ok = if (repeated) {
                            (service.focus(e) && LocalAdb.shell(ctx, "input keyevent KEYCODE_DPAD_CENTER")) ||
                                (e.right > e.left && LocalAdb.shell(ctx, "input tap ${e.centerX} ${e.centerY}"))
                        } else UiOps.click(ctx, service, e)
                        history.add("click ${action.n} \"${e.label}\"" + if (ok) "" else " (failed)")
                        if (ok) {
                            val (op, sel) = SelectorMatcher.learn(e, goal)
                            recorded.add(RecipeStep(op, sel))
                        }
                    }
                }
                is PilotAction.Type -> {
                    val e = tree.entries.firstOrNull { it.n == action.n }
                    if (e == null) {
                        history.add("type ${action.n} (no such node)")
                    } else {
                        // Submit the search right away (IME search/enter); models often forget this and retype forever.
                        val ok = UiOps.type(ctx, service, e, action.text)
                        history.add("type ${action.n} \"${action.text}\"" + if (ok) " + pressed enter (search submitted)" else " (failed)")
                        if (ok) {
                            val placeholder = when {
                                action.text.equals(goal.keyword, true) -> "{keyword}"
                                action.text.equals(goal.title, true) -> "{title}"
                                else -> action.text
                            }
                            recorded.add(RecipeStep("type", Selector(cls = e.cls, viewId = e.viewId, editable = true), text = placeholder))
                        }
                    }
                }
                is PilotAction.Scroll -> {
                    val e = tree.entries.firstOrNull { it.n == action.n }
                    PilotAccessibilityService.markChange()
                    val ok = e != null && service.scroll(e, action.forward)
                    if (!ok) LocalAdb.shell(ctx, "input keyevent " + if (action.forward) "KEYCODE_DPAD_DOWN" else "KEYCODE_DPAD_UP")
                    history.add("scroll ${action.n} ${if (action.forward) "down" else "up"}" + if (ok) "" else " (used keys)")
                }
            }
            if (step == 4) say(ctx, Lang.strFor(ctx, language, R.string.pilot_searching, app.label), language, speak)
        }
        fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.pilot_failed, app.label))
    }

    /** A stuck spinner or an error text: the app is down for 30 minutes; offer the next source. */
    private suspend fun spinnerDown(ctx: Context, app: AppCatalog.TvApp, goal: Goal, language: String, speak: Boolean) {
        Health.markAppDown(app.packageName)
        PerfLog.append(ctx, "PILOT ${app.packageName} marked down (spinner/error)")
        fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.source_down, SourceSearch.sourceName(ctx, app.packageName)))
    }

    /**
     * Playback is verified (hand-off player or video screen). Learns the recipe when the AI had to do the work
     * (or no recipe existed), counts the replay on a learned recipe, and starts the black-screen watchdog for the
     * apps that play in their own video screen.
     */
    private fun onVerifiedSuccess(
        ctx: Context, app: AppCatalog.TvApp, goal: Goal, recorded: List<RecipeStep>, recipe: Recipe?,
        recipeClean: Boolean, fgPkg: String?, language: String, speak: Boolean
    ) {
        val intent = goal.intent
        if (intent != null) {
            if (recipe != null && recipeClean) {
                RecipeStore.markResult(ctx, app.packageName, intent, true)
            } else if (RecipeStore.learn(ctx, app.packageName, intent, recorded)) {
                PerfLog.append(ctx, "PILOT learned recipe ${app.packageName}/$intent (${recorded.size} steps)")
            }
        }
        if (fgPkg == app.packageName && (app.packageName == PilotSafety.DRAMA || app.packageName == PilotSafety.OSCAR)) {
            startWatchdog(ctx, app, goal, language, speak)
        }
    }

    /**
     * The accessibility tree of a video screen is empty, so "black screen" is detected as: the app's video screen is
     * still in front but no audio plays for 20 s. That marks the channel down and offers the next source.
     */
    private fun startWatchdog(ctx: Context, app: AppCatalog.TvApp, goal: Goal, language: String, speak: Boolean) {
        watchdog?.cancel()
        watchdog = scope.launch {
            val black = Health.blackScreenWatch()
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < Health.BLACK_MS + 12_000L) {
                delay(2_000)
                val svc = PilotAccessibilityService.instance ?: return@launch
                if (svc.foregroundPackage() != app.packageName) return@launch
                if (am.isMusicActive) return@launch
                if (black.observe(true, System.currentTimeMillis())) {
                    Health.markChannelDown(app.packageName, goal.title)
                    PerfLog.append(ctx, "PILOT black screen 20 s -> channel '${goal.title}' marked down in ${app.packageName}")
                    fail(ctx, app, goal, language, speak, Lang.strFor(ctx, language, R.string.source_down, SourceSearch.sourceName(ctx, app.packageName)))
                    return@launch
                }
            }
        }
    }

    /** Video players that apps like AYA hand streams to; reaching one means the goal is playing. */
    private val PLAYER_HANDOFF = PilotSafety.PLAYER_HANDOFF
    private val SEASON_EP = Regex("""(?i)season\s*(\d+)(?:\s*episode\s*(\d+))?""")
    private val SEASON_LABEL = Regex("""(?:الموسم|Season)\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val EP_LABEL = Regex("""(?:الحلقة|Episode|E)\s*(\d+).*""", RegexOption.IGNORE_CASE)

    /** Apps whose video plays inside the app itself (a screen with no nodes = playing). AYA/Oscar hand off instead,
     *  and their list pages are briefly empty while loading, which must not count as playing. */
    private val IN_APP_PLAYER = setOf(PilotSafety.DRAMA)

    private val UNSAFE_PKG = PilotSafety.UNSAFE_PKG
    private val UNSAFE_LABEL = PilotSafety.UNSAFE_LABEL

    /** True when [text] is written for [language] (Arabic text for "ar", otherwise any). */
    private fun sameScript(text: String, language: String): Boolean =
        !language.startsWith("ar") || text.any { it in '؀'..'ۿ' }
}
