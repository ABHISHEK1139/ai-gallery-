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
import com.example.media.SafFolderScanner
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.VideoSegmentEntity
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
    val phaseLabel: String,
    val transferFraction: Float,
    val processingFraction: Float,
    val completedItems: Int,
    val totalItems: Int
)

data class ProxyConversionFailure(
    val mediaId: Long,
    val fileHash: String,
    val displayName: String,
    val originalBytes: Long,
    val reason: String
)

sealed interface SyncRunOutcome {
    data class Success(
        val batchId: String,
        val committedCount: Int,
        val message: String,
        val proxyFailures: List<ProxyConversionFailure> = emptyList(),
        val skippedOversizedCount: Int = 0
    ) : SyncRunOutcome
    data class IncompatibleVersion(val message: String) : SyncRunOutcome
    data class CertificateMismatch(val expectedSha256: String, val actualSha256: String) : SyncRunOutcome
    data class Error(val message: String) : SyncRunOutcome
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
    val authorizedFileHashes: Set<String>,
    val authorizedMediaIds: Set<Long>,
    val peopleEdits: List<PersonEntity>,
    val noteEdits: List<MemoryNoteEntity>,
    val correctionEdits: List<FaceCorrectionEntity>
)

internal data class BoundedSyncBatchPlan(
    val batches: List<List<Pair<MediaItemEntity, MediaCopyEntity>>>,
    val skippedOversized: List<Pair<MediaItemEntity, MediaCopyEntity>>
)

internal data class DeltaCommitResult(
    val upgradedCount: Int,
    val partialCount: Int,
    val incompleteCount: Int,
    val totalProcessed: Int
)

/**
 * Local-network PC Companion sync client with:
 * - Per-PC ledger keying (`device_id`, `pc_id`, `batch_id`) and per-pair Mutex serialization
 * - Bounded multi-batch partitioning (`<= 250` items / `<= 2 GiB` per batch, clamped to PC caps) & oversized file skip
 * - Fail-closed `selectedAlbumsJson` parsing + fresh mid-sync authorization re-check & file revocation
 * - Strict EmbeddingGemma 2 model + revision verification (rejecting incompatible vectors)
 * - Stage-based retry selection (partial results stay retryable; no silent 720p proxy fallback)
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
        const val SAFE_BATCH_MAX_BYTES = 2L * 1024L * 1024L * 1024L // 2 GiB per incremental batch
        const val DEFAULT_MAX_FILE_BYTES = 2L * 1024L * 1024L * 1024L // 2 GiB PC per-file limit
        private val SUPPORTED_EMBEDDING_PROFILES = setOf(
            EMBEDDING_PROFILE,
            "embeddinggemma2_740m_mrl256_v2"
        )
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

        /**
         * Restricts PC sync targets strictly to local-network (RFC1918 / link-local / ULA / localhost / `.local` / single-label LAN host)
         * addresses so a crafted QR payload cannot exfiltrate family photos to a public internet host.
         */
        fun isAllowedLocalLanHost(rawHost: String): Boolean {
            val host = rawHost.trim().removeSurrounding("[", "]")
            if (host.isBlank() || !SAFE_HOST_REGEX.matches(host)) return false
            if (host == "0.0.0.0" || host == "::") return false
            if (host.equals("localhost", ignoreCase = true) || host.endsWith(".local", ignoreCase = true)) {
                return true
            }
            // Numeric IPv4/IPv6 check without triggering DNS resolution
            val isNumericIp = host.all { it.isDigit() || it == '.' } || host.contains(':')
            if (isNumericIp) {
                return try {
                    val addr = InetAddress.getByName(host)
                    addr.isSiteLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || isUniqueLocalIpv6(addr)
                } catch (_: Exception) {
                    false
                }
            }
            // Single-label LAN hostname (no dots, e.g., "DESKTOP-HOME")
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

        /**
         * Fail-closed album selection parser: blank or `[]` means all non-excluded albums,
         * valid JSON array of strings restricts to those keys, and ANY malformed JSON fails closed
         * instead of silently expanding to all albums!
         */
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

        /**
         * Partitions pending items into bounded incremental batches that strictly stay within
         * the PC Companion's per-batch file count & byte limits, while cleanly skipping single files
         * that exceed the PC per-file size limit (2 GiB) without blocking subsequent photos.
         *
         * When [allowVideoProxyRescue] is true (720p proxy mode), videos larger than [maxFileBytes]
         * are NOT pre-rejected based on their original size so the 720p proxy transcoder can shrink
         * them first; the transfer limit is enforced on the resulting proxy file instead.
         */
        internal fun partitionIntoBoundedBatches(
            items: List<Pair<MediaItemEntity, MediaCopyEntity>>,
            maxBatchFiles: Int = SAFE_BATCH_MAX_FILES,
            maxBatchBytes: Long = SAFE_BATCH_MAX_BYTES,
            maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
            allowVideoProxyRescue: Boolean = false,
            resolveSizeBytes: (MediaCopyEntity) -> Long = { it.sizeBytes.coerceAtLeast(0L) }
        ): BoundedSyncBatchPlan {
            val fileCap = maxBatchFiles.coerceAtLeast(1)
            val batchByteCap = maxBatchBytes.coerceAtLeast(1L)
            val singleFileCap = maxFileBytes.coerceAtLeast(1L)
            val estimatedProxyCapBytes = 350L * 1024L * 1024L

            val batches = mutableListOf<List<Pair<MediaItemEntity, MediaCopyEntity>>>()
            val skippedOversized = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
            var currentBatch = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
            var currentBytes = 0L

            for (pair in items) {
                val rawBytes = resolveSizeBytes(pair.second)
                val canRescueWithProxy = allowVideoProxyRescue && pair.first.mediaType == "video"
                if (rawBytes > singleFileCap && !canRescueWithProxy) {
                    skippedOversized.add(pair)
                    continue
                }
                val estBytes = if (canRescueWithProxy && rawBytes > estimatedProxyCapBytes) {
                    estimatedProxyCapBytes
                } else {
                    rawBytes
                }
                val wouldExceedCount = currentBatch.size >= fileCap
                val wouldExceedBytes = currentBatch.isNotEmpty() && (currentBytes + estBytes > batchByteCap)
                if (wouldExceedCount || wouldExceedBytes) {
                    batches.add(currentBatch)
                    currentBatch = mutableListOf()
                    currentBytes = 0L
                }
                currentBatch.add(pair)
                currentBytes += estBytes
            }
            if (currentBatch.isNotEmpty()) {
                batches.add(currentBatch)
            }
            return BoundedSyncBatchPlan(batches = batches, skippedOversized = skippedOversized)
        }
    }

    internal class TransferRevokedException(message: String) : Exception(message)

    internal sealed interface AckResult {
        data object Confirmed : AckResult
        data object ExpiredOrUnknown : AckResult
        data object PendingRetry : AckResult
    }

    internal data class ServerUploadStatus(
        val bytesReceived: Long,
        val complete: Boolean,
        val inputKind: String? = null,
        val totalBytes: Long = 0L,
        val expectedSha256: String? = null
    )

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
                    if (cont.isActive) {
                        cont.resumeWith(Result.failure(e))
                    }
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

    /**
     * Discovers local PC Companions over mDNS (`_aigallery._tcp.`) with thread-safe state and
     * serialized `NsdManager.resolveService` execution so Android never drops concurrent resolves.
     */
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
                                val attrs = try {
                                    resolved.attributes
                                } catch (_: Exception) {
                                    emptyMap()
                                }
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
                        if (snapshot != null) {
                            trySend(snapshot)
                        }
                    }
                })
            } catch (_: Exception) {
                isResolving = false
                drainResolveQueueLocked()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                val snapshot = synchronized(stateLock) { found.values.toList() }
                trySend(snapshot)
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

    /**
     * Probes the PC helper's TLS leaf certificate on first contact during PIN pairing and derives
     * a human-verifiable SAS code so the user confirms the cert matches before exchanging the PIN.
     */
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
            val resolvedAddrs = InetAddress.getAllByName(cleanHost).filter { isLocalLanAddress(it) }
            val localAddr = resolvedAddrs.firstOrNull()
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
            Result.success(
                PinCertificateProbe(
                    host = cleanHost,
                    port = port,
                    certSha256Hex = fingerprint,
                    sasCode = sas,
                    sessionNonce = pin.trim()
                )
            )
        } catch (e: Exception) {
            Result.failure(IllegalStateException("Could not reach Home PC at $cleanHost:$port (${e.localizedMessage})"))
        }
    }

    /**
     * Exchanges a short-lived one-time 6-digit PIN over the SAS-verified pinned TLS connection
     * for a high-entropy revocable device bearer token. The PC invalidates the PIN immediately.
     */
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
                    val detail = try {
                        JSONObject(raw).optString("detail", raw)
                    } catch (_: Exception) {
                        raw
                    }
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
                Result.success(
                    ExchangedPinPairing(
                        pcId = pcId,
                        pcName = pcName,
                        host = probe.host,
                        port = probe.port,
                        tlsSha256 = probe.certSha256Hex,
                        sessionToken = token
                    )
                )
            }
        } catch (e: CertificatePinMismatchException) {
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(IllegalStateException("PIN exchange failed: ${e.localizedMessage}"))
        }
    }

    /**
     * Checks whether an item still requires PC AI upgrade based on stage completion,
     * authentic EmbeddingGemma 2 revision, installed PC engines, and input quality (`proxy_720p` vs `original`).
     */
    internal fun needsPcUpgrade(
        item: MediaItemEntity,
        pc: PairedPcEntity,
        statusesByStage: Map<String, ProcessingStatusEntity>,
        hasCompatibleEmbedding: Boolean,
        availableModels: Map<String, Boolean>? = null
    ): Boolean {
        if (item.indexTier == "excluded") return false
        val uploadStatus = statusesByStage["pc_upload"]
        if (uploadStatus?.state == "skipped_oversized" && pc.videoUploadMode == "original") {
            return false
        }
        val expectedEmbedProducer = "${EmbeddingGemmaEngine.MODEL_ID}@${EmbeddingGemmaEngine.MODEL_REVISION}"
        val embedAvailable = availableModels?.get("embeddings") ?: availableModels?.get("embedding") ?: true
        val ocrAvailable = availableModels?.get("ocr") ?: true
        val speechAvailable = availableModels?.get("speech") ?: true

        if (item.indexTier == "pc_partial" && availableModels != null) {
            // Avoid infinite re-uploads when the ONLY missing/failed stage is an engine not yet installed on this PC
            return if (item.mediaType == "image") {
                val emb = statusesByStage["pc_embedding"]
                val ocr = statusesByStage["pc_ocr"]
                val needsEmb = embedAvailable && (!hasCompatibleEmbedding || emb?.state != "done" || emb.producerVersion != expectedEmbedProducer)
                val needsOcr = ocrAvailable && (ocr == null || ocr.state != "done")
                needsEmb || needsOcr
            } else {
                val speech = statusesByStage["pc_speech"]
                val emb = statusesByStage["pc_embedding"]
                val speechDone = speech?.state == "done" ||
                    (speech == null && item.indexTier == "pc_hd" && item.transcriptStatus in setOf("ready", "done", "silent"))
                val upgradedFromProxy = pc.videoUploadMode == "original" && speech?.inputKind == "proxy_720p"
                val needsSpeech = speechAvailable && (!speechDone || upgradedFromProxy || (speech != null && speech.state != "done"))
                val speechCanProvideTranscript = speech?.state == "done" || speechAvailable
                val needsEmb = embedAvailable && speechCanProvideTranscript && item.transcriptStatus != "silent" &&
                    emb?.state != "not_applicable" &&
                    (!hasCompatibleEmbedding || (emb != null && (emb.state != "done" || emb.producerVersion != expectedEmbedProducer)))
                needsSpeech || needsEmb
            }
        }
        if (item.indexTier in setOf("pending_pc_sync", "mobile_draft", "pc_partial")) {
            return true
        }
        return if (item.mediaType == "image") {
            val emb = statusesByStage["pc_embedding"]
            val ocr = statusesByStage["pc_ocr"]
            val needsEmb = embedAvailable && (!hasCompatibleEmbedding || (emb != null && (emb.state != "done" || emb.producerVersion != expectedEmbedProducer)))
            val needsOcr = ocrAvailable && (ocr != null && ocr.state != "done")
            needsEmb || needsOcr
        } else {
            val speech = statusesByStage["pc_speech"]
            val emb = statusesByStage["pc_embedding"]
            val speechDone = speech?.state == "done" ||
                (speech == null && item.indexTier == "pc_hd" && item.transcriptStatus in setOf("ready", "done", "silent"))
            val upgradedFromProxy = pc.videoUploadMode == "original" && speech?.inputKind == "proxy_720p"
            val speechCanProvideTranscript = speech?.state == "done" || speechAvailable ||
                (speech == null && item.indexTier == "pc_hd" && item.transcriptStatus in setOf("ready", "done"))
            val needsTranscriptEmbed = embedAvailable && speechCanProvideTranscript && item.transcriptStatus != "silent" &&
                emb?.state != "not_applicable" &&
                (!hasCompatibleEmbedding || (emb != null && (emb.state != "done" || emb.producerVersion != expectedEmbedProducer)))
            (speechAvailable && (!speechDone || upgradedFromProxy || (speech != null && speech.state != "done"))) || needsTranscriptEmbed
        }
    }

    /**
     * Builds ONE canonical authorized scope for the given paired PC, enforcing BOTH excluded albums
     * AND fail-closed `pc.selectedAlbumsJson`. Both media uploads AND outgoing notes / people / face corrections
     * are strictly restricted to this authorized set so excluded/unselected private notes NEVER leave the phone.
     *
     * Throws [IllegalArgumentException] if `selectedAlbumsJson` is malformed (fail-closed).
     */
    internal suspend fun buildAuthorizedScope(
        pc: PairedPcEntity,
        availableModels: Map<String, Boolean>? = null
    ): AuthorizedSyncScope {
        val selection = parseSelectedAlbumsStrict(pc.selectedAlbumsJson)
        val selectedAlbums: Set<String>? = when (selection) {
            is AlbumSelectionSpec.AllEligible -> null
            is AlbumSelectionSpec.Selected -> selection.keys
            is AlbumSelectionSpec.Malformed -> throw IllegalArgumentException(
                "Album sync selection is corrupted (${selection.error}). Re-select albums in PC Sync settings."
            )
        }

        val excludedKeys = repository.dao.getAllExcludedAlbums()
            .map { it.volumeName to it.bucketId }
            .toSet()
        val allEligibleCopies = repository.dao.getAllActiveCopies()
            .filter { copy ->
                val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId(copy.album)
                val legacySpace = "saf_${copy.album.trim().lowercase(Locale.US)}"
                (copy.volumeName to copy.bucketId) !in excludedKeys &&
                    (copy.volumeName to legacyUnderscore) !in excludedKeys &&
                    (copy.volumeName to legacySpace) !in excludedKeys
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
        val statusesByMediaId = if (authorizedMediaIds.isEmpty()) emptyMap() else {
            authorizedMediaIds.chunked(900)
                .flatMap { chunk -> repository.dao.getProcessingStatusForMediaIds(chunk) }
                .groupBy { it.mediaId }
                .mapValues { (_, list) -> list.associateBy { it.stage } }
        }
        // Memory-safe ID-only lookup: never load raw embedding vector blobs into RAM just to plan a sync!
        val compatibleEmbeddedMediaIds = repository.dao.getEligibleEmbeddingMediaIds(
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            modelRevision = EmbeddingGemmaEngine.MODEL_REVISION
        ).toSet()

        val authorizedItemsById = mutableMapOf<Long, MediaItemEntity>()
        val itemsToUpload = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        val seenUploadMediaIds = mutableSetOf<Long>()

        for (copy in scopedCopies) {
            val mid = copy.mediaId ?: continue
            val item = authorizedItemsById.getOrPut(mid) {
                repository.dao.getMediaItemById(mid) ?: continue
            }
            if (item.indexTier == "excluded") continue
            val itemStatuses = statusesByMediaId[item.id].orEmpty()
            val hasCompatVec = item.id in compatibleEmbeddedMediaIds
            if (needsPcUpgrade(item, pc, itemStatuses, hasCompatVec, availableModels) && seenUploadMediaIds.add(item.id)) {
                itemsToUpload.add(item to copy)
            }
        }

        val authorizedFileHashes = authorizedItemsById.values
            .filter { it.indexTier != "excluded" }
            .map { it.fileHash }
            .toSet()

        // Filter notes & face corrections strictly to authorizedFileHashes
        val scopedNotes = repository.dao.getAllMemoryNotes()
            .filter { it.fileHash in authorizedFileHashes }
        val scopedCorrections = repository.dao.getAllFaceCorrections()
            .filter { it.fileHash in authorizedFileHashes && it.status != "reverted" && it.status != "superseded" }

        // Filter people strictly to people appearing on authorized media OR referenced by scoped corrections
        val scopedFaces = if (authorizedMediaIds.isEmpty()) emptyList() else {
            authorizedMediaIds.chunked(900).flatMap { chunk -> repository.dao.getFacesForMediaIds(chunk) }
        }
        val authorizedPersonIds = scopedFaces.mapNotNull { it.personId }.toSet()
        val correctionPersonUuids = scopedCorrections.mapNotNull { it.personUuid }.toSet()
        val scopedPeople = repository.dao.getAllPeople().filter { person ->
            person.id in authorizedPersonIds || person.personUuid in correctionPersonUuids
        }

        return AuthorizedSyncScope(
            eligibleCopies = scopedCopies,
            itemsToUpload = itemsToUpload,
            authorizedFileHashes = authorizedFileHashes,
            authorizedMediaIds = authorizedMediaIds,
            peopleEdits = scopedPeople,
            noteEdits = scopedNotes,
            correctionEdits = scopedCorrections
        )
    }

    /**
     * Re-checks live pairing existence, album exclusion, and selected album scope.
     * Treats a missing/forgotten pairing row strictly as REVOKED (never falls back to stale state!).
     */
    internal suspend fun isCopyStillAuthorizedForPc(pcId: String, copy: MediaCopyEntity): Boolean {
        val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId(copy.album)
        val legacySpace = "saf_${copy.album.trim().lowercase(Locale.US)}"
        if (repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId) ||
            repository.dao.isAlbumExcluded(copy.volumeName, legacyUnderscore) ||
            repository.dao.isAlbumExcluded(copy.volumeName, legacySpace)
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

    internal suspend fun isCopyStillAuthorizedForPc(pcId: String, @Suppress("UNUSED_PARAMETER") fallbackPc: PairedPcEntity, copy: MediaCopyEntity): Boolean =
        isCopyStillAuthorizedForPc(pcId, copy)

    private fun serializePersonEdit(p: PersonEntity): JSONObject = JSONObject().apply {
        put("person_uuid", p.personUuid)
        put("edit_revision", p.editRevision)
        put("display_name", p.displayName ?: JSONObject.NULL)
        put("relationship", p.relationship ?: JSONObject.NULL)
        put("is_self", p.isSelf)
        put("aliases_json", p.aliasesJson)
        put("is_ignored", p.isIgnored)
        put("updated_at", p.updatedAt)
    }

    private fun serializeNoteEdit(n: MemoryNoteEntity): JSONObject = JSONObject().apply {
        put("file_hash", n.fileHash)
        put("note_revision", n.revision)
        put("body", n.body)
        put("is_cleared", n.body.isBlank())
        put("updated_at", n.updatedAt)
    }

    private fun serializeCorrectionEdit(c: FaceCorrectionEntity): JSONObject = JSONObject().apply {
        put("correction_uuid", c.correctionUuid)
        put("file_hash", c.fileHash)
        put("segment_time_sec", c.segmentTimeSec)
        put("bbox_norm_json", c.bboxNormJson)
        put("person_uuid", c.personUuid ?: JSONObject.NULL)
        put("action", c.action)
        put("status", c.status)
        put("updated_at", c.updatedAt)
    }

    /**
     * Splits authorized people, memory notes, and face corrections into bounded JSON pages
     * strictly under [maxPageBytes] (default 256 KiB, well below PC Companion's 4 MiB body limit)
     * so large note/edit collections can NEVER block sync!
     */
    internal fun buildEditPages(
        batchId: String,
        scope: AuthorizedSyncScope,
        maxPageBytes: Int = 256 * 1024
    ): List<JSONObject> {
        val budget = maxPageBytes.coerceAtLeast(16 * 1024)
        val rawPages = mutableListOf<Triple<JSONArray, JSONArray, JSONArray>>()
        var curPeople = JSONArray()
        var curNotes = JSONArray()
        var curCorrections = JSONArray()
        var curBytes = 256

        fun flushPage() {
            if (curPeople.length() > 0 || curNotes.length() > 0 || curCorrections.length() > 0) {
                rawPages.add(Triple(curPeople, curNotes, curCorrections))
                curPeople = JSONArray()
                curNotes = JSONArray()
                curCorrections = JSONArray()
                curBytes = 256
            }
        }

        for (p in scope.peopleEdits) {
            val obj = serializePersonEdit(p)
            val est = obj.toString().toByteArray(Charsets.UTF_8).size + 2
            if (curBytes + est > budget && (curPeople.length() > 0 || curNotes.length() > 0 || curCorrections.length() > 0)) {
                flushPage()
            }
            curPeople.put(obj)
            curBytes += est
        }
        for (n in scope.noteEdits) {
            val obj = serializeNoteEdit(n)
            val est = obj.toString().toByteArray(Charsets.UTF_8).size + 2
            if (curBytes + est > budget && (curPeople.length() > 0 || curNotes.length() > 0 || curCorrections.length() > 0)) {
                flushPage()
            }
            curNotes.put(obj)
            curBytes += est
        }
        for (c in scope.correctionEdits) {
            val obj = serializeCorrectionEdit(c)
            val est = obj.toString().toByteArray(Charsets.UTF_8).size + 2
            if (curBytes + est > budget && (curPeople.length() > 0 || curNotes.length() > 0 || curCorrections.length() > 0)) {
                flushPage()
            }
            curCorrections.put(obj)
            curBytes += est
        }
        flushPage()

        val total = rawPages.size
        return rawPages.mapIndexed { idx, (people, notes, corrections) ->
            JSONObject().apply {
                put("batch_id", batchId)
                put("page_index", idx)
                put("page_total", total)
                put("people_edits", people)
                put("note_edits", notes)
                put("correction_edits", corrections)
            }
        }
    }

    internal fun buildTriggerUpgradePayload(
        batchId: String,
        pc: PairedPcEntity,
        scope: AuthorizedSyncScope,
        mediaItemsOverride: List<Pair<MediaItemEntity, MediaCopyEntity>> = scope.itemsToUpload,
        inputKindByHash: Map<String, String> = emptyMap(),
        revokedFileHashes: List<String> = emptyList(),
        editsPreUploaded: Boolean = false
    ): JSONObject {
        val authorizedMediaItems = mediaItemsOverride.filter { (item, _) ->
            item.fileHash in scope.authorizedFileHashes
        }
        return JSONObject().apply {
            put("batch_id", batchId)
            put("video_upload_mode", pc.videoUploadMode)
            put("revoked_file_hashes", JSONArray(revokedFileHashes.distinct()))
            put("edits_preuploaded", editsPreUploaded)
            put("media_items", JSONArray().apply {
                authorizedMediaItems.forEach { (item, copy) ->
                    val defaultInputKind = if (item.mediaType == "video" && pc.videoUploadMode == "proxy_720p") "proxy_720p" else "original"
                    put(JSONObject().apply {
                        put("file_hash", item.fileHash)
                        put("media_type", item.mediaType)
                        put("input_kind", inputKindByHash[item.fileHash] ?: defaultInputKind)
                        put("display_name", copy.displayName)
                        put("album", copy.album)
                    })
                }
            })
            if (!editsPreUploaded) {
                put("people_edits", JSONArray().apply { scope.peopleEdits.forEach { put(serializePersonEdit(it)) } })
                put("note_edits", JSONArray().apply { scope.noteEdits.forEach { put(serializeNoteEdit(it)) } })
                put("correction_edits", JSONArray().apply { scope.correctionEdits.forEach { put(serializeCorrectionEdit(it)) } })
            } else {
                put("people_edits", JSONArray())
                put("note_edits", JSONArray())
                put("correction_edits", JSONArray())
            }
        }
    }

    /**
     * Executes a serialized, bounded-batch, resumable, certificate-pinned LAN sync with the paired PC Companion.
     */
    suspend fun syncWithPairedPc(
        deviceId: String,
        pc: PairedPcEntity,
        resolvedHostOverride: String? = null,
        allowOriginalForHashes: Set<String> = emptySet(),
        onProgress: (SyncProgressUpdate) -> Unit = {}
    ): SyncRunOutcome = withContext(Dispatchers.IO) {
        val pairMutex = mutexForPair(deviceId, pc.pcId)
        pairMutex.withLock {
            runSerializedSyncLocked(
                deviceId = deviceId,
                initialPc = pc,
                resolvedHostOverride = resolvedHostOverride,
                allowOriginalForHashes = allowOriginalForHashes,
                onProgress = onProgress
            )
        }
    }

    private suspend fun runSerializedSyncLocked(
        deviceId: String,
        initialPc: PairedPcEntity,
        resolvedHostOverride: String?,
        allowOriginalForHashes: Set<String>,
        onProgress: (SyncProgressUpdate) -> Unit
    ): SyncRunOutcome {
        val pc = repository.dao.getPairedPc(initialPc.pcId) ?: initialPc
        if (pc.certMismatchBlocked) {
            return SyncRunOutcome.CertificateMismatch(pc.tlsSha256, "blocked")
        }
        val targetHost = (resolvedHostOverride ?: pc.hostHint).trim()
        if (!isAllowedLocalLanHost(targetHost)) {
            return SyncRunOutcome.Error("Blocked non-local host '$targetHost'. PC sync requires local Wi-Fi.")
        }
        if (pc.port !in 1..65535 || !isValidSha256Hex(pc.tlsSha256)) {
            return SyncRunOutcome.Error("Invalid PC pairing configuration. Please re-pair your PC.")
        }
        if (pc.sessionToken.isBlank() || pc.sessionToken.startsWith("pin_")) {
            return SyncRunOutcome.Error("Pairing uses an outdated PIN credential. Please re-pair your PC once.")
        }

        val baseUrl = "https://$targetHost:${pc.port}"
        val client = buildPinnedHttpsClient(pc.tlsSha256)
        val overallDeadlineMs = android.os.SystemClock.elapsedRealtime() + 30L * 60_000L
        cleanupStaleProxyFiles()

        try {
            // 1. Retry ACK for any earlier committed batch strictly belonging to THIS destination PC (R13)
            val priorBatch = repository.dao.getLatestOpenSyncBatch(deviceId, pc.pcId)
            if (priorBatch != null && priorBatch.status == "committed") {
                onProgress(
                    SyncProgressUpdate(
                        "Finishing cleanup acknowledgment on ${pc.pcName}...",
                        1f,
                        1f,
                        priorBatch.totalItems,
                        priorBatch.totalItems
                    )
                )
                when (sendBatchAck(client, baseUrl, pc.sessionToken, priorBatch.batchId, priorBatch.deltaSha256.orEmpty())) {
                    AckResult.Confirmed, AckResult.ExpiredOrUnknown -> {
                        repository.dao.upsertSyncBatch(priorBatch.copy(status = "acked"))
                    }
                    AckResult.PendingRetry -> {
                        // Preserve the durable committed receipt + deltaSha256 instead of overwriting it!
                        return SyncRunOutcome.Error(
                            "Your previous upgrade is saved on this phone, but ${pc.pcName} cleanup confirmation couldn't be delivered yet. Tap Sync Now when ${pc.pcName} is reachable."
                        )
                    }
                }
            }

            // Validate live pairing & album selection strictly BEFORE probing PC with a new batchId
            val freshPcBeforeHandshake = repository.dao.getPairedPc(pc.pcId)
                ?: return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
            when (val preSel = parseSelectedAlbumsStrict(freshPcBeforeHandshake.selectedAlbumsJson)) {
                is AlbumSelectionSpec.Malformed -> return SyncRunOutcome.Error(
                    "Album sync selection is corrupted (${preSel.error}). Re-select albums in PC Sync settings."
                )
                else -> Unit
            }

            var totalUpgradedAcrossBatches = 0
            var totalPartialAcrossBatches = 0
            var totalIncompleteAcrossBatches = 0
            var lastBatchId = ""

            // 1b. Pre-loop handshake & drain of any existing in-flight batch (processing/ready/receiving already queued on PC)
            // so batchQueue[0]'s newly pending photos are NEVER skipped when resuming an older batch!
            var availableModels: Map<String, Boolean>? = null
            var reusableReceivingBatch: SyncBatchEntity? = null
            val existingOpenBatch = repository.dao.getLatestOpenSyncBatch(deviceId, pc.pcId)
            val probeBatchId = existingOpenBatch?.batchId
                ?: "batch_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            onProgress(SyncProgressUpdate("Connecting securely to ${pc.pcName}...", 0f, 0f, 0, 0))
            val probeHandshake = performHandshake(client, baseUrl, deviceId, probeBatchId, pc)
            if (probeHandshake is HandshakeOutcome.Failure) return probeHandshake.outcome
            val probeInfo = (probeHandshake as HandshakeOutcome.Ready).info
            availableModels = probeInfo.availableModels

            if (existingOpenBatch != null && existingOpenBatch.status != "acked") {
                var openState = probeInfo.pcState
                var openErr = probeInfo.pcErrorMsg
                val openOffsets = probeInfo.fileOffsets.toMutableMap()
                if (probeInfo.serverProtocol >= 2) {
                    val refreshed = fetchServerBatchState(client, baseUrl, pc.sessionToken, existingOpenBatch.batchId, openOffsets)
                    if (refreshed != null) {
                        openState = refreshed.first
                        openErr = refreshed.second ?: openErr
                    }
                }
                when (openState) {
                    "failed", "error" -> {
                        repository.dao.upsertSyncBatch(existingOpenBatch.copy(status = "failed"))
                    }
                    "acked" -> {
                        repository.dao.upsertSyncBatch(existingOpenBatch.copy(status = "acked"))
                    }
                    "queued", "processing", "ready" -> {
                        // Enforce newly excluded/unselected album revocations BEFORE draining/committing an existing open batch
                        val preDrainPc = repository.dao.getPairedPc(pc.pcId)
                            ?: return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
                        val preDrainScope = try {
                            buildAuthorizedScope(preDrainPc, availableModels)
                        } catch (e: IllegalArgumentException) {
                            return SyncRunOutcome.Error(e.localizedMessage ?: "Album sync selection is corrupted.")
                        }
                        if (openOffsets.isNotEmpty()) {
                            val preDrainAuthLower = preDrainScope.authorizedFileHashes.map { it.lowercase() }.toSet()
                            val preDrainRevoked = openOffsets.keys.filter { it.lowercase() !in preDrainAuthLower }
                            if (preDrainRevoked.isNotEmpty()) {
                                sendRevokeItems(client, baseUrl, pc.sessionToken, existingOpenBatch.batchId, preDrainRevoked)
                            }
                        }
                        // Drain this previously triggered batch completely BEFORE partitioning new uploads
                        val drainErr = pollCommitAndAckBatch(
                            client = client,
                            baseUrl = baseUrl,
                            deviceId = deviceId,
                            pc = pc,
                            batchId = existingOpenBatch.batchId,
                            batchCreatedAt = existingOpenBatch.createdAt,
                            batchItemCount = existingOpenBatch.totalItems,
                            initialPollState = openState,
                            serverProtocol = probeInfo.serverProtocol,
                            batchPrefix = "Resuming previous batch · ",
                            overallDeadlineMs = overallDeadlineMs,
                            onProgress = onProgress
                        ) { commitResult ->
                            totalUpgradedAcrossBatches += commitResult.upgradedCount
                            totalPartialAcrossBatches += commitResult.partialCount
                            totalIncompleteAcrossBatches += commitResult.incompleteCount
                            lastBatchId = existingOpenBatch.batchId
                        }
                        if (drainErr != null) return drainErr
                    }
                    else -> {
                        // Still 'uploading' on PC — eligible to resume as batch 0
                        reusableReceivingBatch = existingOpenBatch
                    }
                }
            }

            // 2. Build fresh fail-closed authorized scope (filtering pc_partial retries against available_models)
            val freshPcForPlan = repository.dao.getPairedPc(pc.pcId)
                ?: return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
            val initialScope = try {
                buildAuthorizedScope(freshPcForPlan, availableModels)
            } catch (e: IllegalArgumentException) {
                return SyncRunOutcome.Error(e.localizedMessage ?: "Album sync selection is corrupted.")
            }

            // Partition into bounded incremental batches clamped to PC capabilities.
            val effectiveMaxFileBytes = minOf(DEFAULT_MAX_FILE_BYTES, probeInfo.serverMaxFileBytes)
            val initialPlan = partitionIntoBoundedBatches(
                items = initialScope.itemsToUpload,
                maxBatchFiles = SAFE_BATCH_MAX_FILES,
                maxBatchBytes = SAFE_BATCH_MAX_BYTES,
                maxFileBytes = effectiveMaxFileBytes,
                allowVideoProxyRescue = freshPcForPlan.videoUploadMode == "proxy_720p"
            )

            val proxyFailures = mutableListOf<ProxyConversionFailure>()
            var skippedOversizedCount = 0
            val nowTs = repository.nowUtcIso()
            for ((oversizedItem, oversizedCopy) in initialPlan.skippedOversized) {
                skippedOversizedCount++
                repository.dao.upsertProcessingStatus(
                    ProcessingStatusEntity(
                        mediaId = oversizedItem.id,
                        stage = "pc_upload",
                        state = "skipped_oversized",
                        producerVersion = "pc_companion_v2",
                        settingsDigest = freshPcForPlan.videoUploadMode,
                        inputKind = "original",
                        reason = "File '${oversizedCopy.displayName}' exceeds PC 2 GiB limit — switch video mode to 720p proxy",
                        updatedAt = nowTs
                    )
                )
            }

            // Even if 0 media items need upload, run 1 metadata/edits sync batch
            val batchQueue: List<List<Pair<MediaItemEntity, MediaCopyEntity>>> =
                if (initialPlan.batches.isEmpty()) listOf(emptyList()) else initialPlan.batches

            val totalBatchCount = batchQueue.size

            for ((batchIndex, batchItems) in batchQueue.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (android.os.SystemClock.elapsedRealtime() >= overallDeadlineMs) {
                    return SyncRunOutcome.Error(
                        "Sync paused after 30 minutes (upgraded $totalUpgradedAcrossBatches so far). Tap Sync Now to continue."
                    )
                }

                val now = repository.nowUtcIso()
                val activeOpenBatch = if (batchIndex == 0) reusableReceivingBatch else null
                val workingBatchId = if (activeOpenBatch != null) {
                    activeOpenBatch.batchId
                } else if (batchIndex == 0 && existingOpenBatch == null) {
                    probeBatchId
                } else {
                    "batch_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                }
                lastBatchId = workingBatchId

                val batchPrefix = if (totalBatchCount > 1) "Batch ${batchIndex + 1}/$totalBatchCount · " else ""
                onProgress(SyncProgressUpdate("${batchPrefix}Connecting securely to ${pc.pcName}...", 0f, 0f, 0, batchItems.size))

                val hsOutcome = if (workingBatchId == probeBatchId) {
                    HandshakeOutcome.Ready(probeInfo)
                } else {
                    performHandshake(client, baseUrl, deviceId, workingBatchId, pc)
                }
                if (hsOutcome is HandshakeOutcome.Failure) return hsOutcome.outcome
                val hsInfo = (hsOutcome as HandshakeOutcome.Ready).info

                val serverProtocol = hsInfo.serverProtocol
                val serverMaxFileBytes = hsInfo.serverMaxFileBytes
                var pcState = hsInfo.pcState
                var pcErrorMsg = hsInfo.pcErrorMsg
                val serverFileOffsets = hsInfo.fileOffsets.toMutableMap()

                if (serverProtocol >= 2) {
                    val refreshed = fetchServerBatchState(client, baseUrl, pc.sessionToken, workingBatchId, serverFileOffsets)
                    if (refreshed != null) {
                        pcState = refreshed.first
                        pcErrorMsg = refreshed.second ?: pcErrorMsg
                    }
                }

                // Handle terminal failed or already-acked server states cleanly (R10, R13, SYNC-NEW-L1)
                if (pcState == "failed" || pcState == "error") {
                    repository.dao.upsertSyncBatch(
                        SyncBatchEntity(
                            deviceId = deviceId,
                            pcId = pc.pcId,
                            batchId = workingBatchId,
                            createdAt = activeOpenBatch?.createdAt ?: now,
                            status = "failed",
                            totalItems = batchItems.size
                        )
                    )
                    return SyncRunOutcome.Error(
                        "Previous PC batch failed: ${pcErrorMsg ?: "Check PC Companion dashboard"}. Tap Sync Now to start a fresh batch."
                    )
                }
                if (pcState == "acked") {
                    repository.dao.upsertSyncBatch(
                        SyncBatchEntity(
                            deviceId = deviceId,
                            pcId = pc.pcId,
                            batchId = workingBatchId,
                            createdAt = activeOpenBatch?.createdAt ?: now,
                            status = "acked",
                            deltaSha256 = activeOpenBatch?.deltaSha256,
                            totalItems = batchItems.size
                        )
                    )
                    continue
                }

                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = workingBatchId,
                        createdAt = activeOpenBatch?.createdAt ?: now,
                        status = when (pcState) {
                            "ready" -> "ready"
                            "processing", "queued" -> "processing"
                            else -> "receiving"
                        },
                        totalItems = batchItems.size
                    )
                )

                val uploadedItemsInBatch = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
                val inputKindByHash = mutableMapOf<String, String>()
                val revokedDuringUploadHashes = mutableSetOf<String>()

                // 3. Stream-upload media chunks for this bounded batch
                if (pcState == "uploading") {
                    val totalInBatch = batchItems.size
                    for ((idx, pair) in batchItems.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val (item, copy) = pair
                        val livePcBeforeFile = repository.dao.getPairedPc(pc.pcId)
                        if (livePcBeforeFile == null) {
                            if (revokedDuringUploadHashes.isNotEmpty() || uploadedItemsInBatch.isNotEmpty()) {
                                val toWipe = (revokedDuringUploadHashes + uploadedItemsInBatch.map { it.first.fileHash.lowercase() }).distinct()
                                sendRevokeItems(client, baseUrl, pc.sessionToken, workingBatchId, toWipe)
                            }
                            return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
                        }

                        // Re-verify consent & album exclusion IMMEDIATELY before every single upload!
                        if (!isCopyStillAuthorizedForPc(pc.pcId, copy) ||
                            repository.dao.countEligibleCopiesForMedia(item.id) == 0
                        ) {
                            revokedDuringUploadHashes.add(item.fileHash.lowercase())
                            deleteCachedProxyFile(workingBatchId, item.fileHash)
                            continue
                        }

                        val existingServer = serverFileOffsets[item.fileHash.lowercase()]
                        val allowOriginalForItem = allowOriginalForHashes.any { it.equals(item.fileHash, ignoreCase = true) }
                        val wantOriginal = item.mediaType != "video" ||
                            livePcBeforeFile.videoUploadMode == "original" ||
                            allowOriginalForItem
                        val localUploadForItem = if (existingServer != null && existingServer.inputKind.isNullOrBlank()) {
                            repository.dao.getSyncUpload(deviceId, pc.pcId, workingBatchId, item.fileHash)
                        } else {
                            null
                        }
                        if (existingServer != null && existingServer.complete) {
                            val recordedKind = existingServer.inputKind
                                ?.takeIf { it == "original" || it == "proxy_720p" }
                                ?: localUploadForItem?.inputKind?.takeIf { it == "original" || it == "proxy_720p" }
                                ?: if (item.mediaType == "video") "proxy_720p" else "original"
                            val serverSatisfiesDesiredQuality = recordedKind == "original" || !wantOriginal
                            if (serverSatisfiesDesiredQuality) {
                                inputKindByHash[item.fileHash] = recordedKind
                                uploadedItemsInBatch.add(item to copy)
                                deleteCachedProxyFile(workingBatchId, item.fileHash)
                                onProgress(
                                    SyncProgressUpdate(
                                        phaseLabel = "${batchPrefix}Already uploaded ${idx + 1} of $totalInBatch",
                                        transferFraction = (idx + 1).toFloat() / totalInBatch.coerceAtLeast(1),
                                        processingFraction = 0f,
                                        completedItems = idx + 1,
                                        totalItems = totalInBatch
                                    )
                                )
                                continue
                            }
                        }

                        val useProxy = item.mediaType == "video" &&
                            livePcBeforeFile.videoUploadMode == "proxy_720p" &&
                            !allowOriginalForItem

                        onProgress(
                            SyncProgressUpdate(
                                phaseLabel = if (useProxy) {
                                    "${batchPrefix}Preparing 720p proxy ${idx + 1} of $totalInBatch..."
                                } else {
                                    "${batchPrefix}Streaming ${idx + 1} of $totalInBatch to ${pc.pcName}"
                                },
                                transferFraction = idx.toFloat() / totalInBatch.coerceAtLeast(1),
                                processingFraction = 0f,
                                completedItems = idx,
                                totalItems = totalInBatch
                            )
                        )

                        val uri = Uri.parse(copy.mobileUri)
                        var tempProxyFile: File? = null
                        var uploadCompletedOrAborted = false
                        try {
                            if (useProxy) {
                                tempProxyFile = getOrTranscode720pProxy(uri, workingBatchId, item.fileHash)
                                if (tempProxyFile == null) {
                                    // NEVER silently fall back to uploading the full original!
                                    repository.dao.upsertProcessingStatus(
                                        ProcessingStatusEntity(
                                            mediaId = item.id,
                                            stage = "pc_proxy_transcode",
                                            state = "failed",
                                            producerVersion = "media3_720p",
                                            settingsDigest = workingBatchId,
                                            inputKind = "proxy_720p",
                                            reason = "720p proxy conversion failed — choose Retry smaller transfer or Send original",
                                            updatedAt = repository.nowUtcIso()
                                        )
                                    )
                                    proxyFailures.add(
                                        ProxyConversionFailure(
                                            mediaId = item.id,
                                            fileHash = item.fileHash,
                                            displayName = copy.displayName,
                                            originalBytes = copy.sizeBytes,
                                            reason = "Could not create 720p proxy on device"
                                        )
                                    )
                                    continue
                                }
                            }

                            val actualInputKind = if (tempProxyFile != null) "proxy_720p" else "original"
                            val (totalBytes, payloadSha256) = if (tempProxyFile != null) {
                                computeStreamSizeAndSha256 { FileInputStream(tempProxyFile) }
                            } else {
                                computeStreamSizeAndSha256 { context.contentResolver.openInputStream(uri) }
                            } ?: return SyncRunOutcome.Error(
                                "Could not read '${copy.displayName}' for upload. Grant access or retry."
                            )

                            if (totalBytes <= 0L) {
                                return SyncRunOutcome.Error("File '${copy.displayName}' is empty or unreadable.")
                            }

                            // Enforce PC per-file size limit on the ACTUAL transfer payload (proxy if 720p mode, original otherwise)
                            if (totalBytes > serverMaxFileBytes) {
                                uploadCompletedOrAborted = true
                                skippedOversizedCount++
                                repository.dao.upsertProcessingStatus(
                                    ProcessingStatusEntity(
                                        mediaId = item.id,
                                        stage = "pc_upload",
                                        state = "skipped_oversized",
                                        producerVersion = "pc_companion_v2",
                                        settingsDigest = livePcBeforeFile.videoUploadMode,
                                        inputKind = actualInputKind,
                                        reason = if (actualInputKind == "proxy_720p") {
                                            "Even the 720p proxy exceeds PC ${serverMaxFileBytes / (1024 * 1024)} MiB per-file limit"
                                        } else {
                                            "Exceeds PC ${serverMaxFileBytes / (1024 * 1024)} MiB per-file limit — switch video mode to 720p proxy"
                                        },
                                        updatedAt = repository.nowUtcIso()
                                    )
                                )
                                continue
                            }

                            // Validate cached server partial upload matches THIS payload's size, sha256, and inputKind;
                            // otherwise cleanly restart from byte 0 so regenerated proxies never hit HTTP 422!
                            val recordedPartialKind = existingServer?.inputKind ?: localUploadForItem?.inputKind
                            val canResumeOffset = existingServer != null &&
                                existingServer.bytesReceived in 1L until totalBytes &&
                                (existingServer.totalBytes <= 0L || existingServer.totalBytes == totalBytes) &&
                                (existingServer.expectedSha256.isNullOrBlank() || existingServer.expectedSha256.equals(payloadSha256, ignoreCase = true)) &&
                                (recordedPartialKind.isNullOrBlank() || recordedPartialKind == actualInputKind)
                            val resumeOffset = if (canResumeOffset) existingServer!!.bytesReceived else 0L

                            val streamResult = streamFileInChunks(
                                client = client,
                                baseUrl = baseUrl,
                                sessionToken = pc.sessionToken,
                                deviceId = deviceId,
                                pcId = pc.pcId,
                                batchId = workingBatchId,
                                fileHash = item.fileHash,
                                payloadSha256 = payloadSha256,
                                totalBytes = totalBytes,
                                startOffset = resumeOffset,
                                inputKind = actualInputKind,
                                verifyAuthorizedBeforeChunk = {
                                    isCopyStillAuthorizedForPc(pc.pcId, copy) &&
                                        repository.dao.countEligibleCopiesForMedia(item.id) > 0
                                },
                                openStream = {
                                    if (tempProxyFile != null) FileInputStream(tempProxyFile)
                                    else context.contentResolver.openInputStream(uri)
                                }
                            )
                            if (!streamResult.isSuccess) {
                                val err = streamResult.exceptionOrNull()
                                if (err is TransferRevokedException) {
                                    uploadCompletedOrAborted = true
                                    revokedDuringUploadHashes.add(item.fileHash.lowercase())
                                    sendRevokeItems(client, baseUrl, pc.sessionToken, workingBatchId, listOf(item.fileHash.lowercase()))
                                    if (repository.dao.getPairedPc(pc.pcId) == null) {
                                        return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
                                    }
                                    continue
                                }
                                // Keep tempProxyFile cached on transient network failure so resume is byte-identical!
                                return SyncRunOutcome.Error(
                                    err?.localizedMessage ?: "Upload interrupted for ${copy.displayName}"
                                )
                            }
                            uploadCompletedOrAborted = true
                            uploadedItemsInBatch.add(item to copy)
                            inputKindByHash[item.fileHash] = actualInputKind
                        } finally {
                            if (uploadCompletedOrAborted) {
                                tempProxyFile?.delete()
                            }
                        }
                    }

                    // 4. RECOMPUTE fresh authorization IMMEDIATELY before sending edits & triggering PC processing!
                    val freshPc = repository.dao.getPairedPc(pc.pcId)
                    if (freshPc == null) {
                        val toWipe = (revokedDuringUploadHashes + uploadedItemsInBatch.map { it.first.fileHash.lowercase() }).distinct()
                        if (toWipe.isNotEmpty()) {
                            sendRevokeItems(client, baseUrl, pc.sessionToken, workingBatchId, toWipe)
                        }
                        return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
                    }
                    val freshScope = try {
                        buildAuthorizedScope(freshPc, availableModels)
                    } catch (e: IllegalArgumentException) {
                        return SyncRunOutcome.Error(e.localizedMessage ?: "Album sync selection is corrupted.")
                    }

                    // Identify any files uploaded earlier in this batch that were excluded mid-upload
                    val allBatchUploadedHashes = (uploadedItemsInBatch.map { it.first.fileHash } +
                        serverFileOffsets.keys + revokedDuringUploadHashes).map { it.lowercase() }.distinct()
                    val freshAuthLower = freshScope.authorizedFileHashes.map { it.lowercase() }.toSet()
                    val revokedHashes = allBatchUploadedHashes.filter { it !in freshAuthLower }
                    if (revokedHashes.isNotEmpty()) {
                        sendRevokeItems(client, baseUrl, pc.sessionToken, workingBatchId, revokedHashes)
                    }
                    val stillAuthorizedUploaded = uploadedItemsInBatch.filter { (item, _) ->
                        item.fileHash.lowercase() in freshAuthLower
                    }

                    // Upload people/note/face-correction edits in bounded pages so huge note libraries
                    // NEVER exceed the PC Companion's 4 MiB JSON body cap!
                    val editPages = buildEditPages(workingBatchId, freshScope)
                    var editsPreUploaded = false
                    if (editPages.isNotEmpty() && serverProtocol >= 2) {
                        onProgress(
                            SyncProgressUpdate(
                                phaseLabel = "${batchPrefix}Sending verified edits (${editPages.size} page${if (editPages.size == 1) "" else "s"})...",
                                transferFraction = 1f,
                                processingFraction = 0.03f,
                                completedItems = batchItems.size,
                                totalItems = batchItems.size
                            )
                        )
                        for (page in editPages) {
                            currentCoroutineContext().ensureActive()
                            if (repository.dao.getPairedPc(pc.pcId) == null) {
                                return SyncRunOutcome.Error("PC pairing was removed; sync stopped immediately.")
                            }
                            val editsReq = Request.Builder()
                                .url("$baseUrl/sync/upload-edits")
                                .header("Authorization", "Bearer ${pc.sessionToken}")
                                .post(page.toString().toRequestBody(JSON_MEDIA_TYPE))
                                .build()
                            executeCancellable(client, editsReq).use { resp ->
                                if (resp.code == 404) {
                                    editsPreUploaded = false
                                    return@use
                                }
                                if (!resp.isSuccessful) {
                                    val errBody = resp.body?.string().orEmpty()
                                    return SyncRunOutcome.Error("PC edit upload failed (HTTP ${resp.code}): $errBody")
                                }
                                editsPreUploaded = true
                            }
                            if (!editsPreUploaded) break
                        }
                    }

                    onProgress(
                        SyncProgressUpdate(
                            phaseLabel = "${batchPrefix}Sending freshly verified updates & starting PC AI...",
                            transferFraction = 1f,
                            processingFraction = 0.05f,
                            completedItems = batchItems.size,
                            totalItems = batchItems.size
                        )
                    )
                    val triggerPayload = buildTriggerUpgradePayload(
                        batchId = workingBatchId,
                        pc = freshPc,
                        scope = freshScope,
                        mediaItemsOverride = stillAuthorizedUploaded,
                        inputKindByHash = inputKindByHash,
                        revokedFileHashes = revokedHashes,
                        editsPreUploaded = editsPreUploaded
                    )
                    val triggerReq = Request.Builder()
                        .url("$baseUrl/sync/trigger-upgrade")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .post(triggerPayload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    executeCancellable(client, triggerReq).use { resp ->
                        if (!resp.isSuccessful) {
                            val errBody = resp.body?.string().orEmpty()
                            return SyncRunOutcome.Error("PC upgrade trigger failed (HTTP ${resp.code}): $errBody")
                        }
                    }
                    pcState = "queued"
                }

                // 5-8. Poll, download verified delta, commit atomically, and ACK cleanup
                val batchErr = pollCommitAndAckBatch(
                    client = client,
                    baseUrl = baseUrl,
                    deviceId = deviceId,
                    pc = pc,
                    batchId = workingBatchId,
                    batchCreatedAt = activeOpenBatch?.createdAt ?: now,
                    batchItemCount = batchItems.size,
                    initialPollState = pcState,
                    serverProtocol = serverProtocol,
                    batchPrefix = batchPrefix,
                    overallDeadlineMs = overallDeadlineMs,
                    onProgress = onProgress
                ) { commitResult ->
                    totalUpgradedAcrossBatches += commitResult.upgradedCount
                    totalPartialAcrossBatches += commitResult.partialCount
                    totalIncompleteAcrossBatches += commitResult.incompleteCount
                }
                if (batchErr != null) return batchErr
            }

            // Targeted column update guarded by sessionToken so concurrent privacy settings changes
            // or a forgotten PC row can NEVER be overwritten or resurrected!
            repository.updatePairedPcSyncStatsIfUnchanged(
                pcId = pc.pcId,
                sessionToken = pc.sessionToken,
                hostHint = targetHost,
                lastSyncUtc = repository.nowUtcIso(),
                lastSyncedCount = totalUpgradedAcrossBatches
            )

            val details = buildList {
                if (totalUpgradedAcrossBatches > 0) add("Upgraded $totalUpgradedAcrossBatches to PC HD")
                if (totalPartialAcrossBatches > 0) add("$totalPartialAcrossBatches partial (will auto-retry missing AI stages)")
                if (totalIncompleteAcrossBatches > 0) add("$totalIncompleteAcrossBatches waiting for PC AI engines")
                if (proxyFailures.isNotEmpty()) add("${proxyFailures.size} video(s) need 720p retry or Send original")
                if (skippedOversizedCount > 0) add("$skippedOversizedCount oversized file(s) skipped (>2 GiB)")
            }
            val summaryMsg = if (details.isEmpty()) {
                "Everything is already up to date with ${pc.pcName}"
            } else {
                details.joinToString(" · ")
            }
            return SyncRunOutcome.Success(
                batchId = lastBatchId,
                committedCount = totalUpgradedAcrossBatches,
                message = summaryMsg,
                proxyFailures = proxyFailures,
                skippedOversizedCount = skippedOversizedCount
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (pinErr: CertificatePinMismatchException) {
            repository.dao.getPairedPc(pc.pcId)?.let { live ->
                if (live.sessionToken == pc.sessionToken) {
                    repository.savePairedPc(live.copy(certMismatchBlocked = true))
                }
            }
            return SyncRunOutcome.CertificateMismatch(pinErr.expectedSha256, pinErr.actualSha256)
        } catch (e: Exception) {
            val cause = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CertificatePinMismatchException }
                as? CertificatePinMismatchException
            return if (cause != null) {
                repository.dao.getPairedPc(pc.pcId)?.let { live ->
                    if (live.sessionToken == pc.sessionToken) {
                        repository.savePairedPc(live.copy(certMismatchBlocked = true))
                    }
                }
                SyncRunOutcome.CertificateMismatch(cause.expectedSha256, cause.actualSha256)
            } else {
                SyncRunOutcome.Error("Sync paused: ${e.localizedMessage ?: "PC unreachable on local Wi-Fi"}")
            }
        }
    }

    private data class HandshakeInfo(
        val serverProtocol: Int,
        val serverMaxFileBytes: Long,
        val pcState: String,
        val pcErrorMsg: String?,
        val fileOffsets: Map<String, ServerUploadStatus>,
        val availableModels: Map<String, Boolean>?
    )

    private sealed interface HandshakeOutcome {
        data class Ready(val info: HandshakeInfo) : HandshakeOutcome
        data class Failure(val outcome: SyncRunOutcome) : HandshakeOutcome
    }

    private suspend fun performHandshake(
        client: OkHttpClient,
        baseUrl: String,
        deviceId: String,
        batchId: String,
        pc: PairedPcEntity
    ): HandshakeOutcome {
        val handshakeBody = JSONObject().apply {
            put("device_id", deviceId)
            put("batch_id", batchId)
            put("protocol_version", PROTOCOL_VERSION)
            put("schema_version", SCHEMA_VERSION)
            put("embedding_profile", EMBEDDING_PROFILE)
            put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
            put("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION)
            put("video_upload_mode", pc.videoUploadMode)
        }.toString()

        val handshakeReq = Request.Builder()
            .url("$baseUrl/sync/handshake")
            .header("Authorization", "Bearer ${pc.sessionToken}")
            .post(handshakeBody.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val handshakeJson: JSONObject = executeCancellable(client, handshakeReq).use { resp ->
            if (!resp.isSuccessful) {
                return HandshakeOutcome.Failure(
                    SyncRunOutcome.Error("PC handshake rejected (HTTP ${resp.code}). Check pairing token.")
                )
            }
            JSONObject(resp.body?.string() ?: "{}")
        }

        val serverProtocol = handshakeJson.optInt("protocol_version", 1)
        val serverSchema = handshakeJson.optInt("schema_version", 1)
        val serverProfile = handshakeJson.optString("embedding_profile", EMBEDDING_PROFILE)
        val serverEmbedModel = handshakeJson.optString("embedding_model", "").takeIf { it.isNotBlank() }
        val serverEmbedRev = handshakeJson.optString("embedding_revision", "").takeIf { it.isNotBlank() }
        val serverMaxFileBytes = handshakeJson.optLong("max_file_bytes", DEFAULT_MAX_FILE_BYTES).coerceAtLeast(1L)

        if (serverProtocol !in MIN_COMPAT_PROTOCOL..MAX_COMPAT_PROTOCOL) {
            return HandshakeOutcome.Failure(
                SyncRunOutcome.IncompatibleVersion(
                    "PC Helper protocol v$serverProtocol is incompatible with this app (supports v$MIN_COMPAT_PROTOCOL–v$MAX_COMPAT_PROTOCOL). Please update the PC Helper."
                )
            )
        }
        if (serverSchema > SCHEMA_VERSION) {
            return HandshakeOutcome.Failure(
                SyncRunOutcome.IncompatibleVersion(
                    "PC Helper schema v$serverSchema is newer than this Android app (v$SCHEMA_VERSION). Please update the Android app."
                )
            )
        }
        if (serverProfile.isNotBlank() && serverProfile !in SUPPORTED_EMBEDDING_PROFILES) {
            return HandshakeOutcome.Failure(
                SyncRunOutcome.IncompatibleVersion(
                    "PC embedding profile '$serverProfile' does not match this app's profile ($EMBEDDING_PROFILE)."
                )
            )
        }
        if (serverEmbedModel != null && serverEmbedRev != null &&
            !EmbeddingGemmaEngine.isCompatibleModel(serverEmbedModel, serverEmbedRev)
        ) {
            return HandshakeOutcome.Failure(
                SyncRunOutcome.IncompatibleVersion(
                    "PC embedding model ($serverEmbedModel@$serverEmbedRev) is incompatible with Android's EmbeddingGemma 2 revision."
                )
            )
        }

        val offsets = mutableMapOf<String, ServerUploadStatus>()
        parseFileOffsetsInto(handshakeJson.optJSONObject("file_offsets"), offsets)
        val availMap = parseAvailableModels(handshakeJson.opt("available_models"))

        return HandshakeOutcome.Ready(
            HandshakeInfo(
                serverProtocol = serverProtocol,
                serverMaxFileBytes = serverMaxFileBytes,
                pcState = handshakeJson.optString("state", "uploading"),
                pcErrorMsg = handshakeJson.optString("error", "").takeIf { it.isNotBlank() },
                fileOffsets = offsets,
                availableModels = availMap
            )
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
                val m = mutableMapOf(
                    "embeddings" to false,
                    "ocr" to false,
                    "speech" to false
                )
                for (i in 0 until raw.length()) {
                    val entry = raw.optString(i, "").trim().lowercase(Locale.US)
                    if (entry.isBlank()) continue
                    if ("embeddinggemma" in entry || "embedding" in entry) {
                        m["embeddings"] = true
                    }
                    if ("paddleocr" in entry || "ocr" in entry) {
                        m["ocr"] = true
                    }
                    if ("whisper" in entry || "speech" in entry) {
                        m["speech"] = true
                    }
                }
                m
            }
            else -> null
        }
    }

    private suspend fun fetchServerBatchState(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        outOffsets: MutableMap<String, ServerUploadStatus>
    ): Pair<String, String?>? {
        return try {
            val stateReq = Request.Builder()
                .url("$baseUrl/sync/batch-state?batch_id=${Uri.encode(batchId)}")
                .header("Authorization", "Bearer $sessionToken")
                .get()
                .build()
            executeCancellable(client, stateReq).use { resp ->
                if (!resp.isSuccessful) return null
                val stJson = JSONObject(resp.body?.string() ?: "{}")
                val st = stJson.optString("state", "uploading")
                val err = stJson.optString("error", "").takeIf { it.isNotBlank() }
                parseFileOffsetsInto(stJson.optJSONObject("files"), outOffsets)
                st to err
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun sendRevokeItems(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        fileHashes: List<String>
    ) {
        if (fileHashes.isEmpty()) return
        try {
            val body = JSONObject().apply {
                put("batch_id", batchId)
                put("file_hashes", JSONArray(fileHashes.distinct()))
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/sync/revoke-items")
                .header("Authorization", "Bearer $sessionToken")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            executeCancellable(client, req).use { _ -> }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
        }
    }

    private suspend fun pollCommitAndAckBatch(
        client: OkHttpClient,
        baseUrl: String,
        deviceId: String,
        pc: PairedPcEntity,
        batchId: String,
        batchCreatedAt: String,
        batchItemCount: Int,
        initialPollState: String,
        serverProtocol: Int,
        batchPrefix: String,
        overallDeadlineMs: Long,
        onProgress: (SyncProgressUpdate) -> Unit,
        onCommitted: (DeltaCommitResult) -> Unit
    ): SyncRunOutcome.Error? {
        repository.dao.upsertSyncBatch(
            SyncBatchEntity(
                deviceId = deviceId,
                pcId = pc.pcId,
                batchId = batchId,
                createdAt = batchCreatedAt,
                status = if (initialPollState == "ready") "ready" else "processing",
                totalItems = batchItemCount,
                transferredItems = batchItemCount
            )
        )

        var pollState = initialPollState
        var consecutivePollErrors = 0
        var pollStep = 0
        val pollDeadlineMs = minOf(overallDeadlineMs, android.os.SystemClock.elapsedRealtime() + 15L * 60_000L)

        while (pollState !in setOf("ready", "failed", "error", "acked")) {
            currentCoroutineContext().ensureActive()
            if (android.os.SystemClock.elapsedRealtime() >= pollDeadlineMs) {
                return SyncRunOutcome.Error(
                    "${pc.pcName} is still processing this batch in the background. Tap Sync Now later to collect results."
                )
            }
            val statusReq = Request.Builder()
                .url("$baseUrl/sync/status?batch_id=${Uri.encode(batchId)}")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .get()
                .build()

            val statusOutcome = try {
                executeCancellable(client, statusReq).use { resp ->
                    if (resp.code == 404 && serverProtocol == 1) {
                        "ready" to 1.0f
                    } else if (resp.code == 404) {
                        repository.dao.upsertSyncBatch(
                            SyncBatchEntity(
                                deviceId = deviceId,
                                pcId = pc.pcId,
                                batchId = batchId,
                                createdAt = batchCreatedAt,
                                status = "acked",
                                totalItems = batchItemCount
                            )
                        )
                        "acked" to 1.0f
                    } else if (!resp.isSuccessful) {
                        throw IllegalStateException("HTTP ${resp.code}")
                    } else {
                        val stJson = JSONObject(resp.body?.string() ?: "{}")
                        val st = stJson.optString("state", "processing")
                        val errMsg = stJson.optString("error", "").takeIf { it.isNotBlank() }
                        if (st == "failed" || st == "error") {
                            repository.dao.upsertSyncBatch(
                                SyncBatchEntity(
                                    deviceId = deviceId,
                                    pcId = pc.pcId,
                                    batchId = batchId,
                                    createdAt = batchCreatedAt,
                                    status = "failed",
                                    totalItems = batchItemCount
                                )
                            )
                            return SyncRunOutcome.Error(
                                "PC processing failed: ${errMsg ?: "Check PC Companion dashboard for details."}"
                            )
                        }
                        val prog = stJson.optDouble("progress", 0.5).toFloat().coerceIn(0f, 1f)
                        val activeMember = stJson.optString("active_member", "").takeIf { it.isNotBlank() }
                        val queueLabel = if (st == "queued" && activeMember != null) {
                            "${batchPrefix}Queued on ${pc.pcName} (busy with $activeMember)..."
                        } else {
                            "${batchPrefix}PC upgrading photos & videos (${(prog * 100).toInt()}%)..."
                        }
                        onProgress(SyncProgressUpdate(queueLabel, 1f, prog, batchItemCount, batchItemCount))
                        st to prog
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: CertificatePinMismatchException) {
                throw e
            } catch (e: Exception) {
                consecutivePollErrors++
                if (consecutivePollErrors >= 5) {
                    return SyncRunOutcome.Error(
                        "Lost connection to ${pc.pcName} while waiting for AI processing (${e.localizedMessage}). Tap Sync Now to resume."
                    )
                }
                delay(2000L)
                continue
            }

            consecutivePollErrors = 0
            pollState = statusOutcome.first
            if (pollState == "ready" || pollState == "acked") break
            pollStep++
            val backoffMs = if (pollStep < 10) 1000L else 2500L
            delay(backoffMs)
        }

        if (pollState == "acked") {
            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    pcId = pc.pcId,
                    batchId = batchId,
                    createdAt = batchCreatedAt,
                    status = "acked",
                    totalItems = batchItemCount
                )
            )
            return null
        }

        // Pull signed delta JSON & strictly verify required X-Delta-Sha256 digest
        onProgress(SyncProgressUpdate("${batchPrefix}Downloading PC HD results...", 1f, 0.92f, batchItemCount, batchItemCount))
        val pullReq = Request.Builder()
            .url("$baseUrl/sync/pull-delta?batch_id=${Uri.encode(batchId)}")
            .header("Authorization", "Bearer ${pc.sessionToken}")
            .get()
            .build()

        val (deltaRawBytes, deltaDigest) = executeCancellable(client, pullReq).use { resp ->
            if (!resp.isSuccessful) {
                return SyncRunOutcome.Error("Failed to download PC results (HTTP ${resp.code}).")
            }
            val expectedSha = resp.header("X-Delta-Sha256")?.trim()?.lowercase().orEmpty()
            val rawBytes = resp.body?.bytes() ?: ByteArray(0)
            val actualSha = sha256Hex(rawBytes)
            if (expectedSha.isBlank() || !isValidSha256Hex(expectedSha)) {
                return SyncRunOutcome.Error("PC delta missing valid integrity header (X-Delta-Sha256). Aborted safely.")
            }
            if (expectedSha != actualSha) {
                return SyncRunOutcome.Error("Delta checksum mismatch! Commit aborted safely.")
            }
            rawBytes to actualSha
        }

        if (repository.dao.getPairedPc(pc.pcId) == null) {
            return SyncRunOutcome.Error("Sync stopped: ${pc.pcName} was removed before results could be saved.")
        }

        val deltaJson = JSONObject(String(deltaRawBytes, Charsets.UTF_8))
        val commitResult = commitDeltaAtomically(
            batchId = batchId,
            deviceId = deviceId,
            pcId = pc.pcId,
            deltaDigest = deltaDigest,
            deltaJson = deltaJson
        )
        onCommitted(commitResult)

        // Send repeatable ACK and check HTTP status before marking acked
        onProgress(SyncProgressUpdate("${batchPrefix}Confirming cleanup on ${pc.pcName}...", 1f, 1f, batchItemCount, batchItemCount))
        when (sendBatchAck(client, baseUrl, pc.sessionToken, batchId, deltaDigest)) {
            AckResult.Confirmed, AckResult.ExpiredOrUnknown -> {
                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = batchId,
                        createdAt = batchCreatedAt,
                        status = "acked",
                        deltaSha256 = deltaDigest,
                        totalItems = commitResult.totalProcessed,
                        transferredItems = commitResult.totalProcessed,
                        processedItems = commitResult.upgradedCount
                    )
                )
            }
            AckResult.PendingRetry -> Unit // stays 'committed' and will be retried on next sync
        }
        return null
    }

    private fun parseFileOffsetsInto(obj: JSONObject?, out: MutableMap<String, ServerUploadStatus>) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = obj.optJSONObject(k) ?: continue
            val received = entry.optLong("bytes_received", 0L).coerceAtLeast(0L)
            val complete = entry.optBoolean("complete", false)
            val inputKind = entry.optString("input_kind", "").takeIf { it == "original" || it == "proxy_720p" }
            val totalBytes = entry.optLong("total_bytes", 0L).coerceAtLeast(0L)
            val expectedSha = entry.optString("expected_sha256", "").trim().lowercase().takeIf { it.isNotBlank() }
            out[k.lowercase()] = ServerUploadStatus(
                bytesReceived = received,
                complete = complete,
                inputKind = inputKind,
                totalBytes = totalBytes,
                expectedSha256 = expectedSha
            )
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
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            total to hex
        }
    }

    internal suspend fun streamFileInChunks(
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
        inputKind: String = "original",
        verifyAuthorizedBeforeChunk: suspend () -> Boolean = { true },
        openStream: () -> InputStream?
    ): Result<Unit> {
        val stream = openStream()
            ?: return Result.failure(IllegalStateException("Could not open media stream for upload."))
        return stream.use { input ->
            var toSkip = startOffset
            while (toSkip > 0L) {
                val skipped = input.skip(toSkip)
                if (skipped <= 0L) {
                    val b = input.read()
                    if (b == -1) break
                    toSkip -= 1L
                } else {
                    toSkip -= skipped
                }
            }

            val buffer = ByteArray(CHUNK_SIZE_BYTES)
            var offset = startOffset
            while (offset < totalBytes) {
                // Re-check coroutine cancellation & live album/pairing authorization BEFORE EVERY CHUNK!
                currentCoroutineContext().ensureActive()
                if (!verifyAuthorizedBeforeChunk()) {
                    return Result.failure(TransferRevokedException("Access revoked mid-transfer for $fileHash"))
                }

                var filled = 0
                while (filled < buffer.size && offset + filled < totalBytes) {
                    val r = input.read(buffer, filled, buffer.size - filled)
                    if (r == -1) break
                    filled += r
                }
                if (filled <= 0) break

                val chunkBytes = if (filled == buffer.size) buffer else buffer.copyOf(filled)
                val uploadReq = Request.Builder()
                    .url("$baseUrl/sync/upload-drafts")
                    .header("Authorization", "Bearer $sessionToken")
                    .header("X-Batch-Id", batchId)
                    .header("X-File-Hash", fileHash)
                    .header("X-Byte-Offset", offset.toString())
                    .header("X-Total-Bytes", totalBytes.toString())
                    .header("X-Payload-Sha256", payloadSha256)
                    .header("X-Input-Kind", inputKind)
                    .post(chunkBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()

                executeCancellable(client, uploadReq).use { resp ->
                    if (!resp.isSuccessful) {
                        val errMsg = resp.body?.string().orEmpty()
                        return Result.failure(IllegalStateException("Upload failed (HTTP ${resp.code}): $errMsg"))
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

    private fun proxyCacheFileFor(batchId: String, fileHash: String): File {
        val dir = File(context.cacheDir, "sync_proxies").apply { mkdirs() }
        val safeBatch = batchId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
        val safeHash = fileHash.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
        return File(dir, "proxy_${safeBatch}_${safeHash}.mp4")
    }

    private fun deleteCachedProxyFile(batchId: String, fileHash: String) {
        try {
            proxyCacheFileFor(batchId, fileHash).delete()
        } catch (_: Exception) {
        }
    }

    private fun cleanupStaleProxyFiles() {
        try {
            val dir = File(context.cacheDir, "sync_proxies")
            if (!dir.exists()) return
            val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
        } catch (_: Exception) {
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun getOrTranscode720pProxy(sourceUri: Uri, batchId: String, fileHash: String): File? {
        val outFile = proxyCacheFileFor(batchId, fileHash)
        if (outFile.exists() && outFile.length() > 0L) {
            return outFile
        }
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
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

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException
                            ) {
                                if (cont.isActive) cont.resume(false)
                            }
                        })
                        .build()
                    cont.invokeOnCancellation { transformer.cancel() }
                    transformer.start(editedItem, tmpFile.absolutePath)
                }
            }
            if (ok && tmpFile.exists() && tmpFile.length() > 0L && tmpFile.renameTo(outFile)) {
                outFile
            } else {
                tmpFile.delete()
                outFile.delete()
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

    internal suspend fun sendBatchAck(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        deltaDigest: String
    ): AckResult {
        return try {
            val ackReq = Request.Builder()
                .url("$baseUrl/sync/ack")
                .header("Authorization", "Bearer $sessionToken")
                .post(
                    JSONObject().apply {
                        put("batch_id", batchId)
                        put("delta_sha256", deltaDigest)
                    }.toString().toRequestBody(JSON_MEDIA_TYPE)
                )
                .build()
            executeCancellable(client, ackReq).use { resp ->
                if (resp.code == 404 || resp.code == 410) {
                    // PC already reaped/expired the temporary batch — unblock future syncs cleanly
                    return AckResult.ExpiredOrUnknown
                }
                if (!resp.isSuccessful) return AckResult.PendingRetry
                val bodyStr = resp.body?.string().orEmpty()
                if (bodyStr.isBlank()) return AckResult.Confirmed
                val json = runCatching { JSONObject(bodyStr) }.getOrNull() ?: return AckResult.Confirmed
                // Only confirm cleanup when PC actually verified the temporary batch directory is gone!
                if (json.optBoolean("cleaned", true) && !json.optBoolean("cleanup_pending", false)) {
                    AckResult.Confirmed
                } else {
                    AckResult.PendingRetry
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            AckResult.PendingRetry
        }
    }

    /**
     * Atomically commits PC delta results inside ONE Room transaction:
     * - Re-verifies album eligibility immediately before commit
     * - Strictly validates `embedding_model` + `embedding_revision` before storing any vector (rejects mismatched models!)
     * - Replaces ONLY `utterance` segments (NEVER wiping `keyframe` segments or their cascaded faces!)
     * - Tracks per-stage `ProcessingStatusEntity` (`pc_embedding`, `pc_ocr`, `pc_speech`, `pc_hd_upgrade`)
     * - Promotes `indexTier = "pc_hd"` ONLY when ALL required stages succeeded; saves partial results as `"pc_partial"`
     *   so failed/missing stages are automatically retried once fixed!
     */
    internal suspend fun commitDeltaAtomically(
        batchId: String,
        deviceId: String,
        deltaDigest: String,
        deltaJson: JSONObject,
        pcId: String = ""
    ): DeltaCommitResult {
        val now = repository.nowUtcIso()
        var upgradedCount = 0
        var partialCount = 0
        var incompleteCount = 0
        var totalProcessed = 0

        repository.database.withTransaction {
            val livePcRecord = if (pcId.isNotBlank()) repository.dao.getPairedPc(pcId) else null
            val items = deltaJson.optJSONArray("items") ?: JSONArray()
            val cappedCount = items.length().coerceAtMost(5000)
            for (i in 0 until cappedCount) {
                val obj = items.optJSONObject(i) ?: continue
                val fileHash = obj.optString("file_hash", "")
                if (fileHash.isBlank()) continue
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue

                // Pre-commit privacy check: never commit searchable data for newly excluded or unselected albums
                if (repository.dao.countEligibleCopiesForMedia(existing.id) == 0) continue
                if (livePcRecord != null) {
                    val liveCopies = repository.dao.getCopiesForMedia(existing.id)
                        .filter { it.accessible && it.copyRemovalState == "active" }
                    val anyStillAuthorizedForPc = liveCopies.any { isCopyStillAuthorizedForPc(pcId, it) }
                    if (!anyStillAuthorizedForPc) continue
                }
                totalProcessed++

                val itemInputKind = obj.optString("input_kind", "original").ifBlank { "original" }
                val caption = obj.optString("caption", "").takeIf { it.isNotBlank() }
                val ocrText = obj.optString("ocr_text", "").takeIf { it.isNotBlank() }
                val visualLabels = obj.optString("visual_labels", "").takeIf { it.isNotBlank() }
                val placeName = obj.optString("place_name", "").takeIf { it.isNotBlank() }
                val moodTags = obj.optString("mood_tags", "").takeIf { it.isNotBlank() }
                val transcriptStatus = obj.optString("transcript_status", "").takeIf { it.isNotBlank() }
                val utterancesArr = obj.optJSONArray("utterances") ?: obj.optJSONArray("transcript_segments")
                val vecArr = obj.optJSONArray("embedding_vector")
                val vecB64 = obj.optString("embedding_b64", "").takeIf { it.isNotBlank() }
                val stagesObj = obj.optJSONObject("stages")
                val errorsArr = obj.optJSONArray("errors")

                val errorSummary = buildList {
                    if (errorsArr != null) {
                        for (eIdx in 0 until errorsArr.length()) {
                            val msg = errorsArr.optString(eIdx).trim()
                            if (msg.isNotBlank()) add(msg)
                        }
                    }
                }.joinToString("; ").takeIf { it.isNotBlank() }

                var hasFailedOrMissingStage = false
                if (stagesObj != null) {
                    val stageKeys = stagesObj.keys()
                    while (stageKeys.hasNext()) {
                        val stageName = stageKeys.next()
                        val stVal = stagesObj.optString(stageName, "skipped")
                        if (stVal in setOf("failed", "missing_engine", "skipped_missing_engine", "retry_needed")) {
                            hasFailedOrMissingStage = true
                        }
                        val producer = when (stageName) {
                            "embedding", "embeddings" -> "${EmbeddingGemmaEngine.MODEL_ID}@${EmbeddingGemmaEngine.MODEL_REVISION}"
                            "speech" -> obj.optString("speech_model", "pc_companion_v2").ifBlank { "pc_companion_v2" }
                            else -> "pc_companion_v2"
                        }
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = existing.id,
                                stage = "pc_$stageName",
                                state = stVal,
                                producerVersion = producer,
                                settingsDigest = batchId,
                                inputKind = itemInputKind,
                                reason = if (stVal == "failed" || stVal == "missing_engine") errorSummary else null,
                                updatedAt = now
                            )
                        )
                    }
                }

                var producedRealOutput = false
                var embeddingAccepted = false
                var embeddingRejected = false

                // Strictly verify model_id + model_revision + dims + finite non-zero norm BEFORE accepting vector! (SYNC-M9/SYNC-NEW-M4)
                val declaredDims = obj.optInt("embedding_dims", 0)
                val decodedFloats: FloatArray? = runCatching {
                    when {
                        vecArr != null && vecArr.length() in 1..1024 ->
                            FloatArray(vecArr.length()) { idx ->
                                val d = vecArr.optDouble(idx, Double.NaN)
                                if (!d.isFinite()) throw IllegalArgumentException("Non-finite float at $idx")
                                d.toFloat()
                            }
                        vecB64 != null ->
                            EmbeddingGemmaEngine.base64ToFloatArray(vecB64)
                                ?.takeIf { it.size in 1..1024 }
                        else -> null
                    }
                }.getOrNull()
                if (decodedFloats != null && decodedFloats.isNotEmpty()) {
                    val vecModel = obj.optString("embedding_model", "")
                    val vecRevision = obj.optString("embedding_revision", "")
                    val dimsMatchDeclared = declaredDims <= 0 || declaredDims == decodedFloats.size
                    val validDims = decodedFloats.size in setOf(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS, EmbeddingGemmaEngine.FULL_DIMS)
                    val allFinite = decodedFloats.all { it.isFinite() }
                    val nonZero = decodedFloats.any { kotlin.math.abs(it) > 1e-6f }

                    if (EmbeddingGemmaEngine.isCompatibleModel(vecModel, vecRevision) && validDims && dimsMatchDeclared && allFinite && nonZero) {
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = existing.id,
                                segmentId = null,
                                modality = if (existing.mediaType == "video") "text" else "image",
                                modelId = vecModel,
                                modelRevision = vecRevision,
                                dims = decodedFloats.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(decodedFloats),
                                updatedAt = now
                            )
                        )
                        producedRealOutput = true
                        embeddingAccepted = true
                    } else {
                        embeddingRejected = true
                        hasFailedOrMissingStage = true
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = existing.id,
                                stage = "pc_embedding",
                                state = "failed",
                                producerVersion = "$vecModel@$vecRevision",
                                settingsDigest = batchId,
                                inputKind = itemInputKind,
                                reason = "Rejected incompatible embedding ($vecModel@$vecRevision, dims=${decodedFloats.size})",
                                updatedAt = now
                            )
                        )
                    }
                }

                // Replace ONLY machine utterance segments (`source = 'machine'`) — NEVER delete keyframe segments,
                // manually authored captions (`source = 'manual'`), or pre-v4 legacy captions (`source = 'legacy_unknown'`)!
                // On a successful speech run (including confirmed silent videos with empty `utterances: []`),
                // clear stale prior machine utterances cleanly, and import ALL returned segments in 500-row pages
                // (never truncating after 2,000 segments!).
                val speechStageVal = stagesObj?.optString("speech", "").orEmpty()
                val speechSucceeded = speechStageVal == "done"
                val transcriptTruncated = obj.optBoolean("transcript_truncated", false)
                val expectedTranscriptCount = if (obj.has("transcript_total_count")) obj.optInt("transcript_total_count", -1) else -1
                var transcriptIncomplete = transcriptTruncated

                val shouldReplaceMachineUtterances = speechSucceeded || (utterancesArr != null && utterancesArr.length() > 0)
                if (shouldReplaceMachineUtterances) {
                    if (expectedTranscriptCount >= 0 && (utterancesArr == null || utterancesArr.length() < expectedTranscriptCount)) {
                        transcriptIncomplete = true
                    }
                    if (!transcriptIncomplete) {
                        repository.dao.deleteMachineUtterancesForMedia(existing.id)
                        if (utterancesArr != null && utterancesArr.length() > 0) {
                            val toInsert = ArrayList<VideoSegmentEntity>(utterancesArr.length())
                            for (u in 0 until utterancesArr.length()) {
                                val uObj = utterancesArr.optJSONObject(u) ?: continue
                                val transcript = uObj.optString("transcript", uObj.optString("text", "")).trim()
                                if (transcript.isNotBlank()) {
                                    toInsert.add(
                                        VideoSegmentEntity(
                                            mediaId = existing.id,
                                            segmentType = "utterance",
                                            startSec = uObj.optDouble("start_sec", 0.0),
                                            endSec = uObj.optDouble("end_sec", 1.0),
                                            transcript = transcript,
                                            source = "machine"
                                        )
                                    )
                                }
                            }
                            if (toInsert.isNotEmpty()) {
                                toInsert.chunked(500).forEach { chunk ->
                                    repository.dao.insertVideoSegments(chunk)
                                }
                                producedRealOutput = true
                            }
                        }
                    } else {
                        hasFailedOrMissingStage = true
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = existing.id,
                                stage = "pc_speech",
                                state = "failed",
                                producerVersion = obj.optString("speech_model", "pc_companion_v2").ifBlank { "pc_companion_v2" },
                                settingsDigest = batchId,
                                inputKind = itemInputKind,
                                reason = "Incomplete transcript received (${utterancesArr?.length() ?: 0} of $expectedTranscriptCount segments)",
                                updatedAt = now
                            )
                        )
                    }
                }

                if (caption != null || ocrText != null || visualLabels != null || moodTags != null) {
                    producedRealOutput = true
                }
                val speechCompletedSilently = speechSucceeded && !transcriptIncomplete && transcriptStatus == "silent"
                val ocrCompletedBlank = stagesObj?.optString("ocr") == "done"
                if (speechCompletedSilently || ocrCompletedBlank) {
                    producedRealOutput = true
                }

                val effectiveTranscriptStatus = if (transcriptIncomplete) {
                    existing.transcriptStatus
                } else {
                    transcriptStatus ?: existing.transcriptStatus
                }

                val allRequiredStagesOk = when {
                    embeddingRejected || hasFailedOrMissingStage || transcriptIncomplete -> false
                    obj.has("all_required_stages_ok") -> obj.optBoolean("all_required_stages_ok", false) && producedRealOutput
                    stagesObj != null -> {
                        if (existing.mediaType == "image") {
                            val embOk = !stagesObj.has("embedding") || stagesObj.optString("embedding") == "done"
                            val ocrOk = !stagesObj.has("ocr") || stagesObj.optString("ocr") == "done"
                            embOk && ocrOk && producedRealOutput
                        } else {
                            val speechOk = stagesObj.optString("speech") == "done"
                            val embOk = !stagesObj.has("embedding") || stagesObj.optString("embedding") in setOf("done", "not_applicable")
                            speechOk && embOk && producedRealOutput
                        }
                    }
                    else -> {
                        val explicitFlag = if (obj.has("ai_upgraded")) obj.optBoolean("ai_upgraded", false) else producedRealOutput
                        explicitFlag && producedRealOutput
                    }
                }

                val isFullUpgrade = allRequiredStagesOk &&
                    (!obj.has("ai_upgraded") || obj.optBoolean("ai_upgraded", false))
                val isPartialUpgrade = !isFullUpgrade && producedRealOutput

                val nextIndexTier = when {
                    isFullUpgrade -> "pc_hd"
                    isPartialUpgrade -> if (existing.indexTier == "pc_hd") "pc_hd" else "pc_partial"
                    else -> existing.indexTier
                }
                val effectiveOcrText = when {
                    ocrText != null -> ocrText
                    ocrCompletedBlank -> ""
                    else -> existing.ocrText
                }
                repository.dao.updateMediaItem(
                    existing.copy(
                        caption = caption ?: existing.caption,
                        ocrText = effectiveOcrText,
                        visualLabels = visualLabels ?: existing.visualLabels,
                        placeName = placeName ?: existing.placeName,
                        moodTags = moodTags ?: existing.moodTags,
                        transcriptStatus = effectiveTranscriptStatus,
                        indexTier = nextIndexTier,
                        updatedAt = now
                    )
                )

                repository.dao.upsertProcessingStatus(
                    ProcessingStatusEntity(
                        mediaId = existing.id,
                        stage = "pc_hd_upgrade",
                        state = when {
                            isFullUpgrade -> "done"
                            isPartialUpgrade -> "partial_retry_needed"
                            else -> "retry_needed"
                        },
                        producerVersion = "pc_companion_v2",
                        settingsDigest = batchId,
                        inputKind = itemInputKind,
                        reason = when {
                            isFullUpgrade -> null
                            embeddingRejected -> "Rejected incompatible PC embedding model/revision"
                            isPartialUpgrade -> errorSummary ?: "Some PC AI stages failed or are missing — saved partial results and kept retryable"
                            else -> errorSummary ?: "No PC AI engines produced output"
                        },
                        updatedAt = now
                    )
                )

                repository.reconcileFaceCorrectionsInTransaction(existing.fileHash, now)
                repository.rebuildFtsInTransaction(existing.id)

                when {
                    isFullUpgrade -> upgradedCount++
                    isPartialUpgrade -> partialCount++
                    else -> incompleteCount++
                }
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    pcId = pcId,
                    batchId = batchId,
                    createdAt = now,
                    status = "committed",
                    deltaSha256 = deltaDigest,
                    totalItems = totalProcessed,
                    transferredItems = totalProcessed,
                    processedItems = upgradedCount
                )
            )
        }

        return DeltaCommitResult(
            upgradedCount = upgradedCount,
            partialCount = partialCount,
            incompleteCount = incompleteCount,
            totalProcessed = totalProcessed
        )
    }

    private fun isLocalLanAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) return true
        val bytes = addr.address
        // IPv6 Unique Local Address (fc00::/7)
        if (bytes.size == 16 && (bytes[0].toInt() and 0xfe) == 0xfc) return true
        return false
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
                if (resolved.isEmpty()) {
                    throw UnknownHostException("Blocked non-LAN DNS resolution for '$hostname'")
                }
                return resolved
            }
        }
        return OkHttpClient.Builder()
            .dns(lanOnlyDns)
            .sslSocketFactory(sslCtx.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true } // Identity verified cryptographically via exact leaf SHA-256 pin
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
