package com.tv.smartassist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.sin

/**
 * Lightweight 9-bar audio waveform visualizer with smooth amplitude decay.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val barCount = 9
    private val phases = floatArrayOf(0.0f, 0.7f, 1.4f, 2.1f, 2.8f, 2.1f, 1.4f, 0.7f, 0.0f)
    private var targetLevel = 0.08f
    private var currentLevel = 0.08f
    private var active = false
    private var tick = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF4F9EFF.toInt()
        style = Paint.Style.FILL
    }

    fun setListening(listening: Boolean) {
        active = listening
        if (!listening) {
            targetLevel = 0.08f
        }
        invalidate()
    }

    fun updateLevel(level: Float) {
        targetLevel = level.coerceIn(0.06f, 1.0f)
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        currentLevel = currentLevel * 0.65f + targetLevel * 0.35f
        tick += 0.25f

        val slot = w / barCount
        val barWidth = slot * 0.48f
        val radius = barWidth / 2f

        for (i in 0 until barCount) {
            val wave = if (active) {
                0.45f + 0.55f * ((sin((tick + phases[i]).toDouble()).toFloat() + 1f) * 0.5f)
            } else {
                0.22f
            }
            val barH = max(barWidth, h * (0.14f + 0.86f * currentLevel * wave))
            val cx = slot * i + slot / 2f
            val top = (h - barH) / 2f
            val bottom = top + barH
            canvas.drawRoundRect(cx - barWidth / 2f, top, cx + barWidth / 2f, bottom, radius, radius, paint)
        }

        if (active) {
            postInvalidateDelayed(33L)
        }
    }
}
