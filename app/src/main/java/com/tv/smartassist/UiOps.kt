package com.tv.smartassist

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.delay

/** Shared screen actions for the pilot, recipe replay and the indexer (all go through the accessibility service). */
object UiOps {
    const val SETTLE_QUIET_MS = 700L
    const val SETTLE_MAX_MS = 3_000L

    /** Waits until the screen has been quiet for [SETTLE_QUIET_MS] (at most [SETTLE_MAX_MS]). */
    suspend fun settle() {
        val start = SystemClock.uptimeMillis()
        while (true) {
            delay(120)
            val now = SystemClock.uptimeMillis()
            if (now - PilotAccessibilityService.lastChangeMs >= SETTLE_QUIET_MS) return
            if (now - start >= SETTLE_MAX_MS) return
        }
    }

    sealed class Found {
        data class Hit(val fg: String?, val tree: PilotTree.Result, val entry: PilotTree.Entry) : Found()
        data class Timeout(val fg: String?, val tree: PilotTree.Result?) : Found()
        /** The foreground is not [expectPkg] (an ad / the player took over); the caller's guards handle it. */
        data class Left(val fg: String?, val tree: PilotTree.Result?) : Found()
        /** A spinner-only screen lasted too long. */
        data class Stuck(val tree: PilotTree.Result) : Found()
    }

    /**
     * Polls the screen until [sel] is found, [timeoutMs] passes, the app is left or the spinner watch trips.
     * [expectPkg] null = do not check the foreground package.
     */
    suspend fun waitFind(
        sel: Selector,
        vars: Map<String, String>,
        timeoutMs: Long,
        expectPkg: String?,
        spinner: Health.StuckWatch? = null,
        pollMs: Long = 250L
    ): Found {
        val start = SystemClock.uptimeMillis()
        var lastFg: String? = null
        var lastTree: PilotTree.Result? = null
        while (true) {
            val svc = PilotAccessibilityService.instance
            val snap = svc?.snapshot()
            if (snap != null) {
                val (fg, tree) = snap
                lastFg = fg
                lastTree = tree
                if (expectPkg != null && fg != null && fg != expectPkg) return Found.Left(fg, tree)
                val e = SelectorMatcher.find(sel, tree.entries, vars, tree.width, tree.height)
                if (e != null) return Found.Hit(fg, tree, e)
                if (spinner != null && spinner.observe(Health.isSpinnerOnly(tree.progress, tree.entries.size), System.currentTimeMillis())) {
                    return Found.Stuck(tree)
                }
            }
            if (SystemClock.uptimeMillis() - start >= timeoutMs) return Found.Timeout(lastFg, lastTree)
            delay(pollMs)
        }
    }

    /** Click like the pilot: accessibility click, else focus + OK, else a coordinate tap through local adb. */
    suspend fun click(ctx: Context, svc: PilotAccessibilityService, e: PilotTree.Entry): Boolean {
        PilotAccessibilityService.markChange()
        var ok = svc.click(e)
        if (!ok) {
            ok = if (svc.focus(e)) LocalAdb.shell(ctx, "input keyevent KEYCODE_DPAD_CENTER")
            else e.right > e.left && LocalAdb.shell(ctx, "input tap ${e.centerX} ${e.centerY}")
        }
        return ok
    }

    /** Types [text] and submits it with enter (search boxes). */
    suspend fun type(ctx: Context, svc: PilotAccessibilityService, e: PilotTree.Entry, text: String): Boolean {
        PilotAccessibilityService.markChange()
        val ok = svc.setText(e, text)
        if (ok) {
            delay(300)
            LocalAdb.shell(ctx, "input keyevent KEYCODE_ENTER")
        }
        return ok
    }

    /** Scrolls the first scrollable node forward / backward (keys as a fallback). */
    suspend fun scrollFirst(ctx: Context, svc: PilotAccessibilityService, tree: PilotTree.Result, forward: Boolean = true): Boolean {
        PilotAccessibilityService.markChange()
        val e = tree.entries.filter { it.scrollable }.maxByOrNull { it.width * it.height }
        val ok = e != null && svc.scroll(e, forward)
        if (!ok) LocalAdb.shell(ctx, "input keyevent " + if (forward) "KEYCODE_DPAD_DOWN" else "KEYCODE_DPAD_UP")
        return ok
    }

    suspend fun pressKey(ctx: Context, svc: PilotAccessibilityService, key: String): Boolean {
        if (key == "back" && svc.back()) return true
        val code = PilotAction.KEYS[key] ?: return false
        return LocalAdb.shell(ctx, "input keyevent $code")
    }
}
