package com.tv.smartassist

/**
 * Shared multilingual (Arabic / Darija / French / English) text normalization,
 * channel/title alias expansion, fuzzy scoring, and simple-vs-complex query classification.
 */
object TextNorm {

    private val diacriticsRegex = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val nonWordRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val multiSpaceRegex = Regex("\\s+")
    private val splitAlphaNumRegex = Regex("([\\p{L}])(\\d)")
    private val splitNumAlphaRegex = Regex("(\\d)([\\p{L}])")
    private val keep4kRegex = Regex("\\b4\\s+k\\b")
    private val yearSuffixRegex = Regex("\\(\\d{4}\\)")
    private val yearTokenRegex = Regex("\\b20\\d\\d\\b")
    private val numberTokenRegex = Regex("\\b\\d+\\b")

    data class PreparedText(
        val norm: String,
        val nums: Set<String>,
        val tokens: List<String>,
        val tokenSet: Set<String>
    )

    private val arabicDigits = mapOf(
        '٠' to '0', '١' to '1', '٢' to '2', '٣' to '3', '٤' to '4',
        '٥' to '5', '٦' to '6', '٧' to '7', '٨' to '8', '٩' to '9'
    )

    private val phraseAliases = listOf(
        "بي ان سبورتس" to "bein sports",
        "بي ان سبورت" to "bein sports",
        "بين سبورتس" to "bein sports",
        "بين سبورت" to "bein sports",
        "بي ان" to "bein",
        "ام بي سي" to "mbc",
        "او اس ان" to "osn",
        "أو إس إن" to "osn",
        "او ان سي" to "onc",
        "الجزيرة" to "al jazeera",
        "العربية" to "al arabiya",
        "الحدث" to "al hadath",
        "سكاي نيوز" to "sky news",
        "فرانس 24" to "france 24",
        "فرانس" to "france",
        "سبيستون" to "spacetoon",
        "ليبيا" to "libya",
        "أبو ظبي" to "ad sports",
        "ابو ظبي" to "ad sports",
        "أبوظبي" to "ad sports",
        "ابوظبي" to "ad sports",
        "روتانا" to "rotana",
        "دبي" to "dubai",
        "شاشة" to "shasha",
        "ناشيونال جيوغرافيك" to "national geographic",
        "نتفلكس" to "netflix",
        "الاهلي" to "al ahly",
        "الأهلي" to "al ahly",
        "برشلونة" to "barcelona",
        "برشلونه" to "barcelona",
        "ريال مدريد" to "real madrid",
        "ليفربول" to "liverpool",
        "ارسنال" to "arsenal",
        "أرسنال" to "arsenal",
        "تشيلسي" to "chelsea",
        "مانشستر سيتي" to "manchester city",
        "مانشستر يونايتد" to "manchester united",
        "بايرن ميونخ" to "bayern munich",
        "باريس سان جيرمان" to "psg",
        "اتحاد العاصمة" to "usma",
        "المولودية" to "mc alger",
        "الرجاء" to "raja",
        "الدوري الاسباني" to "laliga",
        "الدوري الإسباني" to "laliga",
        "الدوري الانجليزي" to "premier league",
        "الدوري الإنجليزي" to "premier league",
        "دوري الابطال" to "champions league",
        "دوري الأبطال" to "champions league",
        "الموسم" to "season",
        "الجزء" to "season",
        "الحلقة" to "episode",
        "الأولى" to "1",
        "الاولى" to "1",
        "الثانية" to "2",
        "الثانيه" to "2",
        "الثالثة" to "3",
        "الرابعة" to "4",
        "الخامسة" to "5"
    )

    private val complexHintRegex = Regex(
        "\\b(like|similar|starring|actor|actress|director|with|about|plot|story|theme|sci-fi|scifi|thriller|horror|comedy|action|drama|romance|mystery|documentary)\\b" +
            "|يشبه|مثل فيلم|مثل مسلسل|بطولة|ممثل|عن قصة|عن |خيال علمي|رعب|كوميدي|أكشن|اكشن|دراما|رومانسي|غموض"
    )

    private val normalizedAliases: List<Pair<String, String>> by lazy {
        phraseAliases.map { (src, dst) -> normalize(src, expandAliases = false) to dst }
            .filter { it.first.isNotEmpty() }
    }

    private fun hasNonAscii(s: String): Boolean {
        for (i in s.indices) {
            if (s[i].code > 127) return true
        }
        return false
    }

    fun normalize(raw: String, expandAliases: Boolean = true): String {
        if (raw.isBlank()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val mapped = when (ch) {
                'أ', 'إ', 'آ' -> 'ا'
                'ة' -> 'ه'
                'ى' -> 'ي'
                else -> arabicDigits[ch] ?: ch
            }
            sb.append(mapped)
        }
        var text = sb.toString()
            .lowercase()
            .replace(diacriticsRegex, "")

        if (expandAliases && hasNonAscii(text)) {
            for ((srcNorm, dst) in normalizedAliases) {
                if (text.contains(srcNorm)) {
                    text = text.replace(srcNorm, " $dst ")
                }
            }
        }

        // Split alpha+digit transitions like "mbc1" -> "mbc 1", while keeping "4k" intact
        text = text.replace(splitAlphaNumRegex, "$1 $2")
            .replace(splitNumAlphaRegex, "$1 $2")
            .replace(nonWordRegex, " ")
            .replace(keep4kRegex, "4k")
            .replace(multiSpaceRegex, " ")
            .trim()
        return text
    }

    fun prepare(raw: String, stripCandidateYear: Boolean = false, expandAliases: Boolean = true): PreparedText {
        val clean = if (stripCandidateYear) stripYear(raw) else raw
        val norm = normalize(clean, expandAliases = expandAliases)
        if (norm.isEmpty()) return PreparedText("", emptySet(), emptyList(), emptySet())
        val nums = extractNumbers(norm)
        val tokens = norm.split(' ').filter { it.length >= 2 || it.all(Char::isDigit) }
        return PreparedText(norm, nums, tokens, tokens.toSet())
    }

    fun stripYear(name: String): String = name.replace(yearSuffixRegex, "").trim()

    fun extractYear(text: String): String? = yearTokenRegex.find(text)?.value

    fun extractNumbers(normalized: String): Set<String> =
        numberTokenRegex.findAll(normalized).map { it.value }.toSet()

    fun scoreMatch(queryRaw: String, candidateRaw: String, stripCandidateYear: Boolean = false): Double {
        return scorePrepared(
            prepare(queryRaw, stripCandidateYear = false),
            prepare(candidateRaw, stripCandidateYear = stripCandidateYear)
        )
    }

    fun scorePrepared(q: PreparedText, c: PreparedText): Double {
        if (q.norm.isEmpty() || c.norm.isEmpty()) return 0.0
        if (q.norm == c.norm) return 100.0

        if (q.nums.isNotEmpty() && q.nums.none { it in c.nums }) {
            return 0.0
        }
        if (q.tokens.isEmpty() || c.tokens.isEmpty()) return 0.0

        var score: Double
        if (c.norm.contains(q.norm) || q.norm.contains(c.norm)) {
            score = 20.0 + (minOf(c.norm.length, q.norm.length).toDouble() / maxOf(c.norm.length, q.norm.length))
        } else {
            val hits = q.tokenSet.count { qt ->
                c.tokenSet.any { ct -> ct == qt || (qt.length >= 4 && ct.startsWith(qt)) }
            }
            if (hits == 0) return 0.0
            val coverage = hits.toDouble() / q.tokenSet.size
            val precision = hits.toDouble() / c.tokenSet.size
            if (coverage < 0.5 && hits < 2) return 0.0
            score = coverage * 8.0 + precision * 3.0
        }

        if (q.nums.isNotEmpty() && q.nums.all { it in c.nums }) {
            score += 6.0
        } else if (q.nums.isEmpty() && c.nums.isNotEmpty()) {
            score -= if ("1" in c.nums) 0.1 else 0.5
        }
        return score
    }

    /**
     * Returns true when criteria asks about plot, actor, similar movies/series, or specific genres
     * where a 2nd Gemini pass using titles/plots gives much smarter picks than fast category/year shuffle.
     */
    fun needsSemanticPick(criteria: String): Boolean {
        val norm = normalize(criteria)
        if (norm.isEmpty()) return false
        return complexHintRegex.containsMatchIn(norm)
    }
}
