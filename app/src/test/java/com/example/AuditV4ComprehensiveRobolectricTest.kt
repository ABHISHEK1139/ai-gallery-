package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.ExcludedAlbumEntity
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.FtsIndexManager
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRefCropEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.ProcessingStatusEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.db.TimelineMediaItem
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.sync.PcCompanionScriptGenerator
import com.example.sync.PcSyncClient
import com.example.ui.isSafCopyUnderTree
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AuditV4ComprehensiveRobolectricTest {

    private lateinit var ctx: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repo: GalleryRepository
    private lateinit var syncClient: PcSyncClient

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(ctx, inMemory = true)
        repo = GalleryRepository(db)
        syncClient = PcSyncClient(ctx, repo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun safPrefixBoundaryDoesNotMatchSiblingFolderName() {
        val dcimTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM"
        val insideDcimEncoded = "$dcimTree%2FCamera%2FIMG_001.jpg"
        val insideDcimSlash = "$dcimTree/document/primary%3ADCIM%2FIMG_001.jpg"
        val siblingBackup = "content://com.android.externalstorage.documents/tree/primary%3ADCIM_Backup%2FIMG_002.jpg"

        assertTrue(isSafCopyUnderTree(insideDcimEncoded, dcimTree))
        assertTrue(isSafCopyUnderTree(insideDcimSlash, dcimTree))
        assertTrue(isSafCopyUnderTree(dcimTree, dcimTree))
        assertFalse(isSafCopyUnderTree(siblingBackup, dcimTree))
    }

    @Test
    fun reincludeAlbumClearsLegacyAndCrossDeviceExclusionsAndUpdatesDistinctPlaces() = runTest {
        val now = "2026-05-01T10:00:00Z"
        val mediaId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_reinc_1",
                mediaType = "image",
                placeName = "Udaipur",
                indexTier = "excluded",
                updatedAt = now
            )
        )
        db.galleryDao().upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/udaipur/1",
                mediaId = mediaId,
                volumeName = "external_primary",
                bucketId = "bkt_udaipur_123",
                album = "Udaipur Trip",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        // Excluded on an older device ID and also under legacy saf_<album> bucket ID
        db.galleryDao().upsertExcludedAlbum(
            ExcludedAlbumEntity(
                deviceId = "old-phone-device-id",
                volumeName = "external_primary",
                bucketId = "bkt_udaipur_123",
                albumName = "Udaipur Trip",
                excludedAt = now
            )
        )
        db.galleryDao().upsertExcludedAlbum(
            ExcludedAlbumEntity(
                deviceId = "old-phone-device-id",
                volumeName = "external_primary",
                bucketId = "saf_udaipur trip",
                albumName = "Udaipur Trip",
                excludedAt = now
            )
        )

        // While excluded, Udaipur must not leak into distinct places
        assertFalse(db.galleryDao().getDistinctPlaces().contains("Udaipur"))
        assertFalse(db.galleryDao().observeDistinctPlaces().first().contains("Udaipur"))

        // Re-include from a NEW device_id
        repo.reincludeAlbum(
            deviceId = "new-phone-device-id",
            volumeName = "external_primary",
            bucketId = "bkt_udaipur_123"
        )

        assertTrue(db.galleryDao().getAllExcludedAlbums().isEmpty())
        assertEquals("pending_pc_sync", db.galleryDao().getMediaItemById(mediaId)?.indexTier)
        assertTrue(db.galleryDao().getDistinctPlaces().contains("Udaipur"))
        assertTrue(db.galleryDao().observeDistinctPlaces().first().contains("Udaipur"))
    }

    @Test
    fun getItemsNeedingLocalAnalysisSkipsPcUpgradedAndFailedPermanentItems() = runTest {
        val now = "2026-05-01T10:00:00Z"
        val pcHdId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_pc_hd",
                mediaType = "image",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        val failedPermId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_failed_perm",
                mediaType = "image",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )
        val pendingId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_pending_local",
                mediaType = "image",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )

        listOf(pcHdId, failedPermId, pendingId).forEachIndexed { idx, mid ->
            db.galleryDao().upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://test/local/$idx",
                    mediaId = mid,
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
        }

        // pc_hd item already had local_face done (no mobile visual needed)
        db.galleryDao().upsertProcessingStatus(
            ProcessingStatusEntity(
                mediaId = pcHdId,
                stage = "local_face",
                state = "done",
                producerVersion = "mlkit-v1",
                settingsDigest = "d1",
                updatedAt = now
            )
        )
        // failed_permanent item failed visual permanently
        db.galleryDao().upsertProcessingStatus(
            ProcessingStatusEntity(
                mediaId = failedPermId,
                stage = "visual",
                state = "failed_permanent",
                producerVersion = "mlkit-v1",
                settingsDigest = "d1",
                updatedAt = now
            )
        )
        db.galleryDao().upsertProcessingStatus(
            ProcessingStatusEntity(
                mediaId = failedPermId,
                stage = "local_face",
                state = "done",
                producerVersion = "mlkit-v1",
                settingsDigest = "d1",
                updatedAt = now
            )
        )

        val needing = db.galleryDao().getItemsNeedingLocalAnalysis().map { it.id }
        assertFalse("pc_hd item with local_face done must not loop", pcHdId in needing)
        assertFalse("failed_permanent item must not loop", failedPermId in needing)
        assertTrue("pending_pc_sync item without statuses must be selected", pendingId in needing)
    }

    @Test
    fun backupRestoreParsesTimezoneOffsetsAndReconcilesRevertedTombstone() = runTest {
        val utcMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-05-01T10:00:00Z")
        val istMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-05-01T15:30:00+05:30")
        val pdtMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-05-01T03:00:00.000-07:00")
        assertNotNull(utcMs)
        assertEquals(utcMs, istMs)
        assertEquals(utcMs, pdtMs)

        // Setup: photo with manually locked face assigned to Mom
        val now = "2026-05-01T10:00:00Z"
        val mediaId = db.galleryDao().insertMediaItem(
            MediaItemEntity(fileHash = "hash_tombstone", mediaType = "image", updatedAt = now)
        )
        db.galleryDao().upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://test/tombstone/1", mediaId = mediaId, accessible = true)
        )
        val momId = db.galleryDao().insertPerson(
            PersonEntity(personUuid = "mom-uuid", displayName = "Mom", updatedAt = now)
        )
        val faceId = db.galleryDao().insertFace(
            FaceEntity(
                faceUuid = "face-tombstone-1",
                mediaId = mediaId,
                personId = momId,
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                manualLock = true
            )
        )
        // Local older "applied" correction
        db.galleryDao().upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-1",
                fileHash = "hash_tombstone",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                personUuid = "mom-uuid",
                action = "assign",
                status = "applied",
                updatedAt = "2026-05-01T10:00:00Z",
                editSequence = 1L
            )
        )

        // Restore bundle containing a NEWER "reverted" tombstone for the same correction
        val backupJson = JSONObject().apply {
            put("format_version", BackupRestoreManager.FORMAT_VERSION)
            put("source_device_id", "backup-dev")
            put("exported_at_utc", "2026-05-01T12:00:00Z")
            put("people", JSONArray().put(JSONObject().apply {
                put("person_uuid", "mom-uuid")
                put("display_name", "Mom")
                put("aliases_json", "[]")
                put("edit_revision", 1)
                put("updated_at", "2026-05-01T10:00:00Z")
            }))
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray().put(JSONObject().apply {
                put("correction_uuid", "corr-1")
                put("file_hash", "hash_tombstone")
                put("segment_time_sec", 0.0)
                put("bbox_norm_json", "[0.1,0.1,0.5,0.5]")
                put("person_uuid", "mom-uuid")
                put("action", "assign")
                put("status", "reverted")
                put("updated_at", "2026-05-01T11:00:00Z")
                put("edit_sequence", 5L)
            }))
            put("person_rejections", JSONArray())
            put("manual_captions", JSONArray())
        }.toString()

        val manager = BackupRestoreManager(repo)
        val preview = manager.previewRestore(backupJson).getOrThrow()
        val outcome = manager.applyRestore(preview).getOrThrow()
        assertTrue(outcome.correctionsApplied >= 1)

        val updatedFace = db.galleryDao().getFaceById(faceId)!!
        assertFalse("Reverted tombstone must unlock face", updatedFace.manualLock)
        assertNull("Reverted tombstone must unassign face", updatedFace.personId)
    }

    @Test
    fun createPersonSeedsCentroidAndMergeUndoRestoresRefCropsRejectionsCentroidAndHideRevision() = runTest {
        val now = "2026-05-01T10:00:00Z"
        val m1 = db.galleryDao().insertMediaItem(MediaItemEntity(fileHash = "h_p1", mediaType = "image", updatedAt = now))
        val m2 = db.galleryDao().insertMediaItem(MediaItemEntity(fileHash = "h_p2", mediaType = "image", updatedAt = now))
        db.galleryDao().upsertMediaCopy(MediaCopyEntity(mobileUri = "content://test/p/1", mediaId = m1, accessible = true))
        db.galleryDao().upsertMediaCopy(MediaCopyEntity(mobileUri = "content://test/p/2", mediaId = m2, accessible = true))

        val descA = "[1.0,0.0,0.0,0.0]"
        val descB = "[0.0,1.0,0.0,0.0]"
        val f1 = db.galleryDao().insertFace(
            FaceEntity(faceUuid = "f-1", mediaId = m1, bboxNormJson = "[0.1,0.1,0.4,0.4]", faceDescriptorJson = descA)
        )
        val f2 = db.galleryDao().insertFace(
            FaceEntity(faceUuid = "f-2", mediaId = m2, bboxNormJson = "[0.1,0.1,0.4,0.4]", faceDescriptorJson = descB)
        )

        // 1. createAndAssignPerson seeds mobileCentroidJson from faceDescriptorJson
        val targetId = repo.createAndAssignPerson(m1, f1, "Aarav", "brother", false, emptyList())
        val sourceId = repo.createAndAssignPerson(m2, f2, "Aarav Dup", null, false, emptyList())
        val otherId = db.galleryDao().insertPerson(PersonEntity(personUuid = "other-uuid", displayName = "Other", updatedAt = now))

        val targetBefore = db.galleryDao().getPersonById(targetId)!!
        val sourceBefore = db.galleryDao().getPersonById(sourceId)!!
        assertEquals(descA, targetBefore.mobileCentroidJson)
        assertEquals(descB, sourceBefore.mobileCentroidJson)

        // Add ref crop and rejection on source person
        db.galleryDao().insertRefCrop(
            PersonRefCropEntity(personId = sourceId, sourceFaceUuid = "f-2", cropPath = "/tmp/face_f2.jpg")
        )
        db.galleryDao().insertPersonRejection(
            PersonRejectionEntity.canonical(sourceBefore.personUuid, "other-uuid", now)
        )
        val origCorrUpdatedAt = "2026-04-10T08:00:00Z"
        db.galleryDao().upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-src",
                fileHash = "h_p2",
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                personUuid = sourceBefore.personUuid,
                action = "assign",
                status = "applied",
                updatedAt = origCorrUpdatedAt,
                editSequence = 2L
            )
        )

        // 2. Merge source into target
        val mergeEditUuid = repo.mergePeople(targetId, listOf(sourceId))
        assertTrue(mergeEditUuid.isNotBlank())
        assertNull(db.galleryDao().getPersonById(sourceId))
        val targetAfterMerge = db.galleryDao().getPersonById(targetId)!!
        assertTrue("Merged centroid should combine descriptors", targetAfterMerge.mobileCentroidJson != descA)
        assertEquals(1, db.galleryDao().getRefCropsForPerson(targetId).size)
        assertTrue(db.galleryDao().getAllPersonRejections().any {
            (it.personAUuid == targetBefore.personUuid && it.personBUuid == "other-uuid") ||
                (it.personAUuid == "other-uuid" && it.personBUuid == targetBefore.personUuid)
        })

        // 3. Undo merge -> restores source, ref crop, rejection, target centroid, and original correction updatedAt
        assertTrue(repo.undoEdit(mergeEditUuid))
        val restoredSource = db.galleryDao().getPersonById(sourceId)
        assertNotNull(restoredSource)
        assertEquals(descA, db.galleryDao().getPersonById(targetId)?.mobileCentroidJson)
        assertEquals(1, db.galleryDao().getRefCropsForPerson(sourceId).size)
        assertEquals(0, db.galleryDao().getRefCropsForPerson(targetId).size)
        assertEquals(
            origCorrUpdatedAt,
            db.galleryDao().getAllFaceCorrections().first { it.correctionUuid == "corr-src" }.updatedAt
        )
        assertTrue(db.galleryDao().getAllPersonRejections().any {
            (it.personAUuid == sourceBefore.personUuid && it.personBUuid == "other-uuid") ||
                (it.personAUuid == "other-uuid" && it.personBUuid == sourceBefore.personUuid)
        })

        // 4. Hide + undo hide increments editRevision
        val revBeforeHide = db.galleryDao().getPersonById(otherId)!!.editRevision
        val hideEditUuid = repo.hidePerson(otherId)
        val revAfterHide = db.galleryDao().getPersonById(otherId)!!.editRevision
        assertTrue(revAfterHide > revBeforeHide)
        assertTrue(repo.undoEdit(hideEditUuid))
        val revAfterUndo = db.galleryDao().getPersonById(otherId)!!.editRevision
        assertTrue("Undoing hide must increment editRevision", revAfterUndo > revAfterHide)
    }

    @Test
    fun pcSyncStatsGuardForgetBatchCancelMonotonicIndexTierAndAvailableModels() = runTest {
        val now = "2026-05-01T10:00:00Z"
        val pc = PairedPcEntity(
            pcId = "pc-home",
            pcName = "Home PC",
            hostHint = "192.168.1.50",
            tlsSha256 = "aa".repeat(32),
            sessionToken = "tok-v1",
            selectedAlbumsJson = """["Camera"]"""
        )
        repo.savePairedPc(pc)

        // Update selected albums concurrently; targeted sync stats update must NOT clobber selectedAlbumsJson
        repo.savePairedPc(pc.copy(selectedAlbumsJson = """["Camera","Trips"]"""))
        val updated = repo.updatePairedPcSyncStatsIfUnchanged(
            pcId = "pc-home",
            sessionToken = "tok-v1",
            hostHint = "192.168.1.51",
            lastSyncUtc = now,
            lastSyncedCount = 12
        )
        assertTrue(updated)
        val reloaded = db.galleryDao().getPairedPc("pc-home")!!
        assertEquals("""["Camera","Trips"]""", reloaded.selectedAlbumsJson)
        assertEquals(12, reloaded.lastSyncedCount)

        // Record an open batch and then forgetPairedPc -> batch cancelled and subsequent stats update fails
        repo.recordSyncBatch(
            SyncBatchEntity(
                deviceId = "dev1",
                pcId = "pc-home",
                batchId = "batch-open-1",
                createdAt = now,
                status = "processing",
                totalItems = 5
            )
        )
        repo.forgetPairedPc("pc-home")
        assertNull(db.galleryDao().getPairedPc("pc-home"))
        assertEquals("cancelled", db.galleryDao().getSyncBatch("dev1", "pc-home", "batch-open-1")?.status)
        assertFalse(
            repo.updatePairedPcSyncStatsIfUnchanged("pc-home", "tok-v1", "192.168.1.51", now, 13)
        )

        // needsPcUpgrade respects available_models for pc_partial
        val partialImg = MediaItemEntity(
            id = 10L,
            fileHash = "h_partial",
            mediaType = "image",
            indexTier = "pc_partial",
            updatedAt = now
        )
        val ocrDone = mapOf(
            "pc_ocr" to ProcessingStatusEntity(
                mediaId = 10L,
                stage = "pc_ocr",
                state = "done",
                producerVersion = "paddleocr-v1",
                settingsDigest = "d",
                updatedAt = now
            )
        )
        assertFalse(
            "pc_partial image with OCR done must not re-upload if PC has embeddings disabled",
            syncClient.needsPcUpgrade(
                item = partialImg,
                pc = pc,
                statusesByStage = ocrDone,
                hasCompatibleEmbedding = false,
                availableModels = mapOf("ocr" to true, "embeddings" to false)
            )
        )
        assertTrue(
            "pc_partial image must upgrade once PC installs embeddings",
            syncClient.needsPcUpgrade(
                item = partialImg,
                pc = pc,
                statusesByStage = ocrDone,
                hasCompatibleEmbedding = false,
                availableModels = mapOf("ocr" to true, "embeddings" to true)
            )
        )

        // commitDeltaAtomically preserves pc_hd monotonically and clears stale ocrText on completed-empty OCR
        val hdMediaId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "h_hd_monotonic",
                mediaType = "image",
                ocrText = "stale old receipt text",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        db.galleryDao().upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://test/hd/1", mediaId = hdMediaId, album = "Camera", accessible = true)
        )
        val delta = JSONObject().apply {
            put("items", JSONArray().put(JSONObject().apply {
                put("file_hash", "h_hd_monotonic")
                put("ocr_text", "")
                put("stages", JSONObject().apply {
                    put("ocr", "done")
                    put("embedding", "failed")
                })
            }))
        }
        syncClient.commitDeltaAtomically(
            batchId = "batch-m1",
            deviceId = "dev1",
            deltaDigest = "digest-m1",
            deltaJson = delta,
            pcId = "pc-unpaired-test"
        )
        val afterCommit = db.galleryDao().getMediaItemById(hdMediaId)!!
        assertEquals("pc_hd must never downgrade to pc_partial", "pc_hd", afterCommit.indexTier)
        assertEquals("Completed-empty PC OCR must clear stale ocrText", "", afterCommit.ocrText)
    }

    @Test
    fun hybridRankerKeysetPagingScreenshotPreFilterWordBoundaryAndAlbumYearGuard() = runTest {
        val now = "2026-05-01T10:00:00Z"
        val qVec = FloatArray(4) { if (it == 0) 1f else 0f }
        val qBlob = EmbeddingGemmaEngine.floatArrayToBytes(qVec)
        val timeline = mutableListOf<TimelineMediaItem>()

        // Insert 90 hidden screenshots with identical 1.0 cosine similarity
        for (i in 1..90) {
            val mid = db.galleryDao().insertMediaItem(
                MediaItemEntity(
                    fileHash = "ss_$i",
                    mediaType = "image",
                    isScreenshot = true,
                    indexTier = "pc_hd",
                    updatedAt = now
                )
            )
            val copy = MediaCopyEntity(mobileUri = "content://test/ss/$i", mediaId = mid, album = "Screenshots", accessible = true)
            db.galleryDao().upsertMediaCopy(copy)
            db.galleryDao().upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    modality = "image",
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    dims = 4,
                    vectorBlob = qBlob,
                    updatedAt = now
                )
            )
            timeline.add(TimelineMediaItem(copy = copy, item = db.galleryDao().getMediaItemById(mid), noteBody = null))
        }

        // Insert 1 real photo with slightly lower cosine similarity (0.95) and "party" label (must NOT match "art")
        // Also has album_year capture_date_only = "2018-01-01" (must NOT match "january")
        val realVec = FloatArray(4).apply { this[0] = 0.95f; this[1] = 0.31225f }
        val realId = db.galleryDao().insertMediaItem(
            MediaItemEntity(
                fileHash = "real_photo_1",
                mediaType = "image",
                isScreenshot = false,
                visualLabels = "birthday party cake",
                captureDateOnly = "2018-01-01",
                captureTimeSource = "album_year",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        val realCopy = MediaCopyEntity(mobileUri = "content://test/real/1", mediaId = realId, album = "2018", accessible = true)
        db.galleryDao().upsertMediaCopy(realCopy)
        db.galleryDao().upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = realId,
                modality = "image",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                dims = 4,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(realVec),
                updatedAt = now
            )
        )
        val realItem = db.galleryDao().getMediaItemById(realId)!!
        timeline.add(TimelineMediaItem(copy = realCopy, item = realItem, noteBody = null))
        repo.rebuildFtsForMedia(realId)

        val fts = FtsIndexManager(db)
        val ranker = HybridRanker(db.galleryDao(), fts, QueryParser(), EmbeddingGemmaEngine(ctx))

        // 1. Hidden screenshots must be filtered BEFORE Top-80 truncation so real_photo_1 still appears!
        val vectorResp = ranker.search(
            rawQuery = "cake",
            activeTimeline = timeline,
            includeScreenshots = false,
            queryVectorOverride = qVec
        )
        assertTrue(
            "Real photo must survive Top-80 vector cutoff when 90 hidden screenshots exist",
            vectorResp.results.any { it.timelineItem.item?.id == realId }
        )

        // 2. Word boundary: searching "art" must NOT substring-match "party"
        val artResp = ranker.search(
            rawQuery = "art",
            activeTimeline = timeline,
            includeScreenshots = false
        )
        assertFalse(
            "Query 'art' must not match 'party' via substring",
            artResp.results.any { it.timelineItem.item?.id == realId }
        )

        // 3. album_year ("2018-01-01") must NOT falsely match "january 2018"
        val janResp = ranker.search(
            rawQuery = "january 2018",
            activeTimeline = timeline,
            includeScreenshots = false
        )
        assertFalse(
            "album_year date must not falsely match January",
            janResp.results.any { it.timelineItem.item?.id == realId }
        )
    }

    @Test
    fun queryParserHinglishMeGuardAndCanonicalPlaceAliases() {
        val now = "2026-05-01T10:00:00Z"
        val selfPerson = PersonEntity(
            id = 1L,
            personUuid = "self-1",
            displayName = "Abhishek",
            relationship = "me",
            isSelf = true,
            aliasesJson = """["me","self"]""",
            updatedAt = now
        )
        val momPerson = PersonEntity(
            id = 2L,
            personUuid = "mom-1",
            displayName = "Mom",
            relationship = "mother",
            aliasesJson = """["mom","mummy"]""",
            updatedAt = now
        )
        val parser = QueryParser()
        val knownPlaces = listOf("New Delhi", "Bengaluru", "Mumbai")

        // Hinglish postposition "me" ("in") must NOT trigger Self
        val diwaliMe = parser.parse("diwali me", listOf(selfPerson, momPerson), knownPlaces)
        assertTrue("diwali me must not filter by Self", diwaliMe.personSlots.isEmpty())

        val yearMe = parser.parse("2024 me", listOf(selfPerson, momPerson), knownPlaces)
        assertTrue("2024 me must not filter by Self", yearMe.personSlots.isEmpty())

        // English "with me" and leading "me and mom" MUST trigger Self
        val withMe = parser.parse("photos with me", listOf(selfPerson, momPerson), knownPlaces)
        val withMeIds = withMe.personSlots.flatMap { it.matchedPersonIds }.toSet()
        assertTrue("photos with me must include Self", selfPerson.id in withMeIds)

        val meAndMom = parser.parse("me and mom", listOf(selfPerson, momPerson), knownPlaces)
        val meAndMomIds = meAndMom.personSlots.flatMap { it.matchedPersonIds }.toSet()
        assertTrue("me and mom must include Self", selfPerson.id in meAndMomIds)
        assertTrue("me and mom must include Mom", momPerson.id in meAndMomIds)

        // Canonical place alias "delhi" -> "New Delhi", "bangalore" -> "Bengaluru"
        val delhi = parser.parse("trip to delhi", listOf(selfPerson), knownPlaces)
        assertEquals("New Delhi", delhi.placeFilter)

        val blr = parser.parse("bangalore cafe", listOf(selfPerson), knownPlaces)
        assertEquals("Bengaluru", blr.placeFilter)
    }

    @Test
    fun embeddingGemmaPromptFormatAndSidecarTimestampVerification() {
        assertEquals(
            "task: search result | query: sunset in Goa",
            EmbeddingGemmaEngine.formatSearchQueryPrompt("sunset in Goa")
        )

        val engine = EmbeddingGemmaEngine(ctx)
        val modelFile = engine.modelFile
        modelFile.parentFile?.mkdirs()
        try {
            java.io.RandomAccessFile(modelFile, "rw").use { raf ->
                raf.setLength(10L * 1024L * 1024L + 1024L)
            }
            val origTime = System.currentTimeMillis() - 60_000L
            modelFile.setLastModified(origTime)
            engine.writeVerifiedSidecar(modelFile, "a".repeat(64))
            assertTrue("Freshly written sidecar must be ready", engine.isModelReady())

            // Tamper lastModified without updating sidecar -> must reject!
            modelFile.setLastModified(origTime + 15_000L)
            assertFalse("Modified model file timestamp must fail isModelReady()", engine.isModelReady())
        } finally {
            modelFile.delete()
            engine.verifiedSidecarFile.delete()
        }
    }

    @Test
    fun pcCompanionGeneratorContainsHardenedProtocolAndNoTrustRemoteCode() {
        val script = PcCompanionScriptGenerator.generateRunnablePythonServer(ctx)
        assertTrue("Must contain /sync/revoke-items endpoint", script.contains("/sync/revoke-items"))
        assertTrue("Must contain EmbeddingGemma document prefix", script.contains("title: none | text:"))
        assertTrue("Must pin compatible numpy==1.26.4", script.contains("numpy==1.26.4"))
        assertFalse("Must never pass trust_remote_code=True", script.contains("trust_remote_code=True"))
    }
}
