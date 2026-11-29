package com.tv.smartassist

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Small translucent bottom banner (no SYSTEM_ALERT_WINDOW needed), started from the alarm receiver.
 * OK = act (tune the channel / cancel the sleep timer), Back = dismiss, auto-dismiss after 60 s.
 */
class ReminderBannerActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var kind = KIND_MATCH
    private var channelId = ""

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Lang.ctx(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_banner)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        window.setGravity(Gravity.BOTTOM)
        bind(intent)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            bind(intent)
        }
    }

    private fun bind(i: android.content.Intent) {
        kind = i.getStringExtra(EXTRA_KIND) ?: KIND_MATCH
        channelId = i.getStringExtra(EXTRA_CHANNEL_ID).orEmpty()
        findViewById<TextView>(R.id.banner_text).text = i.getStringExtra(EXTRA_MESSAGE).orEmpty()
        findViewById<TextView>(R.id.banner_hint).text = when (kind) {
            KIND_MATCH -> getString(R.string.banner_hint_watch)
            KIND_SLEEP_WARN -> getString(R.string.banner_hint_sleep)
            else -> getString(R.string.banner_hint_dismiss)
        }
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed({ finish() }, AUTO_DISMISS_MS)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                finish()
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                act()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun act() {
        val app = applicationContext
        when (kind) {
            KIND_MATCH -> if (channelId.isNotEmpty()) {
                scope.launch {
                    val ch = WizziCatalog.getSnapshot(app).liveChannels.firstOrNull { it.id == channelId }
                    if (ch != null) XtreamClient.playLiveChannel(app, ch)
                    finish()
                }
                return
            }
            KIND_SLEEP_WARN -> Reminders.cancelSleep(app)
        }
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val KIND_MATCH = "match"
        const val KIND_SLEEP_WARN = "sleep_warn"
        const val KIND_PRAYER = "prayer"
        const val EXTRA_KIND = "banner_kind"
        const val EXTRA_MESSAGE = "banner_message"
        const val EXTRA_CHANNEL_ID = "banner_channel_id"
        const val EXTRA_CHANNEL_NAME = "banner_channel_name"
        private const val AUTO_DISMISS_MS = 60_000L
    }
}
