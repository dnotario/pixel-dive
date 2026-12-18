package com.pixeldive.app.agent

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

object AgentProtocol {

    /**
     * JSON Schema passed to LiteRT-LM LLGuidance constrained decoding so Gemma 4 always emits
     * a syntactically valid, predictable action object.
     */
    val ACTION_JSON_SCHEMA: String = """
        {
          "type": "object",
          "properties": {
            "thought": { "type": "string" },
            "narration": { "type": "string" },
            "action": {
              "type": "string",
              "enum": [
                "tap_node",
                "tap_point",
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
            "x": { "type": ["integer", "null"] },
            "y": { "type": ["integer", "null"] },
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
        You are PixelDive, an ultra-fast on-device AI assistant controlling a Google Pixel Fold directly.
        You see the current Android UI elements (each with an integer id and [x,y] center on a 0-1000 normalized grid) and optionally a live screenshot.
        Pick ONE concise next action to accomplish the user's goal.

        Rules:
        - Always write a short, friendly 3-10 word "narration" explaining what you are doing right now (shown live on the user's overlay).
        - Prefer "open_app" with app_name when you need to jump straight to an installed app (e.g., Settings, Chrome, Maps, Messages, Clock, Calendar).
        - Prefer "tap_node" with a valid node_id from the current screen list whenever the element exists.
        - Use "tap_point" with normalized x,y (0..1000 where 0,0 is top-left and 1000,1000 is bottom-right) when tapping visual elements or icons from the screenshot not listed in the UI tree.
        - Use "type_text" with node_id, text, and submit=true if you want to press search/enter after typing.
        - Use "look" ONLY if no screenshot was attached and you need to visually inspect the screen to decide.
        - Set needs_confirmation=true before sending messages/emails, making purchases/payments, deleting data, or granting system permissions.
        - When the goal is complete, return action="done" with a clear summary. If stuck or you need user input, return action="ask_user" with summary.
        - Respond ONLY with a single JSON object matching the required schema.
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
                snapshot.elements.size < 6 || labeledInteractive < 3 || hasWebViewOrCanvas
            }
        }
    }

    fun formatStepPrompt(
        goal: String,
        step: Int,
        maxSteps: Int,
        snapshot: ScreenSnapshot,
        recentHistory: List<String>,
        screenshotAttached: Boolean,
    ): String {
        val sb = StringBuilder(2048)
        sb.append("GOAL: ").append(goal).append('\n')
        sb.append("STEP: ").append(step).append('/').append(maxSteps).append('\n')
        sb.append("APP: ").append(snapshot.packageName.ifBlank { "unknown" })
            .append(" | DISPLAY: ").append(snapshot.displayWidth).append('x').append(snapshot.displayHeight)
            .append(if (snapshot.isUnfolded) " (Fold Unfolded)" else " (Fold Cover)")
            .append(if (screenshotAttached) " | SCREENSHOT: ATTACHED" else " | SCREENSHOT: NONE")
            .append('\n')

        if (recentHistory.isNotEmpty()) {
            sb.append("RECENT STEPS:\n")
            recentHistory.takeLast(5).forEach { line ->
                sb.append("- ").append(line).append('\n')
            }
        }

        sb.append("UI ELEMENTS (id | label | flags | norm_center[0..1000]):\n")
        if (snapshot.elements.isEmpty()) {
            sb.append("(none detected — use screenshot coordinates with tap_point or global_action/open_app)\n")
        } else {
            val w = snapshot.displayWidth.coerceAtLeast(1)
            val h = snapshot.displayHeight.coerceAtLeast(1)
            snapshot.elements.forEach { el ->
                val nx = ((el.centerX * 1000L) / w).toInt().coerceIn(0, 1000)
                val ny = ((el.centerY * 1000L) / h).toInt().coerceIn(0, 1000)
                val flags = buildList {
                    if (el.editable) add("edit")
                    if (el.clickable) add("click")
                    if (el.scrollable) add("scroll")
                    if (el.checked == true) add("checked")
                    if (el.checked == false) add("unchecked")
                }.joinToString(",")
                val label = el.displayLabel.replace('\n', ' ').take(60)
                sb.append('[').append(el.id).append("] ")
                    .append('"').append(label).append('"')
                if (flags.isNotEmpty()) sb.append(" (").append(flags).append(')')
                sb.append(" @").append(nx).append(',').append(ny).append('\n')
            }
        }
        sb.append("Return next action JSON.")
        return sb.toString()
    }

    fun parseDecision(rawText: String): AgentDecision {
        val cleaned = extractJsonObject(rawText)
        val obj: JsonObject = JsonParser.parseString(cleaned).asJsonObject
        return AgentDecision(
            thought = obj.optString("thought") ?: "",
            narration = obj.optString("narration")?.takeIf { it.isNotBlank() } ?: "Working on your request...",
            action = (obj.optString("action") ?: "wait").lowercase(Locale.US).trim(),
            nodeId = obj.optInt("node_id"),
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

    fun scaleNormalizedCoordinate(norm: Int, dimensionPx: Int): Float {
        val clamped = norm.coerceIn(0, 1000)
        val maxPx = (dimensionPx - 1).coerceAtLeast(1)
        return (clamped / 1000f) * maxPx
    }

    fun isSensitiveAction(
        decision: AgentDecision,
        targetElement: ScreenElement?,
        activePackageName: String,
    ): Boolean {
        if (decision.needsConfirmation) return true
        if (decision.action !in setOf("tap_node", "tap_point", "type_text")) return false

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

        // 1. Exact label match
        installedApps.entries.firstOrNull { it.key.lowercase(Locale.US) == normalizedQuery }
            ?.let { return it.key to it.value }

        // 2. Prefix match
        installedApps.entries.firstOrNull { it.key.lowercase(Locale.US).startsWith(normalizedQuery) }
            ?.let { return it.key to it.value }

        // 3. Contains match (prefer shortest label for precision, e.g., "Settings" over "Google Settings Helper")
        installedApps.entries
            .filter { it.key.lowercase(Locale.US).contains(normalizedQuery) }
            .minByOrNull { it.key.length }
            ?.let { return it.key to it.value }

        // 4. Package name contains query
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
}
