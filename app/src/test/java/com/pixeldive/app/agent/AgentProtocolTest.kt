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
              "narration": "Tapping Display & touch",
              "action": "tap_node",
              "node_id": 4,
              "needs_confirmation": false
            }
            ```
        """.trimIndent()

        val decision = AgentProtocol.parseDecision(raw)
        assertEquals("tap_node", decision.action)
        assertEquals(4, decision.nodeId)
        assertEquals("Tapping Display & touch", decision.narration)
        assertFalse(decision.needsConfirmation)
    }

    @Test
    fun scaleNormalizedCoordinate_adaptsToFoldedAndUnfoldedDisplays() {
        // Cover screen ~1080px wide vs Unfolded inner screen ~2076px wide
        assertEquals(539.5f, AgentProtocol.scaleNormalizedCoordinate(500, 1080), 0.1f)
        assertEquals(1037.5f, AgentProtocol.scaleNormalizedCoordinate(500, 2076), 0.1f)
        assertEquals(0f, AgentProtocol.scaleNormalizedCoordinate(-50, 2076), 0.01f)
        assertEquals(2075f, AgentProtocol.scaleNormalizedCoordinate(1500, 2076), 0.01f)
    }

    @Test
    fun isSensitiveAction_catchesDestructiveButtonsAndPaymentApps() {
        val sendButton = ScreenElement(
            id = 7,
            text = "Send",
            contentDescription = "Send message",
            resourceId = "com.google.android.apps.messaging:id/send_message_button",
            className = "android.widget.ImageView",
            left = 900,
            top = 1800,
            right = 1040,
            bottom = 1940,
            clickable = true,
            editable = false,
            scrollable = false,
            checked = null,
            enabled = true,
        )
        val tapSend = AgentDecision(narration = "Sending message", action = "tap_node", nodeId = 7)
        assertTrue(AgentProtocol.isSensitiveAction(tapSend, sendButton, "com.google.android.apps.messaging"))

        val benignButton = sendButton.copy(text = "Display & touch", contentDescription = "", resourceId = "title")
        val tapDisplay = AgentDecision(narration = "Opening Display settings", action = "tap_node", nodeId = 7)
        assertFalse(AgentProtocol.isSensitiveAction(tapDisplay, benignButton, "com.android.settings"))

        // Any tap inside Google Wallet triggers confirmation
        assertTrue(AgentProtocol.isSensitiveAction(tapDisplay, benignButton, "com.google.android.apps.walletnfcrel"))
    }

    @Test
    fun shouldAttachScreenshot_triggersAutomaticallyInHybridModeForWebViewsOrSparseTrees() {
        val sparse = ScreenSnapshot(
            packageName = "com.example.game",
            displayWidth = 2076,
            displayHeight = 2152,
            isUnfolded = true,
            elements = emptyList(),
        )
        assertTrue(AgentProtocol.shouldAttachScreenshot(sparse, VisionMode.HYBRID, forceVision = false))
        assertFalse(AgentProtocol.shouldAttachScreenshot(sparse, VisionMode.TREE_ONLY, forceVision = false))
        assertTrue(AgentProtocol.shouldAttachScreenshot(sparse, VisionMode.TREE_ONLY, forceVision = true))
    }

    @Test
    fun findBestMatchingApp_matchesExactPrefixAndContains() {
        val apps = mapOf(
            "Settings" to "com.android.settings",
            "Google Settings Helper" to "com.google.settings.helper",
            "Chrome" to "com.android.chrome",
            "Messages" to "com.google.android.apps.messaging",
        )
        val settings = AgentProtocol.findBestMatchingApp("settings", apps)
        assertNotNull(settings)
        assertEquals("com.android.settings", settings?.second)

        val chrome = AgentProtocol.findBestMatchingApp("chrom", apps)
        assertEquals("com.android.chrome", chrome?.second)
    }
}
