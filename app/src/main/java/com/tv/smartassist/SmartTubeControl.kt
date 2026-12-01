package com.tv.smartassist

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.TextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * SmartTube control beyond search: open a YouTube channel by @handle, open a side-menu section (subscriptions,
 * history...), and seek by seconds while a video plays (SmartTube seeks 10 s per fast-forward / rewind key).
 */
object SmartTubeControl {
    const val PKG = "org.smarttube.stable"
    const val SEEK_STEP_S = 10
    private const val MAX_PRESSES = 120

    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true).build()

    /** Side-menu labels of each section, Arabic and English (compared after [norm]). */
    val SECTIONS: Map<String, List<String>> = mapOf(
        "home" to listOf("الرئيسية", "Home"),
        "subscriptions" to listOf("الاشتراكات", "Subscriptions"),
        "history" to listOf("السجل", "History"),
        "playlists" to listOf("قوائم التشغيل", "Playlists", "Library"),
        "channels" to listOf("القنوات", "Channels"),
        "music" to listOf("موسيقى", "Music"),
        "news" to listOf("أخبار", "News"),
        "live" to listOf("مباشر", "Live"),
        "gaming" to listOf("ألعاب فيديو", "Gaming"),
        "sports" to listOf("رياضة", "Sports"),
        "shorts" to listOf("Shorts", "شورتس"),
        "my_videos" to listOf("فيديوهاتي", "My videos")
    )

    /** Drops Arabic diacritics/shadda and tatweel, lower-cases Latin. Pure; unit tested. */
    fun norm(s: String): String =
        s.replace(Regex("[\\u064B-\\u0652\\u0640\\u200E\\u200F]"), "").trim().lowercase(Locale.ROOT)

    fun sectionKey(param: String): String? {
        val p = norm(param).replace(' ', '_')
        if (p in SECTIONS) return p
        return SECTIONS.entries.firstOrNull { (_, labels) -> labels.any { norm(it) == norm(param) } }?.key
    }

    /** "@handle" or "handle" -> "@handle"; null when it is not a plausible YouTube handle. Pure; unit tested. */
    fun cleanHandle(raw: String): String? {
        val h = raw.trim().removePrefix("https://www.youtube.com/").removePrefix("@").trim()
        return if (Regex("^[A-Za-z0-9._-]{3,30}$").matches(h)) "@$h" else null
    }

    /** Number of 10 s key presses for a relative seek of [seconds]. Pure; unit tested. */
    fun presses(seconds: Int): Int = ((Math.abs(seconds) + SEEK_STEP_S / 2) / SEEK_STEP_S).coerceIn(1, MAX_PRESSES)

    private fun ar(lang: String) = lang.lowercase().startsWith("ar")

    private fun view(ctx: Context, url: String): Boolean = try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) {
        false
    }

    private suspend fun handleExists(handle: String): Boolean = withContext(Dispatchers.IO) {
        try {
            http.newCall(Request.Builder().url("https://www.youtube.com/$handle").head().build()).execute().use { it.code == 200 }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun openChannel(ctx: Context, name: String, handleGuess: String, lang: String): TvActionExecutor.ExecutionResult {
        val handle = cleanHandle(handleGuess)
        if (handle != null && handleExists(handle) && view(ctx, "https://www.youtube.com/$handle")) {
            return TvActionExecutor.ExecutionResult(true, if (ar(lang)) "فتح قناة $name على يوتيوب" else "Opening $name on YouTube")
        }
        // Unknown handle: a channel search shows the channel first.
        val q = Uri.encode(name.ifBlank { handleGuess })
        val ok = view(ctx, "youtube://search?q=$q")
        return TvActionExecutor.ExecutionResult(ok, if (ar(lang)) "البحث عن قناة $name" else "Searching for the $name channel")
    }

    suspend fun openSection(ctx: Context, param: String, lang: String): TvActionExecutor.ExecutionResult {
        val key = sectionKey(param) ?: "home"
        val labels = SECTIONS.getValue(key).map(::norm)
        val launch = ctx.packageManager.getLeanbackLaunchIntentForPackage(PKG) ?: ctx.packageManager.getLaunchIntentForPackage(PKG)
            ?: return TvActionExecutor.ExecutionResult(false, if (ar(lang)) "سمارت تيوب غير مثبت" else "SmartTube is not installed")
        // SmartTube restores its last screen (a channel or video page has no side menu): restart it so it lands on browse.
        LocalAdb.shell(ctx, "am force-stop $PKG", 10_000L)
        ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val title = SECTIONS.getValue(key).first()
        if (key == "home") return TvActionExecutor.ExecutionResult(true, title)
        val svc = PilotAccessibilityService.instance
        // Wait for SmartTube, then open its side menu: it sits at the start edge (right in Arabic, left in English).
        var t0 = System.currentTimeMillis()
        while (svc?.foregroundPackage() != PKG && System.currentTimeMillis() - t0 < 12_000L) delay(400)
        delay(2_500)
        val rtl = TextUtils.getLayoutDirectionFromLocale(Locale.getDefault()) == android.view.View.LAYOUT_DIRECTION_RTL
        val toMenu = if (rtl) "KEYCODE_DPAD_RIGHT" else "KEYCODE_DPAD_LEFT"
        LocalAdb.shell(ctx, "input keyevent $toMenu $toMenu")
        t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < 8_000L) {
            val entry = svc?.snapshot()?.second?.entries?.firstOrNull { e -> norm(e.text.ifEmpty { e.label }) in labels }
            if (entry != null) {
                LocalAdb.shell(ctx, "input tap ${entry.centerX} ${entry.centerY}")
                return TvActionExecutor.ExecutionResult(true, title)
            }
            delay(300)
        }
        return TvActionExecutor.ExecutionResult(false, if (ar(lang)) "لم أجد قسم $title في سمارت تيوب" else "Couldn't find $title in SmartTube")
    }

    /** Relative seek in the app in front (SmartTube: 10 s per key), e.g. +600 = skip 10 minutes. */
    suspend fun seek(ctx: Context, seconds: Int, lang: String): TvActionExecutor.ExecutionResult {
        val key = if (seconds >= 0) "KEYCODE_MEDIA_FAST_FORWARD" else "KEYCODE_MEDIA_REWIND"
        val n = presses(seconds)
        val ok = LocalAdb.shell(ctx, "input keyevent " + List(n) { key }.joinToString(" "), 30_000L)
        val mins = Math.abs(seconds) / 60
        val secs = Math.abs(seconds) % 60
        val amount = if (ar(lang)) (if (mins > 0) "$mins دقيقة" else "$secs ثانية") else (if (mins > 0) "$mins min" else "$secs s")
        val label = if (ar(lang)) (if (seconds >= 0) "تقديم $amount" else "رجوع $amount") else (if (seconds >= 0) "Forward $amount" else "Back $amount")
        return TvActionExecutor.ExecutionResult(ok, label)
    }
}
