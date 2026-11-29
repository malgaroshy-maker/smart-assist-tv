package com.tv.smartassist

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Alarm target (not exported): shows the banner / sleep screen when an AlarmManager alarm fires. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        when (intent?.action) {
            Reminders.ACTION_REMINDER -> {
                val id = intent.getLongExtra(Reminders.EXTRA_ID, -1L)
                val r = Reminders.get(app, id) ?: return
                Reminders.remove(app, id)
                Lang.set(r.lang)
                val msg = Lang.str(app, R.string.reminder_banner, r.title, r.channelName)
                showBanner(app, ReminderBannerActivity.KIND_MATCH, msg, r.channelId, r.channelName)
            }

            Reminders.ACTION_SLEEP_WARN -> {
                showBanner(app, ReminderBannerActivity.KIND_SLEEP_WARN, Lang.str(app, R.string.sleep_warning), "", "")
            }

            Reminders.ACTION_SLEEP_FIRE -> {
                Reminders.cancelSleep(app)
                try {
                    app.startActivity(
                        Intent(app, SleepActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (e: Exception) {
                    Log.w("SmartAssistRemind", "sleep screen failed: ${e.message}")
                }
            }

            Reminders.ACTION_PRAYER -> {
                val key = intent.getStringExtra(Reminders.EXTRA_PRAYER_KEY).orEmpty()
                val at = intent.getLongExtra(Reminders.EXTRA_PRAYER_AT, 0L)
                if (FavoritesStore.isPrayerBannerEnabled(app) && key.isNotEmpty()) {
                    val name = prayerName(app, key)
                    val time = PrayerTimes.format(
                        java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone(PrayerTimes.TRIPOLI_TZ))
                            .apply { timeInMillis = at }.let {
                                it.get(java.util.Calendar.HOUR_OF_DAY) + it.get(java.util.Calendar.MINUTE) / 60.0
                            }
                    )
                    showBanner(app, ReminderBannerActivity.KIND_PRAYER, Lang.str(app, R.string.prayer_banner, name, time), "", "")
                    Reminders.schedulePrayerBanner(app)
                }
            }
        }
    }

    private fun showBanner(ctx: Context, kind: String, message: String, channelId: String, channelName: String) {
        try {
            ctx.startActivity(
                Intent(ctx, ReminderBannerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra(ReminderBannerActivity.EXTRA_KIND, kind)
                    .putExtra(ReminderBannerActivity.EXTRA_MESSAGE, message)
                    .putExtra(ReminderBannerActivity.EXTRA_CHANNEL_ID, channelId)
                    .putExtra(ReminderBannerActivity.EXTRA_CHANNEL_NAME, channelName)
            )
        } catch (e: Exception) {
            Log.w("SmartAssistRemind", "banner failed: ${e.message}")
        }
    }

    companion object {
        fun prayerName(ctx: Context, key: String): String = Lang.str(
            ctx,
            when (key) {
                "fajr" -> R.string.prayer_fajr
                "sunrise" -> R.string.prayer_sunrise
                "dhuhr" -> R.string.prayer_dhuhr
                "asr" -> R.string.prayer_asr
                "maghrib" -> R.string.prayer_maghrib
                else -> R.string.prayer_isha
            }
        )
    }
}

/** BOOT_COMPLETED: re-arms saved reminders and the optional prayer banner. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            try {
                Reminders.rearmAll(context.applicationContext)
            } catch (e: Exception) {
                Log.w("SmartAssistRemind", "rearm failed: ${e.message}")
            }
        }
    }
}
