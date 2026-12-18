package com.pixeldive.app.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.View
import android.view.animation.LinearInterpolator
import com.pixeldive.app.agent.AgentPhase
import com.pixeldive.app.agent.OverlayHighlight
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen pass-through overlay that renders:
 * 1) A Gemini Live-inspired animated glowing border aura around the Pixel Fold screen edges.
 * 2) A live target highlight box / tap ripple / floating action tag over the UI element being touched.
 */
class EdgeGlowCanvasView(context: Context) : View(context) {

    private var phase: AgentPhase = AgentPhase.IDLE
    private var highlight: OverlayHighlight? = null
    private var animProgress: Float = 0f

    private val density = resources.displayMetrics.density
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val edgeFadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(46, 56, 189, 248)
    }
    private val highlightStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.rgb(56, 189, 248)
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(232, 15, 23, 42)
    }
    private val tagBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
        color = Color.argb(210, 56, 189, 248)
    }
    private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12.5f * density
        isFakeBoldText = true
    }

    private val shaderMatrix = Matrix()
    private val borderRect = RectF()
    private val highlightRect = RectF()
    private val tagRect = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3200L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            animProgress = it.animatedValue as Float
            invalidate()
        }
    }

    fun updateState(newPhase: AgentPhase, newHighlight: OverlayHighlight?) {
        val changed = phase != newPhase || highlight != newHighlight
        phase = newPhase
        highlight = newHighlight
        if (shouldAnimate()) {
            if (!animator.isStarted) animator.start()
        } else {
            animator.cancel()
        }
        if (changed) invalidate()
    }

    private fun shouldAnimate(): Boolean {
        return phase != AgentPhase.IDLE || highlight != null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (shouldAnimate() && !animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (phase != AgentPhase.IDLE) {
            drawGeminiEdgeAura(canvas, w, h)
        }
        highlight?.let { drawTargetHighlight(canvas, w, h, it) }
    }

    private fun drawGeminiEdgeAura(canvas: Canvas, w: Float, h: Float) {
        val colors = paletteFor(phase)
        val pulse = 0.72f + 0.28f * sin(animProgress * Math.PI.toFloat() * 2f)
        val cornerRadius = 28f * density

        val sweep = SweepGradient(w / 2f, h / 2f, colors, null)
        shaderMatrix.reset()
        shaderMatrix.setRotate(animProgress * 360f, w / 2f, h / 2f)
        sweep.setLocalMatrix(shaderMatrix)

        // Outer soft diffused halo
        val outerWidth = (16f + 6f * pulse) * density
        glowPaint.shader = sweep
        glowPaint.strokeWidth = outerWidth
        glowPaint.alpha = (62 * pulse).toInt()
        borderRect.set(outerWidth / 2f, outerWidth / 2f, w - outerWidth / 2f, h - outerWidth / 2f)
        canvas.drawRoundRect(borderRect, cornerRadius, cornerRadius, glowPaint)

        // Crisp inner Gemini Live rim
        val innerWidth = 3.5f * density
        borderPaint.shader = sweep
        borderPaint.strokeWidth = innerWidth
        borderPaint.alpha = (210 * pulse).toInt().coerceIn(130, 245)
        borderRect.set(innerWidth / 2f, innerWidth / 2f, w - innerWidth / 2f, h - innerWidth / 2f)
        canvas.drawRoundRect(borderRect, cornerRadius, cornerRadius, borderPaint)

        // Bottom atmospheric Gemini Live glow band (subtle)
        val bandHeight = 64f * density
        val accent = colors[0]
        edgeFadePaint.shader = LinearGradient(
            0f,
            h,
            0f,
            h - bandHeight,
            Color.argb((75 * pulse).toInt(), Color.red(accent), Color.green(accent), Color.blue(accent)),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, h - bandHeight, w, h, edgeFadePaint)
    }

    private fun drawTargetHighlight(canvas: Canvas, w: Float, h: Float, target: OverlayHighlight) {
        val accentColor = when (phase) {
            AgentPhase.AWAITING_CONFIRMATION -> Color.rgb(245, 158, 11)
            else -> Color.rgb(56, 189, 248)
        }
        highlightStrokePaint.color = accentColor
        highlightFillPaint.color = Color.argb(45, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        tagBorderPaint.color = accentColor

        val pad = 4f * density
        val radius = 14f * density
        if (!target.isPointTap && (target.right - target.left) > 8f && (target.bottom - target.top) > 8f) {
            highlightRect.set(
                (target.left - pad).coerceAtLeast(2f),
                (target.top - pad).coerceAtLeast(2f),
                (target.right + pad).coerceAtMost(w - 2f),
                (target.bottom + pad).coerceAtMost(h - 2f),
            )
            canvas.drawRoundRect(highlightRect, radius, radius, highlightFillPaint)
            canvas.drawRoundRect(highlightRect, radius, radius, highlightStrokePaint)
        }

        // Expanding tap ripple at center point
        val ripplePhase = (animProgress * 2f) % 1f
        val maxRadius = min(w, h) * 0.065f
        val r1 = 10f * density + ripplePhase * maxRadius
        ripplePaint.color = accentColor
        ripplePaint.alpha = ((1f - ripplePhase) * 230).toInt()
        canvas.drawCircle(target.centerX, target.centerY, r1, ripplePaint)

        // Solid inner dot
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = accentColor
            alpha = 235
        }
        canvas.drawCircle(target.centerX, target.centerY, 6f * density, dotPaint)

        // Floating action tag near target
        if (target.label.isNotBlank()) {
            val text = target.label.take(36)
            val textW = tagTextPaint.measureText(text)
            val padH = 12f * density
            val padV = 7f * density
            val tagW = textW + padH * 2f
            val tagH = tagTextPaint.textSize + padV * 2f

            val preferredTop = target.top - tagH - 10f * density
            val tagTop = if (preferredTop > 48f * density) {
                preferredTop
            } else {
                (target.bottom + 10f * density).coerceAtMost(h - tagH - 110f * density)
            }
            val tagLeft = (target.centerX - tagW / 2f).coerceIn(12f * density, (w - tagW - 12f * density).coerceAtLeast(12f * density))

            tagRect.set(tagLeft, tagTop, tagLeft + tagW, tagTop + tagH)
            canvas.drawRoundRect(tagRect, tagH / 2f, tagH / 2f, tagBgPaint)
            canvas.drawRoundRect(tagRect, tagH / 2f, tagH / 2f, tagBorderPaint)
            val baseline = tagRect.centerY() - (tagTextPaint.descent() + tagTextPaint.ascent()) / 2f
            canvas.drawText(text, tagRect.left + padH, baseline, tagTextPaint)
        }
    }

    private fun paletteFor(phase: AgentPhase): IntArray = when (phase) {
        AgentPhase.LISTENING -> intArrayOf(
            Color.rgb(56, 189, 248),
            Color.rgb(34, 211, 238),
            Color.rgb(96, 165, 250),
            Color.rgb(56, 189, 248),
        )
        AgentPhase.AWAITING_CONFIRMATION -> intArrayOf(
            Color.rgb(245, 158, 11),
            Color.rgb(251, 191, 36),
            Color.rgb(249, 115, 22),
            Color.rgb(245, 158, 11),
        )
        AgentPhase.DONE -> intArrayOf(
            Color.rgb(16, 185, 129),
            Color.rgb(52, 211, 153),
            Color.rgb(56, 189, 248),
            Color.rgb(16, 185, 129),
        )
        AgentPhase.ERROR -> intArrayOf(
            Color.rgb(244, 63, 94),
            Color.rgb(251, 113, 133),
            Color.rgb(239, 68, 68),
            Color.rgb(244, 63, 94),
        )
        AgentPhase.PAUSED -> intArrayOf(
            Color.rgb(148, 163, 184),
            Color.rgb(100, 116, 139),
            Color.rgb(148, 163, 184),
        )
        else -> intArrayOf(
            Color.rgb(56, 189, 248),
            Color.rgb(99, 102, 241),
            Color.rgb(192, 132, 252),
            Color.rgb(34, 211, 238),
            Color.rgb(56, 189, 248),
        )
    }
}
