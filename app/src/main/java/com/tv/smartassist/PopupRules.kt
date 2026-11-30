package com.tv.smartassist

/**
 * Decides which button (if any) closes a pop-up in AYA, Drama Live or Oscar. Pure: it gets the serialized
 * tree entries of the top window and returns the entry to click. It only ever returns a close control
 * (a cross, "close", "إغلاق" or a close-id icon) and never anything that matches the unsafe / link / download
 * lists, so the modder dialog's "موقعنا" and "تليجرام" buttons, "download" and "update" buttons are never chosen.
 */
object PopupRules {
    /** SearchView clear buttons ("محو طلب البحث", search_close_btn) are not pop-ups. */
    private val SEARCH_CLEAR = Regex("""(?i)search|clear query|محو|بحث""")

    data class Pick(val entry: PilotTree.Entry, val rule: String)

    private val CLOSE_LABEL = Regex("""^\s*(✕|✖|✗|✘|×|x|X|إغلاق|اغلاق|أغلق|اغلق|close|dismiss)\s*$""", RegexOption.IGNORE_CASE)
    private val SKIP_LABEL = Regex("""^\s*(skip( ad)?|تخطي|تخطى|تخطي الإعلان)\s*$""", RegexOption.IGNORE_CASE)
    private val CLOSE_ID = Regex("""(?i)(^|_)(close|btn_close|iv_close|img_close|ad_close|dismiss|cancel_ad)($|_)|close(_|$)""")
    private val MODDER = Regex("""(?i)ترايد|تريد مود|traid|trade ?mod|\bmod\b""")
    private val AD_TEXT = Regex(
        """(?i)إعلان|اعلان|\bads?\b|advert|sponsor|خصومات|خصم|تخفيض|عروض|عرض خاص|discount|\bsale\b|offer|مجانا|مجاناً|جرب|حمل|حمّل|ربح|اربح"""
    )

    /** Extra labels no pop-up rule may ever click (on top of [PilotSafety.UNSAFE_LABEL]). */
    private val BLOCKED = Regex(
        """(?i)telegram|تليجرام|تيليجرام|تلجرام|موقعنا|موقع|website|\bsite\b|https?:|www\.|facebook|instagram|youtube|whatsapp|""" +
            """واتس|فيسبوك|download|تحميل|تنزيل|install|تثبيت|update|تحديث|subscribe|اشتراك|اشترك|buy|شراء|premium|vip|""" +
            """log ?in|sign ?in|تسجيل|open|افتح|فتح|visit|زيارة|ok|موافق|accept|agree|allow|سماح|السماح"""
    )

    private fun isBlocked(e: PilotTree.Entry): Boolean {
        if (e.cls.contains("WebView", ignoreCase = true)) return true
        val labels = listOf(e.text, e.desc, e.label)
        return labels.any { it.isNotBlank() && (BLOCKED.containsMatchIn(it) || PilotSafety.isUnsafeLabel(it)) }
    }

    private fun tappable(e: PilotTree.Entry) = e.clickable || e.focusable

    fun hasAdText(entries: List<PilotTree.Entry>): Boolean =
        entries.any { AD_TEXT.containsMatchIn(it.label) || MODDER.containsMatchIn(it.label) }

    /** Small, roughly square image used as a close icon on ad cards. */
    private fun looksLikeCloseIcon(e: PilotTree.Entry): Boolean =
        e.cls.equals("ImageView", true) && tappable(e) && e.width in 12..140 && e.height in 12..140 &&
            kotlin.math.abs(e.width - e.height) <= 24

    fun pick(pkg: String, entries: List<PilotTree.Entry>): Pick? {
        if (pkg !in PilotSafety.THIRD_PARTY || entries.isEmpty()) return null
        val adLike = hasAdText(entries)
        // A pop-up is the top window; when it is a lone dialog the tree is tiny.
        val smallScreen = entries.size <= 12

        fun safe(list: List<PilotTree.Entry>) = list.filter { !isBlocked(it) }

        // 1. Drama Live modder dialog: the cross TextView next to the "ترايد مود" title.
        if (pkg == PilotSafety.DRAMA && entries.any { MODDER.containsMatchIn(it.label) }) {
            safe(entries.filter { tappable(it) || it.cls == "TextView" }.filter { CLOSE_LABEL.matches(it.label) })
                .firstOrNull()?.let { return Pick(it, "drama_modder") }
        }
        // 2. Ad card with an image close icon (id or description says close, or a small square image while an ad shows).
        if (adLike || smallScreen) {
            safe(entries.filter { tappable(it) && !SEARCH_CLEAR.containsMatchIn(it.viewId + " " + it.label + " " + it.desc) &&
                (CLOSE_ID.containsMatchIn(it.viewId) || CLOSE_LABEL.matches(it.desc)) })
                .firstOrNull()?.let { return Pick(it, "close_id") }
        }
        if (pkg == PilotSafety.DRAMA && adLike) {
            safe(entries.filter { looksLikeCloseIcon(it) && it.label.isBlank() }).firstOrNull()
                ?.let { return Pick(it, "drama_ad_icon") }
        }
        // 3. Generic: a close button on a dialog that shows ad-like text (or on a tiny screen).
        if (adLike || smallScreen) {
            safe(entries.filter { tappable(it) && CLOSE_LABEL.matches(it.label) }).firstOrNull()
                ?.let { return Pick(it, "generic_close") }
        }
        // 4. Interstitial: only a skip / close control left on the screen.
        if (entries.size <= 6) {
            safe(entries.filter { tappable(it) && (SKIP_LABEL.matches(it.label) || CLOSE_LABEL.matches(it.label)) }).firstOrNull()
                ?.let { return Pick(it, "interstitial") }
        }
        return null
    }
}
