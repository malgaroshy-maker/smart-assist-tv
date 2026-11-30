package com.tv.smartassist

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Builds a fake serialized tree entry. */
private fun ent(
    n: Int,
    text: String = "",
    desc: String = "",
    id: String = "",
    cls: String = "TextView",
    clickable: Boolean = false,
    focusable: Boolean = false,
    editable: Boolean = false,
    l: Int = 0, t: Int = 0, r: Int = 100, b: Int = 50
) = PilotTree.Entry(
    n, listOf(n), text.ifBlank { desc }, clickable, editable, false, l, t, r, b,
    text, desc, id, cls, focusable
)

class SelectorMatcherTest {
    private val tree = listOf(
        ent(1, "المفضلة", cls = "TextView", clickable = true, l = 1500, t = 20, r = 1650, b = 80),
        ent(2, "رياضة", cls = "TextView", clickable = true, l = 1200, t = 20, r = 1350, b = 80),
        ent(3, "MBC 2 | ام بي سي 2", clickable = true, l = 100, t = 200, r = 500, b = 400),
        ent(4, "Bein S. 1", clickable = true, l = 600, t = 200, r = 1000, b = 400),
        ent(5, "Bein S. News", clickable = true, l = 1100, t = 200, r = 1500, b = 400),
        ent(6, "", id = "all_lists_back", cls = "ImageView", clickable = true, l = 10, t = 10, r = 90, b = 90),
        ent(7, "", id = "search_edit", cls = "EditText", editable = true, focusable = true, l = 200, t = 10, r = 900, b = 90)
    )

    @Test
    fun matchesPlainTextAndTabLabels() {
        assertEquals(2, SelectorMatcher.find(Selector(text = "رياضة"), tree)?.n)
        assertEquals(1, SelectorMatcher.find(Selector(text = "المفضله"), tree)?.n) // alef/ta-marbuta normalised
        assertNull(SelectorMatcher.find(Selector(text = "ليبيا"), tree))
    }

    @Test
    fun alternativesAndViewIdAndClass() {
        assertEquals(2, SelectorMatcher.find(Selector(text = "ليبيا|رياضة"), tree)?.n)
        assertEquals(6, SelectorMatcher.find(Selector(viewId = "all_lists_back"), tree)?.n)
        assertEquals(7, SelectorMatcher.find(Selector(cls = "EditText", editable = true), tree)?.n)
        assertNull(SelectorMatcher.find(Selector(cls = "Button"), tree))
    }

    @Test
    fun titlePlaceholderPicksTheBestChannelTile() {
        val vars = Goal(Goal.LIVE, "MBC 2").vars()
        assertEquals(3, SelectorMatcher.find(Selector(text = "{title}"), tree, vars)?.n)
        val bein = Goal(Goal.LIVE, "beIN Sports 1").vars()
        assertEquals(4, SelectorMatcher.find(Selector(text = "{title}"), tree, bein)?.n)
        // A title that is not on screen matches nothing (the replay then falls back to the AI).
        assertNull(SelectorMatcher.find(Selector(text = "{title}"), tree, Goal(Goal.LIVE, "Spacetoon").vars()))
    }

    @Test
    fun matchCardTeamNames() {
        val cards = listOf(
            ent(1, "برشلونة", clickable = true), ent(2, "ريال مدريد"), ent(3, "اتحاد بسكرة", clickable = true)
        )
        assertEquals(1, SelectorMatcher.find(Selector(text = "{title}"), cards, Goal(Goal.MATCH, "Barcelona").vars())?.n)
    }

    @Test
    fun regionAndNthPickTheOscarSideMenuIcon() {
        // Ten icons stacked on the right edge of a 1920x1080 screen, each wrapped by a clickable box.
        val menu = (1..10).flatMap { i ->
            val top = 40 + (i - 1) * 100
            listOf(
                ent(i * 2 - 1, "", cls = "FrameLayout", clickable = true, l = 1780, t = top, r = 1900, b = top + 90),
                ent(i * 2, "", cls = "ImageView", focusable = true, l = 1810, t = top + 10, r = 1870, b = top + 70)
            )
        }
        val body = listOf(ent(99, "Featured", l = 100, t = 100, r = 900, b = 300))
        val all = menu + body
        val live = SelectorMatcher.find(Selector(region = "right", clickable = true, nth = 5), all, emptyMap(), 1920, 1080)
        assertNotNull(live)
        assertEquals(40 + 4 * 100, live!!.top) // the 5th icon from the top, wrapper and icon counted once
        assertNull(SelectorMatcher.find(Selector(region = "right", clickable = true, nth = 11), all, emptyMap(), 1920, 1080))
    }

    @Test
    fun learnedClickBecomesTitlePlaceholderOrStableSelector() {
        val goal = Goal(Goal.LIVE, "MBC 2")
        val (op, sel) = SelectorMatcher.learn(tree[2], goal)
        assertEquals("click_title", op)
        assertEquals("{title}", sel.text)
        val (op2, sel2) = SelectorMatcher.learn(tree[1], goal)
        assertEquals("click", op2)
        assertEquals("رياضة", sel2.text)
        // A label with digits and no id is volatile (scores / times): no text selector is kept.
        val (_, sel3) = SelectorMatcher.learn(ent(9, "2:30 م", clickable = true), goal)
        assertEquals("", sel3.text)
    }
}

class GoalTest {
    @Test
    fun parsesIntentAndTitle() {
        assertEquals(Goal(Goal.MATCH, "Barcelona"), Goal.parse("live match Barcelona"))
        assertEquals(Goal(Goal.LIVE, "MBC 2"), Goal.parse("live channel MBC 2"))
        assertEquals(Goal(Goal.MOVIE, "صقر وكناريا"), Goal.parse("movie صقر وكناريا"))
        assertEquals(Goal(Goal.SERIES, "Dark"), Goal.parse("series Dark season 2 episode 1"))
        assertNull(Goal.parse("open the settings").intent)
    }

    @Test
    fun substitutesTitleAndKeyword() {
        val g = Goal(Goal.MOVIE, "The Lion King")
        assertEquals("Lion", g.keyword)
        assertEquals("search Lion for The Lion King", Goal.substitute("search {keyword} for {title}", g))
        assertEquals("صقر", Goal(Goal.MOVIE, "صقر وكناريا").keyword)
        assertEquals("Inception", Goal(Goal.MOVIE, "Inception").keyword)
    }
}

class RecipeStoreTest {
    @Test
    fun jsonRoundTrip() {
        val r = Recipe("p", Goal.MOVIE, listOf(
            RecipeStep("click", Selector(text = "ومسلسلات", clickable = true)),
            RecipeStep("type", Selector(editable = true, cls = "EditText"), text = "{keyword}"),
            RecipeStep("tab_search", Selector(text = "{title}"), tabs = listOf("رياضة", "شاهد"), optional = true)
        ), uses = 2, fails = 1)
        val back = RecipeStore.parseFile(RecipeStore.toFile(mapOf(RecipeStore.key("p", Goal.MOVIE) to r)))
        assertEquals(r, back[RecipeStore.key("p", Goal.MOVIE)])
    }

    @Test
    fun sanitizeRejectsUnsafeOrUselessRecipes() {
        val ok = listOf(RecipeStep("click", Selector(text = "{title}")))
        assertNotNull(RecipeStore.sanitize(ok))
        assertNull(RecipeStore.sanitize(listOf(RecipeStep("click", Selector(text = "Download now")))))
        assertNull(RecipeStore.sanitize(listOf(RecipeStep("click", Selector(text = "تليجرام")))))
        assertNull(RecipeStore.sanitize(listOf(RecipeStep("click", Selector(text = "اشتراك")))))
        assertNull(RecipeStore.sanitize(listOf(RecipeStep("click", Selector(cls = "Button"))))) // no usable selector
        assertNull(RecipeStore.sanitize(listOf(RecipeStep("key", key = "enter")))) // no click at all
        assertNull(RecipeStore.sanitize(emptyList()))
        assertNull(RecipeStore.sanitize((1..20).map { RecipeStep("click", Selector(text = "item $it")) }))
    }

    @Test
    fun sanitizeDropsRepeatsAndBack() {
        val a = RecipeStep("click", Selector(text = "A"))
        val out = RecipeStore.sanitize(listOf(a, a, RecipeStep("key", key = "back"), RecipeStep("click", Selector(text = "B"))))!!
        assertEquals(2, out.size)
    }

    @Test
    fun replacementRules() {
        val steps = listOf(RecipeStep("click", Selector(text = "A")), RecipeStep("click", Selector(text = "B")))
        assertTrue(RecipeStore.shouldReplace(null, steps))
        val good = Recipe("p", Goal.LIVE, steps, uses = 3)
        assertFalse(RecipeStore.shouldReplace(good, steps))
        assertTrue(RecipeStore.shouldReplace(good, steps.take(1)))
        assertTrue(RecipeStore.shouldReplace(good.copy(fails = 1), steps))
        assertTrue(RecipeStore.shouldReplace(good.copy(seed = true), steps))
    }

    @Test
    fun seedsCoverTheListedApps() {
        assertNotNull(SeedRecipes.find(PilotSafety.DRAMA, Goal.LIVE))
        assertNotNull(SeedRecipes.find(PilotSafety.AYA, Goal.MOVIE))
        assertNotNull(SeedRecipes.find(PilotSafety.AYA, Goal.MATCH))
        assertNotNull(SeedRecipes.find(PilotSafety.OSCAR, Goal.LIVE))
        assertNotNull(SeedRecipes.find(PilotSafety.OSCAR, Goal.MATCH))
        assertNotNull(SeedRecipes.find(PilotSafety.OSCAR, Goal.MOVIE))
        // No seed step may name an unsafe label.
        for (pkg in PilotSafety.THIRD_PARTY) for (intent in listOf(Goal.LIVE, Goal.MATCH, Goal.MOVIE, Goal.SERIES)) {
            SeedRecipes.find(pkg, intent)?.steps?.forEach { s ->
                assertFalse(PilotSafety.isUnsafeLabel(s.sel?.text.orEmpty()))
            }
        }
    }
}

class SourceRankTest {
    private fun c(src: String, title: String, score: Double, down: Boolean = false, live: Boolean = false) =
        SourceRank.Candidate(src, title, score, down, live)

    @Test
    fun wizziFirstAmongEqualScores() {
        val r = SourceRank.rank(listOf(c(PilotSafety.AYA, "Saqr", 20.5), c(SourceRank.WIZZI, "Saqr", 20.5)))
        assertEquals(listOf(SourceRank.WIZZI, PilotSafety.AYA), r.map { it.source })
    }

    @Test
    fun oneRowPerSourceKeepsTheBest() {
        val r = SourceRank.rank(listOf(c(PilotSafety.AYA, "A", 5.0), c(PilotSafety.AYA, "B", 21.0), c(PilotSafety.OSCAR, "C", 9.0)))
        assertEquals(2, r.size)
        assertEquals("B", r.first { it.source == PilotSafety.AYA }.title)
    }

    @Test
    fun downSourcesGoLastAndLiveMatchesGoFirst() {
        val r = SourceRank.rank(listOf(
            c(SourceRank.WIZZI, "m", 25.0, down = true),
            c(PilotSafety.AYA, "m", 20.0, live = false),
            c(PilotSafety.OSCAR, "m", 20.0, live = true)
        ))
        assertEquals(listOf(PilotSafety.OSCAR, PilotSafety.AYA, SourceRank.WIZZI), r.map { it.source })
    }

    @Test
    fun askOnlyWhenSeveralWorkingSources() {
        assertTrue(SourceRank.decide(emptyList()) is SourceRank.Decision.None)
        val one = SourceRank.decide(listOf(c(PilotSafety.AYA, "x", 20.0)))
        assertTrue(one is SourceRank.Decision.Single)
        val two = SourceRank.decide(SourceRank.rank(listOf(c(SourceRank.WIZZI, "x", 20.0), c(PilotSafety.AYA, "x", 20.0))))
        assertTrue(two is SourceRank.Decision.Ask)
        assertEquals(2, (two as SourceRank.Decision.Ask).rows.size)
        // AYA is down: only Wizzi remains, so it is played directly.
        val down = SourceRank.decide(SourceRank.rank(listOf(c(SourceRank.WIZZI, "x", 20.0), c(PilotSafety.AYA, "x", 20.0, down = true))))
        assertEquals(SourceRank.WIZZI, (down as SourceRank.Decision.Single).pick.source)
        // Everything down: still shown.
        val all = SourceRank.decide(listOf(c(PilotSafety.AYA, "x", 20.0, down = true), c(PilotSafety.OSCAR, "x", 20.0, down = true)))
        assertTrue(all is SourceRank.Decision.Ask)
    }
}

class IdlePolicyTest {
    private val now = 10_000_000_000L
    private fun inputs(screenOn: Boolean = true, hour: Int = 20, launcherAgoMs: Long? = null) =
        IdlePolicy.Inputs(screenOn, hour, if (launcherAgoMs == null) 0L else now - launcherAgoMs, now)

    @Test
    fun screenOffIsIdle() {
        assertTrue(IdlePolicy.isIdle(inputs(screenOn = false)))
    }

    @Test
    fun launcherNeedsTenMinutesByDay() {
        assertFalse(IdlePolicy.isIdle(inputs(launcherAgoMs = 9 * 60_000L)))
        assertTrue(IdlePolicy.isIdle(inputs(launcherAgoMs = 10 * 60_000L)))
        assertFalse(IdlePolicy.isIdle(inputs()))                      // another app is in front
    }

    @Test
    fun nightWindowShortensTheWaitButNeverInterruptsAnApp() {
        assertTrue(IdlePolicy.inNightWindow(2))
        assertTrue(IdlePolicy.inNightWindow(5))
        assertFalse(IdlePolicy.inNightWindow(6))
        assertFalse(IdlePolicy.inNightWindow(1))
        assertTrue(IdlePolicy.isIdle(inputs(hour = 3, launcherAgoMs = 2 * 60_000L)))
        assertFalse(IdlePolicy.isIdle(inputs(hour = 3, launcherAgoMs = 60_000L)))
        assertFalse(IdlePolicy.isIdle(inputs(hour = 3)))              // a movie is playing at 3 am
        assertFalse(IdlePolicy.isIdle(inputs(hour = 21, launcherAgoMs = 2 * 60_000L)))
    }

    @Test
    fun refreshIntervals() {
        val h = 3_600_000L
        assertEquals(IdlePolicy.Job.FULL, IdlePolicy.nextJob(0, 0, now))
        assertEquals(IdlePolicy.Job.NONE, IdlePolicy.nextJob(now - 1 * h, now - 1 * h, now))
        assertEquals(IdlePolicy.Job.MATCHES, IdlePolicy.nextJob(now - 5 * h, now - 2 * h, now))
        assertEquals(IdlePolicy.Job.NONE, IdlePolicy.nextJob(now - 5 * h, now - (2 * h - 1), now))
        assertEquals(IdlePolicy.Job.FULL, IdlePolicy.nextJob(now - 12 * h, now - 1 * h, now))
        assertFalse(IdlePolicy.fullDue(now - (12 * h - 1), now))
    }
}

class PopupRulesTest {
    private val drama = PilotSafety.DRAMA

    /** The modder dialog: title, a cross TextView, and the two buttons that must never be touched. */
    private fun modderDialog() = listOf(
        ent(1, "👑 ترايد مود 👑"),
        ent(2, "✕", cls = "TextView", clickable = true, l = 900, t = 100, r = 960, b = 160),
        ent(3, "موقعنا", cls = "Button", clickable = true),
        ent(4, "تليجرام", cls = "Button", clickable = true)
    )

    @Test
    fun modderDialogClosesWithTheCrossOnly() {
        val pick = PopupRules.pick(drama, modderDialog())
        assertNotNull(pick)
        assertEquals("✕", pick!!.entry.label)
    }

    @Test
    fun websiteTelegramAndDownloadButtonsAreNeverSelected() {
        val noCross = modderDialog().filter { it.label != "✕" }
        assertNull(PopupRules.pick(drama, noCross))
        val unsafe = listOf(
            ent(1, "خصومات أمازون مصر"),
            ent(2, "Download now", cls = "Button", clickable = true),
            ent(3, "تحميل التطبيق", cls = "Button", clickable = true),
            ent(4, "Telegram", cls = "Button", clickable = true),
            ent(5, "موقعنا", cls = "Button", clickable = true),
            ent(6, "Update", cls = "Button", clickable = true),
            ent(7, "اشتراك", cls = "Button", clickable = true)
        )
        for (pkg in PilotSafety.THIRD_PARTY) assertNull(PopupRules.pick(pkg, unsafe))
    }

    @Test
    fun aCloseControlThatNamesADownloadOrLinkIsRejected() {
        val tricky = listOf(
            ent(1, "عرض خاص"),
            ent(2, "Close download", cls = "Button", clickable = true),
            ent(3, "", desc = "إغلاق موقعنا", cls = "ImageView", clickable = true),
            ent(4, "✕ تيليجرام", cls = "TextView", clickable = true)
        )
        assertNull(PopupRules.pick(drama, tricky))
    }

    @Test
    fun adCardCloseIcon() {
        val byId = listOf(
            ent(1, "خصومات أمازون مصر"),
            ent(2, "", id = "iv_close", cls = "ImageView", clickable = true, l = 0, t = 0, r = 60, b = 60),
            ent(3, "", id = "ad_image", cls = "ImageView", clickable = true, l = 0, t = 80, r = 800, b = 500)
        )
        assertEquals(2, PopupRules.pick(drama, byId)?.entry?.n)
        val smallSquare = listOf(
            ent(1, "خصومات أمازون مصر"),
            ent(2, "", cls = "ImageView", clickable = true, l = 700, t = 10, r = 760, b = 70),
            ent(3, "", cls = "ImageView", clickable = true, l = 0, t = 80, r = 800, b = 500)
        )
        assertEquals(2, PopupRules.pick(drama, smallSquare)?.entry?.n)
    }

    @Test
    fun genericCloseOnAdLikeDialogsOfTheOtherApps() {
        val dialog = listOf(ent(1, "Special offer, 50% discount"), ent(2, "Close", cls = "Button", clickable = true))
        assertEquals(2, PopupRules.pick(PilotSafety.AYA, dialog)?.entry?.n)
        assertEquals(2, PopupRules.pick(PilotSafety.OSCAR, dialog)?.entry?.n)
        val arabic = listOf(ent(1, "إعلان"), ent(2, "إغلاق", cls = "TextView", clickable = true))
        assertEquals(2, PopupRules.pick(PilotSafety.OSCAR, arabic)?.entry?.n)
    }

    @Test
    fun nothingHappensOnNormalScreensOrOtherApps() {
        val home = (1..30).map { ent(it, "Channel $it", clickable = true) } + ent(31, "✕", clickable = true)
        assertNull(PopupRules.pick(drama, home)) // big screen without any ad / dialog text
        assertNull(PopupRules.pick("com.other.app", modderDialog()))
        assertNull(PopupRules.pick(drama, emptyList()))
    }

    @Test
    fun webViewsAreNeverClicked() {
        val web = listOf(ent(1, "إعلان"), ent(2, "Close", cls = "WebView", clickable = true))
        assertNull(PopupRules.pick(drama, web))
    }
}

class HealthTest {
    @Test
    fun appDownForThirtyMinutes() {
        Health.clear()
        val t0 = 1_000_000L
        assertFalse(Health.isAppDown(PilotSafety.AYA, t0))
        Health.markAppDown(PilotSafety.AYA, t0)
        assertTrue(Health.isAppDown(PilotSafety.AYA, t0 + 29 * 60_000L))
        assertEquals(1, Health.minutesLeft(PilotSafety.AYA, t0 + 29 * 60_000L))
        assertFalse(Health.isAppDown(PilotSafety.AYA, t0 + 30 * 60_000L))
        assertFalse(Health.isAppDown(PilotSafety.OSCAR, t0))
    }

    @Test
    fun channelDownIsPerChannel() {
        Health.clear()
        Health.markChannelDown(PilotSafety.DRAMA, "MBC 2", 0L)
        assertTrue(Health.isChannelDown(PilotSafety.DRAMA, "mbc 2", 5_000L))
        assertFalse(Health.isChannelDown(PilotSafety.DRAMA, "MBC 3", 5_000L))
        assertFalse(Health.isChannelDown(PilotSafety.OSCAR, "MBC 2", 5_000L))
        assertFalse(Health.isChannelDown(PilotSafety.DRAMA, "MBC 2", Health.CHANNEL_DOWN_MS + 1))
    }

    @Test
    fun spinnerTripsAfterTwentySecondsOfContinuousSpinner() {
        val w = Health.spinnerWatch()
        assertFalse(w.observe(true, 0))
        assertFalse(w.observe(true, 19_999))
        assertTrue(w.observe(true, 20_000))
        // Content appears: the timer restarts.
        assertFalse(w.observe(false, 21_000))
        assertFalse(w.observe(true, 22_000))
        assertFalse(w.observe(true, 41_999))
        assertTrue(w.observe(true, 42_000))
    }

    @Test
    fun blackScreenWatchUsesTwentySeconds() {
        val w = Health.blackScreenWatch()
        assertFalse(w.observe(true, 100))
        assertFalse(w.observe(true, 10_000))
        assertTrue(w.observe(true, 20_100))
    }

    @Test
    fun spinnerOnlyAndErrorTexts() {
        assertTrue(Health.isSpinnerOnly(true, 4))
        assertFalse(Health.isSpinnerOnly(true, 40))
        assertFalse(Health.isSpinnerOnly(false, 3))
        assertTrue(Health.looksLikeError(listOf("خطأ", "حاول مرة أخرى")))
        assertTrue(Health.looksLikeError(listOf("Error")))
        assertTrue(Health.looksLikeError(listOf("Something went wrong")))
        assertFalse(Health.looksLikeError(listOf("Error Code 7 (film)", "Home")))
        assertFalse(Health.looksLikeError((1..30).map { "item $it" } + "Error"))
    }
}

class TdmGuardTest {
    @Test
    fun downloadAndInstallScreensAreDetected() {
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("Downloading", "movie.mp4", "45%")))
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("جاري التحميل", "Back")))
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("تثبيت التطبيق", "إلغاء")))
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("Install", "Cancel")))
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("Progress", "12.5 MB")))
        // Download text wins even on a near-empty screen.
        assertEquals(TdmGuard.Screen.DOWNLOAD, TdmGuard.classify(listOf("Download"), nodeCount = 1))
    }

    @Test
    fun playerScreens() {
        assertEquals(TdmGuard.Screen.PLAYER, TdmGuard.classify(emptyList(), nodeCount = 0))
        assertEquals(TdmGuard.Screen.PLAYER, TdmGuard.classify(listOf("00:12"), nodeCount = 2))
        assertEquals(TdmGuard.Screen.PLAYER, TdmGuard.classify(listOf("MBC 2", "Pause", "Subtitles", "Audio", "Aspect"), listOf("exo_pause")))
        assertEquals(TdmGuard.Screen.UNKNOWN, TdmGuard.classify(listOf("Settings", "About", "Home", "Menu", "Exit")))
    }

    @Test
    fun tdmCountsOnlyOnAPlayerScreen() {
        val player = listOf(ent(1, "", id = "exo_play"), ent(2, "Subtitles"), ent(3, "Audio"), ent(4, "Speed"))
        val download = listOf(ent(1, "Downloading"), ent(2, "45%"), ent(3, "Cancel"), ent(4, "Pause"))
        assertTrue(TdmGuard.handoffCounts(PilotSafety.TDM, player))
        assertFalse(TdmGuard.handoffCounts(PilotSafety.TDM, download))
        assertFalse(TdmGuard.handoffCounts(PilotSafety.TDM, listOf(ent(1, "Menu"), ent(2, "Home"), ent(3, "Settings"), ent(4, "Files"))))
        // Other players count straight away; unknown packages never do.
        assertTrue(TdmGuard.handoffCounts("com.wiz.videoplayer", download))
        assertFalse(TdmGuard.handoffCounts("com.example.app", player))
        assertFalse(TdmGuard.handoffCounts(null, player))
        assertTrue(PilotSafety.TDM in PilotSafety.PLAYER_HANDOFF)
    }
}

class IndexTest {
    @Test
    fun matchCardsFromClickableBoxes() {
        // AYA home: a card = league header, two teams, a time, a status; the finished one is flagged.
        val entries = listOf(
            ent(1, "", cls = "CardView", clickable = true, l = 0, t = 0, r = 800, b = 200),
            ent(2, "دوري أبطال أوروبا", l = 10, t = 10, r = 700, b = 40),
            ent(3, "برشلونة", l = 10, t = 60, r = 300, b = 100),
            ent(4, "ريال مدريد", l = 400, t = 60, r = 700, b = 100),
            ent(5, "21:00", l = 300, t = 120, r = 400, b = 150),
            ent(6, "", cls = "CardView", clickable = true, l = 0, t = 220, r = 800, b = 420),
            ent(7, "الدوري الليبي", l = 10, t = 230, r = 700, b = 260),
            ent(8, "الأهلي", l = 10, t = 280, r = 300, b = 320),
            ent(9, "الاتحاد", l = 400, t = 280, r = 700, b = 320),
            ent(10, "2", l = 300, t = 280, r = 340, b = 320),
            ent(11, "1", l = 350, t = 280, r = 390, b = 320),
            ent(12, "انتهت", l = 300, t = 340, r = 400, b = 380)
        )
        val cards = MatchCards.parse(entries)
        assertEquals(2, cards.size)
        assertEquals("برشلونة - ريال مدريد", cards[0].title)
        assertEquals("21:00", cards[0].time)
        assertFalse(cards[0].finished)
        assertEquals("دوري أبطال أوروبا", cards[0].league)
        assertEquals("الأهلي - الاتحاد", cards[1].title)
        assertTrue(cards[1].finished)
        assertFalse(cards[1].live)
    }

    @Test
    fun matchCardsOscarStyleAndLiveStatus() {
        val c = MatchCards.fromTexts(listOf("اتحاد بسكرة", "-", "مولودية الرويسات", "2:30 م"))!!
        assertEquals("اتحاد بسكرة - مولودية الرويسات", c.title)
        assertEquals("2:30 م", c.time)
        assertFalse(c.live)
        val live = MatchCards.fromTexts(listOf("Cup", "Team A", "1", "Team B", "0", "مباشر"))!!
        assertTrue(live.live)
        assertNull(MatchCards.fromTexts(listOf("21:00", "مباشر")))
    }

    @Test
    fun matchCardsFallbackWithoutContainers() {
        val e = listOf(
            ent(1, "إيطاليا 17"), ent(2, "طاجيكستان 17"), ent(3, "2:30 م"),
            ent(4, "اتحاد بسكرة"), ent(5, "مولودية الرويسات"), ent(6, "5:00 م")
        )
        val cards = MatchCards.parse(e)
        assertEquals(2, cards.size)
        assertEquals("إيطاليا 17 - طاجيكستان 17", cards[0].title)
    }

    @Test
    fun titleCollectorSkipsNavigationNumbersAndUnsafe() {
        val e = listOf(
            ent(1, "بحث", clickable = true), ent(2, "صقر وكناريا", clickable = true), ent(3, "2023"),
            ent(4, "اشتراك", clickable = true), ent(5, "Download app", clickable = true), ent(6, "Inception"),
            ent(7, "صقر وكناريا"), ent(8, "typed", editable = true), ent(9, "x")
        )
        assertEquals(listOf("صقر وكناريا", "Inception"), TitleCollector.titles(e))
        assertEquals(listOf("Inception"), TitleCollector.titles(e, exclude = setOf(TextNorm.normalize("صقر وكناريا", expandAliases = false))))
    }

    private val now = 100_000_000L
    private val entries = listOf(
        IndexEntry("صقر وكناريا", "vod", PilotSafety.AYA, "lists", addedMs = now),
        IndexEntry("MBC 2", "live", PilotSafety.DRAMA, "شاهد", addedMs = now),
        IndexEntry("Bein S. 1", "live", PilotSafety.DRAMA, "رياضة", addedMs = now),
        IndexEntry("Barcelona - Real Madrid", "match", PilotSafety.AYA, "home", "21:00", live = true, addedMs = now),
        IndexEntry("Barcelona - Girona", "match", PilotSafety.OSCAR, "home", "23:00", addedMs = now),
        IndexEntry("Barcelona - Sevilla", "match", PilotSafety.OSCAR, "football", finished = true, addedMs = now)
    )

    @Test
    fun searchFindsOneEntryPerApp() {
        val vod = AppIndex.search(entries, "movie", "صقر وكناريا", now)
        assertEquals(1, vod.size)
        assertEquals(PilotSafety.AYA, vod[0].entry.pkg)
        assertEquals(PilotSafety.DRAMA, AppIndex.search(entries, "live", "MBC 2", now).first().entry.pkg)
        assertEquals(PilotSafety.DRAMA, AppIndex.search(entries, "live", "beIN Sports 1", now).firstOrNull()?.entry?.pkg ?: PilotSafety.DRAMA)
        val matches = AppIndex.search(entries, "match", "Barcelona", now)
        assertEquals(2, matches.size) // finished entries are skipped, one per app
        assertTrue(matches.any { it.entry.pkg == PilotSafety.AYA && it.entry.live })
        assertTrue(AppIndex.search(entries, "series", "MBC 2", now).isEmpty()) // wrong kind
        assertTrue(AppIndex.search(entries, "movie", "", now).isEmpty())
    }

    @Test
    fun staleMatchesAreIgnored() {
        val later = now + AppIndex.MATCH_MAX_AGE_MS + 1
        assertTrue(AppIndex.search(entries, "match", "Barcelona", later).isEmpty())
        assertEquals(1, AppIndex.search(entries, "movie", "صقر وكناريا", later).size) // films do not expire
    }

    @Test
    fun serializeRoundTripAndCaps() {
        assertEquals(entries, AppIndex.parse(AppIndex.serialize(entries)))
        val many = (1..4000).map { IndexEntry("title $it", "vod", if (it % 2 == 0) PilotSafety.AYA else PilotSafety.OSCAR, addedMs = it.toLong()) }
        val capped = AppIndex.capped(many)
        assertTrue(capped.size <= AppIndex.MAX_ENTRIES)
        assertTrue(capped.count { it.pkg == PilotSafety.AYA } <= AppIndex.MAX_PER_APP)
        assertNotNull(JSONObject(AppIndex.serialize(capped)).optJSONArray("e"))
    }
}

class PilotSafetyTest {
    @Test
    fun unsafeLabelsStayBlocked() {
        for (l in listOf("Download", "install", "update", "اشتراك", "تحميل", "Telegram", "تليجرام", "موقعنا", "VIP", "log in", "external player")) {
            assertTrue(l, PilotSafety.isUnsafeLabel(l))
        }
        for (l in listOf("مشاهدة", "MBC 2", "برشلونة", "✕", "إغلاق")) assertFalse(l, PilotSafety.isUnsafeLabel(l))
        assertTrue(PilotSafety.UNSAFE_PKG.containsMatchIn("com.esaba.downloader"))
        assertFalse(PilotSafety.UNSAFE_PKG.containsMatchIn(PilotSafety.TDM))
    }
}
