package com.pixeldive.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.pixeldive.app.agent.AgentProtocol
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.ScreenElement
import com.pixeldive.app.agent.ScreenSnapshot
import com.pixeldive.app.overlay.LiveOverlayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.abs

class PixelDiveAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var overlayController: LiveOverlayController? = null

    @Volatile
    private var lastContentChangeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val wm = getSystemService(WindowManager::class.java)
        overlayController = LiveOverlayController(this, wm)

        val (w, h, unfolded) = currentDisplayMetrics()
        val alwaysOn = AgentStateRepository.state.value.alwaysOnBubble
        AgentStateRepository.update {
            it.copy(
                accessibilityConnected = true,
                isUnfolded = unfolded,
                overlayVisible = if (alwaysOn) true else it.overlayVisible,
                overlayCollapsed = if (alwaysOn && !it.isRunning) true else it.overlayCollapsed,
            )
        }

        if (alwaysOn) {
            try {
                com.pixeldive.app.service.AgentForegroundService.showOverlay(this, collapsed = true)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not auto-start AgentForegroundService for Always-On bubble", t)
            }
        }

        serviceScope.launch {
            AgentStateRepository.state.collectLatest { uiState ->
                overlayController?.updateState(uiState)
            }
        }
        Log.i(TAG, "PixelDiveAccessibilityService connected (${w}x${h}, unfolded=$unfolded)")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg == packageName) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) {
            lastContentChangeMs = System.currentTimeMillis()
            if (pkg.isNotBlank() && pkg != "com.android.systemui") {
                AgentStateRepository.update { it.copy(activePackageName = pkg) }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (_, _, unfolded) = currentDisplayMetrics()
        AgentStateRepository.update { it.copy(isUnfolded = unfolded) }
        overlayController?.onFoldOrScreenChanged()
    }

    override fun onInterrupt() {
        AgentStateRepository.onStopRequested?.invoke()
    }

    override fun onDestroy() {
        instance = null
        overlayController?.destroy()
        overlayController = null
        serviceScope.cancel()
        AgentStateRepository.update {
            it.copy(
                accessibilityConnected = false,
                overlayVisible = false,
                highlight = null,
            )
        }
        super.onDestroy()
    }

    fun currentDisplayMetrics(): Triple<Int, Int, Boolean> {
        val wm = getSystemService(WindowManager::class.java)
        val bounds = wm.currentWindowMetrics.bounds
        val width = bounds.width().coerceAtLeast(1)
        val height = bounds.height().coerceAtLeast(1)
        val dpWidth = width / resources.displayMetrics.density
        // Pixel Fold inner unfolded display has width >= 600dp
        val isUnfolded = dpWidth >= 600f
        return Triple(width, height, isUnfolded)
    }

    fun captureScreenTree(): ScreenSnapshot {
        val (width, height, isUnfolded) = currentDisplayMetrics()
        val roots = activeWindowRoots()
        val (pkg, elements) = ScreenTreeExtractor.extract(roots, width, height)
        return ScreenSnapshot(
            packageName = pkg,
            displayWidth = width,
            displayHeight = height,
            isUnfolded = isUnfolded,
            elements = elements,
        )
    }

    /**
     * Captures the current Pixel Fold display via AccessibilityService.takeScreenshot() (API 30+),
     * scales while preserving aspect ratio AND aligning width/height to multiples of 48 (Gemma 4's
     * vision encoder patch alignment), and returns both the JPEG bytes and encoded image dimensions.
     */
    suspend fun captureScreenshotJpeg(
        maxEdgePx: Int = 768,
        jpegQuality: Int = 82,
    ): Triple<ByteArray, Int, Int>? {
        return withTimeoutOrNull(2500L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(
                        Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                try {
                                    val hwBitmap = Bitmap.wrapHardwareBuffer(
                                        screenshot.hardwareBuffer,
                                        screenshot.colorSpace,
                                    )
                                    screenshot.hardwareBuffer.close()
                                    if (hwBitmap == null) {
                                        if (cont.isActive) cont.resume(null)
                                        return
                                    }
                                    val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                    hwBitmap.recycle()

                                    val scaled = scaleForGemmaVision(swBitmap, maxEdgePx)
                                    if (scaled !== swBitmap) swBitmap.recycle()

                                    val w = scaled.width
                                    val h = scaled.height
                                    val out = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                                    scaled.recycle()

                                    if (cont.isActive) cont.resume(Triple(out.toByteArray(), w, h))
                                } catch (t: Throwable) {
                                    Log.w(TAG, "Screenshot post-processing failed", t)
                                    if (cont.isActive) cont.resume(null)
                                }
                            }

                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "takeScreenshot failed with code=$errorCode")
                                if (cont.isActive) cont.resume(null)
                            }
                        },
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "takeScreenshot threw", t)
                    if (cont.isActive) cont.resume(null)
                }
            }
        }
    }

    /**
     * View-tree-first click: locates the live AccessibilityNodeInfo matching [element] and invokes
     * native ACTION_CLICK on it (or its nearest clickable parent). Falls back to dispatching a
     * touch gesture at the node's exact screen-bounds center if ACTION_CLICK returns false.
     */
    suspend fun clickElement(element: ScreenElement): Pair<Boolean, String> {
        val liveNode = findLiveNodeForElement(element, requireEditable = false)
        if (liveNode != null) {
            var clickableTarget: AccessibilityNodeInfo? = liveNode
            var depth = 0
            while (clickableTarget != null && !clickableTarget.isClickable && depth < 5) {
                clickableTarget = clickableTarget.parent
                depth++
            }
            if (clickableTarget != null && clickableTarget.isClickable) {
                val clicked = clickableTarget.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (clicked) {
                    return true to "a11y_click"
                }
            }
        }
        val tapped = tapAt(element.centerX.toFloat(), element.centerY.toFloat())
        return tapped to if (tapped) "bounds_tap" else "failed"
    }

    suspend fun tapAt(x: Float, y: Float, durationMs: Long = 65L): Boolean {
        val (w, h, _) = currentDisplayMetrics()
        val cx = x.coerceIn(1f, (w - 2).toFloat())
        val cy = y.coerceIn(1f, (h - 2).toFloat())
        val path = Path().apply { moveTo(cx, cy) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun scroll(direction: String): Boolean {
        val (w, h, _) = currentDisplayMetrics()
        val cx = w * 0.5f
        val cy = h * 0.5f
        val (startX, startY, endX, endY) = when (direction) {
            "down" -> floatArrayOf(cx, h * 0.72f, cx, h * 0.28f)
            "up" -> floatArrayOf(cx, h * 0.28f, cx, h * 0.72f)
            "right" -> floatArrayOf(w * 0.78f, cy, w * 0.22f, cy)
            "left" -> floatArrayOf(w * 0.22f, cy, w * 0.78f, cy)
            else -> floatArrayOf(cx, h * 0.72f, cx, h * 0.28f)
        }
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
        return dispatchGestureAwait(GestureDescription.Builder().addStroke(stroke).build())
    }

    suspend fun typeIntoElement(element: ScreenElement, text: String, submit: Boolean): Boolean {
        // Click/focus the target input via view tree first, then tap bounds if needed
        clickElement(element)
        delay(220L)

        val targetNode = findLiveNodeForElement(element, requireEditable = true)
            ?: findFocusedEditableNode()

        if (targetNode != null) {
            targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val result = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (submit) {
                delay(160L)
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            return result
        }
        return false
    }

    fun executeGlobalActionByName(name: String): Boolean {
        val actionId = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(actionId)
    }

    fun openAppByName(query: String): Pair<Boolean, String> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val installed = LinkedHashMap<String, String>()
        for (info in resolveInfos) {
            val label = info.loadLabel(pm).toString().trim()
            val pkg = info.activityInfo?.packageName.orEmpty()
            if (label.isNotBlank() && pkg.isNotBlank() && pkg != packageName) {
                installed[label] = pkg
            }
        }
        val match = AgentProtocol.findBestMatchingApp(query, installed)
            ?: return false to "Could not find an installed app matching \"$query\""

        val launchIntent = pm.getLaunchIntentForPackage(match.second)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return false to "No launch intent for ${match.first}"

        startActivity(launchIntent)
        return true to "Opened ${match.first}"
    }

    fun lastUiChangeTimestamp(): Long = lastContentChangeMs

    private fun activeWindowRoots(): List<AccessibilityNodeInfo> {
        return buildList {
            windows?.forEach { window ->
                val root = window.root
                if (root != null && root.packageName?.toString() != packageName) {
                    add(root)
                }
            }
            if (isEmpty()) {
                rootInActiveWindow?.let {
                    if (it.packageName?.toString() != packageName) add(it)
                }
            }
        }
    }

    private fun findLiveNodeForElement(
        element: ScreenElement,
        requireEditable: Boolean,
    ): AccessibilityNodeInfo? {
        val roots = activeWindowRoots()
        val rect = Rect()
        var bestMatch: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        for (root in roots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                if (!cur.isVisibleToUser) continue
                cur.getBoundsInScreen(rect)

                val dx = abs(rect.centerX() - element.centerX)
                val dy = abs(rect.centerY() - element.centerY)
                val dw = abs(rect.width() - element.width)
                val dh = abs(rect.height() - element.height)

                if ((!requireEditable || cur.isEditable) && dx < 80 && dy < 80) {
                    var score = 1000 - (dx + dy) * 4 - (dw + dh)
                    if (cur.isClickable == element.clickable) score += 120
                    if (cur.isEditable == element.editable) score += 150
                    if (element.resourceId.isNotBlank() && cur.viewIdResourceName == element.resourceId) {
                        score += 500
                    }
                    if (element.text.isNotBlank() && cur.text?.toString()?.trim() == element.text) {
                        score += 350
                    }
                    if (score > bestScore) {
                        bestScore = score
                        bestMatch = cur
                    }
                }

                for (i in 0 until cur.childCount) {
                    cur.getChild(i)?.let { queue.add(it) }
                }
            }
        }
        return bestMatch
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        for (root in activeWindowRoots()) {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let {
                if (it.isEditable) return it
            }
        }
        return null
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription): Boolean {
        return withTimeoutOrNull(1800L) {
            suspendCancellableCoroutine { cont ->
                val dispatched = dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    },
                    null,
                )
                if (!dispatched && cont.isActive) cont.resume(false)
            }
        } ?: false
    }

    /**
     * Scales screenshots while preserving aspect ratio and rounding dimensions to multiples of 48
     * for Gemma 4's patch-based vision encoder.
     */
    private fun scaleForGemmaVision(src: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        val ratio = if (maxDim > maxEdge) maxEdge.toFloat() / maxDim.toFloat() else 1f
        val rawW = (src.width * ratio).toInt().coerceAtLeast(48)
        val rawH = (src.height * ratio).toInt().coerceAtLeast(48)
        val alignedW = ((rawW / 48) * 48).coerceAtLeast(48)
        val alignedH = ((rawH / 48) * 48).coerceAtLeast(48)
        if (alignedW == src.width && alignedH == src.height) return src
        return Bitmap.createScaledBitmap(src, alignedW, alignedH, true)
    }

    companion object {
        private const val TAG = "PixelDiveA11y"

        @Volatile
        var instance: PixelDiveAccessibilityService? = null
            private set
    }
}
