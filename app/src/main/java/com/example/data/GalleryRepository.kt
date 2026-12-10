package com.example.data

import androidx.room.withTransaction
import com.example.data.db.AlbumSummary
import com.example.data.db.AuthorizedPersonReferenceRow
import com.example.data.db.ClusterAlbumCoverageRow
import com.example.data.db.ClusterFaceTileRow
import com.example.data.db.ExcludedAlbumEntity
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.FtsIndexManager
import com.example.data.db.GalleryDao
import com.example.data.db.GalleryDatabase
import com.example.data.db.LibrarySyncCounts
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonAlbumCoverageRow
import com.example.data.db.PersonEditLogEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonMergeEventEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.PersonSplitEventEntity
import com.example.data.db.TimelineMediaItem
import com.example.data.db.UncertainFaceReviewItem
import com.example.data.db.VideoMomentEntity
import com.example.domain.RelationshipRules
import com.example.media.SafFolderScanner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class EditActionResult(
    val editUuid: String,
    val message: String,
    val affectedPersonId: Long? = null
)

data class PcObservationSample(
    val fileHash: String,
    val mobileUri: String?,
    val bboxNorm: FloatArray?,
    val startSec: Double = 0.0
)

data class ExternalDeletionResult(
    val removedCopyCount: Int = 0,
    val purgedMediaItemCount: Int = 0,
    val purgedFileHashes: List<String> = emptyList()
)

data class SelfHealReport(
    val staleBatchesCancelled: Int = 0,
    val orphanedProcessingReset: Int = 0,
    val ftsRebuiltCount: Int = 0,
    val failedRequeuedCount: Int = 0,
    val quarantinedFailedCount: Int = 0,
    val stalePartsCleaned: Int = 0
) {
    val totalRepairs: Int
        get() = staleBatchesCancelled + orphanedProcessingReset + ftsRebuiltCount + failedRequeuedCount + stalePartsCleaned

    fun summaryMessageOrNull(): String? {
        val parts = mutableListOf<String>()
        if (orphanedProcessingReset > 0) parts.add("recovered $orphanedProcessingReset interrupted item(s)")
        if (staleBatchesCancelled > 0) parts.add("cleared $staleBatchesCancelled stale batch(es)")
        if (ftsRebuiltCount > 0) parts.add("repaired $ftsRebuiltCount search index entry(s)")
        if (failedRequeuedCount > 0) parts.add("queued $failedRequeuedCount failed item(s) for retry")
        if (stalePartsCleaned > 0) parts.add("cleaned $stalePartsCleaned partial download(s)")
        return if (parts.isEmpty()) null else "Auto-healed: ${parts.joinToString(", ")}"
    }
}

/**
 * Single source of truth for the PC-only AI Gallery database, People identity links,
 * album PC-permission exclusions, Memory Notes, protected manual captions, Undo logs,
 * and automatic search cache invalidation via [libraryRevision].
 */
class GalleryRepository(val database: GalleryDatabase) {

    val dao: GalleryDao = database.galleryDao()
    val ftsManager: FtsIndexManager = FtsIndexManager(database)

    private val _libraryRevision = MutableStateFlow(1L)
    val libraryRevision: StateFlow<Long> = _libraryRevision.asStateFlow()

    fun bumpLibraryRevision() {
        _libraryRevision.update { it + 1L }
    }

    fun nowUtcIso(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    // --- Reactive Observations ---
    fun observeTimeline(): Flow<List<TimelineMediaItem>> = dao.observeActiveTimeline()
    fun observeAlbumTimeline(volumeName: String, bucketId: String): Flow<List<TimelineMediaItem>> =
        dao.observeAlbumTimeline(volumeName, bucketId)
    fun observeRemovedItems(): Flow<List<TimelineMediaItem>> = dao.observeRemovedItems()
    fun observeAlbums(): Flow<List<AlbumSummary>> = dao.observeAlbumSummaries()
    fun observeConfirmedPeople(): Flow<List<com.example.data.db.PersonWithCount>> = dao.observeConfirmedPeopleWithCounts()
    fun observeHiddenPeople(): Flow<List<PersonEntity>> = dao.observeHiddenPeople()
    fun observeUnnamedPcGroups(): Flow<List<PcPersonLinkEntity>> = dao.observeUnnamedPcPersonGroups()
    fun observeUncertainFaces(): Flow<List<UncertainFaceReviewItem>> = dao.observeUncertainFaces()
    fun observePeoplePendingSync(): Flow<List<PersonEntity>> = dao.observePeoplePendingSync()
    fun observeMediaForPerson(personId: Long): Flow<List<TimelineMediaItem>> = dao.observeMediaForPerson(personId)
    fun observeClusterFaceTiles(pcId: String, pcPersonId: String): Flow<List<ClusterFaceTileRow>> =
        dao.observeClusterFaceTiles(pcId, pcPersonId)
    fun observePersonFaceTiles(personId: Long): Flow<List<ClusterFaceTileRow>> =
        dao.observePersonFaceTiles(personId)
    fun observeClusterAlbumCoverage(): Flow<List<ClusterAlbumCoverageRow>> =
        dao.observeClusterAlbumCoverage()
    fun observePersonAlbumCoverage(): Flow<List<PersonAlbumCoverageRow>> =
        dao.observePersonAlbumCoverage()
    fun observePairedPcs(): Flow<List<PairedPcEntity>> = dao.observePairedPcs()
    fun observeLibrarySyncCounts(): Flow<LibrarySyncCounts> = dao.observeLibrarySyncCounts()
    fun observeMomentsForMedia(mediaId: Long): Flow<List<VideoMomentEntity>> = dao.observeMomentsForMedia(mediaId)
    fun observeFacesForMedia(mediaId: Long): Flow<List<FaceEntity>> = dao.observeFacesForMedia(mediaId)
    fun observeMemoryNote(fileHash: String): Flow<MemoryNoteEntity?> = dao.observeMemoryNote(fileHash)
    fun observeFavoriteCount(): Flow<Int> = dao.observeFavoriteCount()
    fun observeIsFavorite(mediaId: Long): Flow<Boolean?> = dao.observeIsFavorite(mediaId)

    suspend fun toggleFavorite(mediaId: Long): Boolean {
        val current = dao.getMediaItemById(mediaId) ?: return false
        val next = !current.isFavorite
        dao.setMediaFavorite(mediaId, next, nowUtcIso())
        bumpLibraryRevision()
        return next
    }

    suspend fun setFavorite(mediaId: Long, isFavorite: Boolean) {
        dao.setMediaFavorite(mediaId, isFavorite, nowUtcIso())
        bumpLibraryRevision()
    }

    // --- Transactional Helpers used by Ingestor, Sync, and BackupRestore ---
    suspend fun isBucketExcludedInTx(volumeName: String, bucketId: String, albumName: String): Boolean {
        if (dao.isAlbumExcluded(volumeName, bucketId)) return true
        val legacyBucket = SafFolderScanner.deriveLegacyBucketId(albumName)
        if (legacyBucket != bucketId && dao.isAlbumExcluded(volumeName, legacyBucket)) return true
        return false
    }

    suspend fun reconcilePendingManualCaptionsForMediaInTx(mediaId: Long, fileHash: String) {
        val pending = dao.getPendingManualCaptionsForHash(fileHash)
        if (pending.isEmpty()) return
        val existingMoments = dao.getMomentsForMedia(mediaId)
        val item = dao.getMediaItemById(mediaId)
        val now = nowUtcIso()
        var insertedAny = false
        for (p in pending) {
            val duplicate = existingMoments.any {
                (it.source == "manual" || it.source == "legacy_unknown") &&
                    abs(it.startSec - p.startSec) < 0.25 &&
                    it.transcript.orEmpty().trim() == p.transcript.trim()
            }
            if (!duplicate) {
                dao.insertVideoMoment(
                    VideoMomentEntity(
                        mediaId = mediaId,
                        momentType = "manual_caption",
                        startSec = p.startSec,
                        endSec = max(p.endSec, p.startSec + 1.0),
                        transcript = p.transcript.trim(),
                        source = "manual"
                    )
                )
                insertedAny = true
            }
        }
        dao.deletePendingManualCaptionsForHash(fileHash)
        if (insertedAny && item != null && item.transcriptStatus != "ready") {
            dao.updateMediaItem(item.copy(transcriptStatus = "ready", updatedAt = now))
        }
    }

    suspend fun reconcileFaceCorrectionsInTx(fileHash: String, now: String) {
        val item = dao.getMediaItemByHash(fileHash) ?: return
        val corrections = dao.getFaceCorrectionsForHash(fileHash)
        if (corrections.isEmpty()) return
        val faces = dao.getFacesForMedia(item.id).toMutableList()
        if (faces.isEmpty()) return

        for (corr in corrections) {
            val matchedIndex = corr.observationId?.takeIf { it.isNotBlank() }?.let { obsId ->
                faces.indexOfFirst { it.observationId == obsId }.takeIf { it >= 0 }
            } ?: run {
                val corrBox = parseBbox(corr.bboxNormJson) ?: return@run null
                var bestIdx = -1
                var bestIou = 0f
                for (i in faces.indices) {
                    val face = faces[i]
                    if (item.mediaType == "video" && kotlin.math.abs(face.startSec - corr.segmentTimeSec) > 1.5) continue
                    val fBox = parseBbox(face.bboxNormJson) ?: continue
                    val iou = computeBboxIou(corrBox, fBox)
                    if (iou > bestIou) {
                        bestIou = iou
                        bestIdx = i
                    }
                }
                if (bestIdx >= 0 && bestIou >= 0.25f) bestIdx else null
            } ?: continue
            val matchedFace = faces[matchedIndex]

            when (corr.status) {
                "reverted" -> {
                    if (matchedFace.manualLock) {
                        val updated = matchedFace.copy(
                            manualLock = false,
                            reviewState = if (matchedFace.personId != null) "pc_auto" else "uncertain"
                        )
                        dao.updateFace(updated)
                        faces[matchedIndex] = updated
                    }
                }
                "applied", "needs_review" -> {
                    when (corr.action) {
                        "assign", "reassign", "link" -> {
                            val person = corr.personUuid?.let { dao.getPersonByUuid(it) }
                            if (person != null) {
                                val updated = matchedFace.copy(
                                    personId = person.id,
                                    manualLock = true,
                                    reviewState = "confirmed",
                                    suggestedPersonUuid = null,
                                    decisionId = corr.correctionUuid,
                                    decisionRevision = max(matchedFace.decisionRevision, corr.editRevision)
                                )
                                dao.updateFace(updated)
                                faces[matchedIndex] = updated
                                if (corr.status == "needs_review") {
                                    dao.upsertFaceCorrection(corr.copy(status = "applied", updatedAt = now))
                                }
                            }
                        }
                        "unassign", "reject", "ignore" -> {
                            val updated = matchedFace.copy(
                                personId = null,
                                manualLock = true,
                                reviewState = "rejected",
                                suggestedPersonUuid = null,
                                decisionId = corr.correctionUuid,
                                decisionRevision = max(matchedFace.decisionRevision, corr.editRevision)
                            )
                            dao.updateFace(updated)
                            faces[matchedIndex] = updated
                            if (corr.status == "needs_review") {
                                dao.upsertFaceCorrection(corr.copy(status = "applied", updatedAt = now))
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureVideoAppearanceMomentsInTx(faces: List<FaceEntity>, personUuid: String) {
        val mediaCache = HashMap<Long, MediaItemEntity?>()
        val momentsCache = HashMap<Long, MutableList<VideoMomentEntity>>()
        for (f in faces) {
            if (f.manualLock || f.reviewState == "rejected") continue
            val media = mediaCache.getOrPut(f.mediaId) { dao.getMediaItemById(f.mediaId) } ?: continue
            if (media.mediaType != "video") continue
            val existing = momentsCache.getOrPut(media.id) { dao.getMomentsForMedia(media.id).toMutableList() }
            val hasNearby = existing.any {
                it.momentType == "person_appearance" &&
                    it.actorPersonUuid == personUuid &&
                    kotlin.math.abs(it.startSec - f.startSec) < 1.5
            }
            if (!hasNearby) {
                val created = VideoMomentEntity(
                    mediaId = media.id,
                    momentType = "person_appearance",
                    startSec = f.startSec,
                    endSec = max(f.endSec, f.startSec + 1.0),
                    actorPersonUuid = personUuid,
                    actorConfidence = f.confidence,
                    source = "pc_machine"
                )
                val insertedId = dao.insertVideoMoment(created)
                existing.add(created.copy(id = insertedId))
            }
        }
    }

    suspend fun rebuildFtsForMediaInTx(mediaId: Long) {
        val db = database.openHelper.writableDatabase
        val item = dao.getMediaItemById(mediaId)
        if (item == null || item.pcAnalysisState == "excluded" || dao.countEligibleCopiesForMedia(mediaId) == 0) {
            ftsManager.deleteAllForMedia(db, mediaId)
            return
        }

        val allCopies = dao.getCopiesForMedia(mediaId).filter {
            it.accessible && it.copyRemovalState == "active" && !isBucketExcludedInTx(it.volumeName, it.bucketId, it.album)
        }
        if (allCopies.isEmpty()) {
            ftsManager.deleteAllForMedia(db, mediaId)
            return
        }

        val faces = dao.getFacesForMedia(mediaId).filter { it.reviewState != "rejected" }
        val peopleNames = mutableListOf<String>()
        val seenPersonIds = mutableSetOf<Long>()
        for (f in faces) {
            val pid = f.personId ?: continue
            if (!seenPersonIds.add(pid)) continue
            val person = dao.getPersonById(pid) ?: continue
            if (person.isIgnored || person.deleted || person.mergedIntoUuid != null) continue
            person.displayName?.takeIf { it.isNotBlank() }?.let { peopleNames.add(it) }
            person.relationship?.takeIf { it.isNotBlank() }?.let { rel ->
                peopleNames.add(rel)
                peopleNames.addAll(RelationshipRules.defaultAliasesFor(rel))
            }
            peopleNames.addAll(parseAliases(person.aliasesJson))
        }

        val note = dao.getMemoryNote(item.fileHash)?.body.orEmpty()
        val moments = dao.getMomentsForMedia(mediaId)
        val placeText = listOfNotNull(item.placeName, item.placeAdmin, item.placeCountry)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        val albumText = allCopies
            .flatMap { listOf(it.album, it.displayName) }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" ")
        val visualAndMood = listOf(item.visualLabels, item.moodTags)
            .filter { it.isNotBlank() }
            .joinToString(" ")

        ftsManager.replaceForMedia(
            db = db,
            mediaId = mediaId,
            placeText = placeText,
            sceneText = item.sceneDescription,
            visualLabelsText = visualAndMood,
            ocrText = item.ocrText,
            peopleText = peopleNames.distinct().joinToString(" "),
            memoryNoteText = note,
            albumText = albumText,
            moments = moments
        )
    }

    suspend fun rebuildFtsForMedia(mediaId: Long) {
        database.withTransaction {
            rebuildFtsForMediaInTx(mediaId)
        }
    }

    // --- Albums, Exclusions, Copy Organization & Removal ---

    /**
     * Excludes an album from PC analysis, offline search, and People while preserving local browsing
     * inside Albums. Returns the list of file hashes that no longer have any eligible copies so
     * paired PCs can be instructed to clean up derived results.
     */
    suspend fun excludeAlbum(
        deviceId: String,
        volumeName: String,
        bucketId: String,
        albumName: String
    ): List<String> {
        val now = nowUtcIso()
        val revokedHashes = mutableListOf<String>()
        database.withTransaction {
            val hasPairedPc = dao.getAllPairedPcs().isNotEmpty()
            val cleanupState = if (hasPairedPc) "revoking" else "local_only"
            dao.upsertExcludedAlbum(
                ExcludedAlbumEntity(
                    deviceId = deviceId,
                    volumeName = volumeName,
                    bucketId = bucketId,
                    albumName = albumName,
                    cleanupState = cleanupState,
                    excludedAt = now
                )
            )
            val mediaIds = dao.getMediaIdsInAlbum(volumeName, bucketId)
            val db = database.openHelper.writableDatabase
            for (mediaId in mediaIds) {
                val eligibleRemaining = dao.countEligibleCopiesForMedia(mediaId)
                val item = dao.getMediaItemById(mediaId) ?: continue
                if (eligibleRemaining == 0) {
                    dao.updateMediaItem(item.copy(pcAnalysisState = "excluded", updatedAt = now))
                    ftsManager.deleteAllForMedia(db, mediaId)
                    revokedHashes.add(item.fileHash)
                } else {
                    rebuildFtsForMediaInTx(mediaId)
                }
            }
        }
        bumpLibraryRevision()
        return revokedHashes.distinct()
    }

    suspend fun reincludeAlbum(
        volumeName: String,
        bucketId: String,
        albumName: String
    ) {
        val now = nowUtcIso()
        database.withTransaction {
            val legacyBucket = SafFolderScanner.deriveLegacyBucketId(albumName)
            dao.removeExcludedAlbumByBucketOrLegacy(volumeName, bucketId, legacyBucket)
            val mediaIds = dao.getMediaIdsInAlbum(volumeName, bucketId)
            for (mediaId in mediaIds) {
                val item = dao.getMediaItemById(mediaId) ?: continue
                if (item.pcAnalysisState == "excluded") {
                    val hasExistingPcResults = item.sceneDescription.isNotBlank() ||
                        item.visualLabels.isNotBlank() ||
                        item.ocrText.isNotBlank()
                    val restoredState = if (hasExistingPcResults) "ready" else "pending_pc"
                    dao.updateMediaItem(item.copy(pcAnalysisState = restoredState, updatedAt = now))
                }
                rebuildFtsForMediaInTx(mediaId)
            }
        }
        bumpLibraryRevision()
    }

    suspend fun updateExcludedAlbumCleanupState(volumeName: String, bucketId: String, cleanupState: String) {
        dao.updateExcludedAlbumCleanupState(volumeName, bucketId, cleanupState)
        bumpLibraryRevision()
    }

    suspend fun moveCopiesToAlbum(
        mobileUris: List<String>,
        targetAlbumName: String,
        targetBucketId: String
    ) {
        if (mobileUris.isEmpty()) return
        val now = nowUtcIso()
        database.withTransaction {
            val touchedMediaIds = mutableSetOf<Long>()
            for (uri in mobileUris) {
                dao.getMediaCopyByUri(uri)?.mediaId?.let { touchedMediaIds.add(it) }
            }
            mobileUris.chunked(400).forEach { chunk ->
                dao.moveCopiesToAlbum(chunk, targetAlbumName, targetBucketId)
            }
            for (mediaId in touchedMediaIds) {
                val item = dao.getMediaItemById(mediaId) ?: continue
                val eligibleCount = dao.countEligibleCopiesForMedia(mediaId)
                if (eligibleCount == 0 && item.pcAnalysisState != "excluded") {
                    dao.updateMediaItem(item.copy(pcAnalysisState = "excluded", updatedAt = now))
                } else if (eligibleCount > 0 && item.pcAnalysisState == "excluded") {
                    val hasExistingPcResults = item.sceneDescription.isNotBlank() ||
                        item.visualLabels.isNotBlank() ||
                        item.ocrText.isNotBlank()
                    val restoredState = if (hasExistingPcResults) "ready" else "pending_pc"
                    dao.updateMediaItem(item.copy(pcAnalysisState = restoredState, updatedAt = now))
                }
                rebuildFtsForMediaInTx(mediaId)
            }
        }
        bumpLibraryRevision()
    }

    suspend fun removeCopyFromApp(mobileUri: String) {
        val now = nowUtcIso()
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.updateCopyRemovalState(mobileUri, "removed_from_app", now)
            copy.mediaId?.let { rebuildFtsForMediaInTx(it) }
        }
        bumpLibraryRevision()
    }

    suspend fun removeCopiesFromApp(mobileUris: List<String>) {
        if (mobileUris.isEmpty()) return
        val now = nowUtcIso()
        database.withTransaction {
            val touchedMediaIds = mutableSetOf<Long>()
            for (uri in mobileUris) {
                val copy = dao.getMediaCopyByUri(uri) ?: continue
                dao.updateCopyRemovalState(uri, "removed_from_app", now)
                copy.mediaId?.let { touchedMediaIds.add(it) }
            }
            touchedMediaIds.forEach { rebuildFtsForMediaInTx(it) }
        }
        bumpLibraryRevision()
    }

    suspend fun restoreRemovedCopy(mobileUri: String) {
        database.withTransaction {
            val copy = dao.getMediaCopyByUri(mobileUri) ?: return@withTransaction
            dao.updateCopyRemovalState(mobileUri, "active", null)
            copy.mediaId?.let { rebuildFtsForMediaInTx(it) }
        }
        bumpLibraryRevision()
    }

    /**
     * Permanently deletes local metadata, FTS entries, faces, embeddings, video moments,
     * memory notes, face corrections, and PC task history for photos/videos that were
     * deleted by another app and are no longer available on the device.
     *
     * If another copy with the same SHA-256 hash still exists elsewhere on the phone,
     * only the missing copy row is removed and the surviving item's FTS index is refreshed.
     */
    suspend fun purgeExternallyDeletedCopies(missingUris: List<String>): ExternalDeletionResult {
        val uniqueUris = missingUris.distinct().filter { it.isNotBlank() }
        if (uniqueUris.isEmpty()) return ExternalDeletionResult()

        val purgedHashes = mutableListOf<String>()
        var removedCopies = 0
        var purgedItems = 0
        val now = nowUtcIso()

        database.withTransaction {
            val affectedMediaIds = LinkedHashSet<Long>()
            for (uri in uniqueUris) {
                val copy = dao.getMediaCopyByUri(uri) ?: continue
                copy.mediaId?.let { affectedMediaIds.add(it) }
                removedCopies++
            }
            if (removedCopies == 0) return@withTransaction

            uniqueUris.chunked(400).forEach { chunk ->
                dao.deleteMediaCopiesByUris(chunk)
            }

            val db = database.openHelper.writableDatabase
            val purgedHashSet = LinkedHashSet<String>()

            for (mediaId in affectedMediaIds) {
                val remainingCopies = dao.getCopiesForMedia(mediaId)
                if (remainingCopies.isNotEmpty()) {
                    // Another copy of this exact file still exists on device; keep item & refresh FTS
                    rebuildFtsForMediaInTx(mediaId)
                    continue
                }

                val item = dao.getMediaItemById(mediaId) ?: continue
                val faces = dao.getFacesForMedia(mediaId)
                if (faces.isNotEmpty()) {
                    faces.map { it.id }.chunked(400).forEach { faceChunk ->
                        dao.clearCoverFaceIds(faceChunk)
                    }
                }

                // Remove FTS rows first, then delete MediaItem (cascades faces, moments, embeddings)
                ftsManager.deleteAllForMedia(db, mediaId)
                dao.deleteMediaItemById(mediaId)

                // Clean up hash-keyed tables that do not carry a foreign key to media_items.id
                val fileHash = item.fileHash
                dao.deleteMemoryNoteByHash(fileHash)
                dao.deletePendingManualCaptionsForHash(fileHash)
                dao.deleteFaceCorrectionsForHash(fileHash)
                dao.deleteTaskHistoryForHash(fileHash)
                dao.deleteSyncUploadsForHash(fileHash)

                purgedHashSet.add(fileHash)
                purgedHashes.add(fileHash)
                purgedItems++
            }

            // Scrub deleted file hashes out of pc_person_links sample previews & drop empty unnamed clusters
            if (purgedHashSet.isNotEmpty()) {
                val allLinks = dao.getAllPcPersonLinks()
                for (link in allLinks) {
                    val remainingFaces = dao.getFacesForPcGroup(link.pcId, link.pcPersonId)
                        .count { it.reviewState != "rejected" }
                    val existingSamples = runCatching { JSONArray(link.sampleObservationsJson) }
                        .getOrDefault(JSONArray())
                    val filteredSamples = JSONArray()
                    var changed = false
                    for (i in 0 until existingSamples.length()) {
                        val obj = existingSamples.optJSONObject(i) ?: continue
                        val sampleHash = obj.optString("file_hash", "")
                        if (sampleHash in purgedHashSet) {
                            changed = true
                        } else {
                            filteredSamples.put(obj)
                        }
                    }

                    if (link.linkState == "unnamed" && remainingFaces == 0 && filteredSamples.length() == 0) {
                        dao.deletePcPersonLink(link.pcId, link.pcPersonId)
                    } else if (changed || link.observationCount != remainingFaces) {
                        dao.upsertPcPersonLink(
                            link.copy(
                                observationCount = remainingFaces,
                                sampleObservationsJson = filteredSamples.toString(),
                                updatedAt = now
                            )
                        )
                    }
                }
            }
        }

        if (removedCopies > 0 || purgedItems > 0) {
            bumpLibraryRevision()
        }
        return ExternalDeletionResult(
            removedCopyCount = removedCopies,
            purgedMediaItemCount = purgedItems,
            purgedFileHashes = purgedHashes.distinct()
        )
    }

    // --- People, PC Person Links, Review & Full Undo ---

    private suspend fun nextEditSequenceInTx(): Long {
        val maxCorr = dao.getMaxFaceCorrectionEditSequence() ?: 0L
        val maxMerge = dao.getMaxMergeEditSequence() ?: 0L
        val maxSplit = dao.getMaxSplitEditSequence() ?: 0L
        return maxOf(maxCorr, maxMerge, maxSplit) + 1L
    }

    suspend fun getMaxEditSequence(): Long {
        val maxCorr = dao.getMaxFaceCorrectionEditSequence() ?: 0L
        val maxMerge = dao.getMaxMergeEditSequence() ?: 0L
        val maxSplit = dao.getMaxSplitEditSequence() ?: 0L
        return maxOf(maxCorr, maxMerge, maxSplit)
    }

    /**
     * One-shot startup People & Face ID bootstrap selector.
     * Queries all authorized faces once, groups by named person, and selects up to [maxRefsPerPerson]
     * (default 15) diverse high-quality faces using round-robin stratification across distinct
     * `source_pc_person_id` clusters so merged people always contribute balanced references from
     * every merged cluster while strictly excluding faces from excluded albums.
     */
    suspend fun selectStratifiedReferenceFaces(
        maxRefsPerPerson: Int = 15,
        allowedFileHashes: Set<String>? = null
    ): Map<String, List<AuthorizedPersonReferenceRow>> {
        val limit = maxRefsPerPerson.coerceIn(1, 30)
        val allRows = dao.getAuthorizedFacesForBootstrap()
        if (allRows.isEmpty()) return emptyMap()

        val filtered = if (allowedFileHashes == null) {
            allRows
        } else {
            allRows.filter { it.fileHash in allowedFileHashes }
        }
        val byPerson = filtered.groupBy { it.personUuid }
        val result = LinkedHashMap<String, List<AuthorizedPersonReferenceRow>>(byPerson.size)

        for ((personUuid, rows) in byPerson) {
            // Deduplicate identical (fileHash, roundedSec) observations, keeping highest priority
            val deduped = rows
                .sortedWith(
                    compareByDescending<AuthorizedPersonReferenceRow> { it.manualLock }
                        .thenByDescending { it.qualityScore }
                        .thenByDescending { it.capturedSortKey.orEmpty() }
                )
                .distinctBy { "${it.fileHash}::${(it.segmentTimeSec * 2.0).toLong()}" }

            // Partition by source cluster (so merged people pull evenly from all absorbed clusters)
            val clusterBuckets = deduped
                .groupBy { it.sourcePcPersonId?.takeIf { s -> s.isNotBlank() } ?: "manual" }
                .values
                .sortedByDescending { bucket -> bucket.size }
                .map { ArrayDeque(it) }

            val picked = ArrayList<AuthorizedPersonReferenceRow>(min(limit, deduped.size))
            while (picked.size < limit) {
                var addedInRound = false
                for (bucket in clusterBuckets) {
                    if (picked.size >= limit) break
                    val next = bucket.removeFirstOrNull() ?: continue
                    picked.add(next)
                    addedInRound = true
                }
                if (!addedInRound) break
            }
            if (picked.isNotEmpty()) {
                result[personUuid] = picked
            }
        }
        return result
    }

    suspend fun namePcPersonGroup(
        pcId: String,
        pcPersonId: String,
        displayName: String,
        relationship: String? = null,
        isSelf: Boolean = false,
        customAliases: List<String> = emptyList()
    ): EditActionResult {
        val now = nowUtcIso()
        val cleanName = displayName.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Please enter a name.")
        val editUuid = UUID.randomUUID().toString()
        var createdPersonId = 0L

        database.withTransaction {
            val link = dao.getPcPersonLink(pcId, pcPersonId)
            val personUuid = UUID.randomUUID().toString()
            val mergedAliases = buildMergedAliases(cleanName, relationship, customAliases)
            val groupFaces = dao.getFacesForPcGroup(pcId, pcPersonId)
            val bestCoverFaceId = groupFaces.maxByOrNull { it.qualityScore }?.id

            createdPersonId = dao.insertPerson(
                PersonEntity(
                    personUuid = personUuid,
                    editRevision = 1,
                    displayName = cleanName,
                    relationship = relationship?.takeIf { it.isNotBlank() },
                    isSelf = isSelf || relationship.equals("me", ignoreCase = true),
                    aliasesJson = encodeAliases(mergedAliases),
                    coverFaceId = bestCoverFaceId,
                    isIgnored = false,
                    syncPending = true,
                    updatedAt = now
                )
            )

            val prevLinkState = link?.linkState ?: "unnamed"
            val prevLinkUuid = link?.personUuid
            val prevLinkRev = link?.linkRevision ?: 1
            if (link != null) {
                dao.upsertPcPersonLink(
                    link.copy(
                        personUuid = personUuid,
                        linkState = "confirmed",
                        linkRevision = prevLinkRev + 1,
                        updatedAt = now
                    )
                )
            } else {
                dao.upsertPcPersonLink(
                    PcPersonLinkEntity(
                        pcId = pcId,
                        pcPersonId = pcPersonId,
                        personUuid = personUuid,
                        linkState = "confirmed",
                        linkRevision = 2,
                        observationCount = groupFaces.size,
                        updatedAt = now
                    )
                )
            }

            val prevFaceStates = JSONArray()
            val touchedMediaIds = mutableSetOf<Long>()
            for (f in groupFaces) {
                if (!f.manualLock && f.reviewState != "rejected") {
                    prevFaceStates.put(
                        JSONObject().apply {
                            put("face_id", f.id)
                            put("person_id", f.personId ?: JSONObject.NULL)
                            put("review_state", f.reviewState)
                        }
                    )
                    touchedMediaIds.add(f.mediaId)
                }
            }
            dao.assignUnlockedFacesForPcGroup(pcId, pcPersonId, createdPersonId)
            ensureVideoAppearanceMomentsInTx(groupFaces, personUuid)
            touchedMediaIds.forEach { rebuildFtsForMediaInTx(it) }

            val payload = JSONObject().apply {
                put("pc_id", pcId)
                put("pc_person_id", pcPersonId)
                put("created_person_id", createdPersonId)
                put("prev_link_state", prevLinkState)
                put("prev_link_uuid", prevLinkUuid ?: JSONObject.NULL)
                put("prev_link_rev", prevLinkRev)
                put("faces", prevFaceStates)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "name",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Named $cleanName", createdPersonId)
    }

    suspend fun linkPcGroupToExistingPerson(
        pcId: String,
        pcPersonId: String,
        targetPersonId: Long
    ): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var targetName = "person"

        database.withTransaction {
            val target = dao.getPersonById(targetPersonId)
                ?: throw IllegalArgumentException("Target person not found.")
            targetName = target.displayName ?: "person"
            val link = dao.getPcPersonLink(pcId, pcPersonId)
            val prevLinkState = link?.linkState ?: "unnamed"
            val prevLinkUuid = link?.personUuid
            val prevLinkRev = link?.linkRevision ?: 1
            val groupFaces = dao.getFacesForPcGroup(pcId, pcPersonId)

            dao.updatePerson(
                target.copy(
                    editRevision = target.editRevision + 1,
                    syncPending = true,
                    updatedAt = now
                )
            )
            if (link != null) {
                dao.upsertPcPersonLink(
                    link.copy(
                        personUuid = target.personUuid,
                        linkState = "confirmed",
                        linkRevision = prevLinkRev + 1,
                        updatedAt = now
                    )
                )
            } else {
                dao.upsertPcPersonLink(
                    PcPersonLinkEntity(
                        pcId = pcId,
                        pcPersonId = pcPersonId,
                        personUuid = target.personUuid,
                        linkState = "confirmed",
                        linkRevision = 2,
                        observationCount = groupFaces.size,
                        updatedAt = now
                    )
                )
            }

            val prevFaces = JSONArray()
            val touchedMedia = mutableSetOf<Long>()
            for (f in groupFaces) {
                if (!f.manualLock && f.reviewState != "rejected") {
                    prevFaces.put(
                        JSONObject().apply {
                            put("face_id", f.id)
                            put("person_id", f.personId ?: JSONObject.NULL)
                            put("review_state", f.reviewState)
                        }
                    )
                    touchedMedia.add(f.mediaId)
                }
            }
            dao.assignUnlockedFacesForPcGroup(pcId, pcPersonId, target.id)
            ensureVideoAppearanceMomentsInTx(groupFaces, target.personUuid)
            touchedMedia.forEach { rebuildFtsForMediaInTx(it) }

            val mergeEventUuid = UUID.randomUUID().toString()
            val mergeSeq = nextEditSequenceInTx()
            dao.upsertPersonMergeEvent(
                PersonMergeEventEntity(
                    mergeEventUuid = mergeEventUuid,
                    targetPersonUuid = target.personUuid,
                    absorbedPersonUuidsJson = "[]",
                    absorbedPcPersonIdsJson = JSONArray(listOf(pcPersonId)).toString(),
                    editSequence = mergeSeq,
                    reverted = false,
                    createdAt = now
                )
            )

            val payload = JSONObject().apply {
                put("pc_id", pcId)
                put("pc_person_id", pcPersonId)
                put("target_person_uuid", target.personUuid)
                put("prev_link_state", prevLinkState)
                put("prev_link_uuid", prevLinkUuid ?: JSONObject.NULL)
                put("prev_link_rev", prevLinkRev)
                put("merge_event_uuid", mergeEventUuid)
                put("faces", prevFaces)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "link",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Linked to $targetName", targetPersonId)
    }

    suspend fun splitOrRejectPcPersonGroup(pcId: String, pcPersonId: String): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        database.withTransaction {
            val link = dao.getPcPersonLink(pcId, pcPersonId)
            val prevLinkState = link?.linkState ?: "unnamed"
            val prevLinkUuid = link?.personUuid
            val prevLinkRev = link?.linkRevision ?: 1
            if (link != null) {
                dao.upsertPcPersonLink(
                    link.copy(
                        personUuid = null,
                        linkState = "rejected",
                        linkRevision = prevLinkRev + 1,
                        updatedAt = now
                    )
                )
            }
            val groupFaces = dao.getFacesForPcGroup(pcId, pcPersonId)
            val prevFaces = JSONArray()
            val movedFacesArr = JSONArray()
            val touchedMedia = mutableSetOf<Long>()
            val seqStart = nextEditSequenceInTx()
            var seqOffset = 0L
            if (prevLinkUuid != null) {
                dao.getPersonByUuid(prevLinkUuid)?.let { prevPerson ->
                    dao.updatePerson(prevPerson.copy(syncPending = true, updatedAt = now))
                }
            }
            val correctionUuids = JSONArray()
            for (f in groupFaces) {
                val prevFacePersonUuid = prevLinkUuid ?: f.personId?.let { dao.getPersonById(it)?.personUuid }
                prevFaces.put(
                    JSONObject().apply {
                        put("face_id", f.id)
                        put("person_id", f.personId ?: JSONObject.NULL)
                        put("review_state", f.reviewState)
                        put("manual_lock", f.manualLock)
                    }
                )
                val corrUuid = f.decisionId?.takeIf { it.isNotBlank() } ?: "ref_${f.faceUuid}"
                val existingCorr = dao.getFaceCorrectionByUuid(corrUuid)
                val baseRev = maxOf(f.decisionRevision, existingCorr?.editRevision ?: 0, if (f.personId != null) 1 else 0)
                val nextDecRev = baseRev + 1
                dao.updateFace(
                    f.copy(
                        personId = null,
                        manualLock = true,
                        reviewState = "rejected",
                        suggestedPersonUuid = null,
                        identityBasis = "decision",
                        decisionId = corrUuid,
                        decisionRevision = nextDecRev
                    )
                )
                dao.getMediaItemById(f.mediaId)?.let { media ->
                    movedFacesArr.put(
                        JSONObject().apply {
                            put("file_hash", media.fileHash)
                            put("segment_time_sec", f.startSec)
                            put("bbox_norm", runCatching { JSONArray(f.bboxNormJson) }.getOrElse { JSONArray() })
                        }
                    )
                    dao.upsertFaceCorrection(
                        FaceCorrectionEntity(
                            correctionUuid = corrUuid,
                            fileHash = media.fileHash,
                            segmentTimeSec = f.startSec,
                            bboxNormJson = f.bboxNormJson,
                            personUuid = prevFacePersonUuid,
                            pcPersonId = pcPersonId,
                            observationId = f.observationId,
                            action = "reject",
                            status = "applied",
                            editRevision = nextDecRev,
                            updatedAt = now,
                            editSequence = seqStart + seqOffset++
                        )
                    )
                    correctionUuids.put(corrUuid)
                }
                touchedMedia.add(f.mediaId)
            }
            touchedMedia.forEach { rebuildFtsForMediaInTx(it) }

            val splitEventUuid = UUID.randomUUID().toString()
            dao.upsertPersonSplitEvent(
                PersonSplitEventEntity(
                    splitEventUuid = splitEventUuid,
                    sourcePersonUuid = prevLinkUuid,
                    sourcePcPersonId = pcPersonId,
                    newPersonUuid = null,
                    movedFacesJson = movedFacesArr.toString(),
                    recheckUnlockedFaces = true,
                    editSequence = seqStart + seqOffset,
                    reverted = false,
                    createdAt = now
                )
            )

            val payload = JSONObject().apply {
                put("pc_id", pcId)
                put("pc_person_id", pcPersonId)
                put("prev_link_state", prevLinkState)
                put("prev_link_uuid", prevLinkUuid ?: JSONObject.NULL)
                put("prev_link_rev", prevLinkRev)
                put("split_event_uuid", splitEventUuid)
                put("correction_uuids", correctionUuids)
                put("faces", prevFaces)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "split",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Marked as different people")
    }

    suspend fun hidePcPersonGroup(pcId: String, pcPersonId: String): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        database.withTransaction {
            val link = dao.getPcPersonLink(pcId, pcPersonId) ?: return@withTransaction
            val prevState = link.linkState
            dao.upsertPcPersonLink(
                link.copy(linkState = "hidden", linkRevision = link.linkRevision + 1, updatedAt = now)
            )
            val payload = JSONObject().apply {
                put("pc_id", pcId)
                put("pc_person_id", pcPersonId)
                put("prev_link_state", prevState)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "hide_group",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Group hidden")
    }

    suspend fun renameOrUpdatePerson(
        personId: Long,
        displayName: String?,
        relationship: String? = null,
        isSelf: Boolean = false,
        customAliases: List<String> = emptyList()
    ): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var label = "person"

        database.withTransaction {
            val existing = dao.getPersonById(personId)
                ?: throw IllegalArgumentException("Person not found.")
            val cleanName = displayName?.trim()?.takeIf { it.isNotBlank() } ?: existing.displayName
            label = cleanName ?: "person"
            val mergedAliases = buildMergedAliases(cleanName, relationship, customAliases)

            val prevSnapshot = JSONObject().apply {
                put("person_id", existing.id)
                put("display_name", existing.displayName ?: JSONObject.NULL)
                put("relationship", existing.relationship ?: JSONObject.NULL)
                put("is_self", existing.isSelf)
                put("aliases_json", existing.aliasesJson)
                put("edit_revision", existing.editRevision)
            }

            dao.updatePerson(
                existing.copy(
                    displayName = cleanName,
                    relationship = relationship?.takeIf { it.isNotBlank() },
                    isSelf = isSelf || relationship.equals("me", ignoreCase = true),
                    aliasesJson = encodeAliases(mergedAliases),
                    editRevision = existing.editRevision + 1,
                    syncPending = true,
                    updatedAt = now
                )
            )

            dao.getMediaIdsForPerson(personId).forEach { rebuildFtsForMediaInTx(it) }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "rename",
                    payloadJson = prevSnapshot.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Updated $label", personId)
    }

    /**
     * One-tap family alias tagging for any face cluster across all photo albums.
     * Supports creating a new family member (e.g., displayName="Ananya" or "Didi" with
     * relationship="sister" & aliases=["didi", "sister", "behen", "दीदी"]) OR atomically linking
     * the cluster into an existing person while merging the new family alias into their search index
     * under a single undoable edit action.
     */
    suspend fun quickTagClusterWithFamilyAlias(
        pcId: String,
        pcPersonId: String,
        displayName: String,
        relationshipKey: String? = null,
        extraAliases: List<String> = emptyList(),
        isSelf: Boolean = false,
        mergeIntoExistingPersonId: Long? = null
    ): EditActionResult {
        val cleanName = displayName.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Please enter a name or family alias.")
        val inferredPreset = relationshipKey?.takeIf { it.isNotBlank() }
            ?.let { key -> RelationshipRules.PRESETS.firstOrNull { it.key.equals(key, ignoreCase = true) } }
            ?: RelationshipRules.inferPresetForAlias(cleanName)
            ?: extraAliases.firstNotNullOfOrNull { RelationshipRules.inferPresetForAlias(it) }
        val resolvedRelationship = relationshipKey?.takeIf { it.isNotBlank() } ?: inferredPreset?.key
        val resolvedIsSelf = isSelf || inferredPreset?.isSelf == true

        if (mergeIntoExistingPersonId != null) {
            val now = nowUtcIso()
            val editUuid = UUID.randomUUID().toString()
            var targetLabel = cleanName
            database.withTransaction {
                val target = dao.getPersonById(mergeIntoExistingPersonId)
                    ?: throw IllegalArgumentException("Target person not found.")
                targetLabel = target.displayName ?: cleanName
                val link = dao.getPcPersonLink(pcId, pcPersonId)
                val prevLinkState = link?.linkState ?: "unnamed"
                val prevLinkUuid = link?.personUuid
                val prevLinkRev = link?.linkRevision ?: 1
                val groupFaces = dao.getFacesForPcGroup(pcId, pcPersonId)

                val combinedAliases = buildList {
                    addAll(parseAliases(target.aliasesJson))
                    if (!cleanName.equals(target.displayName, ignoreCase = true)) {
                        add(cleanName)
                    }
                    addAll(extraAliases)
                }
                val finalRel = target.relationship ?: resolvedRelationship
                val finalDisplayName = target.displayName ?: cleanName
                val mergedAliases = buildMergedAliases(finalDisplayName, finalRel, combinedAliases)

                dao.updatePerson(
                    target.copy(
                        displayName = finalDisplayName,
                        relationship = finalRel,
                        isSelf = target.isSelf || resolvedIsSelf,
                        aliasesJson = encodeAliases(mergedAliases),
                        editRevision = target.editRevision + 1,
                        syncPending = true,
                        updatedAt = now
                    )
                )
                if (link != null) {
                    dao.upsertPcPersonLink(
                        link.copy(
                            personUuid = target.personUuid,
                            linkState = "confirmed",
                            linkRevision = prevLinkRev + 1,
                            updatedAt = now
                        )
                    )
                } else {
                    dao.upsertPcPersonLink(
                        PcPersonLinkEntity(
                            pcId = pcId,
                            pcPersonId = pcPersonId,
                            personUuid = target.personUuid,
                            linkState = "confirmed",
                            linkRevision = 2,
                            observationCount = groupFaces.size,
                            updatedAt = now
                        )
                    )
                }

                val prevFaces = JSONArray()
                val touchedMedia = mutableSetOf<Long>()
                for (f in groupFaces) {
                    if (!f.manualLock && f.reviewState != "rejected") {
                        prevFaces.put(
                            JSONObject().apply {
                                put("face_id", f.id)
                                put("person_id", f.personId ?: JSONObject.NULL)
                                put("review_state", f.reviewState)
                            }
                        )
                        touchedMedia.add(f.mediaId)
                    }
                }
                dao.assignUnlockedFacesForPcGroup(pcId, pcPersonId, target.id)
                ensureVideoAppearanceMomentsInTx(groupFaces, target.personUuid)
                touchedMedia.addAll(dao.getMediaIdsForPerson(target.id))
                touchedMedia.forEach { rebuildFtsForMediaInTx(it) }

                val mergeEventUuid = UUID.randomUUID().toString()
                val mergeSeq = nextEditSequenceInTx()
                dao.upsertPersonMergeEvent(
                    PersonMergeEventEntity(
                        mergeEventUuid = mergeEventUuid,
                        targetPersonUuid = target.personUuid,
                        absorbedPersonUuidsJson = "[]",
                        absorbedPcPersonIdsJson = JSONArray(listOf(pcPersonId)).toString(),
                        editSequence = mergeSeq,
                        reverted = false,
                        createdAt = now
                    )
                )

                val payload = JSONObject().apply {
                    put("pc_id", pcId)
                    put("pc_person_id", pcPersonId)
                    put("target_person_uuid", target.personUuid)
                    put("prev_link_state", prevLinkState)
                    put("prev_link_uuid", prevLinkUuid ?: JSONObject.NULL)
                    put("prev_link_rev", prevLinkRev)
                    put("merge_event_uuid", mergeEventUuid)
                    put("faces", prevFaces)
                    put("person_metadata_updated", true)
                    put("prev_person_display_name", target.displayName ?: JSONObject.NULL)
                    put("prev_person_relationship", target.relationship ?: JSONObject.NULL)
                    put("prev_person_is_self", target.isSelf)
                    put("prev_person_aliases_json", target.aliasesJson)
                }
                dao.insertEditLog(
                    PersonEditLogEntity(
                        editUuid = editUuid,
                        action = "link",
                        payloadJson = payload.toString(),
                        createdAt = now
                    )
                )
            }
            bumpLibraryRevision()
            return EditActionResult(editUuid, "Linked to $targetLabel", mergeIntoExistingPersonId)
        }

        return namePcPersonGroup(
            pcId = pcId,
            pcPersonId = pcPersonId,
            displayName = cleanName,
            relationship = resolvedRelationship,
            isSelf = resolvedIsSelf,
            customAliases = extraAliases
        )
    }

    /**
     * Appends one or more family aliases (e.g., "Didi", "Bhaiya", "Mummy") and inferred
     * multilingual synonyms to an existing person and immediately rebuilds FTS across all albums.
     */
    suspend fun addFamilyAliasToPerson(
        personId: Long,
        alias: String,
        relationshipKey: String? = null,
        extraAliases: List<String> = emptyList()
    ): EditActionResult {
        val cleanAlias = alias.trim().takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Please enter an alias.")
        val existing = dao.getPersonById(personId)
            ?: throw IllegalArgumentException("Person not found.")
        val inferred = relationshipKey?.takeIf { it.isNotBlank() }
            ?: RelationshipRules.inferPresetForAlias(cleanAlias)?.key
            ?: existing.relationship
        val mergedCustom = buildList {
            addAll(parseAliases(existing.aliasesJson))
            add(cleanAlias)
            addAll(extraAliases)
        }.distinctBy { it.lowercase(Locale.US) }

        val result = renameOrUpdatePerson(
            personId = personId,
            displayName = existing.displayName ?: cleanAlias,
            relationship = inferred,
            isSelf = existing.isSelf || inferred.equals("me", ignoreCase = true),
            customAliases = mergedCustom
        )
        return result.copy(message = "Tagged ${existing.displayName ?: cleanAlias} as $cleanAlias")
    }

    private suspend fun getFacesByIdsChunked(faceIds: List<Long>): List<FaceEntity> {
        if (faceIds.isEmpty()) return emptyList()
        if (faceIds.size <= SQLITE_IN_CHUNK_SIZE) return dao.getFacesByIds(faceIds)
        val out = ArrayList<FaceEntity>(faceIds.size)
        for (chunk in faceIds.chunked(SQLITE_IN_CHUNK_SIZE)) {
            out.addAll(dao.getFacesByIds(chunk))
        }
        return out
    }

    private suspend fun moveSpecificFacesChunked(
        faceIds: List<Long>,
        targetPcId: String?,
        targetPcPersonId: String?,
        targetPersonId: Long?,
        reviewState: String,
        manualLock: Boolean
    ) {
        if (faceIds.isEmpty()) return
        for (chunk in faceIds.chunked(SQLITE_IN_CHUNK_SIZE)) {
            dao.moveSpecificFaces(
                faceIds = chunk,
                targetPcId = targetPcId,
                targetPcPersonId = targetPcPersonId,
                targetPersonId = targetPersonId,
                reviewState = reviewState,
                manualLock = manualLock
            )
        }
    }

    /**
     * Merges an unnamed cluster (`source`) into another unnamed cluster (`target`), consolidating
     * all face crops across albums and updating cover samples. Fully undoable.
     */
    suspend fun mergeUnnamedClusters(
        targetPcId: String,
        targetPcPersonId: String,
        sourcePcId: String,
        sourcePcPersonId: String
    ): EditActionResult {
        if (targetPcId == sourcePcId && targetPcPersonId == sourcePcPersonId) {
            return EditActionResult("", "Same group selected")
        }
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var mergedCount = 0

        database.withTransaction {
            val sourceFaces = dao.getFacesForPcGroup(sourcePcId, sourcePcPersonId)
                .filter { it.reviewState != "rejected" }
            val sourceLink = dao.getPcPersonLink(sourcePcId, sourcePcPersonId)
            val targetLink = dao.getPcPersonLink(targetPcId, targetPcPersonId)

            val movedFaceIds = JSONArray()
            val prevFacesArr = JSONArray()
            sourceFaces.forEach { f ->
                movedFaceIds.put(f.id)
                prevFacesArr.put(
                    JSONObject().apply {
                        put("face_id", f.id)
                        put("person_id", f.personId ?: JSONObject.NULL)
                        put("review_state", f.reviewState)
                        put("manual_lock", f.manualLock)
                        put("suggested_person_uuid", f.suggestedPersonUuid ?: JSONObject.NULL)
                    }
                )
            }
            mergedCount = sourceFaces.size

            dao.reassignClusterFaces(
                sourcePcId = sourcePcId,
                sourcePcPersonId = sourcePcPersonId,
                targetPcId = targetPcId,
                targetPcPersonId = targetPcPersonId
            )

            val allTargetFaces = dao.getFacesForPcGroup(targetPcId, targetPcPersonId)
                .filter { it.reviewState != "rejected" }
            val refreshedSamples = buildClusterSamplesJsonInTx(allTargetFaces)

            if (targetLink != null) {
                dao.upsertPcPersonLink(
                    targetLink.copy(
                        observationCount = allTargetFaces.size,
                        sampleObservationsJson = refreshedSamples,
                        linkRevision = targetLink.linkRevision + 1,
                        updatedAt = now
                    )
                )
            } else {
                dao.upsertPcPersonLink(
                    PcPersonLinkEntity(
                        pcId = targetPcId,
                        pcPersonId = targetPcPersonId,
                        personUuid = null,
                        linkState = "unnamed",
                        linkRevision = 1,
                        observationCount = allTargetFaces.size,
                        sampleObservationsJson = refreshedSamples,
                        updatedAt = now
                    )
                )
            }

            if (sourceLink != null) {
                dao.upsertPcPersonLink(
                    sourceLink.copy(
                        linkState = "merged",
                        linkRevision = sourceLink.linkRevision + 1,
                        updatedAt = now
                    )
                )
            }

            val payload = JSONObject().apply {
                put("target_pc_id", targetPcId)
                put("target_pc_person_id", targetPcPersonId)
                put("source_pc_id", sourcePcId)
                put("source_pc_person_id", sourcePcPersonId)
                put("source_prev_state", sourceLink?.linkState ?: "unnamed")
                put("source_prev_count", sourceLink?.observationCount ?: mergedCount)
                put("source_prev_samples", sourceLink?.sampleObservationsJson ?: "[]")
                put("target_prev_count", targetLink?.observationCount ?: 0)
                put("target_prev_samples", targetLink?.sampleObservationsJson ?: "[]")
                put("moved_face_ids", movedFaceIds)
                put("prev_faces", prevFacesArr)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "merge_clusters",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Merged $mergedCount ${if (mergedCount == 1) "face" else "faces"} into group")
    }

    /**
     * Splits selected outlier faces out of an unnamed cluster into a fresh local cluster so users
     * can separate mixed detections before naming. Fully undoable.
     */
    suspend fun splitFacesFromCluster(
        pcId: String,
        pcPersonId: String,
        faceIdsToSplit: List<Long>
    ): EditActionResult {
        val uniqueIds = faceIdsToSplit.distinct()
        if (uniqueIds.isEmpty()) return EditActionResult("", "Select at least one face to split")
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        val newClusterId = "local_split_${UUID.randomUUID().toString().take(8)}"
        var actualSplitCount = 0

        database.withTransaction {
            val origLink = dao.getPcPersonLink(pcId, pcPersonId)
            val targetFaces = getFacesByIdsChunked(uniqueIds)
                .filter { it.pcId == pcId && it.pcPersonId == pcPersonId }
            if (targetFaces.isEmpty()) return@withTransaction

            val ids = targetFaces.map { it.id }
            actualSplitCount = ids.size
            val prevFacesArr = JSONArray()
            targetFaces.forEach { f ->
                prevFacesArr.put(
                    JSONObject().apply {
                        put("face_id", f.id)
                        put("person_id", f.personId ?: JSONObject.NULL)
                        put("review_state", f.reviewState)
                        put("manual_lock", f.manualLock)
                        put("suggested_person_uuid", f.suggestedPersonUuid ?: JSONObject.NULL)
                    }
                )
            }
            moveSpecificFacesChunked(
                faceIds = ids,
                targetPcId = LOCAL_CLUSTER_SOURCE_ID,
                targetPcPersonId = newClusterId,
                targetPersonId = null,
                reviewState = "pc_auto",
                manualLock = false
            )

            // Create new unnamed cluster link
            val newClusterFaces = dao.getFacesForPcGroup(LOCAL_CLUSTER_SOURCE_ID, newClusterId)
                .filter { it.reviewState != "rejected" }
            dao.upsertPcPersonLink(
                PcPersonLinkEntity(
                    pcId = LOCAL_CLUSTER_SOURCE_ID,
                    pcPersonId = newClusterId,
                    personUuid = null,
                    linkState = "unnamed",
                    linkRevision = 1,
                    observationCount = newClusterFaces.size,
                    sampleObservationsJson = buildClusterSamplesJsonInTx(newClusterFaces),
                    updatedAt = now
                )
            )

            // Refresh original cluster link (or hide if emptied)
            val remaining = dao.getFacesForPcGroup(pcId, pcPersonId)
                .filter { it.reviewState != "rejected" }
            if (origLink != null) {
                if (remaining.isEmpty()) {
                    dao.upsertPcPersonLink(
                        origLink.copy(
                            linkState = "hidden",
                            observationCount = 0,
                            sampleObservationsJson = "[]",
                            linkRevision = origLink.linkRevision + 1,
                            updatedAt = now
                        )
                    )
                } else {
                    dao.upsertPcPersonLink(
                        origLink.copy(
                            observationCount = remaining.size,
                            sampleObservationsJson = buildClusterSamplesJsonInTx(remaining),
                            linkRevision = origLink.linkRevision + 1,
                            updatedAt = now
                        )
                    )
                }
            }

            val rejection = PersonRejectionEntity.canonical(
                clusterRejectionId(pcId, pcPersonId),
                clusterRejectionId(LOCAL_CLUSTER_SOURCE_ID, newClusterId),
                now
            )
            dao.insertPersonRejection(rejection)

            val payload = JSONObject().apply {
                put("orig_pc_id", pcId)
                put("orig_pc_person_id", pcPersonId)
                put("new_pc_id", LOCAL_CLUSTER_SOURCE_ID)
                put("new_pc_person_id", newClusterId)
                put("orig_prev_state", origLink?.linkState ?: "unnamed")
                put("orig_prev_count", origLink?.observationCount ?: 0)
                put("orig_prev_samples", origLink?.sampleObservationsJson ?: "[]")
                put("rejection_a", rejection.personAUuid)
                put("rejection_b", rejection.personBUuid)
                put("moved_face_ids", JSONArray(ids))
                put("prev_faces", prevFacesArr)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "split_cluster_faces",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        if (actualSplitCount == 0) return EditActionResult("", "No matching faces found to split")
        bumpLibraryRevision()
        return EditActionResult(
            editUuid,
            "Split $actualSplitCount ${if (actualSplitCount == 1) "face" else "faces"} into a new group"
        )
    }

    /**
     * Splits selected wrongly grouped faces off a named person into either a new named family member
     * or an unnamed cluster for later tagging. Rebuilds FTS across affected albums immediately.
     */
    suspend fun splitFacesFromPerson(
        personId: Long,
        faceIdsToSplit: List<Long>,
        newPersonName: String? = null,
        newRelationship: String? = null,
        newAliases: List<String> = emptyList()
    ): EditActionResult {
        val uniqueIds = faceIdsToSplit.distinct()
        if (uniqueIds.isEmpty()) return EditActionResult("", "Select at least one face to split")
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        val newClusterId = "local_split_${UUID.randomUUID().toString().take(8)}"
        var createdPersonId: Long? = null
        var actualSplitCount = 0
        var resultMessage = "Split ${uniqueIds.size} ${if (uniqueIds.size == 1) "face" else "faces"} into a new group"

        database.withTransaction {
            val sourcePerson = dao.getPersonById(personId)
                ?: throw IllegalArgumentException("Person not found.")
            val selectedFaces = getFacesByIdsChunked(uniqueIds).filter { it.personId == personId }
            if (selectedFaces.isEmpty()) return@withTransaction
            actualSplitCount = selectedFaces.size

            val prevFacesArr = JSONArray()
            val touchedMedia = mutableSetOf<Long>()
            for (f in selectedFaces) {
                prevFacesArr.put(
                    JSONObject().apply {
                        put("face_id", f.id)
                        put("pc_id", f.pcId ?: JSONObject.NULL)
                        put("pc_person_id", f.pcPersonId ?: JSONObject.NULL)
                        put("person_id", f.personId ?: JSONObject.NULL)
                        put("review_state", f.reviewState)
                        put("manual_lock", f.manualLock)
                    }
                )
                touchedMedia.add(f.mediaId)
            }

            val cleanNewName = newPersonName?.trim()?.takeIf { it.isNotBlank() }
            var createdPersonUuid: String? = null
            if (cleanNewName != null) {
                val inferredRel = newRelationship?.takeIf { it.isNotBlank() }
                    ?: RelationshipRules.inferPresetForAlias(cleanNewName)?.key
                val mergedAliases = buildMergedAliases(cleanNewName, inferredRel, newAliases)
                val newUuid = UUID.randomUUID().toString()
                val coverFace = selectedFaces.maxByOrNull { it.qualityScore }?.id
                createdPersonId = dao.insertPerson(
                    PersonEntity(
                        personUuid = newUuid,
                        editRevision = 1,
                        displayName = cleanNewName,
                        relationship = inferredRel,
                        isSelf = inferredRel.equals("me", ignoreCase = true),
                        aliasesJson = encodeAliases(mergedAliases),
                        coverFaceId = coverFace,
                        isIgnored = false,
                        syncPending = true,
                        updatedAt = now
                    )
                )
                createdPersonUuid = newUuid
                moveSpecificFacesChunked(
                    faceIds = selectedFaces.map { it.id },
                    targetPcId = LOCAL_CLUSTER_SOURCE_ID,
                    targetPcPersonId = newClusterId,
                    targetPersonId = createdPersonId,
                    reviewState = "confirmed",
                    manualLock = true
                )
                resultMessage = "Moved ${selectedFaces.size} ${if (selectedFaces.size == 1) "face" else "faces"} to $cleanNewName"
            } else {
                moveSpecificFacesChunked(
                    faceIds = selectedFaces.map { it.id },
                    targetPcId = LOCAL_CLUSTER_SOURCE_ID,
                    targetPcPersonId = newClusterId,
                    targetPersonId = null,
                    reviewState = "pc_auto",
                    manualLock = true
                )
                val movedFaces = dao.getFacesForPcGroup(LOCAL_CLUSTER_SOURCE_ID, newClusterId)
                dao.upsertPcPersonLink(
                    PcPersonLinkEntity(
                        pcId = LOCAL_CLUSTER_SOURCE_ID,
                        pcPersonId = newClusterId,
                        personUuid = null,
                        linkState = "unnamed",
                        linkRevision = 1,
                        observationCount = movedFaces.size,
                        sampleObservationsJson = buildClusterSamplesJsonInTx(movedFaces),
                        updatedAt = now
                    )
                )
                resultMessage = "Split $actualSplitCount ${if (actualSplitCount == 1) "face" else "faces"} into a new group"
            }

            val otherRejectionId = createdPersonUuid
                ?: clusterRejectionId(LOCAL_CLUSTER_SOURCE_ID, newClusterId)
            val rejection = PersonRejectionEntity.canonical(sourcePerson.personUuid, otherRejectionId, now)
            dao.insertPersonRejection(rejection)

            // Update source person cover face if it was split out
            if (sourcePerson.coverFaceId in uniqueIds) {
                val nextCover = dao.getFacesForPerson(personId).maxByOrNull { it.qualityScore }?.id
                dao.updatePerson(
                    sourcePerson.copy(
                        coverFaceId = nextCover,
                        editRevision = sourcePerson.editRevision + 1,
                        syncPending = true,
                        updatedAt = now
                    )
                )
            } else {
                dao.updatePerson(
                    sourcePerson.copy(
                        editRevision = sourcePerson.editRevision + 1,
                        syncPending = true,
                        updatedAt = now
                    )
                )
            }

            touchedMedia.forEach { rebuildFtsForMediaInTx(it) }

            val payload = JSONObject().apply {
                put("source_person_id", personId)
                put("source_prev_cover_face_id", sourcePerson.coverFaceId ?: JSONObject.NULL)
                put("created_person_id", createdPersonId ?: JSONObject.NULL)
                put("new_pc_id", LOCAL_CLUSTER_SOURCE_ID)
                put("new_pc_person_id", newClusterId)
                put("rejection_a", rejection.personAUuid)
                put("rejection_b", rejection.personBUuid)
                put("faces", prevFacesArr)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "split_person_faces",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        if (actualSplitCount == 0) return EditActionResult("", "No matching faces found to split")
        bumpLibraryRevision()
        return EditActionResult(editUuid, resultMessage, createdPersonId ?: personId)
    }

    /**
     * Dismisses a suggested merge between two clusters or between an unnamed cluster and a named
     * person so it won't be suggested again.
     */
    suspend fun rejectClusterMergeSuggestion(
        sourcePcId: String,
        sourcePcPersonId: String,
        targetPcId: String?,
        targetPcPersonId: String?,
        targetPersonId: Long?
    ): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        database.withTransaction {
            val leftId = clusterRejectionId(sourcePcId, sourcePcPersonId)
            val rightId = if (targetPersonId != null) {
                dao.getPersonById(targetPersonId)?.personUuid ?: return@withTransaction
            } else if (targetPcId != null && targetPcPersonId != null) {
                clusterRejectionId(targetPcId, targetPcPersonId)
            } else {
                return@withTransaction
            }
            if (leftId == rightId) return@withTransaction
            val rejection = PersonRejectionEntity.canonical(leftId, rightId, now)
            dao.insertPersonRejection(rejection)
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "reject_pair",
                    payloadJson = JSONObject().apply {
                        put("person_a_uuid", rejection.personAUuid)
                        put("person_b_uuid", rejection.personBUuid)
                    }.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Marked as different people")
    }

    private suspend fun buildClusterSamplesJsonInTx(faces: List<FaceEntity>): String {
        if (faces.isEmpty()) return "[]"
        val topFaces = faces.sortedByDescending { it.qualityScore }.take(4)
        val mediaById = dao.getMediaItemsByIds(topFaces.map { it.mediaId }.distinct()).associateBy { it.id }
        val copiesByMedia = dao.getActiveCopiesForMediaIds(topFaces.map { it.mediaId }.distinct()).groupBy { it.mediaId }
        val arr = JSONArray()
        for (f in topFaces) {
            val hash = mediaById[f.mediaId]?.fileHash.orEmpty()
            val uri = copiesByMedia[f.mediaId]?.firstOrNull()?.mobileUri ?: continue
            val bboxArr = runCatching { JSONArray(f.bboxNormJson) }.getOrNull() ?: continue
            arr.put(
                JSONObject().apply {
                    put("file_hash", hash)
                    put("mobile_uri", uri)
                    put("bbox", bboxArr)
                    put("start_sec", f.startSec)
                }
            )
        }
        return arr.toString()
    }

    suspend fun mergePeople(targetPersonId: Long, sourcePersonIds: List<Long>): EditActionResult {
        val distinctSources = sourcePersonIds.distinct().filter { it != targetPersonId }
        if (distinctSources.isEmpty()) {
            return EditActionResult("", "Nothing to merge", targetPersonId)
        }
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var targetLabel = "person"

        database.withTransaction {
            val target = dao.getPersonById(targetPersonId)
                ?: throw IllegalArgumentException("Target person not found.")
            targetLabel = target.displayName ?: "person"

            val mergedAliases = parseAliases(target.aliasesJson).toMutableList()
            val sourcesSnapshot = JSONArray()
            val redirectedFacesSnapshot = JSONArray()
            val redirectedLinksSnapshot = JSONArray()
            val absorbedPersonUuids = linkedSetOf<String>()
            val absorbedPcPersonIds = linkedSetOf<String>()
            val touchedMediaIds = mutableSetOf<Long>()

            for (srcId in distinctSources) {
                val src = dao.getPersonById(srcId) ?: continue
                absorbedPersonUuids.add(src.personUuid)
                src.displayName?.takeIf { it.isNotBlank() }?.let { mergedAliases.add(it) }
                mergedAliases.addAll(parseAliases(src.aliasesJson))

                sourcesSnapshot.put(
                    JSONObject().apply {
                        put("id", src.id)
                        put("person_uuid", src.personUuid)
                        put("edit_revision", src.editRevision)
                        put("display_name", src.displayName ?: JSONObject.NULL)
                        put("relationship", src.relationship ?: JSONObject.NULL)
                        put("is_self", src.isSelf)
                        put("aliases_json", src.aliasesJson)
                        put("cover_face_id", src.coverFaceId ?: JSONObject.NULL)
                        put("is_ignored", src.isIgnored)
                        put("updated_at", src.updatedAt)
                    }
                )

                val srcFaces = dao.getFacesForPerson(src.id)
                for (f in srcFaces) {
                    f.pcPersonId?.takeIf { it.isNotBlank() }?.let { absorbedPcPersonIds.add(it) }
                    redirectedFacesSnapshot.put(
                        JSONObject().apply {
                            put("face_id", f.id)
                            put("prev_person_id", src.id)
                        }
                    )
                    touchedMediaIds.add(f.mediaId)
                }
                dao.reassignAllFacesFromPerson(src.id, target.id)

                val srcLinks = dao.getPcLinksForPersonUuid(src.personUuid)
                for (lnk in srcLinks) {
                    absorbedPcPersonIds.add(lnk.pcPersonId)
                    redirectedLinksSnapshot.put(
                        JSONObject().apply {
                            put("pc_id", lnk.pcId)
                            put("pc_person_id", lnk.pcPersonId)
                            put("prev_person_uuid", src.personUuid)
                        }
                    )
                }
                val redirectedMomentsSnapshot = JSONArray()
                for (momentId in dao.getVideoMomentIdsForActor(src.personUuid)) {
                    redirectedMomentsSnapshot.put(
                        JSONObject().apply {
                            put("moment_id", momentId)
                            put("prev_actor_uuid", src.personUuid)
                        }
                    )
                }
                if (redirectedMomentsSnapshot.length() > 0) {
                    dao.redirectVideoMomentActors(src.personUuid, target.personUuid)
                }
                sourcesSnapshot.getJSONObject(sourcesSnapshot.length() - 1)
                    .put("redirected_moments", redirectedMomentsSnapshot)

                dao.redirectPcPersonLinks(src.personUuid, target.personUuid, now)
                dao.updatePerson(
                    src.copy(
                        mergedIntoUuid = target.personUuid,
                        editRevision = src.editRevision + 1,
                        syncPending = true,
                        updatedAt = now
                    )
                )
            }

            dao.updatePerson(
                target.copy(
                    aliasesJson = encodeAliases(mergedAliases.distinctBy { it.lowercase(Locale.US) }),
                    editRevision = target.editRevision + 1,
                    syncPending = true,
                    updatedAt = now
                )
            )
            touchedMediaIds.addAll(dao.getMediaIdsForPerson(target.id))
            touchedMediaIds.forEach { rebuildFtsForMediaInTx(it) }

            val mergeEventUuid = UUID.randomUUID().toString()
            val mergeSeq = nextEditSequenceInTx()
            dao.upsertPersonMergeEvent(
                PersonMergeEventEntity(
                    mergeEventUuid = mergeEventUuid,
                    targetPersonUuid = target.personUuid,
                    absorbedPersonUuidsJson = JSONArray(absorbedPersonUuids.toList()).toString(),
                    absorbedPcPersonIdsJson = JSONArray(absorbedPcPersonIds.toList()).toString(),
                    editSequence = mergeSeq,
                    reverted = false,
                    createdAt = now
                )
            )

            val payload = JSONObject().apply {
                put("target_person_id", target.id)
                put("target_prev_aliases", target.aliasesJson)
                put("target_prev_rev", target.editRevision)
                put("merge_event_uuid", mergeEventUuid)
                put("sources", sourcesSnapshot)
                put("faces", redirectedFacesSnapshot)
                put("links", redirectedLinksSnapshot)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "merge",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Merged into $targetLabel", targetPersonId)
    }

    suspend fun markDifferentPeople(personAId: Long, personBId: Long): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        database.withTransaction {
            val a = dao.getPersonById(personAId) ?: throw IllegalArgumentException("Person A not found.")
            val b = dao.getPersonById(personBId) ?: throw IllegalArgumentException("Person B not found.")
            val rejection = PersonRejectionEntity.canonical(a.personUuid, b.personUuid, now)
            dao.insertPersonRejection(rejection)
            dao.updatePerson(a.copy(syncPending = true, updatedAt = now))
            dao.updatePerson(b.copy(syncPending = true, updatedAt = now))
            val payload = JSONObject().apply {
                put("person_a_uuid", rejection.personAUuid)
                put("person_b_uuid", rejection.personBUuid)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "reject_pair",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Marked as different people")
    }

    suspend fun hidePerson(personId: Long, ignored: Boolean): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var label = "person"
        database.withTransaction {
            val existing = dao.getPersonById(personId) ?: return@withTransaction
            label = existing.displayName ?: "person"
            dao.updatePerson(
                existing.copy(
                    isIgnored = ignored,
                    editRevision = existing.editRevision + 1,
                    syncPending = true,
                    updatedAt = now
                )
            )
            dao.getMediaIdsForPerson(personId).forEach { rebuildFtsForMediaInTx(it) }
            val payload = JSONObject().apply {
                put("person_id", personId)
                put("prev_ignored", existing.isIgnored)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "hide",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        val msg = if (ignored) "Hidden $label" else "Restored $label"
        return EditActionResult(editUuid, msg, personId)
    }

    suspend fun assignFaceToNewPerson(
        faceId: Long,
        displayName: String,
        relationship: String? = null,
        isSelf: Boolean = false,
        customAliases: List<String> = emptyList()
    ): EditActionResult {
        val cleanName = displayName.trim()
        require(cleanName.isNotEmpty()) { "Name cannot be blank" }
        val now = nowUtcIso()
        val aliases = buildMergedAliases(cleanName, relationship, customAliases)
        val newPersonId = database.withTransaction {
            if (isSelf) {
                dao.getAllPeople().filter { it.isSelf }.forEach { existingSelf ->
                    dao.updatePerson(existingSelf.copy(isSelf = false, syncPending = true, updatedAt = now))
                }
            }
            val personUuid = UUID.randomUUID().toString()
            dao.insertPerson(
                PersonEntity(
                    personUuid = personUuid,
                    displayName = cleanName,
                    relationship = relationship?.trim()?.ifBlank { null },
                    isSelf = isSelf,
                    aliasesJson = encodeAliases(aliases),
                    coverFaceId = faceId,
                    syncPending = true,
                    updatedAt = now
                )
            )
        }
        return reassignFace(faceId, newPersonId)
    }

    suspend fun reassignFace(faceId: Long, targetPersonId: Long?): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var message = "Updated face"
        database.withTransaction {
            val face = dao.getFaceById(faceId) ?: return@withTransaction
            val media = dao.getMediaItemById(face.mediaId) ?: return@withTransaction
            val prevPerson = face.personId?.let { dao.getPersonById(it) }
            val targetPerson = targetPersonId?.let { dao.getPersonById(it) }
            val corrUuid = face.decisionId?.takeIf { it.isNotBlank() } ?: "ref_${face.faceUuid}"
            val existingCorr = dao.getFaceCorrectionByUuid(corrUuid)
            val baseRev = maxOf(face.decisionRevision, existingCorr?.editRevision ?: 0, if (face.personId != null) 1 else 0)
            val nextDecRev = baseRev + 1
            val seq = nextEditSequenceInTx()

            val prevPayload = JSONObject().apply {
                put("face_id", face.id)
                put("prev_person_id", face.personId ?: JSONObject.NULL)
                put("prev_manual_lock", face.manualLock)
                put("prev_review_state", face.reviewState)
                put("prev_suggested_uuid", face.suggestedPersonUuid ?: JSONObject.NULL)
                put("correction_uuid", corrUuid)
            }

            dao.updateFace(
                face.copy(
                    personId = targetPerson?.id,
                    manualLock = true,
                    reviewState = if (targetPerson != null) "confirmed" else "rejected",
                    suggestedPersonUuid = null,
                    identityBasis = "decision",
                    decisionId = corrUuid,
                    decisionRevision = nextDecRev
                )
            )
            if (targetPerson != null) {
                dao.updatePerson(targetPerson.copy(syncPending = true, updatedAt = now))
                message = "Assigned to ${targetPerson.displayName ?: "person"}"
            } else {
                message = "Removed face match"
            }

            dao.upsertFaceCorrection(
                FaceCorrectionEntity(
                    correctionUuid = corrUuid,
                    fileHash = media.fileHash,
                    segmentTimeSec = face.startSec,
                    bboxNormJson = face.bboxNormJson,
                    personUuid = targetPerson?.personUuid ?: prevPerson?.personUuid,
                    pcPersonId = face.pcPersonId,
                    observationId = face.observationId,
                    action = when {
                        targetPerson == null -> "reject"
                        prevPerson != null && prevPerson.id != targetPerson.id -> "reassign"
                        else -> "assign"
                    },
                    status = "applied",
                    editRevision = nextDecRev,
                    updatedAt = now,
                    editSequence = seq
                )
            )

            // Moving a face away from a previously assigned person signals the PC to rebuild clean
            // centroids and re-check unlocked faces in that mixed cluster.
            if (prevPerson != null && prevPerson.id != targetPerson?.id) {
                dao.updatePerson(prevPerson.copy(syncPending = true, updatedAt = now))
                if (targetPerson != null) {
                    val canonicalRej = PersonRejectionEntity.canonical(
                        prevPerson.personUuid,
                        targetPerson.personUuid,
                        now
                    )
                    val alreadyRejected = dao.getAllPersonRejections().any {
                        it.personAUuid == canonicalRej.personAUuid && it.personBUuid == canonicalRej.personBUuid
                    }
                    if (!alreadyRejected) {
                        dao.insertPersonRejection(canonicalRej)
                        prevPayload.put("added_rejection_a", canonicalRej.personAUuid)
                        prevPayload.put("added_rejection_b", canonicalRej.personBUuid)
                    }
                }
                val splitEventUuid = UUID.randomUUID().toString()
                val movedArr = JSONArray().put(
                    JSONObject().apply {
                        put("file_hash", media.fileHash)
                        put("segment_time_sec", face.startSec)
                        put("bbox_norm", runCatching { JSONArray(face.bboxNormJson) }.getOrElse { JSONArray() })
                    }
                )
                dao.upsertPersonSplitEvent(
                    PersonSplitEventEntity(
                        splitEventUuid = splitEventUuid,
                        sourcePersonUuid = prevPerson.personUuid,
                        sourcePcPersonId = face.pcPersonId,
                        newPersonUuid = targetPerson?.personUuid,
                        movedFacesJson = movedArr.toString(),
                        recheckUnlockedFaces = true,
                        editSequence = seq + 1L,
                        reverted = false,
                        createdAt = now
                    )
                )
                prevPayload.put("split_event_uuid", splitEventUuid)
            }

            // Keep video person_appearance moments aligned when reassigning or removing a face in a video.
            if (media.mediaType == "video") {
                val moments = dao.getMomentsForMedia(media.id)
                val faceStart = face.startSec
                val faceEnd = face.endSec
                val updatedMomentsArr = JSONArray()
                var matchedAppearance = false
                if (prevPerson != null) {
                    for (m in moments) {
                        if (m.momentType == "person_appearance" &&
                            m.actorPersonUuid == prevPerson.personUuid &&
                            kotlin.math.abs(m.startSec - faceStart) <= 1.5
                        ) {
                            updatedMomentsArr.put(
                                JSONObject().apply {
                                    put("moment_id", m.id)
                                    put("prev_actor_uuid", m.actorPersonUuid)
                                }
                            )
                            dao.updateVideoMomentActor(m.id, targetPerson?.personUuid)
                            matchedAppearance = true
                        }
                    }
                }
                if (updatedMomentsArr.length() > 0) {
                    prevPayload.put("updated_moments", updatedMomentsArr)
                }
                if (!matchedAppearance && targetPerson != null) {
                    val alreadyHasTarget = moments.any { m ->
                        m.momentType == "person_appearance" &&
                            m.actorPersonUuid == targetPerson.personUuid &&
                            kotlin.math.abs(m.startSec - faceStart) <= 1.5
                    }
                    if (!alreadyHasTarget) {
                        val insertedMomentId = dao.insertVideoMoment(
                            VideoMomentEntity(
                                mediaId = media.id,
                                momentType = "person_appearance",
                                startSec = faceStart.coerceAtLeast(0.0),
                                endSec = kotlin.math.max(faceEnd, faceStart + 1.0),
                                actorPersonUuid = targetPerson.personUuid,
                                actorConfidence = face.confidence,
                                source = "manual"
                            )
                        )
                        prevPayload.put("inserted_moment_id", insertedMomentId)
                    }
                }
            }

            rebuildFtsForMediaInTx(face.mediaId)
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "reassign",
                    payloadJson = prevPayload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, message, targetPersonId)
    }

    suspend fun reviewUncertainFace(faceId: Long, approve: Boolean): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        var message = if (approve) "Confirmed match" else "Rejected match"
        database.withTransaction {
            val face = dao.getFaceById(faceId) ?: return@withTransaction
            val media = dao.getMediaItemById(face.mediaId) ?: return@withTransaction
            val suggestedPerson = face.suggestedPersonUuid?.let { dao.getPersonByUuid(it) }
                ?: face.personId?.let { dao.getPersonById(it) }
            val corrUuid = face.decisionId?.takeIf { it.isNotBlank() } ?: "ref_${face.faceUuid}"
            val existingCorr = dao.getFaceCorrectionByUuid(corrUuid)
            val baseRev = maxOf(face.decisionRevision, existingCorr?.editRevision ?: 0, if (face.personId != null) 1 else 0)
            val nextDecRev = baseRev + 1
            val seq = nextEditSequenceInTx()

            val prevPayload = JSONObject().apply {
                put("face_id", face.id)
                put("prev_person_id", face.personId ?: JSONObject.NULL)
                put("prev_manual_lock", face.manualLock)
                put("prev_review_state", face.reviewState)
                put("prev_suggested_uuid", face.suggestedPersonUuid ?: JSONObject.NULL)
                put("correction_uuid", corrUuid)
            }

            if (approve && suggestedPerson != null) {
                dao.updateFace(
                    face.copy(
                        personId = suggestedPerson.id,
                        manualLock = true,
                        reviewState = "confirmed",
                        suggestedPersonUuid = null,
                        identityBasis = "decision",
                        decisionId = corrUuid,
                        decisionRevision = nextDecRev
                    )
                )
                dao.updatePerson(suggestedPerson.copy(syncPending = true, updatedAt = now))
                dao.upsertFaceCorrection(
                    FaceCorrectionEntity(
                        correctionUuid = corrUuid,
                        fileHash = media.fileHash,
                        segmentTimeSec = face.startSec,
                        bboxNormJson = face.bboxNormJson,
                        personUuid = suggestedPerson.personUuid,
                        pcPersonId = face.pcPersonId,
                        observationId = face.observationId,
                        action = "assign",
                        status = "applied",
                        editRevision = nextDecRev,
                        updatedAt = now,
                        editSequence = seq
                    )
                )
                message = "Confirmed ${suggestedPerson.displayName ?: "person"}"
            } else {
                dao.updateFace(
                    face.copy(
                        personId = null,
                        manualLock = true,
                        reviewState = "rejected",
                        suggestedPersonUuid = null,
                        identityBasis = "decision",
                        decisionId = corrUuid,
                        decisionRevision = nextDecRev
                    )
                )
                dao.upsertFaceCorrection(
                    FaceCorrectionEntity(
                        correctionUuid = corrUuid,
                        fileHash = media.fileHash,
                        segmentTimeSec = face.startSec,
                        bboxNormJson = face.bboxNormJson,
                        personUuid = suggestedPerson?.personUuid,
                        pcPersonId = face.pcPersonId,
                        observationId = face.observationId,
                        action = "reject",
                        status = "applied",
                        editRevision = nextDecRev,
                        updatedAt = now,
                        editSequence = seq
                    )
                )
                message = "Rejected match"
            }

            // Keep parent unnamed cluster in sync if this uncertain face belonged to one
            val parentPcId = face.pcId
            val parentPcPersonId = face.pcPersonId
            if (!parentPcId.isNullOrBlank() && !parentPcPersonId.isNullOrBlank()) {
                val parentLink = dao.getPcPersonLink(parentPcId, parentPcPersonId)
                if (parentLink != null && parentLink.linkState == "unnamed") {
                    prevPayload.put("prev_link_pc_id", parentPcId)
                    prevPayload.put("prev_link_pc_person_id", parentPcPersonId)
                    prevPayload.put("prev_link_state", parentLink.linkState)
                    prevPayload.put("prev_link_count", parentLink.observationCount)
                    prevPayload.put("prev_link_samples", parentLink.sampleObservationsJson)
                    prevPayload.put("prev_link_rev", parentLink.linkRevision)

                    val remainingUnassigned = dao.getFacesForPcGroup(parentPcId, parentPcPersonId)
                        .filter { it.reviewState != "rejected" && it.personId == null }
                    if (remainingUnassigned.isEmpty()) {
                        dao.upsertPcPersonLink(
                            parentLink.copy(
                                linkState = "hidden",
                                observationCount = 0,
                                sampleObservationsJson = "[]",
                                linkRevision = parentLink.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    } else {
                        dao.upsertPcPersonLink(
                            parentLink.copy(
                                observationCount = remainingUnassigned.size,
                                sampleObservationsJson = buildClusterSamplesJsonInTx(remainingUnassigned),
                                linkRevision = parentLink.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    }
                }
            }

            rebuildFtsForMediaInTx(face.mediaId)
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "review_face",
                    payloadJson = prevPayload.toString(),
                    createdAt = now
                )
            )
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, message)
    }

    suspend fun undoEdit(editUuid: String): Boolean {
        if (editUuid.isBlank()) return false
        val now = nowUtcIso()
        var reverted = false
        database.withTransaction {
            val log = dao.getEditLog(editUuid) ?: return@withTransaction
            if (log.revertedAt != null) return@withTransaction
            val p = JSONObject(log.payloadJson)
            val touchedMedia = mutableSetOf<Long>()

            when (log.action) {
                "name" -> {
                    val createdId = p.optLong("created_person_id", -1L)
                    val pcId = p.optString("pc_id")
                    val pcPersonId = p.optString("pc_person_id")
                    val facesArr = p.optJSONArray("faces") ?: JSONArray()
                    for (i in 0 until facesArr.length()) {
                        val fo = facesArr.getJSONObject(i)
                        val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                        val prevPid = if (fo.isNull("person_id")) null else fo.getLong("person_id")
                        dao.updateFace(f.copy(personId = prevPid, reviewState = fo.optString("review_state", "pc_auto")))
                        touchedMedia.add(f.mediaId)
                    }
                    dao.getPcPersonLink(pcId, pcPersonId)?.let { link ->
                        dao.upsertPcPersonLink(
                            link.copy(
                                linkState = p.optString("prev_link_state", "unnamed"),
                                personUuid = if (p.isNull("prev_link_uuid")) null else p.optString("prev_link_uuid"),
                                linkRevision = p.optInt("prev_link_rev", 1),
                                updatedAt = now
                            )
                        )
                    }
                    if (createdId > 0L) {
                        touchedMedia.addAll(dao.getMediaIdsForPerson(createdId))
                        val created = dao.getPersonById(createdId)
                        if (created != null) {
                            dao.updatePerson(
                                created.copy(
                                    deleted = true,
                                    editRevision = created.editRevision + 1,
                                    syncPending = true,
                                    updatedAt = now
                                )
                            )
                        }
                    }
                    reverted = true
                }

                "link" -> {
                    val pcId = p.optString("pc_id")
                    val pcPersonId = p.optString("pc_person_id")
                    val targetPersonUuid = p.optString("target_person_uuid", "").takeIf { it.isNotBlank() }
                    val facesArr = p.optJSONArray("faces") ?: JSONArray()
                    for (i in 0 until facesArr.length()) {
                        val fo = facesArr.getJSONObject(i)
                        val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                        val prevPid = if (fo.isNull("person_id")) null else fo.getLong("person_id")
                        val corrUuid = f.decisionId?.takeIf { it.isNotBlank() } ?: "ref_${f.faceUuid}"
                        val existingCorr = dao.getFaceCorrectionByUuid(corrUuid)
                        val nextDecRev = maxOf(f.decisionRevision, existingCorr?.editRevision ?: 0, 1) + 1
                        dao.updateFace(
                            f.copy(
                                personId = prevPid,
                                reviewState = fo.optString("review_state", "pc_auto"),
                                decisionRevision = nextDecRev
                            )
                        )
                        if (prevPid == null) {
                            dao.getMediaItemById(f.mediaId)?.let { media ->
                                dao.upsertFaceCorrection(
                                    FaceCorrectionEntity(
                                        correctionUuid = corrUuid,
                                        fileHash = media.fileHash,
                                        segmentTimeSec = f.startSec,
                                        bboxNormJson = f.bboxNormJson,
                                        personUuid = targetPersonUuid,
                                        pcPersonId = f.pcPersonId,
                                        observationId = f.observationId,
                                        action = "assign",
                                        status = "reverted",
                                        editRevision = nextDecRev,
                                        updatedAt = now,
                                        editSequence = nextEditSequenceInTx()
                                    )
                                )
                            }
                        }
                        touchedMedia.add(f.mediaId)
                    }
                    dao.getPcPersonLink(pcId, pcPersonId)?.let { link ->
                        dao.upsertPcPersonLink(
                            link.copy(
                                linkState = p.optString("prev_link_state", "unnamed"),
                                personUuid = if (p.isNull("prev_link_uuid")) null else p.optString("prev_link_uuid"),
                                linkRevision = p.optInt("prev_link_rev", 1),
                                updatedAt = now
                            )
                        )
                    }
                    if (targetPersonUuid != null) {
                        dao.getPersonByUuid(targetPersonUuid)?.let { targetPerson ->
                            if (p.optBoolean("person_metadata_updated", false)) {
                                dao.updatePerson(
                                    targetPerson.copy(
                                        displayName = if (p.isNull("prev_person_display_name")) null else p.optString("prev_person_display_name"),
                                        relationship = if (p.isNull("prev_person_relationship")) null else p.optString("prev_person_relationship"),
                                        isSelf = p.optBoolean("prev_person_is_self", targetPerson.isSelf),
                                        aliasesJson = p.optString("prev_person_aliases_json", targetPerson.aliasesJson),
                                        editRevision = targetPerson.editRevision + 1,
                                        syncPending = true,
                                        updatedAt = now
                                    )
                                )
                                touchedMedia.addAll(dao.getMediaIdsForPerson(targetPerson.id))
                            } else {
                                dao.updatePerson(targetPerson.copy(syncPending = true, updatedAt = now))
                            }
                        }
                    }
                    val mergeEventUuid = p.optString("merge_event_uuid", "")
                    if (mergeEventUuid.isNotBlank()) {
                        dao.markMergeEventReverted(mergeEventUuid, nextEditSequenceInTx())
                    }
                    reverted = true
                }

                "rename" -> {
                    val pid = p.getLong("person_id")
                    dao.getPersonById(pid)?.let { current ->
                        dao.updatePerson(
                            current.copy(
                                displayName = if (p.isNull("display_name")) null else p.getString("display_name"),
                                relationship = if (p.isNull("relationship")) null else p.getString("relationship"),
                                isSelf = p.optBoolean("is_self", false),
                                aliasesJson = p.optString("aliases_json", "[]"),
                                editRevision = current.editRevision + 1,
                                syncPending = true,
                                updatedAt = now
                            )
                        )
                        touchedMedia.addAll(dao.getMediaIdsForPerson(pid))
                        reverted = true
                    }
                }

                "merge" -> {
                    val targetId = p.getLong("target_person_id")
                    val sourcesArr = p.optJSONArray("sources") ?: JSONArray()
                    val restoredIdMap = mutableMapOf<Long, Long>()
                    for (i in 0 until sourcesArr.length()) {
                        val so = sourcesArr.getJSONObject(i)
                        val oldId = so.getLong("id")
                        val srcUuid = so.getString("person_uuid")
                        val existingSrc = dao.getPersonByUuid(srcUuid)
                        val insertedId = if (existingSrc != null) {
                            dao.updatePerson(
                                existingSrc.copy(
                                    mergedIntoUuid = null,
                                    deleted = false,
                                    editRevision = existingSrc.editRevision + 1,
                                    displayName = if (so.isNull("display_name")) null else so.getString("display_name"),
                                    relationship = if (so.isNull("relationship")) null else so.getString("relationship"),
                                    isSelf = so.optBoolean("is_self", false),
                                    aliasesJson = so.optString("aliases_json", "[]"),
                                    coverFaceId = if (so.isNull("cover_face_id")) null else so.getLong("cover_face_id"),
                                    isIgnored = so.optBoolean("is_ignored", false),
                                    syncPending = true,
                                    updatedAt = now
                                )
                            )
                            existingSrc.id
                        } else {
                            dao.insertPerson(
                                PersonEntity(
                                    id = oldId,
                                    personUuid = srcUuid,
                                    editRevision = so.optInt("edit_revision", 1) + 1,
                                    displayName = if (so.isNull("display_name")) null else so.getString("display_name"),
                                    relationship = if (so.isNull("relationship")) null else so.getString("relationship"),
                                    isSelf = so.optBoolean("is_self", false),
                                    aliasesJson = so.optString("aliases_json", "[]"),
                                    coverFaceId = if (so.isNull("cover_face_id")) null else so.getLong("cover_face_id"),
                                    isIgnored = so.optBoolean("is_ignored", false),
                                    mergedIntoUuid = null,
                                    deleted = false,
                                    syncPending = true,
                                    updatedAt = now
                                )
                            )
                        }
                        val momentsArr = so.optJSONArray("redirected_moments")
                        if (momentsArr != null) {
                            for (mIdx in 0 until momentsArr.length()) {
                                val mo = momentsArr.optJSONObject(mIdx) ?: continue
                                dao.updateVideoMomentActor(
                                    mo.getLong("moment_id"),
                                    mo.optString("prev_actor_uuid", srcUuid)
                                )
                            }
                        }
                        restoredIdMap[oldId] = insertedId
                    }
                    val facesArr = p.optJSONArray("faces") ?: JSONArray()
                    for (i in 0 until facesArr.length()) {
                        val fo = facesArr.getJSONObject(i)
                        val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                        val prevPid = fo.getLong("prev_person_id")
                        dao.updateFace(
                            f.copy(
                                personId = restoredIdMap[prevPid] ?: prevPid,
                                decisionRevision = max(f.decisionRevision, 1) + 1
                            )
                        )
                        touchedMedia.add(f.mediaId)
                    }
                    val linksArr = p.optJSONArray("links") ?: JSONArray()
                    for (i in 0 until linksArr.length()) {
                        val lo = linksArr.getJSONObject(i)
                        val lnk = dao.getPcPersonLink(lo.getString("pc_id"), lo.getString("pc_person_id")) ?: continue
                        dao.upsertPcPersonLink(
                            lnk.copy(
                                personUuid = lo.getString("prev_person_uuid"),
                                linkRevision = lnk.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    }
                    dao.getPersonById(targetId)?.let { target ->
                        dao.updatePerson(
                            target.copy(
                                aliasesJson = p.optString("target_prev_aliases", target.aliasesJson),
                                editRevision = target.editRevision + 1,
                                syncPending = true,
                                updatedAt = now
                            )
                        )
                        touchedMedia.addAll(dao.getMediaIdsForPerson(targetId))
                    }
                    val mergeEventUuid = p.optString("merge_event_uuid", "")
                    if (mergeEventUuid.isNotBlank()) {
                        dao.markMergeEventReverted(mergeEventUuid, nextEditSequenceInTx())
                    }
                    reverted = true
                }

                "hide" -> {
                    val pid = p.getLong("person_id")
                    dao.getPersonById(pid)?.let { current ->
                        dao.updatePerson(
                            current.copy(
                                isIgnored = p.optBoolean("prev_ignored", false),
                                editRevision = current.editRevision + 1,
                                syncPending = true,
                                updatedAt = now
                            )
                        )
                        touchedMedia.addAll(dao.getMediaIdsForPerson(pid))
                        reverted = true
                    }
                }

                "hide_group" -> {
                    val pcId = p.optString("pc_id")
                    val pcPersonId = p.optString("pc_person_id")
                    dao.getPcPersonLink(pcId, pcPersonId)?.let { link ->
                        dao.upsertPcPersonLink(
                            link.copy(
                                linkState = p.optString("prev_link_state", "unnamed"),
                                linkRevision = link.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                        reverted = true
                    }
                }

                "split" -> {
                    val pcId = p.optString("pc_id")
                    val pcPersonId = p.optString("pc_person_id")
                    dao.getPcPersonLink(pcId, pcPersonId)?.let { link ->
                        dao.upsertPcPersonLink(
                            link.copy(
                                linkState = p.optString("prev_link_state", "unnamed"),
                                personUuid = if (p.isNull("prev_link_uuid")) null else p.optString("prev_link_uuid"),
                                linkRevision = p.optInt("prev_link_rev", 1),
                                updatedAt = now
                            )
                        )
                    }
                    val facesArr = p.optJSONArray("faces") ?: JSONArray()
                    for (i in 0 until facesArr.length()) {
                        val fo = facesArr.getJSONObject(i)
                        val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                        val prevPid = if (fo.isNull("person_id")) null else fo.getLong("person_id")
                        dao.updateFace(
                            f.copy(
                                personId = prevPid,
                                reviewState = fo.optString("review_state", "pc_auto"),
                                manualLock = fo.optBoolean("manual_lock", false)
                            )
                        )
                        touchedMedia.add(f.mediaId)
                    }
                    val splitEventUuid = p.optString("split_event_uuid", "")
                    if (splitEventUuid.isNotBlank()) {
                        dao.markSplitEventReverted(splitEventUuid, nextEditSequenceInTx())
                    }
                    val corrUuidsArr = p.optJSONArray("correction_uuids") ?: JSONArray()
                    for (i in 0 until corrUuidsArr.length()) {
                        val corrUuid = corrUuidsArr.optString(i, "")
                        if (corrUuid.isBlank()) continue
                        dao.getFaceCorrectionByUuid(corrUuid)?.let { corr ->
                            dao.upsertFaceCorrection(
                                corr.copy(
                                    status = "reverted",
                                    editRevision = corr.editRevision + 1,
                                    updatedAt = now,
                                    editSequence = nextEditSequenceInTx()
                                )
                            )
                        }
                    }
                    reverted = true
                }

                "reject_pair" -> {
                    dao.deletePersonRejection(p.getString("person_a_uuid"), p.getString("person_b_uuid"))
                    reverted = true
                }

                "reassign", "review_face" -> {
                    val faceId = p.getLong("face_id")
                    dao.getFaceById(faceId)?.let { face ->
                        val prevPid = if (p.isNull("prev_person_id")) null else p.getLong("prev_person_id")
                        val prevSuggested = if (p.isNull("prev_suggested_uuid")) null else p.getString("prev_suggested_uuid")
                        dao.updateFace(
                            face.copy(
                                personId = prevPid,
                                manualLock = p.optBoolean("prev_manual_lock", false),
                                reviewState = p.optString("prev_review_state", "pc_auto"),
                                suggestedPersonUuid = prevSuggested
                            )
                        )
                        touchedMedia.add(face.mediaId)
                    }
                    val corrUuid = p.optString("correction_uuid", "")
                    if (corrUuid.isNotBlank()) {
                        dao.getFaceCorrectionByUuid(corrUuid)?.let { corr ->
                            val nextSeq = nextEditSequenceInTx()
                            dao.upsertFaceCorrection(
                                corr.copy(
                                    status = "reverted",
                                    editRevision = corr.editRevision + 1,
                                    updatedAt = now,
                                    editSequence = nextSeq
                                )
                            )
                        }
                    }
                    val splitEventUuid = p.optString("split_event_uuid", "")
                    if (splitEventUuid.isNotBlank()) {
                        dao.markSplitEventReverted(splitEventUuid, nextEditSequenceInTx())
                    }
                    val rejA = p.optString("added_rejection_a", "")
                    val rejB = p.optString("added_rejection_b", "")
                    if (rejA.isNotBlank() && rejB.isNotBlank()) {
                        dao.deletePersonRejection(rejA, rejB)
                    }
                    val updatedMomentsArr = p.optJSONArray("updated_moments") ?: JSONArray()
                    for (i in 0 until updatedMomentsArr.length()) {
                        val mo = updatedMomentsArr.getJSONObject(i)
                        val mId = mo.getLong("moment_id")
                        val prevActor = if (mo.isNull("prev_actor_uuid")) null else mo.optString("prev_actor_uuid")
                        dao.updateVideoMomentActor(mId, prevActor)
                    }
                    if (p.has("inserted_moment_id") && !p.isNull("inserted_moment_id")) {
                        dao.deleteVideoMomentById(p.getLong("inserted_moment_id"))
                    }
                    if (p.has("prev_link_pc_id") && p.has("prev_link_pc_person_id")) {
                        val lPcId = p.optString("prev_link_pc_id", "")
                        val lPcPersonId = p.optString("prev_link_pc_person_id", "")
                        if (lPcId.isNotBlank() && lPcPersonId.isNotBlank()) {
                            dao.getPcPersonLink(lPcId, lPcPersonId)?.let { link ->
                                dao.upsertPcPersonLink(
                                    link.copy(
                                        linkState = p.optString("prev_link_state", "unnamed"),
                                        observationCount = p.optInt("prev_link_count", link.observationCount),
                                        sampleObservationsJson = p.optString("prev_link_samples", link.sampleObservationsJson),
                                        linkRevision = link.linkRevision + 1,
                                        updatedAt = now
                                    )
                                )
                            }
                        }
                    }
                    reverted = true
                }

                "report" -> {
                    val mediaId = p.getLong("media_id")
                    dao.getMediaItemById(mediaId)?.let { item ->
                        dao.updateMediaItem(
                            item.copy(
                                reportedIncorrect = false,
                                pcAnalysisState = p.optString("prev_state", item.pcAnalysisState),
                                updatedAt = now
                            )
                        )
                        touchedMedia.add(mediaId)
                        reverted = true
                    }
                }

                "merge_clusters" -> {
                    val targetPcId = p.getString("target_pc_id")
                    val targetPcPersonId = p.getString("target_pc_person_id")
                    val sourcePcId = p.getString("source_pc_id")
                    val sourcePcPersonId = p.getString("source_pc_person_id")
                    val prevFacesArr = p.optJSONArray("prev_faces")
                    val movedIdsArr = p.optJSONArray("moved_face_ids") ?: JSONArray()
                    val movedIds = buildList {
                        for (i in 0 until movedIdsArr.length()) add(movedIdsArr.getLong(i))
                    }
                    if (prevFacesArr != null && prevFacesArr.length() > 0) {
                        for (i in 0 until prevFacesArr.length()) {
                            val fo = prevFacesArr.getJSONObject(i)
                            val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                            dao.updateFace(
                                f.copy(
                                    pcId = sourcePcId,
                                    pcPersonId = sourcePcPersonId,
                                    personId = if (fo.isNull("person_id")) null else fo.getLong("person_id"),
                                    reviewState = fo.optString("review_state", "pc_auto"),
                                    manualLock = fo.optBoolean("manual_lock", false),
                                    suggestedPersonUuid = if (fo.isNull("suggested_person_uuid")) null else fo.optString("suggested_person_uuid")
                                )
                            )
                        }
                    } else if (movedIds.isNotEmpty()) {
                        moveSpecificFacesChunked(
                            faceIds = movedIds,
                            targetPcId = sourcePcId,
                            targetPcPersonId = sourcePcPersonId,
                            targetPersonId = null,
                            reviewState = "pc_auto",
                            manualLock = false
                        )
                    }
                    dao.getPcPersonLink(sourcePcId, sourcePcPersonId)?.let { srcLink ->
                        dao.upsertPcPersonLink(
                            srcLink.copy(
                                linkState = p.optString("source_prev_state", "unnamed"),
                                observationCount = p.optInt("source_prev_count", movedIds.size),
                                sampleObservationsJson = p.optString("source_prev_samples", "[]"),
                                linkRevision = srcLink.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    }
                    dao.getPcPersonLink(targetPcId, targetPcPersonId)?.let { tgtLink ->
                        dao.upsertPcPersonLink(
                            tgtLink.copy(
                                observationCount = p.optInt("target_prev_count", tgtLink.observationCount),
                                sampleObservationsJson = p.optString("target_prev_samples", tgtLink.sampleObservationsJson),
                                linkRevision = tgtLink.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    }
                    reverted = true
                }

                "split_cluster_faces" -> {
                    val origPcId = p.getString("orig_pc_id")
                    val origPcPersonId = p.getString("orig_pc_person_id")
                    val newPcId = p.getString("new_pc_id")
                    val newPcPersonId = p.getString("new_pc_person_id")
                    val prevFacesArr = p.optJSONArray("prev_faces")
                    val movedIdsArr = p.optJSONArray("moved_face_ids") ?: JSONArray()
                    val movedIds = buildList {
                        for (i in 0 until movedIdsArr.length()) add(movedIdsArr.getLong(i))
                    }
                    if (prevFacesArr != null && prevFacesArr.length() > 0) {
                        for (i in 0 until prevFacesArr.length()) {
                            val fo = prevFacesArr.getJSONObject(i)
                            val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                            dao.updateFace(
                                f.copy(
                                    pcId = origPcId,
                                    pcPersonId = origPcPersonId,
                                    personId = if (fo.isNull("person_id")) null else fo.getLong("person_id"),
                                    reviewState = fo.optString("review_state", "pc_auto"),
                                    manualLock = fo.optBoolean("manual_lock", false),
                                    suggestedPersonUuid = if (fo.isNull("suggested_person_uuid")) null else fo.optString("suggested_person_uuid")
                                )
                            )
                        }
                    } else if (movedIds.isNotEmpty()) {
                        moveSpecificFacesChunked(
                            faceIds = movedIds,
                            targetPcId = origPcId,
                            targetPcPersonId = origPcPersonId,
                            targetPersonId = null,
                            reviewState = "pc_auto",
                            manualLock = false
                        )
                    }
                    dao.deletePcPersonLink(newPcId, newPcPersonId)
                    dao.getPcPersonLink(origPcId, origPcPersonId)?.let { origLink ->
                        dao.upsertPcPersonLink(
                            origLink.copy(
                                linkState = p.optString("orig_prev_state", "unnamed"),
                                observationCount = p.optInt("orig_prev_count", origLink.observationCount),
                                sampleObservationsJson = p.optString("orig_prev_samples", origLink.sampleObservationsJson),
                                linkRevision = origLink.linkRevision + 1,
                                updatedAt = now
                            )
                        )
                    }
                    val rejA = p.optString("rejection_a", "")
                    val rejB = p.optString("rejection_b", "")
                    if (rejA.isNotBlank() && rejB.isNotBlank()) {
                        dao.deletePersonRejection(rejA, rejB)
                    }
                    reverted = true
                }

                "split_person_faces" -> {
                    val sourcePersonId = p.optLong("source_person_id", -1L).takeIf { it > 0L }
                    val createdPersonId = if (p.isNull("created_person_id")) null else p.optLong("created_person_id", -1L).takeIf { it > 0L }
                    val newPcId = p.optString("new_pc_id", "")
                    val newPcPersonId = p.optString("new_pc_person_id", "")
                    val facesArr = p.optJSONArray("faces") ?: JSONArray()
                    for (i in 0 until facesArr.length()) {
                        val fo = facesArr.getJSONObject(i)
                        val f = dao.getFaceById(fo.getLong("face_id")) ?: continue
                        dao.updateFace(
                            f.copy(
                                pcId = if (fo.isNull("pc_id")) null else fo.optString("pc_id"),
                                pcPersonId = if (fo.isNull("pc_person_id")) null else fo.optString("pc_person_id"),
                                personId = if (fo.isNull("person_id")) null else fo.getLong("person_id"),
                                reviewState = fo.optString("review_state", "confirmed"),
                                manualLock = fo.optBoolean("manual_lock", false)
                            )
                        )
                        touchedMedia.add(f.mediaId)
                    }
                    if (sourcePersonId != null) {
                        dao.getPersonById(sourcePersonId)?.let { sp ->
                            val restoredCover = if (p.has("source_prev_cover_face_id")) {
                                if (p.isNull("source_prev_cover_face_id")) null else p.optLong("source_prev_cover_face_id", -1L).takeIf { it > 0L }
                            } else {
                                sp.coverFaceId
                            }
                            dao.updatePerson(
                                sp.copy(
                                    coverFaceId = restoredCover,
                                    editRevision = sp.editRevision + 1,
                                    syncPending = true,
                                    updatedAt = now
                                )
                            )
                        }
                    }
                    if (createdPersonId != null) {
                        dao.getPersonById(createdPersonId)?.let { cp ->
                            dao.updatePerson(cp.copy(deleted = true, editRevision = cp.editRevision + 1, syncPending = true, updatedAt = now))
                        }
                    } else if (newPcId.isNotBlank() && newPcPersonId.isNotBlank()) {
                        dao.deletePcPersonLink(newPcId, newPcPersonId)
                    }
                    val rejA = p.optString("rejection_a", "")
                    val rejB = p.optString("rejection_b", "")
                    if (rejA.isNotBlank() && rejB.isNotBlank()) {
                        dao.deletePersonRejection(rejA, rejB)
                    }
                    reverted = true
                }
            }

            if (reverted) {
                dao.markEditReverted(editUuid, now)
                touchedMedia.forEach { rebuildFtsForMediaInTx(it) }
            }
        }
        if (reverted) bumpLibraryRevision()
        return reverted
    }

    // --- Viewer Actions: Memory Notes, Protected Manual Captions, Report Incorrect ---

    suspend fun saveMemoryNote(fileHash: String, body: String) {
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
            dao.getMediaItemByHash(fileHash)?.let { rebuildFtsForMediaInTx(it.id) }
        }
        bumpLibraryRevision()
    }

    suspend fun addManualVideoCaption(
        mediaId: Long,
        startSec: Double,
        endSec: Double,
        transcript: String
    ) {
        val clean = transcript.trim()
        if (clean.isEmpty()) return
        val now = nowUtcIso()
        database.withTransaction {
            val item = dao.getMediaItemById(mediaId) ?: return@withTransaction
            dao.insertVideoMoment(
                VideoMomentEntity(
                    mediaId = mediaId,
                    momentType = "manual_caption",
                    startSec = startSec.coerceAtLeast(0.0),
                    endSec = max(endSec, startSec + 1.0),
                    transcript = clean,
                    source = "manual"
                )
            )
            if (item.transcriptStatus != "ready") {
                dao.updateMediaItem(item.copy(transcriptStatus = "ready", updatedAt = now))
            }
            rebuildFtsForMediaInTx(mediaId)
        }
        bumpLibraryRevision()
    }

    suspend fun reportIncorrectResult(mediaId: Long, reason: String = "Incorrect match"): EditActionResult {
        val now = nowUtcIso()
        val editUuid = UUID.randomUUID().toString()
        database.withTransaction {
            val item = dao.getMediaItemById(mediaId) ?: return@withTransaction
            val prevState = item.pcAnalysisState
            dao.updateMediaItem(
                item.copy(
                    reportedIncorrect = true,
                    pcAnalysisState = "pending_pc",
                    updatedAt = now
                )
            )
            val payload = JSONObject().apply {
                put("media_id", mediaId)
                put("prev_state", prevState)
                put("reason", reason)
            }
            dao.insertEditLog(
                PersonEditLogEntity(
                    editUuid = editUuid,
                    action = "report",
                    payloadJson = payload.toString(),
                    createdAt = now
                )
            )
            rebuildFtsForMediaInTx(mediaId)
        }
        bumpLibraryRevision()
        return EditActionResult(editUuid, "Marked for PC re-check")
    }

    // --- Paired PCs & Task History ---

    suspend fun savePairedPc(pc: PairedPcEntity) {
        val storedToken = if (pc.sessionToken.startsWith("pin_") || com.example.security.SecureTokenCipher.isEncrypted(pc.sessionToken)) {
            pc.sessionToken
        } else {
            com.example.security.SecureTokenCipher.encrypt(pc.sessionToken)
        }
        val incomingPlain = com.example.security.SecureTokenCipher.decryptOrNull(pc.sessionToken)
        database.withTransaction {
            val existing = dao.getPairedPc(pc.pcId)
            val existingPlain = existing?.let { com.example.security.SecureTokenCipher.decryptOrNull(it.sessionToken) }
            if (existing != null && existingPlain != incomingPlain) {
                dao.cancelOpenBatchesForPc(pc.pcId)
                if (dao.countActiveProcessingBatches() == 0) {
                    dao.resetOrphanedProcessingMediaToState("pending_pc")
                }
            }
            dao.upsertPairedPc(pc.copy(sessionToken = storedToken))
        }
        bumpLibraryRevision()
    }

    suspend fun updatePairedPcSyncStatsIfUnchanged(
        pcId: String,
        expectedSessionToken: String,
        hostHint: String?,
        lastSyncUtc: String,
        lastSyncedCount: Int,
        lastSyncedEditSeq: Long
    ) {
        dao.updatePairedPcSyncStats(
            pcId = pcId,
            sessionToken = expectedSessionToken,
            hostHint = hostHint,
            lastSyncUtc = lastSyncUtc,
            lastSyncedCount = lastSyncedCount,
            lastSyncedEditSeq = lastSyncedEditSeq
        )
    }

    suspend fun setPairedPcAutoSync(pcId: String, enabled: Boolean) {
        val pc = dao.getPairedPc(pcId) ?: return
        dao.upsertPairedPc(pc.copy(autoSyncWhileCharging = enabled))
    }

    suspend fun setPairedPcVideoUploadMode(pcId: String, mode: String) {
        val pc = dao.getPairedPc(pcId) ?: return
        val normalized = if (mode == "original") "original" else "proxy_720p"
        dao.upsertPairedPc(pc.copy(videoUploadMode = normalized))
    }

    suspend fun forgetPairedPc(pcId: String) {
        database.withTransaction {
            dao.cancelOpenBatchesForPc(pcId)
            dao.deletePcPersonLinksForPc(pcId)
            dao.deleteTaskHistoryForPc(pcId)
            dao.deletePairedPc(pcId)
            if (dao.countActiveProcessingBatches() == 0) {
                dao.resetOrphanedProcessingMediaToState("pending_pc")
            }
        }
        com.example.sync.PcSyncClient.clearMutexForPc(pcId)
        bumpLibraryRevision()
    }

    suspend fun retryFailedPcItems(pcId: String?) {
        database.withTransaction {
            if (!pcId.isNullOrBlank()) {
                dao.resetFailedTaskHistoryForPc(pcId)
            }
            dao.resetFailedMediaToPending()
            dao.resetOrphanedProcessingMediaToState("pending_pc")
        }
        bumpLibraryRevision()
    }

    /**
     * Automatic background self-healing pass run on app startup and before scheduled syncs:
     * 1. Cancels stale `uploading`/`queued`/`processing` sync batches older than [staleBatchMaxAgeMs]
     *    when no active sync is running and resets orphaned `"processing"` media back to `"pending_pc"`.
     * 2. Detects and repairs any active media missing from the `media_fts` search index.
     * 3. Re-queues transient `"failed"` media items with bounded exponential backoff
     *    (`30s -> 2m -> 10m`, max [maxAutoRetries] attempts) while quarantining persistently
     *    failing files so background workers never loop infinitely.
     * 4. Cleans up stale `.part`/`.prev` model download artifacts when no download is active.
     */
    suspend fun runSelfHealingPass(
        isSyncActive: Boolean,
        prefsRepo: com.example.data.prefs.PreferencesRepository? = null,
        embeddingEngine: com.example.ai.EmbeddingGemmaEngine? = null,
        staleBatchMaxAgeMs: Long = 2L * 60 * 60 * 1000L,
        maxAutoRetries: Int = 3,
        nowMs: Long = System.currentTimeMillis()
    ): SelfHealReport {
        var staleBatchesCancelled = 0
        var orphanedProcessingReset = 0
        var ftsRebuiltCount = 0
        var failedRequeuedCount = 0
        var quarantinedFailedCount = 0
        var stalePartsCleaned = 0

        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val cutoffIso = sdf.format(Date((nowMs - staleBatchMaxAgeMs).coerceAtLeast(0L)))

        // 1. Recover stale batches & orphaned processing media when no sync is actively running
        if (!isSyncActive) {
            database.withTransaction {
                staleBatchesCancelled = dao.cancelStaleOpenSyncBatches(cutoffIso)
                if (dao.countActiveProcessingBatches() == 0) {
                    val orphaned = dao.countProcessingMediaItems()
                    if (orphaned > 0) {
                        dao.resetOrphanedProcessingMediaToState("pending_pc")
                        orphanedProcessingReset = orphaned
                    }
                }
            }
        }

        // 2. Auto-detect & repair FTS search index drift
        val activeIds = dao.getActiveMediaIds()
        val missingFtsIds = ftsManager.findMissingMediaIds(activeIds)
        if (missingFtsIds.isNotEmpty()) {
            database.withTransaction {
                for (mid in missingFtsIds) {
                    rebuildFtsForMediaInTx(mid)
                    ftsRebuiltCount++
                }
            }
        }

        // 3. Safe bounded auto-retry with exponential backoff for transient failed PC items
        if (!isSyncActive) {
            val failedItems = dao.getFailedMediaItems()
            if (failedItems.isNotEmpty()) {
                val retryStates = prefsRepo?.getMediaAutoRetryStates().orEmpty()
                val requeueHashes = mutableListOf<String>()
                for (item in failedItems) {
                    val key = item.fileHash.lowercase(Locale.US)
                    val (attempts, lastRetryMs) = retryStates[key] ?: (0 to 0L)
                    if (attempts >= maxAutoRetries) {
                        quarantinedFailedCount++
                        continue
                    }
                    val backoffMs = when (attempts) {
                        0 -> 0L
                        1 -> 30_000L
                        2 -> 120_000L
                        else -> 600_000L
                    }
                    if (attempts == 0 || (nowMs - lastRetryMs) >= backoffMs) {
                        requeueHashes.add(item.fileHash)
                    }
                }
                if (requeueHashes.isNotEmpty()) {
                    database.withTransaction {
                        for (chunk in requeueHashes.chunked(200)) {
                            dao.resetMediaStateByHashes(chunk, "failed", "pending_pc")
                            dao.resetFailedTaskHistoryForHashes(chunk)
                        }
                    }
                    prefsRepo?.recordMediaAutoRetryAttempt(requeueHashes, nowMs)
                    failedRequeuedCount = requeueHashes.size
                }
            }
        }

        // 4. Clean orphaned partial model download files
        if (embeddingEngine != null) {
            stalePartsCleaned = runCatching {
                embeddingEngine.cleanupStalePartialDownloads(maxAgeMs = staleBatchMaxAgeMs, nowMs = nowMs)
            }.getOrDefault(0)
        }

        val report = SelfHealReport(
            staleBatchesCancelled = staleBatchesCancelled,
            orphanedProcessingReset = orphanedProcessingReset,
            ftsRebuiltCount = ftsRebuiltCount,
            failedRequeuedCount = failedRequeuedCount,
            quarantinedFailedCount = quarantinedFailedCount,
            stalePartsCleaned = stalePartsCleaned
        )
        if (report.totalRepairs > 0) {
            bumpLibraryRevision()
        }
        return report
    }

    companion object {
        fun buildMergedAliases(
            displayName: String?,
            relationship: String?,
            customAliases: List<String>
        ): List<String> {
            val out = mutableListOf<String>()
            val cleanDisplay = displayName?.trim()?.takeIf { it.isNotBlank() }
            cleanDisplay?.let { out.add(it) }
            val resolvedRel = relationship?.takeIf { it.isNotBlank() }
                ?: RelationshipRules.inferPresetForAlias(cleanDisplay)?.key
            out.addAll(RelationshipRules.defaultAliasesFor(resolvedRel))
            customAliases.map { it.trim() }.filter { it.isNotBlank() }.forEach { alias ->
                out.add(alias)
                // Also expand if user entered a known family alias like "didi" or "bhaiya"
                RelationshipRules.inferPresetForAlias(alias)?.let { preset ->
                    if (resolvedRel == null || preset.key == resolvedRel) {
                        out.addAll(preset.defaultAliases)
                    }
                }
            }
            return out.distinctBy { it.lowercase(Locale.US) }
        }

        fun parseAliases(aliasesJson: String): List<String> {
            if (aliasesJson.isBlank()) return emptyList()
            return try {
                val arr = JSONArray(aliasesJson)
                buildList {
                    for (i in 0 until arr.length()) {
                        val v = arr.optString(i).trim()
                        if (v.isNotBlank()) add(v)
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        fun encodeAliases(aliases: List<String>): String {
            return JSONArray(aliases.distinctBy { it.lowercase(Locale.US) }).toString()
        }

        fun parseBbox(bboxJson: String?): FloatArray? {
            if (bboxJson.isNullOrBlank()) return null
            return try {
                val arr = JSONArray(bboxJson)
                if (arr.length() != 4) return null
                val vals = FloatArray(4) { i -> arr.getDouble(i).toFloat() }
                if (vals.any { !it.isFinite() }) return null
                vals
            } catch (_: Exception) {
                null
            }
        }

        fun computeBboxIou(a: FloatArray, b: FloatArray): Float {
            if (a.size != 4 || b.size != 4) return 0f
            val ix1 = max(a[0], b[0])
            val iy1 = max(a[1], b[1])
            val ix2 = min(a[2], b[2])
            val iy2 = min(a[3], b[3])
            val iw = max(0f, ix2 - ix1)
            val ih = max(0f, iy2 - iy1)
            val inter = iw * ih
            val areaA = max(0f, a[2] - a[0]) * max(0f, a[3] - a[1])
            val areaB = max(0f, b[2] - b[0]) * max(0f, b[3] - b[1])
            val union = areaA + areaB - inter
            return if (union <= 1e-6f) 0f else (inter / union).coerceIn(0f, 1f)
        }

        fun parseSampleObservations(json: String?): List<PcObservationSample> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val arr = JSONArray(json)
                buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val hash = obj.optString("file_hash", "").trim()
                        val uri = obj.optString("mobile_uri", "").takeIf { it.isNotBlank() }
                        val bboxArr = obj.optJSONArray("bbox")
                        val bbox = if (bboxArr != null && bboxArr.length() == 4) {
                            FloatArray(4) { idx -> bboxArr.optDouble(idx, 0.0).toFloat() }
                        } else null
                        val startSec = obj.optDouble("start_sec", 0.0)
                        if (hash.isNotBlank() || uri != null) {
                            add(PcObservationSample(hash, uri, bbox, startSec))
                        }
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        const val LOCAL_CLUSTER_SOURCE_ID = "on_device"
        const val ALBUM_COVERAGE_DELIMITER = '\u001F'
        private const val SQLITE_IN_CHUNK_SIZE = 400

        fun clusterKey(pcId: String, pcPersonId: String): String = "$pcId::$pcPersonId"

        fun clusterRejectionId(pcId: String, pcPersonId: String): String = "cluster:$pcId:$pcPersonId"

        fun splitAlbumCoverage(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(ALBUM_COVERAGE_DELIMITER)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
        }
    }
}
