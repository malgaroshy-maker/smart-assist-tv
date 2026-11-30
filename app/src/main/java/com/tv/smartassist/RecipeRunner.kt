package com.tv.smartassist

import android.content.Context
import android.util.Log
import kotlinx.coroutines.delay

/**
 * Replays a [Recipe] with a 3 s limit per step. A missing non-optional selector stops the replay and the AI pilot
 * continues from that step (the caller gets the index). Every executed step is returned so the caller can learn.
 */
object RecipeRunner {
    const val STEP_TIMEOUT_MS = 3_000L
    private const val OPTIONAL_TIMEOUT_MS = 700L
    private const val TAB_SEARCH_MS = 30_000L
    private const val TAG = "SmartAssistRecipes"

    data class Outcome(
        /** Every step ran (or was an optional skip). */
        val completed: Boolean,
        /** Index of the step that failed, -1 when completed. */
        val failedAt: Int,
        /** The foreground left the app mid-replay; the pilot's guards take over, the recipe is not blamed. */
        val interrupted: Boolean,
        /** A spinner-only screen lasted 20 s. */
        val stuck: Boolean,
        /** Steps that were executed (used to build a learned recipe when the AI finishes the job). */
        val executed: List<RecipeStep>
    )

    suspend fun replay(
        ctx: Context,
        svc: PilotAccessibilityService,
        pkg: String,
        recipe: Recipe,
        goal: Goal,
        history: MutableList<String>,
        spinner: Health.StuckWatch
    ): Outcome {
        val vars = goal.vars()
        val executed = ArrayList<RecipeStep>()
        for ((i, step) in recipe.steps.withIndex()) {
            val r = runStep(ctx, svc, pkg, step, vars, history, spinner)
            when (r) {
                StepResult.OK -> executed.add(step)
                StepResult.SKIPPED -> history.add("recipe step ${i + 1} (${step.op}) skipped")
                StepResult.LEFT -> return Outcome(false, i, true, false, executed)
                StepResult.STUCK -> return Outcome(false, i, false, true, executed)
                StepResult.MISSING -> {
                    if (step.optional) {
                        history.add("recipe step ${i + 1} (${step.op}) skipped")
                        continue
                    }
                    history.add("recipe step ${i + 1} (${step.op}) failed: selector not found within 3 s; continue from here by looking at the screen")
                    return Outcome(false, i, false, false, executed)
                }
                StepResult.BLOCKED -> {
                    history.add("recipe step ${i + 1} BLOCKED (unsafe label); choose another element")
                    return Outcome(false, i, false, false, executed)
                }
            }
            UiOps.settle()
        }
        return Outcome(true, -1, false, false, executed)
    }

    private enum class StepResult { OK, SKIPPED, MISSING, LEFT, STUCK, BLOCKED }

    private fun isUnsafe(e: PilotTree.Entry) =
        PilotSafety.isUnsafeLabel(e.label) || PilotSafety.isUnsafeLabel(e.text) || PilotSafety.isUnsafeLabel(e.desc)

    private suspend fun runStep(
        ctx: Context,
        svc: PilotAccessibilityService,
        pkg: String,
        step: RecipeStep,
        vars: Map<String, String>,
        history: MutableList<String>,
        spinner: Health.StuckWatch
    ): StepResult {
        val timeout = if (step.optional) OPTIONAL_TIMEOUT_MS else STEP_TIMEOUT_MS
        when (step.op) {
            "key" -> {
                val ok = UiOps.pressKey(ctx, svc, step.key)
                history.add("key ${step.key}" + if (ok) "" else " (failed)")
                return if (ok) StepResult.OK else StepResult.SKIPPED
            }
            "tab_search" -> return tabSearch(ctx, svc, pkg, step, vars, history)
        }
        val sel = step.sel ?: return StepResult.SKIPPED
        var found = UiOps.waitFind(sel, vars, timeout, pkg, spinner)
        if (found is UiOps.Found.Timeout && step.op == "click_title") {
            // The tile may be off screen: scroll the list a few times.
            var tries = 0
            while (found is UiOps.Found.Timeout && tries < 3) {
                val tree = found.tree ?: break
                UiOps.scrollFirst(ctx, svc, tree, true)
                delay(900)
                found = UiOps.waitFind(sel, vars, 1_000L, pkg, spinner)
                tries++
            }
        }
        val hit = when (found) {
            is UiOps.Found.Hit -> found
            is UiOps.Found.Left -> return StepResult.LEFT
            is UiOps.Found.Stuck -> return StepResult.STUCK
            is UiOps.Found.Timeout -> return StepResult.MISSING
        }
        val e = hit.entry
        when (step.op) {
            "wait" -> {
                history.add("wait for ${e.label.ifEmpty { "#" + e.viewId }} ok")
                return StepResult.OK
            }
            "click", "click_title" -> {
                if (isUnsafe(e)) return StepResult.BLOCKED
                val ok = UiOps.click(ctx, svc, e)
                history.add("click ${e.n} \"${e.label}\"" + if (ok) "" else " (failed)")
                return if (ok) StepResult.OK else StepResult.MISSING
            }
            "type" -> {
                val text = Goal.substitute(step.text, Goal(null, vars["title"].orEmpty()))
                val ok = UiOps.type(ctx, svc, e, text)
                history.add("type ${e.n} \"$text\"" + if (ok) " + pressed enter (search submitted)" else " (failed)")
                return if (ok) StepResult.OK else StepResult.MISSING
            }
        }
        Log.w(TAG, "unknown recipe op ${step.op}")
        return StepResult.SKIPPED
    }

    /** Drama Live: find the tile in the current tab, else walk the tabs (with scrolling) until it shows up. */
    private suspend fun tabSearch(
        ctx: Context,
        svc: PilotAccessibilityService,
        pkg: String,
        step: RecipeStep,
        vars: Map<String, String>,
        history: MutableList<String>
    ): StepResult {
        val sel = step.sel ?: return StepResult.SKIPPED
        val deadline = System.currentTimeMillis() + TAB_SEARCH_MS
        suspend fun clickIfThere(): StepResult? {
            val f = UiOps.waitFind(sel, vars, 400L, pkg)
            if (f is UiOps.Found.Left) return StepResult.LEFT
            if (f !is UiOps.Found.Hit) return null
            if (isUnsafe(f.entry)) return StepResult.BLOCKED
            val ok = UiOps.click(ctx, svc, f.entry)
            history.add("click ${f.entry.n} \"${f.entry.label}\"" + if (ok) "" else " (failed)")
            return if (ok) StepResult.OK else StepResult.MISSING
        }
        // Current tab first.
        clickIfThere()?.let { return it }
        for (tab in step.tabs) {
            if (System.currentTimeMillis() > deadline) break
            val tabNode = UiOps.waitFind(Selector(text = tab), vars, 700L, pkg)
            if (tabNode is UiOps.Found.Left) return StepResult.LEFT
            if (tabNode !is UiOps.Found.Hit) continue
            if (isUnsafe(tabNode.entry)) continue
            UiOps.click(ctx, svc, tabNode.entry)
            history.add("click ${tabNode.entry.n} \"${tabNode.entry.label}\" (tab)")
            UiOps.settle()
            delay(600)
            clickIfThere()?.let { return it }
            var scrolls = 0
            while (scrolls < 3 && System.currentTimeMillis() < deadline) {
                val snap = svc.snapshot()?.second ?: break
                UiOps.scrollFirst(ctx, svc, snap, true)
                delay(800)
                clickIfThere()?.let { return it }
                scrolls++
            }
        }
        return StepResult.MISSING
    }
}
