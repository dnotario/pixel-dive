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

    fun modelsDir(context: Context): File {
        val dir = context.getExternalFilesDir("models") ?: File(context.filesDir, "models")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    suspend fun downloadPreset(context: Context, preset: GemmaModelPreset): Result<File> = withContext(Dispatchers.IO) {
        val destFile = File(modelsDir(context), preset.fileName)
        val partFile = File(modelsDir(context), "${preset.fileName}.part")

        if (destFile.isFile && destFile.length() > 500L * 1024L * 1024L) {
            AgentStateRepository.setModelPath(destFile.absolutePath)
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            return@withContext Result.success(destFile)
        }

        AgentStateRepository.update {
            it.copy(
                downloadState = ModelDownloadState(
                    isDownloading = true,
                    modelLabel = preset.title,
                    downloadedBytes = 0L,
                    totalBytes = -1L,
                ),
            )
        }

        try {
            val connection = openFollowingRedirects(preset.url)
            val totalBytes = connection.contentLengthLong
            var downloaded = 0L
            var lastUiUpdateMs = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdateMs >= 200L) {
                            lastUiUpdateMs = now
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

            if (destFile.exists()) destFile.delete()
            if (!partFile.renameTo(destFile)) {
                partFile.copyTo(destFile, overwrite = true)
                partFile.delete()
            }

            AgentStateRepository.setModelPath(destFile.absolutePath)
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            Result.success(destFile)
        } catch (ce: CancellationException) {
            partFile.delete()
            AgentStateRepository.update { it.copy(downloadState = ModelDownloadState()) }
            throw ce
        } catch (t: Throwable) {
            partFile.delete()
            AgentStateRepository.update {
                it.copy(
                    downloadState = ModelDownloadState(
                        isDownloading = false,
                        modelLabel = preset.title,
                        error = t.message ?: "Download failed",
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

    private fun openFollowingRedirects(startUrl: String, maxRedirects: Int = 8): HttpURLConnection {
        var current = startUrl
        repeat(maxRedirects) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 20_000
                readTimeout = 60_000
                setRequestProperty("User-Agent", "PixelDive-Android/0.1")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val location = conn.getHeaderField("Location")
                    ?: error("Redirect $code without Location header")
                conn.disconnect()
                current = URL(URL(current), location).toString()
            } else if (code in 200..299) {
                return conn
            } else {
                conn.disconnect()
                error("HTTP $code downloading model")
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
