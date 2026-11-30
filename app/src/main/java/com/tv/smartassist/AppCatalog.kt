package com.tv.smartassist

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import java.util.concurrent.Executors

/**
 * Discovers, caches, and resolves installed Android TV (Leanback) and standard launchable apps.
 */
object AppCatalog {

    data class TvApp(
        val packageName: String,
        val label: String,
        val aliases: String,
        val isLeanback: Boolean
    )

    private val KNOWN_ALIASES = mapOf(
        "org.smarttube.stable" to "SmartTube, سمارت تيوب, يوتيوب بدون اعلانات",
        "com.google.android.youtube.tv" to "YouTube, يوتيوب",
        "com.google.android.youtube.tvmusic" to "YouTube Music, يوتيوب ميوزك",
        "com.ytv.pronew" to "Yacine TV, ياسين تيفي, ياسين تي في, ytv",
        "com.live.ayatvpro" to "AYA, Aya TV, Aya TV Pro, آية تيفي, اية تي في",
        "com.sneig.livedrama" to "Drama Live, Live Drama, لايف دراما, دراما لايف",
        "com.drama.mp4" to "Oscar, Oscar TV, أوسكار, اوسكار, اوسكار تيفي, أوسكار تي في",
        "com.tdm.manager" to "TDM, تي دي ام",
        "com.nst.iptvsmarterstvbox" to "IPTV Smarters, Smarters, سمارترز, ايبي تيفي",
        "net.mbc.shahidTV" to "Mouse Toggle, MATVT, الماوس, الفأرة, المؤشر",
        "org.videolan.vlc" to "VLC, في ال سي, مشغل الفيديو",
        "com.lonelycatgames.Xplore" to "X-plore, اكسبلور, مدير الملفات",
        "com.spocky.projengmenu" to "Projectivy, Launcher, بروجيكتيفاي, الرئيسية",
        "com.apps.livetv" to "Live TV, TV, قنوات, تلفاز, البث المباشر",
        "com.apps.dtv" to "DTV, التلفاز الرقمي",
        "com.apps.usbmediaplayer" to "USB Media Player, USB, فلاش, وسائط",
        "com.esaba.downloader" to "Downloader, داونلودر, التحميل",
        "com.yablio.sendfilestotv" to "Send Files to TV, ارسال الملفات",
        "com.android.vending" to "Play Store, Google Play, متجر بلاي",
        "com.android.tv.settings" to "Settings, الاعدادات, الباراميتر",
        "io.github.sds100.keymapper" to "Key Mapper, كي مابر",
        "com.aefyr.sai" to "SAI, Split APKs Installer"
    )

    // System/vendor helper activities that should not clutter the LLM app catalog prompt
    private val HIDDEN_SYSTEM_PACKAGES = setOf(
        "com.apps.smartmenu",
        "com.apps.utilkit",
        "com.apps.ota",
        "com.apps.eshow",
        "com.apps.smartkey",
        "com.apps.tvsettings",
        "com.creative.fastscreen.tv"
    )

    @Volatile
    private var cachedApps: List<TvApp>? = null

    @Volatile
    private var cachedPromptText: String? = null

    private val bgExecutor = Executors.newSingleThreadExecutor()

    fun warmUp(context: Context) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            getInstalledApps(appCtx, forceRefresh = true)
        }
    }

    fun getInstalledApps(context: Context, forceRefresh: Boolean = false): List<TvApp> {
        val existing = cachedApps
        if (!forceRefresh && existing != null) return existing

        val pm = context.packageManager
        val appsByPkg = LinkedHashMap<String, TvApp>()

        fun collect(category: String, isLeanback: Boolean) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            val resolved: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: continue
                if (pkg == context.packageName || pkg in HIDDEN_SYSTEM_PACKAGES) continue
                if (appsByPkg.containsKey(pkg)) continue
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifEmpty { pkg }
                val aliases = KNOWN_ALIASES[pkg].orEmpty()
                appsByPkg[pkg] = TvApp(pkg, label, aliases, isLeanback)
            }
        }

        collect(Intent.CATEGORY_LEANBACK_LAUNCHER, isLeanback = true)
        collect(Intent.CATEGORY_LAUNCHER, isLeanback = false)

        val sorted = appsByPkg.values.sortedBy { it.label.lowercase() }
        cachedApps = sorted
        cachedPromptText = sorted.joinToString("\n") { app ->
            if (app.aliases.isNotEmpty()) {
                "- ${app.label} | ${app.packageName} | ${app.aliases}"
            } else {
                "- ${app.label} | ${app.packageName}"
            }
        }
        return sorted
    }

    fun getPromptCatalog(context: Context): String {
        if (cachedPromptText == null) {
            getInstalledApps(context, forceRefresh = true)
        }
        return cachedPromptText.orEmpty()
    }

    fun resolveApp(apps: List<TvApp>, packageOrName: String): TvApp? {
        val needle = packageOrName.trim()
        if (needle.isEmpty()) return null
        val lower = needle.lowercase()

        apps.firstOrNull { it.packageName.equals(needle, ignoreCase = true) }?.let { return it }
        apps.firstOrNull { it.label.equals(needle, ignoreCase = true) }?.let { return it }
        apps.firstOrNull {
            it.label.lowercase().contains(lower) ||
                it.aliases.lowercase().contains(lower) ||
                it.packageName.lowercase().contains(lower)
        }?.let { return it }

        return null
    }

    fun buildLaunchIntent(context: Context, packageName: String): Intent? {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return null
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return intent
    }
}
