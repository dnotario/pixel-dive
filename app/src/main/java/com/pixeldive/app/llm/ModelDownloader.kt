package com.pixeldive.app.llm

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.pixeldive.app.agent.AgentStateRepository
import com.pixeldive.app.agent.ModelDownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class GemmaModelPreset(
    val id: String,
    val title: String,
    val subtitle: String,
    val fileName: String,
    val url: String,
)

object ModelDownloader {

    val PRESETS: List<GemmaModelPreset> = listOf(
        GemmaModelPreset(
            id = "gemma4-e2b",
            title = "Gemma 4 E2B (Fastest)",
            subtitle = "~2.6 GB · Text + Vision + Audio · Snappiest action loop",
            fileName = "gemma-4-E2B-it.litertlm",
            url = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm",
        ),
        GemmaModelPreset(
            id = "gemma4-e4b",
            title = "Gemma 4 E4B (Smartest — Pixel Fold 16GB)",
            subtitle = "~3.66 GB · Stronger screen & multi-step reasoning",
            fileName = "gemma-4-E4B-it.litertlm",
            url = "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm",
        ),
    )

    fun presetById(id: String): GemmaModelPreset? = PRESETS.firstOrNull { it.id == id }

    fun modelsDir(context: Context): File {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Checks app models storage AND /sdcard/Download so any previously downloaded or adb-pushed
     * preset is detected immediately without re-downloading.
     */
    fun findExistingPresetFile(context: Context, preset: GemmaModelPreset): File? {
        val candidates = listOf(
            File(modelsDir(context), preset.fileName),
            File("/sdcard/Download", preset.fileName),
            File("/sdcard/Downloads", preset.fileName),
        )
        return candidates.firstOrNull { it.isFile && it.length() > 500L * 1024L * 1024L }
    }

    fun partialBytesForPreset(context: Context, preset: GemmaModelPreset): Long {
        val part = File(modelsDir(context), "${preset.fileName}.part")
        return if (part.isFile) part.length() else 0L
    }

    fun clearPartialForPreset(context: Context, preset: GemmaModelPreset) {
        val part = File(modelsDir(context), "${preset.fileName}.part")
        if (part.exists()) part.delete()
    }

    /**
     * Resumable download using HTTP Range headers. Preserves `.part` files on pause/cancel/drop
     * so switching apps or temporary network loss never forces starting over from 0 MB.
     */
    suspend fun downloadPreset(
        context: Context,
        preset: GemmaModelPreset,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        val existing = findExistingPresetFile(context, preset)
        if (existing != null) {
            AgentStateRepository.setModelPath(existing.absolutePath)
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            return@withContext Result.success(existing)
        }

        val destFile = File(modelsDir(context), preset.fileName)
        val partFile = File(modelsDir(context), "${preset.fileName}.part")
        val existingPartBytes = if (partFile.isFile) partFile.length() else 0L

        AgentStateRepository.update {
            it.copy(
                downloadState = ModelDownloadState(
                    isDownloading = true,
                    modelLabel = preset.title,
                    downloadedBytes = existingPartBytes,
                    totalBytes = -1L,
                ),
            )
        }

        try {
            var connection = openFollowingRedirects(preset.url, rangeStart = existingPartBytes)
            var code = connection.responseCode

            // If Range is unsatisfiable (416), reset partial file and start clean
            var resumeOffset = existingPartBytes
            var appendMode = false
            if (code == HttpURLConnection.HTTP_PARTIAL) {
                appendMode = resumeOffset > 0L
            } else if (code == 416) {
                connection.disconnect()
                partFile.delete()
                resumeOffset = 0L
                appendMode = false
                connection = openFollowingRedirects(preset.url, rangeStart = 0L)
                code = connection.responseCode
            } else if (code == HttpURLConnection.HTTP_OK) {
                // Server ignored Range and sent the entire file from byte 0
                resumeOffset = 0L
                appendMode = false
            }

            if (code !in 200..299) {
                connection.disconnect()
                error("HTTP $code downloading model")
            }

            val remainingLength = connection.contentLengthLong
            val totalBytes = if (remainingLength > 0L) resumeOffset + remainingLength else -1L
            var downloaded = resumeOffset
            var lastUiUpdateMs = 0L

            onProgress?.invoke(downloaded, totalBytes)
            AgentStateRepository.update {
                it.copy(
                    downloadState = ModelDownloadState(
                        isDownloading = true,
                        modelLabel = preset.title,
                        downloadedBytes = downloaded,
                        totalBytes = totalBytes,
                    ),
                )
            }

            connection.inputStream.use { input ->
                FileOutputStream(partFile, appendMode).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 250L) {
                            lastUiUpdateMs = now
                            onProgress?.invoke(downloaded, totalBytes)
                            AgentStateRepository.update {
                                it.copy(
                                    downloadState = ModelDownloadState(
                                        isDownloading = true,
                                        modelLabel = preset.title,
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes,
                                    ),
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }
            connection.disconnect()

            if (totalBytes > 0L && downloaded < totalBytes) {
                error("Connection closed early at ${downloaded / (1024 * 1024)} MB — tap Resume to continue.")
            }

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            AgentStateRepository.setModelPath(destFile.absolutePath)
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            Result.success(destFile)
        } catch (ce: CancellationException) {
            // Keep partFile intact so the user can resume seamlessly!
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            throw ce
        } catch (t: Throwable) {
            // Keep partFile intact so the user can resume seamlessly!
            AgentStateRepository.update {
                it.copy(
                    downloadState = ModelDownloadState(
                        isDownloading = false,
                        modelLabel = preset.title,
                        downloadedBytes = if (partFile.isFile) partFile.length() else 0L,
                        error = t.message ?: "Download paused — tap Resume to continue",
                    ),
                )
            }
            Result.failure(t)
        }
    }

    suspend fun importLocalModel(context: Context, uri: Uri): Result<File> = withContext(Dispatchers.IO) {
        try {
            val displayName = resolveDisplayName(context, uri) ?: "imported-model.litertlm"
            val safeName = if (displayName.endsWith(".litertlm", ignoreCase = true)) {
                displayName
            } else {
                "$displayName.litertlm"
            }
            val destFile = File(modelsDir(context), safeName)
            val partFile = File(modelsDir(context), "$safeName.part")

            AgentStateRepository.update {
                it.copy(
                    downloadState = ModelDownloadState(
                        isDownloading = true,
                        modelLabel = "Importing $safeName",
                    ),
                )
            }

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var copied = 0L
                    var lastTick = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= 200L) {
                            lastTick = now
                            AgentStateRepository.update {
                                it.copy(
                                    downloadState = ModelDownloadState(
                                        isDownloading = true,
                                        modelLabel = "Importing $safeName",
                                        downloadedBytes = copied,
                                        totalBytes = -1L,
                                    ),
                                )
                            }
                        }
                    }
                    output.flush()
                }
            } ?: error("Unable to open selected file.")

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            AgentStateRepository.setModelPath(destFile.absolutePath)
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            Result.success(destFile)
        } catch (ce: CancellationException) {
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            throw ce
        } catch (t: Throwable) {
            AgentStateRepository.update {
                it.copy(downloadState = ModelDownloadState(error = t.message ?: "Import failed"))
            }
            Result.failure(t)
        }
    }

    private fun openFollowingRedirects(
        startUrl: String,
        rangeStart: Long,
        maxRedirects: Int = 10,
    ): HttpURLConnection {
        var current = startUrl
        repeat(maxRedirects) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 25_000
                readTimeout = 90_000
                setRequestProperty("User-Agent", "PixelDive-Android/0.3")
                if (rangeStart > 0L) {
                    setRequestProperty("Range", "bytes=$rangeStart-")
                }
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                    ?: error("Redirect $code without Location header")
                conn.disconnect()
                current = URL(URL(current), location).toString()
            } else {
                return conn
            }
        }
        error("Too many redirects while downloading model")
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
