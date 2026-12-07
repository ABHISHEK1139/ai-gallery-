package com.example.ai

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.EmbeddingEngine
import com.google.ai.edge.litertlm.EmbeddingEngineConfig
import com.google.ai.edge.litertlm.InputData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.sqrt

data class EmbeddingModelStatus(
    val modelId: String = EmbeddingGemmaEngine.MODEL_ID,
    val fileName: String = EmbeddingGemmaEngine.DEFAULT_MODEL_FILE,
    val isInstalled: Boolean = false,
    val installedSizeMb: Int = 0,
    val isDownloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val activeBackend: String = "Not loaded",
    val deviceRamGb: Int = 8,
    val statusMessage: String = "Optional · Improves offline meaning search (~485 MB)"
)

/**
 * On-device **EmbeddingGemma 2 740M Omnimodal** engine powered by Google AI Edge LiteRT-LM
 * (`com.google.ai.edge.litertlm.EmbeddingEngine`).
 *
 * Maps text (100+ languages including English, Hinglish, and Devanagari), images, video frames,
 * and raw audio into a single unified 768-dim vector space (stored compactly as MRL-256d or 768d
 * L2-normalized float32 blobs) that is 100% vector-compatible with the Home PC companion running
 * `google/embeddinggemma-2` (`embeddinggemma-2-multimodal-v1`).
 */
class EmbeddingGemmaEngine(private val context: Context) {

    // Single lifecycle + inference mutex guarantees closeEngine()/removeModelPack() can NEVER
    // destroy native JNI resources while an embedding call is in flight (F27).
    private val engineMutex = Mutex()
    private val downloadMutex = Mutex()
    private var activeEngine: EmbeddingEngine? = null
    private var activeBackendName: String = "Not loaded"
    @Volatile
    private var verifiedDigestCacheKey: Triple<Long, Long, String>? = null

    private val downloadHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val _status = MutableStateFlow(buildInitialStatus())
    val status: StateFlow<EmbeddingModelStatus> = _status.asStateFlow()

    val modelDirectory: File
        get() = File(context.filesDir, "models").apply { mkdirs() }

    val modelFile: File
        get() = File(modelDirectory, DEFAULT_MODEL_FILE)

    internal val verifiedSidecarFile: File
        get() = File(modelDirectory, VERIFIED_SIDECAR_FILE)

    /**
     * Checks that the model file exists, meets size sanity bounds, AND has a matching verified
     * integrity sidecar (SHA-256 + exact file length + model revision) so a partial, truncated,
     * or corrupt file is never reported as ready (R24 / SEC-C1).
     */
    fun isModelReady(): Boolean {
        val file = modelFile
        if (!file.exists() || !file.isFile) return false
        val len = file.length()
        if (len < MIN_VALID_MODEL_BYTES || len > MAX_MODEL_BYTES) return false
        val sidecar = verifiedSidecarFile
        if (!sidecar.exists() || !sidecar.isFile) return false
        return try {
            val obj = JSONObject(sidecar.readText(Charsets.UTF_8))
            val verified = obj.optBoolean("verified", false)
            val recordedModelId = obj.optString("modelId", "")
            val recordedRevision = obj.optString("modelRevision", "")
            val recordedSize = obj.optLong("sizeBytes", -1L)
            val recordedLastModified = obj.optLong("lastModified", -1L)
            val recordedSha = obj.optString("sha256", "")
            verified &&
                isCompatibleModel(recordedModelId, recordedRevision) &&
                recordedSize == len &&
                (recordedLastModified <= 0L || recordedLastModified == file.lastModified()) &&
                isValidSha256Hex(recordedSha)
        } catch (_: Exception) {
            false
        }
    }

    internal fun writeVerifiedSidecar(file: File, sha256Hex: String) {
        val obj = JSONObject().apply {
            put("verified", true)
            put("modelId", MODEL_ID)
            put("modelRevision", MODEL_REVISION)
            put("fileName", file.name)
            put("sizeBytes", file.length())
            put("lastModified", file.lastModified())
            put("sha256", sha256Hex.lowercase())
        }
        val tmp = File(modelDirectory, "$VERIFIED_SIDECAR_FILE.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(verifiedSidecarFile)) {
            verifiedSidecarFile.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun refreshStatus() {
        val current = _status.value
        if (current.isDownloading) return
        val installed = isModelReady()
        val sizeMb = if (installed) (modelFile.length() / (1024L * 1024L)).toInt() else 0
        _status.value = current.copy(
            isInstalled = installed,
            installedSizeMb = sizeMb,
            activeBackend = if (installed) activeBackendName else "Not loaded",
            statusMessage = if (installed) {
                "Installed ($sizeMb MB) · Ready offline"
            } else {
                "Optional · Improves offline meaning search (~485 MB)"
            }
        )
    }

    /**
     * Downloads `embeddinggemma-2-740m.litertlm` once strictly from Google's official AI Edge
     * repository into app-private storage (`filesDir/models/`) using a unique `.part` file,
     * exact-host HTTPS redirect checks, streaming SHA-256 digest verification, staged runtime
     * initialization check, and atomic swap (SEC-C1 / R24 / AI-NEW-H1 / AI-NEW-L3).
     */
    suspend fun downloadModelOnce(
        downloadUrl: String = DEFAULT_OFFICIAL_GOOGLE_URL,
        expectedSha256: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!downloadMutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("Model download already in progress."))
        }
        val partFile = File(modelDirectory, "$DEFAULT_MODEL_FILE.${UUID.randomUUID().toString().take(8)}.part")
        try {
            if (!isOfficialGoogleModelUrl(downloadUrl)) {
                val msg = "Blocked: Enhanced Search Pack can only be downloaded from official Google sources."
                _status.value = _status.value.copy(
                    isDownloading = false,
                    downloadProgress = 0f,
                    statusMessage = msg
                )
                return@withContext Result.failure(SecurityException(msg))
            }
            if (!isNetworkAvailable(context)) {
                val msg = "Device is offline. Connect to Wi-Fi to download the official Google pack."
                _status.value = _status.value.copy(
                    isDownloading = false,
                    downloadProgress = 0f,
                    statusMessage = msg
                )
                return@withContext Result.failure(IllegalStateException(msg))
            }
            _status.value = _status.value.copy(
                isDownloading = true,
                downloadProgress = 0f,
                statusMessage = "Connecting to official Google AI Edge source..."
            )

            var computedSha256 = ""
            var serverLinkedSha256: String? = null

            withTimeout(DOWNLOAD_OVERALL_TIMEOUT_MS) {
                executeValidatedDownload(downloadUrl) { response ->
                    val body = response.body ?: throw IllegalStateException("Empty download stream.")
                    val declaredLength = body.contentLength()
                    if (declaredLength > MAX_MODEL_BYTES) {
                        throw SecurityException("Model download exceeds safety size limit.")
                    }
                    // Hugging Face LFS responses expose the canonical SHA-256 in X-Linked-Etag / ETag
                    val rawEtag = (response.header("X-Linked-Etag") ?: response.header("ETag"))
                        ?.trim()
                        ?.removeSurrounding("\"")
                        ?.removePrefix("W/")
                        ?.removeSurrounding("\"")
                        ?.lowercase()
                    if (rawEtag != null && isValidSha256Hex(rawEtag)) {
                        serverLinkedSha256 = rawEtag
                    }

                    val progressDenominator = declaredLength.coerceAtLeast(1L)
                    var downloaded = 0L
                    val buffer = ByteArray(64 * 1024)
                    val digest = MessageDigest.getInstance("SHA-256")
                    val headerSample = ByteArrayOutputStream(64)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            var read = input.read(buffer)
                            while (read != -1) {
                                downloaded += read
                                if (downloaded > MAX_MODEL_BYTES) {
                                    throw SecurityException("Downloaded pack exceeded maximum allowed size.")
                                }
                                if (headerSample.size() < 64) {
                                    val take = min(read, 64 - headerSample.size())
                                    headerSample.write(buffer, 0, take)
                                }
                                digest.update(buffer, 0, read)
                                output.write(buffer, 0, read)
                                val fraction = if (declaredLength > 0L) {
                                    (downloaded.toFloat() / progressDenominator.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                val mbDone = downloaded / (1024L * 1024L)
                                val mbTotal = if (declaredLength > 0L) declaredLength / (1024L * 1024L) else 0L
                                _status.value = _status.value.copy(
                                    isDownloading = true,
                                    downloadProgress = fraction,
                                    statusMessage = if (mbTotal > 0L) {
                                        "Downloading official Google pack: $mbDone / $mbTotal MB"
                                    } else {
                                        "Downloading official Google pack: $mbDone MB"
                                    }
                                )
                                read = input.read(buffer)
                            }
                            output.fd.sync()
                        }
                    }

                    if (declaredLength > 0L && downloaded != declaredLength) {
                        throw IllegalStateException("Incomplete download ($downloaded / $declaredLength bytes). Please retry.")
                    }
                    if (downloaded < MIN_VALID_MODEL_BYTES) {
                        throw IllegalStateException("Downloaded file is too small to be a valid model pack ($downloaded bytes).")
                    }
                    val headerPrefix = headerSample.toByteArray().toString(Charsets.UTF_8).trimStart().lowercase()
                    if (headerPrefix.startsWith("<!doctype") ||
                        headerPrefix.startsWith("<html") ||
                        headerPrefix.startsWith("<?xml") ||
                        headerPrefix.startsWith("{\"error")
                    ) {
                        throw SecurityException("Downloaded pack appears to be an HTML/error payload, not a valid model binary.")
                    }

                    computedSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    val effectiveExpectedSha = expectedSha256?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
                        ?: if (downloadUrl.trim() == DEFAULT_OFFICIAL_GOOGLE_URL && PINNED_MODEL_SHA256.isNotBlank()) {
                            PINNED_MODEL_SHA256.lowercase()
                        } else {
                            null
                        }
                    if (effectiveExpectedSha != null && computedSha256 != effectiveExpectedSha) {
                        throw SecurityException("Model pack checksum mismatch — refusing unverified file.")
                    }
                    val linkedPin = serverLinkedSha256
                    if (linkedPin != null && computedSha256 != linkedPin) {
                        throw SecurityException("Model pack integrity check failed against official digest header.")
                    }
                }
            }

            _status.value = _status.value.copy(
                isDownloading = true,
                downloadProgress = 0.99f,
                statusMessage = "Verifying downloaded model pack..."
            )

            // Validate staged model BEFORE replacing any existing healthy pack (R24)
            engineMutex.withLock {
                closeActiveEngineLocked()
                validateStagedModelFileLocked(partFile)
                val backupFile = File(modelDirectory, "$DEFAULT_MODEL_FILE.prev")
                val hadExisting = modelFile.exists()
                if (hadExisting) {
                    if (backupFile.exists()) backupFile.delete()
                    modelFile.renameTo(backupFile)
                }
                val swapped = if (partFile.renameTo(modelFile)) {
                    true
                } else {
                    try {
                        partFile.copyTo(modelFile, overwrite = true)
                        partFile.delete()
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!swapped) {
                    if (hadExisting && backupFile.exists() && !modelFile.exists()) {
                        backupFile.renameTo(modelFile)
                    }
                    throw IllegalStateException("Could not save downloaded model file to storage.")
                }
                writeVerifiedSidecar(modelFile, computedSha256)
                verifiedDigestCacheKey = Triple(modelFile.length(), modelFile.lastModified(), computedSha256.lowercase())
                if (backupFile.exists()) backupFile.delete()
            }

            val sizeMb = (modelFile.length() / (1024L * 1024L)).toInt()
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 1f,
                isInstalled = true,
                installedSizeMb = sizeMb,
                statusMessage = "Installed ($sizeMb MB) · Ready offline"
            )
            Result.success(modelFile)
        } catch (te: TimeoutCancellationException) {
            partFile.delete()
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = "Download timed out — retry on Wi-Fi"
            )
            Result.failure(te)
        } catch (ce: CancellationException) {
            partFile.delete()
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = "Download paused — retry on Wi-Fi"
            )
            throw ce
        } catch (e: Exception) {
            partFile.delete()
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = e.localizedMessage ?: "Download interrupted — retry on Wi-Fi"
            )
            Result.failure(e)
        } finally {
            downloadMutex.unlock()
        }
    }

    /**
     * Attempts a staged CPU initialization of [stagedFile] before replacing the active model file
     * so corrupted downloads are caught without wiping a working backup (R24).
     */
    private fun validateStagedModelFileLocked(stagedFile: File) {
        var probe: EmbeddingEngine? = null
        try {
            probe = EmbeddingEngine(
                EmbeddingEngineConfig(
                    modelPath = stagedFile.absolutePath,
                    backend = Backend.CPU(),
                    visionBackend = Backend.CPU(),
                    audioBackend = Backend.CPU()
                )
            )
            probe.initialize()
        } catch (e: Throwable) {
            Log.e(TAG, "Staged model validation failed for ${stagedFile.name}", e)
            throw IllegalStateException("Downloaded model pack failed verification and was rejected.")
        } finally {
            try {
                probe?.close()
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to close staged validation engine", e)
            }
        }
    }

    private fun executeValidatedDownload(initialUrl: String, consume: (Response) -> Unit) {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            val allowed = if (hop == 0) {
                isOfficialGoogleModelUrl(currentUrl)
            } else {
                isAllowedModelRedirectUrl(currentUrl)
            }
            if (!allowed) {
                throw SecurityException("Blocked redirect to untrusted host.")
            }
            val request = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "AI-Gallery-Android/2.0")
                .build()
            downloadHttpClient.newCall(request).execute().use { response ->
                if (response.code in 300..399) {
                    val location = response.header("Location")?.trim()
                        ?: throw IllegalStateException("Redirect missing Location header.")
                    currentUrl = try {
                        URI(currentUrl).resolve(location).toString()
                    } catch (_: Exception) {
                        throw SecurityException("Invalid redirect target.")
                    }
                    if (hop == MAX_REDIRECT_HOPS) {
                        throw IllegalStateException("Too many redirects while downloading model pack.")
                    }
                } else if (!response.isSuccessful) {
                    throw IllegalStateException("Official download failed (HTTP ${response.code}). Check Wi-Fi and try again.")
                } else {
                    consume(response)
                    return
                }
            }
        }
    }

    suspend fun removeModelPack() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            closeActiveEngineLocked()
            verifiedDigestCacheKey = null
            if (modelFile.exists()) modelFile.delete()
            if (verifiedSidecarFile.exists()) verifiedSidecarFile.delete()
        }
        refreshStatus()
    }

    /** Verifies on-disk SHA-256 against the verified sidecar before JNI load, caching unchanged file metadata. */
    internal fun verifyInstalledModelDigestLocked(): Boolean {
        if (!isModelReady()) {
            verifiedDigestCacheKey = null
            closeActiveEngineLocked()
            return false
        }
        return try {
            val sidecarObj = JSONObject(verifiedSidecarFile.readText(Charsets.UTF_8))
            val expectedSha = sidecarObj.optString("sha256", "").trim().lowercase()
            if (!isValidSha256Hex(expectedSha)) {
                verifiedDigestCacheKey = null
                closeActiveEngineLocked()
                return false
            }
            val file = modelFile
            val key = Triple(file.length(), file.lastModified(), expectedSha)
            if (verifiedDigestCacheKey == key) return true

            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            if (actualSha != expectedSha) {
                verifiedDigestCacheKey = null
                closeActiveEngineLocked()
                if (verifiedSidecarFile.exists()) verifiedSidecarFile.delete()
                _status.value = _status.value.copy(
                    isInstalled = false,
                    installedSizeMb = 0,
                    activeBackend = "Not loaded",
                    statusMessage = "Model pack integrity check failed — tap to re-download"
                )
                false
            } else {
                verifiedDigestCacheKey = key
                true
            }
        } catch (_: Exception) {
            verifiedDigestCacheKey = null
            closeActiveEngineLocked()
            false
        }
    }

    /** Must be called while holding [engineMutex]. */
    private fun getOrInitEngineLocked(): EmbeddingEngine? {
        if (!verifyInstalledModelDigestLocked()) return null
        activeEngine?.let { return it }

        // Prefer GPU acceleration on 8GB+ devices, with automatic clean CPU fallback
        val candidates = listOf(
            "GPU" to EmbeddingEngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.GPU(),
                visionBackend = Backend.GPU(),
                audioBackend = Backend.GPU()
            ),
            "CPU" to EmbeddingEngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.CPU(),
                visionBackend = Backend.CPU(),
                audioBackend = Backend.CPU()
            )
        )

        for ((label, config) in candidates) {
            var engine: EmbeddingEngine? = null
            try {
                engine = EmbeddingEngine(config)
                engine.initialize()
                activeEngine = engine
                activeBackendName = "$label (LiteRT-LM)"
                _status.value = _status.value.copy(
                    isInstalled = true,
                    activeBackend = activeBackendName,
                    statusMessage = "EmbeddingGemma 2 740M active on $label"
                )
                return engine
            } catch (e: Throwable) {
                try {
                    engine?.close()
                } catch (closeErr: Throwable) {
                    Log.w(TAG, "Failed to close failed $label engine", closeErr)
                }
                Log.w(TAG, "EmbeddingGemma 2 init failed on $label backend, trying fallback", e)
            }
        }
        // Both GPU and CPU failed to initialize this file — invalidate the verified sidecar so UI doesn't report "Ready offline"
        try {
            if (verifiedSidecarFile.exists()) verifiedSidecarFile.delete()
        } catch (_: Exception) {}
        activeBackendName = "Not loaded"
        _status.value = _status.value.copy(
            isInstalled = false,
            installedSizeMb = 0,
            activeBackend = "Not loaded",
            statusMessage = "Model pack could not initialize — tap to re-download"
        )
        return null
    }

    /** Must be called while holding [engineMutex]. */
    private fun closeActiveEngineLocked() {
        try {
            activeEngine?.close()
        } catch (e: Throwable) {
            Log.w(TAG, "Error closing active EmbeddingEngine", e)
        } finally {
            activeEngine = null
            activeBackendName = "Standby"
        }
    }

    suspend fun closeEngine() = engineMutex.withLock {
        closeActiveEngineLocked()
    }

    /** Warms up LiteRT-LM JNI runtime in background when model pack is verified & ready. */
    suspend fun prewarmIfReady() = withContext(Dispatchers.IO) {
        if (!isModelReady()) return@withContext
        engineMutex.withLock {
            getOrInitEngineLocked()
        }
    }

    /**
     * Embeds a user search query using EmbeddingGemma 2's asymmetric query task prefix.
     * Protected by engineMutex + an 8s timeout so cold JNI init rarely drops the first query.
     */
    suspend fun embedSearchQuery(rawQuery: String, mrlDims: Int = DEFAULT_MRL_DIMS): FloatArray? =
        withContext(Dispatchers.IO) {
            val cleaned = rawQuery.trim()
            if (cleaned.isEmpty()) return@withContext null
            withTimeoutOrNull(8_000L) {
                engineMutex.withLock {
                    val engine = getOrInitEngineLocked() ?: return@withLock null
                    try {
                        val prefixed = formatSearchQueryPrompt(cleaned)
                        val raw = engine.computeEmbedding(listOf(InputData.Text(prefixed))).embedding
                        truncateAndNormalize(raw, mrlDims)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Query embedding failed", e)
                        null
                    }
                }
            }
        }

    /**
     * Embeds a structured document (caption + OCR text + Memory Note + place) using the
     * official EmbeddingGemma 2 document prefix format.
     */
    suspend fun embedTextDocument(
        title: String?,
        content: String,
        mrlDims: Int = DEFAULT_MRL_DIMS
    ): FloatArray? = withContext(Dispatchers.IO) {
        val cleaned = content.trim()
        if (cleaned.isEmpty()) return@withContext null
        withTimeoutOrNull(INFERENCE_TIMEOUT_MS) {
            engineMutex.withLock {
                val engine = getOrInitEngineLocked() ?: return@withLock null
                try {
                    val formatted = formatDocumentPrompt(title, cleaned)
                    val raw = engine.computeEmbedding(listOf(InputData.Text(formatted))).embedding
                    truncateAndNormalize(raw, mrlDims)
                } catch (e: Throwable) {
                    Log.w(TAG, "Text document embedding failed", e)
                    null
                }
            }
        }
    }

    /**
     * Embeds an image or video keyframe directly into the shared 768d / MRL-256d vector space.
     * Per EmbeddingGemma 2 spec, raw images do NOT take a text task prefix.
     */
    suspend fun embedImage(bitmap: Bitmap, mrlDims: Int = DEFAULT_MRL_DIMS): FloatArray? =
        withContext(Dispatchers.IO) {
            if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return@withContext null
            val jpegBytes = encodeBitmapForVision(bitmap, maxDim = 512)
            withTimeoutOrNull(INFERENCE_TIMEOUT_MS) {
                engineMutex.withLock {
                    val engine = getOrInitEngineLocked() ?: return@withLock null
                    try {
                        val raw = engine.computeEmbedding(listOf(InputData.Image(jpegBytes))).embedding
                        truncateAndNormalize(raw, mrlDims)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Image embedding failed", e)
                        null
                    }
                }
            }
        }

    /**
     * Embeds raw WAV audio bytes directly into the shared 768d / MRL-256d vector space
     * (enabling direct text-to-audio and voice-to-video semantic search).
     */
    suspend fun embedAudio(wavBytes: ByteArray, mrlDims: Int = DEFAULT_MRL_DIMS): FloatArray? =
        withContext(Dispatchers.IO) {
            if (wavBytes.isEmpty()) return@withContext null
            withTimeoutOrNull(INFERENCE_TIMEOUT_MS) {
                engineMutex.withLock {
                    val engine = getOrInitEngineLocked() ?: return@withLock null
                    try {
                        val raw = engine.computeEmbedding(listOf(InputData.Audio(wavBytes))).embedding
                        truncateAndNormalize(raw, mrlDims)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Audio embedding failed", e)
                        null
                    }
                }
            }
        }

    private fun buildInitialStatus(): EmbeddingModelStatus {
        val ramGb = detectTotalRamGb(context)
        val installed = isModelReady()
        val sizeMb = if (installed) (modelFile.length() / (1024L * 1024L)).toInt() else 0
        return EmbeddingModelStatus(
            isInstalled = installed,
            installedSizeMb = sizeMb,
            deviceRamGb = ramGb,
            activeBackend = if (installed) "Standby" else "Not loaded",
            statusMessage = if (installed) {
                "Installed ($sizeMb MB) · Ready offline"
            } else {
                "Optional · Official Google download (~485 MB)"
            }
        )
    }

    private fun encodeBitmapForVision(src: Bitmap, maxDim: Int): ByteArray {
        val scale = min(1f, maxDim.toFloat() / maxOf(src.width, src.height).coerceAtLeast(1))
        val target = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(
                src,
                (src.width * scale).toInt().coerceAtLeast(32),
                (src.height * scale).toInt().coerceAtLeast(32),
                true
            )
        } else src
        val out = ByteArrayOutputStream()
        target.compress(Bitmap.CompressFormat.JPEG, 88, out)
        if (target !== src) target.recycle()
        return out.toByteArray()
    }

    companion object {
        private const val TAG = "EmbeddingGemmaEngine"
        const val MODEL_ID = "google/embeddinggemma-2"
        const val MODEL_REVISION = "embeddinggemma-2-multimodal-v1"
        const val DEFAULT_MODEL_FILE = "embeddinggemma-2-740m.litertlm"
        private const val VERIFIED_SIDECAR_FILE = ".model_verified.json"
        /** Official Google AI Edge LiteRT-LM repository for EmbeddingGemma 2 740M. */
        const val DEFAULT_OFFICIAL_GOOGLE_URL =
            "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/main/embeddinggemma-2-740m.litertlm"
        /** Release-pinned SHA-256 digest of official embeddinggemma-2-740m.litertlm (rev 6bd134d). */
        const val PINNED_MODEL_SHA256 = "e7a8a2204b91e0f96e92960e84a09a89212e1633dcb7575a9bf3378b4df77f4c"
        const val FULL_DIMS = 768
        const val DEFAULT_MRL_DIMS = 256

        fun isCompatibleModel(modelId: String?, modelRevision: String?): Boolean =
            modelId == MODEL_ID && modelRevision == MODEL_REVISION

        internal fun isValidSha256Hex(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        private const val MIN_VALID_MODEL_BYTES = 10L * 1024L * 1024L // >= 10 MB sanity guard
        private const val MAX_MODEL_BYTES = 850L * 1024L * 1024L // 850 MB safety cap
        private const val MAX_REDIRECT_HOPS = 5
        private const val DOWNLOAD_OVERALL_TIMEOUT_MS = 20L * 60L * 1000L // 20 minutes
        private const val INFERENCE_TIMEOUT_MS = 15_000L

        private val OFFICIAL_GOOGLE_URL_PREFIXES = listOf(
            "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/",
            "https://huggingface.co/litert-community/embeddinggemma-2-300m/resolve/",
            "https://huggingface.co/google/embeddinggemma-2/resolve/",
            "https://storage.googleapis.com/litert-models/embeddinggemma-2/",
            "https://storage.googleapis.com/ai-edge/embeddinggemma-2/",
            "https://storage.googleapis.com/ai-edge/embeddinggemma-2.",
            "https://dl.google.com/litert-models/embeddinggemma-2/"
        )

        /**
         * Exact pinned CDN redirect hosts (no wildcard *.storage.googleapis.com or *.hf.co suffixes
         * so attacker-controlled buckets/subdomains can never be used as redirect targets).
         */
        private val ALLOWED_REDIRECT_EXACT_HOSTS = setOf(
            "huggingface.co",
            "cdn-lfs.hf.co",
            "cdn-lfs-us-1.hf.co",
            "cdn-lfs-eu-1.hf.co",
            "cas-bridge.xethub.hf.co",
            "dl.google.com",
            "storage.googleapis.com"
        )

        private fun hasUnsafeUrlCharactersOrAuthority(normalized: String): Boolean {
            val lower = normalized.lowercase()
            if (normalized.contains("..") ||
                normalized.contains("@") ||
                normalized.contains("\\") ||
                lower.contains("%2e%2e") ||
                lower.contains("%2e.") ||
                lower.contains(".%2e") ||
                lower.contains("%40") ||
                lower.contains("%5c")
            ) {
                return true
            }
            val parsed = try {
                URI(normalized)
            } catch (_: Exception) {
                return true
            }
            if (!parsed.scheme.equals("https", ignoreCase = true)) return true
            if (parsed.rawUserInfo != null || parsed.userInfo != null) return true
            val host = parsed.host?.lowercase().orEmpty()
            if (host.isBlank() || (parsed.port != -1 && parsed.port != 443)) return true
            return false
        }

        /**
         * Verifies that the download URL points strictly to an official Google / Google AI Edge
         * LiteRT-LM HTTPS repository path (no third-party mirrors or arbitrary GCS buckets).
         */
        fun isOfficialGoogleModelUrl(url: String): Boolean {
            val normalized = url.trim()
            if (!normalized.startsWith("https://")) return false
            if (hasUnsafeUrlCharactersOrAuthority(normalized)) return false
            return OFFICIAL_GOOGLE_URL_PREFIXES.any { prefix ->
                normalized.startsWith(prefix, ignoreCase = false)
            }
        }

        internal fun isAllowedModelRedirectUrl(url: String): Boolean {
            val normalized = url.trim()
            if (!normalized.startsWith("https://")) return false
            if (hasUnsafeUrlCharactersOrAuthority(normalized)) return false
            val parsed = try {
                URI(normalized)
            } catch (_: Exception) {
                return false
            }
            val host = parsed.host?.lowercase().orEmpty()
            return host in ALLOWED_REDIRECT_EXACT_HOSTS
        }

        fun formatSearchQueryPrompt(query: String): String =
            "task: search result | query: ${query.trim()}"

        fun formatDocumentPrompt(title: String?, content: String): String {
            val cleanTitle = title?.trim().takeIf { !it.isNullOrBlank() } ?: "none"
            return "title: $cleanTitle | text: ${content.trim()}"
        }

        /**
         * Applies Matryoshka Representation Learning (MRL) dimension truncation (e.g. 768 -> 256)
         * followed by L2 normalization so cosine similarity equals dot product.
         */
        fun truncateAndNormalize(raw: FloatArray, targetDims: Int = DEFAULT_MRL_DIMS): FloatArray {
            if (raw.isEmpty()) return raw
            val n = min(raw.size, targetDims.coerceAtLeast(1))
            val out = FloatArray(n)
            var sumSq = 0.0
            for (i in 0 until n) {
                val v = raw[i]
                out[i] = v
                sumSq += (v * v).toDouble()
            }
            val norm = sqrt(sumSq).toFloat()
            if (norm > 1e-6f) {
                for (i in 0 until n) out[i] /= norm
            }
            return out
        }

        fun floatArrayToBytes(vec: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vec) buf.putFloat(v)
            return buf.array()
        }

        fun bytesToFloatArray(blob: ByteArray): FloatArray {
            if (blob.size < 4 || blob.size % 4 != 0) return FloatArray(0)
            val count = blob.size / 4
            val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(count) { buf.getFloat() }
        }

        fun base64ToFloatArray(b64: String): FloatArray? {
            return try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                bytesToFloatArray(bytes).takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        fun floatArrayToBase64(vec: FloatArray): String =
            Base64.encodeToString(floatArrayToBytes(vec), Base64.NO_WRAP)

        /**
         * Computes cosine similarity across compatible MRL prefix lengths
         * (e.g., a 256d query vector can cleanly score against a 768d PC vector using the shared 256d MRL prefix).
         */
        fun cosineSimilarityMrl(a: FloatArray, b: FloatArray): Float {
            val n = min(a.size, b.size)
            if (n == 0) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in 0 until n) {
                dot += a[i] * b[i]
                na += a[i] * a[i]
                nb += b[i] * b[i]
            }
            val denom = sqrt(na) * sqrt(nb)
            return if (denom <= 1e-6f) 0f else dot / denom
        }

        fun isNetworkAvailable(context: Context): Boolean {
            return try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                val net = cm?.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(net) ?: return false
                caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            } catch (_: Exception) {
                true
            }
        }

        fun detectTotalRamGb(context: Context): Int {
            return try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val info = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(info)
                ((info.totalMem / (1024.0 * 1024.0 * 1024.0)) + 0.5).toInt().coerceAtLeast(4)
            } catch (_: Exception) {
                8
            }
        }
    }
}
