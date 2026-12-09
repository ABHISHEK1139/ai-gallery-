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
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
    val statusMessage: String = "Optional · Compact text-only query model (~165 MB)",
    val lastError: String? = null
)

/**
 * On-device **EmbeddingGemma 2 Text 270M** query-only encoder powered by Google AI Edge LiteRT-LM
 * (`com.google.ai.edge.litertlm.EmbeddingEngine`).
 *
 * Strips the vision (170M) and audio (300M) towers that only the Home PC needs, shrinking the
 * optional phone pack from ~485 MB to **~165 MB** while projecting search queries (100+ languages
 * including English, Hinglish, and Devanagari) into the **exact same unified 768D vector space**
 * produced by the Home PC Companion running `google/embeddinggemma-2`.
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
                "Optional · Compact text-only query model (~165 MB)"
            },
            lastError = if (installed) null else current.lastError
        )
    }

    /**
     * Deletes orphaned `.part` / `.prev` staging files left behind by killed downloads
     * whenever no download is actively running.
     */
    fun cleanupStalePartialDownloads(
        maxAgeMs: Long = 2L * 60 * 60 * 1000L,
        nowMs: Long = System.currentTimeMillis()
    ): Int {
        if (_status.value.isDownloading || downloadMutex.isLocked) return 0
        var removed = 0
        modelDirectory.listFiles()?.forEach { f ->
            val isStaging = f.name.endsWith(".part") || f.name.endsWith(".prev") || f.name.endsWith(".tmp")
            if (isStaging && f.isFile && (nowMs - f.lastModified()) >= maxAgeMs) {
                if (f.delete()) removed++
            }
        }
        return removed
    }

    /**
     * Downloads `embeddinggemma-2-text-270m.litertlm` (~165 MB, text-only tower in the exact same
     * 768D vector space as the PC's multimodal EmbeddingGemma 2) once strictly from Google's official
     * AI Edge repository into app-private storage (`filesDir/models/`) with exact-host HTTPS redirect
     * checks, LFS SHA-256 digest verification, staged runtime initialization check, and atomic swap.
     */
    suspend fun downloadModelOnce(
        downloadUrl: String = DEFAULT_OFFICIAL_GOOGLE_URL,
        expectedSha256: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        if (!downloadMutex.tryLock()) {
            return@withContext Result.failure(IllegalStateException("Model download already in progress."))
        }
        // Clean up orphaned .part/.prev staging files from prior killed downloads
        modelDirectory.listFiles()?.forEach { f ->
            if (f.name.startsWith("$DEFAULT_MODEL_FILE.") && (f.name.endsWith(".part") || f.name.endsWith(".prev"))) {
                f.delete()
            }
        }
        val partFile = File(modelDirectory, "$DEFAULT_MODEL_FILE.${UUID.randomUUID().toString().take(8)}.part")
        try {
            if (!isOfficialGoogleModelUrl(downloadUrl)) {
                val msg = "Blocked: Enhanced Search Pack can only be downloaded from official Google sources."
                _status.value = _status.value.copy(
                    isDownloading = false,
                    downloadProgress = 0f,
                    statusMessage = msg,
                    lastError = msg
                )
                return@withContext Result.failure(SecurityException(msg))
            }
            if (!isNetworkAvailable(context)) {
                val msg = "Device is offline. Connect to Wi-Fi to download the official Google pack."
                _status.value = _status.value.copy(
                    isDownloading = false,
                    downloadProgress = 0f,
                    statusMessage = msg,
                    lastError = msg
                )
                return@withContext Result.failure(IllegalStateException(msg))
            }
            _status.value = _status.value.copy(
                isDownloading = true,
                downloadProgress = 0f,
                statusMessage = "Connecting to official Google AI Edge source...",
                lastError = null
            )

            val resolvedSpec = resolveOfficialDownloadSpec(downloadUrl, expectedSha256)
            var computedSha256 = ""
            var serverLinkedSha256: String? = resolvedSpec.expectedSha256

            withTimeout(DOWNLOAD_OVERALL_TIMEOUT_MS) {
                executeValidatedDownload(resolvedSpec.downloadUrl) { response, hopLinkedSha256, hopLinkedSize ->
                    val body = response.body ?: throw IllegalStateException("Empty download stream.")
                    val responseLength = body.contentLength()
                    val declaredLength = when {
                        responseLength > 0L -> responseLength
                        hopLinkedSize != null && hopLinkedSize > 0L -> hopLinkedSize
                        resolvedSpec.expectedSizeBytes != null && resolvedSpec.expectedSizeBytes > 0L -> resolvedSpec.expectedSizeBytes
                        else -> -1L
                    }
                    if (declaredLength > MAX_MODEL_BYTES) {
                        throw SecurityException("Model download exceeds safety size limit (${declaredLength / (1024L * 1024L)} MB).")
                    }
                    if (serverLinkedSha256 == null && hopLinkedSha256 != null) {
                        serverLinkedSha256 = hopLinkedSha256
                    }

                    val progressDenominator = declaredLength.coerceAtLeast(1L)
                    var downloaded = 0L
                    var lastProgressEmitMs = 0L
                    val buffer = ByteArray(64 * 1024)
                    val digest = MessageDigest.getInstance("SHA-256")
                    val headerSample = ByteArrayOutputStream(64)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            var read = input.read(buffer)
                            while (read != -1) {
                                currentCoroutineContext().ensureActive()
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
                                val nowMs = System.currentTimeMillis()
                                if (nowMs - lastProgressEmitMs >= 200L || (declaredLength > 0L && downloaded >= declaredLength)) {
                                    lastProgressEmitMs = nowMs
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
                                }
                                read = input.read(buffer)
                            }
                            output.fd.sync()
                        }
                    }

                    if (responseLength > 0L && downloaded != responseLength) {
                        throw IllegalStateException("Incomplete download ($downloaded / $responseLength bytes). Please retry.")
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
                        ?: if (resolvedSpec.downloadUrl.trim() == DEFAULT_OFFICIAL_GOOGLE_URL && PINNED_MODEL_SHA256.isNotBlank()) {
                            PINNED_MODEL_SHA256.lowercase()
                        } else {
                            null
                        }
                    if (effectiveExpectedSha != null && computedSha256 != effectiveExpectedSha) {
                        throw SecurityException("Model pack checksum mismatch — refusing unverified file.")
                    }
                    val linkedPin = serverLinkedSha256
                    if (linkedPin != null && computedSha256 != linkedPin) {
                        throw SecurityException("Model pack integrity check failed against official SHA-256 digest.")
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
                    if (modelFile.exists()) modelFile.delete()
                    if (hadExisting && backupFile.exists()) {
                        backupFile.renameTo(modelFile)
                    }
                    throw IllegalStateException("Could not save downloaded model file to storage.")
                }
                try {
                    writeVerifiedSidecar(modelFile, computedSha256)
                } catch (sidecarErr: Throwable) {
                    if (hadExisting && backupFile.exists()) {
                        modelFile.delete()
                        backupFile.renameTo(modelFile)
                    } else {
                        modelFile.delete()
                    }
                    throw sidecarErr
                }
                verifiedDigestCacheKey = Triple(modelFile.length(), modelFile.lastModified(), computedSha256.lowercase())
                if (backupFile.exists()) backupFile.delete()
            }

            val sizeMb = (modelFile.length() / (1024L * 1024L)).toInt()
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 1f,
                isInstalled = true,
                installedSizeMb = sizeMb,
                statusMessage = "Installed ($sizeMb MB) · Ready offline",
                lastError = null
            )
            Result.success(modelFile)
        } catch (te: TimeoutCancellationException) {
            partFile.delete()
            val msg = "Download timed out — retry on Wi-Fi"
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = msg,
                lastError = msg
            )
            Result.failure(te)
        } catch (ce: CancellationException) {
            partFile.delete()
            val msg = "Download paused — retry on Wi-Fi"
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = msg,
                lastError = msg
            )
            throw ce
        } catch (e: Exception) {
            Log.e(TAG, "Embedding model download failed", e)
            partFile.delete()
            val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "Download interrupted — retry on Wi-Fi"
            _status.value = _status.value.copy(
                isDownloading = false,
                downloadProgress = 0f,
                statusMessage = msg,
                lastError = msg
            )
            Result.failure(e)
        } finally {
            downloadMutex.unlock()
        }
    }

    private data class ResolvedDownloadSpec(
        val downloadUrl: String,
        val expectedSha256: String?,
        val expectedSizeBytes: Long?
    )

    /**
     * Resolves the exact official `.litertlm` artifact path and canonical Git-LFS SHA-256 from
     * Hugging Face's Hub API for the default text-only EmbeddingGemma 2 repo, falling back cleanly
     * to [requestedUrl] if the metadata endpoint is temporarily unreachable.
     */
    private suspend fun resolveOfficialDownloadSpec(
        requestedUrl: String,
        callerExpectedSha256: String?
    ): ResolvedDownloadSpec {
        val cleanRequested = requestedUrl.trim()
        val cleanCallerSha = callerExpectedSha256?.trim()?.lowercase()?.takeIf { isValidSha256Hex(it) }
        if (cleanRequested != DEFAULT_OFFICIAL_GOOGLE_URL) {
            return ResolvedDownloadSpec(cleanRequested, cleanCallerSha, null)
        }
        return try {
            val apiClient = downloadHttpClient.newBuilder()
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder()
                .url(DEFAULT_OFFICIAL_TREE_API_URL)
                .header("User-Agent", "AI-Gallery-Android/2.0")
                .header("Accept", "application/json")
                .build()
            val call = apiClient.newCall(req)
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion {
                runCatching { call.cancel() }
            }
            try {
                call.execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        throw IllegalStateException("Official model repository requires authorization (HTTP ${resp.code}).")
                    }
                    if (!resp.isSuccessful) {
                        return ResolvedDownloadSpec(cleanRequested, cleanCallerSha, null)
                    }
                    val bodyStr = resp.body?.string().orEmpty()
                    val artifact = selectBestLiteRtLmArtifact(bodyStr)
                        ?: return ResolvedDownloadSpec(cleanRequested, cleanCallerSha, null)
                    val encodedPath = artifact.path.split("/")
                        .joinToString("/") { segment ->
                            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
                        }
                    val resolvedUrl = "$DEFAULT_OFFICIAL_REPO_RESOLVE_PREFIX$encodedPath"
                    if (!isOfficialGoogleModelUrl(resolvedUrl)) {
                        return ResolvedDownloadSpec(cleanRequested, cleanCallerSha, null)
                    }
                    ResolvedDownloadSpec(
                        downloadUrl = resolvedUrl,
                        expectedSha256 = cleanCallerSha ?: artifact.lfsSha256,
                        expectedSizeBytes = artifact.sizeBytes.takeIf { it > 0L }
                    )
                }
            } finally {
                handle?.dispose()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IllegalStateException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "HF tree discovery skipped, using default model URL", e)
            ResolvedDownloadSpec(cleanRequested, cleanCallerSha, null)
        }
    }

    /**
     * Attempts a staged CPU initialization of [stagedFile] before replacing the active model file
     * so corrupted downloads are caught without wiping a working backup (R24).
     */
    private fun validateStagedModelFileLocked(stagedFile: File) {
        ensureNativeLibraryLoaded()
        var probe: EmbeddingEngine? = null
        try {
            probe = EmbeddingEngine(
                EmbeddingEngineConfig(
                    modelPath = stagedFile.absolutePath,
                    backend = Backend.CPU()
                )
            )
            probe.initialize()
        } catch (e: Throwable) {
            Log.e(TAG, "Staged model validation failed for ${stagedFile.name}", e)
            val detail = e.localizedMessage?.trim()?.take(120)?.takeIf { it.isNotBlank() }
            val msg = if (detail != null) {
                "Downloaded model failed runtime verification: $detail"
            } else {
                "Downloaded model pack failed verification and was rejected."
            }
            throw IllegalStateException(msg)
        } finally {
            try {
                probe?.close()
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to close staged validation engine", e)
            }
        }
    }

    private suspend fun executeValidatedDownload(
        initialUrl: String,
        consume: suspend (response: Response, linkedSha256: String?, linkedSizeBytes: Long?) -> Unit
    ) {
        var currentUrl = initialUrl
        var capturedLinkedSha256: String? = null
        var capturedLinkedSize: Long? = null

        for (hop in 0..MAX_REDIRECT_HOPS) {
            currentCoroutineContext().ensureActive()
            val allowed = if (hop == 0) {
                isOfficialGoogleModelUrl(currentUrl)
            } else {
                isAllowedModelRedirectUrl(currentUrl)
            }
            if (!allowed) {
                val blockedHost = runCatching { URI(currentUrl).host }.getOrNull().orEmpty().ifBlank { "unknown" }
                throw SecurityException("Blocked redirect to untrusted host ($blockedHost).")
            }
            val currentHost = runCatching { URI(currentUrl).host?.lowercase().orEmpty() }.getOrDefault("")
            val request = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", "AI-Gallery-Android/2.0")
                .header("Accept", "*/*")
                .build()
            val call = downloadHttpClient.newCall(request)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { response ->
                    // Hugging Face exposes the canonical Git-LFS SHA-256 in X-Linked-Etag (on the 302 or 200 from huggingface.co).
                    // Never treat a CDN/XetHub ETag header as SHA-256 because XetHub uses 64-hex Merkle/CAS hashes.
                    if (currentHost == "huggingface.co" || currentHost == "hf.co") {
                        extractLinkedSha256Header(response.header("X-Linked-Etag"))?.let { sha ->
                            if (capturedLinkedSha256 == null) capturedLinkedSha256 = sha
                        }
                        response.header("X-Linked-Size")?.trim()?.toLongOrNull()?.takeIf { it > 0L }?.let { sz ->
                            if (capturedLinkedSize == null) capturedLinkedSize = sz
                        }
                    }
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
                        val hint = when (response.code) {
                            401, 403 -> "Access denied (HTTP ${response.code}). Check network/proxy or repository access."
                            404 -> "Model file not found at official source (HTTP 404)."
                            else -> "Official download failed (HTTP ${response.code}). Check Wi-Fi and try again."
                        }
                        throw IllegalStateException(hint)
                    } else {
                        consume(response, capturedLinkedSha256, capturedLinkedSize)
                        return
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    suspend fun removeModelPack() = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            closeActiveEngineLocked()
            verifiedDigestCacheKey = null
            if (modelFile.exists()) modelFile.delete()
            val legacyFile = File(modelDirectory, LEGACY_MULTIMODAL_MODEL_FILE)
            if (legacyFile.exists()) legacyFile.delete()
            if (verifiedSidecarFile.exists()) verifiedSidecarFile.delete()
            modelDirectory.listFiles()?.forEach { f ->
                if (f.name.startsWith("$DEFAULT_MODEL_FILE.") && (f.name.endsWith(".part") || f.name.endsWith(".prev"))) {
                    f.delete()
                }
            }
        }
        refreshStatus()
    }

    /** Verifies on-disk SHA-256 against the verified sidecar before JNI load, caching unchanged file metadata. */
    internal fun verifyInstalledModelDigestLocked(): Boolean {
        if (!isModelReady()) {
            verifiedDigestCacheKey = null
            closeActiveEngineLocked()
            if (_status.value.isInstalled) {
                _status.value = _status.value.copy(
                    isInstalled = false,
                    installedSizeMb = 0,
                    activeBackend = "Not loaded",
                    statusMessage = "Optional · Compact text-only query model (~165 MB)"
                )
            }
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
                    if (Thread.currentThread().isInterrupted) {
                        throw CancellationException("Model verification interrupted")
                    }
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
        } catch (ce: CancellationException) {
            throw ce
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
        ensureNativeLibraryLoaded()

        // Text-only query encoder: no vision/audio subgraphs loaded on phone; prefer GPU with CPU fallback
        val candidates = listOf(
            "GPU" to EmbeddingEngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.GPU()
            ),
            "CPU" to EmbeddingEngineConfig(
                modelPath = modelFile.absolutePath,
                backend = Backend.CPU()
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
                    statusMessage = "EmbeddingGemma 2 Text 270M active on $label"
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
        // Both GPU and CPU failed to initialize this intact file; report runtime error without destroying verified sidecar
        activeBackendName = "Not loaded"
        _status.value = _status.value.copy(
            isInstalled = isModelReady(),
            activeBackend = "Not loaded",
            statusMessage = "Model pack could not initialize — tap to retry or re-download",
            lastError = "LiteRT-LM runtime failed to initialize"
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

    /** Non-suspending teardown safe to invoke from ViewModel.onCleared(). */
    fun closeEngineAsync() {
        if (engineMutex.tryLock()) {
            try {
                closeActiveEngineLocked()
            } finally {
                engineMutex.unlock()
            }
            return
        }
        Thread {
            try {
                kotlinx.coroutines.runBlocking {
                    closeEngine()
                }
            } catch (_: Throwable) {
            }
        }.start()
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
     * Avoids blocking interactive search for 8 full seconds when cold prewarm is still verifying/loading.
     */
    suspend fun embedSearchQuery(rawQuery: String, mrlDims: Int = DEFAULT_MRL_DIMS): FloatArray? =
        withContext(Dispatchers.IO) {
            val cleaned = rawQuery.trim()
            if (cleaned.isEmpty()) return@withContext null
            val effectiveTimeoutMs = if (activeEngine == null && engineMutex.isLocked) 1_500L else 8_000L
            withTimeoutOrNull(effectiveTimeoutMs) {
                engineMutex.withLock {
                    val engine = getOrInitEngineLocked() ?: return@withLock null
                    try {
                        val prefixed = formatSearchQueryPrompt(cleaned)
                        val raw = engine.computeEmbedding(listOf(InputData.Text(prefixed))).embedding
                        truncateAndNormalize(raw, mrlDims).takeIf { it.isNotEmpty() }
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
                    truncateAndNormalize(raw, mrlDims).takeIf { it.isNotEmpty() }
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
                        truncateAndNormalize(raw, mrlDims).takeIf { it.isNotEmpty() }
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
                        truncateAndNormalize(raw, mrlDims).takeIf { it.isNotEmpty() }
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
                "Optional · Compact text-only model (~165 MB)"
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
        /** Pinned Hugging Face commit exported by the Home PC Companion (`google/embeddinggemma-2`). */
        const val HUB_REVISION = "f9972ac22e696a105c482202646979e33e4b5a1e"
        val COMPATIBLE_REVISIONS: List<String> = listOf(MODEL_REVISION, HUB_REVISION)
        const val DEFAULT_MODEL_FILE = "embeddinggemma-2-text-270m.litertlm"
        private const val LEGACY_MULTIMODAL_MODEL_FILE = "embeddinggemma-2-740m.litertlm"
        private const val VERIFIED_SIDECAR_FILE = ".model_verified.json"
        const val DEFAULT_OFFICIAL_REPO_RESOLVE_PREFIX =
            "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/main/"
        private const val DEFAULT_OFFICIAL_TREE_API_URL =
            "https://huggingface.co/api/models/litert-community/embeddinggemma-2-text-270m-litert-lm/tree/main"
        /** Official Google AI Edge LiteRT-LM repository for text-only EmbeddingGemma 2 270M (~165 MB). */
        const val DEFAULT_OFFICIAL_GOOGLE_URL =
            "${DEFAULT_OFFICIAL_REPO_RESOLVE_PREFIX}embeddinggemma-2-text-270m.litertlm"
        /** Optional release-pinned SHA-256 override; verified against official Hugging Face LFS SHA-256. */
        const val PINNED_MODEL_SHA256 = ""
        const val FULL_DIMS = 768
        const val LEGACY_MRL_DIMS = 256
        /** Standard full 768D EmbeddingGemma 2 vector length aligned with the PC Companion. */
        const val DEFAULT_MRL_DIMS = FULL_DIMS

        internal data class DiscoveredModelArtifact(
            val path: String,
            val sizeBytes: Long,
            val lfsSha256: String?
        )

        fun isCompatibleModel(modelId: String?, modelRevision: String?): Boolean {
            if (modelId != MODEL_ID) return false
            val rev = modelRevision?.trim().orEmpty()
            return rev == MODEL_REVISION || rev == HUB_REVISION
        }

        internal fun isValidSha256Hex(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

        internal fun extractLinkedSha256Header(rawHeader: String?): String? {
            val cleaned = rawHeader
                ?.trim()
                ?.removeSurrounding("\"")
                ?.removePrefix("W/")
                ?.removeSurrounding("\"")
                ?.lowercase()
                ?: return null
            return cleaned.takeIf { isValidSha256Hex(it) }
        }

        /**
         * Selects the best generic CPU/GPU `.litertlm` artifact from a Hugging Face `/tree/main` JSON array,
         * avoiding vendor-locked NPU-only builds when a standard cross-device `.litertlm` build exists.
         */
        internal fun selectBestLiteRtLmArtifact(treeJson: String): DiscoveredModelArtifact? {
            val arr = try {
                JSONArray(treeJson)
            } catch (_: Exception) {
                return null
            }
            val candidates = mutableListOf<DiscoveredModelArtifact>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("type", "") != "file") continue
                val path = obj.optString("path", "").trim()
                if (!path.endsWith(".litertlm", ignoreCase = true)) continue
                val lfs = obj.optJSONObject("lfs")
                val size = lfs?.optLong("size", 0L)?.takeIf { it > 0L } ?: obj.optLong("size", 0L)
                if (size > 0L && (size < MIN_VALID_MODEL_BYTES || size > MAX_MODEL_BYTES)) continue
                val oid = lfs?.optString("oid", "")?.trim()?.lowercase()?.takeIf { isValidSha256Hex(it) }
                candidates.add(DiscoveredModelArtifact(path = path, sizeBytes = size, lfsSha256 = oid))
            }
            if (candidates.isEmpty()) return null

            val vendorTokens = listOf("qnn", "qualcomm", "mediatek", "mtk", "npu", "tpu", "tensor", "sm8", "dimensity")
            return candidates.minWithOrNull(
                compareBy<DiscoveredModelArtifact>(
                    { candidate ->
                        val lower = candidate.path.lowercase()
                        if (vendorTokens.any { lower.contains(it) }) 1 else 0
                    },
                    { candidate ->
                        val lower = candidate.path.lowercase()
                        when {
                            lower == DEFAULT_MODEL_FILE -> 0
                            lower.contains("int4") || lower.contains("q4") -> 1
                            lower.contains("int8") || lower.contains("q8") -> 2
                            else -> 3
                        }
                    },
                    { candidate -> if (candidate.sizeBytes > 0L) candidate.sizeBytes else Long.MAX_VALUE }
                )
            )
        }

        private const val MIN_VALID_MODEL_BYTES = 10L * 1024L * 1024L // >= 10 MB sanity guard
        private const val MAX_MODEL_BYTES = 550L * 1024L * 1024L // 550 MB safety cap for text-only pack
        private const val MAX_REDIRECT_HOPS = 6
        private const val DOWNLOAD_OVERALL_TIMEOUT_MS = 20L * 60L * 1000L // 20 minutes
        private const val INFERENCE_TIMEOUT_MS = 15_000L

        private val OFFICIAL_GOOGLE_URL_PREFIXES = listOf(
            "https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm/resolve/",
            "https://huggingface.co/litert-community/embeddinggemma-2-740m-litert-lm/resolve/",
            "https://huggingface.co/litert-community/embeddinggemma-2-300m/resolve/",
            "https://huggingface.co/google/embeddinggemma-2/resolve/",
            "https://storage.googleapis.com/litert-models/embeddinggemma-2/",
            "https://storage.googleapis.com/ai-edge/embeddinggemma-2/",
            "https://storage.googleapis.com/ai-edge/embeddinggemma-2.",
            "https://dl.google.com/litert-models/embeddinggemma-2/"
        )

        /**
         * Trusted CDN/storage hosts reachable ONLY via an HTTPS redirect issued directly by an
         * official Google / Hugging Face origin (supports Hugging Face XetHub, regional CDN edges,
         * CloudFront, S3, R2, and Google Storage while blocking arbitrary hosts and private IPs).
         */
        private val ALLOWED_REDIRECT_EXACT_HOSTS = setOf(
            "huggingface.co",
            "hf.co",
            "dl.google.com",
            "storage.googleapis.com"
        )

        private val ALLOWED_REDIRECT_HOST_SUFFIXES = listOf(
            ".hf.co",
            ".huggingface.co",
            ".cloudfront.net",
            ".amazonaws.com",
            ".r2.cloudflarestorage.com",
            ".googleusercontent.com"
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
            if (host in ALLOWED_REDIRECT_EXACT_HOSTS) return true
            return ALLOWED_REDIRECT_HOST_SUFFIXES.any { suffix -> host.endsWith(suffix) && host.length > suffix.length }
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
                if (!v.isFinite()) return FloatArray(0)
                out[i] = v
                sumSq += (v * v).toDouble()
            }
            if (!sumSq.isFinite()) return FloatArray(0)
            val norm = sqrt(sumSq).toFloat()
            if (!norm.isFinite() || norm <= 1e-6f) return FloatArray(0)
            for (i in 0 until n) out[i] /= norm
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
         * (e.g., 768d vs 768d full precision, or gracefully falling back to 256d prefix for legacy vectors).
         */
        fun cosineSimilarityMrl(a: FloatArray, b: FloatArray): Float {
            val n = min(a.size, b.size)
            if (n == 0) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            for (i in 0 until n) {
                val ai = a[i]
                val bi = b[i]
                dot += ai * bi
                na += ai * ai
                nb += bi * bi
            }
            val denom = sqrt(na) * sqrt(nb)
            if (!dot.isFinite() || !denom.isFinite() || denom <= 1e-6f) return 0f
            val sim = dot / denom
            return if (sim.isFinite()) sim else 0f
        }

        /**
         * Zero-allocation exact float32 cosine similarity directly against a little-endian float32 BLOB.
         * Avoids allocating a temporary FloatArray/ByteBuffer for every candidate across 20,000+ vectors.
         */
        fun cosineSimilarityLittleEndianBytes(queryVec: FloatArray, blob: ByteArray): Float {
            val blobDims = blob.size / 4
            val n = min(queryVec.size, blobDims)
            if (n <= 0) return 0f
            var dot = 0f
            var na = 0f
            var nb = 0f
            var offset = 0
            for (i in 0 until n) {
                val bits = (blob[offset].toInt() and 0xFF) or
                    ((blob[offset + 1].toInt() and 0xFF) shl 8) or
                    ((blob[offset + 2].toInt() and 0xFF) shl 16) or
                    ((blob[offset + 3].toInt() and 0xFF) shl 24)
                val bv = Float.fromBits(bits)
                val av = queryVec[i]
                dot += av * bv
                na += av * av
                nb += bv * bv
                offset += 4
            }
            val denom = sqrt(na) * sqrt(nb)
            if (!dot.isFinite() || !denom.isFinite() || denom <= 1e-6f) return 0f
            val sim = dot / denom
            return if (sim.isFinite()) sim else 0f
        }

        /**
         * Unpacks a little-endian float32 BLOB directly into [dest] starting at [destOffset]
         * without allocating intermediate arrays or ByteBuffers.
         */
        fun unpackLittleEndianInto(blob: ByteArray, dest: FloatArray, destOffset: Int, count: Int) {
            var byteOffset = 0
            for (i in 0 until count) {
                val bits = (blob[byteOffset].toInt() and 0xFF) or
                    ((blob[byteOffset + 1].toInt() and 0xFF) shl 8) or
                    ((blob[byteOffset + 2].toInt() and 0xFF) shl 16) or
                    ((blob[byteOffset + 3].toInt() and 0xFF) shl 24)
                dest[destOffset + i] = Float.fromBits(bits)
                byteOffset += 4
            }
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

        private val nativeLibraryPreloaded = AtomicBoolean(false)

        /**
         * Loads `liblitertlm_jni.so` explicitly before LiteRT-LM's `NativeLibraryLoader.load()`
         * invokes `nativeCheckLoaded()`, preventing a spurious ART `No implementation found` log.
         */
        internal fun ensureNativeLibraryLoaded() {
            if (nativeLibraryPreloaded.get()) return
            synchronized(nativeLibraryPreloaded) {
                if (nativeLibraryPreloaded.get()) return
                try {
                    System.loadLibrary("litertlm_jni")
                    nativeLibraryPreloaded.set(true)
                } catch (e: UnsatisfiedLinkError) {
                    Log.w(TAG, "Direct preload of liblitertlm_jni skipped: ${e.message}")
                }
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
