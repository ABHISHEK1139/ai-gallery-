package com.example.sync

import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.AuthorizedPersonReferenceRow
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonEntity
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.min

/**
 * Negotiated Protocol v3 server capabilities parsed from `POST /sync/handshake`.
 */
data class PcHandshakeCapabilities(
    val protocolVersion: Int = 3,
    val pcId: String = "",
    val pcName: String = "Home PC",
    val libraryId: String = "",
    val embeddingModel: String = EmbeddingGemmaEngine.MODEL_ID,
    val embeddingRevision: String = EmbeddingGemmaEngine.MODEL_REVISION,
    val embeddingHubRevision: String = EmbeddingGemmaEngine.HUB_REVISION,
    val embeddingDimensions: Int = EmbeddingGemmaEngine.FULL_DIMS,
    val maxBatchFiles: Int = PcSyncClient.SAFE_BATCH_MAX_FILES,
    val maxBatchBytes: Long = PcSyncClient.SAFE_BATCH_MAX_BYTES,
    val maxFileBytes: Long = PcSyncClient.DEFAULT_MAX_FILE_BYTES,
    val maxChunkBytes: Int = PcSyncV3Protocol.DEFAULT_CHUNK_BYTES,
    val maxOpenBatchesPerMember: Int = 4,
    val imageGroupItems: Int = 64,
    val videoGroupItems: Int = 8,
    val imageBatchBytes: Long = 256L * 1024L * 1024L,
    val videoBatchBytes: Long = 1024L * 1024L * 1024L,
    val uploadBufferMaxBytes: Long = 2L * 1024L * 1024L * 1024L,
    val uploadBufferFreeBytes: Long = 2L * 1024L * 1024L * 1024L,
    val uploadBufferPrefetchLowBytes: Long = 512L * 1024L * 1024L,
    val identityVersion: Int = 0,
    val referencePhotosPerPerson: Int = PcSyncClient.DEFAULT_MAX_REFS_PER_PERSON,
    val needsPeopleBootstrap: Boolean = false,
    val supportsV3IdentityState: Boolean = true,
    val supportsV3Plan: Boolean = true,
    val availableModels: Map<String, Boolean>? = null,
    val batchResumed: Boolean = false,
    val batchState: String = "uploading",
    val pcSelfHealingSummary: String? = null
)

data class PcPlanItemResult(
    val fileHash: String,
    val missingStages: List<String>,
    val cachedStages: List<String>,
    val needsUpload: Boolean
)

data class PlannedMediaBatch(
    val batchId: String,
    val mediaType: String, // "cache_only" | "image" | "video"
    val cacheOnly: Boolean,
    val items: List<Pair<MediaItemEntity, MediaCopyEntity>>
)

sealed interface ChunkUploadResult {
    data class Uploaded(val bytesUploaded: Long) : ChunkUploadResult
    data class BufferFull(val retryAfterSec: Int, val detail: String) : ChunkUploadResult
    data class BatchExceedsBuffer(val detail: String) : ChunkUploadResult
    data class FileExceedsBuffer(val detail: String) : ChunkUploadResult
    data class Aborted(val detail: String) : ChunkUploadResult
    data class Failed(val code: Int, val detail: String) : ChunkUploadResult
}

/**
 * Pure Protocol v3 contract helpers shared by [PcSyncClient] and cross-side contract tests:
 * - Handshake capability negotiation (`protocol_version = 3`, 768D EmbeddingGemma 2)
 * - Bulk `/sync/plan` response parsing
 * - Homogeneous photo-first, video-second batch planner with small first batch for rapid time-to-first-result
 * - Bounded `POST /sync/identity-decisions` payload builder with image `timestamp_sec = null` parity
 */
object PcSyncV3Protocol {
    const val PROTOCOL_VERSION = 3
    const val DEFAULT_CHUNK_BYTES = 4 * 1024 * 1024 // 4 MiB LAN chunk for high throughput
    const val MIN_CHUNK_BYTES = 256 * 1024
    const val FIRST_IMAGE_BATCH_ITEMS = 8
    const val FIRST_VIDEO_BATCH_ITEMS = 1
    const val PLAN_PAGE_SIZE = 5_000
    const val IDENTITY_STATE_PAGE_LIMIT = 200
    const val IDENTITY_DECISIONS_MAX_REQUEST_BYTES = 2 * 1024 * 1024

    fun parseHandshakeCapabilities(
        json: JSONObject,
        pc: PairedPcEntity,
        availableModels: Map<String, Boolean>?
    ): PcHandshakeCapabilities {
        val proto = json.optInt("protocol_version", 1)
        val capsArr = json.optJSONArray("capabilities")
        val capSet = LinkedHashSet<String>()
        if (capsArr != null) {
            for (i in 0 until capsArr.length()) {
                val c = capsArr.optString(i, "").trim()
                if (c.isNotBlank()) capSet.add(c)
            }
        }
        val mediaSched = json.optJSONObject("media_scheduling")
        val uploadBuf = json.optJSONObject("upload_buffer")
        val identitySync = json.optJSONObject("identity_sync")
        val selfHealing = json.optJSONObject("self_healing")

        val serverMaxChunk = json.optInt("max_chunk_bytes", DEFAULT_CHUNK_BYTES)
            .coerceIn(MIN_CHUNK_BYTES, 8 * 1024 * 1024)
        val maxOpenBatches = json.optInt("max_open_batches_per_member", 4).coerceIn(1, 8)
        val imageGroup = mediaSched?.optInt("image_group_items", 64)?.coerceIn(1, 250) ?: 64
        val videoGroup = mediaSched?.optInt("video_group_items", 8)?.coerceIn(1, 64) ?: 8
        val imageBatchBytes = mediaSched?.optLong("image_batch_bytes", 256L * 1024L * 1024L)
            ?.coerceAtLeast(16L * 1024L * 1024L) ?: (256L * 1024L * 1024L)
        val videoBatchBytes = mediaSched?.optLong("video_batch_bytes", 1024L * 1024L * 1024L)
            ?.coerceAtLeast(32L * 1024L * 1024L) ?: (1024L * 1024L * 1024L)
        val bufMax = uploadBuf?.optLong("max_bytes", PcSyncClient.SAFE_BATCH_MAX_BYTES)
            ?: PcSyncClient.SAFE_BATCH_MAX_BYTES
        val bufFree = uploadBuf?.optLong("free_bytes", bufMax) ?: bufMax
        val prefetchLow = uploadBuf?.optLong("prefetch_low_bytes", bufMax / 4L) ?: (bufMax / 4L)

        val identityVersion = identitySync?.optInt("identity_version", 0) ?: 0
        val refsPerPerson = identitySync?.optInt(
            "reference_photos_per_person",
            json.optInt("max_refs_per_person", PcSyncClient.DEFAULT_MAX_REFS_PER_PERSON)
        )?.coerceIn(1, 30) ?: PcSyncClient.DEFAULT_MAX_REFS_PER_PERSON

        val supportsV3Identity = proto >= 3 ||
            "identity_state_v1" in capSet ||
            "identity_decisions_v1" in capSet ||
            identitySync != null
        val supportsV3Plan = proto >= 3 || "stage_history_v1" in capSet

        val healSummary = selfHealing?.let { sh ->
            val dbHealth = sh.optString("db_health", "ok")
            val recoveredTasks = sh.optInt("recovered_tasks", 0)
            val recoveredBatches = sh.optInt("recovered_batches", 0)
            val gpuFallbacks = sh.optInt("gpu_fallbacks", 0)
            val reapedBatches = sh.optInt("reaped_batches", 0)
            val bits = mutableListOf<String>()
            if (dbHealth != "ok") bits.add("DB $dbHealth")
            if (recoveredTasks > 0) bits.add("$recoveredTasks task(s) recovered")
            if (recoveredBatches > 0) bits.add("$recoveredBatches batch(es) resumed")
            if (gpuFallbacks > 0) bits.add("$gpuFallbacks CPU fallback(s)")
            if (reapedBatches > 0) bits.add("$reapedBatches expired batch(es) cleaned")
            if (bits.isNotEmpty()) "PC self-healed: ${bits.joinToString(" · ")}" else "PC healthy"
        }

        return PcHandshakeCapabilities(
            protocolVersion = proto,
            pcId = json.optString("pc_id", pc.pcId).ifBlank { pc.pcId },
            pcName = json.optString("pc_name", pc.pcName).ifBlank { pc.pcName },
            libraryId = json.optString("library_id", json.optString("member_id", "")),
            embeddingModel = json.optString("embedding_model", EmbeddingGemmaEngine.MODEL_ID),
            embeddingRevision = json.optString("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION),
            embeddingHubRevision = json.optString("embedding_hub_revision", EmbeddingGemmaEngine.HUB_REVISION),
            embeddingDimensions = json.optInt("embedding_dimensions", EmbeddingGemmaEngine.FULL_DIMS),
            maxBatchFiles = json.optInt("max_batch_files", PcSyncClient.SAFE_BATCH_MAX_FILES).coerceIn(1, 500),
            maxBatchBytes = json.optLong("max_batch_bytes", PcSyncClient.SAFE_BATCH_MAX_BYTES)
                .coerceAtLeast(16L * 1024L * 1024L),
            maxFileBytes = json.optLong("max_file_bytes", PcSyncClient.DEFAULT_MAX_FILE_BYTES)
                .coerceAtLeast(10L * 1024L * 1024L),
            maxChunkBytes = min(serverMaxChunk, DEFAULT_CHUNK_BYTES),
            maxOpenBatchesPerMember = maxOpenBatches,
            imageGroupItems = imageGroup,
            videoGroupItems = videoGroup,
            imageBatchBytes = imageBatchBytes,
            videoBatchBytes = videoBatchBytes,
            uploadBufferMaxBytes = bufMax,
            uploadBufferFreeBytes = bufFree,
            uploadBufferPrefetchLowBytes = prefetchLow,
            identityVersion = identityVersion,
            referencePhotosPerPerson = refsPerPerson,
            needsPeopleBootstrap = json.optBoolean("needs_people_bootstrap", pc.lastSyncUtc == null),
            supportsV3IdentityState = supportsV3Identity,
            supportsV3Plan = supportsV3Plan,
            availableModels = availableModels,
            batchResumed = json.optBoolean("resumed", false),
            batchState = json.optString("state", "uploading"),
            pcSelfHealingSummary = healSummary
        )
    }

    fun parsePlanResponse(json: JSONObject): Map<String, PcPlanItemResult> {
        val arr = json.optJSONArray("items") ?: return emptyMap()
        val out = LinkedHashMap<String, PcPlanItemResult>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val hash = obj.optString("file_hash", "").trim()
            if (hash.isBlank()) continue
            val missing = mutableListOf<String>()
            val missingArr = obj.optJSONArray("missing_stages")
            if (missingArr != null) {
                for (m in 0 until missingArr.length()) {
                    val s = missingArr.optString(m, "").trim()
                    if (s.isNotBlank()) missing.add(s)
                }
            }
            val cached = mutableListOf<String>()
            val cachedArr = obj.optJSONArray("cached_stages")
            if (cachedArr != null) {
                for (c in 0 until cachedArr.length()) {
                    val s = cachedArr.optString(c, "").trim()
                    if (s.isNotBlank()) cached.add(s)
                }
            }
            val needsUpload = obj.optBoolean("needs_upload", missing.isNotEmpty())
            out[hash] = PcPlanItemResult(
                fileHash = hash,
                missingStages = missing,
                cachedStages = cached,
                needsUpload = needsUpload
            )
        }
        return out
    }

    /**
     * Groups work items into homogeneous batches matching the PC Companion's grouped-stage pipeline:
     * 1. Cache-only items (`needs_upload == false`) run first with zero byte uploads.
     * 2. Photos run before videos: first photo batch is capped at [FIRST_IMAGE_BATCH_ITEMS] (8) so
     *    results appear on the phone almost immediately, followed by steady-state photo groups up to
     *    negotiated [PcHandshakeCapabilities.imageGroupItems] and [PcHandshakeCapabilities.imageBatchBytes].
     * 3. Videos run next: first video batch is capped at [FIRST_VIDEO_BATCH_ITEMS] (1) for rapid
     *    time-to-first-video-result, followed by steady-state video groups up to negotiated limits.
     */
    fun planHomogeneousBatches(
        items: List<Pair<MediaItemEntity, MediaCopyEntity>>,
        planByHash: Map<String, PcPlanItemResult>,
        caps: PcHandshakeCapabilities,
        batchIdFactory: (Int, String) -> String
    ): List<PlannedMediaBatch> {
        if (items.isEmpty()) return emptyList()

        val cacheOnly = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        val photos = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        val videos = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()

        for (pair in items) {
            val plan = planByHash[pair.first.fileHash]
            if (plan != null && !plan.needsUpload) {
                cacheOnly.add(pair)
            } else if (pair.first.mediaType == "video") {
                videos.add(pair)
            } else {
                photos.add(pair)
            }
        }

        val batches = mutableListOf<PlannedMediaBatch>()
        var seq = 0

        if (cacheOnly.isNotEmpty()) {
            cacheOnly.chunked(caps.maxBatchFiles.coerceIn(1, 200)).forEach { chunk ->
                batches.add(
                    PlannedMediaBatch(
                        batchId = batchIdFactory(seq++, "cache"),
                        mediaType = "cache_only",
                        cacheOnly = true,
                        items = chunk
                    )
                )
            }
        }

        fun packGroup(
            source: List<Pair<MediaItemEntity, MediaCopyEntity>>,
            kind: String,
            firstCap: Int,
            steadyCap: Int,
            byteCap: Long
        ) {
            if (source.isEmpty()) return
            val effectiveByteCap = min(byteCap, caps.maxBatchBytes).coerceAtLeast(8L * 1024L * 1024L)
            var idx = 0
            var isFirst = true
            while (idx < source.size) {
                val maxItems = (if (isFirst) firstCap else steadyCap).coerceIn(1, caps.maxBatchFiles)
                val bucket = ArrayList<Pair<MediaItemEntity, MediaCopyEntity>>(min(maxItems, source.size - idx))
                var bytesAcc = 0L
                while (idx < source.size && bucket.size < maxItems) {
                    val candidate = source[idx]
                    val estBytes = candidate.second.sizeBytes.coerceAtLeast(256L * 1024L)
                    if (bucket.isNotEmpty() && bytesAcc + estBytes > effectiveByteCap) {
                        break
                    }
                    bucket.add(candidate)
                    bytesAcc += estBytes
                    idx++
                }
                batches.add(
                    PlannedMediaBatch(
                        batchId = batchIdFactory(seq++, kind),
                        mediaType = kind,
                        cacheOnly = false,
                        items = bucket
                    )
                )
                isFirst = false
            }
        }

        packGroup(
            source = photos,
            kind = "image",
            firstCap = FIRST_IMAGE_BATCH_ITEMS,
            steadyCap = caps.imageGroupItems,
            byteCap = caps.imageBatchBytes
        )
        packGroup(
            source = videos,
            kind = "video",
            firstCap = FIRST_VIDEO_BATCH_ITEMS,
            steadyCap = caps.videoGroupItems,
            byteCap = caps.videoBatchBytes
        )
        return batches
    }

    /**
     * Builds bounded JSON payloads for `POST /sync/identity-decisions` strictly conforming to
     * `pc-companion/ai_gallery_pc/identity.py` & `store.py`:
     * - People snapshots include `person_uuid`, `edit_revision`, `display_name`, `merged_into_uuid`,
     *   `is_ignored`, and `deleted`.
     * - Decisions include `decision_id`, `edit_revision`, `action` (`link|assign|reassign|reject`),
     *   `person_uuid`, `confirmed: true`, `deleted`, plus either immutable `observation_id` OR
     *   `(file_hash, bbox_norm, timestamp_sec, orientation)` where images ALWAYS use `timestamp_sec = null`
     *   so PC `_decision_matches` matches image observations cleanly.
     */
    fun buildIdentityDecisionRequests(
        peopleToSync: List<PersonEntity>,
        corrections: List<FaceCorrectionEntity>,
        referenceFacesByPersonUuid: Map<String, List<AuthorizedPersonReferenceRow>>,
        mediaTypeByHash: Map<String, String>,
        pcObservationsByHashAndBox: Map<String, List<PcObservationInventoryItem>>,
        maxRequestBytes: Int = IDENTITY_DECISIONS_MAX_REQUEST_BYTES
    ): List<JSONObject> {
        val peopleJsonList = peopleToSync.map { p ->
            JSONObject().apply {
                put("person_uuid", p.personUuid)
                put("edit_revision", p.editRevision.coerceAtLeast(1))
                put("display_name", p.displayName ?: JSONObject.NULL)
                put("merged_into_uuid", p.mergedIntoUuid ?: JSONObject.NULL)
                put("is_ignored", p.isIgnored)
                put("deleted", p.deleted)
            }
        }

        val decisionById = LinkedHashMap<String, JSONObject>()

        // 1. Explicit user corrections & rejections (highest precedence)
        for (c in corrections) {
            val isReverted = c.status == "reverted"
            val mappedAction = when (c.action.lowercase()) {
                "assign", "link" -> "assign"
                "reassign" -> "reassign"
                "reject", "unassign", "ignore" -> "reject"
                else -> "assign"
            }
            // Non-deleted PC decisions require a non-empty person_uuid
            if (!isReverted && c.personUuid.isNullOrBlank()) {
                continue
            }
            val bboxArr = runCatching { JSONArray(c.bboxNormJson) }.getOrNull()
            val matchedObsId = c.observationId?.takeIf { it.isNotBlank() }
                ?: matchPcObservationId(
                    fileHash = c.fileHash,
                    bboxNormJson = c.bboxNormJson,
                    startSec = c.segmentTimeSec,
                    mediaType = mediaTypeByHash[c.fileHash] ?: "image",
                    inventoryByHash = pcObservationsByHashAndBox
                )

            if (!isReverted && matchedObsId == null && (bboxArr == null || bboxArr.length() != 4)) {
                continue
            }

            val obj = JSONObject().apply {
                put("decision_id", c.correctionUuid)
                put("edit_revision", c.editRevision.coerceAtLeast(1))
                put("deleted", isReverted)
                if (!isReverted) {
                    put("action", mappedAction)
                    put("person_uuid", c.personUuid)
                    put("confirmed", true)
                    if (matchedObsId != null) {
                        put("observation_id", matchedObsId)
                    } else {
                        put("file_hash", c.fileHash)
                        put("bbox_norm", bboxArr)
                        val mediaType = mediaTypeByHash[c.fileHash] ?: "image"
                        if (mediaType == "video") {
                            put("timestamp_sec", c.segmentTimeSec.coerceAtLeast(0.0))
                        } else {
                            put("timestamp_sec", JSONObject.NULL)
                        }
                        put("orientation", 0)
                    }
                }
            }
            decisionById[c.correctionUuid] = obj
        }

        // 2. Confirmed reference faces (up to 15 diverse faces per named person)
        for ((personUuid, refs) in referenceFacesByPersonUuid) {
            for (r in refs) {
                val decisionId = r.decisionId?.takeIf { it.isNotBlank() } ?: "ref_${r.faceUuid}"
                if (decisionId in decisionById) continue
                val bboxArr = runCatching { JSONArray(r.bboxNormJson) }.getOrNull()
                val matchedObsId = r.observationId?.takeIf { it.isNotBlank() }
                    ?: matchPcObservationId(
                        fileHash = r.fileHash,
                        bboxNormJson = r.bboxNormJson,
                        startSec = r.segmentTimeSec,
                        mediaType = mediaTypeByHash[r.fileHash] ?: "image",
                        inventoryByHash = pcObservationsByHashAndBox
                    )
                if (matchedObsId == null && (bboxArr == null || bboxArr.length() != 4)) {
                    continue
                }
                val obj = JSONObject().apply {
                    put("decision_id", decisionId)
                    put("edit_revision", r.decisionRevision.coerceAtLeast(1))
                    put("action", "link")
                    put("person_uuid", personUuid)
                    put("confirmed", true)
                    put("deleted", false)
                    if (matchedObsId != null) {
                        put("observation_id", matchedObsId)
                    } else {
                        put("file_hash", r.fileHash)
                        put("bbox_norm", bboxArr)
                        val mediaType = mediaTypeByHash[r.fileHash] ?: "image"
                        if (mediaType == "video") {
                            put("timestamp_sec", r.segmentTimeSec.coerceAtLeast(0.0))
                        } else {
                            put("timestamp_sec", JSONObject.NULL)
                        }
                        put("orientation", 0)
                    }
                }
                decisionById[decisionId] = obj
            }
        }

        val decisionsList = decisionById.values.toList()
        if (peopleJsonList.isEmpty() && decisionsList.isEmpty()) return emptyList()

        // Pack into bounded requests (< maxRequestBytes) so PC never returns 413
        val requests = mutableListOf<JSONObject>()
        var pIdx = 0
        var dIdx = 0
        while (pIdx < peopleJsonList.size || dIdx < decisionsList.size) {
            val pArr = JSONArray()
            val dArr = JSONArray()
            var estBytes = 64
            while (pIdx < peopleJsonList.size) {
                val item = peopleJsonList[pIdx]
                val sz = item.toString().toByteArray(Charsets.UTF_8).size + 2
                if (pArr.length() > 0 && estBytes + sz > maxRequestBytes) break
                pArr.put(item)
                estBytes += sz
                pIdx++
            }
            while (dIdx < decisionsList.size) {
                val item = decisionsList[dIdx]
                val sz = item.toString().toByteArray(Charsets.UTF_8).size + 2
                if ((pArr.length() > 0 || dArr.length() > 0) && estBytes + sz > maxRequestBytes) break
                dArr.put(item)
                estBytes += sz
                dIdx++
            }
            requests.add(
                JSONObject().apply {
                    put("people_edits", pArr)
                    put("decisions", dArr)
                }
            )
        }
        return requests
    }

    private fun matchPcObservationId(
        fileHash: String,
        bboxNormJson: String,
        startSec: Double,
        mediaType: String,
        inventoryByHash: Map<String, List<PcObservationInventoryItem>>
    ): String? {
        val candidates = inventoryByHash[fileHash] ?: return null
        val targetBox = GalleryRepository.parseBbox(bboxNormJson) ?: return null
        val isVideo = mediaType == "video"
        var bestId: String? = null
        var bestIou = 0f
        for (obs in candidates) {
            if (isVideo) {
                val ts = obs.timestampSec ?: continue
                if (kotlin.math.abs(ts - startSec) > 0.35) continue
            } else {
                if (obs.timestampSec != null) continue
            }
            val obsBox = obs.bboxNorm ?: continue
            val iou = GalleryRepository.computeBboxIou(targetBox, obsBox)
            if (iou >= 0.65f && iou > bestIou) {
                bestIou = iou
                bestId = obs.observationId
            }
        }
        return bestId
    }
}

data class PcObservationInventoryItem(
    val observationId: String,
    val fileHash: String,
    val pcPersonId: String,
    val bboxNorm: FloatArray?,
    val timestampSec: Double?,
    val personUuid: String?,
    val identityBasis: String,
    val quality: Float
)
