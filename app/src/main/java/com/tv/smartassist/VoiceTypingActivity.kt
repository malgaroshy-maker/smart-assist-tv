package com.tv.smartassist

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.KeyEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * "Speak now" panel for apps that ask for speech input with RecognizerIntent.ACTION_RECOGNIZE_SPEECH (search mics).
 * Records one phrase, transcribes it with Gemini and hands the text back in EXTRA_RESULTS. Back cancels;
 * OK / Enter stops listening early.
 */
class VoiceTypingActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var dictation: Dictation? = null
    private lateinit var status: TextView
    private lateinit var level: ProgressBar

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        status = TextView(this).apply {
            text = "🎤  تحدث الآن… / Speak now…"
            setTextColor(Color.WHITE)
            textSize = 22f
            gravity = Gravity.CENTER
        }
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((32 * dp).toInt(), (24 * dp).toInt(), (32 * dp).toInt(), (24 * dp).toInt())
            background = GradientDrawable().apply { setColor(0xE61E1E24.toInt()); cornerRadius = 20 * dp }
            addView(status)
            addView(level, LinearLayout.LayoutParams((360 * dp).toInt(), (8 * dp).toInt()).apply { topMargin = (16 * dp).toInt() })
        }
        setContentView(FrameLayout(this).apply {
            addView(panel, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        })
        start()
    }

    private fun start() {
        val d = Dictation(this).also { dictation = it }
        job = scope.launch {
            val outcome = d.run(
                onReady = {},
                onLevel = { v -> scope.launch { level.progress = (v * 100).toInt().coerceIn(0, 100) } },
                onEndOfSpeech = { scope.launch { status.text = "…" ; level.isIndeterminate = true } }
            )
            when (outcome) {
                is Dictation.Outcome.Text -> {
                    setResult(RESULT_OK, Intent().apply {
                        putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(outcome.text))
                        putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, floatArrayOf(0.9f))
                    })
                    finish()
                }
                is Dictation.Outcome.Error -> {
                    setResult(RESULT_CANCELED)
                    finish()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            dictation?.stopEarly()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onBackPressed() {
        dictation?.cancel()
        job?.cancel()
        setResult(RESULT_CANCELED)
        super.onBackPressed()
    }

    override fun onDestroy() {
        dictation?.cancel()
        scope.cancel()
        super.onDestroy()
    }
}
