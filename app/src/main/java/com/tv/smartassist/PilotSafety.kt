package com.tv.smartassist

/** Shared safety lists for the App Pilot, recipes, the popup closer and the indexer. */
object PilotSafety {
    const val AYA = "com.live.ayatvpro"
    const val DRAMA = "com.sneig.livedrama"
    const val OSCAR = "com.drama.mp4"
    const val TDM = "com.tdm.manager"

    /** Apps with recipes, popup closing and indexing. */
    val THIRD_PARTY = listOf(AYA, DRAMA, OSCAR)

    /** Video players that apps hand streams to; reaching one means playing (TDM only counts via [TdmGuard]). */
    val PLAYER_HANDOFF = setOf(
        "com.wiz.videoplayer",          // WIZ player (required by AYA TV)
        TDM,                            // required by Oscar; only a player screen counts, see TdmGuard
        "org.videolan.vlc",
        "com.mxtech.videoplayer.ad", "com.mxtech.videoplayer.pro",
        "com.brouken.player"
    )

    val UNSAFE_PKG = Regex("""(?i)download|installer|vending|browser|chrome|apkpure|aptoide|mediafire|webview""")

    /** Labels that are never clicked: money, accounts, downloads/installs, external links, Telegram and websites. */
    val UNSAFE_LABEL = Regex(
        """(?i)download|install|\.apk|update|upgrade|premium|vip|subscribe|buy|purchase|sign ?in|log ?in|""" +
            """تحميل|تنزيل|تثبيت|تحديث|اشتراك|اشترك|شراء|تسجيل الدخول|مشغل خارجي|external player|""" +
            """telegram|تليجرام|تيليجرام|تلجرام|موقعنا|website|facebook|instagram|whatsapp|واتس"""
    )

    fun isUnsafeLabel(label: String): Boolean = UNSAFE_LABEL.containsMatchIn(label)
}
