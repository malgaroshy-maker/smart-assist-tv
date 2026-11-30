package com.tv.smartassist

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Learned and seeded replay recipes per (app, intent). Learned recipes live in recipes.json in filesDir and are
 * loaded lazily; [trim] drops the in-memory copy. A recipe is learned only from a verified success.
 */
object RecipeStore {
    private const val FILE = "recipes.json"
    private const val MAX_STEPS = 14
    private const val TAG = "SmartAssistRecipes"
    private val lock = Any()

    @Volatile
    private var learned: MutableMap<String, Recipe>? = null

    fun key(pkg: String, intent: String) = "$pkg|$intent"

    fun trim() {
        learned = null
    }

    /** Forgets learned recipes (all, or one app). Seed recipes stay. */
    fun clearLearned(ctx: Context, pkg: String? = null) {
        synchronized(lock) {
            val map = load(ctx)
            if (pkg.isNullOrBlank()) map.clear() else map.keys.removeAll { it.startsWith("$pkg|") }
            try { File(ctx.filesDir, FILE).writeText(toFile(map)) } catch (_: Exception) {}
        }
    }

    private fun load(ctx: Context): MutableMap<String, Recipe> {
        learned?.let { return it }
        synchronized(lock) {
            learned?.let { return it }
            val map = HashMap<String, Recipe>()
            try {
                val f = File(ctx.filesDir, FILE)
                if (f.exists()) map.putAll(parseFile(f.readText()))
            } catch (e: Exception) {
                Log.w(TAG, "recipes.json unreadable: ${e.message}")
            }
            learned = map
            return map
        }
    }

    fun parseFile(json: String): Map<String, Recipe> {
        val out = LinkedHashMap<String, Recipe>()
        val arr = JSONObject(json).optJSONArray("recipes") ?: return out
        for (i in 0 until arr.length()) {
            val r = arr.optJSONObject(i)?.let { Recipe.fromJson(it) } ?: continue
            out[key(r.pkg, r.intent)] = r
        }
        return out
    }

    fun toFile(map: Map<String, Recipe>): String =
        JSONObject().put("v", 1).put("recipes", JSONArray().also { a -> map.values.forEach { a.put(it.toJson()) } }).toString()

    private fun save(ctx: Context, map: Map<String, Recipe>) {
        try {
            File(ctx.filesDir, FILE).writeText(toFile(map))
        } catch (e: Exception) {
            Log.w(TAG, "recipes.json not saved: ${e.message}")
        }
    }

    /** The recipe to replay: a learned one, else the hand-written seed. */
    fun find(ctx: Context, pkg: String, intent: String?): Recipe? {
        if (intent == null) return null
        return synchronized(lock) { load(ctx)[key(pkg, intent)] } ?: SeedRecipes.find(pkg, intent)
    }

    /** Counts a replay result on a learned recipe (seeds are code, not counted). */
    fun markResult(ctx: Context, pkg: String, intent: String, ok: Boolean) {
        synchronized(lock) {
            val map = load(ctx)
            val r = map[key(pkg, intent)] ?: return
            map[key(pkg, intent)] = if (ok) r.copy(uses = r.uses + 1, fails = 0) else r.copy(fails = r.fails + 1)
            save(ctx, map)
        }
    }

    /** Stores [steps] as the learned recipe when they are safe and better than what exists. Returns true if stored. */
    fun learn(ctx: Context, pkg: String, intent: String?, steps: List<RecipeStep>): Boolean {
        if (intent == null) return false
        val clean = sanitize(steps) ?: return false
        synchronized(lock) {
            val map = load(ctx)
            val existing = map[key(pkg, intent)]
            if (!shouldReplace(existing, clean)) return false
            map[key(pkg, intent)] = Recipe(pkg, intent, clean, uses = 1)
            save(ctx, map)
            return true
        }
    }

    fun shouldReplace(existing: Recipe?, candidate: List<RecipeStep>): Boolean =
        existing == null || existing.seed || existing.fails >= 1 || candidate.size < existing.steps.size

    /**
     * Drops repeated steps, rejects anything that mentions an unsafe label, steps without a usable selector, and
     * recipes that are empty, click-less or too long. Returns null when the steps must not be learned.
     */
    fun sanitize(steps: List<RecipeStep>): List<RecipeStep>? {
        val out = ArrayList<RecipeStep>()
        for (s in steps) {
            if (out.lastOrNull() == s) continue
            val sel = s.sel
            if (sel != null) {
                if (PilotSafety.isUnsafeLabel(sel.text) || PilotSafety.isUnsafeLabel(sel.desc) ||
                    PilotSafety.isUnsafeLabel(sel.viewId)
                ) return null
                val usable = sel.editable || sel.text.isNotBlank() || sel.desc.isNotBlank() || sel.viewId.isNotBlank() ||
                    (sel.region.isNotBlank() && sel.nth > 0)
                if (!usable) return null
            } else if (s.op != "key") return null
            if (s.op == "key" && s.key == "back") continue
            out.add(s)
        }
        if (out.size !in 1..MAX_STEPS) return null
        if (out.none { it.op == "click" || it.op == "click_title" }) return null
        return out
    }
}

/** Hand-written recipes from the first device tests (selectors are guesses where the screen was never mapped). */
object SeedRecipes {
    /** Drama Live top tabs, RTL, most useful first for live TV. */
    val DRAMA_TABS = listOf("رياضة", "شاهد", "ليبيا", "ترفيه عربي", "أخبار", "أطفال", "الأكثر مشاهدة", "مباريات مباشر", "الوان")

    private val CLOSE_X = RecipeStep("click", Selector(text = "✕", cls = "TextView"), optional = true)

    /** Oscar side menu (right edge, top to bottom): home, series, movies, shows, live TV, football, film strip, favourites, search. */
    private fun oscarMenu(n: Int) = RecipeStep("click", Selector(region = "right", clickable = true, nth = n))

    private val all: List<Recipe> = listOf(
        // Drama Live: close pop-ups, then the channel tile (opening the right tab and scrolling when it is not visible).
        Recipe(PilotSafety.DRAMA, Goal.LIVE, listOf(
            CLOSE_X,
            RecipeStep("tab_search", Selector(text = "{title}"), tabs = DRAMA_TABS)
        ), seed = true),
        // AYA movie / series: films tab -> search -> one keyword -> result -> watch.
        Recipe(PilotSafety.AYA, Goal.MOVIE, ayaSearchSteps(), seed = true),
        Recipe(PilotSafety.AYA, Goal.SERIES, ayaSearchSteps(), seed = true),
        // AYA match: the home list is the matches; open the card whose team names match, then the first server.
        Recipe(PilotSafety.AYA, Goal.MATCH, listOf(
            RecipeStep("click_title", Selector(text = "{title}")),
            RecipeStep("click", Selector(text = "مشاهدة|سيرفر|server|تشغيل"), optional = true)
        ), seed = true),
        // Oscar (basic; the screens still need a mapping run on the device).
        Recipe(PilotSafety.OSCAR, Goal.LIVE, listOf(
            oscarMenu(5),
            RecipeStep("click_title", Selector(text = "{title}"))
        ), seed = true),
        Recipe(PilotSafety.OSCAR, Goal.MATCH, listOf(
            RecipeStep("click_title", Selector(text = "{title}"))
        ), seed = true),
        Recipe(PilotSafety.OSCAR, Goal.MOVIE, oscarSearchSteps(), seed = true),
        Recipe(PilotSafety.OSCAR, Goal.SERIES, oscarSearchSteps(), seed = true)
    )

    private fun ayaSearchSteps() = listOf(
        RecipeStep("click", Selector(text = "ومسلسلات|مسلسلات", clickable = true)),
        RecipeStep("wait", Selector(viewId = "all_lists_back")),
        RecipeStep("click", Selector(viewId = "search", clickable = true), optional = true),
        RecipeStep("type", Selector(cls = "EditText", editable = true), text = "{keyword}"),
        RecipeStep("click_title", Selector(text = "{title}")),
        RecipeStep("click", Selector(text = "مشاهدة"))
    )

    private fun oscarSearchSteps() = listOf(
        oscarMenu(9),
        RecipeStep("type", Selector(editable = true), text = "{keyword}"),
        RecipeStep("click_title", Selector(text = "{title}"))
    )

    fun find(pkg: String, intent: String): Recipe? = all.firstOrNull { it.pkg == pkg && it.intent == intent }
}
