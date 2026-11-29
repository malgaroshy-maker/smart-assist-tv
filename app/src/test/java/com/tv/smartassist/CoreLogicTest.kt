package com.tv.smartassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class TextNormTest {
    @Test
    fun arabicLettersAndDigitsAreNormalized() {
        assertEquals("ا", TextNorm.normalize("أ"))
        assertEquals("mbc 3", TextNorm.normalize("MBC3"))
        assertEquals("12", TextNorm.normalize("١٢"))
    }

    @Test
    fun aliasExpansionMapsArabicChannelNames() {
        assertEquals("bein sports 1", TextNorm.normalize("بي ان سبورت 1"))
        assertEquals("barcelona", TextNorm.normalize("برشلونة"))
    }

    @Test
    fun stripYearAndExtractYear() {
        assertEquals("Wednesday", TextNorm.stripYear("Wednesday (2022)"))
        assertEquals("2024", TextNorm.extractYear("ramadan 2024"))
    }

    @Test
    fun scoreExactBeatsPartialAndNumbersMustMatch() {
        val q = TextNorm.prepare("bein sports 1")
        val exact = TextNorm.scorePrepared(q, TextNorm.prepare("beIN Sports 1", expandAliases = false))
        val other = TextNorm.scorePrepared(q, TextNorm.prepare("beIN Sports 2", expandAliases = false))
        assertTrue(exact > 90.0)
        assertEquals(0.0, other, 0.0)
    }

    @Test
    fun semanticPickDetection() {
        assertTrue(TextNorm.needsSemanticPick("a thriller with tom cruise"))
        assertFalse(TextNorm.needsSemanticPick("inception"))
    }
}

class EpisodePickerTest {
    private val eps = listOf(
        EpisodePicker.Ep("a1", 1, 1), EpisodePicker.Ep("a2", 1, 2), EpisodePicker.Ep("a3", 1, 3),
        EpisodePicker.Ep("b1", 2, 1), EpisodePicker.Ep("b2", 2, 2)
    )

    private fun pick(
        last: String?, season: Int? = null, ep: Int? = null, next: Boolean = false, latest: Boolean = false,
        w: Map<String, EpisodePicker.WatchPos> = emptyMap()
    ) = EpisodePicker.pick(eps, last, season, ep, next, latest) { w[it] }

    @Test
    fun noHistoryStartsAtFirstEpisode() {
        assertEquals("a1", pick(null).ep.id)
    }

    @Test
    fun unfinishedEpisodeResumesAtSavedPosition() {
        val r = pick("a2", w = mapOf("a2" to EpisodePicker.WatchPos(600_000, false)))
        assertEquals("a2", r.ep.id)
        assertEquals(600_000L, r.resumeMs)
    }

    @Test
    fun finishedEpisodeMovesToNext() {
        val r = pick("a3", w = mapOf("a3" to EpisodePicker.WatchPos(2_400_000, true)))
        assertEquals("b1", r.ep.id)
        assertEquals(0L, r.resumeMs)
    }

    @Test
    fun finishedLastEpisodeStaysOnLast() {
        val r = pick("b2", w = mapOf("b2" to EpisodePicker.WatchPos(2_400_000, true)))
        assertEquals("b2", r.ep.id)
    }

    @Test
    fun nextSkipsAhead() {
        assertEquals("a3", pick("a2", next = true).ep.id)
    }

    @Test
    fun latestIsNewestEpisodeOfLastSeason() {
        assertEquals("b2", pick("a1", latest = true).ep.id)
    }

    @Test
    fun explicitSeasonEpisode() {
        assertEquals("b1", pick("a1", season = 2, ep = 1).ep.id)
        assertEquals("a3", pick("b1", ep = 3, season = 1).ep.id)
    }

    @Test
    fun tinyPositionDoesNotResume() {
        val r = pick("a1", w = mapOf("a1" to EpisodePicker.WatchPos(4_000, false)))
        assertEquals(0L, r.resumeMs)
    }
}

class PrayerTimesTest {
    @Test
    fun tripoliDhuhrIsAroundMidday() {
        val tz = TimeZone.getTimeZone("Africa/Tripoli")
        for (month in listOf(1, 3, 6, 9, 12)) {
            val cal = Calendar.getInstance(tz).apply { set(2026, month - 1, 15, 10, 0, 0) }
            val t = PrayerTimes.forDate(cal, tz)
            assertTrue("dhuhr ${t.dhuhr} m=$month", t.dhuhr in 12.0..13.5)
            assertTrue(t.fajr < t.sunrise && t.sunrise < t.dhuhr && t.dhuhr < t.asr)
            assertTrue(t.asr < t.maghrib && t.maghrib < t.isha)
        }
    }

    @Test
    fun summerMaghribIsLaterThanWinter() {
        val tz = TimeZone.getTimeZone("Africa/Tripoli")
        val jun = PrayerTimes.forDate(Calendar.getInstance(tz).apply { set(2026, 5, 21, 10, 0, 0) }, tz)
        val dec = PrayerTimes.forDate(Calendar.getInstance(tz).apply { set(2026, 11, 21, 10, 0, 0) }, tz)
        assertTrue(jun.maghrib > dec.maghrib + 2.0)
    }

    @Test
    fun nextPrayerIsAfterNow() {
        val tz = TimeZone.getTimeZone("Africa/Tripoli")
        val now = Calendar.getInstance(tz).apply { set(2026, 10, 29, 23, 50, 0) }.timeInMillis
        val (name, at) = PrayerTimes.next(now, tz)
        assertEquals("fajr", name)
        assertTrue(at > now)
    }

    @Test
    fun formatHours() {
        assertEquals("12:30", PrayerTimes.format(12.5))
        assertEquals("00:00", PrayerTimes.format(24.0))
    }
}

class RedactTest {
    @Test
    fun streamPathCredentialsAreHidden() {
        val u = "http://wizzitv.ly/live/myuser/s3cret/1234.ts"
        val r = Redact.url(u)
        assertEquals("http://wizzitv.ly/live/***/***/1234.ts", r)
        assertFalse(r.contains("s3cret"))
    }

    @Test
    fun movieAndSeriesPaths() {
        assertEquals("http://h/movie/***/***/9.mp4", Redact.url("http://h/movie/u/p/9.mp4"))
        assertEquals("http://h/series/***/***/9.mkv", Redact.url("http://h/series/u/p/9.mkv"))
    }

    @Test
    fun queryValuesAreHidden() {
        val r = Redact.url("http://h/player_api.php?username=bob&password=hunter2&action=get_series")
        assertEquals("http://h/player_api.php?username=***&password=***&action=get_series", r)
    }

    @Test
    fun embeddedInSentenceAndNull() {
        val r = Redact.text("Unable to resolve host http://h/live/a/b/1.ts: timeout")
        assertFalse(r.contains("/a/b/"))
        assertEquals("", Redact.url(null))
    }
}

class PostersTest {
    @Test
    fun packUnpackRoundTrip() {
        for (u in listOf("https://image.tmdb.org/t/p/w500/abc.jpg", "http://x.y/z.png", "https://a.b/c")) {
            assertEquals(u, Posters.unpack(Posters.pack(u)))
        }
        assertEquals("", Posters.pack("null"))
    }
}
