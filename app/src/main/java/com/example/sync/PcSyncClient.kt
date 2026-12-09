package com.example.sync

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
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
import com.example.data.prefs.PreferencesRepository
import com.example.media.SafFolderScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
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
import java.io.IOException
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
    val subtitlesFraction: Float = 0f,
    val embeddingsFraction: Float = 0f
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
    val disconnectedWhileProcessing: Boolean = false,
    val currentStage: String? = null,
    val activeBatches: Int = 0,
    val pcSelfHealingSummary: String? = null
)

sealed interface SyncRunOutcome {
    data class Success(
        val batchId: String,
        val committedCount: Int,
        val message: String,
        val skippedOversizedCount: Int = 0,
        val pcSelfHealingSummary: String? = null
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
    private val repository: GalleryRepository,
    internal var httpClientFactory: ((String) -> OkHttpClient)? = null,
    internal var baseUrlFactory: ((String, Int) -> String)? = null
) {
    private val deltaCommitter = PcDeltaCommitter(repository)

    companion object {
        const val SERVICE_TYPE = "_aigallery._tcp."
        const val PROTOCOL_VERSION = PcSyncV3Protocol.PROTOCOL_VERSION
        const val MIN_COMPAT_PROTOCOL = 3
        const val MAX_COMPAT_PROTOCOL = 3
        const val SCHEMA_VERSION = 2
        const val EMBEDDING_PROFILE = "embeddinggemma-2-740m-768d-v1"
        const val SAFE_BATCH_MAX_FILES = 250
        const val SAFE_BATCH_MAX_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L
        const val DEFAULT_MAX_REFS_PER_PERSON = 15
        const val DISCONNECTED_PROCESSING_MESSAGE =
            "Your PC is processing the received items. Reconnect to collect results."

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        internal const val CHUNK_SIZE_BYTES = PcSyncV3Protocol.DEFAULT_CHUNK_BYTES
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9._:\\[\\]-]{1,253}$")

        internal fun formatHttpsBaseUrl(host: String, port: Int): String {
            val clean = host.trim().removePrefix("[").removeSuffix("]")
            val formattedHost = if (clean.contains(':')) "[$clean]" else clean
            return "https://$formattedHost:$port"
        }
        private val pairSyncMutexes = ConcurrentHashMap<String, Mutex>()
        private val sharedBaseHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }
        private val pinnedClientCache = ConcurrentHashMap<String, OkHttpClient>()

        internal fun mutexForPair(deviceId: String, pcId: String): Mutex =
            pairSyncMutexes.computeIfAbsent("$deviceId::$pcId") { Mutex() }

        internal fun clearMutexForPc(pcId: String) {
            val suffix = "::$pcId"
            pairSyncMutexes.keys.removeIf { it.endsWith(suffix) }
        }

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

    private suspend fun executeCancellable(client: OkHttpClient, request: Request): okhttp3.Response {
        val effectiveRequest = request.header("Authorization")?.let { auth ->
            if (auth.startsWith("Bearer ")) {
                val raw = auth.removePrefix("Bearer ")
                if (com.example.security.SecureTokenCipher.isEncrypted(raw)) {
                    val decrypted = com.example.security.SecureTokenCipher.decryptOrNull(raw)
                        ?: throw java.io.IOException("Saved PC session key expired or was reset on this device. Please re-pair your PC.")
                    request.newBuilder()
                        .header("Authorization", "Bearer $decrypted")
                        .build()
                } else {
                    request
                }
            } else {
                request
            }
        } ?: request

        return suspendCancellableCoroutine { cont ->
            val call = client.newCall(effectiveRequest)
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
                        cont.resume(response) { _, _, _ ->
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
        } catch (ce: CancellationException) {
            throw ce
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
            val baseUrl = baseUrlFor(probe.host, probe.port)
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: CertificatePinMismatchException) {
            Result.failure(e)
        } catch (e: Exception) {
            unwrapCertificateMismatch(e)?.let { return@withContext Result.failure(it) }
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
        val captionsAvailable = availableModels?.get("captions") ?: availableModels?.get("scenes") ?: false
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
                (embHistory.modelRevision.isNotBlank() &&
                    !EmbeddingGemmaEngine.isCompatibleModel(EmbeddingGemmaEngine.MODEL_ID, embHistory.modelRevision))
            )
        val needsPeople = peopleAvailable && !stageDone("people")
        val needsScenes = captionsAvailable && !stageDone("scenes")

        return if (item.mediaType == "image") {
            val needsText = ocrAvailable && !stageDone("text")
            needsEmbeddings || needsText || needsScenes || needsPeople || item.pcAnalysisState in setOf("pending_pc", "failed")
        } else {
            val subHist = stageHistory["subtitles"]
            val upgradedFromProxy = pc.videoUploadMode == "original" && subHist?.inputKind == "proxy_720p"
            val needsSubtitles = speechAvailable && (!stageDone("subtitles") || upgradedFromProxy)
            needsSubtitles || needsEmbeddings || needsScenes || needsPeople || item.pcAnalysisState in setOf("pending_pc", "failed")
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
        val compatibleEmbedIds = repository.dao.getCompatibleEmbeddingMediaIdsForRevisions(
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            modelRevisions = EmbeddingGemmaEngine.COMPATIBLE_REVISIONS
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
        val allActivePeople = repository.dao.getAllPeople()
            .filter { !it.isIgnored && !it.deleted && it.mergedIntoUuid == null }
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
                put("page_total", totalPages)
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
                    if (idx == 0) {
                        scope.rejectionEdits
                            .filterNot { it.personAUuid.startsWith("cluster:") || it.personBUuid.startsWith("cluster:") }
                            .forEach { put(encodeRejection(it)) }
                    }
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

    private fun clientForPc(tlsSha256: String): OkHttpClient =
        httpClientFactory?.invoke(tlsSha256) ?: buildPinnedHttpsClient(tlsSha256)

    private fun baseUrlFor(host: String, port: Int): String =
        baseUrlFactory?.invoke(host, port) ?: formatHttpsBaseUrl(host, port)

    // --- Library-Scoped Exclusion & External Deletion Cleanup on PC ---
    suspend fun revokeExcludedItemsOnPc(
        pc: PairedPcEntity,
        fileHashes: List<String>,
        volumeName: String,
        bucketId: String,
        markCleanedOnSuccess: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val uniqueHashes = fileHashes.distinct()
        if (uniqueHashes.isEmpty() || pc.certMismatchBlocked || !isAllowedLocalLanHost(pc.hostHint)) {
            return@withContext false
        }
        try {
            val client = clientForPc(pc.tlsSha256)
            val baseUrl = baseUrlFor(pc.hostHint, pc.port)
            for (chunk in uniqueHashes.chunked(500)) {
                val body = JSONObject().apply {
                    put("reason", "album_excluded")
                    put("file_hashes", JSONArray(chunk))
                }.toString()
                val req = Request.Builder()
                    .url("$baseUrl/sync/revoke-items")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val ok = executeCancellable(client, req).use { resp -> resp.isSuccessful }
                if (!ok) return@withContext false
            }
            if (markCleanedOnSuccess) {
                repository.updateExcludedAlbumCleanupState(volumeName, bucketId, "cleaned")
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Best-effort library-scoped notification to a paired PC when photos/videos are deleted
     * externally on the phone so the PC removes their derived index rows, stages, and faces.
     */
    suspend fun revokeDeletedItemsOnPc(
        pc: PairedPcEntity,
        fileHashes: List<String>
    ): Boolean = withContext(Dispatchers.IO) {
        val uniqueHashes = fileHashes.distinct()
        if (uniqueHashes.isEmpty() || pc.certMismatchBlocked || !isAllowedLocalLanHost(pc.hostHint)) {
            return@withContext false
        }
        try {
            val client = clientForPc(pc.tlsSha256)
            val baseUrl = baseUrlFor(pc.hostHint, pc.port)
            for (chunk in uniqueHashes.chunked(500)) {
                val body = JSONObject().apply {
                    put("reason", "deleted_on_phone")
                    put("file_hashes", JSONArray(chunk))
                }.toString()
                val req = Request.Builder()
                    .url("$baseUrl/sync/revoke-items")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .build()
                val ok = executeCancellable(client, req).use { resp -> resp.isSuccessful }
                if (!ok) return@withContext false
            }
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }
    }

    private data class TriggeredBatch(
        val batchId: String,
        val createdAt: String,
        val itemCount: Int,
        val mediaType: String,
        val hasPermit: Boolean = true
    )

    private data class BatchDrainResult(
        val readyCount: Int,
        val partialCount: Int,
        val failedCount: Int,
        val totalProcessed: Int,
        val newUnnamedPeopleCount: Int,
        val acked: Boolean,
        val disconnectedWhileProcessing: Boolean = false,
        val authExpired: Boolean = false,
        val batchFailedOnPc: Boolean = false,
        val needsReupload: Boolean = false,
        val errorMessage: String? = null
    )

    // --- Full Protocol v3 Pipelined LAN Sync ---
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

            val client = clientForPc(pc.tlsSha256)
            val baseUrl = baseUrlFor(targetHost, pc.port)
            cleanupStaleProxyFiles()
            val existingOpenBatches = repository.dao.getAllOpenSyncBatchesForPc(deviceId, pc.pcId)
            val probeBatchId = "probe_${UUID.randomUUID().toString().take(12)}"
            var createdProbeOnPc = false
            var probeConsumedOrAcked = false

            try {
                // 1. Protocol v3 Handshake & Capability Negotiation
                onProgress(
                    SyncProgressUpdate(
                        uiState = PcConnectionUiState.PC_AVAILABLE,
                        phaseLabel = "Connecting to ${pc.pcName}...",
                        transferFraction = 0f,
                        analysisFraction = 0f
                    )
                )

                var handshakeResult: HandshakeOutcome = HandshakeOutcome.Error("Could not connect to ${pc.pcName}.")
                for (attempt in 1..3) {
                    currentCoroutineContext().ensureActive()
                    handshakeResult = try {
                        performHandshake(
                            client = client,
                            baseUrl = baseUrl,
                            sessionToken = pc.sessionToken,
                            deviceId = deviceId,
                            batchId = probeBatchId,
                            pc = pc
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: CertificatePinMismatchException) {
                        throw e
                    } catch (ioe: IOException) {
                        unwrapCertificateMismatch(ioe)?.let { throw it }
                        if (attempt < 3) {
                            onProgress(
                                SyncProgressUpdate(
                                    uiState = PcConnectionUiState.PC_AVAILABLE,
                                    phaseLabel = "Reconnecting to ${pc.pcName} — retry ${attempt + 1} of 3...",
                                    transferFraction = 0f,
                                    analysisFraction = 0f
                                )
                            )
                            delay(600L * (1L shl (attempt - 1)))
                            continue
                        }
                        throw ioe
                    }
                    when (val hs = handshakeResult) {
                        is HandshakeOutcome.RetryLater -> {
                            if (attempt < 3) {
                                onProgress(
                                    SyncProgressUpdate(
                                        uiState = PcConnectionUiState.PC_AVAILABLE,
                                        phaseLabel = "PC busy — retry ${attempt + 1} of 3...",
                                        transferFraction = 0f,
                                        analysisFraction = 0f
                                    )
                                )
                                delay(hs.retryAfterSec.coerceIn(1, 4) * 1000L)
                                continue
                            }
                        }
                        is HandshakeOutcome.TransientServerError -> {
                            if (attempt < 3) {
                                onProgress(
                                    SyncProgressUpdate(
                                        uiState = PcConnectionUiState.PC_AVAILABLE,
                                        phaseLabel = "Reconnecting to ${pc.pcName} — retry ${attempt + 1} of 3...",
                                        transferFraction = 0f,
                                        analysisFraction = 0f
                                    )
                                )
                                delay(600L * (1L shl (attempt - 1)))
                                continue
                            }
                        }
                        else -> break
                    }
                }
                val caps = when (val initialHandshake = handshakeResult) {
                    is HandshakeOutcome.Ok -> {
                        createdProbeOnPc = true
                        initialHandshake.capabilities
                    }
                    is HandshakeOutcome.RetryLater -> return@withLock SyncRunOutcome.Error(
                        "PC is busy with active batches. Try again in ${initialHandshake.retryAfterSec}s."
                    )
                    is HandshakeOutcome.TransientServerError -> return@withLock SyncRunOutcome.Error(initialHandshake.message)
                    is HandshakeOutcome.Incompatible -> return@withLock SyncRunOutcome.IncompatibleVersion(initialHandshake.message)
                    is HandshakeOutcome.Error -> return@withLock SyncRunOutcome.Error(initialHandshake.message)
                }

                // Persist negotiated capabilities
                repository.dao.updatePairedPcCapabilities(
                    pcId = pc.pcId,
                    sessionToken = pc.sessionToken,
                    protocolVersion = caps.protocolVersion,
                    maxChunkBytes = caps.maxChunkBytes,
                    maxOpenBatches = caps.maxOpenBatchesPerMember,
                    imageGroupItems = caps.imageGroupItems,
                    videoGroupItems = caps.videoGroupItems,
                    imageBatchBytes = caps.imageBatchBytes,
                    videoBatchBytes = caps.videoBatchBytes,
                    embeddingDimensions = caps.embeddingDimensions
                )

                // Retry any pending excluded-album revocations (only hashes with zero remaining eligible copies)
                val pairedPcCountForRevocation = repository.dao.getAllPairedPcs().size
                val pendingRevocations = repository.dao.getAllExcludedAlbums().filter { it.cleanupState == "revoking" }
                for (ex in pendingRevocations) {
                    val hashes = repository.dao.getExcludedFileHashesInAlbum(ex.volumeName, ex.bucketId)
                    if (hashes.isEmpty()) {
                        repository.updateExcludedAlbumCleanupState(ex.volumeName, ex.bucketId, "cleaned")
                    } else {
                        revokeExcludedItemsOnPc(
                            pc = pc.copy(hostHint = targetHost),
                            fileHashes = hashes,
                            volumeName = ex.volumeName,
                            bucketId = ex.bucketId,
                            markCleanedOnSuccess = pairedPcCountForRevocation <= 1
                        )
                    }
                }

                // Drain any offline externally-deleted file revocations queued while PC was unreachable
                val prefsRepo = runCatching { PreferencesRepository(context) }.getOrNull()
                val pendingDeleted = prefsRepo?.getPendingDeletedHashes().orEmpty()
                if (pendingDeleted.isNotEmpty()) {
                    if (revokeDeletedItemsOnPc(pc.copy(hostHint = targetHost), pendingDeleted.toList()) &&
                        pairedPcCountForRevocation <= 1
                    ) {
                        prefsRepo?.removePendingDeletedHashes(pendingDeleted)
                    }
                }

                // 2. Reconcile & drain previously open batches cleanly (self-healing failed, expired, or mid-trigger batches)
                var totalReady = 0
                var totalProcessedAll = 0
                var totalNewUnnamed = 0
                var lastBatchId = probeBatchId
                var allAcked = true
                val resumableUploadingBatches = mutableListOf<SyncBatchEntity>()

                for (open in existingOpenBatches) {
                    currentCoroutineContext().ensureActive()
                    when (val remote = fetchRemoteBatchState(client, baseUrl, pc.sessionToken, open.batchId)) {
                        is RemoteBatchState.Unauthorized -> {
                            return@withLock SyncRunOutcome.Error("Pairing expired on ${pc.pcName}. Re-pair to sync.")
                        }
                        is RemoteBatchState.Forbidden -> {
                            repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "cancelled")
                            resetBatchProcessingItems(deviceId, pc.pcId, open.batchId, "pending_pc")
                        }
                        is RemoteBatchState.NotFound -> {
                            repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "acked")
                            resetBatchProcessingItems(deviceId, pc.pcId, open.batchId, "pending_pc")
                        }
                        is RemoteBatchState.Found -> {
                            when (remote.state) {
                                "acked" -> {
                                    repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "acked")
                                }
                                "failed", "error" -> {
                                    repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "failed")
                                    resetBatchProcessingItems(deviceId, pc.pcId, open.batchId, "failed")
                                }
                                "cleanup_pending" -> {
                                    val digest = remote.deltaSha256?.takeIf { it.isNotBlank() } ?: open.deltaSha256.orEmpty()
                                    if (digest.isNotBlank()) {
                                        val acked = sendBatchAck(client, baseUrl, pc.sessionToken, open.batchId, digest)
                                        if (acked) {
                                            repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "acked")
                                        } else {
                                            allAcked = false
                                        }
                                    } else {
                                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "failed")
                                        resetBatchProcessingItems(deviceId, pc.pcId, open.batchId, "failed")
                                    }
                                }
                                "uploading" -> {
                                    reconcileBatchUploadOffsets(deviceId, pc.pcId, open.batchId, remote.files)
                                    resumableUploadingBatches.add(open)
                                }
                                else -> {
                                    val drain = pollPullCommitAndAckBatch(
                                        client = client,
                                        baseUrl = baseUrl,
                                        sessionToken = pc.sessionToken,
                                        deviceId = deviceId,
                                        pc = pc,
                                        batchId = open.batchId,
                                        batchCreatedAt = open.createdAt,
                                        batchItemCount = open.totalItems,
                                        totalPlannedItems = open.totalItems.coerceAtLeast(1),
                                        completedBeforeBatch = totalProcessedAll,
                                        activeBatchCount = 1,
                                        onProgress = onProgress
                                    )
                                    if (drain.errorMessage != null) {
                                        if (drain.disconnectedWhileProcessing) {
                                            return@withLock SyncRunOutcome.Error(
                                                message = drain.errorMessage,
                                                disconnectedWhileProcessing = true
                                            )
                                        }
                                        if (drain.authExpired) {
                                            return@withLock SyncRunOutcome.Error(drain.errorMessage)
                                        }
                                        if (drain.needsReupload) {
                                            repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "uploading")
                                            val refreshed = fetchRemoteBatchState(client, baseUrl, pc.sessionToken, open.batchId)
                                            if (refreshed is RemoteBatchState.Found && refreshed.state == "uploading") {
                                                reconcileBatchUploadOffsets(deviceId, pc.pcId, open.batchId, refreshed.files)
                                            }
                                            resumableUploadingBatches.add(open.copy(status = "uploading"))
                                        } else if (!drain.batchFailedOnPc) {
                                            return@withLock SyncRunOutcome.Error(drain.errorMessage)
                                        }
                                    } else {
                                        totalReady += drain.readyCount
                                        totalProcessedAll += drain.totalProcessed
                                        totalNewUnnamed += drain.newUnnamedPeopleCount
                                        lastBatchId = open.batchId
                                        if (!drain.acked) allAcked = false
                                    }
                                }
                            }
                        }
                        is RemoteBatchState.TransientError -> {
                            if (open.status in setOf("queued", "processing", "ready", "cleanup_pending")) {
                                val drain = pollPullCommitAndAckBatch(
                                    client = client,
                                    baseUrl = baseUrl,
                                    sessionToken = pc.sessionToken,
                                    deviceId = deviceId,
                                    pc = pc,
                                    batchId = open.batchId,
                                    batchCreatedAt = open.createdAt,
                                    batchItemCount = open.totalItems,
                                    totalPlannedItems = open.totalItems.coerceAtLeast(1),
                                    completedBeforeBatch = totalProcessedAll,
                                    activeBatchCount = 1,
                                    onProgress = onProgress
                                )
                                if (drain.errorMessage != null) {
                                    if (drain.disconnectedWhileProcessing) {
                                        return@withLock SyncRunOutcome.Error(
                                            message = drain.errorMessage,
                                            disconnectedWhileProcessing = true
                                        )
                                    }
                                    if (drain.authExpired) {
                                        return@withLock SyncRunOutcome.Error(drain.errorMessage)
                                    }
                                    if (drain.needsReupload) {
                                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, open.batchId, "uploading")
                                        resumableUploadingBatches.add(open.copy(status = "uploading"))
                                    } else if (!drain.batchFailedOnPc) {
                                        return@withLock SyncRunOutcome.Error(drain.errorMessage)
                                    }
                                } else {
                                    totalReady += drain.readyCount
                                    totalProcessedAll += drain.totalProcessed
                                    totalNewUnnamed += drain.newUnnamedPeopleCount
                                    lastBatchId = open.batchId
                                    if (!drain.acked) allAcked = false
                                }
                            } else {
                                resumableUploadingBatches.add(open)
                            }
                        }
                    }
                }

                // Self-heal any items stuck in 'processing' when no active queued/processing batches remain on PC
                val remainingOpenAfterDrain = repository.dao.getAllOpenSyncBatchesForPc(deviceId, pc.pcId)
                if (remainingOpenAfterDrain.none { it.status in setOf("queued", "processing") }) {
                    repository.dao.resetOrphanedProcessingMediaToState("pending_pc")
                }

                // 3. Build authorized local scope & run Protocol v3 Startup Identity Sync BEFORE media upload
                val scope = buildAuthorizedScope(pc, caps.availableModels, caps.referencePhotosPerPerson)
                val mediaTypeByHash = scope.authorizedItemsByHash.mapValues { it.value.first.mediaType }

                val inventoryFetched = caps.supportsV3IdentityState &&
                    (caps.identityVersion != pc.lastSyncedIdentityVersion || pc.lastSyncUtc == null)
                val pcObservationsByHash = if (inventoryFetched) {
                    syncIdentityStateInventory(
                        client = client,
                        baseUrl = baseUrl,
                        sessionToken = pc.sessionToken,
                        pcId = pc.pcId
                    )
                } else {
                    emptyMap()
                }

                val isBootstrapSync = pc.lastSyncUtc == null || caps.needsPeopleBootstrap || pc.lastSyncedIdentityVersion == 0
                val allPairedPcs = repository.dao.getAllPairedPcs()
                val activePairedPcs = allPairedPcs.filter { !it.certMismatchBlocked }
                val allPeopleSnapshots = repository.dao.getAllPeople()
                val peopleToPush = selectPeopleToPushForPc(
                    pc = pc,
                    allPeople = allPeopleSnapshots,
                    isBootstrapSync = isBootstrapSync,
                    inventoryFetched = inventoryFetched,
                    activePairedPcCount = activePairedPcs.size
                )
                val correctionsToPush = if (pc.lastSyncUtc == null || pc.lastSyncedIdentityVersion == 0) {
                    repository.dao.getAllFaceCorrections().filter { it.fileHash in scope.authorizedFileHashes }
                } else {
                    scope.correctionEdits
                }

                val peopleToPushUuids = peopleToPush.mapTo(HashSet()) { it.personUuid }
                val referenceFacesToPush = if (isBootstrapSync || inventoryFetched) {
                    scope.referenceFacesByPersonUuid
                } else {
                    scope.referenceFacesByPersonUuid.mapValues { (personUuid, refs) ->
                        if (personUuid in peopleToPushUuids) {
                            refs
                        } else {
                            refs.filter { it.sourcePcId != pc.pcId || it.observationId.isNullOrBlank() }
                        }
                    }.filterValues { it.isNotEmpty() }
                }

                val decisionRequests = PcSyncV3Protocol.buildIdentityDecisionRequests(
                    peopleToSync = peopleToPush,
                    corrections = correctionsToPush,
                    referenceFacesByPersonUuid = referenceFacesToPush,
                    mediaTypeByHash = mediaTypeByHash,
                    pcObservationsByHashAndBox = pcObservationsByHash
                )

                var latestIdentityVersion = caps.identityVersion
                var latestPeopleUpdatesFromDecisions: JSONArray? = null
                if (caps.supportsV3IdentityState && decisionRequests.isNotEmpty()) {
                    for (reqPayload in decisionRequests) {
                        var pushed = false
                        var lastDecisionErr = "Failed to sync People identity updates."
                        for (decAttempt in 1..3) {
                            currentCoroutineContext().ensureActive()
                            val req = Request.Builder()
                                .url("$baseUrl/sync/identity-decisions")
                                .header("Authorization", "Bearer ${pc.sessionToken}")
                                .post(reqPayload.toString().toRequestBody(JSON_MEDIA_TYPE))
                                .build()
                            try {
                                val retryable = executeCancellable(client, req).use { resp ->
                                    if (resp.isSuccessful) {
                                        val body = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                                        val applied = body.optJSONObject("applied")
                                        val newVer = applied?.optInt("identity_version", latestIdentityVersion) ?: latestIdentityVersion
                                        if (newVer > latestIdentityVersion) latestIdentityVersion = newVer
                                        body.optJSONArray("people_updates")?.let { latestPeopleUpdatesFromDecisions = it }
                                        pushed = true
                                        false
                                    } else if (resp.code in setOf(429, 500, 502, 503, 504) && decAttempt < 3) {
                                        lastDecisionErr = "Failed to sync People identity updates (HTTP ${resp.code})."
                                        true
                                    } else {
                                        lastDecisionErr = "Failed to sync People identity updates (HTTP ${resp.code})."
                                        false
                                    }
                                }
                                if (pushed || !retryable) break
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: CertificatePinMismatchException) {
                                throw e
                            } catch (ioe: IOException) {
                                unwrapCertificateMismatch(ioe)?.let { throw it }
                                lastDecisionErr = ioe.localizedMessage ?: lastDecisionErr
                                if (decAttempt >= 3) throw ioe
                            }
                            delay(500L * (1L shl (decAttempt - 1)))
                        }
                        if (!pushed) {
                            return@withLock SyncRunOutcome.Error(lastDecisionErr)
                        }
                    }
                    if (peopleToPush.isNotEmpty()) {
                        clearSyncedPeopleIfAllPcsCaughtUp(
                            currentPcId = pc.pcId,
                            pushedPeople = peopleToPush,
                            activePairedPcs = activePairedPcs
                        )
                    }
                }
                latestPeopleUpdatesFromDecisions?.let { updatesArr ->
                    deltaCommitter.applyPeopleUpdates(pc.pcId, updatesArr)
                }
                if (latestIdentityVersion > 0) {
                    repository.dao.updatePairedPcIdentityVersion(pc.pcId, pc.sessionToken, latestIdentityVersion)
                }

                // Determine if a new/reset PC needs reference photos for any named person whose observations
                // are not yet present in PC inventory (up to 15 diverse references per person)
                val observedHashesOnPc = pcObservationsByHash.keys
                val candidateItemsMap = LinkedHashMap<String, Pair<MediaItemEntity, MediaCopyEntity>>()
                for (pair in scope.itemsToUpload) {
                    candidateItemsMap[pair.first.fileHash] = pair
                }
                val refOnlyHashes = HashSet<String>()
                for ((_, refs) in scope.referenceFacesByPersonUuid) {
                    for (ref in refs) {
                        val missingOnPc = if (inventoryFetched) {
                            ref.fileHash !in observedHashesOnPc
                        } else {
                            ref.sourcePcId != pc.pcId || ref.observationId.isNullOrBlank()
                        }
                        if (missingOnPc && ref.fileHash !in candidateItemsMap) {
                            val pair = scope.authorizedItemsByHash[ref.fileHash] ?: continue
                            candidateItemsMap[ref.fileHash] = pair
                            refOnlyHashes.add(ref.fileHash)
                        }
                    }
                }

                // 4. Bulk `POST /sync/plan` to reuse PC-cached stages with ZERO unnecessary uploads
                val candidates = candidateItemsMap.values.toList()
                val planByHash = if (caps.supportsV3Plan && candidates.isNotEmpty()) {
                    fetchBulkSyncPlan(
                        client = client,
                        baseUrl = baseUrl,
                        sessionToken = pc.sessionToken,
                        pc = pc,
                        candidates = candidates
                    )
                } else {
                    emptyMap()
                }

                // Filter out items that PC already fully cached AND phone already has ready
                val finalWorkItems = candidates.filter { (item, _) ->
                    val plan = planByHash[item.fileHash]
                    if (plan == null) true
                    else plan.missingStages.isNotEmpty() || item.pcAnalysisState != "ready"
                }

                // Reuse resumable uploading batches whose file hashes overlap planned work; cancel unused stubs cleanly
                val rawPlannedBatches = PcSyncV3Protocol.planHomogeneousBatches(
                    items = finalWorkItems,
                    planByHash = planByHash,
                    caps = caps
                ) { idx, kind ->
                    if (idx == 0 && resumableUploadingBatches.isEmpty()) {
                        probeBatchId
                    } else {
                        "b_${kind}_${idx}_${UUID.randomUUID().toString().take(8)}"
                    }
                }
                val reusedBatchIds = mutableSetOf<String>()
                val plannedBatches = if (resumableUploadingBatches.isEmpty() || rawPlannedBatches.isEmpty()) {
                    rawPlannedBatches
                } else {
                    val uploadHashesByBatch = resumableUploadingBatches.associate { ub ->
                        ub.batchId to repository.dao.getSyncUploadHashesForBatch(deviceId, pc.pcId, ub.batchId).toSet()
                    }
                    rawPlannedBatches.map { pb ->
                        val pbHashes = pb.items.map { it.first.fileHash }.toSet()
                        val match = if (!pb.cacheOnly) {
                            resumableUploadingBatches.firstOrNull { ub ->
                                ub.batchId !in reusedBatchIds &&
                                    (uploadHashesByBatch[ub.batchId].orEmpty() intersect pbHashes).isNotEmpty()
                            }
                        } else null
                        if (match != null) {
                            reusedBatchIds.add(match.batchId)
                            pb.copy(batchId = match.batchId)
                        } else {
                            pb
                        }
                    }
                }
                for (ub in resumableUploadingBatches) {
                    if (ub.batchId !in reusedBatchIds) {
                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, ub.batchId, "cancelled")
                        sendBatchAck(client, baseUrl, pc.sessionToken, ub.batchId, "", cancel = true)
                    }
                }

                if (plannedBatches.isEmpty()) {
                    if (probeBatchId.startsWith("probe_")) {
                        probeConsumedOrAcked = true
                        sendBatchAck(client, baseUrl, pc.sessionToken, probeBatchId, "", cancel = true)
                    }
                    repository.updatePairedPcSyncStatsIfUnchanged(
                        pcId = pc.pcId,
                        expectedSessionToken = pc.sessionToken,
                        hostHint = targetHost,
                        lastSyncUtc = repository.nowUtcIso(),
                        lastSyncedCount = totalProcessedAll,
                        lastSyncedEditSeq = scope.maxCorrectionSeqIncluded
                    )
                    onProgress(
                        SyncProgressUpdate(
                            uiState = PcConnectionUiState.UP_TO_DATE,
                            phaseLabel = "Up to date",
                            transferFraction = 1f,
                            analysisFraction = 1f,
                            stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                            completedItems = totalProcessedAll,
                            totalItems = totalProcessedAll,
                            pcSelfHealingSummary = caps.pcSelfHealingSummary
                        )
                    )
                    val msg = if (totalReady > 0) {
                        "Updated $totalReady items from ${pc.pcName}"
                    } else {
                        "Everything is already up to date."
                    }
                    return@withLock SyncRunOutcome.Success(
                        batchId = lastBatchId,
                        committedCount = totalReady,
                        message = msg,
                        skippedOversizedCount = 0,
                        pcSelfHealingSummary = caps.pcSelfHealingSummary
                    )
                }

                // 5. Concurrent Upload-Ahead & Result-Draining Pipeline
                val totalPlannedItems = finalWorkItems.size
                val openBatchPermits = Semaphore(caps.maxOpenBatchesPerMember.coerceIn(1, 4))
                val triggeredChannel = Channel<TriggeredBatch>(Channel.UNLIMITED)
                val progressLock = Any()
                val tracker = SyncPipelineProgressTracker(totalPlannedItems)
                var uploadedItemsSoFar = 0
                var committedItemsSoFar = 0
                var skippedOversized = 0

                val pipelineErrorRef = java.util.concurrent.atomic.AtomicReference<SyncRunOutcome.Error?>(null)

                coroutineScope {
                    // Collector coroutine: polls status, pulls verified delta, commits atomically, and acks to free PC buffer!
                    val collectorJob = async {
                        for (tb in triggeredChannel) {
                            try {
                                val drain = pollPullCommitAndAckBatch(
                                    client = client,
                                    baseUrl = baseUrl,
                                    sessionToken = pc.sessionToken,
                                    deviceId = deviceId,
                                    pc = pc,
                                    batchId = tb.batchId,
                                    batchCreatedAt = tb.createdAt,
                                    batchItemCount = tb.itemCount,
                                    totalPlannedItems = totalPlannedItems,
                                    completedBeforeBatch = committedItemsSoFar,
                                    activeBatchCount = 1,
                                    onProgress = { upd ->
                                        val stabilized = synchronized(progressLock) {
                                            tracker.recordCollectorUpdate(upd, tb.itemCount)
                                        }
                                        onProgress(stabilized)
                                    }
                                )
                                if (drain.errorMessage != null) {
                                    pipelineErrorRef.compareAndSet(
                                        null,
                                        SyncRunOutcome.Error(
                                            message = drain.errorMessage,
                                            disconnectedWhileProcessing = drain.disconnectedWhileProcessing
                                        )
                                    )
                                } else {
                                    totalReady += drain.readyCount
                                    totalProcessedAll += drain.totalProcessed
                                    totalNewUnnamed += drain.newUnnamedPeopleCount
                                    committedItemsSoFar += tb.itemCount
                                    synchronized(progressLock) {
                                        tracker.recordBatchCommitted(tb.itemCount)
                                    }
                                    lastBatchId = tb.batchId
                                    if (!drain.acked) allAcked = false
                                }
                            } finally {
                                synchronized(progressLock) { tracker.recordBatchDrained() }
                                if (tb.hasPermit) openBatchPermits.release()
                            }
                        }
                    }

                    // Uploader coroutine: streams homogeneous batches ahead of PC inference with 429/413 backpressure handling
                    val uploaderJob = launch {
                        val pendingQueue = ArrayDeque(plannedBatches)
                        var splitSeq = 0
                        var notesSyncedThisRun = false
                        try {
                            while (pendingQueue.isNotEmpty() && pipelineErrorRef.get() == null) {
                                currentCoroutineContext().ensureActive()
                                val planned = pendingQueue.removeFirst()

                                openBatchPermits.acquire()
                                var permitTransferred = false
                                try {
                                    val batchId = planned.batchId
                                    val batchCreatedAt = repository.nowUtcIso()

                                    // Handshake this batch (skipping already-open probe or resumed uploading batch; retrying cleanly on HTTP 429)
                                    if (batchId == probeBatchId) {
                                        probeConsumedOrAcked = true
                                    } else if (batchId in reusedBatchIds) {
                                        // Resumed uploading batch already exists on PC in 'uploading' state
                                    } else {
                                        var handshakeOk = false
                                        var attempts = 0
                                        while (!handshakeOk && attempts < 30 && pipelineErrorRef.get() == null) {
                                            attempts++
                                            when (
                                                val h = performHandshake(
                                                    client = client,
                                                    baseUrl = baseUrl,
                                                    sessionToken = pc.sessionToken,
                                                    deviceId = deviceId,
                                                    batchId = batchId,
                                                    pc = pc
                                                )
                                            ) {
                                                is HandshakeOutcome.Ok -> handshakeOk = true
                                                is HandshakeOutcome.RetryLater -> {
                                                    val upd = synchronized(progressLock) {
                                                        tracker.recordWait("Waiting for ${pc.pcName} to finish current batch...")
                                                    }
                                                    onProgress(upd)
                                                    delay(h.retryAfterSec.coerceIn(1, 5) * 1000L)
                                                }
                                                is HandshakeOutcome.TransientServerError -> {
                                                    if (attempts <= 3) {
                                                        val upd = synchronized(progressLock) {
                                                            tracker.recordWait("Reconnecting to ${pc.pcName} — retry $attempts of 3...")
                                                        }
                                                        onProgress(upd)
                                                        delay(600L * (1L shl (attempts - 1)))
                                                    } else {
                                                        pipelineErrorRef.compareAndSet(null, SyncRunOutcome.Error(h.message))
                                                        break
                                                    }
                                                }
                                                is HandshakeOutcome.Incompatible -> {
                                                    pipelineErrorRef.compareAndSet(null, SyncRunOutcome.Error(h.message))
                                                    break
                                                }
                                                is HandshakeOutcome.Error -> {
                                                    pipelineErrorRef.compareAndSet(null, SyncRunOutcome.Error(h.message))
                                                    break
                                                }
                                            }
                                        }
                                        if (!handshakeOk) {
                                            pipelineErrorRef.compareAndSet(
                                                null,
                                                SyncRunOutcome.Error("PC stayed busy with active batches. Try again shortly.")
                                            )
                                            break
                                        }
                                    }

                                    repository.dao.upsertSyncBatch(
                                        SyncBatchEntity(
                                            deviceId = deviceId,
                                            pcId = pc.pcId,
                                            batchId = batchId,
                                            createdAt = batchCreatedAt,
                                            status = "uploading",
                                            totalItems = planned.items.size
                                        )
                                    )

                                    val uploadedForBatch = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
                                    val inputKindByHash = mutableMapOf<String, String>()
                                    val deferredSuffix = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()

                                    if (planned.cacheOnly) {
                                        for (pair in planned.items) {
                                            if (isCopyStillAuthorizedForPc(pc.pcId, pair.second)) {
                                                val cacheInputKind =
                                                    if (pair.first.mediaType == "video" && pc.videoUploadMode == "proxy_720p") "proxy_720p"
                                                    else "original"
                                                uploadedForBatch.add(pair)
                                                inputKindByHash[pair.first.fileHash] = cacheInputKind
                                                repository.dao.upsertSyncUpload(
                                                    SyncUploadEntity(
                                                        deviceId = deviceId,
                                                        pcId = pc.pcId,
                                                        batchId = batchId,
                                                        originalSha256 = pair.first.fileHash,
                                                        payloadSha256 = pair.first.fileHash,
                                                        payloadBytes = 0L,
                                                        durableOffset = 0L,
                                                        inputKind = cacheInputKind
                                                    )
                                                )
                                                uploadedItemsSoFar++
                                            }
                                        }
                                        if (uploadedForBatch.isNotEmpty()) {
                                            val upd = synchronized(progressLock) {
                                                tracker.recordUploadStep(
                                                    itemsUploadedIncrement = uploadedForBatch.size,
                                                    label = "Sending ${uploadedItemsSoFar.coerceAtLeast(1)} of $totalPlannedItems items to ${pc.pcName}..."
                                                )
                                            }
                                            onProgress(upd)
                                        }
                                    } else {
                                        var idx = 0
                                        while (idx < planned.items.size && pipelineErrorRef.get() == null) {
                                            currentCoroutineContext().ensureActive()
                                            val (item, copy) = planned.items[idx]
                                            if (!isCopyStillAuthorizedForPc(pc.pcId, copy)) {
                                                idx++
                                                continue
                                            }

                                            val uploadStepUpd = synchronized(progressLock) {
                                                tracker.recordUploadStep(
                                                    itemsUploadedIncrement = 0,
                                                    label = "Sending ${uploadedItemsSoFar + 1} of $totalPlannedItems items to ${pc.pcName}..."
                                                )
                                            }
                                            onProgress(uploadStepUpd)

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
                                            val sizeAndSha = computeStreamSizeAndSha256(openStream)
                                            if (sizeAndSha == null) {
                                                proxyFile?.delete()
                                                idx++
                                                continue
                                            }
                                            val (payloadBytes, payloadSha) = sizeAndSha
                                            if (payloadBytes <= 0L) {
                                                proxyFile?.delete()
                                                idx++
                                                continue
                                            }
                                            if (payloadBytes > caps.maxFileBytes) {
                                                skippedOversized++
                                                proxyFile?.delete()
                                                idx++
                                                continue
                                            }

                                            val uploadRole = if (item.fileHash in refOnlyHashes) "person_reference" else "new_media"

                                            var itemDone = false
                                            var bufferRetries = 0
                                            var transientIoRetries = 0
                                            var offsetResetRetried = false
                                            var splitRemainder = false
                                            while (!itemDone && bufferRetries < 30 && pipelineErrorRef.get() == null) {
                                                val latestUpload = repository.dao.getSyncUpload(deviceId, pc.pcId, batchId, item.fileHash)
                                                val resumeOffset = if (latestUpload != null && latestUpload.payloadSha256 == payloadSha) {
                                                    latestUpload.durableOffset.coerceIn(0L, payloadBytes)
                                                } else 0L
                                                val chunkRes = try {
                                                    streamFileInChunks(
                                                        client = client,
                                                        baseUrl = baseUrl,
                                                        sessionToken = pc.sessionToken,
                                                        deviceId = deviceId,
                                                        pcId = pc.pcId,
                                                        batchId = batchId,
                                                        fileHash = item.fileHash,
                                                        payloadSha256 = payloadSha,
                                                        totalBytes = payloadBytes,
                                                        startOffset = resumeOffset,
                                                        chunkSizeBytes = caps.maxChunkBytes,
                                                        inputKind = uploadInputKind,
                                                        uploadRole = uploadRole,
                                                        verifyAuthorizedBeforeChunk = { isCopyStillAuthorizedForPc(pc.pcId, copy) },
                                                        openStream = openStream
                                                    )
                                                } catch (ioe: IOException) {
                                                    unwrapCertificateMismatch(ioe)?.let { throw it }
                                                    if (transientIoRetries < 2) {
                                                        transientIoRetries++
                                                        delay(1000L * transientIoRetries)
                                                        val remoteState = fetchRemoteBatchState(client, baseUrl, pc.sessionToken, batchId)
                                                        if (remoteState is RemoteBatchState.Found) {
                                                            reconcileBatchUploadOffsets(deviceId, pc.pcId, batchId, remoteState.files)
                                                        }
                                                        continue
                                                    }
                                                    throw ioe
                                                }
                                                when (chunkRes) {
                                                    is ChunkUploadResult.Uploaded -> {
                                                        uploadedForBatch.add(item to copy)
                                                        inputKindByHash[item.fileHash] = uploadInputKind
                                                        uploadedItemsSoFar++
                                                        val txUpd = synchronized(progressLock) {
                                                            tracker.recordUploadStep(
                                                                itemsUploadedIncrement = 1,
                                                                label = "Sending $uploadedItemsSoFar of $totalPlannedItems items to ${pc.pcName}..."
                                                            )
                                                        }
                                                        onProgress(txUpd)
                                                        itemDone = true
                                                    }
                                                    is ChunkUploadResult.BufferFull -> {
                                                        bufferRetries++
                                                        val waitUpd = synchronized(progressLock) {
                                                            tracker.recordWait("Waiting for ${pc.pcName} upload buffer...")
                                                        }
                                                        onProgress(waitUpd)
                                                        delay(chunkRes.retryAfterSec.coerceIn(1, 5) * 1000L)
                                                    }
                                                    is ChunkUploadResult.BatchExceedsBuffer -> {
                                                        if (uploadedForBatch.isNotEmpty()) {
                                                            // Seal uploaded prefix now and defer remaining suffix to next batch!
                                                            for (remIdx in idx until planned.items.size) {
                                                                deferredSuffix.add(planned.items[remIdx])
                                                            }
                                                            splitRemainder = true
                                                        } else {
                                                            skippedOversized++
                                                        }
                                                        itemDone = true
                                                    }
                                                    is ChunkUploadResult.FileExceedsBuffer -> {
                                                        skippedOversized++
                                                        itemDone = true
                                                    }
                                                    is ChunkUploadResult.Aborted -> {
                                                        itemDone = true
                                                    }
                                                    is ChunkUploadResult.Failed -> {
                                                        val isResettableMismatch = (chunkRes.code == 409 && "offset" in chunkRes.detail.lowercase()) ||
                                                            chunkRes.code == 422
                                                        val isTransientServerError = chunkRes.code in setOf(500, 502, 503, 504)
                                                        if (isResettableMismatch && !offsetResetRetried) {
                                                            offsetResetRetried = true
                                                            repository.dao.upsertSyncUpload(
                                                                SyncUploadEntity(
                                                                    deviceId = deviceId,
                                                                    pcId = pc.pcId,
                                                                    batchId = batchId,
                                                                    originalSha256 = item.fileHash,
                                                                    payloadSha256 = payloadSha,
                                                                    payloadBytes = payloadBytes,
                                                                    durableOffset = 0L,
                                                                    inputKind = uploadInputKind
                                                                )
                                                            )
                                                        } else if (isTransientServerError && transientIoRetries < 3) {
                                                            transientIoRetries++
                                                            val waitUpd = synchronized(progressLock) {
                                                                tracker.recordWait("Reconnecting to ${pc.pcName} — retry $transientIoRetries of 3...")
                                                            }
                                                            onProgress(waitUpd)
                                                            delay(700L * (1L shl (transientIoRetries - 1)))
                                                            val remoteState = fetchRemoteBatchState(client, baseUrl, pc.sessionToken, batchId)
                                                            if (remoteState is RemoteBatchState.Found) {
                                                                reconcileBatchUploadOffsets(deviceId, pc.pcId, batchId, remoteState.files)
                                                            }
                                                        } else {
                                                            pipelineErrorRef.compareAndSet(
                                                                null,
                                                                SyncRunOutcome.Error(
                                                                    "Upload failed (HTTP ${chunkRes.code}): ${chunkRes.detail}"
                                                                )
                                                            )
                                                            itemDone = true
                                                        }
                                                    }
                                                }
                                            }
                                            if (!itemDone && pipelineErrorRef.get() == null) {
                                                pipelineErrorRef.compareAndSet(
                                                    null,
                                                    SyncRunOutcome.Error(
                                                        "PC upload buffer remained full. Try again shortly."
                                                    )
                                                )
                                            }
                                            proxyFile?.delete()
                                            if (splitRemainder) break
                                            idx++
                                        }
                                    }

                                    if (deferredSuffix.isNotEmpty()) {
                                        splitSeq++
                                        pendingQueue.addFirst(
                                            PlannedMediaBatch(
                                                batchId = "b_${planned.mediaType}_s${splitSeq}_${UUID.randomUUID().toString().take(8)}",
                                                mediaType = planned.mediaType,
                                                cacheOnly = false,
                                                items = deferredSuffix
                                            )
                                        )
                                    }

                                    if (uploadedForBatch.isEmpty()) {
                                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "cancelled")
                                        sendBatchAck(client, baseUrl, pc.sessionToken, batchId, "", cancel = true)
                                        continue
                                    }

                                    // Trigger PC analysis for this batch and hand it off to collector immediately!
                                    val triggerPayload = JSONObject().apply {
                                        put("batch_id", batchId)
                                        put("video_upload_mode", pc.videoUploadMode)
                                        put("edits_preuploaded", true)
                                        if (!notesSyncedThisRun && scope.noteEdits.isNotEmpty()) {
                                            notesSyncedThisRun = true
                                            put("note_edits", JSONArray().apply {
                                                scope.noteEdits.take(500).forEach { n ->
                                                    put(JSONObject().apply {
                                                        put("file_hash", n.fileHash)
                                                        put("note_revision", n.revision)
                                                        put("body", n.body)
                                                        put("updated_at", n.updatedAt)
                                                    })
                                                }
                                            })
                                        }
                                        put("media_items", JSONArray().apply {
                                            uploadedForBatch.forEach { (item, copy) ->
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
                                    }.toString()

                                    var triggerOk = false
                                    for (trigAttempt in 0 until 5) {
                                        val triggerReq = Request.Builder()
                                            .url("$baseUrl/sync/trigger-upgrade")
                                            .header("Authorization", "Bearer ${pc.sessionToken}")
                                            .post(triggerPayload.toRequestBody(JSON_MEDIA_TYPE))
                                            .build()
                                        var shouldRetry = false
                                        triggerOk = try {
                                            executeCancellable(client, triggerReq).use { resp ->
                                                if (resp.isSuccessful) {
                                                    true
                                                } else {
                                                    val errBody = resp.body?.string().orEmpty()
                                                    val retryableTrigger = (resp.code == 409 && "in progress" in errBody.lowercase()) ||
                                                        resp.code in setOf(429, 500, 502, 503, 504)
                                                    if (retryableTrigger && trigAttempt < 4) {
                                                        shouldRetry = true
                                                        false
                                                    } else {
                                                        pipelineErrorRef.compareAndSet(null, SyncRunOutcome.Error("PC could not start analysis (HTTP ${resp.code})."))
                                                        false
                                                    }
                                                }
                                            }
                                        } catch (ioe: IOException) {
                                            unwrapCertificateMismatch(ioe)?.let { throw it }
                                            if (trigAttempt < 4) {
                                                shouldRetry = true
                                            } else {
                                                pipelineErrorRef.compareAndSet(
                                                    null,
                                                    SyncRunOutcome.Error(
                                                        ioe.localizedMessage ?: "Connection to ${pc.pcName} interrupted."
                                                    )
                                                )
                                            }
                                            false
                                        }
                                        if (triggerOk || !shouldRetry) break
                                        delay(500L * (1L shl trigAttempt.coerceAtMost(3)))
                                    }
                                    if (!triggerOk) break

                                    repository.database.withTransaction {
                                        val ts = repository.nowUtcIso()
                                        uploadedForBatch.forEach { (item, _) ->
                                            repository.dao.updateMediaItem(item.copy(pcAnalysisState = "processing", updatedAt = ts))
                                        }
                                        repository.dao.upsertSyncBatch(
                                            SyncBatchEntity(
                                                deviceId = deviceId,
                                                pcId = pc.pcId,
                                                batchId = batchId,
                                                createdAt = batchCreatedAt,
                                                status = "processing",
                                                totalItems = uploadedForBatch.size,
                                                transferredItems = uploadedForBatch.size
                                            )
                                        )
                                    }

                                    synchronized(progressLock) { tracker.recordBatchTriggered() }
                                    permitTransferred = true
                                    triggeredChannel.send(
                                        TriggeredBatch(
                                            batchId = batchId,
                                            createdAt = batchCreatedAt,
                                            itemCount = uploadedForBatch.size,
                                            mediaType = planned.mediaType,
                                            hasPermit = true
                                        )
                                    )
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (e: CertificatePinMismatchException) {
                                    throw e
                                } catch (ioe: IOException) {
                                    unwrapCertificateMismatch(ioe)?.let { throw it }
                                    pipelineErrorRef.compareAndSet(
                                        null,
                                        SyncRunOutcome.Error(
                                            ioe.localizedMessage ?: "Connection to ${pc.pcName} interrupted."
                                        )
                                    )
                                    break
                                } finally {
                                    if (!permitTransferred) openBatchPermits.release()
                                }
                            }
                        } finally {
                            triggeredChannel.close()
                        }
                    }

                    uploaderJob.join()
                    collectorJob.await()
                }

                pipelineErrorRef.get()?.let { return@withLock it }

                repository.updatePairedPcSyncStatsIfUnchanged(
                    pcId = pc.pcId,
                    expectedSessionToken = pc.sessionToken,
                    hostHint = targetHost,
                    lastSyncUtc = repository.nowUtcIso(),
                    lastSyncedCount = totalProcessedAll,
                    lastSyncedEditSeq = scope.maxCorrectionSeqIncluded
                )

                onProgress(
                    SyncProgressUpdate(
                        uiState = if (allAcked) PcConnectionUiState.UP_TO_DATE else PcConnectionUiState.CLEANUP_PENDING,
                        phaseLabel = if (allAcked) "Up to date" else "Cleaning up temporary files",
                        transferFraction = 1f,
                        analysisFraction = 1f,
                        stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                        completedItems = totalProcessedAll,
                        totalItems = totalProcessedAll,
                        pcSelfHealingSummary = caps.pcSelfHealingSummary
                    )
                )

                val summaryMsg = buildString {
                    append("Updated $totalReady items from ${pc.pcName}")
                    if (totalNewUnnamed > 0) {
                        append(" · $totalNewUnnamed new people to name")
                    }
                    if (skippedOversized > 0) {
                        append(" · $skippedOversized oversized items skipped")
                    }
                }
                SyncRunOutcome.Success(
                    batchId = lastBatchId,
                    committedCount = totalReady,
                    message = summaryMsg,
                    skippedOversizedCount = skippedOversized,
                    pcSelfHealingSummary = caps.pcSelfHealingSummary
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CertificatePinMismatchException) {
                val latestPc = runCatching { repository.dao.getPairedPc(pc.pcId) }.getOrNull() ?: pc
                repository.dao.upsertPairedPc(latestPc.copy(certMismatchBlocked = true))
                SyncRunOutcome.CertificateMismatch(e.expectedSha256, e.actualSha256)
            } catch (e: Exception) {
                unwrapCertificateMismatch(e)?.let { pinErr ->
                    val latestPc = runCatching { repository.dao.getPairedPc(pc.pcId) }.getOrNull() ?: pc
                    repository.dao.upsertPairedPc(latestPc.copy(certMismatchBlocked = true))
                    return@withLock SyncRunOutcome.CertificateMismatch(pinErr.expectedSha256, pinErr.actualSha256)
                }
                SyncRunOutcome.Error(e.localizedMessage ?: "Connection to ${pc.pcName} interrupted.")
            } finally {
                if (createdProbeOnPc && !probeConsumedOrAcked && probeBatchId.startsWith("probe_")) {
                    withContext(NonCancellable) {
                        sendBatchAck(client, baseUrl, pc.sessionToken, probeBatchId, "", cancel = true)
                    }
                }
            }
        }
    }

    /**
     * Lightweight background identity-only sync triggered automatically after naming, renaming,
     * merging, splitting, reassigning, or reviewing faces on the phone. Pushes pending
     * `POST /sync/identity-decisions` cleanly with zero media uploads, and pulls back any
     * updated PC cluster link states.
     */
    suspend fun syncIdentityEditsOnly(
        deviceId: String,
        pc: PairedPcEntity,
        resolvedHostOverride: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val mutex = mutexForPair(deviceId, pc.pcId)
        if (!mutex.tryLock()) return@withContext false
        try {
            val targetHost = resolvedHostOverride?.trim()?.takeIf { it.isNotBlank() } ?: pc.hostHint.trim()
            if (pc.certMismatchBlocked || !com.example.security.SecureTokenCipher.hasUsableSessionToken(pc.sessionToken)) {
                return@withContext false
            }
            if (!isAllowedLocalLanHost(targetHost) || !isValidSha256Hex(pc.tlsSha256)) return@withContext false

            val allPairedPcs = repository.dao.getAllPairedPcs()
            val activePairedPcs = allPairedPcs.filter { !it.certMismatchBlocked }
            val allPeople = repository.dao.getAllPeople()
            val peopleToPush = selectPeopleToPushForPc(
                pc = pc,
                allPeople = allPeople,
                isBootstrapSync = pc.lastSyncUtc == null || pc.lastSyncedIdentityVersion == 0,
                inventoryFetched = false,
                activePairedPcCount = activePairedPcs.size
            )
            val correctionsAfter = repository.dao.getFaceCorrectionsAfterSeq(pc.lastSyncedEditSeq)
            val mergesAfter = repository.dao.getPersonMergeEventsAfterSeq(pc.lastSyncedEditSeq)
            val splitsAfter = repository.dao.getPersonSplitEventsAfterSeq(pc.lastSyncedEditSeq)
            if (peopleToPush.isEmpty() && correctionsAfter.isEmpty() && mergesAfter.isEmpty() && splitsAfter.isEmpty()) {
                return@withContext true
            }

            val client = clientForPc(pc.tlsSha256)
            val baseUrl = baseUrlFor(targetHost, pc.port)
            val probeBatchId = "id_${UUID.randomUUID().toString().take(12)}"
            var createdProbe = false
            try {
                val hs = performHandshake(client, baseUrl, pc.sessionToken, deviceId, probeBatchId, pc)
                val caps = when (hs) {
                    is HandshakeOutcome.Ok -> {
                        createdProbe = true
                        hs.capabilities
                    }
                    else -> return@withContext false
                }
                if (!caps.supportsV3IdentityState) return@withContext false

                val inventoryFetched = caps.identityVersion != pc.lastSyncedIdentityVersion || pc.lastSyncUtc == null
                val pcObservationsByHash = if (inventoryFetched) {
                    syncIdentityStateInventory(client, baseUrl, pc.sessionToken, pc.pcId)
                } else emptyMap()

                val finalPeople = selectPeopleToPushForPc(
                    pc = pc,
                    allPeople = allPeople,
                    isBootstrapSync = pc.lastSyncUtc == null || caps.needsPeopleBootstrap || pc.lastSyncedIdentityVersion == 0,
                    inventoryFetched = inventoryFetched,
                    activePairedPcCount = activePairedPcs.size
                )
                val scope = buildAuthorizedScope(pc, caps.availableModels, caps.referencePhotosPerPerson)
                val mediaTypeByHash = scope.authorizedItemsByHash.mapValues { it.value.first.mediaType }
                val correctionsToPush = if (pc.lastSyncUtc == null || pc.lastSyncedIdentityVersion == 0) {
                    repository.dao.getAllFaceCorrections().filter { it.fileHash in scope.authorizedFileHashes }
                } else scope.correctionEdits

                val pushedUuids = finalPeople.mapTo(HashSet()) { it.personUuid }
                val refsToPush = scope.referenceFacesByPersonUuid.filterKeys { it in pushedUuids }
                val requests = PcSyncV3Protocol.buildIdentityDecisionRequests(
                    peopleToSync = finalPeople,
                    corrections = correctionsToPush,
                    referenceFacesByPersonUuid = refsToPush,
                    mediaTypeByHash = mediaTypeByHash,
                    pcObservationsByHashAndBox = pcObservationsByHash
                )

                var latestIdentityVersion = caps.identityVersion
                var latestPeopleUpdates: JSONArray? = null
                for (payload in requests) {
                    currentCoroutineContext().ensureActive()
                    val req = Request.Builder()
                        .url("$baseUrl/sync/identity-decisions")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .build()
                    executeCancellable(client, req).use { resp ->
                        if (!resp.isSuccessful) return@withContext false
                        val body = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                        val newVer = body.optJSONObject("applied")?.optInt("identity_version", latestIdentityVersion) ?: latestIdentityVersion
                        if (newVer > latestIdentityVersion) latestIdentityVersion = newVer
                        body.optJSONArray("people_updates")?.let { latestPeopleUpdates = it }
                    }
                }
                latestPeopleUpdates?.let { deltaCommitter.applyPeopleUpdates(pc.pcId, it) }
                if (latestIdentityVersion > 0) {
                    repository.dao.updatePairedPcIdentityVersion(pc.pcId, pc.sessionToken, latestIdentityVersion)
                }
                val syncNowIso = repository.nowUtcIso()
                repository.updatePairedPcSyncStatsIfUnchanged(
                    pcId = pc.pcId,
                    expectedSessionToken = pc.sessionToken,
                    hostHint = targetHost,
                    lastSyncUtc = syncNowIso,
                    lastSyncedCount = pc.lastSyncedCount,
                    lastSyncedEditSeq = scope.maxCorrectionSeqIncluded
                )
                if (finalPeople.isNotEmpty()) {
                    clearSyncedPeopleIfAllPcsCaughtUp(
                        currentPcId = pc.pcId,
                        pushedPeople = finalPeople,
                        activePairedPcs = activePairedPcs
                    )
                }
                true
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                false
            } finally {
                if (createdProbe) {
                    withContext(NonCancellable) {
                        sendBatchAck(client, baseUrl, pc.sessionToken, probeBatchId, "", cancel = true)
                    }
                }
            }
        } finally {
            mutex.unlock()
        }
    }

    internal fun selectPeopleToPushForPc(
        pc: PairedPcEntity,
        allPeople: List<PersonEntity>,
        isBootstrapSync: Boolean,
        inventoryFetched: Boolean,
        activePairedPcCount: Int
    ): List<PersonEntity> {
        if (isBootstrapSync) return allPeople
        val lastSyncUtc = pc.lastSyncUtc
        return allPeople.filter { person ->
            person.syncPending ||
                (activePairedPcCount > 1 && (inventoryFetched || (lastSyncUtc != null && person.updatedAt > lastSyncUtc)))
        }
    }

    internal suspend fun clearSyncedPeopleIfAllPcsCaughtUp(
        currentPcId: String,
        pushedPeople: List<PersonEntity>,
        activePairedPcs: List<PairedPcEntity>
    ) {
        if (pushedPeople.isEmpty()) return
        val otherActivePcs = activePairedPcs.filter { it.pcId != currentPcId }
        if (otherActivePcs.isEmpty()) {
            pushedPeople.map { it.personUuid }.chunked(400).forEach { chunk ->
                repository.dao.clearPeopleSyncPending(chunk)
            }
            return
        }
        // Clear syncPending only for people whose latest edit has already been synced by all other active PCs
        val earliestOtherSyncUtc = otherActivePcs.map { it.lastSyncUtc }.minWithOrNull(compareBy { it ?: "" })
        if (earliestOtherSyncUtc.isNullOrBlank()) return
        val caughtUpUuids = pushedPeople
            .filter { it.updatedAt <= earliestOtherSyncUtc }
            .map { it.personUuid }
        if (caughtUpUuids.isNotEmpty()) {
            caughtUpUuids.chunked(400).forEach { chunk ->
                repository.dao.clearPeopleSyncPending(chunk)
            }
        }
    }

    private sealed interface HandshakeOutcome {
        data class Ok(val capabilities: PcHandshakeCapabilities) : HandshakeOutcome
        data class RetryLater(val retryAfterSec: Int) : HandshakeOutcome
        data class TransientServerError(val message: String) : HandshakeOutcome
        data class Incompatible(val message: String) : HandshakeOutcome
        data class Error(val message: String) : HandshakeOutcome
    }

    private suspend fun performHandshake(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        deviceId: String,
        batchId: String,
        pc: PairedPcEntity
    ): HandshakeOutcome {
        val phonePeopleCount = repository.dao.getAllPeople()
            .count { !it.isIgnored && !it.deleted && it.mergedIntoUuid == null }
        val phoneMaxEditSeq = repository.getMaxEditSequence()
        val handshakeBody = JSONObject().apply {
            put("device_id", deviceId)
            put("batch_id", batchId)
            put("protocol_version", PROTOCOL_VERSION)
            put("schema_version", SCHEMA_VERSION)
            put("embedding_profile", EMBEDDING_PROFILE)
            put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
            put("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION)
            put("embedding_hub_revision", EmbeddingGemmaEngine.HUB_REVISION)
            put("embedding_dimensions", EmbeddingGemmaEngine.FULL_DIMS)
            put("phone_people_count", phonePeopleCount)
            put("phone_max_edit_sequence", phoneMaxEditSeq)
        }.toString()

        val req = Request.Builder()
            .url("$baseUrl/sync/handshake")
            .header("Authorization", "Bearer $sessionToken")
            .post(handshakeBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return executeCancellable(client, req).use { resp ->
            val raw = resp.body?.string().orEmpty()
            when (resp.code) {
                401, 403 -> HandshakeOutcome.Error("Pairing expired on ${pc.pcName}. Re-pair to sync.")
                409 -> HandshakeOutcome.Incompatible("PC Companion requires protocol v$PROTOCOL_VERSION: $raw")
                429 -> {
                    val retryAfter = resp.header("Retry-After")?.toIntOrNull()?.coerceIn(1, 10) ?: 2
                    HandshakeOutcome.RetryLater(retryAfter)
                }
                500, 502, 503, 504 -> {
                    HandshakeOutcome.TransientServerError("Temporary PC error (HTTP ${resp.code}).")
                }
                else -> {
                    if (!resp.isSuccessful) {
                        return@use HandshakeOutcome.Error("Could not connect to ${pc.pcName} (HTTP ${resp.code}).")
                    }
                    val json = JSONObject(raw.ifBlank { "{}" })
                    val serverProtocol = json.optInt("protocol_version", 1)
                    if (serverProtocol !in MIN_COMPAT_PROTOCOL..MAX_COMPAT_PROTOCOL) {
                        return@use HandshakeOutcome.Incompatible(
                            "PC Companion protocol v$serverProtocol is not compatible with this app (requires v$PROTOCOL_VERSION)."
                        )
                    }
                    val models = parseAvailableModels(json.opt("available_models"))
                    HandshakeOutcome.Ok(PcSyncV3Protocol.parseHandshakeCapabilities(json, pc, models))
                }
            }
        }
    }

    /**
     * Pages `GET /sync/identity-state?entity=observations` with `expected_version` snapshot pinning
     * (restarting cleanly on HTTP 409 `identity_state_changed`), backfilling immutable PC `observation_id`s
     * onto local `FaceEntity` rows so decisions target exact observations without geometry ambiguity.
     */
    private suspend fun syncIdentityStateInventory(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        pcId: String
    ): Map<String, List<PcObservationInventoryItem>> {
        for (attempt in 0 until 3) {
            val collected = LinkedHashMap<String, MutableList<PcObservationInventoryItem>>()
            var afterId = ""
            var expectedVersion: Int? = null
            var restartNeeded = false

            while (true) {
                currentCoroutineContext().ensureActive()
                val urlBuilder = StringBuilder("$baseUrl/sync/identity-state?entity=observations&limit=${PcSyncV3Protocol.IDENTITY_STATE_PAGE_LIMIT}")
                if (afterId.isNotBlank()) urlBuilder.append("&after_id=").append(Uri.encode(afterId))
                if (expectedVersion != null) urlBuilder.append("&expected_version=").append(expectedVersion)

                val req = Request.Builder()
                    .url(urlBuilder.toString())
                    .header("Authorization", "Bearer $sessionToken")
                    .get()
                    .build()

                val pageJson = executeCancellable(client, req).use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        throw IllegalStateException("Pairing expired on PC (HTTP ${resp.code}). Re-pair to sync.")
                    }
                    if (resp.code == 409) {
                        restartNeeded = true
                        return@use null
                    }
                    if (!resp.isSuccessful) return emptyMap()
                    JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                } ?: break

                if (expectedVersion == null && pageJson.has("identity_version")) {
                    expectedVersion = pageJson.optInt("identity_version", 0)
                }
                val items = pageJson.optJSONArray("items") ?: JSONArray()
                for (i in 0 until items.length()) {
                    val o = items.optJSONObject(i) ?: continue
                    val obsId = o.optString("observation_id", "").trim()
                    val fileHash = o.optString("file_hash", "").trim()
                    val pcPersonId = o.optString("pc_person_id", "").trim()
                    if (obsId.isBlank() || fileHash.isBlank()) continue
                    val bboxArr = o.optJSONArray("bbox_norm")
                    val bbox = if (bboxArr != null && bboxArr.length() == 4) {
                        FloatArray(4) { k -> bboxArr.optDouble(k, 0.0).toFloat() }
                    } else null
                    val ts = if (o.isNull("timestamp_sec")) null else o.optDouble("timestamp_sec", 0.0)
                    val personUuid = if (o.isNull("person_uuid")) null else o.optString("person_uuid", "").takeIf { it.isNotBlank() }
                    val basis = o.optString("identity_basis", "unresolved")
                    val quality = o.optDouble("quality", 0.5).toFloat()
                    collected.getOrPut(fileHash) { mutableListOf() }.add(
                        PcObservationInventoryItem(obsId, fileHash, pcPersonId, bbox, ts, personUuid, basis, quality)
                    )
                }

                val nextAfter = if (pageJson.isNull("next_after_id")) null
                else pageJson.optString("next_after_id", "").takeIf { it.isNotBlank() }
                if (nextAfter == null) break
                afterId = nextAfter
            }

            if (!restartNeeded) {
                // Backfill observation_ids onto local faces in one transaction
                if (collected.isNotEmpty()) {
                    repository.database.withTransaction {
                        for ((fileHash, obsList) in collected) {
                            val media = repository.dao.getMediaItemByHash(fileHash) ?: continue
                            val localFaces = repository.dao.getFacesForMedia(media.id).toMutableList()
                            val claimedIds = HashSet<Long>()
                            for (obs in obsList) {
                                val obsBox = obs.bboxNorm ?: continue
                                val matchedIdx = localFaces.indexOfFirst { lf ->
                                    lf.observationId == obs.observationId || (
                                        lf.id !in claimedIds &&
                                            lf.observationId.isNullOrBlank() &&
                                            (if (obs.timestampSec != null) {
                                                kotlin.math.abs(lf.startSec - obs.timestampSec) <= 0.35
                                            } else {
                                                media.mediaType != "video"
                                            }) &&
                                            GalleryRepository.parseBbox(lf.bboxNormJson)?.let {
                                                GalleryRepository.computeBboxIou(it, obsBox) >= 0.65f
                                            } == true
                                        )
                                }
                                if (matchedIdx >= 0) {
                                    val matched = localFaces[matchedIdx]
                                    claimedIds.add(matched.id)
                                    if (matched.observationId != obs.observationId) {
                                        val nextRev = if (matched.personId != null && matched.observationId.isNullOrBlank()) {
                                            kotlin.math.max(matched.decisionRevision, 1) + 1
                                        } else {
                                            matched.decisionRevision
                                        }
                                        val updated = matched.copy(
                                            pcId = pcId,
                                            pcPersonId = obs.pcPersonId.ifBlank { matched.pcPersonId },
                                            observationId = obs.observationId,
                                            decisionRevision = nextRev
                                        )
                                        repository.dao.updateFace(updated)
                                        localFaces[matchedIdx] = updated
                                    }
                                }
                            }
                        }
                    }
                }
                return collected
            }
        }
        return emptyMap()
    }

    private suspend fun fetchBulkSyncPlan(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        pc: PairedPcEntity,
        candidates: List<Pair<MediaItemEntity, MediaCopyEntity>>
    ): Map<String, PcPlanItemResult> {
        val out = LinkedHashMap<String, PcPlanItemResult>(candidates.size)
        for (chunk in candidates.chunked(PcSyncV3Protocol.PLAN_PAGE_SIZE)) {
            currentCoroutineContext().ensureActive()
            val body = JSONObject().apply {
                put("media_items", JSONArray().apply {
                    chunk.forEach { (item, _) ->
                        put(JSONObject().apply {
                            put("file_hash", item.fileHash)
                            put("media_type", item.mediaType)
                            put("input_kind", if (item.mediaType == "video" && pc.videoUploadMode == "proxy_720p") "proxy_720p" else "original")
                        })
                    }
                })
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/sync/plan")
                .header("Authorization", "Bearer $sessionToken")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeCancellable(client, req).use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    throw IllegalStateException("Pairing expired on ${pc.pcName}. Re-pair to sync.")
                }
                if (resp.isSuccessful) {
                    val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                    out.putAll(PcSyncV3Protocol.parsePlanResponse(json))
                }
            }
        }
        return out
    }

    private sealed interface RemoteBatchState {
        data class Found(
            val state: String,
            val error: String?,
            val deltaSha256: String?,
            val files: JSONObject?
        ) : RemoteBatchState
        data object NotFound : RemoteBatchState
        data object Forbidden : RemoteBatchState
        data object Unauthorized : RemoteBatchState
        data class TransientError(val code: Int? = null) : RemoteBatchState
    }

    private suspend fun fetchRemoteBatchState(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String
    ): RemoteBatchState {
        val req = Request.Builder()
            .url("$baseUrl/sync/batch-state?batch_id=${Uri.encode(batchId)}")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()
        return try {
            executeCancellable(client, req).use { resp ->
                when (resp.code) {
                    401 -> RemoteBatchState.Unauthorized
                    403 -> RemoteBatchState.Forbidden
                    404 -> RemoteBatchState.NotFound
                    else -> {
                        if (!resp.isSuccessful) {
                            RemoteBatchState.TransientError(resp.code)
                        } else {
                            val json = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                            RemoteBatchState.Found(
                                state = json.optString("state", "uploading"),
                                error = if (json.isNull("error")) null else json.optString("error", "").takeIf { it.isNotBlank() },
                                deltaSha256 = if (json.isNull("delta_sha256")) null else json.optString("delta_sha256", "").takeIf { it.isNotBlank() },
                                files = json.optJSONObject("files")
                            )
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: CertificatePinMismatchException) {
            throw e
        } catch (e: Exception) {
            unwrapCertificateMismatch(e)?.let { throw it }
            RemoteBatchState.TransientError()
        }
    }

    private suspend fun reconcileBatchUploadOffsets(
        deviceId: String,
        pcId: String,
        batchId: String,
        remoteFiles: JSONObject?
    ) {
        val trackedHashes = repository.dao.getSyncUploadHashesForBatch(deviceId, pcId, batchId)
        for (hash in trackedHashes) {
            val local = repository.dao.getSyncUpload(deviceId, pcId, batchId, hash) ?: continue
            val remoteMeta = remoteFiles?.optJSONObject(hash)
            val remoteOffset = remoteMeta?.optLong("bytes_received", 0L)?.coerceIn(0L, local.payloadBytes) ?: 0L
            if (local.durableOffset != remoteOffset) {
                repository.dao.upsertSyncUpload(local.copy(durableOffset = remoteOffset))
            }
        }
    }

    private suspend fun resetBatchProcessingItems(
        deviceId: String,
        pcId: String,
        batchId: String,
        toState: String
    ) {
        val hashes = repository.dao.getSyncUploadHashesForBatch(deviceId, pcId, batchId)
        if (hashes.isNotEmpty()) {
            hashes.chunked(500).forEach { chunk ->
                repository.dao.resetMediaStateByHashes(chunk, "processing", toState)
            }
        }
    }

    private fun cleanupStaleProxyFiles() {
        runCatching {
            val dir = File(context.cacheDir, "sync_proxies")
            if (!dir.exists()) return
            val cutoff = System.currentTimeMillis() - 48L * 3600L * 1000L
            dir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".tmp") || f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        }
    }

    private suspend fun pollPullCommitAndAckBatch(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        deviceId: String,
        pc: PairedPcEntity,
        batchId: String,
        batchCreatedAt: String,
        batchItemCount: Int,
        totalPlannedItems: Int,
        completedBeforeBatch: Int,
        activeBatchCount: Int,
        onProgress: (SyncProgressUpdate) -> Unit
    ): BatchDrainResult {
        var pollState = "processing"
        var remoteDeltaSha: String? = null
        var consecutiveErrors = 0
        val deadlineMs = android.os.SystemClock.elapsedRealtime() + 20L * 60_000L

        while (pollState !in setOf("ready", "failed", "error", "acked", "cleanup_pending")) {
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
                return BatchDrainResult(0, 0, 0, 0, 0, acked = false, disconnectedWhileProcessing = true, errorMessage = DISCONNECTED_PROCESSING_MESSAGE)
            }

            val stReq = Request.Builder()
                .url("$baseUrl/sync/status?batch_id=${Uri.encode(batchId)}")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()

            try {
                executeCancellable(client, stReq).use { resp ->
                    when (resp.code) {
                        404 -> {
                            pollState = "acked"
                        }
                        401 -> {
                            return BatchDrainResult(
                                0, 0, 0, 0, 0,
                                acked = false,
                                authExpired = true,
                                errorMessage = "Pairing expired on ${pc.pcName}. Re-pair to sync."
                            )
                        }
                        403 -> {
                            repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "cancelled")
                            resetBatchProcessingItems(deviceId, pc.pcId, batchId, "pending_pc")
                            return BatchDrainResult(
                                0, 0, 0, 0, 0,
                                acked = false,
                                errorMessage = "Batch belongs to a different profile on ${pc.pcName}."
                            )
                        }
                        else -> {
                            if (!resp.isSuccessful) {
                                throw IllegalStateException("HTTP ${resp.code}")
                            }
                            val stJson = JSONObject(resp.body?.string().orEmpty().ifBlank { "{}" })
                            pollState = stJson.optString("state", "processing")
                            val overall = stJson.optDouble("progress", 0.35).toFloat().coerceIn(0f, 1f)
                            val sp = parseStageProgress(stJson.optJSONObject("stage_progress"), overall)
                            val stageName = if (stJson.isNull("current_stage")) null
                            else stJson.optString("current_stage", "").takeIf { it.isNotBlank() }
                            val doneInBatch = stJson.optInt("completed_items", 0)
                            if (pollState == "failed" || pollState == "error") {
                                val errMsg = stJson.optString("error", "PC analysis failed.")
                                repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "failed")
                                resetBatchProcessingItems(deviceId, pc.pcId, batchId, "failed")
                                return BatchDrainResult(0, 0, batchItemCount, 0, 0, acked = false, batchFailedOnPc = true, errorMessage = errMsg)
                            }
                            if (pollState == "uploading") {
                                repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "uploading")
                                resetBatchProcessingItems(deviceId, pc.pcId, batchId, "pending_pc")
                                return BatchDrainResult(0, 0, 0, 0, 0, acked = false, needsReupload = true, errorMessage = "Upload incomplete on PC; resuming upload.")
                            }
                            if (pollState == "cleanup_pending") {
                                val errText = if (stJson.isNull("error")) null else stJson.optString("error", "").takeIf { it.isNotBlank() }
                                val statusDigest = if (stJson.isNull("delta_sha256")) null else stJson.optString("delta_sha256", "").takeIf { it.isNotBlank() }
                                val existingBatch = repository.dao.getSyncBatch(deviceId, pc.pcId, batchId)
                                remoteDeltaSha = statusDigest ?: existingBatch?.deltaSha256
                                if (remoteDeltaSha.isNullOrBlank()) {
                                    if (!errText.isNullOrBlank()) {
                                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "failed")
                                        resetBatchProcessingItems(deviceId, pc.pcId, batchId, "failed")
                                        return BatchDrainResult(0, 0, batchItemCount, 0, 0, acked = false, batchFailedOnPc = true, errorMessage = errText)
                                    } else {
                                        repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "cancelled")
                                        resetBatchProcessingItems(deviceId, pc.pcId, batchId, "pending_pc")
                                        return BatchDrainResult(0, 0, 0, 0, 0, acked = false)
                                    }
                                }
                            } else {
                                val friendlyStage = when (stageName) {
                                    "prepare" -> "Preparing media"
                                    "faces" -> "Recognizing people"
                                    "captions" -> "Understanding scenes"
                                    "ocr" -> "Reading text"
                                    "speech" -> "Transcribing speech"
                                    "embedding" -> "Indexing meaning"
                                    else -> "Analyzing"
                                }
                                onProgress(
                                    SyncProgressUpdate(
                                        uiState = PcConnectionUiState.ANALYZING_ON_PC,
                                        phaseLabel = "$friendlyStage on ${pc.pcName} (${(overall * 100).toInt()}%)...",
                                        transferFraction = 1f,
                                        analysisFraction = overall,
                                        stageProgress = sp,
                                        completedItems = doneInBatch,
                                        totalItems = totalPlannedItems,
                                        currentStage = stageName,
                                        activeBatches = activeBatchCount
                                    )
                                )
                            }
                        }
                    }
                }
                consecutiveErrors = 0
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CertificatePinMismatchException) {
                throw e
            } catch (e: Exception) {
                unwrapCertificateMismatch(e)?.let { throw it }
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
                    return BatchDrainResult(0, 0, 0, 0, 0, acked = false, disconnectedWhileProcessing = true, errorMessage = DISCONNECTED_PROCESSING_MESSAGE)
                }
                delay(1500L)
                continue
            }
            if (pollState == "ready" || pollState == "acked" || pollState == "cleanup_pending") break
            delay(800L)
        }

        if (pollState == "cleanup_pending") {
            val digest = remoteDeltaSha.orEmpty()
            val acked = if (digest.isNotBlank()) sendBatchAck(client, baseUrl, sessionToken, batchId, digest) else false
            if (acked) {
                repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "acked")
                return BatchDrainResult(0, 0, 0, 0, 0, acked = true)
            }
            return BatchDrainResult(0, 0, 0, 0, 0, acked = false)
        }

        if (pollState == "acked") {
            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    pcId = pc.pcId,
                    batchId = batchId,
                    createdAt = batchCreatedAt,
                    status = "acked",
                    totalItems = batchItemCount,
                    transferredItems = batchItemCount,
                    processedItems = batchItemCount
                )
            )
            resetBatchProcessingItems(deviceId, pc.pcId, batchId, "pending_pc")
            return BatchDrainResult(0, 0, 0, 0, 0, acked = true)
        }

        onProgress(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.RECEIVING_RESULTS,
                phaseLabel = "Receiving results from ${pc.pcName}...",
                transferFraction = 1f,
                analysisFraction = 0.94f,
                stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                completedItems = completedBeforeBatch,
                totalItems = totalPlannedItems,
                activeBatches = activeBatchCount
            )
        )

        var pullResult: Pair<ByteArray, String>? = null
        var lastPullError: String? = null
        for (pullAttempt in 0 until 3) {
            currentCoroutineContext().ensureActive()
            val pullReq = Request.Builder()
                .url("$baseUrl/sync/pull-delta?batch_id=${Uri.encode(batchId)}")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
            try {
                val attemptRes = executeCancellable(client, pullReq).use { resp ->
                    if (!resp.isSuccessful) {
                        lastPullError = "Failed to receive results (HTTP ${resp.code})."
                        when {
                            resp.code == 401 -> return BatchDrainResult(
                                0, 0, 0, 0, 0,
                                acked = false,
                                authExpired = true,
                                errorMessage = "Pairing expired on ${pc.pcName}. Re-pair to sync."
                            )
                            resp.code == 409 -> {
                                val remote = fetchRemoteBatchState(client, baseUrl, sessionToken, batchId)
                                if (remote is RemoteBatchState.Found && remote.state == "uploading") {
                                    repository.dao.updateSyncBatchStatus(deviceId, pc.pcId, batchId, "uploading")
                                    resetBatchProcessingItems(deviceId, pc.pcId, batchId, "pending_pc")
                                    return BatchDrainResult(0, 0, 0, 0, 0, acked = false, needsReupload = true, errorMessage = "Upload incomplete on PC; resuming upload.")
                                }
                                if (pullAttempt < 2) null
                                else return BatchDrainResult(0, 0, 0, 0, 0, acked = false, errorMessage = lastPullError)
                            }
                            resp.code >= 500 && pullAttempt < 2 -> null
                            else -> return BatchDrainResult(0, 0, 0, 0, 0, acked = false, errorMessage = lastPullError)
                        }
                    } else {
                        val expectedSha = resp.header("X-Delta-Sha256")?.trim()?.lowercase().orEmpty()
                        val raw = resp.body?.bytes() ?: ByteArray(0)
                        val actualSha = sha256Hex(raw)
                        if (expectedSha.isBlank() || !isValidSha256Hex(expectedSha) || expectedSha != actualSha) {
                            lastPullError = "Result integrity check failed. Aborted safely."
                            if (pullAttempt < 2) null
                            else return BatchDrainResult(0, 0, 0, 0, 0, acked = false, errorMessage = lastPullError)
                        } else {
                            raw to actualSha
                        }
                    }
                }
                if (attemptRes != null) {
                    pullResult = attemptRes
                    break
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CertificatePinMismatchException) {
                throw e
            } catch (ioe: IOException) {
                unwrapCertificateMismatch(ioe)?.let { throw it }
                lastPullError = ioe.localizedMessage ?: "Connection interrupted while receiving results."
                if (pullAttempt >= 2) {
                    return BatchDrainResult(
                        0, 0, 0, 0, 0,
                        acked = false,
                        disconnectedWhileProcessing = true,
                        errorMessage = lastPullError
                    )
                }
            }
            delay(1000L * (pullAttempt + 1))
        }
        val (deltaBytes, deltaDigest) = pullResult
            ?: return BatchDrainResult(0, 0, 0, 0, 0, acked = false, errorMessage = lastPullError ?: "Failed to receive results.")

        val deltaJson = try {
            JSONObject(String(deltaBytes, Charsets.UTF_8))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return BatchDrainResult(0, 0, 0, 0, 0, acked = false, errorMessage = "PC returned malformed analysis results.")
        }
        val commitResult = commitDeltaAtomically(
            batchId = batchId,
            deviceId = deviceId,
            pcId = pc.pcId,
            deltaDigest = deltaDigest,
            deltaJson = deltaJson
        )

        onProgress(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.CLEANUP_PENDING,
                phaseLabel = "Cleaning up temporary files on ${pc.pcName}...",
                transferFraction = 1f,
                analysisFraction = 1f,
                stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                completedItems = commitResult.totalProcessed,
                totalItems = totalPlannedItems,
                activeBatches = activeBatchCount
            )
        )

        val acked = sendBatchAck(client, baseUrl, sessionToken, batchId, deltaDigest)
        repository.dao.upsertSyncBatch(
            SyncBatchEntity(
                deviceId = deviceId,
                pcId = pc.pcId,
                batchId = batchId,
                createdAt = batchCreatedAt,
                status = if (acked) "acked" else "cleanup_pending",
                deltaSha256 = deltaDigest,
                totalItems = commitResult.totalProcessed,
                transferredItems = commitResult.totalProcessed,
                processedItems = commitResult.readyCount
            )
        )

        return BatchDrainResult(
            readyCount = commitResult.readyCount,
            partialCount = commitResult.partialCount,
            failedCount = commitResult.failedCount,
            totalProcessed = commitResult.totalProcessed,
            newUnnamedPeopleCount = commitResult.newUnnamedPeopleCount,
            acked = acked
        )
    }

    /**
     * Delegates to [PcDeltaCommitter] for atomic Protocol v3 (`pc-stages-v1`) and legacy flat delta commits.
     */
    internal suspend fun commitDeltaAtomically(
        batchId: String,
        deviceId: String,
        pcId: String,
        deltaDigest: String,
        deltaJson: JSONObject
    ): DeltaCommitResult = deltaCommitter.commitDeltaAtomically(
        batchId = batchId,
        deviceId = deviceId,
        pcId = pcId,
        deltaDigest = deltaDigest,
        deltaJson = deltaJson
    )

    // --- Internal Helpers ---

    internal fun parseStageProgress(obj: JSONObject?, overallFallback: Float): PcStageProgress {
        if (obj == null) {
            return PcStageProgress(
                peopleFraction = overallFallback.coerceIn(0f, 1f),
                scenesFraction = overallFallback.coerceIn(0f, 1f),
                textFraction = overallFallback.coerceIn(0f, 1f),
                subtitlesFraction = overallFallback.coerceIn(0f, 1f),
                embeddingsFraction = overallFallback.coerceIn(0f, 1f)
            )
        }
        val fb = overallFallback.toDouble()
        return PcStageProgress(
            peopleFraction = obj.optDouble("faces", obj.optDouble("people", fb)).toFloat().coerceIn(0f, 1f),
            scenesFraction = obj.optDouble("captions", obj.optDouble("scenes", fb)).toFloat().coerceIn(0f, 1f),
            textFraction = obj.optDouble("ocr", obj.optDouble("text", fb)).toFloat().coerceIn(0f, 1f),
            subtitlesFraction = obj.optDouble("speech", obj.optDouble("subtitles", fb)).toFloat().coerceIn(0f, 1f),
            embeddingsFraction = obj.optDouble("embedding", obj.optDouble("embeddings", fb)).toFloat().coerceIn(0f, 1f)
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
                val m = mutableMapOf("embeddings" to false, "ocr" to false, "speech" to false, "people" to false, "captions" to false)
                for (i in 0 until raw.length()) {
                    val entry = raw.optString(i, "").trim().lowercase(Locale.US)
                    if ("embedding" in entry) m["embeddings"] = true
                    if ("ocr" in entry || "text" in entry) m["ocr"] = true
                    if ("whisper" in entry || "speech" in entry) m["speech"] = true
                    if ("face" in entry || "insightface" in entry || "people" in entry) m["people"] = true
                    if ("caption" in entry || "qwen" in entry || "scene" in entry) m["captions"] = true
                }
                m
            }
            else -> null
        }
    }

    private fun unwrapCertificateMismatch(t: Throwable): CertificatePinMismatchException? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is CertificatePinMismatchException) return cur
            cur = cur.cause
        }
        return null
    }

    private suspend fun sendBatchAck(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        deltaDigest: String,
        cancel: Boolean = false
    ): Boolean {
        return try {
            val req = Request.Builder()
                .url("$baseUrl/sync/ack")
                .header("Authorization", "Bearer $sessionToken")
                .post(
                    JSONObject().apply {
                        put("batch_id", batchId)
                        put("delta_sha256", deltaDigest)
                        if (cancel) put("cancel", true)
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
        val stream = runCatching { openStream() }.getOrNull() ?: return null
        return try {
            stream.use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(128 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                    total += read
                }
                total to digest.digest().joinToString("") { "%02x".format(it) }
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IOException) {
            null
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
        chunkSizeBytes: Int = CHUNK_SIZE_BYTES,
        inputKind: String,
        uploadRole: String = "new_media",
        verifyAuthorizedBeforeChunk: suspend () -> Boolean,
        openStream: () -> InputStream?
    ): ChunkUploadResult {
        val stream = runCatching { openStream() }.getOrNull() ?: return ChunkUploadResult.Aborted("Unable to open file.")
        return stream.use { input ->
            var toSkip = startOffset
            while (toSkip > 0L) {
                val skipped = input.skip(toSkip)
                if (skipped <= 0L) {
                    if (input.read() == -1) break
                    toSkip -= 1L
                } else toSkip -= skipped
            }
            val effectiveChunk = chunkSizeBytes.coerceIn(PcSyncV3Protocol.MIN_CHUNK_BYTES, 8 * 1024 * 1024)
            val buffer = ByteArray(effectiveChunk)
            var offset = startOffset
            while (offset < totalBytes) {
                currentCoroutineContext().ensureActive()
                if (!verifyAuthorizedBeforeChunk()) {
                    return ChunkUploadResult.Aborted("Album excluded mid-transfer.")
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
                        val rawErr = resp.body?.string().orEmpty()
                        val errCode = runCatching {
                            val obj = JSONObject(rawErr)
                            obj.optJSONObject("detail")?.optString("code", "")
                                ?: obj.optString("detail", "")
                        }.getOrDefault(rawErr)
                        return when {
                            resp.code == 429 -> ChunkUploadResult.BufferFull(
                                retryAfterSec = resp.header("Retry-After")?.toIntOrNull()?.coerceIn(1, 10) ?: 2,
                                detail = errCode
                            )
                            resp.code == 413 && "batch_exceeds_buffer" in rawErr ->
                                ChunkUploadResult.BatchExceedsBuffer(errCode)
                            resp.code == 413 && ("file_exceeds_buffer" in rawErr || "exceeds" in rawErr.lowercase()) ->
                                ChunkUploadResult.FileExceedsBuffer(errCode)
                            else -> ChunkUploadResult.Failed(resp.code, errCode)
                        }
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
            ChunkUploadResult.Uploaded(totalBytes)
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
                var activeTransformer: Transformer? = null
                try {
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
                        activeTransformer = transformer
                        cont.invokeOnCancellation {
                            if (Looper.myLooper() == Looper.getMainLooper()) {
                                runCatching { transformer.cancel() }
                            } else {
                                Handler(Looper.getMainLooper()).post {
                                    runCatching { transformer.cancel() }
                                }
                            }
                        }
                        try {
                            transformer.start(editedItem, tmpFile.absolutePath)
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                } catch (ce: CancellationException) {
                    runCatching { activeTransformer?.cancel() }
                    throw ce
                }
            }
            if (ok && tmpFile.exists() && tmpFile.length() > 0L && tmpFile.renameTo(outFile)) outFile
            else {
                tmpFile.delete()
                null
            }
        } catch (ce: CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                runCatching { tmpFile.delete() }
            }
            throw ce
        } catch (_: Throwable) {
            runCatching { tmpFile.delete() }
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
        pinnedClientCache[normalizedExpected]?.let { return it }
        if (pinnedClientCache.size >= 16) {
            pinnedClientCache.clear()
        }
        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("No PC certificate presented")
                val actualSha = sha256Hex(leaf.encoded)
                if (actualSha != normalizedExpected) {
                    throw CertificatePinMismatchException(normalizedExpected, actualSha)
                }
                leaf.checkValidity()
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
        val built = sharedBaseHttpClient.newBuilder()
            .dns(lanOnlyDns)
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        pinnedClientCache[normalizedExpected] = built
        return built
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}

/**
 * Coordinates concurrent upload-ahead and batch-draining emissions so progress bars, stage bars,
 * and top-level status pills never flicker backward or reset between pipelined batches.
 */
internal class SyncPipelineProgressTracker(private val totalPlannedItems: Int) {
    private var uploadedItems: Int = 0
    private var committedItems: Int = 0
    private var inFlightBatches: Int = 0
    private var latestStageProgress: PcStageProgress = PcStageProgress()
    private var latestCurrentStage: String? = null
    private var latestCollectorState: PcConnectionUiState? = null
    private var latestCollectorLabel: String? = null
    private var maxTransferFraction: Float = 0f
    private var maxAnalysisFraction: Float = 0f

    fun recordUploadStep(itemsUploadedIncrement: Int, label: String): SyncProgressUpdate {
        if (itemsUploadedIncrement > 0) {
            uploadedItems = (uploadedItems + itemsUploadedIncrement).coerceAtMost(totalPlannedItems)
        }
        val txFrac = (uploadedItems.toFloat() / totalPlannedItems.coerceAtLeast(1)).coerceIn(0f, 1f)
        maxTransferFraction = maxOf(maxTransferFraction, txFrac)
        val analyzingActive = inFlightBatches > 0
        val stableState = if (analyzingActive) {
            when (latestCollectorState) {
                PcConnectionUiState.RECEIVING_RESULTS,
                PcConnectionUiState.CLEANUP_PENDING -> PcConnectionUiState.ANALYZING_ON_PC
                null -> PcConnectionUiState.ANALYZING_ON_PC
                else -> latestCollectorState!!
            }
        } else {
            PcConnectionUiState.TRANSFERRING
        }
        return SyncProgressUpdate(
            uiState = stableState,
            phaseLabel = if (analyzingActive && !latestCollectorLabel.isNullOrBlank()) latestCollectorLabel!! else label,
            transferFraction = maxTransferFraction,
            analysisFraction = maxAnalysisFraction,
            stageProgress = latestStageProgress,
            completedItems = committedItems,
            totalItems = totalPlannedItems,
            currentStage = if (analyzingActive) latestCurrentStage else null,
            activeBatches = inFlightBatches
        )
    }

    fun recordWait(label: String): SyncProgressUpdate {
        val stableState = if (inFlightBatches > 0) PcConnectionUiState.ANALYZING_ON_PC else PcConnectionUiState.PC_AVAILABLE
        return SyncProgressUpdate(
            uiState = stableState,
            phaseLabel = label,
            transferFraction = maxTransferFraction,
            analysisFraction = maxAnalysisFraction,
            stageProgress = latestStageProgress,
            completedItems = committedItems,
            totalItems = totalPlannedItems,
            currentStage = latestCurrentStage,
            activeBatches = inFlightBatches
        )
    }

    fun recordBatchTriggered() {
        inFlightBatches++
    }

    fun recordCollectorUpdate(upd: SyncProgressUpdate, batchItemCount: Int): SyncProgressUpdate {
        val batchFrac = upd.analysisFraction.coerceIn(0f, 1f)
        val scaledOverall = ((committedItems.toFloat() + batchItemCount * batchFrac) /
            totalPlannedItems.coerceAtLeast(1)).coerceIn(0f, 1f)
        maxAnalysisFraction = maxOf(maxAnalysisFraction, scaledOverall)

        // Preserve non-zero stage bars cleanly when transitioning between pipelined batches.
        if (upd.uiState == PcConnectionUiState.ANALYZING_ON_PC || upd.uiState == PcConnectionUiState.RECEIVING_RESULTS || upd.uiState == PcConnectionUiState.CLEANUP_PENDING) {
            latestStageProgress = upd.stageProgress
        }
        if (!upd.currentStage.isNullOrBlank()) {
            latestCurrentStage = upd.currentStage
        }

        val allUploadsSubmitted = uploadedItems >= totalPlannedItems
        val allowTerminalSubstate = allUploadsSubmitted && inFlightBatches <= 1
        val stableState = if (!allowTerminalSubstate && upd.uiState in setOf(PcConnectionUiState.RECEIVING_RESULTS, PcConnectionUiState.CLEANUP_PENDING)) {
            PcConnectionUiState.ANALYZING_ON_PC
        } else {
            upd.uiState
        }
        latestCollectorState = stableState
        latestCollectorLabel = upd.phaseLabel

        return SyncProgressUpdate(
            uiState = stableState,
            phaseLabel = upd.phaseLabel,
            transferFraction = maxTransferFraction,
            analysisFraction = maxAnalysisFraction,
            stageProgress = latestStageProgress,
            completedItems = (committedItems + upd.completedItems).coerceAtMost(totalPlannedItems),
            totalItems = totalPlannedItems,
            currentStage = latestCurrentStage,
            activeBatches = inFlightBatches
        )
    }

    fun recordBatchCommitted(itemCount: Int) {
        committedItems = (committedItems + itemCount).coerceAtMost(totalPlannedItems)
        val floorFrac = (committedItems.toFloat() / totalPlannedItems.coerceAtLeast(1)).coerceIn(0f, 1f)
        maxAnalysisFraction = maxOf(maxAnalysisFraction, floorFrac)
    }

    fun recordBatchDrained() {
        inFlightBatches = (inFlightBatches - 1).coerceAtLeast(0)
    }
}
