package com.pixeldive.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import com.pixeldive.app.agent.AgentPhase
import kotlin.math.PI
import kotlin.math.sin

/**
 * Animated Gemini Live-style circular orb with live waveform bars inside.
 */
class GeminiLiveOrbView(context: Context) : View(context) {

    private var phase: AgentPhase = AgentPhase.IDLE
    private var tick: Float = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val barRect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
        duration = 1400L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            tick = it.animatedValue as Float
            invalidate()
        }
    }

    fun setPhase(newPhase: AgentPhase) {
        phase = newPhase
        if (phase != AgentPhase.IDLE && phase != AgentPhase.DONE && phase != AgentPhase.PAUSED) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (phase != AgentPhase.IDLE && !animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = (minOf(w, h) / 2f).coerceAtLeast(1f)

        val (startColor, endColor) = when (phase) {
            AgentPhase.LISTENING -> Color.rgb(34, 211, 238) to Color.rgb(59, 130, 246)
            AgentPhase.AWAITING_CONFIRMATION -> Color.rgb(245, 158, 11) to Color.rgb(234, 88, 12)
            AgentPhase.DONE -> Color.rgb(16, 185, 129) to Color.rgb(6, 182, 212)
            AgentPhase.ERROR -> Color.rgb(244, 63, 94) to Color.rgb(220, 38, 38)
            AgentPhase.PAUSED -> Color.rgb(100, 116, 139) to Color.rgb(71, 85, 105)
            else -> Color.rgb(56, 189, 248) to Color.rgb(168, 85, 247)
        }
        bgPaint.shader = LinearGradient(0f, 0f, w, h, startColor, endColor, Shader.TileMode.CLAMP)
        canvas.drawCircle(w / 2f, h / 2f, radius, bgPaint)

        // Draw 4 Gemini Live equalizer bars
        val barCount = 4
        val barWidth = w * 0.085f
        val gap = w * 0.065f
        val totalW = barCount * barWidth + (barCount - 1) * gap
        val startX = (w - totalW) / 2f
        val maxBarH = h * 0.46f
        val minBarH = h * 0.14f

        for (i in 0 until barCount) {
            val phaseOffset = i * 0.9f
            val wave = when (phase) {
                AgentPhase.IDLE, AgentPhase.PAUSED -> if (i == 1 || i == 2) 0.45f else 0.2f
                AgentPhase.DONE -> 0.35f
                AgentPhase.LISTENING -> 0.55f + 0.45f * sin(tick * 2f + phaseOffset)
                else -> 0.45f + 0.45f * sin(tick + phaseOffset)
            }.coerceIn(0.1f, 1f)

            val barH = minBarH + (maxBarH - minBarH) * wave
            val left = startX + i * (barWidth + gap)
            val top = (h - barH) / 2f
            barRect.set(left, top, left + barWidth, top + barH)
            canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
        }
    }
}
