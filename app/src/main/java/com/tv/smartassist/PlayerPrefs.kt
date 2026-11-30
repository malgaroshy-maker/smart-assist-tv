package com.tv.smartassist

import android.content.Context

/** Remembered audio / subtitle language per series (2-letter code, or "off" for subtitles). */
object PlayerPrefs {
    private const val PREFS = "smart_assist_player"

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun audio(c: Context, seriesId: String): String? = prefs(c).getString("aud_$seriesId", null)
    fun sub(c: Context, seriesId: String): String? = prefs(c).getString("sub_$seriesId", null)

    fun setAudio(c: Context, seriesId: String, lang: String) {
        prefs(c).edit().putString("aud_$seriesId", lang).apply()
    }

    fun setSub(c: Context, seriesId: String, lang: String) {
        prefs(c).edit().putString("sub_$seriesId", lang).apply()
    }

    /** Saved playback speed is deliberately not persisted: every title starts at 1x. */
}
