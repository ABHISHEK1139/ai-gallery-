package com.example.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "media_items",
    indices = [
        Index(value = ["file_hash"], unique = true),
        Index(value = ["captured_at_utc"]),
        Index(value = ["place_name"]),
        Index(value = ["solar_phase"]),
        Index(value = ["burst_group_id"]),
        Index(value = ["index_tier"])
    ]
)
data class MediaItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "photo_phash") val photoPhash: Long? = null,
    @ColumnInfo(name = "capture_time_raw") val captureTimeRaw: String? = null,
    /**
     * Strictly date-only fallback (e.g. "2024-11-14" from WhatsApp IMG-20241114-WA0003.jpg).
     * Never synthesized into midnight UTC or passed into the NOAA solar day/night classifier.
     */
    @ColumnInfo(name = "capture_date_only") val captureDateOnly: String? = null,
    @ColumnInfo(name = "capture_time_source") val captureTimeSource: String = "unknown",
    @ColumnInfo(name = "media_type") val mediaType: String, // "image" | "video"
    val width: Int = 0,
    val height: Int = 0,
    @ColumnInfo(name = "duration_sec") val durationSec: Double = 0.0,
    @ColumnInfo(name = "captured_at_utc") val capturedAtUtc: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    @ColumnInfo(name = "place_name") val placeName: String? = null,
    @ColumnInfo(name = "place_admin") val placeAdmin: String? = null,
    @ColumnInfo(name = "place_country") val placeCountry: String? = null,
    @ColumnInfo(name = "solar_phase") val solarPhase: String = "unknown",
    @ColumnInfo(name = "solar_elevation") val solarElevation: Double? = null,
    @ColumnInfo(name = "solar_source") val solarSource: String? = null,
    @ColumnInfo(name = "is_screenshot") val isScreenshot: Boolean = false,
    @ColumnInfo(name = "burst_group_id") val burstGroupId: String? = null,
    @ColumnInfo(name = "visual_labels") val visualLabels: String = "",
    @ColumnInfo(name = "ocr_text") val ocrText: String = "",
    @ColumnInfo(name = "mood_tags") val moodTags: String = "",
    val caption: String? = null,
    /**
     * Explicit video speech availability state: "ready" | "pending" | "silent" | "unavailable" | "na"
     */
    @ColumnInfo(name = "transcript_status") val transcriptStatus: String = "na",
    /**
     * "pending_pc_sync" | "mobile_draft" | "pc_hd" | "excluded"
     */
    @ColumnInfo(name = "index_tier") val indexTier: String = "pending_pc_sync",
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

@Entity(
    tableName = "media_copies",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["media_id"]),
        Index(value = ["volume_name", "bucket_id"]),
        Index(value = ["copy_removal_state"])
    ]
)
data class MediaCopyEntity(
    @PrimaryKey @ColumnInfo(name = "mobile_uri") val mobileUri: String,
    @ColumnInfo(name = "media_id") val mediaId: Long? = null,
    @ColumnInfo(name = "source_kind") val sourceKind: String = "picker_grant", // "picker_grant" | "mediastore"
    @ColumnInfo(name = "mediastore_id") val mediastoreId: Long? = null,
    @ColumnInfo(name = "volume_name") val volumeName: String = "external_primary",
    @ColumnInfo(name = "bucket_id") val bucketId: String = "selected",
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long = 0L,
    @ColumnInfo(name = "modified_epoch") val modifiedEpoch: Long = 0L,
    @ColumnInfo(name = "generation_modified") val generationModified: Long = 0L,
    val album: String = "Selected Photos",
    @ColumnInfo(name = "display_name") val displayName: String = "",
    val accessible: Boolean = true,
    /**
     * Copy-scoped removal state (never shared across duplicate copies of the same file_hash):
     * "active" | "removed_from_app" | "system_trashed"
     */
    @ColumnInfo(name = "copy_removal_state") val copyRemovalState: String = "active",
    @ColumnInfo(name = "removed_at_utc") val removedAtUtc: String? = null
)

@Entity(
    tableName = "video_segments",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["media_id"]), Index(value = ["segment_type"])]
)
data class VideoSegmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    @ColumnInfo(name = "segment_type") val segmentType: String, // "keyframe" | "audio_chunk" | "utterance"
    @ColumnInfo(name = "start_sec") val startSec: Double,
    @ColumnInfo(name = "end_sec") val endSec: Double,
    val transcript: String? = null,
    val caption: String? = null,
    @ColumnInfo(name = "visual_labels") val visualLabels: String? = null,
    @ColumnInfo(name = "source", defaultValue = "'machine'") val source: String = "machine" // "machine" | "manual" | "legacy_unknown"
)

/**
 * Durable queue of user-authored video captions restored from a backup before the corresponding
 * video file has been scanned/indexed on a replacement phone. Automatically reconciled into
 * `video_segments` (with `source = "manual"`) as soon as a media item with matching `file_hash` is indexed.
 */
@Entity(
    tableName = "pending_manual_captions",
    indices = [
        Index(value = ["file_hash"]),
        Index(value = ["file_hash", "start_sec", "end_sec", "transcript"], unique = true)
    ]
)
data class PendingManualCaptionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "start_sec") val startSec: Double,
    @ColumnInfo(name = "end_sec") val endSec: Double,
    val transcript: String,
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

@Entity(
    tableName = "people",
    indices = [Index(value = ["person_uuid"], unique = true)]
)
data class PersonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "person_uuid") val personUuid: String,
    @ColumnInfo(name = "edit_revision") val editRevision: Int = 0,
    @ColumnInfo(name = "display_name") val displayName: String? = null,
    val relationship: String? = null,
    @ColumnInfo(name = "is_self") val isSelf: Boolean = false,
    @ColumnInfo(name = "aliases_json") val aliasesJson: String = "[]",
    @ColumnInfo(name = "cover_face_id") val coverFaceId: Long? = null,
    @ColumnInfo(name = "is_ignored") val isIgnored: Boolean = false,
    @ColumnInfo(name = "mobile_centroid_json") val mobileCentroidJson: String? = null,
    @ColumnInfo(name = "nudge_dismissed_until_utc") val nudgeDismissedUntilUtc: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

@Entity(
    tableName = "faces",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = PersonEntity::class,
            parentColumns = ["id"],
            childColumns = ["person_id"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = VideoSegmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["segment_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["face_uuid"], unique = true),
        Index(value = ["media_id"]),
        Index(value = ["person_id"]),
        Index(value = ["segment_id"])
    ]
)
data class FaceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "face_uuid") val faceUuid: String,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    @ColumnInfo(name = "person_id") val personId: Long? = null,
    @ColumnInfo(name = "segment_id") val segmentId: Long? = null,
    @ColumnInfo(name = "cluster_id") val clusterId: Int? = null,
    @ColumnInfo(name = "bbox_norm_json") val bboxNormJson: String, // "[x1,y1,x2,y2]"
    val confidence: Float = 0f,
    @ColumnInfo(name = "quality_score") val qualityScore: Float = 0f,
    @ColumnInfo(name = "manual_lock") val manualLock: Boolean = false,
    @ColumnInfo(name = "face_descriptor_json") val faceDescriptorJson: String? = null
)

@Entity(
    tableName = "face_corrections",
    indices = [Index(value = ["file_hash"]), Index(value = ["person_uuid"])]
)
data class FaceCorrectionEntity(
    @PrimaryKey @ColumnInfo(name = "correction_uuid") val correctionUuid: String,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "segment_time_sec") val segmentTimeSec: Double = 0.0,
    @ColumnInfo(name = "bbox_norm_json") val bboxNormJson: String,
    @ColumnInfo(name = "person_uuid") val personUuid: String? = null,
    val action: String, // "assign" | "unassign" | "ignore"
    val status: String = "applied", // "applied" | "needs_review" | "reverted" | "superseded"
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(name = "edit_sequence", defaultValue = "0") val editSequence: Long = 0L,
    @ColumnInfo(name = "last_reconciled_at") val lastReconciledAt: String? = null
)

@Entity(tableName = "person_edit_log")
data class PersonEditLogEntity(
    @PrimaryKey @ColumnInfo(name = "edit_uuid") val editUuid: String,
    val action: String, // "name" | "merge" | "reassign" | "hide"
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "reverted_at") val revertedAt: String? = null
)

/**
 * Canonical ordering enforced: personAUuid MUST be lexicographically smaller than personBUuid.
 */
@Entity(
    tableName = "person_rejections",
    primaryKeys = ["person_a_uuid", "person_b_uuid"]
)
data class PersonRejectionEntity(
    @ColumnInfo(name = "person_a_uuid") val personAUuid: String,
    @ColumnInfo(name = "person_b_uuid") val personBUuid: String,
    @ColumnInfo(name = "created_at") val createdAt: String
) {
    companion object {
        fun canonical(uuid1: String, uuid2: String, createdAt: String): PersonRejectionEntity {
            require(uuid1 != uuid2) { "Cannot reject a person against themselves." }
            return if (uuid1 < uuid2) {
                PersonRejectionEntity(uuid1, uuid2, createdAt)
            } else {
                PersonRejectionEntity(uuid2, uuid1, createdAt)
            }
        }
    }
}

@Entity(
    tableName = "person_ref_crops",
    foreignKeys = [
        ForeignKey(
            entity = PersonEntity::class,
            parentColumns = ["id"],
            childColumns = ["person_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = FaceEntity::class,
            parentColumns = ["face_uuid"],
            childColumns = ["source_face_uuid"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["person_id"]), Index(value = ["source_face_uuid"])]
)
data class PersonRefCropEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "person_id") val personId: Long,
    @ColumnInfo(name = "source_face_uuid") val sourceFaceUuid: String,
    @ColumnInfo(name = "crop_path") val cropPath: String,
    @ColumnInfo(name = "capture_date_tag") val captureDateTag: String? = null
)

@Entity(tableName = "memory_notes")
data class MemoryNoteEntity(
    @PrimaryKey @ColumnInfo(name = "file_hash") val fileHash: String,
    val body: String,
    val revision: Int,
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

@Entity(
    tableName = "excluded_albums",
    primaryKeys = ["device_id", "volume_name", "bucket_id"]
)
data class ExcludedAlbumEntity(
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "volume_name") val volumeName: String,
    @ColumnInfo(name = "bucket_id") val bucketId: String,
    @ColumnInfo(name = "album_name") val albumName: String,
    @ColumnInfo(name = "excluded_at") val excludedAt: String
)

@Entity(
    tableName = "processing_status",
    primaryKeys = ["media_id", "stage"],
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class ProcessingStatusEntity(
    @ColumnInfo(name = "media_id") val mediaId: Long,
    val stage: String, // "metadata" | "visual" | "faces" | "speech" | "pc_upgrade"
    val state: String, // "pending" | "running" | "done" | "skipped" | "failed"
    @ColumnInfo(name = "producer_version") val producerVersion: String,
    @ColumnInfo(name = "settings_digest") val settingsDigest: String,
    @ColumnInfo(name = "input_kind") val inputKind: String = "original",
    val reason: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

@Entity(tableName = "paired_pcs")
data class PairedPcEntity(
    @PrimaryKey @ColumnInfo(name = "pc_id") val pcId: String,
    @ColumnInfo(name = "pc_name") val pcName: String,
    @ColumnInfo(name = "host_hint") val hostHint: String,
    val port: Int = 8765,
    @ColumnInfo(name = "tls_sha256") val tlsSha256: String,
    @ColumnInfo(name = "session_token") val sessionToken: String,
    @ColumnInfo(name = "cert_mismatch_blocked") val certMismatchBlocked: Boolean = false,
    @ColumnInfo(name = "auto_sync_while_charging") val autoSyncWhileCharging: Boolean = false,
    @ColumnInfo(name = "video_upload_mode") val videoUploadMode: String = "original", // "original" | "proxy_720p"
    @ColumnInfo(name = "selected_albums_json") val selectedAlbumsJson: String = "[]",
    @ColumnInfo(name = "last_sync_utc") val lastSyncUtc: String? = null,
    @ColumnInfo(name = "last_synced_count") val lastSyncedCount: Int = 0,
    @ColumnInfo(name = "protocol_version") val protocolVersion: Int = 1
)

@Entity(
    tableName = "sync_batches",
    primaryKeys = ["device_id", "pc_id", "batch_id"]
)
data class SyncBatchEntity(
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "pc_id", defaultValue = "") val pcId: String = "",
    @ColumnInfo(name = "batch_id") val batchId: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    val status: String, // "receiving" | "processing" | "ready" | "committed" | "acked" | "cancelled"
    @ColumnInfo(name = "delta_sha256") val deltaSha256: String? = null,
    @ColumnInfo(name = "total_items") val totalItems: Int = 0,
    @ColumnInfo(name = "transferred_items") val transferredItems: Int = 0,
    @ColumnInfo(name = "processed_items") val processedItems: Int = 0
)

@Entity(
    tableName = "sync_uploads",
    primaryKeys = ["device_id", "pc_id", "batch_id", "original_sha256"],
    foreignKeys = [
        ForeignKey(
            entity = SyncBatchEntity::class,
            parentColumns = ["device_id", "pc_id", "batch_id"],
            childColumns = ["device_id", "pc_id", "batch_id"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class SyncUploadEntity(
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "pc_id", defaultValue = "") val pcId: String = "",
    @ColumnInfo(name = "batch_id") val batchId: String,
    @ColumnInfo(name = "original_sha256") val originalSha256: String,
    @ColumnInfo(name = "payload_sha256") val payloadSha256: String,
    @ColumnInfo(name = "payload_bytes") val payloadBytes: Long,
    @ColumnInfo(name = "durable_offset") val durableOffset: Long,
    @ColumnInfo(name = "input_kind", defaultValue = "'original'") val inputKind: String = "original"
)

/**
 * Unified multimodal vector embeddings produced by EmbeddingGemma 2 740M
 * (either on-device via LiteRT-LM or on the paired Home PC via google/embeddinggemma-2).
 * Both share the exact same 768d / MRL-256d L2-normalized vector space across image, video frame, audio, and text.
 */
@Entity(
    tableName = "media_embeddings",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = VideoSegmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["segment_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["media_id"]),
        Index(value = ["segment_id"]),
        Index(value = ["media_id", "modality", "segment_key"], unique = true),
        Index(value = ["model_id", "model_revision"])
    ]
)
data class MediaEmbeddingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    @ColumnInfo(name = "segment_id") val segmentId: Long? = null,
    /**
     * Non-null uniqueness sentinel mirroring `segment_id ?: -1L` so SQLite enforces
     * uniqueness on whole-item embeddings where `segment_id` is NULL.
     */
    @ColumnInfo(name = "segment_key", defaultValue = "-1") val segmentKey: Long = segmentId ?: -1L,
    val modality: String, // "image" | "video_frame" | "audio" | "text"
    @ColumnInfo(name = "model_id") val modelId: String = "google/embeddinggemma-2",
    @ColumnInfo(name = "model_revision", defaultValue = "embeddinggemma-2-multimodal-v1") val modelRevision: String = "embeddinggemma-2-multimodal-v1",
    val dims: Int,
    @ColumnInfo(name = "vector_blob", typeAffinity = ColumnInfo.BLOB) val vectorBlob: ByteArray,
    @ColumnInfo(name = "updated_at") val updatedAt: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaEmbeddingEntity) return false
        return id == other.id &&
            mediaId == other.mediaId &&
            segmentId == other.segmentId &&
            segmentKey == other.segmentKey &&
            modality == other.modality &&
            modelId == other.modelId &&
            modelRevision == other.modelRevision &&
            dims == other.dims &&
            vectorBlob.contentEquals(other.vectorBlob) &&
            updatedAt == other.updatedAt
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + mediaId.hashCode()
        result = 31 * result + (segmentId?.hashCode() ?: 0)
        result = 31 * result + segmentKey.hashCode()
        result = 31 * result + modality.hashCode()
        result = 31 * result + modelId.hashCode()
        result = 31 * result + modelRevision.hashCode()
        result = 31 * result + dims
        result = 31 * result + vectorBlob.contentHashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}
