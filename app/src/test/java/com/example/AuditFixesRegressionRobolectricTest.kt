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
        val afterUndoCorrs = repo.dao.getCorrectionsForFileHash("h_f04")
        assertEquals("Undone correction must remain as a durable reverted tombstone (R05)!", 1, afterUndoCorrs.size)
        assertEquals("reverted", afterUndoCorrs.first().status)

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

        // Single-source PC companion script contains hardened endpoints & zero syntax pitfalls (F01/F08/F37/R01/R06/R12)
        val script = PcCompanionScriptGenerator.generateRunnablePythonServer(ctx)
        assertTrue(script.contains("/pair/exchange-pin"))
        assertTrue(script.contains("/sync/batch-state"))
        assertTrue(script.contains("verify_batch_owner"))
        assertTrue(script.contains("EMBEDDED_DASHBOARD_HTML_B64"))
        assertTrue(script.contains("embeddinggemma-2-multimodal-v1"))
        assertTrue(script.contains("_run_external_ai_worker"))
        assertTrue(script.contains("acked_digest"))
        assertFalse("Legacy incompatible text encoder must be completely absent!", script.contains("paraphrase-multilingual-mpnet-base-v2"))
        assertFalse(script.contains("f\"\"\""))
    }

    @Test
    fun incompatibleModelRevisionRejectedOnImportAndIgnoredByHybridRanker_R01() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mediaId = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_r01_bad", mediaType = "image", indexTier = "mobile_draft", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://r01_bad", mediaId = mediaId, album = "Cam", bucketId = "b1", displayName = "r01.jpg")
        )

        val vec = EmbeddingGemmaEngine.truncateAndNormalize(FloatArray(256) { if (it < 16) 1f else 0f }, 256)
        val vecB64 = EmbeddingGemmaEngine.floatArrayToBase64(vec)

        // 1. Unversioned / wrong-revision PC delta vector MUST be rejected and NOT promote to pc_hd!
        val badDelta = JSONObject().apply {
            put("batch_id", "batch-bad-rev")
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "h_r01_bad")
                    put("ai_upgraded", true)
                    put("embedding_model", "google/embeddinggemma-2")
                    put("embedding_revision", "paraphrase-mpnet-legacy")
                    put("embedding_dims", 256)
                    put("embedding_b64", vecB64)
                })
            })
        }
        val res = syncClient.commitDeltaAtomically("batch-bad-rev", "dev-1", "c".repeat(64), badDelta)
        assertEquals(0, res.upgradedCount)
        assertTrue("Incompatible vector must not be stored", repo.dao.getEmbeddingsForMedia(mediaId).isEmpty())
        assertEquals("mobile_draft", repo.dao.getMediaItemById(mediaId)?.indexTier)

        // 2. Even if an incompatible revision row existed in SQLite, HybridRanker must ignore it!
        repo.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = mediaId,
                segmentId = null,
                modality = "image",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = "legacy-unverified",
                dims = 256,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                updatedAt = now
            )
        )
        val timeline = repo.dao.getActiveTimelineSnapshot()
        val resp = ranker.search("unrelatedsemanticprobe", timeline, includeScreenshots = true, queryVectorOverride = vec)
        assertTrue("Incompatible embedding revision must never score in HybridRanker!", resp.results.isEmpty())
    }

    @Test
    fun partialPcUpgradeIsRetryableAndPreservesManualSpokenCaptions_R02_R03() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val videoId = repo.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "h_r02_r03",
                mediaType = "video",
                durationSec = 30.0,
                indexTier = "mobile_draft",
                transcriptStatus = "pending",
                updatedAt = now
            )
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://r02_r03.mp4", mediaId = videoId, album = "Family", bucketId = "b_fam", displayName = "clip.mp4")
        )
        // User manually authored a spoken caption on phone
        repo.addOrUpdateVideoUtterance(videoId, 2.0, 5.0, "My manual family caption")

        // PC returns speech=done but embedding=failed (partial success!)
        val partialDelta = JSONObject().apply {
            put("batch_id", "batch-partial")
            put("items", JSONArray().apply {
                put(JSONObject().apply {
                    put("file_hash", "h_r02_r03")
                    put("ai_upgraded", true)
                    put("all_required_stages_ok", false)
                    put("transcript_status", "done")
                    put("stages", JSONObject().apply {
                        put("speech", "done")
                        put("embedding", "failed")
                    })
                    put("utterances", JSONArray().apply {
                        put(JSONObject().apply {
                            put("start_sec", 10.0)
                            put("end_sec", 14.0)
                            put("transcript", "PC whisper transcript line")
                        })
                    })
                })
            })
        }

        val summary = syncClient.commitDeltaAtomically("batch-partial", "dev-1", "d".repeat(64), partialDelta)
        assertEquals(0, summary.upgradedCount)
        assertEquals(1, summary.partialCount)
        assertEquals("pc_partial", repo.dao.getMediaItemById(videoId)?.indexTier)

        // Manual caption MUST survive PC transcript import!
        val segs = repo.dao.getSegmentsForMedia(videoId)
        assertTrue("Manual caption must survive PC transcript import (R03)!", segs.any { it.source == "manual" && it.transcript == "My manual family caption" })
        assertTrue("PC machine transcript must also be stored!", segs.any { it.source == "machine" && it.transcript == "PC whisper transcript line" })

        // Authorized sync scope MUST still queue pc_partial items for retry!
        val pc = PairedPcEntity(
            pcId = "pc_retry",
            pcName = "Home PC",
            hostHint = "192.168.1.50",
            port = 8443,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_1",
            selectedAlbumsJson = """["b_fam"]"""
        )
        val scope = syncClient.buildAuthorizedScope(pc)
        assertEquals("pc_partial item must remain queued for retry (R02)!", 1, scope.itemsToUpload.size)
    }

    @Test
    fun boundedBatchPartitioningAndOversizedSkipAndFailClosedScope_R09_R11() = runTest {
        val now = "2026-12-06T12:00:00Z"

        // 1. Bounded batch partitioning across 2,005 items + 1 oversized 3 GiB file
        val items = mutableListOf<Pair<MediaItemEntity, MediaCopyEntity>>()
        items.add(
            MediaItemEntity(id = 1L, fileHash = "h_huge", mediaType = "video", updatedAt = now) to
                MediaCopyEntity(mobileUri = "content://huge.mp4", mediaId = 1L, album = "Cam", bucketId = "b1", sizeBytes = 3L * 1024L * 1024L * 1024L, displayName = "huge.mp4")
        )
        for (i in 2..2006) {
            items.add(
                MediaItemEntity(id = i.toLong(), fileHash = "h_$i", mediaType = "image", updatedAt = now) to
                    MediaCopyEntity(mobileUri = "content://p_$i.jpg", mediaId = i.toLong(), album = "Cam", bucketId = "b1", sizeBytes = 500_000L, displayName = "p_$i.jpg")
            )
        }
        val plan = PcSyncClient.partitionIntoBoundedBatches(
            items = items,
            maxBatchFiles = 250,
            maxBatchBytes = 2L * 1024L * 1024L * 1024L,
            maxFileBytes = 2L * 1024L * 1024L * 1024L
        )
        assertEquals("Oversized 3 GiB video must be skipped separately without blocking photos", 1, plan.skippedOversized.size)
        assertEquals(9, plan.batches.size)
        assertTrue(plan.batches.all { it.size <= 250 })
        assertEquals(2005, plan.batches.sumOf { it.size })

        // 2. Malformed selectedAlbumsJson MUST fail closed (upload nothing rather than entire gallery!)
        val mid = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_malformed", mediaType = "image", indexTier = "mobile_draft", updatedAt = now))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://m1", mediaId = mid, album = "Cam", bucketId = "b1", displayName = "m1.jpg"))
        val badPc = PairedPcEntity(
            pcId = "pc_bad_json",
            pcName = "Home PC",
            hostHint = "192.168.1.50",
            port = 8443,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_1",
            selectedAlbumsJson = "{corrupted_json"
        )
        val scopeError = runCatching { syncClient.buildAuthorizedScope(badPc) }.exceptionOrNull()
        assertTrue(
            "Malformed selectedAlbumsJson must fail closed with IllegalArgumentException!",
            scopeError is IllegalArgumentException
        )

        // 3. Per-PC batch ledger isolation (R09)
        repo.dao.upsertSyncBatch(
            com.example.data.db.SyncBatchEntity(deviceId = "dev1", pcId = "pc_A", batchId = "b_A", createdAt = now, status = "receiving", totalItems = 5)
        )
        repo.dao.upsertSyncBatch(
            com.example.data.db.SyncBatchEntity(deviceId = "dev1", pcId = "pc_B", batchId = "b_B", createdAt = now, status = "ready", totalItems = 3)
        )
        assertEquals("b_A", repo.dao.getLatestOpenSyncBatch("dev1", "pc_A")?.batchId)
        assertEquals("b_B", repo.dao.getLatestOpenSyncBatch("dev1", "pc_B")?.batchId)
    }

    @Test
    fun backupRestoreRespectsUndoTombstoneSameSecondEditSequenceAndNonMutatingReconcile_R05_R18_R19() = runTest {
        val backupMgr = BackupRestoreManager(repo)
        val sameTs = "2026-12-06T12:00:00Z"

        val mediaId = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_tombstone", mediaType = "image", updatedAt = sameTs))
        repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://tomb1", mediaId = mediaId, album = "Cam", bucketId = "b1", displayName = "t.jpg"))
        val p1 = repo.dao.insertPerson(PersonEntity(personUuid = "u-t1", displayName = "Asha", updatedAt = sameTs))
        val p2 = repo.dao.insertPerson(PersonEntity(personUuid = "u-t2", displayName = "Bina", updatedAt = sameTs))
        val faceId = repo.dao.insertFace(
            FaceEntity(faceUuid = "f-t1", mediaId = mediaId, personId = p1, bboxNormJson = "[0.1,0.1,0.5,0.5]", confidence = 0.9f, qualityScore = 0.9f)
        )

        // Assign face to p2, take backup, then UNDO assignment (writes durable reverted tombstone)
        val editUuid = repo.reassignFace(faceId, p2)
        val backupBeforeUndo = backupMgr.exportBackupJson("dev1")
        assertTrue(repo.undoEdit(editUuid))
        assertEquals(p1, repo.dao.getFaceById(faceId)?.personId)

        // Restoring older backup taken BEFORE undo MUST NOT resurrect the undone p2 assignment (R05)!
        val preview = backupMgr.previewRestore(backupBeforeUndo).getOrThrow()
        backupMgr.applyRestore(preview).getOrThrow()
        assertEquals("Undone assignment must NOT be resurrected by older backup (R05)!", p1, repo.dao.getFaceById(faceId)?.personId)

        // R18: Same-second face corrections must break ties deterministically by monotonic edit_sequence
        repo.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-seq-1",
                fileHash = "h_seq",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                action = "assign",
                personUuid = "u-t1",
                status = "active",
                editSequence = 10L,
                updatedAt = sameTs
            )
        )
        repo.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-seq-2",
                fileHash = "h_seq",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                action = "assign",
                personUuid = "u-t2",
                status = "active",
                editSequence = 20L,
                updatedAt = sameTs
            )
        )
        val ordered = repo.dao.getCorrectionsForFileHash("h_seq")
        assertEquals("Higher edit_sequence must win within same timestamp (R18)!", "corr-seq-2", ordered.first().correctionUuid)

        // R19: Unmatched reconciliation must NOT advance updatedAt on the correction
        repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_unmatched_media", mediaType = "image", updatedAt = sameTs)
        )
        repo.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-unmatched",
                fileHash = "h_unmatched_media",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                action = "assign",
                personUuid = "u-t1",
                status = "active",
                editSequence = 5L,
                updatedAt = "2026-01-01T00:00:00Z"
            )
        )
        repo.reconcileFaceCorrections("h_unmatched_media")
        val afterReconcile = repo.dao.getFaceCorrectionByUuid("corr-unmatched")!!
        assertEquals("Reconciliation must NOT advance updatedAt (R19)!", "2026-01-01T00:00:00Z", afterReconcile.updatedAt)
        assertNotNull(afterReconcile.lastReconciledAt)
    }

    @Test
    fun reversibleAlbumExclusionLegacySafBucketAndGazetteerPlaces_R04_DATA_C3_AI_NEW_M4() = runTest {
        val now = "2026-12-06T12:00:00Z"
        val mid = repo.dao.insertMediaItem(
            MediaItemEntity(fileHash = "h_rev_ex", mediaType = "image", visualLabels = "mountain, sunset", indexTier = "mobile_draft", updatedAt = now)
        )
        repo.dao.upsertMediaCopy(
            MediaCopyEntity(mobileUri = "content://rev1", mediaId = mid, volumeName = "external_primary", bucketId = "b_rev", album = "Trips", displayName = "t.jpg")
        )
        repo.rebuildFtsForMedia(mid)
        assertTrue(repo.ftsManager.search(listOf("mountain")).isNotEmpty())

        // Reversible exclusion (default purgeDerivedData=false) hides from FTS, re-include restores immediately!
        repo.excludeAlbum("dev1", "external_primary", "b_rev", "Trips")
        assertTrue(repo.ftsManager.search(listOf("mountain")).isEmpty())
        assertEquals("mountain, sunset", repo.dao.getMediaItemById(mid)?.visualLabels)
        repo.reincludeAlbum("dev1", "external_primary", "b_rev")
        assertTrue("Re-included album must become searchable again (DATA-C3)!", repo.ftsManager.search(listOf("mountain")).isNotEmpty())

        // R04: Legacy saf_<album> exclusion matches new hashed SAF bucket via findExcludedAlbumByBucketOrLegacy
        repo.dao.upsertExcludedAlbum(
            com.example.data.db.ExcludedAlbumEntity(
                deviceId = "dev1",
                volumeName = "external_primary",
                bucketId = SafFolderScanner.deriveLegacyBucketId("Private Docs"),
                albumName = "Private Docs",
                excludedAt = now
            )
        )
        val matchedLegacy = repo.dao.findExcludedAlbumByBucketOrLegacy(
            volumeName = "external_primary",
            bucketId = "saf_abcdef0123456789",
            legacyBucketId = SafFolderScanner.deriveLegacyBucketId("Private Docs")
        )
        assertNotNull("Legacy SAF exclusion must match upgraded hashed bucket (R04)!", matchedLegacy)

        // AI-NEW-M4: Non-place albums like Wedding/Receipts must NOT become place names, while Jaipur Trip does!
        assertNull(OnDeviceAnalyzer.matchKnownPlaceFromAlbumName("Wedding 2025"))
        assertNull(OnDeviceAnalyzer.matchKnownPlaceFromAlbumName("Tax Receipts"))
        assertEquals("Jaipur", OnDeviceAnalyzer.matchKnownPlaceFromAlbumName("Jaipur Family Trip 2024"))
    }

    @Test
    fun modelIntegrityRedirectPinningAndQueryParserAndStreamingVectorSearch_SEC_C1_R24_R28() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

        // SEC-C1 / AI-NEW-H1: Reject arbitrary storage.googleapis.com buckets and wildcard subdomains
        assertFalse(EmbeddingGemmaEngine.isOfficialGoogleModelUrl("https://storage.googleapis.com/attacker-bucket/evil.litertlm"))
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://evil.storage.googleapis.com/model.bin"))
        assertFalse(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://evil.hf.co/model.bin"))
        assertTrue(EmbeddingGemmaEngine.isOfficialGoogleModelUrl(EmbeddingGemmaEngine.DEFAULT_OFFICIAL_GOOGLE_URL))
        assertTrue(EmbeddingGemmaEngine.isAllowedModelRedirectUrl("https://cdn-lfs.hf.co/repos/abc/model"))

        // R24: Unverified file without sidecar is NEVER reported ready
        val engine = EmbeddingGemmaEngine(ctx)
        engine.removeModelPack()
        assertFalse(engine.isModelReady())

        // R28 / AI-M10 / AI-NEW-L4: 4-word person name, conflicting photo+video hints, dropped place fallback
        val parser = QueryParser()
        val longPerson = PersonEntity(id = 10L, personUuid = "u-long", displayName = "Dr Ram Kumar Sharma", updatedAt = "2026-12-06T00:00:00Z")
        val parsed4Word = parser.parse("Dr Ram Kumar Sharma in Goa", listOf(longPerson), listOf("Goa", "Jaipur"))
        assertEquals(1, parsed4Word.personSlots.size)
        assertEquals("Dr Ram Kumar Sharma", parsed4Word.personSlots.first().label)

        val conflictMedia = parser.parse("videos and photos in Goa", emptyList(), listOf("Goa"))
        assertNull("Conflicting video + photo hints must cancel out (AI-M10)", conflictMedia.mediaTypeHint)

        val droppedFirstPlace = parser.parse("Goa and Jaipur", emptyList(), listOf("Goa", "Jaipur"), droppedFilterKeys = setOf("place:jaipur"))
        assertEquals("Dropping Jaipur must still allow matching Goa (AI-NEW-L4)", "Goa", droppedFirstPlace.placeFilter)

        // Other Issue D: Streaming paginated vector search works across > 500 embeddings
        val now = "2026-12-06T12:00:00Z"
        val targetVec = EmbeddingGemmaEngine.truncateAndNormalize(FloatArray(256) { if (it == 0) 1f else 0f }, 256)
        val noiseVec = EmbeddingGemmaEngine.truncateAndNormalize(FloatArray(256) { if (it == 1) 1f else 0f }, 256)
        var targetId = 0L
        for (i in 1..520) {
            val mid = repo.dao.insertMediaItem(MediaItemEntity(fileHash = "h_vec_$i", mediaType = "image", indexTier = "pc_hd", updatedAt = now))
            repo.dao.upsertMediaCopy(MediaCopyEntity(mobileUri = "content://v_$i", mediaId = mid, album = "Cam", bucketId = "b_v", displayName = "v_$i.jpg"))
            val vec = if (i == 515) {
                targetId = mid
                targetVec
            } else noiseVec
            repo.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    segmentId = null,
                    modality = "image",
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    dims = 256,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                    updatedAt = now
                )
            )
        }
        val timeline = repo.dao.getActiveTimelineSnapshot()
        val pagedResp = ranker.search("semanticprobeonly", timeline, includeScreenshots = true, queryVectorOverride = targetVec)
        assertEquals(1, pagedResp.results.size)
        assertEquals("Item on second 500-row page must be found by streaming vector search!", targetId, pagedResp.results.first().timelineItem.item?.id)
    }

    @Test
    fun migration3To4UpgradesRealV3SqliteSchemaAndInvalidatesLegacyPcVectors() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dbFile = ctx.getDatabasePath("test_mig_3_4_${System.nanoTime()}.db")
        if (dbFile.exists()) dbFile.delete()
        try {
            val rawDb = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(dbFile, null)
            rawDb.execSQL(
                """
                CREATE TABLE media_items (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    file_hash TEXT NOT NULL,
                    index_tier TEXT NOT NULL
                )
                """.trimIndent()
            )
            rawDb.execSQL("INSERT INTO media_items (id, file_hash, index_tier) VALUES (1, 'h_legacy_pc', 'pc_hd')")
            rawDb.execSQL("INSERT INTO media_items (id, file_hash, index_tier) VALUES (2, 'h_phone_vec', 'mobile_draft')")
            rawDb.execSQL(
                """
                CREATE TABLE sync_batches (
                    device_id TEXT NOT NULL,
                    batch_id TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    status TEXT NOT NULL,
                    delta_sha256 TEXT,
                    total_items INTEGER NOT NULL,
                    transferred_items INTEGER NOT NULL,
                    processed_items INTEGER NOT NULL,
                    PRIMARY KEY(device_id, batch_id)
                )
                """.trimIndent()
            )
            rawDb.execSQL("INSERT INTO sync_batches VALUES ('dev1', 'b1', '2026-01-01T00:00:00Z', 'acked', 'abc', 1, 1, 1)")
            rawDb.execSQL(
                """
                CREATE TABLE sync_uploads (
                    device_id TEXT NOT NULL,
                    batch_id TEXT NOT NULL,
                    original_sha256 TEXT NOT NULL,
                    payload_sha256 TEXT NOT NULL,
                    payload_bytes INTEGER NOT NULL,
                    durable_offset INTEGER NOT NULL,
                    PRIMARY KEY(device_id, batch_id, original_sha256)
                )
                """.trimIndent()
            )
            rawDb.execSQL(
                """
                CREATE TABLE media_embeddings (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    media_id INTEGER NOT NULL,
                    segment_id INTEGER,
                    segment_key INTEGER NOT NULL,
                    modality TEXT NOT NULL,
                    model_id TEXT NOT NULL,
                    dims INTEGER NOT NULL,
                    vector_blob BLOB NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """.trimIndent()
            )
            rawDb.execSQL("INSERT INTO media_embeddings VALUES (1, 1, NULL, -1, 'text', 'google/embeddinggemma-2', 768, X'0000803F', '2026-01-01T00:00:00Z')")
            rawDb.execSQL("INSERT INTO media_embeddings VALUES (2, 2, NULL, -1, 'image', 'google/embeddinggemma-2', 256, X'0000803F', '2026-01-01T00:00:00Z')")
            rawDb.execSQL(
                """
                CREATE TABLE video_segments (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    media_id INTEGER NOT NULL,
                    segment_type TEXT NOT NULL,
                    start_sec REAL NOT NULL,
                    end_sec REAL NOT NULL,
                    transcript TEXT,
                    visual_labels TEXT
                )
                """.trimIndent()
            )
            rawDb.execSQL(
                """
                CREATE TABLE face_corrections (
                    correction_uuid TEXT PRIMARY KEY NOT NULL,
                    file_hash TEXT NOT NULL,
                    bbox_norm_json TEXT NOT NULL,
                    action TEXT NOT NULL,
                    person_uuid TEXT,
                    status TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """.trimIndent()
            )
            rawDb.execSQL("CREATE TABLE processing_status (media_id INTEGER NOT NULL, stage TEXT NOT NULL, state TEXT NOT NULL, producer_version TEXT NOT NULL, settings_digest TEXT NOT NULL, input_kind TEXT NOT NULL, reason TEXT, updated_at TEXT NOT NULL, PRIMARY KEY(media_id, stage))")
            rawDb.close()

            val helper = androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory().create(
                androidx.sqlite.db.SupportSQLiteOpenHelper.Configuration.builder(ctx)
                    .name(dbFile.absolutePath)
                    .callback(object : androidx.sqlite.db.SupportSQLiteOpenHelper.Callback(4) {
                        override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {}
                        override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                    })
                    .build()
            )
            val sdb = helper.writableDatabase
            GalleryDatabase.MIGRATION_3_4.migrate(sdb)

            // Verify legacy pc_hd embedding was invalidated and pc_hd item downgraded to mobile_draft for clean rebuild
            sdb.query("SELECT COUNT(*) FROM media_embeddings WHERE media_id = 1").use { c ->
                c.moveToFirst()
                assertEquals("Legacy PC vector must be purged during MIGRATION_3_4!", 0, c.getInt(0))
            }
            sdb.query("SELECT index_tier FROM media_items WHERE id = 1").use { c ->
                c.moveToFirst()
                assertEquals("mobile_draft", c.getString(0))
            }
            // Verify phone-generated embedding survived with embeddinggemma-2-multimodal-v1 revision
            sdb.query("SELECT model_revision FROM media_embeddings WHERE media_id = 2").use { c ->
                c.moveToFirst()
                assertEquals(EmbeddingGemmaEngine.MODEL_REVISION, c.getString(0))
            }
            // Verify new columns exist on sync_batches, video_segments, and face_corrections
            sdb.query("SELECT pc_id FROM sync_batches WHERE batch_id = 'b1'").use { c ->
                assertTrue(c.moveToFirst())
            }
            sdb.query("SELECT source FROM video_segments").use { c ->
                assertTrue(c.columnCount == 1)
            }
            sdb.query("SELECT edit_sequence, last_reconciled_at FROM face_corrections").use { c ->
                assertTrue(c.columnCount == 2)
            }
            helper.close()
        } finally {
            dbFile.delete()
        }
    }
}
