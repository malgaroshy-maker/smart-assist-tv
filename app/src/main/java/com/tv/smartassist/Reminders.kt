package com.tv.smartassist

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * AlarmManager-backed match reminders, sleep timer and optional prayer banners (B3 / B7).
 * Reminders are persisted as JSON in filesDir/reminders.json and re-armed on BOOT_COMPLETED.
 */
object Reminders {
    const val ACTION_REMINDER = "com.tv.smartassist.alarm.REMINDER"
    const val ACTION_SLEEP_WARN = "com.tv.smartassist.alarm.SLEEP_WARN"
    const val ACTION_SLEEP_FIRE = "com.tv.smartassist.alarm.SLEEP_FIRE"
    const val ACTION_PRAYER = "com.tv.smartassist.alarm.PRAYER"

    const val EXTRA_ID = "rem_id"
    const val EXTRA_PRAYER_KEY = "prayer_key"
    const val EXTRA_PRAYER_AT = "prayer_at"

    private const val FILE = "reminders.json"
    private const val TAG = "SmartAssistRemind"
    private const val RC_SLEEP_WARN = 9001
    private const val RC_SLEEP_FIRE = 9002
    private const val RC_PRAYER = 9003
    private const val PREFS = "smart_assist_timers"
    private const val KEY_SLEEP_AT = "sleep_at"
    private val lock = Any()

    data class Reminder(
        val id: Long,
        val alarmAtMs: Long,
        val kickoffMs: Long,
        val title: String,
        val channelId: String,
        val channelName: String,
        val lang: String
    )

    // ---- storage ----

    private fun readAll(context: Context): MutableList<Reminder> {
        val out = ArrayList<Reminder>()
        try {
            val f = File(context.filesDir, FILE)
            if (!f.exists()) return out
            val arr = JSONArray(f.readText())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    Reminder(
                        o.optLong("id"), o.optLong("at"), o.optLong("ko"), o.optString("t"),
                        o.optString("cid"), o.optString("cn"), o.optString("l", "en")
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "read failed: ${e.message}")
        }
        return out
    }

    private fun writeAll(context: Context, list: List<Reminder>) {
        try {
            val arr = JSONArray()
            for (r in list) {
                arr.put(JSONObject().apply {
                    put("id", r.id); put("at", r.alarmAtMs); put("ko", r.kickoffMs); put("t", r.title)
                    put("cid", r.channelId); put("cn", r.channelName); put("l", r.lang)
                })
            }
            File(context.filesDir, FILE).writeText(arr.toString())
        } catch (e: Exception) {
            Log.w(TAG, "write failed: ${e.message}")
        }
    }

    fun list(context: Context): List<Reminder> = synchronized(lock) { readAll(context) }

    fun get(context: Context, id: Long): Reminder? = list(context).firstOrNull { it.id == id }

    fun remove(context: Context, id: Long) {
        synchronized(lock) {
            val l = readAll(context)
            l.removeAll { it.id == id }
            writeAll(context, l)
        }
        cancelAlarm(context, ACTION_REMINDER, id.toInt())
    }

    private fun sameEvent(a: Reminder, b: Reminder) =
        a.kickoffMs == b.kickoffMs && (a.title.trim().equals(b.title.trim(), true) || (a.channelId.isNotEmpty() && a.channelId == b.channelId))

    /** Adds a reminder; an existing reminder for the same match replaces the old one (no duplicate banners). */
    fun add(context: Context, r: Reminder) {
        synchronized(lock) {
            val l = readAll(context)
            val dups = l.filter { sameEvent(it, r) }
            for (d in dups) cancelAlarm(context, ACTION_REMINDER, d.id.toInt())
            l.removeAll(dups)
            l.add(r)
            writeAll(context, l)
        }
        scheduleAlarm(context, ACTION_REMINDER, r.id.toInt(), r.alarmAtMs) { putExtra(EXTRA_ID, r.id) }
    }

    /** Re-arms every saved reminder (boot). Reminders that expired long ago are dropped. */
    fun rearmAll(context: Context) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val all = readAll(context)
            val keep = ArrayList<Reminder>()
            for (r in all) {
                if (r.kickoffMs <= now - 10 * 60_000L || keep.any { sameEvent(it, r) }) {
                    cancelAlarm(context, ACTION_REMINDER, r.id.toInt())
                } else keep.add(r)
            }
            writeAll(context, keep)
            for (r in keep) {
                val at = if (r.alarmAtMs <= now) now + 5_000L else r.alarmAtMs
                scheduleAlarm(context, ACTION_REMINDER, r.id.toInt(), at) { putExtra(EXTRA_ID, r.id) }
            }
        }
        if (FavoritesStore.isPrayerBannerEnabled(context)) schedulePrayerBanner(context)
    }

    // ---- sleep timer ----

    fun scheduleSleep(context: Context, minutes: Int) {
        val now = System.currentTimeMillis()
        val at = now + minutes.coerceIn(1, 600) * 60_000L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_SLEEP_AT, at).apply()
        scheduleAlarm(context, ACTION_SLEEP_FIRE, RC_SLEEP_FIRE, at) {}
        if (at - 60_000L > now + 1_000L) {
            scheduleAlarm(context, ACTION_SLEEP_WARN, RC_SLEEP_WARN, at - 60_000L) {}
        } else {
            cancelAlarm(context, ACTION_SLEEP_WARN, RC_SLEEP_WARN)
        }
    }

    fun scheduleSleepSeconds(context: Context, seconds: Int) {
        val at = System.currentTimeMillis() + seconds * 1000L
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY_SLEEP_AT, at).apply()
        cancelAlarm(context, ACTION_SLEEP_WARN, RC_SLEEP_WARN)
        scheduleAlarm(context, ACTION_SLEEP_FIRE, RC_SLEEP_FIRE, at) {}
    }

    fun cancelSleep(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_SLEEP_AT).apply()
        cancelAlarm(context, ACTION_SLEEP_WARN, RC_SLEEP_WARN)
        cancelAlarm(context, ACTION_SLEEP_FIRE, RC_SLEEP_FIRE)
    }

    fun sleepAt(context: Context): Long =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY_SLEEP_AT, 0L)

    // ---- prayer banner ----

    /** Arms an alarm at the next prayer time; the receiver re-arms the following one. */
    fun schedulePrayerBanner(context: Context) {
        val (key, at) = PrayerTimes.next(System.currentTimeMillis())
        scheduleAlarm(context, ACTION_PRAYER, RC_PRAYER, at) {
            putExtra(EXTRA_PRAYER_KEY, key)
            putExtra(EXTRA_PRAYER_AT, at)
        }
    }

    fun cancelPrayerBanner(context: Context) = cancelAlarm(context, ACTION_PRAYER, RC_PRAYER)

    // ---- alarm plumbing ----

    private fun pending(context: Context, action: String, requestCode: Int, fill: Intent.() -> Unit): PendingIntent {
        val i = Intent(context, ReminderReceiver::class.java).setAction(action)
        i.fill()
        return PendingIntent.getBroadcast(
            context.applicationContext, requestCode, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun scheduleAlarm(context: Context, action: String, requestCode: Int, atMs: Long, fill: Intent.() -> Unit) {
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pending(context, action, requestCode, fill)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        }
    }

    private fun cancelAlarm(context: Context, action: String, requestCode: Int) {
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pending(context, action, requestCode) {})
    }
}
