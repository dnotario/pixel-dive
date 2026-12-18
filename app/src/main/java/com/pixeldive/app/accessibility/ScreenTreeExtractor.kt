package com.pixeldive.app.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.pixeldive.app.agent.ScreenElement

/**
 * Extracts a compact, pruned list of meaningful interactive and textual UI nodes from
 * Android's AccessibilityNodeInfo hierarchy while skipping PixelDive's own overlay windows.
 */
object ScreenTreeExtractor {

    private const val MAX_ELEMENTS = 80
    private const val MAX_DEPTH = 24
    private const val OWN_PACKAGE = "com.pixeldive.app"

    fun extract(
        roots: List<AccessibilityNodeInfo>,
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<String, List<ScreenElement>> {
        val collected = ArrayList<ScreenElement>(MAX_ELEMENTS)
        val seenBounds = HashSet<String>()
        var activePackage = ""

        for (root in roots) {
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == OWN_PACKAGE) continue
            if (activePackage.isEmpty() && pkg.isNotBlank() && pkg != "com.android.systemui") {
                activePackage = pkg
            }
            traverse(
                node = root,
                depth = 0,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                seenBounds = seenBounds,
                out = collected,
            )
            if (collected.size >= MAX_ELEMENTS) break
        }

        if (activePackage.isEmpty()) {
            activePackage = roots.firstOrNull { it.packageName?.toString() != OWN_PACKAGE }
                ?.packageName?.toString().orEmpty()
        }

        return activePackage to collected
    }

    private fun traverse(
        node: AccessibilityNodeInfo?,
        depth: Int,
        displayWidth: Int,
        displayHeight: Int,
        seenBounds: MutableSet<String>,
        out: MutableList<ScreenElement>,
    ) {
        if (node == null || depth > MAX_DEPTH || out.size >= MAX_ELEMENTS) return
        if (!node.isVisibleToUser) return

        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == OWN_PACKAGE) return

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val isOnScreen = rect.width() > 4 &&
            rect.height() > 4 &&
            rect.right > 0 &&
            rect.bottom > 0 &&
            rect.left < displayWidth &&
            rect.top < displayHeight

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName?.trim().orEmpty()
        val cls = node.className?.toString().orEmpty()
        val clickable = node.isClickable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        val editable = node.isEditable
        val scrollable = node.isScrollable

        val hasMeaningfulContent = text.isNotBlank() || desc.isNotBlank()
        val isInteresting = isOnScreen && (
            editable ||
                clickable ||
                (scrollable && hasMeaningfulContent) ||
                hasMeaningfulContent ||
                cls.contains("WebView", ignoreCase = true)
            )

        if (isInteresting) {
            val clampedLeft = rect.left.coerceIn(0, displayWidth)
            val clampedTop = rect.top.coerceIn(0, displayHeight)
            val clampedRight = rect.right.coerceIn(0, displayWidth)
            val clampedBottom = rect.bottom.coerceIn(0, displayHeight)

            val dedupKey = "$clampedLeft,$clampedTop,$clampedRight,$clampedBottom|${text.take(24)}|${desc.take(24)}"
            if (seenBounds.add(dedupKey)) {
                out.add(
                    ScreenElement(
                        id = out.size + 1,
                        text = text,
                        contentDescription = desc,
                        resourceId = resId,
                        className = cls,
                        left = clampedLeft,
                        top = clampedTop,
                        right = clampedRight,
                        bottom = clampedBottom,
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        checked = if (node.isCheckable) node.isChecked else null,
                        enabled = node.isEnabled,
                    ),
                )
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_ELEMENTS) break
            val child = node.getChild(i) ?: continue
            traverse(child, depth + 1, displayWidth, displayHeight, seenBounds, out)
        }
    }
}
