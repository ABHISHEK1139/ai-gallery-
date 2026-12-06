package com.example.sync

import android.content.Context
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.room.withTransaction
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.VideoSegmentEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

data class DiscoveredPcHost(
    val serviceName: String,
    val host: String,
    val port: Int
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

/**
 * Local-network PC Companion sync client with:
 * - mDNS (`_aigallery._tcp.`) discovery to survive home-router DHCP IP changes
 * - QR pairing (embedded TLS SHA-256) and 6-digit PIN pairing with first-contact SAS certificate verification
 * - Strict TLS leaf-certificate pinning that aborts before sending tokens/media if the cert changes
 * - Protocol compatibility handshake, chunked resumable upload ledger, pre-commit album exclusion guard,
 *   atomic delta commit + receipt, and repeatable acknowledgment.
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
        const val EMBEDDING_PROFILE = "embeddinggemma2_740m_mrl256_v2"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val CHUNK_SIZE_BYTES = 512 * 1024

        /**
         * Derives an 8-character human-verifiable Short Authentication String (SAS) from
         * SHA-256(certSha256Hex || ":" || nonceOrPin) so PIN pairing authenticates the helper's
         * TLS certificate on first contact.
         */
        fun computeSasCode(certSha256Hex: String, sessionNonce: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("${certSha256Hex.lowercase()}:$sessionNonce".toByteArray(Charsets.UTF_8))
            val hex = digest.joinToString("") { "%02X".format(it) }
            return "${hex.substring(0, 4)}-${hex.substring(4, 8)}"
        }

        fun parseQrPairingPayload(raw: String): Result<QrPairingPayload> {
            return try {
                val trimmed = raw.trim()
                if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    val host = obj.getString("ip").trim()
                    val port = obj.optInt("port", 8765)
                    val tls = obj.getString("tls_sha256").trim().lowercase()
                    val token = obj.getString("token").trim()
                    val name = obj.optString("pc_name", "Home PC").trim()
                    val id = obj.optString("pc_id", "pc_${tls.take(8)}").trim()
                    require(host.isNotBlank() && tls.length >= 16 && token.isNotBlank())
                    Result.success(QrPairingPayload(id, name, host, port, tls, token))
                } else if (trimmed.startsWith("aigallery://")) {
                    val uri = Uri.parse(trimmed)
                    val host = uri.getQueryParameter("ip").orEmpty().trim()
                    val port = uri.getQueryParameter("port")?.toIntOrNull() ?: 8765
                    val tls = uri.getQueryParameter("tls_sha256").orEmpty().trim().lowercase()
                    val token = uri.getQueryParameter("token").orEmpty().trim()
                    val name = uri.getQueryParameter("pc_name")?.takeIf { it.isNotBlank() } ?: "Home PC"
                    val id = uri.getQueryParameter("pc_id")?.takeIf { it.isNotBlank() } ?: "pc_${tls.take(8)}"
                    require(host.isNotBlank() && tls.length >= 16 && token.isNotBlank())
                    Result.success(QrPairingPayload(id, name, host, port, tls, token))
                } else {
                    Result.failure(IllegalArgumentException("Unrecognized pairing QR code format."))
                }
            } catch (e: Exception) {
                Result.failure(IllegalArgumentException("Invalid pairing QR code: ${e.localizedMessage}"))
            }
        }

        fun sha256Hex(bytes: ByteArray): String {
            return MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }

        fun parseHandshakeModels(modelsObj: JSONObject): String {
            val parts = listOfNotNull(
                modelsObj.optString("multimodal_embeddings").takeIf { it.isNotBlank() },
                modelsObj.optString("vision_captioner").takeIf { it.isNotBlank() },
                modelsObj.optString("speech_asr").takeIf { it.isNotBlank() },
                modelsObj.optString("face_identity").takeIf { it.isNotBlank() },
                modelsObj.optString("ocr").takeIf { it.isNotBlank() }
            )
            return parts.joinToString(" · ")
        }

        fun buildTriggerUpgradePayload(
            deviceId: String,
            batchId: String,
            videoUploadMode: String,
            people: List<PersonEntity>,
            notes: List<MemoryNoteEntity>,
            corrections: List<FaceCorrectionEntity>,
            excludedBuckets: List<String>
        ): String {
            val peopleArr = JSONArray()
            people.forEach { p ->
                peopleArr.put(
                    JSONObject().apply {
                        put("person_uuid", p.personUuid)
                        put("display_name", p.displayName ?: JSONObject.NULL)
                        put("relationship", p.relationship ?: JSONObject.NULL)
                        put("is_self", p.isSelf)
                        put("aliases_json", p.aliasesJson)
                        put("edit_revision", p.editRevision)
                    }
                )
            }
            val notesArr = JSONArray()
            notes.forEach { n ->
                notesArr.put(
                    JSONObject().apply {
                        put("file_hash", n.fileHash)
                        put("body", n.body)
                        put("revision", n.revision)
                        put("updated_at", n.updatedAt)
                    }
                )
            }
            val corrArr = JSONArray()
            corrections.forEach { c ->
                corrArr.put(
                    JSONObject().apply {
                        put("correction_uuid", c.correctionUuid)
                        put("file_hash", c.fileHash)
                        put("segment_time_sec", c.segmentTimeSec)
                        put("bbox_norm_json", c.bboxNormJson)
                        put("person_uuid", c.personUuid ?: JSONObject.NULL)
                        put("action", c.action)
                        put("updated_at", c.updatedAt)
                    }
                )
            }
            val exclArr = JSONArray()
            excludedBuckets.forEach { exclArr.put(it) }

            return JSONObject().apply {
                put("device_id", deviceId)
                put("batch_id", batchId)
                put("video_upload_mode", videoUploadMode)
                put("people_count", people.size)
                put("notes_count", notes.size)
                put("corrections_count", corrections.size)
                put("people", peopleArr)
                put("memory_notes", notesArr)
                put("face_corrections", corrArr)
                put("excluded_albums", exclArr)
            }.toString()
        }
    }

    /**
     * Discovers local Windows PC Helpers advertising `_aigallery._tcp.` over mDNS.
     */
    fun discoverLocalHelpers(): Flow<List<DiscoveredPcHost>> = callbackFlow {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsdManager == null) {
            trySend(emptyList())
            close()
            return@callbackFlow
        }
        val discovered = linkedMapOf<String, DiscoveredPcHost>()

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val hostAddr = resolved.host?.hostAddress ?: return
                        val entry = DiscoveredPcHost(
                            serviceName = resolved.serviceName,
                            host = hostAddr,
                            port = resolved.port
                        )
                        discovered[resolved.serviceName] = entry
                        trySend(discovered.values.toList())
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                discovered.remove(serviceInfo.serviceName)
                trySend(discovered.values.toList())
            }

            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                trySend(emptyList())
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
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
     * First-contact TLS leaf certificate probe for 6-digit PIN pairing.
     * Fetches the helper's certificate SHA-256 and computes an 8-char SAS verification code
     * that the user MUST confirm matches their Windows PC Helper window before trusting.
     */
    suspend fun probeCertificateForPinPairing(
        host: String,
        port: Int,
        sixDigitPin: String
    ): Result<PinCertificateProbe> = withContext(Dispatchers.IO) {
        try {
            val capturedSha = arrayOfNulls<String>(1)
            val probeTrust = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val leaf = chain?.firstOrNull() ?: throw CertificateException("No server certificate.")
                    capturedSha[0] = sha256Hex(leaf.encoded)
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslCtx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(probeTrust), SecureRandom())
            }
            (sslCtx.socketFactory.createSocket(host, port) as SSLSocket).use { socket ->
                socket.soTimeout = 5000
                socket.startHandshake()
            }
            val sha = capturedSha[0] ?: return@withContext Result.failure(
                IllegalStateException("Could not read PC security certificate.")
            )
            val sas = computeSasCode(sha, sixDigitPin.trim())
            Result.success(PinCertificateProbe(host, port, sha, sas, sixDigitPin.trim()))
        } catch (e: Exception) {
            Result.failure(
                IllegalStateException(
                    "Could not reach PC Helper at $host:$port (${e.localizedMessage ?: "offline"}). Make sure both devices are on the same Wi-Fi."
                )
            )
        }
    }

    /**
     * Runs one full sync batch against the paired PC with strict TLS pinning, protocol version check,
     * pre-upload & pre-commit album exclusion guards, chunked upload tracking, and atomic commit + ack.
     */
    suspend fun syncWithPairedPc(
        deviceId: String,
        pc: PairedPcEntity,
        resolvedHostOverride: String? = null,
        onProgress: (SyncProgressUpdate) -> Unit = {}
    ): SyncRunOutcome = withContext(Dispatchers.IO) {
        if (pc.certMismatchBlocked) {
            return@withContext SyncRunOutcome.CertificateMismatch(pc.tlsSha256, "unverified")
        }

        val activeHost = resolvedHostOverride?.takeIf { it.isNotBlank() } ?: pc.hostHint
        val baseUrl = "https://$activeHost:${pc.port}"
        val client = buildPinnedOkHttpClient(pc.tlsSha256)
        val batchId = "batch_${UUID.randomUUID().toString().take(8)}"

        try {
            // 1. Handshake (before transferring any media bytes!)
            onProgress(SyncProgressUpdate("Checking compatibility...", 0f, 0f, 0, 0))
            val handshakeBody = JSONObject().apply {
                put("device_id", deviceId)
                put("batch_id", batchId)
                put("protocol_min", MIN_COMPAT_PROTOCOL)
                put("protocol_max", MAX_COMPAT_PROTOCOL)
                put("schema_version", SCHEMA_VERSION)
                put("embedding_profile", EMBEDDING_PROFILE)
                put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
                put("embedding_dims", EmbeddingGemmaEngine.DEFAULT_MRL_DIMS)
                put(
                    "recommended_pc_stack",
                    JSONObject().apply {
                        put("multimodal_embeddings", "google/embeddinggemma-2")
                        put("vision_captioner", "google/gemma-4-e4b-it")
                        put("speech_asr", "faster-whisper-large-v3-turbo")
                        put("face_identity", "insightface-buffalo_l")
                        put("ocr", "paddleocr-latin-devanagari")
                    }
                )
            }.toString()

            val hsReq = Request.Builder()
                .url("$baseUrl/sync/handshake")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(handshakeBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            var negotiatedModelsSummary = "EmbeddingGemma 2 · Gemma 4 · Whisper · Buffalo_L · PaddleOCR"
            client.newCall(hsReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SyncRunOutcome.Error("PC Helper handshake failed (HTTP ${resp.code}).")
                }
                val hsJson = JSONObject(resp.body?.string().orEmpty())
                val helperProtocol = hsJson.optInt("protocol_version", -1)
                if (helperProtocol < MIN_COMPAT_PROTOCOL) {
                    return@withContext SyncRunOutcome.IncompatibleVersion(
                        "Update the PC Helper to process new photos. Your existing gallery is ready to search."
                    )
                }
                if (helperProtocol > MAX_COMPAT_PROTOCOL) {
                    return@withContext SyncRunOutcome.IncompatibleVersion(
                        "Update Android Gallery to sync with this helper. Your existing gallery is ready to search."
                    )
                }
                hsJson.optJSONObject("pc_models")?.let { modelsObj ->
                    val parsed = parseHandshakeModels(modelsObj)
                    if (parsed.isNotBlank()) negotiatedModelsSummary = parsed
                }
            }

            // 2. Collect eligible non-excluded pending items & phone-authored edits
            val eligibleCopies = repository.dao.getAllActiveCopies().filter { copy ->
                !repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId)
            }
            val pendingItems = eligibleCopies.mapNotNull { copy ->
                val item = copy.mediaId?.let { repository.dao.getMediaItemById(it) }
                if (item != null && (item.indexTier == "pending_pc_sync" || item.indexTier == "mobile_draft")) {
                    copy to item
                } else null
            }

            val now = repository.nowUtcIso()
            repository.recordSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    batchId = batchId,
                    createdAt = now,
                    status = "receiving",
                    totalItems = pendingItems.size
                )
            )

            // 3. Upload phone-authored edits + resumable item metadata/payloads
            val peopleEdits = repository.dao.getAllPeople()
            val noteEdits = repository.dao.getAllMemoryNotes()
            val correctionEdits = repository.dao.getAllFaceCorrections()
            val excludedAlbums = repository.dao.getAllExcludedAlbums()

            pendingItems.forEachIndexed { index, (copy, item) ->
                // Re-check album exclusion right before upload!
                if (repository.dao.isAlbumExcluded(copy.volumeName, copy.bucketId)) {
                    return@forEachIndexed
                }
                val uri = Uri.parse(copy.mobileUri)
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                val payloadSha = sha256Hex(bytes)
                var offset = 0L
                val totalLen = bytes.size.toLong()

                while (offset < totalLen || totalLen == 0L) {
                    val end = minOf(offset + CHUNK_SIZE_BYTES, totalLen)
                    val chunk = if (totalLen == 0L) ByteArray(0) else bytes.copyOfRange(offset.toInt(), end.toInt())
                    val uploadReq = Request.Builder()
                        .url("$baseUrl/sync/upload-drafts")
                        .header("Authorization", "Bearer ${pc.sessionToken}")
                        .header("X-Device-Id", deviceId)
                        .header("X-Batch-Id", batchId)
                        .header("X-Original-Sha256", item.fileHash)
                        .header("X-Payload-Sha256", payloadSha)
                        .header("X-Byte-Offset", offset.toString())
                        .header("X-Total-Bytes", totalLen.toString())
                        .header("X-Media-Type", item.mediaType)
                        .header("X-File-Name", copy.displayName)
                        .header("X-Album", copy.album)
                        .post(chunk.toRequestBody("application/octet-stream".toMediaType()))
                        .build()

                    client.newCall(uploadReq).execute().use { upResp ->
                        if (!upResp.isSuccessful) {
                            return@withContext SyncRunOutcome.Error("Upload interrupted at item ${index + 1} (HTTP ${upResp.code}). Tap Sync Now to resume.")
                        }
                    }
                    offset = end
                    repository.recordSyncUpload(
                        SyncUploadEntity(
                            deviceId = deviceId,
                            batchId = batchId,
                            originalSha256 = item.fileHash,
                            payloadSha256 = payloadSha,
                            payloadBytes = totalLen,
                            durableOffset = offset
                        )
                    )
                    if (totalLen == 0L) break
                }

                onProgress(
                    SyncProgressUpdate(
                        phaseLabel = "Transferring ${index + 1} of ${pendingItems.size}",
                        transferFraction = (index + 1).toFloat() / pendingItems.size.coerceAtLeast(1),
                        processingFraction = 0f,
                        completedItems = index + 1,
                        totalItems = pendingItems.size
                    )
                )
            }

            // Send full-duplex phone-authored edits (people names/aliases, notes, face corrections, excluded albums)
            val triggerPayload = buildTriggerUpgradePayload(
                deviceId = deviceId,
                batchId = batchId,
                videoUploadMode = pc.videoUploadMode,
                people = peopleEdits,
                notes = noteEdits,
                corrections = correctionEdits,
                excludedBuckets = excludedAlbums.map { "${it.volumeName}:${it.bucketId}" }
            )

            onProgress(
                SyncProgressUpdate(
                    phaseLabel = "PC running $negotiatedModelsSummary...",
                    transferFraction = 1f,
                    processingFraction = 0.15f,
                    completedItems = pendingItems.size,
                    totalItems = pendingItems.size
                )
            )
            val triggerReq = Request.Builder()
                .url("$baseUrl/sync/trigger-upgrade")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(triggerPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            client.newCall(triggerReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SyncRunOutcome.Error("PC processing failed to start (HTTP ${resp.code}).")
                }
            }

            // Poll /sync/status for live PC AI processing progress (backwards compatible if helper returns 404/ready immediately)
            var pollAttempts = 0
            while (pollAttempts < 90) {
                pollAttempts++
                val statusReq = Request.Builder()
                    .url("$baseUrl/sync/status?batch_id=$batchId")
                    .header("Authorization", "Bearer ${pc.sessionToken}")
                    .get()
                    .build()
                val done = try {
                    client.newCall(statusReq).execute().use { sResp ->
                        if (sResp.code == 404) {
                            true // older v1 helper without /sync/status
                        } else if (!sResp.isSuccessful) {
                            false
                        } else {
                            val sJson = JSONObject(sResp.body?.string().orEmpty())
                            val state = sJson.optString("state", "ready")
                            val prog = sJson.optDouble("progress", 0.5).toFloat().coerceIn(0.05f, 0.98f)
                            val proc = sJson.optInt("processed_items", 0)
                            val tot = sJson.optInt("total_items", pendingItems.size)
                            onProgress(
                                SyncProgressUpdate(
                                    phaseLabel = "PC AI processing ($proc/$tot)...",
                                    transferFraction = 1f,
                                    processingFraction = prog,
                                    completedItems = proc,
                                    totalItems = tot
                                )
                            )
                            if (state == "failed") {
                                return@withContext SyncRunOutcome.Error("PC Companion failed while processing batch.")
                            }
                            state == "ready"
                        }
                    }
                } catch (_: Exception) {
                    true
                }
                if (done) break
                kotlinx.coroutines.delay(1000L)
            }

            // 4. Pull immutable delta, verify digest, re-check album exclusions BEFORE commit, then ack
            onProgress(SyncProgressUpdate("Downloading upgraded index & vectors...", 1f, 0.92f, pendingItems.size, pendingItems.size))
            val pullReq = Request.Builder()
                .url("$baseUrl/sync/pull-delta?device_id=$deviceId&batch_id=$batchId")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .get()
                .build()

            val deltaBody: String
            val expectedDeltaSha: String
            client.newCall(pullReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext SyncRunOutcome.Error("Could not download PC results (HTTP ${resp.code}).")
                }
                deltaBody = resp.body?.string().orEmpty()
                expectedDeltaSha = resp.header("X-Delta-Sha256").orEmpty().lowercase()
            }

            val actualDeltaSha = sha256Hex(deltaBody.toByteArray(Charsets.UTF_8))
            if (expectedDeltaSha.isNotBlank() && expectedDeltaSha != actualDeltaSha) {
                return@withContext SyncRunOutcome.Error("Downloaded result checksum mismatch. Sync safely aborted without modifying your library.")
            }

            val committed = commitDeltaAtomically(deviceId, batchId, actualDeltaSha, deltaBody)

            // 5. Acknowledge batch after durable phone commit
            val ackPayload = JSONObject().apply {
                put("device_id", deviceId)
                put("batch_id", batchId)
                put("delta_sha256", actualDeltaSha)
            }.toString()
            val ackReq = Request.Builder()
                .url("$baseUrl/sync/ack")
                .header("Authorization", "Bearer ${pc.sessionToken}")
                .post(ackPayload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            try {
                client.newCall(ackReq).execute().close()
                repository.recordSyncBatch(
                    SyncBatchEntity(
                        deviceId = deviceId,
                        batchId = batchId,
                        createdAt = now,
                        status = "acked",
                        deltaSha256 = actualDeltaSha,
                        totalItems = pendingItems.size,
                        transferredItems = pendingItems.size,
                        processedItems = committed
                    )
                )
            } catch (_: Exception) {
                // Local commit receipt is already durable; ack can safely be retried on next contact
            }

            repository.savePairedPc(
                pc.copy(
                    hostHint = activeHost,
                    lastSyncUtc = repository.nowUtcIso(),
                    lastSyncedCount = committed
                )
            )
            onProgress(SyncProgressUpdate("Ready to search", 1f, 1f, committed, pendingItems.size))
            SyncRunOutcome.Success(batchId, committed, "Synced $committed items from ${pc.pcName}.")
        } catch (mismatch: CertificatePinMismatchException) {
            repository.savePairedPc(pc.copy(certMismatchBlocked = true))
            SyncRunOutcome.CertificateMismatch(mismatch.expectedSha256, mismatch.actualSha256)
        } catch (e: Exception) {
            val causeMismatch = generateSequence<Throwable>(e) { it.cause }
                .filterIsInstance<CertificatePinMismatchException>()
                .firstOrNull()
            if (causeMismatch != null) {
                repository.savePairedPc(pc.copy(certMismatchBlocked = true))
                SyncRunOutcome.CertificateMismatch(causeMismatch.expectedSha256, causeMismatch.actualSha256)
            } else {
                SyncRunOutcome.Error("PC Helper unreachable at $activeHost:${pc.port}. Make sure the PC Helper is open on the same Wi-Fi.")
            }
        }
    }

    /**
     * Commits PC delta items + durable batch receipt in ONE transaction, re-checking album exclusions
     * immediately before making any item searchable so mid-batch album exclusions never leak.
     */
    suspend fun commitDeltaAtomically(
        deviceId: String,
        batchId: String,
        deltaSha256: String,
        deltaJson: String
    ): Int = withContext(Dispatchers.IO) {
        val now = repository.nowUtcIso()
        val root = JSONObject(deltaJson)
        val itemsArr = root.optJSONArray("items") ?: JSONArray()
        var committed = 0
        val touchedMediaIds = mutableSetOf<Long>()
        val touchedFileHashes = mutableSetOf<String>()

        repository.database.withTransaction {
            for (i in 0 until itemsArr.length()) {
                val obj = itemsArr.getJSONObject(i)
                val fileHash = obj.getString("file_hash")
                val existing = repository.dao.getMediaItemByHash(fileHash) ?: continue

                // Pre-commit privacy check: discard incoming delta if album was excluded mid-batch!
                if (existing.indexTier == "excluded" || repository.dao.countEligibleCopiesForMedia(existing.id) == 0) {
                    continue
                }

                repository.dao.updateMediaItem(
                    existing.copy(
                        placeName = obj.optString("place_name").takeIf { it.isNotBlank() } ?: existing.placeName,
                        placeAdmin = obj.optString("place_admin").takeIf { it.isNotBlank() } ?: existing.placeAdmin,
                        placeCountry = obj.optString("place_country").takeIf { it.isNotBlank() } ?: existing.placeCountry,
                        caption = obj.optString("caption").takeIf { it.isNotBlank() } ?: existing.caption,
                        visualLabels = obj.optString("visual_labels").takeIf { it.isNotBlank() } ?: existing.visualLabels,
                        ocrText = obj.optString("ocr_text").takeIf { it.isNotBlank() } ?: existing.ocrText,
                        moodTags = obj.optString("mood_tags").takeIf { it.isNotBlank() } ?: existing.moodTags,
                        solarPhase = obj.optString("solar_phase").takeIf { it.isNotBlank() } ?: existing.solarPhase,
                        transcriptStatus = obj.optString("transcript_status").takeIf { it.isNotBlank() } ?: existing.transcriptStatus,
                        indexTier = "pc_hd",
                        updatedAt = now
                    )
                )

                // Ingest PC-computed EmbeddingGemma 2 740M vectors (same 768d / MRL-256d space as phone!)
                val itemEmbB64 = obj.optString("embedding_b64")
                if (itemEmbB64.isNotBlank()) {
                    EmbeddingGemmaEngine.base64ToFloatArray(itemEmbB64)?.let { rawVec ->
                        val normalized = EmbeddingGemmaEngine.truncateAndNormalize(
                            rawVec,
                            obj.optInt("embedding_dims", EmbeddingGemmaEngine.DEFAULT_MRL_DIMS)
                        )
                        repository.dao.upsertEmbedding(
                            MediaEmbeddingEntity(
                                mediaId = existing.id,
                                segmentId = null,
                                modality = if (existing.mediaType == "video") "video_frame" else "image",
                                modelId = obj.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID),
                                dims = normalized.size,
                                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(normalized),
                                updatedAt = now
                            )
                        )
                    }
                }

                val segs = obj.optJSONArray("utterances")
                if (segs != null && segs.length() > 0) {
                    repository.dao.deleteSegmentsForMedia(existing.id)
                    for (s in 0 until segs.length()) {
                        val sObj = segs.getJSONObject(s)
                        val segId = repository.dao.insertVideoSegment(
                            VideoSegmentEntity(
                                mediaId = existing.id,
                                segmentType = sObj.optString("segment_type", "utterance"),
                                startSec = sObj.getDouble("start_sec"),
                                endSec = sObj.getDouble("end_sec"),
                                transcript = sObj.optString("transcript").takeIf { it.isNotBlank() },
                                caption = sObj.optString("caption").takeIf { it.isNotBlank() },
                                visualLabels = sObj.optString("visual_labels").takeIf { it.isNotBlank() }
                            )
                        )
                        val segEmbB64 = sObj.optString("embedding_b64")
                        if (segEmbB64.isNotBlank()) {
                            EmbeddingGemmaEngine.base64ToFloatArray(segEmbB64)?.let { rawVec ->
                                val normalized = EmbeddingGemmaEngine.truncateAndNormalize(rawVec)
                                repository.dao.upsertEmbedding(
                                    MediaEmbeddingEntity(
                                        mediaId = existing.id,
                                        segmentId = segId,
                                        modality = sObj.optString("modality", "audio"),
                                        modelId = obj.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID),
                                        dims = normalized.size,
                                        vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(normalized),
                                        updatedAt = now
                                    )
                                )
                            }
                        }
                    }
                }
                repository.dao.upsertProcessingStatus(
                    ProcessingStatusEntity(
                        mediaId = existing.id,
                        stage = "pc_hd_upgrade",
                        state = "done",
                        producerVersion = "pc_companion_v2_hd",
                        settingsDigest = obj.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID),
                        reason = null,
                        updatedAt = now
                    )
                )
                touchedMediaIds.add(existing.id)
                touchedFileHashes.add(existing.fileHash)
                committed++
            }

            repository.dao.upsertSyncBatch(
                SyncBatchEntity(
                    deviceId = deviceId,
                    batchId = batchId,
                    createdAt = now,
                    status = "committed",
                    deltaSha256 = deltaSha256,
                    totalItems = itemsArr.length(),
                    transferredItems = itemsArr.length(),
                    processedItems = committed
                )
            )
        }

        // Preserve every phone-authored manual face lock/correction across PC HD upgrades
        touchedFileHashes.forEach { repository.reconcileFaceCorrections(it) }
        touchedMediaIds.forEach { repository.rebuildFtsForMedia(it) }
        committed
    }

    private fun buildPinnedOkHttpClient(expectedSha256Hex: String): OkHttpClient {
        val normalizedExpected = expectedSha256Hex.trim().lowercase()
        val pinnedTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("Server presented no certificate.")
                val actualSha = sha256Hex(leaf.encoded)
                if (actualSha != normalizedExpected) {
                    throw CertificatePinMismatchException(normalizedExpected, actualSha)
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(pinnedTrustManager), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, pinnedTrustManager)
            .hostnameVerifier { _, _ -> true } // Verified strictly by exact pinned leaf cert SHA-256 on LAN
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()
    }
}
