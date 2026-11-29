package com.tv.smartassist

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/** Open-Meteo weather (no API key). Default city Tripoli; other cities resolved via Open-Meteo geocoding. */
object WeatherClient {
    data class Day(val code: Int, val max: Double, val min: Double, val rainPct: Int)
    data class Forecast(
        val city: String, val nowTemp: Double, val nowCode: Int, val today: Day, val tomorrow: Day
    )

    suspend fun fetch(context: Context, cityQuery: String): Forecast? = withContext(Dispatchers.IO) {
        try {
            var lat = PrayerTimes.TRIPOLI_LAT
            var lon = PrayerTimes.TRIPOLI_LON
            var city = Lang.str(context, R.string.city_tripoli)
            var tz = PrayerTimes.TRIPOLI_TZ
            val q = cityQuery.trim()
            if (q.isNotEmpty() && !q.equals("tripoli", true) && q != "طرابلس") {
                val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&name=" +
                    URLEncoder.encode(q, "UTF-8")
                val geo = getJson(geoUrl) ?: return@withContext null
                val r = geo.optJSONArray("results")?.optJSONObject(0) ?: return@withContext null
                lat = r.optDouble("latitude")
                lon = r.optDouble("longitude")
                city = r.optString("name", q)
                tz = r.optString("timezone", "auto").ifEmpty { "auto" }
            }
            val url = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,weather_code" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&forecast_days=2&timezone=" + URLEncoder.encode(tz, "UTF-8")
            val root = getJson(url) ?: return@withContext null
            val cur = root.optJSONObject("current") ?: return@withContext null
            val daily = root.optJSONObject("daily") ?: return@withContext null
            fun day(i: Int) = Day(
                daily.optJSONArray("weather_code")?.optInt(i) ?: 0,
                daily.optJSONArray("temperature_2m_max")?.optDouble(i) ?: 0.0,
                daily.optJSONArray("temperature_2m_min")?.optDouble(i) ?: 0.0,
                daily.optJSONArray("precipitation_probability_max")?.optInt(i) ?: 0
            )
            Forecast(city, cur.optDouble("temperature_2m"), cur.optInt("weather_code"), day(0), day(1))
        } catch (_: Exception) {
            null
        }
    }

    private fun getJson(url: String): JSONObject? {
        val req = Request.Builder().url(url).get().build()
        return XtreamClient.sharedHttpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else JSONObject(resp.body?.string().orEmpty())
        }
    }

    fun describe(context: Context, code: Int): String = Lang.str(
        context,
        when (code) {
            0 -> R.string.wx_clear
            1, 2 -> R.string.wx_partly
            3 -> R.string.wx_cloudy
            45, 48 -> R.string.wx_fog
            51, 53, 55, 56, 57 -> R.string.wx_drizzle
            61, 63, 65, 66, 67 -> R.string.wx_rain
            71, 73, 75, 77, 85, 86 -> R.string.wx_snow
            80, 81, 82 -> R.string.wx_showers
            95, 96, 99 -> R.string.wx_thunder
            else -> R.string.wx_cloudy
        }
    )

    /** Spoken summary for [param] = today | tomorrow | rain (with optional "tomorrow" suffix). */
    fun spoken(context: Context, f: Forecast, param: String): Pair<String, String> {
        val p = param.lowercase(Locale.US)
        val tomorrow = p.contains("tomorrow")
        val d = if (tomorrow) f.tomorrow else f.today
        val whenTxt = Lang.str(context, if (tomorrow) R.string.when_tomorrow else R.string.when_today)
        val desc = describe(context, d.code)
        val title = Lang.str(context, R.string.weather_title, f.city, whenTxt)
        val rainOnly = p.contains("rain")
        val body = if (rainOnly) {
            Lang.str(context, R.string.weather_rain_chance, f.city, whenTxt, d.rainPct)
        } else if (!tomorrow) {
            Lang.str(
                context, R.string.weather_today, f.city, desc, Math.round(f.nowTemp).toInt(),
                Math.round(d.min).toInt(), Math.round(d.max).toInt(), d.rainPct
            )
        } else {
            Lang.str(
                context, R.string.weather_tomorrow, f.city, desc,
                Math.round(d.min).toInt(), Math.round(d.max).toInt(), d.rainPct
            )
        }
        return title to body
    }
}
