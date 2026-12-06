package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.data.db.VideoSegmentEntity
import com.example.search.HybridRanker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AiGallerySqliteRobolectricTest {

    private lateinit var db: GalleryDatabase
    private lateinit var repo: GalleryRepository
    private lateinit var ranker: HybridRanker

    @Before
    fun setUp() {
        db = GalleryDatabase.create(ApplicationProvider.getApplicationContext(), inMemory = true)
        repo = GalleryRepository(db)
        ranker = HybridRanker(repo.dao, repo.ftsManager)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun decidingTest_didiOnABoatOfflineStandalone() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val boatMediaId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_boat_01",
                mediaType = "image",
                visualLabels = "boat, watercraft, river, sky",
                indexTier = "mobile_draft",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/boat_01",
                mediaId = boatMediaId,
                album = "Camera",
                bucketId = "cam_1",
                displayName = "IMG_BOAT.jpg"
            )
        )
        val sisId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-sis", displayName = null, updatedAt = now)
        )
        val faceId = repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-1",
                mediaId = boatMediaId,
                personId = sisId,
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                qualityScore = 0.9f
            )
        )
        repo.dao.updatePerson(repo.dao.getPersonById(sisId)!!.copy(coverFaceId = faceId))

        // One-time naming on phone offline
        repo.nameOrUpdatePerson(sisId, "Ananya", "sister", false, emptyList())

        val timeline = repo.activeTimeline.first()
        val response = ranker.search("didi on a boat", timeline, includeScreenshots = false)
        assertEquals(1, response.results.size)
        assertEquals(boatMediaId, response.results.first().timelineItem.item?.id)
        assertTrue(response.results.first().evidence.seenPeopleLabels.contains("Ananya"))
    }

    @Test
    fun spokenVideoRanksFirstWithSeparateSeenAndHeardEvidence() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val spokenVideoId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_vid_lovely",
                mediaType = "video",
                durationSec = 180.0,
                transcriptStatus = "ready",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/vid_lovely",
                mediaId = spokenVideoId,
                album = "Camera",
                bucketId = "cam_1",
                displayName = "VID_ROHAN.mp4"
            )
        )
        val keyframeSegId = repo.dao.insertVideoSegment(
            VideoSegmentEntity(
                mediaId = spokenVideoId,
                segmentType = "keyframe",
                startSec = 5.0,
                endSec = 6.0
            )
        )
        repo.dao.insertVideoSegment(
            VideoSegmentEntity(
                mediaId = spokenVideoId,
                segmentType = "utterance",
                startSec = 102.0,
                endSec = 106.0,
                transcript = "those were truly lovely days together"
            )
        )
        val broId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-rohan", displayName = "Rohan", relationship = "brother", updatedAt = now)
        )
        repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-rohan",
                mediaId = spokenVideoId,
                personId = broId,
                segmentId = keyframeSegId,
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                qualityScore = 0.85f
            )
        )
        repo.rebuildFtsForMedia(spokenVideoId)

        // Decoy clip without the phrase
        val decoyId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_vid_decoy",
                mediaType = "video",
                durationSec = 60.0,
                visualLabels = "family, outdoors",
                transcriptStatus = "silent",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/vid_decoy",
                mediaId = decoyId,
                album = "Camera",
                bucketId = "cam_1",
                displayName = "VID_DECOY.mp4"
            )
        )
        repo.rebuildFtsForMedia(decoyId)

        val timeline = repo.activeTimeline.first()
        val resp = ranker.search("video of bhaiya telling lovely days", timeline, includeScreenshots = false)
        assertTrue(resp.results.isNotEmpty())
        val top = resp.results.first()
        assertEquals(spokenVideoId, top.timelineItem.item?.id)
        assertEquals(102.0, top.bestTimestampSec ?: -1.0, 0.01)
        assertEquals(102.0, top.evidence.heardAtSec ?: -1.0, 0.01)
        assertEquals(5.0, top.evidence.seenAtSec ?: -1.0, 0.01)
        assertTrue(top.evidence.heardQuote?.contains("lovely days") == true)
    }

    @Test
    fun albumExclusionAtomicallyPurgesFtsReplenishesCoverAndKeepsAuthoredNote() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val secretMediaId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_secret_1",
                mediaType = "image",
                placeName = "अयोध्या",
                caption = "quantumzebra secret document",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/private_1",
                mediaId = secretMediaId,
                volumeName = "external_primary",
                bucketId = "private_docs",
                album = "Private Docs",
                displayName = "doc.jpg"
            )
        )
        val publicMediaId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_public_2",
                mediaType = "image",
                caption = "sunny park",
                indexTier = "pc_hd",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/public_2",
                mediaId = publicMediaId,
                volumeName = "external_primary",
                bucketId = "camera_main",
                album = "Camera",
                displayName = "park.jpg"
            )
        )

        val personId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-ananya", displayName = "Ananya", relationship = "sister", updatedAt = now)
        )
        val secretFaceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-secret", mediaId = secretMediaId, personId = personId, bboxNormJson = "[0,0,0.5,0.5]", qualityScore = 0.99f)
        )
        val publicFaceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-public", mediaId = publicMediaId, personId = personId, bboxNormJson = "[0,0,0.5,0.5]", qualityScore = 0.80f)
        )
        repo.dao.updatePerson(repo.dao.getPersonById(personId)!!.copy(coverFaceId = secretFaceId))

        // Add uniquely worded Memory Note to the private photo
        repo.saveMemoryNote("hash_secret_1", "uniquesecretword777 passport note")
        repo.rebuildFtsForMedia(secretMediaId)
        repo.rebuildFtsForMedia(publicMediaId)

        // Verify searchable before exclusion (including Devanagari)
        assertTrue(repo.ftsManager.search(listOf("uniquesecretword777")).isNotEmpty())
        assertTrue(repo.ftsManager.search(listOf("अयोध्या")).isNotEmpty())

        // Exclude Private Docs
        repo.excludeAlbum("dev1", "external_primary", "private_docs", "Private Docs", purgeDerivedData = true)

        // 1. Zero FTS hits for unique secret word or caption
        assertEquals(0, repo.ftsManager.countRowsForMedia(secretMediaId))
        assertTrue(repo.ftsManager.search(listOf("uniquesecretword777")).isEmpty())
        assertTrue(repo.ftsManager.search(listOf("quantumzebra")).isEmpty())
        // 2. Cover face automatically switched from excluded secretFaceId to eligible publicFaceId
        val updatedPerson = repo.dao.getPersonById(personId)!!
        assertNotEquals(secretFaceId, updatedPerson.coverFaceId)
        assertEquals(publicFaceId, updatedPerson.coverFaceId)
        // 3. Original copy & authored Memory Note survive intact
        assertNotNull(repo.dao.getMediaCopyByUri("content://test/private_1"))
        assertEquals("uniquesecretword777 passport note", repo.dao.getMemoryNote("hash_secret_1")?.body)
    }

    @Test
    fun copyScopedRemovalDoesNotHideDuplicateCopyOfSameHash() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val mediaId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "hash_dup_1", mediaType = "image", caption = "shared photo", indexTier = "pc_hd", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://test/copy_a", mediaId = mediaId, album = "Camera", bucketId = "b1"))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://test/copy_b", mediaId = mediaId, album = "Favorites", bucketId = "b2"))
        repo.rebuildFtsForMedia(mediaId)

        // Remove Copy A from AI Gallery
        repo.removeCopyFromApp("content://test/copy_a")

        val active = repo.activeTimeline.first()
        assertEquals(1, active.size)
        assertEquals("content://test/copy_b", active.first().copy.mobileUri)
        assertTrue(repo.ftsManager.search(listOf("shared")).isNotEmpty())
    }

    @Test
    fun clearedNoteIsNotResurrectedByOlderBackupRestore() = runTest {
        val now = "2026-12-05T10:00:00Z"
        repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "hash_note_rev", mediaType = "image", indexTier = "pc_hd", updatedAt = now)
        )
        repo.saveMemoryNote("hash_note_rev", "Original story")
        val backupMgr = BackupRestoreManager(repo)
        val olderBackupJson = backupMgr.exportBackupJson("dev1")

        // User explicitly clears note (advances revision from 1 -> 2 with empty body)
        repo.clearMemoryNote("hash_note_rev")
        assertEquals("", repo.dao.getMemoryNote("hash_note_rev")?.body)
        assertEquals(2, repo.dao.getMemoryNote("hash_note_rev")?.revision)

        // Re-importing older backup must NOT resurrect the cleared note!
        val preview = backupMgr.previewRestore(olderBackupJson).getOrThrow()
        backupMgr.applyRestore(preview).getOrThrow()
        assertEquals("", repo.dao.getMemoryNote("hash_note_rev")?.body)
        assertEquals(2, repo.dao.getMemoryNote("hash_note_rev")?.revision)
    }

    @Test
    fun mergePeopleAndUndoSurvivesCleanly() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val m1 = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h1", mediaType = "image", indexTier = "pc_hd", updatedAt = now))
        val m2 = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h2", mediaType = "image", indexTier = "pc_hd", updatedAt = now))
        val p1 = repo.dao.insertPerson(PersonEntity(personUuid = "u1", displayName = "Ananya", updatedAt = now))
        val p2 = repo.dao.insertPerson(PersonEntity(personUuid = "u2", displayName = "Anu", updatedAt = now))
        repo.dao.insertFace(FaceEntity(faceUuid = "f1", mediaId = m1, personId = p1, bboxNormJson = "[0,0,0.4,0.4]"))
        repo.dao.insertFace(FaceEntity(faceUuid = "f2", mediaId = m2, personId = p2, bboxNormJson = "[0,0,0.4,0.4]"))

        val editUuid = repo.mergePeople(p1, listOf(p2))
        assertNull(repo.dao.getPersonById(p2))
        assertEquals(2, repo.dao.getFacesForPerson(p1).size)

        val undone = repo.undoEdit(editUuid)
        assertTrue(undone)
        assertNotNull(repo.dao.getPersonById(p2))
        assertEquals(1, repo.dao.getFacesForPerson(p1).size)
        assertEquals(1, repo.dao.getFacesForPerson(p2).size)
    }

    @Test
    fun pcDeltaIngestsOcrMoodAndEmbeddingGemmaVectorsAndExclusionPurgesThem() = runTest {
        val now = "2026-12-05T10:00:00Z"
        val billMediaId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_haldiram_bill",
                mediaType = "image",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/bill_01",
                mediaId = billMediaId,
                volumeName = "external_primary",
                bucketId = "bills_bucket",
                album = "Private Bills",
                displayName = "IMG_BILL.jpg"
            )
        )

        val itemVec = com.example.ai.EmbeddingGemmaEngine.truncateAndNormalize(
            FloatArray(256) { idx -> if (idx < 32) 1.0f else 0.0f },
            256
        )
        val itemVecB64 = com.example.ai.EmbeddingGemmaEngine.floatArrayToBase64(itemVec)

        val deltaJson = """
            {
              "items": [
                {
                  "file_hash": "hash_haldiram_bill",
                  "place_name": "Jaipur",
                  "caption": "Family dinner table with printed bill",
                  "visual_labels": "restaurant, food, bill, receipt",
                  "ocr_text": "Haldiram Sweets & Restaurant | GST Invoice | Total ₹850",
                  "mood_tags": "smiling, happy",
                  "embedding_model": "google/embeddinggemma-2",
                  "embedding_revision": "embeddinggemma-2-multimodal-v1",
                  "embedding_dims": 256,
                  "embedding_b64": "$itemVecB64"
                }
              ]
            }
        """.trimIndent()

        val pcClient = com.example.sync.PcSyncClient(ApplicationProvider.getApplicationContext(), repo)
        val committed = pcClient.commitDeltaAtomically("batch_v2", "dev1", "a".repeat(64), org.json.JSONObject(deltaJson))
        assertEquals(1, committed.upgradedCount)

        val storedEmbeddings = repo.dao.getEmbeddingsForMedia(billMediaId)
        assertEquals(1, storedEmbeddings.size)
        assertEquals("google/embeddinggemma-2", storedEmbeddings.first().modelId)
        assertEquals(256, storedEmbeddings.first().dims)

        val timeline = repo.activeTimeline.first()

        // 1. Exact OCR search ("Haldiram")
        val ocrResp = ranker.search("Haldiram", timeline, includeScreenshots = false)
        assertEquals(1, ocrResp.results.size)
        assertTrue(ocrResp.results.first().evidence.matchedVisualOrNote?.startsWith("Text in photo:") == true)

        // 2. Conservative mood search ("happy")
        val moodResp = ranker.search("happy", timeline, includeScreenshots = false)
        assertEquals(1, moodResp.results.size)
        assertTrue(moodResp.results.first().evidence.matchedVisualOrNote?.startsWith("Expression:") == true)

        // 3. Semantic vector-only search (no keyword overlap, matched by EmbeddingGemma 2 MRL cosine)
        val vecResp = ranker.search(
            rawQuery = "sweetmithai celebration",
            activeTimeline = timeline,
            includeScreenshots = false,
            queryVectorOverride = itemVec
        )
        assertEquals(1, vecResp.results.size)
        assertEquals(billMediaId, vecResp.results.first().timelineItem.item?.id)
        assertTrue(vecResp.results.first().evidence.matchedVisualOrNote?.startsWith("Smart match") == true)

        // 4. Excluding album with purge wipes media_embeddings, ocrText, moodTags, and FTS
        repo.excludeAlbum("dev1", "external_primary", "bills_bucket", "Private Bills", purgeDerivedData = true)
        assertTrue(repo.dao.getEmbeddingsForMedia(billMediaId).isEmpty())
        assertEquals(0, repo.ftsManager.countRowsForMedia(billMediaId))
        val purgedItem = repo.dao.getMediaItemById(billMediaId)!!
        assertEquals("", purgedItem.ocrText)
        assertEquals("", purgedItem.moodTags)
    }

    @Test
    fun pcProtocolV2TriggerPayloadAndQrParser() {
        val pcClient = com.example.sync.PcSyncClient(ApplicationProvider.getApplicationContext(), repo)
        val pc = com.example.data.db.PairedPcEntity(
            pcId = "pc_v2",
            pcName = "Home PC",
            hostHint = "192.168.1.25",
            port = 8443,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_abc123",
            videoUploadMode = "original"
        )
        val scope = com.example.sync.AuthorizedSyncScope(
            eligibleCopies = emptyList(),
            itemsToUpload = emptyList(),
            authorizedFileHashes = emptySet(),
            authorizedMediaIds = emptySet(),
            peopleEdits = listOf(
                PersonEntity(
                    id = 1L,
                    personUuid = "u-ananya",
                    displayName = "Ananya",
                    relationship = "sister",
                    updatedAt = "2026-12-05T10:00:00Z"
                )
            ),
            noteEdits = emptyList(),
            correctionEdits = emptyList()
        )
        val payload = pcClient.buildTriggerUpgradePayload("batch_99", pc, scope).toString()
        assertTrue(payload.contains("\"batch_id\":\"batch_99\""))
        assertTrue(payload.contains("\"display_name\":\"Ananya\""))
        assertTrue(payload.contains("\"video_upload_mode\":\"original\""))
    }

    @Test
    fun qualityTierCountsAndPcHdUpgradePreservesPhoneUserEdits() = runTest {
        val now = "2026-12-05T10:00:00Z"
        // 1. Phone-draft photo (low-tier phone OCR/labels + user memory note + locked face)
        val draftId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_phone_draft_upgrade",
                mediaType = "image",
                visualLabels = "food, table",
                ocrText = "Haldiram",
                indexTier = "mobile_draft",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/draft_01",
                mediaId = draftId,
                volumeName = "external_primary",
                bucketId = "camera_bucket",
                album = "Camera",
                displayName = "IMG_001.jpg"
            )
        )
        repo.saveMemoryNote("hash_phone_draft_upgrade", "Mom's birthday dinner")
        val personId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-mom", displayName = "Mom", relationship = "mother", updatedAt = now)
        )
        val faceId = repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-mom-1",
                mediaId = draftId,
                personId = personId,
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                manualLock = true
            )
        )
        repo.reassignFace(faceId, personId)

        // 2. Pending photo
        val pendingId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_pending_item",
                mediaType = "image",
                indexTier = "pending_pc_sync",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/pending_01",
                mediaId = pendingId,
                volumeName = "external_primary",
                bucketId = "camera_bucket",
                album = "Camera",
                displayName = "IMG_002.jpg"
            )
        )

        // Verify live quality counts and missing-embeddings query before PC upgrade
        val beforeCounts = repo.qualityCounts.first()
        assertEquals(2, beforeCounts.totalEligible)
        assertEquals(0, beforeCounts.pcHdCount)
        assertEquals(1, beforeCounts.mobileDraftCount)
        assertEquals(1, beforeCounts.pendingCount)
        assertEquals(2, repo.dao.getMediaItemsMissingEmbeddings().size)

        // 3. Home PC upgrades draftId from mobile_draft -> pc_hd
        val pcVec = com.example.ai.EmbeddingGemmaEngine.truncateAndNormalize(FloatArray(768) { 0.25f }, 768)
        val pcVecB64 = com.example.ai.EmbeddingGemmaEngine.floatArrayToBase64(pcVec)
        val deltaJson = """
            {
              "items": [
                {
                  "file_hash": "hash_phone_draft_upgrade",
                  "caption": "Family celebrating birthday at Haldiram restaurant table",
                  "visual_labels": "restaurant, birthday dinner, sweets, family",
                  "ocr_text": "Haldiram Sweets & Restaurant | GST Total ₹1250",
                  "embedding_model": "google/embeddinggemma-2",
                  "embedding_revision": "embeddinggemma-2-multimodal-v1",
                  "embedding_dims": 768,
                  "embedding_b64": "$pcVecB64"
                }
              ]
            }
        """.trimIndent()
        val pcClient = com.example.sync.PcSyncClient(ApplicationProvider.getApplicationContext(), repo)
        assertEquals(1, pcClient.commitDeltaAtomically("batch_hd", "dev1", "b".repeat(64), org.json.JSONObject(deltaJson)).upgradedCount)

        // Verify upgraded to pc_hd, counts updated, missing embeddings dropped to 1, and user edits survived!
        val upgraded = repo.dao.getMediaItemById(draftId)!!
        assertEquals("pc_hd", upgraded.indexTier)
        assertTrue(upgraded.caption!!.contains("Haldiram restaurant"))
        assertEquals("Mom's birthday dinner", repo.dao.getMemoryNote("hash_phone_draft_upgrade")?.body)
        val facesAfter = repo.dao.getFacesForMedia(draftId)
        assertEquals(personId, facesAfter.first().personId)
        assertTrue(facesAfter.first().manualLock)

        val afterCounts = repo.qualityCounts.first()
        assertEquals(1, afterCounts.pcHdCount)
        assertEquals(0, afterCounts.mobileDraftCount)
        assertEquals(1, afterCounts.pendingCount)
        assertEquals(1, repo.dao.getMediaItemsMissingEmbeddings().size)
    }
}
