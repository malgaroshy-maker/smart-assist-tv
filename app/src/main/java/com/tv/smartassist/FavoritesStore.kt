package com.tv.smartassist

import android.content.Context

/** Favourite live channels (B2) + user toggles stored in SharedPreferences. */
object FavoritesStore {
    private const val PREFS = "smart_assist_favs"
    private const val KEY_IDS = "channel_ids"
    private const val KEY_ZAP_FAVS = "zap_favs"
    private const val KEY_PRAYER_BANNER = "prayer_banner"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun ids(c: Context): List<String> =
        prefs(c).getString(KEY_IDS, "").orEmpty().split(',').filter { it.isNotBlank() }

    fun isFavorite(c: Context, id: String) = id in ids(c)

    fun add(c: Context, id: String): Boolean {
        val cur = ids(c)
        if (id in cur) return false
        prefs(c).edit().putString(KEY_IDS, (cur + id).joinToString(",")).apply()
        return true
    }

    fun remove(c: Context, id: String): Boolean {
        val cur = ids(c)
        if (id !in cur) return false
        prefs(c).edit().putString(KEY_IDS, (cur - id).joinToString(",")).apply()
        return true
    }

    /** When true the player's channel up/down cycles favourites only. */
    fun isZapFavorites(c: Context) = prefs(c).getBoolean(KEY_ZAP_FAVS, false)
    fun setZapFavorites(c: Context, on: Boolean) = prefs(c).edit().putBoolean(KEY_ZAP_FAVS, on).apply()

    fun isPrayerBannerEnabled(c: Context) = prefs(c).getBoolean(KEY_PRAYER_BANNER, false)
    fun setPrayerBannerEnabled(c: Context, on: Boolean) = prefs(c).edit().putBoolean(KEY_PRAYER_BANNER, on).apply()

    // ---- favourite teams (My team mode) ----

    private const val KEY_TEAMS = "team_names"
    private const val KEY_TEAM_LANG = "team_lang"

    /** Display names (canonical ESPN names), in the order they were added. */
    fun teams(c: Context): List<String> =
        prefs(c).getString(KEY_TEAMS, "").orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun sameTeam(a: String, b: String): Boolean {
        val na = TextNorm.normalize(a)
        val nb = TextNorm.normalize(b)
        return na.isNotEmpty() && nb.isNotEmpty() && (na == nb || na.contains(nb) || nb.contains(na))
    }

    /** Returns false when the team is already in the list. */
    fun addTeam(c: Context, name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        val cur = teams(c)
        if (cur.any { sameTeam(it, n) }) return false
        prefs(c).edit().putString(KEY_TEAMS, (cur + n).joinToString("\n")).apply()
        return true
    }

    /** Removes the team matching [query]; returns the removed display name or null. */
    fun removeTeam(c: Context, query: String): String? {
        val cur = teams(c)
        val hit = cur.firstOrNull { sameTeam(it, query) } ?: return null
        prefs(c).edit().putString(KEY_TEAMS, (cur - hit).joinToString("\n")).apply()
        return hit
    }

    fun teamLang(c: Context): String = prefs(c).getString(KEY_TEAM_LANG, "ar").orEmpty().ifEmpty { "ar" }
    fun setTeamLang(c: Context, lang: String) = prefs(c).edit().putString(KEY_TEAM_LANG, lang).apply()
}
