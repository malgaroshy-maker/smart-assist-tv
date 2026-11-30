package com.tv.smartassist

import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands a list of picker rows (they carry lambdas, so they cannot travel in an Intent) to the overlay activity
 * ([AssistActivity]) through a one-shot token in an intent extra. Used by the Home screen (several sources of a match)
 * and by the pilot fallback, which runs in a background coroutine while another app is in front.
 */
object PickerHub {
    const val EXTRA_TOKEN = "picker_token"
    private const val TTL_MS = 5L * 60_000L
    private const val TAG = "SmartAssistPicker"

    class Payload(val title: String, val items: List<PickerItem>, val spoken: String, val language: String, val at: Long)

    private val map = ConcurrentHashMap<String, Payload>()

    fun put(title: String, items: List<PickerItem>, spoken: String, language: String, now: Long = System.currentTimeMillis()): String {
        map.entries.removeAll { now - it.value.at > TTL_MS }
        val token = UUID.randomUUID().toString().replace("-", "").take(16)
        map[token] = Payload(title, items, spoken, language, now)
        return token
    }

    fun take(token: String, now: Long = System.currentTimeMillis()): Payload? {
        val p = map.remove(token) ?: return null
        return if (now - p.at <= TTL_MS) p else null
    }

    /**
     * Opens the overlay with [items]. Background activity starts are blocked on Android 10+, so the TV's own authorised
     * adb (`am start`) is tried first; a plain startActivity is the fallback.
     */
    suspend fun show(ctx: Context, title: String, items: List<PickerItem>, spoken: String, language: String): Boolean {
        if (items.isEmpty()) return false
        val app = ctx.applicationContext
        val token = put(title, items, spoken, language)
        val viaAdb = LocalAdb.shell(app, "am start -n ${app.packageName}/.AssistActivity --es $EXTRA_TOKEN $token", 10_000L)
        if (viaAdb) return true
        return try {
            app.startActivity(
                Intent(app, AssistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_TOKEN, token)
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "could not open the picker: ${e.message}")
            false
        }
    }
}
