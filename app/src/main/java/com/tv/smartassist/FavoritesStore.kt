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
}
