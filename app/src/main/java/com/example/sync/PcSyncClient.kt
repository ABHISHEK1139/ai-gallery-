package com.example.sync

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.room.withTransaction
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.AuthorizedPersonReferenceRow
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PcTaskHistoryEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonMergeEventEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.PersonSplitEventEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.VideoMomentEntity
import com.example.media.SafFolderScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume

/**
 * The 7 truthful PC connection & processing states shown in the PC & Sync control center
 * and compact top-bar status pill.
 */
enum class PcConnectionUiState(val title: String) {
    NO_PC_CONNECTED("No PC connected"),
    PC_AVAILABLE("PC available"),
    TRANSFERRING("Transferring items to PC"),
    ANALYZING_ON_PC("Analyzing on PC"),
    RECEIVING_RESULTS("Receiving results"),
    CLEANUP_PENDING("Cleaning up temporary files"),
    UP_TO_DATE("Up to date")
}

data class PcStageProgress(
    val peopleFraction: Float = 0f,
    val scenesFraction: Float = 0f,
    val textFraction: Float = 0f,
    val subtitlesFraction: Float = 0f
)

data class DiscoveredPcHost(
    val serviceName: String,
    val host: String,
    val port: Int,
    val pcId: String? = null,
    val tlsSha256: String? = null
)

data class QrPairingPayload(
    val pcId: String,
    val pcName: String,
    val host: String,
    val port: Int,
    val tlsSha256: String,
    val sessionToken: String
)

data class PinCertificateProbe(
    val host: String,
    val port: Int,
    val certSha256Hex: String,
    val sasCode: String,
    val sessionNonce: String
)

data class ExchangedPinPairing(
    val pcId: String,
    val pcName: String,
    val host: String,
    val port: Int,
    val tlsSha256: String,
    val sessionToken: String
)

data class SyncProgressUpdate(
    val uiState: PcConnectionUiState,
    val phaseLabel: String,
    val transferFraction: Float,
    val analysisFraction: Float,
    val stageProgress: PcStageProgress = PcStageProgress(),
    val completedItems: Int = 0,
    val totalItems: Int = 0,
    val disconnectedWhileProcessing: Boolean = false
)

sealed interface SyncRunOutcome {
    data class Success(
        val batchId: String,
        val committedCount: Int,
        val message: String,
        val skippedOversizedCount: Int = 0
    ) : SyncRunOutcome
    data class IncompatibleVersion(val message: String) : SyncRunOutcome
    data class CertificateMismatch(val expectedSha256: String, val actualSha256: String) : SyncRunOutcome
    data class Error(
        val message: String,
        val disconnectedWhileProcessing: Boolean = false
    ) : SyncRunOutcome
}

class CertificatePinMismatchException(
    val expectedSha256: String,
    val actualSha256: String
) : CertificateException("PC security certificate fingerprint changed.")

sealed interface AlbumSelectionSpec {
    data object AllEligible : AlbumSelectionSpec
    data class Selected(val keys: Set<String>) : AlbumSelectionSpec
    data class Malformed(val raw: String, val error: String) : AlbumSelectionSpec
}

internal data class AuthorizedSyncScope(
    val eligibleCopies: List<MediaCopyEntity>,
    val itemsToUpload: List<Pair<MediaItemEntity, MediaCopyEntity>>,
    val authorizedItemsByHash: Map<String, Pair<MediaItemEntity, MediaCopyEntity>>,
    val authorizedFileHashes: Set<String>,
    val authorizedMediaIds: Set<Long>,
    val allActivePeople: List<PersonEntity>,
    val peopleEdits: List<PersonEntity>,
    val pcPersonLinks: List<PcPersonLinkEntity>,
    val referenceFacesByPersonUuid: Map<String, List<AuthorizedPersonReferenceRow>>,
    val mergeEvents: List<PersonMergeEventEntity>,
    val splitEvents: List<PersonSplitEventEntity>,
    val noteEdits: List<MemoryNoteEntity>,
    val correctionEdits: List<FaceCorrectionEntity>,
    val rejectionEdits: List<PersonRejectionEntity>,
    val maxCorrectionSeqIncluded: Long
)

internal data class DeltaCommitResult(
    val readyCount: Int,
    val partialCount: Int,
    val failedCount: Int,
    val totalProcessed: Int,
    val newUnnamedPeopleCount: Int
)

/**
 * Local-network PC Companion sync client for the single PC-only AI workflow:
 * - Bulk O(N) sync planning backed by independent per-PC `pc_task_history`
 * - Revision-based People, confirmed-reference, and face-correction sync
 * - PC-discovered People linking (`pc_person_links`) & manual-lock preservation
 * - 7 explicit UI states + 4-stage PC analysis progress (People, Scenes, Text, Subtitles)
 * - LAN-only TLS leaf SHA-256 pinning, resumable chunked uploads, and album revocation cleanup
 */
class PcSyncClient(
    private val context: Context,
    private val repository: GalleryRepository
) {
    companion object {
        const val SERVICE_TYPE = "_aigallery._tcp."
        const val PROTOCOL_VERSION = 2
        const val MIN_COMPAT_PROTOCOL = 1
        const val MAX_COMPAT_PROTOCOL = 2
        const val SCHEMA_VERSION = 2
        const val EMBEDDING_PROFILE = "embeddinggemma-2-740m-v1"
        const val SAFE_BATCH_MAX_FILES = 250
        const val SAFE_BATCH_MAX_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MAX_REFS_PER_PERSON = 15
        const val DISCONNECTED_PROCESSING_MESSAGE =
            "Your PC is processing the received items. Reconnect to collect results."

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        internal const val CHUNK_SIZE_BYTES = 512 * 1024
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9._:-]{1,253}$")
        private val pairSyncMutexes = ConcurrentHashMap<String, Mutex>()

        internal fun mutexForPair(deviceId: String, pcId: String): Mutex =
            pairSyncMutexes.computeIfAbsent("$deviceId::$pcId") { Mutex() }

        fun computeSasCode(certSha256Hex: String, sessionNonce: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("${certSha256Hex.lowercase()}:$sessionNonce".toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02X".format(it) }
            return "${hex.substring(0, 4)}-${hex.substring(4, 8)}"
        }

        fun isValidSha256Hex(value: String): Boolean = SHA256_HEX_REGEX.matches(value.trim().lowercase())

        fun isAllowedLocalLanHost(rawHost: String): Boolean {
            val host = rawHost.trim().removeSurrounding("[", "]")
            if (host.isBlank() || !SAFE_HOST_REGEX.matches(host)) return false
            if (host == "0.0.0.0" || host == "::") return false
            if (host.equals("localhost", ignoreCase = true) || host.endsWith(".local", ignoreCase = true)) {
                return true
            }
            val isNumericIp = host.all { it.isDigit() || it == '.' } || host.contains(':')
            if (isNumericIp) {
                return try {
                    val addr = InetAddress.getByName(host)
                    addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || isUniqueLocalIpv6(addr)
                } catch (_: Exception) {
                    false
                }
            }
            return !host.contains('.')
        }

        private fun isUniqueLocalIpv6(addr: InetAddress): Boolean {
            val bytes = addr.address
            return bytes.size == 16 && (bytes[0].toInt() and 0xFE) == 0xFC
        }

        fun parseQrPairingPayload(raw: String): Result<QrPairingPayload> {
            return try {
                val trimmed = raw.trim()
                val parsed = if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    QrPairingPayload(
                        pcId = obj.getString("pc_id").trim(),
                        pcName = obj.optString("pc_name", "Home PC").trim().ifBlank { "Home PC" },
                        host = obj.getString("host").trim(),
                        port = obj.optInt("port", 8765),
                        tlsSha256 = obj.getString("tls_sha256").trim().lowercase(),
                        sessionToken = obj.getString("token").trim()
                    )
                } else if (trimmed.startsWith("aigallery://")) {
                    val uri = Uri.parse(trimmed)
                    val host = uri.getQueryParameter("host")?.trim() ?: error("Missing host")
                    val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 8765
                    val sha = uri.getQueryParameter("sha256")?.trim()?.lowercase() ?: error("Missing tls_sha256")
                    val token = uri.getQueryParameter("token")?.trim() ?: error("Missing token")
                    val pcId = uri.getQueryParameter("pc_id")?.trim() ?: "pc_${sha.take(8)}"
                    val pcName = uri.getQueryParameter("name")?.trim()?.ifBlank { "Home PC" } ?: "Home PC"
                    QrPairingPayload(pcId, pcName, host, port, sha, token)
                } else {
                    return Result.failure(IllegalArgumentException("Unrecognized PC pairing QR format."))
                }

                if (parsed.pcId.isBlank() || parsed.sessionToken.isBlank()) {
                    return Result.failure(IllegalArgumentException("Pairing QR is missing required PC identity or token."))
                }
                if (parsed.port !in 1..65535) {
                    return Result.failure(IllegalArgumentException("Invalid PC port (${parsed.port})."))
                }
                if (!isValidSha256Hex(parsed.tlsSha256)) {
                    return Result.failure(IllegalArgumentException("Invalid PC certificate fingerprint format."))
                }
                if (!isAllowedLocalLanHost(parsed.host)) {
                    return Result.failure(IllegalArgumentException("Blocked non-local host (${parsed.host}). PC sync works on local Wi-Fi only."))
                }
                Result.success(parsed)
            } catch (e: Exception) {
                Result.failure(IllegalArgumentException("Invalid pairing QR payload: ${e.localizedMessage}"))
            }
        }

        internal fun parseSelectedAlbumsStrict(selectedAlbumsJson: String?): AlbumSelectionSpec {
            if (selectedAlbumsJson.isNullOrBlank()) return AlbumSelectionSpec.AllEligible
            val trimmed = selectedAlbumsJson.trim()
            if (trimmed == "[]") return AlbumSelectionSpec.AllEligible
            if (!trimmed.startsWith("[")) {
                return AlbumSelectionSpec.Malformed(trimmed, "Album selection must be a JSON array.")
            }
            return try {
                val arr = JSONArray(trimmed)
                val keys = LinkedHashSet<String>()
                for (i in 0 until arr.length()) {
                    val rawEl = arr.get(i)
                    if (rawEl !is String) {
                        return AlbumSelectionSpec.Malformed(trimmed, "Album entry at index $i is not a string.")
                    }
                    val v = rawEl.trim()
                    if (v.isNotBlank()) keys.add(v)
                }
                if (keys.isEmpty()) AlbumSelectionSpec.AllEligible else AlbumSelectionSpec.Selected(keys)
            } catch (e: Exception) {
                AlbumSelectionSpec.Malformed(trimmed, e.localizedMessage ?: "Invalid JSON syntax")
            }
        }
    }

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): okhttp3.Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Exception) {
                }
            }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    if (cont.isActive) {
                        cont.resume(response) {
                            try {
                                response.close()
                            } catch (_: Exception) {
                            }
                        }
                    } else {
                        try {
                            response.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            })
        }

    // --- mDNS Local Discovery ---
    fun discoverLocalHelpers(): Flow<List<DiscoveredPcHost>> = callbackFlow {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val stateLock = Any()
        val found = linkedMapOf<String, DiscoveredPcHost>()
        val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
        var isResolving = false
        var closed = false

        @Suppress("DEPRECATION")
        fun drainResolveQueueLocked() {
            if (closed || isResolving || pendingResolveQueue.isEmpty()) return
            val nextService = pendingResolveQueue.removeFirst()
            isResolving = true
            try {
                nsdManager.resolveService(nextService, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {
                        synchronized(stateLock) {
                            isResolving = false
                            drainResolveQueueLocked()
                        }
                    }

                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        val snapshot: List<DiscoveredPcHost>? = synchronized(stateLock) {
                            isResolving = false
                            val hostAddr = resolved.host?.hostAddress
                            var updated: List<DiscoveredPcHost>? = null
                            if (hostAddr != null && isAllowedLocalLanHost(hostAddr)) {
                                val attrs = runCatching { resolved.attributes }.getOrDefault(emptyMap())
                                val pcId = attrs["pc_id"]?.toString(Charsets.UTF_8)?.trim()?.ifBlank { null }
                                val rawTlsSha = attrs["tls_sha256"]?.toString(Charsets.UTF_8)?.trim()?.lowercase()
                                val tlsSha = rawTlsSha?.takeIf { isValidSha256Hex(it) }
                                val entry = DiscoveredPcHost(
                                    serviceName = resolved.serviceName ?: "Home PC",
                                    host = hostAddr,
                                    port = resolved.port,
                                    pcId = pcId,
                                    tlsSha256 = tlsSha
                                )
                                found[pcId ?: entry.serviceName] = entry
                                updated = found.values.toList()
                            }
                            drainResolveQueueLocked()
                            updated
                        }
                        if (snapshot != null) trySend(snapshot)
                    }
                })
            } catch (_: Exception) {
                isResolving = false
                drainResolveQueueLocked()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                trySend(synchronized(stateLock) { found.values.toList() })
            }
            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_aigallery") == true) {
                    synchronized(stateLock) {
                        if (!closed) {
                            pendingResolveQueue.addLast(serviceInfo)
                            drainResolveQueueLocked()
                        }
                    }
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val snapshot = synchronized(stateLock) {
                    found.values.removeAll { it.serviceName == serviceInfo.serviceName }
                    found.values.toList()
                }
                trySend(snapshot)
            }
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (_: Exception) {
            trySend(emptyList())
        }

        awaitClose {
            synchronized(stateLock) {
                closed = true
                pendingResolveQueue.clear()
            }
            try {
                nsdManager.stopServiceDiscovery(discoveryListener)
            } catch (_: Exception) {
            }
        }
    }

    // --- SAS-Verified PIN Pairing ---
    suspend fun probeCertificateForPinPairing(
        host: String,
        port: Int,
        pin: String
    ): Result<PinCertificateProbe> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        if (!isAllowedLocalLanHost(cleanHost)) {
            return@withContext Result.failure(
                IllegalArgumentException("Host '$cleanHost' is not on your local Wi-Fi network.")
            )
        }
        if (port !in 1..65535) {
            return@withContext Result.failure(IllegalArgumentException("Port must be between 1 and 65535."))
        }
        try {
            var leafCertSha256: String? = null
            val captureTrustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull() ?: throw CertificateException("No server certificate")
                    leafCertSha256 = sha256Hex(leaf.encoded)
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(captureTrustManager), SecureRandom())
            }
            val localAddr = InetAddress.getAllByName(cleanHost).firstOrNull { isLocalLanAddress(it) }
                ?: return@withContext Result.failure(
                    IllegalArgumentException("Host '$cleanHost' did not resolve to a local Wi-Fi address.")
                )
            (sslCtx.socketFactory.createSocket() as SSLSocket).use { sock ->
                sock.connect(InetSocketAddress(localAddr, port), 6000)
                sock.soTimeout = 6000
                sock.startHandshake()
            }
            val fingerprint = leafCertSha256
                ?: return@withContext Result.failure(IllegalStateException("Unable to read PC certificate."))
            val sas = computeSasCode(fingerprint, pin.trim())
            Result.success(PinCertificateProbe(cleanHost, port, fingerprint, sas, pin.trim()))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Could not reach Home PC at $cleanHost:$port (${e.localizedMessage})"))
        }
    }

    suspend fun exchangePinForToken(
        probe: PinCertificateProbe,
        deviceId: String,
        fallbackPcName: String
    ): Result<ExchangedPinPairing> = withContext(Dispatchers.IO) {
        if (!isAllowedLocalLanHost(probe.host) || !isValidSha256Hex(probe.certSha256Hex)) {
            return@withContext Result.failure(IllegalArgumentException("Invalid PC pairing probe"))
        }
        try {
            val client = buildPinnedHttpsClient(probe.certSha256Hex)
            val baseUrl = "https://${probe.host}:${probe.port}"
            val reqBody = JSONObject().apply {
                put("pin", probe.sessionNonce)
                put("device_id", deviceId)
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/pair/exchange-pin")
                .post(reqBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeCancellable(client, req).use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val detail = runCatching { JSONObject(raw).optString("detail", raw) }.getOrDefault(raw)
                    return@withContext Result.failure(
                        IllegalStateException(
                            if (resp.code == 429) "Too many failed PIN attempts on PC. Wait 5 minutes."
                            else "PIN exchange rejected (HTTP ${resp.code}): $detail"
                        )
                    )
                }
                val json = JSONObject(raw)
                val token = json.optString("token", "").trim()
                if (token.isBlank() || token.startsWith("pin_")) {
                    return@withContext Result.failure(IllegalStateException("PC did not return a valid session token."))
                }
                val pcId = json.optString("pc_id", "").ifBlank { "pc_${probe.certSha256Hex.take(8)}" }
                val pcName = json.optString("pc_name", "").ifBlank { fallbackPcName.ifBlank { "Home PC" } }
                Result.success(ExchangedPinPairing(pcId, pcName, probe.host, probe.port, probe.certSha256Hex, token))
            }
        } catch (e: CertificatePinMismatchException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("PIN exchange failed: ${e.localizedMessage}"))
        }
    }

    // --- Bulk O(N) Independent Per-PC Sync Planning ---

    /**
     * Determines whether [item] needs work on [pc] using independent per-PC [stageHistory].
     * After 5,000 items finish on this PC, adding 100 new items queues ONLY those 100 plus
     * failed, reported-incorrect, or outdated-revision stages.
     */
    internal fun needsPcWork(
        item: MediaItemEntity,
        pc: PairedPcEntity,
        stageHistory: Map<String, PcTaskHistoryEntity>,
        hasCompatibleEmbedding: Boolean,
        availableModels: Map<String, Boolean>? = null
    ): Boolean {
        if (item.pcAnalysisState == "excluded") return false
        if (item.reportedIncorrect) return true

        val embedAvailable = availableModels?.get("embeddings") ?: availableModels?.get("embedding") ?: true
        val ocrAvailable = availableModels?.get("ocr") ?: availableModels?.get("text") ?: true
        val speechAvailable = availableModels?.get("speech") ?: availableModels?.get("subtitles") ?: true
        val peopleAvailable = availableModels?.get("people") ?: availableModels?.get("faces") ?: false
        val expectedEmbedRev = EmbeddingGemmaEngine.MODEL_REVISION

        fun stageDone(name: String): Boolean {
            val h = stageHistory[name] ?: return false
            return h.state == "done" || h.state == "not_applicable"
        }

        val embHistory = stageHistory["embeddings"]
        val needsEmbeddings = embedAvailable && (
            !hasCompatibleEmbedding ||
                embHistory == null ||
                embHistory.state != "done" ||
                (embHistory.modelRevision.isNotBlank() && embHistory.modelRevision != expectedEmbedRev)
            )
        val needsPeople = peopleAvailable && !stageDone("people")

        return if (item.mediaType == "image") {
            val needsText = ocrAvailable && !stageDone("text")
            needsEmbeddings || needsText || needsPeople || item.pcAnalysisState in setOf("pending_pc", "failed")
        } else {
            val subHist = stageHistory["subtitles"]
            val upgradedFromProxy = pc.videoUploadMode == "original" && subHist?.inputKind == "proxy_720p"
            val needsSubtitles = speechAvailable && (!stageDone("subtitles") || upgradedFromProxy)
            needsSubtitles || needsEmbeddings || needsPeople || item.pcAnalysisState in setOf("pending_pc", "failed")
        }
    }

    /**
     * Builds the authorized sync plan in bulk (zero per-item DB loops!) with independent
     * per-PC task history and revision-based People/correction delta sync.
     */
    internal suspend fun buildAuthorizedScope(
        pc: PairedPcEntity,
        availableModels: Map<String, Boolean>? = null,
        maxRefsPerPerson: Int = DEFAULT_MAX_REFS_PER_PERSON
    ): AuthorizedSyncScope {
        val selection = parseSelectedAlbumsStrict(pc.selectedAlbumsJson)
        val selectedAlbums: Set<String>? = when (selection) {
            is AlbumSelectionSpec.AllEligible -> null
            is AlbumSelectionSpec.Selected -> selection.keys
            is AlbumSelectionSpec.Malformed -> throw IllegalArgumentException(
                "Album sync selection is corrupted (${selection.error}). Re-select albums in PC & Sync."
            )
        }

        val excludedKeys = repository.dao.getAllExcludedAlbums()
            .map { it.volumeName to it.bucketId }
            .toSet()

        val allEligibleCopies = repository.dao.getAllActiveCopies().filter { copy ->
            val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId(copy.album)
            (copy.volumeName to copy.bucketId) !in excludedKeys &&
                (copy.volumeName to legacyUnderscore) !in excludedKeys
        }

        val scopedCopies = if (selectedAlbums == null) {
            allEligibleCopies
        } else {
            allEligibleCopies.filter { copy ->
                copy.bucketId in selectedAlbums ||
                    "${copy.volumeName}:${copy.bucketId}" in selectedAlbums ||
                    copy.album in selectedAlbums
            }
        }

        val authorizedMediaIds = scopedCopies.mapNotNull { it.mediaId }.toSet()
        // Bulk load MediaItems in 500-ID chunks (never one query per item!)
        val itemsById = if (authorizedMediaIds.isEmpty()) emptyMap() else {
            authorizedMediaIds.chunked(500)
                .flatMap { repository.dao.getMediaItemsByIds(it) }
                .associateBy { it.id }
        }

        // Bulk load independent per-PC task history & compatible embedding media IDs
        val taskHistoryByHash = repository.dao.getAllTaskHistoryForPc(pc.pcId)
            .groupBy { it.fileHash }
            .mapValues { (_, list) -> list.associateBy { it.stage } }
        val compatibleEmbedIds = repository.dao.getCompatibleEmbeddingMediaIds(
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            modelRevision = EmbeddingGemmaEngine.MODEL_REVISION
        ).toSet()

        val itemsToUpload = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        val authorizedItemsByHash = LinkedHashMap<String, Pair<MediaItemEntity, MediaCopyEntity>>()
        val seenUploadIds = mutableSetOf<Long>()
        val authorizedFileHashes = mutableSetOf<String>()

        for (copy in scopedCopies) {
            val mid = copy.mediaId ?: continue
            val item = itemsById[mid] ?: continue
            if (item.pcAnalysisState == "excluded") continue
            authorizedFileHashes.add(item.fileHash)
            authorizedItemsByHash.putIfAbsent(item.fileHash, item to copy)
            val history = taskHistoryByHash[item.fileHash].orEmpty()
            val hasVec = item.id in compatibleEmbedIds
            if (needsPcWork(item, pc, history, hasVec, availableModels) && seenUploadIds.add(item.id)) {
                itemsToUpload.add(item to copy)
            }
        }

        // One-shot startup People directory + 15-reference stratified query + merge/split/correction deltas
        val allActivePeople = repository.dao.getAllPeople().filter { !it.isIgnored }
        val pendingPeople = repository.dao.getPeoplePendingSync()
        val pcPersonLinks = repository.dao.getAllPcPersonLinksForPc(pc.pcId)
        val referenceFacesByPersonUuid = repository.selectStratifiedReferenceFaces(
            maxRefsPerPerson = maxRefsPerPerson,
            allowedFileHashes = authorizedFileHashes
        )
        val newCorrections = repository.dao.getFaceCorrectionsAfterSeq(pc.lastSyncedEditSeq)
            .filter { it.fileHash in authorizedFileHashes }
        val newMerges = repository.dao.getPersonMergeEventsAfterSeq(pc.lastSyncedEditSeq)
        val newSplits = repository.dao.getPersonSplitEventsAfterSeq(pc.lastSyncedEditSeq)
        val maxSeq = maxOf(
            pc.lastSyncedEditSeq,
            newCorrections.maxOfOrNull { it.editSequence } ?: 0L,
            newMerges.maxOfOrNull { it.editSequence } ?: 0L,
            newSplits.maxOfOrNull { it.editSequence } ?: 0L
        )
        val scopedNotes = repository.dao.getAllMemoryNotes().filter { it.fileHash in authorizedFileHashes }
        val rejections = repository.dao.getAllPersonRejections()

        return AuthorizedSyncScope(
            eligibleCopies = scopedCopies,
            itemsToUpload = itemsToUpload,
            authorizedItemsByHash = authorizedItemsByHash,
            authorizedFileHashes = authorizedFileHashes,
            authorizedMediaIds = authorizedMediaIds,
            allActivePeople = allActivePeople,
            peopleEdits = pendingPeople,
            pcPersonLinks = pcPersonLinks,
            referenceFacesByPersonUuid = referenceFacesByPersonUuid,
            mergeEvents = newMerges,
            splitEvents = newSplits,
            noteEdits = scopedNotes,
            correctionEdits = newCorrections,
            rejectionEdits = rejections,
            maxCorrectionSeqIncluded = maxSeq
        )
    }

    /**
     * Builds paginated JSON bodies for `POST /sync/upload-edits` so startup People bootstrap,
     * stratified 15-reference face manifests, same-PC merge events, split/reassignment events,
     * face corrections, rejections, and memory notes stay under 256 KiB per HTTP page.
     */
    internal fun buildPeopleBootstrapPages(
        batchId: String,
        syncMode: String,
        maxRefsPerPerson: Int,
        scope: AuthorizedSyncScope,
        maxPageBytes: Int = 256 * 1024
    ): List<JSONObject> {
        val peopleSource = if (syncMode == "bootstrap") scope.allActivePeople else scope.peopleEdits
        val allRefRows = if (syncMode == "bootstrap") {
            scope.referenceFacesByPersonUuid.values.flatten()
        } else {
            val dirtyUuids = scope.peopleEdits.map { it.personUuid }.toSet() +
                scope.mergeEvents.map { it.targetPersonUuid }.toSet() +
                scope.splitEvents.mapNotNull { it.sourcePersonUuid }.toSet() +
                scope.splitEvents.mapNotNull { it.newPersonUuid }.toSet()
            scope.referenceFacesByPersonUuid
                .filterKeys { it in dirtyUuids }
                .values
                .flatten()
        }

        fun encodePerson(p: PersonEntity) = JSONObject().apply {
            put("person_uuid", p.personUuid)
            put("edit_revision", p.editRevision)
            put("display_name", p.displayName ?: JSONObject.NULL)
            put("relationship", p.relationship ?: JSONObject.NULL)
            put("is_self", p.isSelf)
            put("aliases_json", p.aliasesJson)
            put("is_ignored", p.isIgnored)
            put("updated_at", p.updatedAt)
        }

        fun encodeLink(l: PcPersonLinkEntity) = JSONObject().apply {
            put("pc_person_id", l.pcPersonId)
            put("person_uuid", l.personUuid ?: JSONObject.NULL)
            put("link_state", l.linkState)
            put("link_revision", l.linkRevision)
            put("updated_at", l.updatedAt)
        }

        fun encodeRef(r: AuthorizedPersonReferenceRow) = JSONObject().apply {
            put("person_uuid", r.personUuid)
            put("file_hash", r.fileHash)
            put("segment_time_sec", r.segmentTimeSec)
            put("bbox_norm", runCatching { JSONArray(r.bboxNormJson) }.getOrElse { JSONArray() })
            put("quality_score", r.qualityScore.toDouble())
            put("source_pc_person_id", r.sourcePcPersonId ?: JSONObject.NULL)
            put("manual_lock", r.manualLock)
        }

        fun encodeMerge(m: PersonMergeEventEntity) = JSONObject().apply {
            put("merge_event_uuid", m.mergeEventUuid)
            put("target_person_uuid", m.targetPersonUuid)
            put("absorbed_person_uuids", runCatching { JSONArray(m.absorbedPersonUuidsJson) }.getOrElse { JSONArray() })
            put("absorbed_pc_person_ids", runCatching { JSONArray(m.absorbedPcPersonIdsJson) }.getOrElse { JSONArray() })
            put("edit_sequence", m.editSequence)
            put("reverted", m.reverted)
            put("created_at", m.createdAt)
        }

        fun encodeSplit(s: PersonSplitEventEntity) = JSONObject().apply {
            put("split_event_uuid", s.splitEventUuid)
            put("source_person_uuid", s.sourcePersonUuid ?: JSONObject.NULL)
            put("source_pc_person_id", s.sourcePcPersonId ?: JSONObject.NULL)
            put("new_person_uuid", s.newPersonUuid ?: JSONObject.NULL)
            put("moved_faces", runCatching { JSONArray(s.movedFacesJson) }.getOrElse { JSONArray() })
            put("recheck_unlocked_faces", s.recheckUnlockedFaces)
            put("edit_sequence", s.editSequence)
            put("reverted", s.reverted)
            put("created_at", s.createdAt)
        }

        fun encodeCorrection(c: FaceCorrectionEntity) = JSONObject().apply {
            put("correction_uuid", c.correctionUuid)
            put("file_hash", c.fileHash)
            put("segment_time_sec", c.segmentTimeSec)
            put("bbox_norm_json", c.bboxNormJson)
            put("person_uuid", c.personUuid ?: JSONObject.NULL)
            put("pc_person_id", c.pcPersonId ?: JSONObject.NULL)
            put("action", c.action)
            put("status", c.status)
            put("edit_sequence", c.editSequence)
            put("updated_at", c.updatedAt)
        }

        fun encodeRejection(r: PersonRejectionEntity) = JSONObject().apply {
            put("person_a_uuid", r.personAUuid)
            put("person_b_uuid", r.personBUuid)
        }

        fun encodeNote(n: MemoryNoteEntity) = JSONObject().apply {
            put("file_hash", n.fileHash)
            put("note_revision", n.revision)
            put("body", n.body)
            put("updated_at", n.updatedAt)
        }

        // Chunk references so each HTTP request stays comfortably under maxPageBytes
        val refsPerPage = (maxPageBytes / 450).coerceIn(25, 450)
        val refChunks = if (allRefRows.isEmpty()) listOf(emptyList()) else allRefRows.chunked(refsPerPage)
        val pages = ArrayList<JSONObject>(refChunks.size)
        val totalPages = refChunks.size

        refChunks.forEachIndexed { idx, refChunk ->
            val obj = JSONObject().apply {
                put("batch_id", batchId)
                put("sync_mode", syncMode)
                put("page_index", idx)
                put("page_count", totalPages)
                put("max_refs_per_person", maxRefsPerPerson)
                put("people_edits", JSONArray().apply {
                    if (idx == 0) peopleSource.forEach { put(encodePerson(it)) }
                })
                put("pc_person_links", JSONArray().apply {
                    if (idx == 0) scope.pcPersonLinks.forEach { put(encodeLink(it)) }
                })
                put("person_reference_faces", JSONArray().apply {
                    refChunk.forEach { put(encodeRef(it)) }
                })
                put("merge_events", JSONArray().apply {
                    if (idx == 0) scope.mergeEvents.forEach { put(encodeMerge(it)) }
                })
                put("split_events", JSONArray().apply {
                    if (idx == 0) scope.splitEvents.forEach { put(encodeSplit(it)) }
                })
                put("correction_edits", JSONArray().apply {
                    if (idx == 0) scope.correctionEdits.forEach { put(encodeCorrection(it)) }
                })
                put("person_rejections", JSONArray().apply {
                    if (idx == 0) scope.rejectionEdits.forEach { put(encodeRejection(it)) }
                })
                put("note_edits", JSONArray().apply {
                    if (idx == 0) scope.noteEdits.forEach { put(encodeNote(it)) }
                })
            }
            pages.add(obj)
        }
        return pages
    }

    internal suspend fun isCopyStillAuthorizedForPc(pcId: String, copy: MediaCopyEntity): Boolean {
        val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId(copy.album)
        if (repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId) ||
            repository.dao.isAlbumExcluded(copy.volumeName, legacyUnderscore)
        ) return false
        val latestPc = repository.dao.getPairedPc(pcId) ?: return false
        return when (val sel = parseSelectedAlbumsStrict(latestPc.selectedAlbumsJson)) {
            is AlbumSelectionSpec.AllEligible -> true
            is AlbumSelectionSpec.Selected -> copy.bucketId in sel.keys ||
                "${copy.volumeName}:${copy.bucketId}" in sel.keys ||
                copy.album in sel.keys
            is AlbumSelectionSpec.Malformed -> false
        }
    }

    // --- Exclusion Cleanup on PC ---
    suspend fun revokeExcludedItemsOnPc(
        pc: PairedPcEntity,
        fileHashes: List<String>,
        volumeName: String,
        bucketId: String
    ): Boolean = withContext(Dispatchers.IO) {
        if (fileHashes.isEmpty() || pc.certMismatchBlocked || !isAllowedLocalLanHost(pc.hostHint)) {
            return@withContext false
        }
        try {
            val client = buildPinnedHttpsClient(pc.tlsSha256)
            val baseUrl = "https://${pc.hostHint}:${pc.port}"
            val body = JSONObject().apply {
                put("batch_id", "revoke_${UUID.randomUUID().toString().take(8)}")
                put("file_hashes", JSONArray(fileHashes.distinct()))
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/sync/revoke-items")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeCancellable(client, req).use { resp ->
                if (resp.isSuccessful) {
                    repository.updateExcludedAlbumCleanupState(volumeName, bucketId, "cleaned")
                    true
                } else false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Best-effort notification to a paired PC when photos/videos are deleted externally on the phone
     * so the PC can also remove their derived index rows and faces.
     */
    suspend fun revokeDeletedItemsOnPc(
        pc: PairedPcEntity,
        fileHashes: List<String>
    ): Boolean = withContext(Dispatchers.IO) {
        if (fileHashes.isEmpty() || pc.certMismatchBlocked || !isAllowedLocalLanHost(pc.hostHint)) {
            return@withContext false
        }
        try {
            val client = buildPinnedHttpsClient(pc.tlsSha256)
            val baseUrl = "https://${pc.hostHint}:${pc.port}"
            val body = JSONObject().apply {
                put("batch_id", "deleted_${UUID.randomUUID().toString().take(8)}")
                put("reason", "deleted_on_phone")
                put("file_hashes", JSONArray(fileHashes.distinct()))
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/sync/revoke-items")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeCancellable(client, req).use { resp -> resp.isSuccessful }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    // --- Full Resumable LAN Sync ---
    suspend fun syncWithPairedPc(
        deviceId: String,
        pc: PairedPcEntity,
        resolvedHostOverride: String? = null,
        onProgress: (SyncProgressUpdate) -> Unit = {}
    ): SyncRunOutcome = withContext(Dispatchers.IO) {
        val mutex = mutexForPair(deviceId, pc.pcId)
        mutex.withLock {
            val targetHost = resolvedHostOverride?.trim()?.takeIf { it.isNotBlank() } ?: pc.hostHint.trim()
            if (pc.certMismatchBlocked) {
                return@withLock SyncRunOutcome.Error("Security certificate changed for ${pc.pcName}. Re-pair to resume.")
            }
            if (!isAllowedLocalLanHost(targetHost) || !isValidSha256Hex(pc.tlsSha256)) {
                return@withLock SyncRunOutcome.Error("Invalid local PC address or certificate pin.")
            }

            val client = buildPinnedHttpsClient(pc.tlsSha256)
            val baseUrl = "https://$targetHost:${pc.port}"

            try {
                // 1. Handshake
                onProgress(
                    SyncProgressUpdate(
                        uiState = PcConnectionUiState.PC_AVAILABLE,
                        phaseLabel = "Connecting to ${pc.pcName}...",
                        transferFraction = 0f,
                        analysisFraction = 0f
                    )
                )
                val openBatch = repository.dao.getLatestOpenSyncBatchForPc(deviceId, pc.pcId)
                val batchId = openBatch?.batchId ?: "batch_${UUID.randomUUID().toString().take(12)}"
                val phonePeopleCount = repository.dao.getAllPeople().count { !it.isIgnored }
                val phoneMaxEditSeq = repository.getMaxEditSequence()
                val handshakeBody = JSONObject().apply {
                    put("device_id", deviceId)
                    put("batch_id", batchId)
                    put("protocol_version", PROTOCOL_VERSION)
                    put("schema_version", SCHEMA_VERSION)
                    put("embedding_profile", EMBEDDING_PROFILE)
                    put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
                    put("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION)
                    put("phone_people_count", phonePeopleCount)
                    put("phone_max_edit_sequence", phoneMaxEditSeq)
                }.toString()

                val handshakeReq = Request.Builder()
                    .url("$baseUrl/sync/handshake")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .post(handshakeBody.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                val handshakeJson = executeCancellable(client, handshakeReq).use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 401 || resp.code == 403) {
                        return@withLock SyncRunOutcome.Error("Pairing expired on ${pc.pcName}. Re-pair to sync.")
                    }
                    if (!resp.isSuccessful) {
                        return@withLock SyncRunOutcome.Error("Could not connect to ${pc.pcName} (HTTP ${resp.code}).")
                    }
                    JSONObject(raw.ifBlank { "{}" })
                }

                val serverProtocol = handshakeJson.optInt("protocol_version", 1)
                if (serverProtocol !in MIN_COMPAT_PROTOCOL..MAX_COMPAT_PROTOCOL) {
                    return@withLock SyncRunOutcome.IncompatibleVersion(
                        "PC Companion protocol v$serverProtocol is not compatible with this app."
                    )
                }

                val availableModels = parseAvailableModels(handshakeJson.opt("available_models"))
                val maxFileBytes = handshakeJson.optLong("max_file_bytes", DEFAULT_MAX_FILE_BYTES)
                    .coerceIn(10L * 1024 * 1024, DEFAULT_MAX_FILE_BYTES)
                val maxRefsPerPerson = handshakeJson.optInt("max_refs_per_person", DEFAULT_MAX_REFS_PER_PERSON)
                    .coerceIn(1, 30)
                val needsPeopleBootstrap = handshakeJson.optBoolean(
                    "needs_people_bootstrap",
                    pc.lastSyncUtc == null
                )

                // Retry any pending excluded-album revocations automatically
                val pendingRevocations = repository.dao.getAllExcludedAlbums().filter { it.cleanupState == "revoking" }
                for (ex in pendingRevocations) {
                    val hashes = repository.dao.getFileHashesInAlbum(ex.volumeName, ex.bucketId)
                    if (hashes.isEmpty()) {
                        repository.updateExcludedAlbumCleanupState(ex.volumeName, ex.bucketId, "cleaned")
                    } else {
                        revokeExcludedItemsOnPc(pc.copy(hostHint = targetHost), hashes, ex.volumeName, ex.bucketId)
                    }
                }

                // 2. Plan authorized upload batch & one-shot People bootstrap/deltas in bulk
                val scope = buildAuthorizedScope(pc, availableModels, maxRefsPerPerson)
                val hasEditsToSend = needsPeopleBootstrap ||
                    scope.peopleEdits.isNotEmpty() ||
                    scope.mergeEvents.isNotEmpty() ||
                    scope.splitEvents.isNotEmpty() ||
                    scope.correctionEdits.isNotEmpty() ||
                    scope.noteEdits.isNotEmpty()

                if (scope.itemsToUpload.isEmpty() && !hasEditsToSend && openBatch == null) {
                    onProgress(
                        SyncProgressUpdate(
                            uiState = PcConnectionUiState.UP_TO_DATE,
                            phaseLabel = "Everything is up to date",
                            transferFraction = 1f,
                            analysisFraction = 1f
                        )
                    )
                    return@withLock SyncRunOutcome.Success(batchId, 0, "Everything is already up to date.")
                }

                // 2b. Startup People & Face ID Sync (`POST /sync/upload-edits`) BEFORE media upload.
                // Same PC returns empty missing_ref_file_hashes (zero re-uploads on merge).
                // New/reset PC returns missing_ref_file_hashes so only needed reference photos are uploaded.
                var editsPreuploaded = false
                val missingRefHashes = LinkedHashSet<String>()
                if (hasEditsToSend) {
                    val syncMode = if (needsPeopleBootstrap) "bootstrap" else "delta"
                    val editPages = buildPeopleBootstrapPages(
                        batchId = batchId,
                        syncMode = syncMode,
                        maxRefsPerPerson = maxRefsPerPerson,
                        scope = scope
                    )
                    var supported = true
                    for (pageObj in editPages) {
                        currentCoroutineContext().ensureActive()
                        val editReq = Request.Builder()
                            .url("$baseUrl/sync/upload-edits")
                            .header("Authorization", "Bearer ${pc.sessionToken}")
                            .post(pageObj.toString().toRequestBody(JSON_MEDIA_TYPE))
                            .build()
                        executeCancellable(client, editReq).use { resp ->
                            if (resp.code == 404) {
                                supported = false
                            } else if (!resp.isSuccessful) {
                                return@withLock SyncRunOutcome.Error("Failed to sync People edits (HTTP ${resp.code}).")
                            } else {
                                val rJson = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                                val missingArr = rJson.optJSONArray("missing_ref_file_hashes")
                                if (missingArr != null) {
                                    for (i in 0 until missingArr.length()) {
                                        val h = missingArr.optString(i, "").trim()
                                        if (h.isNotBlank() && h in scope.authorizedFileHashes) {
                                            missingRefHashes.add(h)
                                        }
                                    }
                                }
                            }
                        }
                        if (!supported) break
                    }
                    editsPreuploaded = supported
                }

                // Merge regular new media items + any authorized reference photos requested by a new/reset PC
                val itemsBatch = LinkedHashMap<String, Pair<MediaItemEntity, MediaCopyEntity>>()
                for (pair in scope.itemsToUpload.take(SAFE_BATCH_MAX_FILES)) {
                    itemsBatch[pair.first.fileHash] = pair
                }
                val refOnlyHashes = HashSet<String>()
                for (refHash in missingRefHashes) {
                    if (refHash !in itemsBatch) {
                        val refPair = scope.authorizedItemsByHash[refHash] ?: continue
                        itemsBatch[refHash] = refPair
                        refOnlyHashes.add(refHash)
                    }
                }
                val uploadList = itemsBatch.values.toList()

                val now = repository.nowUtcIso()
                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = batchId,
                        createdAt = openBatch?.createdAt ?: now,
                        status = "uploading",
                        totalItems = uploadList.size
                    )
                )

                // 3. Upload authorized items (resumable 512 KiB chunks)
                val uploadedItems = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
                val inputKindByHash = mutableMapOf<String, String>()
                var skippedOversized = 0

                uploadList.forEachIndexed { idx, (item, copy) ->
                    currentCoroutineContext().ensureActive()
                    if (!isCopyStillAuthorizedForPc(pc.pcId, copy)) return@forEachIndexed

                    val fraction = idx.toFloat() / uploadList.size.coerceAtLeast(1).toFloat()
                    onProgress(
                        SyncProgressUpdate(
                            uiState = PcConnectionUiState.TRANSFERRING,
                            phaseLabel = "Sending ${idx + 1} of ${uploadList.size} items to ${pc.pcName}...",
                            transferFraction = fraction,
                            analysisFraction = 0f,
                            completedItems = idx,
                            totalItems = uploadList.size
                        )
                    )

                    val uri = Uri.parse(copy.mobileUri)
                    var uploadInputKind = "original"
                    var proxyFile: File? = null
                    if (item.mediaType == "video" && pc.videoUploadMode == "proxy_720p") {
                        proxyFile = getOrTranscode720pProxy(uri, batchId, item.fileHash)
                        if (proxyFile != null) uploadInputKind = "proxy_720p"
                    }

                    val openStream: () -> InputStream? = {
                        if (proxyFile != null && proxyFile.exists()) FileInputStream(proxyFile)
                        else context.contentResolver.openInputStream(uri)
                    }
                    val sizeAndSha = computeStreamSizeAndSha256(openStream) ?: return@forEachIndexed
                    val (payloadBytes, payloadSha) = sizeAndSha
                    if (payloadBytes > maxFileBytes) {
                        skippedOversized++
                        proxyFile?.delete()
                        return@forEachIndexed
                    }

                    val existingUpload = repository.dao.getSyncUpload(deviceId, pc.pcId, batchId, item.fileHash)
                    val startOffset = if (existingUpload != null && existingUpload.payloadSha256 == payloadSha) {
                        existingUpload.durableOffset.coerceIn(0L, payloadBytes)
                    } else 0L
                    val uploadRole = if (item.fileHash in refOnlyHashes) "person_reference" else "new_media"

                    val uploadRes = streamFileInChunks(
                        client = client,
                        baseUrl = baseUrl,
                        sessionToken = pc.sessionToken,
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = batchId,
                        fileHash = item.fileHash,
                        payloadSha256 = payloadSha,
                        totalBytes = payloadBytes,
                        startOffset = startOffset,
                        inputKind = uploadInputKind,
                        uploadRole = uploadRole,
                        verifyAuthorizedBeforeChunk = { isCopyStillAuthorizedForPc(pc.pcId, copy) },
                        openStream = openStream
                    )
                    proxyFile?.delete()
                    if (uploadRes.isSuccess) {
                        uploadedItems.add(item to copy)
                        inputKindByHash[item.fileHash] = uploadInputKind
                    }
                }

                // 4. Trigger PC analysis
                onProgress(
                    SyncProgressUpdate(
                        uiState = PcConnectionUiState.ANALYZING_ON_PC,
                        phaseLabel = "Starting analysis on ${pc.pcName}...",
                        transferFraction = 1f,
                        analysisFraction = 0.05f,
                        completedItems = uploadedItems.size,
                        totalItems = uploadList.size
                    )
                )

                val triggerPayload = JSONObject().apply {
                    put("batch_id", batchId)
                    put("video_upload_mode", pc.videoUploadMode)
                    put("edits_preuploaded", editsPreuploaded)
                    put("media_items", JSONArray().apply {
                        uploadedItems.forEach { (item, copy) ->
                            put(JSONObject().apply {
                                put("file_hash", item.fileHash)
                                put("media_type", item.mediaType)
                                put("input_kind", inputKindByHash[item.fileHash] ?: "original")
                                put("upload_role", if (item.fileHash in refOnlyHashes) "person_reference" else "new_media")
                                put("display_name", copy.displayName)
                                put("album", copy.album)
                            })
                        }
                    })
                    if (!editsPreuploaded) {
                        val fallbackPage = buildPeopleBootstrapPages(
                            batchId = batchId,
                            syncMode = if (needsPeopleBootstrap) "bootstrap" else "delta",
                            maxRefsPerPerson = maxRefsPerPerson,
                            scope = scope
                        ).firstOrNull()
                        if (fallbackPage != null) {
                            put("people_edits", fallbackPage.optJSONArray("people_edits") ?: JSONArray())
                            put("pc_person_links", fallbackPage.optJSONArray("pc_person_links") ?: JSONArray())
                            put("person_reference_faces", fallbackPage.optJSONArray("person_reference_faces") ?: JSONArray())
                            put("merge_events", fallbackPage.optJSONArray("merge_events") ?: JSONArray())
                            put("split_events", fallbackPage.optJSONArray("split_events") ?: JSONArray())
                            put("note_edits", fallbackPage.optJSONArray("note_edits") ?: JSONArray())
                            put("correction_edits", fallbackPage.optJSONArray("correction_edits") ?: JSONArray())
                            put("person_rejections", fallbackPage.optJSONArray("person_rejections") ?: JSONArray())
                        }
                    }
                }.toString()

                val triggerReq = Request.Builder()
                    .url("$baseUrl/sync/trigger-upgrade")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .post(triggerPayload.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                executeCancellable(client, triggerReq).use { resp ->
                    if (!resp.isSuccessful) {
                        return@withLock SyncRunOutcome.Error("PC could not start analysis (HTTP ${resp.code}).")
                    }
                }

                // Mark uploaded items as 'processing' in local DB
                repository.database.withTransaction {
                    val ts = repository.nowUtcIso()
                    uploadedItems.forEach { (item, _) ->
                        repository.dao.updateMediaItem(item.copy(pcAnalysisState = "processing", updatedAt = ts))
                    }
                    repository.dao.upsertSyncBatch(
                        SyncBatchEntity(
                            deviceId = deviceId,
                            pcId = pc.pcId,
                            batchId = batchId,
                            createdAt = openBatch?.createdAt ?: now,
                            status = "processing",
                            totalItems = uploadedItems.size,
                            transferredItems = uploadedItems.size
                        )
                    )
                }

                // 5. Poll PC analysis progress (4 stages: People, Scenes, Text, Subtitles)
                var pollState = "processing"
                var consecutiveErrors = 0
                val deadlineMs = android.os.SystemClock.elapsedRealtime() + 15L * 60_000L
                while (pollState !in setOf("ready", "failed", "error", "acked")) {
                    currentCoroutineContext().ensureActive()
                    if (android.os.SystemClock.elapsedRealtime() > deadlineMs) {
                        onProgress(
                            SyncProgressUpdate(
                                uiState = PcConnectionUiState.ANALYZING_ON_PC,
                                phaseLabel = DISCONNECTED_PROCESSING_MESSAGE,
                                transferFraction = 1f,
                                analysisFraction = 0.5f,
                                disconnectedWhileProcessing = true
                            )
                        )
                        return@withLock SyncRunOutcome.Error(
                            message = DISCONNECTED_PROCESSING_MESSAGE,
                            disconnectedWhileProcessing = true
                        )
                    }
                    val stReq = Request.Builder()
                        .url("$baseUrl/sync/status?batch_id=${Uri.encode(batchId)}")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .get()
                        .build()

                    try {
                        executeCancellable(client, stReq).use { resp ->
                            if (resp.code == 404) {
                                pollState = if (serverProtocol == 1) "ready" else "acked"
                            } else if (!resp.isSuccessful) {
                                throw IllegalStateException("HTTP ${resp.code}")
                            } else {
                                val stJson = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                                pollState = stJson.optString("state", "processing")
                                val overall = stJson.optDouble("progress", 0.35).toFloat().coerceIn(0f, 1f)
                                val sp = parseStageProgress(stJson.optJSONObject("stage_progress"), overall)
                                if (pollState == "failed" || pollState == "error") {
                                    val errMsg = stJson.optString("error", "PC analysis failed.")
                                    return@withLock SyncRunOutcome.Error(errMsg)
                                }
                                onProgress(
                                    SyncProgressUpdate(
                                        uiState = PcConnectionUiState.ANALYZING_ON_PC,
                                        phaseLabel = "Analyzing on ${pc.pcName} (${(overall * 100).toInt()}%)...",
                                        transferFraction = 1f,
                                        analysisFraction = overall,
                                        stageProgress = sp,
                                        completedItems = uploadedItems.size,
                                        totalItems = uploadList.size
                                    )
                                )
                            }
                        }
                        consecutiveErrors = 0
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: CertificatePinMismatchException) {
                        throw e
                    } catch (_: Exception) {
                        consecutiveErrors++
                        if (consecutiveErrors >= 4) {
                            onProgress(
                                SyncProgressUpdate(
                                    uiState = PcConnectionUiState.ANALYZING_ON_PC,
                                    phaseLabel = DISCONNECTED_PROCESSING_MESSAGE,
                                    transferFraction = 1f,
                                    analysisFraction = 0.5f,
                                    disconnectedWhileProcessing = true
                                )
                            )
                            return@withLock SyncRunOutcome.Error(
                                message = DISCONNECTED_PROCESSING_MESSAGE,
                                disconnectedWhileProcessing = true
                            )
                        }
                        delay(2000L)
                        continue
                    }
                    if (pollState == "ready" || pollState == "acked") break
                    delay(1200L)
                }

                // 6. Receive signed delta results
                onProgress(
                    SyncProgressUpdate(
                        uiState = PcConnectionUiState.RECEIVING_RESULTS,
                        phaseLabel = "Receiving results from ${pc.pcName}...",
                        transferFraction = 1f,
                        analysisFraction = 0.92f,
                        stageProgress = PcStageProgress(1f, 1f, 1f, 1f),
                        completedItems = uploadedItems.size,
                        totalItems = uploadList.size
                    )
                )

                val pullReq = Request.Builder()
                    .url("$baseUrl/sync/pull-delta?batch_id=${Uri.encode(batchId)}")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .get()
                    .build()

                val (deltaBytes, deltaDigest) = executeCancellable(client, pullReq).use { resp ->
                    if (!resp.isSuccessful) {
                        return@withLock SyncRunOutcome.Error("Failed to receive results (HTTP ${resp.code}).")
                    }
                    val expectedSha = resp.header("X-Delta-Sha256")?.trim()?.lowercase().orEmpty()
                    val raw = resp.body?.bytes() ?: ByteArray(0)
                    val actualSha = sha256Hex(raw)
                    if (expectedSha.isBlank() || !isValidSha256Hex(expectedSha) || expectedSha != actualSha) {
                        return@withLock SyncRunOutcome.Error("Result integrity check failed. Aborted safely.")
                    }
                    raw to actualSha
                }

                val deltaJson = JSONObject(String(deltaBytes, Charsets.UTF_8))
                val commitResult = commitDeltaAtomically(
                    batchId = batchId,
                    deviceId = deviceId,
                    pcId = pc.pcId,
                    deltaDigest = deltaDigest,
                    deltaJson = deltaJson
                )

                // Clear pending sync flags on synced people & advance lastSyncedEditSeq
                if (scope.peopleEdits.isNotEmpty()) {
                    repository.dao.clearPeopleSyncPending(scope.peopleEdits.map { it.personUuid })
                }
                repository.updatePairedPcSyncStatsIfUnchanged(
                    pcId = pc.pcId,
                    expectedSessionToken = pc.sessionToken,
                    hostHint = targetHost,
                    lastSyncUtc = repository.nowUtcIso(),
                    lastSyncedCount = commitResult.totalProcessed,
                    lastSyncedEditSeq = scope.maxCorrectionSeqIncluded
                )

                // 7. Confirm temporary cleanup on PC
                onProgress(
                    SyncProgressUpdate(
                        uiState = PcConnectionUiState.CLEANUP_PENDING,
                        phaseLabel = "Cleaning up temporary files on ${pc.pcName}...",
                        transferFraction = 1f,
                        analysisFraction = 1f,
                        stageProgress = PcStageProgress(1f, 1f, 1f, 1f),
                        completedItems = commitResult.totalProcessed,
                        totalItems = commitResult.totalProcessed
                    )
                )
                val acked = sendBatchAck(client, baseUrl, pc.sessionToken, batchId, deltaDigest)
                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = batchId,
                        createdAt = openBatch?.createdAt ?: now,
                        status = if (acked) "acked" else "cleanup_pending",
                        deltaSha256 = deltaDigest,
                        totalItems = commitResult.totalProcessed,
                        transferredItems = commitResult.totalProcessed,
                        processedItems = commitResult.readyCount
                    )
                )

                onProgress(
                    SyncProgressUpdate(
                        uiState = if (acked) PcConnectionUiState.UP_TO_DATE else PcConnectionUiState.CLEANUP_PENDING,
                        phaseLabel = if (acked) "Up to date" else "Cleaning up temporary files",
                        transferFraction = 1f,
                        analysisFraction = 1f,
                        stageProgress = PcStageProgress(1f, 1f, 1f, 1f),
                        completedItems = commitResult.totalProcessed,
                        totalItems = commitResult.totalProcessed
                    )
                )

                val summaryMsg = buildString {
                    append("Updated ${commitResult.readyCount} items from ${pc.pcName}")
                    if (commitResult.newUnnamedPeopleCount > 0) {
                        append(" · ${commitResult.newUnnamedPeopleCount} new people to name")
                    }
                }
                SyncRunOutcome.Success(batchId, commitResult.readyCount, summaryMsg, skippedOversized)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CertificatePinMismatchException) {
                repository.dao.upsertPairedPc(pc.copy(certMismatchBlocked = true))
                SyncRunOutcome.CertificateMismatch(e.expectedSha256, e.actualSha256)
            } catch (e: Exception) {
                SyncRunOutcome.Error(e.localizedMessage ?: "Connection to ${pc.pcName} interrupted.")
            }
        }
    }

    /**
     * Atomically commits PC delta results inside ONE Room transaction:
     * - Imports scene descriptions, visual labels, OCR text, mood tags, and verified EmbeddingGemma 2 vectors
     * - Imports timestamped video moments (`visual_scene`, `speech_utterance`, `person_appearance`)
     *   while strictly protecting user-authored `manual` and `legacy_unknown` captions
     * - Imports PC-discovered People groups into `pc_person_links` ("Needs a name") while preserving
     *   existing confirmed links, manual face locks, and person rejections
     * - Updates independent `pc_task_history` and invalidates the Search cache via `bumpLibraryRevision()`
     */
    internal suspend fun commitDeltaAtomically(
        batchId: String,
        deviceId: String,
        pcId: String,
        deltaDigest: String,
        deltaJson: JSONObject
    ): DeltaCommitResult {
        val now = repository.nowUtcIso()
        var readyCount = 0
        var partialCount = 0
        var failedCount = 0
        var totalProcessed = 0
        var newUnnamedPeopleCount = 0

        repository.database.withTransaction {
            val rejections = repository.dao.getAllPersonRejections()
            val rejectedPairs = rejections.map { it.personAUuid to it.personBUuid }.toSet()
            fun isPairRejected(u1: String, u2: String): Boolean {
                val a = if (u1 < u2) u1 else u2
                val b = if (u1 < u2) u2 else u1
                return (a to b) in rejectedPairs
            }

            // 1. Commit media item outputs (scenes, OCR, embeddings, video moments)
            val items = deltaJson.optJSONArray("items") ?: JSONArray()
            val touchedMediaIds = mutableSetOf<Long>()

            for (i in 0 until items.length().coerceAtMost(5000)) {
                val obj = items.optJSONObject(i) ?: continue
                val fileHash = obj.optString("file_hash", "").trim()
                if (fileHash.isBlank()) continue
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue
                if (existing.pcAnalysisState == "excluded" || repository.dao.countEligibleCopiesForMedia(existing.id) == 0) {
                    continue
                }
                totalProcessed++

                val inputKind = obj.optString("input_kind", "original").ifBlank { "original" }
                val sceneDesc = obj.optString("scene_description", obj.optString("caption", "")).trim()
                val visualLabels = obj.optString("visual_labels", "").trim()
                val ocrText = obj.optString("ocr_text", "").trim()
                val placeName = obj.optString("place_name", "").trim().takeIf { it.isNotBlank() }
                val moodTags = obj.optString("mood_tags", "").trim()
                val transcriptStatus = obj.optString("transcript_status", "").trim().takeIf { it.isNotBlank() }
                val stagesObj = obj.optJSONObject("stages")

                var anyStageFailed = false
                val stageEntries = mutableListOf<PcTaskHistoryEntity>()
                if (stagesObj != null) {
                    val keys = stagesObj.keys()
                    while (keys.hasNext()) {
                        val rawStage = keys.next()
                        val stVal = stagesObj.optString(rawStage, "done")
                        val canonicalStage = when (rawStage.lowercase(Locale.US)) {
                            "embedding", "embeddings" -> "embeddings"
                            "ocr", "text" -> "text"
                            "speech", "subtitles" -> "subtitles"
                            "faces", "people" -> "people"
                            "caption", "scenes", "scene" -> "scenes"
                            else -> rawStage.lowercase(Locale.US)
                        }
                        if (stVal in setOf("failed", "error")) anyStageFailed = true
                        val rev = if (canonicalStage == "embeddings") EmbeddingGemmaEngine.MODEL_REVISION else "pc_v2"
                        stageEntries.add(
                            PcTaskHistoryEntity(
                                pcId = pcId,
                                fileHash = fileHash,
                                stage = canonicalStage,
                                state = stVal,
                                modelRevision = rev,
                                settingsDigest = batchId,
                                inputKind = inputKind,
                                updatedAt = now
                            )
                        )
                    }
                }

                // Verify and store compatible EmbeddingGemma 2 vectors
                val vecArr = obj.optJSONArray("embedding_vector")
                val vecB64 = obj.optString("embedding_b64", "").takeIf { it.isNotBlank() }
                val decodedFloats: FloatArray? = runCatching {
                    when {
                        vecArr != null && vecArr.length() in 1..1024 ->
                            FloatArray(vecArr.length()) { idx -> vecArr.getDouble(idx).toFloat() }
                        vecB64 != null -> EmbeddingGemmaEngine.base64ToFloatArray(vecB64)
                        else -> null
                    }
                }.getOrNull()

                if (decodedFloats != null && decodedFloats.isNotEmpty()) {
                    val vecModel = obj.optString("embedding_model", "")
                    val vecRev = obj.optString("embedding_revision", "")
                    val validDims = decodedFloats.size in setOf(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS, EmbeddingGemmaEngine.FULL_DIMS)
                    val allFinite = decodedFloats.all { it.isFinite() }
                    val nonZero = decodedFloats.any { kotlin.math.abs(it) > 1e-6f }
                    if (EmbeddingGemmaEngine.isCompatibleModel(vecModel, vecRev) && validDims && allFinite && nonZero) {
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = existing.id,
                                momentId = null,
                                modality = if (existing.mediaType == "video") "text" else "image",
                                modelId = vecModel,
                                modelRevision = vecRev,
                                dims = decodedFloats.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(decodedFloats),
                                updatedAt = now
                            )
                        )
                        stageEntries.add(
                            PcTaskHistoryEntity(
                                pcId = pcId,
                                fileHash = fileHash,
                                stage = "embeddings",
                                state = "done",
                                modelRevision = vecRev,
                                settingsDigest = batchId,
                                inputKind = inputKind,
                                updatedAt = now
                            )
                        )
                    } else {
                        anyStageFailed = true
                    }
                }

                // Import video moments (utterances / visual scenes / person appearances) — strictly protecting manual captions!
                val momentsArr = obj.optJSONArray("video_moments")
                val utterancesArr = obj.optJSONArray("utterances") ?: obj.optJSONArray("transcript_segments")
                if (momentsArr != null && momentsArr.length() > 0) {
                    repository.dao.deleteMachineMomentsByType(existing.id, "visual_scene")
                    repository.dao.deleteMachineMomentsByType(existing.id, "speech_utterance")
                    repository.dao.deleteMachineMomentsByType(existing.id, "person_appearance")
                    val batchMoments = ArrayList<VideoMomentEntity>(momentsArr.length())
                    for (mIdx in 0 until momentsArr.length()) {
                        val mObj = momentsArr.optJSONObject(mIdx) ?: continue
                        val mType = mObj.optString("moment_type", "visual_scene")
                        batchMoments.add(
                            VideoMomentEntity(
                                mediaId = existing.id,
                                momentType = mType,
                                startSec = mObj.optDouble("start_sec", 0.0).coerceAtLeast(0.0),
                                endSec = mObj.optDouble("end_sec", 1.0).coerceAtLeast(0.0),
                                transcript = mObj.optString("transcript", "").takeIf { it.isNotBlank() },
                                sceneCaption = mObj.optString("scene_caption", "").takeIf { it.isNotBlank() },
                                visualLabels = mObj.optString("visual_labels", "").takeIf { it.isNotBlank() },
                                actorPersonUuid = mObj.optString("actor_person_uuid", "").takeIf { it.isNotBlank() },
                                actorConfidence = if (mObj.has("actor_confidence")) mObj.optDouble("actor_confidence", 0.0).toFloat() else null,
                                source = "pc_machine"
                            )
                        )
                    }
                    batchMoments.chunked(500).forEach { repository.dao.insertVideoMoments(it) }
                } else if (utterancesArr != null) {
                    repository.dao.deleteMachineMomentsByType(existing.id, "speech_utterance")
                    val batchUtterances = ArrayList<VideoMomentEntity>(utterancesArr.length())
                    for (uIdx in 0 until utterancesArr.length()) {
                        val uObj = utterancesArr.optJSONObject(uIdx) ?: continue
                        val text = uObj.optString("transcript", uObj.optString("text", "")).trim()
                        if (text.isNotBlank()) {
                            batchUtterances.add(
                                VideoMomentEntity(
                                    mediaId = existing.id,
                                    momentType = "speech_utterance",
                                    startSec = uObj.optDouble("start_sec", 0.0).coerceAtLeast(0.0),
                                    endSec = uObj.optDouble("end_sec", 1.0).coerceAtLeast(0.0),
                                    transcript = text,
                                    source = "pc_machine"
                                )
                            )
                        }
                    }
                    batchUtterances.chunked(500).forEach { repository.dao.insertVideoMoments(it) }
                }

                if (stageEntries.isNotEmpty()) {
                    repository.dao.upsertPcTaskHistoryBatch(stageEntries)
                }

                val hasOutput = sceneDesc.isNotBlank() || visualLabels.isNotBlank() || ocrText.isNotBlank() ||
                    decodedFloats != null || (momentsArr?.length() ?: 0) > 0 || (utterancesArr?.length() ?: 0) > 0 ||
                    transcriptStatus == "silent"

                val nextState = when {
                    anyStageFailed && hasOutput -> "partial"
                    anyStageFailed -> "failed"
                    hasOutput -> "ready"
                    else -> existing.pcAnalysisState
                }
                when (nextState) {
                    "ready" -> readyCount++
                    "partial" -> partialCount++
                    "failed" -> failedCount++
                }

                repository.dao.updateMediaItem(
                    existing.copy(
                        sceneDescription = sceneDesc.ifBlank { existing.sceneDescription },
                        visualLabels = visualLabels.ifBlank { existing.visualLabels },
                        ocrText = ocrText.ifBlank { existing.ocrText },
                        placeName = placeName ?: existing.placeName,
                        moodTags = moodTags.ifBlank { existing.moodTags },
                        transcriptStatus = transcriptStatus ?: existing.transcriptStatus,
                        pcAnalysisState = nextState,
                        reportedIncorrect = false,
                        updatedAt = now
                    )
                )
                touchedMediaIds.add(existing.id)
            }

            // 2. Commit PC-discovered People groups (`people_updates` or `pc_people_groups`)
            val peopleUpdates = deltaJson.optJSONArray("people_updates")
                ?: deltaJson.optJSONArray("pc_people_groups")
                ?: JSONArray()

            for (pIdx in 0 until peopleUpdates.length()) {
                val pObj = peopleUpdates.optJSONObject(pIdx) ?: continue
                val pcPersonId = pObj.optString("pc_person_id", "").trim()
                if (pcPersonId.isBlank()) continue
                val hintedUuid = pObj.optString("person_uuid", "").trim().takeIf { it.isNotBlank() }
                val observations = pObj.optJSONArray("observations") ?: JSONArray()

                val existingLink = repository.dao.getPcPersonLink(pcId, pcPersonId)
                // Respect user's previous confirmed link, rejection, or hide decision — NEVER ask to re-name!
                val resolvedPerson: PersonEntity? = when {
                    existingLink?.linkState == "confirmed" && !existingLink.personUuid.isNullOrBlank() ->
                        repository.dao.getPersonByUuid(existingLink.personUuid)
                    existingLink?.linkState in setOf("rejected", "hidden") -> null
                    hintedUuid != null -> repository.dao.getPersonByUuid(hintedUuid)
                    else -> null
                }

                val sampleJsonArr = JSONArray()
                var eligibleObsCount = 0

                for (oIdx in 0 until observations.length()) {
                    val oObj = observations.optJSONObject(oIdx) ?: continue
                    val fileHash = oObj.optString("file_hash", "").trim()
                    val media = repository.dao.getMediaItemByHash(fileHash) ?: continue
                    if (media.pcAnalysisState == "excluded" || repository.dao.countEligibleCopiesForMedia(media.id) == 0) {
                        continue
                    }
                    eligibleObsCount++

                    val bboxArr = oObj.optJSONArray("bbox_norm") ?: oObj.optJSONArray("bbox")
                    val bboxJson = if (bboxArr != null && bboxArr.length() == 4) {
                        bboxArr.toString()
                    } else "[0.2,0.2,0.8,0.8]"
                    val bboxParsed = GalleryRepository.parseBbox(bboxJson)
                    val startSec = oObj.optDouble("start_sec", 0.0).coerceAtLeast(0.0)
                    val endSec = oObj.optDouble("end_sec", startSec).coerceAtLeast(startSec)
                    val confidence = oObj.optDouble("confidence", 0.85).toFloat().coerceIn(0f, 1f)
                    val quality = oObj.optDouble("quality_score", confidence.toDouble()).toFloat().coerceIn(0f, 1f)
                    val isUncertain = oObj.optBoolean("uncertain", confidence < 0.68f)

                    if (sampleJsonArr.length() < 6) {
                        val copyUri = repository.dao.getCopiesForMedia(media.id)
                            .firstOrNull { it.accessible && it.copyRemovalState == "active" }?.mobileUri
                        sampleJsonArr.put(
                            JSONObject().apply {
                                put("file_hash", fileHash)
                                put("mobile_uri", copyUri ?: JSONObject.NULL)
                                put("bbox", JSONArray(bboxJson))
                                put("start_sec", startSec)
                            }
                        )
                    }

                    // Check for existing manually-locked face at the same bounding box (NEVER override manual lock!)
                    val existingFaces = repository.dao.getFacesForMedia(media.id)
                    val matchingFace = existingFaces.firstOrNull { ef ->
                        val efBox = GalleryRepository.parseBbox(ef.bboxNormJson)
                        val timeClose = kotlin.math.abs(ef.startSec - startSec) < 1.5
                        timeClose && bboxParsed != null && efBox != null &&
                            GalleryRepository.computeBboxIou(bboxParsed, efBox) >= 0.45f
                    }
                    if (matchingFace != null && matchingFace.manualLock) {
                        continue // Manual user correction strictly wins over late PC result!
                    }
                    if (matchingFace != null && matchingFace.reviewState == "rejected") {
                        continue // Previously rejected face is never re-suggested!
                    }

                    // Check PersonRejectionEntity conflict against any already confirmed face on the same person
                    val rejectedConflict = resolvedPerson != null && existingFaces.any { ef ->
                        val otherUuid = ef.personId?.let { repository.dao.getPersonById(it)?.personUuid }
                        otherUuid != null && otherUuid != resolvedPerson.personUuid &&
                            isPairRejected(otherUuid, resolvedPerson.personUuid) &&
                            ef.pcPersonId == pcPersonId
                    }
                    if (rejectedConflict) continue

                    val reviewState = when {
                        existingLink?.linkState == "rejected" -> "rejected"
                        isUncertain -> "uncertain"
                        resolvedPerson != null -> "confirmed"
                        else -> "pc_auto"
                    }

                    val faceEntity = FaceEntity(
                        id = matchingFace?.id ?: 0L,
                        faceUuid = matchingFace?.faceUuid ?: UUID.randomUUID().toString(),
                        mediaId = media.id,
                        personId = if (isUncertain) null else resolvedPerson?.id,
                        pcId = pcId,
                        pcPersonId = pcPersonId,
                        bboxNormJson = bboxJson,
                        startSec = startSec,
                        endSec = endSec,
                        confidence = confidence,
                        qualityScore = quality,
                        manualLock = false,
                        reviewState = reviewState,
                        suggestedPersonUuid = if (isUncertain) resolvedPerson?.personUuid ?: hintedUuid else null
                    )
                    repository.dao.insertFace(faceEntity)

                    // For videos with a confirmed person, also insert a timestamped person_appearance moment
                    if (media.mediaType == "video" && resolvedPerson != null && !isUncertain) {
                        repository.dao.insertVideoMoment(
                            VideoMomentEntity(
                                mediaId = media.id,
                                momentType = "person_appearance",
                                startSec = startSec,
                                endSec = maxOf(endSec, startSec + 1.0),
                                actorPersonUuid = resolvedPerson.personUuid,
                                actorConfidence = confidence,
                                source = "pc_machine"
                            )
                        )
                    }
                    touchedMediaIds.add(media.id)
                }

                if (eligibleObsCount > 0 && existingLink?.linkState !in setOf("rejected", "hidden")) {
                    val nextLinkState = if (resolvedPerson != null) "confirmed" else "unnamed"
                    if (existingLink == null && nextLinkState == "unnamed") {
                        newUnnamedPeopleCount++
                    }
                    repository.dao.upsertPcPersonLink(
                        PcPersonLinkEntity(
                            pcId = pcId,
                            pcPersonId = pcPersonId,
                            personUuid = resolvedPerson?.personUuid ?: existingLink?.personUuid,
                            linkState = nextLinkState,
                            linkRevision = existingLink?.linkRevision ?: 1,
                            observationCount = eligibleObsCount,
                            sampleObservationsJson = sampleJsonArr.toString(),
                            updatedAt = now
                        )
                    )
                }
            }

            // Reconcile any pending face corrections and rebuild FTS for all touched items
            for (mid in touchedMediaIds) {
                repository.dao.getMediaItemById(mid)?.let { m ->
                    repository.reconcileFaceCorrectionsInTx(m.fileHash, now)
                }
                repository.rebuildFtsForMediaInTx(mid)
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    pcId = pcId,
                    batchId = batchId,
                    createdAt = now,
                    status = "ready",
                    deltaSha256 = deltaDigest,
                    totalItems = totalProcessed,
                    transferredItems = totalProcessed,
                    processedItems = readyCount
                )
            )
        }

        repository.bumpLibraryRevision()
        return DeltaCommitResult(
            readyCount = readyCount,
            partialCount = partialCount,
            failedCount = failedCount,
            totalProcessed = totalProcessed,
            newUnnamedPeopleCount = newUnnamedPeopleCount
        )
    }

    // --- Internal Helpers ---

    private fun parseStageProgress(obj: JSONObject?, overallFallback: Float): PcStageProgress {
        if (obj == null) {
            return PcStageProgress(
                peopleFraction = (overallFallback * 1.2f).coerceIn(0f, 1f),
                scenesFraction = overallFallback.coerceIn(0f, 1f),
                textFraction = (overallFallback * 0.9f).coerceIn(0f, 1f),
                subtitlesFraction = (overallFallback * 0.8f).coerceIn(0f, 1f)
            )
        }
        return PcStageProgress(
            peopleFraction = obj.optDouble("people", overallFallback.toDouble()).toFloat().coerceIn(0f, 1f),
            scenesFraction = obj.optDouble("scenes", overallFallback.toDouble()).toFloat().coerceIn(0f, 1f),
            textFraction = obj.optDouble("text", obj.optDouble("ocr", overallFallback.toDouble())).toFloat().coerceIn(0f, 1f),
            subtitlesFraction = obj.optDouble("subtitles", obj.optDouble("speech", overallFallback.toDouble())).toFloat().coerceIn(0f, 1f)
        )
    }

    internal fun parseAvailableModels(raw: Any?): Map<String, Boolean>? {
        return when (raw) {
            is JSONObject -> {
                val m = mutableMapOf<String, Boolean>()
                val k = raw.keys()
                while (k.hasNext()) {
                    val key = k.next()
                    m[key] = raw.optBoolean(key, false)
                }
                m
            }
            is JSONArray -> {
                val m = mutableMapOf("embeddings" to false, "ocr" to false, "speech" to false, "people" to false)
                for (i in 0 until raw.length()) {
                    val entry = raw.optString(i, "").trim().lowercase(Locale.US)
                    if ("embedding" in entry) m["embeddings"] = true
                    if ("ocr" in entry || "text" in entry) m["ocr"] = true
                    if ("whisper" in entry || "speech" in entry) m["speech"] = true
                    if ("face" in entry || "insightface" in entry || "people" in entry) m["people"] = true
                }
                m
            }
            else -> null
        }
    }

    private suspend fun sendBatchAck(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        deltaDigest: String
    ): Boolean {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/sync/ack")
                .header("Authorization", "Bearer $sessionToken")
                .post(
                    JSONObject().apply {
                        put("batch_id", batchId)
                        put("delta_sha256", deltaDigest)
                    }.toString().toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
            executeCancellable(client, req).use { resp ->
                resp.isSuccessful || resp.code == 404 || resp.code == 410
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    private fun computeStreamSizeAndSha256(openStream: () -> InputStream?): Pair<Long, String>? {
        val stream = openStream() ?: return null
        return stream.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
                total += read
            }
            total to digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private suspend fun streamFileInChunks(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        deviceId: String,
        pcId: String,
        batchId: String,
        fileHash: String,
        payloadSha256: String,
        totalBytes: Long,
        startOffset: Long,
        inputKind: String,
        uploadRole: String = "new_media",
        verifyAuthorizedBeforeChunk: suspend () -> Boolean,
        openStream: () -> InputStream?
    ): Result<Unit> {
        val stream = openStream() ?: return Result.failure(IllegalStateException("Unable to open file."))
        return stream.use { input ->
            var toSkip = startOffset
            while (toSkip > 0L) {
                val skipped = input.skip(toSkip)
                if (skipped <= 0L) {
                    if (input.read() == -1) break
                    toSkip -= 1L
                } else toSkip -= skipped
            }
            val buffer = ByteArray(CHUNK_SIZE_BYTES)
            var offset = startOffset
            while (offset < totalBytes) {
                currentCoroutineContext().ensureActive()
                if (!verifyAuthorizedBeforeChunk()) {
                    return Result.failure(IllegalStateException("Album excluded mid-transfer."))
                }
                var filled = 0
                while (filled < buffer.size && offset + filled < totalBytes) {
                    val r = input.read(buffer, filled, buffer.size - filled)
                    if (r == -1) break
                    filled += r
                }
                if (filled <= 0) break
                val chunkBytes = if (filled == buffer.size) buffer else buffer.copyOf(filled)
                val req = Request.Builder()
                    .url("$baseUrl/sync/upload-drafts")
                    .header("Authorization", "Bearer $sessionToken")
                    .header("X-Batch-Id", batchId)
                    .header("X-File-Hash", fileHash)
                    .header("X-Byte-Offset", offset.toString())
                    .header("X-Total-Bytes", totalBytes.toString())
                    .header("X-Payload-Sha256", payloadSha256)
                    .header("X-Input-Kind", inputKind)
                    .header("X-Upload-Role", uploadRole)
                    .post(chunkBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                executeCancellable(client, req).use { resp ->
                    if (!resp.isSuccessful) {
                        return Result.failure(IllegalStateException("Upload failed (HTTP ${resp.code})."))
                    }
                }
                offset += filled
                repository.dao.upsertSyncUpload(
                    SyncUploadEntity(
                        deviceId = deviceId,
                        pcId = pcId,
                        batchId = batchId,
                        originalSha256 = fileHash,
                        payloadSha256 = payloadSha256,
                        payloadBytes = totalBytes,
                        durableOffset = offset,
                        inputKind = inputKind
                    )
                )
            }
            Result.success(Unit)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun getOrTranscode720pProxy(sourceUri: Uri, batchId: String, fileHash: String): File? {
        val dir = File(context.cacheDir, "sync_proxies").apply { mkdirs() }
        val outFile = File(dir, "proxy_${batchId.take(16)}_${fileHash.take(16)}.mp4")
        if (outFile.exists() && outFile.length() > 0L) return outFile
        val tmpFile = File(dir, "${outFile.name}.tmp")
        tmpFile.delete()
        return try {
            val ok = withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(sourceUri))
                        .setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(720))))
                        .build()
                    val transformer = Transformer.Builder(context)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (cont.isActive) cont.resume(true)
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                if (cont.isActive) cont.resume(false)
                            }
                        })
                        .build()
                    cont.invokeOnCancellation { transformer.cancel() }
                    transformer.start(editedItem, tmpFile.absolutePath)
                }
            }
            if (ok && tmpFile.exists() && tmpFile.length() > 0L && tmpFile.renameTo(outFile)) outFile
            else {
                tmpFile.delete()
                null
            }
        } catch (ce: CancellationException) {
            tmpFile.delete()
            throw ce
        } catch (_: Throwable) {
            tmpFile.delete()
            null
        }
    }

    private fun isLocalLanAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) return true
        val bytes = addr.address
        return bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc
    }

    private fun buildPinnedHttpsClient(expectedCertSha256Hex: String): OkHttpClient {
        val normalizedExpected = expectedCertSha256Hex.lowercase()
        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("No PC certificate presented")
                val actualSha = sha256Hex(leaf.encoded)
                if (actualSha != normalizedExpected) {
                    throw CertificatePinMismatchException(normalizedExpected, actualSha)
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslCtx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
        }
        val lanOnlyDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val resolved = Dns.SYSTEM.lookup(hostname).filter { isLocalLanAddress(it) }
                if (resolved.isEmpty()) throw UnknownHostException("Blocked non-LAN DNS resolution for '$hostname'")
                return resolved
            }
        }
        return OkHttpClient.Builder()
            .dns(lanOnlyDns)
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
