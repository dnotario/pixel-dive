package com.pixeldive.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProtocolTest {

    @Test
    fun parseDecision_handlesCleanAndMarkdownWrappedJson() {
        val raw = """
            ```json
            {
              "thought": "Need to open Display settings",
              "narration": "Tapping 'Display & touch'",
              "action": "tap_node",
              "node_id": 4,
              "needs_confirmation": false
            }
            ```
        """.trimIndent()

        val decision = AgentProtocol.parseDecision(raw)
        assertEquals("tap_node", decision.action)
        assertEquals(4, decision.nodeId)
        assertEquals("Tapping 'Display & touch'", decision.narration)
        assertFalse(decision.needsConfirmation)
    }

    @Test
    fun resolveTargetPixels_usesGemma4NativeYFirstBox2d() {
        val snapshot = ScreenSnapshot(
            packageName = "com.example.canvas",
            displayWidth = 2000,
            displayHeight = 2000,
            isUnfolded = true,
            elements = emptyList(),
        )
        // box_2d is [ymin=100, xmin=700, ymax=300, xmax=900] -> center y=200 (top), x=800 (right)
        val decision = AgentProtocol.parseDecision(
            """{"narration":"Tap top right","action":"tap_box","box_2d":[100,700,300,900]}""",
        )
        val pt = AgentProtocol.resolveTargetPixels(decision, snapshot)
        assertNotNull(pt)
        assertEquals(1599.2f, pt!!.first, 1.0f) // x near 80% of 2000
        assertEquals(399.8f, pt.second, 1.0f) // y near 20% of 2000
    }

    @Test
    fun resolveTargetPixels_handlesUnnormalizedPixelOutputInsteadOfClampingToEdge() {
        val snapshot = ScreenSnapshot(
            packageName = "com.example.canvas",
            displayWidth = 2076,
            displayHeight = 2152,
            isUnfolded = true,
            elements = emptyList(),
            screenshotWidth = 720,
            screenshotHeight = 768,
        )
        // Model mistakenly emitted raw native pixel coords > 1000
        val rawNative = AgentDecision(action = "tap_point", x = 1400, y = 1200)
        val pt = AgentProtocol.resolveTargetPixels(rawNative, snapshot)
        assertNotNull(pt)
        assertEquals(1400f, pt!!.first, 0.5f)
        assertEquals(1200f, pt.second, 0.5f)
    }

    @Test
    fun selectSchema_locksToViewTreeWhenInteractiveElementsExist() {
        val el1 = sampleElement(1, "Wi-Fi", 0, 100, 1000, 220)
        val el2 = sampleElement(2, "Display & touch", 0, 240, 1000, 360)
        val rich = ScreenSnapshot(
            packageName = "com.android.settings",
            displayWidth = 2076,
            displayHeight = 2152,
            isUnfolded = true,
            elements = listOf(el1, el2),
        )
        assertTrue(AgentProtocol.shouldLockToViewTree(rich))
        assertEquals(AgentProtocol.TREE_FIRST_JSON_SCHEMA, AgentProtocol.selectSchema(rich))
        assertFalse(AgentProtocol.TREE_FIRST_JSON_SCHEMA.contains("tap_box"))

        val prompt = AgentProtocol.formatStepPrompt(
            goal = "Open Display",
            step = 1,
            maxSteps = 15,
            snapshot = rich,
            recentHistory = emptyList(),
            screenshotAttached = false,
        )
        // Never leak raw pixel dimensions into the prompt
        assertFalse(prompt.contains("2076"))
        assertFalse(prompt.contains("2152"))
        assertTrue(prompt.contains("[2] CLICK \"Display & touch\""))
    }

    @Test
    fun snapPointToClickableElement_snapsNearbyVisionTapToRealViewTreeNode() {
        val displayRow = sampleElement(2, "Display & touch", 40, 500, 1000, 640)
        // Slightly off visual tap (60px above the button) still snaps to the clickable row
        val snapped = AgentProtocol.snapPointToClickableElement(500f, 440f, listOf(displayRow))
        assertNotNull(snapped)
        assertEquals(2, snapped?.id)
    }

    @Test
    fun recoverElementFromNarration_findsNodeWhenNodeIdMissing() {
        val el1 = sampleElement(1, "Network & internet", 0, 100, 1000, 220)
        val el2 = sampleElement(2, "Display & touch", 0, 240, 1000, 360)
        val decision = AgentDecision(narration = "Tapping 'Display & touch'", action = "tap_node", nodeId = null)
        val recovered = AgentProtocol.recoverElementFromNarration(decision, listOf(el1, el2))
        assertNotNull(recovered)
        assertEquals(2, recovered?.id)
    }

    @Test
    fun isSensitiveAction_catchesDestructiveButtonsAndPaymentApps() {
        val sendButton = sampleElement(7, "Send", 900, 1800, 1040, 1940)
        val tapSend = AgentDecision(narration = "Sending message", action = "tap_node", nodeId = 7)
        assertTrue(AgentProtocol.isSensitiveAction(tapSend, sendButton, "com.google.android.apps.messaging"))

        val benignButton = sampleElement(7, "Display & touch", 0, 240, 1000, 360)
        val tapDisplay = AgentDecision(narration = "Opening Display settings", action = "tap_node", nodeId = 7)
        assertFalse(AgentProtocol.isSensitiveAction(tapDisplay, benignButton, "com.android.settings"))
        assertTrue(AgentProtocol.isSensitiveAction(tapDisplay, benignButton, "com.google.android.apps.walletnfcrel"))
    }

    @Test
    fun findBestMatchingApp_matchesExactPrefixAndContains() {
        val apps = mapOf(
            "Settings" to "com.android.settings",
            "Google Settings Helper" to "com.google.settings.helper",
            "Chrome" to "com.android.chrome",
            "Messages" to "com.google.android.apps.messaging",
        )
        assertEquals("com.android.settings", AgentProtocol.findBestMatchingApp("settings", apps)?.second)
        assertEquals("com.android.chrome", AgentProtocol.findBestMatchingApp("chrom", apps)?.second)
    }

    private fun sampleElement(
        id: Int,
        label: String,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ) = ScreenElement(
        id = id,
        text = label,
        contentDescription = "",
        resourceId = "",
        className = "android.widget.LinearLayout",
        left = left,
        top = top,
        right = right,
        bottom = bottom,
        clickable = true,
        editable = false,
        scrollable = false,
        checked = null,
        enabled = true,
    )
}
