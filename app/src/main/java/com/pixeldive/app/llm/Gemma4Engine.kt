package com.pixeldive.app.llm

import android.content.Context
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingConfig
import com.google.ai.edge.litertlm.SpeculativeDecodingMode
import com.google.ai.edge.litertlm.ThinkingConfig
import com.pixeldive.app.agent.AgentDecision
import com.pixeldive.app.agent.AgentProtocol
import com.pixeldive.app.agent.BackendMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

data class InferenceOutcome(
    val decision: AgentDecision,
    val latencyMs: Long,
    val usedVision: Boolean,
    val rawOutput: String,
)

/**
 * 100% on-device Gemma 4 inference engine backed by LiteRT-LM.
 * Keeps weights loaded in memory inside the Foreground Service, uses dynamic view-tree-biased
 * JSON schemas via LLGuidance, and automatically retries unconstrained if MTP + LLGuidance
 * hits a grammar edge case (LiteRT-LM #3944).
 */
class Gemma4Engine(private val context: Context) {

    private val mutex = Mutex()
    private var engine: Engine? = null
    private var loadedModelPath: String? = null
    private var loadedBackendMode: BackendMode? = null
    private var activeBackendDescription: String = "Not loaded"
    private var visionEnabled: Boolean = false

    val isLoaded: Boolean
        get() = engine != null

    val backendDescription: String
        get() = activeBackendDescription

    suspend fun ensureLoaded(modelPath: String, preferredBackend: BackendMode): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File(modelPath)
            require(file.isFile && file.length() > 1024L * 1024L) {
                "Model file not found or incomplete: $modelPath"
            }

            if (engine != null && loadedModelPath == modelPath && loadedBackendMode == preferredBackend) {
                return@withContext activeBackendDescription
            }

            closeInternal()

            val cacheDir = File(context.cacheDir, "litertlm_cache").apply { mkdirs() }.absolutePath

            val attempts: List<Triple<String, Backend, Backend?>> = when (preferredBackend) {
                BackendMode.GPU -> listOf(
                    Triple("GPU + Vision (MTP)", Backend.GPU(), Backend.GPU()),
                    Triple("GPU (Text Only)", Backend.GPU(), null),
                    Triple("CPU + Vision", Backend.CPU(), Backend.CPU()),
                    Triple("CPU (Text Only)", Backend.CPU(), null),
                )
                BackendMode.CPU -> listOf(
                    Triple("CPU + Vision", Backend.CPU(), Backend.CPU()),
                    Triple("CPU (Text Only)", Backend.CPU(), null),
                )
            }

            var lastError: Throwable? = null
            for ((label, mainBackend, visionBackend) in attempts) {
                try {
                    Log.i(TAG, "Initializing LiteRT-LM ($label) with ${file.name}")
                    val config = EngineConfig(
                        modelPath = file.absolutePath,
                        backend = mainBackend,
                        visionBackend = visionBackend,
                        maxNumTokens = 4096,
                        maxNumImages = if (visionBackend != null) 2 else null,
                        cacheDir = cacheDir,
                        speculativeDecodingConfig = SpeculativeDecodingConfig(
                            mode = SpeculativeDecodingMode.ADAPTIVE,
                        ),
                    )
                    val candidate = Engine(config)
                    candidate.initialize()
                    engine = candidate
                    loadedModelPath = modelPath
                    loadedBackendMode = preferredBackend
                    activeBackendDescription = label
                    visionEnabled = visionBackend != null
                    Log.i(TAG, "LiteRT-LM initialized successfully on $label")
                    return@withContext label
                } catch (t: Throwable) {
                    Log.w(TAG, "LiteRT-LM init failed on $label: ${t.message}", t)
                    lastError = t
                }
            }

            throw IllegalStateException(
                "Could not initialize Gemma 4 model on any backend: ${lastError?.message}",
                lastError,
            )
        }
    }

    suspend fun decideNextAction(
        prompt: String,
        screenshotJpeg: ByteArray?,
        jsonSchema: String = AgentProtocol.TREE_FIRST_JSON_SCHEMA,
    ): InferenceOutcome = mutex.withLock {
        withContext(Dispatchers.IO) {
            val activeEngine = engine
                ?: throw IllegalStateException("Gemma 4 engine is not loaded yet.")

            val startMs = System.currentTimeMillis()
            val attachImage = screenshotJpeg != null && screenshotJpeg.isNotEmpty() && visionEnabled

            val userMessage = if (attachImage) {
                Message.user(
                    Contents.of(
                        listOf(
                            Content.ImageBytes(screenshotJpeg),
                            Content.Text(prompt),
                        ),
                    ),
                )
            } else {
                Message.user(prompt)
            }

            val rawText = try {
                runConversation(
                    activeEngine = activeEngine,
                    userMessage = userMessage,
                    jsonSchema = jsonSchema,
                    constrained = true,
                )
            } catch (t: Throwable) {
                // Defensive fallback for LiteRT-LM MTP + LLGuidance grammar edge cases (#3944)
                Log.w(TAG, "Constrained decode failed (${t.message}); retrying unconstrained", t)
                runConversation(
                    activeEngine = activeEngine,
                    userMessage = userMessage,
                    jsonSchema = null,
                    constrained = false,
                )
            }

            val latencyMs = System.currentTimeMillis() - startMs
            val decision = try {
                AgentProtocol.parseDecision(rawText)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to parse JSON response: $rawText", t)
                AgentDecision(
                    narration = "Couldn't read that step clearly — retrying...",
                    action = "wait",
                )
            }

            InferenceOutcome(
                decision = decision,
                latencyMs = latencyMs,
                usedVision = attachImage,
                rawOutput = rawText,
            )
        }
    }

    private fun runConversation(
        activeEngine: Engine,
        userMessage: Message,
        jsonSchema: String?,
        constrained: Boolean,
    ): String {
        val convConfig = ConversationConfig(
            systemInstruction = Contents.of(AgentProtocol.SYSTEM_PROMPT),
            samplerConfig = SamplerConfig(
                topK = 32,
                topP = 0.9,
                temperature = 0.15,
            ),
            maxOutputToken = 256,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            enableResponseFormat = constrained && jsonSchema != null,
        )

        val responseFormat = if (constrained && jsonSchema != null) {
            ResponseFormat.json(jsonSchema)
        } else {
            null
        }

        return activeEngine.createConversation(convConfig).use { conversation ->
            val reply = conversation.sendMessage(
                message = userMessage,
                responseFormat = responseFormat,
                thinkingConfig = ThinkingConfig(enableThinking = false),
            )
            reply.toString()
        }
    }

    suspend fun close() = mutex.withLock {
        withContext(Dispatchers.IO) {
            closeInternal()
        }
    }

    private fun closeInternal() {
        val current = engine
        engine = null
        loadedModelPath = null
        loadedBackendMode = null
        visionEnabled = false
        activeBackendDescription = "Not loaded"
        if (current != null) {
            try {
                current.close()
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "Gemma4Engine"
    }
}
