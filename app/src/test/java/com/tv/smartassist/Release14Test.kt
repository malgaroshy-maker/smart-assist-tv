package com.tv.smartassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class BidiTextTest {
    @Test
    fun episodeSubtitleIsIsolatedAndShortInArabic() {
        val s = BidiText.episode(2, 1, "29:22", arabic = true)
        // season 2 episode 1 -> "م2 ح1 • 29:22", each token in its own isolate so digits cannot jump around
        assertEquals("⁨م2⁩ ⁨ح1⁩ • ⁨29:22⁩", s)
        assertFalse(s.contains("م02"))
        assertFalse(s.contains("ح01"))
    }

    @Test
    fun englishEpisodeNeedsNoIsolates() {
        assertEquals("S2 E1 • 29:22", BidiText.episode(2, 1, "29:22", arabic = false))
    }

    @Test
    fun isolateWrapsOnlyNonEmpty() {
        assertEquals("", BidiText.isolate(""))
        assertEquals("⁨Barcelona⁩", BidiText.isolate("Barcelona"))
    }
}

class MatchTitleTest {
    @Test
    fun splitsCommonSeparators() {
        val a = MatchTitle.split("Barcelona v Getafe")!!
        assertEquals("Barcelona", a.home); assertEquals("Getafe", a.away)
        val b = MatchTitle.split("برشلونة - خيتافي")!!
        assertEquals("برشلونة", b.home); assertEquals("خيتافي", b.away)
        val c = MatchTitle.split("Real Madrid vs. Sevilla")!!
        assertEquals("Sevilla", c.away)
    }

    @Test
    fun leaguePrefixIsSplitOff() {
        val s = MatchTitle.split("La Liga: Barcelona v Getafe")!!
        assertEquals("La Liga", s.league)
        assertEquals("Barcelona", s.home)
    }

    @Test
    fun nonMatchTitleIsNull() {
        assertNull(MatchTitle.split("Morning News"))
        assertNull(MatchTitle.split("Spider-Man"))
    }
}

class MatchTimeTest {
    private val tz = TimeZone.getTimeZone("Africa/Tripoli")
    private fun at(h: Int, m: Int): Long = Calendar.getInstance(tz).apply {
        set(2026, Calendar.DECEMBER, 2, h, m, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Test
    fun parsesPlainArabicAndEnglishClockText() {
        val now = at(12, 0)
        assertEquals(at(21, 0), MatchTime.parse("21:00", now, tz))
        assertEquals(at(14, 30), MatchTime.parse("2:30 م", now, tz))
        assertEquals(at(14, 30), MatchTime.parse("2:30 PM", now, tz))
        assertEquals(at(0, 15) + 24 * 3_600_000L, MatchTime.parse("12:15 ص", now, tz)) // more than 10 h ago -> tomorrow
        assertEquals(0L, MatchTime.parse("soon", now, tz))
    }

    @Test
    fun clockFormatsInTripoliTime() {
        assertEquals("21:00", MatchTime.clock(at(21, 0), tz))
    }
}

class MatchMergeTest {
    private val h = 3_600_000L
    private val t0 = 1_800_000_000_000L

    private fun raw(src: String, home: String, away: String, start: Long, live: Boolean = false, ch: String = "") =
        RawMatch(src, home, away, "", start, live, channelId = ch, channelName = if (ch.isNotEmpty()) "beIN Sports $ch" else "")

    @Test
    fun sameTwoTeamsWithinThreeHoursBecomeOneCardWithAllSources() {
        val merged = MatchMerge.merge(
            listOf(
                raw(PilotSafety.OSCAR, "Barcelona", "Getafe", t0 + 1 * h),
                raw(SourceRank.WIZZI, "Barcelona", "Getafe", t0, ch = "1"),
                raw(PilotSafety.AYA, "Getafe", "Barcelona", t0 + 2 * h) // reversed order, 2 h later: still the same match
            )
        )
        assertEquals(1, merged.size)
        val m = merged.single()
        assertEquals(listOf(SourceRank.WIZZI, PilotSafety.AYA, PilotSafety.OSCAR), m.sources.map { it.source })
        assertEquals(t0, m.startMs)
    }

    @Test
    fun arabicAndEnglishNamesOfAKnownTeamMatch() {
        val merged = MatchMerge.merge(
            listOf(
                raw(SourceRank.WIZZI, "Barcelona", "Real Madrid", t0, ch = "1"),
                raw(PilotSafety.AYA, "برشلونة", "ريال مدريد", t0 + h)
            )
        )
        assertEquals(1, merged.size)
        assertEquals(2, merged.single().sources.size)
    }

    @Test
    fun sameTeamsMoreThanThreeHoursApartStaySeparate() {
        val merged = MatchMerge.merge(
            listOf(raw(SourceRank.WIZZI, "Barcelona", "Getafe", t0, ch = "1"), raw(PilotSafety.AYA, "Barcelona", "Getafe", t0 + 4 * h))
        )
        assertEquals(2, merged.size)
    }

    @Test
    fun differentTeamsStaySeparateAndSourceAppearsOncePerCard() {
        val merged = MatchMerge.merge(
            listOf(
                raw(SourceRank.WIZZI, "Barcelona", "Getafe", t0, ch = "1"),
                raw(SourceRank.WIZZI, "Barcelona", "Getafe", t0 + h, ch = "2"),
                raw(SourceRank.WIZZI, "Liverpool", "Chelsea", t0)
            )
        )
        assertEquals(2, merged.size)
        assertEquals(1, merged.first { it.home == "Barcelona" }.sources.size)
    }

    @Test
    fun liveMatchesComeFirstThenByTime() {
        val merged = MatchMerge.merge(
            listOf(
                raw(SourceRank.WIZZI, "A Team", "B Team", t0 + 5 * h),
                raw(SourceRank.WIZZI, "C Team", "D Team", t0 + 1 * h),
                raw(PilotSafety.AYA, "E Team", "F Team", t0 + 9 * h, live = true)
            )
        )
        assertEquals(listOf("E Team", "C Team", "A Team"), merged.map { it.home })
        assertTrue(merged.first().live)
    }

    @Test
    fun unknownKickoffMergesWithKnownOne() {
        val merged = MatchMerge.merge(listOf(raw(SourceRank.WIZZI, "Barcelona", "Getafe", t0), raw(PilotSafety.OSCAR, "Barcelona", "Getafe", 0L)))
        assertEquals(1, merged.size)
    }
}

class HeroPickTest {
    private fun m(home: String, away: String, live: Boolean, wizzi: String = "") =
        MergedMatch(home, away, "", 0L, live, listOf(RawMatch(if (wizzi.isEmpty()) PilotSafety.AYA else SourceRank.WIZZI, home, away, live = live, channelName = wizzi)))

    @Test
    fun priorityIsTeamLiveThenBigLiveThenUnfinishedThenNewFilm() {
        assertEquals(HeroKind.TEAM_LIVE, HeroPick.pick("t", "b", "u", "f")!!.kind)
        assertEquals(HeroKind.BIG_LIVE, HeroPick.pick(null, "b", "u", "f")!!.kind)
        assertEquals(HeroKind.UNFINISHED, HeroPick.pick(null, null, "u", "f")!!.kind)
        assertEquals(HeroKind.NEW_FILM, HeroPick.pick(null, null, null, "f")!!.kind)
        assertNull(HeroPick.pick<String>(null, null, null, null))
    }

    @Test
    fun liveMatchOfMyTeamBeatsABigLiveMatch() {
        val list = listOf(m("Liverpool", "Chelsea", true, "beIN Sports 2"), m("Barcelona", "Getafe", true, "AD Sports"))
        val (mine, big) = HeroPick.liveMatches(list, listOf("Barcelona"))
        assertEquals("Barcelona", mine!!.home)
        assertEquals("Liverpool", big!!.home) // beIN first
    }

    @Test
    fun notLiveMatchesNeverBecomeHero() {
        val (mine, big) = HeroPick.liveMatches(listOf(m("Barcelona", "Getafe", false, "beIN Sports 1")), listOf("Barcelona"))
        assertNull(mine)
        assertNull(big)
    }

    @Test
    fun appOnlyLiveMatchOfMyTeamStillCounts() {
        val (mine, _) = HeroPick.liveMatches(listOf(m("Getafe", "Barcelona", true)), listOf("Barcelona"))
        assertNotNull(mine)
    }
}

class DumpsysAudioTest {
    private val sample = """
        Audio Playback activity:
          players:
            AudioPlaybackConfiguration piid:11 deviceIds:[2] type:android.media.AudioTrack u/pid:10083/2512 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MOVIE flags=0x0 tags= bundle=null session:41
            AudioPlaybackConfiguration piid:12 deviceIds:[2] type:android.media.AudioTrack u/pid:10083/2512 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MUSIC flags=0x0
            AudioPlaybackConfiguration piid:13 deviceIds:[2] type:android.media.MediaPlayer u/pid:10120/3001 state:paused attr:AudioAttributes: usage=USAGE_MEDIA
            AudioPlaybackConfiguration piid:14 deviceIds:[2] type:android.media.AudioTrack u/pid:10150/4001 state:stopped attr:AudioAttributes: usage=USAGE_GAME
            AudioPlaybackConfiguration piid:15 deviceIds:[2] type:android.media.AudioTrack u/pid:1041/700 state:started attr:AudioAttributes: usage=USAGE_ASSISTANT
            AudioPlaybackConfiguration piid:16 deviceIds:[2] type:android.media.AudioTrack u/pid:10201/5002 state:idle
          other line without a player
    """.trimIndent()

    @Test
    fun parsesEveryPlayerLine() {
        val players = DumpsysAudio.parse(sample)
        assertEquals(6, players.size)
        assertEquals(10083, players[0].uid)
        assertEquals(2512, players[0].pid)
        assertEquals("paused", players[2].state)
    }

    @Test
    fun onlyStartedPlayersCountAndUidsAreDistinct() {
        assertEquals(listOf(10083, 1041), DumpsysAudio.startedUids(sample))
    }

    @Test
    fun systemUidsAreBelowTheFirstAppUid() {
        assertTrue(1041 < DumpsysAudio.FIRST_APP_UID)
        assertEquals(listOf(10083), DumpsysAudio.startedUids(sample).filter { it >= DumpsysAudio.FIRST_APP_UID })
    }

    @Test
    fun emptyOrUnrelatedTextGivesNothing() {
        assertTrue(DumpsysAudio.startedUids("").isEmpty())
        assertTrue(DumpsysAudio.startedUids("nothing to see here").isEmpty())
    }
}

class StopRulesTest {
    private val own = "com.tv.smartassist"

    @Test
    fun protectedPackagesAreNeverStopped() {
        for (p in listOf(StopRules.KEYMAPPER, StopRules.MATVT, StopRules.LAUNCHER, own)) {
            assertTrue(p, StopRules.isProtected(p, own, isSystemApp = false, imePackage = null))
        }
        assertTrue(StopRules.isProtected("com.vendor.tv", own, isSystemApp = true, imePackage = null))
        assertTrue(StopRules.isProtected("com.google.android.youtube.tv", own, false, null))
        assertTrue(StopRules.isProtected("com.android.vending", own, false, null))
        assertTrue(StopRules.isProtected("com.some.keyboard", own, false, imePackage = "com.some.keyboard"))
        assertFalse(StopRules.isProtected(PilotSafety.DRAMA, own, false, "com.some.keyboard"))
    }

    @Test
    fun smartTubeIsExemptFromAutoStopButNotFromTheVoiceCommand() {
        assertFalse(StopRules.canAutoStop(StopRules.SMARTTUBE, own, false, null))
        for (p in listOf(StopRules.SMARTTUBE, StopRules.VLC)) {
            assertFalse(StopRules.isProtected(p, own, false, null)) // "stop everything" may close them
        }
        assertTrue(StopRules.canAutoStop(PilotSafety.DRAMA, own, false, null))
        assertTrue(StopRules.canAutoStop(StopRules.VLC, own, false, null))
    }

    @Test
    fun vlcIsAutoStoppedOnlyWhenSilent() {
        assertTrue(StopRules.shouldStopAtDue(StopRules.VLC, playingSound = false))
        assertFalse(StopRules.shouldStopAtDue(StopRules.VLC, playingSound = true))
    }

    @Test
    fun dueTimerStopsPlayingOrKnownStreamingApps() {
        assertTrue(StopRules.shouldStopAtDue("com.some.player", playingSound = true))
        assertTrue(StopRules.shouldStopAtDue(PilotSafety.DRAMA, playingSound = false))
        assertFalse(StopRules.shouldStopAtDue("com.some.notes", playingSound = false))
    }

    @Test
    fun homeLikeScreens() {
        assertTrue(StopRules.isHomeLike(StopRules.LAUNCHER, null))
        assertTrue(StopRules.isHomeLike("com.google.android.backdrop", null))
        assertTrue(StopRules.isHomeLike("com.x.screensaver", "com.x.DreamActivity"))
        assertFalse(StopRules.isHomeLike(PilotSafety.DRAMA, "MainActivity"))
    }

    @Test
    fun onlyWellFormedPackageNamesReachTheShell() {
        assertTrue(StopRules.isValidPackage("com.sneig.livedrama"))
        assertFalse(StopRules.isValidPackage("com.a; rm -rf /"))
        assertFalse(StopRules.isValidPackage("noDots"))
        assertFalse(StopRules.isValidPackage(""))
    }
}

class LongPressTest {
    @Test
    fun shortPressNeverFires() {
        val t = LongPressTracker()
        assertFalse(t.onDown(1000, 1000, 0, false))
        assertFalse(t.onTimer(1300))
        t.onUp()
        assertFalse(t.isDown)
    }

    @Test
    fun heldPastEightHundredMsFiresOnceViaRepeats() {
        val t = LongPressTracker()
        assertFalse(t.onDown(1000, 1000, 0, false))
        assertFalse(t.onDown(1000, 1500, 1, true))  // the system's own long-press at 500 ms is too early
        assertFalse(t.onDown(1000, 1750, 4, true))
        assertTrue(t.onDown(1000, 1800, 6, true))   // 800 ms
        assertFalse(t.onDown(1000, 1850, 7, true))  // only once per press
    }

    @Test
    fun timerPathFiresWhenNoRepeatsArrive() {
        val t = LongPressTracker()
        t.onDown(5000, 5000, 0, false)
        assertFalse(t.onTimer(5799))
        assertTrue(t.onTimer(5800))
        assertFalse(t.onTimer(6500))
    }

    @Test
    fun injectedLongPressFiresAtOnce() {
        // adb shell input keyevent --longpress KEYCODE_BACK: DOWN, then DOWN(repeat=1, FLAG_LONG_PRESS) with the same time
        val t = LongPressTracker()
        assertFalse(t.onDown(9000, 9000, 0, false))
        assertTrue(t.onDown(9000, 9000, 1, true))
    }

    @Test
    fun nextPressStartsFresh() {
        val t = LongPressTracker()
        t.onDown(1000, 1000, 0, false)
        assertTrue(t.onDown(1000, 1900, 8, true))
        t.onUp()
        assertFalse(t.onDown(4000, 4000, 0, false))
        assertTrue(t.onTimer(4900))
    }

    @Test
    fun shouldFireRule() {
        assertFalse(LongPressTracker.shouldFire(799, 5, true))
        assertTrue(LongPressTracker.shouldFire(800, 0, false))
        assertTrue(LongPressTracker.shouldFire(0, 1, true))
        assertFalse(LongPressTracker.shouldFire(0, 1, false))
    }
}

class AutoStopTimerTest {
    @Test
    fun appBecomesDueThirtySecondsAfterHome() {
        val t = AutoStopTracker()
        t.onApp(PilotSafety.DRAMA)
        t.onHome(1_000)
        assertEquals(31_000L, t.nextDueAt())
        assertTrue(t.due(30_999).isEmpty())
        assertEquals(listOf(PilotSafety.DRAMA), t.due(31_000))
        assertTrue(t.due(99_000).isEmpty()) // handed out once
    }

    @Test
    fun comingBackCancelsThePendingStop() {
        val t = AutoStopTracker()
        t.onApp(PilotSafety.AYA)
        t.onHome(0)
        t.onApp(PilotSafety.AYA) // user reopened it within 30 s
        assertTrue(t.due(60_000).isEmpty())
    }

    @Test
    fun everyAppSeenSinceTheLastHomeIsPending() {
        val t = AutoStopTracker()
        t.onApp(PilotSafety.AYA)
        t.onApp("com.wiz.videoplayer") // AYA handed the stream to a companion player
        t.onHome(10_000)
        assertEquals(setOf(PilotSafety.AYA, "com.wiz.videoplayer"), t.due(40_000).toSet())
    }

    @Test
    fun homeWithoutAnyAppSchedulesNothing() {
        val t = AutoStopTracker()
        t.onHome(0)
        assertNull(t.nextDueAt())
        t.onApp("x.y.z"); t.onHome(5); t.cancelAll()
        assertTrue(t.due(1_000_000).isEmpty())
    }

    @Test
    fun secondHomeDoesNotPushTheDeadline() {
        val t = AutoStopTracker()
        t.onApp(PilotSafety.OSCAR)
        t.onHome(0)
        t.onHome(20_000)
        assertEquals(30_000L, t.nextDueAt())
    }
}

class FallbackPickTest {
    private fun c(src: String, score: Double = 8.0, down: Boolean = false, live: Boolean = false) =
        SourceRank.Candidate(src, "Barcelona - Getafe", score, down, live)

    @Test
    fun failedSourceAndDownSourcesAreDropped() {
        val picks = FallbackPick.select(
            listOf(c(PilotSafety.DRAMA), c(SourceRank.WIZZI), c(PilotSafety.AYA, down = true), c(PilotSafety.OSCAR)),
            failedSource = PilotSafety.DRAMA
        )
        assertEquals(listOf(SourceRank.WIZZI, PilotSafety.OSCAR), picks.map { it.source })
    }

    @Test
    fun liveFirstThenPriorityAndAtMostThree() {
        val picks = FallbackPick.select(
            listOf(c(SourceRank.WIZZI), c(PilotSafety.AYA, live = true), c(PilotSafety.DRAMA), c(PilotSafety.OSCAR)),
            failedSource = "other.app"
        )
        assertEquals(3, picks.size)
        assertEquals(PilotSafety.AYA, picks.first().source)
    }

    @Test
    fun nothingLeftGivesAnEmptyListSoTheOldMessageStays() {
        assertTrue(FallbackPick.select(listOf(c(PilotSafety.DRAMA)), PilotSafety.DRAMA).isEmpty())
        assertTrue(FallbackPick.select(emptyList(), PilotSafety.DRAMA).isEmpty())
    }
}

class PickerHubTest {
    @Test
    fun tokenIsOneShotAndExpires() {
        val items = listOf(PickerItem("a") { TvActionExecutor.ExecutionResult(true, "ok") })
        val token = PickerHub.put("t", items, "", "ar", now = 1_000L)
        assertNotNull(PickerHub.take(token, now = 2_000L))
        assertNull(PickerHub.take(token, now = 2_000L))
        val old = PickerHub.put("t", items, "", "ar", now = 0L)
        assertNull(PickerHub.take(old, now = 10 * 60_000L))
    }
}
