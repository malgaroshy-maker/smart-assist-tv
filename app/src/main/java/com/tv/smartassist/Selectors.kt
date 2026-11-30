package com.tv.smartassist

import org.json.JSONArray
import org.json.JSONObject

/**
 * How to find a UI node again without node numbers (recipes). Text-like fields accept alternatives separated by
 * '|'. "{title}" matches fuzzily against the goal title, "{keyword}" is substituted before matching.
 */
data class Selector(
    val text: String = "",
    val desc: String = "",
    val viewId: String = "",
    val cls: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    /** "right", "left", "top", "bottom": outer 18 % of the screen. */
    val region: String = "",
    /** 1-based pick among the matches ordered top-to-bottom, then left-to-right; 0 = best match. */
    val nth: Int = 0,
    /** l,t,r,b of the node when it was learned; a hint only, never matched. */
    val bounds: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (text.isNotEmpty()) put("text", text)
        if (desc.isNotEmpty()) put("desc", desc)
        if (viewId.isNotEmpty()) put("id", viewId)
        if (cls.isNotEmpty()) put("cls", cls)
        if (clickable) put("click", true)
        if (editable) put("edit", true)
        if (region.isNotEmpty()) put("region", region)
        if (nth > 0) put("nth", nth)
        if (bounds.isNotEmpty()) put("b", bounds)
    }

    companion object {
        fun fromJson(o: JSONObject) = Selector(
            o.optString("text"), o.optString("desc"), o.optString("id"), o.optString("cls"),
            o.optBoolean("click"), o.optBoolean("edit"), o.optString("region"), o.optInt("nth", 0), o.optString("b")
        )
    }
}

/** One replayable step. ops: click, click_title (scrolls to find), type, key, wait, tab_search. */
data class RecipeStep(
    val op: String,
    val sel: Selector? = null,
    /** type: text to enter (may hold {title}/{keyword}). */
    val text: String = "",
    val key: String = "",
    /** A missing optional step is skipped instead of aborting the replay. */
    val optional: Boolean = false,
    /** tab_search: tab labels to try, in order. */
    val tabs: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("op", op)
        sel?.let { put("sel", it.toJson()) }
        if (text.isNotEmpty()) put("text", text)
        if (key.isNotEmpty()) put("key", key)
        if (optional) put("opt", true)
        if (tabs.isNotEmpty()) put("tabs", JSONArray(tabs))
    }

    companion object {
        fun fromJson(o: JSONObject): RecipeStep {
            val tabsArr = o.optJSONArray("tabs")
            return RecipeStep(
                o.optString("op"), o.optJSONObject("sel")?.let { Selector.fromJson(it) },
                o.optString("text"), o.optString("key"), o.optBoolean("opt"),
                if (tabsArr == null) emptyList() else (0 until tabsArr.length()).map { tabsArr.optString(it) }
            )
        }
    }
}

data class Recipe(
    val pkg: String,
    val intent: String,
    val steps: List<RecipeStep>,
    val uses: Int = 0,
    val fails: Int = 0,
    val seed: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pkg", pkg)
        put("intent", intent)
        put("uses", uses)
        put("fails", fails)
        put("steps", JSONArray().also { a -> steps.forEach { a.put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): Recipe? {
            val arr = o.optJSONArray("steps") ?: return null
            val steps = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { s -> RecipeStep.fromJson(s) } }
            if (steps.isEmpty() || o.optString("pkg").isEmpty() || o.optString("intent").isEmpty()) return null
            return Recipe(o.optString("pkg"), o.optString("intent"), steps, o.optInt("uses"), o.optInt("fails"))
        }
    }
}

/** What the user asked for, parsed from the pilot goal ("live match Barcelona", "movie صقر وكناريا"...). */
data class Goal(val intent: String?, val title: String) {
    /** One distinctive word of the title: the first token of 3+ characters that is not a filler word. */
    val keyword: String
        get() {
            val tokens = title.split(Regex("""[\s\-:,.|]+""")).filter { it.isNotBlank() }
            return tokens.firstOrNull { it.length >= 3 && it.lowercase() !in STOP } ?: tokens.firstOrNull().orEmpty()
        }

    fun vars(): Map<String, String> = mapOf("title" to title, "keyword" to keyword)

    companion object {
        const val LIVE = "live_channel"
        const val MATCH = "match"
        const val MOVIE = "movie"
        const val SERIES = "series"

        private val STOP = setOf("the", "a", "an", "of", "and", "فيلم", "مسلسل", "مباراة", "مباراه", "قناة", "film", "movie", "series")
        private val GOAL_RE = Regex("""^\s*(live\s+match|match|live\s+channel|channel|live|movie|film|series|show)\s+(.+)$""", RegexOption.IGNORE_CASE)
        private val EPISODE_TAIL = Regex("""(?i)\s+(season\s*\d+.*|s\d+\s*e\d+.*|episode\s*\d+.*)$""")

        fun parse(goal: String): Goal {
            val m = GOAL_RE.find(goal.trim()) ?: return Goal(null, goal.trim())
            val kind = m.groupValues[1].lowercase().replace(Regex("""\s+"""), " ")
            val intent = when (kind) {
                "live match", "match" -> MATCH
                "live channel", "channel", "live" -> LIVE
                "movie", "film" -> MOVIE
                else -> SERIES
            }
            val title = m.groupValues[2].trim().trim('"', '\'', '“', '”').replace(EPISODE_TAIL, "").trim()
            return Goal(intent, title)
        }

        /** Replaces {title} / {keyword} in [template]. */
        fun substitute(template: String, goal: Goal): String =
            template.replace("{title}", goal.title).replace("{keyword}", goal.keyword)
    }
}

/** Finds the node a [Selector] describes in a list of tree entries. Pure, so it is unit tested on fake trees. */
object SelectorMatcher {
    private const val TITLE_MIN_SCORE = 3.5

    private fun norm(s: String): String = TextNorm.normalize(s, expandAliases = false)

    /** True when [label] (a node text) contains the alternative [alt] (symbols are compared raw). */
    private fun textHit(label: String, alt: String): Boolean {
        if (label.isBlank() || alt.isBlank()) return false
        if (label.lowercase().contains(alt.lowercase().trim())) return true
        val a = norm(alt)
        val l = norm(label)
        return a.isNotEmpty() && l.isNotEmpty() && l.contains(a)
    }

    /** Fuzzy "this node names the title" test; 0.0 when it does not. */
    fun titleScore(title: String, label: String): Double {
        if (title.isBlank() || label.isBlank()) return 0.0
        val q = TextNorm.prepare(title)
        val c = TextNorm.prepare(label)
        // A shared number alone ("MBC 2" vs a "2:30" kick-off time) is not a match: a word must agree too.
        val words = q.tokens.filter { t -> !t.all { it.isDigit() } }
        if (words.isNotEmpty() && words.none { w -> c.norm.contains(w) }) return 0.0
        val s = TextNorm.scorePrepared(q, c)
        return if (s >= TITLE_MIN_SCORE) s else 0.0
    }

    private fun inRegion(e: PilotTree.Entry, region: String, w: Int, h: Int): Boolean {
        if (region.isEmpty()) return true
        val sw = if (w > 0) w else 1920
        val sh = if (h > 0) h else 1080
        return when (region) {
            "right" -> e.centerX >= sw * 0.82
            "left" -> e.centerX <= sw * 0.18
            "top" -> e.centerY <= sh * 0.18
            "bottom" -> e.centerY >= sh * 0.82
            else -> true
        }
    }

    /** Score of [e] for [sel]: -1 = no match, otherwise higher is better. */
    private fun score(sel: Selector, e: PilotTree.Entry, vars: Map<String, String>, w: Int, h: Int): Double {
        if (sel.clickable && !(e.clickable || e.focusable)) return -1.0
        if (sel.editable && !e.editable) return -1.0
        if (sel.cls.isNotEmpty() && sel.cls.split('|').none { it.trim().equals(e.cls, ignoreCase = true) }) return -1.0
        if (!inRegion(e, sel.region, w, h)) return -1.0
        var s = 1.0
        if (sel.viewId.isNotEmpty()) {
            if (sel.viewId.split('|').none { it.isNotBlank() && e.viewId.contains(it.trim(), ignoreCase = true) }) return -1.0
            s += 3.0
        }
        if (sel.text.isNotEmpty()) {
            val labels = listOf(e.text, e.desc).filter { it.isNotBlank() }
            var best = -1.0
            for (alt in sel.text.split('|')) {
                val a = alt.trim()
                if (a.isEmpty()) continue
                if (a == "{title}") {
                    val t = vars["title"].orEmpty()
                    val ts = labels.maxOfOrNull { titleScore(t, it) } ?: 0.0
                    if (ts > 0) best = maxOf(best, ts)
                } else {
                    val concrete = a.replace("{keyword}", vars["keyword"].orEmpty()).replace("{title}", vars["title"].orEmpty())
                    if (labels.any { textHit(it, concrete) }) best = maxOf(best, 2.0)
                }
            }
            if (best < 0) return -1.0
            s += best
        }
        if (sel.desc.isNotEmpty()) {
            if (sel.desc.split('|').none { textHit(e.desc, it) }) return -1.0
            s += 2.0
        }
        return s
    }

    fun find(sel: Selector, entries: List<PilotTree.Entry>, vars: Map<String, String> = emptyMap(), width: Int = 0, height: Int = 0): PilotTree.Entry? {
        val w = if (width > 0) width else entries.maxOfOrNull { it.right } ?: 0
        val h = if (height > 0) height else entries.maxOfOrNull { it.bottom } ?: 0
        val scored = entries.mapNotNull { e -> score(sel, e, vars, w, h).takeIf { it >= 0 }?.let { e to it } }
        if (scored.isEmpty()) return null
        if (sel.nth > 0) {
            val ordered = dedupeNested(scored.map { it.first }).sortedWith(compareBy({ it.top }, { it.left }))
            return ordered.getOrNull(sel.nth - 1)
        }
        // Best score first; among equals the smallest (innermost) node.
        return scored.sortedWith(
            compareByDescending<Pair<PilotTree.Entry, Double>> { it.second }.thenBy { it.first.width * it.first.height }
        ).first().first
    }

    /** A clickable wrapper and its icon child are one menu item: keep only the outermost box. */
    private fun dedupeNested(list: List<PilotTree.Entry>): List<PilotTree.Entry> =
        list.filterIndexed { i, e ->
            list.withIndex().none { (j, o) ->
                j != i && o.left <= e.left && o.top <= e.top && o.right >= e.right && o.bottom >= e.bottom &&
                    (o.width > e.width || o.height > e.height || j < i)
            }
        }

    /** Step kind and selector for [e] as learned from a successful pilot click; the title becomes a placeholder. */
    fun learn(e: PilotTree.Entry, goal: Goal): Pair<String, Selector> {
        val label = e.text.ifBlank { e.desc }
        val isTitle = goal.title.isNotBlank() && label.isNotBlank() && titleScore(goal.title, label) > 0
        val bounds = "${e.left},${e.top},${e.right},${e.bottom}"
        return if (isTitle) {
            "click_title" to Selector(text = "{title}", cls = e.cls, bounds = bounds)
        } else {
            // Labels with digits (scores, times) change between runs: rely on id/class then.
            val volatile = label.any { it.isDigit() } && e.viewId.isEmpty()
            "click" to Selector(
                text = if (volatile) "" else e.text,
                desc = if (volatile || e.text.isNotBlank()) "" else e.desc,
                viewId = e.viewId, cls = e.cls, bounds = bounds
            )
        }
    }
}
