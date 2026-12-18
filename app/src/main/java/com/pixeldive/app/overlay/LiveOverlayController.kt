package com.pixeldive.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.pixeldive.app.agent.AgentPhase
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.AgentUiState
import kotlin.math.abs

/**
 * Manages the two TYPE_ACCESSIBILITY_OVERLAY windows:
 * 1) EdgeGlowCanvasView — full-screen non-touchable Gemini Live aura + target reticle.
 * 2) Live Status Pill — draggable glassmorphic pill showing real-time narration, mic, pause/stop,
 *    and inline Allow/Cancel confirmation cards.
 *
 * Automatically adapts layout bounds when the Pixel Fold folds or unfolds.
 */
class LiveOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var edgeView: EdgeGlowCanvasView? = null
    private var pillRoot: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private var orbView: GeminiLiveOrbView? = null
    private var badgeText: TextView? = null
    private var narrationText: TextView? = null
    private var subtextView: TextView? = null
    private var micButton: TextView? = null
    private var pauseButton: TextView? = null
    private var stopButton: TextView? = null
    private var confirmRow: LinearLayout? = null
    private var confirmAllowButton: TextView? = null
    private var confirmCancelButton: TextView? = null
    private var pillBackground: GradientDrawable? = null

    private var isShowing = false
    private var latestState: AgentUiState = AgentUiState()

    fun show() {
        mainHandler.post {
            if (isShowing) return@post
            attachEdgeOverlay()
            attachStatusPill()
            isShowing = true
            applyStateOnMain(latestState)
        }
    }

    fun hide() {
        mainHandler.post {
            if (!isShowing) return@post
            detachViews()
            isShowing = false
        }
    }

    fun updateState(state: AgentUiState) {
        latestState = state
        mainHandler.post {
            if (state.overlayVisible && !isShowing) {
                attachEdgeOverlay()
                attachStatusPill()
                isShowing = true
            } else if (!state.overlayVisible && isShowing) {
                detachViews()
                isShowing = false
                return@post
            }
            if (isShowing) {
                applyStateOnMain(state)
            }
        }
    }

    fun onFoldOrScreenChanged() {
        mainHandler.post {
            if (!isShowing) return@post
            val params = pillParams ?: return@post
            val root = pillRoot ?: return@post
            val bounds = windowManager.currentWindowMetrics.bounds
            val maxWidth = computePillWidth(bounds.width())
            params.width = maxWidth
            params.y = params.y.coerceIn(dp(24), (bounds.height() - dp(160)).coerceAtLeast(dp(48)))
            runCatching { windowManager.updateViewLayout(root, params) }
        }
    }

    fun destroy() {
        mainHandler.post {
            detachViews()
            isShowing = false
        }
    }

    private fun attachEdgeOverlay() {
        val view = EdgeGlowCanvasView(context)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        windowManager.addView(view, params)
        edgeView = view
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachStatusPill() {
        val bounds = windowManager.currentWindowMetrics.bounds
        val pillWidth = computePillWidth(bounds.width())

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26).toFloat()
            setColor(Color.argb(238, 12, 18, 34))
            setStroke(dp(1.5f), Color.argb(215, 56, 189, 248))
        }
        pillBackground = bg

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            elevation = dp(12).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // Top primary row: [Orb] [Badge + Live Narration + Subtext] [Mic] [Pause] [Stop]
        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orb = GeminiLiveOrbView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(10)
            }
        }
        orbView = orb
        mainRow.addView(orb)

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }

        val badge = TextView(context).apply {
            setTextColor(Color.rgb(125, 211, 252))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            letterSpacing = 0.08f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "PIXELDIVE · READY"
        }
        badgeText = badge
        textColumn.addView(badge)

        val narration = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            text = "Tap the mic or type a task to begin."
        }
        narrationText = narration
        textColumn.addView(narration)

        val subtext = TextView(context).apply {
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            text = "100% on-device · Gemma 4"
        }
        subtextView = subtext
        textColumn.addView(subtext)

        mainRow.addView(textColumn)

        // Action buttons
        val mic = makeChipButton(
            label = "MIC",
            bgColor = Color.argb(220, 30, 58, 138),
            textColor = Color.rgb(186, 230, 253),
        ) {
            AgentStateRepository.onMicRequested?.invoke()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            ).apply { marginEnd = dp(6) }
        }
        micButton = mic
        mainRow.addView(mic)

        val pause = makeChipButton(
            label = "PAUSE",
            bgColor = Color.argb(220, 51, 65, 85),
            textColor = Color.WHITE,
        ) {
            AgentStateRepository.onPauseToggleRequested?.invoke()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            ).apply { marginEnd = dp(6) }
        }
        pauseButton = pause
        mainRow.addView(pause)

        val stop = makeChipButton(
            label = "STOP",
            bgColor = Color.rgb(225, 29, 72),
            textColor = Color.WHITE,
        ) {
            if (latestState.isRunning || latestState.phase == AgentPhase.LISTENING) {
                AgentStateRepository.onStopRequested?.invoke()
            } else {
                AgentStateRepository.update { it.copy(overlayVisible = false, highlight = null) }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            )
        }
        stopButton = stop
        mainRow.addView(stop)

        root.addView(mainRow)

        // Confirmation row (hidden unless awaiting user approval for sensitive actions)
        val confirm = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            visibility = View.GONE
            setPadding(0, dp(10), 0, dp(2))
        }

        val cancelBtn = makeChipButton(
            label = "CANCEL",
            bgColor = Color.argb(230, 127, 29, 29),
            textColor = Color.rgb(254, 202, 202),
        ) {
            AgentStateRepository.resolveConfirmation(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(36),
            ).apply { marginEnd = dp(8) }
        }
        confirmCancelButton = cancelBtn
        confirm.addView(cancelBtn)

        val allowBtn = makeChipButton(
            label = "ALLOW ACTION",
            bgColor = Color.rgb(5, 150, 105),
            textColor = Color.WHITE,
        ) {
            AgentStateRepository.resolveConfirmation(true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(36),
            )
        }
        confirmAllowButton = allowBtn
        confirm.addView(allowBtn)

        confirmRow = confirm
        root.addView(confirm)

        val params = WindowManager.LayoutParams(
            pillWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }

        // Allow vertical dragging of the pill so it never blocks a button the user wants to see
        var startY = 0
        var startTouchY = 0f
        var dragging = false
        root.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    startTouchY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - startTouchY).toInt()
                    if (abs(dy) > dp(8)) dragging = true
                    if (dragging) {
                        val maxH = windowManager.currentWindowMetrics.bounds.height()
                        params.y = (startY + dy).coerceIn(dp(24), (maxH - dp(150)).coerceAtLeast(dp(48)))
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                    dragging
                }
                else -> false
            }
        }

        windowManager.addView(root, params)
        pillRoot = root
        pillParams = params
    }

    private fun applyStateOnMain(state: AgentUiState) {
        edgeView?.updateState(state.phase, state.highlight)
        orbView?.setPhase(state.phase)

        val borderColor = when (state.phase) {
            AgentPhase.LISTENING -> Color.rgb(34, 211, 238)
            AgentPhase.AWAITING_CONFIRMATION -> Color.rgb(245, 158, 11)
            AgentPhase.DONE -> Color.rgb(16, 185, 129)
            AgentPhase.ERROR -> Color.rgb(244, 63, 94)
            AgentPhase.PAUSED -> Color.rgb(148, 163, 184)
            else -> Color.rgb(99, 102, 241)
        }
        pillBackground?.setStroke(dp(1.5f), borderColor)

        val stepSuffix = if (state.currentStep > 0) " · STEP ${state.currentStep}/${state.maxSteps}" else ""
        badgeText?.text = "PIXELDIVE · ${state.phase.badge}$stepSuffix"
        badgeText?.setTextColor(
            when (state.phase) {
                AgentPhase.AWAITING_CONFIRMATION -> Color.rgb(252, 211, 77)
                AgentPhase.DONE -> Color.rgb(110, 231, 183)
                AgentPhase.ERROR -> Color.rgb(253, 164, 175)
                else -> Color.rgb(125, 211, 252)
            },
        )
        narrationText?.text = state.liveNarration
        subtextView?.text = state.liveSubtext

        val running = state.isRunning
        pauseButton?.visibility = if (running && state.phase != AgentPhase.AWAITING_CONFIRMATION) {
            View.VISIBLE
        } else {
            View.GONE
        }
        pauseButton?.text = if (state.phase == AgentPhase.PAUSED) "RESUME" else "PAUSE"

        micButton?.text = if (state.phase == AgentPhase.LISTENING) "REC..." else "MIC"
        stopButton?.text = if (running || state.phase == AgentPhase.LISTENING) "STOP" else "HIDE"

        val hasConfirm = state.pendingConfirmation != null
        confirmRow?.visibility = if (hasConfirm) View.VISIBLE else View.GONE
    }

    private fun detachViews() {
        edgeView?.let { runCatching { windowManager.removeView(it) } }
        pillRoot?.let { runCatching { windowManager.removeView(it) } }
        edgeView = null
        pillRoot = null
        pillParams = null
    }

    private fun computePillWidth(screenWidthPx: Int): Int {
        val margin = dp(24)
        val maxFoldPill = dp(520) // Comfortable width on unfolded Pixel 11 Pro Fold
        return (screenWidthPx - margin).coerceIn(dp(280), maxFoldPill)
    }

    private fun makeChipButton(
        label: String,
        bgColor: Int,
        textColor: Int,
        onClick: () -> Unit,
    ): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(17).toFloat()
            setColor(bgColor)
        }
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = bg
            setPadding(dp(11), 0, dp(11), 0)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
    private fun dp(value: Float): Int = (value * density).toInt()
}
