package com.tv.smartassist

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager

/**
 * Sleep-timer fallback ("screen off + mute"): apps cannot put the TV into standby directly, so this shows a
 * full-screen black activity with the keep-screen-on flag cleared, brightness 0 and STREAM_MUSIC muted.
 * Any key restores sound and closes it.
 *
 * TODO: real standby. Add an InjectServer route here (send KEYCODE_SLEEP / KEYCODE_POWER through a locally
 * authorised adbd or the pointer app's InjectServer) and fall back to this screen only when it is unreachable.
 */
class SleepActivity : Activity() {
    private var wasMuted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        val lp = window.attributes
        lp.screenBrightness = 0f
        window.attributes = lp
        window.setBackgroundDrawableResource(android.R.color.black)
        setContentView(android.view.View(this).apply { setBackgroundColor(0xFF000000.toInt()) })

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wasMuted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        if (!wasMuted) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        // Stop whatever the built-in player is doing
        TvPlayerActivity.finishCurrent()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        restoreAndClose()
        return true
    }

    private fun restoreAndClose() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!wasMuted) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        wasMuted = true // avoid double-unmute in onDestroy
        finish()
    }

    override fun onDestroy() {
        if (!wasMuted) {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
        super.onDestroy()
    }
}
