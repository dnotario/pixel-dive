package com.pixeldive.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pixeldive.app.MainActivity
import com.pixeldive.app.PixelDiveApp
import com.pixeldive.app.R
import com.pixeldive.app.accessibility.PixelDiveAccessibilityService
import com.pixeldive.app.agent.AgentDecision
import com.pixeldive.app.agent.AgentPhase
import com.pixeldive.app.agent.AgentProtocol
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.OverlayHighlight
import com.pixeldive.app.agent.PendingConfirmation
import com.pixeldive.app.agent.ScreenSnapshot
import com.pixeldive.app.agent.StepLogEntry
import com.pixeldive.app.llm.Gemma4Engine
import com.pixeldive.app.llm.ModelDownloader
import com.pixeldive.app.voice.OnDeviceVoiceController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the on-device Gemma 4 engine, background-safe resumable model
 * downloads, and the real-time screen-control + voice-steering loop.
 */
class AgentForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var gemmaEngine: Gemma4Engine
    private lateinit var voiceController: OnDeviceVoiceController

    private var activeTaskJob: Job? = null
    private var downloadJob: Job? = null

    @Volatile
    private var isPaused: Boolean = false

    override fun onCreate() {
        super.onCreate()
        gemmaEngine = Gemma4Engine(applicationContext)
        voiceController = OnDeviceVoiceController(applicationContext)

        AgentStateRepository.onStopRequested = { stopCurrentTask("Stopped by you.") }
        AgentStateRepository.onPauseToggleRequested = { togglePause() }
        AgentStateRepository.onMicRequested = { handleMicToggle() }
        AgentStateRepository.onRunGoalRequested = { goal -> startGoal(goal) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        when (intent?.action) {
            ACTION_SHOW_OVERLAY -> {
                val startCollapsed = intent.getBooleanExtra(EXTRA_COLLAPSED, false)
                AgentStateRepository.update {
                    it.copy(
                        overlayVisible = true,
                        overlayCollapsed = if (it.isRunning) it.overlayCollapsed else startCollapsed,
                        phase = if (it.isRunning) it.phase else AgentPhase.IDLE,
                        liveNarration = if (it.isRunning) it.liveNarration else "Ready — tap STEER or long-press bubble to speak.",
                        liveSubtext = buildSubtext(),
                    )
                }
            }
            ACTION_START_GOAL -> {
                val goal = intent.getStringExtra(EXTRA_GOAL)?.trim().orEmpty()
                if (goal.isNotBlank()) {
                    startGoal(goal)
                }
            }
            ACTION_PRELOAD_MODEL -> {
                preloadModel()
            }
            ACTION_START_VOICE -> {
                AgentStateRepository.update { it.copy(overlayVisible = true, overlayCollapsed = false) }
                handleMicToggle()
            }
            ACTION_DOWNLOAD_PRESET -> {
                val presetId = intent.getStringExtra(EXTRA_PRESET_ID).orEmpty()
                val preset = ModelDownloader.presetById(presetId)
                if (preset != null) {
                    startPresetDownload(preset)
                }
            }
            ACTION_IMPORT_MODEL -> {
                val uriStr = intent.getStringExtra(EXTRA_URI)
                if (!uriStr.isNullOrBlank()) {
                    startModelImport(Uri.parse(uriStr))
                }
            }
            ACTION_CANCEL_DOWNLOAD -> {
                downloadJob?.cancel()
                downloadJob = null
                updateNotification("PixelDive On-Device Active", "Download paused — partial file kept for resume.")
            }
            ACTION_STOP -> {
                stopCurrentTask("Stopped.")
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeTaskJob?.cancel()
        downloadJob?.cancel()
        AgentStateRepository.onStopRequested = null
        AgentStateRepository.onPauseToggleRequested = null
        AgentStateRepository.onMicRequested = null
        AgentStateRepository.onRunGoalRequested = null
        voiceController.release()
        serviceScope.launch { gemmaEngine.close() }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        startForeground(
            NOTIFICATION_ID,
            buildNotification("PixelDive On-Device Active", "Gemma 4 local screen controller is ready."),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    }

    private fun buildNotification(title: String, text: String, progress: Int = -1): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, PixelDiveApp.CHANNEL_AGENT)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .apply {
                if (progress in 0..100) {
                    setProgress(100, progress, false)
                }
            }
            .build()
    }

    private fun updateNotification(title: String, text: String, progress: Int = -1) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, progress))
    }

    private fun startPresetDownload(preset: com.pixeldive.app.llm.GemmaModelPreset) {
        downloadJob?.cancel()
        downloadJob = serviceScope.launch {
            updateNotification("Downloading ${preset.title}", "Connecting to Hugging Face...", 0)
            var lastNotifMs = 0L
            val result = ModelDownloader.downloadPreset(applicationContext, preset) { downloaded, total ->
                val now = System.currentTimeMillis()
                if (now - lastNotifMs >= 1000L) {
                    lastNotifMs = now
                    val dlMb = downloaded / (1024L * 1024L)
                    if (total > 0L) {
                        val totMb = total / (1024L * 1024L)
                        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        updateNotification("Downloading ${preset.title}", "$dlMb / $totMb MB ($pct%)", pct)
                    } else {
                        updateNotification("Downloading ${preset.title}", "$dlMb MB downloaded...")
                    }
                }
            }
            if (result.isSuccess) {
                updateNotification("PixelDive Ready", "${preset.fileName} downloaded & saved on device.")
            } else {
                updateNotification("PixelDive Download Paused", "Partial progress saved — open PixelDive to resume.")
            }
        }
    }

    private fun startModelImport(uri: Uri) {
        downloadJob?.cancel()
        downloadJob = serviceScope.launch {
            updateNotification("Importing local model", "Copying .litertlm file into PixelDive storage...")
            val result = ModelDownloader.importLocalModel(applicationContext, uri)
            if (result.isSuccess) {
                updateNotification("PixelDive Ready", "Model imported & ready for offline use.")
            } else {
                updateNotification("PixelDive Import Failed", result.exceptionOrNull()?.message ?: "Error")
            }
        }
    }

    private fun preloadModel() {
        val state = AgentStateRepository.state.value
        val modelPath = state.modelPath ?: return
        serviceScope.launch {
            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.LOADING_MODEL,
                    liveNarration = "Loading ${it.modelName ?: "Gemma 4"} onto Pixel GPU...",
                    liveSubtext = "100% on-device · LiteRT-LM",
                )
            }
            try {
                val backend = gemmaEngine.ensureLoaded(modelPath, state.backendMode)
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.IDLE,
                        modelLoaded = true,
                        activeBackendLabel = backend,
                        liveNarration = "Gemma 4 is warm and ready!",
                        liveSubtext = "$backend · ${it.visionMode.label}",
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to preload model", t)
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.ERROR,
                        modelLoaded = false,
                        liveNarration = "Model load failed: ${t.message?.take(70)}",
                        liveSubtext = "Check model file and GPU/CPU setting",
                    )
                }
            }
        }
    }

    private fun handleMicToggle() {
        if (voiceController.isListening) {
            voiceController.stopListening()
            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.IDLE,
                    liveNarration = "Listening cancelled.",
                )
            }
            return
        }

        val priorState = AgentStateRepository.state.value
        val wasRunning = priorState.isRunning
        val priorGoal = priorState.currentGoal

        // Interrupt any running loop so voice can immediately steer PixelDive!
        activeTaskJob?.cancel()
        AgentStateRepository.cancelPendingConfirmation()
        voiceController.stopSpeaking()

        AgentStateRepository.update {
            it.copy(
                overlayVisible = true,
                overlayCollapsed = false,
                phase = AgentPhase.LISTENING,
                highlight = null,
                liveNarration = if (wasRunning) "Steering... say your correction" else "Listening... tell me what to do",
                liveSubtext = "On-device speech · Speak naturally",
            )
        }

        voiceController.startListening(
            onPartial = { partial ->
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.LISTENING,
                        liveNarration = "\"$partial\"",
                    )
                }
            },
            onFinal = { transcript ->
                val lower = transcript.lowercase()
                if (lower == "stop" || lower == "cancel" || lower == "never mind") {
                    stopCurrentTask("Stopped by voice command.")
                } else {
                    val effectiveGoal = if (wasRunning && priorGoal.isNotBlank() && !lower.startsWith("open ")) {
                        "$priorGoal — Steering update: $transcript"
                    } else {
                        transcript
                    }
                    startGoal(effectiveGoal)
                }
            },
            onError = { errMsg ->
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.IDLE,
                        liveNarration = errMsg,
                        liveSubtext = buildSubtext(),
                    )
                }
            },
        )
    }

    private fun togglePause() {
        isPaused = !isPaused
        AgentStateRepository.update {
            it.copy(
                phase = if (isPaused) AgentPhase.PAUSED else AgentPhase.OBSERVING,
                liveNarration = if (isPaused) "Paused — tap RESUME to continue." else "Resuming...",
            )
        }
    }

    private fun stopCurrentTask(reason: String) {
        isPaused = false
        voiceController.stopListening()
        voiceController.stopSpeaking()
        AgentStateRepository.cancelPendingConfirmation()
        activeTaskJob?.cancel()
        activeTaskJob = null
        AgentStateRepository.update {
            it.copy(
                phase = AgentPhase.IDLE,
                highlight = null,
                pendingConfirmation = null,
                liveNarration = reason,
                liveSubtext = buildSubtext(),
            )
        }
    }

    private fun startGoal(goal: String) {
        activeTaskJob?.cancel()
        AgentStateRepository.cancelPendingConfirmation()
        isPaused = false

        activeTaskJob = serviceScope.launch {
            runAgentLoop(goal)
        }
    }

    private suspend fun runAgentLoop(goal: String) {
        val a11y = PixelDiveAccessibilityService.instance
        if (a11y == null) {
            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.ERROR,
                    liveNarration = "Enable PixelDive Accessibility Service first.",
                    liveSubtext = "Open Setup in PixelDive app",
                )
            }
            return
        }

        val initialState = AgentStateRepository.state.value
        val modelPath = initialState.modelPath
        if (modelPath.isNullOrBlank()) {
            AgentStateRepository.update {
                it.copy(
                    overlayVisible = true,
                    phase = AgentPhase.ERROR,
                    liveNarration = "No Gemma 4 .litertlm model selected yet.",
                    liveSubtext = "Download or pick a model in PixelDive",
                )
            }
            return
        }

        AgentStateRepository.update {
            it.copy(
                overlayVisible = true,
                currentGoal = goal,
                currentStep = 0,
                highlight = null,
                phase = if (gemmaEngine.isLoaded) AgentPhase.OBSERVING else AgentPhase.LOADING_MODEL,
                liveNarration = if (gemmaEngine.isLoaded) "Starting: $goal" else "Loading Gemma 4 on-device...",
                liveSubtext = buildSubtext(),
            )
        }

        try {
            val backend = gemmaEngine.ensureLoaded(modelPath, initialState.backendMode)
            AgentStateRepository.update {
                it.copy(modelLoaded = true, activeBackendLabel = backend)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.ERROR,
                    liveNarration = "Failed to load Gemma 4: ${t.message?.take(70)}",
                    liveSubtext = "Try CPU mode or verify model file",
                )
            }
            return
        }

        val maxSteps = AgentStateRepository.state.value.maxSteps
        val history = mutableListOf<String>()
        var forceVisionNext = false

        try {
            for (step in 1..maxSteps) {
                while (isPaused && serviceScope.isActive) {
                    delay(180L)
                }
                if (!serviceScope.isActive) break

                val liveService = PixelDiveAccessibilityService.instance
                    ?: error("Accessibility service disconnected")

                // Clear target highlight so screenshots show an uncluttered view
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.OBSERVING,
                        currentStep = step,
                        highlight = null,
                        liveNarration = "Looking at your screen...",
                        liveSubtext = buildSubtext(),
                    )
                }

                val treeSnapshot = liveService.captureScreenTree()
                val visionMode = AgentStateRepository.state.value.visionMode
                val attachVision = AgentProtocol.shouldAttachScreenshot(
                    snapshot = treeSnapshot,
                    mode = visionMode,
                    forceVision = forceVisionNext,
                )
                forceVisionNext = false

                val screenshotResult = if (attachVision) {
                    liveService.captureScreenshotJpeg(maxEdgePx = 768, jpegQuality = 82)
                } else {
                    null
                }

                val screenshotBytes = screenshotResult?.first
                val snapshot = treeSnapshot.copy(
                    screenshotJpeg = screenshotBytes,
                    screenshotWidth = screenshotResult?.second ?: 0,
                    screenshotHeight = screenshotResult?.third ?: 0,
                )
                val prompt = AgentProtocol.formatStepPrompt(
                    goal = goal,
                    step = step,
                    maxSteps = maxSteps,
                    snapshot = snapshot,
                    recentHistory = history,
                    screenshotAttached = screenshotBytes != null,
                )
                val activeSchema = AgentProtocol.selectSchema(snapshot)

                val appShort = shortAppLabel(snapshot.packageName)
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.THINKING,
                        isUnfolded = snapshot.isUnfolded,
                        activePackageName = snapshot.packageName,
                        liveNarration = if (screenshotBytes != null) {
                            "Seeing $appShort with Gemma 4 vision..."
                        } else {
                            "Reading $appShort view tree..."
                        },
                        liveSubtext = "${gemmaEngine.backendDescription} · ${if (snapshot.isUnfolded) "Fold Unfolded" else "Fold Cover"}",
                    )
                }

                val outcome = gemmaEngine.decideNextAction(prompt, screenshotBytes, activeSchema)
                val decision = outcome.decision

                if (AgentStateRepository.state.value.speakNarration) {
                    voiceController.speak(decision.narration)
                }

                // Special meta-actions that don't mutate UI
                when (decision.action) {
                    "look" -> {
                        forceVisionNext = true
                        history.add("step $step: requested screenshot")
                        AgentStateRepository.appendLog(
                            StepLogEntry(
                                step = step,
                                narration = decision.narration,
                                actionSummary = "Requested live vision frame",
                                latencyMs = outcome.latencyMs,
                                usedVision = outcome.usedVision,
                            ),
                        )
                        continue
                    }
                    "done" -> {
                        val finalMsg = decision.summary?.takeIf { it.isNotBlank() } ?: decision.narration
                        AgentStateRepository.appendLog(
                            StepLogEntry(
                                step = step,
                                narration = finalMsg,
                                actionSummary = "DONE",
                                latencyMs = outcome.latencyMs,
                                usedVision = outcome.usedVision,
                            ),
                        )
                        AgentStateRepository.update {
                            it.copy(
                                phase = AgentPhase.DONE,
                                highlight = null,
                                liveNarration = finalMsg,
                                liveSubtext = "Finished in $step steps · ${outcome.latencyMs}ms",
                            )
                        }
                        if (AgentStateRepository.state.value.speakNarration) {
                            voiceController.speak(finalMsg)
                        }
                        if (AgentStateRepository.state.value.alwaysOnBubble) {
                            serviceScope.launch {
                                delay(3800L)
                                if (AgentStateRepository.state.value.phase == AgentPhase.DONE) {
                                    AgentStateRepository.update {
                                        it.copy(phase = AgentPhase.IDLE, overlayCollapsed = true)
                                    }
                                }
                            }
                        }
                        return
                    }
                    "ask_user" -> {
                        val question = decision.summary?.takeIf { it.isNotBlank() } ?: decision.narration
                        AgentStateRepository.appendLog(
                            StepLogEntry(
                                step = step,
                                narration = question,
                                actionSummary = "ASK USER",
                                latencyMs = outcome.latencyMs,
                                usedVision = outcome.usedVision,
                            ),
                        )
                        AgentStateRepository.update {
                            it.copy(
                                phase = AgentPhase.IDLE,
                                highlight = null,
                                liveNarration = question,
                                liveSubtext = "Tap MIC to answer PixelDive",
                            )
                        }
                        return
                    }
                }

                // Resolve target element with heavy view-tree bias:
                // 1) Exact node_id match
                // 2) If model emitted box_2d/point, snap to any clickable view-tree node within 140px
                // 3) If node_id was missing/invalid on tap_node, recover by quoted label in narration
                val rawPointPixels = AgentProtocol.resolveTargetPixels(decision, snapshot)
                val targetElement = decision.nodeId?.let { id ->
                    snapshot.elements.firstOrNull { it.id == id }
                } ?: rawPointPixels?.let { (px, py) ->
                    AgentProtocol.snapPointToClickableElement(px, py, snapshot.elements)
                } ?: if (decision.action == "tap_node" || decision.action == "type_text") {
                    AgentProtocol.recoverElementFromNarration(decision, snapshot.elements)
                } else {
                    null
                }

                // Compute visual highlight reticle for the Gemini Live overlay
                val highlight = buildHighlight(decision, rawPointPixels, targetElement)

                // Safety Confirmation Gate for sensitive actions
                val safetyEnabled = AgentStateRepository.state.value.safetyGateEnabled
                if (safetyEnabled && AgentProtocol.isSensitiveAction(decision, targetElement, snapshot.packageName)) {
                    AgentStateRepository.update { it.copy(highlight = highlight) }
                    val approved = AgentStateRepository.requestConfirmation(
                        PendingConfirmation(
                            title = "Confirm: ${decision.narration}",
                            detail = "Sensitive action detected on $appShort. Tap ALLOW or CANCEL.",
                            decision = decision,
                        ),
                    )
                    if (!approved) {
                        AgentStateRepository.appendLog(
                            StepLogEntry(
                                step = step,
                                narration = "Cancelled by user: ${decision.narration}",
                                actionSummary = "DENIED",
                                latencyMs = outcome.latencyMs,
                                usedVision = outcome.usedVision,
                            ),
                        )
                        AgentStateRepository.update {
                            it.copy(
                                phase = AgentPhase.IDLE,
                                highlight = null,
                                liveNarration = "Action cancelled by you.",
                                liveSubtext = buildSubtext(),
                            )
                        }
                        return
                    }
                }

                // Show live narration + glowing target reticle before touching screen
                AgentStateRepository.update {
                    it.copy(
                        phase = AgentPhase.ACTING,
                        highlight = highlight,
                        liveNarration = decision.narration,
                        liveSubtext = "${outcome.latencyMs}ms · ${if (outcome.usedVision) "Vision+Tree" else "Tree"} · $appShort",
                    )
                }

                // Brief visual beat so the user sees the target reticle before the tap lands
                if (highlight != null) {
                    delay(260L)
                }

                val prevChangeTs = liveService.lastUiChangeTimestamp()
                val actionSummary = executeDecision(liveService, decision, rawPointPixels, targetElement)
                history.add("step $step: $actionSummary")

                AgentStateRepository.appendLog(
                    StepLogEntry(
                        step = step,
                        narration = decision.narration,
                        actionSummary = actionSummary,
                        latencyMs = outcome.latencyMs,
                        usedVision = outcome.usedVision,
                    ),
                )

                // Wait for screen transition / animation to settle
                waitForUiSettle(liveService, prevChangeTs)
            }

            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.IDLE,
                    highlight = null,
                    liveNarration = "Reached $maxSteps steps. Tap MIC to continue.",
                    liveSubtext = buildSubtext(),
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Agent loop error", t)
            AgentStateRepository.appendLog(
                StepLogEntry(
                    step = AgentStateRepository.state.value.currentStep,
                    narration = t.message ?: "Unexpected error",
                    actionSummary = "ERROR",
                    isError = true,
                ),
            )
            AgentStateRepository.update {
                it.copy(
                    phase = AgentPhase.ERROR,
                    highlight = null,
                    liveNarration = "Error: ${t.message?.take(70) ?: "unknown"}",
                    liveSubtext = buildSubtext(),
                )
            }
        }
    }

    private fun buildHighlight(
        decision: AgentDecision,
        rawPointPixels: Pair<Float, Float>?,
        targetElement: com.pixeldive.app.agent.ScreenElement?,
    ): OverlayHighlight? {
        if (targetElement != null && decision.action in setOf("tap_node", "tap_box", "tap_point", "type_text")) {
            return OverlayHighlight(
                left = targetElement.left.toFloat(),
                top = targetElement.top.toFloat(),
                right = targetElement.right.toFloat(),
                bottom = targetElement.bottom.toFloat(),
                centerX = targetElement.centerX.toFloat(),
                centerY = targetElement.centerY.toFloat(),
                label = decision.narration,
                isPointTap = false,
            )
        }
        if (rawPointPixels != null && decision.action in setOf("tap_box", "tap_point")) {
            val (px, py) = rawPointPixels
            return OverlayHighlight(
                left = px - 28f,
                top = py - 28f,
                right = px + 28f,
                bottom = py + 28f,
                centerX = px,
                centerY = py,
                label = decision.narration,
                isPointTap = true,
            )
        }
        return null
    }

    private suspend fun executeDecision(
        service: PixelDiveAccessibilityService,
        decision: AgentDecision,
        rawPointPixels: Pair<Float, Float>?,
        targetElement: com.pixeldive.app.agent.ScreenElement?,
    ): String {
        return when (decision.action) {
            "tap_node", "tap_box", "tap_point" -> {
                if (targetElement != null) {
                    val (ok, method) = service.clickElement(targetElement)
                    "view_tree[${targetElement.id}] \"${targetElement.displayLabel.take(24)}\" ($method:${if (ok) "ok" else "fail"})"
                } else if (rawPointPixels != null) {
                    val (px, py) = rawPointPixels
                    val ok = service.tapAt(px, py)
                    "vision_tap(${px.toInt()},${py.toInt()}) (${if (ok) "ok" else "fail"})"
                } else {
                    "${decision.action} skipped (no matching view-tree node ${decision.nodeId})"
                }
            }
            "type_text" -> {
                val txt = decision.text.orEmpty()
                if (targetElement != null) {
                    val ok = service.typeIntoElement(targetElement, txt, decision.submit)
                    "type_text[${targetElement.id}] \"${txt.take(24)}\" (${if (ok) "ok" else "fallback"})"
                } else {
                    "type_text skipped (node ${decision.nodeId} not found)"
                }
            }
            "scroll" -> {
                val dir = decision.direction ?: "down"
                service.scroll(dir)
                "scroll($dir)"
            }
            "open_app" -> {
                val app = decision.appName.orEmpty()
                val (_, msg) = service.openAppByName(app)
                "open_app($app): $msg"
            }
            "global_action" -> {
                val ga = decision.globalAction ?: "back"
                service.executeGlobalActionByName(ga)
                "global_action($ga)"
            }
            "wait" -> {
                delay(900L)
                "wait(900ms)"
            }
            else -> "unknown(${decision.action})"
        }
    }

    private suspend fun waitForUiSettle(service: PixelDiveAccessibilityService, prevTs: Long) {
        // Wait at least 420ms, up to 1100ms for a fresh Accessibility UI change event
        delay(420L)
        val deadline = System.currentTimeMillis() + 680L
        while (System.currentTimeMillis() < deadline) {
            if (service.lastUiChangeTimestamp() > prevTs) {
                delay(240L) // let transition animation finish
                return
            }
            delay(80L)
        }
    }

    private fun buildSubtext(): String {
        val state = AgentStateRepository.state.value
        val fold = if (state.isUnfolded) "Fold Unfolded" else "Fold Cover"
        return "${state.activeBackendLabel} · ${state.visionMode.label} · $fold"
    }

    private fun shortAppLabel(packageName: String): String {
        if (packageName.isBlank()) return "Screen"
        return packageName.substringAfterLast('.').replaceFirstChar { it.uppercaseChar() }
    }

    companion object {
        private const val TAG = "AgentFgService"
        private const val NOTIFICATION_ID = 4401

        const val ACTION_SHOW_OVERLAY = "com.pixeldive.action.SHOW_OVERLAY"
        const val ACTION_START_GOAL = "com.pixeldive.action.START_GOAL"
        const val ACTION_START_VOICE = "com.pixeldive.action.START_VOICE"
        const val ACTION_PRELOAD_MODEL = "com.pixeldive.action.PRELOAD_MODEL"
        const val ACTION_DOWNLOAD_PRESET = "com.pixeldive.action.DOWNLOAD_PRESET"
        const val ACTION_IMPORT_MODEL = "com.pixeldive.action.IMPORT_MODEL"
        const val ACTION_CANCEL_DOWNLOAD = "com.pixeldive.action.CANCEL_DOWNLOAD"
        const val ACTION_STOP = "com.pixeldive.action.STOP"
        const val EXTRA_GOAL = "extra_goal"
        const val EXTRA_COLLAPSED = "extra_collapsed"
        const val EXTRA_PRESET_ID = "extra_preset_id"
        const val EXTRA_URI = "extra_uri"

        fun showOverlay(context: Context, collapsed: Boolean = false) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java)
                    .setAction(ACTION_SHOW_OVERLAY)
                    .putExtra(EXTRA_COLLAPSED, collapsed),
            )
        }

        fun startGoal(context: Context, goal: String) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java)
                    .setAction(ACTION_START_GOAL)
                    .putExtra(EXTRA_GOAL, goal),
            )
        }

        fun startVoice(context: Context) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java).setAction(ACTION_START_VOICE),
            )
        }

        fun preloadModel(context: Context) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java).setAction(ACTION_PRELOAD_MODEL),
            )
        }

        fun downloadPreset(context: Context, presetId: String) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java)
                    .setAction(ACTION_DOWNLOAD_PRESET)
                    .putExtra(EXTRA_PRESET_ID, presetId),
            )
        }

        fun importModel(context: Context, uri: Uri) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java)
                    .setAction(ACTION_IMPORT_MODEL)
                    .putExtra(EXTRA_URI, uri.toString()),
            )
        }

        fun cancelDownload(context: Context) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java).setAction(ACTION_CANCEL_DOWNLOAD),
            )
        }

        fun stop(context: Context) {
            context.startForegroundService(
                Intent(context, AgentForegroundService::class.java).setAction(ACTION_STOP),
            )
        }
    }
}
