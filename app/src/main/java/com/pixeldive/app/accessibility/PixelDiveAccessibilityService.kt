package com.pixeldive.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Path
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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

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
        AgentStateRepository.update {
            it.copy(
                accessibilityConnected = true,
                isUnfolded = unfolded,
            )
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
        val roots = buildList {
            windows?.forEach { window ->
                val root = window.root
                if (root != null) add(root)
            }
            if (isEmpty()) {
                rootInActiveWindow?.let { add(it) }
            }
        }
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
     * Captures the current Pixel Fold display directly via AccessibilityService.takeScreenshot()
     * (API 30+), downscales while preserving exact aspect ratio, and encodes to JPEG bytes
     * for Gemma 4's on-device vision encoder.
     */
    suspend fun captureScreenshotJpeg(maxEdgePx: Int = 768, jpegQuality: Int = 78): ByteArray? {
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

                                    val scaled = scalePreservingAspect(swBitmap, maxEdgePx)
                                    if (scaled !== swBitmap) swBitmap.recycle()

                                    val out = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                                    scaled.recycle()

                                    if (cont.isActive) cont.resume(out.toByteArray())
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
            "down" -> floatArrayOf(cx, h * 0.72f, cx, h * 0.28f) // finger up -> page scrolls down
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
        // First tap the field so it receives focus cleanly
        tapAt(element.centerX.toFloat(), element.centerY.toFloat())
        kotlinx.coroutines.delay(220L)

        val targetNode = findNodeMatching(element)
        val setOk = if (targetNode != null) {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val result = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (submit) {
                kotlinx.coroutines.delay(150L)
                targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }
            result
        } else {
            false
        }
        return setOk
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
            val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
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

    private fun findNodeMatching(element: ScreenElement): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = android.graphics.Rect()
        var bestEditable: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            cur.getBoundsInScreen(rect)
            val overlap = rect.contains(element.centerX, element.centerY)
            if (overlap && cur.isEditable) return cur
            if (cur.isFocused && cur.isEditable) bestEditable = cur
            for (i in 0 until cur.childCount) {
                cur.getChild(i)?.let { queue.add(it) }
            }
        }
        return bestEditable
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

    private fun scalePreservingAspect(src: Bitmap, maxEdge: Int): Bitmap {
        val maxDim = maxOf(src.width, src.height)
        if (maxDim <= maxEdge) return src
        val ratio = maxEdge.toFloat() / maxDim.toFloat()
        val dstW = (src.width * ratio).toInt().coerceAtLeast(1)
        val dstH = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, dstW, dstH, true)
    }

    companion object {
        private const val TAG = "PixelDiveA11y"

        @Volatile
        var instance: PixelDiveAccessibilityService? = null
            private set
    }
}
