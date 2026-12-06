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
import kotlinx.coroutines.withContext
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
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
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

sealed interface SyncRunOutcome {
    data class Success(val batchId: String, val committedCount: Int, val message: String) : SyncRunOutcome
    data class IncompatibleVersion(val message: String) : SyncRunOutcome
    data class CertificateMismatch(val expectedSha256: String, val actualSha256: String) : SyncRunOutcome
    data class Error(val message: String) : SyncRunOutcome
}

class CertificatePinMismatchException(
    val expectedSha256: String,
    val actualSha256: String
) : CertificateException("PC security certificate fingerprint changed.")

internal data class AuthorizedSyncScope(
    val eligibleCopies: List<MediaCopyEntity>,
    val itemsToUpload: List<Pair<MediaItemEntity, MediaCopyEntity>>,
    val authorizedFileHashes: Set<String>,
    val authorizedMediaIds: Set<Long>,
    val peopleEdits: List<PersonEntity>,
    val noteEdits: List<MemoryNoteEntity>,
    val correctionEdits: List<FaceCorrectionEntity>
)

internal data class DeltaCommitResult(
    val upgradedCount: Int,
    val incompleteCount: Int,
    val totalProcessed: Int
)

/**
 * Local-network PC Companion sync client with:
 * - mDNS (`_aigallery._tcp.`) discovery carrying `pc_id` + `tls_sha256` to survive DHCP IP changes
 * - QR pairing (embedded TLS SHA-256) and 6-digit one-time PIN exchange over pinned TLS
 * - Strict LAN-only host validation & leaf-certificate pinning
 * - Single authorized transfer scope enforcing `selectedAlbumsJson` & excluded albums for BOTH media AND notes/people/corrections
 * - Bounded-memory streaming uploads (no `readBytes()` OOM) with optional Media3 720p video proxy transcoding
 * - Persistent resumable batch ledger querying `/sync/batch-state` + idempotent ack retry
 * - Utterance-only transcript replacement (preserving keyframe segments & manually tagged faces)
 * - Truthful per-stage AI status tracking (never promoting empty/failed PC results to `pc_hd`)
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
        private val SUPPORTED_EMBEDDING_PROFILES = setOf(
            EMBEDDING_PROFILE,
            "embeddinggemma2_740m_mrl256_v2"
        )
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val CHUNK_SIZE_BYTES = 512 * 1024
        private val SHA256_HEX_REGEX = Regex("^[0-9a-f]{64}$")
        private val SAFE_HOST_REGEX = Regex("^[A-Za-z0-9._:-]{1,253}$")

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

        internal fun parseSelectedAlbums(selectedAlbumsJson: String?): Set<String> {
            if (selectedAlbumsJson.isNullOrBlank()) return emptySet()
            return try {
                val arr = JSONArray(selectedAlbumsJson)
                buildSet {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i).trim()
                        if (v.isNotBlank()) add(v)
                    }
                }
            } catch (_: Exception) {
                emptySet()
            }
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
                                val tlsSha = attrs["tls_sha256"]?.toString(Charsets.UTF_8)?.trim()?.lowercase()?.ifBlank { null }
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
            (sslCtx.socketFactory.createSocket(cleanHost, port) as SSLSocket).use { sock ->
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
     * Builds ONE canonical authorized scope for the given paired PC, enforcing BOTH excluded albums
     * AND `pc.selectedAlbumsJson`. Both media uploads AND outgoing notes / people / face corrections
     * are strictly restricted to this authorized set so excluded/unselected private notes NEVER leave the phone.
     */
    internal suspend fun buildAuthorizedScope(pc: PairedPcEntity): AuthorizedSyncScope {
        val selectedAlbums = parseSelectedAlbums(pc.selectedAlbumsJson)
        val excludedKeys = repository.dao.getAllExcludedAlbums()
            .map { it.volumeName to it.bucketId }
            .toSet()
        val allEligibleCopies = repository.dao.getAllActiveCopies()
            .filter { (it.volumeName to it.bucketId) !in excludedKeys }
        val scopedCopies = if (selectedAlbums.isEmpty()) {
            allEligibleCopies
        } else {
            allEligibleCopies.filter { copy ->
                copy.bucketId in selectedAlbums ||
                    "${copy.volumeName}:${copy.bucketId}" in selectedAlbums ||
                    copy.album in selectedAlbums
            }
        }

        val authorizedMediaIds = scopedCopies.mapNotNull { it.mediaId }.toSet()
        val authorizedItemsById = mutableMapOf<Long, MediaItemEntity>()
        val itemsToUpload = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        val seenUploadMediaIds = mutableSetOf<Long>()

        for (copy in scopedCopies) {
            val mid = copy.mediaId ?: continue
            val item = authorizedItemsById.getOrPut(mid) {
                repository.dao.getMediaItemById(mid) ?: continue
            }
            if (item.indexTier == "excluded") continue
            if (item.indexTier in setOf("pending_pc_sync", "mobile_draft") && seenUploadMediaIds.add(item.id)) {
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

    internal fun buildTriggerUpgradePayload(
        batchId: String,
        pc: PairedPcEntity,
        scope: AuthorizedSyncScope
    ): JSONObject {
        return JSONObject().apply {
            put("batch_id", batchId)
            put("video_upload_mode", pc.videoUploadMode)
            put("media_items", JSONArray().apply {
                scope.itemsToUpload.forEach { (item, copy) ->
                    put(JSONObject().apply {
                        put("file_hash", item.fileHash)
                        put("media_type", item.mediaType)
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
     * Executes a full, resumable, certificate-pinned LAN sync with the paired PC Companion.
     */
    suspend fun syncWithPairedPc(
        deviceId: String,
        pc: PairedPcEntity,
        resolvedHostOverride: String? = null,
        onProgress: (SyncProgressUpdate) -> Unit = {}
    ): SyncRunOutcome = withContext(Dispatchers.IO) {
        if (pc.certMismatchBlocked) {
            return@withContext SyncRunOutcome.CertificateMismatch(pc.tlsSha256, "blocked")
        }
        val targetHost = (resolvedHostOverride ?: pc.hostHint).trim()
        if (!isAllowedLocalLanHost(targetHost)) {
            return@withContext SyncRunOutcome.Error("Blocked non-local host '$targetHost'. PC sync requires local Wi-Fi.")
        }
        if (pc.port !in 1..65535 || !isValidSha256Hex(pc.tlsSha256)) {
            return@withContext SyncRunOutcome.Error("Invalid PC pairing configuration. Please re-pair your PC.")
        }
        if (pc.sessionToken.isBlank() || pc.sessionToken.startsWith("pin_")) {
            return@withContext SyncRunOutcome.Error("Pairing uses an outdated PIN credential. Please re-pair your PC once.")
        }

        val baseUrl = "https://$targetHost:${pc.port}"
        val client = buildPinnedHttpsClient(pc.tlsSha256)
        val now = repository.nowUtcIso()

        // Reuse any unfinished open batch so interrupted syncs resume rather than restarting from scratch!
        val openBatch = repository.dao.getLatestOpenSyncBatch(deviceId)
        val batchId = openBatch?.batchId ?: "batch_${UUID.randomUUID().toString().replace("-", "").take(16)}"

        try {
            // Fast path: if an earlier batch was already committed locally but ACK failed, retry ACK first!
            if (openBatch != null && openBatch.status == "committed") {
                onProgress(SyncProgressUpdate("Finishing cleanup acknowledgment on PC...", 1f, 1f, openBatch.totalItems, openBatch.totalItems))
                val ackOk = sendBatchAck(client, baseUrl, pc.sessionToken, openBatch.batchId, openBatch.deltaSha256.orEmpty())
                if (ackOk) {
                    repository.dao.upsertSyncBatch(openBatch.copy(status = "acked"))
                }
            }

            // Recompute active batchId if the previous committed batch just completed acking
            val activeOpenBatch = repository.dao.getLatestOpenSyncBatch(deviceId)
            val workingBatchId = if (activeOpenBatch != null && activeOpenBatch.status != "acked") {
                activeOpenBatch.batchId
            } else {
                "batch_${UUID.randomUUID().toString().replace("-", "").take(16)}"
            }

            // 1. Handshake & version/schema/profile compatibility check
            onProgress(SyncProgressUpdate("Connecting securely to ${pc.pcName}...", 0f, 0f, 0, 0))
            val handshakeBody = JSONObject().apply {
                put("device_id", deviceId)
                put("batch_id", workingBatchId)
                put("protocol_version", PROTOCOL_VERSION)
                put("schema_version", SCHEMA_VERSION)
                put("embedding_profile", EMBEDDING_PROFILE)
                put("video_upload_mode", pc.videoUploadMode)
            }.toString()

            val handshakeReq = Request.Builder()
                .url("$baseUrl/sync/handshake")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(handshakeBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val handshakeJson: JSONObject = client.newCall(handshakeReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SyncRunOutcome.Error("PC handshake rejected (HTTP ${resp.code}). Check pairing token.")
                }
                JSONObject(resp.body?.string() ?: "{}")
            }

            val serverProtocol = handshakeJson.optInt("protocol_version", 1)
            val serverSchema = handshakeJson.optInt("schema_version", 1)
            val serverProfile = handshakeJson.optString("embedding_profile", EMBEDDING_PROFILE)
            if (serverProtocol !in MIN_COMPAT_PROTOCOL..MAX_COMPAT_PROTOCOL) {
                return@withContext SyncRunOutcome.IncompatibleVersion(
                    "PC Helper protocol v$serverProtocol is incompatible with this app (supports v$MIN_COMPAT_PROTOCOL–v$MAX_COMPAT_PROTOCOL). Please update the PC Helper."
                )
            }
            if (serverSchema > SCHEMA_VERSION) {
                return@withContext SyncRunOutcome.IncompatibleVersion(
                    "PC Helper schema v$serverSchema is newer than this Android app (v$SCHEMA_VERSION). Please update the Android app."
                )
            }
            if (serverProfile.isNotBlank() && serverProfile !in SUPPORTED_EMBEDDING_PROFILES) {
                return@withContext SyncRunOutcome.IncompatibleVersion(
                    "PC embedding profile '$serverProfile' does not match this app's profile ($EMBEDDING_PROFILE)."
                )
            }

            // Update hostHint if mDNS discovered a fresh DHCP IP for the same verified PC
            if (targetHost != pc.hostHint) {
                repository.savePairedPc(pc.copy(hostHint = targetHost))
            }

            // 2. Build ONE authorized scope for media + edits (enforcing excluded & selectedAlbumsJson)
            val scope = buildAuthorizedScope(pc)
            val itemsToUpload = scope.itemsToUpload
            val totalItems = itemsToUpload.size

            // Query PC batch state to support true resumption across app kills & PC restarts
            var pcState = handshakeJson.optString("state", "uploading")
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
                            parseFileOffsetsInto(stJson.optJSONObject("files"), serverFileOffsets)
                        }
                    }
                } catch (_: Exception) {
                }
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    batchId = workingBatchId,
                    createdAt = activeOpenBatch?.createdAt ?: now,
                    status = when (pcState) {
                        "ready" -> "ready"
                        "processing", "queued" -> "processing"
                        else -> "receiving"
                    },
                    totalItems = totalItems
                )
            )

            // 3. Stream-upload media chunks if batch is still in uploading state (bounded 512 KiB buffer!)
            if (pcState == "uploading") {
                itemsToUpload.forEachIndexed { idx, (item, copy) ->
                    if (repository.dao.countEligibleCopiesForMedia(item.id) == 0) return@forEachIndexed

                    val existingServer = serverFileOffsets[item.fileHash.lowercase()]
                    if (existingServer != null && existingServer.second) {
                        onProgress(
                            SyncProgressUpdate(
                                phaseLabel = "Already uploaded ${idx + 1} of $totalItems",
                                transferFraction = (idx + 1).toFloat() / totalItems.coerceAtLeast(1),
                                processingFraction = 0f,
                                completedItems = idx + 1,
                                totalItems = totalItems
                            )
                        )
                        return@forEachIndexed
                    }

                    onProgress(
                        SyncProgressUpdate(
                            phaseLabel = if (item.mediaType == "video" && pc.videoUploadMode == "proxy_720p") {
                                "Preparing 720p proxy ${idx + 1} of $totalItems..."
                            } else {
                                "Streaming ${idx + 1} of $totalItems to ${pc.pcName}"
                            },
                            transferFraction = idx.toFloat() / totalItems.coerceAtLeast(1),
                            processingFraction = 0f,
                            completedItems = idx,
                            totalItems = totalItems
                        )
                    )

                    val uri = Uri.parse(copy.mobileUri)
                    var tempProxyFile: File? = null
                    try {
                        val useProxy = item.mediaType == "video" && pc.videoUploadMode == "proxy_720p"
                        if (useProxy) {
                            tempProxyFile = transcode720pProxy(uri, item.fileHash)
                        }

                        val (totalBytes, payloadSha256) = if (tempProxyFile != null) {
                            computeStreamSizeAndSha256 { FileInputStream(tempProxyFile) }
                        } else {
                            computeStreamSizeAndSha256 { context.contentResolver.openInputStream(uri) }
                        } ?: return@withContext SyncRunOutcome.Error(
                            "Could not read '${copy.displayName}' for upload. Grant access or retry."
                        )

                        if (totalBytes <= 0L) {
                            return@withContext SyncRunOutcome.Error(
                                "File '${copy.displayName}' is empty or unreadable."
                            )
                        }

                        val resumeOffset = (existingServer?.first ?: 0L).coerceIn(0L, totalBytes)
                        val streamResult = streamFileInChunks(
                            client = client,
                            baseUrl = baseUrl,
                            sessionToken = pc.sessionToken,
                            deviceId = deviceId,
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
                            return@withContext SyncRunOutcome.Error(
                                streamResult.exceptionOrNull()?.localizedMessage ?: "Upload interrupted for ${copy.displayName}"
                            )
                        }
                    } finally {
                        tempProxyFile?.delete()
                    }
                }

                // 4. Trigger PC AI upgrade with strictly scoped edits payload
                onProgress(
                    SyncProgressUpdate(
                        phaseLabel = "Sending scoped updates & starting PC AI...",
                        transferFraction = 1f,
                        processingFraction = 0.05f,
                        completedItems = totalItems,
                        totalItems = totalItems
                    )
                )
                val triggerPayload = buildTriggerUpgradePayload(workingBatchId, pc, scope)
                val triggerReq = Request.Builder()
                    .url("$baseUrl/sync/trigger-upgrade")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .post(triggerPayload.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                client.newCall(triggerReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty()
                        return@withContext SyncRunOutcome.Error("PC upgrade trigger failed (HTTP ${resp.code}): $errBody")
                    }
                }
                pcState = "queued"
            }

            // 5. Poll PC processing status truthfully without arbitrary 90s timeout
            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    batchId = workingBatchId,
                    createdAt = activeOpenBatch?.createdAt ?: now,
                    status = "processing",
                    totalItems = totalItems,
                    transferredItems = totalItems
                )
            )

            var pollState = pcState
            var consecutivePollErrors = 0
            var pollStep = 0
            while (pollState !in setOf("ready", "failed", "error")) {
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
                                return@withContext SyncRunOutcome.Error(
                                    "PC processing failed: ${errMsg ?: "Check PC Companion dashboard for details."}"
                                )
                            }
                            val prog = stJson.optDouble("progress", 0.5).toFloat().coerceIn(0f, 1f)
                            val activeMember = stJson.optString("active_member", "").takeIf { it.isNotBlank() }
                            val queueLabel = if (st == "queued" && activeMember != null) {
                                "Queued on ${pc.pcName} (busy with $activeMember)..."
                            } else {
                                "PC upgrading photos & videos (${(prog * 100).toInt()}%)..."
                            }
                            onProgress(SyncProgressUpdate(queueLabel, 1f, prog, totalItems, totalItems))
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
                        return@withContext SyncRunOutcome.Error(
                            "Lost connection to ${pc.pcName} while waiting for AI processing (${e.localizedMessage}). Tap Sync Now to resume."
                        )
                    }
                    delay(2000L)
                    continue
                }

                consecutivePollErrors = 0
                pollState = statusOutcome.first
                if (pollState == "ready") break
                pollStep++
                val backoffMs = if (pollStep < 10) 1000L else 2500L
                delay(backoffMs)
            }

            // 6. Pull signed delta JSON & strictly verify required X-Delta-Sha256 digest
            onProgress(SyncProgressUpdate("Downloading PC HD results...", 1f, 0.92f, totalItems, totalItems))
            val pullReq = Request.Builder()
                .url("$baseUrl/sync/pull-delta?batch_id=${Uri.encode(workingBatchId)}")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .get()
                .build()

            val (deltaRawBytes, deltaDigest) = client.newCall(pullReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SyncRunOutcome.Error("Failed to download PC results (HTTP ${resp.code}).")
                }
                val expectedSha = resp.header("X-Delta-Sha256")?.trim()?.lowercase().orEmpty()
                val rawBytes = resp.body?.bytes() ?: ByteArray(0)
                val actualSha = sha256Hex(rawBytes)
                if (expectedSha.isBlank() || !isValidSha256Hex(expectedSha)) {
                    return@withContext SyncRunOutcome.Error("PC delta missing valid integrity header (X-Delta-Sha256). Aborted safely.")
                }
                if (expectedSha != actualSha) {
                    return@withContext SyncRunOutcome.Error("Delta checksum mismatch! Commit aborted safely.")
                }
                rawBytes to actualSha
            }

            // 7. Commit delta atomically in ONE transaction (re-checking exclusions + preserving keyframe faces + truthful stage status)
            val deltaJson = JSONObject(String(deltaRawBytes, Charsets.UTF_8))
            val commitResult = commitDeltaAtomically(workingBatchId, deviceId, deltaDigest, deltaJson)

            // 8. Send repeatable ACK and check HTTP status before marking acked
            onProgress(SyncProgressUpdate("Confirming cleanup on ${pc.pcName}...", 1f, 1f, totalItems, totalItems))
            val ackSucceeded = sendBatchAck(client, baseUrl, pc.sessionToken, workingBatchId, deltaDigest)
            if (ackSucceeded) {
                repository.dao.upsertSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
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

            repository.savePairedPc(
                pc.copy(
                    hostHint = targetHost,
                    lastSyncUtc = repository.nowUtcIso(),
                    lastSyncedCount = commitResult.upgradedCount
                )
            )

            val summaryMsg = when {
                commitResult.upgradedCount > 0 && commitResult.incompleteCount == 0 ->
                    "Synced ${commitResult.upgradedCount} items to PC HD with ${pc.pcName}"
                commitResult.upgradedCount > 0 && commitResult.incompleteCount > 0 ->
                    "Upgraded ${commitResult.upgradedCount} items (${commitResult.incompleteCount} still waiting for PC AI engines)"
                commitResult.incompleteCount > 0 ->
                    "PC has no AI engines ready for ${commitResult.incompleteCount} item(s). Install AI engines on PC dashboard and sync again."
                else ->
                    "Everything is already up to date with ${pc.pcName}"
            }
            SyncRunOutcome.Success(workingBatchId, commitResult.upgradedCount, summaryMsg)
        } catch (ce: CancellationException) {
            throw ce
        } catch (pinErr: CertificatePinMismatchException) {
            repository.savePairedPc(pc.copy(certMismatchBlocked = true))
            SyncRunOutcome.CertificateMismatch(pinErr.expectedSha256, pinErr.actualSha256)
        } catch (e: Exception) {
            val cause = generateSequence<Throwable>(e) { it.cause }.firstOrNull { it is CertificatePinMismatchException }
                as? CertificatePinMismatchException
            if (cause != null) {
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
            // Skip to confirmed server resume offset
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
     * - Replaces ONLY `utterance` segments (NEVER wiping `keyframe` segments or their cascaded faces!)
     * - Tracks per-stage `ProcessingStatusEntity` (`pc_embedding`, `pc_ocr`, `pc_speech`, `pc_hd_upgrade`)
     * - Promotes `indexTier = "pc_hd"` ONLY when real AI output actually succeeded (so missing/failed PC engines remain retryable!)
     * - Runs `reconcileFaceCorrectionsInTransaction` and `rebuildFtsInTransaction` inside the SAME transaction!
     */
    internal suspend fun commitDeltaAtomically(
        batchId: String,
        deviceId: String,
        deltaDigest: String,
        deltaJson: JSONObject
    ): DeltaCommitResult {
        val now = repository.nowUtcIso()
        var upgradedCount = 0
        var incompleteCount = 0
        var totalProcessed = 0

        repository.database.withTransaction {
            val items = deltaJson.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val obj = items.getJSONObject(i)
                val fileHash = obj.optString("file_hash", "")
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue

                // Pre-commit privacy check: never commit searchable data for newly excluded albums
                if (repository.dao.countEligibleCopiesForMedia(existing.id) == 0) continue
                totalProcessed++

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

                // Record truthful per-stage PC processing status
                val errorSummary = buildList {
                    if (errorsArr != null) {
                        for (eIdx in 0 until errorsArr.length()) {
                            val msg = errorsArr.optString(eIdx).trim()
                            if (msg.isNotBlank()) add(msg)
                        }
                    }
                }.joinToString("; ").takeIf { it.isNotBlank() }

                if (stagesObj != null) {
                    val stageKeys = stagesObj.keys()
                    while (stageKeys.hasNext()) {
                        val stageName = stageKeys.next()
                        val stVal = stagesObj.optString(stageName, "skipped")
                        repository.dao.upsertProcessingStatus(
                            ProcessingStatusEntity(
                                mediaId = existing.id,
                                stage = "pc_$stageName",
                                state = stVal,
                                producerVersion = "pc_companion_v2",
                                settingsDigest = batchId,
                                reason = if (stVal == "failed") errorSummary else null,
                                updatedAt = now
                            )
                        )
                    }
                }

                var producedRealOutput = false

                // Persist shared-space vector if valid & non-empty (supports float array OR base64 float32)
                val decodedFloats: FloatArray? = when {
                    vecArr != null && vecArr.length() > 0 ->
                        FloatArray(vecArr.length()) { idx -> vecArr.getDouble(idx).toFloat() }
                    vecB64 != null ->
                        runCatching { EmbeddingGemmaEngine.base64ToFloatArray(vecB64) }
                            .getOrNull()
                            ?.takeIf { it.isNotEmpty() }
                    else -> null
                }
                if (decodedFloats != null && decodedFloats.isNotEmpty()) {
                    val vecModel = obj.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
                    repository.dao.upsertEmbedding(
                        MediaEmbeddingEntity(
                            mediaId = existing.id,
                            segmentId = null,
                            modality = if (existing.mediaType == "video") "text" else "image",
                            modelId = vecModel,
                            dims = decodedFloats.size,
                            vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(decodedFloats),
                            updatedAt = now
                        )
                    )
                    producedRealOutput = true
                }

                // Replace ONLY utterance segments — NEVER delete keyframe segments (which cascade-delete faces!)
                if (utterancesArr != null && utterancesArr.length() > 0) {
                    repository.dao.deleteSegmentsByTypeForMedia(existing.id, "utterance")
                    for (u in 0 until utterancesArr.length()) {
                        val uObj = utterancesArr.getJSONObject(u)
                        val transcript = uObj.optString("transcript", uObj.optString("text", "")).trim()
                        if (transcript.isNotBlank()) {
                            repository.dao.insertVideoSegment(
                                VideoSegmentEntity(
                                    mediaId = existing.id,
                                    segmentType = "utterance",
                                    startSec = uObj.optDouble("start_sec", 0.0),
                                    endSec = uObj.optDouble("end_sec", 1.0),
                                    transcript = transcript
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
                if (speechCompletedSilently) {
                    producedRealOutput = true
                }

                val explicitFlag = if (obj.has("ai_upgraded")) obj.optBoolean("ai_upgraded", false) else producedRealOutput
                val actuallyUpgraded = explicitFlag && producedRealOutput

                val nextIndexTier = if (actuallyUpgraded) "pc_hd" else existing.indexTier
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
                        state = if (actuallyUpgraded) "done" else "retry_needed",
                        producerVersion = "pc_companion_v2",
                        settingsDigest = batchId,
                        reason = if (actuallyUpgraded) null else (errorSummary ?: "No PC AI engines produced output"),
                        updatedAt = now
                    )
                )

                repository.reconcileFaceCorrectionsInTransaction(existing.fileHash, now)
                repository.rebuildFtsInTransaction(existing.id)

                if (actuallyUpgraded) upgradedCount++ else incompleteCount++
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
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
            incompleteCount = incompleteCount,
            totalProcessed = totalProcessed
        )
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
        return OkHttpClient.Builder()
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
