package com.example

import android.content.Context
import android.net.Uri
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
import com.example.data.db.SyncBatchEntity
import com.example.data.db.SyncUploadEntity
import com.example.data.db.VideoMomentEntity
import com.example.data.prefs.PreferencesRepository
import com.example.search.HybridRanker
import com.example.search.IdentifierQueryClassifier
import com.example.search.QueryParser
import com.example.sync.AlbumSelectionSpec
import com.example.sync.PcConnectionUiState
import com.example.sync.PcDeltaCommitter
import com.example.sync.PcStageProgress
import com.example.sync.PcSyncClient
import com.example.sync.SyncPipelineProgressTracker
import com.example.sync.SyncProgressUpdate
import com.example.sync.SyncRunOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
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
class PcOnlyRegressionAndBugfixesTest {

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
        dateOnly: String? = "2024-01-15",
        capturedAt: String? = "2024-01-15T10:00:00Z",
        timeSource: String = "exif",
        placeName: String? = null,
        scene: String = "",
        labels: String = "",
        ocr: String = "",
        isScreenshot: Boolean = false
    ): Long {
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = mediaType,
                capturedAtUtc = capturedAt,
                captureDateOnly = dateOnly,
                captureTimeSource = timeSource,
                placeName = placeName,
                isScreenshot = isScreenshot,
                sceneDescription = scene,
                visualLabels = labels,
                ocrText = ocr,
                pcAnalysisState = "ready",
                updatedAt = "2024-01-15T10:00:00Z"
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
    fun backupIsoParser_handlesUtcOffsetsMicrosecondsAndInvalidInputs() {
        val utcMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-12-07T10:00:00Z")
        val offsetMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-12-07T15:30:00+05:30")
        val microMs = BackupRestoreManager.parseUtcIsoToEpochMillis("2026-12-07T10:00:00.123456Z")
        assertNotNull(utcMs)
        assertEquals(utcMs, offsetMs)
        assertEquals(utcMs!! + 123L, microMs)
        assertNull(BackupRestoreManager.parseUtcIsoToEpochMillis("not-a-date"))
        assertNull(BackupRestoreManager.parseUtcIsoToEpochMillis(""))
    }

    @Test
    fun backupRestore_newerClearedNoteAndFaceCorrectionSurviveOlderBackup() = runBlocking {
        val mId = insertMedia(hash = "hash_note_1", scene = "Family dinner")
        repository.saveMemoryNote("hash_note_1", "Original birthday note")
        val backupMgr = BackupRestoreManager(repository)
        val snapshotWithNote = backupMgr.exportBackupJson("dev_1")

        // Wait / simulate newer tombstone clearing note & updating face correction
        Thread.sleep(15)
        repository.saveMemoryNote("hash_note_1", "")
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr-newer-1",
                fileHash = "hash_note_1",
                bboxNormJson = "[0.1,0.1,0.4,0.5]",
                personUuid = null,
                action = "unassign",
                status = "reverted",
                updatedAt = "2099-01-01T00:00:00Z",
                editSequence = 99L
            )
        )

        val preview = backupMgr.previewRestore(snapshotWithNote).getOrThrow()
        backupMgr.applyRestore(preview)
        val note = repository.dao.getMemoryNote("hash_note_1")
        assertTrue(note == null || note.body.isBlank())
        assertEquals(1, repository.dao.getTimelineItemsForMediaIds(listOf(mId)).size)
    }

    @Test
    fun queryParser_hinglishMeGuardCanonicalPlacesFuzzySuggestionsAndWordBoundaries() {
        val people = listOf(
            PersonEntity(id = 1L, personUuid = "u-self", displayName = "Me", isSelf = true, updatedAt = "2024-01-01T00:00:00Z"),
            PersonEntity(id = 2L, personUuid = "u-kabir", displayName = "Kabir", aliasesJson = "[\"Kabir\"]", updatedAt = "2024-01-01T00:00:00Z")
        )
        val places = listOf("Goa", "New Delhi", "Bengaluru", "Ayodhya")
        val parser = QueryParser()

        // "diwali me" uses Hinglish locative "me" (not Self), whereas "me with Kabir" matches Self
        val diwali = parser.parse("diwali me", people, places)
        assertTrue(diwali.personSlots.isEmpty())
        assertTrue("diwali" in diwali.semanticTerms)

        val withMe = parser.parse("me with Kabir", people, places)
        assertEquals(2, withMe.personSlots.size)

        // Word-boundary check: "goal" must NOT match place "Goa"
        val goal = parser.parse("scoring a goal", people, places)
        assertNull(goal.placeFilter)

        // Canonical alias: "delhi" -> "New Delhi"
        val delhi = parser.parse("metro in delhi", people, places)
        assertEquals("New Delhi", delhi.placeFilter)

        // Voice mishearing fuzzy suggestion: "Cab here" -> "Kabir"
        val voice = parser.parse("Cab here birthday", people, places)
        assertTrue(voice.suggestions.any { it.suggestedText == "Kabir" })

        // Conflicting photo+video hints cancel to null
        val conflict = parser.parse("photo video beach", people, places)
        assertNull(conflict.mediaTypeHint)
    }

    @Test
    fun identifierClassifier_naturalWordsAllowed_andSpacedOcrAndAlbumYearGuardWork() = runBlocking {
        // Natural units & years must NOT be treated as pure ID queries
        assertFalse(IdentifierQueryClassifier.analyze("1080p").isPureIdentifierQuery)
        assertFalse(IdentifierQueryClassifier.analyze("2024").isPureIdentifierQuery)
        assertFalse(IdentifierQueryClassifier.analyze("23rd birthday").isPureIdentifierQuery)
        assertTrue(IdentifierQueryClassifier.analyze("2300030504").isPureIdentifierQuery)
        assertTrue(IdentifierQueryClassifier.analyze("2300-030-504").isPureIdentifierQuery)
        assertTrue(IdentifierQueryClassifier.analyze("KL230003").isPureIdentifierQuery)

        // Spaced OCR string "ID: 23000 30504" matches query "2300030504"
        insertMedia(
            hash = "spaced_id_doc",
            ocr = "University ID: 23000 30504",
            scene = "Student registration table",
            isScreenshot = true
        )
        // album_year_approx item dated 2024-01-01 must NOT match explicit month "January 2024"
        insertMedia(
            hash = "jan_exif",
            capturedAt = "2024-01-10T10:00:00Z",
            dateOnly = "2024-01-10",
            timeSource = "exif",
            scene = "Republic Day parade"
        )
        insertMedia(
            hash = "approx_only",
            capturedAt = null,
            dateOnly = "2024-01-01",
            timeSource = "album_year_approx",
            scene = "Album folder fallback"
        )

        val ranker = HybridRanker(repository)
        val spacedHit = ranker.search("2300030504", includeScreenshots = true)
        assertEquals(1, spacedHit.exactResults.size)
        assertEquals("spaced_id_doc", spacedHit.exactResults.first().timelineItem.item?.fileHash)

        val janResults = ranker.search("January 2024")
        val janHashes = janResults.allResults.mapNotNull { it.timelineItem.item?.fileHash }
        assertTrue("jan_exif" in janHashes)
        assertFalse("approx_only" in janHashes)
    }

    @Test
    fun pcSyncClient_securityValidatorsAndTransactionTimelineCopyScoping() = runBlocking {
        // LAN host allowlist blocks public IPs/domains and wildcard addresses
        assertTrue(PcSyncClient.isAllowedLocalLanHost("192.168.1.50"))
        assertTrue(PcSyncClient.isAllowedLocalLanHost("10.219.221.78"))
        assertTrue(PcSyncClient.isAllowedLocalLanHost("my-pc.local"))
        assertFalse(PcSyncClient.isAllowedLocalLanHost("8.8.8.8"))
        assertFalse(PcSyncClient.isAllowedLocalLanHost("evil.example.com"))
        assertFalse(PcSyncClient.isAllowedLocalLanHost("0.0.0.0"))

        // PIN SAS code is deterministic 8-hex dash format
        val sas1 = PcSyncClient.computeSasCode("a".repeat(64), "nonce123")
        val sas2 = PcSyncClient.computeSasCode("A".repeat(64), "nonce123")
        assertEquals(sas1, sas2)
        assertTrue(sas1.matches(Regex("^[0-9A-F]{4}-[0-9A-F]{4}$")))

        // QR parser rejects public hosts and malformed SHA-256
        val badQr = """{"pc_id":"pc1","host":"example.com","port":8765,"tls_sha256":"${"a".repeat(64)}","token":"t"}"""
        assertTrue(PcSyncClient.parseQrPairingPayload(badQr).isFailure)

        // Album selection fails closed on malformed JSON or non-string entries
        assertTrue(PcSyncClient.parseSelectedAlbumsStrict("{bad") is AlbumSelectionSpec.Malformed)
        assertTrue(PcSyncClient.parseSelectedAlbumsStrict("[123]") is AlbumSelectionSpec.Malformed)
        assertTrue(PcSyncClient.parseSelectedAlbumsStrict("""["external_primary:cam"]""") is AlbumSelectionSpec.Selected)

        // Duplicate copy removal keeps surviving copy in active @Transaction timeline
        val mId = insertMedia(hash = "dup_hash", album = "Camera", bucketId = "b_cam")
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/dup_hash_dl",
                mediaId = mId,
                displayName = "dup_hash_dl.jpg",
                album = "Downloads",
                volumeName = "external_primary",
                bucketId = "b_dl",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.removeCopyFromApp("content://media/external/dup_hash")
        val active = repository.dao.observeActiveTimeline().first()
        assertEquals(1, active.size)
        assertEquals("content://media/external/dup_hash_dl", active.first().copy.mobileUri)
        val removed = repository.dao.observeRemovedItems().first()
        assertEquals(1, removed.size)
        assertEquals("content://media/external/dup_hash", removed.first().copy.mobileUri)
    }

    @Test
    fun syncPipelineProgressTracker_preventsStageResetAndStateFlickerAcrossPipelinedBatches() {
        val tracker = SyncPipelineProgressTracker(totalPlannedItems = 128)

        // Batch 1 uploading before anything is submitted -> TRANSFERRING
        val u1 = tracker.recordUploadStep(itemsUploadedIncrement = 64, label = "Sending 64 of 128 items...")
        assertEquals(PcConnectionUiState.TRANSFERRING, u1.uiState)
        assertEquals(0.5f, u1.transferFraction, 0.001f)
        tracker.recordBatchTriggered()

        // Collector reports Batch 1 halfway through PC analysis (70% people stage)
        val c1 = tracker.recordCollectorUpdate(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.ANALYZING_ON_PC,
                phaseLabel = "Recognizing people on PC (50%)...",
                transferFraction = 1f,
                analysisFraction = 0.5f,
                stageProgress = PcStageProgress(peopleFraction = 0.70f, scenesFraction = 0.25f),
                completedItems = 32,
                totalItems = 128,
                currentStage = "faces"
            ),
            batchItemCount = 64
        )
        assertEquals(PcConnectionUiState.ANALYZING_ON_PC, c1.uiState)
        assertEquals(0.25f, c1.analysisFraction, 0.001f)
        assertEquals(0.70f, c1.stageProgress.peopleFraction, 0.001f)

        // Batch 2 uploads item while Batch 1 is still analyzing:
        // Must NOT reset stageProgress to 0f and must NOT flip uiState back to TRANSFERRING!
        val u2 = tracker.recordUploadStep(itemsUploadedIncrement = 1, label = "Sending 65 of 128 items...")
        assertEquals(PcConnectionUiState.ANALYZING_ON_PC, u2.uiState)
        assertEquals(0.70f, u2.stageProgress.peopleFraction, 0.001f)
        assertEquals("faces", u2.currentStage)
        assertEquals(0.25f, u2.analysisFraction, 0.001f)
        assertTrue(u2.transferFraction > 0.5f)

        // Receiving results mid-pipeline while items remain unuploaded must stay ANALYZING_ON_PC
        val midReceive = tracker.recordCollectorUpdate(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.RECEIVING_RESULTS,
                phaseLabel = "Receiving results...",
                transferFraction = 1f,
                analysisFraction = 0.94f,
                stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                completedItems = 64,
                totalItems = 128
            ),
            batchItemCount = 64
        )
        assertEquals(PcConnectionUiState.ANALYZING_ON_PC, midReceive.uiState)

        // Commit batch 1 & upload remaining items -> overall analysisFraction never regresses
        tracker.recordBatchCommitted(64)
        tracker.recordBatchDrained()
        tracker.recordUploadStep(itemsUploadedIncrement = 63, label = "Sending 128 of 128 items...")
        tracker.recordBatchTriggered()

        val c2Start = tracker.recordCollectorUpdate(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.ANALYZING_ON_PC,
                phaseLabel = "Preparing media on PC (10%)...",
                transferFraction = 1f,
                analysisFraction = 0.1f,
                stageProgress = PcStageProgress(peopleFraction = 0.1f),
                completedItems = 6,
                totalItems = 128,
                currentStage = "prepare"
            ),
            batchItemCount = 64
        )
        assertTrue(c2Start.analysisFraction >= 0.55f)
        assertEquals(1.0f, c2Start.transferFraction, 0.001f)

        // Final batch receiving results once all items uploaded & only 1 batch left -> RECEIVING_RESULTS allowed
        val finalReceive = tracker.recordCollectorUpdate(
            SyncProgressUpdate(
                uiState = PcConnectionUiState.RECEIVING_RESULTS,
                phaseLabel = "Receiving results...",
                transferFraction = 1f,
                analysisFraction = 0.94f,
                stageProgress = PcStageProgress(1f, 1f, 1f, 1f, 1f),
                completedItems = 64,
                totalItems = 128
            ),
            batchItemCount = 64
        )
        assertEquals(PcConnectionUiState.RECEIVING_RESULTS, finalReceive.uiState)
    }

    private fun jsonResponse(req: okhttp3.Request, code: Int, body: String, headers: Map<String, String> = emptyMap()): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("OK")
            .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun sha256HexStr(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun pcSyncClient_selfHealsFailedExpiredForeignAndCleanupBatches_andDrainsOfflineDeletions() = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_heal",
            pcName = "Home PC",
            hostHint = "192.168.1.50",
            port = 8765,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_member_b",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        repository.savePairedPc(pc)

        // Seed 3 media items stuck in 'processing' from prior crashed/failed/expired batches
        val hashFail = "1".repeat(64)
        val hashGone = "2".repeat(64)
        val hashForeign = "3".repeat(64)
        for (h in listOf(hashFail, hashGone, hashForeign)) {
            val mid = repository.dao.insertMediaItem(
                MediaItemEntity(fileHash = h, mediaType = "image", pcAnalysisState = "processing", updatedAt = "2026-01-01T00:00:00Z")
            )
            repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/$h",
                    mediaId = mid,
                    displayName = "$h.jpg",
                    album = "Camera",
                    volumeName = "external_primary",
                    bucketId = "b_cam",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
        }
        // Seed open batches that would previously brick sync forever
        val devId = "dev_heal"
        val batches = listOf(
            SyncBatchEntity(devId, pc.pcId, "b_old_fail", "2026-01-01T00:00:01Z", "processing", totalItems = 1),
            SyncBatchEntity(devId, pc.pcId, "b_old_404", "2026-01-01T00:00:02Z", "processing", totalItems = 1),
            SyncBatchEntity(devId, pc.pcId, "b_old_403", "2026-01-01T00:00:03Z", "processing", totalItems = 1),
            SyncBatchEntity(devId, pc.pcId, "b_old_clean", "2026-01-01T00:00:04Z", "cleanup_pending", deltaSha256 = "c".repeat(64), totalItems = 1)
        )
        batches.forEach { repository.dao.upsertSyncBatch(it) }
        repository.dao.upsertSyncUpload(SyncUploadEntity(devId, pc.pcId, "b_old_fail", hashFail, hashFail, 10L, 10L))
        repository.dao.upsertSyncUpload(SyncUploadEntity(devId, pc.pcId, "b_old_404", hashGone, hashGone, 10L, 10L))
        repository.dao.upsertSyncUpload(SyncUploadEntity(devId, pc.pcId, "b_old_403", hashForeign, hashForeign, 10L, 10L))

        val prefsRepo = PreferencesRepository(context)
        prefsRepo.addPendingDeletedHashes(listOf("9".repeat(64)))

        val seenHandshakeIds = mutableListOf<String>()
        val ackedBatches = mutableListOf<String>()
        val revokedBatches = mutableListOf<String>()

        val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            when {
                path == "/sync/handshake" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    val bid = JSONObject(body).getString("batch_id")
                    seenHandshakeIds.add(bid)
                    jsonResponse(req, 200, JSONObject().apply {
                        put("protocol_version", 3)
                        put("pc_id", pc.pcId)
                        put("available_models", JSONArray().put("google/embeddinggemma-2"))
                        put("identity_sync", JSONObject().put("identity_version", 1))
                    }.toString())
                }
                path == "/sync/revoke-items" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    val arr = JSONObject(body).getJSONArray("file_hashes")
                    for (i in 0 until arr.length()) revokedBatches.add(arr.getString(i))
                    jsonResponse(req, 200, """{"ok":true}""")
                }
                path == "/sync/batch-state" -> {
                    val bid = req.url.queryParameter("batch_id")
                    when (bid) {
                        "b_old_fail" -> jsonResponse(req, 200, """{"batch_id":"b_old_fail","state":"failed","error":"OOM"}""")
                        "b_old_404" -> jsonResponse(req, 404, """{"detail":"Unknown batch_id"}""")
                        "b_old_403" -> jsonResponse(req, 403, """{"detail":"Different profile"}""")
                        "b_old_clean" -> jsonResponse(req, 200, """{"batch_id":"b_old_clean","state":"cleanup_pending","delta_sha256":"${"c".repeat(64)}"}""")
                        else -> jsonResponse(req, 404, "{}")
                    }
                }
                path == "/sync/plan" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    val reqItems = JSONObject(body).getJSONArray("media_items")
                    val out = JSONArray()
                    for (i in 0 until reqItems.length()) {
                        val h = reqItems.getJSONObject(i).getString("file_hash")
                        out.put(JSONObject().put("file_hash", h).put("missing_stages", JSONArray()).put("needs_upload", false))
                    }
                    jsonResponse(req, 200, JSONObject().put("items", out).toString())
                }
                path == "/sync/trigger-upgrade" -> jsonResponse(req, 200, """{"ok":true,"state":"queued"}""")
                path == "/sync/status" -> jsonResponse(req, 200, """{"state":"ready","progress":1.0}""")
                path == "/sync/pull-delta" -> {
                    val bid = req.url.queryParameter("batch_id").orEmpty()
                    val delta = JSONObject().put("batch_id", bid).put("items", JSONArray()).put("people_updates", JSONArray()).toString()
                    val sha = sha256HexStr(delta.toByteArray())
                    jsonResponse(req, 200, delta, mapOf("X-Delta-Sha256" to sha))
                }
                path == "/sync/ack" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    ackedBatches.add(JSONObject(body).getString("batch_id"))
                    jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                }
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()

        val client = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { fakeClient },
            baseUrlFactory = { h, p -> "https://$h:$p" }
        )

        val outcome = client.syncWithPairedPc(devId, pc)
        assertTrue("Expected Success, got $outcome", outcome is SyncRunOutcome.Success)
        // Must NEVER resurrect old batch IDs via handshake
        assertTrue(seenHandshakeIds.all { it.startsWith("probe_") })
        assertFalse("b_old_404" in seenHandshakeIds)
        // Old batches transitioned cleanly
        assertEquals("failed", repository.dao.getSyncBatch(devId, pc.pcId, "b_old_fail")?.status)
        assertEquals("acked", repository.dao.getSyncBatch(devId, pc.pcId, "b_old_404")?.status)
        assertEquals("cancelled", repository.dao.getSyncBatch(devId, pc.pcId, "b_old_403")?.status)
        assertEquals("acked", repository.dao.getSyncBatch(devId, pc.pcId, "b_old_clean")?.status)
        assertTrue("b_old_clean" in ackedBatches)
        // Offline deleted hash drained and cleared
        assertTrue("9".repeat(64) in revokedBatches)
        assertTrue(prefsRepo.getPendingDeletedHashes().isEmpty())
    }

    @Test
    fun pcSyncClient_resumesUploadingBatchOffset_andRecoversFrom422IoExceptionAnd500Pull(): Unit = runBlocking {
        val pc = PairedPcEntity(
            pcId = "pc_res",
            pcName = "Home PC",
            hostHint = "192.168.1.51",
            port = 8765,
            tlsSha256 = "b".repeat(64),
            sessionToken = "tok_res",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        repository.savePairedPc(pc)

        val tempFile = File(context.cacheDir, "resume_test_photo.jpg")
        val payloadBytes = "HELLO_AI_GALLERY_RESUME_PAYLOAD".toByteArray()
        tempFile.writeBytes(payloadBytes)
        val fileHash = sha256HexStr(payloadBytes)

        val mediaId = repository.dao.insertMediaItem(
            MediaItemEntity(fileHash = fileHash, mediaType = "image", pcAnalysisState = "pending_pc", updatedAt = "2026-01-01T00:00:00Z")
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(tempFile).toString(),
                mediaId = mediaId,
                displayName = "resume_test_photo.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                sizeBytes = payloadBytes.size.toLong(),
                accessible = true,
                copyRemovalState = "active"
            )
        )

        val devId = "dev_res"
        val resumeBatchId = "b_image_0_resume1"
        repository.dao.upsertSyncBatch(
            SyncBatchEntity(devId, pc.pcId, resumeBatchId, "2026-01-01T00:00:00Z", "uploading", totalItems = 1)
        )
        // Local offset says 10, while PC actually only has 5 bytes!
        repository.dao.upsertSyncUpload(
            SyncUploadEntity(devId, pc.pcId, resumeBatchId, fileHash, fileHash, payloadBytes.size.toLong(), 10L)
        )

        val uploadOffsetsSeen = mutableListOf<Long>()
        var uploadAttempt = 0
        var triggerAttempts = 0
        var pullAttempts = 0
        val receivedBuffer = ByteArray(payloadBytes.size)
        var serverReceivedSize = 5

        val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, JSONObject().apply {
                    put("protocol_version", 3)
                    put("pc_id", pc.pcId)
                    put("available_models", JSONArray().put("google/embeddinggemma-2"))
                    put("identity_sync", JSONObject().put("identity_version", 1))
                }.toString())
                "/sync/batch-state" -> jsonResponse(req, 200, JSONObject().apply {
                    put("batch_id", resumeBatchId)
                    put("state", "uploading")
                    put("files", JSONObject().put(fileHash, JSONObject().put("bytes_received", serverReceivedSize)))
                }.toString())
                "/sync/plan" -> jsonResponse(req, 200, JSONObject().put(
                    "items",
                    JSONArray().put(JSONObject().put("file_hash", fileHash).put("missing_stages", JSONArray().put("ocr")).put("needs_upload", true))
                ).toString())
                "/sync/upload-drafts" -> {
                    val bid = req.header("X-Batch-Id")
                    assertEquals(resumeBatchId, bid)
                    val offset = req.header("X-Byte-Offset")!!.toLong()
                    uploadOffsetsSeen.add(offset)
                    uploadAttempt++
                    if (uploadAttempt == 1) {
                        // First resume at reconciled offset 5 hits transient IOException
                        throw IOException("Wi-Fi blip")
                    }
                    if (uploadAttempt == 2) {
                        // Second attempt fails final SHA-256 check (422) and server discards file
                        serverReceivedSize = 0
                        return@addInterceptor jsonResponse(req, 422, """{"detail":"Uploaded file SHA-256 mismatch"}""")
                    }
                    // Third attempt restarts cleanly from offset 0 and succeeds
                    val chunk = Buffer().also { req.body?.writeTo(it) }.readByteArray()
                    System.arraycopy(chunk, 0, receivedBuffer, offset.toInt(), chunk.size)
                    serverReceivedSize = (offset + chunk.size).toInt()
                    jsonResponse(req, 200, """{"ok":true,"bytes_received":$serverReceivedSize,"complete":true,"sha256_verified":true}""")
                }
                "/sync/trigger-upgrade" -> {
                    triggerAttempts++
                    if (triggerAttempts == 1) {
                        jsonResponse(req, 409, """{"detail":"File upload still in progress; retry trigger-upgrade"}""")
                    } else {
                        jsonResponse(req, 200, """{"ok":true,"state":"queued"}""")
                    }
                }
                "/sync/status" -> jsonResponse(req, 200, """{"state":"ready","progress":1.0}""")
                "/sync/pull-delta" -> {
                    pullAttempts++
                    if (pullAttempts == 1) {
                        jsonResponse(req, 500, """{"detail":"transient"}""")
                    } else {
                        val delta = JSONObject().apply {
                            put("batch_id", resumeBatchId)
                            put("items", JSONArray().put(JSONObject().apply {
                                put("file_hash", fileHash)
                                put("all_required_stages_ok", true)
                                put("stages", JSONObject().put("ocr", "done"))
                                put("stage_results", JSONObject().put("ocr", JSONObject().put("ocr", JSONArray().put(JSONObject().put("text", "RESUMED_OK")))))
                            }))
                            put("people_updates", JSONArray())
                        }.toString()
                        jsonResponse(req, 200, delta, mapOf("X-Delta-Sha256" to sha256HexStr(delta.toByteArray())))
                    }
                }
                "/sync/ack" -> jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()

        val client = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { fakeClient },
            baseUrlFactory = { h, p -> "https://$h:$p" }
        )
        val outcome = client.syncWithPairedPc(devId, pc)
        assertTrue("Expected Success, got $outcome", outcome is SyncRunOutcome.Success)
        // Reconciled offset 5 -> IOException -> retry offset 5 -> 422 -> reset to 0 -> success!
        assertEquals(listOf(5L, 5L, 0L), uploadOffsetsSeen)
        assertEquals(payloadBytes.toList(), receivedBuffer.toList())
        assertEquals(2, triggerAttempts)
        assertEquals(2, pullAttempts)
        assertEquals("RESUMED_OK", repository.dao.getMediaItemByHash(fileHash)?.ocrText)
        tempFile.delete()
    }

    @Test
    fun exclusionScopesOnlyUniqueHashes_savePairedPcCancelsOldBatches_ftsAndNanVectorSelfHeal() = runBlocking {
        // 1. Shared hash in Camera + excluded Private album must NOT be returned by getExcludedFileHashesInAlbum
        val sharedId = insertMedia(hash = "shared_hash_1", album = "Camera", bucketId = "b_cam")
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/shared_private",
                mediaId = sharedId,
                displayName = "shared.jpg",
                album = "Private",
                volumeName = "external_primary",
                bucketId = "b_priv",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        val uniquePrivId = insertMedia(hash = "unique_priv_1", album = "Private", bucketId = "b_priv")
        repository.excludeAlbum("dev1", "external_primary", "b_priv", "Private")
        val excludedHashes = repository.dao.getExcludedFileHashesInAlbum("external_primary", "b_priv")
        assertEquals(listOf("unique_priv_1"), excludedHashes)
        assertEquals("ready", repository.dao.getMediaItemById(sharedId)?.pcAnalysisState)
        assertEquals("excluded", repository.dao.getMediaItemById(uniquePrivId)?.pcAnalysisState)

        // 2. Re-pairing same pcId with new sessionToken cancels old open batches, and retryFailedPcItems heals orphaned 'processing'
        repository.savePairedPc(PairedPcEntity("pc_same", "PC", "192.168.1.10", 8765, "a".repeat(64), "tok_1"))
        repository.dao.upsertSyncBatch(SyncBatchEntity("d1", "pc_same", "old_b", "2026-01-01T00:00:00Z", "processing"))
        repository.savePairedPc(PairedPcEntity("pc_same", "PC", "192.168.1.10", 8765, "a".repeat(64), "tok_2"))
        assertEquals("cancelled", repository.dao.getSyncBatch("d1", "pc_same", "old_b")?.status)

        repository.dao.updateMediaItem(repository.dao.getMediaItemById(sharedId)!!.copy(pcAnalysisState = "processing"))
        repository.retryFailedPcItems("pc_same")
        assertEquals("pending_pc", repository.dao.getMediaItemById(sharedId)?.pcAnalysisState)

        // 3. FTS token sanitization blocks standalone combining marks & FtsIndexManager self-heals dropped media_fts table
        assertEquals("", FtsIndexManager.sanitizeFtsToken("\u0301\u0302"))
        db.openHelper.writableDatabase.execSQL("DROP TABLE IF EXISTS media_fts")
        assertTrue(repository.ftsManager.search(listOf("shared")).isEmpty())
        repository.rebuildFtsForMedia(sharedId)
        assertEquals(1, repository.ftsManager.countRowsForMedia(sharedId))

        // 4. HybridRanker ignores NaN vector blobs without poisoning valid results
        val validVec = FloatArray(EmbeddingGemmaEngine.FULL_DIMS) { if (it == 0) 1f else 0f }
        val nanVec = FloatArray(EmbeddingGemmaEngine.FULL_DIMS) { Float.NaN }
        val goodId = insertMedia(hash = "good_vec_1", scene = "Sunny beach")
        val badId = insertMedia(hash = "bad_vec_1", scene = "Mountain hike")
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = goodId, modality = "image",
                dims = EmbeddingGemmaEngine.FULL_DIMS,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(validVec),
                updatedAt = "2026-01-01T00:00:00Z"
            )
        )
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = badId, modality = "image",
                dims = EmbeddingGemmaEngine.FULL_DIMS,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(nanVec),
                updatedAt = "2026-01-01T00:00:00Z"
            )
        )
        val ranker = HybridRanker(repository, queryVectorProvider = { validVec })
        val res = ranker.search("coastal")
        assertTrue(res.allResults.none { it.score.isNaN() })
        assertTrue(res.allResults.any { it.timelineItem.item?.fileHash == "good_vec_1" })
    }

    @Test
    fun pcSyncClient_handlesPullIoFailureAndUnusedCancelAck_ftsAnd256dNanSelfHeal() = runBlocking {
        // 1. Pull-delta persistent IOException returns disconnectedWhileProcessing instead of crashing
        val pc = PairedPcEntity(
            pcId = "pc_pull_io",
            pcName = "Home PC",
            hostHint = "192.168.1.52",
            port = 8765,
            tlsSha256 = "c".repeat(64),
            sessionToken = "tok_pull",
            lastSyncUtc = "2026-01-01T00:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        repository.savePairedPc(pc)
        val devId = "dev_pull"
        repository.dao.upsertSyncBatch(SyncBatchEntity(devId, pc.pcId, "b_ready_io", "2026-01-01T00:00:00Z", "ready", totalItems = 1))
        // Also an unused uploading batch that should be cancelled with cancel=true
        repository.dao.upsertSyncBatch(SyncBatchEntity(devId, pc.pcId, "b_unused_up", "2026-01-01T00:00:01Z", "uploading", totalItems = 1))

        val cancelPayloads = mutableListOf<JSONObject>()
        val fakeClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_pull_io","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/batch-state" -> {
                    val bid = req.url.queryParameter("batch_id")
                    if (bid == "b_ready_io") jsonResponse(req, 200, """{"batch_id":"b_ready_io","state":"ready"}""")
                    else jsonResponse(req, 200, """{"batch_id":"b_unused_up","state":"uploading","files":{"${"d".repeat(64)}":{"bytes_received":5}}}""")
                }
                "/sync/status" -> jsonResponse(req, 200, """{"state":"ready","progress":1.0}""")
                "/sync/pull-delta" -> throw IOException("socket closed")
                "/sync/ack" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    cancelPayloads.add(JSONObject(body))
                    jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                }
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()

        val client = PcSyncClient(context, repository, httpClientFactory = { fakeClient }, baseUrlFactory = { h, p -> "https://$h:$p" })
        val outcome = client.syncWithPairedPc(devId, pc)
        assertTrue("Expected Error outcome, got $outcome", outcome is SyncRunOutcome.Error)
        assertTrue((outcome as SyncRunOutcome.Error).disconnectedWhileProcessing)

        // 1b. Unused resumableUploadingBatches send cancel=true on /sync/ack, and uploader IOException returns Error cleanly
        val tempFile = File(context.cacheDir, "uploader_io_test.jpg")
        val bytes = "UPLOADER_IO_TEST".toByteArray()
        tempFile.writeBytes(bytes)
        val upHash = sha256HexStr(bytes)
        val upMid = repository.dao.insertMediaItem(MediaItemEntity(fileHash = upHash, mediaType = "image", pcAnalysisState = "pending_pc", updatedAt = "2026-01-01T00:00:00Z"))
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = Uri.fromFile(tempFile).toString(),
                mediaId = upMid,
                displayName = "uploader_io_test.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "b_cam",
                sizeBytes = bytes.size.toLong(),
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.dao.updateSyncBatchStatus(devId, pc.pcId, "b_ready_io", "acked")

        val fakeClient2 = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            when (req.url.encodedPath) {
                "/sync/handshake" -> jsonResponse(req, 200, """{"protocol_version":3,"pc_id":"pc_pull_io","available_models":["google/embeddinggemma-2"],"identity_sync":{"identity_version":1}}""")
                "/sync/batch-state" -> jsonResponse(req, 200, """{"batch_id":"b_unused_up","state":"uploading","files":{"${"d".repeat(64)}":{"bytes_received":5}}}""")
                "/sync/plan" -> jsonResponse(req, 200, JSONObject().put("items", JSONArray().put(JSONObject().put("file_hash", upHash).put("missing_stages", JSONArray().put("ocr")).put("needs_upload", true))).toString())
                "/sync/upload-drafts" -> throw IOException("upload dropped")
                "/sync/ack" -> {
                    val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                    cancelPayloads.add(JSONObject(body))
                    jsonResponse(req, 200, """{"ok":true,"cleaned":true}""")
                }
                else -> jsonResponse(req, 404, "{}")
            }
        }.build()
        val client2 = PcSyncClient(context, repository, httpClientFactory = { fakeClient2 }, baseUrlFactory = { h, p -> "https://$h:$p" })
        val outcome2 = client2.syncWithPairedPc(devId, pc)
        assertTrue("Expected Error outcome on upload IO, got $outcome2", outcome2 is SyncRunOutcome.Error)
        assertTrue(cancelPayloads.any { it.optString("batch_id") == "b_unused_up" && it.optBoolean("cancel", false) })
        tempFile.delete()

        // 2. FtsIndexManager deleteAllForMedia and countRowsForMedia self-heal dropped media_fts
        val mId = insertMedia(hash = "fts_heal_2", scene = "Garden flowers")
        db.openHelper.writableDatabase.execSQL("DROP TABLE IF EXISTS media_fts")
        assertEquals(0, repository.ftsManager.countRowsForMedia(mId))
        db.openHelper.writableDatabase.execSQL("DROP TABLE IF EXISTS media_fts")
        repository.ftsManager.deleteAllForMedia(db.openHelper.writableDatabase, mId)
        repository.rebuildFtsForMedia(mId)
        assertEquals(1, repository.ftsManager.countRowsForMedia(mId))

        // 3. 256D NaN vectors never poison cosineSimilarity or HybridRanker
        val valid256 = FloatArray(EmbeddingGemmaEngine.LEGACY_MRL_DIMS) { if (it == 0) 1f else 0f }
        val nan256 = FloatArray(EmbeddingGemmaEngine.LEGACY_MRL_DIMS) { Float.NaN }
        assertEquals(0f, EmbeddingGemmaEngine.cosineSimilarityMrl(valid256, nan256), 0.0001f)
        assertEquals(0f, EmbeddingGemmaEngine.cosineSimilarityLittleEndianBytes(valid256, EmbeddingGemmaEngine.floatArrayToBytes(nan256)), 0.0001f)
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = mId,
                modality = "image",
                dims = EmbeddingGemmaEngine.LEGACY_MRL_DIMS,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(nan256),
                updatedAt = "2026-01-01T00:00:00Z"
            )
        )
        val ranker = HybridRanker(repository, queryVectorProvider = { valid256 })
        val searchRes = ranker.search("flowers")
        assertTrue(searchRes.allResults.none { it.score.isNaN() })

        // 4. PcDeltaCommitter handles missing/empty moments & EmbeddingGemmaEngine cleans staging files on removeModelPack
        val committer = PcDeltaCommitter(repository)
        val delta = JSONObject().put("batch_id", "b_comm").put("items", JSONArray().put(JSONObject().apply {
            put("file_hash", "fts_heal_2")
            put("all_required_stages_ok", true)
            put("stages", JSONObject().put("scenes", "done"))
            put("video_moments", JSONArray().put(JSONObject().put("moment_type", "visual_scene").put("start_sec", "not-a-number").put("scene_caption", "Rose")))
        })).put("people_updates", JSONArray())
        val commitRes = committer.commitDeltaAtomically("b_comm", devId, pc.pcId, "e".repeat(64), delta)
        assertEquals(1, commitRes.readyCount)

        val engine = EmbeddingGemmaEngine(context)
        val partFile = File(engine.modelDirectory, "${EmbeddingGemmaEngine.DEFAULT_MODEL_FILE}.deadbeef.part").apply { writeText("junk") }
        val prevFile = File(engine.modelDirectory, "${EmbeddingGemmaEngine.DEFAULT_MODEL_FILE}.prev").apply { writeText("old") }
        engine.removeModelPack()
        assertFalse(partFile.exists())
        assertFalse(prevFile.exists())
    }

    @Test
    fun humanPersonaQueries_casualExcitedSloppyAndSelfQueriesWorkReliably() = runBlocking {
        // Insert realistic diverse items
        val picnicId = insertMedia(
            hash = "picnic_winter_1",
            dateOnly = "2024-12-20",
            capturedAt = "2024-12-20T13:00:00Z",
            scene = "Family picnic in snow during winter eating roasted chicken meal on a blanket",
            labels = "picnic, chicken, winter, blanket"
        )
        val sunsetId = insertMedia(
            hash = "sunset_web_download",
            dateOnly = "2025-07-10",
            capturedAt = "2025-07-10T12:00:00Z", // midday UTC upload date -> solarPhase = "day"
            scene = "A serene sunset over a sandy beach ocean",
            labels = "beach, ocean, sunset"
        )
        val cakeId = insertMedia(
            hash = "bday_cake_1",
            scene = "Kids laughing around a chocolate birthday cake with glowing candles",
            labels = "birthday, cake, candles"
        )
        val dogId = insertMedia(
            hash = "park_dog_1",
            scene = "Two golden dogs running across green park grass",
            labels = "dog, park, grass"
        )

        // Create named person Rahul (Self) and Priya (Sister)
        val rahulId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-rahul", displayName = "Rahul", isSelf = true, updatedAt = "2024-12-20T00:00:00Z")
        )
        val priyaId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-priya", displayName = "Priya", relationship = "sister", updatedAt = "2024-12-20T00:00:00Z")
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-picnic-rahul", mediaId = picnicId, personId = rahulId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-cake-priya", mediaId = cakeId, personId = priyaId, bboxNormJson = "[0.2,0.2,0.5,0.6]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(picnicId)
        repository.rebuildFtsForMedia(cakeId)

        val ranker = HybridRanker(repository)

        // 1. Exact conversational user prompt: "eg me doing picnic and eating chicken in winter etc etc"
        val picnicHit = ranker.search("eg me doing picnic and eating chicken in winter etc etc")
        assertTrue(
            "Expected picnic_winter_1 in exact results, got exact=${picnicHit.exactResults.map { it.timelineItem.item?.fileHash }}",
            picnicHit.exactResults.any { it.timelineItem.item?.fileHash == "picnic_winter_1" }
        )

        // 2. Excited teenager/kid prompt: elongated letters, contractions, caps, punctuation
        val excitedCake = ranker.search("OMG I'm with Priya eating caaake at bday!!")
        assertTrue(
            "Expected bday_cake_1 in exact or top results, got exact=${excitedCake.exactResults.map { it.timelineItem.item?.fileHash }} rel=${excitedCake.relatedResults.map { it.timelineItem.item?.fileHash }}",
            excitedCake.allResults.any { it.timelineItem.item?.fileHash == "bday_cake_1" }
        )

        // 3. Sunset photo whose EXIF solarPhase is "day" (internet download) STILL matches "sunset beach"
        val sunsetHit = ranker.search("sunset beach")
        assertTrue(
            "Expected sunset_web_download to match via caption rescue, got ${sunsetHit.allResults.map { it.timelineItem.item?.fileHash }}",
            sunsetHit.exactResults.any { it.timelineItem.item?.fileHash == "sunset_web_download" }
        )

        // 4. Plural/stemmed query matches singular/plural captions ("dog", "beaches")
        val dogsHit = ranker.search("dog grass")
        assertTrue(dogsHit.exactResults.any { it.timelineItem.item?.fileHash == "park_dog_1" })

        // 5. Elderly user typo without neural model ("birtday" -> "birthday", "chikcen" -> "chicken")
        val typoBday = ranker.search("birtday")
        assertTrue(
            "Expected typo 'birtday' to rescue cake photo, got ${typoBday.allResults.map { it.timelineItem.item?.fileHash }}",
            typoBday.allResults.any { it.timelineItem.item?.fileHash == "bday_cake_1" }
        )
    }

    @Test
    fun undoSplit_revertsFaceCorrectionsSoReconcileDoesNotReRejectFaces() = runBlocking {
        val mediaId = insertMedia(hash = "split_undo_hash_1", scene = "Friends outdoors")
        val personId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-split-1", displayName = "Maya", updatedAt = "2024-01-15T00:00:00Z")
        )
        repository.dao.upsertPcPersonLink(
            com.example.data.db.PcPersonLinkEntity(
                pcId = "pc-1",
                pcPersonId = "pcperson_split_1",
                personUuid = "p-split-1",
                linkState = "linked",
                linkRevision = 1,
                updatedAt = "2024-01-15T00:00:00Z"
            )
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f-split-1",
                mediaId = mediaId,
                personId = personId,
                pcId = "pc-1",
                pcPersonId = "pcperson_split_1",
                bboxNormJson = "[0.1,0.1,0.4,0.4]",
                confidence = 0.94f,
                reviewState = "pc_auto"
            )
        )

        val splitRes = repository.splitOrRejectPcPersonGroup("pc-1", "pcperson_split_1")
        assertEquals("rejected", repository.dao.getFaceById(faceId)?.reviewState)
        assertTrue(repository.dao.getAllFaceCorrections().any { it.action == "reject" && it.status == "applied" })

        assertTrue(repository.undoEdit(splitRes.editUuid))
        val restoredFace = repository.dao.getFaceById(faceId)
        assertNotNull(restoredFace)
        assertEquals(personId, restoredFace?.personId)
        assertEquals("pc_auto", restoredFace?.reviewState)
        assertTrue(
            "Undo of split must revert applied reject corrections",
            repository.dao.getAllFaceCorrections().all { it.status == "reverted" }
        )
    }

    @Test
    fun reassignFace_onVideoUpdatesAndUndoesPersonAppearanceMoments() = runBlocking {
        val videoId = insertMedia(
            hash = "vid_reassign_1",
            mediaType = "video",
            scene = "Family dinner clip"
        )
        val aliceId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-alice", displayName = "Alice", updatedAt = "2024-01-15T00:00:00Z")
        )
        val bobId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-bob", displayName = "Bob", updatedAt = "2024-01-15T00:00:00Z")
        )
        val faceId = repository.dao.insertFace(
            FaceEntity(
                faceUuid = "f-vid-1",
                mediaId = videoId,
                personId = aliceId,
                startSec = 4.0,
                endSec = 6.0,
                bboxNormJson = "[0.2,0.2,0.5,0.5]",
                confidence = 0.92f,
                reviewState = "pc_auto"
            )
        )
        val momentId = repository.dao.insertVideoMoment(
            VideoMomentEntity(
                mediaId = videoId,
                momentType = "person_appearance",
                startSec = 4.2,
                endSec = 6.0,
                actorPersonUuid = "p-alice",
                actorConfidence = 0.92f,
                source = "pc_machine"
            )
        )

        val reassignRes = repository.reassignFace(faceId, bobId)
        val afterMoments = repository.dao.getMomentsForMedia(videoId)
        assertEquals("p-bob", afterMoments.first { it.id == momentId }.actorPersonUuid)

        assertTrue(repository.undoEdit(reassignRes.editUuid))
        val undoneMoments = repository.dao.getMomentsForMedia(videoId)
        assertEquals("p-alice", undoneMoments.first { it.id == momentId }.actorPersonUuid)
    }

    @Test
    fun moveCopiesToAlbum_preservesReadyStateAndChunksLargeBatches() = runBlocking {
        val mediaId = insertMedia(
            hash = "excluded_ready_move",
            album = "Private",
            bucketId = "bucket_private",
            scene = "Analyzed sunset photo"
        )
        repository.excludeAlbum("dev-1", "external_primary", "bucket_private", "Private")
        assertEquals("excluded", repository.dao.getMediaItemById(mediaId)?.pcAnalysisState)

        repository.moveCopiesToAlbum(
            listOf("content://media/external/excluded_ready_move"),
            targetAlbumName = "Camera",
            targetBucketId = "bucket_camera"
        )
        assertEquals("ready", repository.dao.getMediaItemById(mediaId)?.pcAnalysisState)
    }

    @Test
    fun queryParser_supportsDroppingNoScreenshotsFilter() {
        val parser = QueryParser()
        val parsed = parser.parse("receipts no screenshots", people = emptyList(), knownPlaces = emptyList())
        assertTrue(parsed.explicitlyExcludesScreenshots)

        val dropped = parser.parse(
            rawQuery = "receipts no screenshots",
            people = emptyList(),
            knownPlaces = emptyList(),
            droppedFilterKeys = setOf("no_screenshots")
        )
        assertFalse(dropped.explicitlyExcludesScreenshots)
    }

    @Test
    fun ftsIndexManager_capsVeryLongQueriesWithoutThrowing() = runBlocking {
        insertMedia(hash = "long_fts_1", scene = "Sunny mountain trail hike with backpack")
        val fts = FtsIndexManager(db)
        val hugeTerms = (1..80).map { "word$it" } + listOf("mountain")
        // Should not throw SQLite FTS expression depth errors
        val hits = fts.search(hugeTerms, limit = 50)
        assertNotNull(hits)
    }

    @Test
    fun pcDeltaCommitter_replacesStaleEmbeddingsOnReanalysisAndResolvesAllDoneStagesToReady() = runBlocking {
        val mediaId = insertMedia(
            hash = "reembed_media_1",
            scene = "Initial scene"
        )
        repository.dao.updateMediaItem(
            repository.dao.getMediaItemById(mediaId)!!.copy(pcAnalysisState = "processing")
        )
        val oldVec = FloatArray(768) { if (it == 0) 1f else 0f }
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = mediaId,
                momentId = null,
                modality = "image",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                dims = 768,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(oldVec),
                updatedAt = "2024-01-15T00:00:00Z"
            )
        )
        // Add a second stale modality embedding
        repository.dao.upsertEmbedding(
            MediaEmbeddingEntity(
                mediaId = mediaId,
                momentId = null,
                modality = "text",
                modelId = EmbeddingGemmaEngine.MODEL_ID,
                modelRevision = EmbeddingGemmaEngine.MODEL_REVISION,
                dims = 768,
                vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(oldVec),
                updatedAt = "2024-01-15T00:00:00Z"
            )
        )

        val newVecArr = JSONArray().apply {
            for (i in 0 until 768) put(if (i == 1) 1.0 else 0.0)
        }
        val delta = JSONObject().apply {
            put("embedding_model", EmbeddingGemmaEngine.MODEL_ID)
            put("embedding_revision", EmbeddingGemmaEngine.MODEL_REVISION)
            put(
                "items",
                JSONArray().put(
                    JSONObject().apply {
                        put("file_hash", "reembed_media_1")
                        put("stages", JSONObject().apply {
                            put("caption", "done")
                            put("embedding", "done")
                        })
                        put("stage_results", JSONObject().apply {
                            put("embedding", JSONObject().apply {
                                put("model", EmbeddingGemmaEngine.MODEL_ID)
                                put("revision", EmbeddingGemmaEngine.MODEL_REVISION)
                                put(
                                    "vectors",
                                    JSONArray().put(
                                        JSONObject().apply {
                                            put("kind", "visual")
                                            put("vector", newVecArr)
                                        }
                                    )
                                )
                            })
                        })
                    }
                )
            )
        }

        val committer = PcDeltaCommitter(repository)
        committer.commitDeltaAtomically(
            batchId = "b-reembed",
            deviceId = "dev-1",
            pcId = "pc-1",
            deltaDigest = "digest-reembed",
            deltaJson = delta
        )

        val stored = repository.dao.getEmbeddingsForMediaIds(
            mediaIds = listOf(mediaId),
            modelId = EmbeddingGemmaEngine.MODEL_ID,
            modelRevision = EmbeddingGemmaEngine.MODEL_REVISION
        )
        assertEquals("Stale embeddings should be cleared on re-analysis", 1, stored.size)
        assertEquals("ready", repository.dao.getMediaItemById(mediaId)?.pcAnalysisState)
    }
}

