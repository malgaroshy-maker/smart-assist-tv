package com.tv.smartassist

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Playback history (A3): position saved every 10 s, on pause and on exit for every movie and episode.
 * More than 90 % watched counts as finished. Persisted as JSON in filesDir/watch.json.
 */
object WatchStore {
    private const val FILE = "watch.json"
    private const val MAX_ENTRIES = 300
    const val FINISHED_FRACTION = 0.90

    data class Entry(
        val key: String,          // "m:<vodId>" or "e:<episodeId>"
        val kind: String,         // "movie" | "episode"
        val itemId: String,
        val title: String,
        val seriesId: String,
        val seriesName: String,
        val season: Int,
        val episode: Int,
        val ext: String,
        val poster: String,       // packed poster URL
        val positionMs: Long,
        val durationMs: Long,
        val updatedAt: Long,
        val finished: Boolean
    )

    private val lock = Any()
    private var map: LinkedHashMap<String, Entry>? = null

    fun isFinished(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs.toDouble() / durationMs.toDouble() >= FINISHED_FRACTION

    fun movieKey(id: String) = "m:$id"
    fun episodeKey(id: String) = "e:$id"

    private fun load(context: Context): LinkedHashMap<String, Entry> {
        map?.let { return it }
        val m = LinkedHashMap<String, Entry>()
        try {
            val f = File(context.filesDir, FILE)
            if (f.exists()) {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val e = Entry(
                        key = o.optString("k"), kind = o.optString("kind"), itemId = o.optString("id"),
                        title = o.optString("t"), seriesId = o.optString("sid"), seriesName = o.optString("sn"),
                        season = o.optInt("s"), episode = o.optInt("e"), ext = o.optString("x", "mp4"),
                        poster = o.optString("p"), positionMs = o.optLong("pos"), durationMs = o.optLong("dur"),
                        updatedAt = o.optLong("ts"), finished = o.optBoolean("fin")
                    )
                    if (e.key.isNotEmpty()) m[e.key] = e
                }
            }
        } catch (e: Exception) {
            Log.w("SmartAssistWatch", "load failed: ${e.message}")
        }
        map = m
        return m
    }

    private fun persist(context: Context, m: Map<String, Entry>) {
        try {
            val arr = JSONArray()
            for (e in m.values) {
                arr.put(JSONObject().apply {
                    put("k", e.key); put("kind", e.kind); put("id", e.itemId); put("t", e.title)
                    put("sid", e.seriesId); put("sn", e.seriesName); put("s", e.season); put("e", e.episode)
                    put("x", e.ext); put("p", e.poster); put("pos", e.positionMs); put("dur", e.durationMs)
                    put("ts", e.updatedAt); put("fin", e.finished)
                })
            }
            File(context.filesDir, FILE).writeText(arr.toString())
        } catch (e: Exception) {
            Log.w("SmartAssistWatch", "save failed: ${e.message}")
        }
    }

    fun get(context: Context, key: String): Entry? = synchronized(lock) { load(context)[key] }

    fun watchPos(context: Context, episodeId: String): EpisodePicker.WatchPos? =
        get(context, episodeKey(episodeId))?.let { EpisodePicker.WatchPos(it.positionMs, it.finished) }

    /** Creates the record at playback start (position kept if one already exists). */
    fun touch(context: Context, template: Entry) {
        synchronized(lock) {
            val m = load(context)
            val old = m[template.key]
            val merged = if (old != null) old.copy(updatedAt = System.currentTimeMillis(), title = template.title,
                poster = template.poster.ifEmpty { old.poster }) else template
            m.remove(template.key)
            m[template.key] = merged
            trim(m)
            persist(context, m)
        }
    }

    fun savePosition(context: Context, key: String, positionMs: Long, durationMs: Long) {
        synchronized(lock) {
            val m = load(context)
            val old = m[key] ?: return
            val dur = if (durationMs > 0) durationMs else old.durationMs
            val fin = isFinished(positionMs, dur)
            m.remove(key)
            m[key] = old.copy(positionMs = if (fin) 0L else positionMs, durationMs = dur,
                updatedAt = System.currentTimeMillis(), finished = fin)
            persist(context, m)
        }
    }

    private fun trim(m: LinkedHashMap<String, Entry>) {
        while (m.size > MAX_ENTRIES) {
            val k = m.entries.firstOrNull { it.value.finished }?.key ?: m.keys.first()
            m.remove(k)
        }
    }

    /** Most recent episode record of a series. */
    fun lastForSeries(context: Context, seriesId: String): Entry? = synchronized(lock) {
        load(context).values.filter { it.kind == "episode" && it.seriesId == seriesId }.maxByOrNull { it.updatedAt }
    }

    fun lastEpisode(context: Context): Entry? = synchronized(lock) {
        load(context).values.filter { it.kind == "episode" }.maxByOrNull { it.updatedAt }
    }

    /** Continue Watching: newest unfinished movie or latest unfinished episode per series. */
    fun recentUnfinished(context: Context, limit: Int = 5): List<Entry> = synchronized(lock) {
        val all = load(context).values.sortedByDescending { it.updatedAt }
        val seenSeries = HashSet<String>()
        val out = ArrayList<Entry>()
        for (e in all) {
            if (e.finished || e.positionMs < EpisodePicker.MIN_RESUME_MS) continue
            if (e.kind == "episode" && !seenSeries.add(e.seriesId)) continue
            out.add(e)
            if (out.size >= limit) break
        }
        out
    }
}
