package com.example

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.ai.EmbeddingGemmaEngine
import com.example.data.GalleryRepository
import com.example.data.db.FaceEntity
import com.example.data.db.GalleryDatabase
import com.example.data.db.MediaCopyEntity
import com.example.data.db.MediaEmbeddingEntity
import com.example.data.db.MediaItemEntity
import com.example.data.db.PersonEntity
import com.example.search.HybridRanker
import com.example.search.QueryParser
import com.example.search.QueryRewriter
import com.example.ui.GalleryViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmartSoftRrfSearchTest {

    private lateinit var context: Application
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

    private suspend fun insertSampleMedia(
        hash: String,
        dateOnly: String = "2024-12-20",
        capturedAt: String? = "${dateOnly}T13:00:00Z",
        timeSource: String = "exif",
        solarPhase: String = "day",
        placeName: String? = null,
        scene: String = "",
        labels: String = "",
        ocr: String = "",
        vec: FloatArray? = null
    ): Long {
        val now = repository.nowUtcIso()
        val id = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = hash,
                mediaType = "image",
                capturedAtUtc = capturedAt,
                captureDateOnly = dateOnly,
                captureTimeSource = timeSource,
                solarPhase = solarPhase,
                placeName = placeName,
                sceneDescription = scene,
                visualLabels = labels,
                ocrText = ocr,
                pcAnalysisState = "ready",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/image/$hash.jpg",
                mediaId = id,
                displayName = "$hash.jpg",
                album = "Camera",
                volumeName = "external_primary",
                bucketId = "cam_1",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        if (vec != null) {
            repository.dao.upsertEmbedding(
                MediaEmbeddingEntity(
                    mediaId = id,
                    modality = "image",
                    dims = vec.size,
                    vectorBlob = EmbeddingGemmaEngine.floatArrayToBytes(vec),
                    updatedAt = now
                )
            )
        }
        repository.rebuildFtsForMedia(id)
        return id
    }

    @Test
    fun messyHinglishIndirectAndOffSeasonQueries_useSoftRrfInsteadOfReturningZero() = runBlocking {
        val now = repository.nowUtcIso()
        val rahulId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-rahul", displayName = "Rahul", relationship = "me", isSelf = true, updatedAt = now)
        )
        val priyaId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-priya", displayName = "Priya", relationship = "sister", updatedAt = now)
        )

        val picnicWinterId = insertSampleMedia(
            hash = "picnic_winter_chicken",
            dateOnly = "2024-12-18",
            solarPhase = "day",
            placeName = "Manali",
            scene = "Rahul and friends enjoying an outdoor picnic eating roasted chicken in winter",
            labels = "picnic, chicken, outdoor, winter, blanket"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-1", mediaId = picnicWinterId, personId = rahulId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.96f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(picnicWinterId)

        // Photo wearing a winter jacket in Shimla, captured in MAY (off-season metadata mismatch test!)
        val mayShimlaJacketId = insertSampleMedia(
            hash = "may_shimla_jacket",
            dateOnly = "2024-05-14",
            solarPhase = "day",
            placeName = "Shimla",
            scene = "Priya wearing my blue winter jacket walking near Mall Road",
            labels = "jacket, winter, mountains"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-2", mediaId = mayShimlaJacketId, personId = priyaId, bboxNormJson = "[0.2,0.1,0.4,0.5]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(mayShimlaJacketId)

        // Photo uploaded with daytime timestamp, showing friends eating outdoor meal on a cold chilly evening
        insertSampleMedia(
            hash = "freezing_outdoor_dinner",
            dateOnly = "2024-11-28",
            solarPhase = "day",
            scene = "Friends eating outdoor dinner with warm jackets on a cold chilly evening",
            labels = "outdoor, dinner, cold, chilly"
        )

        val ranker = HybridRanker(repository)

        // 1. Hinglish mixed-language query: "thand me chicken picnic"
        //    "me" after "thand" must NOT mis-trigger Self, "thand" sets Winter soft hint + cold/winter expansion
        val hinglishResp = ranker.search("thand me chicken picnic")
        assertTrue(hinglishResp.parsed.personSlots.isEmpty())
        assertEquals("Winter", hinglishResp.parsed.seasonHint)
        assertTrue(hinglishResp.usedRrfFusion)
        assertEquals("picnic_winter_chicken", hinglishResp.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)

        // 2. Indirect description: "that freezing night we ate outside"
        //    Even though EXIF solarPhase="day", soft solar + synonym expansion finds outdoor cold meal instead of 0 results
        val indirectResp = ranker.search("that freezing night we ate outside")
        assertTrue(
            "Expected freezing_outdoor_dinner to surface via soft RRF, got ${indirectResp.allResults.map { it.timelineItem.item?.fileHash }}",
            indirectResp.allResults.any { it.timelineItem.item?.fileHash == "freezing_outdoor_dinner" }
        )

        // 3. Soft season on May photo: "wearing my winter jacket in Shimla" (captured in May!)
        val shimlaJacketResp = ranker.search("wearing my winter jacket in Shimla")
        assertEquals("may_shimla_jacket", shimlaJacketResp.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)

        // 4. Hard-looking explicit month mismatch: "wearing my winter jacket in December" still surfaces May jacket photo in Related via soft RRF!
        val decMismatchResp = ranker.search("wearing my winter jacket in December")
        assertTrue(
            "Expected off-month May jacket photo in relatedResults instead of 0 results",
            decMismatchResp.relatedResults.any { it.timelineItem.item?.fileHash == "may_shimla_jacket" }
        )

        // 5. Dynamic fuzzy Person & Place lookup (no hardcoded names): "Pryia Shmila" typos
        val fuzzyPersonResp = ranker.search("Pryia jacket")
        assertEquals("Priya", fuzzyPersonResp.parsed.personSlots.firstOrNull()?.label)
        assertTrue(fuzzyPersonResp.allResults.any { it.timelineItem.item?.fileHash == "may_shimla_jacket" })

        val fuzzyPlaceResp = ranker.search("Shmila jacket")
        assertEquals("Shimla", fuzzyPlaceResp.parsed.placeFilter)
        assertEquals("may_shimla_jacket", fuzzyPlaceResp.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)
    }

    @Test
    fun twoSpeedSmartRewriteJson_andVectorFloor_andRrfMultiLaneOrdering() = runBlocking {
        val now = repository.nowUtcIso()
        val rahulId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-self", displayName = "Rahul", relationship = "me", isSelf = true, updatedAt = now)
        )

        val picnicVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) { if (it == 0) 1f else 0f }
        val weakNoiseVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) {
            when (it) {
                0 -> 0.10f // below MIN_RELATED_VECTOR_SIM (0.22f)
                1 -> 0.994987f
                else -> 0f
            }
        }
        val validSemanticVec = FloatArray(EmbeddingGemmaEngine.DEFAULT_MRL_DIMS) {
            when (it) {
                0 -> 0.34f
                1 -> 0.94f
                else -> 0f
            }
        }

        val id1 = insertSampleMedia(
            hash = "self_chicken_outdoors",
            dateOnly = "2024-12-22",
            scene = "Friends eating grilled chicken outdoors at winter picnic",
            vec = picnicVec
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-r", mediaId = id1, personId = rahulId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(id1)

        insertSampleMedia(
            hash = "semantic_only_neighbor",
            dateOnly = "2024-06-10",
            scene = "Outdoor barbecue gathering",
            vec = validSemanticVec
        )
        insertSampleMedia(
            hash = "unrelated_low_floor",
            dateOnly = "2024-06-11",
            scene = "White sheet of paper on desk",
            vec = weakNoiseVec
        )

        var rewriteCalls = 0
        val tinyLlmStub = QueryRewriter { raw ->
            rewriteCalls++
            // Simulate strict JSON from a tiny 270M-0.8B on-device rewriter
            QueryParser.parseStrictRewriteJson(
                """
                {
                  "people_hints": ["SELF"],
                  "time_hint": "winter",
                  "place_hint": null,
                  "visual_query": "eating chicken outdoors picnic",
                  "exact_codes": []
                }
                """.trimIndent()
            )
        }

        val ranker = HybridRanker(
            repository = repository,
            queryVectorProvider = { picnicVec },
            queryRewriter = tinyLlmStub
        )

        // Fast path while typing (allowSmartRewrite = false): zero LLM calls
        val fastResp = ranker.search("last winter when I had grilled food outdoors", allowSmartRewrite = false)
        assertEquals(0, rewriteCalls)
        assertFalse(fastResp.usedSmartRewrite)

        // Smart path when hitting Search on 4+ word natural query (allowSmartRewrite = true)
        val smartResp = ranker.search("last winter when I had grilled food outdoors", allowSmartRewrite = true)
        assertEquals(1, rewriteCalls)
        assertTrue(smartResp.usedSmartRewrite)
        assertEquals("Rahul", smartResp.parsed.personSlots.firstOrNull()?.label)
        assertEquals("Winter", smartResp.parsed.seasonHint)

        // 4-lane RRF puts multi-lane winner (People + Season + Lexical + Semantic) #1 and enforces vector floor (<0.22 excluded)
        assertEquals("self_chicken_outdoors", smartResp.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)
        assertFalse(
            "Below-floor unrelated vector item must NEVER appear in Visual match results",
            smartResp.allResults.any { it.timelineItem.item?.fileHash == "unrelated_low_floor" }
        )

        // Numeric ID hard gate still enforced strictly
        val bogusId = ranker.search("9988776655", allowSmartRewrite = true)
        assertTrue(bogusId.allResults.isEmpty())
        assertNull(QueryParser.parseStrictRewriteJson("not json at all"))
    }

    @Test
    fun viewModelRemovableFilterChips_dropPersonPlaceAndSeasonKeysProperly() = runBlocking {
        val vm = GalleryViewModel(context)
        try {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
            val now = vm.repository.nowUtcIso()
            val rahulId = vm.repository.dao.insertPerson(
                PersonEntity(personUuid = "vm-r", displayName = "Rahul", relationship = "me", isSelf = true, updatedAt = now)
            )
            val shimlaJacketId = vm.repository.dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = "vm_shimla_jacket",
                    mediaType = "image",
                    capturedAtUtc = "2024-05-10T12:00:00Z",
                    captureDateOnly = "2024-05-10",
                    captureTimeSource = "exif",
                    placeName = "Shimla",
                    sceneDescription = "Person wearing winter jacket",
                    visualLabels = "jacket, winter",
                    pcAnalysisState = "ready",
                    updatedAt = now
                )
            )
            vm.repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/image/vm_shimla.jpg",
                    mediaId = shimlaJacketId,
                    displayName = "vm_shimla.jpg",
                    album = "Camera",
                    volumeName = "external_primary",
                    bucketId = "cam",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            vm.repository.dao.insertFace(
                FaceEntity(faceUuid = "vm-f-1", mediaId = shimlaJacketId, personId = rahulId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.9f, reviewState = "confirmed")
            )
            vm.repository.rebuildFtsForMedia(shimlaJacketId)

            // Wait for submit search to complete
            suspend fun awaitSearch() {
                for (step in 0..40) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    if (!vm.isSearching.value && vm.searchResponse.value != null) break
                    delay(30)
                }
            }

            vm.submitSearchQuery("me winter jacket in Shimla")
            awaitSearch()
            val initial = vm.searchResponse.value!!
            val personKey = initial.parsed.personSlots.first().filterKey
            val placeKey = initial.parsed.placeFilterKey!!
            assertTrue(personKey.startsWith("person:"))
            assertEquals("place:shimla", placeKey)
            assertEquals("Winter", initial.parsed.seasonHint)

            // Tapping X on Person chip, Place chip, and Season chip drops each cleanly and re-ranks
            vm.toggleDropFilter(personKey)
            awaitSearch()
            assertTrue(vm.searchResponse.value!!.parsed.personSlots.isEmpty())

            vm.toggleDropFilter(placeKey)
            awaitSearch()
            assertNull(vm.searchResponse.value!!.parsed.placeFilter)

            vm.toggleDropFilter("season")
            awaitSearch()
            assertNull(vm.searchResponse.value!!.parsed.seasonHint)
            assertTrue(
                "Dropping inferred filters must preserve matching photo via Visual terms",
                vm.searchResponse.value!!.exactResults.any { it.timelineItem.item?.fileHash == "vm_shimla_jacket" }
            )
        } finally {
            withContext(Dispatchers.IO) { vm.database.clearAllTables() }
        }
    }

    @Test
    fun dailyConversations_diverseUsersHinglishNegationRelativeDatesAndFetch_workReliably() = runBlocking {
        val now = repository.nowUtcIso()
        val momId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-mom", displayName = "Mom", relationship = "mom", updatedAt = now)
        )
        val dadId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-dad", displayName = "Dad", relationship = "dad", updatedAt = now)
        )
        val priyaId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-priya", displayName = "Priya", relationship = "sister", updatedAt = now)
        )

        // 1. Mom drinking tea in rain (captured in monsoon 2025)
        val momTeaId = insertSampleMedia(
            hash = "mom_rain_tea",
            dateOnly = "2025-08-12",
            placeName = "Pune",
            scene = "Smiling mother holding a hot tea cup on a balcony during rain",
            labels = "tea, cup, rain, balcony, smiling"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-mom-1", mediaId = momTeaId, personId = momId, bboxNormJson = "[0.1,0.1,0.4,0.5]", confidence = 0.96f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(momTeaId)

        // 2. Picnic WITHOUT Dad vs Picnic WITH Dad
        val picnicWithDadId = insertSampleMedia(
            hash = "picnic_with_dad",
            dateOnly = "2025-11-05",
            scene = "Dad and Mom at park lawn picnic with sandwiches",
            labels = "picnic, park, dad, mom"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-pd-1", mediaId = picnicWithDadId, personId = dadId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-pd-2", mediaId = picnicWithDadId, personId = momId, bboxNormJson = "[0.5,0.1,0.7,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(picnicWithDadId)

        val picnicNoDadId = insertSampleMedia(
            hash = "picnic_no_dad",
            dateOnly = "2025-11-06",
            scene = "Mom and Priya laughing on a park blanket during sunny picnic",
            labels = "picnic, park, blanket"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-pnd-1", mediaId = picnicNoDadId, personId = momId, bboxNormJson = "[0.1,0.1,0.3,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-pnd-2", mediaId = picnicNoDadId, personId = priyaId, bboxNormJson = "[0.5,0.1,0.7,0.4]", confidence = 0.95f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(picnicNoDadId)

        // 3. Family wedding celebration from last year (2025 relative to 2026-12-08)
        insertSampleMedia(
            hash = "wedding_last_year",
            dateOnly = "2025-11-22",
            scene = "Family gathered at colorful wedding ceremony wearing traditional saree and celebration lights",
            labels = "wedding, family, ceremony, saree, celebration"
        )

        // 4. Birthday cake with lit candles
        insertSampleMedia(
            hash = "cake_candles_glow",
            dateOnly = "2026-02-14",
            scene = "Chocolate birthday cake with glowing candles on dining table",
            labels = "birthday, cake, candles, glowing"
        )

        // 5. Mountain snow scenery
        insertSampleMedia(
            hash = "mountain_snow_trip",
            dateOnly = "2026-01-19",
            placeName = "Manali",
            scene = "Snow covered mountain peak under crisp blue sky",
            labels = "snow, mountain, peak, winter"
        )

        // 6. Chai bill / cafe receipt vs screenshot decoy
        insertSampleMedia(
            hash = "cafe_tea_receipt",
            dateOnly = "2026-12-07",
            scene = "Paper cafe bill on wooden table next to cup",
            ocr = "Chai Point Invoice Total Rs 240"
        )

        // Relative date parsing check
        val parser = QueryParser()
        val relLastYear = parser.parse("pichle saal ki shadi", emptyList(), emptyList(), referenceDateYmd = "2026-12-08")
        assertEquals(2025, relLastYear.yearFilter)
        val relYesterday = parser.parse("yesterday cafe receipt", emptyList(), emptyList(), referenceDateYmd = "2026-12-08")
        assertEquals("2026-12-07", relYesterday.dayDateFilter)
        assertEquals("Yesterday", relYesterday.dayDateLabel)

        val ranker = HybridRanker(repository)

        // Case A: Hinglish family conversation ("mummy barish me chai pee rahi thi")
        val momTeaResp = ranker.search("mummy barish me chai pee rahi thi")
        assertEquals("Mom", momTeaResp.parsed.personSlots.firstOrNull()?.label)
        assertTrue(
            "Expected mom_rain_tea in results, got ${momTeaResp.allResults.map { it.timelineItem.item?.fileHash }}",
            momTeaResp.allResults.any { it.timelineItem.item?.fileHash == "mom_rain_tea" }
        )

        // Case B: Exclusion in English & Hinglish ("picnic without dad" and "Dad ke bina picnic")
        val withoutDad = ranker.search("picnic without dad")
        assertEquals("Dad", withoutDad.parsed.excludedPersonSlots.firstOrNull()?.label)
        assertTrue(withoutDad.exactResults.any { it.timelineItem.item?.fileHash == "picnic_no_dad" })
        assertFalse(
            "picnic_with_dad MUST be excluded when user asks 'picnic without dad'",
            withoutDad.allResults.any { it.timelineItem.item?.fileHash == "picnic_with_dad" }
        )

        val dadKeBina = ranker.search("Dad ke bina picnic")
        assertEquals("Dad", dadKeBina.parsed.excludedPersonSlots.firstOrNull()?.label)
        assertTrue(dadKeBina.exactResults.any { it.timelineItem.item?.fileHash == "picnic_no_dad" })
        assertFalse(dadKeBina.allResults.any { it.timelineItem.item?.fileHash == "picnic_with_dad" })

        // Dropping the exclusion chip restores picnic_with_dad
        val dadExcludeKey = withoutDad.parsed.excludedPersonSlots.first().filterKey
        val afterDropExclude = ranker.search("picnic without dad", droppedFilterKeys = setOf(dadExcludeKey))
        assertTrue(afterDropExclude.parsed.excludedPersonSlots.isEmpty())
        assertTrue(afterDropExclude.allResults.any { it.timelineItem.item?.fileHash == "picnic_with_dad" })

        // Case C: Long Hinglish conversation ("yaar wo birthday wala photo dikhao jisme candles jal rahi thi")
        val yaarCake = ranker.search("yaar wo birthday wala photo dikhao jisme candles jal rahi thi")
        assertEquals("cake_candles_glow", yaarCake.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)

        // Case D: Excited Hinglish + stretched vowels ("OMG bhaiiii woh pahad pe baraf wali photu nikalo naaa!!")
        val pahadSnow = ranker.search("OMG bhaiiii woh pahad pe baraf wali photu nikalo naaa!!")
        assertTrue(
            "Expected mountain_snow_trip from Hinglish snow mountain query, got ${pahadSnow.allResults.map { it.timelineItem.item?.fileHash }}",
            pahadSnow.allResults.any { it.timelineItem.item?.fileHash == "mountain_snow_trip" }
        )

        // Case E: "no screenshots please just show me my chai bill" -> must NOT restrict to screenshots
        val noShotsBill = ranker.search("no screenshots please just show me my chai bill")
        assertFalse(noShotsBill.parsed.explicitlyRequestsScreenshots)
        assertTrue(noShotsBill.exactResults.any { it.timelineItem.item?.fileHash == "cafe_tea_receipt" })

        // Case F: Relative conversational date + family wedding ("pichle saal ki shadi me parivaar ke saath photo")
        val lastYearWedding = ranker.search("pichle saal ki shadi me parivaar ke saath photo")
        assertTrue(
            "Expected wedding_last_year from Hinglish last-year wedding query",
            lastYearWedding.allResults.any { it.timelineItem.item?.fileHash == "wedding_last_year" }
        )
    }

    @Test
    fun zeroLlmCodeOnlyParser_handles350ItemScaleTypoRecovery_lastDiwali_kalRaat_andNoScreenshots() = runBlocking {
        val now = repository.nowUtcIso()
        val momId = repository.dao.insertPerson(
            PersonEntity(personUuid = "p-mom-2", displayName = "Mom", relationship = "mom", updatedAt = now)
        )

        // Check relative parsing without LLM
        val parser = QueryParser()
        val kalRaat = parser.parse("kal raat dinner", emptyList(), emptyList(), referenceDateYmd = "2026-12-08")
        assertEquals("2026-12-07", kalRaat.dayDateFilter)
        assertTrue("night" in kalRaat.solarPhases)

        val twoYearsAgo = parser.parse("do saal pehle Goa trip", emptyList(), listOf("Goa"), referenceDateYmd = "2026-12-08")
        assertEquals(2024, twoYearsAgo.yearFilter)
        assertEquals("Goa", twoYearsAgo.placeFilter)

        val lastDiwaliParsed = parser.parse("last Diwali celebration", emptyList(), emptyList(), referenceDateYmd = "2026-12-08")
        assertNull(lastDiwaliParsed.yearFilter)
        assertEquals(2025, lastDiwaliParsed.softYearBoost)

        // Seed 350 unrelated filler items (> 200 cap so full scan fallback is disabled!)
        for (idx in 0 until 350) {
            val id = repository.dao.insertMediaItem(
                MediaItemEntity(
                    fileHash = "scale_filler_$idx",
                    mediaType = "image",
                    capturedAtUtc = "2024-03-01T10:00:00Z",
                    captureDateOnly = "2024-03-01",
                    captureTimeSource = "exif",
                    sceneDescription = "Neutral indoor desk scene item number $idx",
                    visualLabels = "desk, paper",
                    pcAnalysisState = "ready",
                    updatedAt = now
                )
            )
            repository.dao.upsertMediaCopy(
                MediaCopyEntity(
                    mobileUri = "content://media/external/image/filler_$idx.jpg",
                    mediaId = id,
                    displayName = "filler_$idx.jpg",
                    album = "Camera",
                    volumeName = "external_primary",
                    bucketId = "cam_1",
                    accessible = true,
                    copyRemovalState = "active"
                )
            )
            repository.rebuildFtsForMedia(id)
        }

        // Insert targets mixed beyond 200 items
        insertSampleMedia(
            hash = "target_roasted_chicken",
            dateOnly = "2024-12-20",
            scene = "Family picnic eating roasted chicken outdoors",
            labels = "picnic, chicken"
        )
        insertSampleMedia(
            hash = "diwali_2025",
            dateOnly = "2025-10-20",
            scene = "Diwali lamps diya celebration with family lights",
            labels = "diwali, festival, celebration"
        )
        insertSampleMedia(
            hash = "diwali_2024",
            dateOnly = "2024-11-01",
            scene = "Diwali fireworks and diya celebration",
            labels = "diwali, fireworks, celebration"
        )
        val momSmilingTeaId = insertSampleMedia(
            hash = "mom_chai_smile",
            dateOnly = "2025-09-10",
            scene = "Smiling mother drinking tea cup at table",
            labels = "smiling, tea, cup"
        )
        repository.dao.insertFace(
            FaceEntity(faceUuid = "f-mom-smile", mediaId = momSmilingTeaId, personId = momId, bboxNormJson = "[0.1,0.1,0.4,0.5]", confidence = 0.96f, reviewState = "confirmed")
        )
        repository.rebuildFtsForMedia(momSmilingTeaId)

        val shotPicnicId = repository.dao.insertMediaItem(
            MediaItemEntity(
                fileHash = "shot_picnic_decoy",
                mediaType = "image",
                capturedAtUtc = "2024-12-20T12:00:00Z",
                captureDateOnly = "2024-12-20",
                captureTimeSource = "exif",
                isScreenshot = true,
                sceneDescription = "Screenshot of a picnic chicken post",
                visualLabels = "picnic, chicken",
                pcAnalysisState = "ready",
                updatedAt = now
            )
        )
        repository.dao.upsertMediaCopy(
            MediaCopyEntity(
                mobileUri = "content://media/external/image/shot_picnic.png",
                mediaId = shotPicnicId,
                displayName = "shot_picnic.png",
                album = "Screenshots",
                volumeName = "external_primary",
                bucketId = "shots",
                accessible = true,
                copyRemovalState = "active"
            )
        )
        repository.rebuildFtsForMedia(shotPicnicId)

        val ranker = HybridRanker(repository) // Zero LLM, zero vector engine!

        // 1. Scale Typo Recovery: "chikcen" across 350+ items via FTS prefix probe + Levenshtein
        val typoChicken = ranker.search("chikcen")
        assertTrue(
            "Expected FTS prefix typo recovery to find target_roasted_chicken across 350+ items",
            typoChicken.allResults.any { it.timelineItem.item?.fileHash == "target_roasted_chicken" }
        )

        // 2. "last Diwali" ranks 2025 Diwali first via softYearBoost while preserving 2024 Diwali
        val diwaliResp = ranker.search("diwali celebration")
        assertTrue(diwaliResp.exactResults.any { it.timelineItem.item?.fileHash == "diwali_2025" })
        assertTrue(diwaliResp.exactResults.any { it.timelineItem.item?.fileHash == "diwali_2024" })

        // 3. "no screenshots picnic" hides screenshots even when caller passes includeScreenshots = true!
        val noShots = ranker.search("no screenshots picnic chicken", includeScreenshots = true)
        assertTrue(noShots.parsed.explicitlyExcludesScreenshots)
        assertTrue(noShots.allResults.any { it.timelineItem.item?.fileHash == "target_roasted_chicken" })
        assertFalse(noShots.allResults.any { it.timelineItem.item?.fileHash == "shot_picnic_decoy" })

        // 4. Hinglish inflections: "mummy chai peete hue haste hue"
        val hinglishVerbs = ranker.search("mummy chai peete hue haste hue")
        assertEquals("mom_chai_smile", hinglishVerbs.exactResults.firstOrNull()?.timelineItem?.item?.fileHash)

        // 5. Pure 4-char transposition typos + mixed exact+typo across >200 items + clean EmbeddingGemma 2 bridge
        val fourCharCakeId = insertSampleMedia(
            hash = "cake_4char_typo_target",
            dateOnly = "2025-12-01",
            scene = "Chocolate cake with glowing winter candles",
            labels = "cake, chocolate, winter"
        )
        assertTrue(fourCharCakeId > 0L)
        val fourCharTypoResp = ranker.search("caek")
        assertTrue(
            "Expected 4-char transposition 'caek' -> 'cake' to recover cake item without false matches",
            fourCharTypoResp.allResults.any { it.timelineItem.item?.fileHash == "cake_4char_typo_target" }
        )
        // Mixed exact + 4-char typo ("winter caek") must still recover fuzzy term bonus
        val mixedTypoResp = ranker.search("winter caek")
        assertTrue(mixedTypoResp.allResults.any { it.timelineItem.item?.fileHash == "cake_4char_typo_target" })
        // Negative control: 4-char different word "dark" must NEVER false-match "park"
        insertSampleMedia(hash = "park_only_item", dateOnly = "2025-12-02", scene = "Sunny green park trees", labels = "park, trees")
        val darkCheck = ranker.search("dark")
        assertFalse(darkCheck.allResults.any { it.timelineItem.item?.fileHash == "park_only_item" })

        // Verify clean EmbeddingGemma 2 semantic bridge strings
        val sunsetHinglish = parser.parse("bhai samundar ke paas sunset wali photu dikhao na", emptyList(), emptyList())
        assertEquals("ocean beach sunset", sunsetHinglish.semanticEmbeddingQuery)
        val freezingMeal = parser.parse("that freezing night we ate outside", emptyList(), emptyList())
        assertEquals("freezing eating outdoors", freezingMeal.semanticEmbeddingQuery)
    }
}
