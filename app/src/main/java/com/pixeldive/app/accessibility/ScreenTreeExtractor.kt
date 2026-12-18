package com.pixeldive.app.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.pixeldive.app.agent.ScreenElement

/**
 * Extracts a clean, clickable-first list of UI elements from Android's Accessibility hierarchy.
 *
 * Key improvements for reliable view-tree clicking:
 * 1. Aggregates descendant TextView/ImageView labels onto clickable/editable parent containers
 *    (e.g., Settings rows, Compose clickable boxes, list items) so clickable targets always carry
 *    meaningful human-readable labels instead of generic "LinearLayout".
 * 2. Deduplicates redundant child text nodes inside an already-captured clickable container.
 * 3. Sorts in natural top-to-bottom, left-to-right reading order with interactive nodes prioritized.
 */
object ScreenTreeExtractor {

    private const val MAX_ELEMENTS = 75
    private const val MAX_DEPTH = 26
    private const val OWN_PACKAGE = "com.pixeldive.app"

    fun extract(
        roots: List<AccessibilityNodeInfo>,
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<String, List<ScreenElement>> {
        val interactive = ArrayList<ScreenElement>(MAX_ELEMENTS)
        val informational = ArrayList<ScreenElement>(32)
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
                insideClickableContainer = false,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                seenBounds = seenBounds,
                interactiveOut = interactive,
                infoOut = informational,
            )
        }

        if (activePackage.isEmpty()) {
            activePackage = roots.firstOrNull { it.packageName?.toString() != OWN_PACKAGE }
                ?.packageName?.toString().orEmpty()
        }

        // Sort interactive elements in natural reading order (banded by 48px rows, then left-to-right)
        interactive.sortWith(compareBy<ScreenElement>({ it.top / 48 }, { it.left }))
        informational.sortWith(compareBy<ScreenElement>({ it.top / 48 }, { it.left }))

        // Heavily prioritize clickable/editable elements; fill remaining slots with top informational text
        val combined = ArrayList<ScreenElement>(MAX_ELEMENTS)
        combined.addAll(interactive.take(MAX_ELEMENTS))
        val remaining = (MAX_ELEMENTS - combined.size).coerceAtMost(18)
        if (remaining > 0) {
            combined.addAll(informational.take(remaining))
        }

        // Re-index cleanly 1..N in final prompt order
        val reindexed = combined.mapIndexed { idx, el -> el.copy(id = idx + 1) }
        return activePackage to reindexed
    }

    private fun traverse(
        node: AccessibilityNodeInfo?,
        depth: Int,
        insideClickableContainer: Boolean,
        displayWidth: Int,
        displayHeight: Int,
        seenBounds: MutableSet<String>,
        interactiveOut: MutableList<ScreenElement>,
        infoOut: MutableList<ScreenElement>,
    ) {
        if (node == null || depth > MAX_DEPTH) return
        if (!node.isVisibleToUser) return

        val pkg = node.packageName?.toString().orEmpty()
        if (pkg == OWN_PACKAGE) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val isOnScreen = rect.width() > 6 &&
            rect.height() > 6 &&
            rect.right > 0 &&
            rect.bottom > 0 &&
            rect.left < displayWidth &&
            rect.top < displayHeight

        val ownText = node.text?.toString()?.trim().orEmpty()
        val ownDesc = node.contentDescription?.toString()?.trim().orEmpty()
        val resId = node.viewIdResourceName?.trim().orEmpty()
        val cls = node.className?.toString().orEmpty()
        val editable = node.isEditable
        val clickable = node.isClickable ||
            node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
        val scrollable = node.isScrollable

        val isLeafInteractive = clickable || editable
        val isHugeBackgroundContainer = rect.width() >= (displayWidth * 0.96f) &&
            rect.height() >= (displayHeight * 0.80f)

        var emittedClickableContainer = false

        if (isOnScreen && isLeafInteractive && !isHugeBackgroundContainer && node.isEnabled) {
            // Pull text/descriptions from non-clickable descendants so Settings rows & Compose buttons
            // show their full human-readable label on the clickable target itself.
            val aggregatedText = if (ownText.isNotBlank()) {
                ownText
            } else {
                collectSubtreeLabels(node, maxDepth = 5, maxItems = 4)
            }
            val effectiveLabel = aggregatedText.ifBlank { ownDesc }
            val hasUsefulInfo = effectiveLabel.isNotBlank() || resId.isNotBlank() || editable

            if (hasUsefulInfo) {
                val clampedLeft = rect.left.coerceIn(0, displayWidth)
                val clampedTop = rect.top.coerceIn(0, displayHeight)
                val clampedRight = rect.right.coerceIn(0, displayWidth)
                val clampedBottom = rect.bottom.coerceIn(0, displayHeight)
                val dedupKey = "I|$clampedLeft,$clampedTop,$clampedRight,$clampedBottom|${effectiveLabel.take(32)}"

                if (seenBounds.add(dedupKey)) {
                    interactiveOut.add(
                        ScreenElement(
                            id = interactiveOut.size + 1,
                            text = aggregatedText,
                            contentDescription = ownDesc,
                            resourceId = resId,
                            className = cls,
                            left = clampedLeft,
                            top = clampedTop,
                            right = clampedRight,
                            bottom = clampedBottom,
                            clickable = clickable,
                            editable = editable,
                            scrollable = scrollable,
                            checked = readCheckedState(node),
                            enabled = node.isEnabled,
                        ),
                    )
                    emittedClickableContainer = true
                }
            }
        } else if (isOnScreen && !insideClickableContainer) {
            // Keep standalone non-clickable headings/status/WebView markers for context
            val isSpecialSurface = cls.contains("WebView", ignoreCase = true) ||
                cls.contains("SurfaceView", ignoreCase = true) ||
                cls.contains("FlutterView", ignoreCase = true)
            val hasText = ownText.isNotBlank() || ownDesc.isNotBlank()
            if (hasText || isSpecialSurface) {
                val clampedLeft = rect.left.coerceIn(0, displayWidth)
                val clampedTop = rect.top.coerceIn(0, displayHeight)
                val clampedRight = rect.right.coerceIn(0, displayWidth)
                val clampedBottom = rect.bottom.coerceIn(0, displayHeight)
                val dedupKey = "T|$clampedLeft,$clampedTop|${ownText.take(28)}|${ownDesc.take(28)}"
                if (seenBounds.add(dedupKey)) {
                    infoOut.add(
                        ScreenElement(
                            id = infoOut.size + 1,
                            text = ownText,
                            contentDescription = ownDesc,
                            resourceId = resId,
                            className = cls,
                            left = clampedLeft,
                            top = clampedTop,
                            right = clampedRight,
                            bottom = clampedBottom,
                            clickable = false,
                            editable = false,
                            scrollable = scrollable,
                            checked = readCheckedState(node),
                            enabled = node.isEnabled,
                        ),
                    )
                }
            }
        }

        // Still descend into children so nested clickable icons (like a switch or trash icon inside a clickable row)
        // are also captured, while suppressing redundant static child TextViews.
        val childCount = node.childCount
        val childInsideClickable = insideClickableContainer || emittedClickableContainer
        for (i in 0 until childCount) {
            val child = node.getChild(i) ?: continue
            traverse(
                node = child,
                depth = depth + 1,
                insideClickableContainer = childInsideClickable,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                seenBounds = seenBounds,
                interactiveOut = interactiveOut,
                infoOut = infoOut,
            )
        }
    }

    /**
     * Collects concise visible text/contentDescription from non-clickable descendants of a
     * clickable container (like a Settings row with title + summary).
     */
    private fun collectSubtreeLabels(
        root: AccessibilityNodeInfo,
        maxDepth: Int,
        maxItems: Int,
    ): String {
        val parts = LinkedHashSet<String>()

        fun walk(n: AccessibilityNodeInfo, d: Int) {
            if (d > maxDepth || parts.size >= maxItems) return
            for (i in 0 until n.childCount) {
                if (parts.size >= maxItems) return
                val child = n.getChild(i) ?: continue
                if (!child.isVisibleToUser) continue
                // Don't swallow text belonging to a separate nested clickable button/switch
                val childClickable = child.isClickable || child.isEditable
                if (!childClickable) {
                    val t = child.text?.toString()?.trim().orEmpty()
                    val desc = child.contentDescription?.toString()?.trim().orEmpty()
                    if (t.isNotBlank()) {
                        parts.add(t.take(48))
                    } else if (desc.isNotBlank()) {
                        parts.add(desc.take(48))
                    }
                    walk(child, d + 1)
                }
            }
        }

        walk(root, 0)
        return parts.joinToString(" | ")
    }

    @Suppress("DEPRECATION")
    private fun readCheckedState(node: AccessibilityNodeInfo): Boolean? {
        return if (node.isCheckable) node.isChecked else null
    }
}
