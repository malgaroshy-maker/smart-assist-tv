package com.tv.smartassist

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeekLogicTest {
    @Test
    fun stepAcceleratesWithHoldTime() {
        assertEquals(10_000L, SeekLogic.stepMs(0))
        assertEquals(10_000L, SeekLogic.stepMs(999))
        assertEquals(30_000L, SeekLogic.stepMs(1_000))
        assertEquals(30_000L, SeekLogic.stepMs(1_999))
        assertEquals(60_000L, SeekLogic.stepMs(2_000))
        assertEquals(60_000L, SeekLogic.stepMs(3_999))
        assertEquals(300_000L, SeekLogic.stepMs(4_000))
        assertEquals(300_000L, SeekLogic.stepMs(30_000))
    }

    @Test
    fun moveClampsToMedia() {
        assertEquals(10_000L, SeekLogic.move(0, +1, 0, 600_000))
        assertEquals(0L, SeekLogic.move(5_000, -1, 0, 600_000))
        assertEquals(599_000L, SeekLogic.move(590_000, +1, 4_000, 600_000))
        assertEquals(40_000L, SeekLogic.move(10_000, +1, 1_500, 0))
    }

    @Test
    fun heldKeyOnlyStepsEveryGap() {
        assertTrue(SeekLogic.shouldStep(0, 1_000, 1_000))
        assertFalse(SeekLogic.shouldStep(3, 1_100, 1_000))
        assertTrue(SeekLogic.shouldStep(9, 1_400, 1_000))
    }

    @Test
    fun numberKeysJumpToPercent() {
        assertEquals(0L, SeekLogic.percentTarget(0, 1_000_000))
        assertEquals(100_000L, SeekLogic.percentTarget(1, 1_000_000))
        assertEquals(900_000L, SeekLogic.percentTarget(9, 1_000_000))
        assertEquals(0L, SeekLogic.percentTarget(5, 0))
    }

    @Test
    fun timeFormatting() {
        assertEquals("01:05", SeekLogic.formatTime(65_000))
        assertEquals("1:01:05", SeekLogic.formatTime(3_665_000))
        assertEquals("+0:30", SeekLogic.deltaLabel(30_000))
        assertEquals("-1:00", SeekLogic.deltaLabel(-60_000))
    }
}

class DigitBufferTest {
    @Test
    fun twoDigitsWithinTimeoutMakeOneChannel() {
        val b = DigitBuffer()
        assertEquals(DigitBuffer.Event.Pending("1"), b.push(1, 1_000))
        assertEquals(DigitBuffer.Event.Pending("12"), b.push(2, 2_000))
        assertEquals(DigitBuffer.Event.Commit(12), b.flush())
        assertNull(b.flush())
    }

    @Test
    fun slowSecondDigitStartsOver() {
        val b = DigitBuffer()
        b.push(1, 1_000)
        assertEquals(DigitBuffer.Event.Pending("2"), b.push(2, 2_600))
    }

    @Test
    fun threeDigitsCommitImmediately() {
        val b = DigitBuffer()
        b.push(1, 0)
        b.push(0, 100)
        assertEquals(DigitBuffer.Event.Commit(105), b.push(5, 200))
        assertEquals("", b.text)
    }

    @Test
    fun doubleZeroIsLastChannelAndLoneZeroIsIgnored() {
        val b = DigitBuffer()
        assertEquals(DigitBuffer.Event.Pending("0"), b.push(0, 0))
        assertEquals(DigitBuffer.Event.LastChannel, b.push(0, 300))
        b.push(0, 5_000)
        assertNull(b.flush())
        assertEquals(DigitBuffer.Event.Pending("10"), run { b.push(1, 9_000); b.push(0, 9_100) })
        assertEquals(DigitBuffer.Event.Commit(10), b.flush())
    }
}

class AutoNextLogicTest {
    @Test
    fun lastThirtySecondsOfLongEpisodes() {
        assertTrue(AutoNextLogic.inWindow(2_371_000, 2_400_000))
        assertFalse(AutoNextLogic.inWindow(2_300_000, 2_400_000))
        assertFalse(AutoNextLogic.inWindow(10_000, 40_000)) // short clip never triggers
    }

    @Test
    fun skipIntroBetween5sAnd90s() {
        assertFalse(AutoNextLogic.skipIntroVisible(4_000, false))
        assertTrue(AutoNextLogic.skipIntroVisible(5_000, false))
        assertTrue(AutoNextLogic.skipIntroVisible(90_000, false))
        assertFalse(AutoNextLogic.skipIntroVisible(91_000, false))
        assertFalse(AutoNextLogic.skipIntroVisible(30_000, true))
    }
}

class LangCodeTest {
    @Test
    fun normalizesTrackLanguages() {
        assertEquals("ar", LangCode.norm("ara"))
        assertEquals("ar", LangCode.norm("ar-SA"))
        assertEquals("en", LangCode.norm("eng"))
        assertEquals("fr", LangCode.norm("fre"))
        assertEquals("", LangCode.norm("und"))
        assertEquals("", LangCode.norm(null))
        assertTrue(LangCode.matches("ara", "ar"))
        assertFalse(LangCode.matches("eng", "ar"))
    }

    @Test
    fun spokenWordsMapToCodes() {
        assertEquals("ar", LangCode.fromSpoken("Arabic"))
        assertEquals("off", LangCode.fromSpoken("none"))
        assertEquals("en", LangCode.fromSpoken("en"))
    }
}

class PlayerCommandTest {
    @Test
    fun simpleCommands() {
        assertEquals(PlayerCommand.Pause, PlayerCommand.parse("pause"))
        assertEquals(PlayerCommand.Play, PlayerCommand.parse(" PLAY "))
        assertEquals(PlayerCommand.NextEpisode, PlayerCommand.parse("next_episode"))
        assertEquals(PlayerCommand.PrevEpisode, PlayerCommand.parse("prev_episode"))
    }

    @Test
    fun relativeSeek() {
        assertEquals(PlayerCommand.SeekRelative(30), PlayerCommand.parse("seek:+30"))
        assertEquals(PlayerCommand.SeekRelative(-30), PlayerCommand.parse("seek:-30"))
        assertEquals(PlayerCommand.SeekRelative(60), PlayerCommand.parse("seek:1m"))
        assertEquals(PlayerCommand.SeekRelative(-90), PlayerCommand.parse("seek:-90s"))
        assertNull(PlayerCommand.parse("seek:abc"))
        assertNull(PlayerCommand.parse("seek:"))
    }

    @Test
    fun absoluteSeek() {
        assertEquals(PlayerCommand.SeekTo(20 * 60_000L), PlayerCommand.parse("seekto:20m"))
        assertEquals(PlayerCommand.SeekTo(20 * 60_000L), PlayerCommand.parse("seekto:20"))
        assertEquals(PlayerCommand.SeekTo(65 * 60_000L), PlayerCommand.parse("seekto:1h5m"))
        assertEquals(PlayerCommand.SeekTo(750_000L), PlayerCommand.parse("seekto:12:30"))
        assertEquals(PlayerCommand.SeekTo(3_723_000L), PlayerCommand.parse("seekto:1:02:03"))
    }

    @Test
    fun tracksAndSpeed() {
        assertEquals(PlayerCommand.Subtitles("ar"), PlayerCommand.parse("subtitles:ar"))
        assertEquals(PlayerCommand.Subtitles("off"), PlayerCommand.parse("subtitles:off"))
        assertEquals(PlayerCommand.Audio("en"), PlayerCommand.parse("audio:en"))
        assertNull(PlayerCommand.parse("audio:off"))
        assertEquals(PlayerCommand.Speed(1.25f), PlayerCommand.parse("speed:1.25"))
        assertNull(PlayerCommand.parse("speed:9"))
        assertNull(PlayerCommand.parse("dance"))
        assertNull(PlayerCommand.parse(""))
    }
}

private class FakeNode(
    override val className: String = "android.widget.TextView",
    override val text: String? = null,
    override val contentDescription: String? = null,
    override val viewId: String? = null,
    override val clickable: Boolean = false,
    override val focusable: Boolean = false,
    override val editable: Boolean = false,
    override val scrollable: Boolean = false,
    override val visible: Boolean = true,
    override val left: Int = 0,
    override val top: Int = 0,
    override val right: Int = 100,
    override val bottom: Int = 50,
    val kids: List<FakeNode> = emptyList()
) : UiNode {
    override val childCount: Int get() = kids.size
    override fun child(index: Int): UiNode? = kids.getOrNull(index)
}

class PilotTreeTest {
    @Test
    fun serializesNumberedLinesWithFlagsAndBounds() {
        val root = FakeNode(
            className = "android.widget.FrameLayout",
            kids = listOf(
                FakeNode(className = "androidx.appcompat.widget.AppCompatButton", text = "Matches", clickable = true, focusable = true,
                    left = 10, top = 20, right = 310, bottom = 80),
                FakeNode(className = "android.widget.EditText", text = "", viewId = "com.x:id/search", editable = true, focusable = true),
                FakeNode(className = "android.widget.ListView", scrollable = true),
                FakeNode(text = "Barcelona vs Atletico")
            )
        )
        val r = PilotTree.serialize(root)
        assertEquals(4, r.lines.size)
        assertEquals("1|AppCompatButton|Matches|CF|10,20,310,80", r.lines[0])
        assertEquals("2|EditText|#search|FE|0,0,100,50", r.lines[1])
        assertEquals("3|ListView||S|0,0,100,50", r.lines[2])
        assertEquals("4|TextView|Barcelona vs Atletico|-|0,0,100,50", r.lines[3])
        assertEquals(listOf(0), r.entries[0].path)
        assertEquals(listOf(3), r.entries[3].path)
        assertFalse(r.truncated)
    }

    @Test
    fun skipsInvisibleSubtreesAndEmptyContainers() {
        val root = FakeNode(
            className = "android.view.ViewGroup",
            kids = listOf(
                FakeNode(visible = false, text = "hidden", kids = listOf(FakeNode(text = "child of hidden"))),
                FakeNode(className = "android.view.ViewGroup", kids = listOf(FakeNode(contentDescription = "Play", clickable = true))),
                FakeNode(text = "   ")
            )
        )
        val r = PilotTree.serialize(root)
        assertEquals(1, r.lines.size)
        assertEquals("1|TextView|Play|C|0,0,100,50", r.lines[0])
        assertEquals(listOf(1, 0), r.entries[0].path)
    }

    @Test
    fun trimsLongTextAndEscapesSeparators() {
        val long = "A".repeat(80)
        val r = PilotTree.serialize(FakeNode(kids = listOf(FakeNode(text = long), FakeNode(text = "a|b\nc"))))
        val label = r.entries[0].label
        assertEquals(40, label.length)
        assertTrue(label.endsWith("…"))
        assertEquals("a/b c", r.entries[1].label)
    }

    @Test
    fun capsAt120Lines() {
        val kids = (1..200).map { FakeNode(text = "item $it", clickable = true) }
        val r = PilotTree.serialize(FakeNode(className = "android.widget.LinearLayout", kids = kids))
        assertEquals(120, r.lines.size)
        assertTrue(r.truncated)
        assertTrue(r.lines.last().startsWith("120|"))
    }
}

class PilotActionTest {
    private fun p(json: String) = PilotAction.parse(JSONObject(json))

    @Test
    fun parsesAllActions() {
        assertEquals(PilotAction.Click(7), p("""{"action":"click","n":7}"""))
        assertEquals(PilotAction.Type(2, "barca"), p("""{"action":"type","n":2,"text":"barca"}"""))
        assertEquals(PilotAction.Key("dpad_down"), p("""{"action":"key","key":"dpad_down"}"""))
        assertEquals(PilotAction.Scroll(3, true), p("""{"action":"scroll","n":3,"dir":"down"}"""))
        assertEquals(PilotAction.Scroll(3, false), p("""{"action":"scroll","n":3,"dir":"up"}"""))
        assertEquals(PilotAction.Wait, p("""{"action":"wait"}"""))
        assertEquals(PilotAction.Done(true, "ok"), p("""{"action":"done","success":true,"message":"ok"}"""))
        assertEquals(PilotAction.Fail("no match"), p("""{"action":"fail","reason":"no match"}"""))
    }

    @Test
    fun rejectsInvalid() {
        assertNull(p("""{"action":"click"}"""))
        assertNull(p("""{"action":"key","key":"home"}"""))
        assertNull(p("""{"action":"explode"}"""))
    }
}

class ResultsParsingTest {
    private val now = ResultsClient.parseEspnDate("2026-11-30T12:00Z")!!

    private val schedule = """
    {"events":[
      {"date":"2026-11-22T20:00Z","name":"Barcelona at Getafe","league":{"shortName":"LaLiga"},
       "competitions":[{"status":{"type":{"completed":true,"state":"post"}},"competitors":[
         {"homeAway":"home","team":{"id":"2922","displayName":"Getafe"},"score":{"value":1.0,"displayValue":"1"}},
         {"homeAway":"away","team":{"id":"83","displayName":"Barcelona"},"score":{"value":3.0,"displayValue":"3"}}]}]},
      {"date":"2026-11-08T20:00Z","name":"Barcelona v Celta","league":{"shortName":"LaLiga"},
       "competitions":[{"status":{"type":{"completed":true}},"competitors":[
         {"homeAway":"home","team":{"id":"83","displayName":"Barcelona"},"score":"2"},
         {"homeAway":"away","team":{"id":"85","displayName":"Celta Vigo"},"score":"2"}]}]},
      {"date":"2026-10-25T20:00Z","name":"Real Madrid v Barcelona","league":{"shortName":"LaLiga"},
       "competitions":[{"status":{"type":{"completed":true}},"competitors":[
         {"homeAway":"home","team":{"id":"86","displayName":"Real Madrid"},"score":{"displayValue":"2"}},
         {"homeAway":"away","team":{"id":"83","displayName":"Barcelona"},"score":{"displayValue":"1"}}]}]},
      {"date":"2026-12-03T20:00Z","name":"Barcelona v Alaves",
       "competitions":[{"status":{"type":{"completed":false,"state":"pre"}},"competitors":[
         {"homeAway":"home","team":{"id":"83","displayName":"Barcelona"}},
         {"homeAway":"away","team":{"id":"87","displayName":"Alaves"}}]}]}
    ]}
    """.trimIndent()

    @Test
    fun resultsAreNewestFirstWithOutcomeForTheAskedTeam() {
        val r = ResultsClient.parseResults(schedule, "83", "Barcelona", now, 5)
        assertEquals(3, r.size)
        assertEquals("Getafe 1-3 Barcelona", r[0].scoreLine())
        assertEquals("W", r[0].outcome)
        assertEquals("D", r[1].outcome)
        assertEquals("L", r[2].outcome)
        assertEquals("LaLiga", r[0].competition)
    }

    @Test
    fun maxLimitsAndFutureMatchesAreIgnored() {
        assertEquals(2, ResultsClient.parseResults(schedule, "83", "Barcelona", now, 2).size)
        assertTrue(ResultsClient.parseResults("not json", "83", "Barcelona", now).isEmpty())
    }

    private val standingsJson = """
    {"name":"Spanish LaLiga","children":[{"name":"Spanish LaLiga","standings":{"entries":[
      {"team":{"displayName":"Real Madrid"},"stats":[
        {"name":"rank","value":2.0},{"name":"gamesPlayed","value":13.0},{"name":"wins","value":10.0},
        {"name":"ties","value":1.0},{"name":"losses","value":2.0},{"name":"pointDifferential","value":19.0},{"name":"points","value":31.0}]},
      {"team":{"displayName":"Barcelona"},"stats":[
        {"name":"rank","value":1.0},{"name":"gamesPlayed","value":13.0},{"name":"wins","value":11.0},
        {"name":"ties","value":1.0},{"name":"losses","value":1.0},{"name":"pointDifferential","value":"+25","displayValue":"+25"},{"name":"points","value":34.0}]}
    ]}}]}
    """.trimIndent()

    @Test
    fun standingsSortedByRank() {
        val s = ResultsClient.parseStandings(standingsJson)
        assertNotNull(s)
        assertEquals("Spanish LaLiga", s!!.name)
        assertEquals(listOf("Barcelona", "Real Madrid"), s.rows.map { it.team })
        assertEquals(34, s.rows[0].points)
        assertEquals(13, s.rows[0].played)
        assertEquals(11, s.rows[0].won)
        assertEquals(1, s.rows[0].drawn)
        assertEquals(1, s.rows[0].lost)
        assertEquals(19, s.rows[1].goalDiff)
    }

    @Test
    fun standingsWithoutChildrenAndBadInput() {
        val flat = """{"name":"X","standings":{"entries":[{"team":{"displayName":"A"},"stats":[{"name":"points","value":3}]}]}}"""
        val s = ResultsClient.parseStandings(flat)
        assertEquals(1, s!!.rows.size)
        assertEquals(1, s.rows[0].rank)
        assertNull(ResultsClient.parseStandings("{}"))
        assertNull(ResultsClient.parseStandings("garbage"))
    }

    @Test
    fun leagueNamesMapToEspnSlugs() {
        assertEquals("esp.1", ResultsClient.leagueSlug("La Liga"))
        assertEquals("esp.1", ResultsClient.leagueSlug("esp.1"))
        assertEquals("eng.1", ResultsClient.leagueSlug("Premier League"))
        assertEquals("uefa.champions", ResultsClient.leagueSlug("champions league"))
        assertEquals("eng.1", ResultsClient.leagueSlug("ترتيب الدوري الإنجليزي"))
        assertEquals("esp.1", ResultsClient.leagueSlug("الدوري الإسباني"))
        assertNull(ResultsClient.leagueSlug("cricket"))
        assertNull(ResultsClient.leagueSlug(""))
    }
}

class TeamSyncLogicTest {
    @Test
    fun onlyFutureMatchesWithinSevenDays() {
        val now = 1_000_000_000_000L
        val h = 3_600_000L
        assertTrue(TeamSync.inWindow(now + 5 * h, now))
        assertFalse(TeamSync.inWindow(now + 2 * 60_000L, now)) // reminder time already passed
        assertFalse(TeamSync.inWindow(now - h, now))
        assertFalse(TeamSync.inWindow(now + 8 * 24 * h, now))
        assertTrue(TeamSync.inWindow(now + 7 * 24 * h, now))
    }

    @Test
    fun reminderIdIsStableAndPositive() {
        val a = TeamSync.reminderId(1_800_000_000_000L, "Barcelona at Getafe")
        val b = TeamSync.reminderId(1_800_000_000_000L, "barcelona at getafe")
        assertEquals(a, b)
        assertTrue(a > 0 && a <= Int.MAX_VALUE)
        assertTrue(a != TeamSync.reminderId(1_800_000_600_000L, "Barcelona at Getafe"))
    }
}
