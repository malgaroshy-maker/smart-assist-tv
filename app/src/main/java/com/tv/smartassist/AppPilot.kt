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
 * Generic "screen pilot" for third-party apps without deep links: launch the app, serialize the visible tree,
 * ask Gemini for the next UI action, execute it, repeat (max 12 steps, 60 s total).
 */
object AppPilot {
    const val MAX_STEPS = 22
    const val APP_START_GRACE_MS = 10_000L
    const val TOTAL_TIMEOUT_MS = 130_000L
    const val SETTLE_QUIET_MS = 700L
    const val SETTLE_MAX_MS = 3_000L
    private const val TAG = "SmartAssistPilot"

    /** Optional per-app hints appended to the goal. */
    val HINTS: Map<String, String> = mapOf(
        "com.live.ayatvpro" to "AYA TV Pro: live matches are on the home tab / Matches section; open a match card, then pick a stream or channel link if asked.",
        "com.sneig.livedrama" to "Drama Live: movies and series are listed on the home screen and in categories; use the search icon for a title.",
        "com.ytv.pronew" to "Yacine TV: open the Matches / live category, pick the match, then a stream quality."
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var job: Job? = null

    fun isRunning(): Boolean = job?.isActive == true

    fun cancel() {
        job?.cancel()
        job = null
        PilotAccessibilityService.active = false
    }

    /** Starts a pilot task. The caller must have checked [PilotAccessibilityService.isConnected]. */
    fun start(context: Context, app: AppCatalog.TvApp, goal: String, language: String, speak: Boolean = true) {
        cancel()
        val appCtx = context.applicationContext
        job = scope.launch {
            try {
                PilotAccessibilityService.active = true
                withTimeoutOrNull(TOTAL_TIMEOUT_MS) { runLoop(appCtx, app, goal, language, speak) }
                    ?: finish(appCtx, language, speak, Lang.strFor(appCtx, language, R.string.pilot_timeout, app.label))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "pilot crashed: ${Redact.text(e.message)}")
                finish(appCtx, language, speak, Lang.strFor(appCtx, language, R.string.pilot_failed, app.label))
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

    private suspend fun settle() {
        val start = SystemClock.uptimeMillis()
        while (true) {
            delay(120)
            val now = SystemClock.uptimeMillis()
            if (now - PilotAccessibilityService.lastChangeMs >= SETTLE_QUIET_MS) return
            if (now - start >= SETTLE_MAX_MS) return
        }
    }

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
                "After a type action the app already pressed enter, so look for results next. If the screen has only a few nodes (a list is still loading), answer wait. If a search shows no results or an empty list, clear it and search ONE distinctive word of the title (e.g. the first word), or open the matching category (Arabic movies, Turkish series...) and look there; titles may include a year or the word فيلم/مسلسل. Never repeat the same action twice. Rules: click the node whose text best matches the goal; use the search field when the title is not visible; " +
                "use dpad keys only if clicking has no visible effect; if the requested live match, movie or episode is now " +
                "playing or its play page is open, answer done with a short message in the reply language; if it cannot be found " +
                "after trying, answer fail. Never buy, subscribe, log in or allow permissions. Never click ads, download buttons, \"external player\" prompts or links to other apps."
        )
    }

    private suspend fun runLoop(ctx: Context, app: AppCatalog.TvApp, goal: String, language: String, speak: Boolean) {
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
        say(ctx, Lang.strFor(ctx, language, R.string.pilot_opened, app.label, goal), language, speak)

        val launchedAt = System.currentTimeMillis()
        val hint = HINTS[app.packageName].orEmpty()
        val history = ArrayList<String>()
        var emptyWindows = 0
        var lastSig = ""
        var leftApp = 0
        // Wait (without using steps) until the target app is actually in front; acting earlier clicks the launcher.
        while (System.currentTimeMillis() - launchedAt < APP_START_GRACE_MS) {
            val fg = PilotAccessibilityService.instance?.snapshot()?.first
            if (fg == app.packageName) break
            delay(500)
        }
        settle()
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
            // Safety: the pilot must stay inside the target app. Ads in these apps open downloaders/browsers with APKs.
            if (step > 1 && fgPkg != null && fgPkg in PLAYER_HANDOFF) {
                // The app passed the stream to its companion/external video player: playback has started.
                PerfLog.append(ctx, "PILOT handed off to player $fgPkg")
                finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_done, app.label))
                return
            }
            if (fgPkg != null && fgPkg != app.packageName && fgPkg != ctx.packageName) {
                Log.w(TAG, "left target app -> $fgPkg")
                PerfLog.append(ctx, "PILOT left app -> $fgPkg")
                if (UNSAFE_PKG.containsMatchIn(fgPkg) || ++leftApp >= 2) {
                    LocalAdb.shell(ctx, "am force-stop $fgPkg")
                    LocalAdb.shell(ctx, "input keyevent KEYCODE_HOME")
                    finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_failed, app.label))
                    return
                }
                service.back()
                history.add("an ad/link opened another app ($fgPkg); pressed back. Do NOT click that element again")
                delay(800)
                continue
            }
            // A full-screen video player exposes (almost) no nodes. Right after we opened something, that means it plays.
            if (fgPkg == app.packageName && tree.entries.size <= 2 && history.any { it.startsWith("click") }) {
                PerfLog.append(ctx, "PILOT video screen detected (nodes=${tree.entries.size}) -> done")
                finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_done, app.label))
                return
            }
            val raw = GeminiClient.structuredStep(
                ctx, apiKey,
                buildPrompt(app.label, app.packageName, goal, language, hint, step, history, fgPkg, tree.lines, tree.truncated),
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
            if (sig == lastSig && history.isNotEmpty()) {
                history[history.size - 1] = history.last() + " — SAME AS BEFORE, it changed nothing: do something different (enter, a result, back, or fail)"
            }
            lastSig = sig
            PerfLog.append(ctx, "PILOT step $step: $action | fg=$fgPkg nodes=${tree.entries.size} | " +
                tree.lines.take(4).joinToString(" / ").take(160))
            when (action) {
                is PilotAction.Done -> {
                    // Only believe "done" when a player is really up: a handoff app, or a near-empty (video) screen.
                    val playing = fgPkg in PLAYER_HANDOFF || tree.entries.size <= 2
                    if (action.success && !playing) {
                        history.add("done REJECTED: nothing is playing yet (screen still shows a list/loading). Keep going: wait for loading, then open the title")
                        continue
                    }
                    val msg = action.message.takeIf { sameScript(it, language) }.orEmpty().ifBlank {
                        Lang.strFor(ctx, language, if (action.success) R.string.pilot_done else R.string.pilot_failed, app.label)
                    }
                    finish(ctx, language, speak, msg)
                    return
                }
                is PilotAction.Fail -> {
                    finish(ctx, language, speak, action.reason.takeIf { sameScript(it, language) }.orEmpty().ifBlank { Lang.strFor(ctx, language, R.string.pilot_failed, app.label) })
                    return
                }
                PilotAction.Wait -> {
                    history.add("wait")
                    delay(1500)
                }
                is PilotAction.Key -> {
                    PilotAccessibilityService.markChange()
                    val ok = pressKey(ctx, service, action.key)
                    history.add("key ${action.key}" + if (ok) "" else " (failed)")
                }
                is PilotAction.Click -> {
                    val e = tree.entries.firstOrNull { it.n == action.n }
                    if (e == null) {
                        history.add("click ${action.n} (no such node)")
                    } else if (UNSAFE_LABEL.containsMatchIn(e.label)) {
                        // Never download/install/buy/log in on the user's behalf.
                        history.add("click ${action.n} \"${e.label}\" BLOCKED (download/install/purchase/login not allowed); choose another element")
                    } else {
                        PilotAccessibilityService.markChange()
                        var ok = service.click(e)
                        if (!ok) {
                            // D-pad apps: focus the node and press OK; last resort a coordinate tap through local adb.
                            ok = if (service.focus(e)) LocalAdb.shell(ctx, "input keyevent KEYCODE_DPAD_CENTER")
                            else e.right > e.left && LocalAdb.shell(ctx, "input tap ${e.centerX} ${e.centerY}")
                        }
                        history.add("click ${action.n} \"${e.label}\"" + if (ok) "" else " (failed)")
                    }
                }
                is PilotAction.Type -> {
                    val e = tree.entries.firstOrNull { it.n == action.n }
                    if (e == null) {
                        history.add("type ${action.n} (no such node)")
                    } else {
                        PilotAccessibilityService.markChange()
                        val ok = service.setText(e, action.text)
                        // Submit the search right away (IME search/enter); models often forget this and retype forever.
                        if (ok) {
                            delay(300)
                            LocalAdb.shell(ctx, "input keyevent KEYCODE_ENTER")
                        }
                        history.add("type ${action.n} \"${action.text}\"" + if (ok) " + pressed enter (search submitted)" else " (failed)")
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
        finish(ctx, language, speak, Lang.strFor(ctx, language, R.string.pilot_failed, app.label))
    }

    /** Video players that apps like AYA hand streams to; reaching one means the goal is playing. */
    private val PLAYER_HANDOFF = setOf(
        "com.wiz.videoplayer",          // WIZ player (required by AYA TV)
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro",
        "com.brouken.player"
    )

    private val UNSAFE_PKG = Regex("""(?i)download|installer|vending|browser|chrome|apkpure|aptoide|mediafire|webview""")
    private val UNSAFE_LABEL = Regex("""(?i)download|install|\.apk|update|upgrade|premium|vip|subscribe|buy|purchase|sign ?in|log ?in|تحميل|تنزيل|تثبيت|تحديث|اشتراك|اشترك|شراء|تسجيل الدخول|مشغل خارجي|external player""")

    /** True when [text] is written for [language] (Arabic text for "ar", otherwise any). */
    private fun sameScript(text: String, language: String): Boolean =
        !language.startsWith("ar") || text.any { it in '؀'..'ۿ' }

    private suspend fun pressKey(ctx: Context, service: PilotAccessibilityService, key: String): Boolean {
        if (key == "back" && service.back()) return true
        val code = PilotAction.KEYS[key] ?: return false
        return LocalAdb.shell(ctx, "input keyevent $code")
    }
}
