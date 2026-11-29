package com.tv.smartassist

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Persists assistant configuration (Gemini API key, IPTV credentials, model routing, and rate-limit guards).
 */
object ConfigStore {
    private const val PREFS_NAME = "smart_assist_prefs"
    private const val KEY_API_KEY = "gemini_api_key"
    private const val KEY_MODEL = "gemini_model"
    private const val KEY_IPTV_SERVER = "iptv_server"
    private const val KEY_IPTV_USER = "iptv_user"
    private const val KEY_IPTV_PASS = "iptv_pass"
    private const val KEY_TTS_DISABLED_DAY = "tts_disabled_day"
    private const val KEY_HYDROGEN_DISABLED_DAY = "hydrogen_disabled_day"

    const val DEFAULT_IPTV_SERVER = "http://wizzitv.ly"
    const val FAST_MODEL = "gemini-3.5-flash-lite"
    const val BACKUP_FAST_MODEL = "gemini-3.1-flash-lite"
    const val DEEP_MODEL = "gemini-4-hydrogen"
    const val TTS_MODEL = "gemini-3.8-flash-lite-tts"

    data class IptvCredentials(
        val server: String,
        val username: String,
        val password: String
    )

    fun getApiKey(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_API_KEY, "")?.trim().orEmpty()
        if (saved.isNotEmpty()) return saved

        val fileConfig = readExternalConfig(context)
        val fromFile = fileConfig?.optString("api_key", "")?.trim().orEmpty()
        if (fromFile.isNotEmpty()) {
            prefs.edit().putString(KEY_API_KEY, fromFile).apply()
            return fromFile
        }
        return ""
    }

    fun getFastModel(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_MODEL, "")?.trim().orEmpty()
        if (saved.isNotEmpty() && saved != DEEP_MODEL) return saved
        return FAST_MODEL
    }

    fun getIptvCredentials(context: Context): IptvCredentials? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val server = prefs.getString(KEY_IPTV_SERVER, DEFAULT_IPTV_SERVER)?.trim().orEmpty()
            .ifEmpty { DEFAULT_IPTV_SERVER }
        val user = prefs.getString(KEY_IPTV_USER, "")?.trim().orEmpty()
        val pass = prefs.getString(KEY_IPTV_PASS, "")?.trim().orEmpty()
        if (user.isNotEmpty() && pass.isNotEmpty()) {
            return IptvCredentials(server, user, pass)
        }
        return null
    }

    fun setConfig(
        context: Context,
        apiKey: String?,
        model: String?,
        iptvServer: String? = null,
        iptvUser: String? = null,
        iptvPass: String? = null
    ) {
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (!apiKey.isNullOrBlank()) editor.putString(KEY_API_KEY, apiKey.trim())
        if (!model.isNullOrBlank()) editor.putString(KEY_MODEL, model.trim())
        if (!iptvServer.isNullOrBlank()) editor.putString(KEY_IPTV_SERVER, iptvServer.trim())
        if (!iptvUser.isNullOrBlank()) editor.putString(KEY_IPTV_USER, iptvUser.trim())
        if (!iptvPass.isNullOrBlank()) editor.putString(KEY_IPTV_PASS, iptvPass.trim())
        editor.apply()
    }

    fun isNeuralTtsAllowedToday(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_TTS_DISABLED_DAY, -1) != todayDayOfYear()
    }

    fun disableNeuralTtsForToday(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_TTS_DISABLED_DAY, todayDayOfYear())
            .apply()
    }

    fun isHydrogenAllowedToday(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_HYDROGEN_DISABLED_DAY, -1) != todayDayOfYear()
    }

    fun disableHydrogenForToday(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_HYDROGEN_DISABLED_DAY, todayDayOfYear())
            .apply()
    }

    fun configFilePath(context: Context): String {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, "config.json").absolutePath
    }

    private fun todayDayOfYear(): Int {
        val cal = Calendar.getInstance()
        return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
    }

    private fun readExternalConfig(context: Context): JSONObject? {
        return try {
            val file = File(configFilePath(context))
            if (file.exists() && file.canRead()) {
                JSONObject(file.readText())
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }
}
