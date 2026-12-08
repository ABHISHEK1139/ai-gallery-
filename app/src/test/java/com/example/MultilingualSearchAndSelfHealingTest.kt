package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PairedPcEntity
import com.example.data.db.PersonEntity
import com.example.data.db.SyncBatchEntity
import com.example.data.prefs.PreferencesRepository
import com.example.search.HybridRanker
import com.example.search.IdentifierQueryClassifier
import com.example.search.QueryParser
import com.example.sync.PcSyncClient
import com.example.sync.PcSyncV3Protocol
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultilingualSearchAndSelfHealingTest {

    private lateinit var context: Context
    private lateinit var db: GalleryDatabase
    private lateinit var repository: GalleryRepository
    private lateinit var embeddingEngine: EmbeddingGemmaEngine
    private lateinit var ranker: HybridRanker

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = GalleryDatabase.create(context, inMemory = true)
        repository = GalleryRepository(db)
        embeddingEngine = EmbeddingGemmaEngine(context)
        ranker = HybridRanker(repository, embeddingEngine)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertMedia(
        hash: String,
        mediaType: String = "image",
        dateOnly: String? = "2024-01-15",
        capturedAt: String? = "2024-01-15T10:00:00Z",
        placeName: String? = null,
        scene: String = "",
        labels: String = "",
        ocr: String = "",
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
                isScreenshot = false,
                sceneDescription = scene,
                visualLabels = labels,
                ocrText = ocr,
                pcAnalysisState = pcState,
                updatedAt = "2024-01-15T10:00:00Z"
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/images/media/$id",
                mediaId = id,
                displayName = "IMG_$id.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "bucket_camera",
                sizeBytes = 1024L,
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.rebuildFtsForMediaInTx(id)
        return id
    }

    private suspend fun insertPerson(
        uuid: String,
        name: String,
        isSelf: Boolean = false,
        relationship: String? = null,
        aliases: List<String> = emptyList(),
        syncPending: Boolean = false,
        updatedAt: String = "2024-01-15T10:00:00Z"
    ): Long {
        val mergedAliases = GalleryRepository.buildMergedAliases(name, relationship, aliases)
        return repository.dao.insertPerson(
            PersonEntity(
                personUuid = uuid,
                displayName = name,
                relationship = relationship,
                isSelf = isSelf,
                aliasesJson = GalleryRepository.encodeAliases(mergedAliases),
                syncPending = syncPending,
                updatedAt = updatedAt
            )
        )
    }

    private suspend fun attachFace(mediaId: Long, personId: Long, uuid: String = "face_${mediaId}_$personId") {
        repository.dao.insertFace(
            FaceEntity(
                faceUuid = uuid,
                mediaId = mediaId,
                personId = personId,
                pcId = "pc_1",
                pcPersonId = "pc_p_$personId",
                bboxNormJson = "[0.1,0.1,0.5,0.5]",
                reviewState = "confirmed",
                confidence = 0.92f,
                qualityScore = 0.85f
            )
        )
        repository.rebuildFtsForMediaInTx(mediaId)
    }

    @Test
    fun hinglishWoThandMaiChicken_doesNotMisparseMaiAsSelfAndFindsWinterChicken() = runBlocking {
        val selfId = insertPerson("p_self", "Aarav", isSelf = true)
        val chickenWinterId = insertMedia(
            hash = "h_winter_chicken",
            dateOnly = "2024-01-12",
            capturedAt = "2024-01-12T19:30:00Z",
            scene = "Plate of hot tandoori chicken curry served on a cozy winter evening",
            labels = "chicken, food, dinner, winter"
        )
        val summerPizzaId = insertMedia(
            hash = "h_summer_pizza",
            dateOnly = "2024-07-15",
            capturedAt = "2024-07-15T14:00:00Z",
            scene = "Cheese pizza on a sunny summer afternoon",
            labels = "pizza, summer"
        )
        attachFace(summerPizzaId, selfId)

        val response = ranker.search("wo thand mai chicken", includeScreenshots = false)
        assertTrue("Expected 'mai' after 'thand' NOT to bind Self", response.parsed.personSlots.isEmpty())
        assertEquals("Winter", response.parsed.seasonHint)
        assertTrue(
            "Expected winter chicken photo in exactResults",
            response.exactResults.any { it.timelineItem.item?.id == chickenWinterId }
        )
    }

    @Test
    fun hinglishBharatKaSaadiWalaPhoto_matchesBharatAndWedding() = runBlocking {
        val bharatId = insertPerson("p_bharat", "Bharat")
        val weddingId = insertMedia(
            hash = "h_bharat_wedding",
            scene = "Bharat smiling at an Indian wedding celebration wearing sherwani",
            labels = "wedding, bride, groom, celebration"
        )
        val gymId = insertMedia(
            hash = "h_bharat_gym",
            scene = "Bharat lifting dumbbells at the gym",
            labels = "gym, fitness"
        )
        attachFace(weddingId, bharatId)
        attachFace(gymId, bharatId)

        val response = ranker.search("bharat ka saadi wala photo", includeScreenshots = false)
        assertTrue(response.parsed.personSlots.any { it.label == "Bharat" })
        assertEquals("image", response.parsed.mediaTypeHint)
        assertTrue(
            "Expected Bharat's wedding photo first in exactResults",
            response.exactResults.firstOrNull()?.timelineItem?.item?.id == weddingId
        )
    }

    @Test
    fun positionalHinglishMaiAurRahul_resolvesSelfAndRahul() = runBlocking {
        val selfId = insertPerson("p_self", "Aarav", isSelf = true)
        val rahulId = insertPerson("p_rahul", "Rahul")
        val people = repository.dao.getAllPeople()

        val parsed = QueryParser().parse("mai aur rahul", people, emptyList())
        assertEquals(2, parsed.personSlots.size)
        assertTrue(parsed.personSlots.any { selfId in it.matchedPersonIds })
        assertTrue(parsed.personSlots.any { it.label == "Rahul" && rahulId in it.matchedPersonIds })
    }

    @Test
    fun devanagariHindiQueries_findWeddingAndWinterChicken() = runBlocking {
        val weddingId = insertMedia(
            hash = "h_dev_wedding",
            scene = "Family gathered at a traditional wedding mandap",
            labels = "wedding, family, celebration"
        )
        val winterChickenId = insertMedia(
            hash = "h_dev_chicken",
            dateOnly = "2024-12-20",
            capturedAt = "2024-12-20T20:00:00Z",
            scene = "Hot chicken soup and grilled chicken in cold winter weather",
            labels = "chicken, winter, dinner"
        )

        val weddingResp = ranker.search("शादी की फोटो", includeScreenshots = false)
        assertEquals("image", weddingResp.parsed.mediaTypeHint)
        assertTrue(
            "Expected wedding photo for Devanagari query",
            weddingResp.allResults.any { it.timelineItem.item?.id == weddingId }
        )

        val chickenResp = ranker.search("ठंड में चिकन", includeScreenshots = false)
        assertEquals("Winter", chickenResp.parsed.seasonHint)
        assertTrue(
            "Expected winter chicken photo for Devanagari query",
            chickenResp.allResults.any { it.timelineItem.item?.id == winterChickenId }
        )
    }

    @Test
    fun exactMultiTokenIds_andOcrNearFallback_rankExactFirstAndOcrNearInRelated() = runBlocking {
        val bharatId = insertPerson("p_bharat", "Bharat")
        val exactAadhaarId = insertMedia(
            hash = "h_aadhaar_exact",
            ocr = "Government of India Bharat Kumar 1234 5678 9012"
        )
        val ocrTypoPlateId = insertMedia(
            hash = "h_plate_ocr_typo",
            ocr = "Vehicle Registration MH 12 DE I433 Pune"
        )
        val exactPlateId = insertMedia(
            hash = "h_plate_exact",
            ocr = "Vehicle Registration MH 12 DE 1433 Pune"
        )
        attachFace(exactAadhaarId, bharatId)

        // Multi-token Aadhaar embedded with person name
        val aadhaarResp = ranker.search("Bharat aadhaar 1234 5678 9012", includeScreenshots = true)
        assertTrue(aadhaarResp.parsed.extractedIdentifiers.any { it.replace(" ", "") == "123456789012" })
        assertNull("Embedded 4-digit ID chunks must NOT become yearFilter", aadhaarResp.parsed.yearFilter)
        assertEquals(exactAadhaarId, aadhaarResp.exactResults.firstOrNull()?.timelineItem?.item?.id)

        // Embedded 4-digit year-like chunk inside grouped numeric ID must NOT become yearFilter
        val yearLikeIdParsed = QueryParser().parse("2024 5678 9012", emptyList(), emptyList())
        assertNull("2024 inside 12-digit ID must not set yearFilter", yearLikeIdParsed.yearFilter)
        assertTrue(yearLikeIdParsed.extractedIdentifiers.isNotEmpty())

        // Vehicle plate: exact in exactResults, 1-char OCR lookalike (I vs 1) in relatedResults
        val plateResp = ranker.search("MH 12 DE 1433 photo", includeScreenshots = true)
        assertTrue(
            "Exact vehicle plate must rank in exactResults",
            plateResp.exactResults.any { it.timelineItem.item?.id == exactPlateId }
        )
        assertTrue(
            "1-char OCR confusable plate (I433) must appear in relatedResults",
            plateResp.relatedResults.any { it.timelineItem.item?.id == ocrTypoPlateId }
        )
        assertFalse(
            "OCR confusable plate must NOT pollute exactResults",
            plateResp.exactResults.any { it.timelineItem.item?.id == ocrTypoPlateId }
        )
    }

    @Test
    fun strictQuotedExactMode_disablesFuzzyPersonAndOcrNearFallback() = runBlocking {
        val bharatId = insertPerson("p_bharat", "Bharat")
        val bharatPhoto = insertMedia(hash = "h_bharat_1", scene = "Bharat outdoors")
        attachFace(bharatPhoto, bharatId)
        val ocrTypoPlateId = insertMedia(hash = "h_plate_typo_strict", ocr = "MH 12 DE I433")

        // Unquoted fuzzy person matches Bharat + emits Did You Mean chip
        val fuzzyResp = ranker.search("Bhaarat", includeScreenshots = false)
        assertTrue(fuzzyResp.parsed.personSlots.any { it.label == "Bharat" && it.isFuzzyMatch })
        assertTrue(fuzzyResp.parsed.suggestions.any { it.suggestedText == "Bharat" })

        // Quoted exact person disables fuzzy expansion
        val strictPersonResp = ranker.search("\"Bhaarat\"", includeScreenshots = false)
        assertTrue(strictPersonResp.parsed.isStrictExactMode)
        assertTrue(strictPersonResp.parsed.personSlots.isEmpty())
        assertTrue(strictPersonResp.allResults.isEmpty())

        // Quoted exact ID disables OCR near-match fallback
        val strictPlateResp = ranker.search("\"MH 12 DE 1433\"", includeScreenshots = true)
        assertTrue(strictPlateResp.parsed.isStrictExactMode)
        assertFalse(strictPlateResp.allResults.any { it.timelineItem.item?.id == ocrTypoPlateId })
    }

    @Test
    fun indianPhoneticAndMultiWordFuzzyPersonMatching_suggestsCanonicalName() = runBlocking {
        insertPerson("p_bharat_sharma", "Bharat Sharma")
        insertPerson("p_shweta", "Shweta")
        insertPerson("p_abhishek", "Abhishek")
        val people = repository.dao.getAllPeople()
        val parser = QueryParser()

        val multiWord = parser.parse("Bharat Shrma wedding", people, emptyList())
        assertTrue(multiWord.personSlots.any { it.label == "Bharat Sharma" && it.isFuzzyMatch })
        assertTrue(multiWord.suggestions.any { it.suggestedText == "Bharat Sharma" })

        val phoneticSweta = parser.parse("Sweta birthday", people, emptyList())
        assertTrue(phoneticSweta.personSlots.any { it.label == "Shweta" && it.isFuzzyMatch })

        val phoneticAbishek = parser.parse("Abishek Goa", people, emptyList())
        assertTrue(phoneticAbishek.personSlots.any { it.label == "Abhishek" && it.isFuzzyMatch })
    }

    @Test
    fun androidSelfHealingPass_recoversStuckProcessingFtsDriftStalePartsAndBoundedRetries() = runBlocking {
        val prefsRepo = PreferencesRepository(context)
        prefsRepo.clearMediaAutoRetryStates()

        // 1. Insert stale processing batch (>3 hours old) and orphaned processing media
        val nowMs = System.currentTimeMillis()
        repository.dao.upsertSyncBatch(
            SyncBatchEntity(
                deviceId = "dev_1",
                pcId = "pc_1",
                batchId = "b_stale_1",
                createdAt = "2020-01-01T00:00:00Z",
                status = "processing",
                totalItems = 1,
                transferredItems = 1
            )
        )
        val stuckId = insertMedia(hash = "h_stuck_proc", scene = "Beach sunset", pcState = "processing")
        val failedId = insertMedia(hash = "h_transient_fail", scene = "Dinner", pcState = "failed")

        // 2. Simulate FTS drift by deleting FTS row for stuckId directly
        repository.ftsManager.deleteAllForMedia(db.openHelper.writableDatabase, stuckId)
        assertEquals(0, repository.ftsManager.countRowsForMedia(stuckId))

        // 3. Create a stale .part file in modelDirectory
        val stalePart = File(embeddingEngine.modelDirectory, "embeddinggemma-2-text-270m.litertlm.dead.part")
        stalePart.writeText("partial")
        stalePart.setLastModified(nowMs - 4L * 60 * 60 * 1000L)

        val report = repository.runSelfHealingPass(
            isSyncActive = false,
            prefsRepo = prefsRepo,
            embeddingEngine = embeddingEngine,
            nowMs = nowMs
        )

        assertEquals(1, report.staleBatchesCancelled)
        assertEquals(1, report.orphanedProcessingReset)
        assertEquals(1, report.ftsRebuiltCount)
        assertEquals(1, report.failedRequeuedCount)
        assertEquals(1, report.stalePartsCleaned)
        assertEquals("pending_pc", repository.dao.getMediaItemById(stuckId)?.pcAnalysisState)
        assertEquals("pending_pc", repository.dao.getMediaItemById(failedId)?.pcAnalysisState)
        assertTrue(repository.ftsManager.countRowsForMedia(stuckId) > 0)
        assertFalse(stalePart.exists())
        assertNotNull(report.summaryMessageOrNull())

        // 4. Verify bounded retry quarantine after maxAutoRetries = 3
        repository.dao.updateMediaItem(repository.dao.getMediaItemById(failedId)!!.copy(pcAnalysisState = "failed"))
        prefsRepo.recordMediaAutoRetryAttempt(listOf("h_transient_fail"), nowMs) // attempt 2
        prefsRepo.recordMediaAutoRetryAttempt(listOf("h_transient_fail"), nowMs) // attempt 3
        val reportQuarantine = repository.runSelfHealingPass(
            isSyncActive = false,
            prefsRepo = prefsRepo,
            maxAutoRetries = 3,
            nowMs = nowMs + 999_999L
        )
        assertEquals(0, reportQuarantine.failedRequeuedCount)
        assertEquals(1, reportQuarantine.quarantinedFailedCount)
        assertEquals("failed", repository.dao.getMediaItemById(failedId)?.pcAnalysisState)
    }

    @Test
    fun multiPcSyncPendingWatermark_andEditsOnlySync_pushToPcAndClearOnlyWhenAllPcsCaughtUp() = runBlocking {
        val pc1 = PairedPcEntity(
            pcId = "pc_1",
            pcName = "Living Room PC",
            hostHint = "192.168.1.50",
            port = 8765,
            tlsSha256 = "a".repeat(64),
            sessionToken = "tok_1",
            lastSyncUtc = "2024-01-15T10:00:00Z",
            lastSyncedIdentityVersion = 1
        )
        val pc2 = PairedPcEntity(
            pcId = "pc_2",
            pcName = "Office PC",
            hostHint = "192.168.1.51",
            port = 8765,
            tlsSha256 = "b".repeat(64),
            sessionToken = "tok_2",
            lastSyncUtc = "2024-01-14T00:00:00Z", // Older than person edit!
            lastSyncedIdentityVersion = 1
        )
        repository.dao.upsertPairedPc(pc1)
        repository.dao.upsertPairedPc(pc2)
        val personId = insertPerson(
            uuid = "p_sync_1",
            name = "Bharat",
            syncPending = true,
            updatedAt = "2024-01-15T12:00:00Z"
        )

        val decisionCalls = mutableListOf<String>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val path = req.url.encodedPath
                val jsonBody = when {
                    path.endsWith("/sync/handshake") -> JSONObject().apply {
                        put("ok", true)
                        put("protocol_version", 3)
                        put("pc_id", "pc_1")
                        put("pc_name", "Living Room PC")
                        put("identity_sync", JSONObject().put("identity_version", 1))
                        put("self_healing", JSONObject().apply {
                            put("db_health", "ok")
                            put("recovered_tasks", 2)
                        })
                    }.toString()
                    path.endsWith("/sync/identity-decisions") -> {
                        decisionCalls.add(path)
                        JSONObject().apply {
                            put("applied", JSONObject().put("identity_version", 2))
                            put("people_updates", JSONArray())
                        }.toString()
                    }
                    path.endsWith("/sync/ack") -> JSONObject().put("ok", true).toString()
                    else -> "{}"
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(jsonBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = PcSyncClient(
            context = context,
            repository = repository,
            httpClientFactory = { mockHttp },
            baseUrlFactory = { h, p -> "http://$h:$p" }
        )

        // Sync edits-only to pc1 while pc2 is still behind -> syncPending MUST remain true for pc2!
        assertTrue(client.syncIdentityEditsOnly("dev_1", pc1))
        assertEquals(1, decisionCalls.size)
        assertTrue(
            "syncPending must remain true until PC2 catches up",
            repository.dao.getPersonById(personId)?.syncPending == true
        )

        // Now advance pc2 past the edit timestamp and sync pc1 again (or sync pc2) -> syncPending clears!
        repository.dao.upsertPairedPc(pc2.copy(lastSyncUtc = "2024-01-15T13:00:00Z"))
        assertTrue(client.syncIdentityEditsOnly("dev_1", pc1))
        assertFalse(
            "syncPending must clear once all active PCs have synced past edit timestamp",
            repository.dao.getPersonById(personId)?.syncPending == true
        )

        // Also verify handshake self_healing parsing
        val parsedCaps = PcSyncV3Protocol.parseHandshakeCapabilities(
            JSONObject().apply {
                put("protocol_version", 3)
                put("self_healing", JSONObject().apply {
                    put("db_health", "ok")
                    put("recovered_tasks", 2)
                    put("gpu_fallbacks", 1)
                })
            },
            pc1,
            null
        )
        assertTrue(parsedCaps.pcSelfHealingSummary.orEmpty().contains("2 task(s) recovered"))
        assertTrue(parsedCaps.pcSelfHealingSummary.orEmpty().contains("1 CPU fallback(s)"))
    }

    @Test
    fun identifierClassifier_avoidsFalsePositivesOnAdjacentYearsAndEnglishPhrases() {
        val years = IdentifierQueryClassifier.analyze("photos from 2024 2025")
        assertTrue(years.identifierTokens.isEmpty())

        val englishPhrase = IdentifierQueryClassifier.analyze("in 12 of 2024 trip")
        assertTrue(englishPhrase.identifierTokens.isEmpty())

        val realPlate = IdentifierQueryClassifier.analyze("car MH 12 DE 1433 parking")
        assertTrue(realPlate.identifierTokens.any { it.equals("MH12DE1433", ignoreCase = true) || it.contains("1433") })
    }
}
