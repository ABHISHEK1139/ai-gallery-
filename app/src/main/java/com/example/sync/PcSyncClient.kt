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
import kotlinx.coroutines.delay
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
        private const val CHUNK_SIZE_BYTES = 512 * 1024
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
         */
        internal fun partitionIntoBoundedBatches(
            items: List<Pair<MediaItemEntity, MediaCopyEntity>>,
            maxBatchFiles: Int = SAFE_BATCH_MAX_FILES,
            maxBatchBytes: Long = SAFE_BATCH_MAX_BYTES,
            maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
            resolveSizeBytes: (MediaCopyEntity) -> Long = { it.sizeBytes.coerceAtLeast(0L) }
        ): BoundedSyncBatchPlan {
            val fileCap = maxBatchFiles.coerceAtLeast(1)
            val batchByteCap = maxBatchBytes.coerceAtLeast(1L)
            val singleFileCap = maxFileBytes.coerceAtLeast(1L)

            val batches = mutableListOf<List<Pair<MediaItemEntity, MediaCopyEntity>>>()
            val skippedOversized = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
            var currentBatch = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
            var currentBytes = 0L

            for (pair in items) {
                val estBytes = resolveSizeBytes(pair.second)
                if (estBytes > singleFileCap) {
                    skippedOversized.add(pair)
                    continue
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

    /**
     * Discovers local PC Companions over mDNS (`_aigallery._tcp.`) and extracts `pc_id` + `tls_sha256`
     * TXT attributes so DHCP IP changes refresh seamlessly even when the paired name has a member suffix.
     */
    fun discoverLocalHelpers(): Flow<List<DiscoveredPcHost>> = callbackFlow {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val found = linkedMapOf<String, DiscoveredPcHost>()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                trySend(found.values.toList())
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}

            @Suppress("DEPRECATION")
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_aigallery") == true) {
                    try {
                        nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo?, errorCode: Int) {}
                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                val hostAddr = resolved.host?.hostAddress ?: return
                                if (!isAllowedLocalLanHost(hostAddr)) return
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
                                trySend(found.values.toList())
                            }
                        })
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                found.values.removeAll { it.serviceName == serviceInfo.serviceName }
                trySend(found.values.toList())
            }
        }

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (_: Exception) {
            trySend(emptyList())
        }

        awaitClose {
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
            client.newCall(req).execute().use { resp ->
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
     * authentic EmbeddingGemma 2 revision, and input quality (`proxy_720p` vs `original`).
     */
    internal fun needsPcUpgrade(
        item: MediaItemEntity,
        pc: PairedPcEntity,
        statusesByStage: Map<String, ProcessingStatusEntity>,
        hasCompatibleEmbedding: Boolean
    ): Boolean {
        if (item.indexTier == "excluded") return false
        val uploadStatus = statusesByStage["pc_upload"]
        if (uploadStatus?.state == "skipped_oversized" && pc.videoUploadMode == "original") {
            return false
        }
        if (item.indexTier in setOf("pending_pc_sync", "mobile_draft", "pc_partial")) {
            return true
        }
        val expectedEmbedProducer = "${EmbeddingGemmaEngine.MODEL_ID}@${EmbeddingGemmaEngine.MODEL_REVISION}"
        return if (item.mediaType == "image") {
            val emb = statusesByStage["pc_embedding"]
            val ocr = statusesByStage["pc_ocr"]
            !hasCompatibleEmbedding ||
                (emb != null && (emb.state != "done" || emb.producerVersion != expectedEmbedProducer)) ||
                (ocr != null && ocr.state != "done")
        } else {
            val speech = statusesByStage["pc_speech"]
            val emb = statusesByStage["pc_embedding"]
            val speechDone = speech?.state == "done" || item.transcriptStatus in setOf("ready", "done", "silent")
            val upgradedFromProxy = pc.videoUploadMode == "original" && speech?.inputKind == "proxy_720p"
            val needsTranscriptEmbed = item.transcriptStatus != "silent" &&
                emb?.state != "not_applicable" &&
                (!hasCompatibleEmbedding || (emb != null && (emb.state != "done" || emb.producerVersion != expectedEmbedProducer)))
            !speechDone || upgradedFromProxy || needsTranscriptEmbed || (speech != null && speech.state != "done")
        }
    }

    /**
     * Builds ONE canonical authorized scope for the given paired PC, enforcing BOTH excluded albums
     * AND fail-closed `pc.selectedAlbumsJson`. Both media uploads AND outgoing notes / people / face corrections
     * are strictly restricted to this authorized set so excluded/unselected private notes NEVER leave the phone.
     *
     * Throws [IllegalArgumentException] if `selectedAlbumsJson` is malformed (fail-closed).
     */
    internal suspend fun buildAuthorizedScope(pc: PairedPcEntity): AuthorizedSyncScope {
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
            .filter { (it.volumeName to it.bucketId) !in excludedKeys }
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
        val compatibleEmbeddedMediaIds = repository.dao.getAllEligibleEmbeddings()
            .filter { EmbeddingGemmaEngine.isCompatibleModel(it.modelId, it.modelRevision) }
            .map { it.mediaId }
            .toSet()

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
            if (needsPcUpgrade(item, pc, itemStatuses, hasCompatVec) && seenUploadMediaIds.add(item.id)) {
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

    internal suspend fun isCopyStillAuthorizedForPc(pcId: String, fallbackPc: PairedPcEntity, copy: MediaCopyEntity): Boolean {
        if (repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId)) return false
        val latestPc = repository.dao.getPairedPc(pcId) ?: fallbackPc
        return when (val sel = parseSelectedAlbumsStrict(latestPc.selectedAlbumsJson)) {
            is AlbumSelectionSpec.AllEligible -> true
            is AlbumSelectionSpec.Selected -> copy.bucketId in sel.keys ||
                "${copy.volumeName}:${copy.bucketId}" in sel.keys ||
                copy.album in sel.keys
            is AlbumSelectionSpec.Malformed -> false
        }
    }

    internal fun buildTriggerUpgradePayload(
        batchId: String,
        pc: PairedPcEntity,
        scope: AuthorizedSyncScope,
        mediaItemsOverride: List<Pair<MediaItemEntity, MediaCopyEntity>> = scope.itemsToUpload,
        inputKindByHash: Map<String, String> = emptyMap(),
        revokedFileHashes: List<String> = emptyList()
    ): JSONObject {
        val authorizedMediaItems = mediaItemsOverride.filter { (item, _) ->
            item.fileHash in scope.authorizedFileHashes
        }
        return JSONObject().apply {
            put("batch_id", batchId)
            put("video_upload_mode", pc.videoUploadMode)
            put("revoked_file_hashes", JSONArray(revokedFileHashes.distinct()))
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
            put("people_edits", JSONArray().apply {
                scope.peopleEdits.forEach { p ->
                    put(JSONObject().apply {
                        put("person_uuid", p.personUuid)
                        put("edit_revision", p.editRevision)
                        put("display_name", p.displayName ?: JSONObject.NULL)
                        put("relationship", p.relationship ?: JSONObject.NULL)
                        put("is_self", p.isSelf)
                        put("aliases_json", p.aliasesJson)
                        put("is_ignored", p.isIgnored)
                        put("updated_at", p.updatedAt)
                    })
                }
            })
            put("note_edits", JSONArray().apply {
                scope.noteEdits.forEach { n ->
                    put(JSONObject().apply {
                        put("file_hash", n.fileHash)
                        put("note_revision", n.revision)
                        put("body", n.body)
                        put("is_cleared", n.body.isBlank())
                        put("updated_at", n.updatedAt)
                    })
                }
            })
            put("correction_edits", JSONArray().apply {
                scope.correctionEdits.forEach { c ->
                    put(JSONObject().apply {
                        put("correction_uuid", c.correctionUuid)
                        put("file_hash", c.fileHash)
                        put("segment_time_sec", c.segmentTimeSec)
                        put("bbox_norm_json", c.bboxNormJson)
                        put("person_uuid", c.personUuid ?: JSONObject.NULL)
                        put("action", c.action)
                        put("status", c.status)
                        put("updated_at", c.updatedAt)
                    })
                }
            })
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
                val ackOk = sendBatchAck(client, baseUrl, pc.sessionToken, priorBatch.batchId, priorBatch.deltaSha256.orEmpty())
                if (ackOk) {
                    repository.dao.upsertSyncBatch(priorBatch.copy(status = "acked"))
                } else {
                    // Preserve the durable committed receipt + deltaSha256 instead of overwriting it!
                    return SyncRunOutcome.Error(
                        "Your previous upgrade is saved on this phone, but ${pc.pcName} cleanup confirmation couldn't be delivered yet. Tap Sync Now when ${pc.pcName} is reachable."
                    )
                }
            }

            // 2. Build initial fail-closed authorized scope
            val initialScope = try {
                buildAuthorizedScope(pc)
            } catch (e: IllegalArgumentException) {
                return SyncRunOutcome.Error(e.localizedMessage ?: "Album sync selection is corrupted.")
            }

            // Partition into bounded incremental batches so large libraries NEVER hit PC's 2,000-file / 8 GiB limit
            val initialPlan = partitionIntoBoundedBatches(
                items = initialScope.itemsToUpload,
                maxBatchFiles = SAFE_BATCH_MAX_FILES,
                maxBatchBytes = SAFE_BATCH_MAX_BYTES,
                maxFileBytes = DEFAULT_MAX_FILE_BYTES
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
                        settingsDigest = pc.videoUploadMode,
                        inputKind = "original",
                        reason = "File '${oversizedCopy.displayName}' exceeds PC 2 GiB limit — switch video mode to 720p proxy",
                        updatedAt = nowTs
                    )
                )
            }

            // Even if 0 media items need upload, run 1 metadata/edits sync batch
            val batchQueue: List<List<Pair<MediaItemEntity, MediaCopyEntity>>> =
                if (initialPlan.batches.isEmpty()) listOf(emptyList()) else initialPlan.batches

            var totalUpgradedAcrossBatches = 0
            var totalPartialAcrossBatches = 0
            var totalIncompleteAcrossBatches = 0
            var lastBatchId = ""
            val totalBatchCount = batchQueue.size

            for ((batchIndex, batchItems) in batchQueue.withIndex()) {
                val now = repository.nowUtcIso()
                val activeOpenBatch = if (batchIndex == 0) {
                    repository.dao.getLatestOpenSyncBatch(deviceId, pc.pcId)
                } else null
                val workingBatchId = if (activeOpenBatch != null && activeOpenBatch.status != "acked") {
                    activeOpenBatch.batchId
                } else {
                    "batch_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                }
                lastBatchId = workingBatchId

                val batchPrefix = if (totalBatchCount > 1) "Batch ${batchIndex + 1}/$totalBatchCount · " else ""
                onProgress(SyncProgressUpdate("${batchPrefix}Connecting securely to ${pc.pcName}...", 0f, 0f, 0, batchItems.size))

                val handshakeBody = JSONObject().apply {
                    put("device_id", deviceId)
                    put("batch_id", workingBatchId)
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

                val handshakeJson: JSONObject = client.newCall(handshakeReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return SyncRunOutcome.Error("PC handshake rejected (HTTP ${resp.code}). Check pairing token.")
                    }
                    JSONObject(resp.body?.string() ?: "{}")
                }

                val serverProtocol = handshakeJson.optInt("protocol_version", 1)
                val serverSchema = handshakeJson.optInt("schema_version", 1)
                val serverProfile = handshakeJson.optString("embedding_profile", EMBEDDING_PROFILE)
                val serverEmbedModel = handshakeJson.optString("embedding_model", "").takeIf { it.isNotBlank() }
                val serverEmbedRev = handshakeJson.optString("embedding_revision", "").takeIf { it.isNotBlank() }
                val serverMaxFileBytes = handshakeJson.optLong("max_file_bytes", DEFAULT_MAX_FILE_BYTES)
                    .coerceAtLeast(1L)

                if (serverProtocol !in MIN_COMPAT_PROTOCOL..MAX_COMPAT_PROTOCOL) {
                    return SyncRunOutcome.IncompatibleVersion(
                        "PC Helper protocol v$serverProtocol is incompatible with this app (supports v$MIN_COMPAT_PROTOCOL–v$MAX_COMPAT_PROTOCOL). Please update the PC Helper."
                    )
                }
                if (serverSchema > SCHEMA_VERSION) {
                    return SyncRunOutcome.IncompatibleVersion(
                        "PC Helper schema v$serverSchema is newer than this Android app (v$SCHEMA_VERSION). Please update the Android app."
                    )
                }
                if (serverProfile.isNotBlank() && serverProfile !in SUPPORTED_EMBEDDING_PROFILES) {
                    return SyncRunOutcome.IncompatibleVersion(
                        "PC embedding profile '$serverProfile' does not match this app's profile ($EMBEDDING_PROFILE)."
                    )
                }
                if (serverEmbedModel != null && serverEmbedRev != null &&
                    !EmbeddingGemmaEngine.isCompatibleModel(serverEmbedModel, serverEmbedRev)
                ) {
                    return SyncRunOutcome.IncompatibleVersion(
                        "PC embedding model ($serverEmbedModel@$serverEmbedRev) is incompatible with Android's EmbeddingGemma 2 revision."
                    )
                }

                if (targetHost != pc.hostHint) {
                    repository.savePairedPc(pc.copy(hostHint = targetHost))
                }

                // Query server batch state for resumption across restarts
                var pcState = handshakeJson.optString("state", "uploading")
                var pcErrorMsg = handshakeJson.optString("error", "").takeIf { it.isNotBlank() }
                val serverFileOffsets = mutableMapOf<String, Pair<Long, Boolean>>()
                parseFileOffsetsInto(handshakeJson.optJSONObject("file_offsets"), serverFileOffsets)

                if (serverProtocol >= 2) {
                    try {
                        val stateReq = Request.Builder()
                            .url("$baseUrl/sync/batch-state?batch_id=${Uri.encode(workingBatchId)}")
                            .header("Authorization", "Bearer ${pc.sessionToken}")
                            .get()
                            .build()
                        client.newCall(stateReq).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val stJson = JSONObject(resp.body?.string() ?: "{}")
                                pcState = stJson.optString("state", pcState)
                                pcErrorMsg = stJson.optString("error", "").takeIf { it.isNotBlank() } ?: pcErrorMsg
                                parseFileOffsetsInto(stJson.optJSONObject("files"), serverFileOffsets)
                            }
                        }
                    } catch (_: Exception) {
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

                // 3. Stream-upload media chunks for this bounded batch
                if (pcState == "uploading") {
                    val totalInBatch = batchItems.size
                    batchItems.forEachIndexed { idx, (item, copy) ->
                        // Re-verify consent & album exclusion IMMEDIATELY before every single upload!
                        if (!isCopyStillAuthorizedForPc(pc.pcId, pc, copy) ||
                            repository.dao.countEligibleCopiesForMedia(item.id) == 0
                        ) {
                            return@forEachIndexed
                        }

                        val existingServer = serverFileOffsets[item.fileHash.lowercase()]
                        if (existingServer != null && existingServer.second) {
                            uploadedItemsInBatch.add(item to copy)
                            onProgress(
                                SyncProgressUpdate(
                                    phaseLabel = "${batchPrefix}Already uploaded ${idx + 1} of $totalInBatch",
                                    transferFraction = (idx + 1).toFloat() / totalInBatch.coerceAtLeast(1),
                                    processingFraction = 0f,
                                    completedItems = idx + 1,
                                    totalItems = totalInBatch
                                )
                            )
                            return@forEachIndexed
                        }

                        val latestPc = repository.dao.getPairedPc(pc.pcId) ?: pc
                        val useProxy = item.mediaType == "video" &&
                            latestPc.videoUploadMode == "proxy_720p" &&
                            item.fileHash !in allowOriginalForHashes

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
                        try {
                            if (useProxy) {
                                tempProxyFile = transcode720pProxy(uri, item.fileHash)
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
                                    return@forEachIndexed
                                }
                            }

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

                            // Handle oversized file discovered at stream time without blocking remaining photos
                            if (totalBytes > serverMaxFileBytes) {
                                skippedOversizedCount++
                                repository.dao.upsertProcessingStatus(
                                    ProcessingStatusEntity(
                                        mediaId = item.id,
                                        stage = "pc_upload",
                                        state = "skipped_oversized",
                                        producerVersion = "pc_companion_v2",
                                        settingsDigest = latestPc.videoUploadMode,
                                        inputKind = if (tempProxyFile != null) "proxy_720p" else "original",
                                        reason = "Exceeds PC ${serverMaxFileBytes / (1024 * 1024)} MiB per-file limit",
                                        updatedAt = repository.nowUtcIso()
                                    )
                                )
                                return@forEachIndexed
                            }

                            val resumeOffset = (existingServer?.first ?: 0L).coerceIn(0L, totalBytes)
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
                                openStream = {
                                    if (tempProxyFile != null) FileInputStream(tempProxyFile)
                                    else context.contentResolver.openInputStream(uri)
                                }
                            )
                            if (!streamResult.isSuccess) {
                                return SyncRunOutcome.Error(
                                    streamResult.exceptionOrNull()?.localizedMessage ?: "Upload interrupted for ${copy.displayName}"
                                )
                            }
                            uploadedItemsInBatch.add(item to copy)
                            inputKindByHash[item.fileHash] = if (tempProxyFile != null) "proxy_720p" else "original"
                        } finally {
                            tempProxyFile?.delete()
                        }
                    }

                    // 4. RECOMPUTE fresh authorization IMMEDIATELY before sending edits & triggering PC processing!
                    val freshPc = repository.dao.getPairedPc(pc.pcId) ?: pc
                    val freshScope = try {
                        buildAuthorizedScope(freshPc)
                    } catch (e: IllegalArgumentException) {
                        return SyncRunOutcome.Error(e.localizedMessage ?: "Album sync selection is corrupted.")
                    }

                    // Identify any files uploaded earlier in this batch that were excluded mid-upload
                    val allBatchUploadedHashes = (uploadedItemsInBatch.map { it.first.fileHash } +
                        serverFileOffsets.keys).map { it.lowercase() }.distinct()
                    val freshAuthLower = freshScope.authorizedFileHashes.map { it.lowercase() }.toSet()
                    val revokedHashes = allBatchUploadedHashes.filter { it !in freshAuthLower }
                    val stillAuthorizedUploaded = uploadedItemsInBatch.filter { (item, _) ->
                        item.fileHash.lowercase() in freshAuthLower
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
                        revokedFileHashes = revokedHashes
                    )
                    val triggerReq = Request.Builder()
                        .url("$baseUrl/sync/trigger-upgrade")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .post(triggerPayload.toString().toRequestBody(JSON_MEDIA_TYPE))
                        .build()

                    client.newCall(triggerReq).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val errBody = resp.body?.string().orEmpty()
                            return SyncRunOutcome.Error("PC upgrade trigger failed (HTTP ${resp.code}): $errBody")
                        }
                    }
                    pcState = "queued"
                }

                // 5. Poll PC processing status
                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        pcId = pc.pcId,
                        batchId = workingBatchId,
                        createdAt = activeOpenBatch?.createdAt ?: now,
                        status = "processing",
                        totalItems = batchItems.size,
                        transferredItems = batchItems.size
                    )
                )

                var pollState = pcState
                var consecutivePollErrors = 0
                var pollStep = 0
                val pollStartMs = System.currentTimeMillis()
                val maxPollElapsedMs = 15L * 60_000L // Bounded 15-min poll deadline (SYNC-NEW-H1) so a stuck PC never hangs sync forever
                while (pollState !in setOf("ready", "failed", "error", "acked")) {
                    if (System.currentTimeMillis() - pollStartMs >= maxPollElapsedMs) {
                        return SyncRunOutcome.Error(
                            "${pc.pcName} is still processing this batch in the background. Tap Sync Now later to collect results."
                        )
                    }
                    val statusReq = Request.Builder()
                        .url("$baseUrl/sync/status?batch_id=${Uri.encode(workingBatchId)}")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .get()
                        .build()

                    val statusOutcome = try {
                        client.newCall(statusReq).execute().use { resp ->
                            if (resp.code == 404 && serverProtocol == 1) {
                                "ready" to 1.0f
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
                                            batchId = workingBatchId,
                                            createdAt = activeOpenBatch?.createdAt ?: now,
                                            status = "failed",
                                            totalItems = batchItems.size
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
                                onProgress(SyncProgressUpdate(queueLabel, 1f, prog, batchItems.size, batchItems.size))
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
                            batchId = workingBatchId,
                            createdAt = activeOpenBatch?.createdAt ?: now,
                            status = "acked",
                            totalItems = batchItems.size
                        )
                    )
                    continue
                }

                // 6. Pull signed delta JSON & strictly verify required X-Delta-Sha256 digest
                onProgress(SyncProgressUpdate("${batchPrefix}Downloading PC HD results...", 1f, 0.92f, batchItems.size, batchItems.size))
                val pullReq = Request.Builder()
                    .url("$baseUrl/sync/pull-delta?batch_id=${Uri.encode(workingBatchId)}")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .get()
                    .build()

                val (deltaRawBytes, deltaDigest) = client.newCall(pullReq).execute().use { resp ->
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

                // 7. Commit delta atomically in ONE transaction
                val deltaJson = JSONObject(String(deltaRawBytes, Charsets.UTF_8))
                val commitResult = commitDeltaAtomically(
                    batchId = workingBatchId,
                    deviceId = deviceId,
                    pcId = pc.pcId,
                    deltaDigest = deltaDigest,
                    deltaJson = deltaJson
                )
                totalUpgradedAcrossBatches += commitResult.upgradedCount
                totalPartialAcrossBatches += commitResult.partialCount
                totalIncompleteAcrossBatches += commitResult.incompleteCount

                // 8. Send repeatable ACK and check HTTP status before marking acked
                onProgress(SyncProgressUpdate("${batchPrefix}Confirming cleanup on ${pc.pcName}...", 1f, 1f, batchItems.size, batchItems.size))
                val ackSucceeded = sendBatchAck(client, baseUrl, pc.sessionToken, workingBatchId, deltaDigest)
                if (ackSucceeded) {
                    repository.dao.upsertSyncBatch(
                        SyncBatchEntity(
                            deviceId = deviceId,
                            pcId = pc.pcId,
                            batchId = workingBatchId,
                            createdAt = activeOpenBatch?.createdAt ?: now,
                            status = "acked",
                            deltaSha256 = deltaDigest,
                            totalItems = commitResult.totalProcessed,
                            transferredItems = commitResult.totalProcessed,
                            processedItems = commitResult.upgradedCount
                        )
                    )
                }
            }

            repository.savePairedPc(
                pc.copy(
                    hostHint = targetHost,
                    lastSyncUtc = repository.nowUtcIso(),
                    lastSyncedCount = totalUpgradedAcrossBatches
                )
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
            repository.savePairedPc(pc.copy(certMismatchBlocked = true))
            return SyncRunOutcome.CertificateMismatch(pinErr.expectedSha256, pinErr.actualSha256)
        } catch (e: Exception) {
            val cause = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CertificatePinMismatchException }
                as? CertificatePinMismatchException
            return if (cause != null) {
                repository.savePairedPc(pc.copy(certMismatchBlocked = true))
                SyncRunOutcome.CertificateMismatch(cause.expectedSha256, cause.actualSha256)
            } else {
                SyncRunOutcome.Error("Sync paused: ${e.localizedMessage ?: "PC unreachable on local Wi-Fi"}")
            }
        }
    }

    private fun parseFileOffsetsInto(obj: JSONObject?, out: MutableMap<String, Pair<Long, Boolean>>) {
        if (obj == null) return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val entry = obj.optJSONObject(k) ?: continue
            val received = entry.optLong("bytes_received", 0L).coerceAtLeast(0L)
            val complete = entry.optBoolean("complete", false)
            out[k.lowercase()] = received to complete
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
                    .post(chunkBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()

                client.newCall(uploadReq).execute().use { resp ->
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
                        durableOffset = offset
                    )
                )
            }
            Result.success(Unit)
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun transcode720pProxy(sourceUri: Uri, fileHash: String): File? {
        val dir = File(context.cacheDir, "sync_proxies").apply { mkdirs() }
        val outFile = File(dir, "proxy_${fileHash.take(16)}_${System.currentTimeMillis()}.mp4")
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
                    transformer.start(editedItem, outFile.absolutePath)
                }
            }
            if (ok && outFile.exists() && outFile.length() > 0L) outFile else {
                outFile.delete()
                null
            }
        } catch (ce: CancellationException) {
            outFile.delete()
            throw ce
        } catch (_: Throwable) {
            outFile.delete()
            null
        }
    }

    private fun sendBatchAck(
        client: OkHttpClient,
        baseUrl: String,
        sessionToken: String,
        batchId: String,
        deltaDigest: String
    ): Boolean {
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
            client.newCall(ackReq).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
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
            val items = deltaJson.optJSONArray("items") ?: JSONArray()
            val cappedCount = items.length().coerceAtMost(5000)
            for (i in 0 until cappedCount) {
                val obj = items.optJSONObject(i) ?: continue
                val fileHash = obj.optString("file_hash", "")
                if (fileHash.isBlank()) continue
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue

                // Pre-commit privacy check: never commit searchable data for newly excluded albums
                if (repository.dao.countEligibleCopiesForMedia(existing.id) == 0) continue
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

                // Replace ONLY machine utterance segments — NEVER delete keyframe segments or manually authored spoken captions (R03)!
                if (utterancesArr != null && utterancesArr.length() > 0) {
                    repository.dao.deleteMachineUtterancesForMedia(existing.id)
                    val maxUtterances = utterancesArr.length().coerceAtMost(2000)
                    for (u in 0 until maxUtterances) {
                        val uObj = utterancesArr.optJSONObject(u) ?: continue
                        val transcript = uObj.optString("transcript", uObj.optString("text", "")).trim()
                        if (transcript.isNotBlank()) {
                            repository.dao.insertVideoSegment(
                                VideoSegmentEntity(
                                    mediaId = existing.id,
                                    segmentType = "utterance",
                                    startSec = uObj.optDouble("start_sec", 0.0),
                                    endSec = uObj.optDouble("end_sec", 1.0),
                                    transcript = transcript,
                                    source = "machine"
                                )
                            )
                            producedRealOutput = true
                        }
                    }
                }

                if (caption != null || ocrText != null || visualLabels != null || moodTags != null) {
                    producedRealOutput = true
                }
                val speechCompletedSilently = stagesObj?.optString("speech") == "done" && transcriptStatus == "silent"
                val ocrCompletedBlank = stagesObj?.optString("ocr") == "done"
                if (speechCompletedSilently || ocrCompletedBlank) {
                    producedRealOutput = true
                }

                val allRequiredStagesOk = when {
                    embeddingRejected || hasFailedOrMissingStage -> false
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
                    isPartialUpgrade -> if (existing.indexTier == "pc_hd") "pc_partial" else "pc_partial"
                    else -> existing.indexTier
                }
                repository.dao.updateMediaItem(
                    existing.copy(
                        caption = caption ?: existing.caption,
                        ocrText = ocrText ?: existing.ocrText,
                        visualLabels = visualLabels ?: existing.visualLabels,
                        placeName = placeName ?: existing.placeName,
                        moodTags = moodTags ?: existing.moodTags,
                        transcriptStatus = transcriptStatus ?: existing.transcriptStatus,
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
