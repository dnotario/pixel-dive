package com.pixeldive.app.agent

enum class AgentPhase(val badge: String) {
    IDLE("READY"),
    LOADING_MODEL("LOADING MODEL"),
    LISTENING("LISTENING"),
    OBSERVING("WATCHING SCREEN"),
    THINKING("THINKING"),
    ACTING("ACTING"),
    AWAITING_CONFIRMATION("CONFIRM ACTION"),
    PAUSED("PAUSED"),
    DONE("DONE"),
    ERROR("ERROR"),
}

enum class VisionMode(val label: String, val description: String) {
    HYBRID(
        label = "Hybrid (Fastest)",
        description = "Uses the live UI tree first and attaches screenshots automatically for visual or unlabeled screens.",
    ),
    ALWAYS_VISION(
        label = "Always Vision",
        description = "Sends a live screenshot + UI tree to Gemma 4 on every step (closest to Skydive).",
    ),
    TREE_ONLY(
        label = "UI Tree Only",
        description = "Text-only Accessibility tree for maximum speed and lowest battery use.",
    ),
}

enum class BackendMode(val label: String) {
    GPU("GPU (OpenCL)"),
    CPU("CPU"),
}

data class ScreenElement(
    val id: Int,
    val text: String,
    val contentDescription: String,
    val resourceId: String,
    val className: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val checked: Boolean?,
    val enabled: Boolean,
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    val displayLabel: String
        get() = when {
            text.isNotBlank() -> text
            contentDescription.isNotBlank() -> contentDescription
            resourceId.isNotBlank() -> resourceId.substringAfterLast('/')
            else -> className.substringAfterLast('.')
        }
}

data class ScreenSnapshot(
    val packageName: String,
    val displayWidth: Int,
    val displayHeight: Int,
    val isUnfolded: Boolean,
    val elements: List<ScreenElement>,
    val screenshotJpeg: ByteArray? = null,
    val screenshotWidth: Int = 0,
    val screenshotHeight: Int = 0,
    val capturedAtMs: Long = System.currentTimeMillis(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ScreenSnapshot) return false
        return packageName == other.packageName &&
            displayWidth == other.displayWidth &&
            displayHeight == other.displayHeight &&
            isUnfolded == other.isUnfolded &&
            elements == other.elements &&
            screenshotJpeg.contentEquals(other.screenshotJpeg) &&
            screenshotWidth == other.screenshotWidth &&
            screenshotHeight == other.screenshotHeight &&
            capturedAtMs == other.capturedAtMs
    }

    override fun hashCode(): Int {
        var result = packageName.hashCode()
        result = 31 * result + displayWidth
        result = 31 * result + displayHeight
        result = 31 * result + isUnfolded.hashCode()
        result = 31 * result + elements.hashCode()
        result = 31 * result + (screenshotJpeg?.contentHashCode() ?: 0)
        result = 31 * result + screenshotWidth
        result = 31 * result + screenshotHeight
        result = 31 * result + capturedAtMs.hashCode()
        return result
    }
}

data class AgentDecision(
    val thought: String = "",
    val narration: String = "",
    val action: String = "wait",
    val nodeId: Int? = null,
    val box2d: List<Int>? = null,
    val x: Int? = null,
    val y: Int? = null,
    val text: String? = null,
    val submit: Boolean = false,
    val direction: String? = null,
    val appName: String? = null,
    val globalAction: String? = null,
    val needsConfirmation: Boolean = false,
    val summary: String? = null,
)

data class OverlayHighlight(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val centerX: Float,
    val centerY: Float,
    val label: String,
    val isPointTap: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class PendingConfirmation(
    val title: String,
    val detail: String,
    val decision: AgentDecision,
)

data class StepLogEntry(
    val step: Int,
    val timestampMs: Long = System.currentTimeMillis(),
    val narration: String,
    val actionSummary: String,
    val latencyMs: Long = 0L,
    val usedVision: Boolean = false,
    val isError: Boolean = false,
)

data class ModelDownloadState(
    val isDownloading: Boolean = false,
    val modelLabel: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val error: String? = null,
) {
    val progress: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}

data class AgentUiState(
    val phase: AgentPhase = AgentPhase.IDLE,
    val overlayVisible: Boolean = false,
    val overlayCollapsed: Boolean = false,
    val alwaysOnBubble: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val modelPath: String? = null,
    val modelName: String? = null,
    val modelLoaded: Boolean = false,
    val activeBackendLabel: String = "Not loaded",
    val backendMode: BackendMode = BackendMode.GPU,
    val visionMode: VisionMode = VisionMode.HYBRID,
    val safetyGateEnabled: Boolean = true,
    val speakNarration: Boolean = false,
    val currentGoal: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 15,
    val liveNarration: String = "Tap the mic or type a task to begin.",
    val liveSubtext: String = "100% on-device · Gemma 4",
    val activePackageName: String = "",
    val isUnfolded: Boolean = false,
    val highlight: OverlayHighlight? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val downloadState: ModelDownloadState = ModelDownloadState(),
    val logs: List<StepLogEntry> = emptyList(),
) {
    val isRunning: Boolean
        get() = phase == AgentPhase.OBSERVING ||
            phase == AgentPhase.THINKING ||
            phase == AgentPhase.ACTING ||
            phase == AgentPhase.AWAITING_CONFIRMATION ||
            phase == AgentPhase.LOADING_MODEL ||
            phase == AgentPhase.PAUSED
}
