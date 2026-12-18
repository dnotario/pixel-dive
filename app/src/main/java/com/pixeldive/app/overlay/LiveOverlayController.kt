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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.pixeldive.app.agent.AgentPhase
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.AgentUiState
import kotlin.math.abs

/**
 * Manages the two TYPE_ACCESSIBILITY_OVERLAY windows:
 * 1) EdgeGlowCanvasView — full-screen non-touchable Gemini Live aura + target reticle.
 * 2) Collapsible Floating Control Window:
 *    - Collapsed mode: compact 54dp draggable Gemini Live bubble snapped to left/right screen edge.
 *      * Tap to expand status pill
 *      * Long-press to immediately voice-steer (interrupt & speak)
 *    - Expanded mode: glassmorphic Gemini Live pill with live narration, STEER (mic), PAUSE/RESUME,
 *      STOP, collapse button, and inline Allow/Cancel safety confirmation bar.
 *
 * Adapts automatically when folding or unfolding the Pixel Fold.
 */
class LiveOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var edgeView: EdgeGlowCanvasView? = null
    private var containerRoot: FrameLayout? = null
    private var containerParams: WindowManager.LayoutParams? = null

    // Collapsed compact bubble views
    private var bubbleView: FrameLayout? = null
    private var bubbleBg: GradientDrawable? = null
    private var bubbleOrbView: GeminiLiveOrbView? = null

    // Expanded status pill views
    private var pillRoot: LinearLayout? = null
    private var pillBackground: GradientDrawable? = null
    private var orbView: GeminiLiveOrbView? = null
    private var badgeText: TextView? = null
    private var narrationText: TextView? = null
    private var subtextView: TextView? = null
    private var micButton: TextView? = null
    private var pauseButton: TextView? = null
    private var stopButton: TextView? = null
    private var collapseButton: TextView? = null
    private var confirmRow: LinearLayout? = null

    private var isShowing = false
    private var renderedCollapsed: Boolean? = null
    private var latestState: AgentUiState = AgentUiState()

    // Remember independent positions for collapsed bubble vs expanded pill
    private var bubbleOnRightEdge: Boolean = true
    private var bubbleY: Int = dp(180)
    private var pillY: Int = dp(48)

    fun updateState(state: AgentUiState) {
        latestState = state
        mainHandler.post {
            val shouldShow = state.overlayVisible || state.alwaysOnBubble
            if (shouldShow && !isShowing) {
                attachEdgeOverlay()
                attachFloatingContainer()
                isShowing = true
                renderedCollapsed = null
            } else if (!shouldShow && isShowing) {
                detachViews()
                isShowing = false
                renderedCollapsed = null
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
            applyLayoutModeOnMain(forceUpdate = true)
        }
    }

    fun destroy() {
        mainHandler.post {
            detachViews()
            isShowing = false
            renderedCollapsed = null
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

    private fun attachFloatingContainer() {
        val root = FrameLayout(context)
        val bubble = buildCollapsedBubble()
        val pill = buildExpandedPill()
        root.addView(bubble)
        root.addView(pill)

        val bounds = windowManager.currentWindowMetrics.bounds
        val params = WindowManager.LayoutParams(
            computePillWidth(bounds.width()),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = pillY
        }

        windowManager.addView(root, params)
        containerRoot = root
        containerParams = params
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildCollapsedBubble(): FrameLayout {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(238, 12, 18, 34))
            setStroke(dp(2f), Color.rgb(56, 189, 248))
        }
        bubbleBg = bg

        val orb = GeminiLiveOrbView(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER)
        }
        bubbleOrbView = orb

        val wrapper = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(dp(54), dp(54))
            background = bg
            elevation = dp(10).toFloat()
            addView(orb)
        }

        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!dragging) {
                longPressTriggered = true
                // Long-press bubble to immediately voice-steer!
                AgentStateRepository.setOverlayCollapsed(false)
                AgentStateRepository.onMicRequested?.invoke()
            }
        }

        wrapper.setOnTouchListener { _, event ->
            val params = containerParams ?: return@setOnTouchListener false
            val root = containerRoot ?: return@setOnTouchListener false
            val bounds = windowManager.currentWindowMetrics.bounds
            val bubbleSize = dp(54)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    longPressTriggered = false
                    mainHandler.postDelayed(longPressRunnable, 420L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()
                    if (abs(dx) > dp(8) || abs(dy) > dp(8)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        params.gravity = Gravity.TOP or Gravity.START
                        params.x = (startX + dx).coerceIn(dp(6), (bounds.width() - bubbleSize - dp(6)).coerceAtLeast(dp(6)))
                        params.y = (startY + dy).coerceIn(dp(32), (bounds.height() - bubbleSize - dp(48)).coerceAtLeast(dp(32)))
                        bubbleY = params.y
                        safeUpdateLayout(root, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (dragging) {
                        // Snap cleanly to the nearest left or right edge
                        val centerX = params.x + bubbleSize / 2
                        bubbleOnRightEdge = centerX >= bounds.width() / 2
                        params.x = if (bubbleOnRightEdge) {
                            (bounds.width() - bubbleSize - dp(10)).coerceAtLeast(dp(10))
                        } else {
                            dp(10)
                        }
                        bubbleY = params.y
                        safeUpdateLayout(root, params)
                    } else if (!longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                        // Tap bubble -> expand to full Gemini Live pill
                        AgentStateRepository.setOverlayCollapsed(false)
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = wrapper
        return wrapper
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildExpandedPill(): LinearLayout {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(24).toFloat()
            setColor(Color.argb(240, 12, 18, 34))
            setStroke(dp(1.5f), Color.argb(215, 56, 189, 248))
        }
        pillBackground = bg

        val root = LinearLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            orientation = LinearLayout.VERTICAL
            background = bg
            elevation = dp(12).toFloat()
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        val mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orb = GeminiLiveOrbView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                marginEnd = dp(10)
            }
            isClickable = true
            setOnClickListener {
                // Tapping the orb tucks the pill into the compact bubble
                if (latestState.pendingConfirmation == null) {
                    AgentStateRepository.setOverlayCollapsed(true)
                }
            }
        }
        orbView = orb
        mainRow.addView(orb)

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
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
            text = "Tap STEER to speak a command."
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

        // Action row buttons: [STEER] [PAUSE] [STOP] [–]
        val mic = makeChipButton(
            label = "STEER",
            bgColor = Color.argb(230, 30, 58, 138),
            textColor = Color.rgb(186, 230, 253),
        ) {
            AgentStateRepository.onMicRequested?.invoke()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            ).apply { marginEnd = dp(5) }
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
            ).apply { marginEnd = dp(5) }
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
            } else if (latestState.alwaysOnBubble) {
                AgentStateRepository.setOverlayCollapsed(true)
            } else {
                AgentStateRepository.update { it.copy(overlayVisible = false, highlight = null) }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            ).apply { marginEnd = dp(5) }
        }
        stopButton = stop
        mainRow.addView(stop)

        val collapse = makeChipButton(
            label = "–",
            bgColor = Color.argb(210, 30, 41, 59),
            textColor = Color.rgb(203, 213, 225),
        ) {
            if (latestState.pendingConfirmation == null) {
                AgentStateRepository.setOverlayCollapsed(true)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(34))
        }
        collapseButton = collapse
        mainRow.addView(collapse)

        root.addView(mainRow)

        // Inline Safety Confirmation bar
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
        confirm.addView(allowBtn)

        confirmRow = confirm
        root.addView(confirm)

        // Vertical drag on expanded pill
        var startY = 0
        var startTouchY = 0f
        var dragging = false
        root.setOnTouchListener { _, event ->
            val params = containerParams ?: return@setOnTouchListener false
            val host = containerRoot ?: return@setOnTouchListener false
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
                        pillY = params.y
                        safeUpdateLayout(host, params)
                    }
                    dragging
                }
                else -> false
            }
        }

        pillRoot = root
        return root
    }

    private fun applyStateOnMain(state: AgentUiState) {
        // Force expand if a safety confirmation needs immediate user approval
        val effectiveCollapsed = state.overlayCollapsed && state.pendingConfirmation == null

        // Only show the full-screen glowing edge aura when actively running, listening, confirming, or highlighting
        val edgePhase = if (effectiveCollapsed && state.phase == AgentPhase.IDLE) {
            AgentPhase.IDLE
        } else {
            state.phase
        }
        edgeView?.updateState(edgePhase, state.highlight)
        orbView?.setPhase(state.phase)
        bubbleOrbView?.setPhase(state.phase)

        val borderColor = when (state.phase) {
            AgentPhase.LISTENING -> Color.rgb(34, 211, 238)
            AgentPhase.AWAITING_CONFIRMATION -> Color.rgb(245, 158, 11)
            AgentPhase.DONE -> Color.rgb(16, 185, 129)
            AgentPhase.ERROR -> Color.rgb(244, 63, 94)
            AgentPhase.PAUSED -> Color.rgb(148, 163, 184)
            AgentPhase.IDLE -> Color.rgb(56, 189, 248)
            else -> Color.rgb(99, 102, 241)
        }
        pillBackground?.setStroke(dp(1.5f), borderColor)
        bubbleBg?.setStroke(dp(2f), borderColor)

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
        pauseButton?.text = if (state.phase == AgentPhase.PAUSED) "GO" else "PAUSE"

        micButton?.text = if (state.phase == AgentPhase.LISTENING) "REC..." else "STEER"
        stopButton?.text = when {
            running || state.phase == AgentPhase.LISTENING -> "STOP"
            state.alwaysOnBubble -> "TUCK"
            else -> "HIDE"
        }
        collapseButton?.visibility = if (state.pendingConfirmation == null) View.VISIBLE else View.GONE

        val hasConfirm = state.pendingConfirmation != null
        confirmRow?.visibility = if (hasConfirm) View.VISIBLE else View.GONE

        if (renderedCollapsed != effectiveCollapsed) {
            renderedCollapsed = effectiveCollapsed
            applyLayoutModeOnMain(forceUpdate = true)
        }
    }

    private fun applyLayoutModeOnMain(forceUpdate: Boolean) {
        val params = containerParams ?: return
        val host = containerRoot ?: return
        val bounds = windowManager.currentWindowMetrics.bounds
        val collapsed = renderedCollapsed == true

        bubbleView?.visibility = if (collapsed) View.VISIBLE else View.GONE
        pillRoot?.visibility = if (collapsed) View.GONE else View.VISIBLE

        if (collapsed) {
            val bubbleSize = dp(54)
            params.width = bubbleSize
            params.height = bubbleSize
            params.gravity = Gravity.TOP or Gravity.START
            params.x = if (bubbleOnRightEdge) {
                (bounds.width() - bubbleSize - dp(10)).coerceAtLeast(dp(10))
            } else {
                dp(10)
            }
            params.y = bubbleY.coerceIn(dp(32), (bounds.height() - bubbleSize - dp(48)).coerceAtLeast(dp(32)))
        } else {
            params.width = computePillWidth(bounds.width())
            params.height = WindowManager.LayoutParams.WRAP_CONTENT
            params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            params.x = 0
            params.y = pillY.coerceIn(dp(24), (bounds.height() - dp(160)).coerceAtLeast(dp(48)))
        }

        if (forceUpdate) {
            safeUpdateLayout(host, params)
        }
    }

    private fun detachViews() {
        edgeView?.let { safeRemoveView(it) }
        containerRoot?.let { safeRemoveView(it) }
        edgeView = null
        containerRoot = null
        containerParams = null
        bubbleView = null
        pillRoot = null
    }

    private fun safeUpdateLayout(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Throwable) {
        }
    }

    private fun safeRemoveView(view: View) {
        try {
            windowManager.removeView(view)
        } catch (_: Throwable) {
        }
    }

    private fun computePillWidth(screenWidthPx: Int): Int {
        val margin = dp(20)
        val maxFoldPill = dp(540)
        return (screenWidthPx - margin).coerceIn(dp(290), maxFoldPill)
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = bg
            setPadding(dp(9), 0, dp(9), 0)
            isClickable = true
            isFocusable = false
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int = (value * density).toInt()
    private fun dp(value: Float): Int = (value * density).toInt()
}
