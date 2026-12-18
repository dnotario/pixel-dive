package com.pixeldive.app.agent

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File

object AgentStateRepository {
    private const val PREFS_NAME = "pixeldive_prefs"
    private const val KEY_MODEL_PATH = "model_path"
    private const val KEY_VISION_MODE = "vision_mode"
    private const val KEY_BACKEND_MODE = "backend_mode"
    private const val KEY_SAFETY_GATE = "safety_gate"
    private const val KEY_SPEAK_NARRATION = "speak_narration"
    private const val KEY_ALWAYS_ON_BUBBLE = "always_on_bubble"

    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(AgentUiState())
    val state: StateFlow<AgentUiState> = _state.asStateFlow()

    @Volatile
    private var confirmationDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    var onStopRequested: (() -> Unit)? = null

    @Volatile
    var onPauseToggleRequested: (() -> Unit)? = null

    @Volatile
    var onMicRequested: (() -> Unit)? = null

    @Volatile
    var onRunGoalRequested: ((String) -> Unit)? = null

    fun init(context: Context) {
        val appPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = appPrefs

        val savedPath = appPrefs.getString(KEY_MODEL_PATH, null)
            ?.takeIf { File(it).isFile && File(it).length() > 1024L * 1024L }
            ?: discoverLocalModel(context)

        val visionMode = runCatching {
            VisionMode.valueOf(appPrefs.getString(KEY_VISION_MODE, VisionMode.HYBRID.name)!!)
        }.getOrDefault(VisionMode.HYBRID)

        val backendMode = runCatching {
            BackendMode.valueOf(appPrefs.getString(KEY_BACKEND_MODE, BackendMode.GPU.name)!!)
        }.getOrDefault(BackendMode.GPU)

        val safetyGate = appPrefs.getBoolean(KEY_SAFETY_GATE, true)
        val speakNarration = appPrefs.getBoolean(KEY_SPEAK_NARRATION, false)
        val alwaysOnBubble = appPrefs.getBoolean(KEY_ALWAYS_ON_BUBBLE, false)

        _state.update {
            it.copy(
                modelPath = savedPath,
                modelName = savedPath?.let { p -> File(p).name },
                visionMode = visionMode,
                backendMode = backendMode,
                safetyGateEnabled = safetyGate,
                speakNarration = speakNarration,
                alwaysOnBubble = alwaysOnBubble,
                overlayVisible = if (alwaysOnBubble) true else it.overlayVisible,
                overlayCollapsed = if (alwaysOnBubble) true else it.overlayCollapsed,
            )
        }
    }

    fun discoverLocalModel(context: Context): String? {
        val candidates = buildList {
            context.getExternalFilesDir("models")?.let { add(it) }
            add(File(context.filesDir, "models"))
            add(File("/sdcard/Download"))
            add(File("/sdcard/Downloads"))
            add(File("/data/local/tmp"))
        }
        for (dir in candidates) {
            if (!dir.isDirectory) continue
            val match = dir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".litertlm", ignoreCase = true) && it.length() > 1024L * 1024L }
                ?.sortedByDescending { it.lastModified() }
                ?.firstOrNull()
            if (match != null) return match.absolutePath
        }
        return null
    }

    fun update(transform: (AgentUiState) -> AgentUiState) {
        _state.update(transform)
    }

    fun setModelPath(path: String) {
        prefs?.edit()?.putString(KEY_MODEL_PATH, path)?.apply()
        _state.update {
            it.copy(
                modelPath = path,
                modelName = File(path).name,
                modelLoaded = false,
            )
        }
    }

    fun setVisionMode(mode: VisionMode) {
        prefs?.edit()?.putString(KEY_VISION_MODE, mode.name)?.apply()
        _state.update { it.copy(visionMode = mode) }
    }

    fun setBackendMode(mode: BackendMode) {
        prefs?.edit()?.putString(KEY_BACKEND_MODE, mode.name)?.apply()
        _state.update { it.copy(backendMode = mode) }
    }

    fun setSafetyGateEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_SAFETY_GATE, enabled)?.apply()
        _state.update { it.copy(safetyGateEnabled = enabled) }
    }

    fun setSpeakNarration(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_SPEAK_NARRATION, enabled)?.apply()
        _state.update { it.copy(speakNarration = enabled) }
    }

    fun setAlwaysOnBubble(enabled: Boolean) {
        prefs?.edit()?.putBoolean(KEY_ALWAYS_ON_BUBBLE, enabled)?.apply()
        _state.update {
            it.copy(
                alwaysOnBubble = enabled,
                overlayVisible = if (enabled) true else it.overlayVisible,
                overlayCollapsed = if (enabled && !it.isRunning) true else it.overlayCollapsed,
            )
        }
    }

    fun setOverlayCollapsed(collapsed: Boolean) {
        _state.update { it.copy(overlayCollapsed = collapsed) }
    }

    fun appendLog(entry: StepLogEntry) {
        _state.update { current ->
            current.copy(logs = (current.logs + entry).takeLast(60))
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    suspend fun requestConfirmation(confirmation: PendingConfirmation): Boolean {
        confirmationDeferred?.cancel()
        val deferred = CompletableDeferred<Boolean>()
        confirmationDeferred = deferred
        _state.update {
            it.copy(
                phase = AgentPhase.AWAITING_CONFIRMATION,
                pendingConfirmation = confirmation,
                liveNarration = confirmation.title,
                liveSubtext = confirmation.detail,
            )
        }
        return try {
            deferred.await()
        } finally {
            _state.update { it.copy(pendingConfirmation = null) }
            if (confirmationDeferred === deferred) {
                confirmationDeferred = null
            }
        }
    }

    fun resolveConfirmation(approved: Boolean) {
        confirmationDeferred?.complete(approved)
    }

    fun cancelPendingConfirmation() {
        confirmationDeferred?.complete(false)
    }
}
