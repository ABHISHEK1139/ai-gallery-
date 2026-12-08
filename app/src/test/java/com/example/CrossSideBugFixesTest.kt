package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.BackupRestoreManager
import com.example.data.GalleryRepository
import com.example.data.db.ExcludedAlbumEntity
import com.example.data.db.FaceCorrectionEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PcTaskHistoryEntity
import com.example.data.db.PersonEntity
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.sync.PcSyncClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrossSideBugFixesTest {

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
        capturedAtUtc: String? = "2024-06-15T12:00:00Z",
        captureDateOnly: String? = capturedAtUtc?.take(10),
        timeSource: String = "exif",
        scene: String = "",
        isScreenshot: Boolean = false
    ): Long {
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = mediaType,
                capturedAtUtc = capturedAtUtc,
                captureDateOnly = captureDateOnly,
                captureTimeSource = timeSource,
                isScreenshot = isScreenshot,
                sceneDescription = scene,
                pcAnalysisState = "ready",
                updatedAt = "2024-06-15T12:00:00Z"
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/$hash",
                mediaId = id,
                displayName = "$hash.jpg",
                album = if (isScreenshot) "Screenshots" else "Camera",
                volumeName = "external_primary",
                bucketId = if (isScreenshot) "bucket_shots" else "bucket_camera",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.rebuildFtsForMedia(id)
        return id
    }

    private fun utcIsoForLocalDayHour(daysOffset: Int, localHour: Int, localMinute: Int = 0): Pair<String, String> {
        val localCal = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, daysOffset)
            set(Calendar.HOUR_OF_DAY, localHour)
            set(Calendar.MINUTE, localMinute)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val localYmd = "%04d-%02d-%02d".format(
            Locale.US,
            localCal.get(Calendar.YEAR),
            localCal.get(Calendar.MONTH) + 1,
            localCal.get(Calendar.DAY_OF_MONTH)
        )
        val utcFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return localYmd to utcFmt.format(localCal.time)
    }

    @Test
    fun backupRestore_acceptsReassignAndLinkActions_andPreservesPersonTombstonesAndRevisions() = runBlocking {
        val now = "2026-12-07T12:00:00Z"
        repository.dao.insertPerson(
            PersonEntity(
                personUuid = "p_target",
                editRevision = 3,
                displayName = "Alicia",
                updatedAt = now
            )
        )
        repository.dao.insertPerson(
            PersonEntity(
                personUuid = "p_merged",
                editRevision = 4,
                displayName = "Alice",
                mergedIntoUuid = "p_target",
                updatedAt = now
            )
        )
        repository.dao.insertPerson(
            PersonEntity(
                personUuid = "p_deleted",
                editRevision = 2,
                displayName = "Ghost",
                deleted = true,
                updatedAt = now
            )
        )
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr_reassign",
                fileHash = "a".repeat(64),
                segmentTimeSec = 0.0,
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                personUuid = "p_target",
                pcPersonId = "pc_1",
                observationId = "obs_999",
                action = "reassign",
                status = "applied",
                editRevision = 5,
                updatedAt = now,
                editSequence = 42L
            )
        )
        repository.dao.upsertFaceCorrection(
            FaceCorrectionEntity(
                correctionUuid = "corr_link",
                fileHash = "b".repeat(64),
                segmentTimeSec = 1.5,
                bboxNormJson = "[0.2,0.2,0.6,0.6]",
                personUuid = "p_target",
                pcPersonId = "pc_2",
                observationId = "obs_888",
                action = "link",
                status = "applied",
                editRevision = 3,
                updatedAt = now,
                editSequence = 43L
            )
        )

        val sourceMgr = BackupRestoreManager(repository)
        val json = sourceMgr.exportBackupJson("dev_source")

        val targetDb = GalleryDatabase.create(context, inMemory = true)
        try {
            val targetRepo = GalleryRepository(targetDb)
            val targetMgr = BackupRestoreManager(targetRepo)
            val preview = targetMgr.previewRestore(json).getOrThrow()
            assertEquals(3, preview.peopleCount)
            assertEquals(2, preview.correctionsWaitingForOriginals)

            val outcome = targetMgr.applyRestore(preview).getOrThrow()
            assertEquals(3, outcome.peopleApplied)
            assertEquals(2, outcome.correctionsApplied)

            val restoredMerged = targetRepo.dao.getPersonByUuid("p_merged")
            assertNotNull(restoredMerged)
            assertEquals("p_target", restoredMerged!!.mergedIntoUuid)
            assertFalse(restoredMerged.deleted)

            val restoredDeleted = targetRepo.dao.getPersonByUuid("p_deleted")
            assertNotNull(restoredDeleted)
            assertTrue(restoredDeleted!!.deleted)

            val restoredReassign = targetRepo.dao.getFaceCorrectionByUuid("corr_reassign")
            assertNotNull(restoredReassign)
            assertEquals("reassign", restoredReassign!!.action)
            assertEquals(5, restoredReassign.editRevision)
            assertEquals("obs_999", restoredReassign.observationId)

            val restoredLink = targetRepo.dao.getFaceCorrectionByUuid("corr_link")
            assertNotNull(restoredLink)
            assertEquals("link", restoredLink!!.action)
            assertEquals(3, restoredLink.editRevision)
            assertEquals("obs_888", restoredLink.observationId)
        } finally {
            targetDb.close()
        }
    }

    @Test
    fun search_relativeDayQueriesAndNoScreenshots_workInFastPathAndStrictDescriptiveFilters() = runBlocking {
        val (_, todayUtc) = utcIsoForLocalDayHour(0, 14, 0)
        val (_, yesterdayLateLocalUtc) = utcIsoForLocalDayHour(-1, 23, 30)

        insertMedia("hash_today", capturedAtUtc = todayUtc, scene = "sunny park walk")
        insertMedia("hash_yesterday_cake", capturedAtUtc = yesterdayLateLocalUtc, scene = "birthday cake on table")
        insertMedia("hash_old_cake", capturedAtUtc = "2021-05-10T12:00:00Z", scene = "chocolate birthday cake")
        insertMedia("hash_shot", capturedAtUtc = todayUtc, scene = "receipt", isScreenshot = true)

        val ranker = HybridRanker(repository)

        val todayResp = ranker.search("today", includeScreenshots = false)
        assertTrue(todayResp.parsed.hasStructuredFilters)
        assertTrue(todayResp.usedFastMetadataPath)
        assertEquals(listOf("hash_today"), todayResp.exactResults.map { it.timelineItem.item?.fileHash })

        val yesterdayResp = ranker.search("yesterday", includeScreenshots = false)
        assertTrue(yesterdayResp.usedFastMetadataPath)
        assertEquals(listOf("hash_yesterday_cake"), yesterdayResp.exactResults.map { it.timelineItem.item?.fileHash })

        val photosYesterdayResp = ranker.search("photos yesterday", includeScreenshots = false)
        assertTrue(photosYesterdayResp.usedFastMetadataPath)
        assertEquals(listOf("hash_yesterday_cake"), photosYesterdayResp.exactResults.map { it.timelineItem.item?.fileHash })

        val cakeYesterdayResp = ranker.search("cake yesterday", includeScreenshots = false)
        assertEquals(listOf("hash_yesterday_cake"), cakeYesterdayResp.exactResults.map { it.timelineItem.item?.fileHash })
        assertTrue(cakeYesterdayResp.relatedResults.any { it.timelineItem.item?.fileHash == "hash_old_cake" })

        val noShotsResp = ranker.search("no screenshots", includeScreenshots = true)
        assertTrue(noShotsResp.parsed.hasStructuredFilters)
        assertTrue(noShotsResp.usedFastMetadataPath)
        assertFalse(noShotsResp.exactResults.any { it.timelineItem.item?.fileHash == "hash_shot" })
        assertTrue(noShotsResp.exactResults.any { it.timelineItem.item?.fileHash == "hash_today" })
    }

    @Test
    fun queryParser_excludesDeletedAndMergedPeopleFromPersonSlots() {
        val now = "2026-12-07T12:00:00Z"
        val people = listOf(
            PersonEntity(id = 1L, personUuid = "p_live", displayName = "Priya", updatedAt = now),
            PersonEntity(id = 2L, personUuid = "p_merged", displayName = "Meera", mergedIntoUuid = "p_live", updatedAt = now),
            PersonEntity(id = 3L, personUuid = "p_deleted", displayName = "Rohan", deleted = true, updatedAt = now)
        )
        val parser = QueryParser()

        val mergedParsed = parser.parse("Meera beach", people, emptyList())
        assertTrue("Merged person tombstone must not match search person slots", mergedParsed.personSlots.isEmpty())

        val deletedParsed = parser.parse("Rohan beach", people, emptyList())
        assertTrue("Deleted person tombstone must not match search person slots", deletedParsed.personSlots.isEmpty())

        val liveParsed = parser.parse("Priya beach", people, emptyList())
        assertEquals(1, liveParsed.personSlots.size)
        assertEquals(setOf(1L), liveParsed.personSlots.first().matchedPersonIds)
    }

    @Test
    fun pcSyncClient_schedulesMissingScenesStage_andChunksMultiPcRevocationsSafely() = runBlocking {
        val requestCount = AtomicInteger(0)
        val totalHashesSent = AtomicInteger(0)
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requestCount.incrementAndGet()
                val req = chain.request()
                val buf = okio.Buffer()
                req.body?.writeTo(buf)
                val bodyJson = JSONObject(buf.readUtf8())
                totalHashesSent.addAndGet(bodyJson.getJSONArray("file_hashes").length())
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("""{"ok":true}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { fakeClient },
            baseUrlFactory = { host, port -> "http://$host:$port" }
        )

        val pc = PairedPcEntity(
            pcId = "pc_1",
            pcName = "Desktop",
            hostHint = "192.168.1.50",
            port = 8765,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_123"
        )
        val readyItem = MediaItemEntity(
            id = 1L,
            fileHash = "f".repeat(64),
            mediaType = "image",
            pcAnalysisState = "ready",
            updatedAt = "2026-12-07T00:00:00Z"
        )
        val doneHistoryWithoutScenes = mapOf(
            "embeddings" to PcTaskHistoryEntity("pc_1", readyItem.fileHash, "embeddings", "done", EmbeddingGemmaEngine.MODEL_REVISION, "b1", "original", updatedAt = "2026-12-07T00:00:00Z"),
            "text" to PcTaskHistoryEntity("pc_1", readyItem.fileHash, "text", "done", "ocr_v1", "b1", "original", updatedAt = "2026-12-07T00:00:00Z"),
            "people" to PcTaskHistoryEntity("pc_1", readyItem.fileHash, "people", "done", "face_v1", "b1", "original", updatedAt = "2026-12-07T00:00:00Z")
        )

        val parsedModels = client.parseAvailableModels(JSONArray(listOf("embeddinggemma", "paddleocr", "insightface", "qwen3.5:0.8b")))
        assertNotNull(parsedModels)
        assertTrue(parsedModels!!["captions"] == true)

        assertTrue(
            "Item missing scenes stage must be scheduled when captions model is available",
            client.needsPcWork(readyItem, pc, doneHistoryWithoutScenes, hasCompatibleEmbedding = true, availableModels = parsedModels)
        )

        val doneHistoryWithScenes = doneHistoryWithoutScenes + (
            "scenes" to PcTaskHistoryEntity("pc_1", readyItem.fileHash, "scenes", "done", "qwen3.5", "b2", "original", updatedAt = "2026-12-07T00:00:00Z")
            )
        assertFalse(
            client.needsPcWork(readyItem, pc, doneHistoryWithScenes, hasCompatibleEmbedding = true, availableModels = parsedModels)
        )

        // Verify chunking (>500 hashes -> 2 requests) and markCleanedOnSuccess=false preserving "revoking" state
        repository.dao.upsertExcludedAlbum(
            ExcludedAlbumEntity(
                deviceId = "dev_1",
                volumeName = "external_primary",
                bucketId = "bucket_private",
                albumName = "Private",
                cleanupState = "revoking",
                excludedAt = "2026-12-07T00:00:00Z"
            )
        )
        val manyHashes = (1..620).map { "%064x".format(it) }
        val ok = client.revokeExcludedItemsOnPc(
            pc = pc,
            fileHashes = manyHashes,
            volumeName = "external_primary",
            bucketId = "bucket_private",
            markCleanedOnSuccess = false
        )
        assertTrue(ok)
        assertEquals(2, requestCount.get())
        assertEquals(620, totalHashesSent.get())
        val albumAfter = repository.dao.getAllExcludedAlbums().first { it.bucketId == "bucket_private" }
        assertEquals("revoking", albumAfter.cleanupState)
    }
}
