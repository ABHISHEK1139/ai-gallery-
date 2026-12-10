package com.example.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class TimelineMediaItem(
    @Embedded val copy: MediaCopyEntity,
    @Relation(parentColumn = "media_id", entityColumn = "id")
    val item: MediaItemEntity?,
    @ColumnInfo(name = "note_body") val noteBody: String? = null
)

data class AlbumSummary(
    @ColumnInfo(name = "volume_name") val volumeName: String,
    @ColumnInfo(name = "bucket_id") val bucketId: String,
    @ColumnInfo(name = "album_name") val albumName: String,
    @ColumnInfo(name = "item_count") val itemCount: Int,
    @ColumnInfo(name = "cover_uri") val coverUri: String?,
    @ColumnInfo(name = "is_excluded") val isExcluded: Boolean,
    @ColumnInfo(name = "cleanup_state") val cleanupState: String? = null
)

data class PersonWithCount(
    @Embedded val person: PersonEntity,
    @ColumnInfo(name = "media_count") val mediaCount: Int,
    @ColumnInfo(name = "cover_uri") val coverUri: String?,
    @ColumnInfo(name = "cover_bbox_json") val coverBboxJson: String?,
    @ColumnInfo(name = "uncertain_count") val uncertainCount: Int = 0
)

data class LibrarySyncCounts(
    @ColumnInfo(name = "total_eligible") val totalEligible: Int = 0,
    @ColumnInfo(name = "waiting_count") val waitingCount: Int = 0,
    @ColumnInfo(name = "processing_count") val processingCount: Int = 0,
    @ColumnInfo(name = "ready_count") val readyCount: Int = 0,
    @ColumnInfo(name = "failed_count") val failedCount: Int = 0
)

data class UncertainFaceReviewItem(
    @Embedded val face: FaceEntity,
    @ColumnInfo(name = "mobile_uri") val mobileUri: String,
    @ColumnInfo(name = "media_type") val mediaType: String,
    @ColumnInfo(name = "file_hash") val fileHash: String
)

/**
 * Lightweight projection used during structured candidate pre-filtering & ranking across 5,000–20,000 items
 * so we never allocate full MediaCopy + MediaItem + Note + Face graphs for non-matching items.
 */
data class CandidateMediaRow(
    val id: Long,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "media_type") val mediaType: String,
    @ColumnInfo(name = "captured_at_utc") val capturedAtUtc: String?,
    @ColumnInfo(name = "capture_date_only") val captureDateOnly: String?,
    @ColumnInfo(name = "capture_time_source") val captureTimeSource: String,
    @ColumnInfo(name = "place_name") val placeName: String?,
    @ColumnInfo(name = "solar_phase") val solarPhase: String,
    @ColumnInfo(name = "is_screenshot") val isScreenshot: Boolean,
    @ColumnInfo(name = "scene_description") val sceneDescription: String,
    @ColumnInfo(name = "visual_labels") val visualLabels: String,
    @ColumnInfo(name = "ocr_text") val ocrText: String,
    @ColumnInfo(name = "mood_tags") val moodTags: String,
    @ColumnInfo(name = "pc_analysis_state") val pcAnalysisState: String
)

data class AuthorizedPersonReferenceRow(
    @ColumnInfo(name = "person_id") val personId: Long,
    @ColumnInfo(name = "person_uuid") val personUuid: String,
    @ColumnInfo(name = "face_uuid") val faceUuid: String,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    @ColumnInfo(name = "segment_time_sec") val segmentTimeSec: Double,
    @ColumnInfo(name = "bbox_norm_json") val bboxNormJson: String,
    @ColumnInfo(name = "quality_score") val qualityScore: Float,
    @ColumnInfo(name = "source_pc_id") val sourcePcId: String?,
    @ColumnInfo(name = "source_pc_person_id") val sourcePcPersonId: String?,
    @ColumnInfo(name = "observation_id") val observationId: String?,
    @ColumnInfo(name = "decision_id") val decisionId: String?,
    @ColumnInfo(name = "decision_revision") val decisionRevision: Int,
    @ColumnInfo(name = "manual_lock") val manualLock: Boolean,
    @ColumnInfo(name = "captured_sort_key") val capturedSortKey: String?
)

data class EmbeddingCacheFingerprint(
    @ColumnInfo(name = "row_count") val rowCount: Int = 0,
    @ColumnInfo(name = "max_id") val maxId: Long = 0L,
    @ColumnInfo(name = "max_updated_at") val maxUpdatedAt: String? = null
)

data class ClusterFaceTileRow(
    @Embedded val face: FaceEntity,
    @ColumnInfo(name = "mobile_uri") val mobileUri: String,
    @ColumnInfo(name = "file_hash") val fileHash: String,
    val album: String,
    @ColumnInfo(name = "bucket_id") val bucketId: String,
    @ColumnInfo(name = "media_type") val mediaType: String
)

data class ClusterAlbumCoverageRow(
    @ColumnInfo(name = "pc_id") val pcId: String,
    @ColumnInfo(name = "pc_person_id") val pcPersonId: String,
    @ColumnInfo(name = "photo_count") val photoCount: Int,
    @ColumnInfo(name = "album_count") val albumCount: Int,
    @ColumnInfo(name = "album_names_csv") val albumNamesCsv: String?,
    @ColumnInfo(name = "bucket_ids_csv") val bucketIdsCsv: String?
)

data class PersonAlbumCoverageRow(
    @ColumnInfo(name = "person_id") val personId: Long,
    @ColumnInfo(name = "photo_count") val photoCount: Int,
    @ColumnInfo(name = "album_count") val albumCount: Int,
    @ColumnInfo(name = "album_names_csv") val albumNamesCsv: String?,
    @ColumnInfo(name = "bucket_ids_csv") val bucketIdsCsv: String?
)

@Dao
interface GalleryDao {

    // --- Media Items & Copies ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMediaItem(item: MediaItemEntity): Long

    @Update
    suspend fun updateMediaItem(item: MediaItemEntity)

    @Query("SELECT * FROM media_items WHERE id = :id")
    suspend fun getMediaItemById(id: Long): MediaItemEntity?

    @Query("SELECT * FROM media_items WHERE id IN (:ids)")
    suspend fun getMediaItemsByIds(ids: List<Long>): List<MediaItemEntity>

    @Query("SELECT * FROM media_items WHERE file_hash = :fileHash LIMIT 1")
    suspend fun getMediaItemByHash(fileHash: String): MediaItemEntity?

    @Query("SELECT * FROM media_items WHERE file_hash IN (:hashes)")
    suspend fun getMediaItemsByHashes(hashes: List<String>): List<MediaItemEntity>

    @Query("SELECT * FROM media_items ORDER BY COALESCE(captured_at_utc, capture_date_only, updated_at) DESC")
    suspend fun getAllMediaItems(): List<MediaItemEntity>

    @Query("UPDATE media_items SET is_favorite = :isFavorite, updated_at = :updatedAt WHERE id = :mediaId")
    suspend fun setMediaFavorite(mediaId: Long, isFavorite: Boolean, updatedAt: String)

    @Query("UPDATE media_items SET is_favorite = :isFavorite, updated_at = :updatedAt WHERE file_hash = :fileHash")
    suspend fun setMediaFavoriteByHash(fileHash: String, isFavorite: Boolean, updatedAt: String)

    @Query("SELECT is_favorite FROM media_items WHERE id = :mediaId LIMIT 1")
    fun observeIsFavorite(mediaId: Long): Flow<Boolean?>

    @Query(
        """
        SELECT COUNT(DISTINCT mc.media_id)
        FROM media_copies mc
        INNER JOIN media_items mi ON mi.id = mc.media_id
        WHERE mc.copy_removal_state = 'active'
          AND mc.accessible = 1
          AND mi.is_favorite = 1
        """
    )
    fun observeFavoriteCount(): Flow<Int>

    @Query("SELECT file_hash FROM media_items WHERE is_favorite = 1")
    suspend fun getFavoriteFileHashes(): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMediaCopy(copy: MediaCopyEntity)

    @Query("SELECT * FROM media_copies WHERE mobile_uri = :uri LIMIT 1")
    suspend fun getMediaCopyByUri(uri: String): MediaCopyEntity?

    @Query("SELECT * FROM media_copies WHERE media_id = :mediaId")
    suspend fun getCopiesForMedia(mediaId: Long): List<MediaCopyEntity>

    @Query(
        """
        SELECT * FROM media_copies
        WHERE media_id IN (:mediaIds)
          AND accessible = 1
          AND copy_removal_state = 'active'
        """
    )
    suspend fun getActiveCopiesForMediaIds(mediaIds: List<Long>): List<MediaCopyEntity>

    @Query("SELECT * FROM media_copies WHERE copy_removal_state = 'active' AND accessible = 1")
    suspend fun getAllActiveCopies(): List<MediaCopyEntity>

    @Query("SELECT * FROM media_copies")
    suspend fun getAllMediaCopies(): List<MediaCopyEntity>

    @Query("SELECT * FROM media_copies WHERE source_kind = :sourceKind")
    suspend fun getMediaCopiesBySourceKind(sourceKind: String): List<MediaCopyEntity>

    @Query("DELETE FROM media_copies WHERE mobile_uri IN (:uris)")
    suspend fun deleteMediaCopiesByUris(uris: List<String>)

    @Query("DELETE FROM media_items WHERE id = :id")
    suspend fun deleteMediaItemById(id: Long)

    @Query(
        """
        SELECT COUNT(*) FROM media_copies mc
        WHERE mc.media_id = :mediaId
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        """
    )
    suspend fun countEligibleCopiesForMedia(mediaId: Long): Int

    @Query("SELECT DISTINCT album FROM media_copies WHERE volume_name = :volumeName AND bucket_id = :bucketId")
    suspend fun getDistinctAlbumNamesForBucket(volumeName: String, bucketId: String): List<String>

    @Query(
        """
        UPDATE media_copies
        SET copy_removal_state = :state, removed_at_utc = :removedAtUtc
        WHERE mobile_uri = :uri
        """
    )
    suspend fun updateCopyRemovalState(uri: String, state: String, removedAtUtc: String?)

    @Query(
        """
        UPDATE media_copies
        SET album = :albumName, bucket_id = :bucketId
        WHERE mobile_uri IN (:uris)
        """
    )
    suspend fun moveCopiesToAlbum(uris: List<String>, albumName: String, bucketId: String)

    // --- Reactive Timeline & Library Counts ---
    @Transaction
    @Query(
        """
        SELECT mc.*, mn.body AS note_body
        FROM media_copies mc
        LEFT JOIN media_items mi ON mi.id = mc.media_id
        LEFT JOIN memory_notes mn ON mn.file_hash = mi.file_hash
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, mi.updated_at) DESC, mc.mobile_uri DESC
        """
    )
    fun observeActiveTimeline(): Flow<List<TimelineMediaItem>>

    @Transaction
    @Query(
        """
        SELECT mc.*, mn.body AS note_body
        FROM media_copies mc
        LEFT JOIN media_items mi ON mi.id = mc.media_id
        LEFT JOIN memory_notes mn ON mn.file_hash = mi.file_hash
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND mc.volume_name = :volumeName
          AND mc.bucket_id = :bucketId
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, mi.updated_at) DESC, mc.mobile_uri DESC
        """
    )
    fun observeAlbumTimeline(volumeName: String, bucketId: String): Flow<List<TimelineMediaItem>>

    @Transaction
    @Query(
        """
        SELECT mc.*, mn.body AS note_body
        FROM media_copies mc
        LEFT JOIN media_items mi ON mi.id = mc.media_id
        LEFT JOIN memory_notes mn ON mn.file_hash = mi.file_hash
        WHERE mc.copy_removal_state = 'removed_from_app'
        ORDER BY mc.removed_at_utc DESC
        """
    )
    fun observeRemovedItems(): Flow<List<TimelineMediaItem>>

    @Query(
        """
        SELECT
            COUNT(DISTINCT mi.id) AS total_eligible,
            COUNT(DISTINCT CASE WHEN mi.pc_analysis_state IN ('pending_pc', 'partial') THEN mi.id END) AS waiting_count,
            COUNT(DISTINCT CASE WHEN mi.pc_analysis_state = 'processing' THEN mi.id END) AS processing_count,
            COUNT(DISTINCT CASE WHEN mi.pc_analysis_state = 'ready' THEN mi.id END) AS ready_count,
            COUNT(DISTINCT CASE WHEN mi.pc_analysis_state = 'failed' THEN mi.id END) AS failed_count
        FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND mi.pc_analysis_state != 'excluded'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        """
    )
    fun observeLibrarySyncCounts(): Flow<LibrarySyncCounts>

    @Query(
        """
        SELECT COUNT(DISTINCT mi.id)
        FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND mi.pc_analysis_state IN ('pending_pc', 'processing', 'partial', 'failed')
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        """
    )
    suspend fun countPendingPcItems(): Int

    @Query(
        """
        SELECT DISTINCT mi.place_name FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mi.place_name IS NOT NULL AND mi.place_name != ''
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        ORDER BY mi.place_name ASC
        """
    )
    suspend fun getDistinctPlaces(): List<String>

    // --- Fast 5,000–20,000-Item Structured Candidate Pre-Filtering ---
    @Query(
        """
        SELECT DISTINCT
            mi.id,
            mi.file_hash,
            mi.media_type,
            mi.captured_at_utc,
            mi.capture_date_only,
            mi.capture_time_source,
            mi.place_name,
            mi.solar_phase,
            mi.is_screenshot,
            mi.scene_description,
            mi.visual_labels,
            mi.ocr_text,
            mi.mood_tags,
            mi.pc_analysis_state
        FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND mi.pc_analysis_state != 'excluded'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
          AND (:mediaType IS NULL OR mi.media_type = :mediaType)
          AND (
              (:onlyScreenshots = 1 AND mi.is_screenshot = 1)
              OR (:onlyScreenshots = 0 AND (:includeScreenshots = 1 OR mi.is_screenshot = 0))
          )
          AND (
              :yearPrefix IS NULL
              OR COALESCE(mi.captured_at_utc, mi.capture_date_only, '') LIKE :yearPrefix || '%'
          )
          AND (
              :monthPattern IS NULL
              OR (
                  mi.capture_time_source NOT IN ('album_year', 'album_year_approx')
                  AND SUBSTR(COALESCE(mi.captured_at_utc, mi.capture_date_only, ''), 6, 2) = :monthPattern
              )
          )
          AND (
              :placeLower IS NULL
              OR LOWER(COALESCE(mi.place_name, '')) LIKE '%' || :placeLower || '%'
              OR LOWER(COALESCE(mi.place_admin, '')) LIKE '%' || :placeLower || '%'
              OR LOWER(COALESCE(mi.place_country, '')) LIKE '%' || :placeLower || '%'
          )
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, mi.updated_at) DESC
        """
    )
    suspend fun queryStructuredCandidates(
        mediaType: String?,
        onlyScreenshots: Int,
        includeScreenshots: Int,
        yearPrefix: String?,
        monthPattern: String?,
        placeLower: String?
    ): List<CandidateMediaRow>

    @Query(
        """
        SELECT DISTINCT f.media_id FROM faces f
        WHERE f.person_id IN (:personIds)
          AND f.review_state != 'rejected'
        """
    )
    suspend fun getMediaIdsForAnyPerson(personIds: List<Long>): List<Long>

    @Transaction
    @Query(
        """
        SELECT mc.*, mn.body AS note_body
        FROM media_copies mc
        LEFT JOIN media_items mi ON mi.id = mc.media_id
        LEFT JOIN memory_notes mn ON mn.file_hash = mi.file_hash
        WHERE mc.media_id IN (:mediaIds)
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name
                AND ea.bucket_id = mc.bucket_id
          )
        """
    )
    suspend fun getTimelineItemsForMediaIds(mediaIds: List<Long>): List<TimelineMediaItem>

    // --- Albums & Exclusions ---
    @Query(
        """
        SELECT
            mc.volume_name AS volume_name,
            mc.bucket_id AS bucket_id,
            mc.album AS album_name,
            COUNT(DISTINCT mc.mobile_uri) AS item_count,
            (SELECT mc2.mobile_uri
             FROM media_copies mc2
             INNER JOIN media_items mi2 ON mi2.id = mc2.media_id
             WHERE mc2.volume_name = mc.volume_name
               AND mc2.bucket_id = mc.bucket_id
               AND mc2.accessible = 1
               AND mc2.copy_removal_state = 'active'
             ORDER BY COALESCE(mi2.captured_at_utc, mi2.capture_date_only, mi2.updated_at) DESC, mc2.mobile_uri DESC
             LIMIT 1) AS cover_uri,
            CASE WHEN ea.bucket_id IS NOT NULL THEN 1 ELSE 0 END AS is_excluded,
            ea.cleanup_state AS cleanup_state
        FROM media_copies mc
        LEFT JOIN excluded_albums ea
            ON ea.volume_name = mc.volume_name
           AND ea.bucket_id = mc.bucket_id
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
        GROUP BY mc.volume_name, mc.bucket_id
        ORDER BY is_excluded ASC, item_count DESC, album_name ASC
        """
    )
    fun observeAlbumSummaries(): Flow<List<AlbumSummary>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertExcludedAlbum(entity: ExcludedAlbumEntity)

    @Query("UPDATE excluded_albums SET cleanup_state = :cleanupState WHERE volume_name = :volumeName AND bucket_id = :bucketId")
    suspend fun updateExcludedAlbumCleanupState(volumeName: String, bucketId: String, cleanupState: String)

    @Query("DELETE FROM excluded_albums WHERE volume_name = :volumeName AND bucket_id = :bucketId")
    suspend fun removeExcludedAlbum(volumeName: String, bucketId: String)

    @Query("DELETE FROM excluded_albums WHERE volume_name = :volumeName AND (bucket_id = :bucketId OR bucket_id = :legacyBucketId)")
    suspend fun removeExcludedAlbumByBucketOrLegacy(volumeName: String, bucketId: String, legacyBucketId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM excluded_albums WHERE volume_name = :volumeName AND bucket_id = :bucketId)")
    suspend fun isAlbumExcluded(volumeName: String, bucketId: String): Boolean

    @Query("SELECT * FROM excluded_albums")
    suspend fun getAllExcludedAlbums(): List<ExcludedAlbumEntity>

    @Query("SELECT DISTINCT media_id FROM media_copies WHERE volume_name = :volumeName AND bucket_id = :bucketId AND media_id IS NOT NULL")
    suspend fun getMediaIdsInAlbum(volumeName: String, bucketId: String): List<Long>

    @Query(
        """
        SELECT DISTINCT mi.file_hash FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.volume_name = :volumeName AND mc.bucket_id = :bucketId
        """
    )
    suspend fun getFileHashesInAlbum(volumeName: String, bucketId: String): List<String>

    @Query(
        """
        SELECT DISTINCT mi.file_hash FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.volume_name = :volumeName
          AND mc.bucket_id = :bucketId
          AND NOT EXISTS (
              SELECT 1 FROM media_copies mc2
              WHERE mc2.media_id = mi.id
                AND mc2.accessible = 1
                AND mc2.copy_removal_state = 'active'
                AND NOT EXISTS (
                    SELECT 1 FROM excluded_albums ea
                    WHERE ea.volume_name = mc2.volume_name AND ea.bucket_id = mc2.bucket_id
                )
          )
        """
    )
    suspend fun getExcludedFileHashesInAlbum(volumeName: String, bucketId: String): List<String>

    // --- Video Moments & Protected Manual Captions ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVideoMomentsIgnore(moments: List<VideoMomentEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertVideoMomentIgnore(moment: VideoMomentEntity): Long

    @Update
    suspend fun updateVideoMoment(moment: VideoMomentEntity)

    @Transaction
    suspend fun insertVideoMoments(moments: List<VideoMomentEntity>) {
        if (moments.isEmpty()) return
        val rowIds = insertVideoMomentsIgnore(moments)
        for (i in moments.indices) {
            if (rowIds[i] == -1L && moments[i].id != 0L) {
                updateVideoMoment(moments[i])
            }
        }
    }

    @Transaction
    suspend fun insertVideoMoment(moment: VideoMomentEntity): Long {
        val rowId = insertVideoMomentIgnore(moment)
        if (rowId != -1L) return rowId
        if (moment.id != 0L) {
            updateVideoMoment(moment)
            return moment.id
        }
        return insertVideoMomentIgnore(moment.copy(id = 0L))
    }

    @Query("SELECT * FROM video_moments WHERE media_id = :mediaId ORDER BY start_sec ASC")
    suspend fun getMomentsForMedia(mediaId: Long): List<VideoMomentEntity>

    @Query("SELECT * FROM video_moments WHERE media_id = :mediaId ORDER BY start_sec ASC")
    fun observeMomentsForMedia(mediaId: Long): Flow<List<VideoMomentEntity>>

    @Query("SELECT * FROM video_moments WHERE media_id IN (:mediaIds) ORDER BY start_sec ASC")
    suspend fun getMomentsForMediaIds(mediaIds: List<Long>): List<VideoMomentEntity>

    @Query(
        """
        DELETE FROM video_moments
        WHERE media_id = :mediaId
          AND moment_type = :momentType
          AND source = 'pc_machine'
        """
    )
    suspend fun deleteMachineMomentsByType(mediaId: Long, momentType: String)

    @Query("SELECT id FROM video_moments WHERE actor_person_uuid = :actorPersonUuid")
    suspend fun getVideoMomentIdsForActor(actorPersonUuid: String): List<Long>

    @Query("UPDATE video_moments SET actor_person_uuid = :targetUuid WHERE actor_person_uuid = :sourceUuid")
    suspend fun redirectVideoMomentActors(sourceUuid: String, targetUuid: String)

    @Query("UPDATE video_moments SET actor_person_uuid = :actorPersonUuid WHERE id = :momentId")
    suspend fun updateVideoMomentActor(momentId: Long, actorPersonUuid: String?)

    @Query("DELETE FROM video_moments WHERE id = :momentId")
    suspend fun deleteVideoMomentById(momentId: Long)

    @Query(
        """
        SELECT vm.* FROM video_moments vm
        INNER JOIN media_items mi ON mi.id = vm.media_id
        WHERE vm.source IN ('manual', 'legacy_unknown')
        """
    )
    suspend fun getAllProtectedManualMoments(): List<VideoMomentEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun upsertPendingManualCaption(entity: PendingManualCaptionEntity)

    @Query("SELECT * FROM pending_manual_captions WHERE file_hash = :fileHash ORDER BY start_sec ASC")
    suspend fun getPendingManualCaptionsForHash(fileHash: String): List<PendingManualCaptionEntity>

    @Query("SELECT * FROM pending_manual_captions ORDER BY id ASC")
    suspend fun getAllPendingManualCaptions(): List<PendingManualCaptionEntity>

    @Query("DELETE FROM pending_manual_captions WHERE file_hash = :fileHash")
    suspend fun deletePendingManualCaptionsForHash(fileHash: String)

    // --- People, PC Person Links, Faces & Corrections ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPersonIgnore(person: PersonEntity): Long

    @Update
    suspend fun updatePerson(person: PersonEntity)

    @Transaction
    suspend fun insertPerson(person: PersonEntity): Long {
        val rowId = insertPersonIgnore(person)
        if (rowId != -1L) return rowId
        val existing = getPersonByUuid(person.personUuid)
            ?: if (person.id != 0L) getPersonById(person.id) else null
        return if (existing != null && existing.personUuid == person.personUuid) {
            updatePerson(person.copy(id = existing.id))
            existing.id
        } else {
            // Rare PK collision with a distinct personUuid (e.g. merge undo); preserve existing row
            insertPersonIgnore(person.copy(id = 0L))
        }
    }

    @Query("DELETE FROM people WHERE id = :personId")
    suspend fun deletePersonById(personId: Long)

    @Query("SELECT * FROM people WHERE id = :id")
    suspend fun getPersonById(id: Long): PersonEntity?

    @Query("SELECT * FROM people WHERE person_uuid = :uuid LIMIT 1")
    suspend fun getPersonByUuid(uuid: String): PersonEntity?

    @Query("SELECT * FROM people ORDER BY is_ignored ASC, display_name ASC, id ASC")
    suspend fun getAllPeople(): List<PersonEntity>

    @Query("SELECT * FROM people WHERE sync_pending = 1")
    suspend fun getPeoplePendingSync(): List<PersonEntity>

    @Query("SELECT * FROM people WHERE sync_pending = 1 ORDER BY updated_at DESC")
    fun observePeoplePendingSync(): Flow<List<PersonEntity>>

    @Query("UPDATE people SET sync_pending = 0 WHERE person_uuid IN (:uuids)")
    suspend fun clearPeopleSyncPending(uuids: List<String>)

    @Query(
        """
        SELECT
            p.*,
            COUNT(DISTINCT CASE
                WHEN mc.accessible = 1 AND mc.copy_removal_state = 'active'
                     AND mi.pc_analysis_state != 'excluded'
                     AND f.review_state != 'rejected'
                     AND NOT EXISTS (
                         SELECT 1 FROM excluded_albums ea
                         WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                     )
                THEN mi.id
            END) AS media_count,
            COALESCE(
                (SELECT mc2.mobile_uri
                 FROM faces cf
                 INNER JOIN media_items mi2 ON mi2.id = cf.media_id
                 INNER JOIN media_copies mc2 ON mc2.media_id = mi2.id
                 WHERE cf.id = p.cover_face_id
                   AND cf.person_id = p.id
                   AND mi2.pc_analysis_state != 'excluded'
                   AND mc2.accessible = 1
                   AND mc2.copy_removal_state = 'active'
                   AND NOT EXISTS (
                       SELECT 1 FROM excluded_albums ea2
                       WHERE ea2.volume_name = mc2.volume_name AND ea2.bucket_id = mc2.bucket_id
                   )
                 LIMIT 1),
                (SELECT mc3.mobile_uri
                 FROM faces f3
                 INNER JOIN media_items mi3 ON mi3.id = f3.media_id
                 INNER JOIN media_copies mc3 ON mc3.media_id = mi3.id
                 WHERE f3.person_id = p.id
                   AND f3.review_state != 'rejected'
                   AND mi3.pc_analysis_state != 'excluded'
                   AND mc3.accessible = 1
                   AND mc3.copy_removal_state = 'active'
                   AND NOT EXISTS (
                       SELECT 1 FROM excluded_albums ea3
                       WHERE ea3.volume_name = mc3.volume_name AND ea3.bucket_id = mc3.bucket_id
                   )
                 ORDER BY f3.quality_score DESC
                 LIMIT 1)
            ) AS cover_uri,
            COALESCE(
                (SELECT cf2.bbox_norm_json
                 FROM faces cf2
                 INNER JOIN media_items mi4 ON mi4.id = cf2.media_id
                 INNER JOIN media_copies mc4 ON mc4.media_id = mi4.id
                 WHERE cf2.id = p.cover_face_id
                   AND cf2.person_id = p.id
                   AND mi4.pc_analysis_state != 'excluded'
                   AND mc4.accessible = 1
                   AND mc4.copy_removal_state = 'active'
                   AND NOT EXISTS (
                       SELECT 1 FROM excluded_albums ea4
                       WHERE ea4.volume_name = mc4.volume_name AND ea4.bucket_id = mc4.bucket_id
                   )
                 LIMIT 1),
                (SELECT f4.bbox_norm_json
                 FROM faces f4
                 INNER JOIN media_items mi5 ON mi5.id = f4.media_id
                 INNER JOIN media_copies mc5 ON mc5.media_id = mi5.id
                 WHERE f4.person_id = p.id
                   AND f4.review_state != 'rejected'
                   AND mi5.pc_analysis_state != 'excluded'
                   AND mc5.accessible = 1
                   AND mc5.copy_removal_state = 'active'
                   AND NOT EXISTS (
                       SELECT 1 FROM excluded_albums ea5
                       WHERE ea5.volume_name = mc5.volume_name AND ea5.bucket_id = mc5.bucket_id
                   )
                 ORDER BY f4.quality_score DESC
                 LIMIT 1)
            ) AS cover_bbox_json,
            (SELECT COUNT(*) FROM faces uf
             WHERE (uf.person_id = p.id OR uf.suggested_person_uuid = p.person_uuid)
               AND uf.review_state = 'uncertain') AS uncertain_count
        FROM people p
        LEFT JOIN faces f ON f.person_id = p.id
        LEFT JOIN media_items mi ON mi.id = f.media_id
        LEFT JOIN media_copies mc ON mc.media_id = mi.id
        WHERE p.is_ignored = 0
          AND p.deleted = 0
          AND p.merged_into_uuid IS NULL
        GROUP BY p.id
        ORDER BY (p.display_name IS NULL) ASC, media_count DESC, p.display_name ASC
        """
    )
    fun observeConfirmedPeopleWithCounts(): Flow<List<PersonWithCount>>

    @Query("SELECT * FROM people WHERE is_ignored = 1 AND deleted = 0 AND merged_into_uuid IS NULL ORDER BY display_name ASC")
    fun observeHiddenPeople(): Flow<List<PersonEntity>>

    // --- Independent PC Person Links ("Needs a name" groups & confirmed PC links) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPcPersonLink(link: PcPersonLinkEntity)

    @Query("SELECT * FROM pc_person_links WHERE pc_id = :pcId AND pc_person_id = :pcPersonId LIMIT 1")
    suspend fun getPcPersonLink(pcId: String, pcPersonId: String): PcPersonLinkEntity?

    @Query("SELECT * FROM pc_person_links WHERE pc_id = :pcId")
    suspend fun getAllPcPersonLinksForPc(pcId: String): List<PcPersonLinkEntity>

    @Query("SELECT * FROM pc_person_links WHERE link_state = 'unnamed' ORDER BY observation_count DESC, updated_at DESC")
    fun observeUnnamedPcPersonGroups(): Flow<List<PcPersonLinkEntity>>

    @Query("SELECT * FROM pc_person_links WHERE person_uuid = :personUuid")
    suspend fun getPcLinksForPersonUuid(personUuid: String): List<PcPersonLinkEntity>

    @Query("UPDATE pc_person_links SET person_uuid = :targetUuid, link_revision = link_revision + 1, updated_at = :now WHERE person_uuid = :sourceUuid")
    suspend fun redirectPcPersonLinks(sourceUuid: String, targetUuid: String, now: String)

    @Query("DELETE FROM pc_person_links WHERE pc_id = :pcId")
    suspend fun deletePcPersonLinksForPc(pcId: String)

    @Query("SELECT * FROM pc_person_links")
    suspend fun getAllPcPersonLinks(): List<PcPersonLinkEntity>

    @Query("DELETE FROM pc_person_links WHERE pc_id = :pcId AND pc_person_id = :pcPersonId")
    suspend fun deletePcPersonLink(pcId: String, pcPersonId: String)

    @Query("UPDATE people SET cover_face_id = NULL WHERE cover_face_id IN (:faceIds)")
    suspend fun clearCoverFaceIds(faceIds: List<Long>)

    // --- Faces ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFaceIgnore(face: FaceEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFacesIgnore(faces: List<FaceEntity>): List<Long>

    @Update
    suspend fun updateFace(face: FaceEntity)

    @Transaction
    suspend fun insertFace(face: FaceEntity): Long {
        val rowId = insertFaceIgnore(face)
        if (rowId != -1L) return rowId
        val existing = getFaceByUuid(face.faceUuid)
            ?: if (face.id != 0L) getFaceById(face.id) else null
        return if (existing != null && existing.faceUuid == face.faceUuid) {
            updateFace(face.copy(id = existing.id))
            existing.id
        } else {
            insertFaceIgnore(face.copy(id = 0L))
        }
    }

    @Transaction
    suspend fun insertFaces(faces: List<FaceEntity>) {
        if (faces.isEmpty()) return
        val rowIds = insertFacesIgnore(faces)
        for (i in faces.indices) {
            if (rowIds[i] == -1L) {
                val f = faces[i]
                val existing = getFaceByUuid(f.faceUuid)
                    ?: if (f.id != 0L) getFaceById(f.id) else null
                if (existing != null && existing.faceUuid == f.faceUuid) {
                    updateFace(f.copy(id = existing.id))
                } else {
                    insertFaceIgnore(f.copy(id = 0L))
                }
            }
        }
    }

    @Query("SELECT * FROM faces WHERE id = :id")
    suspend fun getFaceById(id: Long): FaceEntity?

    @Query("SELECT * FROM faces WHERE face_uuid = :uuid LIMIT 1")
    suspend fun getFaceByUuid(uuid: String): FaceEntity?

    @Query("SELECT * FROM faces WHERE media_id = :mediaId ORDER BY start_sec ASC, quality_score DESC")
    suspend fun getFacesForMedia(mediaId: Long): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE media_id = :mediaId ORDER BY start_sec ASC, quality_score DESC")
    fun observeFacesForMedia(mediaId: Long): Flow<List<FaceEntity>>

    @Query("SELECT * FROM faces WHERE media_id IN (:mediaIds) AND review_state != 'rejected'")
    suspend fun getFacesForMediaIds(mediaIds: List<Long>): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE person_id = :personId AND review_state != 'rejected' ORDER BY quality_score DESC")
    suspend fun getFacesForPerson(personId: Long): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE pc_id = :pcId AND pc_person_id = :pcPersonId ORDER BY quality_score DESC")
    suspend fun getFacesForPcGroup(pcId: String, pcPersonId: String): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE pc_id = :pcId AND observation_id = :observationId LIMIT 1")
    suspend fun getFaceByObservationId(pcId: String, observationId: String): FaceEntity?

    @Query("SELECT * FROM faces WHERE pc_id = :pcId")
    suspend fun getFacesForPc(pcId: String): List<FaceEntity>

    @Query(
        """
        SELECT f.*, mc.mobile_uri AS mobile_uri, mi.media_type AS media_type, mi.file_hash AS file_hash
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE f.review_state = 'uncertain'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND mi.pc_analysis_state != 'excluded'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY f.id
        ORDER BY f.confidence DESC
        """
    )
    fun observeUncertainFaces(): Flow<List<UncertainFaceReviewItem>>

    @Transaction
    @Query(
        """
        SELECT DISTINCT mc.*, mn.body AS note_body
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        LEFT JOIN memory_notes mn ON mn.file_hash = mi.file_hash
        WHERE f.person_id = :personId
          AND f.review_state != 'rejected'
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY mi.id
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, mi.updated_at) DESC
        """
    )
    fun observeMediaForPerson(personId: Long): Flow<List<TimelineMediaItem>>

    @Query(
        """
        UPDATE faces
        SET person_id = :targetPersonId,
            decision_revision = CASE WHEN decision_revision > 0 THEN decision_revision + 1 ELSE 2 END
        WHERE person_id = :sourcePersonId
        """
    )
    suspend fun reassignAllFacesFromPerson(sourcePersonId: Long, targetPersonId: Long)

    @Query(
        """
        UPDATE faces
        SET person_id = :targetPersonId,
            review_state = 'confirmed',
            decision_revision = CASE
                WHEN person_id IS NOT NULL AND person_id != :targetPersonId THEN CASE WHEN decision_revision > 0 THEN decision_revision + 1 ELSE 2 END
                WHEN decision_revision > 0 THEN decision_revision + 1
                ELSE 1
            END
        WHERE pc_id = :pcId AND pc_person_id = :pcPersonId AND manual_lock = 0 AND review_state != 'rejected'
        """
    )
    suspend fun assignUnlockedFacesForPcGroup(pcId: String, pcPersonId: String, targetPersonId: Long)

    @Query("DELETE FROM faces WHERE media_id = :mediaId AND pc_id = :pcId AND manual_lock = 0")
    suspend fun deleteUnlockedPcFacesForMedia(mediaId: Long, pcId: String)

    @Query("SELECT DISTINCT media_id FROM faces WHERE person_id = :personId")
    suspend fun getMediaIdsForPerson(personId: Long): List<Long>

    // --- Face Cluster Management Queries ---
    @Query("SELECT * FROM faces WHERE id IN (:faceIds)")
    suspend fun getFacesByIds(faceIds: List<Long>): List<FaceEntity>

    @Query(
        """
        SELECT f.*, MIN(mc.mobile_uri) AS mobile_uri, mi.file_hash AS file_hash,
               mc.album AS album, mc.bucket_id AS bucket_id, mi.media_type AS media_type
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE f.pc_id = :pcId
          AND f.pc_person_id = :pcPersonId
          AND f.review_state != 'rejected'
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY f.id
        ORDER BY f.quality_score DESC, f.id DESC
        """
    )
    fun observeClusterFaceTiles(pcId: String, pcPersonId: String): Flow<List<ClusterFaceTileRow>>

    @Query(
        """
        SELECT f.*, MIN(mc.mobile_uri) AS mobile_uri, mi.file_hash AS file_hash,
               mc.album AS album, mc.bucket_id AS bucket_id, mi.media_type AS media_type
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE f.person_id = :personId
          AND f.review_state != 'rejected'
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY f.id
        ORDER BY f.quality_score DESC, f.id DESC
        """
    )
    fun observePersonFaceTiles(personId: Long): Flow<List<ClusterFaceTileRow>>

    @Query(
        """
        SELECT
            f.pc_id AS pc_id,
            f.pc_person_id AS pc_person_id,
            COUNT(DISTINCT mi.id) AS photo_count,
            COUNT(DISTINCT mc.bucket_id) AS album_count,
            GROUP_CONCAT(mc.album, CHAR(31)) AS album_names_csv,
            GROUP_CONCAT(mc.bucket_id, CHAR(31)) AS bucket_ids_csv
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE f.pc_id IS NOT NULL
          AND f.pc_person_id IS NOT NULL
          AND f.review_state != 'rejected'
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY f.pc_id, f.pc_person_id
        """
    )
    fun observeClusterAlbumCoverage(): Flow<List<ClusterAlbumCoverageRow>>

    @Query(
        """
        SELECT
            f.person_id AS person_id,
            COUNT(DISTINCT mi.id) AS photo_count,
            COUNT(DISTINCT mc.bucket_id) AS album_count,
            GROUP_CONCAT(mc.album, CHAR(31)) AS album_names_csv,
            GROUP_CONCAT(mc.bucket_id, CHAR(31)) AS bucket_ids_csv
        FROM faces f
        INNER JOIN media_items mi ON mi.id = f.media_id
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE f.person_id IS NOT NULL
          AND f.review_state != 'rejected'
          AND mi.pc_analysis_state != 'excluded'
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        GROUP BY f.person_id
        """
    )
    fun observePersonAlbumCoverage(): Flow<List<PersonAlbumCoverageRow>>

    @Query(
        """
        UPDATE faces
        SET pc_id = :targetPcId,
            pc_person_id = :targetPcPersonId
        WHERE pc_id = :sourcePcId
          AND pc_person_id = :sourcePcPersonId
          AND review_state != 'rejected'
        """
    )
    suspend fun reassignClusterFaces(
        sourcePcId: String,
        sourcePcPersonId: String,
        targetPcId: String,
        targetPcPersonId: String
    )

    @Query(
        """
        UPDATE faces
        SET pc_id = :targetPcId,
            pc_person_id = :targetPcPersonId,
            person_id = :targetPersonId,
            review_state = :reviewState,
            manual_lock = :manualLock,
            suggested_person_uuid = NULL
        WHERE id IN (:faceIds)
        """
    )
    suspend fun moveSpecificFaces(
        faceIds: List<Long>,
        targetPcId: String?,
        targetPcPersonId: String?,
        targetPersonId: Long?,
        reviewState: String,
        manualLock: Boolean
    )

    // --- Corrections, Rejections & Undo Log ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFaceCorrection(correction: FaceCorrectionEntity)

    @Query("SELECT * FROM face_corrections WHERE correction_uuid = :uuid LIMIT 1")
    suspend fun getFaceCorrectionByUuid(uuid: String): FaceCorrectionEntity?

    @Query("SELECT * FROM face_corrections ORDER BY edit_sequence ASC")
    suspend fun getAllFaceCorrections(): List<FaceCorrectionEntity>

    @Query("SELECT * FROM face_corrections WHERE edit_sequence > :afterSeq ORDER BY edit_sequence ASC")
    suspend fun getFaceCorrectionsAfterSeq(afterSeq: Long): List<FaceCorrectionEntity>

    @Query("SELECT * FROM face_corrections WHERE file_hash = :fileHash ORDER BY edit_sequence ASC")
    suspend fun getFaceCorrectionsForHash(fileHash: String): List<FaceCorrectionEntity>

    @Query("SELECT MAX(edit_sequence) FROM face_corrections")
    suspend fun getMaxFaceCorrectionEditSequence(): Long?

    @Query("DELETE FROM face_corrections WHERE file_hash = :fileHash")
    suspend fun deleteFaceCorrectionsForHash(fileHash: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPersonRejection(rejection: PersonRejectionEntity)

    @Query("SELECT * FROM person_rejections")
    suspend fun getAllPersonRejections(): List<PersonRejectionEntity>

    @Query("DELETE FROM person_rejections WHERE person_a_uuid = :a AND person_b_uuid = :b")
    suspend fun deletePersonRejection(a: String, b: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEditLog(log: PersonEditLogEntity)

    @Query("SELECT * FROM person_edit_log WHERE edit_uuid = :editUuid")
    suspend fun getEditLog(editUuid: String): PersonEditLogEntity?

    @Query("UPDATE person_edit_log SET reverted_at = :revertedAt WHERE edit_uuid = :editUuid")
    suspend fun markEditReverted(editUuid: String, revertedAt: String)

    // --- Merge & Split Events + Stratified 15-Reference Face Bootstrap ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPersonMergeEvent(event: PersonMergeEventEntity)

    @Query("SELECT * FROM person_merge_events WHERE edit_sequence > :afterSeq ORDER BY edit_sequence ASC")
    suspend fun getPersonMergeEventsAfterSeq(afterSeq: Long): List<PersonMergeEventEntity>

    @Query("SELECT * FROM person_merge_events ORDER BY edit_sequence ASC")
    suspend fun getAllPersonMergeEvents(): List<PersonMergeEventEntity>

    @Query("UPDATE person_merge_events SET reverted = 1, edit_sequence = :newSeq WHERE merge_event_uuid = :uuid")
    suspend fun markMergeEventReverted(uuid: String, newSeq: Long)

    @Query("SELECT MAX(edit_sequence) FROM person_merge_events")
    suspend fun getMaxMergeEditSequence(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPersonSplitEvent(event: PersonSplitEventEntity)

    @Query("SELECT * FROM person_split_events WHERE edit_sequence > :afterSeq ORDER BY edit_sequence ASC")
    suspend fun getPersonSplitEventsAfterSeq(afterSeq: Long): List<PersonSplitEventEntity>

    @Query("SELECT * FROM person_split_events ORDER BY edit_sequence ASC")
    suspend fun getAllPersonSplitEvents(): List<PersonSplitEventEntity>

    @Query("UPDATE person_split_events SET reverted = 1, edit_sequence = :newSeq WHERE split_event_uuid = :uuid")
    suspend fun markSplitEventReverted(uuid: String, newSeq: Long)

    @Query("SELECT MAX(edit_sequence) FROM person_split_events")
    suspend fun getMaxSplitEditSequence(): Long?

    @Query(
        """
        SELECT
            f.person_id AS person_id,
            p.person_uuid AS person_uuid,
            f.face_uuid AS face_uuid,
            mi.file_hash AS file_hash,
            f.start_sec AS segment_time_sec,
            f.bbox_norm_json AS bbox_norm_json,
            f.quality_score AS quality_score,
            f.pc_id AS source_pc_id,
            f.pc_person_id AS source_pc_person_id,
            f.observation_id AS observation_id,
            f.decision_id AS decision_id,
            f.decision_revision AS decision_revision,
            f.manual_lock AS manual_lock,
            COALESCE(mi.captured_at_utc, mi.capture_date_only, mi.updated_at) AS captured_sort_key
        FROM faces f
        INNER JOIN people p ON p.id = f.person_id
        INNER JOIN media_items mi ON mi.id = f.media_id
        WHERE p.is_ignored = 0
          AND p.deleted = 0
          AND p.merged_into_uuid IS NULL
          AND p.display_name IS NOT NULL
          AND TRIM(p.display_name) != ''
          AND f.review_state IN ('confirmed', 'pc_auto')
          AND mi.pc_analysis_state != 'excluded'
          AND EXISTS (
              SELECT 1 FROM media_copies mc
              WHERE mc.media_id = mi.id
                AND mc.accessible = 1
                AND mc.copy_removal_state = 'active'
                AND NOT EXISTS (
                    SELECT 1 FROM excluded_albums ea
                    WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                )
          )
        ORDER BY p.id ASC, f.manual_lock DESC, f.quality_score DESC
        """
    )
    suspend fun getAuthorizedFacesForBootstrap(): List<AuthorizedPersonReferenceRow>

    // --- Memory Notes ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemoryNote(note: MemoryNoteEntity)

    @Query("SELECT * FROM memory_notes WHERE file_hash = :fileHash")
    suspend fun getMemoryNote(fileHash: String): MemoryNoteEntity?

    @Query("SELECT * FROM memory_notes WHERE file_hash = :fileHash")
    fun observeMemoryNote(fileHash: String): Flow<MemoryNoteEntity?>

    @Query("SELECT * FROM memory_notes WHERE file_hash IN (:hashes)")
    suspend fun getMemoryNotesForHashes(hashes: List<String>): List<MemoryNoteEntity>

    @Query("SELECT * FROM memory_notes")
    suspend fun getAllMemoryNotes(): List<MemoryNoteEntity>

    @Query("DELETE FROM memory_notes WHERE file_hash = :fileHash")
    suspend fun deleteMemoryNoteByHash(fileHash: String)

    // --- Independent Per-PC Task History & Bulk Sync Planning ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPcTaskHistory(entry: PcTaskHistoryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPcTaskHistoryBatch(entries: List<PcTaskHistoryEntity>)

    @Query("SELECT * FROM pc_task_history WHERE pc_id = :pcId")
    suspend fun getAllTaskHistoryForPc(pcId: String): List<PcTaskHistoryEntity>

    @Query("SELECT * FROM pc_task_history WHERE file_hash = :fileHash")
    suspend fun getTaskHistoryForHash(fileHash: String): List<PcTaskHistoryEntity>

    @Query("DELETE FROM pc_task_history WHERE pc_id = :pcId AND file_hash IN (:hashes)")
    suspend fun deleteTaskHistoryForPcAndHashes(pcId: String, hashes: List<String>)

    @Query("DELETE FROM pc_task_history WHERE pc_id = :pcId")
    suspend fun deleteTaskHistoryForPc(pcId: String)

    @Query("DELETE FROM pc_task_history WHERE file_hash = :fileHash")
    suspend fun deleteTaskHistoryForHash(fileHash: String)

    @Query("DELETE FROM sync_uploads WHERE original_sha256 = :fileHash")
    suspend fun deleteSyncUploadsForHash(fileHash: String)

    @Query("UPDATE pc_task_history SET state = 'pending', error_message = NULL WHERE pc_id = :pcId AND state = 'failed'")
    suspend fun resetFailedTaskHistoryForPc(pcId: String)

    @Query("UPDATE media_items SET pc_analysis_state = 'pending_pc' WHERE pc_analysis_state = 'failed'")
    suspend fun resetFailedMediaToPending()

    @Query("UPDATE media_items SET pc_analysis_state = :newState WHERE pc_analysis_state = 'processing'")
    suspend fun resetOrphanedProcessingMediaToState(newState: String)

    @Query("UPDATE media_items SET pc_analysis_state = :toState WHERE file_hash IN (:hashes) AND pc_analysis_state = :fromState")
    suspend fun resetMediaStateByHashes(hashes: List<String>, fromState: String, toState: String)

    // --- Paired PCs & Resumable Sync Batches ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPairedPc(pc: PairedPcEntity)

    @Query(
        """
        UPDATE paired_pcs
        SET host_hint = COALESCE(:hostHint, host_hint),
            last_sync_utc = :lastSyncUtc,
            last_synced_count = :lastSyncedCount,
            last_synced_edit_seq = MAX(last_synced_edit_seq, :lastSyncedEditSeq)
        WHERE pc_id = :pcId AND session_token = :sessionToken
        """
    )
    suspend fun updatePairedPcSyncStats(
        pcId: String,
        sessionToken: String,
        hostHint: String?,
        lastSyncUtc: String,
        lastSyncedCount: Int,
        lastSyncedEditSeq: Long
    ): Int

    @Query(
        """
        UPDATE paired_pcs
        SET protocol_version = :protocolVersion,
            max_chunk_bytes = :maxChunkBytes,
            max_open_batches = :maxOpenBatches,
            image_group_items = :imageGroupItems,
            video_group_items = :videoGroupItems,
            image_batch_bytes = :imageBatchBytes,
            video_batch_bytes = :videoBatchBytes,
            embedding_dimensions = :embeddingDimensions
        WHERE pc_id = :pcId AND session_token = :sessionToken
        """
    )
    suspend fun updatePairedPcCapabilities(
        pcId: String,
        sessionToken: String,
        protocolVersion: Int,
        maxChunkBytes: Int,
        maxOpenBatches: Int,
        imageGroupItems: Int,
        videoGroupItems: Int,
        imageBatchBytes: Long,
        videoBatchBytes: Long,
        embeddingDimensions: Int
    ): Int

    @Query(
        """
        UPDATE paired_pcs
        SET last_synced_identity_version = :identityVersion
        WHERE pc_id = :pcId AND session_token = :sessionToken
        """
    )
    suspend fun updatePairedPcIdentityVersion(
        pcId: String,
        sessionToken: String,
        identityVersion: Int
    ): Int

    @Query("SELECT * FROM paired_pcs ORDER BY last_sync_utc DESC")
    fun observePairedPcs(): Flow<List<PairedPcEntity>>

    @Query("SELECT * FROM paired_pcs ORDER BY last_sync_utc DESC")
    suspend fun getAllPairedPcs(): List<PairedPcEntity>

    @Query("SELECT * FROM paired_pcs WHERE pc_id = :pcId LIMIT 1")
    suspend fun getPairedPc(pcId: String): PairedPcEntity?

    @Query("DELETE FROM paired_pcs WHERE pc_id = :pcId")
    suspend fun deletePairedPc(pcId: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSyncBatchIgnore(batch: SyncBatchEntity): Long

    @Update
    suspend fun updateSyncBatch(batch: SyncBatchEntity)

    @Transaction
    suspend fun upsertSyncBatch(batch: SyncBatchEntity) {
        if (insertSyncBatchIgnore(batch) == -1L) {
            updateSyncBatch(batch)
        }
    }

    @Query("SELECT * FROM sync_batches WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId LIMIT 1")
    suspend fun getSyncBatch(deviceId: String, pcId: String, batchId: String): SyncBatchEntity?

    @Query(
        """
        SELECT * FROM sync_batches
        WHERE device_id = :deviceId AND pc_id = :pcId
          AND status IN ('uploading', 'queued', 'processing', 'ready', 'cleanup_pending')
        ORDER BY created_at DESC
        LIMIT 1
        """
    )
    suspend fun getLatestOpenSyncBatchForPc(deviceId: String, pcId: String): SyncBatchEntity?

    @Query(
        """
        SELECT * FROM sync_batches
        WHERE device_id = :deviceId AND pc_id = :pcId
          AND status IN ('uploading', 'queued', 'processing', 'ready', 'cleanup_pending')
        ORDER BY created_at ASC
        """
    )
    suspend fun getAllOpenSyncBatchesForPc(deviceId: String, pcId: String): List<SyncBatchEntity>

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE pc_id = :pcId AND status IN ('uploading', 'queued', 'processing', 'ready', 'cleanup_pending')")
    suspend fun cancelOpenBatchesForPc(pcId: String)

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE status IN ('uploading', 'queued', 'processing') AND created_at < :cutoffIso")
    suspend fun cancelStaleOpenSyncBatches(cutoffIso: String): Int

    @Query("SELECT COUNT(*) FROM sync_batches WHERE status IN ('queued', 'processing')")
    suspend fun countActiveProcessingBatches(): Int

    @Query("SELECT COUNT(*) FROM media_items WHERE pc_analysis_state = 'processing'")
    suspend fun countProcessingMediaItems(): Int

    @Query("SELECT * FROM media_items WHERE pc_analysis_state = 'failed'")
    suspend fun getFailedMediaItems(): List<MediaItemEntity>

    @Query("UPDATE pc_task_history SET state = 'pending', error_message = NULL WHERE file_hash IN (:hashes) AND state = 'failed'")
    suspend fun resetFailedTaskHistoryForHashes(hashes: List<String>)

    @Query(
        """
        SELECT DISTINCT mi.id FROM media_items mi
        INNER JOIN media_copies mc ON mc.media_id = mi.id
        WHERE mc.accessible = 1 AND mc.copy_removal_state = 'active'
        """
    )
    suspend fun getActiveMediaIds(): List<Long>

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE pc_id = :pcId AND status = 'uploading'")
    suspend fun cancelUploadingBatchesForPc(pcId: String)

    @Query("UPDATE sync_batches SET status = :status WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId")
    suspend fun updateSyncBatchStatus(deviceId: String, pcId: String, batchId: String, status: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncUpload(upload: SyncUploadEntity)

    @Query("SELECT * FROM sync_uploads WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId AND original_sha256 = :originalSha256 LIMIT 1")
    suspend fun getSyncUpload(deviceId: String, pcId: String, batchId: String, originalSha256: String): SyncUploadEntity?

    @Query("SELECT original_sha256 FROM sync_uploads WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId")
    suspend fun getSyncUploadHashesForBatch(deviceId: String, pcId: String, batchId: String): List<String>

    // --- Multimodal Vector Embeddings (Candidate-Scoped + Keyset-Paged) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEmbeddingRaw(embedding: MediaEmbeddingEntity): Long

    suspend fun upsertEmbedding(embedding: MediaEmbeddingEntity): Long =
        upsertEmbeddingRaw(embedding.copy(momentKey = embedding.momentId ?: -1L))

    @Query(
        """
        SELECT * FROM media_embeddings
        WHERE media_id IN (:mediaIds)
          AND model_id = :modelId
          AND model_revision = :modelRevision
        """
    )
    suspend fun getEmbeddingsForMediaIds(
        mediaIds: List<Long>,
        modelId: String,
        modelRevision: String
    ): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT * FROM media_embeddings
        WHERE media_id IN (:mediaIds)
          AND model_id = :modelId
          AND model_revision IN (:modelRevisions)
        """
    )
    suspend fun getEmbeddingsForMediaIdsCompatible(
        mediaIds: List<Long>,
        modelId: String,
        modelRevisions: List<String>
    ): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT DISTINCT e.media_id FROM media_embeddings e
        WHERE e.model_id = :modelId AND e.model_revision = :modelRevision
        """
    )
    suspend fun getCompatibleEmbeddingMediaIds(modelId: String, modelRevision: String): List<Long>

    @Query(
        """
        SELECT DISTINCT e.media_id FROM media_embeddings e
        WHERE e.model_id = :modelId AND e.model_revision IN (:modelRevisions)
        """
    )
    suspend fun getCompatibleEmbeddingMediaIdsForRevisions(
        modelId: String,
        modelRevisions: List<String>
    ): List<Long>

    @Query(
        """
        SELECT
            COUNT(*) AS row_count,
            COALESCE(MAX(id), 0) AS max_id,
            MAX(updated_at) AS max_updated_at
        FROM media_embeddings
        WHERE model_id = :modelId
          AND model_revision IN (:modelRevisions)
        """
    )
    suspend fun getEmbeddingCacheFingerprint(
        modelId: String,
        modelRevisions: List<String>
    ): EmbeddingCacheFingerprint

    @Query(
        """
        SELECT e.* FROM media_embeddings e
        INNER JOIN media_items mi ON mi.id = e.media_id
        WHERE e.id > :lastSeenId
          AND e.model_id = :modelId
          AND e.model_revision = :modelRevision
          AND mi.pc_analysis_state != 'excluded'
          AND EXISTS (
              SELECT 1 FROM media_copies mc
              WHERE mc.media_id = mi.id
                AND mc.accessible = 1
                AND mc.copy_removal_state = 'active'
                AND NOT EXISTS (
                    SELECT 1 FROM excluded_albums ea
                    WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                )
          )
        ORDER BY e.id ASC
        LIMIT :limit
        """
    )
    suspend fun getEligibleEmbeddingsAfterId(
        modelId: String,
        modelRevision: String,
        lastSeenId: Long,
        limit: Int
    ): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT e.* FROM media_embeddings e
        INNER JOIN media_items mi ON mi.id = e.media_id
        WHERE e.id > :lastSeenId
          AND e.model_id = :modelId
          AND e.model_revision IN (:modelRevisions)
          AND mi.pc_analysis_state != 'excluded'
          AND EXISTS (
              SELECT 1 FROM media_copies mc
              WHERE mc.media_id = mi.id
                AND mc.accessible = 1
                AND mc.copy_removal_state = 'active'
                AND NOT EXISTS (
                    SELECT 1 FROM excluded_albums ea
                    WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                )
          )
        ORDER BY e.id ASC
        LIMIT :limit
        """
    )
    suspend fun getEligibleEmbeddingsAfterIdCompatible(
        modelId: String,
        modelRevisions: List<String>,
        lastSeenId: Long,
        limit: Int
    ): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT * FROM media_embeddings
        WHERE id > :lastSeenId
          AND model_id = :modelId
          AND model_revision IN (:modelRevisions)
        ORDER BY id ASC
        LIMIT :limit
        """
    )
    suspend fun getAllEmbeddingsAfterIdCompatible(
        modelId: String,
        modelRevisions: List<String>,
        lastSeenId: Long,
        limit: Int
    ): List<MediaEmbeddingEntity>

    @Query("DELETE FROM media_embeddings WHERE media_id = :mediaId")
    suspend fun deleteEmbeddingsForMedia(mediaId: Long)
}
