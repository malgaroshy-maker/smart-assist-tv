package com.tv.smartassist

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * "My team mode": every 6 h (and at boot) the fixtures of each favourite team for the next 7 days become
 * match reminders. [Reminders.add] de-duplicates; the channel is resolved when the alarm fires
 * (ReminderReceiver handles an empty channelId).
 */
object TeamSync {
    const val ACTION_SYNC = "com.tv.smartassist.alarm.TEAM_SYNC"
    private const val RC_SYNC = 9101
    private const val INTERVAL_MS = 6L * 60L * 60_000L
    private const val HORIZON_MS = 7L * 24L * 60L * 60_000L
    private const val TAG = "SmartAssistTeamSync"
    private const val PREFS = "smart_assist_teamsync"
    private const val KEY_DONE = "done_keys"

    private fun pending(context: Context, flags: Int): PendingIntent? {
        val i = Intent(context, TeamSyncReceiver::class.java).setAction(ACTION_SYNC)
        return PendingIntent.getBroadcast(context.applicationContext, RC_SYNC, i, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    /** Arms the next sync [delayMs] from now (default 6 h). */
    fun schedule(context: Context, delayMs: Long = INTERVAL_MS) {
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pending(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
    }

    fun cancel(context: Context) {
        val am = context.applicationContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        pending(context, PendingIntent.FLAG_NO_CREATE)?.let { am.cancel(it) }
    }

    /** Arms the job when teams exist and no alarm is pending (app start). */
    fun ensureScheduled(context: Context, firstDelayMs: Long = 60_000L) {
        if (FavoritesStore.teams(context).isEmpty()) return
        if (pending(context, PendingIntent.FLAG_NO_CREATE) == null) schedule(context, firstDelayMs)
    }

    private fun doneKeys(context: Context): MutableSet<String> =
        HashSet(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_DONE, emptySet()).orEmpty())

    private fun saveDone(context: Context, keys: Set<String>) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_DONE, keys).apply()
    }

    /** Stable reminder id for a (team, match) so a re-sync updates instead of duplicating. */
    fun reminderId(kickoffMs: Long, title: String): Long =
        ((kickoffMs / 1000L) * 31L + title.lowercase().hashCode()) and 0x7fffffffL

    /** Fixtures in (now, now + 7 days] whose reminder alarm is still ahead. Pure helper. */
    fun inWindow(startMs: Long, nowMs: Long): Boolean =
        startMs - 5 * 60_000L > nowMs + 30_000L && startMs <= nowMs + HORIZON_MS

    /** Creates reminders for all favourite teams; returns how many were created. */
    suspend fun sync(context: Context): Int {
        val app = context.applicationContext
        val teams = FavoritesStore.teams(app)
        if (teams.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val lang = FavoritesStore.teamLang(app)
        val done = doneKeys(app).filter { it.substringBefore('|').toLongOrNull()?.let { k -> k > now } == true }.toMutableSet()
        var created = 0
        for (team in teams) {
            val fx = try { FixturesClient.upcoming(team, 12) } catch (_: Exception) { null } ?: continue
            for (f in fx.fixtures) {
                if (!inWindow(f.startMs, now)) continue
                val key = "${f.startMs}|${f.name.lowercase()}"
                if (key in done) continue
                Reminders.add(
                    app,
                    Reminders.Reminder(
                        id = reminderId(f.startMs, f.name),
                        alarmAtMs = f.startMs - 5 * 60_000L,
                        kickoffMs = f.startMs,
                        title = f.name,
                        channelId = "",
                        channelName = team,
                        lang = lang
                    )
                )
                done.add(key)
                created++
            }
        }
        saveDone(app, done)
        Log.i(TAG, "synced ${teams.size} teams, $created new reminders")
        return created
    }

    fun syncAsync(context: Context) {
        val app = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try { sync(app) } catch (e: Exception) { Log.w(TAG, "sync failed: ${e.message}") }
        }
    }

    /** Drops the pending auto-created reminders of a team that was removed. */
    fun onTeamRemoved(context: Context, team: String) {
        val app = context.applicationContext
        for (r in Reminders.list(app)) {
            if (r.channelId.isEmpty() && r.channelName.equals(team, ignoreCase = true)) Reminders.remove(app, r.id)
        }
        if (FavoritesStore.teams(app).isEmpty()) cancel(app)
    }
}

/** Fires every 6 h: re-arms itself, then syncs favourite-team fixtures into reminders. */
class TeamSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TeamSync.ACTION_SYNC) return
        val app = context.applicationContext
        if (FavoritesStore.teams(app).isEmpty()) return
        TeamSync.schedule(app)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                TeamSync.sync(app)
            } catch (e: Exception) {
                Log.w("SmartAssistTeamSync", "sync failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
