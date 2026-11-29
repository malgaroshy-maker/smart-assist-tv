package com.tv.smartassist

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tan

/**
 * Local prayer time computation (Egyptian General Authority of Survey: Fajr 19.5 deg, Isha 17.5 deg,
 * Shafi'i Asr), Tripoli by default. Same maths as the well-known PrayTimes.org algorithm.
 */
object PrayerTimes {
    const val TRIPOLI_LAT = 32.8872
    const val TRIPOLI_LON = 13.1913
    const val TRIPOLI_TZ = "Africa/Tripoli"
    const val FAJR_ANGLE = 19.5
    const val ISHA_ANGLE = 17.5

    /** Local hours (0..24) for each prayer. NaN if not computable. */
    data class Times(
        val fajr: Double, val sunrise: Double, val dhuhr: Double,
        val asr: Double, val maghrib: Double, val isha: Double
    ) {
        fun asList(): List<Pair<String, Double>> = listOf(
            "fajr" to fajr, "dhuhr" to dhuhr, "asr" to asr, "maghrib" to maghrib, "isha" to isha
        )
    }

    private fun rad(d: Double) = Math.toRadians(d)
    private fun deg(r: Double) = Math.toDegrees(r)
    private fun fix(a: Double, b: Double): Double {
        val r = a - b * floor(a / b)
        return if (r < 0) r + b else r
    }
    private fun fixAngle(a: Double) = fix(a, 360.0)
    private fun fixHour(a: Double) = fix(a, 24.0)

    private fun julian(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) { y -= 1; m += 12 }
        val a = floor(y / 100.0)
        val b = 2 - a + floor(a / 4.0)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + day + b - 1524.5
    }

    /** declination (deg) to equation of time (h) */
    private fun sunPosition(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fixAngle(357.529 + 0.98560028 * d)
        val q = fixAngle(280.459 + 0.98564736 * d)
        val l = fixAngle(q + 1.915 * sin(rad(g)) + 0.020 * sin(rad(2 * g)))
        val e = 23.439 - 0.00000036 * d
        val ra = fixHour(deg(atan2(cos(rad(e)) * sin(rad(l)), cos(rad(l)))) / 15.0)
        val eqt = q / 15.0 - ra
        val decl = deg(asin(sin(rad(e)) * sin(rad(l))))
        return decl to eqt
    }

    private fun angleTime(jd: Double, lat: Double, t: Double, angle: Double, ccw: Boolean): Double {
        val sp = sunPosition(jd + t)
        val decl = sp.first
        val noon = fixHour(12 - sp.second)
        val term = (-sin(rad(angle)) - sin(rad(lat)) * sin(rad(decl))) / (cos(rad(lat)) * cos(rad(decl)))
        if (term < -1 || term > 1) return Double.NaN
        val h = deg(acos(term)) / 15.0
        return noon + if (ccw) -h else h
    }

    private fun asrTime(jd: Double, lat: Double, t: Double, factor: Double): Double {
        val decl = sunPosition(jd + t).first
        val a = -deg(atan(1.0 / (factor + tan(rad(abs(lat - decl))))))
        return angleTime(jd, lat, t, a, false)
    }

    fun compute(
        year: Int, month: Int, day: Int,
        tzOffsetHours: Double,
        lat: Double = TRIPOLI_LAT, lon: Double = TRIPOLI_LON,
        fajrAngle: Double = FAJR_ANGLE, ishaAngle: Double = ISHA_ANGLE
    ): Times {
        val jd = julian(year, month, day) - lon / (15.0 * 24.0)
        fun t(h: Double) = h / 24.0
        val adjust = tzOffsetHours - lon / 15.0
        val dhuhr = fixHour(12 - sunPosition(jd + t(12.0)).second) + adjust
        val fajr = angleTime(jd, lat, t(5.0), fajrAngle, true) + adjust
        val sunrise = angleTime(jd, lat, t(6.0), 0.833, true) + adjust
        val asr = asrTime(jd, lat, t(13.0), 1.0) + adjust
        val sunset = angleTime(jd, lat, t(18.0), 0.833, false) + adjust
        val isha = angleTime(jd, lat, t(18.0), ishaAngle, false) + adjust
        return Times(fajr, sunrise, dhuhr, asr, sunset, isha)
    }

    fun forDate(cal: Calendar, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI_TZ)): Times {
        val c = Calendar.getInstance(tz).apply { timeInMillis = cal.timeInMillis }
        val off = tz.getOffset(c.timeInMillis) / 3_600_000.0
        return compute(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH), off)
    }

    fun format(h: Double): String {
        if (h.isNaN()) return "--:--"
        val total = Math.round(fixHour(h) * 60.0).toInt() % (24 * 60)
        return String.format(java.util.Locale.US, "%02d:%02d", total / 60, total % 60)
    }

    /** Epoch ms of the given local hour on the same day as [dayRef] in [tz]. */
    fun toEpoch(dayRef: Calendar, hour: Double, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI_TZ)): Long {
        val c = Calendar.getInstance(tz).apply { timeInMillis = dayRef.timeInMillis }
        c.set(Calendar.HOUR_OF_DAY, 0)
        c.set(Calendar.MINUTE, 0)
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis + Math.round(hour * 3_600_000.0)
    }

    /** Local hour-of-day (fractional) of an epoch time in [tz]. */
    fun hourOf(ms: Long, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI_TZ)): Double {
        val c = Calendar.getInstance(tz).apply { timeInMillis = ms }
        return c.get(Calendar.HOUR_OF_DAY) + c.get(Calendar.MINUTE) / 60.0
    }

    /** Next prayer after [nowMs]: (key, epoch ms). Rolls over to tomorrow's Fajr. */
    fun next(nowMs: Long, tz: TimeZone = TimeZone.getTimeZone(TRIPOLI_TZ)): Pair<String, Long> {
        val today = Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        val times = forDate(today, tz)
        for ((k, h) in times.asList()) {
            val ms = toEpoch(today, h, tz)
            if (ms > nowMs) return k to ms
        }
        val tomorrow = Calendar.getInstance(tz).apply { timeInMillis = nowMs; add(Calendar.DAY_OF_MONTH, 1) }
        val t2 = forDate(tomorrow, tz)
        return "fajr" to toEpoch(tomorrow, t2.fajr, tz)
    }
}
