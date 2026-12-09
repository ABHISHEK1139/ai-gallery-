package com.example

import android.content.Context
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.example.data.GalleryRepository
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PcPersonLinkEntity
import com.example.data.db.PersonEntity
import com.example.data.db.PersonRejectionEntity
import com.example.data.db.VideoMomentEntity
import com.example.search.HybridRanker
import com.example.search.VoiceEngineCallbacks
import com.example.search.VoiceLanguageMode
import com.example.search.VoiceRecognitionEngine
import com.example.search.VoiceSearchController
import com.example.search.VoiceSessionPhase
import com.example.security.SecureTokenCipher
import com.example.sync.AuthorizedSyncScope
import com.example.sync.PcDeltaCommitter
import com.example.sync.PcSyncClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [34])
class SecondPassBugFixesTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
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
        scene: String = "",
        ocr: String = ""
    ): Long {
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = mediaType,
                capturedAtUtc = "2025-02-10T12:00:00Z",
                captureDateOnly = "2025-02-10",
                captureTimeSource = "exif",
                sceneDescription = scene,
                ocrText = ocr,
                pcAnalysisState = "ready",
                updatedAt = "2025-02-10T12:00:00Z"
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
    fun ftsIndexManager_indexesPlainPhotosInFuzzyFts_withoutEndlessDrift() = runBlocking {
        val id1 = insertMedia("plain_photo_1", scene = "sunset over quiet lake")
        val id2 = insertMedia("plain_photo_2", scene = "")

        val missing = repository.ftsManager.findMissingMediaIds(listOf(id1, id2))
        assertTrue("Plain photos must not trigger endless FTS drift: $missing", missing.isEmpty())
        assertEquals(1, repository.ftsManager.countFuzzyRowsForMedia(id1))
        assertEquals(1, repository.ftsManager.countFuzzyRowsForMedia(id2))
    }

    @Test
    fun albumCoverage_preservesCommaContainingAlbumNamesAcrossClustersAndPeople() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val m1 = insertMedia("comma_1", album = "Goa, 2025", bucketId = "b_goa")
        val m2 = insertMedia("comma_2", album = "Delhi, Agra, Jaipur", bucketId = "b_tri")

        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p_didi", displayName = "Didi", updatedAt = now)
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_c1",
                mediaId = m1,
                personId = null,
                pcId = "pc_home",
                pcPersonId = "pc_p1",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "pc_auto"
            )
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_c2",
                mediaId = m2,
                personId = null,
                pcId = "pc_home",
                pcPersonId = "pc_p1",
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                reviewState = "pc_auto"
            )
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_p1",
                mediaId = m1,
                personId = personId,
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                reviewState = "confirmed",
                manualLock = true
            )
        )

        val clusterRows = repository.dao.observeClusterAlbumCoverage().first()
        val clusterRow = clusterRows.first { it.pcId == "pc_home" && it.pcPersonId == "pc_p1" }
        val clusterAlbums = GalleryRepository.splitAlbumCoverage(clusterRow.albumNamesCsv)
        assertEquals(setOf("Goa, 2025", "Delhi, Agra, Jaipur"), clusterAlbums.toSet())

        val personRows = repository.dao.observePersonAlbumCoverage().first()
        val personRow = personRows.first { it.personId == personId }
        val personAlbums = GalleryRepository.splitAlbumCoverage(personRow.albumNamesCsv)
        assertEquals(listOf("Goa, 2025"), personAlbums)
    }

    @Test
    fun quickTagCluster_mergeIntoExistingPerson_isAtomicAndSingleUndoRevertsBothLinkAndAlias() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val mediaId = insertMedia("merge_tag_1")
        val existingId = repository.dao.insertPerson(
            PersonEntity(
                personUuid = "p_existing",
                displayName = "Ananya",
                relationship = null,
                aliasesJson = "[]",
                editRevision = 1,
                updatedAt = now
            )
        )
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(
                pcId = "pc_home",
                pcPersonId = "pc_clust_9",
                personUuid = null,
                linkState = "unnamed",
                observationCount = 1,
                updatedAt = now
            )
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_clust_9",
                mediaId = mediaId,
                personId = null,
                pcId = "pc_home",
                pcPersonId = "pc_clust_9",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "pc_auto"
            )
        )

        val result = repository.quickTagClusterWithFamilyAlias(
            pcId = "pc_home",
            pcPersonId = "pc_clust_9",
            displayName = "Didi",
            relationshipKey = "sister",
            extraAliases = listOf("badi didi"),
            mergeIntoExistingPersonId = existingId
        )

        val updatedPerson = repository.dao.getPersonById(existingId)!!
        assertEquals("sister", updatedPerson.relationship)
        assertTrue(GalleryRepository.parseAliases(updatedPerson.aliasesJson).any { it.equals("didi", ignoreCase = true) })
        assertEquals(existingId, repository.dao.getFaceById(faceId)?.personId)
        assertEquals("confirmed", repository.dao.getPcPersonLink("pc_home", "pc_clust_9")?.linkState)

        // Single undo must restore BOTH the cluster link/face assignment AND the person's prior metadata
        assertTrue(repository.undoEdit(result.editUuid))
        val revertedPerson = repository.dao.getPersonById(existingId)!!
        assertNull(revertedPerson.relationship)
        assertEquals("[]", revertedPerson.aliasesJson)
        assertNull(repository.dao.getFaceById(faceId)?.personId)
        assertEquals("unnamed", repository.dao.getPcPersonLink("pc_home", "pc_clust_9")?.linkState)
    }

    @Test
    fun mergeUnnamedClusters_andSplitFacesFromCluster_preserveUncertainStateOnUndo() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val m1 = insertMedia("uncertain_m1")
        val m2 = insertMedia("uncertain_m2")

        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(pcId = "pc_home", pcPersonId = "c_target", linkState = "unnamed", observationCount = 1, updatedAt = now)
        )
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(pcId = "pc_home", pcPersonId = "c_source", linkState = "unnamed", observationCount = 1, updatedAt = now)
        )
        val targetFaceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_t1",
                mediaId = m1,
                pcId = "pc_home",
                pcPersonId = "c_target",
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                reviewState = "pc_auto"
            )
        )
        val uncertainFaceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_s1",
                mediaId = m2,
                pcId = "pc_home",
                pcPersonId = "c_source",
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                reviewState = "uncertain",
                suggestedPersonUuid = "p_bhaiya"
            )
        )

        val mergeRes = repository.mergeUnnamedClusters("pc_home", "c_target", "pc_home", "c_source")
        assertEquals("c_target", repository.dao.getFaceById(uncertainFaceId)?.pcPersonId)

        assertTrue(repository.undoEdit(mergeRes.editUuid))
        val afterMergeUndo = repository.dao.getFaceById(uncertainFaceId)!!
        assertEquals("c_source", afterMergeUndo.pcPersonId)
        assertEquals("uncertain", afterMergeUndo.reviewState)
        assertEquals("p_bhaiya", afterMergeUndo.suggestedPersonUuid)

        // Now split that uncertain face out of c_source and undo it
        val splitRes = repository.splitFacesFromCluster("pc_home", "c_source", listOf(uncertainFaceId))
        val movedFace = repository.dao.getFaceById(uncertainFaceId)!!
        assertEquals(GalleryRepository.LOCAL_CLUSTER_SOURCE_ID, movedFace.pcId)

        assertTrue(repository.undoEdit(splitRes.editUuid))
        val afterSplitUndo = repository.dao.getFaceById(uncertainFaceId)!!
        assertEquals("pc_home", afterSplitUndo.pcId)
        assertEquals("c_source", afterSplitUndo.pcPersonId)
        assertEquals("uncertain", afterSplitUndo.reviewState)
        assertEquals("p_bhaiya", afterSplitUndo.suggestedPersonUuid)
        assertNotNull(repository.dao.getFaceById(targetFaceId))
    }

    @Test
    fun splitFacesFromPerson_restoresSourceCoverFaceOnUndo() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val m1 = insertMedia("cover_m1")
        val m2 = insertMedia("cover_m2")
        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p_cover_test", displayName = "Rohan", updatedAt = now)
        )
        val coverFaceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_cover",
                mediaId = m1,
                personId = personId,
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "confirmed",
                manualLock = true
            )
        )
        val keepFaceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_keep",
                mediaId = m2,
                personId = personId,
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                reviewState = "confirmed",
                manualLock = true
            )
        )
        repository.dao.updatePerson(repository.dao.getPersonById(personId)!!.copy(coverFaceId = coverFaceId))

        val splitRes = repository.splitFacesFromPerson(
            personId = personId,
            faceIdsToSplit = listOf(coverFaceId),
            newPersonName = "Kabir"
        )
        assertEquals(keepFaceId, repository.dao.getPersonById(personId)?.coverFaceId)

        assertTrue(repository.undoEdit(splitRes.editUuid))
        assertEquals(coverFaceId, repository.dao.getPersonById(personId)?.coverFaceId)
        assertEquals(personId, repository.dao.getFaceById(coverFaceId)?.personId)
    }

    @Test
    fun reviewUncertainFace_syncsUnnamedParentLinkAndRestoresOnUndo() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val mediaId = insertMedia("review_link_m1")
        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p_mom", displayName = "Mummy", updatedAt = now)
        )
        repository.dao.upsertPcPersonLink(
            PcPersonLinkEntity(
                pcId = "pc_home",
                pcPersonId = "pc_solo",
                personUuid = null,
                linkState = "unnamed",
                observationCount = 1,
                updatedAt = now
            )
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_solo_uncertain",
                mediaId = mediaId,
                personId = null,
                pcId = "pc_home",
                pcPersonId = "pc_solo",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "uncertain",
                suggestedPersonUuid = "p_mom"
            )
        )

        val res = repository.reviewUncertainFace(faceId, approve = true)
        assertEquals(personId, repository.dao.getFaceById(faceId)?.personId)
        val updatedLink = repository.dao.getPcPersonLink("pc_home", "pc_solo")!!
        assertEquals("hidden", updatedLink.linkState)
        assertEquals(0, updatedLink.observationCount)

        assertTrue(repository.undoEdit(res.editUuid))
        val restoredLink = repository.dao.getPcPersonLink("pc_home", "pc_solo")!!
        assertEquals("unnamed", restoredLink.linkState)
        assertEquals(1, restoredLink.observationCount)
        assertEquals("uncertain", repository.dao.getFaceById(faceId)?.reviewState)
    }

    @Test
    fun reconcileFaceCorrections_mutatesInMemoryStateSoRevertSeesPriorAssign() = runBlocking {
        val now = "2026-12-09T10:00:00Z"
        val hash = "reconcile_hash_1"
        val mediaId = insertMedia(hash)
        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p_papa", displayName = "Papa", updatedAt = now)
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_rec_1",
                mediaId = mediaId,
                personId = null,
                pcId = "pc_home",
                pcPersonId = "pc_rec_1",
                observationId = "obs_rec_1",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "pc_auto",
                manualLock = false,
                decisionRevision = 0
            )
        )
        // First correction assigns the face; second correction in the same pass is reverted on the same observation
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr_1",
                fileHash = hash,
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                personUuid = "p_papa",
                observationId = "obs_rec_1",
                action = "assign",
                status = "applied",
                editRevision = 1,
                updatedAt = now,
                editSequence = 1L
            )
        )
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr_2",
                fileHash = hash,
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                personUuid = "p_papa",
                observationId = "obs_rec_1",
                action = "assign",
                status = "reverted",
                editRevision = 2,
                updatedAt = now,
                editSequence = 2L
            )
        )

        repository.reconcileFaceCorrectionsInTx(hash, now)

        val reconciled = repository.dao.getFaceById(faceId)!!
        assertFalse("Sequential reverted correction must unlock the face", reconciled.manualLock)
        assertEquals("Sequential reverted correction must transition reviewState to pc_auto", "pc_auto", reconciled.reviewState)
        assertEquals(personId, reconciled.personId)
        assertEquals(1, reconciled.decisionRevision)
        assertNotNull(repository.dao.getPersonById(personId))
    }

    @Test
    fun pcDeltaCommitter_preservesManualCaptionTranscriptStatus_andExistingFaceDescriptor() = runBlocking {
        val hash = "delta_protect_hash"
        val mediaId = insertMedia(hash, mediaType = "video")
        repository.dao.insertVideoMoment(
            VideoMomentEntity(
                mediaId = mediaId,
                momentType = "manual_caption",
                startSec = 2.0,
                endSec = 6.0,
                transcript = "Bhaiya singing birthday song",
                source = "manual"
            )
        )
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f_desc_keep",
                mediaId = mediaId,
                pcId = "pc_home",
                pcPersonId = "pc_p_desc",
                observationId = "obs_keep_1",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "pc_auto",
                descriptorB64 = "PRESERVED_DESCRIPTOR_B64"
            )
        )

        val deltaJson = JSONObject().apply {
            put("items", JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("file_hash", hash)
                        put("status", "ready")
                        put("scene_description", "Birthday room")
                        put(
                            "stage_results",
                            JSONObject().apply {
                                put(
                                    "speech",
                                    JSONObject().apply {
                                        put("status", "completed")
                                        put("transcript_status", "silent")
                                        put("utterances", JSONArray())
                                    }
                                )
                                put(
                                    "faces",
                                    JSONObject().apply {
                                        put("status", "completed")
                                        put(
                                            "observations",
                                            JSONArray().apply {
                                                put(
                                                    JSONObject().apply {
                                                        put("observation_id", "obs_keep_1")
                                                        put("pc_person_id", "pc_p_desc")
                                                        put("bbox", JSONArray(listOf(0.1, 0.1, 0.5, 0.5)))
                                                        put("confidence", 0.92)
                                                        put("quality_score", 0.85)
                                                    }
                                                )
                                            }
                                        )
                                    }
                                )
                            }
                        )
                    }
                )
            })
        }

        val committer = PcDeltaCommitter(repository)
        committer.commitDeltaAtomically(
            batchId = "batch_protect_1",
            deviceId = "dev_1",
            pcId = "pc_home",
            deltaDigest = "digest_1",
            deltaJson = deltaJson
        )

        val updatedMedia = repository.dao.getMediaItemById(mediaId)!!
        assertEquals(
            "Manual video caption must keep transcriptStatus='ready' even when PC speech is silent",
            "ready",
            updatedMedia.transcriptStatus
        )
        val faces = repository.dao.getFacesForMedia(mediaId)
        assertEquals(1, faces.size)
        assertEquals("PRESERVED_DESCRIPTOR_B64", faces.first().descriptorB64)
    }

    @Test
    fun pcSyncClient_excludesSyntheticClusterRejectionsFromOutboundPages() {
        val now = "2026-12-09T10:00:00Z"
        val scope = AuthorizedSyncScope(
            eligibleCopies = emptyList(),
            itemsToUpload = emptyList(),
            authorizedItemsByHash = emptyMap(),
            authorizedFileHashes = emptySet(),
            authorizedMediaIds = emptySet(),
            allActivePeople = emptyList(),
            peopleEdits = emptyList(),
            pcPersonLinks = emptyList(),
            referenceFacesByPersonUuid = emptyMap(),
            mergeEvents = emptyList(),
            splitEvents = emptyList(),
            noteEdits = emptyList(),
            correctionEdits = emptyList(),
            rejectionEdits = listOf(
                PersonRejectionEntity.canonical("person_uuid_a", "person_uuid_b", now),
                PersonRejectionEntity.canonical("cluster:pc_home::c1", "cluster:on_device::local_split_1", now)
            ),
            maxCorrectionSeqIncluded = 0L
        )

        val client = PcSyncClient(context, repository)
        val pages = client.buildPeopleBootstrapPages(
            batchId = "batch_rej",
            syncMode = "incremental",
            maxRefsPerPerson = 15,
            scope = scope
        )
        assertEquals(1, pages.size)
        val rejArr = pages.first().getJSONArray("person_rejections")
        assertEquals(1, rejArr.length())
        assertEquals("person_uuid_a", rejArr.getJSONObject(0).getString("person_a_uuid"))
        assertEquals("person_uuid_b", rejArr.getJSONObject(0).getString("person_b_uuid"))
    }

    @Test
    fun secureTokenCipher_returnsNullForCorruptedEncryptedBlob_neverRawCiphertext() {
        val corrupted = "ks_gcm_v1:NOT_VALID_BASE64_CIPHERTEXT!!!"
        assertNull(SecureTokenCipher.decryptOrNull(corrupted))
        assertEquals("", SecureTokenCipher.decrypt(corrupted))
        assertEquals("plain_legacy_token", SecureTokenCipher.decryptOrNull("plain_legacy_token"))
    }

    @Test
    fun voiceSearchController_ignoresStaleCallbacksAfterLanguageSwitchOrDismiss() {
        val capturedCallbacks = mutableListOf<VoiceEngineCallbacks>()
        val fakeEngine = object : VoiceRecognitionEngine {
            override fun isAvailable(): Boolean = true
            override fun isOnDeviceAvailable(): Boolean = true
            override fun startListening(
                languageMode: VoiceLanguageMode,
                preferOffline: Boolean,
                callbacks: VoiceEngineCallbacks
            ) {
                capturedCallbacks.add(callbacks)
            }
            override fun stopListening() = Unit
            override fun cancel() = Unit
            override fun destroy() = Unit
        }
        val committed = mutableListOf<String>()
        val controller = VoiceSearchController(fakeEngine) { committed.add(it) }

        controller.openAndStartListening(VoiceLanguageMode.HINGLISH)
        assertEquals(1, capturedCallbacks.size)
        val session1Callbacks = capturedCallbacks[0]

        // Switch language -> starts session 2 and invalidates session 1 callbacks
        controller.selectLanguageMode(VoiceLanguageMode.HINDI)
        assertEquals(2, capturedCallbacks.size)
        val session2Callbacks = capturedCallbacks[1]

        // Late error & final result from session 1 must be ignored completely
        session1Callbacks.onError(SpeechRecognizer.ERROR_NO_MATCH, allowFallbackRetry = false)
        session1Callbacks.onFinalResults(listOf("stale query"))
        assertEquals(VoiceSessionPhase.PREPARING, controller.state.value.phase)
        assertTrue(committed.isEmpty())

        // Active session 2 still works
        session2Callbacks.onReadyForSpeech(isOffline = true)
        assertEquals(VoiceSessionPhase.LISTENING, controller.state.value.phase)

        // Dismiss -> invalidates session 2
        controller.dismiss()
        session2Callbacks.onFinalResults(listOf("post dismiss query"))
        assertTrue(committed.isEmpty())
        assertFalse(controller.state.value.isOverlayVisible)
    }

    @Test
    fun hybridRanker_exactIdMatchOutranksOcrConfusableNearMatch() = runBlocking {
        val exactMediaId = insertMedia("id_exact", ocr = "Vehicle registration MH12DE1433 Pune")
        val nearMediaId = insertMedia("id_near", ocr = "Vehicle registration MH12DE1438 Pune")

        val ranker = HybridRanker(repository)
        val response = ranker.search("MH12DE1433", includeScreenshots = true)

        assertTrue("Expected at least 1 exact result", response.exactResults.isNotEmpty())
        assertEquals(
            "Exact ID match must rank first ahead of near OCR-confusable match",
            exactMediaId,
            response.exactResults.first().timelineItem.copy.mediaId
        )
        val exactCard = response.allResults.firstOrNull { it.timelineItem.copy.mediaId == exactMediaId }
        val nearCard = response.allResults.firstOrNull { it.timelineItem.copy.mediaId == nearMediaId }
        assertNotNull(exactCard)
        if (nearCard != null) {
            assertTrue(
                "Exact ID score (${exactCard!!.score}) must strictly beat near ID score (${nearCard.score})",
                exactCard.score > nearCard.score
            )
        }
    }
}
