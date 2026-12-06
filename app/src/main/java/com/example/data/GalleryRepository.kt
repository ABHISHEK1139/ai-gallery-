package com.example.data

import androidx.room.withTransaction
import com.example.data.db.AlbumSummary
import com.example.data.db.ExcludedAlbumEntity
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.FtsIndexManager
import com.example.data.db.GalleryDao
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEditLogEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.PersonWithCount
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.VideoSegmentEntity
import com.example.domain.LibraryQualityCounts
import com.example.domain.RelationshipRules
import com.example.media.SafFolderScanner
import com.example.search.QueryParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

class GalleryRepository(
    val database: GalleryDatabase,
    val dao: GalleryDao = database.galleryDao(),
    val ftsManager: FtsIndexManager = FtsIndexManager(database)
) {
    val activeTimeline: Flow<List<TimelineMediaItem>> = dao.observeActiveTimeline()
    val removedCopies: Flow<List<TimelineMediaItem>> = dao.observeRemovedCopies()
    val albums: Flow<List<AlbumSummary>> = dao.observeAlbums()
    val peopleWithCounts: Flow<List<PersonWithCount>> = dao.observePeopleWithCounts()
    val distinctPlaces: Flow<List<String>> = dao.observeDistinctPlaces()
    val pairedPcs: Flow<List<PairedPcEntity>> = dao.observePairedPcs()
    val recentSyncBatches: Flow<List<SyncBatchEntity>> = dao.observeRecentSyncBatches()
    val pickerGrantCount: Flow<Int> = dao.observePickerGrantCount()
    val embeddedMediaCount: Flow<Int> = dao.observeEmbeddedMediaCount()
    val qualityCounts: Flow<LibraryQualityCounts> = dao.observeQualityCounts().map { row ->
        LibraryQualityCounts(
            totalEligible = row.totalEligible,
            pcHdCount = row.pcHdCount,
            mobileDraftCount = row.mobileDraftCount,
            pendingCount = row.pendingCount
        )
    }
    val recentEditLogs: Flow<List<PersonEditLogEntity>> = dao.observeRecentEditLogs()
    val personRejections: Flow<List<PersonRejectionEntity>> = dao.observeAllPersonRejections()

    fun observeSegments(mediaId: Long): Flow<List<VideoSegmentEntity>> = dao.observeSegmentsForMedia(mediaId)
    fun observeFaces(mediaId: Long): Flow<List<FaceEntity>> = dao.observeFacesForMedia(mediaId)
    fun observeNote(fileHash: String): Flow<MemoryNoteEntity?> = dao.observeMemoryNote(fileHash)
    fun observeProcessingStatus(mediaId: Long): Flow<List<ProcessingStatusEntity>> = dao.observeProcessingStatus(mediaId)

    suspend fun nowUtcIso(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    /**
     * Atomically rebuilds `media_fts` rows for a media item (item row + every segment row),
     * checking album eligibility first so excluded content never becomes searchable.
     */
    suspend fun rebuildFtsForMedia(mediaId: Long) = withContext(Dispatchers.IO) {
        database.withTransaction {
            rebuildFtsInTransaction(mediaId)
        }
    }

    internal suspend fun rebuildFtsInTransaction(mediaId: Long) {
        rebuildFtsInternal(mediaId)
    }

    private suspend fun rebuildFtsInternal(mediaId: Long) {
        val db = database.openHelper.writableDatabase
        val item = dao.getMediaItemById(mediaId)
        val eligibleCopies = dao.countEligibleCopiesForMedia(mediaId)
        if (item == null || item.indexTier == "excluded" || eligibleCopies == 0) {
            ftsManager.deleteAllForMedia(db, mediaId)
            return
        }

        val faces = dao.getFacesForMedia(mediaId)
        val peopleText = faces.mapNotNull { it.personId }.distinct().mapNotNull { pid ->
            dao.getPersonById(pid)?.takeIf { !it.isIgnored }
        }.joinToString(" ") { p ->
            buildList {
                p.displayName?.let { add(it) }
                p.relationship?.let {
                    add(it)
                    addAll(RelationshipRules.defaultAliasesFor(it))
                }
                addAll(QueryParser.parseJsonStringList(p.aliasesJson))
                if (p.isSelf) addAll(RelationshipRules.defaultAliasesFor("me"))
            }.distinct().joinToString(" ")
        }

        val placeText = listOfNotNull(item.placeName, item.placeAdmin, item.placeCountry)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val noteText = dao.getMemoryNote(item.fileHash)?.body.orEmpty()
        val segments = dao.getSegmentsForMedia(mediaId)

        val visualAndMood = listOf(item.visualLabels, item.moodTags)
            .filter { it.isNotBlank() }
            .joinToString(", ")
        val captionAndOcr = listOf(item.caption.orEmpty(), item.ocrText)
            .filter { it.isNotBlank() }
            .joinToString(" | ")

        ftsManager.replaceForMedia(
            db = db,
            mediaId = mediaId,
            placeText = placeText,
            visualLabelsText = visualAndMood,
            captionText = captionAndOcr,
            peopleText = peopleText,
            memoryNoteText = noteText,
            segments = segments
        )
    }

    // --- Memory Notes (Portable by file_hash; explicit clear preserves higher revision) ---

    suspend fun saveMemoryNote(fileHash: String, body: String) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            val existing = dao.getMemoryNote(fileHash)
            val nextRev = (existing?.revision ?: 0) + 1
            dao.upsertMemoryNote(
                MemoryNoteEntity(
                    fileHash = fileHash,
                    body = body.trim(),
                    revision = nextRev,
                    updatedAt = now
                )
            )
            dao.getMediaItemByHash(fileHash)?.let { rebuildFtsInternal(it.id) }
        }
    }

    suspend fun clearMemoryNote(fileHash: String) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            val existing = dao.getMemoryNote(fileHash)
            val nextRev = (existing?.revision ?: 0) + 1
            dao.upsertMemoryNote(
                MemoryNoteEntity(
                    fileHash = fileHash,
                    body = "",
                    revision = nextRev,
                    updatedAt = now
                )
            )
            dao.getMediaItemByHash(fileHash)?.let { rebuildFtsInternal(it.id) }
        }
    }

    // --- Copy-Scoped Removal & System Trash (Never hides another copy of the same file_hash) ---

    suspend fun removeCopyFromApp(mobileUri: String) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.updateCopyRemovalState(mobileUri, "removed_from_app", now)
            copy.mediaId?.let { mediaId ->
                rebuildFtsInternal(mediaId)
                refreshAffectedPersonCovers(mediaId)
            }
        }
    }

    suspend fun markCopySystemTrashed(mobileUri: String) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.updateCopyRemovalState(mobileUri, "system_trashed", now)
            copy.mediaId?.let { mediaId ->
                rebuildFtsInternal(mediaId)
                refreshAffectedPersonCovers(mediaId)
            }
        }
    }

    suspend fun restoreRemovedCopy(mobileUri: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.updateCopyRemovalState(mobileUri, "active", null)
            copy.mediaId?.let { rebuildFtsInternal(it) }
        }
    }

    suspend fun permanentlyForgetRemovedCopy(mobileUri: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.deleteMediaCopyByUri(mobileUri)
            copy.mediaId?.let { rebuildFtsInternal(it) }
        }
    }

    // --- Album Privacy Exclusion (Atomic Purge + Cover Face Replenishment) ---

    /**
     * Marks `(deviceId, volumeName, bucketId)` excluded and hides its media from search, timeline,
     * people, and PC sync. Reversible by default (`purgeDerivedData = false`) so re-including the
     * album immediately restores derived index/PC-HD state; explicit purge still wipes derived rows
     * while preserving local `media_copies`, authored `memory_notes`, and durable `face_corrections`.
     */
    suspend fun excludeAlbum(
        deviceId: String,
        volumeName: String,
        bucketId: String,
        albumName: String,
        purgeDerivedData: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            dao.upsertExcludedAlbum(
                ExcludedAlbumEntity(
                    deviceId = deviceId,
                    volumeName = volumeName,
                    bucketId = bucketId,
                    albumName = albumName,
                    excludedAt = now
                )
            )
            val legacyUnderscore = SafFolderScanner.deriveLegacyBucketId(albumName)
            val legacySpace = "saf_${albumName.trim().lowercase(Locale.US)}"
            val mediaIds = (
                dao.getMediaIdsInAlbum(volumeName, bucketId) +
                    dao.getMediaIdsInAlbum(volumeName, legacyUnderscore) +
                    dao.getMediaIdsInAlbum(volumeName, legacySpace)
                ).distinct()
            val db = database.openHelper.writableDatabase
            val affectedPersonIds = mutableSetOf<Long>()

            for (mediaId in mediaIds) {
                val remainingEligible = dao.countEligibleCopiesForMedia(mediaId)
                if (remainingEligible == 0) {
                    val faces = dao.getFacesForMedia(mediaId)
                    faces.mapNotNull { it.personId }.forEach { affectedPersonIds.add(it) }

                    // 1. Always purge FTS5 immediately (FTS5 has no FK cascade)
                    ftsManager.deleteAllForMedia(db, mediaId)

                    if (purgeDerivedData) {
                        // 2. Delete cached face crop JPEGs before FK cascade deletes person_ref_crops
                        val staleCrops = dao.getRefCropsForMedia(mediaId)
                        staleCrops.forEach { crop -> deleteCachedCropFile(crop.cropPath) }
                        // 3. Purge derived segments, faces (cascades person_ref_crops), embeddings, processing status
                        dao.deleteSegmentsForMedia(mediaId)
                        dao.deleteFacesForMedia(mediaId)
                        dao.deleteEmbeddingsForMedia(mediaId)
                        dao.deleteProcessingStatusForMedia(mediaId)
                        // 3. Clear derived metadata while preserving file_hash & media_copies & memory_notes
                        dao.getMediaItemById(mediaId)?.let { existing ->
                            dao.updateMediaItem(
                                existing.copy(
                                    lat = null,
                                    lon = null,
                                    placeName = null,
                                    placeAdmin = null,
                                    placeCountry = null,
                                    solarPhase = "unknown",
                                    solarElevation = null,
                                    solarSource = null,
                                    visualLabels = "",
                                    ocrText = "",
                                    moodTags = "",
                                    caption = null,
                                    transcriptStatus = if (existing.mediaType == "video") "unavailable" else "na",
                                    indexTier = "excluded",
                                    updatedAt = now
                                )
                            )
                        }
                    }
                }
            }

            // 4. Replenish or clear cover_face_id for any person whose cover came from an excluded photo
            for (personId in affectedPersonIds) {
                replenishPersonCoverAndCrops(personId, now)
            }
            // 5. Invalidate any in-progress receiving sync batches so newly excluded items are never resumed
            dao.cancelReceivingBatchesForDevice(deviceId)
        }
    }

    suspend fun reincludeAlbum(
        deviceId: String,
        volumeName: String,
        bucketId: String
    ) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            val albumNames = dao.getDistinctAlbumNamesForBucket(volumeName, bucketId).distinct()
            val legacyBucketIds = albumNames.flatMap { name ->
                listOf(
                    SafFolderScanner.deriveLegacyBucketId(name),
                    "saf_${name.trim().lowercase(Locale.US)}"
                )
            }.distinct()
            dao.removeExcludedAlbum(volumeName, bucketId)
            for (legacyId in legacyBucketIds) {
                dao.removeExcludedAlbumByBucketOrLegacy(volumeName, bucketId, legacyId)
            }
            val affectedIds = linkedSetOf<Long>()
            affectedIds.addAll(dao.getMediaIdsInAlbum(volumeName, bucketId))
            for (legacyId in legacyBucketIds) {
                affectedIds.addAll(dao.getMediaIdsInAlbum(volumeName, legacyId))
            }
            for (mediaId in affectedIds) {
                dao.getMediaItemById(mediaId)?.let { item ->
                    if (item.indexTier == "excluded") {
                        dao.updateMediaItem(item.copy(indexTier = "pending_pc_sync", updatedAt = now))
                    }
                }
                rebuildFtsInternal(mediaId)
            }
        }
    }

    private suspend fun refreshAffectedPersonCovers(mediaId: Long) {
        val now = nowUtcIso()
        val personIds = dao.getFacesForMedia(mediaId).mapNotNull { it.personId }.distinct()
        for (pid in personIds) {
            replenishPersonCoverAndCrops(pid, now)
        }
    }

    /**
     * If a person's `cover_face_id` was removed/excluded (or has stale ref crops), elects the
     * highest-quality remaining eligible face, prunes stale ref crops + orphan crop JPEGs,
     * or clears `cover_face_id = null` cleanly.
     */
    suspend fun replenishPersonCoverAndCrops(personId: Long, nowUtc: String) {
        val person = dao.getPersonById(personId) ?: return
        val eligibleFaces = dao.getEligibleFacesForPerson(personId)
        val allPersonFaceUuids = dao.getFacesForPerson(personId).map { it.faceUuid }.toSet()

        // Prune ref crops whose underlying face row no longer exists or has a blank path.
        // Ref crops for temporarily hidden/excluded copies stay on disk (filtered by SQL eligibility queries)
        // so restoring a copy or re-including an album never permanently destroys crops (DATA-NEW-LOW-12).
        val existingCrops = dao.getRefCropsForPerson(personId)
        for (crop in existingCrops) {
            if (crop.sourceFaceUuid == null || crop.sourceFaceUuid !in allPersonFaceUuids || crop.cropPath.isBlank()) {
                dao.deleteRefCropById(crop.id)
                deleteCachedCropFile(crop.cropPath)
            }
        }

        val currentCoverValid = person.coverFaceId != null && eligibleFaces.any { it.id == person.coverFaceId }
        val newCoverId = if (currentCoverValid) person.coverFaceId else eligibleFaces.firstOrNull()?.id

        if (newCoverId != person.coverFaceId) {
            dao.updatePerson(person.copy(coverFaceId = newCoverId, updatedAt = nowUtc))
        }
    }

    private fun deleteCachedCropFile(cropPath: String?) {
        if (cropPath.isNullOrBlank()) return
        try {
            val f = java.io.File(cropPath)
            if (f.exists() && f.isFile && f.name.startsWith("face_") && f.name.endsWith(".jpg")) {
                f.delete()
            }
        } catch (_: Exception) {
        }
    }

    // --- People, Relationships, Merge, Reassign, Reject & Durable Undo ---

    suspend fun nameOrUpdatePerson(
        personId: Long,
        displayName: String,
        relationship: String?,
        isSelf: Boolean,
        customAliases: List<String>
    ): String = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var applied = false
        database.withTransaction {
            val existing = dao.getPersonById(personId) ?: return@withTransaction
            val beforeJson = JSONObject().apply {
                put("personId", existing.id)
                put("displayName", existing.displayName ?: JSONObject.NULL)
                put("relationship", existing.relationship ?: JSONObject.NULL)
                put("isSelf", existing.isSelf)
                put("aliasesJson", existing.aliasesJson)
                put("editRevision", existing.editRevision)
            }.toString()

            val mergedAliases = buildList {
                addAll(RelationshipRules.defaultAliasesFor(relationship))
                addAll(customAliases)
                if (isSelf) addAll(RelationshipRules.defaultAliasesFor("me"))
            }.map { it.trim() }.filter { it.isNotBlank() }.distinct()

            dao.updatePerson(
                existing.copy(
                    displayName = displayName.trim().ifBlank { null },
                    relationship = relationship?.trim()?.ifBlank { null },
                    isSelf = isSelf,
                    aliasesJson = JSONArray(mergedAliases).toString(),
                    editRevision = existing.editRevision + 1,
                    updatedAt = now
                )
            )
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "name",
                    payloadJson = beforeJson,
                    createdAt = now
                )
            )
            val mediaIds = dao.getMediaIdsForPerson(personId)
            mediaIds.forEach { rebuildFtsInternal(it) }
            applied = true
        }
        if (applied) editUuid else ""
    }

    suspend fun createAndAssignPerson(
        mediaId: Long,
        faceId: Long?,
        displayName: String,
        relationship: String?,
        isSelf: Boolean,
        customAliases: List<String>
    ): Long = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        var createdPersonId = 0L
        database.withTransaction {
            val item = dao.getMediaItemById(mediaId) ?: return@withTransaction
            val requestedFace = if (faceId != null) {
                val found = dao.getFaceById(faceId)
                // Prevent cross-media reassignment or dangling cover_face_id
                if (found == null || found.mediaId != mediaId) return@withTransaction
                found
            } else {
                null
            }

            val mergedAliases = buildList {
                addAll(RelationshipRules.defaultAliasesFor(relationship))
                addAll(customAliases)
                if (isSelf) addAll(RelationshipRules.defaultAliasesFor("me"))
            }.map { it.trim() }.filter { it.isNotBlank() }.distinct()

            val personUuid = UUID.randomUUID().toString()
            val oldPersonId = requestedFace?.personId
            createdPersonId = dao.insertPerson(
                PersonEntity(
                    personUuid = personUuid,
                    editRevision = 1,
                    displayName = displayName.trim().ifBlank { null },
                    relationship = relationship?.trim()?.ifBlank { null },
                    isSelf = isSelf,
                    aliasesJson = JSONArray(mergedAliases).toString(),
                    coverFaceId = requestedFace?.id,
                    mobileCentroidJson = requestedFace?.faceDescriptorJson?.takeIf { it.isNotBlank() },
                    updatedAt = now
                )
            )

            if (requestedFace != null) {
                dao.updateFace(requestedFace.copy(personId = createdPersonId, manualLock = true))
                dao.upsertFaceCorrection(
                    FaceCorrectionEntity(
                        correctionUuid = UUID.randomUUID().toString(),
                        fileHash = item.fileHash,
                        segmentTimeSec = requestedFace.segmentId?.let { segId ->
                            dao.getSegmentsForMedia(mediaId).firstOrNull { it.id == segId }?.startSec
                        } ?: 0.0,
                        bboxNormJson = requestedFace.bboxNormJson,
                        personUuid = personUuid,
                        action = "assign",
                        status = "applied",
                        updatedAt = now,
                        editSequence = nextEditSequenceSynced()
                    )
                )
                if (oldPersonId != null && oldPersonId != createdPersonId) {
                    replenishPersonCoverAndCrops(oldPersonId, now)
                }
            }
            rebuildFtsInternal(mediaId)
        }
        createdPersonId
    }

    suspend fun mergePeople(targetPersonId: Long, sourcePersonIds: List<Long>): String = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var applied = false
        database.withTransaction {
            val target = dao.getPersonById(targetPersonId) ?: return@withTransaction
            val sources = sourcePersonIds.filter { it != targetPersonId }.mapNotNull { dao.getPersonById(it) }
            if (sources.isEmpty()) return@withTransaction

            val movedFaceSnapshots = JSONArray()
            val retiredPeopleSnapshots = JSONArray()
            val migratedCorrectionSnapshots = JSONArray()
            val movedRefCropSnapshots = JSONArray()
            val migratedRejectionSnapshots = JSONArray()
            val mergedAliases = QueryParser.parseJsonStringList(target.aliasesJson).toMutableList()
            val touchedMediaIds = mutableSetOf<Long>()

            for (src in sources) {
                retiredPeopleSnapshots.put(
                    JSONObject().apply {
                        put("id", src.id)
                        put("personUuid", src.personUuid)
                        put("editRevision", src.editRevision)
                        put("displayName", src.displayName ?: JSONObject.NULL)
                        put("relationship", src.relationship ?: JSONObject.NULL)
                        put("isSelf", src.isSelf)
                        put("aliasesJson", src.aliasesJson)
                        put("coverFaceId", src.coverFaceId ?: JSONObject.NULL)
                        put("isIgnored", src.isIgnored)
                        put("mobileCentroidJson", src.mobileCentroidJson ?: JSONObject.NULL)
                        put("nudgeDismissedUntilUtc", src.nudgeDismissedUntilUtc ?: JSONObject.NULL)
                        put("updatedAt", src.updatedAt)
                    }
                )
                src.displayName?.takeIf { it.isNotBlank() && !it.equals(target.displayName, true) }?.let {
                    mergedAliases.add(it)
                }
                mergedAliases.addAll(QueryParser.parseJsonStringList(src.aliasesJson))

                val srcFaces = dao.getFacesForPerson(src.id)
                for (f in srcFaces) {
                    movedFaceSnapshots.put(JSONObject().apply {
                        put("faceId", f.id)
                        put("oldPersonId", src.id)
                    })
                    touchedMediaIds.add(f.mediaId)
                }
                // Migrate durable face_corrections pointing to the retired person_uuid -> target.personUuid
                // so future sync/restore reconciliation never points at a deleted identity!
                val srcCorrections = dao.getCorrectionsByPersonUuid(src.personUuid)
                for (corr in srcCorrections) {
                    migratedCorrectionSnapshots.put(JSONObject().apply {
                        put("correctionUuid", corr.correctionUuid)
                        put("oldPersonUuid", src.personUuid)
                        put("oldUpdatedAt", corr.updatedAt)
                    })
                }
                if (srcCorrections.isNotEmpty()) {
                    dao.migrateCorrectionsPersonUuid(src.personUuid, target.personUuid, now)
                }
                // Snapshot & migrate person_ref_crops BEFORE deleting src so JPEGs are never orphaned and undo restores them cleanly
                val srcCrops = dao.getRefCropsForPerson(src.id)
                for (crop in srcCrops) {
                    movedRefCropSnapshots.put(JSONObject().apply {
                        put("cropId", crop.id)
                        put("oldPersonId", src.id)
                    })
                }
                dao.reassignRefCropsToPerson(src.id, targetPersonId)
                // Snapshot & migrate person_rejections from retired UUID -> target UUID, skipping self-pairs
                val srcRejections = dao.getPersonRejectionsForUuid(src.personUuid)
                for (rej in srcRejections) {
                    val otherUuid = if (rej.personAUuid == src.personUuid) rej.personBUuid else rej.personAUuid
                    val alreadyExistedOnTarget = if (otherUuid != target.personUuid && otherUuid != src.personUuid) {
                        val canonical = PersonRejectionEntity.canonical(target.personUuid, otherUuid, rej.createdAt)
                        val existed = dao.isPairRejectedCanonical(canonical.personAUuid, canonical.personBUuid)
                        if (!existed) {
                            dao.insertPersonRejection(canonical)
                        }
                        existed
                    } else {
                        true
                    }
                    migratedRejectionSnapshots.put(JSONObject().apply {
                        put("oldA", rej.personAUuid)
                        put("oldB", rej.personBUuid)
                        put("createdAt", rej.createdAt)
                        put("otherUuid", otherUuid)
                        put("insertedOnTarget", !alreadyExistedOnTarget && otherUuid != target.personUuid && otherUuid != src.personUuid)
                    })
                }
                if (srcRejections.isNotEmpty()) {
                    dao.deletePersonRejectionsForUuid(src.personUuid)
                }
                dao.reassignAllFacesFromPerson(src.id, targetPersonId)
                dao.deletePersonById(src.id)
            }

            val recomputedCentroid = computeCentroidFromFaces(dao.getFacesForPerson(targetPersonId))
                ?: target.mobileCentroidJson
                ?: sources.firstNotNullOfOrNull { it.mobileCentroidJson }

            val payload = JSONObject().apply {
                put("targetPersonId", target.id)
                put("targetPersonUuid", target.personUuid)
                put("targetOldAliasesJson", target.aliasesJson)
                put("targetOldRevision", target.editRevision)
                put("targetOldCoverFaceId", target.coverFaceId ?: JSONObject.NULL)
                put("targetOldCentroidJson", target.mobileCentroidJson ?: JSONObject.NULL)
                put("movedFaces", movedFaceSnapshots)
                put("retiredPeople", retiredPeopleSnapshots)
                put("migratedCorrections", migratedCorrectionSnapshots)
                put("movedRefCrops", movedRefCropSnapshots)
                put("migratedRejections", migratedRejectionSnapshots)
            }.toString()

            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "merge",
                    payloadJson = payload,
                    createdAt = now
                )
            )
            dao.updatePerson(
                target.copy(
                    aliasesJson = JSONArray(mergedAliases.distinct()).toString(),
                    mobileCentroidJson = recomputedCentroid,
                    editRevision = target.editRevision + 1,
                    updatedAt = now
                )
            )
            replenishPersonCoverAndCrops(targetPersonId, now)
            touchedMediaIds.forEach { rebuildFtsInternal(it) }
            applied = true
        }
        if (applied) editUuid else ""
    }

    suspend fun reassignFace(faceId: Long, newPersonId: Long?): String = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        val correctionUuid = UUID.randomUUID().toString()
        var applied = false
        database.withTransaction {
            val face = dao.getFaceById(faceId) ?: return@withTransaction
            val item = dao.getMediaItemById(face.mediaId) ?: return@withTransaction
            val newPerson = newPersonId?.let { dao.getPersonById(it) }
            if (newPersonId != null && newPerson == null) return@withTransaction
            val segTimeSec = face.segmentId?.let { segId ->
                dao.getSegmentsForMedia(face.mediaId).firstOrNull { it.id == segId }?.startSec
            } ?: 0.0

            val payload = JSONObject().apply {
                put("faceId", face.id)
                put("oldPersonId", face.personId ?: JSONObject.NULL)
                put("newPersonId", newPersonId ?: JSONObject.NULL)
                put("oldManualLock", face.manualLock)
                put("mediaId", face.mediaId)
                put("fileHash", item.fileHash)
                put("segmentTimeSec", segTimeSec)
                put("bboxNormJson", face.bboxNormJson)
                put("correctionUuid", correctionUuid)
            }.toString()

            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "reassign",
                    payloadJson = payload,
                    createdAt = now
                )
            )
            dao.updateFace(face.copy(personId = newPersonId, manualLock = true))
            dao.upsertFaceCorrection(
                FaceCorrectionEntity(
                    correctionUuid = correctionUuid,
                    fileHash = item.fileHash,
                    segmentTimeSec = segTimeSec,
                    bboxNormJson = face.bboxNormJson,
                    personUuid = newPerson?.personUuid,
                    action = if (newPersonId != null) "assign" else "unassign",
                    status = "applied",
                    updatedAt = now,
                    editSequence = nextEditSequenceSynced()
                )
            )
            face.personId?.let { oldPersonId ->
                replenishPersonCoverAndCrops(oldPersonId, now)
                refreshPersonCentroidInTransaction(
                    personId = oldPersonId,
                    now = now,
                    clearWhenNoEmbeddings = !face.faceDescriptorJson.isNullOrBlank()
                )
            }
            newPersonId?.let { targetPid ->
                replenishPersonCoverAndCrops(targetPid, now)
                refreshPersonCentroidInTransaction(
                    personId = targetPid,
                    now = now,
                    clearWhenNoEmbeddings = false
                )
            }
            rebuildFtsInternal(face.mediaId)
            applied = true
        }
        if (applied) editUuid else ""
    }

    private suspend fun refreshPersonCentroidInTransaction(
        personId: Long,
        now: String,
        clearWhenNoEmbeddings: Boolean
    ) {
        val faces = dao.getFacesForPerson(personId)
        val updatedCentroid = computeCentroidFromFaces(faces)
        val person = dao.getPersonById(personId) ?: return
        if (updatedCentroid != null) {
            if (person.mobileCentroidJson != updatedCentroid) {
                dao.updatePerson(person.copy(mobileCentroidJson = updatedCentroid, updatedAt = now))
            }
        } else if (faces.isEmpty() || clearWhenNoEmbeddings) {
            if (person.mobileCentroidJson != null) {
                dao.updatePerson(person.copy(mobileCentroidJson = null, updatedAt = now))
            }
        }
    }

    suspend fun hidePerson(personId: Long, hide: Boolean = true): String = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var applied = false
        database.withTransaction {
            val person = dao.getPersonById(personId) ?: return@withTransaction
            val payload = JSONObject().apply {
                put("personId", person.id)
                put("oldIgnored", person.isIgnored)
            }.toString()
            dao.insertEditLog(
                PersonEditLogEntity(editUuid = editUuid, action = "hide", payloadJson = payload, createdAt = now)
            )
            dao.updatePerson(person.copy(isIgnored = hide, editRevision = person.editRevision + 1, updatedAt = now))
            dao.getMediaIdsForPerson(personId).forEach { rebuildFtsInternal(it) }
            applied = true
        }
        if (applied) editUuid else ""
    }

    suspend fun dismissPersonNudge(personId: Long) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        val futureMs = System.currentTimeMillis() + 14L * 24 * 60 * 60 * 1000
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val until = sdf.format(Date(futureMs))
        dao.updatePersonNudgeDismissed(personId, until, now)
    }

    suspend fun rejectLookalikePair(personAUuid: String, personBUuid: String) = withContext(Dispatchers.IO) {
        if (personAUuid == personBUuid) return@withContext
        val canonical = PersonRejectionEntity.canonical(personAUuid, personBUuid, nowUtcIso())
        dao.insertPersonRejection(canonical)
    }

    suspend fun isLookalikePairRejected(personAUuid: String, personBUuid: String): Boolean = withContext(Dispatchers.IO) {
        if (personAUuid == personBUuid) return@withContext true
        val (a, b) = if (personAUuid < personBUuid) personAUuid to personBUuid else personBUuid to personAUuid
        dao.isPairRejectedCanonical(a, b)
    }

    suspend fun undoEdit(editUuid: String): Boolean = withContext(Dispatchers.IO) {
        if (editUuid.isBlank()) return@withContext false
        val now = nowUtcIso()
        var reverted = false
        try {
            database.withTransaction {
                val log = dao.getEditLog(editUuid) ?: return@withTransaction
                if (log.revertedAt != null) return@withTransaction
                val obj = JSONObject(log.payloadJson)

                when (log.action) {
                    "name" -> {
                        val pid = obj.getLong("personId")
                        val current = dao.getPersonById(pid) ?: return@withTransaction
                        dao.updatePerson(
                            current.copy(
                                displayName = if (obj.isNull("displayName")) null else obj.getString("displayName"),
                                relationship = if (obj.isNull("relationship")) null else obj.getString("relationship"),
                                isSelf = obj.getBoolean("isSelf"),
                                aliasesJson = obj.getString("aliasesJson"),
                                editRevision = current.editRevision + 1,
                                updatedAt = now
                            )
                        )
                        dao.getMediaIdsForPerson(pid).forEach { rebuildFtsInternal(it) }
                        reverted = true
                    }
                    "hide" -> {
                        val pid = obj.getLong("personId")
                        val current = dao.getPersonById(pid) ?: return@withTransaction
                        dao.updatePerson(
                            current.copy(
                                isIgnored = obj.getBoolean("oldIgnored"),
                                editRevision = current.editRevision + 1,
                                updatedAt = now
                            )
                        )
                        dao.getMediaIdsForPerson(pid).forEach { rebuildFtsInternal(it) }
                        reverted = true
                    }
                    "reassign" -> {
                        val fid = obj.getLong("faceId")
                        val face = dao.getFaceById(fid) ?: return@withTransaction
                        val oldPid = if (obj.isNull("oldPersonId")) null else obj.getLong("oldPersonId")
                        val newPid = if (obj.isNull("newPersonId")) null else obj.optLong("newPersonId").takeIf { it > 0L }
                        val oldManualLock = obj.getBoolean("oldManualLock")
                        dao.updateFace(face.copy(personId = oldPid, manualLock = oldManualLock))

                        // Persist a durable 'reverted' tombstone with a newer monotonic editSequence (R05/R18)
                        // so restoring an older pre-undo backup NEVER resurrects the undone face assignment.
                        val corrUuid = obj.optString("correctionUuid", "")
                        if (corrUuid.isNotBlank()) {
                            val existingCorr = dao.getFaceCorrectionByUuid(corrUuid)
                            val undoSeq = nextEditSequenceSynced()
                            if (existingCorr != null) {
                                dao.upsertFaceCorrection(
                                    existingCorr.copy(
                                        status = "reverted",
                                        updatedAt = now,
                                        editSequence = undoSeq
                                    )
                                )
                            } else {
                                val fallbackHash = obj.optString("fileHash", "").ifBlank {
                                    dao.getMediaItemById(face.mediaId)?.fileHash.orEmpty()
                                }
                                if (fallbackHash.isNotBlank()) {
                                    dao.upsertFaceCorrection(
                                        FaceCorrectionEntity(
                                            correctionUuid = corrUuid,
                                            fileHash = fallbackHash,
                                            segmentTimeSec = obj.optDouble("segmentTimeSec", 0.0),
                                            bboxNormJson = obj.optString("bboxNormJson", face.bboxNormJson),
                                            personUuid = null,
                                            action = "unassign",
                                            status = "reverted",
                                            updatedAt = now,
                                            editSequence = undoSeq
                                        )
                                    )
                                }
                            }
                        }
                        if (oldManualLock) {
                            val fileHash = obj.optString("fileHash", "").ifBlank {
                                dao.getMediaItemById(face.mediaId)?.fileHash.orEmpty()
                            }
                            if (fileHash.isNotBlank()) {
                                val oldPersonUuid = oldPid?.let { dao.getPersonById(it)?.personUuid }
                                dao.upsertFaceCorrection(
                                    FaceCorrectionEntity(
                                        correctionUuid = UUID.randomUUID().toString(),
                                        fileHash = fileHash,
                                        segmentTimeSec = obj.optDouble("segmentTimeSec", 0.0),
                                        bboxNormJson = obj.optString("bboxNormJson", face.bboxNormJson),
                                        personUuid = oldPersonUuid,
                                        action = if (oldPid != null) "assign" else "unassign",
                                        status = "applied",
                                        updatedAt = now,
                                        editSequence = nextEditSequenceSynced()
                                    )
                                )
                            }
                        }
                        newPid?.let {
                            replenishPersonCoverAndCrops(it, now)
                            refreshPersonCentroidInTransaction(
                                personId = it,
                                now = now,
                                clearWhenNoEmbeddings = !face.faceDescriptorJson.isNullOrBlank()
                            )
                        }
                        oldPid?.let {
                            replenishPersonCoverAndCrops(it, now)
                            refreshPersonCentroidInTransaction(
                                personId = it,
                                now = now,
                                clearWhenNoEmbeddings = false
                            )
                        }
                        rebuildFtsInternal(face.mediaId)
                        reverted = true
                    }
                    "merge" -> {
                        val targetId = obj.getLong("targetPersonId")
                        val targetUuid = obj.optString("targetPersonUuid", "")
                            .ifBlank { dao.getPersonById(targetId)?.personUuid.orEmpty() }
                        val retired = obj.getJSONArray("retiredPeople")
                        val restoredIdMap = mutableMapOf<Long, Long>()
                        for (i in 0 until retired.length()) {
                            val r = retired.getJSONObject(i)
                            val oldId = r.getLong("id")
                            val newId = dao.insertPerson(
                                PersonEntity(
                                    id = oldId,
                                    personUuid = r.getString("personUuid"),
                                    editRevision = r.getInt("editRevision"),
                                    displayName = if (r.isNull("displayName")) null else r.getString("displayName"),
                                    relationship = if (r.isNull("relationship")) null else r.getString("relationship"),
                                    isSelf = r.getBoolean("isSelf"),
                                    aliasesJson = r.getString("aliasesJson"),
                                    coverFaceId = if (r.isNull("coverFaceId")) null else r.getLong("coverFaceId"),
                                    isIgnored = r.getBoolean("isIgnored"),
                                    mobileCentroidJson = if (r.isNull("mobileCentroidJson")) null else r.getString("mobileCentroidJson"),
                                    nudgeDismissedUntilUtc = if (r.isNull("nudgeDismissedUntilUtc")) null else r.optString("nudgeDismissedUntilUtc").takeIf { it.isNotBlank() },
                                    updatedAt = now
                                )
                            )
                            restoredIdMap[oldId] = newId
                        }
                        val moved = obj.getJSONArray("movedFaces")
                        val touchedMedia = mutableSetOf<Long>()
                        for (i in 0 until moved.length()) {
                            val m = moved.getJSONObject(i)
                            val face = dao.getFaceById(m.getLong("faceId")) ?: continue
                            val oldPid = m.getLong("oldPersonId")
                            dao.updateFace(face.copy(personId = restoredIdMap[oldPid] ?: oldPid))
                            touchedMedia.add(face.mediaId)
                        }
                        if (obj.has("movedRefCrops")) {
                            val movedCrops = obj.getJSONArray("movedRefCrops")
                            for (i in 0 until movedCrops.length()) {
                                val mc = movedCrops.getJSONObject(i)
                                val cropId = mc.optLong("cropId", -1L)
                                val oldPid = mc.optLong("oldPersonId", -1L)
                                if (cropId > 0L && oldPid > 0L) {
                                    dao.reassignRefCropById(cropId, restoredIdMap[oldPid] ?: oldPid)
                                }
                            }
                        }
                        if (obj.has("migratedRejections")) {
                            val migratedRej = obj.getJSONArray("migratedRejections")
                            for (i in 0 until migratedRej.length()) {
                                val mr = migratedRej.getJSONObject(i)
                                val oldA = mr.optString("oldA", "")
                                val oldB = mr.optString("oldB", "")
                                val createdAt = mr.optString("createdAt", now)
                                val otherUuid = mr.optString("otherUuid", "")
                                val insertedOnTarget = mr.optBoolean("insertedOnTarget", false)
                                if (insertedOnTarget && targetUuid.isNotBlank() && otherUuid.isNotBlank()) {
                                    val migratedCanonical = PersonRejectionEntity.canonical(targetUuid, otherUuid, createdAt)
                                    dao.deletePersonRejectionCanonical(migratedCanonical.personAUuid, migratedCanonical.personBUuid)
                                }
                                if (oldA.isNotBlank() && oldB.isNotBlank() && oldA != oldB) {
                                    dao.insertPersonRejection(PersonRejectionEntity.canonical(oldA, oldB, createdAt))
                                }
                            }
                        }
                        if (obj.has("migratedCorrections")) {
                            val migrated = obj.getJSONArray("migratedCorrections")
                            for (i in 0 until migrated.length()) {
                                val mc = migrated.getJSONObject(i)
                                val corrUuid = mc.optString("correctionUuid", "")
                                val oldPersonUuid = mc.optString("oldPersonUuid", "")
                                val oldUpdatedAt = mc.optString("oldUpdatedAt", "")
                                if (corrUuid.isNotBlank() && oldPersonUuid.isNotBlank()) {
                                    dao.getFaceCorrectionByUuid(corrUuid)?.let { existingCorr ->
                                        dao.upsertFaceCorrection(
                                            existingCorr.copy(
                                                personUuid = oldPersonUuid,
                                                updatedAt = oldUpdatedAt.ifBlank { existingCorr.updatedAt }
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        dao.getPersonById(targetId)?.let { t ->
                            val restoredCover = if (obj.has("targetOldCoverFaceId") && !obj.isNull("targetOldCoverFaceId")) {
                                obj.getLong("targetOldCoverFaceId")
                            } else t.coverFaceId
                            val restoredCentroid = if (obj.has("targetOldCentroidJson")) {
                                if (obj.isNull("targetOldCentroidJson")) null else obj.optString("targetOldCentroidJson").takeIf { it.isNotBlank() }
                            } else {
                                computeCentroidFromFaces(dao.getFacesForPerson(targetId)) ?: t.mobileCentroidJson
                            }
                            dao.updatePerson(
                                t.copy(
                                    aliasesJson = obj.getString("targetOldAliasesJson"),
                                    coverFaceId = restoredCover,
                                    mobileCentroidJson = restoredCentroid,
                                    editRevision = t.editRevision + 1,
                                    updatedAt = now
                                )
                            )
                        }
                        replenishPersonCoverAndCrops(targetId, now)
                        restoredIdMap.values.forEach { restoredPid ->
                            replenishPersonCoverAndCrops(restoredPid, now)
                        }
                        touchedMedia.forEach { rebuildFtsInternal(it) }
                        reverted = true
                    }
                }
                if (reverted) {
                    dao.markEditReverted(editUuid, now)
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (_: Exception) {
            return@withContext false
        }
        reverted
    }

    /**
     * Reconciles durable `face_corrections` against re-detected faces (e.g. after PC 4K upgrade or restore)
     * by matching same `file_hash`, nearest timestamp (<= 1.0s), and bounding box IoU (>= 0.50).
     */
    suspend fun reconcileFaceCorrections(fileHash: String) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            reconcileFaceCorrectionsInTransaction(fileHash, now)
        }
    }

    suspend fun reconcilePendingManualCaptions(fileHash: String): Int = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            reconcilePendingManualCaptionsInTransaction(fileHash, now)
        }
    }

    internal suspend fun reconcilePendingManualCaptionsInTransaction(fileHash: String, now: String): Int {
        val pending = dao.getPendingManualCaptionsForHash(fileHash)
        if (pending.isEmpty()) return 0
        val item = dao.getMediaItemByHash(fileHash) ?: return 0
        val existingSegs = dao.getSegmentsForMedia(item.id)
        var attached = 0
        for (p in pending) {
            val cleanText = p.transcript.trim()
            if (cleanText.isEmpty()) continue
            val alreadyExists = existingSegs.any {
                it.segmentType == "utterance" &&
                    (it.source == "manual" || it.source == "legacy_unknown") &&
                    kotlin.math.abs(it.startSec - p.startSec) < 0.25 &&
                    it.transcript.orEmpty().trim() == cleanText
            }
            if (!alreadyExists) {
                dao.insertVideoSegment(
                    VideoSegmentEntity(
                        mediaId = item.id,
                        segmentType = "utterance",
                        startSec = p.startSec,
                        endSec = maxOf(p.endSec, p.startSec + 0.5),
                        transcript = cleanText,
                        source = "manual"
                    )
                )
                attached++
            }
        }
        dao.deletePendingManualCaptionsForHash(fileHash)
        if (attached > 0) {
            if (item.transcriptStatus != "ready") {
                dao.updateMediaItem(item.copy(transcriptStatus = "ready", updatedAt = now))
            }
            rebuildFtsInternal(item.id)
        }
        return attached
    }

    internal suspend fun reconcileFaceCorrectionsInTransaction(fileHash: String, now: String) {
        reconcilePendingManualCaptionsInTransaction(fileHash, now)
        val item = dao.getMediaItemByHash(fileHash) ?: return
        // Ordered newest-first (edit_sequence DESC, updated_at DESC, correction_uuid DESC) so newer edits always win
        val corrections = dao.getCorrectionsForFileHash(fileHash)
        if (corrections.isEmpty()) return
        val faces = dao.getFacesForMedia(item.id)
        val segmentsById = dao.getSegmentsForMedia(item.id).associateBy { it.id }
        val resolvedFaceIds = mutableSetOf<Long>()
        val affectedPersonIds = mutableSetOf<Long>()

        for (corr in corrections) {
            if (corr.status == "superseded") continue
            val corrBox = parseBbox(corr.bboxNormJson) ?: continue
            val matches = faces.mapNotNull { face ->
                val faceBox = parseBbox(face.bboxNormJson) ?: return@mapNotNull null
                val faceTime = face.segmentId?.let { segmentsById[it]?.startSec } ?: 0.0
                val timeDiff = kotlin.math.abs(faceTime - corr.segmentTimeSec)
                if (timeDiff > 1.0) return@mapNotNull null
                val iou = computeIoU(corrBox, faceBox)
                if (iou >= 0.50f) face to iou else null
            }.sortedByDescending { it.second }

            if (matches.size == 1 || (matches.size > 1 && matches[0].second - matches[1].second > 0.15f)) {
                val bestFace = matches.first().first
                if (bestFace.id in resolvedFaceIds) {
                    if (corr.status != "reverted") {
                        dao.upsertFaceCorrection(corr.copy(status = "superseded", lastReconciledAt = now))
                    }
                    continue
                }
                if (corr.status == "reverted") {
                    // Reverted undo tombstone is the newest record for this face: unlock & clear if it was locked by the undone edit
                    if (bestFace.manualLock) {
                        bestFace.personId?.let { affectedPersonIds.add(it) }
                        dao.updateFace(bestFace.copy(personId = null, manualLock = false))
                    }
                    dao.upsertFaceCorrection(corr.copy(lastReconciledAt = now))
                    resolvedFaceIds.add(bestFace.id)
                    continue
                }
                val targetPerson = corr.personUuid?.let { dao.getPersonByUuid(it) }
                if (corr.action == "assign" && targetPerson == null) {
                    // Never advance corr.updatedAt or editSequence on failed reconciliation (R19)!
                    dao.upsertFaceCorrection(corr.copy(status = "needs_review", lastReconciledAt = now))
                    continue
                }
                val newPid = when (corr.action) {
                    "assign" -> targetPerson?.id
                    "unassign", "ignore" -> null
                    else -> bestFace.personId
                }
                if (bestFace.personId != newPid) {
                    bestFace.personId?.let { affectedPersonIds.add(it) }
                    newPid?.let { affectedPersonIds.add(it) }
                }
                dao.updateFace(bestFace.copy(personId = newPid, manualLock = true))
                // Preserve corr.updatedAt and corr.editSequence so chronological ordering remains immutable
                dao.upsertFaceCorrection(corr.copy(status = "applied", lastReconciledAt = now))
                resolvedFaceIds.add(bestFace.id)
            } else if (corr.status != "reverted") {
                // Unmatched or ambiguous: record lastReconciledAt without advancing authored updatedAt/editSequence (R19)
                dao.upsertFaceCorrection(corr.copy(status = "needs_review", lastReconciledAt = now))
            }
        }
        affectedPersonIds.forEach { pid ->
            replenishPersonCoverAndCrops(pid, now)
            computeCentroidFromFaces(dao.getFacesForPerson(pid))?.let { updatedCentroid ->
                dao.getPersonById(pid)?.let { p ->
                    if (p.mobileCentroidJson.isNullOrBlank()) {
                        dao.updatePerson(p.copy(mobileCentroidJson = updatedCentroid, updatedAt = now))
                    }
                }
            }
        }
        rebuildFtsInternal(item.id)
    }

    /**
     * Checks whether a photo visually matches an earlier photo (64-bit photo_phash Hamming <= 10)
     * that has face tags or memory notes, enabling "Edited from earlier photo — Copy tags?" banner.
     */
    suspend fun findSimilarTaggedOriginal(mediaId: Long): MediaItemEntity? = withContext(Dispatchers.IO) {
        val current = dao.getMediaItemById(mediaId) ?: return@withContext null
        val phash = current.photoPhash ?: return@withContext null
        val currentFaces = dao.getFacesForMedia(mediaId).count { it.personId != null }
        if (currentFaces > 0) return@withContext null

        val candidates = dao.getTaggedImagesWithPhash(current.id)
        candidates.firstOrNull { candidate ->
            candidate.photoPhash != null &&
                hammingDistance64(phash, candidate.photoPhash) in 0..10
        }
    }

    // --- Video Transcript / Caption Manual Addition or Update ---

    suspend fun addOrUpdateVideoUtterance(
        mediaId: Long,
        startSec: Double,
        endSec: Double,
        transcript: String
    ) = withContext(Dispatchers.IO) {
        val now = nowUtcIso()
        database.withTransaction {
            dao.insertVideoSegment(
                VideoSegmentEntity(
                    mediaId = mediaId,
                    segmentType = "utterance",
                    startSec = startSec,
                    endSec = maxOf(endSec, startSec + 1.0),
                    transcript = transcript.trim(),
                    source = "manual"
                )
            )
            dao.getMediaItemById(mediaId)?.let { item ->
                dao.updateMediaItem(item.copy(transcriptStatus = "ready", updatedAt = now))
            }
            rebuildFtsInternal(mediaId)
        }
    }

    // --- PC Companion Persistence ---

    suspend fun savePairedPc(pc: PairedPcEntity) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dao.getPairedPc(pc.pcId)
            dao.upsertPairedPc(pc)
            if (existing != null && existing.sessionToken != pc.sessionToken) {
                // Re-paired (possibly different family profile): retire any prior open batches so we never hit 403
                dao.cancelOpenBatchesForPc(pc.pcId)
            } else if (existing != null && existing.selectedAlbumsJson != pc.selectedAlbumsJson) {
                dao.cancelReceivingBatchesForPc(pc.pcId)
            }
        }
    }

    suspend fun updatePairedPcSyncStatsIfUnchanged(
        pcId: String,
        sessionToken: String,
        hostHint: String?,
        lastSyncUtc: String,
        lastSyncedCount: Int
    ): Boolean = withContext(Dispatchers.IO) {
        dao.updatePairedPcSyncStats(pcId, sessionToken, hostHint, lastSyncUtc, lastSyncedCount) > 0
    }

    suspend fun forgetPairedPc(pcId: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            dao.cancelOpenBatchesForPc(pcId)
            dao.deletePairedPc(pcId)
        }
    }

    suspend fun recordSyncBatch(batch: SyncBatchEntity) = withContext(Dispatchers.IO) {
        dao.upsertSyncBatch(batch)
    }

    suspend fun recordSyncUpload(upload: SyncUploadEntity) = withContext(Dispatchers.IO) {
        dao.upsertSyncUpload(upload)
    }

    private suspend fun nextEditSequenceSynced(): Long {
        val dbMax = dao.getMaxFaceCorrectionEditSequence() ?: 0L
        return nextEditSequence(minFloor = dbMax)
    }

    companion object {
        private val editSequenceCounter = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis() * 1000L)

        fun nextEditSequence(minFloor: Long = 0L): Long {
            val minSeq = maxOf(System.currentTimeMillis() * 1000L, minFloor + 1L)
            return editSequenceCounter.updateAndGet { prev -> maxOf(prev + 1L, minSeq) }
        }

        internal fun computeCentroidFromFaces(faces: List<FaceEntity>): String? {
            val vectors = faces.mapNotNull { face ->
                val raw = face.faceDescriptorJson?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                try {
                    val arr = JSONArray(raw)
                    if (arr.length() == 0) null else FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
                } catch (_: Exception) {
                    null
                }
            }
            if (vectors.isEmpty()) return null
            val dim = vectors.first().size
            val compatible = vectors.filter { it.size == dim }
            val sum = FloatArray(dim)
            for (v in compatible) {
                for (i in 0 until dim) sum[i] += v[i]
            }
            var normSq = 0.0
            for (i in 0 until dim) {
                sum[i] /= compatible.size.toFloat()
                normSq += (sum[i] * sum[i]).toDouble()
            }
            val norm = kotlin.math.sqrt(normSq).toFloat()
            val out = JSONArray()
            for (i in 0 until dim) {
                out.put(if (norm > 1e-6f) (sum[i] / norm).toDouble() else sum[i].toDouble())
            }
            return out.toString()
        }

        fun hammingDistance64(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

        fun parseBbox(json: String?): FloatArray? {
            if (json.isNullOrBlank()) return null
            return try {
                val arr = JSONArray(json)
                if (arr.length() != 4) return null
                floatArrayOf(
                    arr.getDouble(0).toFloat(),
                    arr.getDouble(1).toFloat(),
                    arr.getDouble(2).toFloat(),
                    arr.getDouble(3).toFloat()
                )
            } catch (_: Exception) {
                null
            }
        }

        fun computeIoU(a: FloatArray, b: FloatArray): Float {
            val x1 = max(a[0], b[0])
            val y1 = max(a[1], b[1])
            val x2 = min(a[2], b[2])
            val y2 = min(a[3], b[3])
            val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
            val areaA = max(0f, a[2] - a[0]) * max(0f, a[3] - a[1])
            val areaB = max(0f, b[2] - b[0]) * max(0f, b[3] - b[1])
            val union = areaA + areaB - inter
            return if (union <= 0f) 0f else inter / union
        }
    }
}
