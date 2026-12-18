package com.pixeldive.app.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale
import kotlin.math.hypot

object AgentProtocol {

    /**
     * Primary schema used whenever the Accessibility view tree has clickable/editable elements.
     * Deliberately excludes raw coordinate clicking so Gemma 4 ALWAYS clicks verified view-tree
     * node IDs instead of guessing noisy or unnormalized coordinates.
     */
    val TREE_FIRST_JSON_SCHEMA: String = """
        {
          "type": "object",
          "properties": {
            "thought": { "type": "string" },
            "narration": { "type": "string" },
            "action": {
              "type": "string",
              "enum": [
                "tap_node",
                "type_text",
                "scroll",
                "open_app",
                "global_action",
                "look",
                "wait",
                "done",
                "ask_user"
              ]
            },
            "node_id": { "type": ["integer", "null"] },
            "text": { "type": ["string", "null"] },
            "submit": { "type": ["boolean", "null"] },
            "direction": { "type": ["string", "null"], "enum": ["up", "down", "left", "right", null] },
            "app_name": { "type": ["string", "null"] },
            "global_action": { "type": ["string", "null"], "enum": ["back", "home", "recents", "notifications", "quick_settings", null] },
            "needs_confirmation": { "type": ["boolean", "null"] },
            "summary": { "type": ["string", "null"] }
          },
          "required": ["narration", "action"]
        }
    """.trimIndent()

    /**
     * Fallback schema used ONLY on sparse/visual-only screens (games, Flutter/Canvas, WebViews
     * with < 2 clickable Accessibility nodes). Uses Gemma 4's native Y-first bounding-box format
     * `box_2d: [ymin, xmin, ymax, xmax]` normalized to 0..1000.
     */
    val VISION_FALLBACK_JSON_SCHEMA: String = """
        {
          "type": "object",
          "properties": {
            "thought": { "type": "string" },
            "narration": { "type": "string" },
            "action": {
              "type": "string",
              "enum": [
                "tap_node",
                "tap_box",
                "type_text",
                "scroll",
                "open_app",
                "global_action",
                "wait",
                "done",
                "ask_user"
              ]
            },
            "node_id": { "type": ["integer", "null"] },
            "box_2d": {
              "type": ["array", "null"],
              "items": { "type": "integer" },
              "minItems": 4,
              "maxItems": 4
            },
            "text": { "type": ["string", "null"] },
            "submit": { "type": ["boolean", "null"] },
            "direction": { "type": ["string", "null"], "enum": ["up", "down", "left", "right", null] },
            "app_name": { "type": ["string", "null"] },
            "global_action": { "type": ["string", "null"], "enum": ["back", "home", "recents", "notifications", "quick_settings", null] },
            "needs_confirmation": { "type": ["boolean", "null"] },
            "summary": { "type": ["string", "null"] }
          },
          "required": ["narration", "action"]
        }
    """.trimIndent()

    val SYSTEM_PROMPT: String = """
        You are PixelDive, a fast on-device AI assistant controlling a Google Pixel Fold.
        You receive a numbered list of real Android UI View Tree elements (and optionally a screenshot for visual context).
        Pick ONE next action to accomplish the user's goal.

        Critical rules:
        - ALWAYS prefer clicking by View Tree ID: use action="tap_node" with the exact integer node_id from the UI ELEMENTS list. Never invent an ID that is not listed.
        - Use action="type_text" with the exact node_id of an [INPUT] element, text to enter, and submit=true to trigger search/enter.
        - Use action="open_app" with app_name to jump directly to any installed app (e.g., Settings, Chrome, Maps, Messages, Clock, Calendar).
        - Use action="scroll" with direction="down" or "up" if the target item is not visible yet.
        - Only when tap_box is allowed (visual-only screen with no matching View Tree node), return box_2d as [ymin, xmin, ymax, xmax] normalized to 0..1000 (y first, x second, 0=top/left, 1000=bottom/right).
        - Write a short, clear 3-10 word "narration" describing what you are doing right now (displayed live on screen).
        - Set needs_confirmation=true before sending messages/emails, paying/buying, deleting data, or granting system permissions.
        - When finished, return action="done" with summary. If stuck or you need user input, return action="ask_user" with summary.
        - Return ONLY a single valid JSON object.
    """.trimIndent()

    private val SENSITIVE_KEYWORDS = listOf(
        "send", "delete", "remove", "erase", "pay", "purchase", "buy", "order",
        "checkout", "place order", "transfer", "confirm payment", "uninstall",
        "factory reset", "format", "allow all", "submit payment", "sign out",
    )

    private val SENSITIVE_PACKAGES = listOf(
        "com.google.android.apps.walletnfcrel",
        "com.venmo",
        "com.paypal",
        "com.squareup.cash",
        "com.chase",
        "com.bankofamerica",
        "com.wellsfargo",
        "com.coinbase",
        "com.robinhood",
        "com.android.vending",
    )

    /**
     * Returns true when the Accessibility view tree has enough clickable/editable nodes that we
     * should lock the schema to View-Tree-Only clicking (`tap_node`) and disallow raw coordinates.
     */
    fun shouldLockToViewTree(snapshot: ScreenSnapshot): Boolean {
        val interactiveCount = snapshot.elements.count { it.clickable || it.editable }
        return interactiveCount >= 2
    }

    fun selectSchema(snapshot: ScreenSnapshot): String {
        return if (shouldLockToViewTree(snapshot)) {
            TREE_FIRST_JSON_SCHEMA
        } else {
            VISION_FALLBACK_JSON_SCHEMA
        }
    }

    fun shouldAttachScreenshot(snapshot: ScreenSnapshot, mode: VisionMode, forceVision: Boolean): Boolean {
        if (forceVision) return true
        return when (mode) {
            VisionMode.ALWAYS_VISION -> true
            VisionMode.TREE_ONLY -> false
            VisionMode.HYBRID -> {
                val labeledInteractive = snapshot.elements.count {
                    (it.clickable || it.editable) && (it.text.isNotBlank() || it.contentDescription.isNotBlank())
                }
                val hasWebViewOrCanvas = snapshot.elements.any {
                    it.className.contains("WebView", ignoreCase = true) ||
                        it.className.contains("SurfaceView", ignoreCase = true) ||
                        it.className.contains("FlutterView", ignoreCase = true)
                }
                snapshot.elements.size < 4 || labeledInteractive < 2 || hasWebViewOrCanvas
            }
        }
    }

    /**
     * Formats the current screen for Gemma 4 without leaking raw display pixel dimensions or
     * numeric coordinates (which confuse small VLMs into emitting unnormalized pixel clicks).
     */
    fun formatStepPrompt(
        goal: String,
        step: Int,
        maxSteps: Int,
        snapshot: ScreenSnapshot,
        recentHistory: List<String>,
        screenshotAttached: Boolean,
    ): String {
        val lockToTree = shouldLockToViewTree(snapshot)
        val sb = StringBuilder(2048)
        sb.append("GOAL: ").append(goal).append('\n')
        sb.append("STEP: ").append(step).append('/').append(maxSteps)
            .append(" | APP: ").append(snapshot.packageName.ifBlank { "unknown" })
            .append(if (snapshot.isUnfolded) " | LAYOUT: Unfolded Dual-Pane" else " | LAYOUT: Cover Screen")
            .append(if (screenshotAttached) " | IMAGE: Attached" else " | IMAGE: None")
            .append('\n')

        if (recentHistory.isNotEmpty()) {
            sb.append("RECENT STEPS:\n")
            recentHistory.takeLast(5).forEach { line ->
                sb.append("- ").append(line).append('\n')
            }
        }

        val interactive = snapshot.elements.filter { it.clickable || it.editable }
        val info = snapshot.elements.filter { !it.clickable && !it.editable }

        sb.append("CLICKABLE / INPUT VIEW TREE ELEMENTS (prefer tap_node or type_text with [id]):\n")
        if (interactive.isEmpty()) {
            sb.append("(none — use open_app, global_action, or tap_box [ymin,xmin,ymax,xmax] 0..1000)\n")
        } else {
            interactive.forEach { el ->
                val kind = when {
                    el.editable -> "INPUT"
                    el.checked == true -> "TOGGLE:ON"
                    el.checked == false -> "TOGGLE:OFF"
                    else -> "CLICK"
                }
                val zone = describeScreenZone(el, snapshot)
                val label = el.displayLabel.replace('\n', ' ').take(72)
                sb.append('[').append(el.id).append("] ")
                    .append(kind).append(" \"")
                    .append(label).append("\" (").append(zone).append(")\n")
            }
        }

        if (info.isNotEmpty()) {
            sb.append("VISIBLE TEXT CONTEXT (not clickable):\n")
            info.take(14).forEach { el ->
                val label = el.displayLabel.replace('\n', ' ').take(64)
                sb.append("- ").append(label).append('\n')
            }
        }

        if (lockToTree) {
            sb.append("Choose the best view-tree node_id (tap_node/type_text), open_app, scroll, global_action, or done.")
        } else {
            sb.append("Choose tap_node if listed, open_app, scroll, or tap_box with box_2d=[ymin,xmin,ymax,xmax] in 0..1000.")
        }
        return sb.toString()
    }

    private fun describeScreenZone(el: ScreenElement, snapshot: ScreenSnapshot): String {
        val w = snapshot.displayWidth.coerceAtLeast(1).toFloat()
        val h = snapshot.displayHeight.coerceAtLeast(1).toFloat()
        val rx = el.centerX / w
        val ry = el.centerY / h
        val vZone = when {
            ry < 0.25f -> "top"
            ry > 0.75f -> "bottom"
            else -> "mid"
        }
        val hZone = when {
            rx < 0.35f -> "left"
            rx > 0.65f -> "right"
            else -> "center"
        }
        return "$vZone-$hZone"
    }

    fun parseDecision(rawText: String): AgentDecision {
        val cleaned = extractJsonObject(rawText)
        val obj: JsonObject = JsonParser.parseString(cleaned).asJsonObject
        val box = obj.optIntList("box_2d") ?: obj.optIntList("bbox")
        return AgentDecision(
            thought = obj.optString("thought") ?: "",
            narration = obj.optString("narration")?.takeIf { it.isNotBlank() } ?: "Working on your request...",
            action = (obj.optString("action") ?: "wait").lowercase(Locale.US).trim(),
            nodeId = obj.optInt("node_id"),
            box2d = box,
            x = obj.optInt("x"),
            y = obj.optInt("y"),
            text = obj.optString("text"),
            submit = obj.optBoolean("submit") ?: false,
            direction = obj.optString("direction")?.lowercase(Locale.US)?.trim(),
            appName = obj.optString("app_name")?.trim(),
            globalAction = obj.optString("global_action")?.lowercase(Locale.US)?.trim(),
            needsConfirmation = obj.optBoolean("needs_confirmation") ?: false,
            summary = obj.optString("summary"),
        )
    }

    fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val fenced = trimmed
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val firstBrace = fenced.indexOf('{')
        val lastBrace = fenced.lastIndexOf('}')
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return fenced.substring(firstBrace, lastBrace + 1)
        }
        return fenced
    }

    /**
     * Resolves Gemma 4's native `box_2d = [ymin, xmin, ymax, xmax]` (or fallback x,y) into exact
     * Pixel display pixels.
     *
     * Handles two common model quirks automatically:
     * 1. Normal Gemma 4 convention: values in 0..1000 normalized to full image width/height.
     * 2. Unnormalized pixel output: if any value exceeds 1000, scales from the encoded screenshot
     *    or native display dimensions instead of blindly clamping to the screen edge.
     */
    fun resolveTargetPixels(
        decision: AgentDecision,
        snapshot: ScreenSnapshot,
    ): Pair<Float, Float>? {
        val displayW = snapshot.displayWidth.coerceAtLeast(1)
        val displayH = snapshot.displayHeight.coerceAtLeast(1)

        val box = decision.box2d
        if (box != null && box.size == 4) {
            val yMin = box[0]
            val xMin = box[1]
            val yMax = box[2]
            val xMax = box[3]
            val rawY = (yMin + yMax) / 2f
            val rawX = (xMin + xMax) / 2f
            return convertRawPairToDisplay(rawX, rawY, maxOf(yMin, xMin, yMax, xMax), snapshot)
        }

        val rx = decision.x
        val ry = decision.y
        if (rx != null && ry != null) {
            return convertRawPairToDisplay(rx.toFloat(), ry.toFloat(), maxOf(rx, ry), snapshot)
        }

        return null
    }

    private fun convertRawPairToDisplay(
        rawX: Float,
        rawY: Float,
        maxCoord: Int,
        snapshot: ScreenSnapshot,
    ): Pair<Float, Float> {
        val displayW = snapshot.displayWidth.coerceAtLeast(1).toFloat()
        val displayH = snapshot.displayHeight.coerceAtLeast(1).toFloat()
        val shotW = snapshot.screenshotWidth
        val shotH = snapshot.screenshotHeight

        return when {
            // Standard normalized 0..1000 grid (Gemma 4 default)
            maxCoord in 0..1000 -> {
                val px = (rawX.coerceIn(0f, 1000f) / 1000f) * (displayW - 1f)
                val py = (rawY.coerceIn(0f, 1000f) / 1000f) * (displayH - 1f)
                px to py
            }
            // Model output raw pixels in the downscaled screenshot's coordinate space
            shotW > 0 && shotH > 0 && rawX <= shotW * 1.05f && rawY <= shotH * 1.05f -> {
                val px = ((rawX / shotW.toFloat()).coerceIn(0f, 1f)) * (displayW - 1f)
                val py = ((rawY / shotH.toFloat()).coerceIn(0f, 1f)) * (displayH - 1f)
                px to py
            }
            // Model output raw native display pixels directly
            else -> {
                rawX.coerceIn(0f, displayW - 1f) to rawY.coerceIn(0f, displayH - 1f)
            }
        }
    }

    fun scaleNormalizedCoordinate(norm: Int, dimensionPx: Int): Float {
        val clamped = norm.coerceIn(0, 1000)
        val maxPx = (dimensionPx - 1).coerceAtLeast(1)
        return (clamped / 1000f) * maxPx
    }

    /**
     * Strong view-tree bias: if a vision coordinate lands inside (or within [maxSnapDistancePx] of)
     * any clickable/editable Accessibility element, snap to that real view-tree node!
     */
    fun snapPointToClickableElement(
        px: Float,
        py: Float,
        elements: List<ScreenElement>,
        maxSnapDistancePx: Float = 140f,
    ): ScreenElement? {
        val interactive = elements.filter { it.clickable || it.editable }
        if (interactive.isEmpty()) return null

        // 1. Direct hit inside bounds (prefer smallest containing node for precision)
        val containing = interactive.filter { el ->
            px >= el.left && px <= el.right && py >= el.top && py <= el.bottom
        }
        if (containing.isNotEmpty()) {
            return containing.minByOrNull { it.width.toLong() * it.height.toLong() }
        }

        // 2. Nearest interactive element within snap radius
        return interactive
            .map { el ->
                val clampedX = px.coerceIn(el.left.toFloat(), el.right.toFloat())
                val clampedY = py.coerceIn(el.top.toFloat(), el.bottom.toFloat())
                val dist = hypot((px - clampedX).toDouble(), (py - clampedY).toDouble()).toFloat()
                el to dist
            }
            .filter { it.second <= maxSnapDistancePx }
            .minByOrNull { it.second }
            ?.first
    }

    /**
     * Recovery helper: if the model called tap_node/type_text with a missing or invalid node_id,
     * try matching the target label mentioned in `narration` (e.g., "Tapping 'Display & touch'")
     * against clickable view-tree elements.
     */
    fun recoverElementFromNarration(
        decision: AgentDecision,
        elements: List<ScreenElement>,
    ): ScreenElement? {
        val interactive = elements.filter { it.clickable || it.editable }
        if (interactive.isEmpty()) return null

        // Extract quoted target if present: Tapping 'Wi-Fi' or Clicking "Search"
        val quoted = Regex("""['"]([^'"]{2,40})['"]""").find(decision.narration)?.groupValues?.getOrNull(1)
            ?.trim()?.lowercase(Locale.US)
        if (!quoted.isNullOrBlank()) {
            interactive.firstOrNull { it.displayLabel.lowercase(Locale.US) == quoted }?.let { return it }
            interactive.firstOrNull { it.displayLabel.lowercase(Locale.US).contains(quoted) }?.let { return it }
        }
        return null
    }

    fun isSensitiveAction(
        decision: AgentDecision,
        targetElement: ScreenElement?,
        activePackageName: String,
    ): Boolean {
        if (decision.needsConfirmation) return true
        if (decision.action !in setOf("tap_node", "tap_box", "tap_point", "type_text")) return false

        val pkgLower = activePackageName.lowercase(Locale.US)
        if (SENSITIVE_PACKAGES.any { pkgLower.startsWith(it) }) return true

        val combinedText = buildString {
            append(decision.narration).append(' ')
            if (targetElement != null) {
                append(targetElement.text).append(' ')
                append(targetElement.contentDescription).append(' ')
                append(targetElement.resourceId)
            }
        }.lowercase(Locale.US)

        return SENSITIVE_KEYWORDS.any { keyword ->
            Regex("\\b${Regex.escape(keyword)}\\b").containsMatchIn(combinedText)
        }
    }

    /**
     * Fuzzy matches a requested app name against installed (label -> packageName) pairs.
     */
    fun findBestMatchingApp(query: String, installedApps: Map<String, String>): Pair<String, String>? {
        val normalizedQuery = query.trim().lowercase(Locale.US)
        if (normalizedQuery.isEmpty() || installedApps.isEmpty()) return null

        installedApps.entries.firstOrNull { it.key.lowercase(Locale.US) == normalizedQuery }
            ?.let { return it.key to it.value }

        installedApps.entries.firstOrNull { it.key.lowercase(Locale.US).startsWith(normalizedQuery) }
            ?.let { return it.key to it.value }

        installedApps.entries
            .filter { it.key.lowercase(Locale.US).contains(normalizedQuery) }
            .minByOrNull { it.key.length }
            ?.let { return it.key to it.value }

        installedApps.entries
            .filter { it.value.lowercase(Locale.US).contains(normalizedQuery) }
            .minByOrNull { it.value.length }
            ?.let { return it.key to it.value }

        return null
    }

    private fun JsonObject.optString(key: String): String? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        return runCatching { el.asString }.getOrNull()
    }

    private fun JsonObject.optInt(key: String): Int? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        return runCatching { el.asInt }.getOrNull()
    }

    private fun JsonObject.optBoolean(key: String): Boolean? {
        val el = get(key) ?: return null
        if (el.isJsonNull) return null
        return runCatching { el.asBoolean }.getOrNull()
    }

    private fun JsonObject.optIntList(key: String): List<Int>? {
        val el = get(key) ?: return null
        if (el.isJsonNull || !el.isJsonArray) return null
        return runCatching {
            el.asJsonArray.map { it.asInt }
        }.getOrNull()
    }
}
