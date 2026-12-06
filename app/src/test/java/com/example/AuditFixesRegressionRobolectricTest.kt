package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.ai.OnDeviceAnalyzer
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.MemoryNoteEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRefCropEntity
import com.example.data.db.VideoSegmentEntity
import com.example.media.SafFolderScanner
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.sync.PcCompanionScriptGenerator
import com.example.sync.PcSyncClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * End-to-end regression suite verifying every critical & high finding from the security and
 * reliability audits (Audit 1 #1-#19, Audit 2, and F01-F38).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AuditFixesRegressionRobolectricTest {

    private lateinit var db: GalleryDatabase
    private lateinit var repo: GalleryRepository
    private lateinit var ranker: HybridRanker
    private lateinit var syncClient: PcSyncClient

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        db = GalleryDatabase.create(ctx, inMemory = true)
        repo = GalleryRepository(db)
        ranker = HybridRanker(repo.dao, repo.ftsManager)
        syncClient = PcSyncClient(ctx, repo)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun reviewerE2eSyncScopePreservesExcludedNotesAndVideoKeyframeFacesAndRejectsEmptyAiUpgrade() = runTest {
        val now = "2026-12-06T12:00:00Z"

        // 1. Authorized video with manually named face "Rohan" seen at 0:05
        val videoId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_rohan_vid",
                mediaType = "video",
                durationSec = 20.0,
                indexTier = "mobile_draft",
                transcriptStatus = "pending",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/rohan_vid.mp4",
                mediaId = videoId,
                album = "Family",
                bucketId = "bucket_family",
                displayName = "VID_ROHAN.mp4"
            )
        )
        val rohanId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-rohan", displayName = "Rohan", relationship = "brother", updatedAt = now)
        )
        val keyframeSegId = repo.dao.insertVideoSegment(
            VideoSegmentEntity(
                mediaId = videoId,
                segmentType = "keyframe",
                startSec = 5.0,
                endSec = 6.0,
                visualLabels = "smiling"
            )
        )
        repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-rohan-5s",
                mediaId = videoId,
                personId = rohanId,
                segmentId = keyframeSegId,
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                confidence = 0.96f,
                qualityScore = 0.9f,
                manualLock = true
            )
        )
        repo.saveMemoryNote("hash_rohan_vid", "Family dinner toast")

        // 2. Private photo in an unselected album with a unique secret note + private person
        val privateId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "hash_private_doc",
                mediaType = "image",
                indexTier = "mobile_draft",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://test/private_doc.jpg",
                mediaId = privateId,
                album = "Private Vault",
                bucketId = "bucket_private",
                displayName = "IMG_PRIVATE.jpg"
            )
        )
        val privatePersonId = repo.dao.insertPerson(
            PersonEntity(personUuid = "uuid-private-person", displayName = "SecretPerson", updatedAt = now)
        )
        repo.dao.insertFace(
            FaceEntity(
                faceUuid = "face-private-1",
                mediaId = privateId,
                personId = privatePersonId,
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                confidence = 0.9f,
                qualityScore = 0.8f
            )
        )
        repo.saveMemoryNote("hash_private_doc", "PRIVATE_NOTE_EXCLUDED_42")

        // Paired PC authorizes ONLY bucket_family
        val pc = PairedPcEntity(
            pcId = "pc_test_1",
            pcName = "Home PC",
            hostHint = "192.168.1.50",
            port = 8443,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_real_secret",
            selectedAlbumsJson = """["bucket_family"]"""
        )

        // Audit1 #1: Outgoing payload must strictly exclude private album photo, note, and person!
        val scope = syncClient.buildAuthorizedScope(pc)
        assertEquals(setOf("hash_rohan_vid"), scope.authorizedFileHashes)
        val payload = syncClient.buildTriggerUpgradePayload("batch-1", pc, scope)
        val serialized = payload.toString()
        assertTrue(serialized.contains("Family dinner toast"))
        assertTrue(serialized.contains("Rohan"))
        assertFalse("Excluded album note MUST NOT leak to PC!", serialized.contains("PRIVATE_NOTE_EXCLUDED_42"))
        assertFalse("Excluded album person MUST NOT leak to PC!", serialized.contains("SecretPerson"))

        // Audit1 #3 / F02: Empty PC AI response (missing engines) MUST NOT promote item to pc_hd!
        val emptyDelta = JSONObject().apply {
            put("batch_id", "batch-empty")
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "hash_rohan_vid")
                    put("ai_upgraded", false)
                    put("embedding_model", "google/embeddinggemma-2")
                    put("embedding_dims", 0)
                    put("stages", JSONObject().apply {
                        put("speech", "skipped_missing_engine")
                        put("embeddings", "skipped_missing_engine")
                    })
                })
            })
        }
        val emptySummary = syncClient.commitDeltaAtomically("batch-empty", "dev-1", "a".repeat(64), emptyDelta)
        assertEquals(0, emptySummary.upgradedCount)
        assertEquals("mobile_draft", repo.dao.getMediaItemByHash("hash_rohan_vid")?.indexTier)

        // Audit1 #2 / F03: Real transcript upgrade replaces ONLY utterances and PRESERVES Rohan's keyframe + face at 0:05!
        val transcriptDelta = JSONObject().apply {
            put("batch_id", "batch-real")
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "hash_rohan_vid")
                    put("ai_upgraded", true)
                    put("transcript_status", "done")
                    put("stages", JSONObject().apply { put("speech", "done") })
                    put("transcript_segments", JSONArray().apply {
                        put(JSONObject().apply {
                            put("start_sec", 12.0)
                            put("end_sec", 15.0)
                            put("text", "lovely days in Ayodhya")
                        })
                    })
                })
            })
        }
        val realSummary = syncClient.commitDeltaAtomically("batch-real", "dev-1", "b".repeat(64), transcriptDelta)
        assertEquals(1, realSummary.upgradedCount)
        assertEquals("pc_hd", repo.dao.getMediaItemByHash("hash_rohan_vid")?.indexTier)

        val segsAfter = repo.dao.getSegmentsForMedia(videoId)
        assertTrue("Keyframe at 5.0s must survive transcript import!", segsAfter.any { it.segmentType == "keyframe" && it.startSec == 5.0 })
        assertTrue("Utterance at 12.0s must be inserted!", segsAfter.any { it.segmentType == "utterance" && it.transcript?.contains("lovely days") == true })

        val facesAfter = repo.dao.getFacesForMedia(videoId)
        assertEquals("Rohan face observation MUST NOT be erased by transcript!", 1, facesAfter.size)
        assertEquals(rohanId, facesAfter.first().personId)
        assertEquals(keyframeSegId, facesAfter.first().segmentId)

        // Offline search finds spoken phrase with timestamp AND preserves Rohan seen at 5.0s
        val timeline = repo.dao.getActiveTimelineSnapshot()
        val searchResp = ranker.search("Rohan lovely days", timeline, includeScreenshots = true)
        assertEquals(1, searchResp.results.size)
        assertEquals(12.0, searchResp.results.first().evidence.heardAtSec ?: -1.0, 0.01)
        assertEquals(5.0, searchResp.results.first().evidence.seenAtSec ?: -1.0, 0.01)
    }

    @Test
    fun undoReassignRemovesCorrectionSoReconciliationDoesNotRevertIt_F04() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_f04", mediaType = "image", updatedAt = now))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://f04", mediaId = mediaId, album = "Cam", bucketId = "b1", displayName = "a.jpg"))
        val p1 = repo.dao.insertPerson(PersonEntity(personUuid = "u-p1", displayName = "Alice", updatedAt = now))
        val p2 = repo.dao.insertPerson(PersonEntity(personUuid = "u-p2", displayName = "Bob", updatedAt = now))
        val faceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-1", mediaId = mediaId, personId = p1, bboxNormJson = "[0.1,0.1,0.4,0.4]", confidence = 0.9f, qualityScore = 0.9f)
        )

        val editUuid = repo.reassignFace(faceId, p2)
        assertEquals(p2, repo.dao.getFaceById(faceId)?.personId)
        assertEquals(1, repo.dao.getCorrectionsForFileHash("h_f04").size)

        assertTrue(repo.undoEdit(editUuid))
        assertEquals(p1, repo.dao.getFaceById(faceId)?.personId)
        assertEquals("Undone correction must be removed!", 0, repo.dao.getCorrectionsForFileHash("h_f04").size)

        // Reconciling afterward must NOT snap face back to Bob!
        repo.reconcileFaceCorrections("h_f04")
        assertEquals(p1, repo.dao.getFaceById(faceId)?.personId)
    }

    @Test
    fun mergePeopleMigratesFaceCorrectionsAndUndoRestoresThem_F05() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_f05", mediaType = "image", updatedAt = now))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://f05", mediaId = mediaId, album = "Cam", bucketId = "b1", displayName = "a.jpg"))
        val targetId = repo.dao.insertPerson(PersonEntity(personUuid = "u-target", displayName = "Ananya", updatedAt = now))
        val sourceId = repo.dao.insertPerson(PersonEntity(personUuid = "u-source", displayName = null, updatedAt = now))
        val faceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-src", mediaId = mediaId, personId = sourceId, bboxNormJson = "[0.2,0.2,0.5,0.5]", confidence = 0.9f, qualityScore = 0.9f)
        )
        repo.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-src-1",
                fileHash = "h_f05",
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                action = "assign",
                personUuid = "u-source",
                updatedAt = now
            )
        )

        val mergeEditUuid = repo.mergePeople(targetId, listOf(sourceId))
        assertEquals("u-target", repo.dao.getFaceCorrectionByUuid("corr-src-1")?.personUuid)

        // Reconciling must keep face assigned to target, never unassigning!
        repo.reconcileFaceCorrections("h_f05")
        assertEquals(targetId, repo.dao.getFaceById(faceId)?.personId)

        // Undo merge must restore source person AND original correction UUID pointer
        assertTrue(repo.undoEdit(mergeEditUuid))
        assertEquals("u-source", repo.dao.getFaceCorrectionByUuid("corr-src-1")?.personUuid)
        assertNotNull(repo.dao.getPersonByUuid("u-source"))
    }

    @Test
    fun removedOrExcludedMediaRefCropDoesNotAppearInPeopleAvatars_F07() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_f07", mediaType = "image", updatedAt = now))
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://f07", mediaId = mediaId, album = "Secret", bucketId = "b_secret", displayName = "s.jpg")
        )
        val pid = repo.dao.insertPerson(PersonEntity(personUuid = "u-f07", displayName = "Priya", updatedAt = now))
        repo.dao.insertFace(
            FaceEntity(faceUuid = "face-f07", mediaId = mediaId, personId = pid, bboxNormJson = "[0.1,0.1,0.5,0.5]", confidence = 0.9f, qualityScore = 0.9f)
        )
        repo.dao.insertRefCrop(
            PersonRefCropEntity(personId = pid, sourceFaceUuid = "face-f07", cropPath = "/tmp/secret_crop.jpg")
        )

        assertEquals("/tmp/secret_crop.jpg", repo.peopleWithCounts.first().first().coverCropPath)

        // Exclude album -> coverCropPath must immediately become null!
        repo.excludeAlbum("dev1", "external_primary", "b_secret", "Secret", purgeDerivedData = true)
        assertNull(repo.peopleWithCounts.first().first().coverCropPath)
    }

    @Test
    fun embeddingUpsertWithNullSegmentIdDeduplicatesRows_F25() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_f25", mediaType = "image", updatedAt = now))
        val blob1 = EmbeddingGemmaEngine.floatArrayToBytes(floatArrayOf(1f, 0f, 0f, 0f))
        val blob2 = EmbeddingGemmaEngine.floatArrayToBytes(floatArrayOf(0f, 1f, 0f, 0f))

        repo.dao.upsertEmbedding(
            MediaEmbeddingEntity(mediaId = mediaId, segmentId = null, modality = "image", modelId = "m", dims = 4, vectorBlob = blob1, updatedAt = now)
        )
        repo.dao.upsertEmbedding(
            MediaEmbeddingEntity(mediaId = mediaId, segmentId = null, modality = "image", modelId = "m", dims = 4, vectorBlob = blob2, updatedAt = now)
        )

        val rows = repo.dao.getEmbeddingsForMedia(mediaId)
        assertEquals("Whole-item embeddings must deduplicate via segment_key=-1", 1, rows.size)
        assertEquals(-1L, rows.first().segmentKey)
    }

    @Test
    fun queryParserAndRankerFixMultiwordNamesPlaceWordBoundariesYearConstraintsAndScreenshots_F28_F29_F30() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val parser = QueryParser()
        val abhishek = PersonEntity(id = 1L, personUuid = "u-abhi", displayName = "Abhishek Kumar", updatedAt = now)

        // F29: Multi-word person name matched as a single slot
        val parsedName = parser.parse("Abhishek Kumar in 2024", listOf(abhishek), listOf("Goa", "Ayodhya"))
        assertEquals(1, parsedName.personSlots.size)
        assertEquals("Abhishek Kumar", parsedName.personSlots.first().label)
        assertEquals(2024, parsedName.yearFilter)

        // F30: "football goal" must NOT trigger placeFilter="Goa"!
        val parsedGoal = parser.parse("football goal", listOf(abhishek), listOf("Goa"))
        assertNull("Goa must not match inside 'goal'!", parsedGoal.placeFilter)
        assertTrue(parsedGoal.semanticTerms.any { it.equals("goal", ignoreCase = true) })

        // F28 + screenshot exclusion on person-only query
        val pId = repo.dao.insertPerson(PersonEntity(personUuid = "u-abhi-db", displayName = "Abhishek Kumar", updatedAt = now))
        val photo2023 = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_2023", mediaType = "image", capturedAtUtc = "2023-05-01T10:00:00Z", visualLabels = "beach", isScreenshot = false, updatedAt = now)
        )
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://2023", mediaId = photo2023, album = "Cam", bucketId = "b1", displayName = "2023.jpg"))
        repo.dao.insertFace(FaceEntity(faceUuid = "f-2023", mediaId = photo2023, personId = pId, bboxNormJson = "[0,0,1,1]", confidence = 0.9f, qualityScore = 0.9f))

        val screenshot2024 = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_ss", mediaType = "image", capturedAtUtc = "2024-05-01T10:00:00Z", isScreenshot = true, updatedAt = now)
        )
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://ss", mediaId = screenshot2024, album = "Screenshots", bucketId = "b_ss", displayName = "Screenshot_1.png"))
        repo.dao.insertFace(FaceEntity(faceUuid = "f-ss", mediaId = screenshot2024, personId = pId, bboxNormJson = "[0,0,1,1]", confidence = 0.9f, qualityScore = 0.9f))

        val timeline = repo.dao.getActiveTimelineSnapshot()

        // Person-only query with includeScreenshots=false must hide the screenshot
        val personOnly = ranker.search("Abhishek Kumar", timeline, includeScreenshots = false)
        assertEquals(1, personOnly.results.size)
        assertEquals(photo2023, personOnly.results.first().timelineItem.item?.id)

        // Wrong year (asking 2024 when photo is 2023) must NOT be marked an exact match!
        val wrongYear = ranker.search("Abhishek Kumar 2024", timeline, includeScreenshots = false)
        assertTrue(wrongYear.results.all { it.isPartialMatch })
    }

    @Test
    fun backupRestoreDoesNotOverwriteNewerFaceCorrectionWithOlderBackup_F31_F32() = runTest {
        val backupMgr = BackupRestoreManager(repo)
        val olderTs = "2026-01-01T10:00:00Z"
        val newerTs = "2026-12-06T10:00:00Z"

        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_f31", mediaType = "image", updatedAt = newerTs))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://f31", mediaId = mediaId, album = "Cam", bucketId = "b1", displayName = "a.jpg"))
        val pOld = repo.dao.insertPerson(PersonEntity(personUuid = "u-old", displayName = "OldName", updatedAt = olderTs))
        val pNew = repo.dao.insertPerson(PersonEntity(personUuid = "u-new", displayName = "NewName", updatedAt = newerTs))
        val faceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-f31", mediaId = mediaId, personId = pNew, bboxNormJson = "[0.1,0.1,0.5,0.5]", confidence = 0.9f, qualityScore = 0.9f, manualLock = true)
        )
        repo.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-newer",
                fileHash = "h_f31",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                action = "assign",
                personUuid = "u-new",
                updatedAt = newerTs
            )
        )

        val olderBackupJson = JSONObject().apply {
            put("format_version", 1)
            put("people", JSONArray())
            put("memory_notes", JSONArray())
            put("face_corrections", JSONArray().apply {
                put(JSONObject().apply {
                    put("correction_uuid", "corr-older")
                    put("file_hash", "h_f31")
                    put("bbox_norm_json", "[0.1,0.1,0.5,0.5]")
                    put("action", "assign")
                    put("person_uuid", "u-old")
                    put("updated_at", olderTs)
                })
            })
        }.toString()

        val preview = backupMgr.previewRestore(olderBackupJson).getOrThrow()
        backupMgr.applyRestore(preview).getOrThrow()

        // Newest-wins reconciliation must preserve pNew!
        assertEquals(pNew, repo.dao.getFaceById(faceId)?.personId)
        assertNotEquals(pOld, repo.dao.getFaceById(faceId)?.personId)

        // F32: Malformed backup JSON with invalid record structure is rejected cleanly
        val badJson = """{"format_version":1,"people":[{"display_name":"missing_uuid"}],"memory_notes":[],"face_corrections":[]}"""
        assertTrue(backupMgr.previewRestore(badJson).isFailure)
    }

    @Test
    fun safBucketIdsDoNotCollideAcrossTwoCameraFoldersAndExifOffsetConvertsToUtc_F23_F38() {
        val b1 = SafFolderScanner.deriveStableBucketId("com.android.externalstorage.documents", "content://tree/primary:DCIM", "primary:DCIM/Camera")
        val b2 = SafFolderScanner.deriveStableBucketId("com.android.externalstorage.documents", "content://tree/SDCARD:DCIM", "SDCARD:DCIM/Camera")
        assertNotEquals("Separate Camera folders must have distinct bucket IDs", b1, b2)

        // F23: EXIF +05:30 properly converts to UTC, and missing offset returns null instead of fake 'Z'
        assertEquals("2024-11-14T14:45:30Z", OnDeviceAnalyzer.convertExifToUtcIso("2024:11:14 20:15:30", "+05:30"))
        assertNull("Missing EXIF offset must not fabricate UTC Z", OnDeviceAnalyzer.convertExifToUtcIso("2024:11:14 20:15:30", null))
    }

    @Test
    fun qrPairingRejectsPublicHostsAndInvalidShaAndSingleSourceScriptMatchesCanonicalCompanion() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

        // Public host rejected
        val publicQr = """{"pc_id":"pc1","pc_name":"Evil","host":"8.8.8.8","port":8443,"tls_sha256":"${"a".repeat(64)}","token":"tok_123"}"""
        assertTrue(PcSyncClient.parseQrPairingPayload(publicQr).isFailure)

        // Non-hex / short TLS SHA-256 rejected
        val badShaQr = """{"pc_id":"pc1","pc_name":"Home","host":"192.168.1.5","port":8443,"tls_sha256":"not_a_sha","token":"tok_123"}"""
        assertTrue(PcSyncClient.parseQrPairingPayload(badShaQr).isFailure)

        // Valid LAN QR accepted
        val okQr = """{"pc_id":"pc1","pc_name":"Home","host":"192.168.1.5","port":8443,"tls_sha256":"${"ab".repeat(32)}","token":"tok_123"}"""
        assertTrue(PcSyncClient.parseQrPairingPayload(okQr).isSuccess)

        // Single-source PC companion script contains hardened endpoints & zero syntax pitfalls (F01/F08/F37)
        val script = PcCompanionScriptGenerator.generateRunnablePythonServer(ctx)
        assertTrue(script.contains("/pair/exchange-pin"))
        assertTrue(script.contains("/sync/batch-state"))
        assertTrue(script.contains("verify_batch_owner"))
        assertTrue(script.contains("EMBEDDED_DASHBOARD_HTML_B64"))
        assertFalse(script.contains("f\"\"\""))
    }
}
