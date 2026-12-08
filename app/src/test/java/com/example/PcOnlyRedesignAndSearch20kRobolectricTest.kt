package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PcTaskHistoryEntity
import com.example.data.db.PersonEntity
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.VideoMomentEntity
import com.example.media.MediaLibrarySyncManager
import com.example.search.HybridRanker
import com.example.sync.PcSyncClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PcOnlyRedesignAndSearch20kRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository
    private lateinit var syncClient: PcSyncClient

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
        syncClient = PcSyncClient(context, repository)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertMedia(
        hash: String,
        mediaType: String = "image",
        album: String = "Camera",
        bucketId: String = "bucket_camera",
        dateOnly: String? = "2024-06-15",
        capturedAt: String? = "2024-06-15T10:00:00Z",
        placeName: String? = null,
        scene: String = "",
        labels: String = "",
        ocr: String = "",
        isScreenshot: Boolean = false,
        pcState: String = "ready"
    ): Long {
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = mediaType,
                capturedAtUtc = capturedAt,
                captureDateOnly = dateOnly,
                captureTimeSource = "exif",
                placeName = placeName,
                isScreenshot = isScreenshot,
                sceneDescription = scene,
                visualLabels = labels,
                ocrText = ocr,
                pcAnalysisState = pcState,
                updatedAt = "2024-06-15T10:00:00Z"
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$hash",
                mediaId = id,
                displayName = "$hash.jpg",
                album = album,
                volumeName = "external_primary",
                bucketId = bucketId,
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.rebuildFtsForMedia(id)
        return id
    }

    @Test
    fun stratified15RefBootstrap_drawsFromBothMergedClusters_andSkipsExcludedAlbum() = runBlocking {
        val now = repository.nowUtcIso()
        val p1Id = repository.dao.insertPerson(
            PersonEntity(
                personUuid = "person-sister-1",
                displayName = "Priya",
                relationship = "sister",
                aliasesJson = "[\"Priya\",\"sister\",\"didi\"]",
                syncPending = true,
                updatedAt = now
            )
        )
        val p2Id = repository.dao.insertPerson(
            PersonEntity(
                personUuid = "person-sister-2",
                displayName = "Priya (Trip)",
                syncPending = true,
                updatedAt = now
            )
        )
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity("pc_home", "pc_p_01", "person-sister-1", "confirmed", 1, 10, "[]", now)
        )
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity("pc_home", "pc_p_02", "person-sister-2", "confirmed", 1, 10, "[]", now)
        )

        // 10 authorized photos in cluster pc_p_01
        for (i in 1..10) {
            val mid = insertMedia(hash = "h_c1_$i")
            repository.dao.insertFace(
                FaceEntity(
                    faceUuid = UUID.randomUUID().toString(),
                    mediaId = mid,
                    personId = p1Id,
                    pcId = "pc_home",
                    pcPersonId = "pc_p_01",
                    bboxNormJson = "[0.1,0.1,0.5,0.5]",
                    qualityScore = 0.7f + (i * 0.02f),
                    reviewState = "confirmed"
                )
            )
        }
        // 10 authorized photos in cluster pc_p_02
        for (i in 1..10) {
            val mid = insertMedia(hash = "h_c2_$i")
            repository.dao.insertFace(
                FaceEntity(
                    faceUuid = UUID.randomUUID().toString(),
                    mediaId = mid,
                    personId = p2Id,
                    pcId = "pc_home",
                    pcPersonId = "pc_p_02",
                    bboxNormJson = "[0.2,0.2,0.6,0.6]",
                    qualityScore = 0.7f + (i * 0.02f),
                    reviewState = "confirmed"
                )
            )
        }
        // 3 photos in an excluded private album — MUST NEVER be selected as references
        for (i in 1..3) {
            val mid = insertMedia(hash = "h_priv_$i", album = "PrivateDocs", bucketId = "bucket_priv")
            repository.dao.insertFace(
                FaceEntity(
                    faceUuid = UUID.randomUUID().toString(),
                    mediaId = mid,
                    personId = p1Id,
                    pcId = "pc_home",
                    pcPersonId = "pc_p_01",
                    bboxNormJson = "[0.1,0.1,0.5,0.5]",
                    qualityScore = 0.99f,
                    manualLock = true,
                    reviewState = "confirmed"
                )
            )
        }
        repository.excludeAlbum("dev_1", "external_primary", "bucket_priv", "PrivateDocs")

        // Merge p2 into p1 on the phone
        val mergeRes = repository.mergePeople(targetPersonId = p1Id, sourcePersonIds = listOf(p2Id))

        // Verify stratified 15-reference bootstrap
        val refsMap = repository.selectStratifiedReferenceFaces(maxRefsPerPerson = 15)
        val priyaRefs = refsMap["person-sister-1"].orEmpty()
        assertEquals(15, priyaRefs.size)
        assertTrue(priyaRefs.none { it.fileHash.startsWith("h_priv_") })
        val fromCluster1 = priyaRefs.count { it.sourcePcPersonId == "pc_p_01" }
        val fromCluster2 = priyaRefs.count { it.sourcePcPersonId == "pc_p_02" }
        assertTrue("Expected refs from cluster 1, got $fromCluster1", fromCluster1 >= 7)
        assertTrue("Expected refs from cluster 2, got $fromCluster2", fromCluster2 >= 7)

        // Verify merge event + pc_person_links + bootstrap payload pages
        val pc = PairedPcEntity("pc_home", "Home PC", "192.168.1.10", 8765, "a".repeat(64), "tok")
        val scope = syncClient.buildAuthorizedScope(pc)
        assertEquals(1, scope.mergeEvents.size)
        assertTrue(scope.mergeEvents.first().absorbedPcPersonIdsJson.contains("pc_p_02"))
        val pages = syncClient.buildPeopleBootstrapPages("batch_1", "bootstrap", 15, scope)
        assertTrue(pages.isNotEmpty())
        assertEquals(15, pages.first().getJSONArray("person_reference_faces").length())
        assertEquals(1, pages.first().getJSONArray("merge_events").length())

        // Undo merge reverts merge event & restores both links
        assertTrue(repository.undoEdit(mergeRes.editUuid))
        val revertedEvents = repository.dao.getAllPersonMergeEvents()
        assertTrue(revertedEvents.first().reverted)
        assertEquals("person-sister-2", repository.dao.getPcPersonLink("pc_home", "pc_p_02")?.personUuid)
    }

    @Test
    fun splitReassignFace_emitsSplitEventAndManualLockSurvivesLatePcDelta() = runBlocking {
        val now = repository.nowUtcIso()
        val momId = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-mom", displayName = "Mom", updatedAt = now)
        )
        val auntId = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-aunt", displayName = "Aunt", updatedAt = now)
        )
        val mid = insertMedia(hash = "hash_mixed_1")
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "face-mixed-1",
                mediaId = mid,
                personId = momId,
                pcId = "pc_home",
                pcPersonId = "pc_p_mix",
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                startSec = 0.0,
                manualLock = false,
                reviewState = "pc_auto"
            )
        )

        // User moves the wrongly grouped face from Mom to Aunt
        repository.reassignFace(faceId, auntId)

        val updatedFace = repository.dao.getFaceById(faceId)!!
        assertEquals(auntId, updatedFace.personId)
        assertTrue(updatedFace.manualLock)

        val splitEvents = repository.dao.getAllPersonSplitEvents()
        assertEquals(1, splitEvents.size)
        assertEquals("uuid-mom", splitEvents.first().sourcePersonUuid)
        assertEquals("uuid-aunt", splitEvents.first().newPersonUuid)
        assertTrue(splitEvents.first().recheckUnlockedFaces)
        assertEquals(1, repository.dao.getAllPersonRejections().size)

        // Late PC delta trying to assign the same bbox back to Mom MUST be ignored
        val lateDelta = JSONObject().apply {
            put("items", JSONArray())
            put(
                "people_updates",
                JSONArray().put(
                    JSONObject().apply {
                        put("pc_person_id", "pc_p_mix")
                        put("person_uuid", "uuid-mom")
                        put(
                            "observations",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("file_hash", "hash_mixed_1")
                                    put("bbox_norm", JSONArray(listOf(0.2, 0.2, 0.6, 0.6)))
                                    put("start_sec", 0.0)
                                    put("confidence", 0.96)
                                }
                            )
                        )
                    }
                )
            )
        }
        syncClient.commitDeltaAtomically("batch_late", "dev_1", "pc_home", "0".repeat(64), lateDelta)

        val faceAfterLateDelta = repository.dao.getFaceById(faceId)!!
        assertEquals(auntId, faceAfterLateDelta.personId)
        assertTrue(faceAfterLateDelta.manualLock)
    }

    @Test
    fun fast20kSearch_preFiltersBeforeTopK_splitsExactVsRelated_andHandlesUnlabeledScreenshots() = runBlocking {
        val now = repository.nowUtcIso()
        val momId = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-mom", displayName = "Mom", relationship = "mom", updatedAt = now)
        )

        // 1. Structured pre-filter BEFORE Top-K vector truncation:
        // Insert 100 photos from 2023 with vector [1, 0, 0, 0] and 1 photo of Mom in 2024 with [0.3, 0.95, 0, 0]
        val highVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 1f else 0f }
        val momVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 0.4f else if (it == 1) 0.9165f else 0f }

        for (i in 1..100) {
            val mid = insertMedia(
                hash = "noise_$i",
                dateOnly = "2023-05-01",
                capturedAt = "2023-05-01T12:00:00Z",
                scene = "sunny garden walk"
            )
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    modality = "image",
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    dims = highVec.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(highVec),
                    updatedAt = now
                )
            )
        }
        val targetMomId = insertMedia(
            hash = "mom_2024_bike",
            dateOnly = "2024-08-10",
            capturedAt = "2024-08-10T17:00:00Z",
            scene = "red bicycle by the river",
            labels = "red bicycle river"
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f-mom-2024",
                mediaId = targetMomId,
                personId = momId,
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                reviewState = "confirmed"
            )
        )
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = targetMomId,
                modality = "image",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                dims = momVec.size,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(momVec),
                updatedAt = now
            )
        )
        repository.rebuildFtsForMedia(targetMomId)

        // Partial overlap item (only "red", no "bicycle")
        insertMedia(hash = "red_car_only", scene = "red sports car parked", labels = "red car")

        // Unlabeled screenshot (empty scene/OCR, isScreenshot = true)
        insertMedia(hash = "shot_unlabeled", isScreenshot = true, scene = "", labels = "", ocr = "")

        var vectorProviderCalls = 0
        val ranker = HybridRanker(
            repository = repository,
            embeddingEngine = null,
            queryVectorProvider = {
                vectorProviderCalls++
                highVec
            }
        )

        // Bug 1 check: "Mom in 2024" MUST find mom_2024_bike AND take fast metadata path (0 vector calls)
        val mom2024 = ranker.search("Mom in 2024")
        assertTrue(mom2024.usedFastMetadataPath)
        assertEquals(0, vectorProviderCalls)
        assertEquals(1, mom2024.exactResults.size)
        assertEquals("mom_2024_bike", mom2024.exactResults.first().timelineItem.item?.fileHash)

        // Bug 3 check: unlabeled screenshot matches "screenshots" directly via fast SQL path
        val shots = ranker.search("screenshots")
        assertTrue(shots.usedFastMetadataPath)
        assertEquals(0, vectorProviderCalls)
        assertEquals(1, shots.exactResults.size)
        assertEquals("shot_unlabeled", shots.exactResults.first().timelineItem.item?.fileHash)

        // Bug 2 check: "red bicycle" places full match in exactResults and red-only item in relatedResults
        val redBike = ranker.search("red bicycle")
        assertTrue(redBike.exactResults.any { it.timelineItem.item?.fileHash == "mom_2024_bike" })
        assertFalse(redBike.exactResults.any { it.timelineItem.item?.fileHash == "red_car_only" })
        assertTrue(redBike.relatedResults.any { it.timelineItem.item?.fileHash == "red_car_only" })

        // Cache invalidation check: excluding Camera album immediately hides results
        repository.excludeAlbum("dev_1", "external_primary", "bucket_camera", "Camera")
        val afterExclude = ranker.search("Mom in 2024")
        assertTrue(afterExclude.exactResults.isEmpty())
    }

    @Test
    fun independentPerPcHistory_manualCaptionProtection_andBackupRestore() = runBlocking {
        val now = repository.nowUtcIso()
        val pc1 = PairedPcEntity("pc_1", "Desk PC", "192.168.1.20", 8765, "b".repeat(64), "tok1")
        val pc2 = PairedPcEntity("pc_2", "Laptop PC", "192.168.1.21", 8765, "c".repeat(64), "tok2")
        repository.savePairedPc(pc1)
        repository.savePairedPc(pc2)

        val dummyVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 1f else 0f }
        // 15 completed items on PC-1
        for (i in 1..15) {
            val mid = insertMedia(hash = "done_$i", pcState = "ready")
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    modality = "image",
                    modelId = EmbeddingGemmaEngine.MODEL_ID,
                    modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                    dims = dummyVec.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(dummyVec),
                    updatedAt = now
                )
            )
            repository.dao.upsertPcTaskHistoryBatch(
                listOf(
                    PcTaskHistoryEntity("pc_1", "done_$i", "embeddings", "done", EmbeddingGemmaEngine.MODEL_REVISION, "b", "original", updatedAt = now),
                    PcTaskHistoryEntity("pc_1", "done_$i", "text", "done", "pc_v2", "b", "original", updatedAt = now),
                    PcTaskHistoryEntity("pc_1", "done_$i", "people", "done", "pc_v2", "b", "original", updatedAt = now)
                )
            )
        }
        // 5 new items pending PC
        for (i in 1..5) {
            insertMedia(hash = "new_$i", pcState = "pending_pc")
        }

        val scopePc1 = syncClient.buildAuthorizedScope(pc1)
        val scopePc2 = syncClient.buildAuthorizedScope(pc2)
        assertEquals(5, scopePc1.itemsToUpload.size)
        assertEquals(20, scopePc2.itemsToUpload.size)

        // Manual video caption MUST survive PC machine moment replacement
        val vidId = insertMedia(hash = "vid_bday", mediaType = "video", pcState = "pending_pc")
        repository.addManualVideoCaption(vidId, 12.0, 16.0, "My protected birthday note")

        val delta = JSONObject().apply {
            put(
                "items",
                JSONArray().put(
                    JSONObject().apply {
                        put("file_hash", "vid_bday")
                        put("scene_description", "Family singing around cake")
                        put(
                            "video_moments",
                            JSONArray().put(
                                JSONObject().apply {
                                    put("moment_type", "speech_utterance")
                                    put("start_sec", 4.0)
                                    put("end_sec", 7.0)
                                    put("transcript", "Happy birthday to you")
                                }
                            )
                        )
                    }
                )
            )
        }
        syncClient.commitDeltaAtomically("batch_vid", "dev_1", "pc_1", "1".repeat(64), delta)

        val moments = repository.dao.getMomentsForMedia(vidId)
        assertTrue(moments.any { it.source == "manual" && it.transcript == "My protected birthday note" })
        assertTrue(moments.any { it.source == "pc_machine" && it.transcript == "Happy birthday to you" })

        // Backup & Restore round-trip
        repository.saveMemoryNote("vid_bday", "Best birthday surprise")
        val backupMgr = BackupRestoreManager(repository)
        val json = backupMgr.exportBackupJson("dev_1")
        val preview = backupMgr.previewRestore(json).getOrThrow()
        assertNotNull(preview)
        assertEquals(1, preview.notesLinkedCount)
        assertEquals(1, preview.captionsLinkedCount)
    }

    @Test
    fun externallyDeletedMedia_purgesAllDerivedData_andPreservesSurvivingDuplicateCopy() = runBlocking {
        val now = repository.nowUtcIso()

        // Verify Android 14 (SDK 34 in @Config) requests the exact 3 permissions for "Allow limited access / Allow all"
        val perms = MediaLibrarySyncManager.requiredMediaPermissions().toSet()
        assertTrue(android.Manifest.permission.READ_MEDIA_IMAGES in perms)
        assertTrue(android.Manifest.permission.READ_MEDIA_VIDEO in perms)
        assertTrue(android.Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED in perms)

        // 1. Create a video with rich derived data: face, person cover, unnamed PC link, moment, embedding, note, correction, task history
        val deletedId = insertMedia(
            hash = "hash_deleted_ext",
            mediaType = "video",
            scene = "golden retriever running on beach",
            labels = "dog beach sunset"
        )
        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "uuid-alex", displayName = "Alex", updatedAt = now)
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "face-del-1",
                mediaId = deletedId,
                personId = personId,
                pcId = "pc_1",
                pcPersonId = "pc_unnamed_solo",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "confirmed"
            )
        )
        repository.dao.updatePerson(repository.dao.getPersonById(personId)!!.copy(coverFaceId = faceId))
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(
                pcId = "pc_1",
                pcPersonId = "pc_unnamed_solo",
                personUuid = null,
                linkState = "unnamed",
                observationCount = 1,
                sampleObservationsJson = """[{"file_hash":"hash_deleted_ext","mobile_uri":"content://media/external/hash_deleted_ext"}]""",
                updatedAt = now
            )
        )
        repository.dao.insertVideoMoment(
            VideoMomentEntity(
                mediaId = deletedId,
                momentType = "speech_utterance",
                startSec = 1.0,
                endSec = 4.0,
                transcript = "Look at the waves",
                source = "pc_machine"
            )
        )
        val vec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 1f else 0f }
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = deletedId,
                modality = "image",
                dims = vec.size,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                updatedAt = now
            )
        )
        repository.saveMemoryNote("hash_deleted_ext", "Summer dog video")
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-del-1",
                fileHash = "hash_deleted_ext",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                personUuid = "uuid-alex",
                action = "assign",
                updatedAt = now,
                editSequence = 1L
            )
        )
        repository.dao.upsertPcTaskHistory(
            PcTaskHistoryEntity("pc_1", "hash_deleted_ext", "scenes", "done", "v1", "s1", updatedAt = now)
        )
        repository.rebuildFtsForMedia(deletedId)

        // 2. Create a second item with TWO copies (Camera + Downloads); delete only the Downloads copy
        val dupId = insertMedia(hash = "hash_dup_safe", album = "Camera", bucketId = "bucket_camera", scene = "mountain cabin snow")
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/hash_dup_copy2",
                mediaId = dupId,
                sourceKind = "mediastore",
                album = "Downloads",
                bucketId = "bucket_downloads",
                displayName = "dup_copy2.jpg",
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val ranker = HybridRanker(repository)
        assertEquals(1, ranker.search("golden retriever").exactResults.size)

        // Simulate external deletion of hash_deleted_ext + only copy2 of hash_dup_safe
        val result = repository.purgeExternallyDeletedCopies(
            listOf(
                "content://media/external/hash_deleted_ext",
                "content://media/external/hash_dup_copy2"
            )
        )

        assertEquals(2, result.removedCopyCount)
        assertEquals(1, result.purgedMediaItemCount)
        assertEquals(listOf("hash_deleted_ext"), result.purgedFileHashes)

        // Verify complete purge of deleted item across ALL tables & search
        assertEquals(null, repository.dao.getMediaItemById(deletedId))
        assertTrue(repository.dao.getFacesForMedia(deletedId).isEmpty())
        assertTrue(repository.dao.getMomentsForMedia(deletedId).isEmpty())
        assertTrue(repository.dao.getEmbeddingsForMediaIds(listOf(deletedId), EmbeddingGemmaEngine.MODEL_ID, EmbeddingGemmaEngine.MODEL_REVISION).isEmpty())
        assertEquals(null, repository.dao.getMemoryNote("hash_deleted_ext"))
        assertTrue(repository.dao.getFaceCorrectionsForHash("hash_deleted_ext").isEmpty())
        assertTrue(repository.dao.getTaskHistoryForHash("hash_deleted_ext").isEmpty())
        assertEquals(null, repository.dao.getPersonById(personId)?.coverFaceId)
        assertEquals(null, repository.dao.getPcPersonLink("pc_1", "pc_unnamed_solo"))
        assertTrue(ranker.search("golden retriever").exactResults.isEmpty())

        // Verify surviving duplicate copy still exists and remains searchable
        assertNotNull(repository.dao.getMediaItemById(dupId))
        assertEquals(1, repository.dao.getCopiesForMedia(dupId).size)
        assertEquals(1, ranker.search("mountain cabin").exactResults.size)
    }

    @Test
    fun numericAndCodeIdSearch_disablesVectorVisualMatchFallback_andMatchesActualOcrOnly() = runBlocking {
        val now = repository.nowUtcIso()
        val idPhotoId = insertMedia(
            hash = "id_card_match",
            ocr = "University ID 2300030504 Abhishek Kumar",
            scene = "Digital student identity card",
            isScreenshot = true
        )
        val unrelatedDocId = insertMedia(
            hash = "unrelated_infosys_doc",
            ocr = "Infosys Limited Recruitment Application",
            scene = "Screenshot of a job application form",
            isScreenshot = true
        )
        val highVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 1f else 0f }
        for (mid in listOf(idPhotoId, unrelatedDocId)) {
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = mid,
                    modality = "image",
                    dims = highVec.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(highVec),
                    updatedAt = now
                )
            )
        }
        var vectorProviderCalls = 0
        val ranker = HybridRanker(
            repository = repository,
            embeddingEngine = null,
            queryVectorProvider = {
                vectorProviderCalls++
                highVec
            }
        )

        // Matching numeric ID must return ONLY the exact OCR photo without calling vector fallback
        val matched = ranker.search("2300030504", includeScreenshots = true)
        assertEquals(0, vectorProviderCalls)
        assertEquals(1, matched.exactResults.size)
        assertEquals("id_card_match", matched.exactResults.first().timelineItem.item?.fileHash)
        assertTrue(matched.relatedResults.isEmpty())

        // Missing numeric ID or alphanumeric code must return NO bogus "Visual match" screenshots
        val missingNum = ranker.search("9999988888", includeScreenshots = true)
        assertEquals(0, vectorProviderCalls)
        assertTrue(missingNum.allResults.isEmpty())

        val missingCode = ranker.search("CS23B0099", includeScreenshots = true)
        assertEquals(0, vectorProviderCalls)
        assertTrue(missingCode.allResults.isEmpty())

        // Separator-normalized ID ("23000 30504" or "2300-030-504") still matches OCR "2300030504"
        val formattedMatch = ranker.search("2300-030-504", includeScreenshots = true)
        assertEquals(0, vectorProviderCalls)
        assertEquals(1, formattedMatch.exactResults.size)
        assertEquals("id_card_match", formattedMatch.exactResults.first().timelineItem.item?.fileHash)

        // Rule B: Mixed query ("receipt 9999988888") must NOT match unrelated receipt missing the ID
        val mixedMissing = ranker.search("application 9999988888", includeScreenshots = true)
        assertTrue(mixedMissing.allResults.isEmpty())
    }
}
