package com.example.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

data class TimelineMediaItem(
    @Embedded(prefix = "copy_") val copy: MediaCopyEntity,
    @Embedded(prefix = "item_") val item: MediaItemEntity?,
    val noteBody: String?
)

data class PersonWithCount(
    @Embedded val person: PersonEntity,
    val photoCount: Int,
    val coverUri: String?,
    val coverBboxJson: String?,
    val coverCropPath: String? = null
)

data class AlbumSummary(
    val volumeName: String,
    val bucketId: String,
    val albumName: String,
    val itemCount: Int,
    val indexedCount: Int,
    val coverUri: String?,
    val isExcluded: Boolean
)

data class QualityCountsRow(
    val totalEligible: Int,
    val pcHdCount: Int,
    val mobileDraftCount: Int,
    val pendingCount: Int
)

@Dao
interface GalleryDao {
    // --- Media Items ---
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMediaItem(item: MediaItemEntity): Long

    @Update
    suspend fun updateMediaItem(item: MediaItemEntity)

    @Query("SELECT * FROM media_items WHERE id = :id")
    suspend fun getMediaItemById(id: Long): MediaItemEntity?

    @Query("SELECT * FROM media_items WHERE file_hash = :fileHash LIMIT 1")
    suspend fun getMediaItemByHash(fileHash: String): MediaItemEntity?

    @Query("SELECT * FROM media_items")
    suspend fun getAllMediaItems(): List<MediaItemEntity>

    @Query("SELECT * FROM media_items WHERE index_tier = 'pending_pc_sync'")
    suspend fun getPendingMediaItems(): List<MediaItemEntity>

    /**
     * Finds all eligible items that still need on-device visual or face analysis — including items
     * marked pending, mobile_draft, or even pc_hd/pc_partial if local face detection has not run yet.
     */
    @Query(
        """
        SELECT mi.* FROM media_items mi
        WHERE mi.index_tier != 'excluded'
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
          AND (
              (
                  mi.index_tier NOT IN ('pc_hd', 'pc_partial')
                  AND NOT EXISTS (
                      SELECT 1 FROM processing_status ps
                      WHERE ps.media_id = mi.id
                        AND ps.stage = 'visual'
                        AND ps.state IN ('done', 'skipped', 'failed_permanent')
                  )
              )
              OR NOT EXISTS (
                  SELECT 1 FROM processing_status ps
                  WHERE ps.media_id = mi.id
                    AND ps.stage IN ('local_face', 'faces')
                    AND ps.state IN ('done', 'skipped', 'failed_permanent')
              )
          )
        """
    )
    suspend fun getItemsNeedingLocalAnalysis(): List<MediaItemEntity>

    @Query(
        """
        SELECT * FROM media_items
        WHERE captured_at_utc IS NOT NULL
          AND captured_at_utc >= :minUtc
          AND captured_at_utc <= :maxUtc
          AND index_tier != 'excluded'
        """
    )
    suspend fun getMediaItemsCapturedBetween(minUtc: String, maxUtc: String): List<MediaItemEntity>

    @Query(
        """
        SELECT * FROM media_items
        WHERE capture_date_only = :dateOnly
          AND photo_phash IS NOT NULL
          AND index_tier != 'excluded'
        """
    )
    suspend fun getMediaItemsWithPhashByDate(dateOnly: String): List<MediaItemEntity>

    @Query(
        """
        SELECT mi.* FROM media_items mi
        WHERE mi.id != :excludeMediaId
          AND mi.media_type = 'image'
          AND mi.photo_phash IS NOT NULL
          AND mi.index_tier != 'excluded'
          AND (
              EXISTS (SELECT 1 FROM faces f WHERE f.media_id = mi.id AND f.person_id IS NOT NULL)
              OR EXISTS (SELECT 1 FROM memory_notes mn WHERE mn.file_hash = mi.file_hash AND TRIM(mn.body) != '')
          )
        """
    )
    suspend fun getTaggedImagesWithPhash(excludeMediaId: Long): List<MediaItemEntity>

    /**
     * Selects eligible items missing a compatible visual embedding (image / video_frame) so
     * an OCR-only or transcript-only text vector never blocks visual embedding backfill (R22).
     */
    @Query(
        """
        SELECT mi.* FROM media_items mi
        WHERE mi.index_tier != 'excluded'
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
          AND NOT EXISTS (
              SELECT 1 FROM media_embeddings me
              WHERE me.media_id = mi.id
                AND me.modality IN ('image', 'video_frame')
                AND me.model_id = 'google/embeddinggemma-2'
                AND me.model_revision = 'embeddinggemma-2-multimodal-v1'
          )
        """
    )
    suspend fun getMediaItemsMissingEmbeddings(): List<MediaItemEntity>

    @Query(
        """
        SELECT
            COUNT(DISTINCT mi.id) AS totalEligible,
            COALESCE(SUM(CASE WHEN mi.index_tier = 'pc_hd' THEN 1 ELSE 0 END), 0) AS pcHdCount,
            COALESCE(SUM(CASE WHEN mi.index_tier = 'mobile_draft' THEN 1 ELSE 0 END), 0) AS mobileDraftCount,
            COALESCE(SUM(CASE WHEN mi.index_tier = 'pending_pc_sync' THEN 1 ELSE 0 END), 0) AS pendingCount
        FROM media_items mi
        WHERE mi.index_tier != 'excluded'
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
        """
    )
    fun observeQualityCounts(): Flow<QualityCountsRow>

    @Query(
        """
        SELECT DISTINCT mi.place_name FROM media_items mi
        WHERE mi.place_name IS NOT NULL
          AND mi.place_name != ''
          AND mi.index_tier != 'excluded'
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
        """
    )
    fun observeDistinctPlaces(): Flow<List<String>>

    @Query(
        """
        SELECT DISTINCT mi.place_name FROM media_items mi
        WHERE mi.place_name IS NOT NULL
          AND mi.place_name != ''
          AND mi.index_tier != 'excluded'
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
        """
    )
    suspend fun getDistinctPlaces(): List<String>

    // --- Media Copies ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMediaCopy(copy: MediaCopyEntity)

    @Query("SELECT * FROM media_copies WHERE mobile_uri = :uri LIMIT 1")
    suspend fun getMediaCopyByUri(uri: String): MediaCopyEntity?

    @Query("SELECT * FROM media_copies WHERE media_id = :mediaId")
    suspend fun getCopiesForMedia(mediaId: Long): List<MediaCopyEntity>

    @Query("SELECT * FROM media_copies WHERE media_id IN (:mediaIds) AND accessible = 1 AND copy_removal_state = 'active'")
    suspend fun getActiveCopiesForMediaIds(mediaIds: List<Long>): List<MediaCopyEntity>

    @Query("SELECT DISTINCT album FROM media_copies WHERE volume_name = :volumeName AND bucket_id = :bucketId AND album != ''")
    suspend fun getDistinctAlbumNamesForBucket(volumeName: String, bucketId: String): List<String>

    @Query("SELECT * FROM media_copies WHERE accessible = 1 AND copy_removal_state = 'active'")
    suspend fun getAllActiveCopies(): List<MediaCopyEntity>

    @Query(
        """
        SELECT COUNT(*) FROM media_copies mc
        WHERE mc.media_id = :mediaId
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        """
    )
    suspend fun countEligibleCopiesForMedia(mediaId: Long): Int

    @Query(
        """
        SELECT
            mc.mobile_uri AS copy_mobile_uri,
            mc.media_id AS copy_media_id,
            mc.source_kind AS copy_source_kind,
            mc.mediastore_id AS copy_mediastore_id,
            mc.volume_name AS copy_volume_name,
            mc.bucket_id AS copy_bucket_id,
            mc.size_bytes AS copy_size_bytes,
            mc.modified_epoch AS copy_modified_epoch,
            mc.generation_modified AS copy_generation_modified,
            mc.album AS copy_album,
            mc.display_name AS copy_display_name,
            mc.accessible AS copy_accessible,
            mc.copy_removal_state AS copy_copy_removal_state,
            mc.removed_at_utc AS copy_removed_at_utc,
            mi.id AS item_id,
            mi.file_hash AS item_file_hash,
            mi.photo_phash AS item_photo_phash,
            mi.capture_time_raw AS item_capture_time_raw,
            mi.capture_date_only AS item_capture_date_only,
            mi.capture_time_source AS item_capture_time_source,
            mi.media_type AS item_media_type,
            mi.width AS item_width,
            mi.height AS item_height,
            mi.duration_sec AS item_duration_sec,
            mi.captured_at_utc AS item_captured_at_utc,
            mi.lat AS item_lat,
            mi.lon AS item_lon,
            mi.place_name AS item_place_name,
            mi.place_admin AS item_place_admin,
            mi.place_country AS item_place_country,
            mi.solar_phase AS item_solar_phase,
            mi.solar_elevation AS item_solar_elevation,
            mi.solar_source AS item_solar_source,
            mi.is_screenshot AS item_is_screenshot,
            mi.burst_group_id AS item_burst_group_id,
            mi.visual_labels AS item_visual_labels,
            mi.ocr_text AS item_ocr_text,
            mi.mood_tags AS item_mood_tags,
            mi.caption AS item_caption,
            mi.transcript_status AS item_transcript_status,
            mi.index_tier AS item_index_tier,
            mi.updated_at AS item_updated_at,
            mn.body AS noteBody
        FROM media_copies mc
        LEFT JOIN media_items mi ON mc.media_id = mi.id
        LEFT JOIN memory_notes mn ON mi.file_hash = mn.file_hash
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, '') DESC, mc.modified_epoch DESC
        """
    )
    fun observeActiveTimeline(): Flow<List<TimelineMediaItem>>

    @Query(
        """
        SELECT
            mc.mobile_uri AS copy_mobile_uri,
            mc.media_id AS copy_media_id,
            mc.source_kind AS copy_source_kind,
            mc.mediastore_id AS copy_mediastore_id,
            mc.volume_name AS copy_volume_name,
            mc.bucket_id AS copy_bucket_id,
            mc.size_bytes AS copy_size_bytes,
            mc.modified_epoch AS copy_modified_epoch,
            mc.generation_modified AS copy_generation_modified,
            mc.album AS copy_album,
            mc.display_name AS copy_display_name,
            mc.accessible AS copy_accessible,
            mc.copy_removal_state AS copy_copy_removal_state,
            mc.removed_at_utc AS copy_removed_at_utc,
            mi.id AS item_id,
            mi.file_hash AS item_file_hash,
            mi.photo_phash AS item_photo_phash,
            mi.capture_time_raw AS item_capture_time_raw,
            mi.capture_date_only AS item_capture_date_only,
            mi.capture_time_source AS item_capture_time_source,
            mi.media_type AS item_media_type,
            mi.width AS item_width,
            mi.height AS item_height,
            mi.duration_sec AS item_duration_sec,
            mi.captured_at_utc AS item_captured_at_utc,
            mi.lat AS item_lat,
            mi.lon AS item_lon,
            mi.place_name AS item_place_name,
            mi.place_admin AS item_place_admin,
            mi.place_country AS item_place_country,
            mi.solar_phase AS item_solar_phase,
            mi.solar_elevation AS item_solar_elevation,
            mi.solar_source AS item_solar_source,
            mi.is_screenshot AS item_is_screenshot,
            mi.burst_group_id AS item_burst_group_id,
            mi.visual_labels AS item_visual_labels,
            mi.ocr_text AS item_ocr_text,
            mi.mood_tags AS item_mood_tags,
            mi.caption AS item_caption,
            mi.transcript_status AS item_transcript_status,
            mi.index_tier AS item_index_tier,
            mi.updated_at AS item_updated_at,
            mn.body AS noteBody
        FROM media_copies mc
        LEFT JOIN media_items mi ON mc.media_id = mi.id
        LEFT JOIN memory_notes mn ON mi.file_hash = mn.file_hash
        WHERE mc.accessible = 1
          AND mc.copy_removal_state = 'active'
          AND NOT EXISTS (
              SELECT 1 FROM excluded_albums ea
              WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
          )
        ORDER BY COALESCE(mi.captured_at_utc, mi.capture_date_only, '') DESC, mc.modified_epoch DESC
        """
    )
    suspend fun getActiveTimelineSnapshot(): List<TimelineMediaItem>

    @Query(
        """
        SELECT
            mc.mobile_uri AS copy_mobile_uri,
            mc.media_id AS copy_media_id,
            mc.source_kind AS copy_source_kind,
            mc.mediastore_id AS copy_mediastore_id,
            mc.volume_name AS copy_volume_name,
            mc.bucket_id AS copy_bucket_id,
            mc.size_bytes AS copy_size_bytes,
            mc.modified_epoch AS copy_modified_epoch,
            mc.generation_modified AS copy_generation_modified,
            mc.album AS copy_album,
            mc.display_name AS copy_display_name,
            mc.accessible AS copy_accessible,
            mc.copy_removal_state AS copy_copy_removal_state,
            mc.removed_at_utc AS copy_removed_at_utc,
            mi.id AS item_id,
            mi.file_hash AS item_file_hash,
            mi.photo_phash AS item_photo_phash,
            mi.capture_time_raw AS item_capture_time_raw,
            mi.capture_date_only AS item_capture_date_only,
            mi.capture_time_source AS item_capture_time_source,
            mi.media_type AS item_media_type,
            mi.width AS item_width,
            mi.height AS item_height,
            mi.duration_sec AS item_duration_sec,
            mi.captured_at_utc AS item_captured_at_utc,
            mi.lat AS item_lat,
            mi.lon AS item_lon,
            mi.place_name AS item_place_name,
            mi.place_admin AS item_place_admin,
            mi.place_country AS item_place_country,
            mi.solar_phase AS item_solar_phase,
            mi.solar_elevation AS item_solar_elevation,
            mi.solar_source AS item_solar_source,
            mi.is_screenshot AS item_is_screenshot,
            mi.burst_group_id AS item_burst_group_id,
            mi.visual_labels AS item_visual_labels,
            mi.ocr_text AS item_ocr_text,
            mi.mood_tags AS item_mood_tags,
            mi.caption AS item_caption,
            mi.transcript_status AS item_transcript_status,
            mi.index_tier AS item_index_tier,
            mi.updated_at AS item_updated_at,
            mn.body AS noteBody
        FROM media_copies mc
        LEFT JOIN media_items mi ON mc.media_id = mi.id
        LEFT JOIN memory_notes mn ON mi.file_hash = mn.file_hash
        WHERE mc.copy_removal_state != 'active'
        ORDER BY mc.removed_at_utc DESC
        """
    )
    fun observeRemovedCopies(): Flow<List<TimelineMediaItem>>

    @Query(
        """
        SELECT
            mc.volume_name AS volumeName,
            mc.bucket_id AS bucketId,
            MAX(mc.album) AS albumName,
            COUNT(*) AS itemCount,
            SUM(CASE WHEN mi.index_tier IN ('mobile_draft', 'pc_partial', 'pc_hd') THEN 1 ELSE 0 END) AS indexedCount,
            (SELECT mc2.mobile_uri FROM media_copies mc2
             WHERE mc2.volume_name = mc.volume_name
               AND mc2.bucket_id = mc.bucket_id
               AND mc2.accessible = 1
               AND mc2.copy_removal_state = 'active'
             ORDER BY mc2.modified_epoch DESC, mc2.mobile_uri ASC LIMIT 1) AS coverUri,
            CASE WHEN EXISTS (
                SELECT 1 FROM excluded_albums ea
                WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
            ) THEN 1 ELSE 0 END AS isExcluded
        FROM media_copies mc
        LEFT JOIN media_items mi ON mc.media_id = mi.id
        WHERE mc.accessible = 1 AND mc.copy_removal_state = 'active'
        GROUP BY mc.volume_name, mc.bucket_id
        ORDER BY itemCount DESC
        """
    )
    fun observeAlbums(): Flow<List<AlbumSummary>>

    @Query(
        """
        SELECT DISTINCT mc.media_id FROM media_copies mc
        WHERE mc.volume_name = :volumeName
          AND mc.bucket_id = :bucketId
          AND mc.media_id IS NOT NULL
          AND mc.accessible = 1
          AND mc.copy_removal_state = 'active'
        """
    )
    suspend fun getMediaIdsInAlbum(volumeName: String, bucketId: String): List<Long>

    @Query("UPDATE media_copies SET copy_removal_state = :state, removed_at_utc = :removedAt WHERE mobile_uri = :uri")
    suspend fun updateCopyRemovalState(uri: String, state: String, removedAt: String?)

    @Query("DELETE FROM media_copies WHERE mobile_uri = :uri")
    suspend fun deleteMediaCopyByUri(uri: String)

    @Query("SELECT COUNT(*) FROM media_copies WHERE source_kind = 'picker_grant' AND accessible = 1")
    fun observePickerGrantCount(): Flow<Int>

    // --- Video Segments ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVideoSegment(segment: VideoSegmentEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVideoSegments(segments: List<VideoSegmentEntity>): List<Long>

    @Query("SELECT * FROM video_segments WHERE media_id = :mediaId ORDER BY start_sec ASC")
    fun observeSegmentsForMedia(mediaId: Long): Flow<List<VideoSegmentEntity>>

    @Query("SELECT * FROM video_segments WHERE media_id = :mediaId ORDER BY start_sec ASC")
    suspend fun getSegmentsForMedia(mediaId: Long): List<VideoSegmentEntity>

    @Query("SELECT * FROM video_segments WHERE media_id IN (:mediaIds) ORDER BY start_sec ASC")
    suspend fun getSegmentsForMediaIds(mediaIds: List<Long>): List<VideoSegmentEntity>

    @Query("DELETE FROM video_segments WHERE media_id = :mediaId")
    suspend fun deleteSegmentsForMedia(mediaId: Long)

    @Query("DELETE FROM video_segments WHERE media_id = :mediaId AND segment_type = :segmentType")
    suspend fun deleteSegmentsByTypeForMedia(mediaId: Long, segmentType: String)

    /**
     * Deletes ONLY explicitly machine-generated utterances (`source = 'machine'`).
     * Preserves both `'manual'` and pre-v4 `'legacy_unknown'` captions so user-entered
     * subtitles are never lost on upgrade or PC re-transcription.
     */
    @Query("DELETE FROM video_segments WHERE media_id = :mediaId AND segment_type = 'utterance' AND source = 'machine'")
    suspend fun deleteMachineUtterancesForMedia(mediaId: Long)

    @Query("SELECT * FROM video_segments WHERE segment_type = 'utterance' AND source IN ('manual', 'legacy_unknown')")
    suspend fun getAllManualUtterances(): List<VideoSegmentEntity>

    @Query("SELECT * FROM video_segments WHERE media_id = :mediaId AND segment_type = 'keyframe' AND ABS(start_sec - :startSec) <= 0.25 LIMIT 1")
    suspend fun findKeyframeNearTime(mediaId: Long, startSec: Double): VideoSegmentEntity?

    // --- Pending Manual Video Captions (Restore-before-scan reconciliation) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPendingManualCaption(caption: PendingManualCaptionEntity): Long

    @Query("SELECT * FROM pending_manual_captions WHERE file_hash = :fileHash ORDER BY start_sec ASC")
    suspend fun getPendingManualCaptionsForHash(fileHash: String): List<PendingManualCaptionEntity>

    @Query("SELECT * FROM pending_manual_captions ORDER BY file_hash ASC, start_sec ASC")
    suspend fun getAllPendingManualCaptions(): List<PendingManualCaptionEntity>

    @Query("DELETE FROM pending_manual_captions WHERE file_hash = :fileHash")
    suspend fun deletePendingManualCaptionsForHash(fileHash: String)

    // --- People & Faces ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPersonRaw(person: PersonEntity): Long

    @Transaction
    suspend fun insertPerson(person: PersonEntity): Long {
        val existing = getPersonByUuid(person.personUuid)
        if (existing != null) {
            updatePerson(
                person.copy(
                    id = existing.id,
                    coverFaceId = person.coverFaceId ?: existing.coverFaceId,
                    mobileCentroidJson = person.mobileCentroidJson ?: existing.mobileCentroidJson
                )
            )
            return existing.id
        }
        val inserted = insertPersonRaw(person)
        if (inserted != -1L) return inserted
        val fallback = getPersonByUuid(person.personUuid)
        if (fallback != null) {
            updatePerson(
                person.copy(
                    id = fallback.id,
                    coverFaceId = person.coverFaceId ?: fallback.coverFaceId,
                    mobileCentroidJson = person.mobileCentroidJson ?: fallback.mobileCentroidJson
                )
            )
            return fallback.id
        }
        return inserted
    }

    @Update
    suspend fun updatePerson(person: PersonEntity)

    @Query("UPDATE people SET nudge_dismissed_until_utc = :untilUtc, updated_at = :updatedAt WHERE id = :personId")
    suspend fun updatePersonNudgeDismissed(personId: Long, untilUtc: String, updatedAt: String)

    @Query("SELECT * FROM people WHERE id = :id")
    suspend fun getPersonById(id: Long): PersonEntity?

    @Query("SELECT * FROM people WHERE person_uuid = :uuid LIMIT 1")
    suspend fun getPersonByUuid(uuid: String): PersonEntity?

    @Query("SELECT * FROM people")
    suspend fun getAllPeople(): List<PersonEntity>

    @Query("DELETE FROM people WHERE id = :id")
    suspend fun deletePersonById(id: Long)

    @Query(
        """
        SELECT p.*,
               COUNT(DISTINCT f.media_id) AS photoCount,
               (SELECT mc.mobile_uri FROM faces cf
                JOIN media_copies mc ON mc.media_id = cf.media_id
                WHERE cf.id = p.cover_face_id
                  AND cf.person_id = p.id
                  AND mc.accessible = 1
                  AND mc.copy_removal_state = 'active'
                  AND NOT EXISTS (
                      SELECT 1 FROM excluded_albums ea
                      WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                  )
                LIMIT 1) AS coverUri,
               (SELECT cf.bbox_norm_json FROM faces cf WHERE cf.id = p.cover_face_id AND cf.person_id = p.id LIMIT 1) AS coverBboxJson,
               (SELECT prc.crop_path FROM person_ref_crops prc
                JOIN faces cf ON cf.face_uuid = prc.source_face_uuid
                WHERE prc.person_id = p.id
                  AND cf.person_id = prc.person_id
                  AND prc.crop_path != ''
                  AND EXISTS (
                      SELECT 1 FROM media_copies mc
                      WHERE mc.media_id = cf.media_id
                        AND mc.accessible = 1
                        AND mc.copy_removal_state = 'active'
                        AND NOT EXISTS (
                            SELECT 1 FROM excluded_albums ea
                            WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                        )
                  )
                ORDER BY prc.id DESC LIMIT 1) AS coverCropPath
        FROM people p
        LEFT JOIN faces f ON f.person_id = p.id
            AND EXISTS (
                SELECT 1 FROM media_copies mc
                WHERE mc.media_id = f.media_id
                  AND mc.accessible = 1
                  AND mc.copy_removal_state = 'active'
                  AND NOT EXISTS (
                      SELECT 1 FROM excluded_albums ea
                      WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                  )
            )
        GROUP BY p.id
        ORDER BY p.is_ignored ASC, (p.display_name IS NULL) ASC, photoCount DESC, p.updated_at DESC
        """
    )
    fun observePeopleWithCounts(): Flow<List<PersonWithCount>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFaceRaw(face: FaceEntity): Long

    @Query("SELECT * FROM faces WHERE face_uuid = :faceUuid LIMIT 1")
    suspend fun getFaceByUuid(faceUuid: String): FaceEntity?

    @Transaction
    suspend fun insertFace(face: FaceEntity): Long {
        val existing = getFaceByUuid(face.faceUuid)
        if (existing != null) {
            updateFace(face.copy(id = existing.id))
            return existing.id
        }
        val inserted = insertFaceRaw(face)
        if (inserted != -1L) return inserted
        val fallback = getFaceByUuid(face.faceUuid)
        if (fallback != null) {
            updateFace(face.copy(id = fallback.id))
            return fallback.id
        }
        return inserted
    }

    @Update
    suspend fun updateFace(face: FaceEntity)

    @Query("SELECT * FROM faces WHERE id = :id")
    suspend fun getFaceById(id: Long): FaceEntity?

    @Query("SELECT * FROM faces WHERE media_id = :mediaId")
    fun observeFacesForMedia(mediaId: Long): Flow<List<FaceEntity>>

    @Query("SELECT * FROM faces WHERE media_id = :mediaId")
    suspend fun getFacesForMedia(mediaId: Long): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE media_id IN (:mediaIds)")
    suspend fun getFacesForMediaIds(mediaIds: List<Long>): List<FaceEntity>

    @Query("SELECT * FROM faces WHERE person_id = :personId ORDER BY quality_score DESC")
    suspend fun getFacesForPerson(personId: Long): List<FaceEntity>

    @Query("SELECT DISTINCT media_id FROM faces WHERE person_id = :personId")
    suspend fun getMediaIdsForPerson(personId: Long): List<Long>

    @Query("UPDATE faces SET person_id = :targetPersonId WHERE person_id = :sourcePersonId")
    suspend fun reassignAllFacesFromPerson(sourcePersonId: Long, targetPersonId: Long)

    @Query("DELETE FROM faces WHERE media_id = :mediaId")
    suspend fun deleteFacesForMedia(mediaId: Long)

    @Query("DELETE FROM faces WHERE media_id = :mediaId AND manual_lock = 0")
    suspend fun deleteUnlockedFacesForMedia(mediaId: Long)

    @Query(
        """
        SELECT f.* FROM faces f
        WHERE f.person_id = :personId
          AND EXISTS (
              SELECT 1 FROM media_copies mc
              WHERE mc.media_id = f.media_id
                AND mc.accessible = 1
                AND mc.copy_removal_state = 'active'
                AND NOT EXISTS (
                    SELECT 1 FROM excluded_albums ea
                    WHERE ea.volume_name = mc.volume_name AND ea.bucket_id = mc.bucket_id
                )
          )
        ORDER BY f.quality_score DESC
        """
    )
    suspend fun getEligibleFacesForPerson(personId: Long): List<FaceEntity>

    // --- Corrections, Undo Log, Rejections, Ref Crops ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFaceCorrection(correction: FaceCorrectionEntity)

    @Query("SELECT * FROM face_corrections WHERE correction_uuid = :correctionUuid LIMIT 1")
    suspend fun getFaceCorrectionByUuid(correctionUuid: String): FaceCorrectionEntity?

    @Query("DELETE FROM face_corrections WHERE correction_uuid = :correctionUuid")
    suspend fun deleteFaceCorrectionByUuid(correctionUuid: String)

    @Query("SELECT * FROM face_corrections WHERE file_hash = :fileHash ORDER BY edit_sequence DESC, updated_at DESC, correction_uuid DESC")
    suspend fun getCorrectionsForFileHash(fileHash: String): List<FaceCorrectionEntity>

    @Query("SELECT * FROM face_corrections WHERE person_uuid = :personUuid")
    suspend fun getCorrectionsByPersonUuid(personUuid: String): List<FaceCorrectionEntity>

    @Query("UPDATE face_corrections SET person_uuid = :newPersonUuid, updated_at = :updatedAt WHERE person_uuid = :oldPersonUuid")
    suspend fun migrateCorrectionsPersonUuid(oldPersonUuid: String, newPersonUuid: String, updatedAt: String)

    @Query("SELECT * FROM face_corrections")
    suspend fun getAllFaceCorrections(): List<FaceCorrectionEntity>

    @Query("SELECT MAX(edit_sequence) FROM face_corrections")
    suspend fun getMaxFaceCorrectionEditSequence(): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEditLog(log: PersonEditLogEntity)

    @Query("SELECT * FROM person_edit_log WHERE edit_uuid = :editUuid LIMIT 1")
    suspend fun getEditLog(editUuid: String): PersonEditLogEntity?

    @Query("SELECT * FROM person_edit_log ORDER BY created_at DESC LIMIT 25")
    fun observeRecentEditLogs(): Flow<List<PersonEditLogEntity>>

    @Query("UPDATE person_edit_log SET reverted_at = :revertedAt WHERE edit_uuid = :editUuid")
    suspend fun markEditReverted(editUuid: String, revertedAt: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPersonRejection(rejection: PersonRejectionEntity)

    @Query("SELECT EXISTS(SELECT 1 FROM person_rejections WHERE person_a_uuid = :a AND person_b_uuid = :b)")
    suspend fun isPairRejectedCanonical(a: String, b: String): Boolean

    @Query("SELECT * FROM person_rejections WHERE person_a_uuid = :uuid OR person_b_uuid = :uuid")
    suspend fun getPersonRejectionsForUuid(uuid: String): List<PersonRejectionEntity>

    @Query("DELETE FROM person_rejections WHERE person_a_uuid = :uuid OR person_b_uuid = :uuid")
    suspend fun deletePersonRejectionsForUuid(uuid: String)

    @Query("DELETE FROM person_rejections WHERE person_a_uuid = :a AND person_b_uuid = :b")
    suspend fun deletePersonRejectionCanonical(a: String, b: String)

    @Query("SELECT * FROM person_rejections")
    suspend fun getAllPersonRejections(): List<PersonRejectionEntity>

    @Query("SELECT * FROM person_rejections")
    fun observeAllPersonRejections(): Flow<List<PersonRejectionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRefCrop(crop: PersonRefCropEntity): Long

    @Query("SELECT * FROM person_ref_crops WHERE person_id = :personId")
    suspend fun getRefCropsForPerson(personId: Long): List<PersonRefCropEntity>

    @Query("UPDATE person_ref_crops SET person_id = :targetPersonId WHERE person_id = :sourcePersonId")
    suspend fun reassignRefCropsToPerson(sourcePersonId: Long, targetPersonId: Long)

    @Query("UPDATE person_ref_crops SET person_id = :personId WHERE id = :cropId")
    suspend fun reassignRefCropById(cropId: Long, personId: Long)

    @Query(
        """
        SELECT prc.* FROM person_ref_crops prc
        JOIN faces f ON f.face_uuid = prc.source_face_uuid
        WHERE f.media_id = :mediaId
        """
    )
    suspend fun getRefCropsForMedia(mediaId: Long): List<PersonRefCropEntity>

    @Query("DELETE FROM person_ref_crops WHERE id = :id")
    suspend fun deleteRefCropById(id: Long)

    @Query("DELETE FROM person_ref_crops WHERE person_id = :personId")
    suspend fun deleteRefCropsForPerson(personId: Long)

    // --- Memory Notes ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemoryNote(note: MemoryNoteEntity)

    @Query("SELECT * FROM memory_notes WHERE file_hash = :fileHash LIMIT 1")
    suspend fun getMemoryNote(fileHash: String): MemoryNoteEntity?

    @Query("SELECT * FROM memory_notes WHERE file_hash = :fileHash LIMIT 1")
    fun observeMemoryNote(fileHash: String): Flow<MemoryNoteEntity?>

    @Query("SELECT * FROM memory_notes")
    suspend fun getAllMemoryNotes(): List<MemoryNoteEntity>

    // --- Excluded Albums & Processing Status ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertExcludedAlbum(album: ExcludedAlbumEntity)

    @Query("DELETE FROM excluded_albums WHERE volume_name = :volumeName AND bucket_id = :bucketId")
    suspend fun removeExcludedAlbum(volumeName: String, bucketId: String)

    @Query("DELETE FROM excluded_albums WHERE volume_name = :volumeName AND (bucket_id = :bucketId OR bucket_id = :legacyBucketId)")
    suspend fun removeExcludedAlbumByBucketOrLegacy(volumeName: String, bucketId: String, legacyBucketId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM excluded_albums WHERE volume_name = :volumeName AND bucket_id = :bucketId)")
    suspend fun isAlbumExcluded(volumeName: String, bucketId: String): Boolean

    @Query("SELECT * FROM excluded_albums WHERE volume_name = :volumeName AND (bucket_id = :bucketId OR bucket_id = :legacyBucketId) LIMIT 1")
    suspend fun findExcludedAlbumByBucketOrLegacy(volumeName: String, bucketId: String, legacyBucketId: String): ExcludedAlbumEntity?

    @Query("SELECT * FROM excluded_albums")
    fun observeExcludedAlbums(): Flow<List<ExcludedAlbumEntity>>

    @Query("SELECT * FROM excluded_albums")
    suspend fun getAllExcludedAlbums(): List<ExcludedAlbumEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProcessingStatus(status: ProcessingStatusEntity)

    @Query("SELECT * FROM processing_status WHERE media_id = :mediaId")
    fun observeProcessingStatus(mediaId: Long): Flow<List<ProcessingStatusEntity>>

    @Query("SELECT * FROM processing_status WHERE media_id = :mediaId")
    suspend fun getProcessingStatusForMedia(mediaId: Long): List<ProcessingStatusEntity>

    @Query("SELECT * FROM processing_status WHERE media_id IN (:mediaIds)")
    suspend fun getProcessingStatusForMediaIds(mediaIds: List<Long>): List<ProcessingStatusEntity>

    @Query("DELETE FROM processing_status WHERE media_id = :mediaId")
    suspend fun deleteProcessingStatusForMedia(mediaId: Long)

    @Query("DELETE FROM processing_status WHERE stage = :stage AND state = :state")
    suspend fun resetProcessingStatusByStageAndState(stage: String, state: String)

    // --- PC Companion Sync ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPairedPc(pc: PairedPcEntity)

    @Query(
        """
        UPDATE paired_pcs
        SET host_hint = COALESCE(:hostHint, host_hint),
            last_sync_utc = :lastSyncUtc,
            last_synced_count = :lastSyncedCount
        WHERE pc_id = :pcId AND session_token = :sessionToken
        """
    )
    suspend fun updatePairedPcSyncStats(
        pcId: String,
        sessionToken: String,
        hostHint: String?,
        lastSyncUtc: String,
        lastSyncedCount: Int
    ): Int

    @Query("SELECT * FROM paired_pcs ORDER BY last_sync_utc DESC")
    fun observePairedPcs(): Flow<List<PairedPcEntity>>

    @Query("SELECT * FROM paired_pcs ORDER BY last_sync_utc DESC")
    suspend fun getAllPairedPcs(): List<PairedPcEntity>

    @Query("SELECT * FROM paired_pcs WHERE pc_id = :pcId LIMIT 1")
    suspend fun getPairedPc(pcId: String): PairedPcEntity?

    @Query("DELETE FROM paired_pcs WHERE pc_id = :pcId")
    suspend fun deletePairedPc(pcId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncBatch(batch: SyncBatchEntity)

    @Query("SELECT * FROM sync_batches ORDER BY created_at DESC LIMIT 10")
    fun observeRecentSyncBatches(): Flow<List<SyncBatchEntity>>

    @Query("SELECT * FROM sync_batches WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId LIMIT 1")
    suspend fun getSyncBatch(deviceId: String, pcId: String, batchId: String): SyncBatchEntity?

    @Query(
        """
        SELECT * FROM sync_batches
        WHERE device_id = :deviceId
          AND pc_id = :pcId
          AND status IN ('receiving', 'processing', 'ready', 'committed')
        ORDER BY created_at DESC
        LIMIT 1
        """
    )
    suspend fun getLatestOpenSyncBatch(deviceId: String, pcId: String): SyncBatchEntity?

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE device_id = :deviceId AND status = 'receiving'")
    suspend fun cancelReceivingBatchesForDevice(deviceId: String)

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE pc_id = :pcId AND status = 'receiving'")
    suspend fun cancelReceivingBatchesForPc(pcId: String)

    @Query("UPDATE sync_batches SET status = 'cancelled' WHERE pc_id = :pcId AND status IN ('receiving', 'processing', 'ready')")
    suspend fun cancelOpenBatchesForPc(pcId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSyncUpload(upload: SyncUploadEntity)

    @Query("SELECT * FROM sync_uploads WHERE device_id = :deviceId AND pc_id = :pcId AND batch_id = :batchId")
    suspend fun getSyncUploadsForBatch(deviceId: String, pcId: String, batchId: String): List<SyncUploadEntity>

    @Query(
        """
        SELECT * FROM sync_uploads
        WHERE device_id = :deviceId
          AND pc_id = :pcId
          AND batch_id = :batchId
          AND original_sha256 = :originalSha256
        LIMIT 1
        """
    )
    suspend fun getSyncUpload(
        deviceId: String,
        pcId: String,
        batchId: String,
        originalSha256: String
    ): SyncUploadEntity?

    // --- EmbeddingGemma 2 Multimodal Vectors ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEmbeddingRaw(embedding: MediaEmbeddingEntity): Long

    suspend fun upsertEmbedding(embedding: MediaEmbeddingEntity): Long {
        val normalized = embedding.copy(segmentKey = embedding.segmentId ?: -1L)
        return upsertEmbeddingRaw(normalized)
    }

    @Query("SELECT * FROM media_embeddings WHERE media_id = :mediaId")
    suspend fun getEmbeddingsForMedia(mediaId: Long): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT me.* FROM media_embeddings me
        INNER JOIN media_items mi ON me.media_id = mi.id
        WHERE mi.index_tier != 'excluded'
          AND me.model_id = :modelId
          AND me.model_revision = :modelRevision
          AND me.id > :lastSeenId
        ORDER BY me.id ASC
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
        SELECT me.* FROM media_embeddings me
        INNER JOIN media_items mi ON me.media_id = mi.id
        WHERE mi.index_tier != 'excluded'
          AND me.model_id = :modelId
          AND me.model_revision = :modelRevision
        ORDER BY me.id ASC
        LIMIT :limit OFFSET :offset
        """
    )
    suspend fun getEligibleEmbeddingsPage(
        modelId: String,
        modelRevision: String,
        limit: Int,
        offset: Int
    ): List<MediaEmbeddingEntity>

    @Query(
        """
        SELECT DISTINCT me.media_id FROM media_embeddings me
        INNER JOIN media_items mi ON me.media_id = mi.id
        WHERE mi.index_tier != 'excluded'
          AND me.model_id = :modelId
          AND me.model_revision = :modelRevision
        """
    )
    suspend fun getEligibleEmbeddingMediaIds(
        modelId: String = "google/embeddinggemma-2",
        modelRevision: String = "embeddinggemma-2-multimodal-v1"
    ): List<Long>

    @Query(
        """
        SELECT me.* FROM media_embeddings me
        INNER JOIN media_items mi ON me.media_id = mi.id
        WHERE mi.index_tier != 'excluded'
          AND me.model_id = 'google/embeddinggemma-2'
          AND me.model_revision = 'embeddinggemma-2-multimodal-v1'
        """
    )
    suspend fun getAllEligibleEmbeddings(): List<MediaEmbeddingEntity>

    @Query("DELETE FROM media_embeddings WHERE media_id = :mediaId")
    suspend fun deleteEmbeddingsForMedia(mediaId: Long)

    @Query(
        """
        SELECT COUNT(DISTINCT media_id) FROM media_embeddings
        WHERE model_id = 'google/embeddinggemma-2'
          AND model_revision = 'embeddinggemma-2-multimodal-v1'
        """
    )
    fun observeEmbeddedMediaCount(): Flow<Int>
}
