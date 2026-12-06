package com.example.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.speech.SpeechRecognizer
import androidx.annotation.OptIn
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume

enum class VoiceAvailabilityState {
    ON_DEVICE_READY,
    SYSTEM_RECOGNIZER_AVAILABLE,
    UNAVAILABLE
}

data class VoiceCapabilityInfo(
    val state: VoiceAvailabilityState,
    val statusLabel: String,
    val guidance: String
)

object VoiceAvailabilityChecker {
    fun check(context: Context): VoiceCapabilityInfo {
        val onDeviceReady = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        if (onDeviceReady) {
            return VoiceCapabilityInfo(
                state = VoiceAvailabilityState.ON_DEVICE_READY,
                statusLabel = "Offline voice ready",
                guidance = "Speak naturally in English or Hinglish — your voice stays on this phone."
            )
        }
        val standardAvailable = SpeechRecognizer.isRecognitionAvailable(context)
        if (standardAvailable) {
            return VoiceCapabilityInfo(
                state = VoiceAvailabilityState.SYSTEM_RECOGNIZER_AVAILABLE,
                statusLabel = "Offline voice pack needed",
                guidance = "Cloud voice fallback is disabled for privacy. Install an offline Android speech pack in Settings, or type anytime."
            )
        }
        return VoiceCapabilityInfo(
            state = VoiceAvailabilityState.UNAVAILABLE,
            statusLabel = "Voice unavailable — type instead",
            guidance = "No speech recognizer is installed on this device. Typed search works 100% offline."
        )
    }
}

sealed interface ClipExportResult {
    data class Success(val exportedFile: File, val contentUri: Uri, val durationMs: Long) : ClipExportResult
    data class Failure(val message: String) : ClipExportResult
}

/**
 * Frame- and audio-accurate video moment trimmer powered by Android Media3 Transformer.
 * Guarantees arbitrary start/end points between keyframes never leak preceding private frames/audio,
 * and returns the ACTUAL exported file so ShareMomentSheet previews and shares that exact verified file.
 */
class MediaClipExporter(private val context: Context) {

    @OptIn(UnstableApi::class)
    suspend fun exportMomentClip(
        sourceUri: Uri,
        startMs: Long,
        endMs: Long
    ): ClipExportResult = withContext(Dispatchers.Main) {
        val safeStart = startMs.coerceAtLeast(0L)
        val safeEnd = endMs.coerceIn(safeStart + 500L, safeStart + MAX_CLIP_DURATION_MS)
        val outDir = File(context.cacheDir, "shared_clips").apply { mkdirs() }
        // Clean older clip exports (> 24h or beyond last 4 files) to keep cache tidy
        val cutoff = System.currentTimeMillis() - 24L * 3600L * 1000L
        outDir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { idx, file ->
                if (idx >= 4 || file.lastModified() < cutoff) file.delete()
            }
        val outFile = File(outDir, "moment_${UUID.randomUUID()}.mp4")

        val mediaItem = MediaItem.Builder()
            .setUri(sourceUri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(safeStart)
                    .setEndPositionMs(safeEnd)
                    .build()
            )
            .build()
        val editedItem = EditedMediaItem.Builder(mediaItem).build()

        suspendCancellableCoroutine { cont ->
            val transformer = Transformer.Builder(context)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (!cont.isActive) return
                        try {
                            val shareUri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                outFile
                            )
                            cont.resume(
                                ClipExportResult.Success(
                                    exportedFile = outFile,
                                    contentUri = shareUri,
                                    durationMs = exportResult.durationMs.takeIf { it > 0 } ?: (safeEnd - safeStart)
                                )
                            )
                        } catch (e: Exception) {
                            outFile.delete()
                            cont.resume(
                                ClipExportResult.Failure(
                                    e.localizedMessage ?: "Could not prepare exported clip for sharing."
                                )
                            )
                        }
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        if (!cont.isActive) return
                        outFile.delete()
                        cont.resume(
                            ClipExportResult.Failure(
                                exportException.localizedMessage ?: "Could not trim this video clip."
                            )
                        )
                    }
                })
                .build()

            cont.invokeOnCancellation {
                transformer.cancel()
                outFile.delete()
            }
            try {
                transformer.start(editedItem, outFile.absolutePath)
            } catch (e: Exception) {
                outFile.delete()
                if (cont.isActive) {
                    cont.resume(ClipExportResult.Failure(e.localizedMessage ?: "Could not start clip export."))
                }
            }
        }
    }

    fun buildShareIntent(uri: Uri, mimeType: String): Intent {
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    companion object {
        private const val MAX_CLIP_DURATION_MS = 60_000L
    }
}
