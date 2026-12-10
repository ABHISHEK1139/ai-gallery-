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
        Index(value = ["capture_date_only"]),
        Index(value = ["media_type"]),
        Index(value = ["is_screenshot"]),
        Index(value = ["place_name"]),
        Index(value = ["solar_phase"]),
        Index(value = ["pc_analysis_state"]),
        Index(value = ["is_favorite"]),
        Index(value = ["media_type", "is_screenshot", "pc_analysis_state"])
    ]
)
data class MediaItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "capture_time_raw") val captureTimeRaw: String? = null,
    /**
     * Strictly date-only fallback (e.g. "2024-11-14" or synthetic "2018-01-01" when captureTimeSource == "album_year_approx").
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
    @ColumnInfo(name = "is_favorite") val isFavorite: Boolean = false,
    @ColumnInfo(name = "scene_description") val sceneDescription: String = "",
    @ColumnInfo(name = "visual_labels") val visualLabels: String = "",
    @ColumnInfo(name = "ocr_text") val ocrText: String = "",
    @ColumnInfo(name = "mood_tags") val moodTags: String = "",
    /**
     * Explicit video speech state: "ready" | "pending" | "silent" | "unavailable" | "na"
     */
    @ColumnInfo(name = "transcript_status") val transcriptStatus: String = "na",
    /**
     * PC-only analysis lifecycle state:
     * "pending_pc" | "processing" | "partial" | "ready" | "failed" | "excluded"
     */
    @ColumnInfo(name = "pc_analysis_state") val pcAnalysisState: String = "pending_pc",
    @ColumnInfo(name = "reported_incorrect") val reportedIncorrect: Boolean = false,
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
        Index(value = ["copy_removal_state", "accessible"]),
        Index(value = ["copy_removal_state", "accessible", "media_id"])
    ]
)
data class MediaCopyEntity(
    @PrimaryKey @ColumnInfo(name = "mobile_uri") val mobileUri: String,
    @ColumnInfo(name = "media_id") val mediaId: Long? = null,
    @ColumnInfo(name = "source_kind") val sourceKind: String = "picker_grant", // "picker_grant" | "saf_tree"
    @ColumnInfo(name = "volume_name") val volumeName: String = "external_primary",
    @ColumnInfo(name = "bucket_id") val bucketId: String = "selected",
    @ColumnInfo(name = "size_bytes") val sizeBytes: Long = 0L,
    @ColumnInfo(name = "modified_epoch") val modifiedEpoch: Long = 0L,
    val album: String = "Selected Photos",
    @ColumnInfo(name = "display_name") val displayName: String = "",
    val accessible: Boolean = true,
    /**
     * Copy-scoped removal state: "active" | "removed_from_app"
     */
    @ColumnInfo(name = "copy_removal_state") val copyRemovalState: String = "active",
    @ColumnInfo(name = "removed_at_utc") val removedAtUtc: String? = null
)

/**
 * Timestamped video moments produced by the Home PC (visual scenes, spoken utterances,
 * tracked person appearances) or authored manually by the user (strictly protected).
 */
@Entity(
    tableName = "video_moments",
    foreignKeys = [
        ForeignKey(
            entity = MediaItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["media_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["media_id"]),
        Index(value = ["media_id", "moment_type"]),
        Index(value = ["start_sec"]),
        Index(value = ["actor_person_uuid"])
    ]
)
data class VideoMomentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    /**
     * "visual_scene" | "speech_utterance" | "person_appearance" | "manual_caption"
     */
    @ColumnInfo(name = "moment_type") val momentType: String,
    @ColumnInfo(name = "start_sec") val startSec: Double,
    @ColumnInfo(name = "end_sec") val endSec: Double,
    val transcript: String? = null,
    @ColumnInfo(name = "scene_caption") val sceneCaption: String? = null,
    @ColumnInfo(name = "visual_labels") val visualLabels: String? = null,
    @ColumnInfo(name = "actor_person_uuid") val actorPersonUuid: String? = null,
    @ColumnInfo(name = "actor_confidence") val actorConfidence: Float? = null,
    /**
     * "pc_machine" | "manual" | "legacy_unknown"
     * PC re-analysis deletes ONLY rows with source = 'pc_machine'; manual & legacy_unknown are protected.
     */
    val source: String = "pc_machine"
)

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

/**
 * Phone-owned canonical Person identity. Stable `person_uuid` survives renames, merges,
 * backup/restore, and PC reprocessing without ever forcing users to re-name confirmed people.
 */
@Entity(
    tableName = "people",
    indices = [
        Index(value = ["person_uuid"], unique = true),
        Index(value = ["is_ignored", "display_name"])
    ]
)
data class PersonEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "person_uuid") val personUuid: String,
    @ColumnInfo(name = "edit_revision") val editRevision: Int = 1,
    @ColumnInfo(name = "display_name") val displayName: String? = null,
    val relationship: String? = null,
    @ColumnInfo(name = "is_self") val isSelf: Boolean = false,
    @ColumnInfo(name = "aliases_json") val aliasesJson: String = "[]",
    @ColumnInfo(name = "cover_face_id") val coverFaceId: Long? = null,
    @ColumnInfo(name = "is_ignored") val isIgnored: Boolean = false,
    @ColumnInfo(name = "merged_into_uuid") val mergedIntoUuid: String? = null,
    val deleted: Boolean = false,
    @ColumnInfo(name = "sync_pending") val syncPending: Boolean = false,
    @ColumnInfo(name = "updated_at") val updatedAt: String
)

/**
 * Independent PC-to-Phone person identity link stored per paired PC.
 * Allows unnamed PC-discovered face clusters to appear in "Needs a name" with multiple
 * representative observations, then persist a confirmed link once named or linked on the phone.
 */
@Entity(
    tableName = "pc_person_links",
    primaryKeys = ["pc_id", "pc_person_id"],
    indices = [
        Index(value = ["person_uuid"]),
        Index(value = ["link_state"])
    ]
)
data class PcPersonLinkEntity(
    @ColumnInfo(name = "pc_id") val pcId: String,
    @ColumnInfo(name = "pc_person_id") val pcPersonId: String,
    @ColumnInfo(name = "person_uuid") val personUuid: String? = null,
    /**
     * "unnamed" | "confirmed" | "uncertain" | "rejected" | "hidden"
     */
    @ColumnInfo(name = "link_state") val linkState: String = "unnamed",
    @ColumnInfo(name = "link_revision") val linkRevision: Int = 1,
    @ColumnInfo(name = "observation_count") val observationCount: Int = 0,
    /**
     * JSON array of representative face observation refs:
     * `[{"file_hash":"...","mobile_uri":"...","bbox":[x1,y1,x2,y2],"start_sec":0.0}]`
     */
    @ColumnInfo(name = "sample_observations_json") val sampleObservationsJson: String = "[]",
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
            entity = VideoMomentEntity::class,
            parentColumns = ["id"],
            childColumns = ["moment_id"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["face_uuid"], unique = true),
        Index(value = ["media_id"]),
        Index(value = ["person_id", "media_id"]),
        Index(value = ["moment_id"]),
        Index(value = ["pc_id", "pc_person_id"]),
        Index(value = ["pc_id", "observation_id"]),
        Index(value = ["review_state"]),
        Index(value = ["suggested_person_uuid", "review_state"])
    ]
)
data class FaceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "face_uuid") val faceUuid: String,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    @ColumnInfo(name = "person_id") val personId: Long? = null,
    @ColumnInfo(name = "moment_id") val momentId: Long? = null,
    @ColumnInfo(name = "pc_id") val pcId: String? = null,
    @ColumnInfo(name = "pc_person_id") val pcPersonId: String? = null,
    @ColumnInfo(name = "observation_id") val observationId: String? = null,
    /**
     * PC v3 identity provenance: "decision" | "link" | "suggestion" | "cluster" | "unresolved"
     */
    @ColumnInfo(name = "identity_basis") val identityBasis: String = "unresolved",
    @ColumnInfo(name = "decision_id") val decisionId: String? = null,
    @ColumnInfo(name = "decision_revision") val decisionRevision: Int = 0,
    @ColumnInfo(name = "bbox_norm_json") val bboxNormJson: String, // "[x1,y1,x2,y2]"
    @ColumnInfo(name = "start_sec") val startSec: Double = 0.0,
    @ColumnInfo(name = "end_sec") val endSec: Double = 0.0,
    val confidence: Float = 0f,
    @ColumnInfo(name = "quality_score") val qualityScore: Float = 0f,
    @ColumnInfo(name = "manual_lock") val manualLock: Boolean = false,
    /**
     * "confirmed" | "pc_auto" | "uncertain" | "rejected"
     */
    @ColumnInfo(name = "review_state") val reviewState: String = "pc_auto",
    @ColumnInfo(name = "suggested_person_uuid") val suggestedPersonUuid: String? = null,
    @ColumnInfo(name = "descriptor_b64") val descriptorB64: String? = null
)

@Entity(
    tableName = "face_corrections",
    indices = [
        Index(value = ["file_hash"]),
        Index(value = ["person_uuid"]),
        Index(value = ["edit_sequence"])
    ]
)
data class FaceCorrectionEntity(
    @PrimaryKey @ColumnInfo(name = "correction_uuid") val correctionUuid: String,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "segment_time_sec") val segmentTimeSec: Double = 0.0,
    @ColumnInfo(name = "bbox_norm_json") val bboxNormJson: String,
    @ColumnInfo(name = "person_uuid") val personUuid: String? = null,
    @ColumnInfo(name = "pc_person_id") val pcPersonId: String? = null,
    @ColumnInfo(name = "observation_id") val observationId: String? = null,
    val action: String, // "assign" | "unassign" | "reject" | "ignore"
    val status: String = "applied", // "applied" | "needs_review" | "reverted" | "superseded"
    @ColumnInfo(name = "edit_revision") val editRevision: Int = 1,
    @ColumnInfo(name = "updated_at") val updatedAt: String,
    @ColumnInfo(name = "edit_sequence") val editSequence: Long = 0L
)

@Entity(tableName = "person_edit_log")
data class PersonEditLogEntity(
    @PrimaryKey @ColumnInfo(name = "edit_uuid") val editUuid: String,
    val action: String, // "name" | "merge" | "reassign" | "split" | "hide" | "report"
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    @ColumnInfo(name = "reverted_at") val revertedAt: String? = null
)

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

/**
 * Durable event recorded when two or more people or PC-discovered clusters are merged on the phone.
 * Allows the same PC to merge existing face embedding pools with zero photo re-uploads, while
 * preserving lineage for stratified 15-reference bootstrap on new PCs.
 */
@Entity(
    tableName = "person_merge_events",
    indices = [
        Index(value = ["edit_sequence"]),
        Index(value = ["target_person_uuid"])
    ]
)
data class PersonMergeEventEntity(
    @PrimaryKey @ColumnInfo(name = "merge_event_uuid") val mergeEventUuid: String,
    @ColumnInfo(name = "target_person_uuid") val targetPersonUuid: String,
    @ColumnInfo(name = "absorbed_person_uuids_json") val absorbedPersonUuidsJson: String = "[]",
    @ColumnInfo(name = "absorbed_pc_person_ids_json") val absorbedPcPersonIdsJson: String = "[]",
    @ColumnInfo(name = "edit_sequence") val editSequence: Long,
    val reverted: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: String
)

/**
 * Durable event recorded when a user moves faces out of a mixed person or splits a misgrouped
 * cluster on the phone. Instructs the PC to rebuild clean centroids and re-check unlocked faces.
 */
@Entity(
    tableName = "person_split_events",
    indices = [
        Index(value = ["edit_sequence"]),
        Index(value = ["source_person_uuid"])
    ]
)
data class PersonSplitEventEntity(
    @PrimaryKey @ColumnInfo(name = "split_event_uuid") val splitEventUuid: String,
    @ColumnInfo(name = "source_person_uuid") val sourcePersonUuid: String? = null,
    @ColumnInfo(name = "source_pc_person_id") val sourcePcPersonId: String? = null,
    @ColumnInfo(name = "new_person_uuid") val newPersonUuid: String? = null,
    @ColumnInfo(name = "moved_faces_json") val movedFacesJson: String = "[]",
    @ColumnInfo(name = "recheck_unlocked_faces") val recheckUnlockedFaces: Boolean = true,
    @ColumnInfo(name = "edit_sequence") val editSequence: Long,
    val reverted: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: String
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
    /**
     * Cleanup state for previously transferred data: "local_only" | "revoking" | "cleaned"
     */
    @ColumnInfo(name = "cleanup_state") val cleanupState: String = "local_only",
    @ColumnInfo(name = "excluded_at") val excludedAt: String
)

/**
 * Independent per-PC task completion ledger so reconnecting to a PC after 5,000 items finished
 * queues ONLY newly added, failed, or model-revision-outdated tasks — never duplicate work.
 */
@Entity(
    tableName = "pc_task_history",
    primaryKeys = ["pc_id", "file_hash", "stage"],
    indices = [
        Index(value = ["pc_id", "state"]),
        Index(value = ["file_hash"])
    ]
)
data class PcTaskHistoryEntity(
    @ColumnInfo(name = "pc_id") val pcId: String,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    /**
     * "people" | "scenes" | "text" | "subtitles" | "embeddings"
     */
    val stage: String,
    /**
     * "pending" | "done" | "failed" | "skipped_missing_engine" | "not_applicable"
     */
    val state: String,
    @ColumnInfo(name = "model_revision") val modelRevision: String = "",
    @ColumnInfo(name = "settings_digest") val settingsDigest: String = "",
    @ColumnInfo(name = "input_kind") val inputKind: String = "original",
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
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
    @ColumnInfo(name = "video_upload_mode") val videoUploadMode: String = "proxy_720p", // "original" | "proxy_720p"
    @ColumnInfo(name = "selected_albums_json") val selectedAlbumsJson: String = "[]",
    @ColumnInfo(name = "last_sync_utc") val lastSyncUtc: String? = null,
    @ColumnInfo(name = "last_synced_count") val lastSyncedCount: Int = 0,
    @ColumnInfo(name = "last_synced_edit_seq") val lastSyncedEditSeq: Long = 0L,
    @ColumnInfo(name = "protocol_version") val protocolVersion: Int = 3,
    @ColumnInfo(name = "last_synced_identity_version") val lastSyncedIdentityVersion: Int = 0,
    @ColumnInfo(name = "max_chunk_bytes") val maxChunkBytes: Int = 4 * 1024 * 1024,
    @ColumnInfo(name = "max_open_batches") val maxOpenBatches: Int = 4,
    @ColumnInfo(name = "image_group_items") val imageGroupItems: Int = 64,
    @ColumnInfo(name = "video_group_items") val videoGroupItems: Int = 8,
    @ColumnInfo(name = "image_batch_bytes") val imageBatchBytes: Long = 256L * 1024L * 1024L,
    @ColumnInfo(name = "video_batch_bytes") val videoBatchBytes: Long = 1024L * 1024L * 1024L,
    @ColumnInfo(name = "embedding_dimensions") val embeddingDimensions: Int = 768
)

@Entity(
    tableName = "sync_batches",
    primaryKeys = ["device_id", "pc_id", "batch_id"]
)
data class SyncBatchEntity(
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "pc_id") val pcId: String = "",
    @ColumnInfo(name = "batch_id") val batchId: String,
    @ColumnInfo(name = "created_at") val createdAt: String,
    val status: String, // "uploading" | "queued" | "processing" | "ready" | "cleanup_pending" | "acked" | "cancelled" | "failed"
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
    @ColumnInfo(name = "pc_id") val pcId: String = "",
    @ColumnInfo(name = "batch_id") val batchId: String,
    @ColumnInfo(name = "original_sha256") val originalSha256: String,
    @ColumnInfo(name = "payload_sha256") val payloadSha256: String,
    @ColumnInfo(name = "payload_bytes") val payloadBytes: Long,
    @ColumnInfo(name = "durable_offset") val durableOffset: Long,
    @ColumnInfo(name = "input_kind") val inputKind: String = "original"
)

/**
 * Compatible multimodal vector embeddings imported from the Home PC
 * (EmbeddingGemma 2 768d / MRL-256d L2-normalized vectors).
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
            entity = VideoMomentEntity::class,
            parentColumns = ["id"],
            childColumns = ["moment_id"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["media_id"]),
        Index(value = ["moment_id"]),
        Index(value = ["media_id", "modality", "moment_key"], unique = true),
        Index(value = ["model_id", "model_revision"]),
        Index(value = ["model_id", "model_revision", "media_id"])
    ]
)
data class MediaEmbeddingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    @ColumnInfo(name = "media_id") val mediaId: Long,
    @ColumnInfo(name = "moment_id") val momentId: Long? = null,
    @ColumnInfo(name = "moment_key") val momentKey: Long = momentId ?: -1L,
    val modality: String, // "image" | "video_frame" | "text"
    @ColumnInfo(name = "model_id") val modelId: String = "google/embeddinggemma-2",
    @ColumnInfo(name = "model_revision") val modelRevision: String = "embeddinggemma-2-multimodal-v1",
    val dims: Int,
    @ColumnInfo(name = "vector_blob", typeAffinity = ColumnInfo.BLOB) val vectorBlob: ByteArray,
    @ColumnInfo(name = "updated_at") val updatedAt: String
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaEmbeddingEntity) return false
        return id == other.id &&
            mediaId == other.mediaId &&
            momentId == other.momentId &&
            momentKey == other.momentKey &&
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
        result = 31 * result + (momentId?.hashCode() ?: 0)
        result = 31 * result + momentKey.hashCode()
        result = 31 * result + modality.hashCode()
        result = 31 * result + modelId.hashCode()
        result = 31 * result + modelRevision.hashCode()
        result = 31 * result + dims
        result = 31 * result + vectorBlob.contentHashCode()
        result = 31 * result + updatedAt.hashCode()
        return result
    }
}
